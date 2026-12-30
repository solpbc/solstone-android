// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.calendar

import app.solstone.core.calendar.CalendarChange
import app.solstone.core.calendar.CalendarIdentityRecord
import app.solstone.core.calendar.CalendarIntentRecord
import app.solstone.core.calendar.CalendarNote
import app.solstone.core.calendar.SeenEvent
import app.solstone.platform.persistence.room.CalendarCalendarRow
import app.solstone.platform.persistence.room.CalendarCancellationRow
import app.solstone.platform.persistence.room.CalendarCapabilityRow
import app.solstone.platform.persistence.room.CalendarCountRow
import app.solstone.platform.persistence.room.CalendarDao
import app.solstone.platform.persistence.room.CalendarIdentityRow
import app.solstone.platform.persistence.room.CalendarIntentRow
import app.solstone.platform.persistence.room.CalendarPreviewCount
import app.solstone.platform.persistence.room.CalendarPreviewRow
import app.solstone.platform.persistence.room.CalendarSettingsRow
import app.solstone.platform.persistence.room.SourceIntakeRow
import app.solstone.platform.persistence.room.SourceIntakeSeenRow
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CalendarPayloadsTest {
    @Test
    fun singlePutCachesParentAndBlobAndSkipsRedundantFsyncsInProcess() {
        val root = Files.createTempDirectory("cal-payloads-single")
        val dir = root.resolve("pending")
        val synced = mutableListOf<Path>()
        try {
            val payloads = CalendarPayloads(dir) { synced.add(it) }

            val idA = payloads.put("alpha".toByteArray())
            assertEquals(listOf(root, dir), synced)
            assertContentEquals("alpha".toByteArray(), payloads.read(idA))

            synced.clear()
            assertEquals(idA, payloads.put("alpha".toByteArray()))
            assertEquals(emptyList(), synced)

            val idB = payloads.put("beta".toByteArray())
            assertEquals(listOf(dir), synced)
            assertContentEquals("beta".toByteArray(), payloads.read(idB))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun batchSyncsDirectoryOnceForMultipleBlobsAndZeroTimesForEmptyOrRepeatedBatch() {
        val root = Files.createTempDirectory("cal-payloads-batch")
        val dir = root.resolve("pending")
        val synced = mutableListOf<Path>()
        try {
            val payloads = CalendarPayloads(dir) { synced.add(it) }

            // Empty batch performs zero directory creation or fsyncs.
            payloads.batch { }
            assertEquals(emptyList(), synced)
            assertFalse(Files.exists(dir))

            // Cold batch of 5 distinct blobs plus a same-batch duplicate -> 1 parent + 1 dir fsync.
            val firstIds = payloads.batch {
                val ids = (1..5).map { put("blob-$it".toByteArray()) }
                val dup = put("blob-1".toByteArray())
                assertEquals(ids.first(), dup)
                ids
            }
            assertEquals(listOf(root, dir), synced)

            // Re-putting the same batch in-process -> 0 fsyncs.
            synced.clear()
            val repeatedIds = payloads.batch {
                (1..5).map { put("blob-$it".toByteArray()) }
            }
            assertEquals(firstIds, repeatedIds)
            assertEquals(emptyList(), synced)

            // Second distinct batch -> 0 parent fsyncs, 1 directory fsync.
            payloads.batch {
                (6..10).forEach { put("blob-$it".toByteArray()) }
            }
            assertEquals(listOf(dir), synced)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun freshInstanceStillSyncsParentAndDirectoryForPreExistingBlobAfterRestart() {
        val root = Files.createTempDirectory("cal-payloads-restart")
        val dir = root.resolve("pending")
        try {
            val firstProcess = CalendarPayloads(dir) { }
            val idA = firstProcess.put("survived-atomic-move".toByteArray())
            assertTrue(Files.isRegularFile(dir.resolve(idA)))

            // New instance simulates a fresh process after a crash between ATOMIC_MOVE and fsync(dir).
            val synced = mutableListOf<Path>()
            val restarted = CalendarPayloads(dir) { synced.add(it) }
            assertEquals(idA, restarted.put("survived-atomic-move".toByteArray()))
            assertEquals(listOf(root, dir), synced)

            // Once synced in this process, another put skips fsync.
            synced.clear()
            assertEquals(idA, restarted.put("survived-atomic-move".toByteArray()))
            assertEquals(emptyList(), synced)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun pruneAndExternalDeletionAndSyncFailuresInvalidateInProcessCache() {
        val root = Files.createTempDirectory("cal-payloads-invalidation")
        val dir = root.resolve("pending")
        val synced = mutableListOf<Path>()
        var failDirSync = false
        try {
            val payloads = CalendarPayloads(dir) { path ->
                if (failDirSync && path == dir) throw IOException("simulated dir fsync failure")
                synced.add(path)
            }

            val idA = payloads.put("alpha".toByteArray())
            assertEquals(listOf(root, dir), synced)

            // Prune removes A from disk and from the in-process synced set.
            payloads.prune(emptySet())
            assertFalse(Files.exists(dir.resolve(idA)))
            synced.clear()
            assertEquals(idA, payloads.put("alpha".toByteArray()))
            assertEquals(listOf(dir), synced)
            assertTrue(Files.isRegularFile(dir.resolve(idA)))

            // Failed directory fsync must NOT cache the new blob.
            failDirSync = true
            synced.clear()
            assertFailsWith<IOException> { payloads.put("beta".toByteArray()) }
            assertEquals(emptyList(), synced)
            failDirSync = false
            val idB = payloads.put("beta".toByteArray())
            assertEquals(listOf(dir), synced)
            assertContentEquals("beta".toByteArray(), payloads.read(idB))

            // Exception thrown inside batch after writing C must NOT cache C.
            synced.clear()
            assertFailsWith<IllegalStateException> {
                payloads.batch {
                    put("gamma".toByteArray())
                    error("abort before commit")
                }
            }
            assertEquals(emptyList(), synced)
            val idC = payloads.put("gamma".toByteArray())
            assertEquals(listOf(dir), synced)
            assertContentEquals("gamma".toByteArray(), payloads.read(idC))

            // Out-of-band file deletion forces rewrite and directory fsync.
            Files.delete(dir.resolve(idC))
            synced.clear()
            assertEquals(idC, payloads.put("gamma".toByteArray()))
            assertEquals(listOf(dir), synced)
            assertTrue(Files.isRegularFile(dir.resolve(idC)))

            // Out-of-band directory deletion re-syncs parent and directory.
            dir.toFile().deleteRecursively()
            synced.clear()
            assertEquals(idA, payloads.put("alpha".toByteArray()))
            assertEquals(listOf(root, dir), synced)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun relativeDirectoryPathResolvesAndSyncsParentAndEscapedBatchHandleThrows() {
        val cwd = Path.of("").toAbsolutePath().normalize()
        val uniqueName = "cal-payloads-rel-${java.util.UUID.randomUUID()}"
        val relPath = Path.of(uniqueName)
        assertNull(relPath.parent)
        val absPath = cwd.resolve(uniqueName)
        val synced = mutableListOf<Path>()
        try {
            val payloads = CalendarPayloads(relPath) { synced.add(it) }
            lateinit var escaped: CalendarPayloads.Batch
            payloads.batch {
                escaped = this
                put("rel".toByteArray())
            }
            assertEquals(listOf(cwd, absPath), synced)
            assertFailsWith<IllegalStateException> {
                escaped.put("after-close".toByteArray())
            }
        } finally {
            absPath.toFile().deleteRecursively()
        }
    }

    @Test
    fun roomCalendarLedgerBatchesAndSyncsDirectoryStrictlyBeforeEveryDaoWrite() {
        val root = Files.createTempDirectory("cal-ledger-seam")
        val dir = root.resolve("pending")
        val events = mutableListOf<String>()
        var failDirSync = false
        try {
            val payloads = CalendarPayloads(dir) { path ->
                if (failDirSync && path == dir) throw IOException("dir fsync failed")
                events += if (path == dir) "sync:dir" else "sync:parent"
            }
            val dao = RecordingCalendarDao(events)
            val ledger = RoomCalendarLedger(dao, payloads, root) { error("unexpected queue access") }

            // 1. appendPreview with 5 distinct events: 1 parent + 1 dir sync BEFORE dao.upsertPreview
            val preview = (1..5).map { n ->
                val note = sampleNote("ev-$n")
                SeenEvent(note.event, null, 41L, "Synthetic", 1_700_000_000_000L + n, note, setOf(n.toLong()))
            }
            ledger.appendPreview(1L, preview)
            assertEquals(listOf("sync:parent", "sync:dir", "dao:upsertPreview"), events)

            // 2. stage with multiple distinct identities + intents: 1 dir sync BEFORE dao.stage
            events.clear()
            val identities = (1..4).map { n ->
                CalendarIdentityRecord(
                    event = "id-$n",
                    occurrence = "",
                    pendingCanonical = """{"event":"id-$n"}""",
                )
            }
            val intents = (1..3).map { n ->
                CalendarIntentRecord(
                    id = "intent-$n",
                    day = "20261022",
                    segment = "100000_000",
                    bytes = """{"intent":$n}""".toByteArray(),
                    sealed = false,
                    identityKeys = listOf("id-$n" to ""),
                )
            }
            assertTrue(ledger.stage(identities, intents))
            assertEquals(listOf("sync:dir", "dao:stage"), events)

            // 3. saveIdentities with multiple distinct identities: 1 dir sync BEFORE dao.replaceIdentities
            events.clear()
            ledger.saveIdentities(
                (1..3).map { n ->
                    CalendarIdentityRecord("save-id-$n", "", pendingCanonical = """{"save":"id-$n"}""")
                },
            )
            assertEquals(listOf("sync:dir", "dao:replaceIdentities"), events)

            // 4. saveIntents with multiple distinct intents: 1 dir sync BEFORE dao.upsertIntents
            events.clear()
            ledger.saveIntents(
                (1..3).map { n ->
                    CalendarIntentRecord("save-intent-$n", "20261022", "110000_000", """{"s":$n}""".toByteArray(), false, emptyList())
                },
            )
            assertEquals(listOf("sync:dir", "dao:upsertIntents"), events)

            // 5. Failed directory fsync aborts before DAO write is ever invoked.
            events.clear()
            failDirSync = true
            assertFailsWith<IOException> {
                ledger.stage(
                    listOf(CalendarIdentityRecord("fail-id", "", pendingCanonical = """{"fail":1}""")),
                    listOf(CalendarIntentRecord("fail-intent", "20261022", "120000_000", """{"fail":2}""".toByteArray(), false, emptyList())),
                )
            }
            assertEquals(emptyList(), events)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun sampleNote(id: String) = CalendarNote(
        allDay = false,
        attendees = emptyList(),
        calendar = "Synthetic",
        change = CalendarChange.ADDED,
        changedAt = "2026-10-22T10:00:00-06:00",
        end = null,
        event = id,
        location = null,
        notes = "note-$id",
        occurrence = null,
        organizer = null,
        repeats = null,
        start = "2026-10-23T10:00:00-06:00",
        timeZone = "America/Denver",
        title = id,
    )

    private class RecordingCalendarDao(private val events: MutableList<String>) : CalendarDao {
        override fun cancellations(): List<CalendarCancellationRow> = emptyList()
        override fun beginCancellation(row: CalendarCancellationRow) = Unit
        override fun clearCancellations() = Unit
        override fun deleteIntent(id: String) = Unit
        override fun withdrawPreview(generation: Long, ids: List<Long>) = Unit
        override fun processedCount(generation: Long, boundary: String) = 0
        override fun discardCalendarSegment(id: String) = 0
        override fun settings(): CalendarSettingsRow? = null
        override fun upsertSettings(row: CalendarSettingsRow) = Unit
        override fun calendars(): List<CalendarCalendarRow> = emptyList()
        override fun upsertCalendars(rows: List<CalendarCalendarRow>) = Unit
        override fun deleteCalendarsExcept(ids: List<Long>) = Unit
        override fun countFor(generation: Long): CalendarCountRow? = null
        override fun upsertCount(row: CalendarCountRow) = Unit
        override fun identities(): List<CalendarIdentityRow> = emptyList()
        override fun upsertIdentities(rows: List<CalendarIdentityRow>) = Unit
        override fun clearIdentities() = Unit
        override fun intents(): List<CalendarIntentRow> = emptyList()
        override fun upsertIntents(rows: List<CalendarIntentRow>) {
            events += "dao:upsertIntents"
        }
        override fun capability(instanceId: String, caFingerprint: String): CalendarCapabilityRow? = null
        override fun upsertCapability(row: CalendarCapabilityRow) = Unit
        override fun clearCapabilities() = Unit
        override fun clearPreview(generation: Long) = Unit
        override fun upsertPreview(rows: List<CalendarPreviewRow>) {
            events += "dao:upsertPreview"
        }
        override fun previewCount(generation: Long): Int = 0
        override fun previewCounts(generation: Long): List<CalendarPreviewCount> = emptyList()
        override fun previewKeys(generation: Long, offset: Int, limit: Int): List<String> = emptyList()
        override fun previewRows(generation: Long, keys: List<String>): List<CalendarPreviewRow> = emptyList()
        override fun previewBodyRefs(): List<String> = emptyList()
        override fun intentBodyRefs(): List<String> = emptyList()
        override fun pendingBodyRefs(): List<String> = emptyList()
        override fun clearSealedIntents() = Unit
        override fun pendingImports(): List<CalendarCountRow> = emptyList()
        override fun pendingImportCount(): Int = 0
        override fun clearCompletedPreviews() = Unit
        override fun clearObsoletePreviews(current: Long, confirmed: Long) = Unit
        override fun intakeBySource(sourceId: String): SourceIntakeRow? = null
        override fun upsertIntake(row: SourceIntakeRow) = Unit
        override fun intakeSeenKeys(sourceId: String, keys: List<String>): List<String> = emptyList()
        override fun insertIntakeSeen(rows: List<SourceIntakeSeenRow>) = Unit
        override fun replaceIdentities(rows: List<CalendarIdentityRow>) {
            events += "dao:replaceIdentities"
        }
        override fun stage(
            identities: List<CalendarIdentityRow>,
            intents: List<CalendarIntentRow>,
            settings: CalendarSettingsRow?,
            count: CalendarCountRow?,
            canCommit: () -> Boolean,
            addedKeys: List<String>,
            nowEpochMs: Long,
        ): Boolean {
            events += "dao:stage"
            return true
        }
    }
}
