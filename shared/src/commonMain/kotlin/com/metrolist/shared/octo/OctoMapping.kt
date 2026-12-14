/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.AlbumTiny
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.BrowseItem
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.state.SongLikeState
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlin.time.Instant

/**
 * Album, artist and playlist ids are namespaced so the rest of the app never mistakes a Subsonic id for a YouTube
 * browse id (UC…, VL…, MPREb…) or a local one (LA…). Song ids stay as the server sends them: they are what the
 * stream, star and scrobble calls take.
 */
object OctoIds {
    const val ALBUM = "octoalbum:"
    const val ARTIST = "octoartist:"
    const val PLAYLIST = "octoplaylist:"
    const val GENRE = "octogenre:"

    fun album(id: String): String = ALBUM + id

    fun artist(id: String): String = ARTIST + id

    fun playlist(id: String): String = PLAYLIST + id

    fun genre(name: String): String = GENRE + name

    private fun String.unwrapped(): String = removePrefix("VL")

    fun isAlbum(id: String?): Boolean = id?.unwrapped()?.startsWith(ALBUM) == true

    fun isArtist(id: String?): Boolean = id?.unwrapped()?.startsWith(ARTIST) == true

    fun isPlaylist(id: String?): Boolean = id?.unwrapped()?.startsWith(PLAYLIST) == true

    fun isGenre(id: String?): Boolean = id?.startsWith(GENRE) == true

    fun albumId(id: String): String = id.unwrapped().removePrefix(ALBUM)

    fun artistId(id: String): String = id.unwrapped().removePrefix(ARTIST)

    fun playlistId(id: String): String = id.unwrapped().removePrefix(PLAYLIST)

    fun genreName(id: String): String = id.removePrefix(GENRE)
}

private const val THUMBNAIL_SIZE = 544

/** When the server added an item, or when the listener starred it for one Octo found online, which has no added date. */
internal fun octoAddedAt(
    created: String?,
    starred: String? = null,
): Long? =
    listOf(created, starred)
        .firstNotNullOfOrNull { date ->
            date?.takeIf(String::isNotBlank)?.let {
                // Rows Octo makes itself carry a UTC date without a zone.
                runCatching { Instant.parse(it) }.recoverCatching { _ -> LocalDateTime.parse(it).toInstant(TimeZone.UTC) }.getOrNull()
            }
        }?.toEpochMilliseconds()

internal fun OctoClient.thumbnail(coverArt: String?): String? =
    coverArt?.takeIf(String::isNotBlank)?.let {
        coverArtUrl(it, THUMBNAIL_SIZE)
    }

private fun OctoSong.artistTinies(): List<ArtistTiny> =
    artists
        .filter { it.name.isNotBlank() }
        .map { ArtistTiny(it.id.takeIf(String::isNotBlank)?.let(OctoIds::artist), it.name) }
        .ifEmpty {
            listOfNotNull(
                (displayArtist ?: artist)?.takeIf(String::isNotBlank)?.let { name ->
                    ArtistTiny(artistId?.takeIf(String::isNotBlank)?.let(OctoIds::artist), name)
                },
            )
        }

internal fun OctoClient.toSongItem(song: OctoSong): SongItem {
    // A found song already added to the library is the library song, so likes, history and plays land there.
    val libraryId = OctoAdoptions.libraryId(song.id).takeIf { song.isExternal }
    return SongItem(
        id = libraryId ?: song.id,
        title = song.title,
        thumbnail = thumbnail(song.coverArt ?: song.albumId),
        artists = song.artistTinies(),
        album =
            song.album?.takeIf(String::isNotBlank)?.let { name ->
                AlbumTiny(song.albumId?.takeIf(String::isNotBlank)?.let(OctoIds::album), name)
            },
        duration = song.duration.toLong().takeIf { it > 0 },
        isExplicit = song.explicitStatus == "explicit",
        year = song.year,
        trackNumber = song.track,
        genre = song.genre,
        isOnline = song.isExternal && libraryId == null,
        likedAt = octoAddedAt(null, song.starred),
    ).also { if (it.isOnline) SongLikeState.noteFoundSong(it) }
}

internal fun OctoClient.toAlbumItem(album: OctoAlbum): AlbumItem =
    AlbumItem(
        id = OctoIds.album(album.id),
        title = album.name,
        thumbnail = thumbnail(album.coverArt ?: album.id),
        artists =
            album.artists
                .filter { it.name.isNotBlank() }
                .map { ArtistTiny(it.id.takeIf(String::isNotBlank)?.let(OctoIds::artist), it.name) }
                .ifEmpty {
                    listOfNotNull(
                        album.artist.takeIf(String::isNotBlank)?.let {
                            ArtistTiny(album.artistId?.takeIf(String::isNotBlank)?.let(OctoIds::artist), it)
                        },
                    )
                },
        year = album.year?.toString(),
        isExplicit = album.explicitStatus == "explicit",
        songCount = album.songCount.takeIf { it > 0 },
        duration = album.duration.toLong().takeIf { it > 0 },
    )

internal fun OctoClient.toArtistItem(
    artist: OctoArtist,
    info: OctoArtistInfo? = null,
): ArtistItem {
    val image =
        info?.largeImageUrl?.takeIf(String::isNotBlank)
            ?: artist.artistImageUrl?.takeIf(String::isNotBlank)
            ?: thumbnail(artist.coverArt)
    return ArtistItem(
        id = OctoIds.artist(artist.id),
        title = artist.name,
        thumbnail = image,
        banner = image,
        description = info?.biography?.takeIf(String::isNotBlank),
        isSubscribed = artist.starred != null,
    )
}

internal fun OctoClient.toPlaylistItem(playlist: OctoPlaylist): PlaylistItem =
    PlaylistItem(
        id = OctoIds.playlist(playlist.id),
        title = playlist.name,
        thumbnail = thumbnail(playlist.coverArt ?: playlist.id),
        author = playlist.owner,
        songCount = playlist.songCount.takeIf { it > 0 }?.toString(),
        isEditable = !playlist.readonly && playlist.owner == credentials.username,
        description = playlist.comment?.takeIf(String::isNotBlank),
    )

internal fun OctoGenre.toBrowseItem(): BrowseItem = BrowseItem(id = OctoIds.genre(value), title = value)
