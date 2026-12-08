/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.playlistimport

import com.metrolist.shared.octo.OctoImportSwitch
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.OctoSource
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CancellationException

/**
 * Hands a list an importer read to the Octo server's own import instead of matching it in the app. Octo then keeps it
 * as a playlist, downloads the songs the library lacks or plays them online, as the listener set in the picker. The
 * list is sent under its own name, so importing the same playlist again updates that import on the server rather than
 * adding a second one.
 */
object OctoImportHandoff {
    /** Whether the connected server takes imports of its own, so the destination pickers can offer it. */
    suspend fun available(): Boolean = OctoSession.isConfigured && serverImports()

    /** Remembers whether the listener sent their last new playlist to Octo's import, as the next import's default. */
    fun rememberChoice(destination: PlaylistImportManager.Destination) {
        when (destination) {
            PlaylistImportManager.Destination.OctoImport -> Settings.shared.octoImportHandoff = true
            PlaylistImportManager.Destination.NewSynced -> Settings.shared.octoImportHandoff = false
            else -> Unit
        }
    }

    /** The destination the listener chose last for a new Octo playlist, for pickers and for batches that have none. */
    suspend fun preferred(): PlaylistImportManager.Destination =
        if (Settings.shared.octoImportHandoff && available()) {
            PlaylistImportManager.Destination.OctoImport
        } else {
            PlaylistImportManager.Destination.NewSynced
        }

    private suspend fun serverImports(): Boolean =
        try {
            OctoSource().importsAvailable()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }

    suspend fun send(
        title: String,
        tracks: List<PlaylistImportManager.CsvTrack>,
    ): ImportProgressState.Completed {
        if (tracks.isEmpty()) throw ImportException(ImportErrorKey.NoTracksToImport)
        val source = OctoSource()
        // One song a line, the artist and the title split by a tab, which Octo reads either way round.
        val text =
            tracks.joinToString("\n") { track ->
                listOf(track.artist, track.title)
                    .map { it.replace(LINE_BREAKS, " ").trim() }
                    .filter(String::isNotEmpty)
                    .joinToString("\t")
            }
        val added = source.importText(text, title)
        check(added.ok) { added.message }
        val listId = checkNotNull(added.listId) { added.message }
        val settings = Settings.shared
        source.setImportSwitch(listId, OctoImportSwitch.Playlist, settings.octoImportKeepPlaylist).also { check(it.ok) { it.message } }
        source.setImportSwitch(listId, OctoImportSwitch.Fetch, settings.octoImportFetch)
        source.setImportSwitch(listId, OctoImportSwitch.Stream, settings.octoImportStream)
        val list = source.imports().lists.firstOrNull { it.id == listId }
        val have = list?.have ?: 0
        return ImportProgressState.Completed(
            playlistTitle = title,
            totalSourceTracks = tracks.size,
            resolvedTracks = have,
            importedTracks = have,
            destinationName = list?.name ?: title,
        )
    }

    private val LINE_BREAKS = Regex("[\\t\\r\\n]+")
}
