/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import androidx.compose.runtime.snapshotFlow
import com.metrolist.shared.deviceconnect.DeviceCrypto
import com.metrolist.shared.network.createHttpClient
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.Logger
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.appendPathSegments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt
import kotlin.time.Duration.Companion.milliseconds

enum class MusicAssistantStatus {
    NOT_CONFIGURED,
    CONNECTING,
    CONNECTED,
    UNREACHABLE,
    SIGNED_OUT,
}

data class MusicAssistantState(
    val status: MusicAssistantStatus = MusicAssistantStatus.NOT_CONFIGURED,
    val serverName: String? = null,
    val players: List<MusicAssistantPlayer> = emptyList(),
    /** Whether the server has an OpenSubsonic provider to play Octo songs from; null when the server did not say. */
    val hasSubsonicProvider: Boolean? = null,
    /** Why the last hand-off or speaker change failed, until the next hand-off succeeds. */
    val failure: MusicAssistantFailure? = null,
) {
    val selectablePlayers: List<MusicAssistantPlayer>
        get() =
            if (status == MusicAssistantStatus.CONNECTED) {
                players.filter { it.isSelectable }.sortedBy { it.name.lowercase() }
            } else {
                emptyList()
            }
}

/** A failed Music Assistant command: the server's [reason], or null when it could not load the songs it was given. */
data class MusicAssistantFailure(
    val reason: String?,
)

/** Music Assistant accepted songs but queued none of them, as when it cannot find them on the Octo server. */
internal class MusicAssistantSongsUnavailableException : Exception()

/**
 * The Music Assistant server that plays queues on the house speakers. While a server is signed in, one connection stays
 * open for as long as the app runs and reconnects after the network or the server comes back.
 */
object MusicAssistant {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val http by lazy { createHttpClient() }
    private val _state = MutableStateFlow(MusicAssistantState())
    val state: StateFlow<MusicAssistantState> = _state.asStateFlow()
    private val queues = MutableStateFlow<Map<String, MusicAssistantQueue>>(emptyMap())
    internal val queueStates: StateFlow<Map<String, MusicAssistantQueue>> = queues.asStateFlow()
    private val eventStream = MutableSharedFlow<MusicAssistantEvent>(extraBufferCapacity = 256)
    internal val events: SharedFlow<MusicAssistantEvent> = eventStream.asSharedFlow()

    @Volatile private var connection: MusicAssistantConnection? = null
    private var runner: Job? = null

    val isConfigured: Boolean
        get() = Settings.shared.musicAssistantServerUrl.isNotBlank() && Settings.shared.musicAssistantToken.isNotBlank()

    /** Starts the connection loop. Calling it again does nothing; the loop follows sign-in and sign-out by itself. */
    fun start() {
        if (runner != null) return
        runner =
            scope.launch {
                snapshotFlow { Settings.shared.musicAssistantServerUrl to Settings.shared.musicAssistantToken }
                    .distinctUntilChanged()
                    .collectLatest { (url, token) ->
                        if (url.isBlank() || token.isBlank()) {
                            _state.value = MusicAssistantState(MusicAssistantStatus.NOT_CONFIGURED)
                            queues.value = emptyMap()
                            return@collectLatest
                        }
                        runConnection(url, token)
                    }
            }
    }

    /**
     * Signs in to the server with a Music Assistant account and stores the address and the session token. Music
     * Assistant renews that token each time it is used, as it does for its own apps.
     */
    suspend fun signIn(
        serverUrl: String,
        username: String,
        password: String,
        deviceName: String,
    ): Result<Unit> {
        val url = normalizeMusicAssistantUrl(serverUrl) ?: return Result.failure(IllegalArgumentException(serverUrl))
        return runCatching {
            val probe = MusicAssistantConnection.open(http, webSocketUrl(url), scope)
            try {
                val login =
                    probe.command(
                        "auth/login",
                        buildJsonObject {
                            put("username", username.trim())
                            put("password", password)
                            put("device_name", deviceName)
                        },
                    ) as? JsonObject
                val token = login?.string("access_token")
                if (login?.boolean("success") != true || token.isNullOrBlank()) {
                    throw MusicAssistantException(AUTH_FAILED, login?.string("error").orEmpty())
                }
                storeSignIn(url, username.trim(), token)
            } finally {
                probe.close()
            }
        }
    }

