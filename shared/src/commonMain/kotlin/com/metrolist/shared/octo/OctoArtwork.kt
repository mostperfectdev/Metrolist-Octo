/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import coil3.map.Mapper
import coil3.request.Options
import io.ktor.http.Url

/**
 * Artwork URLs are stored and shared without credentials (Discord, Listen Together and share sheets pass them on),
 * so the token is added only when the image loader fetches one from the connected server.
 */
class OctoArtworkMapper : Mapper<String, String> {
    override fun map(
        data: String,
        options: Options,
    ): String? = OctoSession.client?.signArtworkUrl(data)
}

/** Whether `host` is the connected Octo server's, which may be on a private network. */
fun isOctoServerHost(host: String): Boolean {
    val server = OctoSession.client?.baseUrl ?: return false
    return runCatching { Url(server).host.equals(host.removeSuffix("."), ignoreCase = true) }.getOrDefault(false)
}

/** Whether `address` is a stream on the connected Octo server. */
fun isOctoStreamUrl(address: String): Boolean {
    val server = OctoSession.client?.baseUrl?.trimEnd('/') ?: return false
    return address.startsWith("$server/rest/stream?")
}
