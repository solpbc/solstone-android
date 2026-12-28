// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.model.WireKeys
import app.solstone.core.segment.SealedSegment
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.core.spool.serializeManifest
import app.solstone.core.watch.courier.CourierBundleHeader
import app.solstone.core.watch.courier.CourierFilePayload
import app.solstone.core.watch.courier.DecodedBundle
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SpoolRoomReconciler
import app.solstone.platform.persistence.room.SyncStateRow
import app.solstone.platform.persistence.room.WatchBundleReceiptRow
import app.solstone.platform.persistence.room.WatchReceiptIntentStore
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WatchCustodyCrashRecoveryTest {
    private class FaultingWatchDao : SegmentDaoWithoutIntake() {
        val segments = mutableMapOf<String, SegmentRow>()
        val files = mutableMapOf<String, MutableList<SegmentFileRow>>()
        val receipts = mutableMapOf<String, WatchBundleReceiptRow>()
        var failNextReceiptTx: Throwable? = null
        var failNextOccupiedLookup: Throwable? = null
        var onReceiptTxEntered: (() -> Unit)? = null
        var onSegmentById: ((String) -> Unit)? = null

        override fun insertReceipt(receipt: WatchBundleReceiptRow) {
            receipts[receipt.bundleId] = receipt
        }
        override fun receiptByBundleId(bundleId: String): WatchBundleReceiptRow? = receipts[bundleId]
        override fun receiptBySegmentId(segmentId: String): WatchBundleReceiptRow? =
            receipts.values.firstOrNull { it.segmentId == segmentId }
        override fun insertSegment(segment: SegmentRow) { segments[segment.id] = segment }
        override fun insertFiles(files: List<SegmentFileRow>) {
            files.forEach { f -> this.files.getOrPut(f.segmentId) { mutableListOf() }.add(f) }
        }
        override fun insertWatchBundleReceiptTransaction(
            receipt: WatchBundleReceiptRow,
            segment: SegmentRow,
            files: List<SegmentFileRow>,
        ): WatchBundleCustodyResult {
            onReceiptTxEntered?.invoke()
            failNextReceiptTx?.let { error ->
                failNextReceiptTx = null
                throw error
            }
            return super.insertWatchBundleReceiptTransaction(receipt, segment, files)
        }
        override fun segmentsByState(state: QueueState): List<SegmentRow> = segments.values.filter { it.state == state }
        override fun segmentsForDrain(stream: String): List<SegmentRow> =
            segments.values.filter { it.stream == stream && it.state in setOf(QueueState.SEALED, QueueState.UPLOADING, QueueState.FAILED) }
        override fun segmentsByDay(day: String): List<SegmentRow> {
            failNextOccupiedLookup?.let { error ->
                failNextOccupiedLookup = null
                throw error
            }
            return segments.values.filter { it.day == day }
        }
        override fun segmentById(id: String): SegmentRow? {
            onSegmentById?.invoke(id)
            return segments[id]
        }
        override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = files.values.flatten().filter { it.sha256 == sha256 }
        override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = files[segmentId].orEmpty()
        override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = 0
        override fun recordUploaded(id: String): Int = 0
        override fun recordFailure(id: String, code: Int?, error: String?): Int = 0
        override fun upsertSyncState(row: SyncStateRow) = Unit
        override fun syncState(): SyncStateRow? = null
        override fun pendingCount(stream: String, homeInstanceId: String?): Int = 0
        override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
        override fun segmentState(id: String): QueueState? = segments[id]?.state
        override fun updateState(id: String, state: QueueState): Int = 0
        override fun deleteFilesBySegmentId(segmentId: String): Int {
            files.remove(segmentId)
            return 1
        }
    }

    private fun decodedBundle(
        bundleId: String,
        bytes: ByteArray = "watch-audio-payload".toByteArray(),
        day: String = "20261228",
        segment: String = "140000_60",
        startEpochMs: Long = 1_798_466_400_000L,
        endEpochMs: Long = 1_798_466_460_000L,
    ): DecodedBundle {
        val fileSha = WatchCourierCodec.sha256Hex(bytes)
        val header = CourierBundleHeader(
            protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
            bundleId = bundleId,
            day = day,
            segment = segment,
            startEpochMs = startEpochMs,
            endEpochMs = endEpochMs,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            sealGeneration = 1L,
        )
        return DecodedBundle(
            header = header,
            files = listOf(
                CourierFilePayload(
                    name = WatchCourierProtocol.FILE_NAME_AUDIO,
                    mediaType = WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                    sha256 = fileSha,
                    byteSize = bytes.size.toLong(),
                    bytes = bytes,
                ),
            ),
            bundleSha256 = fileSha,
        )
    }

    private fun watchDirs(spoolDir: Path, day: String): List<Path> {
        val streamDir = spoolDir.resolve(day).resolve(WATCH_STREAM)
        if (!Files.isDirectory(streamDir)) return emptyList()
        return Files.list(streamDir).use { it.filter { p -> Files.isDirectory(p) }.toList() }
    }

    @Test
    fun crashAfterSealIsRecoveredByReconcilerWithReceiptAndZeroDuplicateOnResend() {
        val root = Files.createTempDirectory("watch-crash-reconcile")
        try {
            val spoolDir = root.resolve("spool")
            val dao = FaultingWatchDao()
            val bundle = decodedBundle("bundle-crash-reconcile")
            val publisher = WatchCustodyPublisher(spoolDir, dao) { 5_000L }

            dao.failNextReceiptTx = RuntimeException("simulated Room crash after seal")
            assertFailsWith<RuntimeException> { publisher.publishDecoded(bundle) }

            assertTrue(dao.segments.isEmpty())
            assertTrue(dao.receipts.isEmpty())
            assertEquals(1, watchDirs(spoolDir, bundle.header.day).size)
            assertTrue(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(bundle.header.bundleId)))

            val inserted = SpoolRoomReconciler(spoolDir, dao).reconcile()
            assertEquals(1, inserted)
            assertFalse(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(bundle.header.bundleId)))

            val receipt = assertNotNull(dao.receiptByBundleId(bundle.header.bundleId))
            assertEquals(5_000L, receipt.committedAt)
            val segment = assertNotNull(dao.segmentById(receipt.segmentId))
            assertEquals(bundle.header.startEpochMs, segment.sealedAt)

            // Watch resend deduplicates immediately without creating a second spool directory.
            val firstCommitCalls = AtomicInteger(0)
            val resend = publisher.publishDecoded(bundle) { firstCommitCalls.incrementAndGet() }
            val ack = assertIs<PublishBundleResult.Ack>(resend)
            assertEquals(receipt.segmentId, ack.receipt.segmentId)
            assertEquals(5_000L, ack.receipt.committedAt)
            assertEquals(0, firstCommitCalls.get())
            assertEquals(1, watchDirs(spoolDir, bundle.header.day).size)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun crashAfterSealRecoveredByImmediateWatchResendAndConflictingResend() {
        // 1. Same-SHA resend before SpoolRoomReconciler recovers without double-sealing and fires onFirstCommit.
        val root1 = Files.createTempDirectory("watch-crash-resend")
        try {
            val spoolDir = root1.resolve("spool")
            val dao = FaultingWatchDao()
            val bundle = decodedBundle("bundle-crash-resend")
            val publisher = WatchCustodyPublisher(spoolDir, dao) { 7_000L }

            dao.failNextReceiptTx = RuntimeException("simulated Room crash")
            assertFailsWith<RuntimeException> { publisher.publishDecoded(bundle) }

            val firstCommitCalls = AtomicInteger(0)
            val resend = publisher.publishDecoded(bundle) { firstCommitCalls.incrementAndGet() }
            val ack = assertIs<PublishBundleResult.Ack>(resend)
            assertEquals(1, firstCommitCalls.get())
            assertEquals(7_000L, ack.receipt.committedAt)
            assertEquals(1, watchDirs(spoolDir, bundle.header.day).size)
            assertFalse(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(bundle.header.bundleId)))
            assertNotNull(dao.receiptByBundleId(bundle.header.bundleId))
        } finally {
            root1.toFile().deleteRecursively()
        }

        // 2. Conflicting-SHA resend after crash commits original intent, fires onFirstCommit, and returns Conflict.
        val root2 = Files.createTempDirectory("watch-crash-conflict")
        try {
            val spoolDir = root2.resolve("spool")
            val dao = FaultingWatchDao()
            val original = decodedBundle("bundle-crash-conflict", bytes = "original-audio".toByteArray())
            val conflicting = decodedBundle("bundle-crash-conflict", bytes = "tampered-audio".toByteArray())
            val publisher = WatchCustodyPublisher(spoolDir, dao) { 9_000L }

            dao.failNextReceiptTx = RuntimeException("simulated Room crash")
            assertFailsWith<RuntimeException> { publisher.publishDecoded(original) }

            val firstCommitCalls = AtomicInteger(0)
            val resend = publisher.publishDecoded(conflicting) { firstCommitCalls.incrementAndGet() }
            assertIs<PublishBundleResult.Conflict>(resend)
            assertEquals(1, firstCommitCalls.get(), "recovering original custody must trigger onFirstCommit")
            val receipt = assertNotNull(dao.receiptByBundleId(original.header.bundleId))
            assertEquals(original.bundleSha256, receipt.sha256)
            assertEquals(1, watchDirs(spoolDir, original.header.day).size)
            assertFalse(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(original.header.bundleId)))
        } finally {
            root2.toFile().deleteRecursively()
        }
    }

    @Test
    fun corruptFinalizedWatchDirRefusesAckPreservesIntentAndPreSealFailureCleansIntent() {
        // 1. Corrupt finalized payload after crash: never ACKs corrupt bytes, never overwrites intent.
        val root1 = Files.createTempDirectory("watch-crash-corrupt")
        try {
            val spoolDir = root1.resolve("spool")
            val dao = FaultingWatchDao()
            val original = decodedBundle("bundle-corrupt", bytes = "intact-audio-bytes".toByteArray())
            val conflicting = decodedBundle("bundle-corrupt", bytes = "different-audio!!!".toByteArray())
            val publisher = WatchCustodyPublisher(spoolDir, dao) { 11_000L }

            dao.failNextReceiptTx = RuntimeException("simulated Room crash")
            assertFailsWith<RuntimeException> { publisher.publishDecoded(original) }

            val sealedDir = watchDirs(spoolDir, original.header.day).single()
            Files.write(sealedDir.resolve(WatchCourierProtocol.FILE_NAME_AUDIO), "CORRUPTED-AUDIO!!!".toByteArray())

            // Reconciler inserts 0 and preserves intent even with pruneUnmatchedWatchIntents = true.
            assertEquals(0, SpoolRoomReconciler(spoolDir, dao, pruneUnmatchedWatchIntents = true).reconcile())
            assertTrue(dao.segments.isEmpty())
            assertTrue(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(original.header.bundleId)))

            // Same-SHA resend refuses to ACK corrupt bytes and does not seal a duplicate dir.
            assertIs<PublishBundleResult.Rejected>(publisher.publishDecoded(original))
            assertEquals(1, watchDirs(spoolDir, original.header.day).size)
            assertTrue(dao.receipts.isEmpty())

            // Conflicting-SHA resend returns Conflict without overwriting the original intent.
            assertIs<PublishBundleResult.Conflict>(publisher.publishDecoded(conflicting))
            assertEquals(original.bundleSha256, WatchReceiptIntentStore(spoolDir).read(original.header.bundleId)?.sha256)
        } finally {
            root1.toFile().deleteRecursively()
        }

        // 2. Pre-publish seal() failure cleans up the intent file without masking the original exception.
        val root2 = Files.createTempDirectory("watch-preseal-fail")
        try {
            val spoolDir = root2.resolve("spool")
            val dao = FaultingWatchDao()
            val bundle = decodedBundle("bundle-preseal-fail")
            dao.failNextOccupiedLookup = IOException("boom before publish")
            val ex = assertFailsWith<IOException> {
                WatchCustodyPublisher(spoolDir, dao).publishDecoded(bundle)
            }
            assertEquals("boom before publish", ex.message)
            assertFalse(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(bundle.header.bundleId)))
        } finally {
            root2.toFile().deleteRecursively()
        }
    }

    @Test
    fun alreadyClaimedSegmentIdIsNeverOverwrittenAndLockSerializesPublisherWithReconciler() {
        val root = Files.createTempDirectory("watch-claimed-and-lock")
        try {
            val spoolDir = root.resolve("spool")
            val dao = FaultingWatchDao()
            val first = decodedBundle("bundle-first", bytes = "same-payload-bytes".toByteArray())
            val publisher = WatchCustodyPublisher(spoolDir, dao) { 2_000L }
            val ack1 = assertIs<PublishBundleResult.Ack>(publisher.publishDecoded(first))

            // Manually plant a pending intent for a DIFFERENT bundleId with identical manifest/bytes;
            // neither Reconciler nor WatchCustodyPublisher may attach it to the already-claimed segmentId.
            val second = decodedBundle("bundle-second", bytes = "same-payload-bytes".toByteArray())
            val intentStore = WatchReceiptIntentStore(spoolDir)
            intentStore.write(
                app.solstone.platform.persistence.room.WatchReceiptIntent(
                    bundleId = second.header.bundleId,
                    sha256 = second.bundleSha256,
                    sealGeneration = 1L,
                    day = second.header.day,
                    segment = second.header.segment,
                    startEpochMs = second.header.startEpochMs,
                    endEpochMs = second.header.endEpochMs,
                    committedAt = 3_000L,
                    zoneId = second.header.zoneId,
                    utcOffsetSeconds = 0,
                    files = second.files.map {
                        app.solstone.platform.persistence.room.WatchIntentFileDescriptor(
                            WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO,
                            it.name,
                            it.sha256,
                            it.byteSize,
                            it.mediaType,
                        )
                    },
                ),
            )
            assertEquals(0, SpoolRoomReconciler(spoolDir, dao).reconcile())
            assertEquals("bundle-first", dao.receiptBySegmentId(ack1.receipt.segmentId)?.bundleId)
            assertEquals(null, dao.receiptByBundleId("bundle-second"))
            intentStore.delete("bundle-second")

            // Concurrency proof: pause WatchCustodyPublisher inside insertWatchBundleReceiptTransaction
            // after seal() published on disk; SpoolRoomReconciler must block until the lock releases
            // and then return 0 inserted rows.
            val third = decodedBundle("bundle-concurrent", segment = "140500_60", startEpochMs = 1_798_466_700_000L, endEpochMs = 1_798_466_760_000L)
            val enteredTx = CountDownLatch(1)
            val releaseTx = CountDownLatch(1)
            val reconcilerStarted = CountDownLatch(1)
            val reconcilerFinished = CountDownLatch(1)
            var reconciledCount = -1

            dao.onReceiptTxEntered = {
                enteredTx.countDown()
                assertTrue(releaseTx.await(5, TimeUnit.SECONDS))
            }

            val pubThread = thread(name = "test-watch-pub") {
                assertIs<PublishBundleResult.Ack>(publisher.publishDecoded(third))
            }
            assertTrue(enteredTx.await(5, TimeUnit.SECONDS))

            val recThread = thread(name = "test-watch-rec") {
                reconcilerStarted.countDown()
                reconciledCount = SpoolRoomReconciler(spoolDir, dao).reconcile()
                reconcilerFinished.countDown()
            }
            assertTrue(reconcilerStarted.await(5, TimeUnit.SECONDS))
            assertFalse(reconcilerFinished.await(150, TimeUnit.MILLISECONDS), "reconciler must block on WatchSpoolCustodyLock")

            releaseTx.countDown()
            pubThread.join(5_000L)
            recThread.join(5_000L)
            assertEquals(0, reconciledCount)
            assertNotNull(dao.receiptByBundleId(third.header.bundleId))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun startupPruneReconcilerDoesNotDeleteLiveCrashIntentSealedAfterPreLockWalk() {
        val root = Files.createTempDirectory("watch-prune-toctou")
        try {
            val spoolDir = root.resolve("spool")
            val dao = FaultingWatchDao()
            val publisher = WatchCustodyPublisher(spoolDir, dao) { 12_000L }

            // Seed one already-committed watch segment so `<day>/watch` exists before the pre-lock walk.
            val existingWatch = decodedBundle(
                bundleId = "bundle-existing-before-walk",
                bytes = "existing-watch-audio".toByteArray(),
                day = "20261228",
                segment = "130000_60",
                startEpochMs = 1_798_462_800_000L,
                endEpochMs = 1_798_462_860_000L,
            )
            assertIs<PublishBundleResult.Ack>(publisher.publishDecoded(existingWatch))

            // Seed one unindexed non-watch manifest so reconcile() pauses during its pre-lock walk.
            val mainDir = spoolDir.resolve("20261228/$MAIN_STREAM/131000_60")
            Files.createDirectories(mainDir)
            val mainBytes = "main-stream-bytes".toByteArray()
            Files.write(mainDir.resolve("audio.m4a"), mainBytes)
            val mainSealed = SealedSegment(
                stream = MAIN_STREAM,
                key = SegmentKey("20261228", "131000_60"),
                wireKeys = WireKeys("20261228", "131000_60", 1_798_463_400_000L, 1_798_463_460_000L, "UTC", 0),
                payloads = emptyList(),
                gaps = emptyList(),
            )
            Files.write(
                mainDir.resolve("manifest"),
                serializeManifest(
                    mainSealed,
                    BundleManifest(
                        key = mainSealed.key,
                        files = listOf(
                            BundleFile(
                                "audio",
                                "audio.m4a",
                                WatchCourierCodec.sha256Hex(mainBytes),
                                mainBytes.size.toLong(),
                                "audio/mp4",
                                1_798_463_400_000L,
                                1_798_463_460_000L,
                            ),
                        ),
                        gaps = emptyList(),
                    ),
                ).toByteArray(),
            )

            // When reconcile() inspects the non-watch segment during its pre-lock walk, seal a brand-new
            // watch bundle on another thread and fault its Room receipt transaction so it leaves a live
            // crash-recovery intent + finalized watch manifest AFTER the pre-lock walk already began.
            val racedWatch = decodedBundle(
                bundleId = "bundle-raced-during-walk",
                bytes = "raced-watch-audio".toByteArray(),
                day = "20261228",
                segment = "131500_60",
                startEpochMs = 1_798_463_700_000L,
                endEpochMs = 1_798_463_760_000L,
            )
            val raceInjected = AtomicInteger(0)
            dao.onSegmentById = { id ->
                if (id == "20261228/$MAIN_STREAM/131000_60" && raceInjected.compareAndSet(0, 1)) {
                    val pubError = arrayOfNulls<Throwable>(1)
                    val concurrentPub = thread(name = "test-raced-watch-pub") {
                        dao.failNextReceiptTx = RuntimeException("simulated crash after seal during walk")
                        try {
                            publisher.publishDecoded(racedWatch)
                        } catch (t: Throwable) {
                            pubError[0] = t
                        }
                    }
                    concurrentPub.join(5_000L)
                    assertNotNull(pubError[0], "raced watch publish must have faulted after seal")
                }
            }

            // Startup reconciler with pruneUnmatchedWatchIntents = true must discover the newly sealed
            // watch manifest inside WatchSpoolCustodyLock and commit it instead of pruning its intent.
            val inserted = SpoolRoomReconciler(spoolDir, dao, pruneUnmatchedWatchIntents = true).reconcile()

            assertEquals(1, raceInjected.get())
            assertEquals(2, inserted)
            val racedReceipt = assertNotNull(
                dao.receiptByBundleId(racedWatch.header.bundleId),
                "startup prune reconciler must commit live crash-recovery intent instead of deleting it",
            )
            assertNotNull(dao.segmentById(racedReceipt.segmentId))
            assertFalse(Files.exists(WatchReceiptIntentStore(spoolDir).pathFor(racedWatch.header.bundleId)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
