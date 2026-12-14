/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.components

import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_add_done
import com.metrolist.shared.generated.resources.octo_add_failed
import com.metrolist.shared.generated.resources.octo_add_progress
import com.metrolist.shared.generated.resources.octo_add_waiting
import com.metrolist.shared.generated.resources.octo_download_importing
import com.metrolist.shared.generated.resources.octo_download_searching
import com.metrolist.shared.generated.resources.octo_download_verifying
import com.metrolist.shared.generated.resources.percent_symbol
import com.metrolist.shared.generated.resources.song_not_in_library_description
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoAddState
import com.metrolist.shared.octo.OctoAdds
import com.metrolist.shared.octo.OctoAdoptions
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.icons.SongStatusIcons
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

/** How a song Octo is adding to the library stands, in words. */
@Composable
fun octoAddStateText(state: OctoAddState): String =
    when (state) {
        OctoAddState.Waiting -> {
            stringResource(Res.string.octo_add_waiting)
        }

        OctoAddState.Searching -> {
            stringResource(Res.string.octo_download_searching)
        }

        is OctoAddState.Downloading -> {
            state.progress?.let {
                stringResource(Res.string.octo_add_progress, (it * 100).roundToInt(), stringResource(Res.string.percent_symbol))
            } ?: stringResource(Res.string.octo_download_importing)
        }

        OctoAddState.Adding -> {
            stringResource(Res.string.octo_download_verifying)
        }

        OctoAddState.Done -> {
            stringResource(Res.string.octo_add_done)
        }

        is OctoAddState.Failed -> {
            state.reason ?: stringResource(Res.string.octo_add_failed)
        }
    }

/** Whether [OctoAddBadge] draws anything for the song. */
@Composable
fun hasOctoAddBadge(song: SongItem): Boolean =
    OctoAdds.states.collectAsState().value[song.id] != null ||
        (song.isOnline && !SongMetadataState.isInLibraryAsState(song) && !OctoAdoptions.isAdopted(song.id))

/**
 * The status mark of a song Octo found online: the not-in-library mark, then while Octo adds it a progress ring,
 * a check once it is in the library, or an alert when it could not be added.
 */
@Composable
fun OctoAddBadge(
    song: SongItem,
    size: Dp = 11.dp,
    modifier: Modifier = Modifier.offset(y = 1.dp),
) {
    val state = OctoAdds.states.collectAsState().value[song.id]
    if (state == null) {
        if (!song.isOnline || SongMetadataState.isInLibraryAsState(song) || OctoAdoptions.isAdopted(song.id)) return
        Icon(
            imageVector = SongStatusIcons.Online,
            contentDescription = stringResource(Res.string.song_not_in_library_description),
            tint = Color.Unspecified,
            modifier = modifier.size(size),
        )
        return
    }
    val description = octoAddStateText(state)
    when (state) {
        OctoAddState.Done -> {
            Icon(
                imageVector = MetrolistIcons.Filled.Check,
                contentDescription = description,
                tint = MaterialTheme.colorScheme.primary,
                modifier = modifier.size(size),
            )
        }

        is OctoAddState.Failed -> {
            Icon(
                imageVector = MetrolistIcons.Filled.Error,
                contentDescription = description,
                tint = MaterialTheme.colorScheme.error,
                modifier = modifier.size(size),
            )
        }

        else -> {
            val progress = (state as? OctoAddState.Downloading)?.progress
            val ring = modifier.size(size).semantics { contentDescription = description }
            if (progress != null) {
                CircularProgressIndicator(progress = { progress }, modifier = ring, strokeWidth = 1.5.dp)
            } else {
                CircularProgressIndicator(modifier = ring, strokeWidth = 1.5.dp)
            }
        }
    }
}
