/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.StreamResolveException
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.youtube.playback.LocalAudioSource
import com.metrolist.shared.youtube.playback.PlaybackNetworkStateStore
import com.metrolist.shared.youtube.playback.PlaybackResource
import com.metrolist.shared.youtube.playback.StreamResolver
import kotlinx.coroutines.CancellationException

// The bitrate asked of the server for the Low quality setting; the server transcodes to it.
private const val LOW_QUALITY_BITRATE = 128

// The bitrate asked for the Auto setting on mobile data, so a lossless file is not streamed over a metered network.
// The server sends a lossy file already under it as it is.
private const val AUTO_MOBILE_BITRATE = 320

// The `stream` parameter that starts a converted stream at a whole second, when the server lists `transcodeOffset`.
private const val TIME_OFFSET_PARAMETER = "timeOffset"

// What a device that cannot play a song's own file gets, as in octo-player.
private const val CAST_MP3_BITRATE = 320
private const val CAST_MP3_TYPE = "audio/mpeg"

/**
 * Plays songs straight from the Octo server's Subsonic `stream` endpoint. Octo streams library files and songs it
 * found online alike, so there is no extraction step: the signed URL is the stream.
 */
class OctoStreamResolver(
    private val localAudioSource: LocalAudioSource? = null,
    private val client: () -> OctoClient? = { OctoSession.client },
) : StreamResolver {
    private var cachedExtensions: Pair<OctoClient, Set<String>>? = null

    override suspend fun resolve(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource {
        // Downloads, cached songs and on-device files play without the server.
        localAudioSource?.resolve(videoId, sourceSong)?.let { return it }
        return remote(videoId, audioQuality, sourceSong)
    }

    private suspend fun remote(
        videoId: String,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource {
        val octo =
            client() ?: throw StreamResolveException(
                reason = StreamResolveException.Reason.UNAVAILABLE,
                message = "No Octo server is configured.",
            )
        val maxBitRate =
            when {
                audioQuality == AudioQuality.LOW -> LOW_QUALITY_BITRATE
                audioQuality == AudioQuality.AUTO && PlaybackNetworkStateStore.current.isCellular -> AUTO_MOBILE_BITRATE
                else -> 0
            }
        val url = octo.streamUrl(streamId(videoId), maxBitRate)
        // A stream the server sends in byte ranges has a known length, so playback saves it to the song cache as it
        // plays and pre-cache can fetch its start. A converted stream without ranges plays as one request.
        val ranged = probe(octo, url)?.takeIf { it.byteRanges && it.contentLength != null }
        val durationSeconds = sourceSong?.duration?.takeIf { it > 0 }
        // A converted stream cannot seek by bytes until the conversion is done; restarting it at the seek point needs
        // the song's length, since the stream does not say it.
        val seeksByTimeOffset =
            ranged == null && maxBitRate > 0 && durationSeconds != null && OCTO_TRANSCODE_OFFSET in extensions(octo)
        // A server that streams songs found online without saving them does not want them kept on the device either.
        val cacheable = sourceSong?.isOnline != true || OctoOutsideMusicState.refresh(octo).savesOutside
        return PlaybackResource(
            videoId = videoId,
            url = url,
            headers = emptyMap(),
            loudnessDb = null,
            expiresAt = null,
            contentLengthBytes = ranged?.contentLength,
            mimeType = ranged?.mimeType,
            durationSeconds = durationSeconds,
            clientName = "octo",
            profileId = "octo-stream",
            requireBoundedRange = ranged != null,
            timeOffsetParameter = TIME_OFFSET_PARAMETER.takeIf { seeksByTimeOffset },
            offlineHeaders = OCTO_OFFLINE_HEADERS,
            cacheable = cacheable,
        )
    }

    private suspend fun extensions(octo: OctoClient): Set<String> {
        cachedExtensions?.takeIf { it.first === octo }?.let { return it.second }
        // An empty answer is how a failed call comes back, so it is asked again next time.
        return octo.extensions().mapTo(mutableSetOf()) { it.name }.also { if (it.isNotEmpty()) cachedExtensions = octo to it }
    }

    /**
     * A stream a TV or speaker can play, as octo-player picks one: the file as it is when the device plays its type,
     * otherwise an MP3 the server makes on the way. The cast relay needs the whole length up front, so a stream whose
     * length the server cannot say is not castable. Null when neither works.
     */
    suspend fun castResource(
        videoId: String,
        sourceSong: SongItem?,
        accepts: (String) -> Boolean,
    ): PlaybackResource? {
        val octo = client() ?: return null
        val original = octo.streamUrl(streamId(videoId), format = "raw")
        val originalProbe = probe(octo, original)
        if (originalProbe?.mimeType?.let(accepts) == true && originalProbe.contentLength != null) {
            return castable(videoId, original, originalProbe, sourceSong)
        }
        val mp3 = octo.streamUrl(streamId(videoId), maxBitRate = CAST_MP3_BITRATE, format = "mp3", estimateContentLength = true)
        val mp3Probe = probe(octo, mp3) ?: return null
        if (mp3Probe.contentLength == null || !accepts(CAST_MP3_TYPE)) return null
        return castable(videoId, mp3, mp3Probe.copy(mimeType = CAST_MP3_TYPE), sourceSong)
    }

    // A found song saved before it was added plays the library copy.
    private fun streamId(videoId: String): String = OctoAdoptions.libraryId(videoId) ?: videoId

    private suspend fun probe(
        octo: OctoClient,
        address: String,
    ): OctoStreamProbe? =
        try {
            octo.probeStream(address)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    private fun castable(
        videoId: String,
        url: String,
        probe: OctoStreamProbe,
        sourceSong: SongItem?,
    ) = PlaybackResource(
        videoId = videoId,
        url = url,
        headers = emptyMap(),
        loudnessDb = null,
        expiresAt = null,
        contentLengthBytes = probe.contentLength,
        mimeType = probe.mimeType,
        durationSeconds = sourceSong?.duration?.takeIf { it > 0 },
        clientName = "octo",
        profileId = "octo-cast",
    )

    override suspend fun refresh(
        videoId: String,
        hints: ContentHints,
        audioQuality: AudioQuality,
        sourceSong: SongItem?,
    ): PlaybackResource = remote(videoId, audioQuality, sourceSong)
}
