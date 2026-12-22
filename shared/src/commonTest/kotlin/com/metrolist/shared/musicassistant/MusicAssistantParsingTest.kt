package com.metrolist.shared.musicassistant

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MusicAssistantParsingTest {
    private fun parse(json: String): JsonObject = MusicAssistantJson.parseToJsonElement(json).jsonObject

    @Test
    fun readsPlayersOfCurrentAndOlderServers() {
        val current =
            assertNotNull(
                MusicAssistantPlayer.parse(
                    parse(
                        """{"player_id":"kitchen","name":"Kitchen","available":true,"type":"player","playback_state":"playing",
                        "group_members":["kitchen","hall"],"volume_level":30,"group_volume":45.0,"synced_to":null}""",
                    ),
                ),
            )
        assertTrue(current.isSelectable)
        assertEquals(0.45f, current.volume)
        assertEquals("playing", current.state)

        val older =
            assertNotNull(
                MusicAssistantPlayer.parse(
                    parse(
                        """{"player_id":"hall","display_name":"Hall","available":true,"hidden":false,"state":"paused",
                        "synced_to":"kitchen","volume_level":20}""",
                    ),
                ),
            )
        assertEquals("Hall", older.name)
        assertEquals("paused", older.state)
        assertFalse(older.isSelectable)
        assertNull(MusicAssistantPlayer.parse(parse("""{"name":"No id"}""")))
    }

    @Test
    fun findsOctoSongsInQueues() {
        val queue =
            assertNotNull(
                MusicAssistantQueue.parse(
                    parse(
                        """{"queue_id":"kitchen","state":"playing","current_index":2,"elapsed_time":12.5,"shuffle_enabled":true,
                        "repeat_mode":"all","items":40,"current_item":{"queue_item_id":"q3","duration":180,
                        "media_item":{"provider":"library","item_id":"9","provider_mappings":[
                        {"provider_domain":"spotify","item_id":"s1"},{"provider_domain":"opensubsonic","item_id":"41"}]}}}""",
                    ),
                ),
            )
        assertEquals("41", queue.currentOctoId)
        assertEquals("q3", queue.currentItemId)
        assertEquals(12.5, queue.elapsedSeconds)
        assertEquals(40, queue.itemCount)

        assertEquals("7", octoSongId(parse("""{"provider":"opensubsonic--abc","item_id":"7"}""")))
        assertNull(octoSongId(parse("""{"provider":"spotify","item_id":"7"}""")))
    }
}
