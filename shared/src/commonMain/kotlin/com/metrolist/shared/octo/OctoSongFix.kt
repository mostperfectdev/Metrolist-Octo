/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.model.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

// How often a running fix is read, and for how many reads it is followed, as in octo-player.
private const val POLL_MS = 1_200L
private const val MAX_POLLS = 250

private const val ACTION_REPLACE = "replace"
private const val ACTION_PUT_BACK = "putBack"
private const val ACTION_REQUEST_FIX = "requestFix"
private const val ORIGIN_LIBRARY = "library"
private const val RELOAD_KEEP_POSITION = "keepPosition"
private const val RELOAD_RESTART = "restart"

/** What the listener says is wrong with a song's audio; Octo looks for a copy without that fault. */
enum class OctoFixIssue(
    val wire: String,
) {
    Instrumental("instrumental"),
    WrongVersion("wrongVersion"),
    QualityGlitch("qualityGlitch"),
}

/** Which wrong version a song plays, when that is the fault. */
enum class OctoWrongVersion(
    val wire: String,
) {
    Clean("clean"),
    LiveOrAcoustic("liveOrAcoustic"),
    RemixOrSpeed("remixOrSpeed"),
    DifferentSong("differentSong"),
}

/** The Fix this song sheet, for the one song it is open on. */
sealed interface OctoSongFixSheet {
    val song: SongItem

    data class Loading(
        override val song: SongItem,
    ) : OctoSongFixSheet

    data class LoadFailed(
        override val song: SongItem,
        val message: String?,
    ) : OctoSongFixSheet

    /** Nothing this account may change on the song, such as a song Octo plays from where it found it. */
    data class Unavailable(
        override val song: SongItem,
    ) : OctoSongFixSheet

    data class Choosing(
        override val song: SongItem,
        val options: OctoSongFixOptions,
        val issue: OctoFixIssue? = null,
        val mismatch: OctoWrongVersion? = null,
        val note: String = "",
        val submitting: Boolean = false,
        // A start the server refused or could not be reached for, with its reason when it gave one.
        val failed: Boolean = false,
        val message: String? = null,
    ) : OctoSongFixSheet {
        val putBack: OctoSongFixPutBack? get() = options.putBack?.takeIf { it.available }

        // Without the right to replace, a family member asks the owner instead.
        val requestsFix: Boolean get() = !options.canReplace && options.canRequestFix

        val canSubmit: Boolean get() = !submitting && issue != null && (options.canReplace || options.canRequestFix)
    }

    data class Working(
        override val song: SongItem,
        val status: OctoSongFixStatus,
        val connectionLost: Boolean = false,
    ) : OctoSongFixSheet

    data class RequestSent(
        override val song: SongItem,
    ) : OctoSongFixSheet

    data class NotFound(
        override val song: SongItem,
        val options: OctoSongFixOptions,
    ) : OctoSongFixSheet

    data class Failed(
        override val song: SongItem,
        val options: OctoSongFixOptions,
        val detail: String?,
    ) : OctoSongFixSheet
}

/** What the listener is told once a fix ends while the sheet is closed, or ends with a swap. */
sealed interface OctoSongFixNotice {
    val song: SongItem

    data class Replaced(
        override val song: SongItem,
        val canPutBack: Boolean,
    ) : OctoSongFixNotice

    data class PutBack(
        override val song: SongItem,
    ) : OctoSongFixNotice

    data class Failed(
        override val song: SongItem,
    ) : OctoSongFixNotice
}

/**
 * A song whose file the server swapped. Saved copies of it are stale; a player playing it reloads it when
 * [reload] is set, from where it was when [keepPosition] is set.
 */
data class OctoSongFixed(
    val songId: String,
    val reload: Boolean,
    val keepPosition: Boolean,
)

/**
 * Fix this song (octoSongFix): the listener says what is wrong with a library song, Octo finds and swaps in a better
 * copy, and the copy from before can be put back. A fix runs on the server, so it is followed after the sheet closes.
 */
