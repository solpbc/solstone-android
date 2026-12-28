// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.model.WireKeys
import app.solstone.core.segment.SealedSegment
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.core.spool.serializeManifest
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class WatchSpoolCustodyAndReconcilerTest {
    private class InMemoryDao : SegmentDaoWithoutIntake() {
        val segments = mutableMapOf<String, SegmentRow>()
        val files = mutableMapOf<String, MutableList<SegmentFileRow>>()
        val receipts = mutableMapOf<String, WatchBundleReceiptRow>()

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
        override fun segmentsByState(state: QueueState): List<SegmentRow> = segments.values.filter { it.state == state }
        override fun segmentsForDrain(stream: String): List<SegmentRow> =
            segments.values.filter { it.stream == stream && it.state in setOf(QueueState.SEALED, QueueState.UPLOADING, QueueState.FAILED) }
        override fun segmentsByDay(day: String): List<SegmentRow> = segments.values.filter { it.day == day }
        override fun segmentById(id: String): SegmentRow? = segments[id]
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

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun reconcilerSkipsDayMismatchIgnoresSpecialDirsAndShortCircuitsKnownSegments() {
        val root = createTempDirectory("reconciler-hardening")
        try {
            val dao = InMemoryDao()
            val logs = mutableListOf<String>()

            // 1. Mismatched day directory vs manifest key.day is logged and skipped.
            val mismatchDir = root.resolve("20261227/$MAIN_STREAM/120000_60")
            Files.createDirectories(mismatchDir)
            val sealedMismatch = SealedSegment(
                MAIN_STREAM,
                SegmentKey("20261228", "120000_60"),
                WireKeys("20261228", "120000_60", 1_000L, 2_000L, "UTC", 0),
                emptyList(),
                emptyList(),
            )
            Files.write(
                mismatchDir.resolve("manifest"),
                serializeManifest(
                    sealedMismatch,
                    BundleManifest(sealedMismatch.key, listOf(BundleFile("audio", "a.m4a", sha256("x".toByteArray()), 1, "audio/mp4", 1_000L, 2_000L)), emptyList()),
                ).toByteArray(),
            )

            // 2. Special directories (.draft, .parked, .watch-receipts) are never entered.
            for (special in listOf(".draft", ".parked", WATCH_RECEIPT_INTENTS_DIR)) {
                val hiddenDir = root.resolve("$special/20261228/$MAIN_STREAM/120500_60")
                Files.createDirectories(hiddenDir)
                Files.write(hiddenDir.resolve("manifest"), "unreadable-manifest".toByteArray())
            }

            // 3. Already-known segment short-circuits before reading manifest from disk.
            val knownId = "20261228/$MAIN_STREAM/121000_60"
            dao.insertSegment(
                SegmentRow(
                    id = knownId,
                    day = "20261228",
                    stream = MAIN_STREAM,
                    segment = "121000_60",
                    dirSegment = "121000_60",
                    state = QueueState.SEALED,
                    byteSize = 10,
                    sealedAt = 2_000L,
                    homeInstanceId = null,
                    observerHandle = null,
                ),
            )
            val knownDir = root.resolve("20261228/$MAIN_STREAM/121000_60")
            Files.createDirectories(knownDir)
            Files.write(knownDir.resolve("manifest"), "corrupt-would-log-if-read".toByteArray())

            val inserted = SpoolRoomReconciler(root, dao, log = { logs += it }).reconcile()
            assertEquals(0, inserted)
            assertEquals(setOf(knownId), dao.segments.keys)
            assertEquals(1, logs.size, "only the mismatched day dir should log: $logs")
            assertTrue(logs.single().contains("mismatched day"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun watchReceiptIntentStoreEscapesSpecialCharsRejectsPathEscapeAndLockWorksBeforeDirExists() {
        val root = createTempDirectory("watch-intent-hygiene")
        try {
            val nonexistentSpool = root.resolve("does-not-exist-yet/spool")
            val lockResult = WatchSpoolCustodyLock.withLock(nonexistentSpool) { "acquired" }
            assertEquals("acquired", lockResult)

            val store = WatchReceiptIntentStore(nonexistentSpool)
            val intent = WatchReceiptIntent(
                bundleId = "bundle\twith=special\nchars/1",
                sha256 = "a".repeat(64),
                sealGeneration = 3L,
                day = "20261228",
                segment = "130000_60",
                startEpochMs = 1_000L,
                endEpochMs = 61_000L,
                committedAt = 62_000L,
                zoneId = "America/Denver\tUTC",
                utcOffsetSeconds = -25_200,
                files = listOf(
                    WatchIntentFileDescriptor(
                        sourceId = "watch-audio",
                        name = "audio clip.m4a",
                        sha256 = "b".repeat(64),
                        byteSize = 12L,
                        mediaType = "audio/mp4; codecs=mp4a",
                    ),
                ),
            )
            store.write(intent)
            val loaded = store.read(intent.bundleId)
            assertNotNull(loaded)
            assertEquals(intent, loaded)

            // Path escape in filename must fail payload verification.
            val segDir = nonexistentSpool.resolve("20261228/$WATCH_STREAM/130000_60")
            Files.createDirectories(segDir)
            Files.write(nonexistentSpool.resolve("20261228/$WATCH_STREAM/escape.bin"), "evil".toByteArray())
            val escapeIntent = intent.copy(
                files = listOf(
                    WatchIntentFileDescriptor(
                        sourceId = "watch-audio",
                        name = "../escape.bin",
                        sha256 = sha256("evil".toByteArray()),
                        byteSize = 4L,
                        mediaType = "application/octet-stream",
                    ),
                ),
            )
            assertFalse(WatchReceiptIntentStore.verifyPayloadBytes(segDir, escapeIntent))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun reconcilerPrunesOrphanedPreSealIntentsPreservesActiveDraftsAndKeepsCorruptWatchIntents() {
        val root = createTempDirectory("watch-intent-prune")
        try {
            val dao = InMemoryDao()
            val store = WatchReceiptIntentStore(root)

            val orphan = WatchReceiptIntent(
                bundleId = "orphan-no-draft",
                sha256 = "1".repeat(64),
                sealGeneration = 1L,
                day = "20261226",
                segment = "090000_60",
                startEpochMs = 1_000L,
                endEpochMs = 61_000L,
                committedAt = 62_000L,
                zoneId = "UTC",
                utcOffsetSeconds = 0,
                files = listOf(WatchIntentFileDescriptor("watch-audio", "audio.m4a", "2".repeat(64), 4L, "audio/mp4")),
            )
            val withDraft = orphan.copy(bundleId = "in-progress-draft", day = "20261227")
            val payloadBytes = "good-bytes".toByteArray()
            val corruptIntent = WatchReceiptIntent(
                bundleId = "corrupt-finalized",
                sha256 = "3".repeat(64),
                sealGeneration = 1L,
                day = "20261228",
                segment = "100000_60",
                startEpochMs = 10_000L,
                endEpochMs = 70_000L,
                committedAt = 71_000L,
                zoneId = "UTC",
                utcOffsetSeconds = 0,
                files = listOf(
                    WatchIntentFileDescriptor(
                        sourceId = "watch-audio",
                        name = "audio.m4a",
                        sha256 = sha256(payloadBytes),
                        byteSize = payloadBytes.size.toLong(),
                        mediaType = "audio/mp4",
                    ),
                ),
            )
            store.write(orphan)
            store.write(withDraft)
            store.write(corruptIntent)

            Files.createDirectories(root.resolve(".draft/20261227/$WATCH_STREAM/tmp"))

            val corruptDir = root.resolve("20261228/$WATCH_STREAM/100000_60")
            Files.createDirectories(corruptDir)
            val sealed = SealedSegment(
                WATCH_STREAM,
                SegmentKey("20261228", "100000_60"),
                WireKeys("20261228", "100000_60", 10_000L, 70_000L, "UTC", 0),
                emptyList(),
                emptyList(),
            )
            Files.write(
                corruptDir.resolve("manifest"),
                serializeManifest(
                    sealed,
                    BundleManifest(
                        sealed.key,
                        listOf(BundleFile("watch-audio", "audio.m4a", sha256(payloadBytes), payloadBytes.size.toLong(), "audio/mp4", 10_000L, 70_000L)),
                        emptyList(),
                    ),
                ).toByteArray(),
            )
            // Corrupt bytes on disk (different content, same length)
            Files.write(corruptDir.resolve("audio.m4a"), "BAD!-bytes".toByteArray())

            val logs = mutableListOf<String>()
            val inserted = SpoolRoomReconciler(
                baseDir = root,
                dao = dao,
                log = { logs += it },
                pruneUnmatchedWatchIntents = true,
            ).reconcile()

            assertEquals(0, inserted, "corrupt watch dir matching an active intent must not be inserted un-receipted")
            assertTrue(dao.segments.isEmpty())
            assertTrue(dao.receipts.isEmpty())
            assertFalse(Files.exists(store.pathFor("orphan-no-draft")), "orphaned pre-seal intent should be pruned")
            assertTrue(Files.exists(store.pathFor("in-progress-draft")), "intent with active .draft dir must stay")
            assertTrue(Files.exists(store.pathFor("corrupt-finalized")), "corrupt matched intent must stay")
            assertTrue(logs.any { it.contains("corrupt watch payload") })
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
