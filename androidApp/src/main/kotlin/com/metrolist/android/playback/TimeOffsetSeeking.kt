/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.source.UnrecognizedInputFormatException
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ForwardingExtractorInput
import androidx.media3.extractor.ForwardingTrackOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import java.io.EOFException

/*
 * Seeking in a stream that has no byte ranges but that the server starts again at any whole second. Media3 seeks a
 * progressive stream by byte position, so each whole second gets its own run of positions: second * STRIDE is the
 * start of the stream restarted at that second, and the bytes after it are that stream's own.
 */
private const val RESTART_STRIDE_BYTES = 1L shl 40

/** Opens each restart position as the stream restarted at its second, read from the byte the position names. */
internal class TimeOffsetDataSource(
    private val upstream: DataSource,
    private val urlStartingAt: (Long) -> String,
) : DataSource {
    class Factory(
        private val upstream: DataSource.Factory,
        private val urlStartingAt: (Long) -> String,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = TimeOffsetDataSource(upstream.createDataSource(), urlStartingAt)
    }

    private val skipBuffer by lazy { ByteArray(8_192) }

    override fun addTransferListener(transferListener: TransferListener) {
        upstream.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val second = dataSpec.position / RESTART_STRIDE_BYTES
        var skip = dataSpec.position % RESTART_STRIDE_BYTES
        val length =
            upstream.open(
                dataSpec
                    .buildUpon()
                    .setUri(urlStartingAt(second))
                    .setUriPositionOffset(0L)
                    .setPosition(0L)
                    .setLength(C.LENGTH_UNSET.toLong())
                    .build(),
            )
        // A load that failed partway resumes inside a restart; the server sends that restart from its start again.
        while (skip > 0L) {
            val read = upstream.read(skipBuffer, 0, minOf(skip, skipBuffer.size.toLong()).toInt())
            if (read == C.RESULT_END_OF_INPUT) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            skip -= read
        }
        return if (length == C.LENGTH_UNSET.toLong()) length else length - dataSpec.position % RESTART_STRIDE_BYTES
    }

    override fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int = upstream.read(buffer, offset, length)

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        upstream.close()
    }
}

/**
 * Reads each restart with the extractor its format needs and moves its samples to the second it started at. The seek
 * map spans the whole song, whose length the stream itself does not give.
 */
internal class TimeOffsetExtractor(
    private val durationUs: Long,
    private val extractorsFactory: ExtractorsFactory = DefaultExtractorsFactory(),
) : Extractor {
    private lateinit var output: ExtractorOutput
    private var extractor: Extractor? = null
    private var restartPosition = 0L
    private var timeOffsetUs = 0L

    private val restartOutput =
        object : ExtractorOutput {
            override fun track(
                id: Int,
                type: Int,
            ): TrackOutput = OffsetTrackOutput(output.track(id, type))

            override fun endTracks() = output.endTracks()

            // Each restart's own map covers only what is left of the song; the whole song's map stands.
            override fun seekMap(seekMap: SeekMap) = Unit
        }

    override fun sniff(input: ExtractorInput): Boolean = true

    override fun init(output: ExtractorOutput) {
        this.output = output
        output.seekMap(RestartSeekMap(durationUs))
    }

    override fun read(
        input: ExtractorInput,
        seekPosition: PositionHolder,
    ): Int {
        val restartInput = RestartInput(input, restartPosition)
        val current = extractor ?: findExtractor(restartInput).also { it.init(restartOutput) }.also { extractor = it }
        val result = current.read(restartInput, seekPosition)
        if (result == Extractor.RESULT_SEEK) seekPosition.position += restartPosition
        return result
    }

    private fun findExtractor(input: ExtractorInput): Extractor {
        for (candidate in extractorsFactory.createExtractors()) {
            val found =
                try {
                    candidate.sniff(input)
                } catch (_: EOFException) {
                    false
                } finally {
                    input.resetPeekPosition()
                }
            if (found) return candidate
            candidate.release()
        }
        throw UnrecognizedInputFormatException("No extractor could read the restarted stream.", Uri.EMPTY)
    }

    override fun seek(
        position: Long,
        timeUs: Long,
    ) {
        // Every seek opens a new restart, which begins with its own headers.
        extractor?.release()
        extractor = null
        val second = position / RESTART_STRIDE_BYTES
        restartPosition = second * RESTART_STRIDE_BYTES
        timeOffsetUs = second * C.MICROS_PER_SECOND
    }

    override fun release() {
        extractor?.release()
        extractor = null
    }

    private inner class OffsetTrackOutput(
        track: TrackOutput,
    ) : ForwardingTrackOutput(track) {
        override fun sampleMetadata(
            timeUs: Long,
            flags: Int,
            size: Int,
            offset: Int,
            cryptoData: TrackOutput.CryptoData?,
        ) = super.sampleMetadata(timeUs + timeOffsetUs, flags, size, offset, cryptoData)

        override fun durationUs(durationUs: Long) = Unit
    }
}

private class RestartInput(
    input: ExtractorInput,
    private val start: Long,
) : ForwardingExtractorInput(input) {
    override fun getPosition(): Long = super.getPosition() - start

    override fun getPeekPosition(): Long = super.getPeekPosition() - start

    override fun getLength(): Long = super.getLength().let { if (it == C.LENGTH_UNSET.toLong()) it else it - start }

    override fun <E : Throwable> setRetryPosition(
        position: Long,
        e: E,
    ) = super.setRetryPosition(position + start, e)
}

private class RestartSeekMap(
    private val durationUs: Long,
) : SeekMap {
    override fun isSeekable(): Boolean = true

    override fun getDurationUs(): Long = durationUs

    override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
        val second = timeUs.coerceIn(0L, durationUs) / C.MICROS_PER_SECOND
        return SeekMap.SeekPoints(SeekPoint(second * C.MICROS_PER_SECOND, second * RESTART_STRIDE_BYTES))
    }
}
