/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import io.ktor.client.plugins.HttpRequestTimeoutException
import kotlinx.io.IOException

// Statuses a proxy in front of the server answers with while the server is down or restarting.
private val UNAVAILABLE_STATUSES = setOf(502, 503, 504)

/** Why a request to the Octo server failed, in terms a listener can act on. */
sealed interface OctoProblem {
    data object Unreachable : OctoProblem

    data object SignIn : OctoProblem

    data object NotMusicServer : OctoProblem

    data object Unavailable : OctoProblem

    data class Http(
        val status: Int,
    ) : OctoProblem

    data class ServerSaid(
        val message: String,
    ) : OctoProblem
}

/** The Octo problem behind a failed request, or null when the failure did not come from talking to the server. */
fun Throwable.octoProblem(): OctoProblem? =
    when (this) {
        is IOException, is HttpRequestTimeoutException -> {
            OctoProblem.Unreachable
        }

        is OctoException -> {
            when {
                isAuthenticationError -> OctoProblem.SignIn
                isNotMusicServer -> OctoProblem.NotMusicServer
                httpStatus in UNAVAILABLE_STATUSES -> OctoProblem.Unavailable
                httpStatus != null -> OctoProblem.Http(httpStatus)
                !message.isNullOrBlank() -> OctoProblem.ServerSaid(message.orEmpty())
                else -> null
            }
        }

        else -> {
            null
        }
    }
