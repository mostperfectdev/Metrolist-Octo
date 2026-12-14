/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.menu

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.add_to_library
import com.metrolist.shared.generated.resources.octo_add_done
import com.metrolist.shared.generated.resources.octo_add_failed
import com.metrolist.shared.generated.resources.octo_add_to_library_description
import com.metrolist.shared.generated.resources.octo_add_try_again
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoAddState
import com.metrolist.shared.octo.OctoAdds
import com.metrolist.shared.octo.OctoAdoptions
import com.metrolist.shared.octo.rememberOctoOutsideMusic
import com.metrolist.shared.state.SongMetadataState
import com.metrolist.shared.ui.components.PlayerMenuAction
import com.metrolist.shared.ui.components.octoAddStateText
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

/**
 * The library action for a song Octo found online: adding it has the server download it, so it follows that
 * download instead of only marking the song in this app's library. Null for every other song.
 */
@Composable
internal fun octoAddMenuAction(
    song: SongItem,
    onDismiss: () -> Unit,
): PlayerMenuAction? {
    // A found song added in an earlier run of the app stays added.
    val state =
        OctoAdds.states.collectAsState().value[song.id]
            ?: OctoAddState.Done.takeIf { song.isOnline && OctoAdoptions.isAdopted(song.id) }
    val inLibrary = SongMetadataState.isInLibraryAsState(song)
    if (state == null && (!song.isOnline || inLibrary)) return null
    val refusal = rememberOctoOutsideMusic().refusal
    if (state == null && refusal != null) {
        return PlayerMenuAction(
            MetrolistIcons.Outlined.LibraryAdd,
            stringResource(Res.string.add_to_library),
            description = stringResource(refusal),
            enabled = false,
            onClick = {},
        )
    }
    return when (state) {
        null -> {
            action(
                MetrolistIcons.Outlined.LibraryAdd,
                stringResource(Res.string.add_to_library),
                onDismiss,
                { OctoAdds.add(song) },
                description = stringResource(Res.string.octo_add_to_library_description),
            )
        }

        OctoAddState.Done -> {
            PlayerMenuAction(
                MetrolistIcons.Outlined.LibraryAddCheck,
                stringResource(Res.string.octo_add_done),
                enabled = false,
                onClick = {},
            )
        }

        is OctoAddState.Failed -> {
            action(
                MetrolistIcons.Outlined.LibraryAdd,
                stringResource(Res.string.octo_add_try_again),
                onDismiss,
                { OctoAdds.add(song) },
                description = state.reason ?: stringResource(Res.string.octo_add_failed),
            )
        }

        else -> {
            PlayerMenuAction(
                MetrolistIcons.Outlined.LibraryAdd,
                octoAddStateText(state),
                enabled = false,
                isLoading = true,
                onClick = {},
            )
        }
    }
}
