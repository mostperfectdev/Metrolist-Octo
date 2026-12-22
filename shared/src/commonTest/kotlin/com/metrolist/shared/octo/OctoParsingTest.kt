package com.metrolist.shared.octo

import com.metrolist.shared.octo.connect.OctoConnectDevices
import com.metrolist.shared.octo.connect.OctoRepeatMode
import com.metrolist.shared.octo.connect.OctoTrackKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OctoParsingTest {
    @Test
    fun readsPlaylistsWhoseServerSendsNumericIds() {
        val playlist =
            octoJson.decodeFromString<OctoPlaylist>(
                """{"id":7,"name":"Mix","changed":"2026-12-01T10:00:00Z","comment":null,"coverArt":12,"unknown":{"a":1},
                "entry":[{"id":41,"title":"One","duration":null,"albumId":null,"artists":[{"id":3,"name":"A"}]},
                {"id":"ext-1","title":"Two","isExternal":true}]}""",
            )

        assertEquals("7", playlist.id)
        assertEquals("12", playlist.coverArt)
        assertEquals("2026-12-01T10:00:00Z", playlist.changed)
        assertEquals(listOf("41", "ext-1"), playlist.entry.map { it.id })
        assertEquals(
            "3",
            playlist.entry
                .first()
                .artists
                .single()
                .id,
        )
        assertEquals(0, playlist.entry.first().duration)
        assertNull(playlist.entry.first().albumId)
        assertTrue(playlist.entry.last().isExternal)
    }

    @Test
    fun writesSyncedMainLyricsAsLrc() {
        val lyrics =
            octoJson.decodeFromString<List<OctoStructuredLyrics>>(
                """[{"synced":true,"kind":"translation","line":[{"start":0,"value":"Nein"}]},
                {"synced":false,"line":[{"value":"plain"}]},
                {"synced":true,"offset":250,"line":[{"start":100,"value":"first"},{"start":61540,"value":"second"}]}]""",
            )

        assertEquals(OctoLyricsText("[00:00.00]first\n[01:01.29]second", synced = true), lyrics.toLyricsText())
        assertEquals(OctoLyricsText("plain", synced = false), lyrics.take(2).toLyricsText())
        assertNull(lyrics.take(1).toLyricsText())
    }

    @Test
    fun readsOctoConnectDevices() {
        val devices =
            octoJson.decodeFromString<OctoConnectDevices>(
                """{"serverNowMs":1000,"activeDeviceId":"tv","devices":[{"deviceId":"tv","name":"TV","online":true,"playing":true,
                "positionMs":2500,"volume":0.4,"repeat":"one","current":{"trackId":"41","kind":"library","durationMs":180000},
                "queueIndex":12,"queueCount":90,"queueRevision":5,"queueWindowOffset":10,"queueTrackIds":["a","local","41"],
                "localTrackOffsets":[1],"queueTracks":[{"index":11,"kind":"local","title":"Voice memo"}],
                "capabilities":{"canReceivePlayback":true}}]}""",
            )

        val tv = devices.devices.single()
        assertEquals(OctoRepeatMode.ONE, tv.repeat)
        assertEquals("41", tv.current?.trackId)
        assertEquals(listOf(1), tv.localTrackOffsets)
        assertEquals(10, tv.queueWindowOffset)
        assertEquals(OctoTrackKind.LOCAL, tv.queueTracks?.single()?.kind)
        assertTrue(tv.capabilities.canReceivePlayback)
    }

    // Removing by a wrong position would delete a song the person did not choose.
    @Test
    fun findsPlaylistEntriesAfterThePlaylistChanged() {
        val before = listOf("a", "b", "a", "c")
        val tokens = playlistEntryTokens(before)
        val now = listOf("new", "a", "b", "a")

        fun places(vararg entries: Pair<String, String>) = playlistEntryPlaces(now, entries.toList(), currentId = { it })

        assertEquals(listOf(3), places(tokens[2] to "a"))
        assertEquals(listOf(1, 3), places(tokens[0] to "a", tokens[2] to "a"))
        assertEquals(emptyList(), places(tokens[3] to "c"))
        // A token stored by an earlier version holds only the position the song had.
        assertEquals(listOf(2), places("octo-entry:1" to "b"))
    }
}
