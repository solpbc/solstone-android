// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import app.solstone.core.model.QueueState
import app.solstone.core.sources.MAIN_STREAM
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FailedSegmentRetirerTest {
    private class InMemoryDao(initial: List<SegmentRow>) : SegmentDaoWithoutIntake() {
        val rows = initial.associateBy { it.id }.toMutableMap()
        override fun insertReceipt(receipt: WatchBundleReceiptRow) = Unit
        override fun receiptByBundleId(bundleId: String): WatchBundleReceiptRow? = null
        override fun insertSegment(segment: SegmentRow) { rows[segment.id] = segment }
        override fun insertFiles(files: List<SegmentFileRow>) = Unit
        override fun segmentsByState(state: QueueState): List<SegmentRow> = rows.values.filter { it.state == state }
        override fun segmentsForDrain(stream: String): List<SegmentRow> = emptyList()
        override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
        override fun segmentById(id: String): SegmentRow? = rows[id]
        override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
        override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = emptyList()
        override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = 0
        override fun recordUploaded(id: String): Int = 0
        override fun recordFailure(id: String, code: Int?, error: String?): Int = 0
        override fun upsertSyncState(row: SyncStateRow) = Unit
        override fun syncState(): SyncStateRow? = null
        override fun pendingCount(stream: String, homeInstanceId: String?): Int = 0
        override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
        override fun segmentState(id: String): QueueState? = rows[id]?.state
        override fun updateState(id: String, state: QueueState): Int = 0
        override fun deleteFilesBySegmentId(segmentId: String): Int = 0
        override fun retireFailedSegmentAsEvicted(id: String, discardedReason: String): Int {
            val row = rows[id] ?: return 0
            if (row.state != QueueState.FAILED) return 0
            rows[id] = row.copy(state = QueueState.EVICTED, lastError = discardedReason, localCopyAbsent = true)
            return 1
        }
        override fun claimFailedSegmentForRetirement(id: String, discardedReason: String): Int {
            val row = rows[id] ?: return 0
            if (row.state != QueueState.FAILED) return 0
            rows[id] = row.copy(state = QueueState.EVICTED, lastError = discardedReason, localCopyAbsent = false)
            return 1
        }
        override fun markLocalCopyAbsent(id: String): Int {
            val row = rows[id] ?: return 0
            if (row.state != QueueState.EVICTED) return 0
            rows[id] = row.copy(localCopyAbsent = true)
            return 1
        }
        override fun restoreFailedSegmentAfterRetirementIoError(
            id: String,
            priorError: String?,
            discardedReason: String,
        ): Int {
            val row = rows[id] ?: return 0
            if (row.state != QueueState.EVICTED || row.lastError != discardedReason) return 0
            rows[id] = row.copy(state = QueueState.FAILED, lastError = priorError, localCopyAbsent = false)
            return 1
        }
    }

    private fun segId(dirSegment: String): String = "20261213/$MAIN_STREAM/$dirSegment"

    private fun failedRow(
        dirSegment: String,
        id: String = segId(dirSegment),
        lastError: String? = "hard failure",
        state: QueueState = QueueState.FAILED,
    ) =
        SegmentRow(
            id = id,
            day = "20261213",
            stream = MAIN_STREAM,
            segment = dirSegment,
            dirSegment = dirSegment,
            state = state,
            byteSize = 10,
            sealedAt = 1_000L,
            homeInstanceId = null,
            observerHandle = null,
            lastStatusCode = 422,
            lastError = lastError,
        )

    @Test
    fun refusesSymlinkAndIoErrorWithoutMutatingRoom() {
        val root = createTempDirectory("retire-safety")
        try {
            val outside = createTempDirectory("retire-outside")
            try {
                val streamDir = root.resolve("20261213/$MAIN_STREAM")
                Files.createDirectories(streamDir)
                Files.createSymbolicLink(streamDir.resolve("seg-sym"), outside)

                val realDir = streamDir.resolve("seg-io")
                Files.createDirectories(realDir)
                Files.write(realDir.resolve("audio.m4a"), "bytes".toByteArray())

                val symId = segId("seg-sym")
                val ioId = segId("seg-io")
                val dao = InMemoryDao(listOf(failedRow("seg-sym"), failedRow("seg-io"), failedRow("seg-bad-id", id = "wrong-id")))
                val symResult = FailedSegmentRetirer(root, dao).retire(symId)
                assertEquals(FailedSegmentRetirementResult.UnsafePath(JournalCachePathRefusal.SYMLINK), symResult)
                assertEquals(QueueState.FAILED, dao.rows[symId]!!.state)
                assertTrue(Files.exists(outside))

                val mismatchResult = FailedSegmentRetirer(root, dao).retire("wrong-id")
                assertEquals(FailedSegmentRetirementResult.UnsafePath(JournalCachePathRefusal.ID_MISMATCH), mismatchResult)
                assertEquals(QueueState.FAILED, dao.rows["wrong-id"]!!.state)

                val ioResult = FailedSegmentRetirer(
                    spoolRoot = root,
                    dao = dao,
                    directoryRemover = SpoolDirectoryRemover { DirectoryRemovalResult.Incomplete },
                ).retire(ioId)
                assertEquals(FailedSegmentRetirementResult.IoError, ioResult)
                assertEquals(QueueState.FAILED, dao.rows[ioId]!!.state)
            } finally {
                outside.toFile().deleteRecursively()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun staleRemovalLeavesTheRetryAndBytesIntact() {
        val root = createTempDirectory("retire-refusal")
        try {
            val dir = Files.createDirectories(root.resolve("20261213/$MAIN_STREAM/seg-real"))
            val payload = Files.write(dir.resolve("audio.m4a"), "bytes".toByteArray())
            val row = failedRow("seg-real").copy(homeInstanceId = "A")
            val dao = InMemoryDao(listOf(row))
            val retirer = FailedSegmentRetirer(root, dao)
            assertEquals(FailedSegmentRetirementResult.InFlight, retirer.retire(row.id, "B"))
            assertEquals(row, dao.rows[row.id])
            assertEquals("bytes", Files.readAllBytes(payload).decodeToString())
            assertEquals(FailedSegmentRetirementResult.Retired, retirer.retire(row.id, "A"))
            assertFalse(Files.exists(dir))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun protectsUploadingAndUnprovenAndRetiresMissingOrRealDirectory() {
        val root = createTempDirectory("retire-states")
        try {
            val realDir = root.resolve("20261213/$MAIN_STREAM/seg-real")
            Files.createDirectories(realDir)
            Files.write(realDir.resolve("audio.m4a"), "bytes".toByteArray())

            val uploadingId = segId("seg-uploading")
            val unprovenId = segId("seg-unproven")
            val missingId = segId("seg-missing")
            val realId = segId("seg-real")
            val dao = InMemoryDao(
                listOf(
                    failedRow("seg-uploading", state = QueueState.UPLOADING),
                    failedRow("seg-unproven", lastError = "local copy unproven: symlink"),
                    failedRow("seg-missing", lastError = "payload missing"),
                    failedRow("seg-real", lastError = "obsidian_note_invalid"),
                ),
            )
            val retirer = FailedSegmentRetirer(root, dao)
            assertEquals(FailedSegmentRetirementResult.InFlight, retirer.retire(uploadingId))
            assertEquals(FailedSegmentRetirementResult.ReadOnly, retirer.retire(unprovenId))
            assertEquals(QueueState.FAILED, dao.rows[unprovenId]!!.state)

            assertEquals(FailedSegmentRetirementResult.Retired, retirer.retire(missingId))
            assertEquals(QueueState.EVICTED, dao.rows[missingId]!!.state)
            assertEquals(SEGMENT_DISCARDED_LOCALLY, dao.rows[missingId]!!.lastError)
            assertTrue(dao.rows[missingId]!!.localCopyAbsent)

            assertEquals(FailedSegmentRetirementResult.Retired, retirer.retire(realId))
            assertFalse(Files.exists(realDir))
            assertEquals(QueueState.EVICTED, dao.rows[realId]!!.state)
            assertEquals(SEGMENT_DISCARDED_LOCALLY, dao.rows[realId]!!.lastError)
            assertTrue(dao.rows[realId]!!.localCopyAbsent)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun claimsEvictedBeforeDiskUnlinkRestoresOnIoErrorAndPreventsReconcilerResurrection() {
        val root = createTempDirectory("retire-claim-reconcile")
        try {
            val segDir = root.resolve("20261213/$MAIN_STREAM/seg-atomic")
            Files.createDirectories(segDir)
            Files.write(segDir.resolve("audio.m4a"), "bytes".toByteArray())
            Files.write(
                segDir.resolve("manifest"),
                """{"version":1,"day":"20261213","segment":"seg-atomic","start_epoch_ms":1000,"end_epoch_ms":2000,"files":[{"source_id":"audio","name":"audio.m4a","sha256":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","byte_size":5,"media_type":"audio/mp4"}]}""".toByteArray(),
            )
            val id = segId("seg-atomic")
            val dao = InMemoryDao(listOf(failedRow("seg-atomic", lastError = "hard failure")))

            var stateDuringRemove: QueueState? = null
            var absentDuringRemove: Boolean? = null
            val ioFail = FailedSegmentRetirer(
                spoolRoot = root,
                dao = dao,
                directoryRemover = SpoolDirectoryRemover {
                    stateDuringRemove = dao.rows[id]?.state
                    absentDuringRemove = dao.rows[id]?.localCopyAbsent
                    DirectoryRemovalResult.Incomplete
                },
            ).retire(id)
            assertEquals(FailedSegmentRetirementResult.IoError, ioFail)
            assertEquals(QueueState.EVICTED, stateDuringRemove, "Room must claim EVICTED before unlinking")
            assertEquals(false, absentDuringRemove)
            assertEquals(QueueState.FAILED, dao.rows[id]!!.state, "IoError restores prior FAILED state")
            assertEquals("hard failure", dao.rows[id]!!.lastError)
            assertFalse(dao.rows[id]!!.localCopyAbsent)

            assertEquals(FailedSegmentRetirementResult.Retired, FailedSegmentRetirer(root, dao).retire(id))
            assertFalse(Files.exists(segDir))
            assertEquals(QueueState.EVICTED, dao.rows[id]!!.state)
            assertTrue(dao.rows[id]!!.localCopyAbsent)

            // Even if a manifest somehow reappears on disk, SpoolRoomReconciler must never resurrect an EVICTED row.
            Files.createDirectories(segDir)
            Files.write(
                segDir.resolve("manifest"),
                """{"version":1,"day":"20261213","segment":"seg-atomic","start_epoch_ms":1000,"end_epoch_ms":2000,"files":[{"source_id":"audio","name":"audio.m4a","sha256":"0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef","byte_size":5,"media_type":"audio/mp4"}]}""".toByteArray(),
            )
            assertEquals(0, SpoolRoomReconciler(root, dao).reconcile())
            assertEquals(QueueState.EVICTED, dao.rows[id]!!.state)
            assertEquals(SEGMENT_DISCARDED_LOCALLY, dao.rows[id]!!.lastError)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun retiresSupersededObsidianBatchOnDeliveredJournalAndLeavesItInFlightElsewhere() {
        val root = createTempDirectory("retire-superseded-obsidian")
        try {
            val stream = app.solstone.core.sources.OBSIDIAN_STREAM
            val oldId = "20261213/$stream/100000_1"
            val newerId = "20261213/$stream/110000_1"
            val oldDir = root.resolve(oldId)
            Files.createDirectories(oldDir)
            Files.write(oldDir.resolve("notes.jsonl"), "{}".toByteArray())

            val oldRow = SegmentRow(
                id = oldId,
                day = "20261213",
                stream = stream,
                segment = "100000_1",
                dirSegment = "100000_1",
                state = QueueState.FAILED,
                byteSize = 2,
                sealedAt = 1_000L,
                homeInstanceId = "journal-B",
                observerHandle = null,
                lastStatusCode = 500,
                lastError = "retry",
            )
            val newerRow = SegmentRow(
                id = newerId,
                day = "20261213",
                stream = stream,
                segment = "110000_1",
                dirSegment = "110000_1",
                state = QueueState.EVICTED,
                byteSize = 2,
                sealedAt = 2_000L,
                homeInstanceId = "journal-A",
                observerHandle = null,
            )
            val dao = InMemoryDao(listOf(oldRow, newerRow))

            // On journal-C (no delivered newer batch), oldRow is still retryable and cannot be retired.
            assertEquals(FailedSegmentRetirementResult.InFlight, FailedSegmentRetirer(root, dao).retire(oldId, "journal-C"))
            assertEquals(QueueState.FAILED, dao.rows[oldId]!!.state)

            // On journal-A (which already took 110000_1), oldRow is superseded and retires cleanly via markLocalCopyAbsent.
            assertEquals(FailedSegmentRetirementResult.Retired, FailedSegmentRetirer(root, dao).retire(oldId, "journal-A"))
            assertFalse(Files.exists(oldDir))
            assertEquals(QueueState.EVICTED, dao.rows[oldId]!!.state)
            assertTrue(dao.rows[oldId]!!.localCopyAbsent)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
