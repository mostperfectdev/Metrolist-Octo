/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo.connect

import androidx.compose.runtime.snapshotFlow
import com.metrolist.shared.BuildConfig
import com.metrolist.shared.deviceconnect.DcLocalPlaybackState
import com.metrolist.shared.deviceconnect.DcPlaybackAction
import com.metrolist.shared.deviceconnect.DcPlaybackCommand
import com.metrolist.shared.deviceconnect.DcRepeatMode
import com.metrolist.shared.deviceconnect.DeviceConnectDeviceType
import com.metrolist.shared.deviceconnect.DeviceConnectRemote
import com.metrolist.shared.deviceconnect.DeviceInfoPayload
import com.metrolist.shared.model.AlbumTiny
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OCTO_CONNECT
import com.metrolist.shared.octo.OctoClient
import com.metrolist.shared.octo.OctoException
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.octoJson
import com.metrolist.shared.octo.thumbnail
import com.metrolist.shared.octo.toSongItem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.math.abs
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The person's other Octo devices as this one last heard of them. */
data class OctoConnectView(
    val online: Boolean = false,
    val selfDeviceId: String? = null,
    val devices: List<OctoConnectDevice> = emptyList(),
)

/**
 * Makes this install one of the person's Octo Connect devices on their Octo server: it reports what it plays, so
 * Octo's apps and web player list it and can move music to and from it, and carries out what they send it. Commands
 * go through [remote], so playback that another Metrolist device or a speaker follows changes for them too.
 */
