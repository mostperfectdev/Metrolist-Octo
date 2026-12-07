/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import coil3.intercept.Interceptor
import coil3.request.ImageResult
import io.ktor.http.Url

/**
 * Artwork URLs are stored and shared without credentials (Discord, Listen Together and share sheets pass them on),
 * so the token is added only when the image loader fetches one from the connected server. The caches stay keyed by
 * the unsigned address, which is what the media session artwork provider and cache lookups ask for. Add this after
 * interceptors that rewrite the request data.
 */
class OctoArtworkInterceptor : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val address = request.data as? String ?: return chain.proceed()
        val signed = OctoSession.client?.signArtworkUrl(address) ?: return chain.proceed()
        return chain
            .withRequest(
                request
                    .newBuilder()
                    .data(signed)
                    .memoryCacheKey(request.memoryCacheKey ?: address)
                    .diskCacheKey(request.diskCacheKey ?: address)
                    .build(),
            ).proceed()
    }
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
