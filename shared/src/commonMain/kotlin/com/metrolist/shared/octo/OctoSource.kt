/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.albums
import com.metrolist.shared.generated.resources.artists
import com.metrolist.shared.generated.resources.charts
import com.metrolist.shared.generated.resources.genres
import com.metrolist.shared.generated.resources.octo_artist_mixes
import com.metrolist.shared.generated.resources.octo_chart_lists
import com.metrolist.shared.generated.resources.octo_country_mixes
import com.metrolist.shared.generated.resources.octo_discover
import com.metrolist.shared.generated.resources.octo_favorite_albums
import com.metrolist.shared.generated.resources.octo_genre_mixes
import com.metrolist.shared.generated.resources.octo_made_for_you
import com.metrolist.shared.generated.resources.octo_more_lists
import com.metrolist.shared.generated.resources.octo_most_played
import com.metrolist.shared.generated.resources.octo_radio_discovery_value
import com.metrolist.shared.generated.resources.octo_recently_added
import com.metrolist.shared.generated.resources.octo_similar_artists
import com.metrolist.shared.generated.resources.octo_year_mixes
import com.metrolist.shared.generated.resources.percent_symbol
import com.metrolist.shared.generated.resources.playlists
import com.metrolist.shared.generated.resources.quick_picks
import com.metrolist.shared.generated.resources.radio
import com.metrolist.shared.generated.resources.recently_played
import com.metrolist.shared.generated.resources.songs
import com.metrolist.shared.generated.resources.top_tracks
import com.metrolist.shared.model.AlbumPage
import com.metrolist.shared.model.AlbumTiny
import com.metrolist.shared.model.ArtistPageResult
import com.metrolist.shared.model.BrowsePageData
import com.metrolist.shared.model.HomePageData
import com.metrolist.shared.model.HomeSection
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.RadioQueueChip
import com.metrolist.shared.model.RadioQueuePage
import com.metrolist.shared.model.SearchContinuation
import com.metrolist.shared.model.SearchFilter
import com.metrolist.shared.model.SearchResultPage
import com.metrolist.shared.model.SearchSuggestions
import com.metrolist.shared.model.SearchSummary
import com.metrolist.shared.model.SearchSummaryPage
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.YTItem
import com.metrolist.shared.settings.Settings
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SEARCH_PAGE_SIZE = 40

// How the server begins the id of an import it serves as a playlist played online.
private const val STREAMED_IMPORT_PREFIX = "oi"

private const val SEARCH_CONTINUATION_PREFIX = "octo-offset:"
private const val RADIO_PAGE_SIZE = 50
private const val RADIO_CONTINUATION_PREFIX = "octo-radio:"

// The first continuation of a two-part radio: the seed and the server's follow-up token, apart by a unit separator.
private const val RADIO_REST_PREFIX = "octo-radio-rest:"
private const val RADIO_REST_SEPARATOR = '\u001F'
private const val RADIO_FOLLOW_UP_ATTEMPTS = 2
private const val RADIO_RESTS_KEPT = 4

// The discovery slider moves in fives, as octo-player's does; each step is a radio chip the queue can switch to.
const val OCTO_DISCOVERY_STEP = 5
const val OCTO_DISCOVERY_CHIP_PREFIX = "octo-discovery:"
const val OCTO_DISCOVERY_PLAYLIST_ID = "octo-discovery"

// The browse id the app's Home and Browse screens show as genre cards; its page lists every genre.
internal const val OCTO_GENRES_BROWSE_ID = "FEmusic_moods_and_genres"

// Home's shelves from the listener's own library, kept off desktop Home, which shows only recommendations. Their
// "see all" pages open through [OctoSource.libraryShelf]. The id avoids "library" so mobile Home does not merge them.
const val OCTO_LIBRARY_SHELF_PREFIX = "octoshelf:"
private const val LIBRARY_SHELF_STARRED = "starred"
private const val LIBRARY_SHELF_SIZE = 100

private fun octoLibraryShelf(type: String): String = OCTO_LIBRARY_SHELF_PREFIX + type

private const val HOME_GENRE_COUNT = 24
private const val GENRE_SONG_COUNT = 50
private const val GENRE_ALBUM_COUNT = 40

// Subsonic servers cap a page at 500; the cap on the whole keeps a runaway server from filling the database.
private const val LIBRARY_PAGE_SIZE = 500
private const val LIBRARY_MAX_ITEMS = 200_000

// The section names YouTubeRepository's playlist pages use: the playlist's own item, then its tracks.
internal const val OCTO_PLAYLIST_HEADER = "header"
internal const val OCTO_PLAYLIST_TRACKS = "Tracks"

// Stands in for YouTube's set-video id: the song and which of its copies in the playlist this is, counted from 1.
// Subsonic edits a playlist by position, but positions shift with every edit, so they are looked up at that moment.
private const val PLAYLIST_ENTRY_PREFIX = "octo-entry:"
private const val PLAYLIST_ENTRY_COPY = '@'

// A station playlist's continuation: getStationSongs keeps it going for as long as the app asks.
private const val STATION_CONTINUATION_PREFIX = "octo-station:"
private const val STATION_PAGE_SIZE = 50
private const val STATION_GROUP = "station"

private fun currentSongId(songId: String): String = OctoAdoptions.libraryId(songId) ?: songId

