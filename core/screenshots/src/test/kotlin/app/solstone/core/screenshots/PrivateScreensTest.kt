// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.screenshots

import java.time.ZoneId
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class PrivateScreensTest {
    @Test fun overlappingSecondsSurviveRestartAndTravel() {
        val dir = createTempDirectory().toFile()
        try {
            val spans = PrivateScreens(dir)
            spans.begin("a", 1987, 42, ZoneId.of("Asia/Tokyo"))
            assertTrue(spans.excludes(null, null, 2300))
            val after = PrivateScreens(dir)
            after.recover { pid, _ -> assertEquals(42, pid); 3001 }
            assertFalse(after.excludes(null, null, 999))
            assertTrue(after.excludes(null, null, 1000))
            assertTrue(after.excludes(null, null, 3999))
            assertFalse(after.excludes(null, null, 4000))
            assertTrue(after.excludes("1970:01:01 09:00:02", null, 9000))
            assertFalse(after.excludes("1970:01:01 09:00:02", "+01:00", 2000))
        } finally { dir.deleteRecursively() }
    }
}
