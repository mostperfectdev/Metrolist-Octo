/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.octo.OctoAcquisition
import com.metrolist.shared.octo.OctoFoundCopy
import com.metrolist.shared.octo.OctoFoundSongs
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.OctoSource
import com.metrolist.shared.octo.rememberOctoOutsideMusic
import com.metrolist.shared.ui.utils.rememberFileSizeFormatter
import com.metrolist.shared.utils.formatDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import kotlin.math.roundToInt

// The groups of the Downloads page share this prefix; the Content page moves them to that page.
internal const val OCTO_DOWNLOAD_GROUP_PREFIX = "octoDownload"

// How often the page reads the downloads again while it is open, and a running search while it runs.
private const val DOWNLOAD_REFRESH_MS = 5_000L
private const val FIND_REFRESH_MS = 2_000L

/**
 * One Find songs search: started for a song, followed while the download sources answer, and a copy picked from it.
 * A pick that would replace a library copy that is as good or better waits for the listener to confirm it.
 */
@Stable
internal class OctoFindSongsState(
    private val source: OctoSource,
    private val scope: CoroutineScope,
    private val failedMessage: String,
) {
    var found by mutableStateOf<OctoFoundSongs?>(null)
        private set
    var songTitle by mutableStateOf("")
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var confirmation by mutableStateOf<Pair<OctoFoundCopy, String>?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    private var search: Job? = null

    fun start(
        songId: String,
        title: String,
    ) {
        search?.cancel()
        songTitle = title
        found = null
        message = null
        confirmation = null
        search =
            scope.launch {
                busy = true
                var current = octoAttempt { source.findSongs(songId) }.onFailure(::fail).getOrNull()
                busy = false
                while (current != null) {
                    found = current
                    if (!current.searching) break
                    delay(FIND_REFRESH_MS)
                    val searchId = current.id
                    current = octoAttempt { source.foundSongs(searchId) }.onFailure(::fail).getOrNull()
                }
            }
    }

    fun pick(
        copy: OctoFoundCopy,
        anyway: Boolean = false,
    ) {
        val searchId = found?.id ?: return
        busy = true
        scope.launch {
            octoAttempt { source.pickFoundSong(searchId, copy.id, anyway) }
                .onSuccess { pick ->
                    if (pick.needsConfirmation && !anyway) {
                        confirmation = copy to pick.detail
                    } else {
                        confirmation = null
                        message = pick.detail.takeIf(String::isNotBlank)
                    }
                }.onFailure(::fail)
            busy = false
        }
    }

    fun close() {
        search?.cancel()
        found = null
        confirmation = null
        message = null
    }

    private fun fail(error: Throwable) {
        message = error.message?.takeIf(String::isNotBlank) ?: failedMessage
    }
}

@Composable
internal fun rememberOctoFindSongsState(source: OctoSource): OctoFindSongsState {
    val scope = rememberCoroutineScope()
    val failedMessage = stringResource(Res.string.octo_import_failed)
    return remember(source) { OctoFindSongsState(source, scope, failedMessage) }
}

/** What a found copy is, in one line: its quality, size, length, where it comes from and how it compares. */
@Composable
internal fun OctoFoundCopy.summary(): String {
    val formatSize = rememberFileSizeFormatter()
    return listOfNotNull(
        quality ?: format,
        size?.takeIf { it > 0 }?.let(formatSize),
        length?.takeIf { it > 0 }?.let { formatDuration(it * 1000L) },
        peer ?: source.takeIf(String::isNotBlank),
        vsYoursText,
        note,
    ).joinToString(" · ")
}

@Composable
private fun OctoAcquisition.status(): String {
    val stateText =
        when (state) {
            "queued" -> {
                ahead?.takeIf { it > 0 }?.let { pluralStringResource(Res.plurals.octo_download_waiting_ahead, it, it) }
                    ?: stringResource(Res.string.octo_download_waiting)
            }

            "searching" -> {
                stringResource(Res.string.octo_download_searching)
            }

            "downloading" -> {
                val percent = stringResource(Res.string.percent_symbol)
                progress?.let { stringResource(Res.string.downloading_percent, (it * 100).roundToInt().coerceIn(0, 100), percent) }
                    ?: stringResource(Res.string.downloading)
            }

            "verifying" -> {
                stringResource(Res.string.octo_download_verifying)
            }

            "importing" -> {
                stringResource(Res.string.octo_download_importing)
            }

            OctoAcquisition.STATE_DONE -> {
                stringResource(Res.string.done)
            }

            OctoAcquisition.STATE_FAILED -> {
                stringResource(Res.string.octo_download_failed)
            }

            else -> {
                null
            }
        }
    return listOfNotNull(stateText, quality, error ?: note).joinToString(" · ")
}

private fun OctoAcquisition.name(): String = listOfNotNull(title ?: id, artist).joinToString(" · ")

/**
 * Octo's downloads: what the server is fetching for the listener, with Find songs on each, which lists every copy the
 * download sources have so the listener can pick the right one. Shown only when the server offers octoAcquisitions.
 */
