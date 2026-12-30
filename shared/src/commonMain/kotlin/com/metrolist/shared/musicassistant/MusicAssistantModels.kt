/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.musicassistant

import com.metrolist.shared.cast.CastDevice
import com.metrolist.shared.cast.CastProtocol
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive

// Field names follow Music Assistant's API models. Older servers used display_name and state, which are read as
// fallbacks so a server that is a release or two behind still lists its players.

/**
 * Whether a discovered device can also be played to through the Music Assistant players in [players], so pickers list it
 * once: a Sonos group whose every room is a player, a Sendspin speaker, or the Music Assistant server itself. Players take
 * over the queue, while the server's Sendspin input streams from this device and stops with the app.
 */
fun CastDevice.isOfferedByMusicAssistant(players: List<MusicAssistantPlayer>): Boolean {
    val rooms = players.mapTo(mutableSetOf()) { it.name.lowercase() }
    return when (protocol) {
        CastProtocol.SONOS -> name.split(" + ").all { it.lowercase() in rooms }
        CastProtocol.SENDSPIN -> name.lowercase() in rooms
        CastProtocol.SENDSPIN_SERVER -> players.isNotEmpty()
        else -> false
    }
}

/** A Music Assistant player that can play a queue: a speaker, a speaker group or a synced group led by one speaker. */
data class MusicAssistantPlayer(
    val id: String,
    val name: String,
    val available: Boolean,
    val enabled: Boolean,
    val hidden: Boolean,
    val type: String,
    val syncedTo: String?,
    val groupMembers: List<String>,
    val canGroupWith: List<String>,
    val volumeLevel: Int?,
    val groupVolume: Int?,
    val state: String,
) {
    /** A group with members, whose volume is the whole group's. */
    val isGroup: Boolean get() = type == "group" || groupMembers.size > 1

    /** Players that can be picked as a playback target: not hidden, not a member following another speaker. */
    val isSelectable: Boolean
        get() = available && enabled && !hidden && syncedTo == null && type !in NON_AUDIO_TYPES

    val volume: Float?
        get() = (if (isGroup) groupVolume ?: volumeLevel else volumeLevel)?.coerceIn(0, 100)?.div(100f)

    companion object {
        private val NON_AUDIO_TYPES = setOf("protocol", "display", "visualizer", "light")

        internal fun parse(json: JsonObject): MusicAssistantPlayer? {
            val id = json.string("player_id") ?: return null
            return MusicAssistantPlayer(
                id = id,
                name = json.string("display_name") ?: json.string("name") ?: id,
                available = json.boolean("available") ?: false,
                enabled = json.boolean("enabled") ?: true,
                hidden = json.boolean("hide_in_ui") ?: json.boolean("hidden") ?: false,
                type = json.string("type") ?: "player",
                syncedTo = json.string("synced_to"),
                groupMembers = json.stringList("group_members").ifEmpty { json.stringList("group_childs") },
                canGroupWith = json.stringList("can_group_with").ifEmpty { json.stringList("can_sync_with") },
                volumeLevel = json.int("volume_level"),
                groupVolume = json.int("group_volume"),
                state = json.string("playback_state") ?: json.string("state") ?: "idle",
            )
        }
    }
}

internal data class MusicAssistantQueue(
    val id: String,
    val state: String,
    val currentIndex: Int?,
    val currentItemId: String?,
    val currentOctoId: String?,
    val currentDurationSeconds: Double?,
    val elapsedSeconds: Double,
    val shuffle: Boolean,
    val repeat: String,
    val itemCount: Int,
    val speed: Double,
) {
    val isPlaying: Boolean get() = state == "playing"

    companion object {
        fun parse(json: JsonObject): MusicAssistantQueue? {
            val id = json.string("queue_id") ?: return null
            val current = json["current_item"] as? JsonObject
            return MusicAssistantQueue(
                id = id,
                state = json.string("state") ?: json.string("playback_state") ?: "idle",
                currentIndex = json.int("current_index"),
                currentItemId = current?.string("queue_item_id"),
                currentOctoId = octoSongId(current?.get("media_item") as? JsonObject),
                currentDurationSeconds = current?.double("duration"),
                elapsedSeconds = json.double("elapsed_time") ?: 0.0,
                shuffle = json.boolean("shuffle_enabled") ?: false,
                repeat = json.string("repeat_mode") ?: "off",
                itemCount = json.int("items") ?: 0,
                speed = json.double("playback_speed")?.takeIf { it > 0.0 } ?: 1.0,
            )
        }
    }
}

internal data class MusicAssistantQueueItem(
    val id: String,
    val name: String,
    val durationSeconds: Double?,
    val media: JsonObject?,
) {
    val uri: String? get() = media?.string("uri")

    companion object {
        fun parse(json: JsonObject): MusicAssistantQueueItem? {
            val id = json.string("queue_item_id") ?: return null
            return MusicAssistantQueueItem(
                id = id,
                name = json.string("name").orEmpty(),
                durationSeconds = json.double("duration"),
                media = json["media_item"] as? JsonObject,
            )
        }
    }
}

internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull ?: double(key)?.toInt()

internal fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject.boolean(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? JsonArray).orEmpty().mapNotNull { element -> (element as? JsonPrimitive)?.takeIf { it.isString }?.content }

internal fun JsonElement?.objects(): List<JsonObject> = (this as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }

internal fun JsonElement.primitiveContent(): String? = runCatching { jsonPrimitive.content }.getOrNull()

// The domain of Music Assistant's Open Subsonic provider. A URI on the domain resolves to its first signed-in instance.
internal const val SUBSONIC_DOMAIN = "opensubsonic"
