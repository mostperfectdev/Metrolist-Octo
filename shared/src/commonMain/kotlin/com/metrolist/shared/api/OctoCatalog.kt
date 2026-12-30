/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.api

import com.metrolist.innertubex.InnerTube
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.OfflineSongAvailability
import com.metrolist.shared.db.cachedRemotePlaylistSections
import com.metrolist.shared.db.loadOfflineAlbum
import com.metrolist.shared.db.loadOfflinePlaylist
import com.metrolist.shared.db.storeAlbumPage
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.albums
import com.metrolist.shared.generated.resources.artists
import com.metrolist.shared.generated.resources.liked_songs
import com.metrolist.shared.generated.resources.playlists
import com.metrolist.shared.generated.resources.songs
import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.AlbumPage
import com.metrolist.shared.model.AlbumTiny
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.ArtistPageResult
import com.metrolist.shared.model.BrowsePageData
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.RadioQueuePage
import com.metrolist.shared.model.SearchContinuation
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SearchResultPage
import com.metrolist.shared.model.SearchSummary
import com.metrolist.shared.model.SearchSummaryPage
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.model.isVideoSong
import com.metrolist.shared.octo.OCTO_DISCOVERY_PLAYLIST_ID
import com.metrolist.shared.octo.OCTO_GENRES_BROWSE_ID
import com.metrolist.shared.octo.OCTO_LIBRARY_SHELF_PREFIX
import com.metrolist.shared.octo.OCTO_PLAYLIST_TRACKS
import com.metrolist.shared.octo.OctoAdds
import com.metrolist.shared.octo.OctoIds
import com.metrolist.shared.octo.OctoPlaylistContent
import com.metrolist.shared.octo.OctoSource
import com.metrolist.shared.settings.BlockedContent
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.youtube.logging.YtLogger
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.jetbrains.compose.resources.getString
import kotlin.time.Duration.Companion.seconds

private const val TAG = "OctoCatalog"
private const val ARTIST_ALBUM_REFRESHES = 8
private val ARTIST_ALBUM_REFRESH_STEP = 1.5.seconds
private const val ALBUM_SONG_REFRESHES = 3
private val ALBUM_SONG_REFRESH_GAP = 1.5.seconds

// How many of the newest loaded songs a station is told about, the most Octo reads, so it never repeats them.
private const val STATION_QUEUED_IDS = 200

internal suspend fun <T> octoResult(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        YtLogger.w(TAG, "Octo request failed type=${error::class.simpleName ?: "unknown"}")
        Result.failure(error)
    }

/**
 * What [YouTubeRepository] answers with instead of YouTube Music: the Octo server's pages with blocked content taken
 * out, or what this device holds while the server cannot be reached.
 */
