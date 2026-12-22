package com.metrolist.shared.playback.ffmpeg

import org.bytedeco.ffmpeg.global.avutil.AV_PIX_FMT_RGBA
import org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_S16
import java.io.InputStream
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

/** PCM layout a decoder must produce, so its samples can follow another stream on the same output line. */
data class AudioOutputFormat(
    val sampleRate: Int,
    val channels: Int,
)

class AudioDecoder private constructor(
    initialGrabber: FFmpegFrameGrabber,
    internal val inputStream: InputStream? = null,
    requestedFormat: AudioOutputFormat? = null,
    private val copySamples: (Buffer?) -> ByteArray? = ::copyPcmSamples,
    // Opens the stream again from a whole second, for a stream that seeks by restarting rather than by bytes.
    private val openAtSecond: ((Long) -> FFmpegFrameGrabber)? = null,
) {
    @Volatile
    var frameGrabber: FFmpegFrameGrabber = initialGrabber
        private set

    // Guards swapping in a restarted grabber against a decode in progress.
    private val grabberLock = Any()

    // Where the current grabber's stream starts in the song; its own timestamps start at zero.
    @Volatile
    private var startOffsetMs = 0L

    var wantVideo: Boolean = false
        set(value) {
            field = value
            if (frameGrabber.started) {
                frameGrabber.videoStream = if (value) -1 else -2
            }
        }
    constructor(
        path: String,
        headers: Map<String, String> = emptyMap(),
        restartUrlAt: ((Long) -> String)? = null,
        outputFormat: AudioOutputFormat? = null,
    ) : this(
        urlGrabber(path, headers),
        null,
        outputFormat,
        openAtSecond = restartUrlAt?.let { urlAt -> { second -> urlGrabber(urlAt(second), headers) } },
    )

    internal constructor(
        inputStream: InputStream,
        maximumSize: Int,
        outputFormat: AudioOutputFormat? = null,
        copySamples: (Buffer?) -> ByteArray? = ::copyPcmSamples,
    ) : this(
        FFmpegFrameGrabber(inputStream, maximumSize).apply {
            options["probesize"] = "262144"
            options["analyzeduration"] = "500000"
        },
        inputStream,
        outputFormat,
        copySamples,
    )

    init {
        startGrabber(frameGrabber, wantVideo, requestedFormat)
    }

    val sampleRate = frameGrabber.sampleRate
    val audioChannels = frameGrabber.audioChannels
    val outputFormat = AudioOutputFormat(sampleRate, audioChannels)

    val duration = frameGrabber.getLengthInTime() / 1000

    @Volatile
    var lastDecodedPtsMs: Long? = null
        private set

    private var videoFrameCount = 0

    fun readFrame(videoEnabled: Boolean): Frame? = frameGrabber.grabFrame(true, videoEnabled, true, false, false)

    fun readPCMFrame(videoListener: ((Frame) -> Unit)? = null): ByteArray? =
        synchronized(grabberLock) {
            val grabber = frameGrabber
            synchronized(grabber) {
                // FFmpeg owns frame buffers until the next grab or release, including during prebuffering.
                while (true) {
                    val frame = grabber.grabFrame(true, videoListener != null, true, false, false) ?: return null
                    if (frame.image != null) {
                        videoFrameCount++
                        videoListener?.invoke(frame)
                    }

                    val samples = frame.samples ?: continue
                    if (samples.isEmpty()) continue

                    val ptsMs = (frame.timestamp / 1000L).takeIf { it > 0L }
                    if (ptsMs != null) {
                        lastDecodedPtsMs = ptsMs + startOffsetMs
                    }

                    return copySamples(samples[0])
                }
                null
            }
        }

    fun seekTo(
        position: Long,
        managePlaybackPosition: Boolean = true,
    ) {
        openAtSecond?.let { openAt ->
            restartAt(position, openAt)
            return
        }
        val playbackInput = frameGrabberInputStream() as? PlaybackPositionInput
        if (managePlaybackPosition) playbackInput?.beginPlaybackSeek(position)
        try {
            frameGrabber.setTimestamp(position * 1000, true)
        } finally {
            if (managePlaybackPosition) playbackInput?.endPlaybackSeek(frameGrabber.timestamp / 1000)
        }
    }

    private fun restartAt(
        position: Long,
        openAt: (Long) -> FFmpegFrameGrabber,
    ) {
        val second = position / 1000L
        val restarted = openAt(second).also { startGrabber(it, wantVideo, outputFormat) }
        try {
            // The stream starts at the whole second; decode past the rest so playback resumes where it was asked.
            val remainderUs = (position - second * 1000L) * 1000L
            while (restarted.timestamp < remainderUs) {
                restarted.grabFrame(true, false, true, false, false) ?: break
            }
        } catch (error: Throwable) {
            closeGrabber(restarted)
            throw error
        }
        val previous =
            synchronized(grabberLock) {
                frameGrabber.also {
                    frameGrabber = restarted
                    startOffsetMs = second * 1000L
                    lastDecodedPtsMs = null
                }
            }
        closeGrabber(previous)
    }

    fun updatePlaybackSeekTarget(position: Long) {
        (frameGrabberInputStream() as? PlaybackPositionInput)?.beginPlaybackSeek(position)
    }

    fun finishPlaybackSeek() {
        (frameGrabberInputStream() as? PlaybackPositionInput)?.endPlaybackSeek(frameGrabber.timestamp / 1000)
    }

    fun getCurrentPosition(): Long =
        (frameGrabber.timestamp / 1000 + startOffsetMs).also { position ->
            (frameGrabberInputStream() as? PlaybackPositionInput)?.updatePlaybackPosition(position)
        }

    val streamFailure: Throwable?
        get() = (frameGrabberInputStream() as? PlaybackPositionInput)?.streamFailure

    fun cancelPendingReads() {
        frameGrabberInputStream()?.takeIf { it is PlaybackPositionInput }?.let { val _ = runCatching { it.close() } }
    }

    fun close() {
        closeGrabber(frameGrabber)
    }

    private fun frameGrabberInputStream(): InputStream? = frameGrabber.mediaInputStream

    private fun startGrabber(
        grabber: FFmpegFrameGrabber,
        video: Boolean,
        format: AudioOutputFormat?,
    ) {
        try {
            grabber.videoStream = if (video) -1 else -2
            grabber.sampleFormat = AV_SAMPLE_FMT_S16
            grabber.pixelFormat = AV_PIX_FMT_RGBA
            format?.let {
                grabber.sampleRate = it.sampleRate
                grabber.audioChannels = it.channels
            }
            grabber.start()
        } catch (error: Throwable) {
            val _ = runCatching { grabber.stop() }
            val _ = runCatching { grabber.release() }
            throw error
        }
    }

    private fun closeGrabber(grabber: FFmpegFrameGrabber) {
        try {
            grabber.stop()
            grabber.release()
        } catch (_: Exception) {
        }
    }

    private companion object {
        fun urlGrabber(
            path: String,
            headers: Map<String, String>,
        ): FFmpegFrameGrabber =
            FFmpegFrameGrabber(path).apply {
                if (path.startsWith("http://") || path.startsWith("https://")) {
                    options["probesize"] = "262144"
                    options["analyzeduration"] = "500000"
                    options["reconnect"] = "1"
                    options["reconnect_streamed"] = "1"
                    options["reconnect_delay_max"] = "5"
                    options["timeout"] = "15000000"
                    options["rw_timeout"] = "15000000"
                    val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
                    if (!ua.isNullOrBlank()) {
                        options["user_agent"] = ua
                    }
                    headers
                        .filterKeys { !it.equals("User-Agent", ignoreCase = true) }
                        .takeIf { it.isNotEmpty() }
                        ?.entries
                        ?.joinToString(separator = "\r\n", postfix = "\r\n") { "${it.key}: ${it.value}" }
                        ?.let { options["headers"] = it }
                }
            }
    }
}

internal fun copyPcmSamples(buffer: Buffer?): ByteArray? =
    when (buffer) {
        is ShortBuffer -> {
            val byteArray = ByteArray(buffer.remaining() * 2)
            val resultByteBuffer = ByteBuffer.wrap(byteArray).order(ByteOrder.LITTLE_ENDIAN)
            resultByteBuffer.asShortBuffer().put(buffer)
            byteArray
        }

        is ByteBuffer -> {
            val byteArray = ByteArray(buffer.remaining())
            buffer.get(byteArray)
            byteArray
        }

        else -> {
            null
        }
    }