/** The entry tokens of [songIds], which follow the [before] ones in the same playlist. */
private fun playlistEntryTokens(
    songIds: List<String>,
    before: List<String> = emptyList(),
): List<String> {
    val copies = before.groupingBy { it }.eachCount().toMutableMap()
    return songIds.map { id ->
        val copy = (copies[id] ?: 0) + 1
        copies[id] = copy
        "$PLAYLIST_ENTRY_PREFIX$id$PLAYLIST_ENTRY_COPY$copy"
    }
}

/**
 * Where the [entries], as entry tokens and song ids, are in a playlist that now holds [songIds]. A song that is no
 * longer in it is left out. Libraries stored by earlier versions hold tokens that carry only the old position.
 */
private fun playlistEntryPlaces(
    songIds: List<String>,
    entries: List<Pair<String, String>>,
): List<Int> {
    val copies = songIds.indices.groupBy { currentSongId(songIds[it]) }
    val found = mutableSetOf<Int>()
    return entries.mapNotNull { (token, songId) ->
        val entry = token.removePrefix(PLAYLIST_ENTRY_PREFIX)
        val copy = entry.substringAfterLast(PLAYLIST_ENTRY_COPY, "").toIntOrNull()
        val id = if (copy != null) entry.substringBeforeLast(PLAYLIST_ENTRY_COPY) else songId
        val places = copies[currentSongId(id)].orEmpty()
        val wanted = if (copy != null) places.getOrNull(copy - 1) ?: places.lastOrNull() else entry.toIntOrNull()
        places.filterNot { it in found }.minByOrNull { abs(it - (wanted ?: 0)) }?.also(found::add)
    }
}

/** A playlist's sections, and the token that keeps it going when it is a station. */
class OctoPlaylistContent(
    val sections: Map<String, List<YTItem>>,
    val stationContinuation: String?,
)

