// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import kotlin.math.exp
import kotlin.math.log10

/** Peak RMS since the last scene update. Never changes stored samples. */
class GlowMeter {
    private var peak = 0.0

    @Synchronized fun accept(rms: Double) {
        if (rms.isFinite()) peak = maxOf(peak, rms)
    }

    @Synchronized fun take(sensitivity: Float): Float {
        val sample = peak
        peak = 0.0
        if (sample <= 0.0) return 0f
        val signal = maxOf(0.0, (20 * log10(sample * sensitivity) + 56) / 38)
        return if (signal <= .65) signal.toFloat()
            else (1 - .35 * exp(-(signal - .65) / .35)).toFloat()
    }
}
