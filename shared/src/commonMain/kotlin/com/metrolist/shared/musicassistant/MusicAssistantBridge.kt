/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import com.metrolist.shared.deviceconnect.DcLocalPlaybackState
import com.metrolist.shared.deviceconnect.DcPlaybackAction
import com.metrolist.shared.deviceconnect.DcPlaybackCommand
import com.metrolist.shared.deviceconnect.DcPlaybackSnapshot
import com.metrolist.shared.deviceconnect.DcRepeatMode
import com.metrolist.shared.deviceconnect.DcSyncError
import com.metrolist.shared.deviceconnect.DcSyncMessage
import com.metrolist.shared.deviceconnect.DcSyncMessageType
import com.metrolist.shared.deviceconnect.isQueueIndexed
import com.metrolist.shared.deviceconnect.isShareableDeviceConnectState
import com.metrolist.shared.deviceconnect.reduceDcPlayback
import com.metrolist.shared.deviceconnect.sameDcQueue
import com.metrolist.shared.deviceconnect.validDcPlayback
import com.metrolist.shared.model.AlbumTiny
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.thumbnail
import com.metrolist.shared.octo.toSongItem
import com.metrolist.shared.playback.MusicQueueSnapshot
import com.metrolist.shared.youtube.playback.PlaybackEventKind
import com.metrolist.shared.youtube.playback.PlaybackEventLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

private const val PEER_PREFIX = "musicassistant:"

/** The playback peer id under which a Music Assistant player takes part in Device Connect playback. */
fun musicAssistantPeerId(playerId: String): String = PEER_PREFIX + playerId

fun isMusicAssistantPeer(peerId: String): Boolean = peerId.startsWith(PEER_PREFIX)

/**
 * Lets each Music Assistant player act as a Device Connect playback target. The local controller transfers, follows
 * and pulls back playback exactly as it does with another Metrolist device, while Music Assistant holds the queue and
 * plays it from the Octo server through its Subsonic provider. That queue keeps playing after this app closes.
 *
 * The target mirrors Music Assistant's queue: every command becomes Music Assistant commands, and the controller sees
 * the result once Music Assistant reports it. Only the scalar changes are shown ahead of that report.
 */
