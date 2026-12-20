/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 *
 * Publishes the app's speakers to Android's output switcher.
 */

package com.metrolist.android.cast

import android.content.Context
import android.content.IntentFilter
import android.os.Bundle
import androidx.mediarouter.media.MediaRouteDescriptor
import androidx.mediarouter.media.MediaRouteDiscoveryRequest
import androidx.mediarouter.media.MediaRouteProvider
import androidx.mediarouter.media.MediaRouteProviderDescriptor
import androidx.mediarouter.media.MediaRouteProviderService
import androidx.mediarouter.media.MediaRouter
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal const val SYSTEM_SPEAKER_CATEGORY = "com.metrolist.android.cast.CATEGORY_SPEAKER"
internal const val SYSTEM_SPEAKER_ROUTE_ID = "com.metrolist.android.cast.ROUTE_ID"

private const val ROUTE_VOLUME_MAX = 100

internal data class SystemSpeaker(
    val routeId: String,
    val name: String,
    val isGroup: Boolean,
    /** The speaker's volume from 0 to 1 while it plays, so Android's volume keys and slider reach it; null otherwise. */
    val volume: Float? = null,
)

/**
 * Speakers offered in Android's output switcher. [SystemSpeakerRouting] publishes them and performs the handoffs;
 * the provider service reports them to the system and forwards the user's choice. Used on the main thread only.
 */
internal object SystemSpeakerRoutes {
    interface Handler {
        fun select(routeId: String)

        /** Plays on this phone again if [routeId] is still the speaker playing. */
        fun release(routeId: String)

        fun setVolume(
            routeId: String,
            volume: Float,
        )
    }

    private val _speakers = MutableStateFlow<List<SystemSpeaker>>(emptyList())
    val speakers: StateFlow<List<SystemSpeaker>> = _speakers.asStateFlow()

    private val _scanning = MutableStateFlow(false)

    /** Whether the output switcher is open and asks for a scan. */
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    var handler: Handler? = null

    // The route chosen last, by the user in the output switcher or by the app following its own picker. Android
    // releases the previous route after selecting the next one, and that release must not pull playback back.
    private var selectedRouteId: String? = null

    fun publish(speakers: List<SystemSpeaker>) {
        _speakers.value = speakers
    }

    fun setScanning(scanning: Boolean) {
        _scanning.value = scanning
    }

    fun follow(routeId: String?) {
        selectedRouteId = routeId
    }

    fun select(routeId: String) {
        selectedRouteId = routeId
        handler?.select(routeId)
    }

    fun release(routeId: String) {
        if (selectedRouteId != routeId) return
        selectedRouteId = null
        handler?.release(routeId)
    }

    fun setVolume(
        routeId: String,
        volume: Float,
    ) {
        handler?.setVolume(routeId, volume.coerceIn(0f, 1f))
    }

    fun volumeOf(routeId: String): Float? = speakers.value.firstOrNull { it.routeId == routeId }?.volume
}

class SystemSpeakerRouteProviderService : MediaRouteProviderService() {
    private var provider: SystemSpeakerRouteProvider? = null

    override fun onCreateMediaRouteProvider(): MediaRouteProvider = SystemSpeakerRouteProvider(this).also { provider = it }

    override fun onDestroy() {
        provider?.release()
        provider = null
        super.onDestroy()
    }
}

private class SystemSpeakerRouteProvider(
    context: Context,
) : MediaRouteProvider(context) {
    private val scope = MainScope()

    init {
        scope.launch { SystemSpeakerRoutes.speakers.collect(::publish) }
    }

    fun release() {
        scope.cancel()
        SystemSpeakerRoutes.setScanning(false)
    }

    private fun publish(speakers: List<SystemSpeaker>) {
        val filter = IntentFilter().apply { addCategory(SYSTEM_SPEAKER_CATEGORY) }
        // Other apps never see these speakers, and a choice is accepted only for this app's own session.
        val packages = setOf(context.packageName)
        descriptor =
            MediaRouteProviderDescriptor
                .Builder()
                .addRoutes(
                    speakers.map { speaker ->
                        MediaRouteDescriptor
                            .Builder(speaker.routeId, speaker.name)
                            .addControlFilter(filter)
                            .setDeviceType(
                                if (speaker.isGroup) {
                                    MediaRouter.RouteInfo.DEVICE_TYPE_GROUP
                                } else {
                                    MediaRouter.RouteInfo.DEVICE_TYPE_REMOTE_SPEAKER
                                },
                            ).setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
                            .setVolumeHandling(
                                if (speaker.volume == null) {
                                    MediaRouter.RouteInfo.PLAYBACK_VOLUME_FIXED
                                } else {
                                    MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE
                                },
                            ).setVolumeMax(ROUTE_VOLUME_MAX)
                            .setVolume(((speaker.volume ?: 0f) * ROUTE_VOLUME_MAX).roundToInt())
                            .setExtras(Bundle().apply { putString(SYSTEM_SPEAKER_ROUTE_ID, speaker.routeId) })
                            .setVisibilityRestricted(packages)
                            .build()
                    },
                ).build()
    }

    override fun onDiscoveryRequestChanged(request: MediaRouteDiscoveryRequest?) {
        SystemSpeakerRoutes.setScanning(request?.isActiveScan == true)
    }

    override fun onCreateRouteController(
        routeId: String,
        routeControllerOptions: RouteControllerOptions,
    ): RouteController? {
        if (routeControllerOptions.clientPackageName != context.packageName) return null
        if (SystemSpeakerRoutes.speakers.value.none { it.routeId == routeId }) return null
        return SpeakerRouteController(routeId)
    }

    private class SpeakerRouteController(
        private val routeId: String,
    ) : RouteController() {
        override fun onSelect() = SystemSpeakerRoutes.select(routeId)

        override fun onUnselect(reason: Int) = SystemSpeakerRoutes.release(routeId)

        // While a speaker plays, Android sends its volume keys and slider to the selected route, not the media session.
        override fun onSetVolume(volume: Int) = SystemSpeakerRoutes.setVolume(routeId, volume.toFloat() / ROUTE_VOLUME_MAX)

        override fun onUpdateVolume(delta: Int) {
            val current = SystemSpeakerRoutes.volumeOf(routeId) ?: return
            SystemSpeakerRoutes.setVolume(routeId, current + delta.toFloat() / ROUTE_VOLUME_MAX)
        }
    }
}
