/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import com.metrolist.shared.deviceconnect.selectDeviceConnectHost
import kotlinx.coroutines.flow.Flow

/** A Music Assistant server that announces itself on the local network. */
internal data class DiscoveredMusicAssistant(
    val id: String,
    val name: String?,
    val address: String,
)

internal const val MUSIC_ASSISTANT_SERVICE_TYPE = "_mass._tcp."

/** The servers on the local network, updated as they come and go for as long as the flow is collected. */
internal expect fun discoverMusicAssistantServers(): Flow<List<DiscoveredMusicAssistant>>

/** Reads an announcement, whose TXT record holds the server's own info as Music Assistant sends it on connect. */
internal fun musicAssistantAnnouncement(
    id: String,
    hosts: List<String>,
    port: Int,
    property: (String) -> String?,
): DiscoveredMusicAssistant? {
    val ownUrl = property("internal_url") ?: property("base_url")
    val address =
        if (ownUrl?.startsWith("https://", ignoreCase = true) == true) {
            // A certificate is only valid for the name the server was set up with.
            ownUrl.trimEnd('/')
        } else {
            val host = selectDeviceConnectHost(hosts)?.takeIf { '%' !in it && port in 1..65535 } ?: return null
            "http://${if (':' in host) "[$host]" else host}:$port"
        }
    return DiscoveredMusicAssistant(id, property("name")?.takeIf(String::isNotBlank), address)
}