class MusicAssistantBridge(
    parentScope: CoroutineScope,
    private val deliver: (peerId: String, message: DcSyncMessage) -> Unit,
) {
    private val scope = CoroutineScope(parentScope.coroutineContext + SupervisorJob(parentScope.coroutineContext[Job]))
    private val events = Channel<() -> Unit>(Channel.UNLIMITED)
    private val targets = mutableMapOf<String, Target>()
    private val songCache = mutableMapOf<String, SongItem>()
    private val requestedSongs = mutableSetOf<String>()
    private val lookups = Semaphore(SONG_LOOKUPS)
    private val origin = TimeSource.Monotonic.markNow()

    /** Players to offer as playback targets; empty while Music Assistant is not connected. */
    val players: StateFlow<List<MusicAssistantPlayer>> =
        MusicAssistant.state
            .map { it.selectablePlayers }
            .distinctUntilChanged()
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        MusicAssistant.start()
        scope.launch {
            for (event in events) {
                try {
                    event()
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    PlaybackEventLog.error(PlaybackEventKind.SYNC, "MusicAssistant", "Playback event handling failed", error)
                }
            }
        }
        scope.launch {
            MusicAssistant.queueStates.collect { queues -> post { queues.values.forEach { target(it.id).onQueue(it) } } }
        }
        scope.launch {
            MusicAssistant.state.collect { state ->
                post {
                    state.players.forEach { player -> targets[player.id]?.onPlayer(player) }
                    if (state.status != MusicAssistantStatus.CONNECTED) targets.values.forEach { it.onDisconnected() }
                }
            }
        }
        scope.launch {
            MusicAssistant.events.collect { event ->
                if (event.event == "queue_items_updated") {
                    val id = event.objectId ?: return@collect
                    post { targets[id]?.onItemsChanged() }
                }
            }
        }
    }

    /** Handles a message the local Device Connect controller sends to the Music Assistant peer [peerId]. */
    fun onMessage(
        peerId: String,
        message: DcSyncMessage,
    ): Boolean {
        if (!isMusicAssistantPeer(peerId)) return false
        val playerId = peerId.removePrefix(PEER_PREFIX)
        post { target(playerId).onMessage(message) }
        // Taking playback back needs nothing from the server, so it works while Music Assistant is away.
        return message.type == DcSyncMessageType.PULL || message.type == DcSyncMessageType.RELEASE ||
            MusicAssistant.state.value.status == MusicAssistantStatus.CONNECTED
    }

    fun close() {
        scope.cancel()
        events.close()
    }

    private fun post(event: () -> Unit) {
        events.trySend(event)
    }

    private fun target(playerId: String): Target = targets.getOrPut(playerId) { Target(playerId) }

    private fun clockMs(): Long = origin.elapsedNow().inWholeMilliseconds + 1L

    private fun newId(): String = "${clockMs()}:${Random.nextLong().toString(16)}"

    private fun remember(songs: List<SongItem>) {
        songs.forEach { song -> if (!song.id.startsWith(MA_SONG_PREFIX)) songCache[song.id] = song }
    }

    /** The Octo song for a queue item, or a stand-in built from Music Assistant's metadata for anything else. */
    private fun songFor(
        item: MusicAssistantQueueItem,
        resolve: Boolean = false,
    ): SongItem {
        val octoId = octoSongId(item.media)
        if (octoId != null) {
            songCache[octoId]?.let { return it }
            if (resolve) requestOctoSong(octoId)
        }
        val media = item.media
        val artists =
            media?.get("artists").objects().mapNotNull { artist ->
                artist.string("name")?.takeIf(String::isNotBlank)?.let { ArtistTiny(null, it) }
            }
        val album = (media?.get("album") as? JsonObject)?.string("name")?.takeIf(String::isNotBlank)?.let { AlbumTiny(null, it) }
        return SongItem(
            id = octoId ?: (MA_SONG_PREFIX + (item.uri ?: item.id)),
            title = media?.string("name")?.takeIf(String::isNotBlank) ?: item.name,
            thumbnail = remoteImage(media) ?: octoAlbumCover(media),
            artists = artists,
            album = album,
            duration = (item.durationSeconds ?: media?.double("duration"))?.toLong()?.takeIf { it > 0 },
        )
    }

    // Songs Music Assistant queued from the Octo library that this device has not seen yet are looked up once on Octo,
    // so the queue shows the same artwork and details as everywhere else in the app.
    private fun requestOctoSong(id: String) {
        val octo = OctoSession.client ?: return
        if (!requestedSongs.add(id)) return
        scope.launch {
            val song = lookups.withPermit { runCatching { octo.toSongItem(octo.song(id)) }.getOrNull() } ?: return@launch
            post {
                songCache[id] = song
                targets.values.forEach { it.onSongResolved(id) }
            }
        }
    }

    private inner class Target(
        val playerId: String,
    ) {
        private val peerId = musicAssistantPeerId(playerId)
        private val operations = Mutex()
        private var queue: MusicAssistantQueue? = null
        private var queueReceivedAtMs = 0L
        private var items: List<MusicAssistantQueueItem>? = null
        private var itemsJob: Job? = null
        private var player: MusicAssistantPlayer? = null
        private var canonical: DcPlaybackSnapshot? = null
        private var sessionId: String? = null
        private var attached = false
        private var resolvedJob: Job? = null

        // The controller's queue as it was handed over, which goes back to it if Music Assistant never queued it.
        private var handedOver: DcLocalPlaybackState? = null
        private var rebuilding = 0

        // A paused hand-off cannot place Music Assistant's queue on an item without starting it, so the item and position
        // wait here until the controller presses play.
        private var pendingStart: Pair<Int, Long>? = null

        // Songs past the part of a long queue sent so far; this device adds them while it runs and the queue nears its end.
        private var tail: List<SongItem> = emptyList()
        private var tailAnchorUri: String? = null
        private var toppingUp = false

        fun onPlayer(player: MusicAssistantPlayer) {
            val previous = this.player
            this.player = player
            if (previous?.volume != player.volume) publish()
        }

        fun onQueue(queue: MusicAssistantQueue) {
            val previous = this.queue
            this.queue = queue
            queueReceivedAtMs = clockMs()
            if (previous != null && (previous.itemCount != queue.itemCount || previous.shuffle != queue.shuffle)) onItemsChanged()
            if (queue.isPlaying) pendingStart = null
            publish()
            topUp()
        }

        fun onItemsChanged() {
            if (!attached && tail.isEmpty()) {
                items = null
                return
            }
            loadItems()
        }

        // Songs resolve one by one; each would be a new queue for the controller, so they are shown together.
        fun onSongResolved(id: String) {
            if (items?.any { octoSongId(it.media) == id } != true || resolvedJob?.isActive == true) return
            resolvedJob =
                scope.launch {
                    delay(RESOLVED_PUBLISH_MS.milliseconds)
                    post { publish() }
                }
        }

        fun onDisconnected() {
            items = null
            if (attached) {
                attached = false
                canonical = null
                sessionId = null
            }
        }

        fun onMessage(message: DcSyncMessage) {
            when (message.type) {
                DcSyncMessageType.ATTACH -> {
                    attach(message.auto)
                }

                DcSyncMessageType.TRANSFER -> {
                    message.snapshot?.let(::adopt)
                }

                DcSyncMessageType.PULL -> {
                    message.sessionId?.let(::pull)
                }

                DcSyncMessageType.COMMAND -> {
                    if (attached &&
                        message.sessionId == sessionId
                    ) {
                        message.command?.let { command(it, message.queueRevision) }
                    }
                }

                DcSyncMessageType.RELEASE -> {
                    if (message.sessionId == sessionId) release(message.pause)
                }

                DcSyncMessageType.STATE, DcSyncMessageType.UPDATE, DcSyncMessageType.ERROR -> {
                    Unit
                }
            }
        }

        private fun attach(auto: Boolean) {
            val current = queue
            // Opening the app only follows a speaker that plays from the Octo library, not a radio someone else started.
            if (auto && (current == null || !current.isPlaying || current.currentOctoId == null)) return
            if (current == null) return send(DcSyncMessage(DcSyncMessageType.ERROR, error = DcSyncError.UNAVAILABLE))
            attached = true
            if (sessionId == null) sessionId = newId()
            if (items == null) loadItems() else publish(forceState = true)
        }

        private fun adopt(snapshot: DcPlaybackSnapshot) {
            val playback = snapshot.playback
            if (!validDcPlayback(playback) || !playback.isShareableDeviceConnectState()) {
                return send(DcSyncMessage(DcSyncMessageType.ERROR, error = DcSyncError.INVALID_MESSAGE))
            }
            // The controller keeps its own queue until this speaker confirms; confirming before Music Assistant has
            // the songs left it following an empty speaker when they could not be loaded.
            attached = false
            sessionId = null
            canonical = null
            remember(playback.queue.displayedItems)
            handedOver = playback
            val queue = playback.queue
            rebuild(
                queue.displayedItems,
                queue.currentIndex.coerceAtLeast(0),
                playback.positionMs,
                playback.playing,
                playback.repeatMode,
            ) { failure ->
                if (failure != null) {
                    send(DcSyncMessage(DcSyncMessageType.ERROR, sessionId = snapshot.sessionId, error = DcSyncError.UNAVAILABLE))
                    return@rebuild
                }
                MusicAssistant.reportFailure(null)
                attached = true
                sessionId = snapshot.sessionId
                canonical =
                    snapshot.copy(
                        revision = snapshot.revision + 1L,
                        queueRevision = snapshot.queueRevision + 1L,
                        trackRevision = snapshot.trackRevision + 1L,
                        queueStateId = newId(),
                        anchorTimeMs = clockMs(),
                        playback = playback.copy(volume = player?.volume ?: playback.volume, ready = false, speed = 1f, pitch = null),
                    )
                sendState()
            }
        }

        /**
         * Hands playback back to the controller that asks for it. Any controller that follows this speaker gets an
         * answer, even one whose session this side no longer knows, so it is never left following a speaker it
         * cannot leave. Without songs in Music Assistant's queue, the queue this speaker was handed comes back.
         */
        private fun pull(requested: String) {
            val current = canonical
            val playback =
                mirrored()?.takeIf { it.queue.displayedItems.isNotEmpty() }?.copy(positionMs = position())
                    ?: current?.playback?.takeIf { it.queue.displayedItems.isNotEmpty() }?.copy(positionMs = predictedPosition(current))
                    ?: handedOver
                    ?: DcLocalPlaybackState()
            val handoff =
                DcPlaybackSnapshot(
                    sessionId = requested,
                    revision = (current?.revision ?: 0L) + 1L,
                    queueRevision = (current?.queueRevision ?: 0L) + 1L,
                    trackRevision = (current?.trackRevision ?: 0L) + 1L,
                    playback = playback.copy(ready = true),
                    anchorTimeMs = clockMs(),
                    queueStateId = newId(),
                )
            send(DcSyncMessage(DcSyncMessageType.TRANSFER, sessionId = requested, snapshot = handoff))
            val wasPlaying = queue?.isPlaying == true
            end()
            handedOver = null
            if (wasPlaying) operate { MusicAssistant.command("player_queues/pause", queueArgs()) }
        }

        private fun release(pause: Boolean) {
            end()
            // A controller that closes leaves the speakers playing; only a hand-off to another device pauses them.
            if (pause) operate { MusicAssistant.command("player_queues/pause", queueArgs()) }
        }

        private fun end() {
            attached = false
            sessionId = null
            canonical = null
            if (tail.isEmpty()) items = null
        }

        private fun command(
            command: DcPlaybackCommand,
            queueRevision: Long,
        ) {
            val current = canonical ?: return error(DcSyncError.UNAVAILABLE)
            if ((command.isQueueIndexed() && queueRevision != current.queueRevision) ||
                (command.expectedTrackRevision != null && command.expectedTrackRevision != current.trackRevision)
            ) {
                error(DcSyncError.STALE_QUEUE)
                return sendState()
            }
            val base = current.playback.copy(positionMs = position())
            val change = reduceDcPlayback(base, command) ?: return error(DcSyncError.INVALID_MESSAGE)
            if (!change.playback.isShareableDeviceConnectState()) return error(DcSyncError.UNSHAREABLE_QUEUE)
            remember(command.songs)
            // Indices map straight onto Music Assistant's items only while the controller shows its queue as reported.
            val ids =
                items
                    ?.takeIf { loaded ->
                        loaded.map { songFor(it).id } ==
                            current.playback.queue.displayedItems
                                .map { it.id }
                    }?.map { it.id }
                    .orEmpty()
            val queueArgs = queueArgs()
            when (command.action) {
                DcPlaybackAction.SPEED, DcPlaybackAction.PITCH -> {
                    return error(DcSyncError.NOT_ALLOWED)
                }

                DcPlaybackAction.PLAY -> {
                    val start = pendingStart
                    pendingStart = null
                    operate {
                        if (start == null) {
                            MusicAssistant.command("player_queues/play", queueArgs)
                        } else {
                            playIndex(start.first, start.second)
                        }
                    }
                }

                DcPlaybackAction.PAUSE -> {
                    operate { MusicAssistant.command("player_queues/pause", queueArgs) }
                }

                DcPlaybackAction.SEEK -> {
                    val start = pendingStart
                    if (start != null) {
                        pendingStart = start.first to change.playback.positionMs
                    } else {
                        val playing = base.playing
                        operate {
                            MusicAssistant.command(
                                "player_queues/seek",
                                queueArgs.with("position", (change.playback.positionMs / 1_000L).toInt()),
                            )
                            // Music Assistant starts a paused queue when it seeks.
                            if (!playing) MusicAssistant.command("player_queues/pause", queueArgs)
                        }
                    }
                }

                DcPlaybackAction.NEXT, DcPlaybackAction.PREVIOUS -> {
                    pendingStart = null
                    val restart = command.action == DcPlaybackAction.PREVIOUS && base.positionMs > PREVIOUS_RESTART_MS
                    operate {
                        when {
                            restart -> MusicAssistant.command("player_queues/seek", queueArgs.with("position", 0))
                            command.action == DcPlaybackAction.NEXT -> MusicAssistant.command("player_queues/next", queueArgs)
                            else -> MusicAssistant.command("player_queues/previous", queueArgs)
                        }
                        if (command.startPlaying == false) MusicAssistant.command("player_queues/pause", queueArgs)
                    }
                }

                DcPlaybackAction.VOLUME -> {
                    val level = (change.playback.volume * 100).roundToInt().coerceIn(0, 100)
                    val group = player?.isGroup == true
                    operate {
                        MusicAssistant.command(
                            if (group) "players/cmd/group_volume" else "players/cmd/volume_set",
                            buildJsonObject {
                                put("player_id", playerId)
                                put("volume_level", level)
                            },
                        )
                    }
                }

                DcPlaybackAction.REPEAT -> {
                    val mode =
                        when (change.playback.repeatMode) {
                            DcRepeatMode.OFF -> "off"
                            DcRepeatMode.ONE -> "one"
                            DcRepeatMode.ALL -> "all"
                        }
                    operate { MusicAssistant.command("player_queues/repeat", queueArgs.with("repeat_mode", mode)) }
                }

                DcPlaybackAction.SHUFFLE -> {
                    val enabled = command.enabled ?: !(queue?.shuffle ?: false)
                    operate { MusicAssistant.command("player_queues/shuffle", queueArgs.with("shuffle_enabled", enabled)) }
                }

                DcPlaybackAction.ADD, DcPlaybackAction.PLAY_NEXT -> {
                    val present =
                        current.playback.queue.displayedItems
                            .mapTo(mutableSetOf()) { it.id }
                    val songs = if (command.preventDuplicates) command.songs.filterNot { it.id in present } else command.songs
                    if (songs.isNotEmpty()) {
                        val option = if (command.action == DcPlaybackAction.ADD) "add" else "next"
                        operate { playMedia(songs, option) }
                    }
                }

                DcPlaybackAction.CLEAR -> {
                    tail = emptyList()
                    pendingStart = null
                    operate { MusicAssistant.command("player_queues/clear", queueArgs) }
                }

                DcPlaybackAction.SELECT -> {
                    val index = command.index
                    if (command.toIndex < 0 && !command.promoteSuggestion && index in ids.indices) {
                        pendingStart = null
                        operate {
                            playIndex(index, command.positionMs)
                            if (command.startPlaying == false) MusicAssistant.command("player_queues/pause", queueArgs)
                        }
                    } else {
                        sync(change.playback, change.trackChanged)
                    }
                }

                DcPlaybackAction.REMOVE -> {
                    val indices = command.indices.ifEmpty { setOf(command.index) }
                    val removesCurrent = current.playback.queue.currentIndex in indices
                    if (!removesCurrent && indices.all { it in ids.indices }) {
                        val removed = indices.sortedDescending().map(ids::get)
                        operate {
                            removed.forEach {
                                MusicAssistant.command(
                                    "player_queues/delete_item",
                                    queueArgs.with("item_id_or_index", it),
                                )
                            }
                        }
                    } else {
                        sync(change.playback, change.trackChanged)
                    }
                }

                DcPlaybackAction.MOVE -> {
                    if (command.songs.isEmpty() && command.index in ids.indices && command.toIndex in ids.indices) {
                        val itemId = ids[command.index]
                        val shift = command.toIndex - command.index
                        operate {
                            MusicAssistant.command(
                                "player_queues/move_item",
                                queueArgs.with("queue_item_id", itemId).with("pos_shift", shift),
                            )
                        }
                    } else {
                        sync(change.playback, change.trackChanged)
                    }
                }

                DcPlaybackAction.REPLACE_QUEUE -> {
                    val queue = change.playback.queue
                    val repeat = command.repeatMode
                    rebuild(
                        queue.displayedItems,
                        queue.currentIndex.coerceAtLeast(0),
                        change.playback.positionMs,
                        change.playback.playing,
                        repeat,
                    )
                }

                DcPlaybackAction.REORDER, DcPlaybackAction.RESTORE_QUEUE, DcPlaybackAction.REPLACE_CURRENT -> {
                    sync(change.playback, change.trackChanged)
                }
            }
            // Show play, pause, seek, volume and repeat at once; Music Assistant's report confirms or corrects them.
            if (command.action in OPTIMISTIC_ACTIONS) {
                canonical =
                    current.copy(
                        revision = current.revision + 1,
                        anchorTimeMs = clockMs(),
                        playback =
                            current.playback.copy(
                                playing = change.playback.playing,
                                positionMs = change.playback.positionMs,
                                volume = change.playback.volume,
                                repeatMode = change.playback.repeatMode,
                            ),
                    )
                sendUpdate()
            }
        }

        /**
         * Brings Music Assistant's queue to [desired]. With the same song still playing, only the songs after it are
         * replaced so playback does not restart; any other change reloads the queue at the selected song.
         */
        private fun sync(
            desired: DcLocalPlaybackState,
            trackChanged: Boolean,
        ) {
            val queue = desired.queue
            val index = queue.currentIndex
            if (queue.displayedItems.isEmpty()) {
                operate { MusicAssistant.command("player_queues/clear", queueArgs()) }
                return
            }
            if (trackChanged || index < 0) {
                rebuild(queue.displayedItems, index.coerceAtLeast(0), desired.positionMs, desired.playing, null)
                return
            }
            val upcoming = queue.displayedItems.drop(index + 1)
            val currentIds = items.orEmpty().map { it.id }
            val currentIndex = this.queue?.currentIndex ?: -1
            operate {
                if (upcoming.isEmpty()) {
                    currentIds.drop(currentIndex + 1).asReversed().forEach {
                        MusicAssistant.command("player_queues/delete_item", queueArgs().with("item_id_or_index", it))
                    }
                } else {
                    playMedia(upcoming.take(AHEAD_LIMIT), "replace_next")
                }
            }
            tail = upcoming.drop(AHEAD_LIMIT)
            tailAnchorUri = upcoming.take(AHEAD_LIMIT).lastOrNull()?.let(::uriFor)
        }

        /**
         * Replaces Music Assistant's queue with [songs] from [index] on. The selected song is queued and started first so
         * audio begins at once; the following songs are added behind it in batches. Songs before [index] stay on this
         * device, because Music Assistant cannot insert them before the playing song.
         */
        private fun rebuild(
            songs: List<SongItem>,
            index: Int,
            positionMs: Long,
            playing: Boolean,
            repeat: DcRepeatMode?,
            onQueued: ((Throwable?) -> Unit)? = null,
        ) {
            val upcoming = songs.drop(index)
            if (upcoming.isEmpty()) {
                operate { MusicAssistant.command("player_queues/clear", queueArgs()) }
                return
            }
            val sent = upcoming.take(AHEAD_LIMIT + 1)
            tail = upcoming.drop(sent.size)
            tailAnchorUri = sent.last().let(::uriFor)
            pendingStart = if (playing) null else 0 to positionMs
            rebuilding++
            val queueArgs = queueArgs()
            operate(onDone = {
                rebuilding--
                loadItems()
            }) {
                try {
                    if (queue?.shuffle == true) MusicAssistant.command("player_queues/shuffle", queueArgs.with("shuffle_enabled", false))
                    repeat?.let { MusicAssistant.command("player_queues/repeat", queueArgs.with("repeat_mode", it.name.lowercase())) }
                    MusicAssistant.command("player_queues/clear", queueArgs)
                    playMedia(sent.take(1), "add")
                    // Older servers skip a song they cannot load without an error, which leaves the queue empty.
                    if (MusicAssistant.command("player_queues/items", queueArgs.with("limit", 1)).objects().isEmpty()) {
                        throw MusicAssistantSongsUnavailableException()
                    }
                } catch (failure: Exception) {
                    if (failure !is CancellationException) post { onQueued?.invoke(failure) }
                    throw failure
                }
                post { onQueued?.invoke(null) }
                if (playing) playIndex(0, positionMs)
                sent.drop(1).chunked(ADD_BATCH).forEach { batch -> playMedia(batch, "add") }
            }
        }

        private fun topUp() {
            val current = queue ?: return
            val loaded = items ?: return
            if (tail.isEmpty() || toppingUp || rebuilding > 0) return
            // Someone replaced the queue in Music Assistant; the rest of this device's queue no longer belongs there.
            if (loaded.lastOrNull()?.uri != tailAnchorUri) {
                tail = emptyList()
                return
            }
            val remaining = loaded.size - ((current.currentIndex ?: 0) + 1)
            if (remaining > TOP_UP_THRESHOLD) return
            val batch = tail.take(ADD_BATCH)
            tail = tail.drop(batch.size)
            tailAnchorUri = uriFor(batch.last())
            toppingUp = true
            operate(onDone = { toppingUp = false }) { playMedia(batch, "add") }
        }

        private fun loadItems() {
            itemsJob?.cancel()
            itemsJob =
                scope.launch {
                    delay(ITEMS_DEBOUNCE_MS.milliseconds)
                    val loaded =
                        try {
                            MusicAssistant.queueItems(playerId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            PlaybackEventLog.error(PlaybackEventKind.SYNC, "MusicAssistant", "Queue items failed to load", failure)
                            post { if (attached && canonical == null) error(DcSyncError.UNAVAILABLE) }
                            return@launch
                        }
                    post {
                        items = loaded
                        publish(forceState = canonical == null)
                        topUp()
                    }
                }
        }

        /** Sends Music Assistant's current queue to the controller, as a full state when the queue or song changed. */
        private fun publish(forceState: Boolean = false) {
            if (!attached || rebuilding > 0) return
            val observed = mirrored() ?: return
            val current = canonical
            if (current == null || forceState) {
                canonical = snapshotOf(observed, current)
                sendState()
                return
            }
            val queueChanged = !sameDcQueue(current.playback.queue, observed.queue)
            val trackChanged =
                current.playback.queue.currentIndex != observed.queue.currentIndex ||
                    current.playback.queue.displayedItems
                        .getOrNull(current.playback.queue.currentIndex)
                        ?.id !=
                    observed.queue.displayedItems
                        .getOrNull(observed.queue.currentIndex)
                        ?.id
            val predicted = predictedPosition(current)
            val changed =
                queueChanged || trackChanged || observed.playing != current.playback.playing ||
                    observed.volume != current.playback.volume || observed.repeatMode != current.playback.repeatMode ||
                    observed.ready != current.playback.ready || observed.durationMs != current.playback.durationMs ||
                    abs(observed.positionMs - predicted) > POSITION_TOLERANCE_MS
            if (!changed) return
            canonical =
                current.copy(
                    revision = current.revision + 1,
                    queueRevision = current.queueRevision + if (queueChanged) 1 else 0,
                    trackRevision = current.trackRevision + if (trackChanged) 1 else 0,
                    queueStateId = if (queueChanged) newId() else current.queueStateId,
                    anchorTimeMs = clockMs(),
                    playback = observed,
                )
            if (queueChanged || trackChanged) sendState() else sendUpdate()
        }

        private fun snapshotOf(
            playback: DcLocalPlaybackState,
            previous: DcPlaybackSnapshot? = canonical,
        ): DcPlaybackSnapshot =
            DcPlaybackSnapshot(
                sessionId = sessionId ?: newId().also { sessionId = it },
                revision = (previous?.revision ?: 0L) + 1L,
                queueRevision = (previous?.queueRevision ?: 0L) + 1L,
                trackRevision = (previous?.trackRevision ?: 0L) + 1L,
                playback = playback,
                anchorTimeMs = clockMs(),
                queueStateId = newId(),
            )

        private fun mirrored(): DcLocalPlaybackState? {
            val queue = queue ?: return null
            val loaded = items ?: return null
            val start = pendingStart?.takeIf { !queue.isPlaying }
            val index =
                start?.first?.takeIf { it in loaded.indices }
                    ?: loaded.indexOfFirst { it.id == queue.currentItemId }.takeIf { it >= 0 }
                    ?: queue.currentIndex?.takeIf { it in loaded.indices }
                    ?: if (loaded.isEmpty()) -1 else 0
            // Only the songs around the playing one are looked up on Octo; the rest follow as playback reaches them.
            val resolved = (index - RESOLVE_BEHIND)..(index + RESOLVE_AHEAD)
            val songs = loaded.mapIndexed { position, item -> songFor(item, resolve = position in resolved) }
            val durationMs =
                ((queue.currentDurationSeconds ?: loaded.getOrNull(index)?.durationSeconds ?: 0.0) * 1_000).toLong().coerceAtLeast(0L)
            return DcLocalPlaybackState(
                queue =
                    MusicQueueSnapshot(
                        displayedItems = songs,
                        originalItems = songs,
                        currentIndex = index,
                        isShuffled = queue.shuffle,
                        originalIndices = songs.indices.toList(),
                    ),
                repeatMode =
                    when (queue.repeat) {
                        "one" -> DcRepeatMode.ONE
                        "all" -> DcRepeatMode.ALL
                        else -> DcRepeatMode.OFF
                    },
                playing = queue.isPlaying && index >= 0,
                positionMs = start?.second ?: position(),
                durationMs = durationMs,
                volume = player?.volume ?: canonical?.playback?.volume ?: 1f,
                ready = true,
                finite = true,
            )
        }

        private fun position(): Long {
            val queue = queue ?: return 0L
            val elapsed = if (queue.isPlaying) (clockMs() - queueReceivedAtMs) * queue.speed else 0.0
            return ((queue.elapsedSeconds * 1_000) + elapsed).toLong().coerceAtLeast(0L)
        }

        private fun predictedPosition(snapshot: DcPlaybackSnapshot): Long {
            val playback = snapshot.playback
            val elapsed = if (playback.playing) clockMs() - snapshot.anchorTimeMs else 0L
            return playback.positionMs + elapsed
        }

        private fun sendState() {
            if (!attached) return
            val current = canonical ?: return
            val snapshot = current.copy(playback = current.playback.copy(positionMs = predictedPosition(current)), anchorTimeMs = clockMs())
            send(
                DcSyncMessage(
                    DcSyncMessageType.STATE,
                    sessionId = current.sessionId,
                    snapshot = snapshot,
                    queueStateId = current.queueStateId,
                ),
            )
        }

        private fun sendUpdate() {
            if (!attached) return
            val current = canonical ?: return
            val playback = current.playback
            send(
                DcSyncMessage(
                    DcSyncMessageType.UPDATE,
                    sessionId = current.sessionId,
                    revision = current.revision,
                    queueRevision = current.queueRevision,
                    trackRevision = current.trackRevision,
                    index = playback.queue.currentIndex,
                    positionMs = predictedPosition(current),
                    durationMs = playback.durationMs,
                    playing = playback.playing,
                    speed = playback.speed,
                    volume = playback.volume,
                    repeatMode = playback.repeatMode,
                    ready = playback.ready,
                    queueStateId = current.queueStateId,
                ),
            )
        }

        private fun error(error: DcSyncError) = send(DcSyncMessage(DcSyncMessageType.ERROR, sessionId = sessionId, error = error))

        private fun send(message: DcSyncMessage) = deliver(peerId, message)

        private fun queueArgs(): JsonObject = buildJsonObject { put("queue_id", playerId) }

        private suspend fun playIndex(
            index: Int,
            positionMs: Long,
        ) {
            MusicAssistant.command(
                "player_queues/play_index",
                queueArgs().with("index", index).with("seek_position", (positionMs / 1_000L).toInt()),
            )
        }

        private suspend fun playMedia(
            songs: List<SongItem>,
            option: String,
        ) {
            if (songs.isEmpty()) return
            MusicAssistant.command(
                "player_queues/play_media",
                buildJsonObject {
                    put("queue_id", playerId)
                    put("media", JsonArray(songs.map { JsonPrimitive(uriFor(it)) }))
                    put("option", option)
                },
            )
        }

        /** Runs Music Assistant commands one batch at a time; a failure is reported to the controller. */
        private fun operate(
            onDone: () -> Unit = {},
            block: suspend () -> Unit,
        ) {
            scope.launch {
                try {
                    operations.withLock { block() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    PlaybackEventLog.error(PlaybackEventKind.SYNC, "MusicAssistant", "Music Assistant command failed", failure)
                    MusicAssistant.reportFailure(failure)
                    post { if (attached) error(DcSyncError.UNAVAILABLE) }
                } finally {
                    post {
                        onDone()
                        publish()
                    }
                }
            }
        }
    }

    private companion object {
        const val MA_SONG_PREFIX = "ma:"
        const val AHEAD_LIMIT = 150
        const val ADD_BATCH = 50
        const val TOP_UP_THRESHOLD = 20
        const val ITEMS_DEBOUNCE_MS = 250L
        const val POSITION_TOLERANCE_MS = 1_500L
        const val PREVIOUS_RESTART_MS = 3_000L
        const val SONG_LOOKUPS = 4
        const val RESOLVE_BEHIND = 2
        const val RESOLVE_AHEAD = 30
        const val RESOLVED_PUBLISH_MS = 500L
        val OPTIMISTIC_ACTIONS =
            setOf(DcPlaybackAction.PLAY, DcPlaybackAction.PAUSE, DcPlaybackAction.SEEK, DcPlaybackAction.VOLUME, DcPlaybackAction.REPEAT)
    }
}

/** Music Assistant's URI for a song: its Subsonic provider's track, or the URI the song came from in Music Assistant. */
private fun uriFor(song: SongItem): String =
    if (song.id.startsWith("ma:")) song.id.removePrefix("ma:") else "$SUBSONIC_DOMAIN://track/${song.id}"

/** The Subsonic song id of a Music Assistant media item that comes from the Octo server, or null for anything else. */
internal fun octoSongId(media: JsonObject?): String? {
    media ?: return null
    media["provider_mappings"].objects().firstOrNull { it.string("provider_domain") == SUBSONIC_DOMAIN }?.let { mapping ->
        return mapping.string("item_id")
    }
    val provider = media.string("provider")
    if (provider == SUBSONIC_DOMAIN || provider?.startsWith("$SUBSONIC_DOMAIN--") == true) return media.string("item_id")
    return null
}

/** The Octo cover of the album a Music Assistant track comes from, when Music Assistant got it from Octo. */
private fun octoAlbumCover(media: JsonObject?): String? {
    val album = media?.get("album") as? JsonObject ?: return null
    val provider = album.string("provider") ?: return null
    if (provider != SUBSONIC_DOMAIN && !provider.startsWith("$SUBSONIC_DOMAIN--")) return null
    return OctoSession.client?.thumbnail(album.string("item_id"))
}

private fun remoteImage(media: JsonObject?): String? {
    val images = (media?.get("metadata") as? JsonObject)?.get("images").objects() + listOfNotNull(media?.get("image") as? JsonObject)
    return images
        .firstOrNull { it.boolean("remotely_accessible") == true && it.string("path")?.startsWith("http") == true }
        ?.string("path")
}

private fun JsonObject.with(
    key: String,
    value: String,
): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))

private fun JsonObject.with(
    key: String,
    value: Int,
): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))

private fun JsonObject.with(
    key: String,
    value: Boolean,
): JsonObject = JsonObject(this + (key to JsonPrimitive(value)))
