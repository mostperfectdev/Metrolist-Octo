package com.metrolist.shared.db

import com.metrolist.innertubex.InnerTube
import com.metrolist.shared.api.PlaylistNotFoundException
import com.metrolist.shared.api.YouTubeRepository
import com.metrolist.shared.auth.YouTubeSyncState
import com.metrolist.shared.db.entities.PlaylistEntity
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playlist.LibraryDeletionTracker
import com.metrolist.shared.playlist.appendPlaylistSongs
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.storage.DownloadedPlaylists
import com.metrolist.shared.youtube.playback.PlaybackNetworkState
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.russhwolf.settings.MapSettings
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlaylistMembershipRepairTest {
    private lateinit var path: Path
    private lateinit var database: MusicDatabase
    private lateinit var client: HttpClient
    private lateinit var repository: YouTubeRepository
    private lateinit var previousNetwork: PlaybackNetworkState
    private val requests = mutableListOf<String>()
    private var failContinuation = false
    private var missingHeaders = emptySet<String>()
    private var notFound = emptySet<String>()
    private var beforeResponse: suspend (String) -> Unit = {}

    @BeforeTest
    fun setUp() {
        Settings.replaceSharedForTest(Settings(MapSettings()))
        YouTubeSyncState.clear()
        LibraryDeletionTracker.clear()
        previousNetwork = PlaybackNetworkStateStore.current
        PlaybackNetworkStateStore.publish(previousNetwork.copy(connected = true))
        path = Files.createTempFile("playlist-membership-repair", ".db")
        Files.delete(path)
        database = getDesktopDatabaseBuilder(path.toFile()).build()
        client =
            HttpClient(
                MockEngine { request ->
                    val payload = Json.parseToJsonElement((request.body as TextContent).text).jsonObject
                    val continuation = payload["continuation"]?.jsonPrimitive?.content
                    val key = continuation ?: payload["browseId"]!!.jsonPrimitive.content
                    requests += key
                    beforeResponse(key)
                    val body =
                        if (key in missingHeaders) {
                            "{}"
                        } else if (continuation == null) {
                            """{"header":{"musicDetailHeaderRenderer":{"title":{"simpleText":"Playlist"}}},"contents":{"sectionListRenderer":{"contents":[{"musicPlaylistShelfRenderer":{"contents":[${row(
                                "first",
                            )}],"continuations":[{"nextContinuationData":{"continuation":"next"}}]}}]}}}"""
                        } else {
                            """{"continuationContents":{"musicPlaylistShelfContinuation":{"contents":[${row("second")}]}}}"""
                        }
                    respond(
                        body,
                        when {
                            key in notFound -> HttpStatusCode.NotFound
                            continuation != null && failContinuation -> HttpStatusCode.BadRequest
                            else -> HttpStatusCode.OK
                        },
                        headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                },
            ) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
        repository = YouTubeRepository(InnerTube(client, retryDelay = {}), databaseProvider = { database })
    }

    @AfterTest
    fun tearDown() {
        client.close()
        database.close()
        Files.deleteIfExists(path)
        LibraryDeletionTracker.clear()
        PlaybackNetworkStateStore.publish(previousNetwork)
        YouTubeSyncState.clear()
        Settings.replaceSharedForTest(null)
    }

    @Test
    fun skipsLocalDeletedAndCompletelyCachedPlaylists() =
        runBlocking {
            val items = listOf("PLlocal", "PLdeleted", "PLcomplete", "PLempty").map { PlaylistItem(it, it, null) }
            database.dao().insert(PlaylistEntity(id = "PLlocal", name = "Local", browseId = "PLlocal", isLocal = true))
            database.syncRemotePlaylists(items.drop(1))
            LibraryDeletionTracker.trackDeletedPlaylist("PLdeleted")
            database.cacheRemotePlaylist("PLcomplete", items[2], listOf(song(), song().copy(playlistSetVideoId = "second")))
            database.syncRemotePlaylists(listOf(items[2].copy(songCount = "1")))
            database.cacheRemotePlaylist("PLempty", items[3], emptyList())

            database.repairRemotePlaylistMembership(repository, items) { true }

            assertTrue(requests.isEmpty())
            assertEquals(0, database.dao().localPlaylistSongCount("PLlocal"))
        }

    private fun song() = SongItem("song", "Song", null, emptyList(), null, playlistSetVideoId = "first")

    private fun row(occurrence: String) =
        """{"musicResponsiveListItemRenderer":{"flexColumns":[{"musicResponsiveListItemFlexColumnRenderer":{"text":{"runs":[{"text":"Song"}]}}}],"playlistItemData":{"videoId":"song","playlistSetVideoId":"$occurrence"}}}"""
}
