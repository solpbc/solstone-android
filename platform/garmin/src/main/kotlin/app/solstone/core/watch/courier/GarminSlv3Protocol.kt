// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Wire-compatible Kotlin codec for the solstone Garmin watch app (`SLV3` audio slabs and
 * `SLVS` local link-status frames). Matches `solstone-garmin/source/VoiceProtocol.mc` byte-for-byte.
 */
object GarminSlv3Protocol {
    const val SOLSTONE_GARMIN_APP_ID = "c7b3e841-9d2a-4f6b-a108-6e4c2b9f3d12"
    const val SOLSTONE_GARMIN_APP_ID_HEX = "c7b3e8419d2a4f6ba1086e4c2b9f3d12"
    const val COMPANION_LINK_URL = "https://go.solstone.app/garmin"

    const val PROTO_VERSION = 1
    const val HDR_SIZE = 28
    const val STATUS_SIZE = 24

    const val FILE_NAME_GARMIN_AUDIO = "audio.ogg"
    const val MEDIA_TYPE_GARMIN_AUDIO = "audio/ogg"

    const val FLAG_SEG_START = 1
    const val FLAG_SEG_END = 2
    const val FLAG_ACK_REQ = 4
    const val FLAG_MORE_PENDING = 8
    const val FLAG_BG_ORIGIN = 16
    const val FLAG_SEG_PARTIAL = 32
    const val VOLATILE_FLAGS_MASK = FLAG_ACK_REQ or FLAG_MORE_PENDING or FLAG_BG_ORIGIN
    const val CANONICAL_FLAGS_KEEP_MASK = 0xFF xor VOLATILE_FLAGS_MASK
    const val RING_CAPACITY_SLABS = 960

    // Header byte 23 says how a slab was made. It never changes, however often the slab is sent.
    const val MADE_BEFORE_MARKS = 0 // by a watch app that can't say which slabs are confirmed
    const val MADE_WITH_OTHERS_WAITING = 1
    const val MADE_WITH_NOTHING_WAITING = 2

    const val END_NONE = 0
    const val END_USER_STOP = 1
    const val END_STORAGE_FULL = 2
    const val END_MIC_DENIED = 3
    const val END_MIC_ERROR = 4
    const val END_UNEXPECTED = 5

    const val BG_DOORBELL_DELAY_MS = 2_500L

    private val DAY_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd")
    private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HHmmss")

    fun matchesSolstoneAppId(appId: String?): Boolean {
        if (appId.isNullOrBlank()) return false
        return appId.trim().replace("-", "").lowercase() == SOLSTONE_GARMIN_APP_ID_HEX
    }

    fun fastTag16(bytes: ByteArray, offset: Int, len: Int): Int {
        var h = len and 0xFFFF
        if (len > 0) {
            val samples = if (len < 16) len else 16
            for (k in 0 until samples) {
                val idx = if (samples == 1) 0 else ((k * (len - 1)) / (samples - 1))
                val b = bytes[offset + idx].toInt() and 0xFF
                h = ((h * 33) + b + k) and 0xFFFF
            }
        }
        return h
    }

    fun isSlv3(raw: ByteArray): Boolean =
        raw.size >= HDR_SIZE &&
            raw[0] == 0x53.toByte() &&
            raw[1] == 0x4C.toByte() &&
            raw[2] == 0x56.toByte() &&
            raw[3] == 0x33.toByte()

    fun isSlvs(raw: ByteArray): Boolean =
        raw.size >= STATUS_SIZE &&
            raw[0] == 0x53.toByte() &&
            raw[1] == 0x4C.toByte() &&
            raw[2] == 0x56.toByte() &&
            raw[3] == 0x53.toByte()

    /**
     * Extracts raw bytes from Garmin Android Companion SDK 2.4.0's deserialized message list.
     * Note: Garmin SDK 2.4.0 deserializes Monkey C `ByteArray` into `ArrayList<Byte>` (`List<Number>`),
     * not `kotlin.ByteArray`. Handle both cleanly.
     */
    fun extractBinaryPayload(messageData: List<Any?>?): ByteArray? {
        if (messageData.isNullOrEmpty()) return null
        val first = messageData[0] ?: return null
        if (first is ByteArray) return first
        if (first is List<*>) {
            val out = ByteArray(first.size)
            for (i in first.indices) {
                val elem = first[i] as? Number ?: return null
                out[i] = elem.toByte()
            }
            return out
        }
        return null
    }

