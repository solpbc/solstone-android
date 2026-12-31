// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.Properties

/**
 * Durable, crash-safe phone-side SLV3 slab spool and segment assembler.
 *
 * Durability invariants:
 * - Every valid slab is written atomically (`tmp` + `fsync` + rename) before any cumulative ACK advances.
 * - A segment's closing slab is never acknowledged until `commitBundle` confirms durable phone custody.
 * - When the watch rewinds to sequence 0 after a lost reply, each replayed slab is verified canonically
 *   against held open slabs or committed prefix digests (ignoring only volatile header flags `0x1C`)
 *   before advancing the ACK past it or sealing prior open segments.
 * - Conflicting payloads under a reused `(deviceId, segEpochSec, segId)` are preserved under a
 *   deterministic SHA-256-disambiguated `bundleId` rather than silently dropped or spliced.
 * - Duplicate retransmissions are idempotent; out-of-order slabs are held without skipping gaps.
 * - Unsealed segments superseded by a newer `segId` (watch reboot/crash) are recovered as partial
 *   segments stamped with their actual elapsed duration rather than dropped or marked full 300s.
 * - An answer covers a slab only if this phone has it or the watch says it is confirmed already. The one
 *   exception is a guess for watch apps that can't say (`watchCameRoundTo`).
 * - The end of a segment whose start went to another phone becomes a segment of its own through `restOf`.
 *   What isn't in it is kept in `aside_*`, which nothing deletes.
 */
