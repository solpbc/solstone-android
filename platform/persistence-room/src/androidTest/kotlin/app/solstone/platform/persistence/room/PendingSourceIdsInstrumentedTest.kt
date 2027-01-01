// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.model.QueueState
import app.solstone.core.sources.MAIN_STREAM
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PendingSourceIdsInstrumentedTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private lateinit var database: SolstonePersistenceDatabase
    private lateinit var dao: SegmentDao

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(context, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = database.segmentDao()
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun pendingSourceIds_resolvesSinglePrimarySourcePerSegmentAndExcludesZeroFileSegments() {
        insert("pending-multi", MAIN_STREAM, QueueState.SEALED, listOf("audio", "location"))
        insert("pending-audio", MAIN_STREAM, QueueState.UPLOADING, listOf("audio"))
        insert("pending-camera", MAIN_STREAM, QueueState.FAILED, listOf("camera", "location"))
        insert("pending-empty", MAIN_STREAM, QueueState.SEALED, emptyList())
        insert("other-stream", "other.stream", QueueState.SEALED, listOf("other-only"))
        insert("uploaded", MAIN_STREAM, QueueState.UPLOADED, listOf("uploaded-only"))

        // Zero-file sealed segment is excluded; audio+location attributes only to audio,
        // and camera+location attributes only to camera.
        assertEquals(3, dao.pendingCount(MAIN_STREAM))
        assertEquals(setOf("audio", "camera"), dao.pendingSourceIds(MAIN_STREAM).toSet())
    }

    @Test
    fun pendingCountAndSourceIdsExcludeRemovedInJournalFailedRows() {
        insert("pending-normal-failed", MAIN_STREAM, QueueState.FAILED, listOf("audio"))
        insert("pending-removed-failed", MAIN_STREAM, QueueState.FAILED, listOf("camera"))
        dao.recordFailure("pending-removed-failed", 500, "removed_in_journal")

        assertEquals(1, dao.pendingCount(MAIN_STREAM))
        assertEquals(listOf("audio"), dao.pendingSourceIds(MAIN_STREAM))
    }

    @Test
    fun refusalsFollowTheAttemptButContentAndLocalFaultsStayHeld() {
        val permanent = listOf(
            "calendar_note_invalid", "obsidian_note_invalid", "screenshot_invalid",
            "multipart_part_too_large", "payload missing", "payload unreadable", "local copy unproven: link",
        )
        val refusals = mapOf(
            "plain" to (422 to null),
            "hard" to (200 to "hard failure"),
            "custody" to (200 to "custody_not_written"),
        )
        permanent.forEach { insertFailed(it, MAIN_STREAM, listOf("camera"), null, it) }
        refusals.forEach { (id, failure) ->
            insertFailed(id, MAIN_STREAM, listOf("audio", "location"), failure.first, failure.second)
        }
        insertFailed("legacy", MAIN_STREAM, listOf("camera"), 422, "hard failure")
        insertFailed("removed", MAIN_STREAM, listOf("audio"), 422, "removed_in_journal")
        insertFailed("empty", MAIN_STREAM, emptyList(), 422, "hard failure")
        insertFailed("watch", app.solstone.core.sources.WATCH_STREAM, listOf("watch-audio"), 422, "hard failure")
        dao.insertReceipt(WatchBundleReceiptRow("bundle", "sha", 1L, "watch", 100L))
        val attempted = permanent + refusals.keys + listOf("watch", "removed", "empty")
        attempted.forEach { dao.recordAttempt(it, 1, 100L, "A") }

        for (instance in listOf("A", null, "B")) {
            val held = permanent.toMutableSet()
            if (instance == "A") held.addAll(refusals.keys + "watch")
            if (instance == null) held.add("legacy")
            assertEquals(held, dao.unfixableFailedSegments(instance).map { it.id }.toSet())
            val waiting = (refusals.keys + "legacy") - held
            assertEquals(waiting.size, dao.pendingCount(MAIN_STREAM, instance))
            val sources = buildSet {
                if (instance != "A") add("audio")
                if (instance != null) add("camera")
            }
            assertEquals(sources, dao.pendingSourceIds(MAIN_STREAM, instance).toSet())
            assertEquals(if (instance == "A") 0 else 1, database.watchSourceDao().heldOnPhone(instance))
            for (id in attempted + "legacy") {
                val row = requireNotNull(dao.segmentById(id))
                val files = dao.filesBySegmentId(id).isNotEmpty()
                assertEquals(id, id in held, files && isUnfixableFailedSegment(row, instance))
                val pending = id in waiting || (id == "watch" && instance != "A")
                assertEquals(id, pending, isSealedQueuedWaitingSegment(row, files, instance))
            }
        }

        dao.recordAttempt("plain", 2, 200L, "B")
        dao.recordFailure("plain", 422, "hard failure")
        assertEquals(3, dao.pendingCount(MAIN_STREAM, "B"))
        assertEquals(true, dao.unfixableFailedSegments("B").single { it.id == "plain" }.removable)
    }

    @Test
    fun nullSafePartitionSeparatesRetryableAndUnfixableFailedSegmentsExactly() {
        // Retryable / nullable FAILED rows MUST remain counted as waiting.
        insertFailed("f-null-retry", MAIN_STREAM, listOf("audio"), code = null, error = "retry")
        insertFailed("f-null-null", MAIN_STREAM, listOf("audio"), code = null, error = null)
        insertFailed("f-503-null", MAIN_STREAM, listOf("audio"), code = 503, error = null)
        insertFailed("f-409-obsidian-ahead", MAIN_STREAM, listOf("obsidian"), code = 409, error = "obsidian_note_ahead")
        insertFailed("f-409-screenshot-ahead", MAIN_STREAM, listOf("screenshots"), code = 409, error = "screenshot_ahead")
        insertFailed("f-401", MAIN_STREAM, listOf("audio"), code = 401, error = "unauthorized")
        insertFailed("f-403", MAIN_STREAM, listOf("audio"), code = 403, error = "forbidden")
        insertFailed("f-408", MAIN_STREAM, listOf("audio"), code = 408, error = "timeout")
        insertFailed("f-425", MAIN_STREAM, listOf("audio"), code = 425, error = "too_early")
        insertFailed("f-429", MAIN_STREAM, listOf("audio"), code = 429, error = "rate_limited")

        // Unfixable FAILED rows MUST be excluded from waiting and included in unfixableFailedSegments().
        insertFailed("u-hard", MAIN_STREAM, listOf("screen", "audio"), code = 422, error = "hard failure")
        insertFailed("u-calendar-invalid", MAIN_STREAM, listOf("calendar"), code = 400, error = "calendar_note_invalid")
        insertFailed("u-obsidian-invalid", MAIN_STREAM, listOf("obsidian"), code = 422, error = "obsidian_note_invalid")
        insertFailed("u-screenshot-invalid", MAIN_STREAM, listOf("screenshots"), code = 422, error = "screenshot_invalid")
        insertFailed("u-payload-missing", MAIN_STREAM, listOf("audio"), code = null, error = "payload missing")
        insertFailed("u-payload-unreadable", MAIN_STREAM, listOf("audio"), code = null, error = "payload unreadable")
        insertFailed("u-unproven", MAIN_STREAM, listOf("audio"), code = null, error = "local copy unproven: symlink")
        insertFailed("u-409-other", MAIN_STREAM, listOf("camera"), code = 409, error = "conflict")

        // Excluded from BOTH partitions: zero-file and removed_in_journal.
        insert("z-empty", MAIN_STREAM, QueueState.FAILED, emptyList())
        dao.recordFailure("z-empty", 422, "hard failure")
        insertFailed("z-removed", MAIN_STREAM, listOf("audio"), code = 422, error = "removed_in_journal")

        val waitingCount = dao.pendingCount(MAIN_STREAM)
        val unfixable = dao.unfixableFailedSegments()
        assertEquals(10, waitingCount)
        assertEquals(8, unfixable.size)
        assertEquals(18, waitingCount + unfixable.size)
        assertEquals(false, unfixable.single { it.id == "u-unproven" }.removable)
        assertEquals(true, unfixable.single { it.id == "u-hard" }.removable)

        // Watch heldOnPhone applies the same NULL-safe waiting predicate.
        insertFailed("w-retry", app.solstone.core.sources.WATCH_STREAM, listOf("watch-audio"), code = null, error = "retry")
        dao.insertReceipt(
            WatchBundleReceiptRow(
                bundleId = "bundle-w-retry",
                sha256 = "sha-w-retry",
                sealGeneration = 1L,
                segmentId = "w-retry",
                committedAt = 100L,
            ),
        )
        insertFailed("w-hard", app.solstone.core.sources.WATCH_STREAM, listOf("watch-audio"), code = 422, error = "hard failure")
        dao.insertReceipt(
            WatchBundleReceiptRow(
                bundleId = "bundle-w-hard",
                sha256 = "sha-w-hard",
                sealGeneration = 1L,
                segmentId = "w-hard",
                committedAt = 200L,
            ),
        )
        assertEquals(1, database.watchSourceDao().heldOnPhone())
    }

    @Test
    fun hasRefusedSegmentFiltersByInstanceAndExcludesUnprovenRemovedRetryableAndNullWithParity() {
        val memoryDao = InMemoryParitySegmentDao()
        fun add(
            id: String,
            stream: String = MAIN_STREAM,
            state: QueueState = QueueState.FAILED,
            sourceIds: List<String> = listOf("audio"),
            code: Int? = null,
            error: String? = null,
            homeInstanceId: String? = "journal-A",
        ) {
            insert(id, stream, state, sourceIds)
            val seg = requireNotNull(dao.segmentById(id))
            val files = dao.filesBySegmentId(id)
            memoryDao.insertSegmentWithFiles(seg, files)
            if (homeInstanceId != null) {
                dao.recordAttempt(id, 1, 100L, homeInstanceId)
                memoryDao.recordAttempt(id, 1, 100L, homeInstanceId)
            }
            if (code != null || error != null) {
                dao.recordFailure(id, code, error)
                memoryDao.recordFailure(id, code, error)
            }
        }
        fun assertParity(expected: Boolean, instance: String?, label: String) {
            assertEquals("Room $label", expected, dao.hasRefusedSegment(instance))
            assertEquals("InMemory $label", expected, memoryDao.hasRefusedSegment(instance))
        }

        // Exclusions only: none of these should trigger hasRefusedSegment for any instance (or null).
        add("legacy-null", code = 422, error = "hard failure", homeInstanceId = null)
        add("removed", code = 422, error = "removed_in_journal", homeInstanceId = "journal-A")
        add("unproven", code = null, error = "local copy unproven: symlink", homeInstanceId = "journal-A")
        add("zero-files", sourceIds = emptyList(), code = 422, error = "hard failure", homeInstanceId = "journal-A")
        add("retry-429", code = 429, error = "rate_limited", homeInstanceId = "journal-A")
        add("retry-503", code = 503, error = "unavailable", homeInstanceId = "journal-A")
        add("ahead-obsidian", stream = app.solstone.core.sources.OBSIDIAN_STREAM, sourceIds = listOf("obsidian"), code = 409, error = "obsidian_note_ahead", homeInstanceId = "journal-A")
        add("ahead-shot", stream = app.solstone.core.sources.SCREENSHOTS_STREAM, sourceIds = listOf("screenshots"), code = 409, error = "screenshot_ahead", homeInstanceId = "journal-A")
        add("other-journal", code = 422, error = "hard failure", homeInstanceId = "journal-B")
        add("sealed-only", state = QueueState.SEALED, homeInstanceId = "journal-A")

        assertParity(false, "journal-A", "exclusions only on journal-A")
        assertParity(false, null, "null instance must never match legacy null row")
        assertParity(true, "journal-B", "journal-B refusal matches journal-B")

        // Adding a journal-scoped unfixable FAILED segment on journal-A turns journal-A true while other journals and null stay false.
        add("refused-a", code = 422, error = "hard failure", homeInstanceId = "journal-A")
        assertParity(true, "journal-A", "journal-scoped FAILED on journal-A")
        assertParity(false, "journal-C", "other journal-C")
        assertParity(false, null, "null instance remains false")

        // Retiring the journal-scoped segment clears hasRefusedSegment for journal-A.
        dao.retireFailedSegmentAsEvicted("refused-a")
        memoryDao.retireFailedSegmentAsEvicted("refused-a")
        assertParity(false, "journal-A", "after retirement on journal-A")

        // Local/content faults follow the bytes across journals (and null homeInstanceId), matching unfixableFailedSegments,
        // while still returning false when queried with homeInstanceId == null.
        add("local-missing-b", code = null, error = "payload missing", homeInstanceId = "journal-B")
        assertParity(true, "journal-A", "payload missing on journal-B queried under journal-A")
        assertParity(true, "journal-C", "payload missing on journal-B queried under journal-C")
        assertParity(false, null, "payload missing queried under null")
        dao.retireFailedSegmentAsEvicted("local-missing-b")
        memoryDao.retireFailedSegmentAsEvicted("local-missing-b")
        assertParity(false, "journal-A", "after retiring payload missing")

        add("content-invalid-null", code = 422, error = "screenshot_invalid", homeInstanceId = null)
        assertParity(true, "journal-A", "screenshot_invalid with null homeInstanceId queried under journal-A")
        assertParity(true, "journal-C", "screenshot_invalid with null homeInstanceId queried under journal-C")
        assertParity(false, null, "screenshot_invalid with null homeInstanceId queried under null")
        dao.retireFailedSegmentAsEvicted("content-invalid-null")
        memoryDao.retireFailedSegmentAsEvicted("content-invalid-null")
        assertParity(false, "journal-A", "after retiring screenshot_invalid")
    }

    private class InMemoryParitySegmentDao : SegmentDaoWithoutIntake() {
        private val segments = LinkedHashMap<String, SegmentRow>()
        private val files = LinkedHashMap<String, List<SegmentFileRow>>()

        override fun insertSegment(segment: SegmentRow) {
            segments[segment.id] = segment
        }
        override fun insertFiles(files: List<SegmentFileRow>) {
            files.groupBy { it.segmentId }.forEach { (id, list) -> this.files[id] = list }
        }
        override fun segmentsByState(state: QueueState): List<SegmentRow> =
            segments.values.filter { it.state == state }
        override fun segmentsForDrain(stream: String): List<SegmentRow> =
            segments.values.filter { it.stream == stream && it.state in setOf(QueueState.SEALED, QueueState.UPLOADING, QueueState.FAILED) }
        override fun segmentsByDay(day: String): List<SegmentRow> = segments.values.filter { it.day == day }
        override fun segmentById(id: String): SegmentRow? = segments[id]
        override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
        override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = files[segmentId].orEmpty()
        override fun insertReceipt(receipt: WatchBundleReceiptRow) = Unit
        override fun receiptByBundleId(bundleId: String): WatchBundleReceiptRow? = null
        override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int {
            val row = segments[id] ?: return 0
            segments[id] = row.copy(attemptCount = attempts, lastAttemptAt = at, homeInstanceId = homeInstanceId)
            return 1
        }
        override fun recordUploaded(id: String): Int = 0
        override fun recordFailure(id: String, code: Int?, error: String?): Int {
            val row = segments[id] ?: return 0
            segments[id] = row.copy(lastStatusCode = code, lastError = error)
            return 1
        }
        override fun upsertSyncState(row: SyncStateRow) = Unit
        override fun syncState(): SyncStateRow? = null
        override fun pendingCount(stream: String, homeInstanceId: String?): Int = 0
        override fun segmentState(id: String): QueueState? = segments[id]?.state
        override fun updateState(id: String, state: QueueState): Int {
            val row = segments[id] ?: return 0
            segments[id] = row.copy(state = state)
            return 1
        }
        override fun deleteFilesBySegmentId(segmentId: String): Int = if (files.remove(segmentId) != null) 1 else 0
    }

    @Test
    fun supersededObsidianBatchAfterJournalHopAgreesAcrossSqlAndKotlinPredicates() {
        val stream = app.solstone.core.sources.OBSIDIAN_STREAM
        // Batch 1 (10:00) failed on journal B (even with retryable 500); journal A already took Batch 2 (11:00).
        insertFailed("100000_1", stream, listOf("obsidian"), code = 500, error = "retry")
        dao.recordAttempt("100000_1", 2, 200L, "journal-B")
        insert("110000_1", stream, QueueState.EVICTED, listOf("obsidian"))
        dao.recordAttempt("110000_1", 1, 150L, "journal-A")
        insert("120000_1", stream, QueueState.SEALED, listOf("obsidian"))

        for (instance in listOf("journal-A", "journal-B", "journal-C", null)) {
            val latest = dao.latestDelivered(stream, instance)
            val oldRow = requireNotNull(dao.segmentById("100000_1"))
            val superseded = instance == "journal-A"
            assertEquals("unfixable Kotlin parity for $instance", superseded, isUnfixableFailedSegment(oldRow, instance, latest))
            assertEquals("waiting Kotlin parity for $instance", !superseded, isSealedQueuedWaitingSegment(oldRow, true, instance, latest))
            assertEquals("pendingCount for $instance", if (superseded) 1 else 2, dao.pendingCount(stream, instance))
            assertEquals("pendingSourceIds for $instance", listOf("obsidian"), dao.pendingSourceIds(stream, instance))
            val unfixable = dao.unfixableFailedSegments(instance)
            if (superseded) {
                assertEquals(listOf("100000_1"), unfixable.map { it.id })
                assertEquals(true, unfixable.single().removable)
            } else {
                assertEquals(emptyList<String>(), unfixable.map { it.id })
            }
        }
    }

    private fun insertFailed(id: String, stream: String, sourceIds: List<String>, code: Int?, error: String?) {
        insert(id, stream, QueueState.FAILED, sourceIds)
        dao.recordFailure(id, code, error)
    }

    private fun insert(id: String, stream: String, state: QueueState, sourceIds: List<String>) {
        val segment = SegmentRow(
            id = id,
            day = "20260617",
            stream = stream,
            segment = id,
            dirSegment = id,
            state = state,
            byteSize = 5,
            sealedAt = 1,
            homeInstanceId = null,
            observerHandle = null,
        )
        dao.insertSegmentWithFiles(
            segment,
            sourceIds.map { sourceId ->
                SegmentFileRow(
                    segmentId = id,
                    sourceId = sourceId,
                    name = "$sourceId.bin",
                    sha256 = "sha-$id-$sourceId",
                    byteSize = 5,
                    mediaType = "application/octet-stream",
                    captureStartEpochMs = 1,
                    captureEndEpochMs = 2,
                )
            },
        )
    }
}
