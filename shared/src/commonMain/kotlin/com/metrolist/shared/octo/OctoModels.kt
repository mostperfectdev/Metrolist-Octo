/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

// Wire models for the Subsonic and OpenSubsonic JSON API, plus the fields Octo adds. Field names follow the
// server's JSON; anything a server may omit has a default.

@Serializable
data class OctoArtistRef(
    @Serializable(with = LooseString::class) val id: String = "",
    val name: String = "",
)

@Serializable
data class OctoSong(
    @Serializable(with = LooseString::class) val id: String,
    val title: String = "",
    val album: String? = null,
    @Serializable(with = LooseNullableString::class) val albumId: String? = null,
    val artist: String? = null,
    @Serializable(with = LooseNullableString::class) val artistId: String? = null,
    val displayArtist: String? = null,
    val artists: List<OctoArtistRef> = emptyList(),
    val track: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val duration: Int = 0,
    @Serializable(with = LooseNullableString::class) val coverArt: String? = null,
    val suffix: String? = null,
    val contentType: String? = null,
    val bitRate: Int? = null,
    val samplingRate: Int? = null,
    val size: Long? = null,
    val starred: String? = null,
    val created: String? = null,
    val userRating: Int? = null,
    val explicitStatus: String? = null,
    val replayGain: OctoReplayGain? = null,
    // Octo marks a song that is not a file in the library but one it found online, which it can still stream.
    val isExternal: Boolean = false,
)

@Serializable
data class OctoReplayGain(
    val trackGain: Double? = null,
    val albumGain: Double? = null,
)

@Serializable
data class OctoAlbum(
    @Serializable(with = LooseString::class) val id: String,
    val name: String = "",
    val artist: String = "",
    @Serializable(with = LooseNullableString::class) val artistId: String? = null,
    val artists: List<OctoArtistRef> = emptyList(),
    @Serializable(with = LooseNullableString::class) val coverArt: String? = null,
    val songCount: Int = 0,
    val duration: Int = 0,
    val year: Int? = null,
    val genre: String? = null,
    val starred: String? = null,
    val created: String? = null,
    val explicitStatus: String? = null,
    val isExternal: Boolean = false,
    val song: List<OctoSong> = emptyList(),
)

@Serializable
data class OctoArtist(
    @Serializable(with = LooseString::class) val id: String,
    val name: String = "",
    @Serializable(with = LooseNullableString::class) val coverArt: String? = null,
    val artistImageUrl: String? = null,
    val albumCount: Int = 0,
    val starred: String? = null,
    val isExternal: Boolean = false,
    val album: List<OctoAlbum> = emptyList(),
    // Set while Octo is still looking up more of the artist's albums; asking again later returns a longer list.
    val octoAlbumsPending: Boolean = false,
)

@Serializable
data class OctoArtistIndex(
    val name: String = "",
    val artist: List<OctoArtist> = emptyList(),
)

@Serializable
data class OctoArtists(
    val index: List<OctoArtistIndex> = emptyList(),
)

@Serializable
data class OctoArtistInfo(
    val biography: String? = null,
    val smallImageUrl: String? = null,
    val mediumImageUrl: String? = null,
    val largeImageUrl: String? = null,
    val similarArtist: List<OctoArtist> = emptyList(),
)

@Serializable
data class OctoPlaylist(
    @Serializable(with = LooseString::class) val id: String,
    val name: String = "",
    val comment: String? = null,
    val owner: String? = null,
    val songCount: Int = 0,
    val duration: Int = 0,
    @Serializable(with = LooseNullableString::class) val coverArt: String? = null,
    val readonly: Boolean = false,
    val created: String? = null,
    // The kind of "Made for you" list, when Octo generated this playlist for the listener.
    val octoList: String? = null,
    // Which kind of list Octo made this as ("station", "genre", "decade", "chart", "liked", ...), on newer servers.
    val octoGroup: String? = null,
    // A copy of a playlist imported from another service: the listener's own, never one of Octo's lists.
    val octoImport: Boolean = false,
    val entry: List<OctoSong> = emptyList(),
)

