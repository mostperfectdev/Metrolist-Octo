/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.ClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.milliseconds

/** A command Music Assistant answered with an error. [code] is its error code, such as 20 for an expired sign-in. */
class MusicAssistantException(
    val code: Int,
    message: String,
) : Exception(message)

internal data class MusicAssistantEvent(
    val event: String,
    val objectId: String?,
    val data: JsonElement?,
)

/**
 * One WebSocket connection to a Music Assistant server: the server sends its info first, then answers each command by
 * its message id and pushes events once the connection is signed in.
 */
internal class MusicAssistantConnection private constructor(
    private val session: ClientWebSocketSession,
    scope: CoroutineScope,
) {
    private val sendLock = Mutex()
    private val pending = mutableMapOf<String, PendingCommand>()
    private val pendingLock = Mutex()
    private var nextId = 0L
    private val _events = MutableSharedFlow<MusicAssistantEvent>(extraBufferCapacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<MusicAssistantEvent> = _events.asSharedFlow()
    private val serverInfo = CompletableDeferred<JsonObject>()
    val closed = CompletableDeferred<Throwable?>()
    private val reader: Job

    private class PendingCommand(
        val result: CompletableDeferred<JsonElement>,
        val partial: MutableList<JsonElement> = mutableListOf(),
    )

    init {
        reader =
            scope.launch {
                var failure: Throwable? = null
                try {
                    for (frame in session.incoming) {
                        if (frame is Frame.Text) handle(frame.readText())
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    failure = error
                } finally {
                    val cause = failure ?: IllegalStateException("Music Assistant closed the connection")
                    serverInfo.completeExceptionally(cause)
                    pendingLock.withLock {
                        pending.values.forEach { it.result.completeExceptionally(cause) }
                        pending.clear()
                    }
                    closed.complete(failure)
                }
            }
    }

    suspend fun awaitServerInfo(): JsonObject = within(CONNECT_TIMEOUT_MS) { serverInfo.await() }

    suspend fun command(
        command: String,
        args: JsonObject? = null,
        timeoutMs: Long = COMMAND_TIMEOUT_MS,
    ): JsonElement {
        val result = CompletableDeferred<JsonElement>()
        val id =
            pendingLock.withLock {
                (++nextId).toString().also { pending[it] = PendingCommand(result) }
            }
        val message =
            buildJsonObject {
                put("message_id", id)
                put("command", command)
                if (args != null) put("args", args)
            }
        try {
            sendLock.withLock { session.send(Frame.Text(message.toString())) }
            return within(timeoutMs) { result.await() }
        } finally {
            pendingLock.withLock { pending.remove(id) }
        }
    }

    suspend fun close() {
        runCatching { session.close() }
        reader.cancel()
    }

    private suspend fun handle(text: String) {
        val message = runCatching { MusicAssistantJson.parseToJsonElement(text).jsonObject }.getOrNull() ?: return
        when {
            "event" in message -> {
                val event = message.string("event") ?: return
                _events.tryEmit(MusicAssistantEvent(event, message.string("object_id"), message["data"]))
            }

            "error_code" in message -> {
                val id = message.string("message_id") ?: return
                val code = message.int("error_code") ?: UNKNOWN_ERROR
                val details = message.string("details") ?: "Music Assistant error $code"
                pendingLock.withLock { pending[id] }?.result?.completeExceptionally(MusicAssistantException(code, details))
            }

            "message_id" in message -> {
                val id = message.string("message_id") ?: return
                val waiting = pendingLock.withLock { pending[id] } ?: return
                val result = message["result"] ?: JsonNull
                if (message.boolean("partial") == true) {
                    (result as? JsonArray)?.let(waiting.partial::addAll)
                } else if (waiting.partial.isEmpty()) {
                    waiting.result.complete(result)
                } else {
                    waiting.result.complete(JsonArray(waiting.partial + ((result as? JsonArray) ?: emptyList())))
                }
            }

            "server_id" in message || "server_version" in message -> {
                serverInfo.complete(message)
            }
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val COMMAND_TIMEOUT_MS = 30_000L
        private const val UNKNOWN_ERROR = 999
        private const val TIMED_OUT = -2

        // A coroutine timeout counts as a cancellation, which would end the reconnect loop and hide a command's failure.
        private suspend fun <T : Any> within(
            timeoutMs: Long,
            block: suspend () -> T,
        ): T =
            withTimeoutOrNull(timeoutMs.milliseconds) { block() }
                ?: throw MusicAssistantException(TIMED_OUT, "Music Assistant did not answer in time")

        suspend fun open(
            client: HttpClient,
            webSocketUrl: String,
            scope: CoroutineScope,
        ): MusicAssistantConnection {
            val session = within(CONNECT_TIMEOUT_MS) { client.webSocketSession { url(webSocketUrl) } }
            return MusicAssistantConnection(session, scope).also { connection ->
                try {
                    connection.awaitServerInfo()
                } catch (error: Exception) {
                    connection.close()
                    throw error
                }
            }
        }
    }
}

internal val MusicAssistantJson =
    Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }
