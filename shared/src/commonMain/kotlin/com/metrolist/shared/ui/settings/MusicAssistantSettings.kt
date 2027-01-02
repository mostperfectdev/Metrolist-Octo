/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("ktlint:standard:no-wildcard-imports")

package com.metrolist.shared.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.musicassistant.MusicAssistant
import com.metrolist.shared.musicassistant.MusicAssistantStatus
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource

@Composable
internal fun SettingsUiRegistryBuilder.musicAssistantPage(
    host: DeviceConnectSettingsHost,
    onRequestLocalNetworkAccess: (((Boolean) -> Unit) -> Unit)?,
) {
    val settings = Settings.shared
    val scope = rememberCoroutineScope()
    val deviceState by host.state.collectAsState()
    val connection by MusicAssistant.state.collectAsState()
    val signedIn = settings.musicAssistantToken.isNotBlank()
    // Kept here because the form leaves the composition when it scrolls out of view.
    val signIn = remember { MusicAssistantSignInState(scope) }
    val rejected = signedIn && connection.status == MusicAssistantStatus.SIGNED_OUT
    val server = connection.serverName ?: settings.musicAssistantServerUrl
    val speakers = connection.selectablePlayers.size

    val status =
        when {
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

            else -> {
                stringResource(Res.string.octo_connecting)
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
            if (signedIn && !rejected) {
                info(
                    id = "musicAssistantStatus",
                    title = settings.musicAssistantUsername.ifBlank { server },
                    description = status,
                )
            } else {
                custom(
                    id = "musicAssistantSignIn",
                    title = stringResource(Res.string.octo_connect),
                    description = if (rejected) stringResource(Res.string.music_assistant_signed_out) else null,
                ) {
                    MusicAssistantSignIn(
                        state = signIn,
                        deviceName = deviceState.localDeviceName,
                        notice = if (rejected) stringResource(Res.string.music_assistant_signed_out) else null,
                        localNetworkDenied = host.permissionRequired,
                        onRequestLocalNetworkAccess = onRequestLocalNetworkAccess,
                    )
                }
            }
            if (signedIn) {
                action(
                    id = "musicAssistantSignOut",
                    title = stringResource(Res.string.logout),
                ) {
                    MusicAssistant.signOut()
                }
            }
        }
    }
}