    /**
     * Signs in on the server's own login page, which also offers Home Assistant and the other sign-in methods of the
     * server. The browser shows [donePage] once it returns to this device.
     */
    internal suspend fun signInWithBrowser(
        serverUrl: String,
        deviceName: String,
        donePage: String,
        openBrowser: suspend (url: String) -> Boolean,
    ): Result<Unit> {
        val url = normalizeMusicAssistantUrl(serverUrl) ?: return Result.failure(IllegalArgumentException(serverUrl))
        return runCatching {
            // An unreachable server is reported here instead of as an error page in the browser.
            MusicAssistantConnection.open(http, webSocketUrl(url), scope).close()
            val verifier = base64Url(DeviceCrypto.secureRandomBytes(32))
            val answer =
                withTimeoutOrNull(BROWSER_SIGN_IN_MS.milliseconds) {
                    awaitBrowserReturn(donePage) { returnUrl ->
                        if (!openBrowser(loginPageUrl(url, returnUrl, deviceName, verifier))) {
                            throw MusicAssistantException(NO_BROWSER, "No browser could be opened")
                        }
                    }
                } ?: throw MusicAssistantException(BROWSER_TIMED_OUT, "The browser did not finish signing in")
            val code = answer["code"]
            if (code.isNullOrBlank()) {
                throw MusicAssistantException(BROWSER_REFUSED, answer["error_description"] ?: answer["error"].orEmpty())
            }
            val probe = MusicAssistantConnection.open(http, webSocketUrl(url), scope)
            try {
                // Servers that support code challenges return a one-time code with a state; older ones return the token.
                val token = answer["state"]?.let { probe.exchangeCode(it, code, verifier, deviceName) } ?: code
                val session = probe.command("auth", buildJsonObject { put("token", token) }) as? JsonObject
                storeSignIn(url, (session?.get("user") as? JsonObject)?.string("username").orEmpty(), token)
            } finally {
                probe.close()
            }
        }
    }

    private suspend fun MusicAssistantConnection.exchangeCode(
        state: String,
        code: String,
        verifier: String,
        deviceName: String,
    ): String {
        val login =
            command(
                "auth/exchange",
                buildJsonObject {
                    put("state", state)
                    put("code", code)
                    put("code_verifier", verifier)
                    put("device_name", deviceName)
                },
            ) as? JsonObject
        return login?.string("access_token")?.takeIf(String::isNotBlank)
            ?: throw MusicAssistantException(BROWSER_REFUSED, login?.string("error").orEmpty())
    }

    private fun loginPageUrl(
        serverUrl: String,
        returnUrl: String,
        deviceName: String,
        verifier: String,
    ): String =
        URLBuilder(serverUrl)
            .apply {
                appendPathSegments("login")
                parameters.append("return_url", returnUrl)
                parameters.append("device_name", deviceName)
                parameters.append("code_challenge", base64Url(DeviceCrypto.sha256(verifier.encodeToByteArray())))
                parameters.append("code_challenge_method", "S256")
            }.buildString()

    private fun base64Url(bytes: ByteArray): String = Base64.UrlSafe.encode(bytes).trimEnd('=')

    private fun storeSignIn(
        url: String,
        username: String,
        token: String,
    ) {
        Settings.shared.musicAssistantServerUrl = url
        Settings.shared.musicAssistantUsername = username
        Settings.shared.musicAssistantToken = token
    }

    fun signOut() {
        Settings.shared.musicAssistantToken = ""
    }

    /** Adds [playerId] to the speakers that play along with [leaderId], or takes it out of that group. */
    fun setGrouped(
        playerId: String,
        leaderId: String,
        grouped: Boolean,
    ) = launchCommand {
        if (grouped) {
            command(
                "players/cmd/group",
                buildJsonObject {
                    put("player_id", playerId)
                    put("target_player", leaderId)
                },
            )
        } else {
            command("players/cmd/ungroup", buildJsonObject { put("player_id", playerId) })
        }
    }

