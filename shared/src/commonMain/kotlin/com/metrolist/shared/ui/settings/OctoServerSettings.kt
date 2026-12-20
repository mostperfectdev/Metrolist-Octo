/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
)
@file:Suppress("FunctionName", "ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.octo.octoProblem
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.ui.localizedText
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

private sealed interface OctoConnectState {
    data object Idle : OctoConnectState

    data object Connecting : OctoConnectState

    data object PasswordNeeded : OctoConnectState

    data class Failed(
        val reason: String,
    ) : OctoConnectState
}

@Composable
internal fun SettingsPageRegistryBuilder.octoServerGroup() {
    val settings = Settings.shared
    val scope = rememberCoroutineScope()
    val client by OctoSession.clientFlow.collectAsState()
    var address by remember { mutableStateOf(settings.octoServerUrl) }
    var username by remember { mutableStateOf(settings.octoUsername) }
    var password by remember { mutableStateOf("") }
    var state by remember { mutableStateOf<OctoConnectState>(OctoConnectState.Idle) }

    val status =
        when (val current = state) {
            OctoConnectState.Connecting -> {
                stringResource(Res.string.octo_connecting)
            }

            OctoConnectState.PasswordNeeded -> {
                stringResource(Res.string.octo_password_needed)
            }

            is OctoConnectState.Failed -> {
                current.reason
            }

            OctoConnectState.Idle -> {
                client?.let { stringResource(Res.string.octo_connected_as, it.baseUrl, it.credentials.username) }
                    ?: stringResource(Res.string.octo_not_connected)
            }
        }

    group(
        id = "octoServer",
        title = stringResource(Res.string.octo_server_title),
        description = stringResource(Res.string.octo_server_description),
    ) {
        text(
            id = "octoServerAddress",
            title = stringResource(Res.string.octo_server_address),
            description = address.ifBlank { null },
            value = address,
            placeholder = stringResource(Res.string.octo_server_address_placeholder),
        ) { address = it.trim() }
        text(
            id = "octoUsername",
            title = stringResource(Res.string.username),
            description = username.ifBlank { null },
            value = username,
        ) { username = it.trim() }
        text(
            id = "octoPassword",
            title = stringResource(Res.string.password),
            // Masked so a typed password is visible as entered without showing it.
            description = "\u2022".repeat(password.length).ifBlank { null },
            value = password,
            secret = true,
        ) { password = it }
        action(
            id = "octoConnect",
            title = stringResource(Res.string.octo_connect),
            description = status,
            enabled = state != OctoConnectState.Connecting && address.isNotBlank() && username.isNotBlank(),
        ) {
            if (password.isEmpty()) {
                state = OctoConnectState.PasswordNeeded
                return@action
            }
            state = OctoConnectState.Connecting
            scope.launch {
                OctoSession
                    .connect(address, username, password)
                    .onSuccess {
                        password = ""
                        address = it.baseUrl
                        state = OctoConnectState.Idle
                        SongLikeState.refreshLikesFromRemoteAsync()
                    }.onFailure { error ->
                        state = OctoConnectState.Failed(error.octoConnectFailureText())
                    }
            }
        }
        if (client != null) {
            action(
                id = "octoSignOut",
                title = stringResource(Res.string.logout),
            ) {
                OctoSession.signOut()
                state = OctoConnectState.Idle
            }
        }
        switch(
            id = "octoLibraryOnly",
            title = stringResource(Res.string.octo_library_only),
            description = stringResource(Res.string.octo_library_only_description),
            checked = settings.octoLibraryOnly,
        ) { settings.octoLibraryOnly = it }
        switch(
            id = "octoConnectEnabled",
            title = stringResource(Res.string.octo_connect_devices),
            description = stringResource(Res.string.octo_connect_devices_description),
            checked = settings.octoConnectEnabled,
        ) { settings.octoConnectEnabled = it }
        switch(
            id = "octoConnectPlaySeparately",
            title = stringResource(Res.string.octo_connect_play_separately),
            description = stringResource(Res.string.octo_connect_play_separately_description),
            checked = settings.octoConnectPlaySeparately,
            enabled = settings.octoConnectEnabled,
        ) { settings.octoConnectPlaySeparately = it }
    }
}

internal suspend fun Throwable.octoConnectFailureText(): String =
    octoProblem()?.localizedText(signingIn = true)
        ?: getString(
            Res.string.octo_connect_failed,
            message?.takeIf(String::isNotBlank) ?: this::class.simpleName.orEmpty(),
        )
