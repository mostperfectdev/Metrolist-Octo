/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

internal expect val musicAssistantBrowserSignInSupported: Boolean

/**
 * Waits for a browser on this device to return from a sign-in. [onReady] gets the address the browser must return to,
 * which only this device can reach. The browser then shows [page], and the query of its request is returned.
 */
internal expect suspend fun awaitBrowserReturn(
    page: String,
    onReady: suspend (returnUrl: String) -> Unit,
): Map<String, String>
