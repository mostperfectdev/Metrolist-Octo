/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.settings.Settings
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * The library song each song Octo found online became once it was added, kept across runs of the app. Octo names
 * it in its downloads list; songs and lists saved under the found id show and play as the library song.
 */
object OctoAdoptions {
    private val lock = SynchronizedObject()

    fun libraryId(songId: String): String? = Settings.shared.octoAdoptions[songId]

    fun isAdopted(songId: String): Boolean = songId in Settings.shared.octoAdoptions

    /** Takes in the library ids of the finished downloads in Octo's downloads list. */
    internal fun read(downloads: List<OctoAcquisition>) {
        record(
            downloads
                .filter { it.state == OctoAcquisition.STATE_DONE && it.id.isNotEmpty() }
                .mapNotNull { row -> row.libraryId?.takeIf { it.isNotBlank() && it != row.id }?.let { row.id to it } }
                .toMap(),
        )
    }

    private fun record(adoptions: Map<String, String>) {
        if (adoptions.isEmpty()) return
        synchronized(lock) {
            val current = Settings.shared.octoAdoptions
            if (adoptions.all { (found, library) -> current[found] == library }) return
            Settings.shared.octoAdoptionsJson = Json.encodeToString(current + adoptions)
        }
    }

    /** Forgets every adoption: ids belong to one server and account. */
    internal fun clear() {
        synchronized(lock) { Settings.shared.octoAdoptionsJson = "{}" }
    }
}
