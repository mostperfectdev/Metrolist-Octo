/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import com.metrolist.shared.deviceconnect.desktopDeviceConnectDiscoveryAddresses
import com.metrolist.shared.utils.Logger
import com.metrolist.shared.utils.MdnsDiscoverySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import java.util.concurrent.ConcurrentHashMap
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceListener

internal actual fun discoverMusicAssistantServers(): Flow<List<DiscoveredMusicAssistant>> =
    callbackFlow {
        val servers = ConcurrentHashMap<String, DiscoveredMusicAssistant>()
        val listener =
            object : ServiceListener {
                // JmDNS already resolves services through its built-in collector.
                override fun serviceAdded(event: ServiceEvent) = Unit

                override fun serviceRemoved(event: ServiceEvent) {
                    servers.remove(event.name)
                    trySend(servers.values.toList())
                }

                override fun serviceResolved(event: ServiceEvent) {
                    val info = event.info
                    servers[event.name] =
                        musicAssistantAnnouncement(
                            event.name,
                            info.inetAddresses.mapNotNull { it.hostAddress },
                            info.port,
                            info::getPropertyString,
                        ) ?: return
                    trySend(servers.values.toList())
                }
            }
        val session =
            MdnsDiscoverySession(
                addresses = ::desktopDeviceConnectDiscoveryAddresses,
                create = { JmDNS.create(it, "Metrolist") },
                configure = { it.addServiceListener("${MUSIC_ASSISTANT_SERVICE_TYPE}local.", listener) },
                onReset = {
                    servers.clear()
                    trySend(emptyList())
                },
                onError = { Logger.w("MusicAssistant", "server discovery failed: ${it.message}") },
            )
        session.start()
        awaitClose {
            runCatching { session.close() }
                .onFailure { Logger.w("MusicAssistant", "server discovery did not stop: ${it.message}") }
        }
    }.flowOn(Dispatchers.IO)
