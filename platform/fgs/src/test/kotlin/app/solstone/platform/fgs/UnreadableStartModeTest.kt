// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.fgs

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class UnreadableStartModeTest {
    @Test
    fun api34AndAboveUsesShortServiceAndBelow34UsesUntypedMask() {
        assertEquals(UnreadableStartForegroundMode.UNTYPED, unreadableStartForegroundMode(26))
        assertEquals(UnreadableStartForegroundMode.UNTYPED, unreadableStartForegroundMode(33))
        assertEquals(UnreadableStartForegroundMode.SHORT_SERVICE, unreadableStartForegroundMode(34))
        assertEquals(UnreadableStartForegroundMode.SHORT_SERVICE, unreadableStartForegroundMode(36))
    }

    @Test
    fun captureWishReadKeepsUnreadableDistinctFromReadableEmpty() {
        val empty: CaptureWishRead = CaptureWishRead.Readable(emptySet())
        val unreadable: CaptureWishRead = CaptureWishRead.Unreadable
        assertNotEquals(empty, unreadable)
    }
}
