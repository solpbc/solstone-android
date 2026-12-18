// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.watch.courier.GarminSlabSpool
import app.solstone.platform.work.PublishBundleResult
import java.util.concurrent.ConcurrentHashMap

internal fun mapWatchPublishResult(result: PublishBundleResult): GarminSlabSpool.CommitOutcome =
    when (result) {
        is PublishBundleResult.Ack -> GarminSlabSpool.CommitOutcome.Committed
        is PublishBundleResult.Conflict -> GarminSlabSpool.CommitOutcome.Conflict
        is PublishBundleResult.VersionMismatch -> GarminSlabSpool.CommitOutcome.Failed("version_mismatch")
        is PublishBundleResult.Rejected -> GarminSlabSpool.CommitOutcome.Failed(result.reason)
    }

/**
 * Pure-JVM per-device ACK ceiling tracker and pending doorbell/cold-ACK store.
 *
 * Uses [ConcurrentHashMap] so `shouldSendAck` can be checked safely from the main thread
 * while all mutations from incoming slabs and cold-ACK flushes run on the courier IO executor.
 */
internal class GarminAckGate<Doorbell : Any, Cold : Any> {
    data class Tracked<T : Any>(
        val ackSeq: Long,
        val payload: T,
    )

    data class Cancelled<Doorbell : Any, Cold : Any>(
        val doorbell: Doorbell?,
        val coldAck: Cold?,
    )

    private val latestAllowedAckSeq = ConcurrentHashMap<Long, Long>()
    private val pendingDoorbells = ConcurrentHashMap<Long, Tracked<Doorbell>>()
    private val pendingColdAcks = ConcurrentHashMap<Long, Tracked<Cold>>()

    fun applyAckCeiling(deviceId: Long, maxAllowedAckSeq: Long): Cancelled<Doorbell, Cold> {
        latestAllowedAckSeq[deviceId] = maxAllowedAckSeq
        var removedDoorbell: Doorbell? = null
        pendingDoorbells.computeIfPresent(deviceId) { _, existing ->
            if (existing.ackSeq > maxAllowedAckSeq) {
                removedDoorbell = existing.payload
                null
            } else {
                existing
            }
        }
        var removedCold: Cold? = null
        pendingColdAcks.computeIfPresent(deviceId) { _, existing ->
            if (existing.ackSeq > maxAllowedAckSeq) {
                removedCold = existing.payload
                null
            } else {
                existing
            }
        }
        return Cancelled(removedDoorbell, removedCold)
    }

    fun shouldSendAck(deviceId: Long, ackSeq: Long): Boolean {
        if (ackSeq < 0L) return true
        val ceiling = latestAllowedAckSeq[deviceId] ?: return true
        return ackSeq <= ceiling
    }

    /**
     * Stores [entry] as the pending cold ACK for [deviceId] unless [ackSeq] is already above the
     * device's allowed ceiling. Returns any entry whose completion must now be released (either
     * [entry] itself when rejected, or the displaced previous entry).
     */
    fun putColdAck(deviceId: Long, ackSeq: Long, entry: Cold): Cold? {
        if (!shouldSendAck(deviceId, ackSeq)) return entry
        return pendingColdAcks.put(deviceId, Tracked(ackSeq, entry))?.payload
    }

    fun takeAllColdAcks(): List<Pair<Long, Tracked<Cold>>> {
        val out = ArrayList<Pair<Long, Tracked<Cold>>>()
        val keys = pendingColdAcks.keys.toList()
        for (key in keys) {
            val removed = pendingColdAcks.remove(key) ?: continue
            out.add(key to removed)
        }
        return out
    }

    fun removeDoorbell(deviceId: Long): Doorbell? =
        pendingDoorbells.remove(deviceId)?.payload

    fun removeDoorbellIfSame(deviceId: Long, entry: Doorbell): Boolean {
        var removed = false
        pendingDoorbells.computeIfPresent(deviceId) { _, existing ->
            if (existing.payload === entry) {
                removed = true
                null
            } else {
                existing
            }
        }
        return removed
    }

    fun putDoorbell(deviceId: Long, ackSeq: Long, entry: Doorbell): Doorbell? =
        pendingDoorbells.put(deviceId, Tracked(ackSeq, entry))?.payload

    fun currentDoorbell(deviceId: Long): Tracked<Doorbell>? = pendingDoorbells[deviceId]

    fun currentColdAck(deviceId: Long): Tracked<Cold>? = pendingColdAcks[deviceId]

    companion object {
        private val MALFORMED_FRAME_REASONS = setOf(
            "not_slv3",
            "tag_mismatch",
            "version_mismatch",
        )

        fun isAckCeilingAction(action: GarminSlabSpool.SlabAction): Boolean =
            action.rejectedReason !in MALFORMED_FRAME_REASONS
    }
}
