// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.PlHttpClient

interface GlowWorkerHost {
    fun pendingGlows(): Int
    fun glowsHeldForJournal(): Boolean
    fun deliverGlow(client: PlHttpClient, fingerprint: String, current: () -> Boolean): GlowResult
}
