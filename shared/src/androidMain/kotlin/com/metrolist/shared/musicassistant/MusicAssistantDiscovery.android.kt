/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.youtube.playback.AndroidContextProvider
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

private const val RESOLVE_ATTEMPTS = 3

internal actual fun discoverMusicAssistantServers(): Flow<List<DiscoveredMusicAssistant>> =
    callbackFlow {
        val context = AndroidContextProvider.applicationContext
        val nsd = context.getSystemService(NsdManager::class.java)
        val servers = ConcurrentHashMap<String, DiscoveredMusicAssistant>()
        val present = ConcurrentHashMap.newKeySet<String>()
        val found = Channel<NsdServiceInfo>(Channel.UNLIMITED)
        val multicastLock =
            context
                .getSystemService(WifiManager::class.java)
                .createMulticastLock("metrolist-music-assistant-discovery")
                .apply { setReferenceCounted(false) }

        // Older Android versions resolve only one service at a time, so a busy resolver is asked again.
        launch {
            for (service in found) {
                for (attempt in 1..RESOLVE_ATTEMPTS) {
                    val server = withTimeoutOrNull(5.seconds) { nsd.resolve(service) }
                    if (server != null) {
                        if (service.serviceName in present) {
                            servers[service.serviceName] = server
                            send(servers.values.toList())
                        }
                        break
                    }
                    delay(1.seconds)
                }
            }
        }

        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onServiceFound(service: NsdServiceInfo) {
                    present += service.serviceName
                    found.trySend(service)
                }

                override fun onServiceLost(service: NsdServiceInfo) {
                    present -= service.serviceName
                    servers.remove(service.serviceName)
                    trySend(servers.values.toList())
                }

                override fun onStartDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) = Logger.w("MusicAssistant", "server discovery failed: $errorCode")

                override fun onStopDiscoveryFailed(
                    serviceType: String,
                    errorCode: Int,
                ) = Logger.w("MusicAssistant", "server discovery did not stop: $errorCode")
            }
        val _ = runCatching { multicastLock.acquire() }
        runCatching { nsd.discoverServices(MUSIC_ASSISTANT_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Logger.w("MusicAssistant", "server discovery failed: ${it.message}") }
        awaitClose {
            // Throws when discovery never started.
            val _ = runCatching { nsd.stopServiceDiscovery(listener) }
            if (multicastLock.isHeld) multicastLock.release()
        }
    }

@Suppress("DEPRECATION")
private suspend fun NsdManager.resolve(service: NsdServiceInfo): DiscoveredMusicAssistant? =
    suspendCancellableCoroutine { continuation ->
        val listener =
            object : NsdManager.ResolveListener {
                override fun onResolveFailed(
                    serviceInfo: NsdServiceInfo,
                    errorCode: Int,
                ) {
                    if (continuation.isActive) continuation.resume(null)
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    val addresses =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            serviceInfo.hostAddresses
                        } else {
                            listOfNotNull(serviceInfo.host)
                        }
                    val server =
                        musicAssistantAnnouncement(
                            service.serviceName,
                            addresses.mapNotNull { it.hostAddress },
                            serviceInfo.port,
                        ) { key -> serviceInfo.attributes[key]?.decodeToString() }
                    if (continuation.isActive) continuation.resume(server)
                }
            }
        try {
            resolveService(service, listener)
        } catch (_: RuntimeException) {
            if (continuation.isActive) continuation.resume(null)
        }
    }
