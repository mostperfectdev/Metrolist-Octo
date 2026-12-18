/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.albums
import com.metrolist.shared.generated.resources.artists
import com.metrolist.shared.generated.resources.playlists
import com.metrolist.shared.generated.resources.songs
import com.metrolist.shared.settings.LibraryFilterType
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private class LibraryShortcut(
    val filter: LibraryFilterType,
    val label: StringResource,
    val icon: ImageVector,
)

private val shortcuts =
    listOf(
        LibraryShortcut(LibraryFilterType.TRACKS, Res.string.songs, MetrolistIcons.Outlined.MusicNote),
        LibraryShortcut(LibraryFilterType.ALBUMS, Res.string.albums, MetrolistIcons.Outlined.Album),
        LibraryShortcut(LibraryFilterType.ARTISTS, Res.string.artists, MetrolistIcons.Outlined.Person),
        LibraryShortcut(LibraryFilterType.PLAYLISTS, Res.string.playlists, MetrolistIcons.AutoMirrored.Outlined.QueueMusic),
    )

/** Tiles at the top of mobile Home: Songs opens the All songs playlist, the others open that Library view. */
@Composable
fun LibraryShortcuts(
    onOpen: (LibraryFilterType) -> Unit,
    onOpenAllSongs: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        shortcuts.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { shortcut ->
                    Surface(
                        onClick = {
                            if (shortcut.filter == LibraryFilterType.TRACKS) onOpenAllSongs() else onOpen(shortcut.filter)
                        },
                        modifier = Modifier.weight(1f).height(52.dp),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(shortcut.icon, contentDescription = null, modifier = Modifier.size(22.dp))
                            Text(
                                text = stringResource(shortcut.label),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }
        }
    }
}
