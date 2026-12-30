package com.metrolist.shared.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playlist.LibraryBookmarkMutations
import com.metrolist.shared.state.AlbumLikeState
import com.metrolist.shared.state.SongLibraryState
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.state.hasLikedCopy
import kotlinx.coroutines.flow.map

@Composable
fun SongLikeState.isLikedAsState(songId: String): Boolean {
    if (songId.isBlank()) return false
    val copies = likedCopies.collectAsState().value
    return remember(songId, copies) {
        derivedStateOf {
            songId in likedSongIdsState || remotePreviewState?.containsKey(songId) == true ||
                hasLikedCopy(songId, copies, likedSongIdsState)
        }
    }.value
}

@Composable
fun SongLikeState.isDislikedAsState(songId: String): Boolean {
    if (songId.isBlank()) return false
    return remember(songId) {
        derivedStateOf { songId in dislikedSongIdsState }
    }.value
}

@Composable
fun SongLibraryState.isInLibraryAsState(song: SongItem): Boolean {
    val storedInLibrary = SongMetadataState.isInLibraryAsState(song)
    return LibraryBookmarkMutations.choice("song:${song.id}") ?: storedInLibrary
}

@Composable
fun AlbumLikeState.isLikedAsState(albumId: String): Boolean {
    if (albumId.isBlank()) return false
    val liked by remember(albumId) {
        likedAlbumIds.map { albumId in it }
    }.collectAsState(albumId in likedAlbumIds.value)
    return liked
}
