@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.metrolist.shared.cast.CastConnectionStatus
import com.metrolist.shared.cast.CastDevice
import com.metrolist.shared.cast.CastProtocol
import com.metrolist.shared.cast.CastState
import com.metrolist.shared.cast.SonosSpeaker
import com.metrolist.shared.deviceconnect.DEVICE_PAIRING_OFFERED
import com.metrolist.shared.deviceconnect.DcSyncState
import com.metrolist.shared.deviceconnect.DeviceConnectManager
import com.metrolist.shared.deviceconnect.DeviceConnectPlaybackStatus
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.app_name
import com.metrolist.shared.generated.resources.available_devices
import com.metrolist.shared.generated.resources.connected_devices
import com.metrolist.shared.generated.resources.device_connect_default_device
import com.metrolist.shared.generated.resources.device_connect_default_device_description
import com.metrolist.shared.generated.resources.device_connect_enable
import com.metrolist.shared.generated.resources.device_connect_grant_permission
import com.metrolist.shared.generated.resources.device_connect_pair_hint
import com.metrolist.shared.generated.resources.disconnect_cast
import com.metrolist.shared.generated.resources.listen_together_connected
import com.metrolist.shared.generated.resources.music_assistant
import com.metrolist.shared.generated.resources.music_assistant_failed
import com.metrolist.shared.generated.resources.music_assistant_no_subsonic
import com.metrolist.shared.generated.resources.music_assistant_songs_unavailable
import com.metrolist.shared.generated.resources.no_compatible_devices
import com.metrolist.shared.generated.resources.no_device_connected
import com.metrolist.shared.generated.resources.no_device_found
import com.metrolist.shared.generated.resources.no_other_devices_nearby
import com.metrolist.shared.generated.resources.none
import com.metrolist.shared.generated.resources.octo_connect_devices
import com.metrolist.shared.generated.resources.scrobble_connecting
import com.metrolist.shared.generated.resources.sonos_group_speakers
import com.metrolist.shared.generated.resources.sonos_speaker_volume
import com.metrolist.shared.musicassistant.MusicAssistant
import com.metrolist.shared.musicassistant.MusicAssistantPlayer
import com.metrolist.shared.musicassistant.isMusicAssistantRoom
import com.metrolist.shared.musicassistant.musicAssistantPeerId
import com.metrolist.shared.octo.connect.octoConnectPeerId
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.ui.components.DropdownMenu
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.ui.utils.toPolygonShape
import com.metrolist.shared.ui.utils.verticalScrollWithDrag
import org.jetbrains.compose.resources.stringResource

