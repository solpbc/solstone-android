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

    internal fun exportDecision(total: Long, saved: Long, seekable: Boolean, status: Int, fields: ByteArray): Int {
        loaded
        return download(total, saved, seekable, status, fields)
    }

    private external fun download(total: Long, saved: Long, seekable: Boolean, status: Int, fields: ByteArray): Int

    private external fun recognize(format: Int, bytes: ByteArray): Int
}