class OctoConnect(
    private val scope: CoroutineScope,
    private val remote: DeviceConnectRemote,
    private val localInfo: () -> DeviceInfoPayload,
) {
    private val json = Json(octoJson) { encodeDefaults = true }
    private val origin = TimeSource.Monotonic.markNow()
    private val lookups = Semaphore(SONG_LOOKUPS)
    private val songCache = mutableMapOf<String, SongItem>()
    private val songCacheLock = Mutex()

    private val mutableView = MutableStateFlow(OctoConnectView())
    val view: StateFlow<OctoConnectView> = mutableView.asStateFlow()

    // The server clock at the last devices event, against this device's own clock.
    @Volatile private var serverOffsetMs = 0L

    @Volatile private var client: OctoClient? = null

    @Volatile private var reporting: Job? = null

    @Volatile private var forceFullReport = true

    // When a command from another device last changed playback here, so a start it caused is not taken for a press
    // of play on this device.
    @Volatile private var lastExternalChangeMs = Long.MIN_VALUE / 2

    private val devicesById = mutableMapOf<String, OctoConnectDevice>()

    /** Computers show what the person's other devices play while nothing plays here; phones wait to be asked to. */
    val followsPlayingDevices: Boolean
        get() =
            DeviceConnectDeviceType.fromWireName(localInfo().deviceType) == DeviceConnectDeviceType.DESKTOP &&
                !Settings.shared.octoConnectPlaySeparately

    /** Shows what another device plays, if this one is idle and follows them. */
    fun followPlayingDevices() {
        if (!followsPlayingDevices) return
        val playing = view.value.devices.filter { it.playsSharedSong }
        if (playing.isNotEmpty()) remote.discoverPlayback(playing.mapTo(mutableSetOf()) { octoConnectPeerId(it.deviceId) })
    }

    fun start() {
        scope.launch {
            combine(OctoSession.clientFlow, snapshotFlow { Settings.shared.octoConnectEnabled }) { client, enabled ->
                client.takeIf { enabled }
            }.distinctUntilChanged().collectLatest { client ->
                // Turning Connect off or signing out takes this device off the other devices' lists at once.
                this@OctoConnect.client?.takeIf { it !== client }?.let { previous ->
                    scope.launch { runCatching { previous.connectCall("octoConnectLeave", deviceId) } }
                }
                this@OctoConnect.client = client
                if (client == null) {
                    clear()
                    return@collectLatest
                }
                try {
                    run(client)
                } finally {
                    clear()
                }
            }
        }
    }

    private fun clear() {
        reporting?.cancel()
        reporting = null
        devicesById.clear()
        mutableView.value = OctoConnectView()
    }

    private fun nowMs(): Long = origin.elapsedNow().inWholeMilliseconds

    fun serverNowMs(): Long = nowMs() + serverOffsetMs

    private val deviceId: String get() = localInfo().deviceId

    private suspend fun run(octo: OctoClient) {
        // Servers before 2026.12.18 have no Connect; ask again now and then, as the server may be updated. An empty list
        // means the server could not be asked.
        while (true) {
            val extensions = octo.extensions().map { it.name }
            if (OCTO_CONNECT in extensions) break
            delay(if (extensions.isEmpty()) RECONNECT_MAX else EXTENSION_RECHECK)
        }
        var backoff = RECONNECT_MIN
        while (true) {
            try {
                forceFullReport = true
                octo.connectEvents(deviceId, localInfo().deviceName) { event, data ->
                    // A stream almost always ends with an error, so an event is what shows that it connected.
                    backoff = RECONNECT_MIN
                    onEvent(octo, event, data)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (revoked: ConnectRevoked) {
                return
            } catch (error: Exception) {
                if ((error as? OctoException)?.isAuthenticationError == true) return
                PlaybackEventLog.error(PlaybackEventKind.SYNC, "OctoConnect", "Event stream ended", error)
            }
            reporting?.cancel()
            reporting = null
            mutableView.value = mutableView.value.copy(online = false)
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(RECONNECT_MAX)
        }
    }

    private suspend fun onEvent(
        octo: OctoClient,
        event: String,
        data: String,
    ) {
        when (event) {
            "snapshot", "devices" -> {
                val payload = runCatching { json.decodeFromString<OctoConnectDevices>(data) }.getOrNull() ?: return
                onDevices(payload, full = event == "snapshot")
                if (reporting?.isActive != true) reporting = scope.launch { report(octo) }
            }

            "command" -> {
                val command = runCatching { json.decodeFromString<OctoConnectCommandEvent>(data) }.getOrNull() ?: return
                scope.launch { onCommand(octo, command) }
            }

            "stale" -> {
                forceFullReport = true
            }

            "revoked" -> {
                throw ConnectRevoked()
            }
        }
    }

    private fun onDevices(
        payload: OctoConnectDevices,
        full: Boolean,
    ) {
        if (payload.serverNowMs > 0) serverOffsetMs = payload.serverNowMs - nowMs()
        if (full) devicesById.clear()
        payload.devices.forEach { device ->
            val previous = devicesById[device.deviceId]
            // A device's queue comes only when it changed; the last one still holds.
            devicesById[device.deviceId] =
                if (device.queueTrackIds == null && previous != null && previous.queueRevision == device.queueRevision) {
                    device.copy(
                        queueTrackIds = previous.queueTrackIds,
                        localTrackOffsets = previous.localTrackOffsets,
                        queueTracks = device.queueTracks ?: previous.queueTracks,
                    )
                } else {
                    device
                }
        }
        if (!full) {
            val listed = payload.devices.mapTo(mutableSetOf()) { it.deviceId }
            // A devices event lists every device the person has, so one left out has gone.
            devicesById.keys.retainAll(listed)
        }
        val self = payload.selfDeviceId ?: mutableView.value.selfDeviceId
        mutableView.value =
            OctoConnectView(
                online = true,
                selfDeviceId = self,
                devices =
                    devicesById.values
                        .filter { it.deviceId != self && it.online }
                        .sortedBy { it.name.lowercase() },
            )
    }

    // Reporting

    private suspend fun report(octo: OctoClient) {
        var sent: SentReport? = null
        var queueRevision = 0L
        var queueKey: List<String>? = null
        var lastPlaying = false
        while (true) {
            val local = remote.localPlayback()
            val now = nowMs()
            val full = forceFullReport || sent == null
            val window = local?.let(::queueWindow)
            val key = window?.let { listOf(it.offset.toString()) + it.ids }
            val queueChanged = key != queueKey
            if (queueChanged) {
                queueRevision++
                queueKey = key
            }
            val playing = local?.playing == true
            val started = playing && !lastPlaying
            val explicit = started && now - lastExternalChangeMs > EXTERNAL_START_GRACE_MS && !Settings.shared.octoConnectPlaySeparately
            val report = buildReport(local, window, queueRevision, full || queueChanged, full, explicit)
            val due =
                full || queueChanged || sent == null || started || sent.differs(report) ||
                    now - sent.atMs >= report.heartbeatMs!! ||
                    (playing && abs(sent.predictedPositionMs(now) - report.positionMs) > POSITION_DRIFT_MS)
            if (due) {
                try {
                    octo.connectCall("octoConnectState", deviceId, json.encodeToJsonElement(report))
                    sent = SentReport(report, now)
                    if (full) forceFullReport = false
                    lastPlaying = playing
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    PlaybackEventLog.error(PlaybackEventKind.SYNC, "OctoConnect", "Report failed", error)
                    // Send the queue again with the next report, as the server may never have taken it.
                    queueKey = null
                }
            } else {
                lastPlaying = playing
            }
            delay(REPORT_TICK)
        }
    }

    private class QueueWindow(
        val offset: Int,
        val songs: List<SongItem>,
        val ids: List<String>,
    )

    private fun queueWindow(local: DcLocalPlaybackState): QueueWindow {
        val items = local.queue.displayedItems
        val current = local.queue.currentIndex.coerceAtLeast(0)
        val offset = (current - QUEUE_IDS_MAX / 2).coerceAtMost(items.size - QUEUE_IDS_MAX).coerceAtLeast(0)
        val songs = items.subList(offset, minOf(items.size, offset + QUEUE_IDS_MAX))
        return QueueWindow(offset, songs, songs.map { it.id })
    }

    private fun buildReport(
        local: DcLocalPlaybackState?,
        window: QueueWindow?,
        queueRevision: Long,
        withQueue: Boolean,
        full: Boolean,
        explicit: Boolean,
    ): OctoConnectReport {
        val info = localInfo()
        val about =
            if (full) {
                Triple(info.deviceName, platformOf(info.deviceType), BuildConfig.APP_VERSION)
            } else {
                null
            }
        val capabilities =
            if (full) {
                OctoConnectCapabilities(canReceivePlayback = true, canControlVolume = true, canPlayOutside = true)
            } else {
                null
            }
        if (local == null || window == null) {
            return OctoConnectReport(
                name = about?.first,
                platform = about?.second,
                appVersion = about?.third,
                capabilities = capabilities,
                heartbeatMs = PAUSED_HEARTBEAT_MS,
            )
        }
        val octo = client
        val items = local.queue.displayedItems
        val index = local.queue.currentIndex.takeIf { it in items.indices }
        val song = index?.let(items::get)
        val rowsFrom = ((index ?: 0) - QUEUE_TRACKS_MAX / 2).coerceAtMost(items.size - QUEUE_TRACKS_MAX).coerceAtLeast(window.offset)
        val rows =
            if (withQueue) {
                (rowsFrom until minOf(items.size, rowsFrom + QUEUE_TRACKS_MAX, window.offset + window.songs.size)).map { position ->
                    val row = items[position]
                    OctoQueueRow(
                        index = position,
                        trackId = row.id.takeUnless { row.isLocalSong },
                        title = row.title,
                        artist = row.artists.joinToString(", ") { it.name },
                        album = row.album?.name.orEmpty(),
                        coverArtId = octo?.coverArtIdOf(row.thumbnail),
                        durationMs = (row.duration ?: 0L) * 1_000L,
                        kind = row.kind,
                        playableRemotely = !row.isLocalSong,
                    )
                }
            } else {
                null
            }
        return OctoConnectReport(
            name = about?.first,
            platform = about?.second,
            appVersion = about?.third,
            playing = local.playing,
            buffering = local.playing && !local.ready,
            positionMs = local.positionMs,
            playbackRate = local.speed,
            volume = local.volume,
            shuffle = local.queue.isShuffled,
            repeat =
                when (local.repeatMode) {
                    DcRepeatMode.OFF -> OctoRepeatMode.OFF
                    DcRepeatMode.ALL -> OctoRepeatMode.ALL
                    DcRepeatMode.ONE -> OctoRepeatMode.ONE
                },
            current =
                song?.let {
                    OctoNowPlaying(
                        trackId = it.id.takeUnless { _ -> it.isLocalSong },
                        title = it.title,
                        artist = it.artists.joinToString(", ") { artist -> artist.name },
                        album = it.album?.name.orEmpty(),
                        coverArtId = octo?.coverArtIdOf(it.thumbnail),
                        durationMs = local.durationMs.takeIf { duration -> duration > 0 } ?: ((it.duration ?: 0L) * 1_000L),
                        kind = it.kind,
                        playableRemotely = !it.isLocalSong,
                    )
                },
            queueIndex = index,
            queueRevision = queueRevision,
            queueWindowOffset = window.offset,
            queueCount = items.size,
            queueTrackIds = if (withQueue) window.ids else null,
            localTrackOffsets = if (withQueue) window.songs.indices.filter { window.songs[it].isLocalSong } else null,
            queueTracks = rows,
            capabilities = capabilities,
            heartbeatMs = if (local.playing) PLAYING_HEARTBEAT_MS else PAUSED_HEARTBEAT_MS,
            explicitPlay = explicit,
        )
    }

    private class SentReport(
        val report: OctoConnectReport,
        val atMs: Long,
    ) {
        fun differs(next: OctoConnectReport): Boolean =
            report.playing != next.playing || report.buffering != next.buffering || report.current?.trackId != next.current?.trackId ||
                report.current?.title != next.current?.title || report.queueIndex != next.queueIndex ||
                report.volume != next.volume || report.shuffle != next.shuffle || report.repeat != next.repeat ||
                report.playbackRate != next.playbackRate || report.current?.durationMs != next.current?.durationMs

        fun predictedPositionMs(now: Long): Long =
            report.positionMs + if (report.playing && !report.buffering) ((now - atMs) * report.playbackRate).toLong() else 0L
    }

    // Commands from other devices

    private suspend fun onCommand(
        octo: OctoClient,
        event: OctoConnectCommandEvent,
    ) {
        val action = event.action
        when (action.string("type")) {
            "pauseSystem" -> {
                val reason = action.string("reason")
                // Play separately leaves this device playing when another one starts; a move away always pauses it.
                if (reason == "transferred" || !Settings.shared.octoConnectPlaySeparately) {
                    externalChange()
                    remote.applyExternal(DcPlaybackCommand(DcPlaybackAction.PAUSE))
                    // The device that started may have been reported while this one still played.
                    followPlayingDevices()
                }
            }

            "loadTransfer" -> {
                loadTransfer(octo, event)
            }

            else -> {
                val command = commandFor(octo, action)
                if (command == null) {
                    ack(octo, event, ok = false, errorCode = "unsupported")
                    return
                }
                externalChange()
                ack(octo, event, ok = applied(command))
            }
        }
    }

    private fun externalChange() {
        lastExternalChangeMs = nowMs()
    }

    private suspend fun applied(command: DcPlaybackCommand): Boolean {
        val result = CompletableDeferred<Boolean>()
        remote.applyExternal(command) { result.complete(it) }
        return result.await()
    }

    private suspend fun commandFor(
        octo: OctoClient,
        action: JsonObject,
    ): DcPlaybackCommand? {
        val local = remote.localPlayback()
        return when (action.string("type")) {
            "play" -> {
                DcPlaybackCommand(DcPlaybackAction.PLAY)
            }

            "pause", "stop" -> {
                DcPlaybackCommand(DcPlaybackAction.PAUSE)
            }

            "togglePlay" -> {
                DcPlaybackCommand(if (local?.playing == true) DcPlaybackAction.PAUSE else DcPlaybackAction.PLAY)
            }

            "next" -> {
                DcPlaybackCommand(DcPlaybackAction.NEXT)
            }

            "previous" -> {
                DcPlaybackCommand(DcPlaybackAction.PREVIOUS)
            }

            "seek" -> {
                DcPlaybackCommand(DcPlaybackAction.SEEK, positionMs = action.long("positionMs") ?: return null)
            }

            "setVolume" -> {
                val volume = action.float("volume") ?: return null
                val muted = action.boolean("muted") == true
                DcPlaybackCommand(DcPlaybackAction.VOLUME, volume = if (muted) 0f else volume.coerceIn(0f, 1f))
            }

            "stepVolume" -> {
                val delta = action.float("delta") ?: return null
                DcPlaybackCommand(DcPlaybackAction.VOLUME, volume = ((local?.volume ?: 1f) + delta).coerceIn(0f, 1f))
            }

            "setShuffle" -> {
                DcPlaybackCommand(DcPlaybackAction.SHUFFLE, enabled = action.boolean("enabled") ?: return null)
            }

            "setRepeat" -> {
                DcPlaybackCommand(DcPlaybackAction.REPEAT, repeatMode = repeatOf(action.string("mode")) ?: return null)
            }

            "jumpTo" -> {
                val index = action.int("index") ?: return null
                val items = local?.queue?.displayedItems ?: return null
                val trackId = action.string("trackId")
                if (index !in items.indices || (trackId != null && items[index].id != trackId)) return null
                DcPlaybackCommand(DcPlaybackAction.SELECT, index = index)
            }

            "playTracks" -> {
                val songs = songsFor(octo, action.ids("trackIds"), emptyList())
                if (songs.isEmpty()) return null
                DcPlaybackCommand(
                    DcPlaybackAction.REPLACE_QUEUE,
                    songs = songs,
                    index = (action.int("startIndex") ?: 0).coerceIn(songs.indices),
                    positionMs = action.long("positionMs") ?: 0L,
                    enabled = action.boolean("shuffle"),
                    startPlaying = true,
                )
            }

            "playNext", "addToQueue" -> {
                val songs = songsFor(octo, action.ids("trackIds"), emptyList())
                if (songs.isEmpty()) return null
                DcPlaybackCommand(
                    if (action.string("type") ==
                        "playNext"
                    ) {
                        DcPlaybackAction.PLAY_NEXT
                    } else {
                        DcPlaybackAction.ADD
                    },
                    songs = songs,
                )
            }

            "moveQueueItem" -> {
                val from = action.int("fromIndex") ?: return null
                val to = action.int("toIndex") ?: return null
                val size = local?.queue?.displayedItems?.size ?: return null
                if (from !in 0 until size || to !in 0 until size) return null
                DcPlaybackCommand(DcPlaybackAction.MOVE, index = from, toIndex = to)
            }

            "removeQueueItem" -> {
                val index = action.int("index") ?: return null
                val items = local?.queue?.displayedItems ?: return null
                val trackId = action.string("trackId")
                if (index !in items.indices || (trackId != null && items[index].id != trackId)) return null
                DcPlaybackCommand(DcPlaybackAction.REMOVE, index = index)
            }

            "clearUpcoming" -> {
                val queue = local?.queue ?: return null
                val upcoming = (queue.currentIndex + 1 until queue.displayedItems.size).toSet()
                if (upcoming.isEmpty()) return null
                DcPlaybackCommand(DcPlaybackAction.REMOVE, indices = upcoming)
            }

            // Radio stations and sleep timers are not offered, as the capabilities say.
            else -> {
                null
            }
        }
    }

    /**
     * Another device moved its music here. The server waits for this device to say it sounds, so it hears that the
     * move is still starting while the songs are looked up and the first one loads.
     */
    private suspend fun loadTransfer(
        octo: OctoClient,
        event: OctoConnectCommandEvent,
    ) {
        val action = event.action
        val progress =
            scope.launch {
                while (true) {
                    ack(octo, event, progress = true)
                    delay(TRANSFER_PROGRESS_EVERY)
                }
            }
        try {
            val rows =
                action["queueTracks"]?.let { runCatching { json.decodeFromJsonElement<List<OctoQueueRow>>(it) }.getOrNull() }.orEmpty()
            val ids = action.ids("queueTrackIds")
            val songs = songsFor(octo, ids, rows)
            if (songs.isEmpty()) {
                ack(octo, event, ok = false, errorCode = "not_playable")
                return
            }
            val play = action.boolean("play") != false
            externalChange()
            val loaded =
                applied(
                    DcPlaybackCommand(
                        DcPlaybackAction.REPLACE_QUEUE,
                        songs = songs,
                        index = (action.int("startIndex") ?: 0).coerceIn(songs.indices),
                        positionMs = action.long("positionMs") ?: 0L,
                        repeatMode = repeatOf(action.string("repeat")),
                        startPlaying = play,
                    ),
                )
            if (!loaded) {
                ack(octo, event, ok = false, errorCode = "not_playable")
                return
            }
            if (play) {
                // The move is done once this device sounds; give up before the server's own limit.
                val sounding =
                    withTimeoutOrNull(TRANSFER_GIVE_UP) {
                        while (remote.localPlayback()?.let { it.playing && it.ready } != true) delay(TRANSFER_POLL)
                        true
                    } == true
                ack(octo, event, ok = sounding, errorCode = "not_playable".takeUnless { sounding })
            } else {
                ack(octo, event, ok = true)
            }
        } finally {
            progress.cancel()
        }
    }

    private suspend fun ack(
        octo: OctoClient,
        event: OctoConnectCommandEvent,
        ok: Boolean? = null,
        progress: Boolean = false,
        errorCode: String? = null,
    ) {
        val body =
            buildJsonObject {
                put("commandId", event.commandId)
                event.fromDeviceId?.let { put("fromDeviceId", it) }
                if (progress) put("progress", true) else put("ok", ok == true)
                errorCode?.let { put("errorCode", it) }
            }
        try {
            octo.connectCall("octoConnectAck", deviceId, body)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            PlaybackEventLog.error(PlaybackEventKind.SYNC, "OctoConnect", "Answer failed", error)
        }
    }

    // Controlling other devices

    /** Sends [action] to the device [targetDeviceId]; false when the server could not hand it over. */
    suspend fun command(
        targetDeviceId: String,
        action: JsonObject,
    ): Boolean {
        val octo = client ?: return false
        return try {
            val answer =
                octo.connectCall(
                    "octoConnectCommand",
                    deviceId,
                    buildJsonObject {
                        put("targetDeviceId", targetDeviceId)
                        put("commandId", "m${nowMs().toString(16)}-${Random.nextLong().toString(16)}")
                        put("action", action)
                    },
                )
            json.decodeFromJsonElement<OctoConnectCommandReply>(answer).accepted
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            PlaybackEventLog.error(PlaybackEventKind.SYNC, "OctoConnect", "Command failed", error)
            false
        }
    }

    /** Moves the music playing on [fromDeviceId] to [toDeviceId], and waits until it sounds there or the move fails. */
    suspend fun transfer(
        fromDeviceId: String,
        toDeviceId: String,
        play: Boolean,
    ): OctoConnectTransferResult {
        val octo = client ?: return OctoConnectTransferResult(errorCode = "not_connected")
        return try {
            val answer =
                octo.connectCall(
                    "octoConnectTransfer",
                    deviceId,
                    buildJsonObject {
                        put("fromDeviceId", fromDeviceId)
                        put("toDeviceId", toDeviceId)
                        put("play", play)
                    },
                )
            json.decodeFromJsonElement<OctoConnectTransferResult>(answer)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            PlaybackEventLog.error(PlaybackEventKind.SYNC, "OctoConnect", "Move failed", error)
            OctoConnectTransferResult(errorCode = "unreachable")
        }
    }

    /** Where [device] is in its song now, from its last report. */
    fun positionOf(device: OctoConnectDevice): Long {
        if (!device.playing || device.buffering) return device.positionMs
        val elapsed = (serverNowMs() - device.updatedAtServerMs).coerceAtLeast(0L)
        val position = device.positionMs + (elapsed * device.playbackRate).toLong()
        val duration = device.current?.durationMs ?: 0L
        return if (duration > 0) position.coerceAtMost(duration) else position
    }

    /**
     * Songs for [ids], in order. The rows a device sent are shown as they are; the songs Metrolist has not seen are
     * looked up on the Octo server, a few at a time, and an id it cannot find is left out.
     */
    suspend fun songsFor(
        octo: OctoClient,
        ids: List<String>,
        rows: List<OctoQueueRow>,
    ): List<SongItem> {
        val rowById = rows.filter { it.trackId != null }.associateBy { it.trackId!! }
        return coroutineScope {
            ids
                .map { id ->
                    async {
                        songCacheLock.withLock { songCache[id] }
                            ?: lookups
                                .withPermit { runCatching { octo.toSongItem(octo.song(id)) }.getOrNull() }
                                ?.also { song -> songCacheLock.withLock { songCache[id] = song } }
                            ?: rowById[id]?.let { octo.songOf(it) }
                    }
                }.awaitAll()
                .filterNotNull()
        }
    }

    private class ConnectRevoked : Exception()

    companion object {
        private val REPORT_TICK = 1.seconds
        private val RECONNECT_MIN = 2.seconds
        private val RECONNECT_MAX = 1.minutes
        private val EXTENSION_RECHECK = 10.minutes
        private val TRANSFER_PROGRESS_EVERY = 3.seconds
        private val TRANSFER_POLL = 250.milliseconds

        // Octo waits 30 s for a move to start; this device gives up a moment before.
        private val TRANSFER_GIVE_UP = 28.seconds
        private const val PLAYING_HEARTBEAT_MS = 10_000
        private const val PAUSED_HEARTBEAT_MS = 60_000
        private const val POSITION_DRIFT_MS = 2_500L
        private const val EXTERNAL_START_GRACE_MS = 3_000L
        private const val QUEUE_IDS_MAX = 400
        private const val QUEUE_TRACKS_MAX = 40
        private const val SONG_LOOKUPS = 6
    }
}

private val SongItem.isLocalSong: Boolean get() = isLocal || id.startsWith("local_")

private val SongItem.kind: OctoTrackKind
    get() =
        when {
            isLocalSong -> OctoTrackKind.LOCAL
            isOnline -> OctoTrackKind.OUTSIDE
            else -> OctoTrackKind.LIBRARY
        }

/** The cover id inside one of this server's artwork addresses. */
private fun OctoClient.coverArtIdOf(thumbnail: String?): String? {
    val address = thumbnail ?: return null
    if (!address.startsWith(baseUrl.trimEnd('/') + "/rest/getCoverArt")) return null
    return runCatching { Url(address).parameters["id"] }.getOrNull()
}

internal fun OctoClient.songOf(row: OctoQueueRow): SongItem? {
    val id = row.trackId ?: return null
    return SongItem(
        id = id,
        title = row.title,
        thumbnail = thumbnail(row.coverArtId),
        artists =
            row.artist
                .takeIf(String::isNotBlank)
                ?.let { listOf(ArtistTiny(null, it)) }
                .orEmpty(),
        album = row.album.takeIf(String::isNotBlank)?.let { AlbumTiny(null, it) },
        duration = (row.durationMs / 1_000L).takeIf { it > 0 },
        isOnline = row.kind == OctoTrackKind.OUTSIDE,
    )
}

private fun platformOf(deviceType: String): String =
    when (DeviceConnectDeviceType.fromWireName(deviceType)) {
        DeviceConnectDeviceType.ANDROID_PHONE, DeviceConnectDeviceType.ANDROID_AUTO, DeviceConnectDeviceType.WEAR_OS -> "android"
        DeviceConnectDeviceType.IOS -> "ios"
        else -> "desktop"
    }

private fun repeatOf(mode: String?): DcRepeatMode? =
    when (mode) {
        "off" -> DcRepeatMode.OFF
        "all" -> DcRepeatMode.ALL
        "one" -> DcRepeatMode.ONE
        else -> null
    }

private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? = (get(key) as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? = (get(key) as? JsonPrimitive)?.longOrNull

private fun JsonObject.float(key: String): Float? = (get(key) as? JsonPrimitive)?.floatOrNull

private fun JsonObject.boolean(key: String): Boolean? = (get(key) as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.ids(key: String): List<String> =
    runCatching { get(key)?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf(String::isNotBlank) } }.getOrNull().orEmpty()
