/**
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.playback

import com.metrolist.shared.cast.CastState
import kotlinx.coroutines.flow.StateFlow

/** The speaker being cast to, for code that must control it in place of this phone's player. */
interface CastControls {
    val state: StateFlow<CastState>

    fun setPlaying(playing: Boolean)

    fun seekTo(positionMs: Long)

    fun setVolume(volume: Float)

    fun stop()
}