    data class Slv3Slab(
        val protoVer: Int,
        val flags: Int,
        val segId: Int,
        val seq: Long,
        val segEpochSec: Long,
        val tzOffsetMin: Int,
        val relMs: Long,
        val rateKhz: Int,
        val payloadLen: Int,
        val wireTag16: Int,
        val tagOk: Boolean,
        val payload: ByteArray,
        val madeWith: Int = MADE_BEFORE_MARKS,
    ) {
        /** The watch says that every slab before this one is confirmed, so it will never send them again. */
        val isFirstUnconfirmed: Boolean get() = (isMorePending && !isAckReq) || madeWith == MADE_WITH_NOTHING_WAITING
        val isSegStart: Boolean get() = (flags and FLAG_SEG_START) != 0
        val isSegEnd: Boolean get() = (flags and FLAG_SEG_END) != 0
        val isAckReq: Boolean get() = (flags and FLAG_ACK_REQ) != 0
        val isMorePending: Boolean get() = (flags and FLAG_MORE_PENDING) != 0
        val isBgOrigin: Boolean get() = (flags and FLAG_BG_ORIGIN) != 0
        val isSegPartial: Boolean get() = (flags and FLAG_SEG_PARTIAL) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Slv3Slab) return false
            return protoVer == other.protoVer && flags == other.flags && segId == other.segId &&
                seq == other.seq && segEpochSec == other.segEpochSec && tzOffsetMin == other.tzOffsetMin &&
                relMs == other.relMs && rateKhz == other.rateKhz && payloadLen == other.payloadLen &&
                wireTag16 == other.wireTag16 && tagOk == other.tagOk && payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var r = protoVer
            r = 31 * r + flags
            r = 31 * r + segId
            r = 31 * r + seq.hashCode()
            r = 31 * r + segEpochSec.hashCode()
            r = 31 * r + tzOffsetMin
            r = 31 * r + relMs.hashCode()
            r = 31 * r + payload.contentHashCode()
            return r
        }
    }

    data class SlvsStatus(
        val protoVer: Int,
        val batPct: Int,
        val segId: Int,
        val freeKb: Int,
        val writeMaxMs: Int,
        val droppedChunks: Int,
        val bgWakeCount: Int,
        val resetCount: Int,
        val txErrs: Int,
        val pendingSlabs: Int,
        val statusFlags: Int,
        val lastEndReason: Int,
    ) {
        val charging: Boolean get() = (statusFlags and 1) != 0
        val stalled: Boolean get() = (statusFlags and 2) != 0
        val storageFull: Boolean get() = (statusFlags and 4) != 0
        val liveAudio: Boolean get() = (statusFlags and 8) != 0
        val interrupted: Boolean get() = (statusFlags and 16) != 0
    }

    data class WatchSegmentClock(
        val day: String,
        val segment: String,
        val startEpochMs: Long,
        val endEpochMs: Long,
        val zoneId: String,
        val utcOffsetSeconds: Int,
    )

    internal val parseSlv3CallsForTest = java.util.concurrent.atomic.AtomicLong(0L)

    fun parseSlv3(raw: ByteArray): Slv3Slab? {
        parseSlv3CallsForTest.incrementAndGet()
        if (!isSlv3(raw)) return null
        val bb = ByteBuffer.wrap(raw, 0, HDR_SIZE).order(ByteOrder.BIG_ENDIAN)
        bb.int // magic "SLV3"
        val protoVer = bb.get().toInt() and 0xFF
        val flags = bb.get().toInt() and 0xFF
        val segId = bb.short.toInt() and 0xFFFF
        val seq = bb.int.toLong() and 0xFFFFFFFFL
        val segEpochSec = bb.int.toLong() and 0xFFFFFFFFL
        val tzOffsetMin = bb.short.toInt() // signed int16
        val relMs = bb.int.toLong() and 0xFFFFFFFFL
        val rateKhz = bb.get().toInt() and 0xFF
        val madeWith = bb.get().toInt() and 0xFF
        val payloadLen = bb.short.toInt() and 0xFFFF
        val wireTag16 = bb.short.toInt() and 0xFFFF
        val actualPayloadLen = raw.size - HDR_SIZE
        val lenOk = (payloadLen == actualPayloadLen)
        val computedTag = if (lenOk && actualPayloadLen >= 0) fastTag16(raw, HDR_SIZE, actualPayloadLen) else -1
        val payload = if (lenOk && actualPayloadLen > 0) raw.copyOfRange(HDR_SIZE, raw.size) else ByteArray(0)
        return Slv3Slab(
            protoVer = protoVer,
            flags = flags,
            segId = segId,
            seq = seq,
            segEpochSec = segEpochSec,
            tzOffsetMin = tzOffsetMin,
            relMs = relMs,
            rateKhz = rateKhz,
            payloadLen = payloadLen,
            wireTag16 = wireTag16,
            tagOk = lenOk && (wireTag16 == computedTag),
            payload = payload,
            madeWith = madeWith,
        )
    }

    fun encodeSlv3(
        flags: Int,
        segId: Int,
        seq: Long,
        segEpochSec: Long,
        tzOffsetMin: Int,
        relMs: Long,
        payload: ByteArray,
        protoVer: Int = PROTO_VERSION,
        rateKhz: Int = 16,
        madeWith: Int = MADE_BEFORE_MARKS,
    ): ByteArray {
        val out = ByteArray(HDR_SIZE + payload.size)
        val bb = ByteBuffer.wrap(out, 0, HDR_SIZE).order(ByteOrder.BIG_ENDIAN)
        bb.put(0x53.toByte()).put(0x4C.toByte()).put(0x56.toByte()).put(0x33.toByte())
        bb.put((protoVer and 0xFF).toByte())
        bb.put((flags and 0xFF).toByte())
        bb.putShort((segId and 0xFFFF).toShort())
        bb.putInt(seq.toInt())
        bb.putInt(segEpochSec.toInt())
        bb.putShort(tzOffsetMin.toShort())
        bb.putInt(relMs.toInt())
        bb.put((rateKhz and 0xFF).toByte())
        bb.put(madeWith.toByte())
        bb.putShort((payload.size and 0xFFFF).toShort())
        bb.putShort((fastTag16(payload, 0, payload.size) and 0xFFFF).toShort())
        System.arraycopy(payload, 0, out, HDR_SIZE, payload.size)
        return out
    }

    fun parseSlvs(raw: ByteArray): SlvsStatus? {
        if (!isSlvs(raw)) return null
        val bb = ByteBuffer.wrap(raw, 0, STATUS_SIZE).order(ByteOrder.BIG_ENDIAN)
        bb.int // magic "SLVS"
        val protoVer = bb.get().toInt() and 0xFF
        val batPct = bb.get().toInt() and 0xFF
        val segId = bb.short.toInt() and 0xFFFF
        val freeKb = bb.short.toInt() and 0xFFFF
        val writeMaxMs = bb.short.toInt() and 0xFFFF
        val droppedChunks = bb.short.toInt() and 0xFFFF
        val bgWakeCount = bb.short.toInt() and 0xFFFF
        val resetCount = bb.short.toInt() and 0xFFFF
        val txErrs = bb.short.toInt() and 0xFFFF
        val pendingSlabs = bb.short.toInt() and 0xFFFF
        val statusFlags = bb.get().toInt() and 0xFF
        val lastEndReason = bb.get().toInt() and 0xFF
        return SlvsStatus(
            protoVer = protoVer,
            batPct = batPct,
            segId = segId,
            freeKb = freeKb,
            writeMaxMs = writeMaxMs,
            droppedChunks = droppedChunks,
            bgWakeCount = bgWakeCount,
            resetCount = resetCount,
            txErrs = txErrs,
            pendingSlabs = pendingSlabs,
            statusFlags = statusFlags,
            lastEndReason = lastEndReason,
        )
    }

    /**
     * Compares two raw SLV3 slabs canonically, ignoring only the volatile header flag bits (`0x1C`)
     * that the watch may OR in memory on retransmission (`FLAG_ACK_REQ`, `FLAG_MORE_PENDING`, `FLAG_BG_ORIGIN`).
     */
    fun slabsCanonicallyEqual(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size || a.size < HDR_SIZE) return false
        for (i in 0 until 5) {
            if (a[i] != b[i]) return false
        }
        val fa = a[5].toInt() and CANONICAL_FLAGS_KEEP_MASK
        val fb = b[5].toInt() and CANONICAL_FLAGS_KEEP_MASK
        if (fa != fb) return false
        for (i in 6 until a.size) {
            if (a[i] != b[i]) return false
        }
        return true
    }

    /** Computes a lowercase 64-hex SHA-256 over canonical SLV3 slab bytes (header byte 5 masked with `0xE3`). */
    fun canonicalSlabSha256(raw: ByteArray): String {
        if (raw.size < HDR_SIZE) return sha256Hex(raw)
        val md = MessageDigest.getInstance("SHA-256")
        md.update(raw, 0, 5)
        md.update((raw[5].toInt() and CANONICAL_FLAGS_KEEP_MASK).toByte())
        md.update(raw, 6, raw.size - 6)
        return toHexLower(md.digest())
    }

    /** Computes a lowercase 64-hex SHA-256 over raw bytes. */
    fun sha256Hex(bytes: ByteArray): String =
        toHexLower(MessageDigest.getInstance("SHA-256").digest(bytes))

    /**
     * Deterministic bundle identifier for a Garmin watch segment. Pass [audioSha256] only when
     * disambiguating a reused-ID payload conflict.
     */
    fun deterministicBundleId(
        deviceId: Long,
        segEpochSec: Long,
        segId: Int,
        audioSha256: String? = null,
    ): String {
        val base = "garmin-$deviceId-$segEpochSec-$segId"
        return if (audioSha256 != null) {
            "$base-sha-${audioSha256.lowercase()}"
        } else {
            base
        }
    }

    private fun toHexLower(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = digits[v ushr 4]
            chars[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(chars)
    }

    fun buildAckPayload(ackSeq: Long, tzPointLatLon100: IntArray? = null): Map<String, Any> {
        val out = LinkedHashMap<String, Any>(3)
        out["a"] = ackSeq.toInt()
        out["v"] = PROTO_VERSION
        if (tzPointLatLon100 != null && tzPointLatLon100.size == 2) {
            out["z"] = listOf(tzPointLatLon100[0], tzPointLatLon100[1])
        }
        return out
    }

    /**
     * Stamps journal `day` (`YYYYMMDD`) and `segment` (`HHMMSS_LEN`) strictly from the watch's
     * recording clock and local UTC offset (never phone receipt time or phone timezone).
     *
     * Resolves an IANA `zoneId` accepted by `ObserverIngestClient` (`ZoneId.getAvailableZoneIds()`)
     * when possible: uses `referenceZoneId` if its offset at `segEpochSec` equals the watch's
     * offset, otherwise falls back to the POSIX-inverted `Etc/GMT±H` zone for whole-hour offsets
     * (and `zoneOffset.id` for non-hour offsets, always carrying exact `utcOffsetSeconds`).
     */
    fun watchLocalSegmentClock(
        segEpochSec: Long,
        tzOffsetMin: Int,
        durationSec: Int,
        referenceZoneId: ZoneId = ZoneId.systemDefault(),
    ): WatchSegmentClock {
        val clampedOffsetMin = tzOffsetMin.coerceIn(-12 * 60, 14 * 60)
        val offsetSeconds = clampedOffsetMin * 60
        val zoneOffset = ZoneOffset.ofTotalSeconds(offsetSeconds)
        val startInstant = Instant.ofEpochSecond(segEpochSec)
        val localStart = startInstant.atOffset(zoneOffset)
        val dur = durationSec.coerceIn(1, 3600)
        val day = DAY_FMT.format(localStart.toLocalDate())
        val hhmmss = TIME_FMT.format(localStart)
        val startMs = segEpochSec * 1000L
        val availableZones = ZoneId.getAvailableZoneIds()
        val resolvedZoneId = when {
            referenceZoneId.id in availableZones &&
                referenceZoneId.rules.getOffset(startInstant).totalSeconds == offsetSeconds -> referenceZoneId.id
            offsetSeconds == 0 -> "UTC"
            offsetSeconds % 3600 == 0 -> {
                val hours = offsetSeconds / 3600
                // POSIX Etc/GMT sign is inverted: UTC-7 is Etc/GMT+7, UTC+2 is Etc/GMT-2.
                val candidate = if (hours > 0) "Etc/GMT-$hours" else "Etc/GMT+${-hours}"
                if (candidate in availableZones) candidate else zoneOffset.id
            }
            else -> zoneOffset.id
        }
        return WatchSegmentClock(
            day = day,
            segment = "${hhmmss}_${dur}",
            startEpochMs = startMs,
            endEpochMs = startMs + dur * 1000L,
            zoneId = resolvedZoneId,
            utcOffsetSeconds = offsetSeconds,
        )
    }
}
