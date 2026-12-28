// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.audio

/** One synthetic AAC frame, [size] bytes with its 7-byte header. */
internal fun adtsFrame(size: Int): ByteArray = ByteArray(size).also {
    it[0] = 0xFF.toByte()
    it[1] = 0xF1.toByte()
    it[2] = ((1 shl 6) or (8 shl 2)).toByte()
    it[3] = ((1 shl 6) or (size shr 11)).toByte()
    it[4] = (size shr 3).toByte()
    it[5] = (((size and 7) shl 5) or 0x1F).toByte()
    it[6] = 0xFC.toByte()
}
