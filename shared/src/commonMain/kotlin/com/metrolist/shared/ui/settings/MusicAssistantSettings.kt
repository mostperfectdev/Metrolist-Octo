/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.musicassistant.MusicAssistant
import com.metrolist.shared.musicassistant.MusicAssistantException
import com.metrolist.shared.musicassistant.MusicAssistantStatus
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.icons.MetrolistIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

private sealed interface MusicAssistantSignInState {
    data object Idle : MusicAssistantSignInState

    data object Connecting : MusicAssistantSignInState

    data object PasswordNeeded : MusicAssistantSignInState

    data class Failed(
        val reason: String,
    ) : MusicAssistantSignInState
}

@Composable
internal fun SettingsUiRegistryBuilder.musicAssistantPage(host: DeviceConnectSettingsHost) {
    val settings = Settings.shared
    val scope = rememberCoroutineScope()
    val deviceState by host.state.collectAsState()
    val connection by MusicAssistant.state.collectAsState()
    val signedIn = settings.musicAssistantToken.isNotBlank()
    var address by remember { mutableStateOf(settings.musicAssistantServerUrl) }
    var username by remember { mutableStateOf(settings.musicAssistantUsername) }
    var password by remember { mutableStateOf("") }
    var signIn by remember { mutableStateOf<MusicAssistantSignInState>(MusicAssistantSignInState.Idle) }
    val server = connection.serverName ?: settings.musicAssistantServerUrl
    val speakers = connection.selectablePlayers.size

    val status =
        when (val current = signIn) {
            MusicAssistantSignInState.Connecting -> {
                stringResource(Res.string.octo_connecting)
            }

            MusicAssistantSignInState.PasswordNeeded -> {
                stringResource(Res.string.octo_password_needed)
            }

            is MusicAssistantSignInState.Failed -> {
                current.reason
            }

            MusicAssistantSignInState.Idle -> {
                when {
                    !signedIn -> {
                        stringResource(Res.string.octo_not_connected)
                    }

                    connection.status == MusicAssistantStatus.CONNECTED && connection.hasSubsonicProvider == false -> {
                        stringResource(Res.string.music_assistant_no_subsonic)
                    }

                    connection.status == MusicAssistantStatus.CONNECTED -> {
                        stringResource(
                            Res.string.music_assistant_connected,
                            server,
                            pluralStringResource(Res.plurals.music_assistant_speakers, speakers, speakers),
                        )
                    }

                    connection.status == MusicAssistantStatus.UNREACHABLE -> {
                        stringResource(Res.string.music_assistant_unreachable)
                    }

                    connection.status == MusicAssistantStatus.SIGNED_OUT -> {
                        stringResource(Res.string.music_assistant_signed_out)
                    }

                    else -> {
                        stringResource(Res.string.octo_connecting)
                    }
                }
            }
        }

    page(
        id = SettingsPageId.MUSIC_ASSISTANT,
        title = stringResource(Res.string.music_assistant),
        subtitle =
            settingsPageSubtitle(
                stringResource(Res.string.settings_music_assistant_overview),
                integrationStatus(signedIn, settings.musicAssistantUsername.takeIf { signedIn }, requiresAccount = true),
            ),
        icon = MetrolistIcons.Outlined.Cast,
        tone = SettingsTone.GREEN,
    ) {
        group(
            id = "musicAssistantServer",
            title = stringResource(Res.string.music_assistant),
            description = stringResource(Res.string.music_assistant_description),
        ) {
            text(
                id = "musicAssistantAddress",
                title = stringResource(Res.string.octo_server_address),
                description = address.ifBlank { null },
                value = address,
                placeholder = stringResource(Res.string.music_assistant_address_placeholder),
            ) { address = it.trim() }
            text(
                id = "musicAssistantUsername",
                title = stringResource(Res.string.username),
                description = username.ifBlank { null },
                value = username,
            ) { username = it.trim() }
            text(
                id = "musicAssistantPassword",
                title = stringResource(Res.string.password),
                // Masked so a typed password is visible as entered without showing it.
                description = "\u2022".repeat(password.length).ifBlank { null },
                value = password,
                secret = true,
            ) { password = it }
            action(
                id = "musicAssistantConnect",
                title = stringResource(Res.string.octo_connect),
                description = status,
                enabled = signIn != MusicAssistantSignInState.Connecting && address.isNotBlank() && username.isNotBlank(),
            ) {
                if (password.isEmpty()) {
                    signIn = MusicAssistantSignInState.PasswordNeeded
                    return@action
                }
                signIn = MusicAssistantSignInState.Connecting
                scope.launch {
                    MusicAssistant
                        .signIn(address, username, password, deviceState.localDeviceName)
                        .onSuccess {
                            password = ""
                            address = settings.musicAssistantServerUrl
                            signIn = MusicAssistantSignInState.Idle
                        }.onFailure { error ->
                            if (error is CancellationException) throw error
                            signIn = MusicAssistantSignInState.Failed(error.musicAssistantSignInFailureText())
                        }
                }
            }
            if (signedIn) {
                action(
                    id = "musicAssistantSignOut",
                    title = stringResource(Res.string.logout),
                ) {
                    MusicAssistant.signOut()
                    signIn = MusicAssistantSignInState.Idle
                }
            }
        }
    }
}

private suspend fun Throwable.musicAssistantSignInFailureText(): String =
    when {
        this is MusicAssistantException && code == MusicAssistant.AUTH_FAILED -> {
            getString(Res.string.octo_error_wrong_password)
        }

        this is MusicAssistantException -> {
            getString(Res.string.octo_connect_failed, message?.takeIf(String::isNotBlank) ?: code.toString())
        }

        this is IllegalArgumentException -> {
            getString(Res.string.music_assistant_bad_address)
        }

        else -> {
            getString(Res.string.music_assistant_unreachable)
        }
    }
