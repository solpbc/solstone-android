// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.time.ZoneId
import kotlin.math.roundToInt

/**
 * Pure-JVM lookup mapping an IANA timezone ID to its static tzdb representative coordinate
 * for the watch sun arc (either decimal degrees `[lat, lon]` or hundredths of a degree
 * `[lat100, lon100]`).
 *
 * Uses zero location APIs and zero permissions; consults only the bundled `sun-zone-points.json`
 * classpath resource shared across watch and phone modules.
 */
object SunZonePointLookup {
    private val entryPattern = Regex(""""([^"]+)"\s*:\s*\[\s*(-?[0-9]+(?:\.[0-9]+)?)\s*,\s*(-?[0-9]+(?:\.[0-9]+)?)\s*]""")

    private val table: Map<String, DoubleArray> by lazy {
        val stream = SunZonePointLookup::class.java.getResourceAsStream("/sun-zone-points.json")
            ?: return@lazy emptyMap()
        val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        val map = HashMap<String, DoubleArray>(512)
        for (match in entryPattern.findAll(text)) {
            val zone = match.groupValues[1]
            val lat = match.groupValues[2].toDoubleOrNull() ?: continue
            val lon = match.groupValues[3].toDoubleOrNull() ?: continue
            if (lat in -90.0..90.0 && lon in -180.0..180.0) {
                map[zone] = doubleArrayOf(lat, lon)
            }
        }
        map
    }

    fun lookupLatLon(zoneId: String?): DoubleArray? {
        if (zoneId.isNullOrBlank()) return null
        return table[zoneId]?.copyOf()
    }

    fun lookupLatLon100(zoneId: String?): IntArray? {
        val point = lookupLatLon(zoneId) ?: return null
        val lat100 = (point[0] * 100.0).roundToInt()
        val lon100 = (point[1] * 100.0).roundToInt()
        if (lat100 !in -9000..9000 || lon100 !in -18000..18000) return null
        return intArrayOf(lat100, lon100)
    }

    fun systemDefaultLatLon100(): IntArray? =
        runCatching { lookupLatLon100(ZoneId.systemDefault().id) }.getOrNull()
}
