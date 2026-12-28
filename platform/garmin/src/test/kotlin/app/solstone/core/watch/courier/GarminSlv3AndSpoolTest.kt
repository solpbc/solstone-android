// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminSlv3AndSpoolTest {

    @Test
    fun slv3WireParityAndListByteExtraction() {
        val payload = byteArrayOf(0x4F, 0x67, 0x67, 0x53, 0x00, 0x02, 0xAB.toByte(), 0xCD.toByte())
        assertEquals(13358, GarminSlv3Protocol.fastTag16(payload, 0, payload.size))

        val wire = GarminSlv3Protocol.encodeSlv3(
            flags = GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_ACK_REQ or GarminSlv3Protocol.FLAG_SEG_PARTIAL,
            segId = 42,
            seq = 1001L,
            segEpochSec = 1795651200L,
            tzOffsetMin = -420,
            relMs = 12_500L,
            payload = payload,
        )
        assertEquals(GarminSlv3Protocol.HDR_SIZE + payload.size, wire.size)
        assertTrue(GarminSlv3Protocol.isSlv3(wire))

        // Garmin Android SDK 2.4.0 deserializes MonkeyByteArray as ArrayList<Byte>
        val asSdkList: List<Any?> = listOf(wire.map { it })
        val extracted = GarminSlv3Protocol.extractBinaryPayload(asSdkList)
        assertNotNull(extracted)
        assertContentEquals(wire, extracted)

        val parsed = GarminSlv3Protocol.parseSlv3(extracted)
        assertNotNull(parsed)
        assertTrue(parsed.tagOk)
        assertEquals(1, parsed.protoVer)
        assertEquals(42, parsed.segId)
        assertEquals(1001L, parsed.seq)
        assertEquals(1795651200L, parsed.segEpochSec)
        assertEquals(-420, parsed.tzOffsetMin)
        assertEquals(12_500L, parsed.relMs)
        assertTrue(parsed.isSegStart)
        assertTrue(parsed.isAckReq)
        assertTrue(parsed.isSegPartial)
        assertFalse(parsed.isBgOrigin)
        assertContentEquals(payload, parsed.payload)

        // Corrupt a payload byte -> tag mismatch
        val corrupt = wire.copyOf()
        corrupt[GarminSlv3Protocol.HDR_SIZE] = 0x00
        val parsedCorrupt = GarminSlv3Protocol.parseSlv3(corrupt)
        assertNotNull(parsedCorrupt)
        assertFalse(parsedCorrupt.tagOk)
    }

    @Test
    fun watchLocalClockStampsDayAndMidnightFromWatchOffset() {
        // 2026-11-28T06:58:00Z at UTC-07:00 (-420 min) = 2026-11-27 23:58:00 local (before midnight!)
        val epochBeforeMidnight = 1795849080L
        val clockMdt = GarminSlv3Protocol.watchLocalSegmentClock(
            epochBeforeMidnight,
            -420,
            300,
            referenceZoneId = java.time.ZoneId.of("America/Denver"),
        )
        assertEquals("20261127", clockMdt.day)
        assertTrue(clockMdt.day.matches(Regex("[0-9]{8}")))
        assertEquals("235800_300", clockMdt.segment)
        assertEquals("America/Denver", clockMdt.zoneId)
        assertTrue(clockMdt.zoneId in java.time.ZoneId.getAvailableZoneIds())
        assertEquals(-25_200, clockMdt.utcOffsetSeconds)

        // When phone zone differs from watch offset, falls back to IANA Etc/GMT+7 (exact -07:00)
        val clockMismatch = GarminSlv3Protocol.watchLocalSegmentClock(
            epochBeforeMidnight,
            -420,
            300,
            referenceZoneId = java.time.ZoneId.of("America/New_York"),
        )
        assertEquals("20261127", clockMismatch.day)
        assertEquals("235800_300", clockMismatch.segment)
        assertEquals("Etc/GMT+7", clockMismatch.zoneId)
        assertTrue(clockMismatch.zoneId in java.time.ZoneId.getAvailableZoneIds())
        assertEquals(-25_200, java.time.ZoneId.of(clockMismatch.zoneId).rules.getOffset(java.time.Instant.ofEpochSecond(epochBeforeMidnight)).totalSeconds)

        // Same instant at UTC+05:45 (+345 min, Nepal) = 2026-11-28 12:43:00 local
        val clockNepal = GarminSlv3Protocol.watchLocalSegmentClock(
            epochBeforeMidnight,
            345,
            125,
            referenceZoneId = java.time.ZoneId.of("America/Denver"),
        )
        assertEquals("20261128", clockNepal.day)
        assertEquals("124300_125", clockNepal.segment)
        assertEquals("+05:45", clockNepal.zoneId)
        assertEquals(20_700, clockNepal.utcOffsetSeconds)
    }

    @Test
    fun spoolCommitsCompleteSegmentAndHandlesLostAckRetriesAndProcessRestart() {
        val dir = Files.createTempDirectory("garmin-spool-test").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val devId = 3646641882L
            val segEpoch = 1795849080L // 2026-11-27 23:58:00 -07:00
            val p0 = "OggS-part0-".repeat(20).toByteArray()
            val p1 = "OggS-part1-".repeat(20).toByteArray()
            val p2 = "OggS-part2-".repeat(10).toByteArray()

            // Process 1 receives slab 0 and slab 2 (out of order -> slab 1 missing -> ACK stops at 0)
            val spool1 = GarminSlabSpool(dir) { bundle ->
                committed += bundle
                GarminSlabSpool.CommitOutcome.Committed
            }
            val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch, -420, 0L, p0)
            val s1 = GarminSlv3Protocol.encodeSlv3(0, 1, 1L, segEpoch, -420, 150_000L, p1)
            val s2 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                1, 2L, segEpoch, -420, 300_000L, p2,
            )

            val r0 = spool1.onSlab(devId, s0)
            assertEquals(0L, r0.ackSeq)
            assertEquals(0, r0.segmentsCommitted)

            // Out-of-order slab 2 arrives before slab 1: ACK must stay at 0 and nothing commits yet
            val r2Early = spool1.onSlab(devId, s2)
            assertEquals(0L, r2Early.ackSeq)
            assertEquals(0, r2Early.segmentsCommitted)
            assertFalse(r2Early.queueDrained)
            assertTrue(committed.isEmpty())

            // Simulate phone process kill & cold restart -> fresh GarminSlabSpool on same disk dir!
            val spool2 = GarminSlabSpool(dir) { bundle ->
                committed += bundle
                GarminSlabSpool.CommitOutcome.Committed
            }
            // Missing slab 1 arrives -> bridges 0..2, commits full segment, advances ACK to 2!
            val r1 = spool2.onSlab(devId, s1)
            assertEquals(2L, r1.ackSeq)
            assertEquals(1, r1.segmentsCommitted)
            assertFalse(r1.queueDrained)
            assertEquals(1, committed.size)

            val bundle = committed.single()
            assertEquals("garmin-$devId-$segEpoch-1", bundle.header.bundleId)
            assertEquals("20261127", bundle.header.day)
            assertEquals("235800_300", bundle.header.segment)
            assertEquals(1, bundle.files.size)
            assertEquals("audio.ogg", bundle.files[0].name)
            assertEquals("audio/ogg", bundle.files[0].mediaType)
            assertContentEquals(p0 + p1 + p2, bundle.files[0].bytes)

            // Lost-ACK retransmission of slab 2: idempotent ACK=2, zero duplicate commits, queue drained!
            val r2Dup = spool2.onSlab(devId, s2)
            assertEquals(2L, r2Dup.ackSeq)
            assertTrue(r2Dup.shouldAck)
            assertTrue(r2Dup.queueDrained)
            assertEquals(0, r2Dup.segmentsCommitted)
            assertEquals(1, committed.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun spoolNeverAcksClosingSlabWhenCustodyCommitFailsAndRecoversCrashedPartialSegment() {
        val dir = Files.createTempDirectory("garmin-spool-crash").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            var failCommit = true
            val spool = GarminSlabSpool(dir) { bundle ->
                if (failCommit) {
                    GarminSlabSpool.CommitOutcome.Failed("simulated_disk_error")
                } else {
                    committed += bundle
                    GarminSlabSpool.CommitOutcome.Committed
                }
            }
            val devId = 99L
            val segEpoch1 = 1795850000L
            val segEpoch2 = 1795850500L

            // Watch starts seg 1, sends 2 slabs, then crashes (no FLAG_SEG_END!)
            val a0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2, 3))
            val a1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_ACK_REQ, 1, 1L, segEpoch1, -420, 42_000L, byteArrayOf(4, 5, 6))
            assertEquals(0L, spool.onSlab(devId, a0).ackSeq)
            assertEquals(1L, spool.onSlab(devId, a1).ackSeq)
            assertTrue(committed.isEmpty())

            // Watch reboots and starts seg 2 -> spool recovers seg 1 as partial (44s, NOT 300s!)
            failCommit = false
            val b0 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                2, 2L, segEpoch2, -420, 15_000L, byteArrayOf(7, 8, 9),
            )
            // First try with commit failure on seg 2 closing slab
            failCommit = true
            val failRes = spool.onSlab(devId, b0)
            assertEquals(1L, failRes.ackSeq) // Must NOT ack seq 2 while commit failed!
            assertTrue(committed.isEmpty())

            // Retry once storage recovers -> both crashed partial seg 1 AND seg 2 commit cleanly!
            failCommit = false
            val okRes = spool.onSlab(devId, b0)
            assertEquals(2L, okRes.ackSeq)
            assertEquals(2, committed.size)
            // Seg 1 recovered with actual elapsed duration ~44s (42s + 2.5s), never falsely 300s
            assertTrue(committed[0].header.segment.endsWith("_44"))
            assertContentEquals(byteArrayOf(1, 2, 3, 4, 5, 6), committed[0].files[0].bytes)
            assertContentEquals(byteArrayOf(7, 8, 9), committed[1].files[0].bytes)

            // App ID matcher checks both hyphenated and hex forms
            assertTrue(GarminSlv3Protocol.matchesSolstoneAppId("c7b3e841-9d2a-4f6b-a108-6e4c2b9f3d12"))
            assertTrue(GarminSlv3Protocol.matchesSolstoneAppId("C7B3E8419D2A4F6BA1086E4C2B9F3D12"))
            assertFalse(GarminSlv3Protocol.matchesSolstoneAppId("00000000000000000000000000000000"))
            assertNull(GarminSlv3Protocol.parseSlv3(byteArrayOf(1, 2, 3)))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun outOfOrderNextSegmentDoesNotPrematurelySealPriorSegmentWithMissingSlab() {
        val dir = Files.createTempDirectory("garmin-spool-ooo-seg").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val spool = GarminSlabSpool(dir) { bundle ->
                committed += bundle
                GarminSlabSpool.CommitOutcome.Committed
            }
            val devId = 77L
            val segEpoch1 = 1795850000L
            val segEpoch2 = 1795850300L

            val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(10, 11))
            val s1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_END, 1, 1L, segEpoch1, -420, 300_000L, byteArrayOf(12, 13))
            val s2 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                2, 2L, segEpoch2, -420, 10_000L, byteArrayOf(20, 21),
            )

            assertEquals(0L, spool.onSlab(devId, s0).ackSeq)
            // Seg 2 slab arrives BEFORE seg 1 closing slab (seq 1 missing): seg 1 MUST stay open!
            val early = spool.onSlab(devId, s2)
            assertEquals(0L, early.ackSeq)
            assertTrue(committed.isEmpty())

            // Missing seg 1 closing slab arrives -> both seg 1 (full 300s) and seg 2 commit oldest-first!
            val bridged = spool.onSlab(devId, s1)
            assertEquals(2L, bridged.ackSeq)
            assertEquals(2, committed.size)
            assertTrue(committed[0].header.segment.endsWith("_300"))
            assertContentEquals(byteArrayOf(10, 11, 12, 13), committed[0].files[0].bytes)
            assertContentEquals(byteArrayOf(20, 21), committed[1].files[0].bytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sunZonePointLookupAndAckPayloadIncludeRepresentativeCoordinates() {
        val denver = SunZonePointLookup.lookupLatLon100("America/Denver")
        assertNotNull(denver)
        assertContentEquals(intArrayOf(3974, -10498), denver)

        val tokyo = SunZonePointLookup.lookupLatLon100("Asia/Tokyo")
        assertNotNull(tokyo)
        assertContentEquals(intArrayOf(3565, 13974), tokyo)

        assertNull(SunZonePointLookup.lookupLatLon100("Etc/Unknown"))

        val ackWithZone = GarminSlv3Protocol.buildAckPayload(42L, denver)
        assertEquals(42, ackWithZone["a"])
        assertEquals(1, ackWithZone["v"])
        assertEquals(listOf(3974, -10498), ackWithZone["z"])

        // Idle SLVS hello reply carries a=-1 alongside protocol version and sun-zone coordinates
        val helloWithZone = GarminSlv3Protocol.buildAckPayload(-1L, denver)
        assertEquals(-1, helloWithZone["a"])
        assertEquals(1, helloWithZone["v"])
        assertEquals(listOf(3974, -10498), helloWithZone["z"])

        val ackNoZone = GarminSlv3Protocol.buildAckPayload(42L, null)
        assertEquals(42, ackNoZone["a"])
        assertEquals(1, ackNoZone["v"])
        assertFalse(ackNoZone.containsKey("z"))
    }

    @Test
    fun midSegmentTailWithoutSegStartIsDiscardedCleanlyAfterFreshPhoneInstall() {
        val dir = Files.createTempDirectory("garmin-spool-headless").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val spool = GarminSlabSpool(dir) { bundle ->
                committed += bundle
                GarminSlabSpool.CommitOutcome.Committed
            }
            val devId = 55L
            val segEpoch1 = 1795850000L
            val segEpoch2 = 1795850300L

            // Fresh phone starts receiving mid-segment (no FLAG_SEG_START — opening OggS OpusHead was
            // already acknowledged by a previous install). Spool acknowledges the tail so the watch
            // advances, without committing an undecodable headless audio.ogg.
            val tail0 = GarminSlv3Protocol.encodeSlv3(0, 4, 50L, segEpoch1, -420, 120_000L, byteArrayOf(1, 2, 3))
            val tail1 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                4, 51L, segEpoch1, -420, 300_000L, byteArrayOf(4, 5, 6),
            )
            assertEquals(50L, spool.onSlab(devId, tail0).ackSeq)
            val tailDone = spool.onSlab(devId, tail1)
            assertEquals(51L, tailDone.ackSeq)
            assertTrue(tailDone.shouldAck)
            assertEquals(0, tailDone.segmentsCommitted)
            assertTrue(committed.isEmpty())

            // Next segment begins cleanly with FLAG_SEG_START and commits normally.
            val clean = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                5, 52L, segEpoch2, -420, 300_000L, byteArrayOf(0x4F, 0x67, 0x67, 0x53),
            )
            val cleanRes = spool.onSlab(devId, clean)
            assertEquals(52L, cleanRes.ackSeq)
            assertEquals(1, cleanRes.segmentsCommitted)
            assertEquals(1, committed.size)
            assertContentEquals(byteArrayOf(0x4F, 0x67, 0x67, 0x53), committed[0].files[0].bytes)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bgOriginSlabsRequestDebouncedDoorbellAckEvenWithoutAckReqFlag() {
        val dir = Files.createTempDirectory("garmin-spool-bg-doorbell").toFile()
        try {
            val spool = GarminSlabSpool(dir) { GarminSlabSpool.CommitOutcome.Committed }
            val devId = 88L
            val segEpoch = 1795850000L

            // Background wake stopped after slab 0 before reaching the slice-end FLAG_ACK_REQ slab.
            // Both initial arrival and duplicate re-send must request a debounced BG doorbell ACK.
            val bgSlab0 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_BG_ORIGIN,
                1, 0L, segEpoch, -420, 0L, byteArrayOf(0x4F, 0x67, 0x67, 0x53),
            )
            val first = spool.onSlab(devId, bgSlab0)
            assertEquals(0L, first.ackSeq)
            assertTrue(first.shouldAck)
            assertTrue(first.isBgOrigin)
            assertFalse(first.queueDrained)

            val dup = spool.onSlab(devId, bgSlab0)
            assertEquals(0L, dup.ackSeq)
            assertTrue(dup.shouldAck)
            assertTrue(dup.isBgOrigin)
            assertFalse(dup.queueDrained)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun lostFirstReplyReplayRetainsFullSegmentAfterRestart() {
        fun syntheticPayload(seq: Int, size: Int): ByteArray =
            ByteArray(size) { i -> ((i * 23 + seq) and 0xFF).toByte() }
        fun makeSlab(
            seq: Int,
            flags: Int,
            size: Int = 8192,
            segId: Int = 1,
            epoch: Long = 1_797_000_000L,
            payload: ByteArray = syntheticPayload(seq, size),
        ): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = segId,
                seq = seq.toLong(),
                segEpochSec = epoch,
                tzOffsetMin = -420,
                relMs = (seq * 2400).toLong(),
                payload = payload,
            )

        // Uninterrupted control
        val controlDir = Files.createTempDirectory("garmin-spool-control").toFile()
        val dir = Files.createTempDirectory("garmin-spool-fresh-retry").toFile()
        try {
            val control = mutableListOf<DecodedBundle>()
            val ctrlSpool = GarminSlabSpool(controlDir) { control += it; GarminSlabSpool.CommitOutcome.Committed }
            for (i in 0 until 8) {
                val f = if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ else 0
                ctrlSpool.onSlab(1L, makeSlab(i, f))
            }
            val tail = makeSlab(
                8,
                GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_SEG_PARTIAL or GarminSlv3Protocol.FLAG_ACK_REQ,
                size = 431,
            )
            ctrlSpool.onSlab(1L, tail)
            val controlSha = control.single().files.single().sha256

            val committed = mutableListOf<DecodedBundle>()
            fun commitHandler(bundle: DecodedBundle): GarminSlabSpool.CommitOutcome {
                val existing = committed.firstOrNull { it.header.bundleId == bundle.header.bundleId }
                return when {
                    existing == null -> { committed += bundle; GarminSlabSpool.CommitOutcome.Committed }
                    existing.bundleSha256 == bundle.bundleSha256 -> GarminSlabSpool.CommitOutcome.Duplicate
                    else -> GarminSlabSpool.CommitOutcome.Conflict
                }
            }
            val spool1 = GarminSlabSpool(dir, ::commitHandler)
            val first = (0 until 8).map { i ->
                val flags = when (i) {
                    0 -> GarminSlv3Protocol.FLAG_SEG_START
                    7 -> GarminSlv3Protocol.FLAG_ACK_REQ
                    else -> 0
                }
                makeSlab(i, flags)
            }
            for (slab in first) {
                spool1.onSlab(1L, slab)
            }
            assertTrue(committed.isEmpty())

            val spool2 = GarminSlabSpool(dir, ::commitHandler)
            val replay = first.take(7) + makeSlab(
                7,
                GarminSlv3Protocol.FLAG_ACK_REQ or GarminSlv3Protocol.FLAG_MORE_PENDING,
            )
            for ((idx, slab) in replay.withIndex()) {
                val res = spool2.onSlab(1L, slab)
                assertEquals(idx.toLong(), res.ackSeq, "ackSeq must track verified seq $idx")
                assertEquals(idx == 7, res.shouldAck, "shouldAck on fg seq $idx")
                assertEquals(0, res.segmentsCommitted, "must not prematurely seal on replay seq $idx")
            }
            val endRes = spool2.onSlab(1L, tail)
            assertEquals(8L, endRes.ackSeq)
            assertTrue(endRes.shouldAck)
            assertEquals(1, committed.size)
            assertEquals(65_967, committed.single().files.single().bytes.size)
            assertEquals(controlSha, committed.single().files.single().sha256)
            assertTrue(committed.single().header.segment.endsWith("_21"))

            // Restart and repeated ending 8 is idempotent
            val spool3 = GarminSlabSpool(dir, ::commitHandler)
            val dupRes = spool3.onSlab(1L, tail)
            assertEquals(8L, dupRes.ackSeq)
            assertTrue(dupRes.shouldAck)
            assertEquals(0, dupRes.segmentsCommitted)
            assertEquals(1, committed.size)
        } finally {
            controlDir.deleteRecursively()
            dir.deleteRecursively()
        }
    }

    @Test
    fun replayCoversOvershootBurstBoundariesBackgroundAndCrossWakeRestarts() {
        fun makeSlab(seq: Int, flags: Int, size: Int = 9216, segId: Int = 1, epoch: Long = 1_797_100_000L): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = segId,
                seq = seq.toLong(),
                segEpochSec = epoch,
                tzOffsetMin = -420,
                relMs = (seq * 2000).toLong(),
                payload = ByteArray(size) { ((it * 17 + seq * 31) and 0xFF).toByte() },
            )

        // 1. Canonical comparison ignores only 0x1C volatile bits
        val base = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START)
        val patched = makeSlab(
            0,
            GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_ACK_REQ or
                GarminSlv3Protocol.FLAG_MORE_PENDING or GarminSlv3Protocol.FLAG_BG_ORIGIN,
        )
        assertTrue(GarminSlv3Protocol.slabsCanonicallyEqual(base, patched))
        assertEquals(GarminSlv3Protocol.canonicalSlabSha256(base), GarminSlv3Protocol.canonicalSlabSha256(patched))
        val nonVolatile = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_PARTIAL)
        assertFalse(GarminSlv3Protocol.slabsCanonicallyEqual(base, nonVolatile))

        // 2. retry, growth, background (9,216 B overshoot)
        for (variant in listOf("retry", "growth", "background")) {
            val dir = Files.createTempDirectory("garmin-spool-$variant").toFile()
            try {
                val committed = mutableListOf<DecodedBundle>()
                val s1 = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                for (i in 0 until 8) {
                    val f = (if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else 0) or
                        (if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ else 0)
                    s1.onSlab(1L, makeSlab(i, f))
                }
                val s2 = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val bgBit = if (variant == "background") GarminSlv3Protocol.FLAG_BG_ORIGIN else 0
                val moreBit = if (variant == "growth") GarminSlv3Protocol.FLAG_MORE_PENDING else 0
                for (i in 0 until 8) {
                    val f = (if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else 0) or
                        (if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ or moreBit else 0) or bgBit
                    val r = s2.onSlab(1L, makeSlab(i, f))
                    assertEquals(i.toLong(), r.ackSeq, "$variant seq=$i")
                    assertEquals(variant == "background" || i == 7, r.shouldAck, "$variant shouldAck seq=$i")
                    assertEquals(0, r.segmentsCommitted)
                }
                val end = s2.onSlab(1L, makeSlab(8, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ or bgBit, size = 500))
                assertEquals(8L, end.ackSeq)
                assertEquals(1, committed.size)
                assertEquals(8 * 9216 + 500, committed.single().files.single().bytes.size)
            } finally {
                dir.deleteRecursively()
            }
        }

        // 3. shift (12 slabs), wake (24 slabs), and replay continuing into 0..11 in same burst
        for (burst in listOf(12, 24)) {
            val dir = Files.createTempDirectory("garmin-spool-burst-$burst").toFile()
            try {
                val committed = mutableListOf<DecodedBundle>()
                val s1 = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                for (i in 0 until 8) {
                    s1.onSlab(1L, makeSlab(i, if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else if (i == 7) GarminSlv3Protocol.FLAG_ACK_REQ else 0, size = 256))
                }
                val s2 = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                for (i in 0 until burst) {
                    val f = (if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else 0) or
                        (if (i == burst - 1) GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ else 0)
                    val r = s2.onSlab(1L, makeSlab(i, f, size = 256))
                    assertEquals(i.toLong(), r.ackSeq)
                }
                assertEquals(1, committed.size)
                assertEquals(burst * 256, committed.single().files.single().bytes.size)
            } finally {
                dir.deleteRecursively()
            }
        }

        // 4. Cross-wake split with process restart mid-replay: 0, restart, 1..3, restart, 4..8
        val splitDir = Files.createTempDirectory("garmin-spool-split-wake").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s0 = GarminSlabSpool(splitDir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            for (i in 0 until 8) s0.onSlab(1L, makeSlab(i, if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else 0, size = 256))
            val s1 = GarminSlabSpool(splitDir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            assertEquals(0L, s1.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_BG_ORIGIN, size = 256)).ackSeq)
            val s2 = GarminSlabSpool(splitDir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            for (i in 1..3) assertEquals(i.toLong(), s2.onSlab(1L, makeSlab(i, GarminSlv3Protocol.FLAG_BG_ORIGIN, size = 256)).ackSeq)
            val s3 = GarminSlabSpool(splitDir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            for (i in 4..7) assertEquals(i.toLong(), s3.onSlab(1L, makeSlab(i, GarminSlv3Protocol.FLAG_BG_ORIGIN, size = 256)).ackSeq)
            val end = s3.onSlab(1L, makeSlab(8, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, size = 100))
            assertEquals(8L, end.ackSeq)
            assertEquals(1, committed.size)
            assertEquals(8 * 256 + 100, committed.single().files.single().bytes.size)
        } finally {
            splitDir.deleteRecursively()
        }
    }

    @Test
    fun replayCoversCommittedSegmentsMultiSegmentReReplayAndOrphanDivergence() {
        fun makeSlab(seq: Int, flags: Int, segId: Int = 1, epoch: Long = 1_797_200_000L, seed: Int = seq): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = segId,
                seq = seq.toLong(),
                segEpochSec = epoch,
                tzOffsetMin = -420,
                relMs = (seq * 1000).toLong(),
                payload = ByteArray(128) { ((it * 13 + seed * 7) and 0xFF).toByte() },
            )
        fun hasReplayEntries(dir: java.io.File): Boolean =
            dir.resolve("dev_1").listFiles().orEmpty().any { it.name == "replay" || it.name.startsWith("replay_") }

        // 1. Re-replay of already-committed 0,1,2(END): restart 0,1, restart 0,1,2(END)
        val d1 = Files.createTempDirectory("garmin-spool-twice").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            fun spool() = GarminSlabSpool(d1) { b ->
                val e = committed.firstOrNull { it.header.bundleId == b.header.bundleId }
                when {
                    e == null -> { committed += b; GarminSlabSpool.CommitOutcome.Committed }
                    e.bundleSha256 == b.bundleSha256 -> GarminSlabSpool.CommitOutcome.Duplicate
                    else -> GarminSlabSpool.CommitOutcome.Conflict
                }
            }
            val a0 = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START)
            val a1 = makeSlab(1, 0)
            val a2 = makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ)
            spool().apply { onSlab(1L, a0); onSlab(1L, a1); onSlab(1L, a2) }
            assertEquals(1, committed.size)

            val r1 = spool()
            assertEquals(0L, r1.onSlab(1L, a0).ackSeq)
            assertEquals(1L, r1.onSlab(1L, a1).ackSeq)
            val r2 = spool()
            assertEquals(0L, r2.onSlab(1L, a0).ackSeq)
            assertEquals(1L, r2.onSlab(1L, a1).ackSeq)
            val done = r2.onSlab(1L, a2)
            assertEquals(2L, done.ackSeq)
            assertEquals(0, done.segmentsCommitted)
            assertEquals(1, committed.size)
            assertFalse(hasReplayEntries(d1))
        } finally {
            d1.deleteRecursively()
        }

        // 2. Multi-segment first burst: 0..2(END) committed, 3..7 open; replay 0..7 keeps 3..7 open and commits 3..8 on 8
        val d2 = Files.createTempDirectory("garmin-spool-multiseg").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(d2) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END, segId = 1))
            for (i in 3..7) s.onSlab(1L, makeSlab(i, if (i == 3) GarminSlv3Protocol.FLAG_SEG_START else 0, segId = 2, epoch = 1_797_200_100L))
            assertEquals(1, committed.size)
            for (i in 0..2) {
                val f = if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else if (i == 2) GarminSlv3Protocol.FLAG_SEG_END else 0
                assertEquals(i.toLong(), s.onSlab(1L, makeSlab(i, f, segId = 1)).ackSeq)
            }
            for (i in 3..7) {
                val r = s.onSlab(1L, makeSlab(i, if (i == 3) GarminSlv3Protocol.FLAG_SEG_START else 0, segId = 2, epoch = 1_797_200_100L))
                assertEquals(i.toLong(), r.ackSeq)
                assertEquals(0, r.segmentsCommitted)
            }
            assertEquals(1, committed.size)
            val end = s.onSlab(1L, makeSlab(8, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, segId = 2, epoch = 1_797_200_100L))
            assertEquals(8L, end.ackSeq)
            assertEquals(2, committed.size)
            assertEquals(6 * 128, committed[1].files.single().bytes.size)
        } finally {
            d2.deleteRecursively()
        }

        // 3. Re-replay resets replayBaseSeq on matching 0 (isSegEnd=false): replay1 hits 2(END), replay2 restarts at 0 and diverges at 1'
        val d3 = Files.createTempDirectory("garmin-spool-rereplay-base").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(d3) { b ->
                val e = committed.firstOrNull { it.header.bundleId == b.header.bundleId }
                when {
                    e == null -> { committed += b; GarminSlabSpool.CommitOutcome.Committed }
                    e.bundleSha256 == b.bundleSha256 -> GarminSlabSpool.CommitOutcome.Duplicate
                    else -> GarminSlabSpool.CommitOutcome.Conflict
                }
            }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END, segId = 1))
            s.onSlab(1L, makeSlab(3, GarminSlv3Protocol.FLAG_SEG_START, segId = 2, epoch = 1_797_200_100L))
            s.onSlab(1L, makeSlab(4, 0, segId = 2, epoch = 1_797_200_100L))
            // Replay 1 reaches 2(END) -> replayBaseSeq = 2
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END, segId = 1))
            // Replay 2 restarts at matching 0 (isSegEnd=false) -> replayBaseSeq must reset to -1
            assertEquals(0L, s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1)).ackSeq)
            // Diverge at 1'(END)
            val div = s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, segId = 1, seed = 999))
            assertEquals(1L, div.ackSeq)
            // Original 0..2, sealed 3..4, and diverging 0+1' all preserved
            assertEquals(3, committed.size)
            assertTrue(committed.any { it.files.single().bytes.size == 2 * 128 && it.header.bundleId.contains("-sha-") })
        } finally {
            d3.deleteRecursively()
        }

        // 4. Divergence at slab 2 after committed 0,1,2_A(END) AND after orphan-sealed 0,1 (no wire FLAG_SEG_END)
        val d4 = Files.createTempDirectory("garmin-spool-committed-div").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(d4) { b ->
                val e = committed.firstOrNull { it.header.bundleId == b.header.bundleId }
                when {
                    e == null -> { committed += b; GarminSlabSpool.CommitOutcome.Committed }
                    e.bundleSha256 == b.bundleSha256 -> GarminSlabSpool.CommitOutcome.Duplicate
                    else -> GarminSlabSpool.CommitOutcome.Conflict
                }
            }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END, segId = 1))
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            val r2 = s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, segId = 1, seed = 888))
            assertEquals(2L, r2.ackSeq)
            assertEquals(2, committed.size)
            assertTrue(committed.all { it.files.single().bytes.size == 3 * 128 })
        } finally {
            d4.deleteRecursively()
        }

        val d5 = Files.createTempDirectory("garmin-spool-orphan-div").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(d5) { b ->
                val e = committed.firstOrNull { it.header.bundleId == b.header.bundleId }
                when {
                    e == null -> { committed += b; GarminSlabSpool.CommitOutcome.Committed }
                    e.bundleSha256 == b.bundleSha256 -> GarminSlabSpool.CommitOutcome.Duplicate
                    else -> GarminSlabSpool.CommitOutcome.Conflict
                }
            }
            // 0, 1 lack FLAG_SEG_END; 2 starts seg 2 -> orphan-seals 0, 1
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_START, segId = 2, epoch = 1_797_200_100L))
            assertEquals(1, committed.size)
            // Replay 0, 1, then diverging 2' continuing seg 1
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, 0, segId = 1))
            val r2 = s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, segId = 1, seed = 777))
            assertEquals(2L, r2.ackSeq)
            assertEquals(3, committed.size) // orphan 0..1, partial seg 2, full 0+1+2'
            assertTrue(committed.any { it.files.single().bytes.size == 3 * 128 && it.header.bundleId.contains("-sha-") })
        } finally {
            d5.deleteRecursively()
        }
    }

    @Test
    fun outOfOrderReplayPhase2ConflictUnwindsAndResetsRecover() {
        fun makeSlab(seq: Int, flags: Int, segId: Int = 1, epoch: Long = 1_797_300_000L, seed: Int = seq): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = segId,
                seq = seq.toLong(),
                segEpochSec = epoch,
                tzOffsetMin = -420,
                relMs = (seq * 1000).toLong(),
                payload = ByteArray(128) { ((it * 5 + seed * 11) and 0xFF).toByte() },
            )

        // 1. Out-of-order during replay: 0, 2, then 1; out-of-order 8 while replayVerifiedSeq == 2
        val d1 = Files.createTempDirectory("garmin-spool-ooo-replay").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(d1) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            for (i in 0..7) s.onSlab(1L, makeSlab(i, if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else 0))
            assertEquals(0L, s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START)).ackSeq)
            val r2Early = s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_ACK_REQ))
            assertEquals(0L, r2Early.ackSeq)
            assertFalse(r2Early.queueDrained)
            // Slab 1 bridges to 2
            assertEquals(2L, s.onSlab(1L, makeSlab(1, 0)).ackSeq)
            // Out-of-order 8 while replayVerifiedSeq == 2
            assertEquals(2L, s.onSlab(1L, makeSlab(8, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ)).ackSeq)
            assertTrue(committed.isEmpty())
            // Deliver 3..7 -> bridges all the way to 8 and commits full segment
            for (i in 3..6) assertEquals(i.toLong(), s.onSlab(1L, makeSlab(i, 0)).ackSeq)
            val r7 = s.onSlab(1L, makeSlab(7, GarminSlv3Protocol.FLAG_ACK_REQ))
            assertEquals(8L, r7.ackSeq)
            assertEquals(1, committed.size)
            assertEquals(9 * 128, committed.single().files.single().bytes.size)
        } finally {
            d1.deleteRecursively()
        }

        // Out-of-order divergence during replay: 0, out-of-order 2', then matching 1 -> both recordings preserved unspliced
        val dOooDiv = Files.createTempDirectory("garmin-spool-ooo-div").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(dOooDiv) { b ->
                val e = committed.firstOrNull { it.header.bundleId == b.header.bundleId }
                when {
                    e == null -> { committed += b; GarminSlabSpool.CommitOutcome.Committed }
                    e.bundleSha256 == b.bundleSha256 -> GarminSlabSpool.CommitOutcome.Duplicate
                    else -> GarminSlabSpool.CommitOutcome.Conflict
                }
            }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, seed = 0))
            s.onSlab(1L, makeSlab(1, 0, seed = 1))
            s.onSlab(1L, makeSlab(2, 0, seed = 2))
            s.onSlab(1L, makeSlab(3, 0, seed = 3))
            assertEquals(0L, s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, seed = 0)).ackSeq)
            val r2Prime = s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, seed = 222))
            assertEquals(0L, r2Prime.ackSeq)
            val r1Bridge = s.onSlab(1L, makeSlab(1, 0, seed = 1))
            assertEquals(2L, r1Bridge.ackSeq)
            assertEquals(2, committed.size)
            assertTrue(committed.any { it.files.single().bytes.size == 4 * 128 }) // sealed prior 0..3
            assertTrue(committed.any { it.files.single().bytes.size == 3 * 128 && it.header.bundleId.contains("-sha-") }) // 0+1+2'
        } finally {
            dOooDiv.deleteRecursively()
        }

        // 2. Phase 2 pre-existing unacked seg_*/slab_4: canonical match (same seg_*) vs mismatch (same/different seg_*) unwinds and allows reset
        for (diffSeg in listOf(false, true)) {
            val d = Files.createTempDirectory("garmin-spool-p2-conflict-$diffSeg").toFile()
            try {
                val committed = mutableListOf<DecodedBundle>()
                val s = GarminSlabSpool(d) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
                s.onSlab(1L, makeSlab(1, 0))
                // Pre-existing unacked slab 4_A (gap at 2, 3)
                s.onSlab(1L, makeSlab(4, 0, seed = 40))
                assertEquals(1L, s.currentAckSeq(1L))
                // Replay verifies 0, stages conflicting 4_B, then verifies 1 -> Phase 2 unwinds slab_conflict
                s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
                s.onSlab(
                    1L,
                    makeSlab(
                        4,
                        0,
                        segId = if (diffSeg) 2 else 1,
                        epoch = if (diffSeg) 1_797_300_500L else 1_797_300_000L,
                        seed = 41,
                    ),
                )
                val conflict = s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_ACK_REQ))
                assertEquals("slab_conflict", conflict.rejectedReason)
                assertFalse(conflict.shouldAck)
                // Subsequent genuine reset 0_C must succeed (not deadlocked in Phase 2)
                val reset = s.onSlab(
                    1L,
                    makeSlab(
                        0,
                        GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ,
                        epoch = 1_797_400_000L,
                        seed = 99,
                    ),
                )
                assertNull(reset.rejectedReason)
                assertEquals(0L, reset.ackSeq)
            } finally {
                d.deleteRecursively()
            }
        }

        // Phase 2 canonical match (same seg_*) removes replay file idempotently
        val dMatch = Files.createTempDirectory("garmin-spool-p2-match").toFile()
        try {
            val s = GarminSlabSpool(dMatch) { GarminSlabSpool.CommitOutcome.Committed }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
            s.onSlab(1L, makeSlab(1, 0))
            s.onSlab(1L, makeSlab(4, 0, seed = 40))
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
            s.onSlab(1L, makeSlab(4, GarminSlv3Protocol.FLAG_BG_ORIGIN, seed = 40))
            val ok = s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_ACK_REQ))
            assertNull(ok.rejectedReason)
            assertEquals(1L, ok.ackSeq)
            assertTrue(dMatch.resolve("dev_1").listFiles().orEmpty().none { it.name.startsWith("replay") })
        } finally {
            dMatch.deleteRecursively()
        }

        // 3. Mid-run duplicate mismatch (ackSeq == -1), out-of-order mismatch, replay-duplicate mismatch (ackSeq == -1)
        val dMis = Files.createTempDirectory("garmin-spool-mismatch").toFile()
        try {
            val s = GarminSlabSpool(dMis) { GarminSlabSpool.CommitOutcome.Committed }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
            s.onSlab(1L, makeSlab(1, 0))
            s.onSlab(1L, makeSlab(3, 0, seed = 30))
            val dupConflict = s.onSlab(1L, makeSlab(1, 0, seed = 99))
            assertEquals("slab_conflict", dupConflict.rejectedReason)
            assertEquals(-1L, dupConflict.ackSeq)
            assertFalse(dupConflict.shouldAck)
            val oooConflict = s.onSlab(1L, makeSlab(3, 0, seed = 31))
            assertEquals("slab_conflict", oooConflict.rejectedReason)
            assertEquals(1L, oooConflict.ackSeq)
            assertFalse(oooConflict.shouldAck)
            // Enter replay at 0, send mismatching replay duplicate 0? (0 triggers reset; send 1 match then 1' mismatch)
            s.onSlab(1L, makeSlab(2, 0)) // now ackSeq == 3
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
            s.onSlab(1L, makeSlab(1, 0))
            val repDup = s.onSlab(1L, makeSlab(1, 0, seed = 77))
            assertEquals("replay_slab_mismatch", repDup.rejectedReason)
            assertEquals(-1L, repDup.ackSeq)
        } finally {
            dMis.deleteRecursively()
        }
    }

    @Test
    fun genuineResets959Vs960AndBootstrapGuard() {
        fun makeSlab(seq: Int, flags: Int, segId: Int = 1, epoch: Long = 1_797_500_000L, seed: Int = seq, size: Int = 16): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = segId,
                seq = seq.toLong(),
                segEpochSec = epoch,
                tzOffsetMin = -420,
                relMs = 1000L,
                payload = ByteArray(size) { ((it + seed) and 0xFF).toByte() },
            )

        // 1. Genuine reset at H == 0 (old slab preserved, new 0 not dropped) + matching replay at H == 0
        val d0 = Files.createTempDirectory("garmin-spool-h0").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(d0) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            val old0 = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, seed = 1)
            assertEquals(0L, s.onSlab(1L, old0).ackSeq)
            assertEquals(0L, s.onSlab(1L, old0).ackSeq)
            assertTrue(committed.isEmpty())
            val new0 = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, epoch = 1_797_600_000L, seed = 2)
            assertEquals(0L, s.onSlab(1L, new0).ackSeq)
            assertEquals(1, committed.size)
            assertEquals(1.toByte(), committed.single().files.single().bytes[0])
        } finally {
            d0.deleteRecursively()
        }

        // 2. Genuine reset with stale replay/slab_2 and replayBaseSeq=1 from an aborted replay
        val dStale = Files.createTempDirectory("garmin-spool-stale-reset").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(dStale) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_SEG_END, segId = 1))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_START, segId = 2, epoch = 1_797_500_100L))
            s.onSlab(1L, makeSlab(3, 0, segId = 2, epoch = 1_797_500_100L))
            // Start replay up to 1 (replayBaseSeq = 1) and stage out-of-order 2
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, segId = 1))
            s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_SEG_END, segId = 1))
            s.onSlab(1L, makeSlab(3, 0, segId = 2, epoch = 1_797_500_100L))
            // Now genuine reset 0_B arrives: stale replay discarded, 0_B promoted without splicing
            val reset = s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, epoch = 1_797_700_000L, seed = 88))
            assertEquals(0L, reset.ackSeq)
            assertEquals(2, committed.size) // seg 1 + partial seg 2
            val end = s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_SEG_END, epoch = 1_797_700_000L, seed = 89))
            assertEquals(1L, end.ackSeq)
            assertEquals(3, committed.size)
            assertEquals(88.toByte(), committed[2].files.single().bytes[0])
        } finally {
            dStale.deleteRecursively()
        }

        // 3. 959 vs 960 boundary
        val d960 = Files.createTempDirectory("garmin-spool-960").toFile()
        try {
            val s = GarminSlabSpool(d960) { GarminSlabSpool.CommitOutcome.Committed }
            for (i in 0..959) {
                s.onSlab(1L, makeSlab(i, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, segId = i + 1, epoch = 1_797_500_000L + i))
            }
            val props959 = d960.resolve("dev_1/state.properties").readText()
            assertTrue(props959.contains("prefixDigests="), "prefixDigests retained at 959")
            s.onSlab(1L, makeSlab(960, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, segId = 961, epoch = 1_797_500_960L))
            val props960 = d960.resolve("dev_1/state.properties").readText()
            assertFalse(props960.contains("prefixDigests="), "prefixDigests cleared at 960")
            val resetAfter960 = s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, segId = 1, epoch = 1_798_000_000L))
            assertEquals(0L, resetAfter960.ackSeq)
        } finally {
            d960.deleteRecursively()
        }

        // 4. prior_segment_commit_failed during reset 0_B followed by 1_B; 1-slab 0_B failing phase 2 commit followed by 1_B; differing 0_C rejected
        val dBoot = Files.createTempDirectory("garmin-spool-boot-guard").toFile()
        try {
            var failCommits = false
            val committed = mutableListOf<DecodedBundle>()
            val s = GarminSlabSpool(dBoot) { b ->
                if (failCommits) GarminSlabSpool.CommitOutcome.Failed("busy")
                else { committed += b; GarminSlabSpool.CommitOutcome.Committed }
            }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, seed = 1))
            s.onSlab(1L, makeSlab(1, 0, seed = 2))
            failCommits = true
            val b0 = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, epoch = 1_797_800_000L, seed = 10)
            val b1 = makeSlab(1, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ, segId = 2, epoch = 1_797_800_100L, seed = 11)
            val rFail = s.onSlab(1L, b0)
            assertEquals("prior_segment_commit_failed", rFail.rejectedReason)
            assertEquals(-1L, rFail.ackSeq)

            // Allow Phase 1 seal of old seg 1, but keep 0_B failing across Phase 2 AND across subsequent 1_B
            // so the fresh-device bootstrap guard is falsifiable (without it, ackSeq would advance to 0L).
            var failB0 = true
            val s2 = GarminSlabSpool(dBoot) { b ->
                if (b.header.bundleId.contains("1797800000") && failB0) {
                    GarminSlabSpool.CommitOutcome.Failed("busy_b0")
                } else {
                    committed += b
                    GarminSlabSpool.CommitOutcome.Committed
                }
            }
            val rB1WhileFailing = s2.onSlab(1L, b1)
            assertEquals(-1L, rB1WhileFailing.ackSeq)
            assertFalse(rB1WhileFailing.shouldAck)
            assertEquals(-1L, s2.currentAckSeq(1L))
            assertEquals(1, committed.size) // only old seg 1 sealed; b0 and b1 both held

            failB0 = false
            val rB1 = s2.onSlab(1L, b1)
            assertEquals(1L, rB1.ackSeq)
            assertEquals(3, committed.size)

            // Fresh device with staged 0_B and differing 0_C -> slab_conflict
            val dFresh = Files.createTempDirectory("garmin-spool-fresh-conflict").toFile()
            try {
                val sf = GarminSlabSpool(dFresh) { GarminSlabSpool.CommitOutcome.Failed("busy") }
                sf.onSlab(1L, b0)
                val c0 = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, epoch = 1_797_800_000L, seed = 20)
                val rc = sf.onSlab(1L, c0)
                assertEquals("slab_conflict", rc.rejectedReason)
                assertEquals(-1L, rc.ackSeq)
            } finally {
                dFresh.deleteRecursively()
            }
        } finally {
            dBoot.deleteRecursively()
        }
    }

    @Test
    fun failureModesStateValidationAndCrashRecovery() {
        fun makeSlab(seq: Int, flags: Int, segId: Int = 1, epoch: Long = 1_797_900_000L, seed: Int = seq): ByteArray =
            GarminSlv3Protocol.encodeSlv3(
                flags = flags,
                segId = segId,
                seq = seq.toLong(),
                segEpochSec = epoch,
                tzOffsetMin = -420,
                relMs = 1000L,
                payload = ByteArray(64) { ((it + seed) and 0xFF).toByte() },
            )

        // 1. Legacy state.properties containing only ackSeq=7 loads cleanly
        val dLeg = Files.createTempDirectory("garmin-spool-legacy").toFile()
        try {
            val devDir = dLeg.resolve("dev_1").apply { mkdirs() }
            devDir.resolve("state.properties").writeText("ackSeq=7\n")
            val s = GarminSlabSpool(dLeg) { GarminSlabSpool.CommitOutcome.Committed }
            assertEquals(7L, s.currentAckSeq(1L))
        } finally {
            dLeg.deleteRecursively()
        }

        // 2. Invalid state.properties payloads fail closed without resetting
        val badStates = listOf(
            "",
            "ackSeq=-2\n",
            "ackSeq=\\uZZZZ\n",
            "ackSeq=5\nreplayPhase=9\n",
            "ackSeq=5\nreplayGen=-1\n",
            "ackSeq=5\nreplayVerifiedSeq=5\n",
            "ackSeq=5\nreplayVerifiedSeq=2\nreplayBaseSeq=3\n",
            "ackSeq=5\nreplayPhase=2\nreplayVerifiedSeq=1\n",
            "ackSeq=5\nprefixDigests=1|0|${"a".repeat(64)}\n",
            "ackSeq=960\nprefixDigests=0|1|${"a".repeat(64)}\n",
        )
        for ((idx, body) in badStates.withIndex()) {
            val d = Files.createTempDirectory("garmin-spool-bad-$idx").toFile()
            try {
                val devDir = d.resolve("dev_1").apply { mkdirs() }
                devDir.resolve("state.properties").writeText(body)
                val s = GarminSlabSpool(d) { GarminSlabSpool.CommitOutcome.Committed }
                assertEquals(-1L, s.currentAckSeq(1L), "badState[$idx] currentAckSeq")
                val r = s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
                assertEquals("storage_read_failed", r.rejectedReason, "badState[$idx]")
                assertEquals(-1L, r.ackSeq)
                assertFalse(r.shouldAck)
            } finally {
                d.deleteRecursively()
            }
        }

        // 3. Directory-shadowed state.properties, directory-shadowed slab, regular-file-shadowed seg_*, corrupt seg_*/slab_0
        val dShad = Files.createTempDirectory("garmin-spool-shadow").toFile()
        try {
            val devDir = dShad.resolve("dev_1").apply { mkdirs() }
            devDir.resolve("state.properties").mkdirs()
            val s = GarminSlabSpool(dShad) { GarminSlabSpool.CommitOutcome.Committed }
            assertEquals("storage_read_failed", s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START)).rejectedReason)
            devDir.resolve("state.properties").delete()
            devDir.resolve("seg_shadow").writeText("not-a-dir")
            assertEquals("storage_read_failed", s.onSlab(1L, makeSlab(1, GarminSlv3Protocol.FLAG_SEG_START)).rejectedReason)
            devDir.resolve("seg_shadow").delete()
            val segDir = devDir.resolve("seg_1797900000_00001").apply { mkdirs() }
            segDir.resolve("slab_0000000000.bin").mkdirs()
            assertEquals("storage_read_failed", s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START)).rejectedReason)
            segDir.resolve("slab_0000000000.bin").delete()
            segDir.resolve("slab_0000000000.bin").writeBytes(byteArrayOf(0x53, 0x4C, 0x56, 0x33, 1, 2))
            devDir.resolve("state.properties").writeText("ackSeq=0\n")
            val corruptRes = s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START))
            assertEquals("storage_read_failed", corruptRes.rejectedReason)
            assertEquals(-1L, corruptRes.ackSeq)
            assertTrue(segDir.isDirectory, "corrupt slab_0 must not trigger Phase 1")
        } finally {
            dShad.deleteRecursively()
        }

        // 4. state_write_failed during commitSegmentDir preserves segDir
        val dWriteFail = Files.createTempDirectory("garmin-spool-writefail").toFile()
        try {
            val devDir = dWriteFail.resolve("dev_1")
            val s = GarminSlabSpool(dWriteFail) {
                devDir.resolve("state.properties.tmp").mkdirs()
                GarminSlabSpool.CommitOutcome.Committed
            }
            val r = s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ))
            assertEquals("state_write_failed", r.rejectedReason)
            assertFalse(r.shouldAck)
            assertTrue(devDir.listFiles().orEmpty().any { it.name.startsWith("seg_") }, "segDir must remain intact")
        } finally {
            dWriteFail.deleteRecursively()
        }

        // 5. Failed writeState on reset/re-replay leaves active replay_<oldGen> untouched; missing committed prefix fails closed; mid-loop corrupt replay/slab_2 returns persisted ackSeq
        val dGen = Files.createTempDirectory("garmin-spool-replaygen").toFile()
        try {
            val s = GarminSlabSpool(dGen) { GarminSlabSpool.CommitOutcome.Committed }
            s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, seed = 1))
            s.onSlab(1L, makeSlab(1, 0, seed = 2))
            s.onSlab(1L, makeSlab(2, GarminSlv3Protocol.FLAG_SEG_END, seed = 3))
            // Start replay at 0 -> creates replay_1/slab_0
            assertEquals(0L, s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, seed = 1)).ackSeq)
            val devDir = dGen.resolve("dev_1")
            val oldReplaySlab0 = devDir.resolve("replay_1/slab_0000000000.bin")
            assertTrue(oldReplaySlab0.isFile)
            val oldBytes = oldReplaySlab0.readBytes()

            // Force writeState failure on genuine reset 0_B -> replay_1/slab_0 must stay untouched
            val tmpShadow = devDir.resolve("state.properties.tmp").apply { mkdirs() }
            val resetFail = s.onSlab(1L, makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START, epoch = 1_798_000_000L, seed = 99))
            assertEquals("state_write_failed", resetFail.rejectedReason)
            assertEquals(-1L, resetFail.ackSeq)
            assertContentEquals(oldBytes, oldReplaySlab0.readBytes())
            tmpShadow.delete()

            // Corrupt replay_1/slab_2 while advancing from 0 via 1 -> returns persisted ackSeq 0 (not 1)
            devDir.resolve("replay_1/slab_0000000002.bin").writeBytes(byteArrayOf(0x00, 0x01))
            val midErr = s.onSlab(1L, makeSlab(1, 0, seed = 2))
            assertEquals("storage_read_failed", midErr.rejectedReason)
            assertEquals(0L, midErr.ackSeq)
            devDir.resolve("replay_1/slab_0000000002.bin").delete()

            // Delete committed-prefix replay_1/slab_0 then diverge at 1' -> fails closed without entering Phase 1
            oldReplaySlab0.delete()
            val divErr = s.onSlab(1L, makeSlab(1, 0, seed = 77))
            assertEquals("storage_read_failed", divErr.rejectedReason)
            assertFalse(devDir.resolve("state.properties").readText().contains("replayPhase=1"))
        } finally {
            dGen.deleteRecursively()
        }

        // 6. Interrupted replayPhase == 2 recovery: currentAckSeq returns replayBaseSeq, pre-populated destination idempotent, leftover *.tmp removed
        val dP2 = Files.createTempDirectory("garmin-spool-p2-recover").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val devDir = dP2.resolve("dev_1").apply { mkdirs() }
            val s0 = makeSlab(0, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, seed = 10)
            val s1 = makeSlab(1, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, segId = 2, epoch = 1_797_900_100L, seed = 11)
            val rDir = devDir.resolve("replay_3").apply { mkdirs() }
            rDir.resolve("slab_0000000000.bin").writeBytes(s0)
            rDir.resolve("slab_0000000000.bin.tmp").writeBytes(byteArrayOf(1, 2, 3))
            // Pre-populate matching destination for slab_0
            val segDir = devDir.resolve("seg_1797900000_00001").apply { mkdirs() }
            segDir.resolve("slab_0000000000.bin").writeBytes(s0)
            devDir.resolve("state.properties").writeText("ackSeq=5\nreplayPhase=2\nreplayBaseSeq=-1\nreplayGen=3\n")
            val s = GarminSlabSpool(dP2) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            assertEquals(-1L, s.currentAckSeq(1L))
            val res = s.onSlab(1L, s1)
            assertNull(res.rejectedReason)
            assertEquals(1L, res.ackSeq)
            assertEquals(2, committed.size)
            assertFalse(rDir.exists())
        } finally {
            dP2.deleteRecursively()
        }

        // Interrupted replayPhase == 2 with non-sentinel replayBaseSeq == 2 (entered via replayVerifiedSeq == contiguousAckSeq)
        val dP2NonSentinel = Files.createTempDirectory("garmin-spool-p2-base2").toFile()
        try {
            val committed = mutableListOf<DecodedBundle>()
            val devDir = dP2NonSentinel.resolve("dev_1").apply { mkdirs() }
            val rDir = devDir.resolve("replay_1").apply { mkdirs() }
            val s3 = makeSlab(3, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, segId = 2, epoch = 1_797_900_200L, seed = 33)
            val s4 = makeSlab(4, GarminSlv3Protocol.FLAG_SEG_START or GarminSlv3Protocol.FLAG_SEG_END, segId = 3, epoch = 1_797_900_300L, seed = 44)
            rDir.resolve("slab_0000000003.bin").writeBytes(s3)
            devDir.resolve("state.properties").writeText("ackSeq=2\nreplayPhase=2\nreplayBaseSeq=2\nreplayGen=1\n")
            val s = GarminSlabSpool(dP2NonSentinel) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            assertEquals(2L, s.currentAckSeq(1L))
            val res = s.onSlab(1L, s4)
            assertNull(res.rejectedReason)
            assertEquals(4L, res.ackSeq)
            assertEquals(2, committed.size)
            assertFalse(rDir.exists())
        } finally {
            dP2NonSentinel.deleteRecursively()
        }
    }
}
