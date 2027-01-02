/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

@file:Suppress("ktlint:standard:no-wildcard-imports")
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.*
import com.metrolist.shared.musicassistant.DiscoveredMusicAssistant
import com.metrolist.shared.musicassistant.MusicAssistant
import com.metrolist.shared.musicassistant.MusicAssistantException
import com.metrolist.shared.musicassistant.discoverMusicAssistantServers
import com.metrolist.shared.musicassistant.musicAssistantBrowserSignInSupported
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.utils.tryOpenUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import kotlin.coroutines.resume

@Stable
internal class MusicAssistantSignInState(
    private val scope: CoroutineScope,
) {
    val address = TextFieldState(Settings.shared.musicAssistantServerUrl)
    val username = TextFieldState(Settings.shared.musicAssistantUsername)
    val password = TextFieldState()
    var servers by mutableStateOf(emptyList<DiscoveredMusicAssistant>())
        private set
    var connecting by mutableStateOf(false)
        private set
    var waitingForBrowser by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private var job: Job? = null

    val hasAddress: Boolean
        get() = address.text.isNotBlank()
    val canUsePassword: Boolean
        get() = !connecting && hasAddress && username.text.isNotBlank() && password.text.isNotEmpty()

    fun showServers(found: List<DiscoveredMusicAssistant>) {
        servers = found.sortedBy { it.name ?: it.address }
        if (address.text.isEmpty()) found.singleOrNull()?.let { address.setTextAndPlaceCursorAtEnd(it.address) }
    }

    fun signInWithPassword(
        deviceName: String,
        onSuccess: () -> Unit,
    ) {
        if (!canUsePassword) return
        signIn(onSuccess) {
            MusicAssistant.signIn(address.text.toString(), username.text.toString(), password.text.toString(), deviceName)
        }
    }

    fun signInWithBrowser(deviceName: String) {
        if (connecting || !hasAddress) return
        signIn(onSuccess = {}) {
            try {
                MusicAssistant.signInWithBrowser(
                    address.text.toString(),
                    deviceName,
                    donePage(getString(Res.string.music_assistant_browser_done)),
                ) { url ->
                    val opened = suspendCancellableCoroutine { continuation -> tryOpenUrl(url) { continuation.resume(it) } }
                    waitingForBrowser = opened
                    opened
                }
            } finally {
                waitingForBrowser = false
            }
        }
    }

    fun cancel() {
        job?.cancel()
    }

    private fun signIn(
        onSuccess: () -> Unit,
        request: suspend () -> Result<Unit>,
    ) {
        connecting = true
        error = null
        job =
            scope.launch {
                try {
                    request()
                        .onSuccess {
                            onSuccess()
                            password.clearText()
                            address.setTextAndPlaceCursorAtEnd(Settings.shared.musicAssistantServerUrl)
                            username.setTextAndPlaceCursorAtEnd(Settings.shared.musicAssistantUsername)
                        }.onFailure { failure ->
                            if (failure is CancellationException) throw failure
                            error = failure.musicAssistantSignInFailureText()
                        }
                } finally {
                    connecting = false
                }
            }
    }
}

/**
 * Sign-in form for a Music Assistant server. The username and password stay on screen together and carry autofill
 * content types, so a password manager can fill both at once and offer to save them.
 */
