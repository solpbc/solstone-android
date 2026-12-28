// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class SunZonePointLookupTest {
    @Test
    fun loadsCanonicalZonesFromClasspathResourceAndReturnsDefensiveCopies() {
        val denver = assertNotNull(SunZonePointLookup.lookupLatLon("America/Denver"))
        assertContentEquals(doubleArrayOf(39.74, -104.98), denver)
        // Mutating the returned array must not poison subsequent lookups.
        denver[0] = 0.0
        denver[1] = 0.0
        assertContentEquals(doubleArrayOf(39.74, -104.98), SunZonePointLookup.lookupLatLon("America/Denver"))

        val tokyo = assertNotNull(SunZonePointLookup.lookupLatLon("Asia/Tokyo"))
        assertContentEquals(doubleArrayOf(35.65, 139.74), tokyo)

        val london = assertNotNull(SunZonePointLookup.lookupLatLon("Europe/London"))
        assertContentEquals(doubleArrayOf(51.51, -0.13), london)

        val denver100 = assertNotNull(SunZonePointLookup.lookupLatLon100("America/Denver"))
        assertContentEquals(intArrayOf(3974, -10498), denver100)
        denver100[0] = 0
        assertContentEquals(intArrayOf(3974, -10498), SunZonePointLookup.lookupLatLon100("America/Denver"))

        assertNull(SunZonePointLookup.lookupLatLon("Etc/Unknown"))
        assertNull(SunZonePointLookup.lookupLatLon(""))
        assertNull(SunZonePointLookup.lookupLatLon(null))
        assertNull(SunZonePointLookup.lookupLatLon100("Etc/Unknown"))
    }
}