class GarminSlabSpool(
    private val rootDir: File,
    private val restOf: (ByteArray) -> Rest? = { null },
    private val onSetAside: () -> Unit = {},
    private val commitBundle: (DecodedBundle) -> CommitOutcome,
) {
    /**
     * The end of a clip as a clip of its own. [skippedMs] is how much of the clip came before it, and
     * [leftOut] says that some of what was received isn't in [audio].
     */
    class Rest(val skippedMs: Long, val lengthMs: Long, val leftOut: Boolean, val audio: ByteArray)

    sealed interface CommitOutcome {
        data object Committed : CommitOutcome
        data object Duplicate : CommitOutcome
        data object Conflict : CommitOutcome
        data class Failed(val reason: String) : CommitOutcome
    }

    data class SlabAction(
        val ackSeq: Long,
        val shouldAck: Boolean,
        val isBgOrigin: Boolean,
        val isMorePending: Boolean,
        val watchProtoVer: Int,
        val segmentsCommitted: Int,
        val rejectedReason: String? = null,
        val queueDrained: Boolean = false,
        /** The slab is held, but nothing says where to start, so the watch gets no answer. */
        val heldWithoutStart: Boolean = false,
    )

    private data class PrefixDigest(
        val seq: Long,
        val sha256: String,
        val isSegEnd: Boolean,
    )

    private data class DeviceState(
        val contiguousAckSeq: Long = -1L,
        val replayVerifiedSeq: Long? = null,
        val replayBaseSeq: Long = -1L,
        val replayPhase: Int = 0,
        val replayGen: Long = 0L,
        val prefixDigests: List<PrefixDigest> = emptyList(),
    )

    private class StateBox(
        var current: DeviceState,
        var persisted: DeviceState,
    )

    private class LoadedSlab(
        val file: File,
        val segDir: File,
        val parsed: GarminSlv3Protocol.Slv3Slab,
        val raw: ByteArray,
    )

    private sealed interface OpenSlabLookup {
        data class Found(val loaded: LoadedSlab) : OpenSlabLookup
        data object Missing : OpenSlabLookup
        data object ReadError : OpenSlabLookup
    }

    private sealed interface HeldSlabLookup {
        data class Open(val loaded: LoadedSlab) : HeldSlabLookup
        data class Committed(val sha256: String, val isSegEnd: Boolean) : HeldSlabLookup
        data object Missing : HeldSlabLookup
        data object ReadError : HeldSlabLookup
    }

    private enum class SegmentCommitStatus {
        COMMITTED,
        SKIPPED,
        FAILED,
        READ_FAILED,
        STATE_WRITE_FAILED,
        STORAGE_UNAVAILABLE,
    }

    private data class AdvanceResult(
        val cursor: Long,
        val committed: Int,
        val errorReason: String?,
    )

    private data class TransitionResult(
        val committed: Int,
        val errorReason: String?,
    )

    private class SpoolIOException(val reason: String) : Exception(reason)

    private val lock = Any()

    internal var readValidatedSlabCountForTest: Long = 0L
        private set

    fun onSlab(deviceId: Long, rawSlab: ByteArray): SlabAction = synchronized(lock) {
        val parsed = GarminSlv3Protocol.parseSlv3(rawSlab)
            ?: return@synchronized SlabAction(-1L, false, false, false, -1, 0, "not_slv3")
        if (!parsed.tagOk) {
            return@synchronized rejectedAction("tag_mismatch", -1L, parsed, 0)
        }
        if (parsed.protoVer != GarminSlv3Protocol.PROTO_VERSION) {
            return@synchronized rejectedAction("version_mismatch", -1L, parsed, 0)
        }

        val devDir = File(rootDir, "dev_$deviceId")
        try {
            ensureDir(devDir, "storage_unavailable")
        } catch (e: SpoolIOException) {
            return@synchronized rejectedAction(e.reason, -1L, parsed, 0)
        }

        val initialState = try {
            readState(devDir)
        } catch (e: SpoolIOException) {
            return@synchronized rejectedAction(e.reason, -1L, parsed, 0)
        }
        val box = StateBox(initialState, initialState)
        var committed = 0

        // Complete any interrupted two-phase replay transition before handling the incoming slab.
        if (box.current.replayPhase == 1 || box.current.replayPhase == 2) {
            val res = completeReplayTransition(devDir, deviceId, box)
            committed += res.committed
            if (res.errorReason != null) {
                val ack = if (parsed.seq == 0L) -1L else effectiveAckSeq(box.persisted)
                return@synchronized rejectedAction(res.errorReason, ack, parsed, committed)
            }
        }

        // Sweep any leftover replay staging entries while idle.
        if (box.current.replayPhase == 0 && box.current.replayVerifiedSeq == null) {
            try {
                removeInactiveReplayEntries(devDir, keeping = null)
            } catch (e: SpoolIOException) {
                val ack = if (parsed.seq == 0L) -1L else effectiveAckSeq(box.persisted)
                return@synchronized rejectedAction(e.reason, ack, parsed, committed)
            }
        }

        // Sequence 0 when the spool already holds state (including contiguousAckSeq == 0 or mid-replay).
        if (box.current.contiguousAckSeq >= 0L && parsed.seq == 0L) {
            return@synchronized handleSeqZero(devDir, deviceId, parsed, rawSlab, box, committed)
        }

        // Active replay verification for seq > 0.
        if (box.current.replayVerifiedSeq != null && parsed.seq > 0L) {
            return@synchronized handleActiveReplay(devDir, deviceId, parsed, rawSlab, box, committed)
        }

        // Where to start, for a phone with no memory of this watch or one that was away while another
        // phone confirmed slabs. The watch has let go of all it says is confirmed.
        val noMemory = box.current.contiguousAckSeq < 0L
        try {
            val startsHere = parsed.seq == 0L || parsed.isFirstUnconfirmed ||
                (noMemory && watchCameRoundTo(devDir, parsed))
            if (startsHere && (noMemory || box.current.contiguousAckSeq < parsed.seq - 1L)) {
                if (holdsOlderNumbers(devDir, parsed)) {
                    val sealed = sealOpenSegments(devDir, deviceId, box, startedBefore = parsed.segEpochSec)
                    committed += sealed.committed
                    if (sealed.errorReason != null) throw SpoolIOException(sealed.errorReason)
                }
                box.current = box.current.copy(contiguousAckSeq = parsed.seq - 1L)
            }
        } catch (e: SpoolIOException) {
            return@synchronized rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
        }

        // Duplicate of already-acknowledged slab during normal operation.
        if (parsed.seq <= box.current.contiguousAckSeq) {
            when (val held = lookupHeldSlab(devDir, parsed.seq, box.current)) {
                is HeldSlabLookup.Open -> {
                    if (!GarminSlv3Protocol.slabsCanonicallyEqual(held.loaded.raw, rawSlab)) {
                        return@synchronized rejectedAction("slab_conflict", -1L, parsed, committed)
                    }
                }
                is HeldSlabLookup.Committed -> {
                    if (GarminSlv3Protocol.canonicalSlabSha256(rawSlab) != held.sha256) {
                        return@synchronized rejectedAction("slab_conflict", -1L, parsed, committed)
                    }
                }
                HeldSlabLookup.ReadError -> {
                    return@synchronized rejectedAction("storage_read_failed", effectiveAckSeq(box.persisted), parsed, committed)
                }
                HeldSlabLookup.Missing -> Unit
            }
            return@synchronized okAction(parsed, box.persisted, committed)
        }

        // Normal operation (or fresh-device fallthrough): parsed.seq > contiguousAckSeq.
        val expectedSegKey = segmentKey(parsed.segId, parsed.segEpochSec)
        val failAck = if (parsed.seq == 0L) -1L else effectiveAckSeq(box.persisted)
        when (val existing = lookupOpenSlab(devDir, parsed.seq)) {
            OpenSlabLookup.ReadError -> {
                return@synchronized rejectedAction("storage_read_failed", failAck, parsed, committed)
            }
            is OpenSlabLookup.Found -> {
                if (existing.loaded.segDir.name != expectedSegKey ||
                    !GarminSlv3Protocol.slabsCanonicallyEqual(existing.loaded.raw, rawSlab)
                ) {
                    return@synchronized rejectedAction("slab_conflict", failAck, parsed, committed)
                }
                // Canonically equal staged slab already exists; still advance/seal.
            }
            OpenSlabLookup.Missing -> {
                val segDir = File(devDir, expectedSegKey)
                val slabFile = File(segDir, slabFileName(parsed.seq))
                try {
                    ensureDir(segDir, "slab_write_failed")
                    writeAtomic(slabFile, rawSlab, "slab_write_failed")
                } catch (e: SpoolIOException) {
                    return@synchronized rejectedAction(e.reason, failAck, parsed, committed)
                }
            }
        }

        val adv = advanceContiguousAndSeal(devDir, deviceId, box)
        committed += adv.committed
        if (adv.errorReason != null) {
            val errAck = if (parsed.seq == 0L && box.persisted.contiguousAckSeq < 0L) -1L else effectiveAckSeq(box.persisted)
            return@synchronized rejectedAction(adv.errorReason, errAck, parsed, committed)
        }
        val nextState = prunePrefixDigestsIfEligible(box.current.copy(contiguousAckSeq = adv.cursor))
        box.current = nextState
        if (nextState != box.persisted) {
            try {
                writeState(devDir, nextState)
                box.persisted = nextState
            } catch (e: SpoolIOException) {
                val errAck = if (parsed.seq == 0L && box.persisted.contiguousAckSeq < 0L) -1L else effectiveAckSeq(box.persisted)
                return@synchronized rejectedAction(e.reason, errAck, parsed, committed)
            }
        }
        okAction(parsed, box.persisted, committed)
    }

    fun currentAckSeq(deviceId: Long): Long = synchronized(lock) {
        val devDir = File(rootDir, "dev_$deviceId")
        try {
            if (!devDir.exists()) return@synchronized -1L
            if (!devDir.isDirectory) return@synchronized -1L
            effectiveAckSeq(readState(devDir))
        } catch (_: SpoolIOException) {
            -1L
        } catch (_: SecurityException) {
            -1L
        }
    }

    private fun handleSeqZero(
        devDir: File,
        deviceId: Long,
        parsed: GarminSlv3Protocol.Slv3Slab,
        rawSlab: ByteArray,
        box: StateBox,
        committedSoFar: Int,
    ): SlabAction {
        var committed = committedSoFar
        val held = lookupHeldSlab(devDir, 0L, box.current)
        val isMatch = when (held) {
            HeldSlabLookup.ReadError -> return rejectedAction("storage_read_failed", -1L, parsed, committed)
            HeldSlabLookup.Missing -> false
            is HeldSlabLookup.Open -> GarminSlv3Protocol.slabsCanonicallyEqual(held.loaded.raw, rawSlab)
            is HeldSlabLookup.Committed -> GarminSlv3Protocol.canonicalSlabSha256(rawSlab) == held.sha256
        }

        if (!isMatch) {
            // Genuine reset or divergence at seq 0: stage into a new replay generation before persisting state.
            val newGen = box.current.replayGen + 1L
            val newReplayDir = replayDir(devDir, newGen)
            try {
                removeItemIfPresent(newReplayDir)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, -1L, parsed, committed)
            }
            try {
                ensureDir(newReplayDir, "slab_write_failed")
                writeAtomic(File(newReplayDir, slabFileName(0L)), rawSlab, "slab_write_failed")
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, -1L, parsed, committed)
            }
            val nextState = box.current.copy(
                replayBaseSeq = -1L,
                replayVerifiedSeq = null,
                replayPhase = 1,
                replayGen = newGen,
            )
            try {
                writeState(devDir, nextState)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, -1L, parsed, committed)
            }
            box.current = nextState
            box.persisted = nextState
            try {
                removeInactiveReplayEntries(devDir, keeping = newReplayDir.name)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, -1L, parsed, committed)
            }
            val res = completeReplayTransition(devDir, deviceId, box)
            committed += res.committed
            if (res.errorReason != null) {
                return rejectedAction(res.errorReason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            return okAction(parsed, box.persisted, committed)
        }

        // Canonical match at seq 0.
        if (box.current.contiguousAckSeq == 0L) {
            val nextState = box.current.copy(
                replayVerifiedSeq = null,
                replayBaseSeq = -1L,
                replayPhase = 0,
                replayGen = 0L,
            )
            if (nextState != box.persisted) {
                try {
                    writeState(devDir, nextState)
                } catch (e: SpoolIOException) {
                    return rejectedAction(e.reason, -1L, parsed, committed)
                }
                box.current = nextState
                box.persisted = nextState
            }
            try {
                removeInactiveReplayEntries(devDir, keeping = null)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            return okAction(parsed, box.persisted, committed)
        }

        // contiguousAckSeq > 0: enter (or restart) replay verification in a fresh generation.
        val newGen = box.current.replayGen + 1L
        val newReplayDir = replayDir(devDir, newGen)
        try {
            removeItemIfPresent(newReplayDir)
        } catch (e: SpoolIOException) {
            return rejectedAction(e.reason, -1L, parsed, committed)
        }
        val newBaseSeq = when (held) {
            is HeldSlabLookup.Committed -> {
                if (held.isSegEnd) {
                    0L
                } else {
                    try {
                        ensureDir(newReplayDir, "slab_write_failed")
                        writeAtomic(File(newReplayDir, slabFileName(0L)), rawSlab, "slab_write_failed")
                    } catch (e: SpoolIOException) {
                        return rejectedAction(e.reason, -1L, parsed, committed)
                    }
                    -1L
                }
            }
            is HeldSlabLookup.Open -> -1L
            HeldSlabLookup.Missing, HeldSlabLookup.ReadError -> {
                return rejectedAction("storage_read_failed", -1L, parsed, committed)
            }
        }
        val nextState = box.current.copy(
            replayVerifiedSeq = 0L,
            replayBaseSeq = newBaseSeq,
            replayPhase = 0,
            replayGen = newGen,
        )
        try {
            writeState(devDir, nextState)
        } catch (e: SpoolIOException) {
            return rejectedAction(e.reason, -1L, parsed, committed)
        }
        box.current = nextState
        box.persisted = nextState
        try {
            removeInactiveReplayEntries(devDir, keeping = newReplayDir.name)
        } catch (e: SpoolIOException) {
            return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
        }
        return okAction(parsed, box.persisted, committed)
    }

    private fun handleActiveReplay(
        devDir: File,
        deviceId: Long,
        parsed: GarminSlv3Protocol.Slv3Slab,
        rawSlab: ByteArray,
        box: StateBox,
        committedSoFar: Int,
    ): SlabAction {
        var committed = committedSoFar
        val verifiedSeq = box.current.replayVerifiedSeq
            ?: return rejectedAction("storage_read_failed", -1L, parsed, committed)
        val activeReplayDir = replayDir(devDir, box.current.replayGen)

        if (parsed.seq <= verifiedSeq) {
            return when (val held = lookupHeldSlab(devDir, parsed.seq, box.current)) {
                is HeldSlabLookup.Open -> {
                    if (GarminSlv3Protocol.slabsCanonicallyEqual(held.loaded.raw, rawSlab)) {
                        okAction(parsed, box.persisted, committed)
                    } else {
                        rejectedAction("replay_slab_mismatch", -1L, parsed, committed)
                    }
                }
                is HeldSlabLookup.Committed -> {
                    if (GarminSlv3Protocol.canonicalSlabSha256(rawSlab) == held.sha256) {
                        okAction(parsed, box.persisted, committed)
                    } else {
                        rejectedAction("replay_slab_mismatch", -1L, parsed, committed)
                    }
                }
                HeldSlabLookup.Missing -> rejectedAction("replay_slab_mismatch", -1L, parsed, committed)
                HeldSlabLookup.ReadError -> rejectedAction("storage_read_failed", effectiveAckSeq(box.persisted), parsed, committed)
            }
        }

        if (parsed.seq > verifiedSeq + 1L) {
            val replayFile = File(activeReplayDir, slabFileName(parsed.seq))
            val existing = try {
                readOptionalValidatedSlabInOptionalDir(activeReplayDir, replayFile, parsed.seq)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            if (existing != null) {
                if (!GarminSlv3Protocol.slabsCanonicallyEqual(existing.raw, rawSlab)) {
                    return rejectedAction("replay_slab_mismatch", effectiveAckSeq(box.persisted), parsed, committed)
                }
            } else {
                try {
                    ensureDir(activeReplayDir, "slab_write_failed")
                    writeAtomic(replayFile, rawSlab, "slab_write_failed")
                } catch (e: SpoolIOException) {
                    return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                }
            }
            return SlabAction(
                ackSeq = verifiedSeq,
                shouldAck = (parsed.isAckReq || parsed.isBgOrigin) && verifiedSeq >= 0L,
                isBgOrigin = parsed.isBgOrigin,
                isMorePending = parsed.isMorePending,
                watchProtoVer = parsed.protoVer,
                segmentsCommitted = committed,
                rejectedReason = null,
                queueDrained = false,
            )
        }

        // parsed.seq == verifiedSeq + 1: verify contiguously while nextSeq <= contiguousAckSeq.
        var workState = box.current
        var nextSeq = verifiedSeq + 1L
        while (nextSeq <= workState.contiguousAckSeq) {
            val candidateRaw = if (nextSeq == parsed.seq) {
                rawSlab
            } else {
                val stagedFile = File(activeReplayDir, slabFileName(nextSeq))
                val staged = try {
                    readOptionalValidatedSlabInOptionalDir(activeReplayDir, stagedFile, nextSeq)
                } catch (e: SpoolIOException) {
                    return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                }
                staged?.raw ?: break
            }

            val held = lookupHeldSlab(devDir, nextSeq, workState)
            var matched = false
            when (held) {
                HeldSlabLookup.ReadError -> {
                    return rejectedAction("storage_read_failed", effectiveAckSeq(box.persisted), parsed, committed)
                }
                is HeldSlabLookup.Open -> {
                    if (GarminSlv3Protocol.slabsCanonicallyEqual(held.loaded.raw, candidateRaw)) {
                        workState = workState.copy(replayVerifiedSeq = nextSeq)
                        matched = true
                    }
                }
                is HeldSlabLookup.Committed -> {
                    if (GarminSlv3Protocol.canonicalSlabSha256(candidateRaw) == held.sha256) {
                        if (!held.isSegEnd && nextSeq == parsed.seq) {
                            try {
                                ensureDir(activeReplayDir, "slab_write_failed")
                                writeAtomic(File(activeReplayDir, slabFileName(nextSeq)), candidateRaw, "slab_write_failed")
                            } catch (e: SpoolIOException) {
                                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                            }
                        }
                        workState = workState.copy(
                            replayVerifiedSeq = nextSeq,
                            replayBaseSeq = if (held.isSegEnd) nextSeq else workState.replayBaseSeq,
                        )
                        matched = true
                    }
                }
                HeldSlabLookup.Missing -> Unit
            }
            if (!matched) {
                // Divergence at nextSeq: materialize open prefix slabs and verify committed prefix slabs.
                var k = workState.replayBaseSeq + 1L
                while (k < nextSeq) {
                    when (val prefixHeld = lookupHeldSlab(devDir, k, workState)) {
                        is HeldSlabLookup.Open -> {
                            try {
                                ensureDir(activeReplayDir, "slab_write_failed")
                                writeAtomic(
                                    File(activeReplayDir, slabFileName(k)),
                                    prefixHeld.loaded.raw,
                                    "slab_write_failed",
                                )
                            } catch (e: SpoolIOException) {
                                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                            }
                        }
                        is HeldSlabLookup.Committed -> {
                            val prefixFile = File(activeReplayDir, slabFileName(k))
                            val staged = try {
                                readOptionalValidatedSlabInOptionalDir(activeReplayDir, prefixFile, k)
                            } catch (_: SpoolIOException) {
                                return rejectedAction("storage_read_failed", effectiveAckSeq(box.persisted), parsed, committed)
                            }
                            if (staged == null || GarminSlv3Protocol.canonicalSlabSha256(staged.raw) != prefixHeld.sha256) {
                                return rejectedAction("storage_read_failed", effectiveAckSeq(box.persisted), parsed, committed)
                            }
                        }
                        HeldSlabLookup.Missing, HeldSlabLookup.ReadError -> {
                            return rejectedAction("storage_read_failed", effectiveAckSeq(box.persisted), parsed, committed)
                        }
                    }
                    k += 1L
                }
                try {
                    ensureDir(activeReplayDir, "slab_write_failed")
                    writeAtomic(File(activeReplayDir, slabFileName(nextSeq)), candidateRaw, "slab_write_failed")
                } catch (e: SpoolIOException) {
                    return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                }
                val phase1State = workState.copy(replayPhase = 1)
                try {
                    writeState(devDir, phase1State)
                } catch (e: SpoolIOException) {
                    return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                }
                box.current = phase1State
                box.persisted = phase1State
                val res = completeReplayTransition(devDir, deviceId, box)
                committed += res.committed
                if (res.errorReason != null) {
                    return rejectedAction(res.errorReason, effectiveAckSeq(box.persisted), parsed, committed)
                }
                return okAction(parsed, box.persisted, committed)
            }
            nextSeq += 1L
        }

        // Loop finished without divergence.
        if (workState.replayVerifiedSeq == workState.contiguousAckSeq) {
            val replaySlabs = try {
                listReplaySlabs(activeReplayDir)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            val hasHigher = replaySlabs.any { it.parsed.seq > workState.contiguousAckSeq }
            if (hasHigher) {
                val phase2State = workState.copy(
                    replayBaseSeq = workState.contiguousAckSeq,
                    replayVerifiedSeq = null,
                    replayPhase = 2,
                )
                try {
                    writeState(devDir, phase2State)
                } catch (e: SpoolIOException) {
                    return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                }
                box.current = phase2State
                box.persisted = phase2State
                val res = completeReplayTransition(devDir, deviceId, box)
                committed += res.committed
                if (res.errorReason != null) {
                    return rejectedAction(res.errorReason, effectiveAckSeq(box.persisted), parsed, committed)
                }
                return okAction(parsed, box.persisted, committed)
            }

            val doneState = prunePrefixDigestsIfEligible(
                workState.copy(
                    replayVerifiedSeq = null,
                    replayBaseSeq = -1L,
                    replayPhase = 0,
                    replayGen = 0L,
                ),
            )
            try {
                writeState(devDir, doneState)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            box.current = doneState
            box.persisted = doneState
            try {
                removeInactiveReplayEntries(devDir, keeping = null)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            return okAction(parsed, box.persisted, committed)
        }

        // Still mid-replay (replayVerifiedSeq < contiguousAckSeq).
        try {
            writeState(devDir, workState)
        } catch (e: SpoolIOException) {
            return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
        }
        box.current = workState
        box.persisted = workState

        val currentVerified = workState.replayVerifiedSeq
        if (currentVerified != null) {
            val replayEntries = try {
                listReplaySlabEntries(activeReplayDir)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            val openSeqs = try {
                openSlabSequences(devDir)
            } catch (e: SpoolIOException) {
                return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
            }
            for ((seq, file) in replayEntries) {
                if (seq <= currentVerified && (seq <= workState.replayBaseSeq || seq in openSeqs)) {
                    try {
                        removeItemIfPresent(file)
                    } catch (e: SpoolIOException) {
                        return rejectedAction(e.reason, effectiveAckSeq(box.persisted), parsed, committed)
                    }
                }
            }
        }
        return okAction(parsed, box.persisted, committed)
    }

    private fun completeReplayTransition(devDir: File, deviceId: Long, box: StateBox): TransitionResult {
        var committed = 0

        if (box.current.replayPhase == 1) {
            val sealed = sealOpenSegments(devDir, deviceId, box)
            committed += sealed.committed
            if (sealed.errorReason != null) {
                return TransitionResult(committed, sealed.errorReason)
            }
            val phase2State = box.current.copy(replayPhase = 2, replayVerifiedSeq = null)
            try {
                writeState(devDir, phase2State)
            } catch (e: SpoolIOException) {
                return TransitionResult(committed, e.reason)
            }
            box.current = phase2State
            box.persisted = phase2State
        }

        if (box.current.replayPhase == 2) {
            val activeReplayDir = replayDir(devDir, box.current.replayGen)
            val replaySlabs = try {
                listReplaySlabs(activeReplayDir)
            } catch (e: SpoolIOException) {
                return TransitionResult(committed, e.reason)
            }

            // Pre-scan pass before moving or writing any file so conflicts unwind cleanly without deadlocking.
            for (loaded in replaySlabs) {
                if (loaded.parsed.seq <= box.current.replayBaseSeq) continue
                val expectedSegKey = segmentKey(loaded.parsed.segId, loaded.parsed.segEpochSec)
                when (val existing = lookupOpenSlab(devDir, loaded.parsed.seq)) {
                    OpenSlabLookup.ReadError -> return TransitionResult(committed, "storage_read_failed")
                    is OpenSlabLookup.Found -> {
                        if (existing.loaded.segDir.name != expectedSegKey ||
                            !GarminSlv3Protocol.slabsCanonicallyEqual(existing.loaded.raw, loaded.raw)
                        ) {
                            val newAck = box.current.replayBaseSeq
                            val unwound = prunePrefixDigestsIfEligible(
                                box.current.copy(
                                    contiguousAckSeq = newAck,
                                    prefixDigests = box.current.prefixDigests.filter { it.seq <= newAck },
                                    replayPhase = 0,
                                    replayVerifiedSeq = null,
                                    replayBaseSeq = -1L,
                                    replayGen = 0L,
                                ),
                            )
                            try {
                                writeState(devDir, unwound)
                            } catch (e: SpoolIOException) {
                                return TransitionResult(committed, e.reason)
                            }
                            box.current = unwound
                            box.persisted = unwound
                            try {
                                removeInactiveReplayEntries(devDir, keeping = null)
                            } catch (e: SpoolIOException) {
                                return TransitionResult(committed, e.reason)
                            }
                            return TransitionResult(committed, "slab_conflict")
                        }
                    }
                    OpenSlabLookup.Missing -> Unit
                }
            }

            // Apply pass.
            for (loaded in replaySlabs) {
                if (loaded.parsed.seq <= box.current.replayBaseSeq) {
                    try {
                        removeItemIfPresent(loaded.file)
                    } catch (e: SpoolIOException) {
                        return TransitionResult(committed, e.reason)
                    }
                    continue
                }
                val segDir = File(devDir, segmentKey(loaded.parsed.segId, loaded.parsed.segEpochSec))
                val destFile = File(segDir, slabFileName(loaded.parsed.seq))
                val existingDest = try {
                    readOptionalValidatedSlabInOptionalDir(segDir, destFile, loaded.parsed.seq)
                } catch (e: SpoolIOException) {
                    return TransitionResult(committed, e.reason)
                }
                if (existingDest == null) {
                    try {
                        ensureDir(segDir, "slab_write_failed")
                        writeAtomic(destFile, loaded.raw, "slab_write_failed")
                    } catch (e: SpoolIOException) {
                        return TransitionResult(committed, e.reason)
                    }
                }
                try {
                    removeItemIfPresent(loaded.file)
                } catch (e: SpoolIOException) {
                    return TransitionResult(committed, e.reason)
                }
            }

            try {
                removeItemIfPresent(activeReplayDir)
            } catch (e: SpoolIOException) {
                return TransitionResult(committed, e.reason)
            }

            val newAck = box.current.replayBaseSeq
            val doneState = prunePrefixDigestsIfEligible(
                box.current.copy(
                    contiguousAckSeq = newAck,
                    prefixDigests = box.current.prefixDigests.filter { it.seq <= newAck },
                    replayPhase = 0,
                    replayVerifiedSeq = null,
                    replayBaseSeq = -1L,
                    replayGen = 0L,
                ),
            )
            try {
                writeState(devDir, doneState)
            } catch (e: SpoolIOException) {
                return TransitionResult(committed, e.reason)
            }
            box.current = doneState
            box.persisted = doneState

            val adv = advanceContiguousAndSeal(devDir, deviceId, box)
            committed += adv.committed
            if (adv.errorReason != null) {
                return TransitionResult(committed, adv.errorReason)
            }
            val finalState = prunePrefixDigestsIfEligible(box.current.copy(contiguousAckSeq = adv.cursor))
            box.current = finalState
            if (finalState != box.persisted) {
                try {
                    writeState(devDir, finalState)
                } catch (e: SpoolIOException) {
                    return TransitionResult(committed, e.reason)
                }
                box.persisted = finalState
            }
        }

        return TransitionResult(committed, null)
    }

    private fun advanceContiguousAndSeal(devDir: File, deviceId: Long, box: StateBox): AdvanceResult {
        val segDirs = try {
            segmentDirectories(devDir)
        } catch (e: SpoolIOException) {
            return AdvanceResult(box.current.contiguousAckSeq, 0, e.reason)
        }
        // Index slab filenames once without reading already-ACKed slab payloads.
        // Preserve oldest-first segment directory order for deterministic orphan sealing.
        val dirSeqs = LinkedHashMap<File, MutableSet<Long>>(segDirs.size)
        val slabFiles = HashMap<Long, Pair<File, File>>()
        for (segDir in segDirs) {
            val files = try {
                segDir.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: return AdvanceResult(box.current.contiguousAckSeq, 0, "storage_read_failed")
            val seqs = HashSet<Long>(files.size)
            for (f in files) {
                val name = f.name
                if (!name.startsWith("slab_") || !name.endsWith(".bin")) continue
                val seq = parseSlabSeq(name)
                    ?: return AdvanceResult(box.current.contiguousAckSeq, 0, "storage_read_failed")
                if (slabFiles.containsKey(seq)) {
                    return AdvanceResult(box.current.contiguousAckSeq, 0, "storage_read_failed")
                }
                slabFiles[seq] = segDir to f
                seqs.add(seq)
            }
            dirSeqs[segDir] = seqs
        }

        var cursor = box.current.contiguousAckSeq
        var committed = 0
        while (true) {
            val nextSeq = cursor + 1L
            val entry = slabFiles[nextSeq] ?: break
            val (segDir, slabFile) = entry
            val loaded = try {
                readValidatedSlab(slabFile, nextSeq, segDir)
            } catch (e: SpoolIOException) {
                return AdvanceResult(cursor, committed, e.reason)
            }
            val slab = loaded.parsed

            val orphanDirs = dirSeqs.keys.filter { it.name != segDir.name }
            var orphanCommitFailed = false
            for (oldDir in orphanDirs) {
                val oldSeqs = dirSeqs[oldDir] ?: continue
                if (oldSeqs.isEmpty()) {
                    try {
                        removeItemIfPresent(oldDir)
                    } catch (e: SpoolIOException) {
                        return AdvanceResult(cursor, committed, e.reason)
                    }
                    dirSeqs.remove(oldDir)
                    continue
                }
                if (oldSeqs.all { it <= cursor }) {
                    when (
                        commitSegmentDir(
                            devDir = devDir,
                            segDir = oldDir,
                            deviceId = deviceId,
                            maxSeq = cursor,
                            forcedPartial = true,
                            recordPrefixDigests = true,
                            committedCursor = cursor,
                            box = box,
                        )
                    ) {
                        SegmentCommitStatus.COMMITTED -> {
                            committed++
                            dirSeqs.remove(oldDir)?.forEach { slabFiles.remove(it) }
                        }
                        SegmentCommitStatus.SKIPPED -> {
                            dirSeqs.remove(oldDir)?.forEach { slabFiles.remove(it) }
                        }
                        SegmentCommitStatus.FAILED -> {
                            orphanCommitFailed = true
                            break
                        }
                        SegmentCommitStatus.READ_FAILED -> return AdvanceResult(cursor, committed, "storage_read_failed")
                        SegmentCommitStatus.STATE_WRITE_FAILED -> return AdvanceResult(cursor, committed, "state_write_failed")
                        SegmentCommitStatus.STORAGE_UNAVAILABLE -> return AdvanceResult(cursor, committed, "storage_unavailable")
                    }
                }
            }
            if (orphanCommitFailed) break

            if (slab.isSegEnd) {
                when (
                    commitSegmentDir(
                        devDir = devDir,
                        segDir = segDir,
                        deviceId = deviceId,
                        maxSeq = nextSeq,
                        forcedPartial = slab.isSegPartial,
                        recordPrefixDigests = true,
                        committedCursor = nextSeq,
                        box = box,
                    )
                ) {
                    SegmentCommitStatus.COMMITTED -> {
                        committed++
                        dirSeqs.remove(segDir)?.forEach { slabFiles.remove(it) }
                    }
                    SegmentCommitStatus.SKIPPED -> {
                        dirSeqs.remove(segDir)?.forEach { slabFiles.remove(it) }
                    }
                    SegmentCommitStatus.FAILED -> {
                        // Custody commit failed; do not advance ACK past nextSeq so the watch retries.
                        break
                    }
                    SegmentCommitStatus.READ_FAILED -> return AdvanceResult(cursor, committed, "storage_read_failed")
                    SegmentCommitStatus.STATE_WRITE_FAILED -> return AdvanceResult(cursor, committed, "state_write_failed")
                    SegmentCommitStatus.STORAGE_UNAVAILABLE -> return AdvanceResult(cursor, committed, "storage_unavailable")
                }
            }
            cursor = nextSeq
        }
        return AdvanceResult(cursor, committed, null)
    }

    private fun sealOpenSegments(
        devDir: File,
        deviceId: Long,
        box: StateBox,
        startedBefore: Long = Long.MAX_VALUE,
    ): TransitionResult {
        val segDirs = try {
            segmentDirectories(devDir)
        } catch (e: SpoolIOException) {
            return TransitionResult(0, e.reason)
        }
        var committed = 0
        for (segDir in segDirs) {
            val slabs = try {
                loadSortedSlabs(segDir)
            } catch (e: SpoolIOException) {
                return TransitionResult(committed, e.reason)
            }
            if (slabs.isEmpty()) {
                try {
                    removeItemIfPresent(segDir)
                } catch (e: SpoolIOException) {
                    return TransitionResult(committed, e.reason)
                }
                continue
            }
            if (slabs.first().parsed.segEpochSec >= startedBefore) continue
            val highestInSeg = slabs.last().parsed.seq
            when (
                commitSegmentDir(
                    devDir = devDir,
                    segDir = segDir,
                    deviceId = deviceId,
                    maxSeq = highestInSeg,
                    forcedPartial = true,
                    recordPrefixDigests = false,
                    committedCursor = null,
                    box = box,
                )
            ) {
                SegmentCommitStatus.COMMITTED -> committed++
                SegmentCommitStatus.SKIPPED -> Unit
                SegmentCommitStatus.FAILED -> return TransitionResult(committed, "prior_segment_commit_failed")
                SegmentCommitStatus.READ_FAILED -> return TransitionResult(committed, "storage_read_failed")
                SegmentCommitStatus.STATE_WRITE_FAILED -> return TransitionResult(committed, "state_write_failed")
                SegmentCommitStatus.STORAGE_UNAVAILABLE -> return TransitionResult(committed, "storage_unavailable")
            }
        }
        return TransitionResult(committed, null)
    }

    private fun commitSegmentDir(
        devDir: File,
        segDir: File,
        deviceId: Long,
        maxSeq: Long,
        forcedPartial: Boolean,
        recordPrefixDigests: Boolean,
        committedCursor: Long?,
        box: StateBox,
    ): SegmentCommitStatus {
        val allSlabs = try {
            loadSortedSlabs(segDir)
        } catch (_: SpoolIOException) {
            return SegmentCommitStatus.READ_FAILED
        }
        val slabs = allSlabs.filter { it.parsed.seq <= maxSeq }
        if (slabs.isEmpty()) {
            return try {
                removeItemIfPresent(segDir)
                SegmentCommitStatus.SKIPPED
            } catch (_: SpoolIOException) {
                SegmentCommitStatus.STORAGE_UNAVAILABLE
            }
        }
        var hasGap = false
        for (i in 1 until slabs.size) {
            if (slabs[i].parsed.seq != slabs[i - 1].parsed.seq + 1L) {
                hasGap = true
                break
            }
        }

        fun persistAndClear(result: SegmentCommitStatus, clear: (File) -> Unit): SegmentCommitStatus {
            var nextState = box.current
            if (recordPrefixDigests) {
                nextState = appendPrefixDigestsIfEligible(nextState, slabs, hasGap)
                if (committedCursor != null && committedCursor > nextState.contiguousAckSeq) {
                    nextState = nextState.copy(contiguousAckSeq = committedCursor)
                }
                nextState = prunePrefixDigestsIfEligible(nextState)
            }
            if (nextState != box.persisted) {
                try {
                    writeState(devDir, nextState)
                } catch (_: SpoolIOException) {
                    return SegmentCommitStatus.STATE_WRITE_FAILED
                }
                box.current = nextState
                box.persisted = nextState
            }
            return try {
                clear(segDir)
                result
            } catch (_: SpoolIOException) {
                SegmentCommitStatus.STORAGE_UNAVAILABLE
            }
        }
        fun persistAndRemove(result: SegmentCommitStatus) = persistAndClear(result, ::removeItemIfPresent)

        val first = slabs.first().parsed
        val last = slabs.last().parsed
        val out = ByteArrayOutputStream(slabs.sumOf { it.parsed.payload.size })
        for (s in slabs) {
            out.write(s.parsed.payload)
        }
        val received = out.toByteArray()
        if (received.isEmpty()) {
            return persistAndRemove(SegmentCommitStatus.SKIPPED)
        }
        // The start went to another phone, and this can't be played without it.
        val rest = if (first.isSegStart) null else restOf(received) ?: return persistAndClear(SegmentCommitStatus.SKIPPED, ::setAside)
        val audioBytes = rest?.audio ?: received
        val startSec = first.segEpochSec + (rest?.skippedMs ?: 0L) / 1_000L

        val isPartial = rest != null || forcedPartial || hasGap || last.isSegPartial || !last.isSegEnd
        val durationSec = if (rest != null) {
            ((rest.lengthMs + 500L) / 1_000L).toInt().coerceIn(1, 3600)
        } else if (!isPartial && last.relMs in 295_000L..305_000L) {
            300
        } else {
            ((last.relMs + 2_500L) / 1_000L).toInt().coerceIn(1, 3600)
        }

        val clock = GarminSlv3Protocol.watchLocalSegmentClock(
            segEpochSec = startSec,
            tzOffsetMin = first.tzOffsetMin,
            durationSec = durationSec,
        )
        val audioSha = GarminSlv3Protocol.sha256Hex(audioBytes)
        val filePayload = CourierFilePayload(
            name = GarminSlv3Protocol.FILE_NAME_GARMIN_AUDIO,
            mediaType = GarminSlv3Protocol.MEDIA_TYPE_GARMIN_AUDIO,
            sha256 = audioSha,
            byteSize = audioBytes.size.toLong(),
            bytes = audioBytes,
        )
        fun makeDecoded(bundleId: String): DecodedBundle {
            val header = CourierBundleHeader(
                protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
                bundleId = bundleId,
                day = clock.day,
                segment = clock.segment,
                startEpochMs = clock.startEpochMs,
                endEpochMs = clock.endEpochMs,
                zoneId = clock.zoneId,
                utcOffsetSeconds = clock.utcOffsetSeconds,
                sealGeneration = first.segId.toLong(),
            )
            val bundleSha = GarminSlv3Protocol.sha256Hex("$bundleId:$audioSha".toByteArray(Charsets.UTF_8))
            return DecodedBundle(
                header = header,
                bundleSha256 = bundleSha,
                files = listOf(filePayload),
            )
        }

        val baseBundleId = GarminSlv3Protocol.deterministicBundleId(deviceId, startSec, first.segId)
        var outcome = commitBundle(makeDecoded(baseBundleId))
        if (outcome == CommitOutcome.Conflict) {
            val altBundleId = GarminSlv3Protocol.deterministicBundleId(deviceId, startSec, first.segId, audioSha)
            outcome = commitBundle(makeDecoded(altBundleId))
        }

        return when (outcome) {
            // A rest with a hole in it has only its longest part in the journal.
            CommitOutcome.Committed, CommitOutcome.Duplicate ->
                if (rest != null && (hasGap || rest.leftOut)) persistAndClear(SegmentCommitStatus.COMMITTED, ::setAside)
                else persistAndRemove(SegmentCommitStatus.COMMITTED)
            CommitOutcome.Conflict, is CommitOutcome.Failed -> SegmentCommitStatus.FAILED
        }
    }

    private fun appendPrefixDigestsIfEligible(
        state: DeviceState,
        slabs: List<LoadedSlab>,
        hasGap: Boolean,
    ): DeviceState {
        if (state.replayPhase != 0 || hasGap || slabs.isEmpty()) return state
        val first = slabs.first().parsed
        val last = slabs.last().parsed
        if (last.seq >= PREFIX_DIGEST_CAP) return state
        val expectedStart = (state.prefixDigests.lastOrNull()?.seq ?: -1L) + 1L
        if (first.seq != expectedStart) return state
        val updated = ArrayList<PrefixDigest>(state.prefixDigests.size + slabs.size)
        updated.addAll(state.prefixDigests)
        for (loaded in slabs) {
            updated.add(
                PrefixDigest(
                    seq = loaded.parsed.seq,
                    sha256 = GarminSlv3Protocol.canonicalSlabSha256(loaded.raw),
                    isSegEnd = loaded.parsed.isSegEnd,
                ),
            )
        }
        return state.copy(prefixDigests = updated)
    }

    private fun prunePrefixDigestsIfEligible(state: DeviceState): DeviceState =
        if (state.replayPhase == 0 &&
            state.replayVerifiedSeq == null &&
            state.contiguousAckSeq >= PREFIX_DIGEST_CAP &&
            state.prefixDigests.isNotEmpty()
        ) {
            state.copy(prefixDigests = emptyList())
        } else {
            state
        }

    private fun effectiveAckSeq(state: DeviceState): Long = when (state.replayPhase) {
        1 -> state.replayVerifiedSeq ?: -1L
        2 -> state.replayBaseSeq
        else -> state.replayVerifiedSeq ?: state.contiguousAckSeq
    }

    private fun okAction(parsed: GarminSlv3Protocol.Slv3Slab, state: DeviceState, committed: Int): SlabAction {
        val ack = effectiveAckSeq(state)
        return SlabAction(
            ackSeq = ack,
            shouldAck = (parsed.isAckReq || parsed.isBgOrigin) && ack >= 0L,
            isBgOrigin = parsed.isBgOrigin,
            isMorePending = parsed.isMorePending,
            watchProtoVer = parsed.protoVer,
            segmentsCommitted = committed,
            rejectedReason = null,
            queueDrained = parsed.isAckReq && !parsed.isMorePending && ack >= parsed.seq,
            heldWithoutStart = (parsed.isAckReq || parsed.isBgOrigin) && ack < 0L,
        )
    }

    private fun rejectedAction(
        reason: String,
        ackSeq: Long,
        parsed: GarminSlv3Protocol.Slv3Slab,
        committed: Int,
    ): SlabAction = SlabAction(
        ackSeq = ackSeq,
        shouldAck = false,
        isBgOrigin = parsed.isBgOrigin,
        isMorePending = parsed.isMorePending,
        watchProtoVer = parsed.protoVer,
        segmentsCommitted = committed,
        rejectedReason = reason,
        queueDrained = false,
    )

    private fun lookupHeldSlab(devDir: File, seq: Long, state: DeviceState): HeldSlabLookup {
        when (val open = lookupOpenSlab(devDir, seq)) {
            is OpenSlabLookup.Found -> return HeldSlabLookup.Open(open.loaded)
            OpenSlabLookup.ReadError -> return HeldSlabLookup.ReadError
            OpenSlabLookup.Missing -> Unit
        }
        if (seq >= 0L && seq < state.prefixDigests.size.toLong()) {
            val entry = state.prefixDigests[seq.toInt()]
            return if (entry.seq == seq) {
                HeldSlabLookup.Committed(entry.sha256, entry.isSegEnd)
            } else {
                HeldSlabLookup.ReadError
            }
        }
        return HeldSlabLookup.Missing
    }

    private fun lookupOpenSlab(devDir: File, seq: Long): OpenSlabLookup {
        val segDirs = try {
            segmentDirectories(devDir)
        } catch (_: SpoolIOException) {
            return OpenSlabLookup.ReadError
        }
        val fileName = slabFileName(seq)
        var match: LoadedSlab? = null
        for (segDir in segDirs) {
            val file = File(segDir, fileName)
            val loaded = try {
                readOptionalValidatedSlab(segDir, file, seq)
            } catch (_: SpoolIOException) {
                return OpenSlabLookup.ReadError
            }
            if (loaded != null) {
                if (match != null) {
                    // Duplicate slab_<seq>.bin across two seg_* directories.
                    return OpenSlabLookup.ReadError
                }
                match = loaded
            }
        }
        return if (match != null) OpenSlabLookup.Found(match) else OpenSlabLookup.Missing
    }

    /**
     * A guess, for watch apps that can't say which slabs are confirmed. An unanswered watch goes back to
     * the first unconfirmed slab, so that is the lowest one held when it comes again. A second copy alone
     * is no sign of that: the watch also repeats a slab when one send fails. Neither are slabs from before
     * the watch app was installed again.
     */
    private fun watchCameRoundTo(devDir: File, slab: GarminSlv3Protocol.Slv3Slab): Boolean {
        if (slab.madeWith != GarminSlv3Protocol.MADE_BEFORE_MARKS) return false
        if (openSlabSequences(devDir).minOrNull() != slab.seq) return false
        val held = segmentDirectories(devDir).flatMap(::loadSortedSlabs).map { it.parsed }
        return held.any { it.seq == slab.seq && it.segEpochSec == slab.segEpochSec } &&
            (slab.isBgOrigin || (slab.isAckReq && !slab.isMorePending) ||
                held.any { it.seq > slab.seq && it.segEpochSec >= slab.segEpochSec })
    }

    /**
     * Installing the watch app again starts its numbers from zero. Slabs held from before then must not
     * be taken for the new ones with the same numbers.
     */
    private fun holdsOlderNumbers(devDir: File, slab: GarminSlv3Protocol.Slv3Slab): Boolean =
        segmentDirectories(devDir).any { dir ->
            loadSortedSlabs(dir).any { it.parsed.seq >= slab.seq && it.parsed.segEpochSec < slab.segEpochSec }
        }

    private fun segmentDirectories(devDir: File): List<File> {
        val entries = try {
            devDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_read_failed")
        val result = ArrayList<File>()
        for (entry in entries) {
            if (!entry.name.startsWith("seg_")) continue
            if (!entry.isDirectory) {
                throw SpoolIOException("storage_read_failed")
            }
            result.add(entry)
        }
        result.sortBy { it.name }
        return result
    }

    private fun loadSortedSlabs(segDir: File): List<LoadedSlab> {
        val files = try {
            segDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_read_failed")
        val loaded = ArrayList<LoadedSlab>()
        for (f in files) {
            val name = f.name
            if (!name.startsWith("slab_") || !name.endsWith(".bin")) continue
            val expectedSeq = parseSlabSeq(name) ?: throw SpoolIOException("storage_read_failed")
            loaded.add(readValidatedSlab(f, expectedSeq, segDir))
        }
        loaded.sortBy { it.parsed.seq }
        return loaded
    }

    private fun listReplaySlabEntries(replayDir: File): List<Pair<Long, File>> {
        try {
            if (!replayDir.exists()) return emptyList()
            if (!replayDir.isDirectory) throw SpoolIOException("storage_read_failed")
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_read_failed")
        }
        val files = try {
            replayDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_read_failed")
        val entries = ArrayList<Pair<Long, File>>()
        for (f in files) {
            val name = f.name
            if (!name.startsWith("slab_") || !name.endsWith(".bin")) continue
            val seq = parseSlabSeq(name) ?: throw SpoolIOException("storage_read_failed")
            entries.add(seq to f)
        }
        entries.sortBy { it.first }
        return entries
    }

    private fun openSlabSequences(devDir: File): Set<Long> {
        val seqs = HashSet<Long>()
        for (segDir in segmentDirectories(devDir)) {
            val files = try {
                segDir.listFiles()
            } catch (_: SecurityException) {
                null
            } ?: throw SpoolIOException("storage_read_failed")
            for (f in files) {
                val name = f.name
                if (!name.startsWith("slab_") || !name.endsWith(".bin")) continue
                val seq = parseSlabSeq(name) ?: throw SpoolIOException("storage_read_failed")
                if (!seqs.add(seq)) {
                    throw SpoolIOException("storage_read_failed")
                }
            }
        }
        return seqs
    }

    private fun listReplaySlabs(replayDir: File): List<LoadedSlab> {
        try {
            if (!replayDir.exists()) return emptyList()
            if (!replayDir.isDirectory) throw SpoolIOException("storage_read_failed")
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_read_failed")
        }
        val files = try {
            replayDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_read_failed")
        val loaded = ArrayList<LoadedSlab>()
        for (f in files) {
            val name = f.name
            if (!name.startsWith("slab_") || !name.endsWith(".bin")) continue
            val expectedSeq = parseSlabSeq(name) ?: throw SpoolIOException("storage_read_failed")
            loaded.add(readValidatedSlab(f, expectedSeq, replayDir))
        }
        loaded.sortBy { it.parsed.seq }
        return loaded
    }

    private fun readOptionalValidatedSlabInOptionalDir(parentDir: File, file: File, expectedSeq: Long): LoadedSlab? {
        try {
            if (!parentDir.exists()) return null
            if (!parentDir.isDirectory) throw SpoolIOException("storage_read_failed")
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_read_failed")
        }
        return readOptionalValidatedSlab(parentDir, file, expectedSeq)
    }

    private fun readOptionalValidatedSlab(parentDir: File, file: File, expectedSeq: Long): LoadedSlab? {
        val entries = try {
            parentDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_read_failed")
        val present = entries.any { it.name == file.name }
        if (!present) return null
        return readValidatedSlab(file, expectedSeq, parentDir)
    }

    private fun readValidatedSlab(file: File, expectedSeq: Long, segDir: File): LoadedSlab {
        readValidatedSlabCountForTest++
        try {
            if (!file.isFile) throw SpoolIOException("storage_read_failed")
            val raw = file.readBytes()
            val parsed = GarminSlv3Protocol.parseSlv3(raw)
                ?: throw SpoolIOException("storage_read_failed")
            if (!parsed.tagOk || parsed.protoVer != GarminSlv3Protocol.PROTO_VERSION || parsed.seq != expectedSeq) {
                throw SpoolIOException("storage_read_failed")
            }
            return LoadedSlab(file, segDir, parsed, raw)
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: IOException) {
            throw SpoolIOException("storage_read_failed")
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_read_failed")
        }
    }

    private fun parseSlabSeq(name: String): Long? {
        if (!name.startsWith("slab_") || !name.endsWith(".bin")) return null
        val digits = name.substring(5, name.length - 4)
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
        val seq = digits.toLongOrNull() ?: return null
        return if (seq >= 0L) seq else null
    }

    private fun removeInactiveReplayEntries(devDir: File, keeping: String?) {
        val entries = try {
            devDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_unavailable")
        for (entry in entries) {
            val name = entry.name
            if ((name == "replay" || name.startsWith("replay_")) && name != keeping) {
                removeItemIfPresent(entry)
            }
        }
    }

    private fun removeItemIfPresent(target: File) {
        try {
            if (!target.exists()) return
            if (!target.deleteRecursively() || target.exists()) {
                throw SpoolIOException("storage_unavailable")
            }
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_unavailable")
        }
    }

    private fun setAside(segDir: File) {
        try {
            val names = generateSequence(1) { it + 1 }.map { if (it == 1) "aside_${segDir.name}" else "aside_${segDir.name}_$it" }
            if (!segDir.renameTo(names.map { File(segDir.parentFile, it) }.first { !it.exists() })) {
                throw SpoolIOException("storage_unavailable")
            }
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_unavailable")
        }
        onSetAside()
    }

    private fun readState(devDir: File): DeviceState {
        val entries = try {
            devDir.listFiles()
        } catch (_: SecurityException) {
            null
        } ?: throw SpoolIOException("storage_read_failed")
        val hasState = entries.any { it.name == "state.properties" }
        if (!hasState) return DeviceState()

        val f = File(devDir, "state.properties")
        val p = Properties()
        try {
            if (!f.isFile) throw SpoolIOException("storage_read_failed")
            f.inputStream().use { p.load(it) }
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: IOException) {
            throw SpoolIOException("storage_read_failed")
        } catch (_: IllegalArgumentException) {
            throw SpoolIOException("storage_read_failed")
        } catch (_: SecurityException) {
            throw SpoolIOException("storage_read_failed")
        }

        val ackSeq = p.getProperty("ackSeq")?.trim()?.toLongOrNull()
            ?: throw SpoolIOException("storage_read_failed")
        val replayPhase = if (p.containsKey("replayPhase")) {
            p.getProperty("replayPhase")?.trim()?.toIntOrNull()
                ?: throw SpoolIOException("storage_read_failed")
        } else {
            0
        }
        val replayVerifiedSeq = if (p.containsKey("replayVerifiedSeq")) {
            p.getProperty("replayVerifiedSeq")?.trim()?.toLongOrNull()
                ?: throw SpoolIOException("storage_read_failed")
        } else {
            null
        }
        val replayBaseSeq = if (p.containsKey("replayBaseSeq")) {
            p.getProperty("replayBaseSeq")?.trim()?.toLongOrNull()
                ?: throw SpoolIOException("storage_read_failed")
        } else {
            -1L
        }
        val replayGen = if (p.containsKey("replayGen")) {
            p.getProperty("replayGen")?.trim()?.toLongOrNull()
                ?: throw SpoolIOException("storage_read_failed")
        } else {
            0L
        }
        val prefixDigests = ArrayList<PrefixDigest>()
        if (p.containsKey("prefixDigests")) {
            val raw = p.getProperty("prefixDigests").orEmpty().trim()
            if (raw.isNotEmpty()) {
                for (token in raw.split(',')) {
                    val parts = token.split('|')
                    if (parts.size != 3) throw SpoolIOException("storage_read_failed")
                    val seq = parts[0].toLongOrNull() ?: throw SpoolIOException("storage_read_failed")
                    val isSegEnd = when (parts[1]) {
                        "0" -> false
                        "1" -> true
                        else -> throw SpoolIOException("storage_read_failed")
                    }
                    val hex = parts[2].lowercase(Locale.US)
                    if (!isLowerHex64(hex)) throw SpoolIOException("storage_read_failed")
                    prefixDigests.add(PrefixDigest(seq, hex, isSegEnd))
                }
            }
        }

        val state = DeviceState(
            contiguousAckSeq = ackSeq,
            replayVerifiedSeq = replayVerifiedSeq,
            replayBaseSeq = replayBaseSeq,
            replayPhase = replayPhase,
            replayGen = replayGen,
            prefixDigests = prefixDigests,
        )
        if (!isValidState(state)) {
            throw SpoolIOException("storage_read_failed")
        }
        return state
    }

    private fun isValidState(state: DeviceState): Boolean {
        if (state.contiguousAckSeq < -1L) return false
        if (state.replayPhase !in 0..2) return false
        if (state.replayGen < 0L) return false
        if (state.replayPhase == 2 && state.replayVerifiedSeq != null) return false
        val verified = state.replayVerifiedSeq
        if (verified != null) {
            if (verified < 0L || verified >= state.contiguousAckSeq) return false
            if (state.replayBaseSeq < -1L || state.replayBaseSeq > verified) return false
        } else {
            when (state.replayPhase) {
                0, 1 -> if (state.replayBaseSeq != -1L) return false
                2 -> {
                    if (state.replayBaseSeq < -1L) return false
                    if (state.contiguousAckSeq >= 0L) {
                        if (state.replayBaseSeq > state.contiguousAckSeq) return false
                    } else if (state.replayBaseSeq != -1L) {
                        return false
                    }
                }
                else -> return false
            }
        }
        if (state.prefixDigests.size.toLong() > PREFIX_DIGEST_CAP) return false
        if (state.contiguousAckSeq >= PREFIX_DIGEST_CAP && state.prefixDigests.isNotEmpty()) return false
        for (i in state.prefixDigests.indices) {
            val entry = state.prefixDigests[i]
            if (entry.seq != i.toLong() || !isLowerHex64(entry.sha256)) return false
        }
        return true
    }

    private fun isLowerHex64(value: String): Boolean {
        if (value.length != 64) return false
        for (ch in value) {
            val ok = (ch in '0'..'9') || (ch in 'a'..'f')
            if (!ok) return false
        }
        return true
    }

    private fun writeState(devDir: File, state: DeviceState) {
        val p = Properties().apply {
            setProperty("ackSeq", state.contiguousAckSeq.toString())
            if (state.replayPhase != 0) {
                setProperty("replayPhase", state.replayPhase.toString())
            }
            state.replayVerifiedSeq?.let { setProperty("replayVerifiedSeq", it.toString()) }
            if (state.replayBaseSeq != -1L) {
                setProperty("replayBaseSeq", state.replayBaseSeq.toString())
            }
            if (state.replayGen != 0L) {
                setProperty("replayGen", state.replayGen.toString())
            }
            if (state.prefixDigests.isNotEmpty()) {
                val encoded = state.prefixDigests.joinToString(",") {
                    "${it.seq}|${if (it.isSegEnd) "1" else "0"}|${it.sha256}"
                }
                setProperty("prefixDigests", encoded)
            }
        }
        val buf = ByteArrayOutputStream()
        try {
            p.store(buf, null)
        } catch (_: IOException) {
            throw SpoolIOException("state_write_failed")
        }
        writeAtomic(File(devDir, "state.properties"), buf.toByteArray(), "state_write_failed")
    }

    private fun segmentKey(segId: Int, segEpochSec: Long): String =
        String.format(Locale.US, "seg_%010d_%05d", segEpochSec, segId)

    private fun replayDir(devDir: File, gen: Long): File =
        File(devDir, "replay_$gen")

    private fun slabFileName(seq: Long): String =
        String.format(Locale.US, "slab_%010d.bin", seq)

    private fun ensureDir(dir: File, errorReason: String) {
        try {
            check(dir.isDirectory || dir.mkdirs()) { "Cannot create directory $dir" }
        } catch (_: IllegalStateException) {
            throw SpoolIOException(errorReason)
        } catch (_: SecurityException) {
            throw SpoolIOException(errorReason)
        }
    }

    private fun writeAtomic(target: File, bytes: ByteArray, errorReason: String) {
        try {
            val parent = target.parentFile ?: error("Missing parent for $target")
            ensureDir(parent, errorReason)
            val tmp = File(parent, "${target.name}.tmp")
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.fd.sync()
            }
            check(tmp.renameTo(target)) { "Failed atomic rename $tmp -> $target" }
            runCatching {
                FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
            }
        } catch (e: SpoolIOException) {
            throw e
        } catch (_: IOException) {
            throw SpoolIOException(errorReason)
        } catch (_: IllegalStateException) {
            throw SpoolIOException(errorReason)
        } catch (_: SecurityException) {
            throw SpoolIOException(errorReason)
        }
    }

    private companion object {
        const val PREFIX_DIGEST_CAP = GarminSlv3Protocol.RING_CAPACITY_SLABS.toLong()
    }
}