    /** Sets the volume of the single speaker [playerId], from 0 to 1. */
    fun setVolume(
        playerId: String,
        volume: Float,
    ) = launchCommand {
        command(
            "players/cmd/volume_set",
            buildJsonObject {
                put("player_id", playerId)
                put("volume_level", (volume * 100).roundToInt().coerceIn(0, 100))
            },
        )
    }

    internal fun reportFailure(failure: Throwable?) {
        val reported =
            failure?.let {
                MusicAssistantFailure(
                    reason =
                        it.takeUnless { it is MusicAssistantSongsUnavailableException }?.let { error ->
                            error.message?.takeIf(String::isNotBlank) ?: error::class.simpleName.orEmpty()
                        },
                )
            }
        _state.update { it.copy(failure = reported) }
    }

    private fun launchCommand(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Logger.w(TAG, "command failed: ${failure.message}")
                reportFailure(failure)
            }
        }
    }

    /** Runs [command] on the open connection; throws when the server is not connected. */
    internal suspend fun command(
        command: String,
        args: JsonObject? = null,
    ) = (connection ?: throw MusicAssistantException(NOT_CONNECTED, "Music Assistant is not connected")).command(command, args)

    internal suspend fun queueItems(queueId: String): List<MusicAssistantQueueItem> {
        val items = mutableListOf<MusicAssistantQueueItem>()
        while (true) {
            val page =
                command(
                    "player_queues/items",
                    buildJsonObject {
                        put("queue_id", queueId)
                        put("limit", ITEMS_PAGE)
                        put("offset", items.size)
                    },
                ).objects().mapNotNull(MusicAssistantQueueItem::parse)
            items += page
            if (page.size < ITEMS_PAGE || items.size >= MAX_QUEUE_ITEMS) return items
        }
    }

    private suspend fun runConnection(
        url: String,
        token: String,
    ) {
        var backoffMs = INITIAL_BACKOFF_MS
        while (true) {
            _state.update { it.copy(status = MusicAssistantStatus.CONNECTING) }
            val outcome =
                try {
                    session(url, token) { backoffMs = INITIAL_BACKOFF_MS }
                    null
                } catch (error: CancellationException) {
                    throw error
                } catch (error: MusicAssistantException) {
                    error
                } catch (error: Exception) {
                    Logger.w(TAG, "connection failed: ${error::class.simpleName}")
                    null
                }
            connection = null
            queues.value = emptyMap()
            if (outcome != null && outcome.code in SIGN_IN_ERRORS) {
                // The token was revoked or expired; retrying cannot succeed until the listener signs in again.
                Logger.w(TAG, "sign-in rejected (${outcome.code})")
                _state.value = MusicAssistantState(MusicAssistantStatus.SIGNED_OUT)
                return
            }
            _state.update { MusicAssistantState(MusicAssistantStatus.UNREACHABLE, serverName = it.serverName) }
            delay(backoffMs.milliseconds)
            backoffMs = (backoffMs * 2).coerceAtMost(MAX_BACKOFF_MS)
        }
    }

    private suspend fun session(
        url: String,
        token: String,
        onConnected: () -> Unit,
    ) {
        val active = MusicAssistantConnection.open(http, webSocketUrl(url), scope)
        try {
            val info = active.awaitServerInfo()
            active.command("auth", buildJsonObject { put("token", token) })
            connection = active
            val listener = scope.launch { active.events.collect(::onEvent) }
            try {
                val players = active.command("players/all").objects().mapNotNull(MusicAssistantPlayer::parse)
                // Every hand-off loads the songs through this provider, so its absence explains why none can play.
                val hasSubsonicProvider =
                    try {
                        active.command("providers").hasSubsonicProvider()
                    } catch (_: MusicAssistantException) {
                        null
                    }
                queues.value =
                    active
                        .command("player_queues/all")
                        .objects()
                        .mapNotNull(MusicAssistantQueue::parse)
                        .associateBy { it.id }
                _state.value =
                    MusicAssistantState(
                        status = MusicAssistantStatus.CONNECTED,
                        serverName = info.string("name"),
                        players = players,
                        hasSubsonicProvider = hasSubsonicProvider,
                    )
                onConnected()
                // Music Assistant only writes while something plays, so an idle connection is kept alive with a cheap
                // command; a dropped one ends the session and the loop reconnects.
                while (true) {
                    val ended = withTimeoutOrNull(KEEPALIVE_MS.milliseconds) { active.closed.await() }
                    if (ended != null || active.closed.isCompleted) break
                    active.command("info")
                }
            } finally {
                listener.cancel()
            }
        } finally {
            connection = null
            active.close()
        }
    }

    private fun onEvent(event: MusicAssistantEvent) {
        val data = event.data as? JsonObject
        when (event.event) {
            "player_added", "player_updated" -> {
                val player = data?.let(MusicAssistantPlayer::parse) ?: return
                _state.update { current ->
                    current.copy(players = current.players.filterNot { it.id == player.id } + player)
                }
            }

            "player_removed" -> {
                val id = event.objectId ?: return
                _state.update { current -> current.copy(players = current.players.filterNot { it.id == id }) }
            }

            "queue_added", "queue_updated" -> {
                val queue = data?.let(MusicAssistantQueue::parse) ?: return
                queues.update { it + (queue.id to queue) }
            }

            "providers_updated" -> {
                // Adding the provider in Music Assistant takes effect here without signing in again.
                val providers = event.data as? JsonArray ?: return
                _state.update { it.copy(hasSubsonicProvider = providers.hasSubsonicProvider()) }
            }

            "queue_time_updated" -> {
                val id = event.objectId ?: return
                val elapsed = event.data?.primitiveContent()?.toDoubleOrNull() ?: return
                queues.update { current ->
                    val queue = current[id] ?: return@update current
                    current + (id to queue.copy(elapsedSeconds = elapsed))
                }
            }
        }
        eventStream.tryEmit(event)
    }

    private fun webSocketUrl(serverUrl: String): String =
        URLBuilder(serverUrl)
            .apply {
                protocol = if (protocol == URLProtocol.HTTPS) URLProtocol.WSS else URLProtocol.WS
                appendPathSegments("ws")
            }.buildString()

    private const val TAG = "MusicAssistant"
    private const val ITEMS_PAGE = 500
    private const val MAX_QUEUE_ITEMS = 5_000
    private const val INITIAL_BACKOFF_MS = 2_000L
    private const val MAX_BACKOFF_MS = 60_000L
    private const val KEEPALIVE_MS = 20_000L
    private const val BROWSER_SIGN_IN_MS = 600_000L
    private const val NOT_CONNECTED = -1
    private const val BROWSER_REFUSED = -3
    private const val BROWSER_TIMED_OUT = -4
    internal const val NO_BROWSER = -5
    internal const val AUTH_FAILED = 21

    // AuthenticationRequired, AuthenticationFailed and InvalidToken in Music Assistant's error codes.
    private val SIGN_IN_ERRORS = setOf(20, 21, 23)
}

private fun JsonElement?.hasSubsonicProvider(): Boolean =
    objects().any { it.string("domain") == SUBSONIC_DOMAIN && it.boolean("available") != false }

/** Adds the scheme and Music Assistant's default port when the listener typed only a host or an address. */
fun normalizeMusicAssistantUrl(input: String): String? {
    val trimmed = input.trim().trimEnd('/')
    if (trimmed.isBlank()) return null
    val hasScheme = trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true)
    val url = runCatching { Url(if (hasScheme) trimmed else "http://$trimmed") }.getOrNull() ?: return null
    if (url.host.isBlank()) return null
    return URLBuilder(url)
        .apply { if (!hasScheme && url.specifiedPort == 0) port = MUSIC_ASSISTANT_DEFAULT_PORT }
        .buildString()
        .trimEnd('/')
}

private const val MUSIC_ASSISTANT_DEFAULT_PORT = 8095
