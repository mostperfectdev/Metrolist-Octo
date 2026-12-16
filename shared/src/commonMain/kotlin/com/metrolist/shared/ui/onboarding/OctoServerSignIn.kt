@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.metrolist.shared.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.logout
import com.metrolist.shared.generated.resources.octo_connect
import com.metrolist.shared.generated.resources.octo_connected_as
import com.metrolist.shared.generated.resources.octo_connecting
import com.metrolist.shared.generated.resources.octo_server_address
import com.metrolist.shared.generated.resources.octo_server_address_placeholder
import com.metrolist.shared.generated.resources.password
import com.metrolist.shared.generated.resources.username
import com.metrolist.shared.octo.OctoSession
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.SongLikeState
import com.metrolist.shared.ui.settings.octoConnectFailureText
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource

/**
 * Inline sign-in form for the onboarding server step. All three fields stay on screen together and carry
 * autofill content types, so a password manager can fill the username and password in one pass and offer
 * to save them after a successful connect.
 */
@Composable
internal fun OctoServerSignIn() {
    val settings = Settings.shared
    val scope = rememberCoroutineScope()
    val autofill = LocalAutofillManager.current
    val client by OctoSession.clientFlow.collectAsState()
    val address = remember { TextFieldState(settings.octoServerUrl) }
    val username = remember { TextFieldState(settings.octoUsername) }
    val password = remember { TextFieldState() }
    var connecting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val canConnect =
        !connecting &&
            address.text.isNotBlank() &&
            username.text.isNotBlank() &&
            password.text.isNotEmpty()

    fun connect() {
        if (!canConnect) return
        connecting = true
        error = null
        scope.launch {
            OctoSession
                .connect(address.text.toString().trim(), username.text.toString().trim(), password.text.toString())
                .onSuccess {
                    autofill?.commit()
                    password.clearText()
                    address.setTextAndPlaceCursorAtEnd(it.baseUrl)
                    SongLikeState.refreshLikesFromRemoteAsync()
                }.onFailure { error = it.octoConnectFailureText() }
            connecting = false
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val connected = client
        if (connected != null) {
            Text(
                stringResource(Res.string.octo_connected_as, connected.baseUrl, connected.credentials.username),
                style = MaterialTheme.typography.bodyLarge,
            )
            OutlinedButton(
                onClick = {
                    OctoSession.signOut()
                    error = null
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
                shapes = ButtonDefaults.shapes(),
            ) {
                Text(stringResource(Res.string.logout))
            }
            return@Column
        }
        val errorText = error
        OutlinedTextField(
            state = address,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(Res.string.octo_server_address)) },
            placeholder = { Text(stringResource(Res.string.octo_server_address_placeholder)) },
            keyboardOptions =
                KeyboardOptions(
                    autoCorrectEnabled = false,
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Next,
                ),
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = !connecting,
        )
        OutlinedTextField(
            state = username,
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Username },
            label = { Text(stringResource(Res.string.username)) },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Next),
            lineLimits = TextFieldLineLimits.SingleLine,
            enabled = !connecting,
        )
        OutlinedSecureTextField(
            state = password,
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.Password },
            label = { Text(stringResource(Res.string.password)) },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
            onKeyboardAction = { connect() },
            textObfuscationMode = TextObfuscationMode.RevealLastTyped,
            enabled = !connecting,
            isError = errorText != null,
            supportingText = if (errorText != null) ({ Text(errorText) }) else null,
        )
        Button(
            onClick = ::connect,
            enabled = canConnect,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            shapes = ButtonDefaults.shapes(),
        ) {
            Text(stringResource(if (connecting) Res.string.octo_connecting else Res.string.octo_connect))
        }
    }
}
