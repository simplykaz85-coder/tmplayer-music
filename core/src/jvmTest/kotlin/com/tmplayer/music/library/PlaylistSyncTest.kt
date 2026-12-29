package com.tmplayer.music.library

import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class PlaylistSyncTest {
    private val opened = mutableListOf<LibraryIndex>()
    private val dir = Files.createTempDirectory("playlist-sync").toFile()
    private val account = 1234L
    private val room = -10012345L

    @AfterTest
    fun close() {
        opened.forEach { it.close() }
        dir.deleteRecursively()
    }

    private suspend fun device(path: String = ":memory:", scan: Boolean = true): LibraryIndex {
        val db = LibraryIndex.open(path).also { opened += it }
        if (scan) db.scan()
        return db
    }

    private suspend fun LibraryIndex.scan() {
        setPicked(listOf(ChatPick(1, "One")))
        upsert((1..5).map { n ->
            Track(chatId = 1, messageId = n.toLong(), fileId = n, uniqueId = "id$n", fileName = "Part$n.flac",
                mime = "audio/flac", sizeBytes = 15000, dateSec = 1700000000L + n, title = "Part$n", artist = "Sample",
                durationMs = 200000, format = AudioFormat.FLAC, groupKey = GroupKey.of("Part$n", "Sample", 200000))
        })
    }

    private suspend fun LibraryIndex.part(n: Int) = assertNotNull(songOf(TrackId(1, n.toLong())))
    private suspend fun LibraryIndex.sync(head: Long, snapshot: SyncSnapshot? = null) =
        exchange(account, room, head, snapshot?.let { assertNotNull(SyncSnapshot.unpack(it.pack(), account)).music }).upload

    @Test
    fun onlyCommittedLocalChangesRequestSync() = runBlocking {
        val source = device()
        val target = device()
        assertEquals(0L, source.playlistEdits.value)
        source.createPlaylistWith("List", listOf(source.part(1), source.part(2)))
        assertEquals(1L, source.playlistEdits.value)
        source.setFavourite(source.part(1), true)
        assertEquals(2L, source.playlistEdits.value)
        val snapshot = assertNotNull(source.sync(0))
        target.sync(10, snapshot)
        target.recordPlay(TrackId(1, 1), target.part(1).groupKey, 1000)
        val backup = source.backupData()
        target.restoreBackup(backup, replace = true, commit = false)
        assertEquals(0L, target.playlistEdits.value)
        target.restoreBackup(backup, replace = true, commit = true)
        assertEquals(1L, target.playlistEdits.value)
    }

    @Test
    fun transfersOnlyPlaylistsAndHeartsInBothDirections() = runBlocking {
        val win = device()
        val phone = device()
        val id = win.createPlaylistWith("Книга", listOf(win.part(2), win.part(1)))
        win.setFavourite(win.part(2), true)
        win.recordPlay(TrackId(1, 2), win.part(2).groupKey, 1234L)
        win.saveResume(TrackId(1, 2), win.part(2).groupKey, 50000, 200000, 3)
        val first = assertNotNull(win.sync(0))
        assertNull(phone.sync(10, first))
        assertNull(win.sync(10, first))
        assertTrue(phone.resumePoints().first.isEmpty())
        assertTrue(phone.backupData().plays.isEmpty())
        val mobileId = phone.playlists().single().id
        assertEquals(listOf("Part2", "Part1"), phone.playlistSongs(mobileId).map { it.title })
        assertEquals(setOf(phone.part(2).groupKey), phone.favouriteKeys())
        phone.movePlaylistItem(mobileId, 0, 1)
        phone.renamePlaylist(mobileId, "Night")
        phone.setFavourite(phone.part(2), false)
        val change = assertNotNull(phone.sync(10))
        assertNull(win.sync(20, change))
        assertEquals("Night", win.playlists().single().name)
        assertEquals(listOf("Part1", "Part2"), win.playlistSongs(id).map { it.title })
        assertTrue(win.favouriteKeys().isEmpty())
        assertEquals(50000L, win.resumePoints().first.single().positionMs)
        assertEquals(1, win.backupData().plays.size)
        win.saveResume(TrackId(1, 2), win.part(2).groupKey, 80000, 200000, 4)
        assertNull(win.sync(20))
    }

    @Test
    fun parallelOfflineEditsConvergeAndDeletedListStaysDeleted() = runBlocking {
        val a = device()
        val b = device()
        val id = a.createPlaylistWith("Mix", listOf(a.part(1), a.part(2)))
        val seed = assertNotNull(a.sync(0))
        a.sync(10, seed)
        b.sync(10, seed)
        val bId = b.playlists().single().id
        a.renamePlaylist(id, "Road")
        a.removeFromPlaylist(id, 1)
        a.addToPlaylist(id, listOf(a.part(3)))
        b.addToPlaylist(bId, listOf(b.part(4)))
        b.setFavourite(b.part(1), true)
        val left = assertNotNull(a.sync(10)).music
        val right = assertNotNull(b.sync(10)).music
        val both = left.merge(right)
        assertEquals(both, right.merge(left))
        assertEquals(both, both.merge(seed.music))
        assertNull(a.exchange(account, room, 30, both).upload)
        assertNull(b.exchange(account, room, 30, both).upload)
        assertEquals("Road", b.playlists().single().name)
        assertEquals(setOf("Part1", "Part3", "Part4"), b.playlistSongs(bId).map { it.title }.toSet())
        assertEquals(a.playlistSongs(id).map { it.title }, b.playlistSongs(bId).map { it.title })
        a.deletePlaylist(id)
        b.renamePlaylist(bId, "Old copy")
        val removed = assertNotNull(a.sync(30))
        assertNull(b.sync(40, removed))
        assertTrue(b.playlists().isEmpty())
        assertNull(b.sync(40))
    }

    @Test
    fun retryAfterRestartPreservesIdentityAndPendingRefs() = runBlocking {
        val path = dir.resolve("music.db").path
        val a = device(path)
        a.createPlaylistWith("Mix", listOf(a.part(3)))
        a.createPlaylistWith("Mix", listOf(a.part(2)))
        val unsent = assertNotNull(a.sync(0))
        a.close()
        opened.remove(a)
        val restarted = device(path, false)
        assertEquals(unsent, restarted.sync(0))
        val b = device(scan = false)
        assertNull(b.sync(10, unsent))
        assertNull(b.sync(10))
        b.scan()
        assertEquals(2, b.playlists().size)
        assertEquals(setOf("Part2", "Part3"), b.playlists().map { b.playlistSongs(it.id).single().title }.toSet())
        assertNull(b.sync(10))
        assertFailsWith<SyncDamaged> { b.exchange(account, room - 1, 11, null) }
        assertFailsWith<SyncDamaged> { b.exchange(account + 1, room, 11, null) }
        assertFailsWith<SyncDamaged> { b.exchange(account, room, 9, null) }
        assertNull(SyncSnapshot.unpack(unsent.pack(), account + 1))
    }

    @Test
    fun supportsLargeOrderedPlaylist() {
        val key = java.util.UUID.randomUUID().toString()
        val items = (1L..10000L).map { SyncRef(3, it, "s$it", 0) }
        val model = LocalMusic(emptyMap(), mapOf(key to LocalList("Big", 12L, items)))
        val data = SyncSnapshot(1, account, 0, PlaylistReplica().capture(model))
        assertEquals(model, SyncSnapshot.unpack(data.pack(), account)?.music?.local())
    }
}
