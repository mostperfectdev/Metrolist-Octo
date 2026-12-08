package com.metrolist.shared.utils

import com.metrolist.shared.model.AlbumItem
import com.metrolist.shared.model.ArtistItem
import com.metrolist.shared.model.ArtistTiny
import com.metrolist.shared.model.PlaylistItem
import com.metrolist.shared.model.SongItem

object ShareUrls {
    private const val MUSIC_DOMAIN = "https://music.youtube.com"

    // Octo songs, albums and playlists live on a private server with no public page, so sharing hands out
    // the title and artists instead of a link, which anyone can look up in the music app they use.
    fun song(song: SongItem): String = song(song.title, song.artists)

    fun song(
        title: String,
        artists: List<ArtistTiny>,
    ): String = describe(title, artists.map { it.name })

    fun album(album: AlbumItem): String = describe(album.title, album.artists.map { it.name })

    fun artist(artist: ArtistItem): String = artist.title

    fun playlist(playlist: PlaylistItem): String = describe(playlist.title, listOfNotNull(playlist.author))

    private fun describe(
        title: String,
        artists: List<String>,
    ): String =
        listOfNotNull(
            title.takeIf(String::isNotBlank),
            artists.filter(String::isNotBlank).joinToString(", ").takeIf(String::isNotBlank),
        ).joinToString(" – ")

    fun youtubeMusicSong(
        videoId: String,
        startSeconds: Long? = null,
    ): String = "$MUSIC_DOMAIN/watch?v=$videoId" + (startSeconds?.let { "&t=${it.coerceAtLeast(0)}s" } ?: "")

    fun party(
        roomCode: String,
        usePartyParam: Boolean = true,
    ): String =
        if (usePartyParam) {
            "https://metrolist.cc/party?r=$roomCode"
        } else {
            "https://metrolist.cc/listen?code=$roomCode"
        }

    fun youtubeMusicAlbum(albumId: String): String = "$MUSIC_DOMAIN/browse/$albumId"

    fun podcast(podcastId: String): String = "$MUSIC_DOMAIN/browse/$podcastId"
}
