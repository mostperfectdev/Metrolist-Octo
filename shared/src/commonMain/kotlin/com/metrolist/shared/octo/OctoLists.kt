/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

/** The kinds of list Octo makes for a listener, in the order Home shows them. */
enum class OctoListGroup {
    ForYou,
    Stations,
    Years,
    Genres,
    Artists,
    Countries,
    Charts,
    More,
}

internal const val OCTO_LIKED_LIST = "liked"

// Octo's own list ids: "og" or "or" and 20 base62 digits.
private fun isOctoListId(id: String): Boolean =
    id.length == 22 && (id.startsWith("og") || id.startsWith("or")) && id.all { it.isLetterOrDigit() && it.code < 128 }

private val DECADE_MIX = Regex("""^\d{4}s Mix$""")

// Decades ("1990s Mix") come before single years ("1994 Mix").
private val OctoPlaylist.isDecadeMix: Boolean
    get() = name.getOrNull(4) == 's'

private fun groupOf(word: String): OctoListGroup? =
    when (word) {
        "forYou" -> OctoListGroup.ForYou
        "station" -> OctoListGroup.Stations
        "chart" -> OctoListGroup.Charts
        "decade", "year" -> OctoListGroup.Years
        "genre" -> OctoListGroup.Genres
        "artist" -> OctoListGroup.Artists
        "country" -> OctoListGroup.Countries
        OCTO_LIKED_LIST -> null
        else -> OctoListGroup.More
    }

/** Whether this is the Liked Songs list Octo builds from the listener's hearts. */
internal val OctoPlaylist.isLikedList: Boolean
    get() = octoList == OCTO_LIKED_LIST || octoGroup == OCTO_LIKED_LIST

/**
 * The group of a list Octo made for `listener`, or null for the listener's own lists, other people's, imports and
 * Liked Songs. Servers that mark their lists (`octoGroup`) are never guessed at, because Navidrome's ids can share
 * the shape of Octo's; older ones are known by `octoList` and the shape of Octo's ids.
 */
internal fun OctoPlaylist.octoListGroup(
    listener: String,
    guess: Boolean,
): OctoListGroup? {
    if (octoImport) return null
    val owner = owner.orEmpty()
    if (listener.isNotBlank() && owner.isNotBlank() && !owner.equals(listener, ignoreCase = true)) return null
    octoGroup?.let { return groupOf(it) }
    if (isLikedList) return null
    if (octoList != null) return OctoListGroup.ForYou
    if (!guess || !readonly || !isOctoListId(id)) return null
    return when {
        id.startsWith("or") -> OctoListGroup.Stations
        DECADE_MIX.matches(name) -> OctoListGroup.Years
        else -> OctoListGroup.More
    }
}

/** Octo's lists for the listener by group, groups in Home's order and empty ones left out. */
internal fun List<OctoPlaylist>.octoListGroups(listener: String): List<Pair<OctoListGroup, List<OctoPlaylist>>> {
    val guess = none { it.octoGroup != null }
    val grouped = mapNotNull { list -> list.octoListGroup(listener, guess)?.let { it to list } }.groupBy({ it.first }, { it.second })
    return OctoListGroup.entries.mapNotNull { group ->
        val lists = grouped[group] ?: return@mapNotNull null
        group to
            when (group) {
                OctoListGroup.Years -> {
                    lists.sortedWith(compareBy<OctoPlaylist> { if (it.isDecadeMix) 0 else 1 }.thenByDescending { it.name })
                }

                OctoListGroup.ForYou, OctoListGroup.Charts -> {
                    lists
                }

                else -> {
                    lists.sortedBy { it.name.lowercase() }
                }
            }
    }
}

/** The listener's own playlists (and imports), without Liked Songs or the lists Octo generates. */
internal fun List<OctoPlaylist>.ownPlaylists(listener: String): List<OctoPlaylist> {
    val guess = none { it.octoGroup != null }
    return filter { !it.isLikedList && it.octoListGroup(listener, guess) == null }
}