@Serializable
data class OctoPlaylists(
    val playlist: List<OctoPlaylist> = emptyList(),
)

@Serializable
data class OctoAlbumList(
    val album: List<OctoAlbum> = emptyList(),
)

@Serializable
data class OctoSongList(
    val song: List<OctoSong> = emptyList(),
)

/** The first part of a two-part radio (octoRadioFollowUp); without a token the songs are the whole radio. */
@Serializable
data class OctoRadioStart(
    val song: List<OctoSong> = emptyList(),
    @SerialName("octoFollowUp") val followUp: String? = null,
)

@Serializable
data class OctoGenre(
    val value: String = "",
    val songCount: Int = 0,
    val albumCount: Int = 0,
)

@Serializable
data class OctoGenres(
    val genre: List<OctoGenre> = emptyList(),
)

@Serializable
data class OctoSearchResult(
    val artist: List<OctoArtist> = emptyList(),
    val album: List<OctoAlbum> = emptyList(),
    val song: List<OctoSong> = emptyList(),
)

@Serializable
data class OctoStarred(
    val artist: List<OctoArtist> = emptyList(),
    val album: List<OctoAlbum> = emptyList(),
    val song: List<OctoSong> = emptyList(),
)

// One entry of an Octo ranked list (getTopChart, getArtistTopSongs): a library song or one found online.
@Serializable
data class OctoTopSong(
    val rank: Int = 0,
    val inLibrary: Boolean = false,
    val song: OctoSong? = null,
)

@Serializable
data class OctoTopSongs(
    val artist: String? = null,
    val name: String? = null,
    val entry: List<OctoTopSong> = emptyList(),
)

@Serializable
data class OctoStationSongs(
    val entry: List<OctoSong> = emptyList(),
)

@Serializable
data class OctoLyricsLine(
    val start: Long? = null,
    val value: String = "",
)

@Serializable
data class OctoStructuredLyrics(
    val lang: String = "",
    val synced: Boolean = false,
    val offset: Double = 0.0,
    val kind: String? = null,
    val line: List<OctoLyricsLine> = emptyList(),
)

@Serializable
data class OctoLyricsList(
    val structuredLyrics: List<OctoStructuredLyrics> = emptyList(),
)

@Serializable
data class OctoExtension(
    val name: String = "",
    val versions: List<Int> = emptyList(),
)

@Serializable
data class OctoError(
    val code: Int = 0,
    val message: String = "",
)

class OctoException(
    val code: Int,
    message: String,
) : Exception(message) {
    val isAuthenticationError: Boolean get() = code == 40 || code == 41 || code == 44
}

class OctoNotConfiguredException : IllegalStateException("No Octo server is configured")

// Subsonic servers send ids as numbers or strings; both are kept as text.
internal object LooseString : KSerializer<String> {
    override val descriptor = PrimitiveSerialDescriptor("OctoLooseString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String =
        (decoder as? JsonDecoder)?.decodeJsonElement()?.let { element ->
            when (element) {
                is JsonPrimitive -> element.content
                is JsonObject, is JsonArray -> element.toString()
            }
        } ?: decoder.decodeString()

    override fun serialize(
        encoder: Encoder,
        value: String,
    ) = encoder.encodeString(value)
}

internal object LooseNullableString : KSerializer<String?> {
    override val descriptor = PrimitiveSerialDescriptor("OctoLooseNullableString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String? =
        (decoder as? JsonDecoder)
            ?.decodeJsonElement()
            ?.let { element -> (element as? JsonPrimitive)?.takeUnless { it.contentOrNull == null }?.jsonPrimitive?.content }
            ?: if (decoder is JsonDecoder) null else decoder.decodeString()

    override fun serialize(
        encoder: Encoder,
        value: String?,
    ) = encoder.encodeString(value.orEmpty())
}
