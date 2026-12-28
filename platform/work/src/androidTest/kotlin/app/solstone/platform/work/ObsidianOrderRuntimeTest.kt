// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.model.QueueState
import app.solstone.core.sources.OBSIDIAN_STREAM
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** What the sync takes next, read from the real store. */
@RunWith(AndroidJUnit4::class)
class ObsidianOrderRuntimeTest {
    @Test fun refusedChangesAreNotSentOverLaterOnesTheJournalHas() {
        val database = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext<Context>(), SolstonePersistenceDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val dao = database.segmentDao()
            val now = 100L * 3_600_000L
            fun add(key: String, state: QueueState, status: Int? = null, error: String? = null) =
                dao.insertSegmentWithFiles(
                    SegmentRow(
                        id = key, day = "20260101", stream = OBSIDIAN_STREAM, segment = key, dirSegment = key, state = state,
                        byteSize = 1, sealedAt = 1, homeInstanceId = if (state == QueueState.SEALED) null else "home",
                        observerHandle = null, attemptCount = if (state == QueueState.SEALED) 0 else 1,
                        lastStatusCode = status, lastAttemptAt = 1, lastError = error,
                    ),
                    listOf(SegmentFileRow(segmentId = key, sourceId = "obsidian", name = "notes.json", sha256 = "sha-$key",
                        byteSize = 1, mediaType = "application/json", captureStartEpochMs = 1, captureEndEpochMs = 2)),
                )
            val store = RoomDrainStore(dao)
            fun next(home: String) = dueSegments(store, now, home).map { it.id }

            add("100000_1", QueueState.FAILED, status = 422, error = "hard failure")
            add("120000_1", QueueState.SEALED)
            assertEquals(listOf("100000_1"), next("home"))
            add("110000_1", QueueState.EVICTED)
            assertEquals(listOf("120000_1"), next("home"))
            assertEquals("another journal has none of it", listOf("100000_1"), next("elsewhere"))

            // Journal hop A -> B (fails 100000_1, overwriting homeInstanceId) -> A:
            // Journal A already has 110000_1, so 100000_1 must not replay over it or count as waiting on A.
            dao.recordAttempt("100000_1", 2, 2L, "elsewhere")
            dao.recordFailure("100000_1", 500, "retry")
            assertEquals(listOf("120000_1"), next("home"))
            assertEquals(1, dao.pendingCount(OBSIDIAN_STREAM, "home"))
            assertEquals(listOf("100000_1"), dao.unfixableFailedSegments("home").map { it.id })
            assertEquals(true, dao.unfixableFailedSegments("home").single().removable)
            assertEquals("a third journal with nothing delivered still gets 100000_1 first", listOf("100000_1"), next("third"))
        } finally {
            database.close()
        }
    }
}
