/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.menu

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_fix_song
import com.metrolist.shared.generated.resources.octo_fix_song_description
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.OctoSongFix
import com.metrolist.shared.ui.components.PlayerMenuAction
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

/** Opens Fix this song for a library song, on a server that offers it (octoSongFix). Null for every other song. */
@Composable
fun octoSongFixMenuAction(
    song: SongItem,
    onDismiss: () -> Unit,
): PlayerMenuAction? {
    val client by OctoSession.clientFlow.collectAsState()
    val supported by produceState(false, client) {
        value = client?.let { OctoSongFix.isSupported(it) } == true
    }
    if (!supported || !OctoSongFix.offers(song)) return null
    return action(
        MetrolistIcons.Outlined.Sync,
        stringResource(Res.string.octo_fix_song),
        onDismiss,
        { OctoSongFix.open(song) },
        description = stringResource(Res.string.octo_fix_song_description),
    )
}