object OctoSongFix {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutableSheet = MutableStateFlow<OctoSongFixSheet?>(null)
    private val mutableNotices = MutableSharedFlow<OctoSongFixNotice>(extraBufferCapacity = 8)
    private val mutableFixed = MutableSharedFlow<OctoSongFixed>(extraBufferCapacity = 8)
    private val followers = MutableStateFlow<Map<String, Job>>(emptyMap())
    private var loader: Job? = null
    private var supported: Pair<OctoClient, Boolean>? = null

    val sheet: StateFlow<OctoSongFixSheet?> = mutableSheet.asStateFlow()
    val notices: SharedFlow<OctoSongFixNotice> = mutableNotices.asSharedFlow()
    val fixed: SharedFlow<OctoSongFixed> = mutableFixed.asSharedFlow()

    /** Whether the server offers Fix this song, read once for each server. */
    suspend fun isSupported(octo: OctoClient): Boolean {
        supported?.let { (client, value) -> if (client === octo) return value }
        return (OCTO_SONG_FIX in octo.extensions().map { it.name }).also { supported = octo to it }
    }

    /** Only library songs: one Octo found online has no file of its own to replace. */
    fun offers(song: SongItem): Boolean = !song.isOnline && !song.isLocal && song.podcastId == null

    fun open(song: SongItem) {
        loader?.cancel()
        mutableSheet.value = OctoSongFixSheet.Loading(song)
        loader = scope.launch { load(song) }
    }

    fun retry() {
        val current = mutableSheet.value as? OctoSongFixSheet.LoadFailed ?: return
        open(current.song)
    }

    /** Back from a fix that found nothing, to choose again. */
    fun back() {
        mutableSheet.update { current ->
            when (current) {
                is OctoSongFixSheet.NotFound -> OctoSongFixSheet.Choosing(current.song, current.options)
                is OctoSongFixSheet.Failed -> OctoSongFixSheet.Choosing(current.song, current.options)
                else -> current
            }
        }
    }

    /** Closes the sheet; a fix under way goes on, and its end is told as a notice. */
    fun close() {
        loader?.cancel()
        mutableSheet.value = null
    }

    fun selectIssue(issue: OctoFixIssue) =
        updateChoosing { it.copy(issue = issue, mismatch = it.mismatch.takeIf { issue == OctoFixIssue.WrongVersion }, failed = false) }

    fun selectMismatch(mismatch: OctoWrongVersion) = updateChoosing { it.copy(mismatch = mismatch, failed = false) }

    fun updateNote(note: String) = updateChoosing { it.copy(note = note) }

    /** Has Octo find and swap in a better copy, or asks the owner to when this account may not. */
    fun submit() {
        val choosing = mutableSheet.value as? OctoSongFixSheet.Choosing ?: return
        if (!choosing.canSubmit) return
        val issue = choosing.issue ?: return
        val action = if (choosing.requestsFix) ACTION_REQUEST_FIX else ACTION_REPLACE
        start(choosing, action) { octo ->
            octo.fixSong(
                id = choosing.song.id,
                action = action,
                issue = issue.wire,
                mismatch = choosing.mismatch?.wire?.takeIf { issue == OctoFixIssue.WrongVersion },
                note = choosing.note.takeIf { choosing.requestsFix },
            )
        }
    }

    /** Puts back the copy from before the last swap, from the sheet. */
    fun putBack() {
        val choosing = mutableSheet.value as? OctoSongFixSheet.Choosing ?: return
        if (choosing.submitting || choosing.putBack == null) return
        start(choosing, ACTION_PUT_BACK) { octo -> octo.fixSong(choosing.song.id, ACTION_PUT_BACK) }
    }

    /** Puts back the copy a fix just replaced, from its notice. */
    fun undo(song: SongItem) {
        scope.launch {
            try {
                val status = OctoSession.requireClient().fixSong(song.id, ACTION_PUT_BACK)
                follow(song, OctoSongFixOptions(id = song.id), status, ACTION_PUT_BACK)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutableNotices.tryEmit(OctoSongFixNotice.Failed(song))
            }
        }
    }