/** Reads Octo's catalog into the app's models. Every call needs a configured server. */
class OctoSource(
    private val client: () -> OctoClient = OctoSession::requireClient,
) {
    // The rests of two-part radios being fetched, by follow-up token, so the queue gets them as soon as it asks.
    private val radioRestScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val radioRestLock = Mutex()
    private val radioRests = LinkedHashMap<String, Deferred<List<OctoSong>>>()

    private suspend fun <T> optional(block: suspend () -> T): T? =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    // The listener's Library songs only switch leaves out what Octo found online; a found song already added stays.
    private val libraryOnly: Boolean get() = Settings.shared.octoLibraryOnly

    private fun List<OctoSong>.listedSongs(): List<OctoSong> =
        if (libraryOnly) filter { !it.isExternal || OctoAdoptions.libraryId(it.id) != null } else this

    private fun List<OctoAlbum>.listedAlbums(): List<OctoAlbum> = if (libraryOnly) filterNot { it.isExternal } else this

    private fun List<OctoArtist>.listedArtists(): List<OctoArtist> = if (libraryOnly) filterNot { it.isExternal } else this

    suspend fun home(): HomePageData =
        coroutineScope {
            val octo = client()
            val listener = octo.credentials.username
            val serverLists = async { optional { octo.playlists() }.orEmpty() }
            val charts =
                async {
                    optional {
                        if (!octo.supports(OCTO_TOP_SONGS)) return@optional null
                        val chart = octo.topChart(30)
                        HomeSection(
                            title = chart.name?.takeIf(String::isNotBlank) ?: getString(Res.string.charts),
                            items =
                                chart.entry
                                    .mapNotNull { it.song }
                                    .listedSongs()
                                    .map(octo::toSongItem),
                            isListStyle = true,
                            numItemsPerColumn = 4,
                        )
                    }
                }
            val quickPicks =
                async {
                    optional {
                        HomeSection(
                            title = getString(Res.string.quick_picks),
                            items = octo.randomSongs(20).listedSongs().map(octo::toSongItem),
                            isListStyle = true,
                            numItemsPerColumn = 4,
                        )
                    }
                }

            suspend fun albums(
                title: String,
                type: String,
                browseId: String? = null,
            ) = optional {
                HomeSection(
                    title = title,
                    items = octo.albumList(type, 20).listedAlbums().map(octo::toAlbumItem),
                    browseId = browseId,
                )
            }

            val genres =
                async {
                    optional {
                        HomeSection(
                            title = getString(Res.string.genres),
                            items =
                                octo
                                    .genres()
                                    .sortedByDescending { it.songCount }
                                    .take(HOME_GENRE_COUNT)
                                    .map { it.toBrowseItem() },
                            browseId = OCTO_GENRES_BROWSE_ID,
                        )
                    }
                }
            val recent = async { albums(getString(Res.string.recently_played), "recent", octoLibraryShelf("recent")) }
            val newest = async { albums(getString(Res.string.octo_recently_added), "newest", octoLibraryShelf("newest")) }
            val frequent = async { albums(getString(Res.string.octo_most_played), "frequent", octoLibraryShelf("frequent")) }
            val random = async { albums(getString(Res.string.octo_discover), "random") }
            val favorites =
                async {
                    optional {
                        HomeSection(
                            title = getString(Res.string.octo_favorite_albums),
                            items =
                                octo
                                    .starred()
                                    .album
                                    .listedAlbums()
                                    .map(octo::toAlbumItem),
                            browseId = octoLibraryShelf(LIBRARY_SHELF_STARRED),
                        )
                    }
                }

            // Octo's generated lists, a shelf per group; Liked Songs leads Made for you, as in Octo's own apps.
            val lists = serverLists.await()
            val groups = lists.octoListGroups(listener).toMap()
            val liked = lists.firstOrNull { it.isLikedList }
            val shelves =
                OctoListGroup.entries.associateWith { group ->
                    val playlists =
                        if (group == OctoListGroup.ForYou) listOfNotNull(liked) + groups[group].orEmpty() else groups[group].orEmpty()
                    playlists
                        .takeIf { it.isNotEmpty() }
                        ?.let { HomeSection(title = getString(group.title()), items = it.map(octo::toPlaylistItem)) }
                }

            val sections =
                listOf(quickPicks.await(), recent.await()) +
                    listOf(
                        OctoListGroup.ForYou,
                        OctoListGroup.Stations,
                        OctoListGroup.Years,
                        OctoListGroup.Genres,
                        OctoListGroup.Artists,
                        OctoListGroup.Countries,
                    ).map(shelves::get) +
                    listOf(newest.await(), frequent.await(), favorites.await(), charts.await(), shelves[OctoListGroup.Charts]) +
                    listOf(shelves[OctoListGroup.More], genres.await(), random.await())
            HomePageData(sections = sections.filterNotNull().filter { it.items.isNotEmpty() })
        }

    private fun OctoListGroup.title(): StringResource =
        when (this) {
            OctoListGroup.ForYou -> Res.string.octo_made_for_you
            OctoListGroup.Stations -> Res.string.radio
            OctoListGroup.Years -> Res.string.octo_year_mixes
            OctoListGroup.Genres -> Res.string.octo_genre_mixes
            OctoListGroup.Artists -> Res.string.octo_artist_mixes
            OctoListGroup.Countries -> Res.string.octo_country_mixes
            OctoListGroup.Charts -> Res.string.octo_chart_lists
            OctoListGroup.More -> Res.string.octo_more_lists
        }

    /** All of a library shelf from Home: the listener's recent, newest, most played or starred albums. */
    suspend fun libraryShelf(browseId: String): BrowsePageData {
        val octo = client()
        val type = browseId.removePrefix(OCTO_LIBRARY_SHELF_PREFIX)
        val albums = if (type == LIBRARY_SHELF_STARRED) octo.starred().album else octo.albumList(type, LIBRARY_SHELF_SIZE)
        return BrowsePageData(
            sections = listOf(HomeSection(title = "", items = albums.listedAlbums().map(octo::toAlbumItem), hasTitle = false)),
        )
    }

    /** Every genre on the server, as cards that open [genre]. */
    suspend fun genres(): BrowsePageData {
        val genres = client().genres().filter { it.value.isNotBlank() }.sortedBy { it.value.lowercase() }
        val title = getString(Res.string.genres)
        return BrowsePageData(title = title, sections = listOf(HomeSection(title = title, items = genres.map { it.toBrowseItem() })))
    }

    /** A genre's page: songs in that genre, then its albums. */
    suspend fun genre(genreId: String): BrowsePageData =
        coroutineScope {
            val octo = client()
            val name = OctoIds.genreName(genreId)
            val songs = async { optional { octo.songsByGenre(name, GENRE_SONG_COUNT) }.orEmpty() }
            val albums = async { optional { octo.albumsByGenre(name, GENRE_ALBUM_COUNT) }.orEmpty() }
            BrowsePageData(
                title = name,
                sections =
                    listOf(
                        HomeSection(
                            title = getString(Res.string.songs),
                            items = songs.await().listedSongs().map(octo::toSongItem),
                            isListStyle = true,
                            numItemsPerColumn = 4,
                        ),
                        HomeSection(title = getString(Res.string.albums), items = albums.await().listedAlbums().map(octo::toAlbumItem)),
                    ).filter { it.items.isNotEmpty() },
            )
        }

    suspend fun searchSummary(query: String): SearchSummaryPage {
        val octo = client()
        val result = octo.search(query, artistCount = 10, albumCount = 10, songCount = 20)
        val songs = result.song.listedSongs().map(octo::toSongItem)
        val albums = result.album.listedAlbums().map(octo::toAlbumItem)
        val artists = result.artist.listedArtists().map { octo.toArtistItem(it) }
        val playlists = matchingPlaylists(octo, query)
        return SearchSummaryPage(
            listOf(
                SearchSummary(getString(Res.string.songs), songs),
                SearchSummary(getString(Res.string.albums), albums),
                SearchSummary(getString(Res.string.artists), artists),
                SearchSummary(getString(Res.string.playlists), playlists),
            ).filter { it.items.isNotEmpty() },
        )
    }

    suspend fun search(query: String): List<YTItem> = searchSummary(query).summaries.flatMap { it.items }

    suspend fun searchFiltered(
        query: String,
        filter: SearchFilter,
        continuation: SearchContinuation?,
    ): SearchResultPage {
        val octo = client()
        val offset = continuation?.token?.removePrefix(SEARCH_CONTINUATION_PREFIX)?.toIntOrNull() ?: 0

        // Whether more pages follow depends on what the server sent, before Library songs only took any out.
        fun page(
            items: List<YTItem>,
            sent: Int = items.size,
        ): SearchResultPage =
            SearchResultPage(
                items = items,
                continuation =
                    SearchContinuation("$SEARCH_CONTINUATION_PREFIX${offset + SEARCH_PAGE_SIZE}", authenticated = true)
                        .takeIf { sent >= SEARCH_PAGE_SIZE },
            )
        return when (filter) {
            SearchFilter.SONG -> {
                val songs = octo.search(query, 0, 0, SEARCH_PAGE_SIZE, songOffset = offset).song
                page(songs.listedSongs().map(octo::toSongItem), songs.size)
            }

            SearchFilter.ALBUM -> {
                val albums = octo.search(query, 0, SEARCH_PAGE_SIZE, 0, albumOffset = offset).album
                page(albums.listedAlbums().map(octo::toAlbumItem), albums.size)
            }

            SearchFilter.ARTIST -> {
                val artists = octo.search(query, SEARCH_PAGE_SIZE, 0, 0, artistOffset = offset).artist
                page(artists.listedArtists().map { octo.toArtistItem(it) }, artists.size)
            }

            SearchFilter.FEATURED_PLAYLIST, SearchFilter.COMMUNITY_PLAYLIST -> {
                SearchResultPage(if (offset == 0) matchingPlaylists(octo, query) else emptyList())
            }

            // Octo has no videos, podcasts or user profiles.
            SearchFilter.VIDEO, SearchFilter.PODCAST, SearchFilter.EPISODE, SearchFilter.PROFILE -> {
                SearchResultPage(emptyList())
            }
        }
    }

    // Subsonic has no playlist search, so the listener's playlists are matched by name.
    private suspend fun matchingPlaylists(
        octo: OctoClient,
        query: String,
    ): List<PlaylistItem> =
        optional {
            octo
                .playlists()
                .filter { it.name.contains(query.trim(), ignoreCase = true) }
                .map(octo::toPlaylistItem)
        }.orEmpty()

    suspend fun searchSuggestions(query: String): SearchSuggestions {
        val octo = client()
        val result =
            octo.search(query, artistCount = 3, albumCount = 3, songCount = 5).let {
                it.copy(artist = it.artist.listedArtists(), album = it.album.listedAlbums(), song = it.song.listedSongs())
            }
        val queries =
            (result.song.map { it.title } + result.artist.map { it.name } + result.album.map { it.name })
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
                .take(8)
        val items = result.artist.map { octo.toArtistItem(it) } + result.album.map(octo::toAlbumItem) + result.song.map(octo::toSongItem)
        return SearchSuggestions(queries, items)
    }

    suspend fun album(albumId: String): AlbumPage {
        val octo = client()
        val album = octo.album(OctoIds.albumId(albumId))
        val item = octo.toAlbumItem(album)
        val songs =
            album.song.listedSongs().map { song ->
                octo.toSongItem(song).let { mapped ->
                    mapped.copy(
                        album = mapped.album ?: AlbumTiny(item.id, item.title),
                        thumbnail = mapped.thumbnail ?: item.thumbnail,
                        totalTrackCount = album.song.size,
                    )
                }
            }
        val otherAlbums =
            album.artistId
                ?.takeIf(String::isNotBlank)
                ?.let { artistId ->
                    optional {
                        octo
                            .artist(artistId)
                            .album
                            .filter { it.id != album.id }
                            .listedAlbums()
                            .map(octo::toAlbumItem)
                    }
                }.orEmpty()
        // Songs Octo is still finding are ones it found online, which Library songs only leaves out anyway.
        return AlbumPage(
            album = item.copy(songCount = songs.size),
            songs = songs,
            artistAlbums = otherAlbums,
            songsPending = album.octoFillInPending && !libraryOnly,
        )
    }

    suspend fun artist(artistId: String): ArtistPageResult =
        coroutineScope {
            val octo = client()
            val id = OctoIds.artistId(artistId)
            val artist = octo.artist(id)
            val info = async { octo.artistInfo(id) }
            val topSongs =
                async {
                    optional {
                        if (octo.supports(OCTO_TOP_SONGS)) {
                            octo.artistTopSongs(artist.name, id)
                        } else {
                            octo.topSongs(artist.name, id)
                        }
                    }.orEmpty()
                }
            val artistInfo = info.await()
            val header = octo.toArtistItem(artist, artistInfo)
            val sections = linkedMapOf<String, List<YTItem>>()
            sections["header"] = listOf(header)
            topSongs
                .await()
                .listedSongs()
                .map(octo::toSongItem)
                .takeIf { it.isNotEmpty() }
                ?.let { sections[getString(Res.string.top_tracks)] = it }
            artistAlbums(octo, artist)
                .takeIf { it.isNotEmpty() }
                ?.let { sections[getString(Res.string.albums)] = it }
            artistInfo.similarArtist
                .listedArtists()
                .map { octo.toArtistItem(it) }
                .takeIf { it.isNotEmpty() }
                ?.let { sections[getString(Res.string.octo_similar_artists)] = it }
            // Albums Octo is still finding are ones it found online, which Library songs only leaves out anyway.
            ArtistPageResult(sections, albumsPending = artist.octoAlbumsPending && !libraryOnly)
        }

    /** [page] with the artist's Albums section read again, for a page Octo was still finding albums for. */
    suspend fun artistWithMoreAlbums(
        artistId: String,
        page: ArtistPageResult,
    ): ArtistPageResult {
        val octo = client()
        val artist = octo.artist(OctoIds.artistId(artistId))
        val albums = artistAlbums(octo, artist)
        if (albums.isEmpty()) return page.copy(albumsPending = artist.octoAlbumsPending)
        val albumsTitle = getString(Res.string.albums)
        val similarTitle = getString(Res.string.octo_similar_artists)
        val sections = LinkedHashMap(page.sections)
        if (albumsTitle in sections) {
            sections[albumsTitle] = albums
        } else {
            // Keep the order artist() uses: Albums comes before Similar artists.
            val similar = sections.remove(similarTitle)
            sections[albumsTitle] = albums
            similar?.let { sections[similarTitle] = it }
        }
        return page.copy(sections = sections, albumsPending = artist.octoAlbumsPending)
    }

    private fun artistAlbums(
        octo: OctoClient,
        artist: OctoArtist,
    ): List<YTItem> =
        artist.album
            .listedAlbums()
            .sortedByDescending { it.year ?: 0 }
            .map(octo::toAlbumItem)

    suspend fun artistSongs(artistId: String): List<SongItem> {
        val octo = client()
        val artist = octo.artist(OctoIds.artistId(artistId))
        return coroutineScope {
            artist.album
                .listedAlbums()
                .map { album -> async { optional { octo.album(album.id).song }.orEmpty() } }
                .awaitAll()
                .flatten()
                .listedSongs()
                .map(octo::toSongItem)
        }
    }

    /** A playlist as the section map YouTubeRepository's playlist pages carry: its header item and its tracks. */
    suspend fun playlistSections(playlistId: String): Map<String, List<YTItem>> = playlistContent(playlistId).sections

    /** A playlist's sections, and for one of Octo's stations on a server that keeps stations going, its continuation. */
    suspend fun playlistContent(playlistId: String): OctoPlaylistContent {
        val octo = client()
        val playlist = octo.playlist(OctoIds.playlistId(playlistId))
        val tracks =
            playlist.entry.map(octo::toSongItem).let { songs ->
                val tokens = playlistEntryTokens(songs.map { it.id })
                songs.mapIndexed { index, song -> song.copy(playlistSetVideoId = tokens[index], playlistAddedOrder = index) }
            }
        val endless = playlist.octoGroup == STATION_GROUP && optional { octo.supports(OCTO_STATIONS) } == true
        return OctoPlaylistContent(
            sections =
                linkedMapOf(
                    OCTO_PLAYLIST_HEADER to listOf(octo.toPlaylistItem(playlist).copy(songCount = tracks.size.toString())),
                    OCTO_PLAYLIST_TRACKS to tracks,
                ),
            stationContinuation = "$STATION_CONTINUATION_PREFIX${playlist.id}".takeIf { endless },
        )
    }

    fun isStationContinuation(token: String): Boolean = token.startsWith(STATION_CONTINUATION_PREFIX)

    /** The station's next songs after the ones already loaded, or none once it has nothing new. */
    suspend fun stationSongs(
        continuation: String,
        loadedIds: List<String>,
    ): List<SongItem> {
        val stationId = continuation.removePrefix(STATION_CONTINUATION_PREFIX)
        val octo = client()
        val songs = octo.stationSongs(stationId, STATION_PAGE_SIZE, loadedIds).listedSongs().map(octo::toSongItem)
        val tokens = playlistEntryTokens(songs.map { it.id }, before = loadedIds)
        return songs.mapIndexed { index, song ->
            song.copy(playlistSetVideoId = tokens[index], playlistAddedOrder = loadedIds.size + index)
        }
    }

    /**
     * Liked songs: Octo's own Liked Songs list (every hearted song, newest first) when the server makes one, otherwise
     * the listener's starred songs. On Octo a heart is also what keeps a song in the library.
     */
    suspend fun likedSongSections(title: String): Map<String, List<YTItem>> {
        val octo = client()
        val liked = optional { octo.playlists() }?.firstOrNull { it.isLikedList }
        val songs = (liked?.let { octo.playlist(it.id).entry } ?: octo.starred().song).map(octo::toSongItem)
        return linkedMapOf(
            OCTO_PLAYLIST_HEADER to
                listOf(
                    PlaylistItem(
                        id = "LM",
                        title = title,
                        thumbnail = liked?.let { octo.thumbnail(it.coverArt ?: it.id) } ?: songs.firstOrNull()?.thumbnail,
                        songCount = songs.size.toString(),
                    ),
                ),
            OCTO_PLAYLIST_TRACKS to songs,
        )
    }

    suspend fun userPlaylists(): List<PlaylistItem> {
        val octo = client()
        return octo.playlists().ownPlaylists(octo.credentials.username).map(octo::toPlaylistItem)
    }

    /**
     * The library as the server holds it: the listener's own playlists, and every song, album and artist that is a
     * file on the server, plus albums and artists the listener starred that Octo found online. Songs and albums are
     * read a page at a time, as octo-player reads them.
     */
    suspend fun libraryItems(): List<YTItem> =
        coroutineScope {
            val octo = client()
            val playlists = async { octo.playlists().ownPlaylists(octo.credentials.username) }
            val starred = async { octo.starred() }
            val artists = async { octo.artists() }
            val albums = async { pagedAlbums(octo) }
            val songs = async { pagedSongs(octo) }
            val starredOnline = starred.await()
            val libraryAlbums = (albums.await() + starredOnline.album).distinctBy { it.id }
            val albumAddedAt = libraryAlbums.associate { it.id to octoAddedAt(it.created, it.starred) }
            // Subsonic gives artists no added date, so an artist counts as added with its first album on the server.
            val artistAddedAt = mutableMapOf<String, Long>()
            libraryAlbums.forEach { album ->
                val added = albumAddedAt[album.id] ?: return@forEach
                (album.artists.map { it.id } + listOfNotNull(album.artistId)).filter(String::isNotBlank).forEach { id ->
                    artistAddedAt[id] = artistAddedAt[id]?.let { minOf(it, added) } ?: added
                }
            }
            // Recently added keeps this order for items added at the same moment, such as an artist and its first
            // album. Artists come before albums here as in the stored library, so a sync does not move them.
            playlists.await().map { octo.toPlaylistItem(it).copy(libraryAddedAt = octoAddedAt(it.created)) } +
                songs.await().map { octo.toSongItem(it).copy(libraryAddedAt = octoAddedAt(it.created, it.starred)) } +
                (artists.await().filterNot { it.isExternal } + starredOnline.artist).distinctBy { it.id }.map {
                    octo.toArtistItem(it).copy(libraryAddedAt = artistAddedAt[it.id] ?: octoAddedAt(null, it.starred))
                } +
                libraryAlbums.map { octo.toAlbumItem(it).copy(libraryAddedAt = albumAddedAt[it.id]) }
        }

    // Every library song, by an empty search3 query paged through to its end.
    private suspend fun pagedSongs(octo: OctoClient): List<OctoSong> {
        val songs = mutableListOf<OctoSong>()
        var offset = 0
        while (offset < LIBRARY_MAX_ITEMS) {
            val page = octo.search("", artistCount = 0, albumCount = 0, songCount = LIBRARY_PAGE_SIZE, songOffset = offset).song
            page.filterNotTo(songs) { it.isExternal }
            if (page.size < LIBRARY_PAGE_SIZE) break
            offset += LIBRARY_PAGE_SIZE
        }
        return songs.distinctBy { it.id }
    }

    private suspend fun pagedAlbums(octo: OctoClient): List<OctoAlbum> {
        val albums = mutableListOf<OctoAlbum>()
        var offset = 0
        while (offset < LIBRARY_MAX_ITEMS) {
            val page = octo.albumList("alphabeticalByName", LIBRARY_PAGE_SIZE, offset)
            page.filterNotTo(albums) { it.isExternal }
            if (page.size < LIBRARY_PAGE_SIZE) break
            offset += LIBRARY_PAGE_SIZE
        }
        return albums
    }

    /**
     * Radio from a song: Octo mixes the library with songs it finds online, leaning toward new songs by [discovery].
     * A server with octoRadioFollowUp answers the first songs at once; the rest is fetched right away and handed over
     * by [continueRadio] through the page's continuation.
     */
    suspend fun radio(
        songId: String,
        discovery: Int = Settings.shared.octoRadioDiscovery,
    ): RadioQueuePage =
        coroutineScope {
            val octo = client()
            val level = discovery.coerceIn(0, 100)
            val seed = async { optional { octo.song(songId) } }
            val supported = octo.supports(OCTO_RADIO_FOLLOW_UP)
            val start =
                if (supported) {
                    octo.radioStart(songId, RADIO_PAGE_SIZE, level)
                } else {
                    OctoRadioStart(octo.similarSongs(songId, RADIO_PAGE_SIZE, level))
                }
            val first = start.song.filter { it.id != songId }
            val songs = (listOfNotNull(seed.await()) + first.listedSongs()).map(octo::toSongItem)
            val chips = if (supported) discoveryChips(level) else emptyList()
            val token = start.followUp?.trim()?.takeIf(String::isNotEmpty)
            if (token == null) return@coroutineScope RadioQueuePage(songs, chips, radioContinuation(songId, first))
            val rest = radioRestScope.async { radioRest(octo, token, songId, level, first) }
            radioRestLock.withLock {
                radioRests[token] = rest
                while (radioRests.size > RADIO_RESTS_KEPT) radioRests.remove(radioRests.keys.first())?.cancel()
            }
            RadioQueuePage(songs, chips, "$RADIO_REST_PREFIX$songId$RADIO_REST_SEPARATOR$token")
        }

    // The rest of a two-part radio: the follow-up, tried twice when the connection drops, then the whole radio again.
    private suspend fun radioRest(
        octo: OctoClient,
        token: String,
        seedId: String,
        discovery: Int,
        sent: List<OctoSong>,
    ): List<OctoSong> {
        val songs = claimRadioRest(octo, token) ?: optional { octo.similarSongs(seedId, RADIO_PAGE_SIZE, discovery) }.orEmpty()
        val sentIds = sent.mapTo(mutableSetOf(), OctoSong::id) + seedId
        val sentNames = sent.mapNotNullTo(mutableSetOf(), ::sameSongKey)
        return songs.filter { it.id !in sentIds && sameSongKey(it)?.let { key -> key !in sentNames } != false }.distinctBy { it.id }
    }

    private suspend fun claimRadioRest(
        octo: OctoClient,
        token: String,
    ): List<OctoSong>? {
        repeat(RADIO_FOLLOW_UP_ATTEMPTS) {
            try {
                return octo.radioFollowUp(token).ifEmpty { null }
            } catch (error: CancellationException) {
                throw error
            } catch (_: OctoException) {
                // The server refused the token, so asking again cannot help.
                return null
            } catch (_: HttpRequestTimeoutException) {
                // The server took too long once already; the whole radio again is quicker than waiting twice.
                return null
            } catch (_: SocketTimeoutException) {
                return null
            } catch (_: Exception) {
                // A dropped connection gets one more try.
            }
        }
        return null
    }

    // A found copy of a queued song comes back under another id, so the follow-up also drops songs by artist and title.
    private fun sameSongKey(song: OctoSong): String? {
        val title = song.title.trim().lowercase()
        if (title.isEmpty()) return null
        return song.artist
            .orEmpty()
            .trim()
            .lowercase() + "\u0000" + title
    }

    /** One chip per step of the discovery slider; the queue shows them as a slider and restarts the radio on a move. */
    private suspend fun discoveryChips(selected: Int): List<RadioQueueChip> {
        val percent = getString(Res.string.percent_symbol)
        val step = (selected / OCTO_DISCOVERY_STEP.toFloat()).roundToInt() * OCTO_DISCOVERY_STEP
        return (0..100 step OCTO_DISCOVERY_STEP).map { level ->
            RadioQueueChip(
                id = "$OCTO_DISCOVERY_CHIP_PREFIX$level",
                title = getString(Res.string.octo_radio_discovery_value, level, percent),
                playlistId = OCTO_DISCOVERY_PLAYLIST_ID,
                params = "$level",
                isSelected = level == step,
            )
        }
    }

    /**
     * The next batch of a radio, so a station keeps playing: songs like the last one the previous batch ended on.
     * The queue drops songs it already holds, and a token it has seen before ends the radio. The first continuation
     * of a two-part radio hands over the rest of it.
     */
    suspend fun continueRadio(continuation: String): RadioQueuePage {
        if (continuation.startsWith(RADIO_REST_PREFIX)) return handOverRadioRest(continuation.removePrefix(RADIO_REST_PREFIX))
        val seedId = continuation.removePrefix(RADIO_CONTINUATION_PREFIX).takeIf { it != continuation && it.isNotBlank() }
        if (seedId == null) return RadioQueuePage(emptyList(), chips = emptyList())
        val octo = client()
        val similar = octo.similarSongs(seedId, RADIO_PAGE_SIZE, Settings.shared.octoRadioDiscovery).filter { it.id != seedId }
        return RadioQueuePage(
            similar.listedSongs().map(octo::toSongItem),
            chips = emptyList(),
            continuation = radioContinuation(seedId, similar),
        )
    }

    private suspend fun handOverRadioRest(handOver: String): RadioQueuePage {
        val seedId = handOver.substringBefore(RADIO_REST_SEPARATOR)
        val token = handOver.substringAfter(RADIO_REST_SEPARATOR, "")
        if (seedId.isBlank()) return RadioQueuePage(emptyList(), chips = emptyList())
        val octo = client()
        val pending = radioRestLock.withLock { radioRests.remove(token) }
        // A rest that is no longer kept, after a restart or a newer radio, is fetched again as a whole radio.
        val rest =
            pending?.let { optional { it.await() } }
                ?: octo.similarSongs(seedId, RADIO_PAGE_SIZE, Settings.shared.octoRadioDiscovery).filter { it.id != seedId }
        // A radio with nothing after its first part keeps going from its seed.
        val continuation = radioContinuation(seedId, rest) ?: "$RADIO_CONTINUATION_PREFIX$seedId"
        return RadioQueuePage(rest.listedSongs().map(octo::toSongItem), chips = emptyList(), continuation = continuation)
    }

    private fun radioContinuation(
        seedId: String,
        songs: List<OctoSong>,
    ): String? = songs.lastOrNull { it.id != seedId }?.let { "$RADIO_CONTINUATION_PREFIX${it.id}" }

    suspend fun artistRadio(artistId: String): List<SongItem> {
        val octo = client()
        val id = OctoIds.artistId(artistId)
        val artist = octo.artist(id)
        val top =
            optional {
                if (octo.supports(OCTO_TOP_SONGS)) octo.artistTopSongs(artist.name, id) else octo.topSongs(artist.name, id)
            }.orEmpty()
        val seed = top.listedSongs().firstOrNull() ?: return emptyList()
        return (listOf(seed) + octo.similarSongs(seed.id, 50, Settings.shared.octoRadioDiscovery))
            .distinctBy { it.id }
            .listedSongs()
            .map(octo::toSongItem)
    }

    suspend fun songs(ids: List<String>): List<SongItem> {
        val octo = client()
        return coroutineScope {
            ids
                .distinct()
                .map { id -> async { optional { octo.toSongItem(octo.song(id)) } } }
                .awaitAll()
                .filterNotNull()
        }
    }

    suspend fun setStarred(
        songId: String,
        starred: Boolean,
    ): Boolean =
        optional {
            val octo = client()
            if (starred) octo.star(songIds = listOf(songId)) else octo.unstar(songIds = listOf(songId))
            true
        } ?: false

    suspend fun setAlbumStarred(
        albumId: String,
        starred: Boolean,
    ) {
        val octo = client()
        val id = OctoIds.albumId(albumId)
        if (starred) octo.star(albumIds = listOf(id)) else octo.unstar(albumIds = listOf(id))
    }

    suspend fun setArtistStarred(
        artistId: String,
        starred: Boolean,
    ) {
        val octo = client()
        val id = OctoIds.artistId(artistId)
        if (starred) octo.star(artistIds = listOf(id)) else octo.unstar(artistIds = listOf(id))
    }

    /** The listener's star rating of a song, 0 when unrated. */
    suspend fun songRating(songId: String): Int = client().song(songId).userRating ?: 0

    /** The server's record of a song's file, or of the copy it found online, for its details. */
    suspend fun songFile(songId: String): OctoSong = client().song(songId)

    suspend fun setSongRating(
        songId: String,
        rating: Int,
    ) = client().setRating(songId, rating)

    suspend fun createPlaylist(
        title: String,
        songIds: List<String> = emptyList(),
    ): String {
        val octo = client()
        val created = octo.createPlaylist(title, songIds)
        val id =
            created?.id
                ?: octo.playlists().lastOrNull { it.name == title && it.owner == octo.credentials.username }?.id
                ?: throw OctoException(0, "createPlaylist answered without a playlist")
        return OctoIds.playlist(id)
    }

    suspend fun renamePlaylist(
        playlistId: String,
        title: String,
    ) = client().updatePlaylist(OctoIds.playlistId(playlistId), name = title)

    suspend fun setPlaylistDescription(
        playlistId: String,
        description: String,
    ) = client().updatePlaylist(OctoIds.playlistId(playlistId), comment = description)

    suspend fun deletePlaylist(playlistId: String) {
        val id = OctoIds.playlistId(playlistId)
        // A list played online is the server's own read-only view of an import, which refuses deletePlaylist; turning
        // its streaming off is what removes it.
        val streamed =
            id
                .takeIf { it.startsWith(STREAMED_IMPORT_PREFIX) && importsAvailable() }
                ?.let { imports().lists.firstOrNull { list -> list.streamingPlaylistId == it } }
        if (streamed == null) {
            client().deletePlaylist(id)
            return
        }
        val result = setImportSwitch(streamed.id, OctoImportSwitch.Stream, false)
        check(result.ok) { result.message }
    }

    suspend fun addToPlaylist(
        playlistId: String,
        songIds: List<String>,
    ) = client().updatePlaylist(OctoIds.playlistId(playlistId), songIdsToAdd = songIds)

    /** Takes out [entries], given as entry tokens and song ids, wherever they are in the playlist now. */
    suspend fun removeFromPlaylist(
        playlistId: String,
        entries: List<Pair<String, String>>,
    ) {
        val octo = client()
        val id = OctoIds.playlistId(playlistId)
        val places = playlistEntryPlaces(octo.playlist(id).entry.map { it.id }, entries)
        if (places.isEmpty()) return
        octo.updatePlaylist(id, songIndexesToRemove = places.sortedDescending())
    }

    /** Moves the song of an entry token to before the one of [successor], or to the end. */
    suspend fun moveInPlaylist(
        playlistId: String,
        entry: String,
        successor: String?,
    ) {
        val octo = client()
        val id = OctoIds.playlistId(playlistId)
        val playlist = octo.playlist(id)
        val songIds = playlist.entry.map { it.id }

        fun placeOf(token: String): Int =
            playlistEntryPlaces(songIds, listOf(token to "")).singleOrNull()
                ?: throw OctoException(70, "The song is no longer in the playlist")

        val from = placeOf(entry)
        val to = successor?.let(::placeOf) ?: songIds.size
        val moved = songIds.toMutableList()
        moved.add(if (to > from) to - 1 else to, moved.removeAt(from))
        if (moved == songIds) return
        octo.replacePlaylistSongs(id, moved, ifChangedAt = playlist.changed.takeIf { octo.supports(OCTO_PLAYLIST_SONGS) })
    }

    suspend fun lyrics(songId: String): List<OctoStructuredLyrics> = client().lyricsBySongId(songId)

    /** Whether the server takes imports of its own (octoImports). */
    suspend fun importsAvailable(): Boolean = client().supports(OCTO_IMPORTS)

    suspend fun imports(): OctoImportOverview = client().imports()

    suspend fun importLink(url: String): OctoImportResult = client().importLink(url.trim())

    suspend fun importText(
        text: String,
        name: String?,
    ): OctoImportResult = client().importText(text, name?.trim())

    suspend fun setImportSwitch(
        listId: String,
        switch: OctoImportSwitch,
        on: Boolean,
    ): OctoImportResult = client().importAction(switch.action, listId, on)

    /** Reads a list from its source again, for lists that say they can be. */
    suspend fun refreshImport(listId: String): OctoImportResult = client().importAction("refresh", listId)

    /** Forgets an import; a playlist made from it stays. */
    suspend fun removeImport(listId: String): OctoImportResult = client().importAction("remove", listId)

    /** Whether the server shows its downloads and runs Find songs (octoAcquisitions). */
    suspend fun downloadsAvailable(): Boolean = client().supports(OCTO_ACQUISITIONS)

    /** What the server does with songs it found online; only Stream and save downloads them into the library. */
    suspend fun outsideMusic(): OctoOutsideMusic = OctoOutsideMusicState.refresh(client())

    suspend fun downloads(): List<OctoAcquisition> = client().acquisitions()

    suspend fun clearFinishedDownloads() = client().clearAcquisitions()

    suspend fun removeDownload(key: String) = client().removeAcquisition(key)

    suspend fun keepDownloadAnyway(key: String) = client().keepAcquisitionAnyway(key)

    suspend fun findSongs(songId: String): OctoFoundSongs = client().findSongs(songId)

    suspend fun foundSongs(search: String): OctoFoundSongs = client().foundSongs(search)

    suspend fun pickFoundSong(
        search: String,
        copy: String,
        anyway: Boolean,
    ): OctoPick = client().pickFoundSong(search, copy, anyway)

    suspend fun scrobble(
        songId: String,
        timeMs: Long,
        submission: Boolean,
    ) = client().scrobble(songId, timeMs, submission)
}
