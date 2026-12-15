// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.rust

object PhoneRust {
    // A failed class initializer would prevent retry until process restart.
    private val loaded by lazy { System.loadLibrary("solstone_mobile") }

    fun read(format: Int, bytes: ByteArray): Int {
        loaded
        return recognize(format, bytes)
    }

    fun folderDelivery(selected: Boolean, other: Boolean, withinLimit: Boolean, detailsOnly: Boolean): Int {
        loaded
        return decideFolder(selected, other, withinLimit, detailsOnly)
    }

    private external fun decideFolder(selected: Boolean, other: Boolean, withinLimit: Boolean, detailsOnly: Boolean): Int

    fun noticeDispatch(request: ByteArray): ByteArray {
        loaded
        return nativeNoticeDispatch(request) ?: error("noticeDispatch failed")
    }

    private external fun nativeNoticeDispatch(request: ByteArray): ByteArray?

    internal fun exportDecision(total: Long, saved: Long, seekable: Boolean, status: Int, fields: ByteArray): Int {
        loaded
        return download(total, saved, seekable, status, fields)
    }

    private external fun download(total: Long, saved: Long, seekable: Boolean, status: Int, fields: ByteArray): Int

    internal fun ensureLoaded() { loaded }

    external fun proof(step: Int, http: Int, id: Int, words: ByteArray): Int
    external fun session(http: Int, item: Int, upload: Int, total: Long, reported: Long, next: Long, chunk: Long, minimum: Long): Int
    external fun receipt(offset: Long, total: Long, sent: Long, next: Long, reported: Long, complete: Int): Int
    external fun piece(size: Long, offset: Long, total: Long): Long
    external fun resume(advertised: Long, previous: Long, next: Long, total: Long, retry: Boolean): Long
    external fun grow(advertised: Long, current: Long, sent: Long, nanos: Long): Long

    private external fun recognize(format: Int, bytes: ByteArray): Int
}
