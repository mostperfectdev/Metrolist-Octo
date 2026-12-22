/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui

import androidx.compose.runtime.Composable
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_error_http
import com.metrolist.shared.generated.resources.octo_error_not_server
import com.metrolist.shared.generated.resources.octo_error_server_said
import com.metrolist.shared.generated.resources.octo_error_sign_in
import com.metrolist.shared.generated.resources.octo_error_unavailable
import com.metrolist.shared.generated.resources.octo_error_unreachable
import com.metrolist.shared.generated.resources.octo_error_wrong_password
import com.metrolist.shared.octo.OctoProblem
import org.jetbrains.compose.resources.ResourceEnvironment
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource

// While signing in, an authentication error means the details just typed are wrong rather than that a saved sign-in
// stopped working.
private fun OctoProblem.message(signingIn: Boolean): Pair<StringResource, Array<Any>> =
    when (this) {
        OctoProblem.Unreachable -> Res.string.octo_error_unreachable to emptyArray<Any>()
        OctoProblem.SignIn -> (if (signingIn) Res.string.octo_error_wrong_password else Res.string.octo_error_sign_in) to emptyArray<Any>()
        OctoProblem.NotMusicServer -> Res.string.octo_error_not_server to emptyArray<Any>()
        OctoProblem.Unavailable -> Res.string.octo_error_unavailable to emptyArray<Any>()
        is OctoProblem.Http -> Res.string.octo_error_http to arrayOf<Any>(status)
        is OctoProblem.ServerSaid -> Res.string.octo_error_server_said to arrayOf<Any>(message)
    }

suspend fun OctoProblem.localizedText(signingIn: Boolean = false): String =
    message(signingIn).let { (resource, args) -> getString(resource, *args) }

suspend fun OctoProblem.localizedText(environment: ResourceEnvironment): String =
    message(signingIn = false).let { (resource, args) -> getString(environment, resource, *args) }

@Composable
fun OctoProblem.localized(): String = message(signingIn = false).let { (resource, args) -> stringResource(resource, *args) }
