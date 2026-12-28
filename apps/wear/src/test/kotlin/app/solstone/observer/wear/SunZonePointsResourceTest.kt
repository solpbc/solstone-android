// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import app.solstone.core.watch.courier.SunZonePointLookup
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SunZonePointsResourceTest {
    @Test
    fun wearClasspathResourceResolvesSunZoneCoordinatesForSunMath() {
        val denver = assertNotNull(SunZonePointLookup.lookupLatLon("America/Denver"))
        assertContentEquals(doubleArrayOf(39.74, -104.98), denver)

        val summerNoon = ZonedDateTime.of(2026, 6, 21, 12, 0, 0, 0, ZoneId.of("America/Denver"))
        val pair = SunMath.solarPair(summerNoon, denver[0], denver[1])
        // Summer solstice in Denver has sunrise well before 6:30 (390) and sunset well after 19:30 (1170).
        assertNotEquals(Pair(390.0, 1170.0), pair)
        assertTrue(pair.first in 300.0..380.0, "expected Denver June sunrise near 05:30, got ${pair.first}")
        assertTrue(pair.second in 1200.0..1260.0, "expected Denver June sunset near 20:30, got ${pair.second}")
    }
}
