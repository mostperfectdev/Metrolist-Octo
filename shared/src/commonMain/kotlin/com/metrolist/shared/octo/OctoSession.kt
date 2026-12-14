/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.settings.Settings
import com.metrolist.shared.state.GlobalYouTube
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** The Octo server this app talks to, built from the stored address and token. */
object OctoSession {
    private val mutableClient = MutableStateFlow<OctoClient?>(null)
    private var loaded = false

    val clientFlow: StateFlow<OctoClient?>
        get() {
            ensureLoaded()
            return mutableClient.asStateFlow()
        }

    val client: OctoClient?
        get() {
            ensureLoaded()
            return mutableClient.value
        }

    val isConfigured: Boolean get() = client != null

    fun requireClient(): OctoClient = client ?: throw OctoNotConfiguredException()

    private fun ensureLoaded() {
        if (loaded) return
        loaded = true
        mutableClient.value = fromSettings(Settings.shared)
    }

    private fun fromSettings(settings: Settings): OctoClient? {
        val url = settings.octoServerUrl.takeIf(String::isNotBlank) ?: return null
        val username = settings.octoUsername.takeIf(String::isNotBlank) ?: return null
        val token = settings.octoToken.takeIf(String::isNotBlank) ?: return null
        val salt = settings.octoSalt.takeIf(String::isNotBlank) ?: return null
        return OctoClient(GlobalYouTube.client, url, OctoCredentials(username, token, salt))
    }

    /**
     * Checks the address and sign-in against the server and, when it answers, stores them and switches every
     * request to it. The password is used once to derive the token and is not stored.
     */
    suspend fun connect(
        serverUrl: String,
        username: String,
        password: String,
    ): Result<OctoClient> {
        val url = normalizeOctoServerUrl(serverUrl) ?: return Result.failure(IllegalArgumentException(serverUrl))
        val credentials = OctoCredentials.fromPassword(username.trim(), password)
        val candidate = OctoClient(GlobalYouTube.client, url, credentials)
        return runCatching { candidate.ping() }.map {
            Settings.shared.apply {
                // Library ids belong to one server and account.
                if (octoServerUrl != url || octoUsername != credentials.username) OctoAdoptions.clear()
                octoServerUrl = url
                octoUsername = credentials.username
                octoToken = credentials.token
                octoSalt = credentials.salt
            }
            loaded = true
            mutableClient.value = candidate
            candidate
        }
    }

    fun signOut() {
        Settings.shared.apply {
            octoToken = ""
            octoSalt = ""
        }
        loaded = true
        mutableClient.value = null
    }
}
