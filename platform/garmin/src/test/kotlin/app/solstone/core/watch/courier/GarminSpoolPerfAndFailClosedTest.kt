// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Locale
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminSpoolPerfAndFailClosedTest {

    private fun segDirFor(root: File, devId: Long, segEpochSec: Long, segId: Int): File =
        File(File(root, "dev_$devId"), String.format(Locale.US, "seg_%010d_%05d", segEpochSec, segId))

    @Test
    fun ingesting120SlabSegmentReadsAndParsesLinearlyWithExactOracleParity() {
        val dir = Files.createTempDirectory("garmin-spool-120-perf").toFile()
        try {
            val devId = 3646641882L
            val segEpoch = 1795849080L
            val segId = 7
            val slabCount = 120
            val oracleAudio = ByteArrayOutputStream()
            val expectedPrefixDigests = ArrayList<String>(slabCount)
            val committed = ArrayList<DecodedBundle>()

            val spool = GarminSlabSpool(dir) { bundle ->
                committed += bundle
                GarminSlabSpool.CommitOutcome.Committed
            }

            val parseBefore = GarminSlv3Protocol.parseSlv3CallsForTest.get()
            var lastAction: GarminSlabSpool.SlabAction? = null
            for (i in 0 until slabCount) {
                val payload = ByteArray(1024) { b -> ((i * 31 + b) and 0xFF).toByte() }
                oracleAudio.write(payload)
                val isEnd = (i == slabCount - 1)
                var flags = 0
                if (i == 0) flags = flags or GarminSlv3Protocol.FLAG_SEG_START
                if (isEnd) flags = flags or GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ
                val relMs = (i * 2_500L)
                val raw = GarminSlv3Protocol.encodeSlv3(flags, segId, i.toLong(), segEpoch, -420, relMs, payload)
                val canonicalSha = GarminSlv3Protocol.canonicalSlabSha256(raw)
                expectedPrefixDigests += "$i|${if (isEnd) "1" else "0"}|$canonicalSha"

                lastAction = spool.onSlab(devId, raw)
                assertNull(lastAction.rejectedReason)
                assertEquals(i.toLong(), lastAction.ackSeq)
            }
            val parseCalls = GarminSlv3Protocol.parseSlv3CallsForTest.get() - parseBefore
            val readCalls = spool.readValidatedSlabCountForTest

            assertNotNull(lastAction)
            assertEquals(1, lastAction.segmentsCommitted)
            assertEquals(1, committed.size)

            // Exact oracle byte & SHA-256 parity
            val oracleBytes = oracleAudio.toByteArray()
            val oracleSha = GarminSlv3Protocol.sha256Hex(oracleBytes)
            val bundle = committed.single()
            assertContentEquals(oracleBytes, bundle.files.single().bytes)
            assertEquals(oracleSha, bundle.files.single().sha256)

            // Verify state.properties persisted ackSeq=119 AND full 120-slab prefixDigests oracle
            val stateFile = File(File(dir, "dev_$devId"), "state.properties")
            val props = Properties().apply { stateFile.inputStream().use(::load) }
            assertEquals("119", props.getProperty("ackSeq"))
            assertEquals(expectedPrefixDigests.joinToString(","), props.getProperty("prefixDigests"))
            assertEquals(119L, spool.currentAckSeq(devId))

            // O(S) gate: pre-fix did 7,380 readValidatedSlab and 7,500 parseSlv3 calls for 120 slabs!
            assertTrue(readCalls <= 240L, "Expected <= 240 readValidatedSlab calls for 120 slabs, got $readCalls")
            assertTrue(parseCalls <= 360L, "Expected <= 360 parseSlv3 calls for 120 slabs, got $parseCalls")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun failClosedOnDuplicateSeqMalformedNameCorruptNextSeqAndPostAckCorruption() {
        val devId = 777L
        val segEpoch1 = 1795850000L
        val segEpoch2 = 1795850500L

        // (a1) Duplicate slab_<seq> across two seg_* dirs
        run {
            val dir = Files.createTempDirectory("garmin-dup-cross").toFile()
            try {
                val committed = ArrayList<DecodedBundle>()
                val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2, 3))
                val s1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_END, 1, 1L, segEpoch1, -420, 2_500L, byteArrayOf(4, 5, 6))
                assertEquals(0L, spool.onSlab(devId, s0).ackSeq)
                val segDir = segDirFor(dir, devId, segEpoch1, 1)
                assertTrue(segDir.isDirectory)
                // Plant duplicate slab_0000000000.bin in another seg_* directory
                val otherSeg = segDirFor(dir, devId, segEpoch2, 2).apply { mkdirs() }
                File(otherSeg, "slab_0000000000.bin").writeBytes(s0)

                val res = spool.onSlab(devId, s1)
                assertEquals("storage_read_failed", res.rejectedReason)
                assertFalse(res.shouldAck)
                assertEquals(0L, res.ackSeq)
                assertEquals(0L, spool.currentAckSeq(devId))
                assertTrue(committed.isEmpty())
                assertTrue(segDir.isDirectory)
                assertTrue(otherSeg.isDirectory)
            } finally {
                dir.deleteRecursively()
            }
        }

        // (a2) Duplicate slab seq within the same seg_* dir (slab_0.bin + slab_0000000000.bin)
        run {
            val dir = Files.createTempDirectory("garmin-dup-same").toFile()
            try {
                val committed = ArrayList<DecodedBundle>()
                val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2, 3))
                val s1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_END, 1, 1L, segEpoch1, -420, 2_500L, byteArrayOf(4, 5, 6))
                assertEquals(0L, spool.onSlab(devId, s0).ackSeq)
                val segDir = segDirFor(dir, devId, segEpoch1, 1)
                assertTrue(segDir.isDirectory)
                File(segDir, "slab_0.bin").writeBytes(s0)

                val res = spool.onSlab(devId, s1)
                assertEquals("storage_read_failed", res.rejectedReason)
                assertFalse(res.shouldAck)
                assertEquals(0L, res.ackSeq)
                assertEquals(0L, spool.currentAckSeq(devId))
                assertTrue(committed.isEmpty())
                assertTrue(segDir.isDirectory)
            } finally {
                dir.deleteRecursively()
            }
        }

        // (b) Malformed slab_bad.bin inside seg_* dir
        run {
            val dir = Files.createTempDirectory("garmin-bad-name").toFile()
            try {
                val committed = ArrayList<DecodedBundle>()
                val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2))
                val s1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_END, 1, 1L, segEpoch1, -420, 2_500L, byteArrayOf(3, 4))
                assertEquals(0L, spool.onSlab(devId, s0).ackSeq)
                val segDir = segDirFor(dir, devId, segEpoch1, 1)
                assertTrue(segDir.isDirectory)
                File(segDir, "slab_bad.bin").writeBytes(byteArrayOf(0x00))

                val res = spool.onSlab(devId, s1)
                assertEquals("storage_read_failed", res.rejectedReason)
                assertFalse(res.shouldAck)
                assertEquals(0L, res.ackSeq)
                assertEquals(0L, spool.currentAckSeq(devId))
                assertTrue(committed.isEmpty())
                assertTrue(segDir.isDirectory)
            } finally {
                dir.deleteRecursively()
            }
        }

        // (c) Corrupt staged out-of-order nextSeq during advance
        run {
            val dir = Files.createTempDirectory("garmin-corrupt-ooo").toFile()
            try {
                val committed = ArrayList<DecodedBundle>()
                val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2))
                val s1 = GarminSlv3Protocol.encodeSlv3(0, 1, 1L, segEpoch1, -420, 2_500L, byteArrayOf(3, 4))
                val s2 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_END, 1, 2L, segEpoch1, -420, 5_000L, byteArrayOf(5, 6))
                assertEquals(0L, spool.onSlab(devId, s0).ackSeq)
                // Stage out-of-order s2, then corrupt its file on disk before s1 bridges the gap
                assertEquals(0L, spool.onSlab(devId, s2).ackSeq)
                val segDir = segDirFor(dir, devId, segEpoch1, 1)
                assertTrue(segDir.isDirectory)
                File(segDir, "slab_0000000002.bin").writeBytes(byteArrayOf(0xDE.toByte(), 0xAD.toByte()))

                val res = spool.onSlab(devId, s1)
                assertEquals("storage_read_failed", res.rejectedReason)
                assertFalse(res.shouldAck)
                assertEquals(0L, res.ackSeq)
                assertEquals(0L, spool.currentAckSeq(devId))
                assertTrue(committed.isEmpty())
                assertTrue(segDir.isDirectory)
            } finally {
                dir.deleteRecursively()
            }
        }

        // (d1) Post-ACK external corruption of seq <= cursor caught fail-closed at isSegEnd commit
        run {
            val dir = Files.createTempDirectory("garmin-corrupt-commit").toFile()
            try {
                val committed = ArrayList<DecodedBundle>()
                val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2, 3))
                val s1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_END, 1, 1L, segEpoch1, -420, 2_500L, byteArrayOf(4, 5, 6))
                assertEquals(0L, spool.onSlab(devId, s0).ackSeq)
                val segDir = segDirFor(dir, devId, segEpoch1, 1)
                assertTrue(segDir.isDirectory)
                // Corrupt already-ACKed slab 0 on disk
                File(segDir, "slab_0000000000.bin").writeBytes(byteArrayOf(0x00, 0x01, 0x02))

                val res = spool.onSlab(devId, s1)
                assertEquals("storage_read_failed", res.rejectedReason)
                assertFalse(res.shouldAck)
                assertEquals(0L, res.ackSeq)
                assertEquals(0L, spool.currentAckSeq(devId))
                assertTrue(committed.isEmpty())
                assertTrue(segDir.isDirectory)
            } finally {
                dir.deleteRecursively()
            }
        }

        // (d2) Post-ACK external corruption of orphan seg caught fail-closed at orphan-seal commit
        run {
            val dir = Files.createTempDirectory("garmin-corrupt-orphan").toFile()
            try {
                val committed = ArrayList<DecodedBundle>()
                val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
                val a0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, segEpoch1, -420, 0L, byteArrayOf(1, 2, 3))
                val b0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 2, 1L, segEpoch2, -420, 0L, byteArrayOf(7, 8, 9))
                assertEquals(0L, spool.onSlab(devId, a0).ackSeq)
                val seg1Dir = segDirFor(dir, devId, segEpoch1, 1)
                assertTrue(seg1Dir.isDirectory)
                File(seg1Dir, "slab_0000000000.bin").writeBytes(byteArrayOf(0xFF.toByte()))

                val res = spool.onSlab(devId, b0)
                assertEquals("storage_read_failed", res.rejectedReason)
                assertFalse(res.shouldAck)
                assertEquals(0L, res.ackSeq)
                assertEquals(0L, spool.currentAckSeq(devId))
                assertTrue(committed.isEmpty())
                assertTrue(seg1Dir.isDirectory)
            } finally {
                dir.deleteRecursively()
            }
        }
    }

    @Test
    fun cleansEmptyOrphanDirAndCommitsMultipleOrphansOldestFirstInSingleAdvance() {
        val dir = Files.createTempDirectory("garmin-multi-orphan").toFile()
        try {
            val devId = 555L
            val committed = ArrayList<DecodedBundle>()
            val spool = GarminSlabSpool(dir) { committed += it; GarminSlabSpool.CommitOutcome.Committed }
            val ep1 = 1795850000L
            val ep2 = 1795850300L
            val ep3 = 1795850600L

            // Prepare a state where an empty orphan AND TWO non-empty eligible orphan dirs coexist at entry
            // to a single advanceContiguousAndSeal pass (ackSeq=1, ep1 holds seq 0, ep2 holds seq 1).
            val devDir = File(dir, "dev_$devId").apply { mkdirs() }
            val emptyOrphan = File(devDir, "seg_1795849000_00000").apply { mkdirs() }
            val seg1Dir = segDirFor(dir, devId, ep1, 1).apply { mkdirs() }
            val seg2Dir = segDirFor(dir, devId, ep2, 2).apply { mkdirs() }

            val s0 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 1, 0L, ep1, -420, 0L, byteArrayOf(1, 2))
            val s1 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 2, 1L, ep2, -420, 0L, byteArrayOf(3, 4))
            val s2 = GarminSlv3Protocol.encodeSlv3(GarminSlv3Protocol.FLAG_SEG_START, 3, 2L, ep3, -420, 0L, byteArrayOf(5, 6))

            File(seg1Dir, "slab_0000000000.bin").writeBytes(s0)
            File(seg2Dir, "slab_0000000001.bin").writeBytes(s1)
            File(devDir, "state.properties").writeText("ackSeq=1\n")

            // Single onSlab(s2) call must clean emptyOrphan AND commit BOTH ep1 and ep2 in oldest-first order!
            val res = spool.onSlab(devId, s2)
            assertNull(res.rejectedReason)
            assertEquals(2L, res.ackSeq)
            assertEquals(2, res.segmentsCommitted)
            assertFalse(emptyOrphan.exists(), "empty orphan seg_* dir must be removed")
            assertFalse(seg1Dir.exists())
            assertFalse(seg2Dir.exists())
            assertEquals(
                listOf("garmin-$devId-$ep1-1", "garmin-$devId-$ep2-2"),
                committed.map { it.header.bundleId },
            )
        } finally {
            dir.deleteRecursively()
        }
    }
}
