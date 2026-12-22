/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Keeps Android's output switcher in step with the app's speakers.
 */

package com.metrolist.android.cast

import android.content.Context
import androidx.compose.runtime.snapshotFlow
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import androidx.mediarouter.media.MediaRouterParams
import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.shared.cast.CastConnectionStatus
import com.metrolist.shared.cast.CastDevice
import com.metrolist.shared.cast.JvmCastManager
import com.metrolist.shared.musicassistant.MusicAssistant
import com.metrolist.shared.musicassistant.isMusicAssistantRoom
import com.metrolist.shared.musicassistant.musicAssistantPeerId
import com.metrolist.shared.octo.connect.OctoConnectDevice
import com.metrolist.shared.octo.connect.octoConnectPeerId
import com.metrolist.shared.settings.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

// How long a switch between a Music Assistant speaker and a directly cast speaker waits for the first one to let go.
private val HANDOFF_RELEASE_TIMEOUT = 15.seconds

/**
 * Lists Music Assistant speakers, the person's other Octo devices and the speakers found on this network in Android's
 * output switcher, hands playback to the one picked there as the in-app picker does, and marks the one playing as
 * selected.
 */
internal class SystemSpeakerRouting(
    context: Context,
    private val scope: CoroutineScope,
    private val castManager: JvmCastManager,
    private val castTo: (CastDevice) -> Unit,
    private val disconnectCast: () -> Unit,
    private val outputs: RemoteOutputs,
) : SystemSpeakerRoutes.Handler {
    private val deviceConnect = AndroidDeviceConnect.manager
    private val router = MediaRouter.getInstance(context)
    private val callback =
        object : MediaRouter.Callback() {
            override fun onRouteAdded(
                router: MediaRouter,
                route: MediaRouter.RouteInfo,
            ) = syncSelection()
        }
    private var handoffJob: Job? = null

    init {
        router.routerParams =
            MediaRouterParams
                .Builder()
                .setMediaTransferReceiverEnabled(true)
                .setMediaTransferRestrictedToSelfProviders(true)
                .setTransferToLocalEnabled(true)
                .build()
        // Registering the category is what makes Android list this app's speakers for its media session.
        router.addCallback(
            MediaRouteSelector.Builder().addControlCategory(SYSTEM_SPEAKER_CATEGORY).build(),
            callback,
            MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY,
        )
        SystemSpeakerRoutes.handler = this
        scope.launch {
            combine(
                castManager.devices,
                castManager.state,
                deviceConnect.state,
                MusicAssistant.state,
                snapshotFlow { Settings.shared.castEnabled },
            ) { devices, castState, deviceState, musicAssistant, castEnabled ->
                val speakers = deviceState.musicAssistantPlayers
                val allSpeakers = musicAssistant.players.takeIf { speakers.isNotEmpty() }.orEmpty()
                val active = castState.device?.takeIf { castState.status != CastConnectionStatus.DISCONNECTED }
                // The speaker being cast to stays listed even when it is also a Music Assistant room, so Android
                // shows it as selected and sends it the volume keys.
                val castDevices =
                    (listOfNotNull(active) + devices.filter { castEnabled && !it.isMusicAssistantRoom(allSpeakers) })
                        .distinctBy { it.id }
                speakers.map { SystemSpeaker(musicAssistantPeerId(it.id), it.name, speakerType(it.isGroup)) } +
                    deviceState.octoDevices.map { SystemSpeaker(octoConnectPeerId(it.deviceId), it.name, it.routeDeviceType) } +
                    castDevices.map { SystemSpeaker(castRouteId(it), it.name, speakerType(isGroup = " + " in it.name)) }
            }.combine(outputs.state) { speakers, output ->
                speakers.map { if (it.routeId == output?.routeId) it.copy(volume = output.volume) else it }
            }.distinctUntilChanged()
                .collect(SystemSpeakerRoutes::publish)
        }
        scope.launch {
            // An error ends a handoff the output switcher started, so the phone shows as selected again.
            combine(castManager.state, deviceConnect.remote.state) { castState, syncState ->
                Triple(outputs.current?.routeId, castState.error, syncState.error)
            }.distinctUntilChanged()
                .collect { (routeId, _, _) ->
                    SystemSpeakerRoutes.follow(routeId)
                    syncSelection()
                }
        }
    }

    fun release() {
        handoffJob?.cancel()
        if (SystemSpeakerRoutes.handler === this) SystemSpeakerRoutes.handler = null
        SystemSpeakerRoutes.publish(emptyList())
        router.removeCallback(callback)
    }

    override fun select(routeId: String) {
        if (outputs.current?.routeId == routeId) return
        handoffJob?.cancel()
        handoffJob =
            scope.launch {
                if (!isCastRoute(routeId)) {
                    if (castManager.state.value.status != CastConnectionStatus.DISCONNECTED) {
                        disconnectCast()
                        withTimeoutOrNull(HANDOFF_RELEASE_TIMEOUT) {
                            castManager.state.first { it.status == CastConnectionStatus.DISCONNECTED }
                        } ?: return@launch
                    }
                    deviceConnect.remote.transferTo(routeId)
                } else {
                    val device = castDevice(routeId) ?: return@launch
                    if (deviceConnect.remote.isActive) {
                        deviceConnect.remote.transferTo(deviceConnect.state.value.localDeviceId)
                        withTimeoutOrNull(HANDOFF_RELEASE_TIMEOUT) {
                            deviceConnect.remote.state.first { it.sessionId == null }
                        } ?: return@launch
                    }
                    castTo(device)
                }
            }
    }

    override fun release(routeId: String) {
        if (outputs.current?.routeId != routeId) return
        handoffJob?.cancel()
        if (isCastRoute(routeId)) {
            disconnectCast()
        } else {
            deviceConnect.remote.transferTo(deviceConnect.state.value.localDeviceId)
        }
    }

    override fun setVolume(
        routeId: String,
        volume: Float,
    ) {
        if (outputs.current?.routeId == routeId) outputs.setVolume(volume)
    }

    private fun castDevice(routeId: String): CastDevice? {
        val state = castManager.state.value
        return (listOfNotNull(state.device) + castManager.devices.value).firstOrNull { castRouteId(it) == routeId }
    }

    private fun syncSelection() {
        val routeId = outputs.current?.routeId
        val selected = router.selectedRoute.speakerRouteId()
        if (selected == routeId) return
        val route = routeId?.let { id -> router.routes.firstOrNull { it.speakerRouteId() == id } }
        if (route != null) {
            router.selectRoute(route)
        } else if (selected != null) {
            router.unselect(MediaRouter.UNSELECT_REASON_STOPPED)
        }
    }

    private fun MediaRouter.RouteInfo.speakerRouteId(): String? = extras?.getString(SYSTEM_SPEAKER_ROUTE_ID)
}

private fun speakerType(isGroup: Boolean): Int =
    if (isGroup) MediaRouter.RouteInfo.DEVICE_TYPE_GROUP else MediaRouter.RouteInfo.DEVICE_TYPE_REMOTE_SPEAKER

private val OctoConnectDevice.routeDeviceType: Int
    get() =
        when (platform) {
            "android", "ios" -> MediaRouter.RouteInfo.DEVICE_TYPE_SMARTPHONE
            else -> MediaRouter.RouteInfo.DEVICE_TYPE_COMPUTER
        }
