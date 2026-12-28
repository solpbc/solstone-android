// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.platform.obsidian

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.obsidian.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId

@RunWith(AndroidJUnit4::class)
class ObsidianLedgerDeviceTest {
    @Test fun maximumNoteAndFrozenBytesSurviveRestartAndFailedTransaction() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = "large-note-test"
        val text = "🌳".repeat(OBSIDIAN_MAX_TEXT_BYTES / 4)
        val bytes = (text + "tail").toByteArray(Charsets.UTF_8)
        val keys = obsidianWindow("2026-04-03T09:01:00-06:00")
        val batch = PreparedObsidianBatch(root, "test", "large.jsonl", keys, 1, 1)
        SqliteObsidianLedger(context).use { ledger ->
            ledger.transaction { ledger.put(root, "pending", "large", text); ledger.prepare(batch, bytes) }
            try { ledger.transaction { ledger.put(root, "pending", "large", "wrong"); error("rollback") } }
            catch (_: IllegalStateException) { }
        }
        SqliteObsidianLedger(context).use { ledger ->
            assertEquals(text, ledger.get(root, "pending", "large"))
            assertArrayEquals(bytes, ledger.batchBytes(root, batch.name))
            ledger.markSpooled(root, batch.name)
            assertArrayEquals(bytes, ledger.batchBytes(root, batch.name))
            ledger.retireBatch(root, batch.name)
            assertNull(ledger.batchBytes(root, batch.name))
            ledger.remove(root, "pending", "large")
        }
    }
    @Test fun stagedReadsResumeAcrossRealDatabaseReopensWithoutAdvancingReportedState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val root = "read-stage-${java.util.UUID.randomUUID()}"
        val time = 1_790_000_000_000L
        val entries = (1..5).map { ObsidianEntry("$it.md", null, null, "$it") }
        val seen = mutableListOf<String>()
        repeat(3) { pass ->
            SqliteObsidianLedger(context).use { ledger ->
                val stage = ObsidianReadStage(ledger, root)
                var reads = 0; var stop = false
                try {
                    stage.fill(entries, { seen += it.path; reads++; ObsidianRead.Stable(it.path) },
                        { time + pass * 1000 }, { stop }, { _, _ -> if (reads == 2) stop = true })
                } catch (_: java.util.concurrent.CancellationException) { }
                assertTrue(ledger.keys(root, "rows").isEmpty())
                assertTrue(ledger.keys(root, "pending").isEmpty())
            }
        }
        assertEquals(entries.map { it.path }, seen)
        SqliteObsidianLedger(context).use { ledger ->
            val stage = ObsidianReadStage(ledger, root)
            val engine = ObsidianEngine(ledger, java.time.ZoneId.of("UTC"))
            engine.scan(root, "test", entries, time + 600_000, stage::read, readStageToken = stage.token)
            stage.clearApplied()
            engine.closeDueWindows(time + 1_200_000)
            val lines = ledger.batches().filter { it.root == root }.flatMap {
                ledger.batchBytes(root, it.name)!!.toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty).map(::decodeObsidianChange).toList()
            }
            assertEquals(5, lines.size)
            assertEquals(obsidianStamp(time, java.time.ZoneId.of("UTC")), lines.first().observedAt)
            assertTrue(ledger.keys(root, "read_stage").isEmpty())
        }
    }

    @Test fun obsidianSessionRetiresLocallyDiscardedBatchWithoutResealingOrAdvancingInitialSent() {
        val baseContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tempRoot = java.nio.file.Files.createTempDirectory(baseContext.cacheDir.toPath(), "obsidian-retire-").toFile()
        val isolatedContext = object : android.content.ContextWrapper(baseContext) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getDatabasePath(name: String): java.io.File = tempRoot.resolve("db").apply { mkdirs() }.resolve(name)
            override fun getFilesDir(): java.io.File = tempRoot.resolve("files").apply { mkdirs() }
        }
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            baseContext,
            app.solstone.platform.persistence.room.SolstonePersistenceDatabase::class.java,
        ).build()
        val spoolDir = tempRoot.resolve("spool").toPath()
        val root = "retire-vault"
        val keys = obsidianWindow("2026-12-13T09:01:00Z")
        val batch = PreparedObsidianBatch(root, "Notes", "obsidian_001.jsonl", keys, 2, 2)
        val payload = "{\"note\":\"bad\"}\n".toByteArray(Charsets.UTF_8)
        val delivery = app.solstone.platform.foldersync.FolderDelivery(spoolDir, db)
        val segment = app.solstone.core.segment.SealedSegment(
            stream = "obsidian",
            key = app.solstone.core.model.SegmentKey(keys.day, keys.segment),
            wireKeys = keys,
            payloads = listOf(
                app.solstone.core.segment.SegmentPayload(
                    sourceId = "obsidian",
                    ref = app.solstone.core.sources.PayloadRef(
                        batch.name,
                        OBSIDIAN_MEDIA_TYPE,
                        payload.size.toLong(),
                        "001",
                    ),
                    captureStartEpochMs = keys.startEpochMs,
                    captureEndEpochMs = keys.endEpochMs,
                ),
            ),
            gaps = emptyList(),
        )
        val segmentId = requireNotNull(delivery.seal(segment, payload))
        db.segmentDao().updateState(segmentId, app.solstone.core.model.QueueState.FAILED)
        db.segmentDao().recordFailure(segmentId, 422, "obsidian_note_invalid")

        SqliteObsidianLedger(isolatedContext).use { ledger ->
            ledger.transaction {
                ledger.put(SqliteObsidianLedger.GLOBAL_ROOT, "settings", "root", root)
                ledger.put(root, "meta", "vault", "Notes")
                ledger.put(root, "meta", "initial_total", "2")
                ledger.put(root, "meta", "initial_sent", "0")
                ledger.prepare(batch, payload)
                ledger.markSpooled(root, batch.name)
            }
        }

        var sealedCalls = 0
        val session = ObsidianSession(
            context = isolatedContext,
            database = db,
            spoolDir = spoolDir,
            wishOn = { true },
            setEnabled = { true },
            ownerStopWitness = { null },
            onSealed = { sealedCalls += 1 },
            onChanged = {},
        )
        try {
            // While FAILED (obsidian_note_invalid), pending excludes the unfixable batch and observeDelivery does not re-seal it.
            session.observeDeliveryBlocking()
            assertEquals(0, session.ui.pending)
            assertEquals(0, session.ui.initialDone)
            assertEquals(0, sealedCalls)

            // Retire via FailedSegmentRetirer -> EVICTED + DISCARDED_LOCALLY.
            val retired = app.solstone.platform.persistence.room.FailedSegmentRetirer(spoolDir, db.segmentDao())
                .retire(segmentId)
            assertEquals(app.solstone.platform.persistence.room.FailedSegmentRetirementResult.Retired, retired)

            // observeDelivery retires the batch from the ledger without re-sealing or incrementing initial_sent.
            session.observeDeliveryBlocking()
            assertEquals(0, session.ui.pending)
            assertEquals(0, session.ui.initialDone)
            assertEquals(0, sealedCalls)
            SqliteObsidianLedger(isolatedContext).use { ledger ->
                assertTrue(ledger.batches().none { it.name == batch.name })
                assertEquals("0", ledger.get(root, "meta", "initial_sent"))
            }
        } finally {
            session.close()
            db.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test fun crossWindowMetadataSurvivesSqliteReopenAndFailedFlushRollsBack() {
        val baseContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tempRoot = java.nio.file.Files.createTempDirectory(baseContext.cacheDir.toPath(), "obsidian-xwin-").toFile()
        val isolatedContext = object : android.content.ContextWrapper(baseContext) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getNoBackupFilesDir(): java.io.File = tempRoot.resolve("no-backup").apply { mkdirs() }
        }
        val root = "xwin-${java.util.UUID.randomUUID()}"
        val zone = ZoneId.of("UTC")
        val w0 = java.time.OffsetDateTime.parse("2026-11-08T09:41:00Z").toInstant().toEpochMilli()
        val w1 = java.time.OffsetDateTime.parse("2026-11-08T09:47:00Z").toInstant().toEpochMilli()
        fun entry(path: String, at: Long, text: String) =
            ObsidianEntry(path, at, text.toByteArray(Charsets.UTF_8).size.toLong(), path)

        class FaultingLedger(private val delegate: ObsidianLedger, var failBucket: String? = null) : ObsidianLedger by delegate {
            override fun put(root: String, bucket: String, key: String, value: String) {
                if (failBucket == bucket) {
                    failBucket = null
                    error("injected failure on $bucket")
                }
                delegate.put(root, bucket, key, value)
            }
        }

        try {
            var expectedRowJson: String? = null
            val expectedRemovedKey = "20261108/094500_300/r.md"
            SqliteObsidianLedger(isolatedContext).use { ledger ->
                assertEquals(1, ledger.readableDatabase.version)
                val engine = ObsidianEngine(ledger, zone)
                engine.scan(root, "Notes",
                    listOf(entry("a.md", w0, "A"), entry("c.md", w0, "C"), entry("r.md", w0, "R")), w0,
                    { ObsidianRead.Stable(it.path.substring(0, 1).uppercase(java.util.Locale.ROOT), "id-${it.path}") })
                engine.closeDueWindows(w1)
                // Create double-sealed displacement so row a.md carries inc, sp, dsp, and pk; delete r.md for sw.
                engine.scan(root, "Notes",
                    listOf(entry("b.md", w1 + 10_000, "A"), entry("c.md", w0, "C"), entry("r.md", w0, "R")),
                    w1 + 10_000, { ObsidianRead.Stable("A", "id-a.md") })
                engine.scan(root, "Notes",
                    listOf(entry("b.md", w1 + 10_000, "A"), entry("a.md", w1 + 20_000, "C")),
                    w1 + 20_000, { ObsidianRead.Stable("C", "id-c.md") })
                engine.scan(root, "Notes", listOf(entry("a.md", w1 + 20_000, "C")), w1 + 30_000, { error("no read") })
                engine.scan(root, "Notes", listOf(entry("a.md", w1 + 20_000, "C")), w1 + 40_000, { error("no read") })
                expectedRowJson = ledger.get(root, "rows", "a.md")
            }

            // Reopen SQLite and verify inc, sp, dsp, pk, and sw survived round-trip.
            SqliteObsidianLedger(isolatedContext).use { ledger ->
                assertEquals(1, ledger.readableDatabase.version)
                val reopenedRow = ledger.get(root, "rows", "a.md")
                assertEquals(expectedRowJson, reopenedRow)
                val rowMap = app.solstone.core.pl.parseJson(requireNotNull(reopenedRow)) as Map<*, *>
                assertNotNull(rowMap["inc"])
                assertEquals("c.md", rowMap["sp"])
                assertEquals(listOf("a.md"), rowMap["dsp"])
                assertEquals(listOf("20261108/094500_300/a.md"), rowMap["pk"])

                val removedRaw = ledger.get(root, "pending", expectedRemovedKey)
                assertNotNull(removedRaw)
                val removedMap = app.solstone.core.pl.parseJson(requireNotNull(removedRaw)) as Map<*, *>
                assertEquals("20261108/094000_300", removedMap["sw"])

                fun bucket(b: String) = ledger.keys(root, b).sorted().associateWith { ledger.get(root, b, it) }
                val batchesBefore = ledger.batches().filter { it.root == root }
                val pendingBefore = bucket("pending")
                val sentBefore = bucket("sent")
                val rowsBefore = bucket("rows")

                // Failed closeDueWindows on sent and on rows rolls back cleanly.
                for (target in listOf("sent", "rows")) {
                    val faulting = FaultingLedger(ledger, target)
                    try {
                        ObsidianEngine(faulting, zone).closeDueWindows(w1 + 600_000)
                        fail("expected failure on $target")
                    } catch (_: IllegalStateException) { }
                    assertEquals(batchesBefore, ledger.batches().filter { it.root == root })
                    assertEquals(pendingBefore, bucket("pending"))
                    assertEquals(sentBefore, bucket("sent"))
                    assertEquals(rowsBefore, bucket("rows"))
                }

                // Failed scan deletion on rows rolls back cleanly.
                val engine = ObsidianEngine(ledger, zone)
                engine.scan(root, "Notes", emptyList(), w1 + 50_000, { error("no read") })
                val pendingPreDel = bucket("pending")
                val rowsPreDel = bucket("rows")
                val faulting = FaultingLedger(ledger, "rows")
                try {
                    ObsidianEngine(faulting, zone).scan(root, "Notes", emptyList(), w1 + 60_000, { error("no read") })
                    fail("expected scan failure")
                } catch (_: IllegalStateException) { }
                assertEquals(pendingPreDel, bucket("pending"))
                assertEquals(rowsPreDel, bucket("rows"))
            }

            // Reopen a final time to confirm rolled-back state persisted on disk.
            SqliteObsidianLedger(isolatedContext).use { ledger ->
                assertNotNull(ledger.get(root, "pending", "20261108/094500_300/a.md"))
                assertNotNull(ledger.get(root, "pending", expectedRemovedKey))
            }
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test fun obsidianSessionExcludesSupersededBatchAfterJournalHopFromPendingOnDeliveredJournal() {
        val baseContext = ApplicationProvider.getApplicationContext<android.content.Context>()
        val tempRoot = java.nio.file.Files.createTempDirectory(baseContext.cacheDir.toPath(), "obsidian-superseded-").toFile()
        val isolatedContext = object : android.content.ContextWrapper(baseContext) {
            override fun getApplicationContext(): android.content.Context = this
            override fun getDatabasePath(name: String): java.io.File = tempRoot.resolve("db").apply { mkdirs() }.resolve(name)
            override fun getFilesDir(): java.io.File = tempRoot.resolve("files").apply { mkdirs() }
        }
        val db = androidx.room.Room.inMemoryDatabaseBuilder(
            baseContext,
            app.solstone.platform.persistence.room.SolstonePersistenceDatabase::class.java,
        ).allowMainThreadQueries().build()
        val spoolDir = tempRoot.resolve("spool").toPath()
        val root = "hop-vault"
        val olderKeys = obsidianWindow("2026-12-13T09:01:00Z")
        val newerKeys = obsidianWindow("2026-12-13T09:11:00Z")
        val olderBatch = PreparedObsidianBatch(root, "Notes", "obsidian_old.jsonl", olderKeys, 3, 0)
        val payload = "{\"note\":\"v1\"}\n".toByteArray(Charsets.UTF_8)
        val delivery = app.solstone.platform.foldersync.FolderDelivery(spoolDir, db)

        fun sealObsidian(keys: app.solstone.core.model.WireKeys, name: String, sha: String): String =
            requireNotNull(
                delivery.seal(
                    app.solstone.core.segment.SealedSegment(
                        stream = "obsidian",
                        key = app.solstone.core.model.SegmentKey(keys.day, keys.segment),
                        wireKeys = keys,
                        payloads = listOf(
                            app.solstone.core.segment.SegmentPayload(
                                sourceId = "obsidian",
                                ref = app.solstone.core.sources.PayloadRef(name, OBSIDIAN_MEDIA_TYPE, payload.size.toLong(), sha),
                                captureStartEpochMs = keys.startEpochMs,
                                captureEndEpochMs = keys.endEpochMs,
                            ),
                        ),
                        gaps = emptyList(),
                    ),
                    payload,
                ),
            )

        val olderId = sealObsidian(olderKeys, olderBatch.name, "sha-old")
        db.segmentDao().updateState(olderId, app.solstone.core.model.QueueState.FAILED)
        db.segmentDao().recordAttempt(olderId, 2, 200L, "journal-B")
        db.segmentDao().recordFailure(olderId, 500, "retry")

        val newerId = sealObsidian(newerKeys, "obsidian_new.jsonl", "sha-new")
        db.segmentDao().updateState(newerId, app.solstone.core.model.QueueState.EVICTED)
        db.segmentDao().recordAttempt(newerId, 1, 150L, "journal-A")

        SqliteObsidianLedger(isolatedContext).use { ledger ->
            ledger.transaction {
                ledger.put(SqliteObsidianLedger.GLOBAL_ROOT, "settings", "root", root)
                ledger.put(root, "meta", "vault", "Notes")
                ledger.prepare(olderBatch, payload)
                ledger.markSpooled(root, olderBatch.name)
            }
        }

        var activeJournal: String? = "journal-A"
        val session = ObsidianSession(
            context = isolatedContext,
            database = db,
            spoolDir = spoolDir,
            wishOn = { true },
            setEnabled = { true },
            ownerStopWitness = { null },
            onSealed = {},
            onChanged = {},
            currentJournalId = { activeJournal },
        )
        try {
            // On journal-A (which already has newerId), olderBatch is superseded -> excluded from ui.pending.
            session.observeDeliveryBlocking()
            assertEquals(0, session.ui.pending)

            // On journal-B (which has no delivered newer batch), olderBatch still counts as pending.
            activeJournal = "journal-B"
            session.observeDeliveryBlocking()
            assertEquals(3, session.ui.pending)
        } finally {
            session.close()
            db.close()
            tempRoot.deleteRecursively()
        }
    }

}
