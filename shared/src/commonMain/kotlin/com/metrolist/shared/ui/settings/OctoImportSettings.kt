/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.octo.OctoImportOverview
import com.metrolist.shared.octo.OctoImportResult
import com.metrolist.shared.octo.OctoImportSwitch
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.OctoSource
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

// The groups of the Imports page share this prefix; the Content page moves them to that page.
internal const val OCTO_IMPORT_GROUP_PREFIX = "octoImport"

// How often the page reads the server again while it is open, to follow matching and downloads.
private const val IMPORT_REFRESH_MS = 15_000L

private suspend fun <T> attempt(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        Result.failure(error)
    }

/**
 * Octo's own imports: a Spotify link or a pasted song list goes to the server, which matches it against the library
 * and, per list, keeps a playlist of it, downloads its missing songs or streams them. Shown only when the connected
 * server offers octoImports.
 */
@Composable
internal fun SettingsPageRegistryBuilder.octoImportGroups() {
    val client by OctoSession.clientFlow.collectAsState()
    val source = remember(client) { client?.let { OctoSource() } } ?: return
    val scope = rememberCoroutineScope()
    var available by remember(source) { mutableStateOf(false) }
    var overview by remember(source) { mutableStateOf<OctoImportOverview?>(null) }
    var link by remember { mutableStateOf("") }
    var listText by remember { mutableStateOf("") }
    var listName by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var handoff by remember { mutableStateOf(Settings.shared.octoImportHandoff) }

    suspend fun reload() {
        attempt { source.imports() }.onSuccess { overview = it }
    }

    LaunchedEffect(source) {
        available = attempt { source.importsAvailable() }.getOrDefault(false)
        while (available) {
            reload()
            delay(IMPORT_REFRESH_MS)
        }
    }
    if (!available) return

    val failedMessage = stringResource(Res.string.octo_import_failed)

    fun perform(
        clear: () -> Unit = {},
        action: suspend () -> OctoImportResult,
    ) {
        busy = true
        scope.launch {
            attempt(action)
                .onSuccess { result ->
                    message = result.message.takeIf(String::isNotBlank)
                    if (result.ok) clear()
                }.onFailure { error -> message = error.message?.takeIf(String::isNotBlank) ?: failedMessage }
            reload()
            busy = false
        }
    }

    val current = overview
    group(
        id = OCTO_IMPORT_GROUP_PREFIX,
        title = stringResource(Res.string.octo_imports_title),
        description = current?.libraryProblem ?: stringResource(Res.string.octo_imports_description),
        footer = message,
    ) {
        switch(
            id = "octoImportHandoff",
            title = stringResource(Res.string.octo_import_handoff),
            description = stringResource(Res.string.octo_import_handoff_description),
            checked = handoff,
        ) { on ->
            Settings.shared.octoImportHandoff = on
            handoff = on
        }
        text(
            id = "octoImportLink",
            title = stringResource(Res.string.octo_import_link),
            value = link,
            placeholder = stringResource(Res.string.octo_import_link_placeholder),
        ) { link = it.trim() }
        action(
            id = "octoImportLinkAction",
            title = stringResource(Res.string.octo_import_link_action),
            enabled = !busy && link.isNotBlank(),
        ) { perform(clear = { link = "" }) { source.importLink(link) } }
        text(
            id = "octoImportText",
            title = stringResource(Res.string.octo_import_text),
            description = stringResource(Res.string.octo_import_text_description),
            value = listText,
            multiline = true,
        ) { listText = it }
        text(
            id = "octoImportTextName",
            title = stringResource(Res.string.octo_import_text_name),
            value = listName,
        ) { listName = it }
        action(
            id = "octoImportTextAction",
            title = stringResource(Res.string.octo_import_text_action),
            enabled = !busy && listText.isNotBlank(),
        ) {
            val clear = {
                listText = ""
                listName = ""
            }
            perform(clear) { source.importText(listText, listName) }
        }
        current?.trickle?.label?.takeIf(String::isNotBlank)?.let { label ->
            action(
                id = "octoImportTrickle",
                title = stringResource(Res.string.octo_import_downloads),
                description = label,
            ) { scope.launch { reload() } }
        }
    }

    current?.lists?.forEach { list ->
        val summary =
            pluralStringResource(Res.plurals.octo_import_list_summary, list.total, list.have, list.total, list.missing)
        group(
            id = "$OCTO_IMPORT_GROUP_PREFIX:${list.id}",
            title = list.name,
            description = listOfNotNull(summary, list.partial, list.playlistNote).joinToString("\n"),
        ) {
            switch(
                id = "octoImportPlaylist:${list.id}",
                title = stringResource(Res.string.octo_import_keep_playlist),
                checked = list.keepPlaylist,
                enabled = !busy && !list.gone,
            ) { on -> perform { source.setImportSwitch(list.id, OctoImportSwitch.Playlist, on) } }
            switch(
                id = "octoImportFetch:${list.id}",
                title = stringResource(Res.string.octo_import_fetch),
                description = stringResource(Res.string.octo_import_fetch_description),
                checked = list.getMissing,
                enabled = !busy && !list.gone,
            ) { on -> perform { source.setImportSwitch(list.id, OctoImportSwitch.Fetch, on) } }
            switch(
                id = "octoImportStream:${list.id}",
                title = stringResource(Res.string.octo_import_stream),
                checked = list.streamWithoutDownloading,
                enabled = !busy && !list.gone,
            ) { on -> perform { source.setImportSwitch(list.id, OctoImportSwitch.Stream, on) } }
            if (list.canRefresh) {
                action(
                    id = "octoImportRefresh:${list.id}",
                    title = stringResource(Res.string.octo_import_refresh),
                    enabled = !busy,
                ) { perform { source.refreshImport(list.id) } }
            }
            action(
                id = "octoImportRemove:${list.id}",
                title = stringResource(Res.string.octo_import_remove),
                confirmationMessage = stringResource(Res.string.octo_import_remove_confirm, list.name),
                enabled = !busy,
            ) { perform { source.removeImport(list.id) } }
        }
    }
}
