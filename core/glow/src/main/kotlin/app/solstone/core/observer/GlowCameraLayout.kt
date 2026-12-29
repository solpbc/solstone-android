// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

/** An unavailable choice is distinct from the owner turning capture off. */
fun glowCameraSelection(preference: String?, available: Set<String>, concurrent: Boolean): String? =
    when (val wanted = preference ?: "front") {
        "front", "rear" -> wanted.takeIf { it in available }
        "both" -> wanted.takeIf { concurrent && "front" in available && "rear" in available }
        "off" -> "off"
        else -> null
    }

/** A guide can narrow the first opening, never authorize a different lens. */
fun glowCameraLayout(
    preference: String?,
    available: Set<String>,
    concurrent: Boolean,
    disclosed: String? = null,
): String = glowCameraSelection(preference, available, concurrent)
    ?.takeIf { disclosed == null || it == disclosed } ?: "off"

/** Only an explicit tap can choose the sole remaining lens. No lens means no settings write. */
fun glowReopenLens(last: String, available: Set<String>): String? =
    available.singleOrNull() ?: last.takeIf { it in available }
