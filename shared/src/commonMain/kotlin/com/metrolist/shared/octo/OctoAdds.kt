/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.model.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

// How often Octo's downloads are read while something asked for is on its way.
private const val POLL_MS = 3_000L

// A song added from the menu that Octo has not listed for this long is no longer followed.
private const val UNLISTED_MS = 10 * 60_000L

// A liked song may already be in the library, so Octo never downloads it; it is dropped sooner when unlisted.
private const val QUIET_UNLISTED_MS = 2 * 60_000L

/** How a song asked for in this run of the app is getting into the Octo library. */
sealed interface OctoAddState {
    val pending: Boolean get() = this !is Done && this !is Failed

    data object Waiting : OctoAddState

    data object Searching : OctoAddState

    /** `progress` runs from 0 to 1 once the transfer can tell. */
    data class Downloading(
        val progress: Float?,
    ) : OctoAddState

    /** Downloaded, and Octo is checking and importing it. */
    data object Adding : OctoAddState

    data object Done : OctoAddState

    data class Failed(
        val reason: String?,
    ) : OctoAddState
}

/** What the listener is told once something asked for lands in the library, or does not. */
sealed interface OctoAddNotice {
    data class AlbumStarted(
        val title: String,
        val songs: Int,
    ) : OctoAddNotice

    data class SongAdded(
        val title: String,
    ) : OctoAddNotice

    data class AlbumAdded(
        val title: String,
        val failed: Int,
    ) : OctoAddNotice

    data class SongFailed(
        val song: SongItem,
        val reason: String?,
    ) : OctoAddNotice
}

/**
 * Follows songs the listener asked Octo to add to the library: starring a song Octo found online has the server
 * download it. Progress comes from Octo's downloads list (octoAcquisitions), whose rows carry the starred id.
 */
object OctoAdds {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()
    private val mutableStates = MutableStateFlow<Map<String, OctoAddState>>(emptyMap())
    private val mutableNotices = MutableSharedFlow<OctoAddNotice>(extraBufferCapacity = 16)
    private val mutableLanded = MutableSharedFlow<String>(extraBufferCapacity = 16)

    private class Asked(
        val song: SongItem?,
        val title: String,
        val album: String?,
        val quiet: Boolean,
        val since: Long,
        // Finished downloads of the song listed before it was asked for, from an earlier try; null until known.
        var earlier: Set<String>? = null,
    )

    private class AlbumAsk(
        val title: String,
        val songIds: MutableSet<String>,
        var failed: Int = 0,
    )

    private val asked = mutableMapOf<String, Asked>()
    private val albums = mutableMapOf<String, AlbumAsk>()
    private var poller: Job? = null

    val states: StateFlow<Map<String, OctoAddState>> = mutableStates.asStateFlow()
    val notices: SharedFlow<OctoAddNotice> = mutableNotices.asSharedFlow()

    /** Tells when a song asked for in this run of the app has landed in the library. */
    val landed: SharedFlow<String> = mutableLanded.asSharedFlow()

    fun state(songId: String): OctoAddState? = mutableStates.value[songId]

    /**
     * Has Octo add a song it found online to the library, or try again after a failure. A server that does not save
     * songs found online is not asked, since it would only star the song.
     */
    fun add(song: SongItem) {
        if (state(song.id)?.pending == true) return
        scope.launch {
            mutableStates.update { it + (song.id to OctoAddState.Waiting) }
            try {
                val octo = OctoSession.requireClient()
                if (!OctoOutsideMusicState.refresh(octo).savesOutside) {
                    mutableStates.update { it - song.id }
                    return@launch
                }
                val earlier = finishedKeys(octo, song.id)
                mutex.withLock { asked[song.id] = Asked(song, song.title, album = null, quiet = false, since = now(), earlier = earlier) }
                octo.star(songIds = listOf(song.id))
                followDownloads()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(song.id, null)
            }
        }
    }

    /**
     * Follows a song the listener just liked: when it is one Octo found online, the like is what has Octo
     * download it. Nothing shows until Octo lists the download, since a library song is never downloaded.
     * A server that does not save songs found online only stars it, so nothing is followed.
     */
    fun followLiked(songId: String) {
        if (state(songId) != null || !OctoOutsideMusicState.mode.value.savesOutside) return
        scope.launch {
            mutex.withLock {
                if (songId !in asked) asked[songId] = Asked(null, "", album = null, quiet = true, since = now())
            }
            followDownloads()
        }
    }

