/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.octo_not_configured
import com.metrolist.shared.generated.resources.octo_playback_missing
import com.metrolist.shared.generated.resources.octo_playback_not_fetched
import com.metrolist.shared.generated.resources.octo_playback_rate_limited
import com.metrolist.shared.generated.resources.octo_playback_refused
import com.metrolist.shared.generated.resources.octo_playback_signed_out
import com.metrolist.shared.generated.resources.octo_playback_skipped
import com.metrolist.shared.generated.resources.octo_playback_unplayable
import com.metrolist.shared.generated.resources.octo_playback_unreachable
import com.metrolist.shared.generated.resources.playback_unable_to_play_queued_track
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playback.PlaybackFailureCategory
import com.metrolist.shared.playback.PlaybackFailureClassifier
import com.metrolist.shared.playback.findPlaybackHttpStatusCode
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString

/**
 * Why the Octo server's stream of a song could not play, in words a listener can act on. [skippable] says whether
 * moving on to the next song can help: a missing or unfetchable song can be passed over, but with a rejected sign-in
 * or no server every other song fails the same way.
 */
enum class OctoPlaybackProblem(
    val message: StringResource,
    val skippable: Boolean,
) {
    NO_SERVER(Res.string.octo_not_configured, skippable = false),
    SIGNED_OUT(Res.string.octo_playback_signed_out, skippable = false),
    UNREACHABLE(Res.string.octo_playback_unreachable, skippable = false),

    /** YouTube is rate-limiting the server, so every song from the web would fail the same way until it lifts. */
    RATE_LIMITED(Res.string.octo_playback_rate_limited, skippable = false),
    MISSING(Res.string.octo_playback_missing, skippable = true),
    NOT_FETCHED(Res.string.octo_playback_not_fetched, skippable = true),
    REFUSED(Res.string.octo_playback_refused, skippable = true),
    UNPLAYABLE(Res.string.octo_playback_unplayable, skippable = true),
    UNKNOWN(Res.string.playback_unable_to_play_queued_track, skippable = true),
    ;

    /** The line shown when playback moves past [song] because of this problem. */
    suspend fun skippedLine(song: SongItem): String = getString(Res.string.octo_playback_skipped, song.title, getString(message))

    companion object {
        /**
         * The problem behind [error]. A song Octo found online ([SongItem.isOnline]) that answers 404 was never
         * fetched by the server, while a library song that answers 404 is gone from the library.
         */
        fun of(
            error: Throwable?,
            song: SongItem?,
            httpStatus: Int? = error?.findPlaybackHttpStatusCode(),
            category: PlaybackFailureCategory = PlaybackFailureClassifier.fromThrowable(error),
        ): OctoPlaybackProblem {
            if (OctoSession.client == null) return NO_SERVER
            val missing = if (song?.isOnline == true) NOT_FETCHED else MISSING
            return when (httpStatus) {
                401, 407 -> {
                    SIGNED_OUT
                }

                408 -> {
                    UNREACHABLE
                }

                429 -> {
                    RATE_LIMITED
                }

                404, 410 -> {
                    missing
                }

                null -> {
                    when (category) {
                        PlaybackFailureCategory.NETWORK, PlaybackFailureCategory.TIMEOUT -> UNREACHABLE
                        PlaybackFailureCategory.RATE_LIMIT -> RATE_LIMITED
                        PlaybackFailureCategory.DECODER, PlaybackFailureCategory.RENDERER -> UNPLAYABLE
                        PlaybackFailureCategory.UNAVAILABLE -> missing
                        else -> UNKNOWN
                    }
                }

                else -> {
                    if (httpStatus >= 400) REFUSED else UNKNOWN
                }
            }
        }
    }
}
