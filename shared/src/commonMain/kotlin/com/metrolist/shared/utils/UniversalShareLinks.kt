package com.metrolist.shared.utils

import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.network.readTextLimited
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.youtube.logging.YtLogger
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.math.abs
import kotlin.time.Duration.Companion.seconds

// Octo songs have no public page, so sharing finds the same recording in the Apple Music catalog and hands out
// its song.link (album.link) page, which lets whoever opens it pick the music app they use. When no confident
// match is found, or the lookup fails, the share falls back to the plain title and artists from ShareUrls.
object UniversalShareLinks {
    private const val TAG = "UniversalShareLinks"
    private const val SEARCH_URL = "https://itunes.apple.com/search"
    private const val MAX_RESPONSE_BYTES = 512 * 1024
    private const val MAX_DURATION_DIFFERENCE_SECONDS = 5
    private val LOOKUP_TIMEOUT = 5.seconds

    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val cacheLock = Mutex()
    private val cache = mutableMapOf<String, String>()

    fun shareSong(
        song: SongItem,
        deliver: (String) -> Unit,
    ) {
        scope.launch { deliver(song(song)) }
    }

    fun shareAlbum(
        album: AlbumItem,
        deliver: (String) -> Unit,
    ) {
        scope.launch { deliver(album(album)) }
    }

    suspend fun song(song: SongItem): String {
        val title = song.title
        val artist =
            song.artists
                .firstOrNull()
                ?.name
                .orEmpty()
        val link =
            if (song.isLocal) {
                null
            } else {
                cached("song|$title|$artist|${song.album?.name}") {
                    search(term = "$title $artist", entity = "song")
                        .filter { it.kind == "song" && it.trackId > 0 }
                        .filter { sameName(it.trackName, title) && sameArtist(it.artistName, artist) }
                        .filter { result ->
                            val expected = song.duration ?: return@filter true
                            val found = result.trackTimeMillis?.div(1000) ?: return@filter true
                            abs(found - expected) <= MAX_DURATION_DIFFERENCE_SECONDS
                        }.sortedByDescending { result -> song.album?.name?.let { sameName(result.collectionName.orEmpty(), it) } == true }
                        .firstOrNull()
                        ?.let { "https://song.link/i/${it.trackId}" }
                }
            }
        return link ?: ShareUrls.song(song)
    }

    suspend fun album(album: AlbumItem): String {
        val title = album.title
        val artist =
            album.artists
                .firstOrNull()
                ?.name
                .orEmpty()
        val link =
            cached("album|$title|$artist") {
                search(term = "$title $artist", entity = "album")
                    .filter { it.collectionType == "Album" && (it.collectionId ?: 0) > 0 }
                    .firstOrNull { sameName(it.collectionName.orEmpty(), title) && sameArtist(it.artistName, artist) }
                    ?.let { "https://album.link/i/${it.collectionId}" }
            }
        return link ?: ShareUrls.album(album)
    }

    private suspend fun cached(
        key: String,
        resolve: suspend () -> String?,
    ): String? {
        cacheLock.withLock { cache[key] }?.let { return it }
        val link = withTimeoutOrNull(LOOKUP_TIMEOUT) { resolve() } ?: return null
        cacheLock.withLock { cache[key] = link }
        return link
    }

    private suspend fun search(
        term: String,
        entity: String,
    ): List<CatalogResult> {
        // The catalog search needs a storefront; without the user's content country or a system country there is
        // nothing to search, and the share keeps its plain text.
        val country =
            Settings.shared.lastResolvedContentCountry
                .ifBlank { systemCountryCode() }
                .takeIf(String::isNotBlank) ?: return emptyList()
        return try {
            val response =
                GlobalYouTube.client
                    .prepareGet(SEARCH_URL) {
                        parameter("term", term)
                        parameter("entity", entity)
                        parameter("country", country)
                        parameter("limit", 25)
                    }.readTextLimited(MAX_RESPONSE_BYTES)
            val body = response.body
            if (!response.status.isSuccess() || body.isNullOrBlank()) {
                YtLogger.w(TAG, "Catalog search skipped: status=${response.status}")
                emptyList()
            } else {
                json.decodeFromString<CatalogResponse>(body).results
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            YtLogger.w(TAG, "Catalog search failed (${e::class.simpleName})")
            emptyList()
        }
    }

    private fun sameName(
        found: String,
        expected: String,
    ): Boolean = normalize(found).let { it.isNotEmpty() && it == normalize(expected) }

    // Catalogs often list every performer ("A & B"), while the library may hold only the first.
    private fun sameArtist(
        found: String,
        expected: String,
    ): Boolean {
        val wanted = normalize(expected)
        return wanted.isNotEmpty() && normalize(found).contains(wanted)
    }

    private val BRACKETED = Regex("""[(\[][^)\]]*[)\]]""")
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")

    private fun normalize(text: String): String =
        text
            .lowercase()
            .replace(BRACKETED, " ")
            .replace(NON_WORD, " ")
            .trim()
}

@Serializable
private data class CatalogResponse(
    val results: List<CatalogResult> = emptyList(),
)

@Serializable
private data class CatalogResult(
    val kind: String? = null,
    val collectionType: String? = null,
    val trackId: Long = 0,
    val collectionId: Long? = null,
    val trackName: String = "",
    val artistName: String = "",
    val collectionName: String? = null,
    val trackTimeMillis: Long? = null,
)
