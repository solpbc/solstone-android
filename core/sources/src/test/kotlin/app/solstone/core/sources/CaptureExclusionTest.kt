// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.sources

import kotlin.test.*

class CaptureExclusionTest {
    @Test fun awaitActualReleaseAndRefuseLateStarts() {
        val gate = CaptureExclusion()
        val old = assertNotNull(gate.ordinary())
        assertNull(gate.reserve(1))
        old.close()
        val held = assertNotNull(gate.reserve(10))
        assertNull(gate.ordinary())
        assertNull(gate.reserve(10))
        old.close()
        assertNull(gate.ordinary())
        held.close()
        assertNotNull(gate.ordinary()).close()
    }
}
