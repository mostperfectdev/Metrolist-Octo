/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo.connect

import com.metrolist.shared.deviceconnect.DcLocalPlaybackState
import com.metrolist.shared.deviceconnect.DcPlaybackAction
import com.metrolist.shared.deviceconnect.DcPlaybackCommand
import com.metrolist.shared.deviceconnect.DcPlaybackSnapshot
import com.metrolist.shared.deviceconnect.DcRepeatMode
import com.metrolist.shared.deviceconnect.DcSyncError
import com.metrolist.shared.deviceconnect.DcSyncMessage
import com.metrolist.shared.deviceconnect.DcSyncMessageType
import com.metrolist.shared.deviceconnect.MirroredPlayback
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.playback.MusicQueueSnapshot
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val PEER_PREFIX = "octoconnect:"

/** The playback peer id under which another Octo Connect device takes part in Device Connect playback. */
fun octoConnectPeerId(deviceId: String): String = PEER_PREFIX + deviceId

fun isOctoConnectPeer(peerId: String): Boolean = peerId.startsWith(PEER_PREFIX)

/**
 * Lets each of the person's other Octo Connect devices act as a Device Connect playback target, as Music Assistant
 * speakers do: the local controller hands its queue over, follows what the device plays, controls it and takes the
 * music back. The device itself holds the queue; the controller sees it as the device reports it to the Octo server.
 */
