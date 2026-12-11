package com.metrolist.shared.cast

import com.metrolist.shared.octo.isOctoStreamUrl
import io.ktor.http.Url

/** A YouTube media address, or a stream address on the connected Octo server, which may be on a private network. */
internal fun validatedIosCastUpstreamUrl(value: String): Url =
    if (isOctoStreamUrl(value)) {
        Url(value).also { require(it.user == null && it.password == null && it.fragment.isEmpty()) }
    } else {
        validatedIosGoogleVideoUrl(value)
    }
