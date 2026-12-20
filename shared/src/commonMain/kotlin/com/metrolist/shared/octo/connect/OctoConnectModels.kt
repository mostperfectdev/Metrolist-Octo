/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo.connect

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/** Octo Connect's wire models, as the Octo server's `/rest/octoConnect*` endpoints read and write them. */

@Serializable
data class OctoConnectCapabilities(
    val canReceivePlayback: Boolean = false,
    val canControlVolume: Boolean = false,
    val canPlayOutside: Boolean = false,
    val canPlayRadio: Boolean = false,
    val autoplayRestricted: Boolean = false,
)

@Serializable
enum class OctoTrackKind {
    @SerialName("library")
    LIBRARY,

    @SerialName("outside")
    OUTSIDE,

    @SerialName("radio")
    RADIO,

    @SerialName("local")
    LOCAL,
}

@Serializable
enum class OctoRepeatMode {
    @SerialName("off")
    OFF,

    @SerialName("all")
    ALL,

    @SerialName("one")
    ONE,
}

@Serializable
data class OctoNowPlaying(
    val trackId: String? = null,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val coverArtId: String? = null,
    val durationMs: Long = 0L,
    val kind: OctoTrackKind = OctoTrackKind.LIBRARY,
    val playableRemotely: Boolean = true,
    val stationId: String? = null,
    val stationUuid: String? = null,
    val stationName: String? = null,
)

@Serializable
data class OctoQueueRow(
    val index: Int,
    val trackId: String? = null,
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val coverArtId: String? = null,
    val durationMs: Long = 0L,
    val kind: OctoTrackKind = OctoTrackKind.LIBRARY,
    val playableRemotely: Boolean = true,
)

/** `octoConnectState`'s body. The queue fields come only when the queue changed; the server keeps the rest. */
@Serializable
data class OctoConnectReport(
    val name: String? = null,
    val platform: String? = null,
    val appVersion: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0L,
    val playbackRate: Float = 1f,
    val volume: Float? = null,
    val muted: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: OctoRepeatMode = OctoRepeatMode.OFF,
    val current: OctoNowPlaying? = null,
    val queueIndex: Int? = null,
    val queueRevision: Long? = null,
    val queueWindowOffset: Int? = null,
    val queueCount: Int? = null,
    val queueTrackIds: List<String>? = null,
    val localTrackOffsets: List<Int>? = null,
    val queueTracks: List<OctoQueueRow>? = null,
    val capabilities: OctoConnectCapabilities? = null,
    val heartbeatMs: Int? = null,
    val explicitPlay: Boolean = false,
)

/** One of the person's devices as the server lists it. */
@Serializable
data class OctoConnectDevice(
    val deviceId: String,
    val baseDeviceId: String = "",
    val name: String = "",
    val platform: String = "",
    val appVersion: String = "",
    val online: Boolean = false,
    val isActive: Boolean = false,
    val revision: Long = 0L,
    val updatedAtServerMs: Long = 0L,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val positionMs: Long = 0L,
    val playbackRate: Float = 1f,
    val volume: Float? = null,
    val muted: Boolean = false,
    val shuffle: Boolean = false,
    val repeat: OctoRepeatMode = OctoRepeatMode.OFF,
    val current: OctoNowPlaying? = null,
    val queueIndex: Int? = null,
    val queueCount: Int = 0,
    val queueRevision: Long = 0L,
    val queueWindowOffset: Int = 0,
    val queueTrackIds: List<String>? = null,
    val localTrackOffsets: List<Int>? = null,
    val queueTracks: List<OctoQueueRow>? = null,
    val capabilities: OctoConnectCapabilities = OctoConnectCapabilities(),
)

/** The `snapshot` and `devices` events, and `octoConnectDevices`' answer. */
@Serializable
data class OctoConnectDevices(
    val serverNowMs: Long = 0L,
    val activeDeviceId: String? = null,
    val devices: List<OctoConnectDevice> = emptyList(),
    val selfDeviceId: String? = null,
    val selfBaseDeviceId: String? = null,
)

/** A `command` event: an action another device, or the server, sends this one. */
@Serializable
data class OctoConnectCommandEvent(
    val commandId: String,
    val fromDeviceId: String? = null,
    val fromDeviceName: String? = null,
    val serverNowMs: Long = 0L,
    val action: JsonObject,
)

/** A `commandAck` event: how the device a command went to says it went. */
@Serializable
data class OctoConnectCommandAck(
    val commandId: String,
    val targetDeviceId: String? = null,
    val ok: Boolean = false,
    val errorCode: String? = null,
    val message: String? = null,
)

@Serializable
data class OctoConnectCommandReply(
    val accepted: Boolean = false,
    val commandId: String = "",
    val errorCode: String? = null,
)

@Serializable
data class OctoConnectTransferResult(
    val ok: Boolean = false,
    val errorCode: String? = null,
    val message: String? = null,
    val skippedLocalCount: Int = 0,
    val skippedCurrentTitle: String? = null,
    val fromDevicePaused: Boolean = false,
)
