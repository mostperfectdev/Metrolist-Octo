/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.cast

import com.metrolist.android.deviceconnect.AndroidDeviceConnect
import com.metrolist.shared.cast.CastConnectionStatus
import com.metrolist.shared.cast.CastDevice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

// How long a switch between a Connect target and a directly cast speaker waits for the first one to let go.
private val HANDOFF_RELEASE_TIMEOUT = 15.seconds

/**
 * Moves playback between this phone, speakers it casts to and Connect targets, for the in-app device list and
 * Android's output switcher alike. Casting and Connect cannot run together, so the one playing lets go first.
 * Used on the main thread only.
 */
internal class OutputSwitcher(
    private val scope: CoroutineScope,
    private val outputs: RemoteOutputs,
    private val castTo: (CastDevice) -> Job?,
    private val disconnectCast: () -> Job,
) {
    private val deviceConnect = AndroidDeviceConnect.manager
    private val _switching = MutableStateFlow(false)
    private var switchJob: Job? = null

    /** Whether a switch is under way, during which no output may be playing for a moment. */
    val switching: StateFlow<Boolean> = _switching.asStateFlow()

    fun switchTo(device: CastDevice) =
        switch {
            if (deviceConnect.remote.isFollowing) {
                deviceConnect.remote.transferTo(deviceConnect.state.value.localDeviceId)
                withTimeoutOrNull(HANDOFF_RELEASE_TIMEOUT) {
                    deviceConnect.remote.state.first { it.sessionId == null }
                    // Casting takes the song the phone has loaded, so the music taken back has to be in place.
                    deviceConnect.remote.awaitHandled()
                } ?: return@switch
            }
            castTo(device)?.join()
        }

    /** Hands playback to the Connect target [peerId], or takes it back when that is this phone's own device id. */
    fun switchTo(peerId: String) =
        switch {
            if (outputs.castStatus != CastConnectionStatus.DISCONNECTED) {
                withTimeoutOrNull(HANDOFF_RELEASE_TIMEOUT) { disconnectCast().join() } ?: return@switch
            }
            deviceConnect.remote.transferTo(peerId)
            deviceConnect.remote.awaitHandled()
        }

    /** Plays on this phone again. */
    fun switchToPhone() {
        if (outputs.castStatus == CastConnectionStatus.DISCONNECTED) return switchTo(deviceConnect.state.value.localDeviceId)
        switch { disconnectCast().join() }
    }

    fun cancel() {
        switchJob?.cancel()
    }

    private fun switch(block: suspend () -> Unit) {
        switchJob?.cancel()
        _switching.value = true
        val job = scope.launch { block() }
        switchJob = job
        scope.launch {
            job.join()
            if (switchJob === job) _switching.value = false
        }
    }
}