@Composable
fun ConnectedDevicesContent(
    devices: List<CastDevice>,
    castState: CastState,
    onDeviceClick: (CastDevice) -> Unit,
    onDisconnectCast: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    deviceState: DeviceConnectManager.State? = null,
    syncState: DcSyncState = DcSyncState(),
    onEnableDeviceConnect: (() -> Unit)? = null,
    onTransferTo: (String) -> Unit = {},
    permissionRequired: Boolean = false,
    onOpenIntegrations: (() -> Unit)? = null,
    closeButtonModifier: Modifier = Modifier,
    sonosSpeakers: List<SonosSpeaker> = emptyList(),
    onSonosSpeakerGroupedChange: (SonosSpeaker, Boolean) -> Unit = { _, _ -> },
    onSonosSpeakerVolumeChange: (SonosSpeaker, Float) -> Unit = { _, _ -> },
) {
    val activeCast = castState.device.takeIf { Settings.shared.castEnabled && castState.status != CastConnectionStatus.DISCONNECTED }
    val groupSpeakers =
        sonosSpeakers
            .takeIf { activeCast?.protocol == CastProtocol.SONOS && castState.isConnected && it.size > 1 }
            .orEmpty()
    // Matches the "Kitchen + Living Room" names discovery gives Sonos groups, which go stale once rooms change here.
    val activeCastName =
        groupSpeakers
            .filter { it.inGroup }
            .takeIf { it.isNotEmpty() }
            ?.joinToString(" + ") { it.name }
            ?: activeCast?.name
    val peers =
        deviceState
            ?.peers
            .orEmpty()
            .filter { it.state == DeviceConnectManager.PeerState.CONNECTED && DEVICE_PAIRING_OFFERED }
    val activePeer = peers.firstOrNull { it.id == syncState.targetId && it.id != deviceState?.localDeviceId }
    val availablePeers = peers.filterNot { it.id == activePeer?.id }
    val speakers = deviceState?.musicAssistantPlayers.orEmpty()
    val musicAssistant by MusicAssistant.state.collectAsState()
    val allSpeakers = musicAssistant.players.takeIf { speakers.isNotEmpty() }.orEmpty()
    val availableCast =
        devices.filter { device ->
            Settings.shared.castEnabled && device.id != activeCast?.id && !device.isMusicAssistantRoom(allSpeakers)
        }
    val activeSpeaker = speakers.firstOrNull { musicAssistantPeerId(it.id) == syncState.targetId }
    val availableSpeakers = speakers.filterNot { it.id == activeSpeaker?.id }
    val octoDevices = deviceState?.octoDevices.orEmpty()
    val activeOctoDevice = octoDevices.firstOrNull { octoConnectPeerId(it.deviceId) == syncState.targetId }
    val availableOctoDevices = octoDevices.filterNot { it.deviceId == activeOctoDevice?.deviceId }
    val octoConnectLabel = stringResource(Res.string.octo_connect_devices)
    val speakerNames = allSpeakers.associate { it.id to it.name }
    // Rooms that can play along with the speaker playing now, as the Sonos group controls offer them when casting.
    val speakerGroup =
        activeSpeaker
            ?.let { leader ->
                listOf(leader) +
                    allSpeakers.filter {
                        it.id != leader.id && it.available && it.enabled && !it.hidden &&
                            (it.id in leader.groupMembers || it.id in leader.canGroupWith)
                    }
            }?.takeIf { it.size > 1 }
            ?.map { player ->
                SonosSpeaker(
                    id = player.id,
                    name = player.name,
                    inGroup = player.id == activeSpeaker.id || player.id in activeSpeaker.groupMembers,
                    isLeader = player.id == activeSpeaker.id,
                    volume = player.volumeLevel?.coerceIn(0, 100)?.div(100f),
                )
            }.orEmpty()
    val musicAssistantLabel = stringResource(Res.string.music_assistant)
    val empty =
        activeCast == null && activePeer == null && activeSpeaker == null && activeOctoDevice == null && availableCast.isEmpty() &&
            availablePeers.isEmpty() && availableSpeakers.isEmpty() && availableOctoDevices.isEmpty()
    val connectingLabel = stringResource(Res.string.scrobble_connecting)
    Column(
        modifier.fillMaxWidth().verticalScrollWithDrag(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SheetHeader(
            title = stringResource(Res.string.connected_devices),
            actions = { SheetCloseButton(onClick = onClose, modifier = closeButtonModifier) },
        )
        if (empty) {
            Column(
                Modifier.fillMaxWidth().padding(vertical = 20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                DeviceEmblem(large = true)
                Text(
                    stringResource(Res.string.no_device_found),
                    style = MaterialTheme.typography.headlineSmall,
                    textAlign = TextAlign.Center,
                )
                Text(
                    stringResource(Res.string.no_compatible_devices),
                    style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
            }
        } else {
            DeviceSectionTitle(stringResource(Res.string.listen_together_connected))
            if (activeCast == null && activePeer == null && activeSpeaker == null && activeOctoDevice == null) {
                EmptyDeviceSection(stringResource(Res.string.no_device_connected))
            } else {
                val count = listOfNotNull(activeCast, activePeer, activeSpeaker, activeOctoDevice).size
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    activeCast?.let { device ->
                        ConnectedDeviceRow(
                            name = activeCastName ?: device.name,
                            subtitle =
                                if (castState.status ==
                                    CastConnectionStatus.CONNECTING
                                ) {
                                    connectingLabel
                                } else {
                                    protocolName(device.protocol)
                                },
                            icon = MetrolistIcons.Outlined.Cast,
                            index = 0,
                            count = count,
                            onClick = onDisconnectCast,
                            connected = true,
                            connecting = castState.status == CastConnectionStatus.CONNECTING,
                        )
                    }
                    activePeer?.let { peer ->
                        ConnectedDeviceRow(
                            name = peer.name,
                            subtitle = stringResource(Res.string.app_name),
                            icon = MetrolistIcons.Outlined.Devices,
                            index = count - 1,
                            count = count,
                            connected = true,
                            onClick = { deviceState?.localDeviceId?.let(onTransferTo) },
                        )
                    }
                    activeSpeaker?.let { speaker ->
                        ConnectedDeviceRow(
                            name = speaker.displayName(speakerNames),
                            subtitle = musicAssistantLabel,
                            icon = MetrolistIcons.Outlined.Cast,
                            index = count - 1,
                            count = count,
                            connected = true,
                            onClick = { deviceState?.localDeviceId?.let(onTransferTo) },
                        )
                    }
                    activeOctoDevice?.let { device ->
                        ConnectedDeviceRow(
                            name = device.name,
                            subtitle = octoConnectLabel,
                            icon = MetrolistIcons.Outlined.Devices,
                            index = count - 1,
                            count = count,
                            connected = true,
                            onClick = { deviceState?.localDeviceId?.let(onTransferTo) },
                        )
                    }
                }
            }
            if (groupSpeakers.isNotEmpty()) {
                DeviceSectionTitle(stringResource(Res.string.sonos_group_speakers))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    groupSpeakers.forEachIndexed { index, speaker ->
                        SonosSpeakerRow(
                            speaker = speaker,
                            index = index,
                            count = groupSpeakers.size,
                            onGroupedChange = { grouped ->
                                // Unchecking the last room left stops casting, like the disconnect button.
                                if (!grouped && groupSpeakers.none { it.inGroup && it.id != speaker.id }) {
                                    onDisconnectCast()
                                } else {
                                    onSonosSpeakerGroupedChange(speaker, grouped)
                                }
                            },
                            onVolumeChange = { onSonosSpeakerVolumeChange(speaker, it) },
                        )
                    }
                }
            }
            if (speakerGroup.isNotEmpty()) {
                DeviceSectionTitle(stringResource(Res.string.sonos_group_speakers))
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    speakerGroup.forEachIndexed { index, speaker ->
                        SonosSpeakerRow(
                            speaker = speaker,
                            index = index,
                            count = speakerGroup.size,
                            onGroupedChange = { grouped ->
                                // Unchecking the last room left brings playback back here, like the Sonos controls.
                                if (!grouped && speakerGroup.none { it.inGroup && it.id != speaker.id }) {
                                    deviceState?.localDeviceId?.let(onTransferTo)
                                } else {
                                    activeSpeaker?.let { leader -> MusicAssistant.setGrouped(speaker.id, leader.id, grouped) }
                                }
                            },
                            onVolumeChange = { MusicAssistant.setVolume(speaker.id, it) },
                        )
                    }
                }
            }
            DeviceSectionTitle(stringResource(Res.string.available_devices))
            if (availableCast.isEmpty() && availablePeers.isEmpty() && availableSpeakers.isEmpty() && availableOctoDevices.isEmpty()) {
                Text(
                    stringResource(Res.string.no_other_devices_nearby),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    val count = availableSpeakers.size + availableCast.size + availablePeers.size + availableOctoDevices.size
                    // Music Assistant keeps playing after the app closes, so its speakers come before the app's own casting.
                    availableSpeakers.forEachIndexed { index, speaker ->
                        ConnectedDeviceRow(
                            speaker.displayName(speakerNames),
                            musicAssistantLabel,
                            MetrolistIcons.Outlined.Cast,
                            index,
                            count,
                            enabled = !castState.isConnected && castState.status != CastConnectionStatus.CONNECTING,
                            onClick = { onTransferTo(musicAssistantPeerId(speaker.id)) },
                        )
                    }
                    availableCast.forEachIndexed { index, device ->
                        ConnectedDeviceRow(
                            device.name,
                            protocolName(device.protocol),
                            MetrolistIcons.Outlined.Cast,
                            index + availableSpeakers.size,
                            count,
                            enabled = castState.status != CastConnectionStatus.CONNECTING,
                            onClick = { onDeviceClick(device) },
                        )
                    }
                    availablePeers.forEachIndexed { index, peer ->
                        ConnectedDeviceRow(
                            peer.name,
                            stringResource(Res.string.app_name),
                            MetrolistIcons.Outlined.Devices,
                            index + availableSpeakers.size + availableCast.size,
                            count,
                            enabled = !castState.isConnected && castState.status != CastConnectionStatus.CONNECTING,
                            onClick = { onTransferTo(peer.id) },
                        )
                    }
                    availableOctoDevices.forEachIndexed { index, device ->
                        ConnectedDeviceRow(
                            device.name,
                            octoConnectLabel,
                            MetrolistIcons.Outlined.Devices,
                            index + availableSpeakers.size + availableCast.size + availablePeers.size,
                            count,
                            enabled = !castState.isConnected && castState.status != CastConnectionStatus.CONNECTING,
                            onClick = { onTransferTo(octoConnectPeerId(device.deviceId)) },
                        )
                    }
                }
            }
        }
        castState.error
            ?.takeIf {
                Settings.shared.castEnabled
            }?.let { Text(stringResource(it.stringResource), color = MaterialTheme.colorScheme.error) }
        if (syncState.error != null || syncState.controllerIds.isNotEmpty()) DeviceConnectPlaybackStatus(syncState)
        if (speakers.isNotEmpty() && musicAssistant.hasSubsonicProvider == false) {
            Text(stringResource(Res.string.music_assistant_no_subsonic), color = MaterialTheme.colorScheme.error)
        }
        musicAssistant.failure?.takeIf { speakers.isNotEmpty() && musicAssistant.hasSubsonicProvider != false }?.let { failure ->
            Text(
                failure.reason?.let { stringResource(Res.string.music_assistant_failed, it) }
                    ?: stringResource(Res.string.music_assistant_songs_unavailable),
                color = MaterialTheme.colorScheme.error,
            )
        }
        if (deviceState != null && DEVICE_PAIRING_OFFERED) {
            val pairedDevices = deviceState.pairedDevices
            if (pairedDevices.isNotEmpty()) {
                var defaultDeviceId by Settings.shared::deviceConnectDefaultDeviceId
                var showDefaults by remember { mutableStateOf(false) }
                DeviceSectionTitle(stringResource(Res.string.device_connect_default_device))
                Text(
                    stringResource(Res.string.device_connect_default_device_description),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Box {
                    TextButton(onClick = { showDefaults = true }, shapes = ButtonDefaults.shapes()) {
                        Text(pairedDevices.firstOrNull { it.deviceId == defaultDeviceId }?.deviceName ?: stringResource(Res.string.none))
                    }
                    DropdownMenu(expanded = showDefaults, onDismissRequest = { showDefaults = false }) {
                        DropdownMenuItem(
                            text = { Text(stringResource(Res.string.none)) },
                            onClick = {
                                defaultDeviceId = ""
                                showDefaults = false
                            },
                        )
                        pairedDevices.forEach { device ->
                            DropdownMenuItem(
                                text = { Text(device.deviceName) },
                                onClick = {
                                    defaultDeviceId = device.deviceId
                                    showDefaults = false
                                },
                            )
                        }
                    }
                }
            }
            if (!deviceState.enabled && onEnableDeviceConnect != null) {
                Button(onClick = onEnableDeviceConnect, modifier = Modifier.fillMaxWidth(), shapes = ButtonDefaults.shapes()) {
                    Text(
                        stringResource(
                            if (permissionRequired) Res.string.device_connect_grant_permission else Res.string.device_connect_enable,
                        ),
                    )
                }
            }
            Text(
                stringResource(Res.string.device_connect_pair_hint),
                style = MaterialTheme.typography.bodySmall,
                color = if (onOpenIntegrations != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .then(onOpenIntegrations?.let { Modifier.clickable(role = Role.Button, onClick = it) } ?: Modifier)
                        .padding(vertical = 4.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
    }
}

// Matches the "Kitchen + Living Room" names the Sonos rows use for a group.
private fun MusicAssistantPlayer.displayName(names: Map<String, String>): String =
    groupMembers
        .takeIf { it.size > 1 }
        ?.mapNotNull { names[it] }
        ?.takeIf { it.size > 1 }
        ?.joinToString(" + ")
        ?: name

@Composable
private fun DeviceSectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier =
            Modifier.semantics {
                heading()
            },
    )
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun DeviceEmblem(large: Boolean = false) {
    Box(
        Modifier
            .size(
                if (large) 136.dp else 56.dp,
            ).background(MaterialTheme.colorScheme.secondaryContainer, MaterialShapes.Cookie7Sided.toPolygonShape()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            MetrolistIcons.Outlined.Devices,
            null,
            Modifier.size(if (large) 40.dp else 20.dp),
            tint = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun EmptyDeviceSection(label: String) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DeviceEmblem()
        Text(label, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f, fill = false))
    }
}

@Composable
private fun SonosSpeakerRow(
    speaker: SonosSpeaker,
    index: Int,
    count: Int,
    onGroupedChange: (Boolean) -> Unit,
    onVolumeChange: (Float) -> Unit,
) {
    // Holds the value while dragging so refreshes from the speaker don't move the thumb; sent once on release.
    var draggedVolume by remember(speaker.id) { mutableStateOf<Float?>(null) }
    val volumeLabel = stringResource(Res.string.sonos_speaker_volume, speaker.name)
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = deviceRowShape(index, count),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = speaker.inGroup,
                        role = Role.Checkbox,
                        onValueChange = onGroupedChange,
                    ).padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Checkbox(checked = speaker.inGroup, onCheckedChange = null)
                Text(speaker.name, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            }
            val volume = speaker.volume
            if (speaker.inGroup && volume != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        MetrolistIcons.AutoMirrored.Outlined.VolumeUp,
                        null,
                        Modifier.size(20.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Slider(
                        value = draggedVolume ?: volume,
                        onValueChange = { draggedVolume = it },
                        onValueChangeFinished = {
                            draggedVolume?.let(onVolumeChange)
                            draggedVolume = null
                        },
                        modifier = Modifier.weight(1f).semantics { contentDescription = volumeLabel },
                    )
                }
            }
        }
    }
}

private fun deviceRowShape(
    index: Int,
    count: Int,
) = RoundedCornerShape(
    topStart = if (index == 0) 20.dp else 5.dp,
    topEnd = if (index == 0) 20.dp else 5.dp,
    bottomStart = if (index == count - 1) 20.dp else 5.dp,
    bottomEnd = if (index == count - 1) 20.dp else 5.dp,
)

@Composable
private fun ConnectedDeviceRow(
    name: String,
    subtitle: String,
    icon: ImageVector,
    index: Int,
    count: Int,
    onClick: () -> Unit,
    connected: Boolean = false,
    connecting: Boolean = false,
    enabled: Boolean = true,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        color = MaterialTheme.colorScheme.surfaceContainerLowest,
        shape = deviceRowShape(index, count),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(40.dp).background(MaterialTheme.colorScheme.secondaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer)
            }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (connecting) LoadingIndicator(Modifier.size(20.dp))
            if (connected) {
                IconButton(onClick = onClick, shapes = IconButtonDefaults.shapes()) {
                    Icon(MetrolistIcons.Outlined.Close, stringResource(Res.string.disconnect_cast))
                }
            }
        }
    }
}
