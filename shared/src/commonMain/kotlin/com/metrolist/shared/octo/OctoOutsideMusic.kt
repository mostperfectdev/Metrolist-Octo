/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_outside_off
import com.metrolist.shared.generated.resources.octo_outside_stream_only
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jetbrains.compose.resources.StringResource
import kotlin.time.Clock

const val OCTO_OUTSIDE_MUSIC = "octoOutsideMusic"

// The server's setting is read again at most this often, since its owner can change it while the app runs.
private const val OUTSIDE_MUSIC_READ_GAP_MS = 60_000L

/** What the Octo server does with songs it found online, as the version of octoOutsideMusic reports it. */
enum class OctoOutsideMusic {
    Off,
    StreamOnly,
    StreamAndSave,
    ;

    /** Whether adding a song found online has the server download it into the library. */
    val savesOutside: Boolean get() = this == StreamAndSave

    /** Why songs found online cannot be added, or null when they can. */
    val refusal: StringResource?
        get() =
            when (this) {
                Off -> Res.string.octo_outside_off
                StreamOnly -> Res.string.octo_outside_stream_only
                StreamAndSave -> null
            }
}

/**
 * The mode a server's extensions report: version 1 is Off, 2 Stream only, 3 Stream and save. A server that lists no
 * octoOutsideMusic predates the setting and always saves.
 */
fun octoOutsideMusicOf(extensions: List<OctoExtension>): OctoOutsideMusic {
    val versions = extensions.filter { it.name == OCTO_OUTSIDE_MUSIC }.flatMapTo(mutableSetOf()) { it.versions }
    return when (versions.singleOrNull()) {
        1 -> OctoOutsideMusic.Off
        2 -> OctoOutsideMusic.StreamOnly
        else -> OctoOutsideMusic.StreamAndSave
    }
}

/** The connected server's Outside music mode, kept for code that cannot wait for a read. */
object OctoOutsideMusicState {
    private val mutableMode = MutableStateFlow(OctoOutsideMusic.StreamAndSave)
    private var readFrom: OctoClient? = null
    private var readAt = 0L

    val mode: StateFlow<OctoOutsideMusic> = mutableMode.asStateFlow()

    internal fun update(
        octo: OctoClient,
        extensions: List<OctoExtension>,
    ) {
        // A failed read lists no extensions; it keeps what this server last reported instead of reading as an older one.
        if (extensions.isEmpty() && readFrom === octo) return
        readFrom = octo
        readAt = now()
        mutableMode.value = octoOutsideMusicOf(extensions)
    }

    /** Reads the mode from [octo] unless it was read from the same server within the last minute. */
    suspend fun refresh(octo: OctoClient): OctoOutsideMusic {
        if (readFrom !== octo || now() - readAt >= OUTSIDE_MUSIC_READ_GAP_MS) update(octo, octo.extensions())
        return mutableMode.value
    }

    private fun now(): Long = Clock.System.now().toEpochMilliseconds()
}

/** The connected server's Outside music mode, read again when the caller first shows. */
@Composable
fun rememberOctoOutsideMusic(): OctoOutsideMusic {
    LaunchedEffect(Unit) {
        OctoSession.client?.let { OctoOutsideMusicState.refresh(it) }
    }
    return OctoOutsideMusicState.mode.collectAsState().value
}