@Composable
internal fun MusicAssistantSignIn(
    state: MusicAssistantSignInState,
    deviceName: String,
    notice: String?,
    localNetworkDenied: Boolean,
    onRequestLocalNetworkAccess: (((Boolean) -> Unit) -> Unit)?,
) {
    val autofill = LocalAutofillManager.current
    var canSearch by remember { mutableStateOf(!localNetworkDenied || onRequestLocalNetworkAccess == null) }
    val message = state.error ?: notice

    fun connect() = state.signInWithPassword(deviceName) { autofill?.commit() }

    if (canSearch) LaunchedEffect(state) { discoverMusicAssistantServers().collect(state::showServers) }

    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (message != null) {
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
        }
        if (!canSearch) {
            TextButton(
                onClick = { onRequestLocalNetworkAccess?.invoke { granted -> canSearch = granted } },
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.music_assistant_find_servers))
            }
        }
        val others = state.servers.filter { it.address != state.address.text.toString() }
        if (others.isNotEmpty()) {
            Hint(stringResource(Res.string.music_assistant_servers_found))
            others.forEach { server ->
                OutlinedButton(
                    onClick = { state.address.setTextAndPlaceCursorAtEnd(server.address) },
                    enabled = !state.connecting,
                    modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(listOfNotNull(server.name, server.address).joinToString("\n"))
                }
            }
        }
        OutlinedTextField(
            state = state.address,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(Res.string.octo_server_address)) },
            placeholder = { Text(stringResource(Res.string.music_assistant_address_placeholder)) },
            keyboardOptions =
                KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = !state.connecting,
        )
        if (musicAssistantBrowserSignInSupported) {
            if (state.waitingForBrowser) {
                OutlinedButton(onClick = state::cancel, modifier = ActionModifier, shapes = ButtonDefaults.shapes()) {
                    Text(stringResource(Res.string.cancel))
                }
            } else {
                Button(
                    onClick = { state.signInWithBrowser(deviceName) },
                    enabled = !state.connecting && state.hasAddress,
                    modifier = ActionModifier,
                    shapes = ButtonDefaults.shapes(),
                ) {
                    Text(stringResource(Res.string.music_assistant_browser_sign_in))
                }
            }
            Hint(
                stringResource(
                    if (state.waitingForBrowser) {
                        Res.string.music_assistant_browser_waiting
                    } else {
                        Res.string.music_assistant_browser_description
                    },
                ),
            )
            Hint(stringResource(Res.string.music_assistant_password_description))
        }
        OutlinedTextField(
            state = state.username,
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
            label = { Text(stringResource(Res.string.username)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = !state.connecting,
        )
        OutlinedSecureTextField(
            state = state.password,
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
            label = { Text(stringResource(Res.string.password)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            onKeyboardAction = { connect() },
            textObfuscationMode = TextObfuscationMode.RevealLastTyped,
            enabled = !state.connecting,
        )
        OutlinedButton(
            onClick = ::connect,
            enabled = state.canUsePassword,
            modifier = ActionModifier,
            shapes = ButtonDefaults.shapes(),
        ) {
            Text(
                stringResource(
                    if (state.connecting && !state.waitingForBrowser) Res.string.octo_connecting else Res.string.octo_connect,
                ),
            )
        }
    }
}

private val ActionModifier = Modifier.fillMaxWidth().heightIn(min = 56.dp)

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun donePage(text: String): String {
    val escaped = text.replace("&", "&amp;").replace("<", "&lt;")
    return "<!DOCTYPE html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width\">" +
        "<meta name=\"color-scheme\" content=\"light dark\"><title>$escaped</title>" +
        "<p style=\"font:1.2rem sans-serif;text-align:center;margin:30vh 1rem\">$escaped</p>"
}

private suspend fun Throwable.musicAssistantSignInFailureText(): String =
    when {
        this is MusicAssistantException && code == MusicAssistant.AUTH_FAILED -> {
            getString(Res.string.octo_error_wrong_password)
        }

        this is MusicAssistantException && code == MusicAssistant.NO_BROWSER -> {
            getString(Res.string.music_assistant_no_browser)
        }

        this is MusicAssistantException -> {
            getString(Res.string.octo_connect_failed, message?.takeIf(String::isNotBlank) ?: code.toString())
        }

        this is IllegalArgumentException -> {
            getString(Res.string.music_assistant_bad_address)
        }

        else -> {
            getString(Res.string.music_assistant_unreachable)
        }
    }