class OctoConnectTargets(
    parentScope: CoroutineScope,
    private val connect: OctoConnect,
    private val deliver: (peerId: String, message: DcSyncMessage) -> Unit,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private val targets = mutableMapOf<String, Target>()
    private val songs = mutableMapOf<String, SongItem>()
    private val requested = mutableSetOf<String>()

    init {
        scope.launch {
            for (event in events) {
                try {
                    event()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    PlaybackEventLog.error(PlaybackEventKind.SYNC, "OctoConnect", "Playback event handling failed", error)
                }
            }
        }
        scope.launch {
            connect.view.collect { view ->
                post {
                    val listed = view.devices.associateBy { it.deviceId }
                    listed.values.forEach { target(it.deviceId).onDevice(it) }
                    targets.keys.filter { it !in listed }.forEach { targets.remove(it)?.end() }
                }
            }
        }
    }

    /** Handles a message the local Device Connect controller sends to the Octo Connect peer [peerId]. */
    fun onMessage(
        peerId: String,
        message: DcSyncMessage,
    ): Boolean {
        if (!isOctoConnectPeer(peerId)) return false
        val deviceId = peerId.removePrefix(PEER_PREFIX)
        post { target(deviceId).onMessage(message) }
        return message.type == DcSyncMessageType.PULL || message.type == DcSyncMessageType.RELEASE || connect.view.value.online
    }

    fun close() {
        scope.cancel()
        events.close()
    }

    private fun post(event: suspend () -> Unit) {
        events.trySend(event)
    }

    private fun target(deviceId: String): Target = targets.getOrPut(deviceId) { Target(deviceId) }

    // The songs a device's queue names are looked up once, so its queue shows the same details as everywhere else.
    private fun resolve(ids: List<String>) {
        val octo = OctoSession.client ?: return
        val missing = ids.filter { it !in songs && requested.add(it) }
        if (missing.isEmpty()) return
        scope.launch {
            val found = connect.songsFor(octo, missing, emptyList())
            post {
                found.forEach { songs[it.id] = it }
                targets.values.forEach { it.onSongsResolved() }
            }
        }
    }

    private inner class Target(
        val deviceId: String,
    ) {
        private var device: OctoConnectDevice? = null
        private val mirror = MirroredPlayback(POSITION_TOLERANCE_MS) { deliver(octoConnectPeerId(deviceId), it) }

        // The song a hand-over asked the device to play; its reports are shown once it plays that song.
        private var handingOver: String? = null
        private var handOverStartedMs = 0L

        // Whether this device started following by itself, without the person picking the device.
        private var followedUnasked = false

        suspend fun onDevice(device: OctoConnectDevice) {
            this.device = device
            val expected = handingOver
            if (expected != null) {
                if (device.current?.trackId != expected && mirror.clockMs() - handOverStartedMs < HAND_OVER_WAIT_MS) return
                handingOver = null
            }
            if (followedUnasked && mirror.attached && device.current?.trackId == null) {
                // It has nothing left to show, as when it follows another device itself.
                val session = mirror.sessionId
                end()
                return deliver(octoConnectPeerId(deviceId), DcSyncMessage(DcSyncMessageType.RELEASE, sessionId = session))
            }
            publish()
        }

        suspend fun onSongsResolved() = publish()

        suspend fun onMessage(message: DcSyncMessage) {
            when (message.type) {
                DcSyncMessageType.ATTACH -> {
                    attach(message.auto)
                }

                DcSyncMessageType.TRANSFER -> {
                    message.snapshot?.let { handOver(it) }
                }

                DcSyncMessageType.PULL -> {
                    message.sessionId?.let { pull(it) }
                }

                DcSyncMessageType.COMMAND -> {
                    if (mirror.attached &&
                        message.sessionId == mirror.sessionId
                    ) {
                        message.command?.let { command(it, message.queueRevision) }
                    }
                }

                DcSyncMessageType.RELEASE -> {
                    if (message.sessionId == mirror.sessionId) release(message.pause)
                }

                DcSyncMessageType.STATE, DcSyncMessageType.UPDATE, DcSyncMessageType.ERROR -> {
                    Unit
                }
            }
        }

        fun end() {
            mirror.end()
            handingOver = null
            followedUnasked = false
        }

        private suspend fun attach(auto: Boolean) {
            if (auto) {
                if (!connect.followsPlayingDevices) return
                // The request can overtake the report that caused it.
                device =
                    connect.view.value.devices
                        .firstOrNull { it.deviceId == deviceId }
                if (device?.playsSharedSong != true) return
                followedUnasked = true
            }
            val current = device ?: return mirror.error(DcSyncError.UNAVAILABLE, sessionId = null)
            mirror.attach()
            publish(forceState = true, observed = mirrored(current))
        }

        /** Plays the controller's queue on the device, from the song and place the controller is at. */
        private suspend fun handOver(snapshot: DcPlaybackSnapshot) {
            val playback = snapshot.playback
            val queue = playback.queue
            val index = queue.currentIndex.coerceAtLeast(0)
            val items = queue.displayedItems
            if (items.isEmpty()) return mirror.error(DcSyncError.INVALID_MESSAGE, snapshot.sessionId)
            val from = (index - QUEUE_IDS_MAX / 2).coerceAtMost(items.size - QUEUE_IDS_MAX).coerceAtLeast(0)
            val sent = items.subList(from, minOf(items.size, from + QUEUE_IDS_MAX))
            sent.forEach { songs[it.id] = it }
            val accepted =
                connect.command(
                    deviceId,
                    buildJsonObject {
                        put("type", "playTracks")
                        put("trackIds", JsonArray(sent.map { JsonPrimitive(it.id) }))
                        put("startIndex", index - from)
                        put("positionMs", playback.positionMs)
                    },
                )
            if (!accepted) return mirror.error(DcSyncError.UNAVAILABLE, snapshot.sessionId)
            if (!playback.playing) connect.command(deviceId, action("pause"))
            handingOver = items[index].id
            handOverStartedMs = mirror.clockMs()
            followedUnasked = false
            mirror.accept(
                snapshot,
                playback.copy(
                    queue =
                        queue.copy(
                            displayedItems = sent,
                            originalItems = sent,
                            currentIndex = index - from,
                            originalIndices = sent.indices.toList(),
                        ),
                    volume = device?.volume ?: playback.volume,
                ),
            )
        }

        /** Hands the device's music back to the controller and pauses the device. */
        private suspend fun pull(requested: String) {
            val current = mirror.snapshot
            val playback =
                device?.let(::mirrored)?.takeIf { it.queue.displayedItems.isNotEmpty() }
                    ?: current?.playback?.copy(positionMs = mirror.predictedPosition(current))
                    ?: DcLocalPlaybackState()
            mirror.handBack(requested, playback)
            val wasPlaying = device?.playing == true
            end()
            if (wasPlaying) connect.command(deviceId, action("pause"))
        }

        private suspend fun release(pause: Boolean) {
            end()
            if (pause) connect.command(deviceId, action("pause"))
        }

        private suspend fun command(
            command: DcPlaybackCommand,
            queueRevision: Long,
        ) {
            val current = mirror.snapshot ?: return mirror.error(DcSyncError.UNAVAILABLE)
            val reported = device ?: return mirror.error(DcSyncError.UNAVAILABLE)
            // Until the device reports the queue handed to it, its last report is of another queue: the device would take
            // an edit made against that one for a stale one.
            val unreported = handingOver != null
            if ((command.action in INDEXED_ACTIONS && queueRevision != current.queueRevision) ||
                (command.action in QUEUE_EDITS && unreported)
            ) {
                mirror.error(DcSyncError.STALE_QUEUE)
                return mirror.sendState()
            }
            val items = current.playback.queue.displayedItems
            val deviceIndices = if (unreported) items.indices.toList() else reported.shownQueueIndices()
            if (command.action in INDEXED_ACTIONS && deviceIndices.size != items.size) return mirror.error(DcSyncError.STALE_QUEUE)
            val actions: List<JsonObject> =
                when (command.action) {
                    DcPlaybackAction.PLAY -> {
                        listOf(action("play"))
                    }

                    DcPlaybackAction.PAUSE -> {
                        listOf(action("pause"))
                    }

                    DcPlaybackAction.SEEK -> {
                        listOf(action("seek") { put("positionMs", command.positionMs) })
                    }

                    DcPlaybackAction.NEXT -> {
                        listOf(action("next"))
                    }

                    DcPlaybackAction.PREVIOUS -> {
                        listOf(action("previous"))
                    }

                    DcPlaybackAction.VOLUME -> {
                        val volume = command.volume ?: return mirror.error(DcSyncError.INVALID_MESSAGE)
                        listOf(action("setVolume") { put("volume", volume) })
                    }

                    DcPlaybackAction.SHUFFLE -> {
                        listOf(action("setShuffle") { put("enabled", command.enabled ?: !reported.shuffle) })
                    }

                    DcPlaybackAction.REPEAT -> {
                        val mode =
                            when (command.repeatMode ?: current.playback.repeatMode.next()) {
                                DcRepeatMode.OFF -> "off"
                                DcRepeatMode.ALL -> "all"
                                DcRepeatMode.ONE -> "one"
                            }
                        listOf(action("setRepeat") { put("mode", mode) })
                    }

                    DcPlaybackAction.SELECT -> {
                        val staysPaused = command.preservePlaying && !current.playback.playing
                        val song = items.getOrNull(command.index) ?: return mirror.error(DcSyncError.INVALID_MESSAGE)
                        if (command.toIndex >= 0) return mirror.error(DcSyncError.NOT_ALLOWED)
                        buildList {
                            add(
                                action("jumpTo") {
                                    put("index", deviceIndices[command.index])
                                    put("trackId", song.id)
                                },
                            )
                            if (command.positionMs > 0) add(action("seek") { put("positionMs", command.positionMs) })
                            if (staysPaused || command.startPlaying == false) add(action("pause"))
                        }
                    }

                    DcPlaybackAction.ADD, DcPlaybackAction.PLAY_NEXT -> {
                        if (command.songs.isEmpty()) return mirror.error(DcSyncError.INVALID_MESSAGE)
                        command.songs.forEach { songs[it.id] = it }
                        listOf(
                            action(if (command.action == DcPlaybackAction.ADD) "addToQueue" else "playNext") {
                                put("trackIds", JsonArray(command.songs.map { JsonPrimitive(it.id) }))
                            },
                        )
                    }

                    DcPlaybackAction.REMOVE -> {
                        val indices = command.indices.ifEmpty { setOf(command.index) }
                        if (indices.any { it !in items.indices }) return mirror.error(DcSyncError.INVALID_MESSAGE)
                        // Removing from the end first keeps the other indices pointing at the same songs.
                        indices.sortedDescending().map { index ->
                            action("removeQueueItem") {
                                put("index", deviceIndices[index])
                                put("trackId", items[index].id)
                                put("expectedQueueRevision", reported.queueRevision)
                            }
                        }
                    }

                    DcPlaybackAction.MOVE -> {
                        if (command.index !in items.indices ||
                            command.toIndex !in items.indices
                        ) {
                            return mirror.error(DcSyncError.INVALID_MESSAGE)
                        }
                        listOf(
                            action("moveQueueItem") {
                                put("fromIndex", deviceIndices[command.index])
                                put("toIndex", deviceIndices[command.toIndex])
                                put("expectedQueueRevision", reported.queueRevision)
                            },
                        )
                    }

                    DcPlaybackAction.CLEAR -> {
                        listOf(action("clearUpcoming"), action("pause"))
                    }

                    DcPlaybackAction.REPLACE_QUEUE -> {
                        if (command.songs.isEmpty() ||
                            command.index !in command.songs.indices
                        ) {
                            return mirror.error(DcSyncError.INVALID_MESSAGE)
                        }
                        val from = (command.index - QUEUE_IDS_MAX / 2).coerceAtMost(command.songs.size - QUEUE_IDS_MAX).coerceAtLeast(0)
                        val sent = command.songs.subList(from, minOf(command.songs.size, from + QUEUE_IDS_MAX))
                        sent.forEach { songs[it.id] = it }
                        buildList {
                            add(
                                action("playTracks") {
                                    put("trackIds", JsonArray(sent.map { JsonPrimitive(it.id) }))
                                    put("startIndex", command.index - from)
                                    put("positionMs", command.positionMs)
                                    command.enabled?.let { put("shuffle", it) }
                                },
                            )
                            if (command.startPlaying == false) add(action("pause"))
                        }
                    }

                    // Speed, pitch and whole-queue rewrites have no Octo Connect action.
                    DcPlaybackAction.SPEED, DcPlaybackAction.PITCH, DcPlaybackAction.REORDER,
                    DcPlaybackAction.RESTORE_QUEUE, DcPlaybackAction.REPLACE_CURRENT,
                    -> {
                        return mirror.error(DcSyncError.NOT_ALLOWED)
                    }
                }
            for (next in actions) {
                if (!connect.command(deviceId, next)) return mirror.error(DcSyncError.UNAVAILABLE)
            }
            // Show play, pause, seek and volume at once; the device's next report confirms or corrects them.
            val shown =
                when (command.action) {
                    DcPlaybackAction.PLAY -> current.playback.copy(playing = true, positionMs = mirror.predictedPosition(current))
                    DcPlaybackAction.PAUSE -> current.playback.copy(playing = false, positionMs = mirror.predictedPosition(current))
                    DcPlaybackAction.SEEK -> current.playback.copy(positionMs = command.positionMs)
                    DcPlaybackAction.VOLUME -> current.playback.copy(volume = command.volume ?: current.playback.volume)
                    else -> return
                }
            mirror.showAhead(current, shown)
        }

        /** The device's playback as Device Connect shows it, from its last report. */
        private fun mirrored(device: OctoConnectDevice): DcLocalPlaybackState {
            val ids = device.queueTrackIds.orEmpty()
            val offset = device.queueWindowOffset
            val rows = device.queueTracks.orEmpty().associateBy { it.index }
            val local = device.localTrackOffsets.orEmpty().toSet()
            val octo = OctoSession.client
            val reportedIndex = (device.queueIndex ?: -1) - offset
            val nearby = (reportedIndex - RESOLVE_AROUND)..(reportedIndex + RESOLVE_AROUND)
            resolve(ids.filterIndexed { position, _ -> position in nearby && position !in local })
            var index = -1
            val queue = mutableListOf<SongItem>()
            ids.forEachIndexed { position, id ->
                // Songs only that device holds cannot be shown or played here.
                if (position in local) return@forEachIndexed
                if (position == reportedIndex) index = queue.size
                queue +=
                    songs[id]
                        ?: rows[offset + position]?.let { row -> octo?.songOf(row) }
                        ?: SongItem(id = id, title = "", thumbnail = null, artists = emptyList(), album = null)
            }
            if (index < 0 && device.current?.trackId != null) {
                index = queue.indexOfFirst { it.id == device.current.trackId }
            }
            return DcLocalPlaybackState(
                queue =
                    MusicQueueSnapshot(
                        displayedItems = queue,
                        originalItems = queue,
                        currentIndex = index,
                        isShuffled = device.shuffle,
                        originalIndices = queue.indices.toList(),
                    ),
                repeatMode =
                    when (device.repeat) {
                        OctoRepeatMode.OFF -> DcRepeatMode.OFF
                        OctoRepeatMode.ALL -> DcRepeatMode.ALL
                        OctoRepeatMode.ONE -> DcRepeatMode.ONE
                    },
                playing = device.playing && index >= 0,
                positionMs = connect.positionOf(device),
                durationMs = device.current?.durationMs ?: 0L,
                volume = (device.volume ?: 1f).coerceIn(0f, 1f),
                ready = !device.buffering,
                finite = true,
            )
        }

        private fun publish(
            forceState: Boolean = false,
            observed: DcLocalPlaybackState? = device?.let(::mirrored),
        ) {
            if (!mirror.attached || handingOver != null) return
            mirror.publish(observed ?: return, forceState)
        }
    }

    private companion object {
        const val QUEUE_IDS_MAX = 400
        const val RESOLVE_AROUND = 10
        const val POSITION_TOLERANCE_MS = 2_000L

        // How long a hand-over waits for the device to report the song it was asked to play.
        const val HAND_OVER_WAIT_MS = 15_000L
        val QUEUE_EDITS = setOf(DcPlaybackAction.REMOVE, DcPlaybackAction.MOVE)
        val INDEXED_ACTIONS = QUEUE_EDITS + DcPlaybackAction.SELECT
    }
}

/** Where each song [OctoConnectTargets] shows of the device's queue is in that whole queue. */
private fun OctoConnectDevice.shownQueueIndices(): List<Int> {
    // Songs only that device holds are left out of the queue shown here.
    val local = localTrackOffsets.orEmpty().toSet()
    return queueTrackIds
        .orEmpty()
        .indices
        .filterNot { it in local }
        .map { queueWindowOffset + it }
}

private fun action(
    type: String,
    fields: JsonObjectBuilder.() -> Unit = {},
): JsonObject =
    buildJsonObject {
        put("type", type)
        fields()
    }

private fun DcRepeatMode.next(): DcRepeatMode =
    when (this) {
        DcRepeatMode.OFF -> DcRepeatMode.ALL
        DcRepeatMode.ALL -> DcRepeatMode.ONE
        DcRepeatMode.ONE -> DcRepeatMode.OFF
    }
