/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import androidx.compose.ui.text.intl.Locale
import com.metrolist.shared.network.bodyAsTextLimited
import com.metrolist.shared.utils.md5Hex
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.URLBuilder
import io.ktor.http.appendPathSegments
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.concurrent.Volatile
import kotlin.random.Random

const val OCTO_API_VERSION = "1.16.1"
private const val OCTO_RESPONSE_LIMIT = 16 * 1024 * 1024

// Octo gives the apps that name themselves Octo plain covers for songs it found online, since they badge those songs
// themselves, and streams such a song from a lossless copy it already holds instead of from YouTube.
private const val OCTO_CLIENT_NAME = "Octo"

// Octo takes a star from its own apps as "add to the library" only. Metrolist's like and save also mean favorite, so
// stars go out under Metrolist's own name, which has Octo favorite the library copy and list the song as starred.
private const val FAVORITING_CLIENT_NAME = "Metrolist"

// The extensions an Octo server lists in getOpenSubsonicExtensions when it supports them.
const val OCTO_TOP_SONGS = "octoTopSongs"
const val OCTO_STATIONS = "octoStations"
const val OCTO_SONG_FIX = "octoSongFix"
const val OCTO_RADIO_FOLLOW_UP = "octoRadioFollowUp"
const val OCTO_TRANSCODE_OFFSET = "transcodeOffset"
const val OCTO_CONNECT = "octoConnect"
const val OCTO_PLAYLIST_SONGS = "octoPlaylistSongs"

// The radio follow-up waits for Octo to finish the mix, so it may take far longer than an ordinary call.
private const val RADIO_FOLLOW_UP_TIMEOUT_MS = 45_000L

/**
 * Subsonic token credentials: md5(password + salt) and the salt. The same pair is reused for every request so
 * signed artwork and stream URLs stay stable for caching; the password itself is never kept.
 */
data class OctoCredentials(
    val username: String,
    val token: String,
    val salt: String,
) {
    companion object {
        fun fromPassword(
            username: String,
            password: String,
        ): OctoCredentials {
            val salt = Random.nextBytes(12).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
            return OctoCredentials(username, md5Hex(password + salt), salt)
        }
    }
}

