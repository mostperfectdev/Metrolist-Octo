package com.metrolist.shared.cast

import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.octo.OctoStreamResolver
import com.metrolist.shared.playback.MusicQueueEntry
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.flow.StateFlow
import java.io.Closeable
import java.io.InputStream

data class CastMedia(
    val title: String,
    val artworkUrl: String?,
    val resource: PlaybackResource,
    val durationMs: Long,
    val artist: String? = null,
    val album: String? = null,
    val queueEntry: MusicQueueEntry? = null,
) {
    constructor(
        song: SongItem,
        artworkUrl: String?,
        resource: PlaybackResource,
        durationMs: Long,
        queueEntry: MusicQueueEntry? = null,
    ) : this(
        song.title,
        artworkUrl,
        resource,
        // A song started while casting has no prepared local player, so the caller's duration can be 0.
        durationMs.takeIf { it > 0L }
            ?: resource.durationSeconds?.takeIf { it > 0L }?.times(1_000L)
            ?: song.duration?.takeIf { it > 0L }?.times(1_000L)
            ?: 0L,
        song.artists.joinToString(", ") { it.name }.takeIf(String::isNotBlank),
        song.album?.name,
        queueEntry,
    )
}

// Sonos can't decode WebM/Opus; YouTube's AAC (m4a) rendition of the same track plays natively.
fun castAudioQuality(protocol: CastProtocol?): AudioQuality? = AudioQuality.MP4.takeIf { protocol == CastProtocol.SONOS }

/**
 * A stream of the connected Octo server's that a device on this protocol plays, or null when this build's songs
 * do not come from Octo or none fits. The phone relays it, so the speaker never gets the server's credentials.
 */
suspend fun octoCastResource(
    song: SongItem,
    protocol: CastProtocol?,
): PlaybackResource? =
    (GlobalYouTubeRepository.streamResolver as? OctoStreamResolver)?.castResource(song.id, song) { protocol.acceptsAudioType(it) }

fun PlaybackResource.isPlayableOn(protocol: CastProtocol?): Boolean =
    mimeType?.let { protocol.acceptsAudioType(it) } ?: (protocol != CastProtocol.SONOS)

/**
 * Whether a device on this protocol plays audio of this type. Sonos plays MP3, AAC, FLAC and WAV but not WebM or
 * Opus; the others take what the server sends.
 */
fun CastProtocol?.acceptsAudioType(mimeType: String): Boolean {
    if (this != CastProtocol.SONOS) return true
    val type = mimeType.substringBefore(';').trim().lowercase()
    return type in SONOS_AUDIO_TYPES
}

private val SONOS_AUDIO_TYPES =
    setOf(
        "audio/mp4",
        "audio/x-m4a",
        "audio/m4a",
        "audio/aac",
        "audio/mpeg",
        "audio/mp3",
        "audio/flac",
        "audio/x-flac",
        "audio/wav",
        "audio/x-wav",
        "audio/wave",
    )

internal data class CastSessionState(
    val connected: Boolean = false,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val volume: Float = 1f,
    val hasEnded: Boolean = false,
    val mediaGeneration: Long = 0L,
)

internal fun InputStream.readUpTo(count: Int): ByteArray {
    require(count >= 0)
    val bytes = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val read = read(bytes, offset, count - offset)
        if (read <= 0) break
        offset += read
    }
    return if (offset == count) bytes else bytes.copyOf(offset)
}

internal interface CastSession : Closeable {
    val state: StateFlow<CastSessionState>

    suspend fun load(
        mediaUrl: String,
        media: CastMedia,
        positionMs: Long,
        autoplay: Boolean,
        volume: Float,
        mediaGeneration: Long,
    )

    suspend fun play()

    suspend fun pause()

    suspend fun seekTo(positionMs: Long)

    suspend fun setVolume(volume: Float)

    suspend fun stop()
}
