// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.model

/**
 * Resolves a single owner-recognized primary origin source for one sealed segment from its
 * constituent `segment_file.source_id` values.
 *
 * Precedence for multi-source `MAIN_STREAM` segments: `screen` > `audio` > `camera` > `location`.
 * Single-source streams (watch, calendar, obsidian, screenshots, etc.) return their own source ID.
 */
object PrimarySegmentSource {
    private val MAIN_PRECEDENCE = listOf("screen", "audio", "camera", "location")

    fun resolve(sourceIds: Collection<String>): String? {
        if (sourceIds.isEmpty()) return null
        val present = sourceIds.filterTo(LinkedHashSet()) { it.isNotBlank() }
        if (present.isEmpty()) return null
        for (preferred in MAIN_PRECEDENCE) {
            if (preferred in present) return preferred
        }
        return present.minOrNull()
    }
}
