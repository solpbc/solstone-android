// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

/** Never substitute another lens for the one the owner was shown. */
fun glowCameraLayout(preference: String?, available: Set<String>, concurrent: Boolean): String =
    when (val wanted = preference ?: "front") {
        "front", "rear" -> if (wanted in available) wanted else "off"
        "both" -> if (concurrent && "front" in available && "rear" in available) "both" else "off"
        else -> "off"
    }
