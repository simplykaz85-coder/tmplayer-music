package com.tmplayer.music.data

import com.tmplayer.music.library.PlaylistReplica
import com.tmplayer.music.library.SyncDamaged
import com.tmplayer.music.library.SyncLimit
import com.tmplayer.music.library.SyncSnapshot
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.io.IOException

internal class ChannelUnsafe : IOException()
internal class ChannelMissing : IOException()
internal class NoSyncSpace : IOException()

/** Only an owned, single-member, private channel with our exact marker is eligible. */
internal class TelegramPlaylists(
    private val td: TdlClient, private val user: Long, private val folder: File,
) {
    private val title = "TMPlayer Music Sync"
    private val marker = "tmplayer-music/private-library/$user"
    private val prefix = "tmplayer-music/playlists/"
    private val caption = "${prefix}1"

    suspend fun find(known: Long, allowCreate: Boolean): Long {
        if (known != 0L) {
            verify(known)
            return known
        }
        val candidates = td.searchChatsOnServer(title, limit = 50).value().chatIds.toList() +
            td.searchChats(title, limit = 50).value().chatIds.toList()
        val matches = candidates.distinct().filter { id ->
            val chat = td.getChat(id).value()
            val type = chat.type as? ChatTypeSupergroup
            chat.title == title && type != null && type.isChannel &&
                td.getSupergroup(type.supergroupId).value().status is ChatMemberStatusCreator &&
                td.getSupergroupFullInfo(type.supergroupId).value().description == marker
        }
        if (matches.size > 1) throw ChannelUnsafe()
        matches.singleOrNull()?.let { verify(it); return it }
        if (!allowCreate) throw ChannelMissing()
        val chat = td.createNewSupergroupChat(title, false, true, marker, messageAutoDeleteTime = 0, forImport = false).value()
        verify(chat.id)
        val n = chat.notificationSettings
        td.setChatNotificationSettings(chat.id, ChatNotificationSettings(
            false, Int.MAX_VALUE, n.useDefaultSound, n.soundId, n.useDefaultShowPreview, n.showPreview,
            n.useDefaultMuteStories, n.muteStories, n.useDefaultStorySound, n.storySoundId,
            n.useDefaultShowStoryPoster, n.showStoryPoster, n.useDefaultDisablePinnedMessageNotifications,
            n.disablePinnedMessageNotifications, n.useDefaultDisableMentionNotifications, n.disableMentionNotifications,
        )).value()
        td.addChatToList(chat.id, ChatListArchive()).value()
        return chat.id
    }

    private suspend fun verify(room: Long) {
        val chat = td.getChat(room).value()
        val group = chat.type as? ChatTypeSupergroup ?: throw ChannelUnsafe()
        val channel = td.getSupergroup(group.supergroupId).value()
        val info = td.getSupergroupFullInfo(group.supergroupId).value()
        if (!group.isChannel || channel.status !is ChatMemberStatusCreator ||
            channel.usernames?.activeUsernames?.isNotEmpty() == true || channel.hasLinkedChat ||
            info.description != marker || info.memberCount != 1 || chat.messageAutoDeleteTime != 0) throw ChannelUnsafe()
    }

    /** Read unrepresented concurrent posts as well as the latest snapshot. Never skip a broken tip. */
    suspend fun read(room: Long, seen: Long): Pair<Long, PlaylistReplica?> {
        var head = seen
        var through = seen
        var from = 0L
        var joined: PlaylistReplica? = null
        var count = 0
        repeat(24) {
            val page = td.getChatHistory(room, from, 0, 40, false).value().messages
                .filterNotNull()
                .filter { it.sendingState == null && (from == 0L || it.id < from) }
                .sortedByDescending { it.id }
            if (page.isEmpty()) return head to joined
            for (post in page) {
                if (post.id <= through) return head to joined
                from = post.id
                val doc = post.content as? MessageDocument ?: continue
                if (!doc.caption.text.startsWith(prefix)) continue
                if (doc.caption.text != caption || !post.isChannelPost || post.chatId != room) throw SyncDamaged()
                if (++count > 32) throw SyncLimit()
                val file = doc.document.document
                if (file.size !in 1L..SyncSnapshot.MAX_FILE.toLong()) throw SyncLimit()
                space(file.size)
                val copy = td.downloadFile(file.id, 16, 0, 0, true).value().local
                val path = File(copy.path)
                if (!copy.isDownloadingCompleted || path.length() != file.size) throw IOException()
                val snapshot = SyncSnapshot.unpack(path.readBytes(), user) ?: throw SyncDamaged()
                if (snapshot.through >= post.id) throw SyncDamaged()
                joined = joined?.merge(snapshot.music) ?: snapshot.music
                head = maxOf(head, post.id)
                through = maxOf(through, snapshot.through)
            }
        }
        throw SyncLimit()
    }

    private fun space(bytes: Long) {
        if (folder.usableSpace < bytes + 8L * 1024 * 1024) throw NoSyncSpace()
    }

    /** Subscribe before sending: TDLib can report the server id before sendMessage returns. */
    suspend fun publish(room: Long, snapshot: SyncSnapshot): Long = coroutineScope {
        verify(room)
        val bytes = snapshot.pack()
        space(bytes.size.toLong())
        val file = File.createTempFile("playlists-", ".tmpmusic", folder)
        val results = Channel<Pair<Long, Long>>(16)
        val sent = launch(start = CoroutineStart.UNDISPATCHED) {
            td.messageSendSucceededUpdates.collect {
                if (it.message.chatId == room) results.trySend(it.oldMessageId to it.message.id)
            }
        }
        val failed = launch(start = CoroutineStart.UNDISPATCHED) {
            td.messageSendFailedUpdates.collect {
                if (it.message.chatId == room) results.trySend(it.oldMessageId to 0L)
            }
        }
        try {
            file.writeBytes(bytes)
            val doc = InputDocument(InputFileLocal(file.absolutePath), null, true)
            val post = td.sendMessage(room, inputMessageContent = InputMessageDocument(doc, FormattedText(caption, emptyArray()))).value()
            if (post.sendingState is MessageSendingStateFailed) throw IOException()
            if (post.sendingState == null) return@coroutineScope post.id
            var confirmed: Long? = null
            while (confirmed == null) {
                val (id, serverId) = results.receive()
                if (id == post.id) confirmed = serverId
            }
            if (confirmed <= 0L) throw IOException()
            confirmed
        } finally {
            sent.cancel()
            failed.cancel()
            file.delete()
        }
    }
}
