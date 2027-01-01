// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.PlHttpClient

interface GlowWorkerHost {
    fun pendingGlows(): Int
    fun glowsHeldForJournal(): Boolean

    /** Glows wait here that [pendingGlows] leaves out, because the journal isn't known to take any. */
    fun holdsBackGlows(): Boolean

    /** A glow was refused by the paired journal and still sits here until removed. */
    fun hasRefusedGlows(): Boolean

    /** [onTakenIn] runs each time the journal has a whole glow, once it is done with here. */
    fun deliverGlow(
        client: PlHttpClient,
        fingerprint: String,
        onTakenIn: () -> Unit,
        current: () -> Boolean,
    ): GlowResult
}