/** Normalizes what a person typed as the server address: adds a scheme and drops trailing slashes and a /rest suffix. */
fun normalizeOctoServerUrl(input: String): String? {
    val trimmed = input.trim().trimEnd('/')
    if (trimmed.isBlank()) return null
    val withScheme =
        if (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
    val withoutRest = withScheme.removeSuffix("/rest").trimEnd('/')
    return runCatching { URLBuilder(withoutRest).buildString() }.getOrNull()?.trimEnd('/')
}

class OctoClient(
    private val http: HttpClient,
    val baseUrl: String,
    val credentials: OctoCredentials,
) {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            coerceInputValues = true
            explicitNulls = false
        }

    @Volatile private var knownExtensions: Set<String>? = null

    fun url(
        endpoint: String,
        params: List<Pair<String, String>> = emptyList(),
        json: Boolean = true,
        signed: Boolean = true,
        client: String = OCTO_CLIENT_NAME,
    ): String =
        URLBuilder(baseUrl)
            .apply {
                appendPathSegments("rest", endpoint)
                if (signed) appendCredentials()
                parameters.append("v", OCTO_API_VERSION)
                parameters.append("c", client)
                if (json) parameters.append("f", "json")
                params.forEach { (key, value) -> parameters.append(key, value) }
            }.buildString()

    private fun URLBuilder.appendCredentials() {
        parameters.append("u", credentials.username)
        parameters.append("t", credentials.token)
        parameters.append("s", credentials.salt)
    }

    /** An artwork address without credentials, safe to store and share; [signArtworkUrl] signs it for loading. */
    fun coverArtUrl(
        coverArt: String,
        size: Int = 544,
    ): String = url("getCoverArt", listOf("id" to coverArt, "size" to "$size"), json = false, signed = false)

    /** Adds this server's credentials to one of its unsigned artwork addresses; null for any other address. */
    fun signArtworkUrl(address: String): String? {
        val coverArtPrefix = baseUrl.trimEnd('/') + "/rest/getCoverArt"
        if (!address.startsWith(coverArtPrefix)) return null
        val builder = runCatching { URLBuilder(address) }.getOrNull() ?: return null
        if (builder.parameters.contains("t") || builder.parameters.contains("apiKey")) return null
        // Addresses stored by earlier versions name the client Metrolist, which would get the badged cover.
        builder.parameters["c"] = OCTO_CLIENT_NAME
        return builder.apply { appendCredentials() }.buildString()
    }

    /**
     * The bitrate cap a stream address from [streamUrl] asks this server for; 0 for the original file, null when the
     * address is not one of this server's streams.
     */
    fun streamMaxBitRate(address: String): Int? {
        if (!address.startsWith(baseUrl.trimEnd('/') + "/rest/stream")) return null
        val builder = runCatching { URLBuilder(address) }.getOrNull() ?: return null
        return builder.parameters["maxBitRate"]?.toIntOrNull() ?: 0
    }

    /** Octo streams library files and songs it found online alike; `maxBitRate` 0 asks for the original file. */
    fun streamUrl(
        id: String,
        maxBitRate: Int = 0,
        format: String? = null,
        estimateContentLength: Boolean = false,
    ): String =
        url(
            "stream",
            buildList {
                add("id" to id)
                if (maxBitRate > 0) add("maxBitRate" to "$maxBitRate")
                format?.let { add("format" to it) }
                if (estimateContentLength) add("estimateContentLength" to "true")
            },
            json = false,
        )

    /**
     * The type and whole length the server sends a stream address as, read from its first byte. Marked as a scout
     * read, as octo-player marks it, so Octo does not count it as a play.
     */
    suspend fun probeStream(address: String): OctoStreamProbe =
        http
            .prepareGet(address) {
                header(HttpHeaders.Range, "bytes=0-0")
                header(OCTO_PURPOSE_HEADER, "scout")
            }.execute { response ->
                if (!response.status.isSuccess()) return@execute OctoStreamProbe(null, null, byteRanges = false)
                val type =
                    response.headers[HttpHeaders.ContentType]
                        ?.substringBefore(';')
                        ?.trim()
                        ?.lowercase()
                        ?.takeIf { it.startsWith("audio/") }
                val length =
                    if (response.status == HttpStatusCode.PartialContent) {
                        response.headers[HttpHeaders.ContentRange]
                            ?.substringAfterLast('/')
                            ?.trim()
                            ?.toLongOrNull()
                    } else {
                        response.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                    }
                OctoStreamProbe(type, length?.takeIf { it > 0L }, byteRanges = response.status == HttpStatusCode.PartialContent)
            }

    // `form` goes in a POST body instead of the address, for values too long for a URL.
    private suspend fun call(
        endpoint: String,
        params: List<Pair<String, String>> = emptyList(),
        form: List<Pair<String, String>>? = null,
        timeoutMillis: Long? = null,
        client: String = OCTO_CLIENT_NAME,
    ): JsonObject {
        val statement =
            if (form == null) {
                http.prepareGet(url(endpoint, params, client = client)) {
                    header(OCTO_LANGUAGE_HEADER, Locale.current.toLanguageTag())
                    timeoutMillis?.let {
                        timeout {
                            requestTimeoutMillis = it
                            socketTimeoutMillis = it
                        }
                    }
                }
            } else {
                http.preparePost(url(endpoint, params, client = client)) {
                    header(OCTO_LANGUAGE_HEADER, Locale.current.toLanguageTag())
                    setBody(FormDataContent(Parameters.build { form.forEach { (key, value) -> append(key, value) } }))
                }
            }
        val text =
            statement.execute { response ->
                if (!response.status.isSuccess()) {
                    throw OctoException(
                        0,
                        "HTTP ${response.status.value}",
                        httpStatus = response.status.value,
                    )
                }
                response.bodyAsTextLimited(OCTO_RESPONSE_LIMIT) ?: throw OctoException(0, "Response too large")
            }
        val body =
            runCatching { json.parseToJsonElement(text).jsonObject["subsonic-response"]?.jsonObject }.getOrNull()
                ?: throw OctoException(0, "Not a Subsonic server", isNotMusicServer = true)
        if (body["status"]?.jsonPrimitive?.contentOrNull != "ok") {
            val error = body["error"]?.let { json.decodeFromJsonElement<OctoError>(it) } ?: OctoError()
            throw OctoException(error.code, error.message)
        }
        return body
    }

    private suspend fun <T> get(
        endpoint: String,
        params: List<Pair<String, String>>,
        key: String,
        serializer: DeserializationStrategy<T>,
        default: T,
    ): T = call(endpoint, params)[key]?.let { json.decodeFromJsonElement(serializer, it) } ?: default

    private suspend fun <T> require(
        endpoint: String,
        params: List<Pair<String, String>>,
        key: String,
        serializer: DeserializationStrategy<T>,
    ): T =
        call(endpoint, params)[key]?.let { json.decodeFromJsonElement(serializer, it) }
            ?: throw OctoException(70, "$endpoint answered without $key")

    suspend fun ping() {
        call("ping")
    }

    /**
     * One Octo Connect call: [body] as JSON, answered with the `octoConnect` object. Every call names this install with
     * [deviceId], as Connect requires.
     */
    suspend fun connectCall(
        endpoint: String,
        deviceId: String,
        body: JsonElement? = null,
    ): JsonObject {
        val statement =
            http.preparePost(url(endpoint, client = OCTO_CLIENT_NAME)) {
                header(OCTO_DEVICE_ID_HEADER, deviceId)
                header(OCTO_LANGUAGE_HEADER, Locale.current.toLanguageTag())
                setBody(TextContent(body?.toString() ?: "{}", ContentType.Application.Json))
            }
        val text =
            statement.execute { response ->
                if (!response.status.isSuccess()) {
                    throw OctoException(0, "HTTP ${response.status.value}", httpStatus = response.status.value)
                }
                response.bodyAsTextLimited(OCTO_RESPONSE_LIMIT) ?: throw OctoException(0, "Response too large")
            }
        val answer =
            runCatching { json.parseToJsonElement(text).jsonObject["subsonic-response"]?.jsonObject }.getOrNull()
                ?: throw OctoException(0, "Not a Subsonic server", isNotMusicServer = true)
        if (answer["status"]?.jsonPrimitive?.contentOrNull != "ok") {
            val error = answer["error"]?.let { json.decodeFromJsonElement<OctoError>(it) } ?: OctoError()
            throw OctoException(error.code, error.message)
        }
        return answer["octoConnect"]?.jsonObject ?: JsonObject(emptyMap())
    }

    /**
     * Reads this install's Octo Connect event stream until it ends, handing each event's name and data to [onEvent].
     * Returns when the server closes the stream; throws when it refuses or the connection drops.
     */
    suspend fun connectEvents(
        deviceId: String,
        deviceName: String,
        onEvent: suspend (event: String, data: String) -> Unit,
    ) {
        http
            .prepareGet(url("octoConnectEvents", client = OCTO_CLIENT_NAME)) {
                header(OCTO_DEVICE_ID_HEADER, deviceId)
                header(OCTO_DEVICE_NAME_HEADER, deviceName.encodeURLParameter())
                header(OCTO_LANGUAGE_HEADER, Locale.current.toLanguageTag())
                header(HttpHeaders.Accept, "text/event-stream")
                timeout {
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    // The server sends a keepalive at least every 20 s.
                    socketTimeoutMillis = CONNECT_STREAM_SILENCE_MS
                }
            }.execute { response ->
                val type = response.contentType()
                if (!response.status.isSuccess() || type?.match(ContentType.Text.EventStream) != true) {
                    val text = response.bodyAsTextLimited(OCTO_RESPONSE_LIMIT).orEmpty()
                    val error =
                        runCatching {
                            json
                                .parseToJsonElement(text)
                                .jsonObject["subsonic-response"]
                                ?.jsonObject
                                ?.get("error")
                                ?.let { json.decodeFromJsonElement<OctoError>(it) }
                        }.getOrNull()
                    throw OctoException(
                        error?.code ?: 0,
                        error?.message ?: "HTTP ${response.status.value}",
                        httpStatus = response.status.value,
                    )
                }
                val channel = response.bodyAsChannel()
                var event = ""
                val data = StringBuilder()
                while (true) {
                    val line = channel.readUTF8Line() ?: break
                    when {
                        line.isEmpty() -> {
                            if (event.isNotEmpty() || data.isNotEmpty()) onEvent(event.ifEmpty { "message" }, data.toString())
                            event = ""
                            data.clear()
                        }

                        line.startsWith(":") -> {
                            Unit
                        }

                        line.startsWith("event:") -> {
                            event = line.removePrefix("event:").trim()
                        }

                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.removePrefix("data:").removePrefix(" "))
                        }
                    }
                }
            }
    }

    /** The extensions the server lists now; none when it could not be asked. */
    suspend fun extensions(): List<OctoExtension> {
        val listed =
            orWhenFailed(emptyList()) {
                get(
                    "getOpenSubsonicExtensions",
                    emptyList(),
                    "openSubsonicExtensions",
                    ListSerializer(OctoExtension.serializer()),
                    emptyList(),
                )
            }
        if (listed.isNotEmpty()) knownExtensions = listed.mapTo(mutableSetOf()) { it.name }
        OctoOutsideMusicState.update(this, listed)
        return listed
    }

    /** Whether the server lists the extension [name]. Its list is read once, and again until a read succeeds. */
    suspend fun supports(name: String): Boolean {
        if (knownExtensions == null) extensions()
        return name in knownExtensions.orEmpty()
    }

    private suspend fun <T> orWhenFailed(
        default: T,
        block: suspend () -> T,
    ): T =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            default
        }

    suspend fun search(
        query: String,
        artistCount: Int = 10,
        albumCount: Int = 20,
        songCount: Int = 40,
        songOffset: Int = 0,
        albumOffset: Int = 0,
        artistOffset: Int = 0,
    ): OctoSearchResult =
        get(
            "search3",
            listOf(
                "query" to query,
                "artistCount" to "$artistCount",
                "albumCount" to "$albumCount",
                "songCount" to "$songCount",
                "songOffset" to "$songOffset",
                "albumOffset" to "$albumOffset",
                "artistOffset" to "$artistOffset",
            ),
            "searchResult3",
            OctoSearchResult.serializer(),
            OctoSearchResult(),
        )

    suspend fun albumList(
        type: String,
        size: Int = 20,
        offset: Int = 0,
    ): List<OctoAlbum> =
        get(
            "getAlbumList2",
            listOf("type" to type, "size" to "$size", "offset" to "$offset"),
            "albumList2",
            OctoAlbumList.serializer(),
            OctoAlbumList(),
        ).album

    suspend fun albumsByGenre(
        genre: String,
        size: Int = 20,
        offset: Int = 0,
    ): List<OctoAlbum> =
        get(
            "getAlbumList2",
            listOf("type" to "byGenre", "genre" to genre, "size" to "$size", "offset" to "$offset"),
            "albumList2",
            OctoAlbumList.serializer(),
            OctoAlbumList(),
        ).album

    suspend fun genres(): List<OctoGenre> = get("getGenres", emptyList(), "genres", OctoGenres.serializer(), OctoGenres()).genre

    suspend fun songsByGenre(
        genre: String,
        count: Int = 50,
        offset: Int = 0,
    ): List<OctoSong> =
        get(
            "getSongsByGenre",
            listOf("genre" to genre, "count" to "$count", "offset" to "$offset"),
            "songsByGenre",
            OctoSongList.serializer(),
            OctoSongList(),
        ).song

    suspend fun album(id: String): OctoAlbum = require("getAlbum", listOf("id" to id), "album", OctoAlbum.serializer())

    suspend fun artist(id: String): OctoArtist = require("getArtist", listOf("id" to id), "artist", OctoArtist.serializer())

    suspend fun artists(): List<OctoArtist> =
        get("getArtists", emptyList(), "artists", OctoArtists.serializer(), OctoArtists()).index.flatMap { it.artist }

    suspend fun artistInfo(
        id: String,
        similar: Int = 12,
    ): OctoArtistInfo =
        orWhenFailed(OctoArtistInfo()) {
            get("getArtistInfo2", listOf("id" to id, "count" to "$similar"), "artistInfo2", OctoArtistInfo.serializer(), OctoArtistInfo())
        }

    suspend fun topSongs(
        artistName: String,
        artistId: String?,
        count: Int = 20,
    ): List<OctoSong> =
        get(
            "getTopSongs",
            buildList {
                add("artist" to artistName)
                add("count" to "$count")
                artistId?.let { add("id" to it) }
            },
            "topSongs",
            OctoSongList.serializer(),
            OctoSongList(),
        ).song

    /** Octo's ranked songs for an artist, including songs found online. Needs the octoTopSongs extension. */
    suspend fun artistTopSongs(
        artistName: String,
        artistId: String?,
        count: Int = 20,
    ): List<OctoSong> =
        get(
            "getArtistTopSongs",
            buildList {
                add("artist" to artistName)
                add("count" to "$count")
                artistId?.let { add("id" to it) }
            },
            "topSongs",
            OctoTopSongs.serializer(),
            OctoTopSongs(),
        ).entry.mapNotNull { it.song }

    /** The chart of the moment. Needs the octoTopSongs extension. */
    suspend fun topChart(count: Int = 30): OctoTopSongs =
        get("getTopChart", listOf("count" to "$count"), "topSongs", OctoTopSongs.serializer(), OctoTopSongs())

    suspend fun song(id: String): OctoSong = require("getSong", listOf("id" to id), "song", OctoSong.serializer())

    suspend fun playlists(): List<OctoPlaylist> =
        get("getPlaylists", emptyList(), "playlists", OctoPlaylists.serializer(), OctoPlaylists()).playlist

    suspend fun playlist(id: String): OctoPlaylist = require("getPlaylist", listOf("id" to id), "playlist", OctoPlaylist.serializer())

    /** What Octo is downloading for the listener, newest first (octoAcquisitions). */
    suspend fun acquisitions(): List<OctoAcquisition> =
        get("getAcquisitions", emptyList(), "acquisitions", OctoAcquisitions.serializer(), OctoAcquisitions()).acquisition

    /** Takes the listener's finished downloads off their list. */
    suspend fun clearAcquisitions() {
        call("clearAcquisitions")
    }

    /** Takes back the listener's own heart on a download that still waits. */
    suspend fun removeAcquisition(key: String) {
        call("removeAcquisition", listOf("key" to key))
    }

    /** Keeps a held download anyway, one whose check was not sure of it. */
    suspend fun keepAcquisitionAnyway(key: String) {
        call("keepAcquisitionAnyway", listOf("key" to key))
    }

    /** Starts a Find songs search for a library or outside song; it runs on and getFoundSongs follows it. */
    suspend fun findSongs(songId: String): OctoFoundSongs =
        require("findSongs", listOf("id" to songId), "foundSongs", OctoFoundSongs.serializer())

    suspend fun foundSongs(search: String): OctoFoundSongs =
        require("getFoundSongs", listOf("search" to search), "foundSongs", OctoFoundSongs.serializer())

    /** Fetches one copy a search listed. Without `anyway` a copy that would replace a better library one asks first. */
    suspend fun pickFoundSong(
        search: String,
        copy: String,
        anyway: Boolean,
    ): OctoPick =
        require(
            "pickFoundSong",
            listOf("search" to search, "copy" to copy, "anyway" to "$anyway"),
            "pick",
            OctoPick.serializer(),
        )

    /** What Fix this song can do for a song: replace it, ask the owner, or put back the copy from before a swap. */
    suspend fun songFixOptions(id: String): OctoSongFixOptions =
        require("getSongFixOptions", listOf("id" to id), "songFixOptions", OctoSongFixOptions.serializer())

    /** Starts a fix: `replace` with what is wrong, `putBack`, or `requestFix` for a family member without the right. */
    suspend fun fixSong(
        id: String,
        action: String,
        issue: String? = null,
        mismatch: String? = null,
        note: String? = null,
    ): OctoSongFixStatus {
        val form =
            buildList {
                add("id" to id)
                add("action" to action)
                issue?.let { add("issue" to it) }
                mismatch?.let { add("mismatch" to it) }
                note?.trim()?.takeIf(String::isNotEmpty)?.let { add("note" to it) }
            }
        return call("fixSong", form = form)["songFix"]
            ?.let { json.decodeFromJsonElement(OctoSongFixStatus.serializer(), it) }
            ?: throw OctoException(70, "fixSong answered without songFix")
    }

    suspend fun songFixStatus(
        fixId: String?,
        songId: String,
    ): OctoSongFixStatus =
        require(
            "getSongFixStatus",
            fixId?.takeIf(String::isNotBlank)?.let { listOf("fixId" to it) } ?: listOf("id" to songId),
            "songFix",
            OctoSongFixStatus.serializer(),
        )

    /**
     * More songs of a station (octoStations): its own songs first, then new songs of its kind for as long as it is asked,
     * none of the `after` ids. They go in the form so a long queue does not overflow the URL.
     */
    suspend fun stationSongs(
        id: String,
        count: Int,
        after: List<String>,
    ): List<OctoSong> =
        call("getStationSongs", listOf("id" to id, "count" to "$count"), form = after.map { "after" to it })["stationSongs"]
            ?.let { json.decodeFromJsonElement(OctoPlaylist.serializer(), it).entry }
            .orEmpty()

    /**
     * Songs like the given one. `octoMix=client` asks Octo for its own order of fit; other servers ignore it, as they
     * ignore [discovery], which leans Octo's radio from library songs (0) toward songs never heard (100).
     */
    suspend fun similarSongs(
        id: String,
        count: Int = 50,
        discovery: Int? = null,
    ): List<OctoSong> =
        get(
            "getSimilarSongs2",
            radioParams(id, count, discovery),
            "similarSongs2",
            OctoSongList.serializer(),
            OctoSongList(),
        ).song

    /**
     * A radio in two parts (octoRadioFollowUp): the first songs at once and a token for [radioFollowUp]. A server
     * without the extension answers the whole radio and no token.
     */
    suspend fun radioStart(
        id: String,
        count: Int,
        discovery: Int?,
    ): OctoRadioStart =
        get(
            "getSimilarSongs2",
            radioParams(id, count, discovery) + ("octoProgressive" to "true"),
            "similarSongs2",
            OctoRadioStart.serializer(),
            OctoRadioStart(),
        )

    /** The whole radio a [radioStart] token stands for, once Octo has finished it. */
    suspend fun radioFollowUp(token: String): List<OctoSong> =
        call("getSimilarSongs2", listOf("octoFollowUp" to token), timeoutMillis = RADIO_FOLLOW_UP_TIMEOUT_MS)["similarSongs2"]
            ?.let { json.decodeFromJsonElement(OctoSongList.serializer(), it).song }
            .orEmpty()

    private fun radioParams(
        id: String,
        count: Int,
        discovery: Int?,
    ): List<Pair<String, String>> =
        buildList {
            add("id" to id)
            add("count" to "$count")
            add("octoMix" to "client")
            discovery?.coerceIn(0, 100)?.let { percent ->
                add("octoDiscovery" to "$percent")
                // At 100 the listener asked for new songs only, which octo-player says outright.
                if (percent == 100) add("octoOutsideOnly" to "true")
            }
        }

    suspend fun randomSongs(size: Int = 50): List<OctoSong> =
        get("getRandomSongs", listOf("size" to "$size"), "randomSongs", OctoSongList.serializer(), OctoSongList()).song

    suspend fun starred(): OctoStarred = get("getStarred2", emptyList(), "starred2", OctoStarred.serializer(), OctoStarred())

    /** Starring a song Octo found online also asks Octo to download it into the library. */
    suspend fun star(
        songIds: List<String> = emptyList(),
        albumIds: List<String> = emptyList(),
        artistIds: List<String> = emptyList(),
    ) {
        call(
            "star",
            songIds.map { "id" to it } + albumIds.map { "albumId" to it } + artistIds.map { "artistId" to it },
            client = FAVORITING_CLIENT_NAME,
        )
    }

    suspend fun unstar(
        songIds: List<String> = emptyList(),
        albumIds: List<String> = emptyList(),
        artistIds: List<String> = emptyList(),
    ) {
        call(
            "unstar",
            songIds.map { "id" to it } + albumIds.map { "albumId" to it } + artistIds.map { "artistId" to it },
            client = FAVORITING_CLIENT_NAME,
        )
    }

    /** The listener's 1 to 5 star rating of a song, album or artist; 0 removes it. */
    suspend fun setRating(
        id: String,
        rating: Int,
    ) {
        call("setRating", listOf("id" to id, "rating" to "$rating"))
    }

    suspend fun scrobble(
        id: String,
        timeMs: Long,
        submission: Boolean,
    ) {
        call("scrobble", listOf("id" to id, "time" to "$timeMs", "submission" to "$submission"))
    }

    suspend fun lyricsBySongId(id: String): List<OctoStructuredLyrics> =
        get("getLyricsBySongId", listOf("id" to id), "lyricsList", OctoLyricsList.serializer(), OctoLyricsList()).structuredLyrics

    suspend fun createPlaylist(
        name: String,
        songIds: List<String>,
    ): OctoPlaylist? =
        call("createPlaylist", listOf("name" to name) + songIds.map { "songId" to it })["playlist"]
            ?.let { json.decodeFromJsonElement(OctoPlaylist.serializer(), it) }

    /**
     * Makes a playlist's songs exactly [songIds], in this order. With [ifChangedAt], the time the server gave for the
     * list they were read from, a server listing octoPlaylistSongs refuses when the playlist has changed since.
     */
    suspend fun replacePlaylistSongs(
        id: String,
        songIds: List<String>,
        ifChangedAt: String?,
    ) {
        // The playlist's id goes in the form with its songs, so a server that reads no form cannot take this for an
        // order to empty it.
        call(
            "createPlaylist",
            form =
                buildList {
                    add("playlistId" to id)
                    ifChangedAt?.let {
                        add("octoIfStamp" to it)
                        add("octoOwnIds" to "1")
                    }
                    songIds.forEach { add("songId" to it) }
                },
        )
    }

    suspend fun updatePlaylist(
        id: String,
        name: String? = null,
        comment: String? = null,
        songIdsToAdd: List<String> = emptyList(),
        songIndexesToRemove: List<Int> = emptyList(),
    ) {
        call(
            "updatePlaylist",
            buildList {
                add("playlistId" to id)
                name?.let { add("name" to it) }
                comment?.let { add("comment" to it) }
                songIdsToAdd.forEach { add("songIdToAdd" to it) }
                songIndexesToRemove.forEach { add("songIndexToRemove" to "$it") }
            },
        )
    }

    /** The listener's imports and download trickle. Needs the octoImports extension. */
    suspend fun imports(): OctoImportOverview =
        get("getImports", emptyList(), "imports", OctoImportOverview.serializer(), OctoImportOverview())

    /** Imports a public Spotify playlist or album by its link. */
    suspend fun importLink(url: String): OctoImportResult =
        require("importAction", listOf("action" to "addLink", "url" to url), "importAction", OctoImportResult.serializer())

    /** Imports a pasted list, one song a line. Needs octoImports version 2. */
    suspend fun importText(
        text: String,
        name: String?,
    ): OctoImportResult {
        val form =
            buildList {
                add("text" to text)
                name?.takeIf(String::isNotBlank)?.let { add("name" to it) }
            }
        return call("importText", form = form)["importAction"]
            ?.let { json.decodeFromJsonElement(OctoImportResult.serializer(), it) }
            ?: throw OctoException(70, "importText answered without importAction")
    }

    suspend fun importAction(
        action: String,
        listId: String? = null,
        on: Boolean? = null,
    ): OctoImportResult =
        require(
            "importAction",
            buildList {
                add("action" to action)
                listId?.let { add("id" to it) }
                on?.let { add("on" to "$it") }
            },
            "importAction",
            OctoImportResult.serializer(),
        )

    suspend fun deletePlaylist(id: String) {
        call("deletePlaylist", listOf("id" to id))
    }
}

/**
 * What a stream address answers with: its audio type, its whole length when the server says, and whether it answered
 * the probe's byte range, so the stream can be read in parts.
 */
data class OctoStreamProbe(
    val mimeType: String?,
    val contentLength: Long?,
    val byteRanges: Boolean,
)

private const val OCTO_PURPOSE_HEADER = "X-Octo-Purpose"
private const val OCTO_DEVICE_ID_HEADER = "X-Octo-Device-Id"
private const val OCTO_DEVICE_NAME_HEADER = "X-Octo-Device-Name"

// Twice the server's longest keepalive gap: silence past this means the stream is gone.
private const val CONNECT_STREAM_SILENCE_MS = 45_000L

// The language Octo writes its messages in, such as import results; it reads this header alone, not Accept-Language.
private const val OCTO_LANGUAGE_HEADER = "X-Octo-Language"

/** Marks a stream read that saves the song for later, so Octo does not take it as the song playing. */
val OCTO_OFFLINE_HEADERS = mapOf(OCTO_PURPOSE_HEADER to "offline")