    private suspend fun load(song: SongItem) {
        try {
            val options = OctoSession.requireClient().songFixOptions(song.id)
            val active = options.activeFix
            when {
                active != null && active.isActive -> {
                    follow(song, options, active, ACTION_REPLACE)
                }

                options.origin != ORIGIN_LIBRARY ||
                    (!options.canReplace && !options.canRequestFix && options.putBack?.available != true) -> {
                    showFor(song.id) { OctoSongFixSheet.Unavailable(song) }
                }

                else -> {
                    showFor(song.id) { OctoSongFixSheet.Choosing(song, options) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            showFor(song.id) { OctoSongFixSheet.LoadFailed(song, e.message?.takeIf(String::isNotBlank)) }
        }
    }

    private fun start(
        choosing: OctoSongFixSheet.Choosing,
        action: String,
        call: suspend (OctoClient) -> OctoSongFixStatus,
    ) {
        mutableSheet.value = choosing.copy(submitting = true, failed = false, message = null)
        scope.launch {
            try {
                val status = call(OctoSession.requireClient())
                follow(choosing.song, choosing.options, status, action)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showFor(choosing.song.id) { current ->
                    (current as? OctoSongFixSheet.Choosing)
                        ?.copy(submitting = false, failed = true, message = e.message?.takeIf(String::isNotBlank))
                        ?: current
                }
            }
        }
    }

    // Reads the fix until it ends, then tells the sheet, or the listener when the sheet was closed.
    private fun follow(
        song: SongItem,
        options: OctoSongFixOptions,
        first: OctoSongFixStatus,
        action: String,
    ) {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                var status = first
                var polls = 0
                var lost = false
                while (status.isActive && polls < MAX_POLLS) {
                    val shown = status
                    val connectionLost = lost
                    showFor(song.id) { OctoSongFixSheet.Working(song, shown, connectionLost) }
                    delay(POLL_MS)
                    polls++
                    try {
                        status = OctoSession.requireClient().songFixStatus(status.fixId, song.id)
                        lost = false
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        lost = true
                    }
                }
                finish(song, options, status, action)
            }
        followers.getAndUpdate { it + (song.id to job) }[song.id]?.cancel()
        job.start()
    }

    private fun finish(
        song: SongItem,
        options: OctoSongFixOptions,
        status: OctoSongFixStatus,
        action: String,
    ) {
        followers.update { it - song.id }
        val open = mutableSheet.value?.song?.id == song.id
        when {
            // Still running after every read: the sheet keeps showing it, and opening it again follows it anew.
            status.isActive -> {
                Unit
            }

            status.isRequested || (action == ACTION_REQUEST_FIX && status.isDone) -> {
                showFor(song.id) { OctoSongFixSheet.RequestSent(song) }
            }

            status.isDone -> {
                val reloadMode = status.reloadMode?.trim()
                mutableFixed.tryEmit(
                    OctoSongFixed(
                        songId = status.id.ifBlank { song.id },
                        reload = reloadMode == RELOAD_RESTART || reloadMode == RELOAD_KEEP_POSITION,
                        keepPosition = reloadMode == RELOAD_KEEP_POSITION,
                    ),
                )
                if (open) mutableSheet.value = null
                mutableNotices.tryEmit(
                    if (action == ACTION_PUT_BACK) {
                        OctoSongFixNotice.PutBack(song)
                    } else {
                        OctoSongFixNotice.Replaced(song, canPutBack = status.putBackAvailable)
                    },
                )
            }

            !open -> {
                mutableNotices.tryEmit(OctoSongFixNotice.Failed(song))
            }

            status.isNotFound -> {
                showFor(song.id) { OctoSongFixSheet.NotFound(song, options) }
            }

            else -> {
                showFor(song.id) { OctoSongFixSheet.Failed(song, options, status.detail?.trim()?.takeIf(String::isNotEmpty)) }
            }
        }
    }

    private fun updateChoosing(transform: (OctoSongFixSheet.Choosing) -> OctoSongFixSheet.Choosing) {
        mutableSheet.update { current ->
            if (current is OctoSongFixSheet.Choosing && !current.submitting) transform(current) else current
        }
    }

    // Changes the sheet only while it is still open on the same song.
    private fun showFor(
        songId: String,
        next: (OctoSongFixSheet) -> OctoSongFixSheet,
    ) {
        mutableSheet.update { current -> if (current != null && current.song.id == songId) next(current) else current }
    }
}
