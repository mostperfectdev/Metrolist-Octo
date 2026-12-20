/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.deviceconnect

/**
 * Metrolist Octo moves music between the person's phones and computers with Octo Connect, through their Octo server,
 * so Device Connect's own pairing over the local network is not offered: its settings page, the paired devices in the
 * device picker and its network side stay off. The code stays so upstream changes keep merging, and Music Assistant
 * speakers and Octo devices still use Device Connect's playback engine.
 */
const val DEVICE_PAIRING_OFFERED = false
