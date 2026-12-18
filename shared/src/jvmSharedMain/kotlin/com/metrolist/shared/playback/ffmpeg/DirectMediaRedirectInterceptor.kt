package com.metrolist.shared.playback.ffmpeg

import com.metrolist.shared.octo.OctoSession
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

internal object DirectMediaRedirectInterceptor : Interceptor by MediaRedirectInterceptor(::isTrustedDirectMediaEndpoint)

internal class MediaRedirectInterceptor(
    private val accepts: (HttpUrl) -> Boolean,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        var request = chain.request()
        // The connected Octo server's streams are fetched as they are, without following redirects, as the cast relay
        // fetches them; the server is user-configured and often on a home network.
        if (isOctoStreamEndpoint(request.url)) return chain.proceed(request)
        repeat(6) {
            val url = request.url
            if (!accepts(url)) {
                throw IOException("Direct media redirect is not a trusted HTTPS endpoint")
            }
            val response = chain.proceed(request)
            if (!response.isRedirect) return response
            val target = response.header("Location")?.let(url::resolve) ?: return response
            response.close()
            request = request.newBuilder().url(target).build()
        }
        throw IOException("Direct media exceeded the redirect limit")
    }
}

internal fun isTrustedDirectMediaEndpoint(url: HttpUrl): Boolean =
    url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty() &&
        (
            url.host == "googlevideo.com" || url.host.endsWith(".googlevideo.com") ||
                url.host == "youtube.com" || url.host.endsWith(".youtube.com")
        ) &&
        url.encodedPath == "/videoplayback"

// Compared as parsed addresses, since OkHttp writes a host or port differently from the address the listener typed.
private fun isOctoStreamEndpoint(url: HttpUrl): Boolean {
    val server = OctoSession.client?.baseUrl?.toHttpUrlOrNull() ?: return false
    return url.scheme == server.scheme && url.host == server.host && url.port == server.port &&
        url.encodedPath == server.encodedPath.trimEnd('/') + "/rest/stream"
}
