// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.watch.courier.GarminSlabSpool
import app.solstone.core.watch.courier.GarminSlv3Protocol
import app.solstone.core.watch.courier.WatchBundleReceipt
import app.solstone.platform.work.PublishBundleResult
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminAckGateTest {
    private data class FakeDoorbell(val label: String, var cancelled: Boolean = false)
    private data class FakeCold(val label: String, var completed: Boolean = false)

    @Test
    fun mapWatchPublishResultMapsAllOutcomesWithoutDroppingConflicts() {
        val receipt = WatchBundleReceipt(
            protocolVersion = 1,
            bundleId = "garmin-1-1797000000-1",
            sha256 = "a".repeat(64),
            sealGeneration = 1L,
            segmentId = "20261211/watch-audio/120000_21",
            committedAt = 1_000L,
        )
        assertEquals(
            GarminSlabSpool.CommitOutcome.Committed,
            mapWatchPublishResult(PublishBundleResult.Ack(receipt)),
        )
        assertEquals(
            GarminSlabSpool.CommitOutcome.Conflict,
            mapWatchPublishResult(PublishBundleResult.Conflict("digest mismatch")),
        )
        assertEquals(
            GarminSlabSpool.CommitOutcome.Failed("version_mismatch"),
            mapWatchPublishResult(PublishBundleResult.VersionMismatch(9)),
        )
        assertEquals(
            GarminSlabSpool.CommitOutcome.Failed("bad_day"),
            mapWatchPublishResult(PublishBundleResult.Rejected("bad_day")),
        )
    }

    @Test
    fun isAckCeilingActionExcludesOnlyMalformedFrames() {
        fun action(reason: String?) = GarminSlabSpool.SlabAction(
            ackSeq = 0L,
            shouldAck = false,
            isBgOrigin = false,
            isMorePending = false,
            watchProtoVer = 1,
            segmentsCommitted = 0,
            rejectedReason = reason,
        )
        assertFalse(GarminAckGate.isAckCeilingAction(action("not_slv3")))
        assertFalse(GarminAckGate.isAckCeilingAction(action("tag_mismatch")))
        assertFalse(GarminAckGate.isAckCeilingAction(action("version_mismatch")))

        for (reason in listOf(
            null,
            "prior_segment_commit_failed",
            "slab_conflict",
            "replay_slab_mismatch",
            "storage_unavailable",
            "storage_read_failed",
            "slab_write_failed",
            "state_write_failed",
        )) {
            assertTrue(GarminAckGate.isAckCeilingAction(action(reason)), "expected ceiling action for $reason")
        }
    }

    @Test
    fun ceilingCancelsPendingDoorbellAndColdAckAndRejectsStaleFlush() {
        val gate = GarminAckGate<FakeDoorbell, FakeCold>()
        val dev = 42L

        val db7 = FakeDoorbell("db7")
        val cold7 = FakeCold("cold7")
        gate.putDoorbell(dev, 7L, db7)
        assertNull(gate.putColdAck(dev, 7L, cold7))
        assertTrue(gate.shouldSendAck(dev, 7L))

        // Lowering ceiling to 0 removes both pending 7 entries so caller can cancel/complete them.
        val cancelled = gate.applyAckCeiling(dev, 0L)
        assertEquals(db7, cancelled.doorbell)
        assertEquals(cold7, cancelled.coldAck)
        cancelled.doorbell?.cancelled = true
        cancelled.coldAck?.completed = true
        assertTrue(db7.cancelled)
        assertTrue(cold7.completed)
        assertNull(gate.currentDoorbell(dev))
        assertNull(gate.currentColdAck(dev))

        // Lower doorbell 0 stays intact; a stale flushed cold ACK 7 is rejected without displacing it.
        val db0 = FakeDoorbell("db0")
        gate.putDoorbell(dev, 0L, db0)
        assertFalse(gate.shouldSendAck(dev, 7L))
        assertTrue(gate.shouldSendAck(dev, 0L))
        // Idle SLVS hello (-1) remains allowed.
        assertTrue(gate.shouldSendAck(dev, -1L))

        val staleCold = FakeCold("stale7")
        assertEquals(staleCold, gate.putColdAck(dev, 7L, staleCold))
        assertNull(gate.currentColdAck(dev))
        assertEquals(db0, gate.currentDoorbell(dev)?.payload)

        // Ceiling -1 cancels doorbell 0 too.
        val cancelledZero = gate.applyAckCeiling(dev, -1L)
        assertEquals(db0, cancelledZero.doorbell)
        assertFalse(gate.shouldSendAck(dev, 0L))
        assertTrue(gate.shouldSendAck(dev, -1L))
    }

    @Test
    fun realSpoolSeqZeroFailureActionCancelsPendingAckSeven() {
        val dir = Files.createTempDirectory("garmin-ack-gate-spool").toFile()
        try {
            val spool = GarminSlabSpool(dir) { GarminSlabSpool.CommitOutcome.Committed }
            val dev = 7L
            val epoch = 1_797_000_000L
            for (i in 0 until 8) {
                val flags = if (i == 0) GarminSlv3Protocol.FLAG_SEG_START else if (i == 7) GarminSlv3Protocol.FLAG_BG_ORIGIN else 0
                val slab = GarminSlv3Protocol.encodeSlv3(flags, 1, i.toLong(), epoch, -420, i * 1000L, ByteArray(128) { (it + i).toByte() })
                spool.onSlab(dev, slab)
            }
            val gate = GarminAckGate<FakeDoorbell, FakeCold>()
            val db7 = FakeDoorbell("db7")
            val cold7 = FakeCold("cold7")
            gate.putDoorbell(dev, 7L, db7)
            gate.putColdAck(dev, 7L, cold7)

            // Shadow state.properties.tmp with a directory so readState(ackSeq=7) succeeds while writeState fails.
            val devDir = File(dir, "dev_$dev")
            val tmpShadow = File(devDir, "state.properties.tmp")
            assertTrue(tmpShadow.mkdir())
            val resetSlab0 = GarminSlv3Protocol.encodeSlv3(
                GarminSlv3Protocol.FLAG_SEG_START,
                1,
                0L,
                epoch + 999L,
                -420,
                0L,
                ByteArray(128) { 0x7A },
            )
            val action = spool.onSlab(dev, resetSlab0)
            assertEquals("state_write_failed", action.rejectedReason)
            assertFalse(action.shouldAck)
            assertEquals(-1L, action.ackSeq)
            assertTrue(GarminAckGate.isAckCeilingAction(action))

            val cancelled = gate.applyAckCeiling(dev, action.ackSeq)
            assertNotNull(cancelled.doorbell)
            assertNotNull(cancelled.coldAck)
            assertFalse(gate.shouldSendAck(dev, 7L))

            // Corrupt seg_*/slab_0 (storage_read_failed on seq 0) also returns -1 and cancels pending 7.
            tmpShadow.delete()
            val segDir = devDir.listFiles()!!.first { it.name.startsWith("seg_") }
            File(segDir, "slab_0000000000.bin").writeBytes(byteArrayOf(0x53, 0x4C, 0x56, 0x33, 1, 2, 3))
            gate.putDoorbell(dev, 7L, FakeDoorbell("db7-again"))
            val readErrAction = spool.onSlab(dev, resetSlab0)
            assertEquals("storage_read_failed", readErrAction.rejectedReason)
            assertEquals(-1L, readErrAction.ackSeq)
            assertTrue(GarminAckGate.isAckCeilingAction(readErrAction))
            assertNotNull(gate.applyAckCeiling(dev, readErrAction.ackSeq).doorbell)
        } finally {
            dir.deleteRecursively()
        }
    }
}
