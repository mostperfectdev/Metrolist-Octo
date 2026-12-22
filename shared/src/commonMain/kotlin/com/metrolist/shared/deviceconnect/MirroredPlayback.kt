/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.deviceconnect

import kotlin.math.abs
import kotlin.random.Random
import kotlin.time.TimeSource

/**
 * The Device Connect side of a player that runs outside Metrolist, such as a Music Assistant speaker or another Octo
 * Connect device: what the local controller was last told, and what it is told when the player reports something else.
 */
internal class MirroredPlayback(
    private val positionToleranceMs: Long,
    private val deliver: (DcSyncMessage) -> Unit,
) {
    private val origin = TimeSource.Monotonic.markNow()

    var snapshot: DcPlaybackSnapshot? = null
        private set
    var sessionId: String? = null
        private set
    var attached = false
        private set

    fun clockMs(): Long = origin.elapsedNow().inWholeMilliseconds + 1L

    /** Lets the controller follow the player; it learns what plays from the next [publish]. */
    fun attach() {
        attached = true
        if (sessionId == null) sessionId = newId()
    }

    fun end() {
        attached = false
        sessionId = null
        snapshot = null
    }

    /** Confirms a queue the controller handed over, playing as [playback] until the player reports itself. */
    fun accept(
        handedOver: DcPlaybackSnapshot,
        playback: DcLocalPlaybackState,
    ) {
        attached = true
        sessionId = handedOver.sessionId
        snapshot =
            handedOver.copy(
                revision = handedOver.revision + 1L,
                queueRevision = handedOver.queueRevision + 1L,
                trackRevision = handedOver.trackRevision + 1L,
                queueStateId = newId(),
                anchorTimeMs = clockMs(),
                playback = playback.copy(ready = false, speed = 1f, pitch = null),
            )
        sendState()
    }

    /** Gives [playback] to the controller that asked for it with [requested], and stops following the player. */
    fun handBack(
        requested: String,
        playback: DcLocalPlaybackState,
    ) {
        deliver(
            DcSyncMessage(
                DcSyncMessageType.TRANSFER,
                sessionId = requested,
                snapshot = nextSnapshot(requested, playback.copy(ready = true)),
            ),
        )
        end()
    }

    /** Tells the controller what the player reports, as a full state when the queue or song changed. */
    fun publish(
        observed: DcLocalPlaybackState,
        forceState: Boolean = false,
    ) {
        val current = snapshot
        if (current == null || forceState) {
            snapshot = nextSnapshot(sessionId ?: newId().also { sessionId = it }, observed)
            return sendState()
        }
        val before = current.playback
        val queueChanged = !sameDcQueue(before.queue, observed.queue)
        val trackChanged =
            before.queue.currentIndex != observed.queue.currentIndex ||
                before.queue.displayedItems
                    .getOrNull(before.queue.currentIndex)
                    ?.id !=
                observed.queue.displayedItems
                    .getOrNull(observed.queue.currentIndex)
                    ?.id
        val changed =
            queueChanged || trackChanged || observed.playing != before.playing || observed.volume != before.volume ||
                observed.repeatMode != before.repeatMode || observed.ready != before.ready ||
                observed.durationMs != before.durationMs || abs(observed.positionMs - predictedPosition(current)) > positionToleranceMs
        if (!changed) return
        snapshot =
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

    /** Shows what a command will do at once; the player's next report confirms or corrects it. */
    fun showAhead(
        current: DcPlaybackSnapshot,
        playback: DcLocalPlaybackState,
    ) {
        snapshot = current.copy(revision = current.revision + 1, anchorTimeMs = clockMs(), playback = playback)
        sendUpdate()
    }

    fun predictedPosition(snapshot: DcPlaybackSnapshot): Long {
        val playback = snapshot.playback
        val elapsed = if (playback.playing && playback.ready) clockMs() - snapshot.anchorTimeMs else 0L
        return playback.positionMs + elapsed
    }

    fun sendState() {
        if (!attached) return
        val current = snapshot ?: return
        deliver(
            DcSyncMessage(
                DcSyncMessageType.STATE,
                sessionId = current.sessionId,
                snapshot =
                    current.copy(
                        playback = current.playback.copy(positionMs = predictedPosition(current)),
                        anchorTimeMs = clockMs(),
                    ),
                queueStateId = current.queueStateId,
            ),
        )
    }

    fun error(
        error: DcSyncError,
        sessionId: String? = this.sessionId,
    ) = deliver(DcSyncMessage(DcSyncMessageType.ERROR, sessionId = sessionId, error = error))

    private fun sendUpdate() {
        if (!attached) return
        val current = snapshot ?: return
        val playback = current.playback
        deliver(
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

    private fun nextSnapshot(
        sessionId: String,
        playback: DcLocalPlaybackState,
    ): DcPlaybackSnapshot =
        DcPlaybackSnapshot(
            sessionId = sessionId,
            revision = (snapshot?.revision ?: 0L) + 1L,
            queueRevision = (snapshot?.queueRevision ?: 0L) + 1L,
            trackRevision = (snapshot?.trackRevision ?: 0L) + 1L,
            playback = playback,
            anchorTimeMs = clockMs(),
            queueStateId = newId(),
        )

    private fun newId(): String = "${clockMs()}:${Random.nextLong().toString(16)}"
}