internal class OctoCatalog(
    private val octo: OctoSource,
    private val databaseProvider: () -> MusicDatabase?,
    private val offlineSongAvailabilityProvider: () -> OfflineSongAvailability?,
    private val offlineArtist: suspend (String) -> ArtistPageResult,
    private val searchOffline: suspend (String) -> List<YTItem>,
    private val offlineSongMetadata: suspend (List<String>) -> List<SongItem>,
) {
    private val connected get() = PlaybackNetworkStateStore.current.connected

    suspend fun browsePage(
        browseId: String,
        title: String?,
    ): BrowsePageData =
        when {
            browseId == OCTO_GENRES_BROWSE_ID -> octo.genres()
            browseId.startsWith(OCTO_LIBRARY_SHELF_PREFIX) -> octo.libraryShelf(browseId).copy(title = title)
            OctoIds.isGenre(browseId) -> octo.genre(browseId).let { it.copy(sections = BlockedContent.filterSections(it.sections)) }
            else -> BrowsePageData(title = title)
        }

    suspend fun artist(channelId: String): ArtistPageResult {
        if (!connected) return offlineArtist(channelId)
        return try {
            BlockedContent.filterArtistPage(octo.artist(channelId))
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            YtLogger.e(TAG, "artist failed type=${error::class.simpleName ?: "unknown"}")
            offlineArtist(channelId).takeIf { it.sections.isNotEmpty() } ?: throw error
        }
    }

    /**
     * The artist page, then the page again each time it is read while Octo is still finding more of the artist's
     * albums. Rereads stop when Octo has them all, after [ARTIST_ALBUM_REFRESHES] tries, or on the first failure,
     * leaving the page last shown.
     */
    fun artistPages(channelId: String): Flow<ArtistPageResult> =
        flow {
            var page = artist(channelId)
            emit(page)
            var refreshes = 0
            while (page.albumsPending && refreshes < ARTIST_ALBUM_REFRESHES) {
                refreshes++
                // Waits 1.5 s, 3 s, then 4.5 s between later tries.
                delay(ARTIST_ALBUM_REFRESH_STEP * minOf(refreshes, 3))
                page =
                    octoResult { BlockedContent.filterArtistPage(octo.artistWithMoreAlbums(channelId, page)) }.getOrNull()
                        ?: return@flow
                emit(page)
            }
        }

    suspend fun playlistPage(
        playlistId: String,
        applyContentFilters: Boolean,
        session: InnerTube.SessionSnapshot,
        useLocalCache: Boolean = false,
    ): PlaylistPage {
        suspend fun offlinePage(): PlaylistPage? =
            databaseProvider()
                ?.loadOfflinePlaylist(playlistId, offlineSongAvailabilityProvider()?.songIds())
                ?.let { sections ->
                    PlaylistPage(
                        if (applyContentFilters) BlockedContent.filterItemSections(sections) else sections,
                        emptyList(),
                        emptySet(),
                        session,
                        isOffline = true,
                    )
                }

        if (!connected) offlinePage()?.let { return it }
        if (useLocalCache && connected) {
            databaseProvider()?.cachedRemotePlaylistSections(playlistId)?.let { sections ->
                return PlaylistPage(
                    if (applyContentFilters) BlockedContent.filterItemSections(sections) else sections,
                    emptyList(),
                    emptySet(),
                    session,
                )
            }
        }
        val content =
            try {
                if (playlistId == "LM" || playlistId == "VLLM") {
                    OctoPlaylistContent(octo.likedSongSections(getString(Res.string.liked_songs)), stationContinuation = null)
                } else {
                    octo.playlistContent(playlistId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                YtLogger.w(TAG, "playlist failed type=${e::class.simpleName}")
                return offlinePage() ?: throw e
            }
        return PlaylistPage(
            if (applyContentFilters) BlockedContent.filterItemSections(content.sections) else content.sections,
            listOfNotNull(content.stationContinuation?.let { ContinuationBranch(it, OCTO_PLAYLIST_TRACKS) }),
            emptySet(),
            session,
            hasPlaylistHeader = content.sections["header"].orEmpty().isNotEmpty(),
        )
    }

    // A station goes on for as long as it is asked, so its loaded pages are the whole of it.
    fun isStation(page: PlaylistPage): Boolean = page.pending.any { octo.isStationContinuation(it.token) }

    /** The next songs of a station playlist, or null when [page] goes on with something else. */
    suspend fun nextStationPage(page: PlaylistPage): PlaylistPage? {
        val branch = page.pending.firstOrNull()?.takeIf { octo.isStationContinuation(it.token) } ?: return null
        val songs = octo.stationSongs(branch.token, page.songs.map(SongItem::id).takeLast(STATION_QUEUED_IDS))
        return page.copy(
            sections = linkedMapOf((branch.sectionTitle ?: OCTO_PLAYLIST_TRACKS) to songs),
            pending = if (songs.isEmpty()) page.pending.drop(1) else page.pending,
            continuation = PlaylistContinuation(page.continuation.visitorData),
        )
    }

    suspend fun albumYear(albumId: String): Int? =
        octoResult {
            octo
                .album(albumId)
                .album.year
                ?.trim()
                ?.toIntOrNull()
        }.getOrNull()

    suspend fun album(
        albumId: String,
        applyContentFilters: Boolean,
        allowOfflineFallback: Boolean,
    ): AlbumPage? {
        val database = databaseProvider()

        suspend fun loadLocal(): AlbumPage? =
            if (allowOfflineFallback) {
                database
                    ?.loadOfflineAlbum(albumId, offlineSongAvailabilityProvider()?.songIds(), false)
                    ?.let { if (applyContentFilters) BlockedContent.filterAlbumPage(it) else it }
            } else {
                null
            }
        if (!connected) return loadLocal()
        return try {
            val page = octo.album(albumId)
            database?.storeAlbumPage(page)
            if (applyContentFilters) BlockedContent.filterAlbumPage(page) else page
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            YtLogger.w(TAG, "album failed type=${e::class.simpleName}")
            loadLocal() ?: throw e
        }
    }

    /**
     * Reads an album again with [reload] while Octo, which first answers with the library's songs alone, still looks up
     * the rest. Stops after [ALBUM_SONG_REFRESHES] tries or on the first failure.
     */
    fun laterAlbumPages(
        first: AlbumPage,
        reload: suspend () -> AlbumPage?,
    ): Flow<AlbumPage> =
        flow {
            var page = first
            var refreshes = 0
            while (page.songsPending && refreshes < ALBUM_SONG_REFRESHES) {
                refreshes++
                delay(ALBUM_SONG_REFRESH_GAP)
                page = octoResult { reload() }.getOrNull() ?: return@flow
                emit(page)
            }
        }

    suspend fun search(query: String): List<YTItem> {
        if (!connected) return searchOffline(query)
        return octoResult { BlockedContent.filterItems(octo.search(query)) }.getOrNull() ?: searchOffline(query)
    }

    suspend fun searchSummary(query: String): SearchSummaryPage {
        val wasConnected = connected
        val remote =
            if (wasConnected) {
                octoResult {
                    octo.searchSummary(query).let { page ->
                        page.copy(summaries = page.summaries.map { it.copy(items = BlockedContent.filterItems(it.items)) })
                    }
                }.getOrNull()
            } else {
                null
            }
        if (remote != null && !remote.onlineSearchFailed) return remote
        val local = searchOffline(query)
        return SearchSummaryPage(
            listOf(
                SearchSummary(getString(Res.string.songs), local.filterIsInstance<SongItem>()),
                SearchSummary(getString(Res.string.albums), local.filterIsInstance<AlbumItem>()),
                SearchSummary(getString(Res.string.artists), local.filterIsInstance<ArtistItem>()),
                SearchSummary(getString(Res.string.playlists), local.filterIsInstance<PlaylistItem>()),
            ).filter { it.items.isNotEmpty() },
            onlineSearchFailed = wasConnected,
            onlineSearchError = remote?.onlineSearchError,
        )
    }

    suspend fun searchFiltered(
        query: String,
        filter: SearchFilter,
        continuation: SearchContinuation?,
        allowOfflineFallback: Boolean,
        applyContentFilters: Boolean,
    ): SearchResultPage {
        val wasConnected = connected
        check(allowOfflineFallback || wasConnected) { "Network unavailable for track resolution" }
        val remote =
            if (wasConnected) {
                octoResult { octo.searchFiltered(query, filter, continuation) }
                    .onFailure { if (!allowOfflineFallback) throw it }
                    .getOrNull()
                    ?.let { if (applyContentFilters) it.copy(items = BlockedContent.filterItems(it.items)) else it }
            } else {
                null
            }
        if (remote != null && !remote.onlineSearchFailed) return remote
        check(continuation == null) { "Search continuation failed" }
        val local =
            searchOffline(query).filter {
                when (filter) {
                    SearchFilter.SONG -> it is SongItem && !it.isPodcast && !it.isVideoSong
                    SearchFilter.VIDEO -> it is SongItem && it.isVideoSong
                    SearchFilter.EPISODE -> it is SongItem && it.isPodcast
                    SearchFilter.ALBUM -> it is AlbumItem
                    SearchFilter.ARTIST -> it is ArtistItem
                    SearchFilter.FEATURED_PLAYLIST, SearchFilter.COMMUNITY_PLAYLIST -> it is PlaylistItem
                    SearchFilter.PODCAST, SearchFilter.PROFILE -> false
                }
            }
        return SearchResultPage(local, onlineSearchFailed = wasConnected, onlineSearchError = remote?.onlineSearchError)
    }

    suspend fun songPlayerInformation(videoId: String): SongPlayerInformation? =
        octoResult { octo.songs(listOf(videoId)).firstOrNull() }.getOrNull()?.let { song ->
            SongPlayerInformation(
                title = song.title,
                artist = song.artists.joinToString { it.name }.takeIf(String::isNotBlank),
                thumbnail = song.thumbnail,
                durationSeconds = song.duration,
            )
        }

    // Likes are stars on the Octo server. Subsonic has no dislike, so a dislike removes the star and otherwise stays a
    // local filter.
    suspend fun sendSongVote(
        videoId: String,
        vote: SongVote,
    ): Boolean {
        val liked = vote == SongVote.LIKE
        return octo.setStarred(videoId, liked).also { if (it && liked) OctoAdds.followLiked(videoId) }
    }

    suspend fun likeSongs(
        videoIds: List<String>,
        onLiked: suspend (String) -> Unit,
    ): SongVoteBatchResult {
        val starred = mutableListOf<String>()
        videoIds.forEach { videoId ->
            if (sendSongVote(videoId, SongVote.LIKE)) {
                onLiked(videoId)
                starred += videoId
            }
        }
        return SongVoteBatchResult(authenticated = true, succeededIds = starred)
    }

    suspend fun saveAlbum(albumId: String): AlbumItem {
        octo.setAlbumStarred(albumId, true)
        OctoAdds.followAlbum(albumId)
        return octo.album(albumId).album
    }

    suspend fun setPlaylistSaved(
        playlistId: String,
        saved: Boolean,
    ): Result<Unit> =
        if (OctoIds.isAlbum(playlistId)) {
            octoResult {
                octo.setAlbumStarred(playlistId, saved)
                if (saved) OctoAdds.followAlbum(playlistId)
            }
        } else {
            Result.success(Unit)
        }

    /** The radio of a playlist, of a step of the discovery slider in [params], or otherwise of the song alone. */
    suspend fun radio(
        videoId: String,
        playlistId: String?,
        params: String?,
    ): RadioQueuePage =
        if (playlistId != null && OctoIds.isPlaylist(playlistId)) {
            val songs = octo.playlistSections(playlistId)[OCTO_PLAYLIST_TRACKS].orEmpty().filterIsInstance<SongItem>()
            RadioQueuePage(songs, chips = emptyList())
        } else if (playlistId == OCTO_DISCOVERY_PLAYLIST_ID) {
            octo.radio(videoId, params?.toIntOrNull() ?: Settings.shared.octoRadioDiscovery)
        } else {
            octo.radio(videoId)
        }

    /** With [throwOnFailure], a song the server could not be asked about fails instead of being left out. */
    suspend fun songsMetadata(
        videoIds: List<String>,
        throwOnFailure: Boolean = false,
    ): List<SongItem> {
        val online = if (connected) octoResult { octo.songs(videoIds) } else null
        online?.getOrNull()?.let { return it }
        val offline = offlineSongMetadata(videoIds)
        if (throwOnFailure && offline.size != videoIds.size) {
            online?.getOrThrow()
            error("Network unavailable for track resolution")
        }
        return offline
    }

    suspend fun songAlbum(song: SongItem): AlbumTiny? {
        if (song.isLocal || OctoIds.isAlbum(song.album?.id)) return song.album
        return songsMetadata(listOf(song.id)).firstOrNull()?.album?.takeIf { OctoIds.isAlbum(it.id) } ?: song.album
    }
}
