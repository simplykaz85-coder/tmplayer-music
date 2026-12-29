package com.tmplayer.music.data

import com.tmplayer.music.i18n.L
import com.tmplayer.music.library.LibraryIndex
import com.tmplayer.music.library.SyncDamaged
import com.tmplayer.music.library.SyncLimit
import com.tmplayer.music.platform.JobFailures
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.io.File

/** One worker per authorized account. No periodic network polling. */
object PlaylistSync {
    enum class Phase { Off, Waiting, Working, Current, Create, Unsafe, Damaged, Limit, Space, Failed }
    data class Status(val enabled: Boolean = false, val phase: Phase = Phase.Off)

    private val current = MutableStateFlow(Status())
    val status = current.asStateFlow()
    private val requests = Channel<Unit>(Channel.CONFLATED)
    private val enabled = MutableStateFlow(false)
    private var create = false
    private var owner = 0L
    private lateinit var preferences: KeyValues
    private var worker: Job? = null

    @Synchronized
    internal fun attach(user: Long, index: LibraryIndex, store: KeyValues, dir: File, scope: CoroutineScope) {
        detach()
        owner = user
        preferences = store
        enabled.value = store.getBoolean("playlistSync.$user", false)
        current.value = if (enabled.value) Status(true, Phase.Waiting) else Status()
        worker = scope.launch {
            combine(enabled, Td.connected) { on, connected -> on to connected }.collectLatest { (on, connected) ->
                if (!on) return@collectLatest
                if (!connected) {
                    report(user, Phase.Waiting)
                    return@collectLatest
                }
                val session = Td.awaitAuthorizedSession()
                val transport = TelegramPlaylists(session.client, user, dir)
                coroutineScope {
                    var room = 0L
                    var confirmed = 0L
                    launch { index.playlistEdits.collect { request() } }
                    launch {
                        session.client.newMessageUpdates.collect {
                            if (room != 0L && it.message.chatId == room && it.message.sendingState == null) request()
                        }
                    }
                    for (ignored in requests) {
                        delay(1200)
                        requests.tryReceive()
                        if (!session.isCurrent()) break
                        report(user, Phase.Working)
                        val result = try {
                            withTimeout(120000) {
                                if (session.client.getMe().value().id != user) throw ChannelUnsafe()
                                val (known, cursor) = index.syncHead(user)
                                room = transport.find(known, takeCreate(user))
                                val (head, received) = transport.read(room, cursor)
                                // Never post the same pending snapshot in a loop if history lags a send.
                                if (head < confirmed) throw java.io.IOException()
                                ensureActive()
                                if (!session.isCurrent()) throw CancellationException()
                                val change = index.exchange(user, room, head, received)
                                if (change.changed) Library.notifyChanged()
                                if (change.upload != null) {
                                    ensureActive()
                                    if (!session.isCurrent()) throw CancellationException()
                                    confirmed = transport.publish(room, change.upload)
                                    // Only a confirmed server post advances the durable cursor.
                                    request()
                                    return@withTimeout Phase.Working
                                }
                                Phase.Current
                            }
                        } catch (_: TimeoutCancellationException) {
                            Phase.Failed
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: ChannelMissing) {
                            Phase.Create
                        } catch (_: ChannelUnsafe) {
                            Phase.Unsafe
                        } catch (_: SyncDamaged) {
                            Phase.Damaged
                        } catch (_: SyncLimit) {
                            Phase.Limit
                        } catch (_: NoSyncSpace) {
                            Phase.Space
                        } catch (e: Exception) {
                            JobFailures.handle("Playlist sync", java.io.IOException(e.javaClass.simpleName))
                            Phase.Failed
                        }
                        report(user, result)
                    }
                }
            }
        }
    }

    @Synchronized
    internal fun detach() {
        owner = 0
        worker?.cancel()
        worker = null
        create = false
        enabled.value = false
        current.value = Status()
    }

    @Synchronized
    fun enable(on: Boolean) {
        if (owner == 0L) {
            current.value = Status(false, Phase.Waiting)
            return
        }
        create = false
        preferences.putBoolean("playlistSync.$owner", on)
        enabled.value = on
        current.value = if (on) Status(true, Phase.Waiting) else Status()
        if (on) request()
    }

    @Synchronized
    fun createChannel() {
        if (current.value.phase != Phase.Create) return
        create = true
        current.value = Status(true, Phase.Working)
        request()
    }

    @Synchronized
    private fun takeCreate(user: Long): Boolean {
        if (user != owner || !enabled.value) throw CancellationException()
        return create.also { create = false }
    }

    @Synchronized
    private fun report(user: Long, phase: Phase) {
        if (user == owner && enabled.value) current.value = Status(true, phase)
    }

    fun request() {
        if (enabled.value) requests.trySend(Unit)
    }

    fun label(phase: Phase): String = when (phase) {
        Phase.Off -> ""
        Phase.Waiting -> L.syncWaiting
        Phase.Working -> L.syncWorking
        Phase.Current -> L.syncCurrent
        Phase.Create -> L.syncMissing
        Phase.Unsafe -> L.syncUnsafe
        Phase.Damaged -> L.syncDamaged
        Phase.Limit -> L.syncLimit
        Phase.Space -> L.syncSpace
        Phase.Failed -> L.syncFailed
    }
}
