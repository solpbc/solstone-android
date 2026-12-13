// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GlowGuideTest {
    @Test
    fun settingsPreviewNeverAcknowledgesOrOpens() {
        GlowGuide.Preview.accept({ error("preview consumed first use") }) { error("preview opened capture") }
    }

    @Test
    fun acknowledgmentBelongsToOneConfirmedPairing() {
        var starts = 0
        var saved: String? = null
        assertFalse(guidedFor(null, saved))
        GlowGuide.FirstUse.accept({ saved = "a"; true }) { starts++ }
        assertTrue(guidedFor("a", saved))
        assertFalse(guidedFor("b", saved))
        assertFalse(guidedFor(null, saved))
        GlowGuide.FirstUse.accept({ false }) { starts++ }
        assertEquals(1, starts)
    }
}
