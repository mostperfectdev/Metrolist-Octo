/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import kotlinx.serialization.Serializable

// Wire models for Octo's downloads (octoAcquisitions): what the server is fetching for the listener, and Find songs,
// a search run again by hand that lists every copy the download sources have so the listener can pick one.

const val OCTO_ACQUISITIONS = "octoAcquisitions"

@Serializable
data class OctoAcquisitions(
    val acquisition: List<OctoAcquisition> = emptyList(),
)

@Serializable
data class OctoAcquisition(
    @Serializable(with = LooseString::class) val id: String = "",
    val key: String = "",
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    // queued, searching, downloading, verifying, importing, done or failed.
    val state: String = "",
    // 0 to 1, once the transfer can tell.
    val progress: Double? = null,
    val source: String? = null,
    val error: String? = null,
    val libraryId: String? = null,
    // How many downloads wait ahead of this one.
    val ahead: Int? = null,
    val note: String? = null,
    val quality: String? = null,
    val keepAnyway: Boolean = false,
    val waitsAside: Boolean = false,
    val removable: Boolean = false,
) {
    val finished: Boolean get() = state == STATE_DONE || state == STATE_FAILED
    val failed: Boolean get() = state == STATE_FAILED

    /** The song Find songs looks for again: the library's copy once there is one, otherwise the outside song. */
    val songId: String get() = libraryId ?: id

    companion object {
        const val STATE_DONE = "done"
        const val STATE_FAILED = "failed"
    }
}

@Serializable
data class OctoFoundSongs(
    val id: String = "",
    // searching, done or failed.
    val state: String = "",
    val error: String? = null,
    val song: OctoFoundTarget = OctoFoundTarget(),
    val source: List<OctoFindSource> = emptyList(),
    val candidate: List<OctoFoundCopy> = emptyList(),
) {
    val searching: Boolean get() = state == "searching"
}

@Serializable
data class OctoFoundTarget(
    val artist: String? = null,
    val title: String? = null,
    val album: String? = null,
    val libraryId: String? = null,
    // The library copy's quality, when the song is already there.
    val quality: String? = null,
    val take: String? = null,
)

@Serializable
data class OctoFindSource(
    val name: String = "",
    val state: String = "",
    val text: String? = null,
)

@Serializable
data class OctoFoundCopy(
    val id: String = "",
    val index: Int = 0,
    val source: String = "",
    val peer: String? = null,
    val file: String? = null,
    val title: String? = null,
    val album: String? = null,
    val format: String? = null,
    val quality: String? = null,
    val size: Long? = null,
    // Seconds.
    val length: Int? = null,
    val note: String? = null,
    // Why this copy is no better than the library's, when it is not.
    val vsYoursText: String? = null,
)

@Serializable
data class OctoPick(
    // queued, skipped, confirm (asks before replacing the library's copy) or ready.
    val state: String = "",
    val detail: String = "",
    val key: String? = null,
) {
    val needsConfirmation: Boolean get() = state == "confirm" || state == "ready"
}
