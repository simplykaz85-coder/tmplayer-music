package com.tmplayer.music.library

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** No device-local file ids, listening activity, source selection or playback options on the wire. */
@Serializable
internal data class SyncRef(val chat: Long, val message: Long, val key: String, val added: Long) {
    val id get() = "$chat:$message"
}

internal data class LocalList(val name: String, val created: Long, val items: List<SyncRef>)
internal data class LocalMusic(val hearts: Map<String, SyncRef>, val lists: Map<String, LocalList>)

@Serializable
internal data class Stamp(val tick: Long, val writer: String) : Comparable<Stamp> {
    override fun compareTo(other: Stamp) = compareValuesBy(this, other, Stamp::tick, Stamp::writer)
}

@Serializable
internal data class Member(val stamp: Stamp, val track: SyncRef?)

private fun union(a: Map<String, Member>, b: Map<String, Member>): Map<String, Member> =
    a.toMutableMap().apply {
        for ((key, item) in b) if (get(key)?.let { it.stamp < item.stamp } != false) put(key, item)
    }

// Deleted memberships remain as tombstones, so an offline client cannot bring them back by accident.
private fun edits(old: Map<String, Member>, now: Map<String, SyncRef>, stamp: Stamp) =
    old.toMutableMap().apply {
        for ((id, item) in old) if (item.track != null && id !in now) put(id, Member(stamp, null))
        for ((id, track) in now) if (old[id]?.track != track) put(id, Member(stamp, track))
    }

@Serializable
internal data class CloudList(
    val name: String, val created: Long, val named: Stamp,
    val order: List<String>, val ordered: Stamp, val members: Map<String, Member>,
) {
    fun local(): LocalList {
        val rest = members.filterValues { it.track != null }.toMutableMap()
        val items = order.mapNotNull { rest.remove(it)?.track } +
            rest.entries.sortedWith(compareBy({ it.value.stamp }, { it.key })).mapNotNull { it.value.track }
        return LocalList(name, created, items)
    }

    fun merge(other: CloudList): CloudList {
        val title = if (named >= other.named) this else other
        val sequence = if (ordered >= other.ordered) this else other
        return title.copy(order = sequence.order, ordered = sequence.ordered, members = union(members, other.members))
    }
}

@Serializable
internal data class PlaylistReplica(
    val hearts: Map<String, Member> = emptyMap(),
    val lists: Map<String, CloudList> = emptyMap(),
    val deleted: Set<String> = emptySet(),
) {
    fun local() = LocalMusic(
        hearts.mapNotNull { (k, m) -> m.track?.let { k to it } }.toMap(),
        lists.mapValues { it.value.local() },
    )

    /** Compare against the last committed projection, including edits made while offline. */
    fun capture(now: LocalMusic): PlaylistReplica {
        var clock = 0L
        fun observe(members: Map<String, Member>) {
            for (m in members.values) clock = maxOf(clock, m.stamp.tick)
        }
        observe(hearts)
        for (p in lists.values) {
            clock = maxOf(clock, p.named.tick, p.ordered.tick)
            observe(p.members)
        }
        val stamp = Stamp(clock + 1, UUID.randomUUID().toString())
        val next = now.lists.mapValues { (id, p) ->
            val old = lists[id]
            val ids = p.items.map { it.id }
            val previous = old?.local()?.items?.map { it.id }
            CloudList(
                p.name, p.created, if (old != null && old.name == p.name) old.named else stamp,
                if (old != null && previous == ids) old.order else ids,
                if (old != null && previous == ids) old.ordered else stamp,
                edits(old?.members.orEmpty(), p.items.associateBy { it.id }, stamp),
            )
        }
        return PlaylistReplica(edits(hearts, now.hearts, stamp), next, deleted + (lists.keys - next.keys))
    }

    fun merge(other: PlaylistReplica): PlaylistReplica {
        val removed = deleted + other.deleted
        val combined = lists.toMutableMap()
        for ((id, list) in other.lists) combined[id] = combined[id]?.merge(list) ?: list
        for (id in removed) combined.remove(id)
        return PlaylistReplica(union(hearts, other.hearts), combined, removed)
    }

    fun valid(): Boolean {
        if (hearts.size > 60000 || lists.size > LibraryIndex.MAX_PLAYLISTS || deleted.size > 50000 ||
            hearts.values.count { it.track != null } > LibraryIndex.MAX_FAVOURITES ||
            deleted.any { !uuid.matches(it) || it in lists }) return false
        var entries = 0
        fun validMembers(members: Map<String, Member>): Boolean {
            entries += members.size
            return entries <= 180000 && members.all { (id, m) ->
                val t = m.track
                idPattern.matches(id) && m.stamp.valid() && (t == null ||
                    (id == t.id && t.chat != 0L && t.message > 0 && t.key.length in 1..Backup.MAX_KEY && t.added in 0..4000000000L))
            }
        }
        return validMembers(hearts) && lists.all { (id, p) ->
            uuid.matches(id) && p.name.isNotBlank() && p.name.length <= MAX_PLAYLIST_NAME &&
                p.created in 0..4000000000L && p.named.valid() && p.ordered.valid() &&
                p.order.size <= LibraryIndex.MAX_PLAYLIST_ITEMS && p.order.distinct().size == p.order.size &&
                p.order.all { it in p.members } && validMembers(p.members) &&
                p.members.values.count { it.track != null } <= LibraryIndex.MAX_PLAYLIST_ITEMS
        }
    }

    private fun Stamp.valid() = tick in 1..1000000000000L && uuid.matches(writer)

    companion object {
        private val uuid = Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")
        private val idPattern = Regex("-?[0-9]{1,19}:[0-9]{1,19}")
    }
}

internal class SyncLimit : IOException()
internal class SyncDamaged : IOException()

/** Each snapshot has seen every channel post up through [through]. Concurrent tips are joined on read. */
@Serializable
internal data class SyncSnapshot(val version: Int, val owner: Long, val through: Long, val music: PlaylistReplica) {
    fun text(): String {
        if (!music.valid()) throw SyncLimit()
        return Json.encodeToString(serializer(), this).also {
            if (it.toByteArray().size > MAX_RAW) throw SyncLimit()
        }
    }

    fun pack(): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(text().toByteArray()) }
        if (out.size() > MAX_FILE) throw SyncLimit()
        return out.toByteArray()
    }

    companion object {
        const val MAX_FILE = 4 * 1024 * 1024
        const val MAX_RAW = 12 * 1024 * 1024

        fun parse(text: String, user: Long): SyncSnapshot? = runCatching {
            if (text.length > MAX_RAW) return null
            Json.decodeFromString(serializer(), text).takeIf {
                it.version == 1 && it.owner == user && user > 0 && it.through >= 0 && it.music.valid()
            }
        }.getOrNull()

        fun unpack(bytes: ByteArray, user: Long): SyncSnapshot? = runCatching {
            if (bytes.size > MAX_FILE) return null
            val out = ByteArrayOutputStream()
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buf = ByteArray(16384)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_RAW) return null
                    out.write(buf, 0, n)
                }
            }
            parse(out.toByteArray().decodeToString(throwOnInvalidSequence = true), user)
        }.getOrNull()
    }
}
