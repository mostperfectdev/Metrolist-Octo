/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.octo

import kotlin.math.roundToLong

/** The kind of the main lyrics in an OpenSubsonic answer; translation and pronunciation entries are skipped. */
private const val MAIN_LYRICS = "main"

data class OctoLyricsText(
    val text: String,
    val synced: Boolean,
)

/**
 * Picks the song's main lyrics from an OpenSubsonic getLyricsBySongId answer, preferring synced ones, and writes
 * them as LRC (synced) or plain text. The server's offset follows the LRC tag: above zero, lines come sooner.
 */
fun List<OctoStructuredLyrics>.toLyricsText(): OctoLyricsText? {
    val main = filter { (it.kind ?: MAIN_LYRICS) == MAIN_LYRICS && it.line.any { line -> line.value.isNotBlank() } }
    val chosen = main.firstOrNull { it.synced && it.line.all { line -> line.start != null } } ?: main.firstOrNull() ?: return null
    if (!chosen.synced || chosen.line.any { it.start == null }) {
        return OctoLyricsText(chosen.line.joinToString("\n") { it.value }, synced = false)
    }
    val offset = chosen.offset.roundToLong()
    val text =
        chosen.line.joinToString("\n") { line ->
            "[${lrcTimestamp(((line.start ?: 0L) - offset).coerceAtLeast(0L))}]${line.value}"
        }
    return OctoLyricsText(text, synced = true)
}

private fun lrcTimestamp(ms: Long): String {
    val minutes = ms / 60_000
    val seconds = (ms % 60_000) / 1000
    val hundredths = (ms % 1000) / 10
    return "${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}.${hundredths.toString().padStart(2, '0')}"
}
