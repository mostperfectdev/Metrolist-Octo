/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import kotlinx.serialization.Serializable

// Wire models for Octo's own imports (octoImports): lists brought in from Spotify links, pasted lists and exported
// files, matched against the library, and the trickle that downloads their missing songs.

const val OCTO_IMPORTS = "octoImports"

/** Everything the import page shows: the listener's lists, the download trickle and why matching cannot run, if so. */
@Serializable
data class OctoImportOverview(
    val lists: List<OctoImportList> = emptyList(),
    val trickle: OctoImportTrickle = OctoImportTrickle(),
    val libraryProblem: String? = null,
)

@Serializable
data class OctoImportList(
    val id: String,
    val name: String = "",
    val source: String = "",
    val imageUrl: String? = null,
    val total: Int = 0,
    val have: Int = 0,
    val missing: Int = 0,
    val queued: Int = 0,
    val downloading: Int = 0,
    val done: Int = 0,
    val notFound: Int = 0,
    val skipped: Int = 0,
    val keepPlaylist: Boolean = false,
    val streamWithoutDownloading: Boolean = false,
    val streamingPlaylistId: String? = null,
    val playlistId: String? = null,
    val playlistNote: String? = null,
    val getMissing: Boolean = false,
    val partial: String? = null,
    val gone: Boolean = false,
    val canRefresh: Boolean = false,
    val readUtc: String? = null,
    val matchedUtc: String? = null,
)

/** The download trickle as the listener sees it; [label] is the server's own words for its state. */
@Serializable
data class OctoImportTrickle(
    val state: String = "",
    val label: String = "",
    val perHour: Int = 0,
    val queued: Int = 0,
    val downloading: Int = 0,
    val done: Int = 0,
    val notFound: Int = 0,
)

/** What an import action did, with the server's message to show the listener. */
@Serializable
data class OctoImportResult(
    val ok: Boolean = false,
    val message: String = "",
    val listId: String? = null,
    val count: Int = 0,
)

/** The switches a list has: keep it as a server playlist, download its missing songs, or stream them online. */
enum class OctoImportSwitch(
    internal val action: String,
) {
    Playlist("playlist"),
    Fetch("fetch"),
    Stream("stream"),
}
