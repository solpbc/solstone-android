// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

/**
 * Compares two strings over their UTF-16 code units without early exit on mismatches,
 * avoiding lossy UTF-8 replacement of unpaired surrogates.
 */
fun constantTimeEquals(a: String, b: String): Boolean {
    val maxLen = maxOf(a.length, b.length)
    var diff = a.length xor b.length
    for (i in 0 until maxLen) {
        val x = if (i < a.length) a[i].code else 0
        val y = if (i < b.length) b[i].code else 0
        diff = diff or (x xor y)
    }
    return diff == 0
}
