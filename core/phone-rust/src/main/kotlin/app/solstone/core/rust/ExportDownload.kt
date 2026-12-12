// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.rust

class ExportDownload(
    private val total: Long,
    private val saved: Long,
    private val seekable: Boolean,
    private val expected: String,
) {
    enum class Decision(val code: Int) {
        FRESH(1), RESUME(2), PROBE(3), RESTART(4), APPEND(5), READ_ONE(6), VERIFY(7),
        BAD_RANGE(8), BAD_VALIDATOR(9), UNSATISFIED(10), UNCONFIRMED(11), OTHER(12),
    }

    fun decision(status: Int = 0, headers: List<Pair<String, String>> = emptyList()): Decision? {
        val fields = arrayOf<String?>(expected, null, null, null)
        for ((name, value) in headers) {
            val index = when {
                name.equals("etag", true) -> 1
                name.equals("content-range", true) -> 2
                name.equals("content-length", true) -> 3
                else -> continue
            }
            if (fields[index] != null) return null
            fields[index] = value
        }
        if (fields.any { it != null && (it.length > 256 || '\u0000' in it) }) return null
        val bytes = fields.joinToString("\u0000") { if (it == null) "-" else "+$it" }.encodeToByteArray()
        val code = try {
            PhoneRust.exportDecision(total, saved, seekable, status, bytes)
        } catch (_: LinkageError) {
            return null
        } catch (_: SecurityException) {
            return null
        }
        return Decision.entries.firstOrNull { it.code == code }
    }
}
