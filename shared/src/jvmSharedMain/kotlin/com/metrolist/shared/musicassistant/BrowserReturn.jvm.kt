/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import io.ktor.http.parseQueryString
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID

private const val ACCEPT_POLL_MS = 250
private const val READ_TIMEOUT_MS = 5_000
private const val MAX_REQUEST_LINE = 8_192

internal actual val musicAssistantBrowserSignInSupported: Boolean = true

internal actual suspend fun awaitBrowserReturn(
    page: String,
    onReady: suspend (returnUrl: String) -> Unit,
): Map<String, String> =
    withContext(Dispatchers.IO) {
        ServerSocket(0, 0, InetAddress.getByName(LOOPBACK)).use { server ->
            // Other apps on this device can reach the port, so only the browser learns the path.
            val path = "/${UUID.randomUUID()}"
            val answer = CompletableDeferred<Map<String, String>>()
            server.soTimeout = ACCEPT_POLL_MS
            coroutineScope {
                launch {
                    while (isActive) {
                        val socket =
                            try {
                                server.accept()
                            } catch (_: SocketTimeoutException) {
                                continue
                            }
                        // Browsers open spare connections without using them, so each one is read on its own.
                        launch {
                            try {
                                socket.use { it.answer(path, page) }?.let(answer::complete)
                            } catch (_: IOException) {
                                // The browser gave up on this connection and can open another one.
                            }
                        }
                    }
                }
                onReady("http://$LOOPBACK:${server.localPort}$path")
                answer.await().also { coroutineContext.cancelChildren() }
            }
        }
    }

private const val LOOPBACK = "127.0.0.1"

/** Answers one request, and returns its query when it asked for [path]. */
private fun Socket.answer(
    path: String,
    page: String,
): Map<String, String>? {
    soTimeout = READ_TIMEOUT_MS
    val input = getInputStream().buffered()
    val line = StringBuilder()
    while (true) {
        val byte = input.read()
        if (byte < 0) return null
        if (byte == '\n'.code) break
        if (line.length >= MAX_REQUEST_LINE) return null
        line.append(byte.toChar())
    }
    val request = line.trim().split(' ')
    val target = request.getOrNull(1)?.takeIf { request[0] == "GET" }
    val found = target?.substringBefore('?') == path
    val body = if (found) page.encodeToByteArray() else ByteArray(0)
    val head =
        "HTTP/1.1 ${if (found) "200 OK" else "404 Not Found"}\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${body.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
    // The rest of the request must be read first: closing with unread data resets the connection and loses the page.
    while (input.available() > 0) input.skip(input.available().toLong())
    getOutputStream().apply {
        write(head.encodeToByteArray())
        write(body)
        flush()
    }
    if (!found) return null
    return parseQueryString(target.substringAfter('?', "")).entries().associate { (key, values) -> key to values.first() }
}