    /** Follows the songs Octo downloads for an album the listener just saved: the ones it lacks. */
    fun followAlbum(albumId: String) {
        scope.launch {
            if (mutex.withLock { albumId in albums }) return@launch
            try {
                val octo = OctoSession.requireClient()
                if (!OctoOutsideMusicState.refresh(octo).savesOutside) return@launch
                val album = octo.album(OctoIds.albumId(albumId))
                val missing = album.song.filter { it.isExternal }
                if (missing.isEmpty()) return@launch
                val title = album.name
                mutex.withLock {
                    albums[albumId] = AlbumAsk(title, missing.mapTo(mutableSetOf()) { it.id })
                    missing.forEach { song ->
                        asked[song.id] = Asked(octo.toSongItem(song), song.title, albumId, quiet = false, since = now())
                    }
                }
                mutableStates.update { states -> states + missing.associate { it.id to OctoAddState.Waiting } }
                mutableNotices.tryEmit(OctoAddNotice.AlbumStarted(title, missing.size))
                followDownloads()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The album was saved; only its progress cannot be shown.
            }
        }
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()

    private suspend fun finishedKeys(
        octo: OctoClient,
        songId: String,
    ): Set<String> =
        try {
            octo
                .acquisitions()
                .also(OctoAdoptions::read)
                .filter { it.id == songId && it.finished }
                .mapTo(mutableSetOf()) { it.key }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptySet()
        }

    private suspend fun followDownloads() {
        mutex.withLock {
            if (poller != null) return
            poller =
                scope.launch {
                    while (true) {
                        val octo = OctoSession.client
                        // Signed out: nothing more can be followed.
                        if (octo == null) {
                            mutex.withLock {
                                asked.clear()
                                albums.clear()
                                poller = null
                            }
                            break
                        }
                        // A failed read keeps every song as it was until the next one.
                        val downloads =
                            try {
                                octo.acquisitions()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        downloads?.let {
                            OctoAdoptions.read(it)
                            readDownloads(it)
                        }
                        val done =
                            mutex.withLock {
                                asked.isEmpty().also { if (it) poller = null }
                            }
                        if (done) break
                        delay(POLL_MS)
                    }
                }
        }
    }

    /** Takes in Octo's downloads list. */
    private suspend fun readDownloads(downloads: List<OctoAcquisition>) {
        val byId = downloads.filter { it.id.isNotEmpty() }.groupBy { it.id }
        val now = now()
        val finished = mutableListOf<Pair<String, OctoAcquisition>>()
        val updates = mutableMapOf<String, OctoAddState>()
        val dropped = mutableListOf<String>()
        mutex.withLock {
            asked.forEach { (id, ask) ->
                val rows = byId[id].orEmpty()
                // A like or album save stars the song before it is followed, so a download finished by the first look is older.
                val earlier = ask.earlier ?: rows.filter { it.finished }.mapTo(mutableSetOf()) { it.key }.also { ask.earlier = it }
                // A song asked for again is listed once per try; the newest unfinished one counts, else the last.
                val current = rows.filterNot { it.finished && it.key in earlier }
                val row = current.lastOrNull { !it.finished } ?: current.lastOrNull()
                when {
                    row == null -> if (now - ask.since > if (ask.quiet) QUIET_UNLISTED_MS else UNLISTED_MS) dropped += id
                    row.finished -> finished += id to row
                    else -> updates[id] = row.addState()
                }
            }
            dropped.forEach { id ->
                val album = asked.remove(id)?.album ?: return@forEach
                // An album whose last followed songs went unlisted ends without a notice.
                albums[album]?.let { if (it.songIds.remove(id) && it.songIds.isEmpty()) albums.remove(album) }
            }
        }
        mutableStates.update { states ->
            states + updates - dropped.filter { states[it] == OctoAddState.Waiting }.toSet()
        }
        finished.forEach { (id, row) -> if (row.failed) fail(id, row.error) else succeed(id) }
    }

    private suspend fun succeed(songId: String) {
        mutableStates.update { it + (songId to OctoAddState.Done) }
        mutableLanded.tryEmit(songId)
        val ask = mutex.withLock { asked.remove(songId) } ?: return
        if (ask.album != null) {
            albumSongFinished(ask.album, songId, failed = false)
        } else if (ask.title.isNotBlank()) {
            mutableNotices.tryEmit(OctoAddNotice.SongAdded(ask.title))
        }
    }

    private suspend fun fail(
        songId: String,
        reason: String?,
    ) {
        val message = reason?.trim()?.takeIf(String::isNotEmpty)
        mutableStates.update { it + (songId to OctoAddState.Failed(message)) }
        val ask = mutex.withLock { asked.remove(songId) } ?: return
        if (ask.album != null) {
            albumSongFinished(ask.album, songId, failed = true)
        } else {
            ask.song?.let { mutableNotices.tryEmit(OctoAddNotice.SongFailed(it, message)) }
        }
    }

    private suspend fun albumSongFinished(
        albumId: String,
        songId: String,
        failed: Boolean,
    ) {
        val done =
            mutex.withLock {
                val album = albums[albumId] ?: return
                album.songIds.remove(songId)
                if (failed) album.failed++
                if (album.songIds.isEmpty()) albums.remove(albumId) else null
            } ?: return
        mutableNotices.tryEmit(OctoAddNotice.AlbumAdded(done.title, done.failed))
    }

    private fun OctoAcquisition.addState(): OctoAddState =
        when (state) {
            "searching" -> OctoAddState.Searching
            "downloading" -> OctoAddState.Downloading(progress?.toFloat()?.coerceIn(0f, 1f))
            "verifying", "importing" -> OctoAddState.Adding
            else -> OctoAddState.Waiting
        }
}