@Composable
internal fun SettingsPageRegistryBuilder.octoDownloadGroups() {
    val client by OctoSession.clientFlow.collectAsState()
    val source = remember(client) { client?.let { OctoSource() } } ?: return
    val scope = rememberCoroutineScope()
    var available by remember(source) { mutableStateOf(false) }
    var downloads by remember(source) { mutableStateOf<List<OctoAcquisition>>(emptyList()) }
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val find = rememberOctoFindSongsState(source)
    val refusal = rememberOctoOutsideMusic().refusal

    suspend fun reload() {
        octoAttempt { source.downloads() }.onSuccess { downloads = it }
    }

    LaunchedEffect(source) {
        available = octoAttempt { source.downloadsAvailable() }.getOrDefault(false)
        while (available) {
            reload()
            delay(DOWNLOAD_REFRESH_MS)
        }
    }
    if (!available) return

    val failedMessage = stringResource(Res.string.octo_import_failed)

    fun perform(action: suspend () -> Unit) {
        busy = true
        scope.launch {
            octoAttempt(action).onFailure { error -> message = error.message?.takeIf(String::isNotBlank) ?: failedMessage }
            reload()
            busy = false
        }
    }

    group(
        id = OCTO_DOWNLOAD_GROUP_PREFIX,
        title = stringResource(Res.string.octo_downloads_title),
        description =
            if (downloads.isEmpty()) {
                // Nothing will come while the server does not save songs found online, so say why.
                stringResource(refusal ?: Res.string.octo_downloads_empty)
            } else {
                stringResource(Res.string.octo_downloads_hint)
            },
        footer = message,
    ) {
        action(
            id = "octoDownloadsClear",
            title = stringResource(Res.string.octo_downloads_clear),
            enabled = !busy && downloads.any(OctoAcquisition::finished),
        ) { perform { source.clearFinishedDownloads() } }
        downloads.forEach { row ->
            val name = row.name()
            action(
                id = "octoDownload:${row.key}",
                title = name,
                description = row.status(),
                enabled = !find.busy && refusal == null,
            ) { find.start(row.songId, row.title ?: name) }
            if (row.keepAnyway) {
                action(
                    id = "octoDownloadKeep:${row.key}",
                    title = stringResource(Res.string.octo_download_keep_anyway),
                    enabled = !busy,
                ) { perform { source.keepDownloadAnyway(row.key) } }
            }
            if (row.removable) {
                action(
                    id = "octoDownloadRemove:${row.key}",
                    title = stringResource(Res.string.octo_download_remove),
                    confirmationMessage = stringResource(Res.string.octo_download_remove_confirm, name),
                    enabled = !busy,
                ) { perform { source.removeDownload(row.key) } }
            }
        }
    }
    octoFindSongsGroup(find)
}

@Composable
private fun SettingsPageRegistryBuilder.octoFindSongsGroup(find: OctoFindSongsState) {
    val found = find.found ?: return
    group(
        id = "$OCTO_DOWNLOAD_GROUP_PREFIX:find",
        title = stringResource(Res.string.octo_find_songs_title, find.songTitle),
        description =
            when {
                found.searching -> stringResource(Res.string.octo_find_songs_searching)
                found.candidate.isEmpty() -> found.error ?: stringResource(Res.string.octo_find_songs_none)
                else -> found.song.quality?.let { stringResource(Res.string.octo_find_songs_yours, it) }
            },
        footer = find.message,
    ) {
        find.confirmation?.let { (copy, detail) ->
            action(
                id = "octoFindConfirm",
                title = stringResource(Res.string.octo_find_songs_replace_anyway),
                description = detail,
                enabled = !find.busy,
            ) { find.pick(copy, anyway = true) }
        }
        found.candidate.forEach { copy ->
            action(
                id = "octoFindCopy:${copy.id}",
                title = copy.title ?: copy.file ?: find.songTitle,
                description = copy.summary(),
                confirmationMessage = stringResource(Res.string.octo_find_songs_pick_confirm),
                enabled = !find.busy,
            ) { find.pick(copy) }
        }
        action(
            id = "octoFindClose",
            title = stringResource(Res.string.octo_find_songs_close),
        ) { find.close() }
    }
}

/** Find songs for one song, in its details: every copy the download sources have, and a button to fetch one. */
@Composable
internal fun OctoFindSongsSection(
    songId: String,
    songTitle: String,
) {
    val client by OctoSession.clientFlow.collectAsState()
    val source = remember(client) { client?.let { OctoSource() } } ?: return
    // Fetching another copy is a download, which a server that does not save songs found online refuses.
    val available by produceState(false, source) {
        value = octoAttempt { source.downloadsAvailable() && source.outsideMusic().savesOutside }.getOrDefault(false)
    }
    if (!available) return
    val find = rememberOctoFindSongsState(source)
    val found = find.found
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (found == null) {
            OutlinedButton(onClick = { find.start(songId, songTitle) }, enabled = !find.busy) {
                Text(stringResource(Res.string.octo_find_songs))
            }
        } else {
            val yourCopy = found.song.quality?.let { stringResource(Res.string.octo_find_songs_yours, it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text =
                        when {
                            found.searching -> stringResource(Res.string.octo_find_songs_searching)
                            found.candidate.isEmpty() -> found.error ?: stringResource(Res.string.octo_find_songs_none)
                            else -> yourCopy.orEmpty()
                        },
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = find::close) { Text(stringResource(Res.string.octo_find_songs_close)) }
            }
            find.confirmation?.let { (copy, detail) ->
                Text(detail, style = MaterialTheme.typography.bodyMedium)
                Button(onClick = { find.pick(copy, anyway = true) }, enabled = !find.busy) {
                    Text(stringResource(Res.string.octo_find_songs_replace_anyway))
                }
            }
            found.candidate.forEach { copy ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = copy.title ?: copy.file ?: songTitle,
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = copy.summary(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(onClick = { find.pick(copy) }, enabled = !find.busy) {
                        Text(stringResource(Res.string.action_download))
                    }
                }
            }
        }
        find.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}
