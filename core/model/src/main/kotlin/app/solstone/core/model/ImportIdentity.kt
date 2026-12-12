// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.model

/** Strict ASCII `YYYYMMDD_HHMMSS` check (never accepts non-ASCII digits). */
fun isValidImportId(raw: String?): Boolean {
    if (raw == null || raw.length != 15 || raw[8] != '_') return false
    for (i in 0 until 15) {
        if (i == 8) continue
        if (raw[i] !in '0'..'9') return false
    }
    return true
}

// The journal can resolve START from the path's parent instead of the supplied timestamp.
fun matchesStagedPath(path: String, timestamp: String): Boolean {
    if (path.isBlank() || !isValidImportId(timestamp)) return false
    // A backslash can also be a literal character in a Unix filename.
    fun agrees(components: List<String>): Boolean {
        val parts = components.filter { it.isNotEmpty() && it != "." }
        if (".." in parts) return false
        val parent = parts.getOrNull(parts.size - 2)
        return "imports" !in parts || !isValidImportId(parent) || parent == timestamp
    }
    val trimmed = path.trim()
    return agrees(trimmed.split('/')) && ('\\' !in trimmed || agrees(trimmed.split('/', '\\')))
}
