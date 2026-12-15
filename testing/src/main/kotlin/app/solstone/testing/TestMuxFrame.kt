// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.testing

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

const val FLAG_OPEN = 0x01
const val FLAG_DATA = 0x02
const val FLAG_CLOSE = 0x04
const val FLAG_RESET = 0x08
const val FLAG_WINDOW = 0x10
const val FLAG_PING = 0x20
const val FLAG_PONG = 0x40
const val FLAG_RESERVED = 0x80

const val INITIAL_SEND_WINDOW = 1024 * 1024
const val MAX_DATA_CHUNK_BYTES = 64 * 1024

class Frame(
    val streamId: Int,
    val flags: Int,
    val payload: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Frame) return false
        return streamId == other.streamId &&
            flags == other.flags &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = streamId
        result = 31 * result + flags
        result = 31 * result + payload.contentHashCode()
        return result
    }

    override fun toString(): String =
        "Frame(streamId=$streamId, flags=$flags, payload=${payload.contentToString()})"
}

data class DecodedFrame(val frame: Frame, val bytesConsumed: Int)

fun encodeFrame(streamId: Int, flags: Int, payload: ByteArray): ByteArray {
    if (payload.size > 0xffffff) {
        throw IllegalArgumentException("PL frame payload too large: ${payload.size}")
    }
    val out = ByteArray(8 + payload.size)
    out[0] = ((streamId shr 24) and 0xff).toByte()
    out[1] = ((streamId shr 16) and 0xff).toByte()
    out[2] = ((streamId shr 8) and 0xff).toByte()
    out[3] = (streamId and 0xff).toByte()
    out[4] = flags.toByte()
    out[5] = ((payload.size shr 16) and 0xff).toByte()
    out[6] = ((payload.size shr 8) and 0xff).toByte()
    out[7] = (payload.size and 0xff).toByte()
    payload.copyInto(out, 8)
    return out
}

fun encodeWindowCredit(n: Int): ByteArray = byteArrayOf(
    ((n shr 24) and 0xff).toByte(),
    ((n shr 16) and 0xff).toByte(),
    ((n shr 8) and 0xff).toByte(),
    (n and 0xff).toByte(),
)

fun decodeWindowCredit(payload: ByteArray): Long {
    require(payload.size == 4) { "invalid window payload length: ${payload.size}" }
    return ((payload[0].toLong() and 0xff) shl 24) or
        ((payload[1].toLong() and 0xff) shl 16) or
        ((payload[2].toLong() and 0xff) shl 8) or
        (payload[3].toLong() and 0xff)
}

fun decodeFrame(buf: ByteArray, offset: Int = 0): DecodedFrame {
    if (offset < 0 || buf.size - offset < 8) {
        throw IllegalArgumentException("socket closed while reading frame")
    }
    val streamId = ((buf[offset].toInt() and 0xff) shl 24) or
        ((buf[offset + 1].toInt() and 0xff) shl 16) or
        ((buf[offset + 2].toInt() and 0xff) shl 8) or
        (buf[offset + 3].toInt() and 0xff)
    val flags = buf[offset + 4].toInt() and 0xff
    val length = ((buf[offset + 5].toInt() and 0xff) shl 16) or
        ((buf[offset + 6].toInt() and 0xff) shl 8) or
        (buf[offset + 7].toInt() and 0xff)
    if (buf.size - offset < 8 + length) {
        throw IllegalArgumentException("socket closed while reading frame")
    }
    return DecodedFrame(
        Frame(streamId, flags, buf.copyOfRange(offset + 8, offset + 8 + length)),
        8 + length,
    )
}

fun readRawMuxFrame(input: InputStream): Frame? {
    val header = ByteArray(8)
    var off = 0
    while (off < 8) {
        val n = input.read(header, off, 8 - off)
        if (n < 0) return if (off == 0) null else throw EOFException("truncated mux header")
        off += n
    }
    val streamId = ((header[0].toInt() and 0xff) shl 24) or
        ((header[1].toInt() and 0xff) shl 16) or
        ((header[2].toInt() and 0xff) shl 8) or
        (header[3].toInt() and 0xff)
    val flags = header[4].toInt() and 0xff
    val length = ((header[5].toInt() and 0xff) shl 16) or
        ((header[6].toInt() and 0xff) shl 8) or
        (header[7].toInt() and 0xff)
    val payload = ByteArray(length)
    var pOff = 0
    while (pOff < length) {
        val n = input.read(payload, pOff, length - pOff)
        if (n < 0) throw EOFException("truncated mux payload")
        pOff += n
    }
    return Frame(streamId, flags, payload)
}

/**
 * Reads the next non-control mux frame, answering any stream-0 [FLAG_PING] with [FLAG_PONG]
 * so synthetic test servers satisfy the shared Rust session's eager connect verdict probe.
 */
fun readNextStreamFrame(input: InputStream, output: OutputStream): Frame? {
    while (true) {
        val frame = readRawMuxFrame(input) ?: return null
        if (frame.streamId == 0 && frame.flags == FLAG_PING) {
            output.write(encodeFrame(0, FLAG_PONG, frame.payload))
            output.flush()
            continue
        }
        return frame
    }
}

fun indexOf(haystack: ByteArray, needle: ByteArray, start: Int = 0): Int {
    var i = maxOf(0, start)
    while (i <= haystack.size - needle.size) {
        var matched = true
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) {
                matched = false
                break
            }
        }
        if (matched) return i
        i += 1
    }
    return -1
}
