/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.cast

import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.shared.cast.CastConnectionStatus
import com.metrolist.shared.cast.CastDevice
import com.metrolist.shared.cast.CastState
import com.metrolist.shared.deviceconnect.DcPlaybackAction
import com.metrolist.shared.deviceconnect.DcPlaybackCommand
import com.metrolist.shared.octo.connect.octoConnectPeerId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.seconds

private const val CAST_ROUTE_PREFIX = "cast:"

// How long a volume set here is shown while the output's own reports catch up with it.
private val REQUESTED_VOLUME_SHOWN = 2.seconds

internal fun castRouteId(device: CastDevice): String = CAST_ROUTE_PREFIX + device.id

internal fun isCastRoute(routeId: String): Boolean = routeId.startsWith(CAST_ROUTE_PREFIX)

/** What plays the music instead of this phone: a speaker being cast to, or the device or speaker Connect follows. */
data class RemoteOutput(
    /** The [castRouteId] of a cast speaker, otherwise the Connect peer id. */
    val routeId: String,
    /** From 0 to 1; null while it cannot be set, such as before the output has taken the music over. */
    val volume: Float?,
)

/** The one place that knows which output plays, for the media session and for Android's output switcher. */
internal class RemoteOutputs(
    private val scope: CoroutineScope,
    private val castState: StateFlow<CastState>,
    private val setCastVolume: (Float) -> Unit,
) {
    private class RequestedVolume(
        val routeId: String,
        val volume: Float,
    )

    private val deviceConnect = AndroidDeviceConnect.manager
    private val followedVolume = MutableStateFlow<Float?>(null)
    private val requestedVolume = MutableStateFlow<RequestedVolume?>(null)
    private var requestedVolumeJob: Job? = null

    /** The output playing now, null while this phone plays itself. */
    val current: RemoteOutput?
        get() {
            val cast = castState.value
            val castDevice = cast.device?.takeIf { cast.status != CastConnectionStatus.DISCONNECTED }
            val routeId = castDevice?.let(::castRouteId) ?: followedPeerId ?: return null
            val volume =
                when {
                    castDevice != null -> cast.volume.takeIf { cast.isConnected }
                    canSetVolume(routeId) -> followedVolume.value
                    else -> null
                }
            // Quick presses of a volume key each build on the one before, not on a report still on its way.
            return RemoteOutput(routeId, volume?.let { requestedVolume.value?.takeIf { it.routeId == routeId }?.volume ?: it })
        }

    val castStatus: CastConnectionStatus get() = castState.value.status

    val state: StateFlow<RemoteOutput?> =
        combine(castState, deviceConnect.state, deviceConnect.remote.state, followedVolume, requestedVolume) { _, _, _, _, _ -> current }
            .stateIn(scope, SharingStarted.Eagerly, current)

    private val followedPeerId: String?
        get() =
            deviceConnect.remote
                .takeIf { it.isFollowing }
                ?.state
                ?.value
                ?.targetId

    private fun canSetVolume(peerId: String): Boolean =
        deviceConnect.state.value.octoDevices
            .firstOrNull { octoConnectPeerId(it.deviceId) == peerId }
            ?.capabilities
            ?.canControlVolume != false

    /** Takes the volume the followed target reports; null when nothing is followed or the target has not answered yet. */
    fun onFollowedVolume(volume: Float?) {
        followedVolume.value = volume
    }

    fun setVolume(volume: Float) {
        val output = current?.takeIf { it.volume != null } ?: return
        val level = volume.coerceIn(0f, 1f)
        requestedVolume.value = RequestedVolume(output.routeId, level)
        requestedVolumeJob?.cancel()
        requestedVolumeJob =
            scope.launch {
                delay(REQUESTED_VOLUME_SHOWN)
                requestedVolume.value = null
            }
        if (isCastRoute(output.routeId)) {
            setCastVolume(level)
        } else {
            AndroidDeviceConnect.intercept(DcPlaybackCommand(DcPlaybackAction.VOLUME, volume = level))
        }
    }
}
