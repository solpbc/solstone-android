// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.rust

enum class ImportProof(val code: Int) {
    FAULT(-1), OTHER(0), STAGED(1), STARTED(2), DUPLICATE(3), REVIEW(4)
}

enum class ImportStep(val code: Int) { CREATE(0), SAVE(1), START(2), INSPECT(3) }
enum class ImportId(val code: Int) { MISSING(0), NULL(1), OTHER(2), MATCHING(3), INVALID(4) }

object ImportRules {
    private inline fun <T> checked(failure: T, block: PhoneRust.() -> T): T =
        try {
            PhoneRust.ensureLoaded()
            PhoneRust.block()
        } catch (_: LinkageError) {
            failure
        }

    fun answer(step: ImportStep, http: Int, id: ImportId, status: Any?, reason: Any?, kind: Any?): ImportProof {
        val words = listOf(status, reason, kind)
        if (words.any { it != null && (it !is String || it.length > 1024 || '\u0000' in it) }) return ImportProof.OTHER
        val bytes = words.joinToString("\u0000") { it as? String ?: "" }.toByteArray()
        val code = checked(-1) { proof(step.code, http, id.code, bytes) }
        return ImportProof.entries.firstOrNull { it.code == code } ?: ImportProof.FAULT
    }

    fun open(http: Int, sameItem: Boolean, sameUpload: Boolean, total: Long, reported: Long, next: Long, chunk: Long, minimum: Long) =
        checked(-1) { session(http, if (sameItem) 1 else 0, if (sameUpload) 1 else 0, total, reported, next, chunk, minimum) } == 1

    fun accepted(offset: Long, total: Long, sent: Long, next: Long, reported: Long, complete: Boolean) =
        checked(-1) { receipt(offset, total, sent, next, reported, if (complete) 1 else 0) } == 1

    fun length(size: Long, offset: Long, total: Long) = checked(-1L) { piece(size, offset, total) }
    fun resumed(advertised: Long, previous: Long, next: Long, total: Long, retry: Boolean) =
        checked(-1L) { resume(advertised, previous, next, total, retry) }
    fun growth(advertised: Long, current: Long, sent: Long, nanos: Long) =
        checked(-1L) { grow(advertised, current, sent, nanos) }
}
