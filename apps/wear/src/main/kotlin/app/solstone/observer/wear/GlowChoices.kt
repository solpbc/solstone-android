// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context

/**
 * How the next glow opens: the scene picked on the phone, and the mode the owner last chose here.
 * Kept apart from the glow words, which are cleared when the phone's journal changes.
 */
internal class GlowChoices(context: Context) {
    private val prefs = context.getSharedPreferences("glow-choices", Context.MODE_PRIVATE)

    val garden: Boolean get() = prefs.getString("scene", null) == "garden"

    /** Only a mode the owner chose. A missing microphone also opens the notes, and isn't a choice. */
    var tapping: Boolean
        get() = prefs.getBoolean("tapping", false)
        set(value) = prefs.edit().putBoolean("tapping", value).apply()

    fun scenePicked(name: String) {
        if (name == "stars" || name == "garden") prefs.edit().putString("scene", name).apply()
    }
}
