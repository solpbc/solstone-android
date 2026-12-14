// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.model

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PrimarySegmentSourceTest {
    @Test
    fun resolvesSinglePrimaryOriginByPrecedence() {
        assertEquals("screen", PrimarySegmentSource.resolve(listOf("location", "camera", "audio", "screen")))
        assertEquals("audio", PrimarySegmentSource.resolve(listOf("location", "camera", "audio")))
        assertEquals("camera", PrimarySegmentSource.resolve(listOf("location", "camera")))
        assertEquals("location", PrimarySegmentSource.resolve(listOf("location")))
        assertEquals("watch-audio", PrimarySegmentSource.resolve(listOf("watch-audio")))
        assertNull(PrimarySegmentSource.resolve(emptyList()))
    }
}
