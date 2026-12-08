/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.import_destination_existing_description
import com.metrolist.shared.generated.resources.import_destination_favorites_description
import com.metrolist.shared.generated.resources.import_destination_local_description
import com.metrolist.shared.generated.resources.import_destination_octo_playlist_description
import com.metrolist.shared.generated.resources.octo_import_fetch
import com.metrolist.shared.generated.resources.octo_import_fetch_description
import com.metrolist.shared.generated.resources.octo_import_handoff_description
import com.metrolist.shared.generated.resources.octo_import_keep_playlist
import com.metrolist.shared.generated.resources.octo_import_keep_playlist_description
import com.metrolist.shared.generated.resources.octo_import_stream
import com.metrolist.shared.generated.resources.octo_import_stream_description
import com.metrolist.shared.playlistimport.PlaylistImportManager.Destination
import com.metrolist.shared.settings.Settings
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

/**
 * Says what the chosen import destination does. For Octo's import it also holds the switches the list starts with,
 * which the listener can change later under Imports.
 */
@Composable
fun ImportDestinationNote(
    destination: Destination,
    modifier: Modifier = Modifier,
) {
    val description =
        when (destination) {
            Destination.NewLocal -> Res.string.import_destination_local_description
            Destination.NewSynced -> Res.string.import_destination_octo_playlist_description
            Destination.Favorites -> Res.string.import_destination_favorites_description
            Destination.OctoImport -> Res.string.octo_import_handoff_description
            is Destination.EXISTING -> Res.string.import_destination_existing_description
        }
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            stringResource(description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (destination == Destination.OctoImport) {
            val settings = Settings.shared
            OctoImportOption(
                title = Res.string.octo_import_keep_playlist,
                description = Res.string.octo_import_keep_playlist_description,
                checked = settings.octoImportKeepPlaylist,
            ) { settings.octoImportKeepPlaylist = it }
            OctoImportOption(
                title = Res.string.octo_import_stream,
                description = Res.string.octo_import_stream_description,
                checked = settings.octoImportStream,
            ) { settings.octoImportStream = it }
            OctoImportOption(
                title = Res.string.octo_import_fetch,
                description = Res.string.octo_import_fetch_description,
                checked = settings.octoImportFetch,
            ) { settings.octoImportFetch = it }
        }
    }
}

@Composable
private fun OctoImportOption(
    title: StringResource,
    description: StringResource,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        ExpressiveSwitch(checked = checked, onCheckedChange = null)
    }
}
