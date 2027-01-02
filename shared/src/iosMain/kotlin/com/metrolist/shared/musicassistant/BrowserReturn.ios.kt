/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

internal actual val musicAssistantBrowserSignInSupported: Boolean = false

internal actual suspend fun awaitBrowserReturn(
    page: String,
    onReady: suspend (returnUrl: String) -> Unit,
): Map<String, String> = throw UnsupportedOperationException("Browser sign-in is not available on iOS")
