/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_add_album_incomplete
import com.metrolist.shared.generated.resources.octo_add_album_started
import com.metrolist.shared.generated.resources.octo_add_arrived
import com.metrolist.shared.generated.resources.octo_add_song_failed
import com.metrolist.shared.generated.resources.try_again
import com.metrolist.shared.octo.OctoAddNotice
import com.metrolist.shared.octo.OctoAdds
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString

/** Tells the listener when songs they asked Octo to add reach the library, or could not be added. */
@Composable
fun OctoAddSnackbar(snackbarHostState: SnackbarHostState) {
    LaunchedEffect(snackbarHostState) {
        OctoAdds.notices.collect { notice ->
            when (notice) {
                is OctoAddNotice.AlbumStarted -> {
                    snackbarHostState.showSnackbar(
                        getPluralString(Res.plurals.octo_add_album_started, notice.songs, notice.songs, notice.title),
                    )
                }

                is OctoAddNotice.SongAdded -> {
                    snackbarHostState.showSnackbar(getString(Res.string.octo_add_arrived, notice.title))
                }

                is OctoAddNotice.AlbumAdded -> {
                    snackbarHostState.showSnackbar(
                        if (notice.failed == 0) {
                            getString(Res.string.octo_add_arrived, notice.title)
                        } else {
                            getPluralString(Res.plurals.octo_add_album_incomplete, notice.failed, notice.failed, notice.title)
                        },
                        withDismissAction = notice.failed > 0,
                        duration = if (notice.failed > 0) SnackbarDuration.Long else SnackbarDuration.Short,
                    )
                }

                is OctoAddNotice.SongFailed -> {
                    val result =
                        snackbarHostState.showSnackbar(
                            message = getString(Res.string.octo_add_song_failed, notice.song.title),
                            actionLabel = getString(Res.string.try_again),
                            withDismissAction = true,
                            duration = SnackbarDuration.Long,
                        )
                    if (result == SnackbarResult.ActionPerformed) OctoAdds.add(notice.song)
                }
            }
        }
    }
}
