package com.metrolist.shared.cast

import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoStreamResolver
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.youtube.playback.PlaybackResource

/**
 * A stream of the connected Octo server's that a device on this protocol plays, or null when this build's songs
 * do not come from Octo or none fits. The phone relays it, so the speaker never gets the server's credentials.
 */
suspend fun octoCastResource(
    song: SongItem,
    protocol: CastProtocol?,
): PlaybackResource? =
    (GlobalYouTubeRepository.streamResolver as? OctoStreamResolver)?.castResource(song.id, song) { protocol.acceptsAudioType(it) }
