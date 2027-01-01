// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.model.WireKeys
import app.solstone.core.observer.IngestDescriptors
import app.solstone.core.observer.IngestFileDescriptor
import app.solstone.core.observer.IngestOutcome
import app.solstone.core.observer.ObserverIngestClient
import app.solstone.core.observer.ReconcileAuthException
import app.solstone.core.observer.ReconcileUnavailableException
import app.solstone.core.observer.ReconcileVerdict
import app.solstone.core.observer.SegmentReconciler
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.HttpResponse
import app.solstone.core.queue.QueueEvent
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.DirectoryRemovalResult
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.SpoolDirectoryRemover
import app.solstone.platform.persistence.room.SyncStateRow
import java.io.InputStream
import java.io.FileNotFoundException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SegmentDrainerTest {
    @Test
    fun lostAdmissionAfterIngestRetainsBothPhoneAndWatchPayloadsForRetry() {
        for (stream in listOf(MAIN_STREAM, "watch")) {
            val f = TestFixture()
            val (segment, dir) = f.createSegment("sample", stream = stream)
            var accepted = false
            val result = drainSegments(
                f.store, uploadAll, { manifest, data ->
                    acceptedIngest("srv")(manifest, data).also { accepted = true }
                }, openBytes, { NOW }, f.store::log, f.finisher,
                receiptCurrent = { !accepted },
            )
            assertTrue(accepted)
            assertEquals(SyncOutcome.RETRY, result.workOutcome)
            assertEquals(QueueState.UPLOADING, f.store.row(segment.id).state)
            assertTrue(Files.readAllBytes(dir.resolve("sample.bin")).contentEquals(byteArrayOf(1)))
            val retry = drainSegments(
                f.store, uploadAll, acceptedIngest("srv"), openBytes, { NOW + 86_400_000L }, f.store::log,
                f.finisher, receiptCurrent = { true },
            )
            assertEquals(SyncOutcome.SUCCESS, retry.workOutcome)
            assertEquals(QueueState.EVICTED, f.store.row(segment.id).state)
            assertFalse(Files.exists(dir))
        }
    }

    @Test fun aNewStopWitnessHoldsBytesWithoutAnySourceCallback() {
        val f = TestFixture()
        val (notes, _) = f.createSegment("090000_300", stream = "obsidian")
        var witness: String? = "stop-one"
        val acknowledged = "stop-one"
        val sent = mutableListOf<String>()
        fun allowed() = !app.solstone.core.obsidian.obsidianOwnerStopHolds(witness, acknowledged)
        drainSegments(f.store, { manifests, day -> witness = "stop-two"; uploadAll(manifests, day) },
            { m, bytes -> sent += m.key.segment; acceptedIngest("srv")(m, bytes) }, openBytes,
            { NOW }, f.store::log, f.finisher, obsidianCurrent = ::allowed)
        assertTrue(sent.isEmpty()); assertEquals(0, f.store.row(notes.id).attemptCount)
        // Cold sender reads the same persisted witness; no Activity or source callback is needed.
        drainSegments(f.store, uploadAll, { m, bytes -> sent += m.key.segment; acceptedIngest("srv")(m, bytes) },
            openBytes, { NOW }, f.store::log, f.finisher, obsidianCurrent = ::allowed)
        assertTrue(sent.isEmpty())
        witness = null // a global resume releases a purely global hold
        drainSegments(f.store, uploadAll, { m, bytes -> sent += m.key.segment; acceptedIngest("srv")(m, bytes) },
            openBytes, { NOW }, f.store::log, f.finisher, obsidianCurrent = ::allowed)
        assertEquals(listOf("090000_300"), sent)
    }

    @Test
    fun obsidianBackoffHoldsLaterWindowsWhileOtherSourcesDrain() {
        val f = TestFixture()
        val (old, _) = f.createSegment("090000_300", stream = "obsidian", state = QueueState.FAILED,
            attemptCount = 20, lastAttemptAt = NOW, lastStatusCode = 503)
        val (later, _) = f.createSegment("090500_300", stream = "obsidian", sealedAt = 2)
        val (main, _) = f.createSegment("main", sealedAt = 3)
        val sent = mutableListOf<String>()
        drainSegments(f.store, uploadAll, { m, bytes -> sent += m.key.segment; acceptedIngest("srv")(m, bytes) },
            openBytes, { NOW }, f.store::log, f.finisher)
        assertEquals(listOf("main"), sent)
        assertEquals(QueueState.FAILED, f.store.row(old.id).state)
        assertEquals(QueueState.SEALED, f.store.row(later.id).state)
        assertEquals(QueueState.EVICTED, f.store.row(main.id).state)
        drainSegments(f.store, uploadAll, { m, bytes -> sent += m.key.segment; acceptedIngest("srv")(m, bytes) },
            openBytes, { NOW + 172_800_000L }, f.store::log, f.finisher)
        assertEquals(listOf("main", "090000_300", "090500_300"), sent)
        assertEquals(QueueState.EVICTED, f.store.row(later.id).state)
    }

    @Test
    fun obsidianFailureDuringDrainCannotBeOvertaken() {
        val f = TestFixture()
        val (old, _) = f.createSegment("090000_300", stream = "obsidian")
        val (later, _) = f.createSegment("090500_300", stream = "obsidian", sealedAt = 2)
        val sent = mutableListOf<String>()
        drainSegments(f.store, uploadAll, { m, _ -> sent += m.key.segment; listOf(IngestOutcome.Rejected(503, "")) },
            openBytes, { NOW }, f.store::log, f.finisher)
        assertEquals(listOf("090000_300"), sent)
        assertEquals(QueueState.FAILED, f.store.row(old.id).state)
        assertEquals(QueueState.SEALED, f.store.row(later.id).state)
    }

    @Test
    fun heldScreenshotsDoNotSpendTheEntireDrainLimit() {
        val f = TestFixture()
        repeat(DRAIN_SEGMENT_CAP) { i ->
            f.createSegment("held$i", stream = "screenshots", sealedAt = i + 1L)
        }
        val (current, _) = f.createSegment("current", stream = "screenshots", sealedAt = DRAIN_SEGMENT_CAP + 1L)
        f.createSegment("main", sealedAt = DRAIN_SEGMENT_CAP + 2L)
        val sent = mutableListOf<String>()
        val result = drainSegments(f.store, uploadAll, { manifest, bytes ->
            sent += manifest.key.segment
            acceptedIngest("srv")(manifest, bytes)
        }, openBytes, { NOW }, f.store::log, f.finisher, screenshotsCurrent = { it == null || it == current.id })
        assertEquals(listOf("current", "main"), sent)
        assertEquals(SyncOutcome.SUCCESS, result.workOutcome)
    }

    @Test
    fun anEditDuringReconciliationAlsoStopsAnInterruptedScreenshotRetry() {
        val f = TestFixture()
        val (old, _) = f.createSegment("090000_300", stream = "screenshots", state = QueueState.UPLOADING)
        val (other, _) = f.createSegment("090500_300", stream = "screenshots", sealedAt = 2)
        val sent = mutableListOf<String>()
        var edited = false
        drainSegments(f.store, { manifests, day ->
            edited = true
            uploadAll(manifests, day)
        }, { manifest, bytes ->
            sent += manifest.key.segment
            acceptedIngest("srv")(manifest, bytes)
        }, openBytes, { NOW }, f.store::log, f.finisher, screenshotsCurrent = { id -> !edited || id != old.id })
        assertEquals(listOf("090500_300"), sent)
        assertEquals(QueueState.FAILED, f.store.row(old.id).state)
        assertEquals(QueueState.EVICTED, f.store.row(other.id).state)
    }

    @Test
    fun screenshotsTurnedOffDuringAnUploadHoldTheRestWhileOtherSourcesDrain() {
        val f = TestFixture()
        val shots = listOf("090000_300", "090500_300", "091000_300").mapIndexed { at, leaf ->
            f.createSegment(leaf, stream = "screenshots", sealedAt = at + 1L).first
        }
        val (main, _) = f.createSegment("main", sealedAt = 4)
        var allowed = true
        val sent = mutableListOf<String>()
        drainSegments(f.store, uploadAll, { m, bytes ->
            allowed = false
            sent += m.key.segment
            acceptedIngest("srv")(m, bytes)
        }, openBytes, { NOW }, f.store::log, f.finisher, screenshotsCurrent = { allowed })
        assertEquals(listOf("090000_300", "main"), sent)
        assertEquals(QueueState.EVICTED, f.store.row(shots.first().id).state)
        for (held in shots.drop(1)) {
            assertEquals(QueueState.SEALED, f.store.row(held.id).state)
            assertEquals(0, f.store.row(held.id).attemptCount)
        }
        assertEquals(QueueState.EVICTED, f.store.row(main.id).state)
    }

    @Test
    fun obsidianPauseAfterListingHoldsThePayloadAndOtherSourcesContinue() {
        val f = TestFixture()
        val (notes, _) = f.createSegment("090000_300", stream = "obsidian")
        val (main, _) = f.createSegment("main", sealedAt = 2)
        var allowed = true
        val sent = mutableListOf<String>()
        drainSegments(f.store, { m, day -> allowed = false; uploadAll(m, day) },
            { m, bytes -> sent += m.key.segment; acceptedIngest("srv")(m, bytes) }, openBytes,
            { NOW }, f.store::log, f.finisher, obsidianCurrent = { allowed })
        assertEquals(listOf("main"), sent)
        assertEquals(QueueState.SEALED, f.store.row(notes.id).state)
        assertEquals(0, f.store.row(notes.id).attemptCount)
        assertEquals(QueueState.EVICTED, f.store.row(main.id).state)
    }

    @Test
    fun invalidObsidianFileStaysAsideWithoutBlockingTheNextWindow() {
        val f = TestFixture()
        val (bad, _) = f.createSegment("090000_300", stream = "obsidian")
        val (good, _) = f.createSegment("090500_300", stream = "obsidian", sealedAt = 2)
        drainSegments(f.store, uploadAll, { m, bytes ->
            if (m.key.segment == "090000_300") listOf(IngestOutcome.Failed("obsidian_note_invalid"))
            else acceptedIngest("srv")(m, bytes)
        }, openBytes, { NOW }, f.store::log, f.finisher)
        assertEquals(QueueState.FAILED, f.store.row(bad.id).state)
        assertEquals("obsidian_note_invalid", f.store.row(bad.id).lastError)
        assertEquals(QueueState.EVICTED, f.store.row(good.id).state)
    }

    @Test
    fun interpretedObsidianAcknowledgementsDoNotRequireCustodyOfTheDiscardedInput() {
        val file = BundleFile("obsidian", "obsidian_input.jsonl", "input-hash", 10, "application/x-ndjson", 1, 2)
        val manifest = BundleManifest(SegmentKey(DAY, "090000_300"), listOf(file), emptyList())
        val transformed = IngestDescriptors.Listed(listOf(
            IngestFileDescriptor("note_transcript.md", "note_transcript.md", 23, "transcript-hash", "written")))
        for (outcome in listOf(
            IngestOutcome.Accepted("srv", transformed),
            IngestOutcome.Duplicate("srv", IngestDescriptors.Listed(emptyList())),
            IngestOutcome.Collision("srv", transformed),
        )) {
            assertEquals(SegmentSyncResult.Uploaded, resolveIngestOutcomes(manifest, listOf(outcome)))
            // The contract exception is restricted to Obsidian. Ordinary uploads retain exact custody.
            for (source in listOf("audio", "calendar")) {
                val ordinary = manifest.copy(files = listOf(file.copy(sourceId = source)))
                assertTrue(resolveIngestOutcomes(ordinary, listOf(outcome)) is SegmentSyncResult.Retry)
            }
        }
        assertEquals(SegmentSyncResult.Retry(409, "obsidian_note_ahead"), resolveIngestOutcomes(manifest,
            listOf(IngestOutcome.Rejected(409, """{"reason_code":"obsidian_note_ahead"}"""))))
    }

    @Test
    fun obsidianAcknowledgementNeverRetiresUnprovenOrdinaryBytesInAMixedManifest() {
        val derived = IngestDescriptors.Listed(listOf(
            IngestFileDescriptor("note_transcript.md", "note_transcript.md", 100, "derived-hash", "written")))
        val badReceipts = listOf(IngestDescriptors.Absent,
            IngestDescriptors.Listed(listOf(IngestFileDescriptor("audio.bin", "audio.bin", 2, "wrong", "written"))),
            IngestDescriptors.Listed(listOf(IngestFileDescriptor("audio.bin", "audio.bin", 1, "audio-hash", "received_not_written"))))
        for (bad in badReceipts) {
            val f = TestFixture()
            val (row, directory) = f.createSegment("mixed", files = listOf(
                BundleFile("obsidian", "obsidian_input.jsonl", "input-hash", 1, "application/x-ndjson", 1, 2),
                BundleFile("audio", "audio.bin", "audio-hash", 1, "application/octet-stream", 1, 2)))
            val report = drainSegments(f.store, uploadAll, { _, _ -> listOf(
                IngestOutcome.Accepted("srv", derived), IngestOutcome.Accepted("srv", bad)) },
                openBytes, { NOW }, f.store::log, f.finisher)
            assertTrue(report.failedThisRun)
            assertEquals(QueueState.FAILED, f.store.row(row.id).state)
            assertTrue(Files.exists(directory))
        }
    }

    @Test
    fun transformedAndEmptyObsidianAcknowledgementsAdvanceEveryOrderedWindow() {
        val f = TestFixture()
        val leaves = listOf("090000_300", "090500_300", "091000_300")
        val rows = leaves.mapIndexed { i, leaf ->
            f.createSegment(leaf, stream = "obsidian", sealedAt = i.toLong(), files = listOf(
                BundleFile("obsidian", "obsidian_$leaf.jsonl", "input-$leaf", 1, "application/x-ndjson", 1, 2)))
        }
        val sent = mutableListOf<String>()
        val derived = IngestDescriptors.Listed(listOf(
            IngestFileDescriptor("note_transcript.md", "note_transcript.md", 100, "derived-hash", "written")))
        val report = drainSegments(f.store, uploadAll, { m, _ ->
            sent += m.key.segment
            listOf(when (sent.size) {
                1 -> IngestOutcome.Accepted("srv", derived)
                2 -> IngestOutcome.Duplicate("srv", IngestDescriptors.Listed(emptyList()))
                else -> IngestOutcome.Collision("srv", derived)
            })
        }, openBytes, { NOW }, f.store::log, f.finisher)
        assertEquals(leaves, sent)
        assertFalse(report.failedThisRun)
        rows.forEach { (row, directory) ->
            assertEquals(QueueState.EVICTED, f.store.row(row.id).state)
            assertFalse(Files.exists(directory))
        }
    }


    @Test
    fun watchDrainDoesNotRegroupALaterReturnToAnEarlierLocalDay() {
        val fixture = TestFixture()
        val expected = listOf("first", "middle", "last")
        fixture.createSegment("first", day = "20261109", stream = "watch", sealedAt = 1)
        fixture.createSegment("middle", day = "20261110", stream = "watch", sealedAt = 2)
        fixture.createSegment("last", day = "20261109", stream = "watch", sealedAt = 3)
        val sent = mutableListOf<String>()
        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, bytes -> sent += manifest.key.segment; acceptedIngest("uploaded")(manifest, bytes) },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )
        assertEquals(expected, sent)
        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
    }

    @Test
    fun aCalendarSwitchAfterClaimPreventsTheRequestAndItsRetry() {
        val fixture = TestFixture()
        val (calendar, _) = fixture.createSegment("cal", stream = CALENDAR_STREAM)
        var switched = false
        val store = object : DrainStore by fixture.store {
            override fun calendarHeld() = switched
        }
        repeat(2) {
            drainSegments(store, uploadAll, { _, _ -> error("withdrawn calendar reached ingest") },
                openBytes, { NOW }, fixture.store::log, fixture.finisher, readStoredZone = {
                    switched = true
                    null
                })
        }
        assertTrue(switched)
        assertEquals(QueueState.FAILED, fixture.store.row(calendar.id).state)
    }

    @Test
    fun leavingTheJournalDuringCalendarCleanupKeepsTheSurvivorForTheNextPairing() {
        val fixture = TestFixture()
        val (row, _) = fixture.createSegment("cal", stream = CALENDAR_STREAM)
        var paired = true
        val store = object : DrainStore by fixture.store {
            override fun calendarHeld(): Boolean {
                if (app.solstone.platform.persistence.room.calendarDeliveryLock.isHeldByCurrentThread) paired = false
                return false
            }
        }
        drainSegments(store, uploadAll, { _, _ -> error("sent to the old journal") }, openBytes,
            { NOW }, fixture.store::log, fixture.finisher, pairingCurrent = { paired })
        assertFalse(paired)
        assertEquals(QueueState.SEALED, fixture.store.row(row.id).state)
        drainSegments(fixture.store, uploadAll, acceptedIngest("new"), openBytes,
            { NOW }, fixture.store::log, fixture.finisher)
        assertEquals(QueueState.EVICTED, fixture.store.row(row.id).state)
    }

    @Test
    fun aFullBatchOfHeldCalendarsLeavesRoomForOtherSources() {
        val fixture = TestFixture()
        repeat(DRAIN_SEGMENT_CAP) { fixture.createSegment("cal-$it", stream = CALENDAR_STREAM) }
        val (main, _) = fixture.createSegment("audio", sealedAt = 2)
        val store = object : DrainStore by fixture.store {
            override fun calendarHeld() = true
        }
        drainSegments(store, uploadAll, acceptedIngest("srv"), openBytes, { NOW },
            fixture.store::log, fixture.finisher)
        assertEquals(QueueState.EVICTED, fixture.store.row(main.id).state)
        assertEquals(DRAIN_SEGMENT_CAP, fixture.store.pendingCount(CALENDAR_STREAM))
    }

    @Test
    fun holdingCalendarLeavesItSealedWhileObserverFilesDrain() {
        val fixture = TestFixture()
        val (calendar, _) = fixture.createSegment("cal", stream = CALENDAR_STREAM, sealedAt = 1)
        val (main, _) = fixture.createSegment("main", sealedAt = 2)
        var calendarIngests = 0

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                if (manifest.files.any { it.sourceId == CALENDAR_STREAM }) calendarIngests++
                acceptedIngest("srv")(manifest, fileBytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
            postCalendar = false,
        )

        assertEquals(0, calendarIngests)
        assertEquals(QueueState.SEALED, fixture.store.row(calendar.id).state)
        assertEquals(QueueState.EVICTED, fixture.store.row(main.id).state)
        assertFalse(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue((fixture.store.syncState?.pendingCount ?: 0) > 0)
    }

    @Test
    fun calendarNoteInvalidStaysPutAndOtherSegmentsContinue() {
        val fixture = TestFixture()
        val (calendar, _) = fixture.createSegment(
            "cal",
            stream = CALENDAR_STREAM,
            files = listOf(BundleFile(CALENDAR_STREAM, "note.ndjson", "sha-cal", 1, "application/x-ndjson", 1, 2)),
            sealedAt = 1,
        )
        val (main, _) = fixture.createSegment("main", sealedAt = 2)

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                if (manifest.files.any { it.sourceId == CALENDAR_STREAM }) {
                    manifest.files.forEach { fileBytes(it).close() }
                    listOf(IngestOutcome.Failed("calendar_note_invalid"))
                } else {
                    acceptedIngest("srv")(manifest, fileBytes)
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(QueueState.FAILED, fixture.store.row(calendar.id).state)
        assertEquals("calendar_note_invalid", fixture.store.row(calendar.id).lastError)
        assertNull(fixture.store.row(calendar.id).lastStatusCode)
        assertEquals(QueueState.EVICTED, fixture.store.row(main.id).state)
        assertFalse(report.failedThisRun)
        assertFalse(fixture.store.eventsFor(calendar.id).contains(QueueEvent.FINISH))
    }

    @Test
    fun drainsSealedUploadAndPersistsCleanSuccess() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv-a"),
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
        assertNull(fixture.store.row(seg.id).lastError)
        assertEquals(1, fixture.store.row(seg.id).attemptCount)
        assertEquals(0, fixture.store.syncState!!.pendingCount)
        assertEquals(NOW, fixture.store.syncState!!.lastSuccessAt)
    }

    @Test
    fun aSegmentSealedDuringTheDrainGoesOutInTheSameRun() {
        val fixture = TestFixture()
        val (first, firstDir) = fixture.createSegment("a")
        var later: SegmentRow? = null
        var ingests = 0
        val accept = acceptedIngest("srv")

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                ingests += 1
                // The seal-time sync request is dropped while this run holds the queue, so this
                // run is the only thing that can carry the segment sealed under it.
                if (later == null) later = fixture.createSegment("b", sealedAt = 2).first
                accept(manifest, fileBytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertEquals(2, ingests)
        assertEquals(QueueState.EVICTED, fixture.store.row(first.id).state)
        assertEquals(QueueState.EVICTED, fixture.store.row(later!!.id).state)
        assertFalse(Files.exists(firstDir))
        assertEquals(0, fixture.store.syncState!!.pendingCount)
    }

    @Test
    fun anUnpairDuringTheDrainSendsNothingMoreToTheJournalLeft() {
        val fixture = TestFixture()
        val (first, _) = fixture.createSegment("a", sealedAt = 1)
        val (second, secondDir) = fixture.createSegment("b", sealedAt = 2)
        val (otherDay, _) = fixture.createSegment("c", day = "20260618", sealedAt = 3)
        var paired = true
        var ingests = 0
        val accept = acceptedIngest("srv")
        val listed = mutableListOf<String>()

        val report = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day ->
                listed += day
                uploadAll(manifests, day)
            },
            ingest = { manifest, fileBytes ->
                ingests += 1
                // The owner unpairs while the first segment is in flight.
                paired = false
                accept(manifest, fileBytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
            pairingCurrent = { paired },
        )

        assertEquals(1, ingests)
        assertEquals(listOf(DAY), listed)
        assertEquals(QueueState.EVICTED, fixture.store.row(first.id).state)
        // What was still waiting is untouched: no attempt, no verdict, nothing tying it to the
        // journal the owner left. It goes to the next journal the owner pairs and confirms.
        listOf(second, otherDay).forEach { waiting ->
            val row = fixture.store.row(waiting.id)
            assertEquals(QueueState.SEALED, row.state)
            assertEquals(0, row.attemptCount)
            assertNull(row.lastStatusCode)
            assertNull(row.lastError)
        }
        assertTrue(Files.exists(secondDir))
        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertFalse(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertNull(fixture.store.syncState!!.lastFailureAt)
        assertEquals(2, fixture.store.syncState!!.pendingCount)
    }

    @Test
    fun anAuthRefusalLeavesTheSegmentDueForTheNextRun() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")

        val refused = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { _, _ -> listOf(IngestOutcome.Rejected(401, "unauthorized")) },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.FAILURE, refused.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertEquals(1, fixture.store.syncState!!.pendingCount)

        // The refusal was about the pairing, not the segment: the very next run, at the same
        // instant, takes it again and a journal that accepts it gets it.
        val accepted = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv-a"),
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, accepted.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
        assertEquals(0, fixture.store.syncState!!.pendingCount)
    }

    @Test
    fun processedVerdictSkipsUploadAndMarksUploaded() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment(
            "a",
            files = listOf(BundleFile("audio", "a.bin", "a".repeat(64), 3, "application/octet-stream", 1, 2)),
        )
        val fakeHttp = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(
                200,
                emptyMap(),
                """{"items":[{"key":"a","files":[{"name":"a.bin","size":3,"sha256":"${"a".repeat(64)}","status":"processed"}]}],"total":1,"protocol_version":3}"""
                    .toByteArray(),
            )
        }
        var ingestCount = 0

        drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(fakeHttp).diff(manifests, day) },
            ingest = { _, _ ->
                ingestCount += 1
                error("ingest must not be called for a held segment")
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(0, ingestCount)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun recoversUploadingViaMarkFailedThenRetryThenUpload() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a", state = QueueState.UPLOADING)

        drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv-a"),
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(
            listOf(QueueEvent.MARK_FAILED, QueueEvent.RETRY, QueueEvent.MARK_UPLOADED, QueueEvent.FINISH),
            fixture.store.eventsFor(seg.id),
        )
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
        assertNull(fixture.store.row(seg.id).lastError)
        assertEquals(1, fixture.store.row(seg.id).attemptCount)
    }

    @Test
    fun allHardFailuresReturnRetryNoCleanNoStamp() {
        val store = FakeDrainStore(
            segment("a", sealedAt = 1),
            segment("b", sealedAt = 2),
            files = mapOf("a" to listOf(file("a")), "b" to listOf(file("b"))),
            syncState = SyncStateRow(pendingCount = 2, lastSuccessAt = 123, lastFailureAt = null),
        )

        val report = drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = rejectedIngest(422),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertFalse(report.cleanDrain)
        assertTrue(report.failedThisRun)
        assertEquals(123, store.syncState!!.lastSuccessAt)
        assertEquals(QueueState.FAILED, store.row("a").state)
        assertEquals(QueueState.FAILED, store.row("b").state)
    }

    @Test
    fun typedProtocolFailuresRetainPayloadBytes() {
        listOf<List<IngestOutcome>>(
            listOf(IngestOutcome.Failed(null)),
            listOf(IngestOutcome.UnknownStatus("future")),
            listOf(IngestOutcome.MalformedResponse("invalid_json")),
        ).forEach { outcome ->
            val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))
            val payload = byteArrayOf(1, 2, 3)
            var ingested: ByteArray? = null

            drainSegments(
                store = store,
                reconcile = uploadAll,
                ingest = { manifest, fileBytes ->
                    ingested = fileBytes(manifest.files.single()).use { it.readBytes() }
                    outcome
                },
                openPayload = { _, _ -> payload.inputStream() },
                now = { NOW },
                log = store::log,
                finisher = dummyFinisher(),
            )

            assertContentEquals(byteArrayOf(1, 2, 3), requireNotNull(ingested))
            assertContentEquals(byteArrayOf(1, 2, 3), payload)
            assertEquals(QueueState.FAILED, store.row("a").state)
        }
    }

    @Test
    fun emptyQueueReturnsSuccessAndClean() {
        val store = FakeDrainStore(syncState = SyncStateRow(pendingCount = 0, lastSuccessAt = null, lastFailureAt = null))

        val report = drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = acceptedIngest("unused"),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertEquals(NOW, store.syncState!!.lastSuccessAt)
    }

    @Test
    fun idleBackfillInBackoffReturnsSuccessButNotClean() {
        val store = FakeDrainStore(
            segment(
                "failed",
                QueueState.FAILED,
                attemptCount = 1,
                lastAttemptAt = NOW - 1_000,
                lastStatusCode = 500,
            ),
            files = mapOf("failed" to listOf(file("failed"))),
            syncState = SyncStateRow(pendingCount = 1, lastSuccessAt = 100, lastFailureAt = 50),
        )

        val report = drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = acceptedIngest("unused"),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertFalse(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertEquals(100, store.syncState!!.lastSuccessAt)
        assertEquals(1, store.syncState!!.pendingCount)
        assertTrue(store.events.isEmpty())
    }

    @Test
    fun payloadMissingMarksSegmentFailedAndContinues() {
        val fixture = TestFixture()
        val (missing, _) = fixture.createSegment("missing", sealedAt = 1, writeDisk = false)
        val (ok, okDir) = fixture.createSegment("ok", sealedAt = 2, writeDisk = true)

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv"),
            openPayload = { segment, _ ->
                if (segment.id == missing.id) throw FileNotFoundException("missing")
                byteArrayOf(1).inputStream()
            },
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertTrue(report.failedThisRun)
        assertEquals(QueueState.FAILED, fixture.store.row(missing.id).state)
        assertEquals("payload missing", fixture.store.row(missing.id).lastError)
        assertEquals(QueueState.EVICTED, fixture.store.row(ok.id).state)
        assertFalse(Files.exists(okDir))
        assertTrue(fixture.store.logs.any { it.contains("payload missing ${missing.id}") })
    }

    @Test
    fun payloadPathViolationMarksFailedAndContinues() {
        val fixture = TestFixture()
        val (bad, _) = fixture.createSegment("bad", sealedAt = 1, writeDisk = false)
        val (ok, okDir) = fixture.createSegment("ok", sealedAt = 2, writeDisk = true)

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv"),
            openPayload = { segment, _ ->
                if (segment.id == bad.id) throw IllegalArgumentException("bad path")
                byteArrayOf(1).inputStream()
            },
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertTrue(report.failedThisRun)
        assertEquals(QueueState.FAILED, fixture.store.row(bad.id).state)
        assertEquals("payload unreadable", fixture.store.row(bad.id).lastError)
        assertEquals(QueueState.EVICTED, fixture.store.row(ok.id).state)
        assertFalse(Files.exists(okDir))
        assertTrue(fixture.store.logs.any { it.contains("payload unreadable ${bad.id}") })
    }

    @Test
    fun reconcileUnavailableLeavesDayDrainableAndRetries() {
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))

        val report = drainSegments(
            store = store,
            reconcile = { _, _ -> throw ReconcileUnavailableException(500) },
            ingest = acceptedIngest("unused"),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertTrue(report.failedThisRun)
        assertEquals(QueueState.SEALED, store.row("a").state)
        assertTrue(store.events.isEmpty())
        assertTrue(store.logs.any { it.contains("reconcile unavailable day=$DAY") })
    }

    @Test
    fun reconcileAuthHaltsWithFailure() {
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))

        val report = drainSegments(
            store = store,
            reconcile = { _, _ -> throw ReconcileAuthException(401) },
            ingest = acceptedIngest("unused"),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.FAILURE, report.workOutcome)
        assertFalse(report.cleanDrain)
        assertTrue(report.failedThisRun)
        assertEquals(QueueState.SEALED, store.row("a").state)
        assertTrue(store.logs.any { it.contains("reconcile auth halt day=$DAY") })
    }

    @Test
    fun capLimitsAttemptsAndLeavesRemainderDueRetrying() {
        val fixture = TestFixture()
        val segments = (0 until 51).map { index ->
            fixture.createSegment("seg-$index", sealedAt = index.toLong()).first
        }
        var ingestCount = 0

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                ingestCount += 1
                manifest.files.forEach { fileBytes(it).close() }
                listOf(
                    IngestOutcome.Accepted(
                        "srv-${manifest.key.segment}",
                        IngestDescriptors.Listed(
                            manifest.files.map {
                                IngestFileDescriptor(
                                    submitted = it.name,
                                    written = it.name,
                                    size = it.byteSize,
                                    sha256 = it.sha256,
                                    disposition = "written",
                                )
                            },
                        ),
                    ),
                )
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(50, ingestCount)
        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertFalse(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertEquals(1, fixture.store.syncState!!.pendingCount)
    }

    @Test
    fun logsClaimPayloadAndReconcileCatches() {
        val claimStore = FakeDrainStore(segment("claim"), files = mapOf("claim" to listOf(file("claim"))))
        claimStore.failAdvanceFor += "claim"
        drainSegments(claimStore, uploadAll, acceptedIngest("unused"), openBytes, { NOW }, claimStore::log, dummyFinisher())

        val payloadStore = FakeDrainStore(segment("payload"), files = mapOf("payload" to listOf(file("payload"))))
        drainSegments(
            payloadStore,
            uploadAll,
            acceptedIngest("unused"),
            { _, _ -> throw FileNotFoundException("missing") },
            { NOW },
            payloadStore::log,
            dummyFinisher(),
        )

        val reconcileStore = FakeDrainStore(segment("reconcile"), files = mapOf("reconcile" to listOf(file("reconcile"))))
        drainSegments(
            reconcileStore,
            { _, _ -> throw ReconcileUnavailableException(500) },
            acceptedIngest("unused"),
            openBytes,
            { NOW },
            reconcileStore::log,
            dummyFinisher(),
        )

        assertTrue(claimStore.logs.any { it.contains("claim failed claim") })
        assertTrue(payloadStore.logs.any { it.contains("payload missing payload") })
        assertTrue(reconcileStore.logs.any { it.contains("reconcile unavailable day=$DAY") })
    }

    @Test
    fun multiSourceFirstInvalidSecondValidFailsSegment() {
        val audioFile = file("a").copy(name = "audio.bin", sourceId = "audio", sha256 = "sha-audio")
        val videoFile = file("a").copy(name = "video.bin", sourceId = "video", sha256 = "sha-video")
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(audioFile, videoFile)))

        var postedSources = 0
        drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    postedSources++
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        IngestOutcome.Accepted("srv-a", IngestDescriptors.Absent)
                    } else {
                        IngestOutcome.Accepted(
                            "srv-a",
                            IngestDescriptors.Listed(
                                files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "written") },
                            ),
                        )
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(2, postedSources)
        assertEquals(QueueState.FAILED, store.row("a").state)
        assertEquals(408, store.row("a").lastStatusCode)
        assertEquals("custody_missing", store.row("a").lastError)
    }

    @Test
    fun multiSourceFirstValidSecondInvalidFailsSegment() {
        val audioFile = file("a").copy(name = "audio.bin", sourceId = "audio", sha256 = "sha-audio")
        val videoFile = file("a").copy(name = "video.bin", sourceId = "video", sha256 = "sha-video")
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(audioFile, videoFile)))

        var postedSources = 0
        drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    postedSources++
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        IngestOutcome.Accepted(
                            "srv-a",
                            IngestDescriptors.Listed(
                                files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "written") },
                            ),
                        )
                    } else {
                        IngestOutcome.Accepted(
                            "srv-a",
                            IngestDescriptors.Listed(
                                files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "received_not_written") },
                            ),
                        )
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(2, postedSources)
        assertEquals(QueueState.FAILED, store.row("a").state)
        assertEquals(422, store.row("a").lastStatusCode)
        assertEquals("custody_not_written", store.row("a").lastError)
    }

    @Test
    fun multiSource3SourcesAllMustSucceed() {
        val fixture = TestFixture()
        val audio = BundleFile("audio", "audio.bin", "sha-audio", 1, "audio/mp4", 1, 2)
        val video = BundleFile("video", "video.bin", "sha-video", 1, "video/mp4", 1, 2)
        val motion = BundleFile("motion", "motion.bin", "sha-motion", 1, "application/octet-stream", 1, 2)
        val (seg, dir) = fixture.createSegment("a", files = listOf(audio, video, motion))

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv-a"),
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
        assertNull(fixture.store.row(seg.id).lastError)
    }

    @Test
    fun multiSourceFirstValidSecond503ReturnsRetry() {
        val audio = file("a").copy(name = "audio.bin", sourceId = "audio", sha256 = "sha-audio")
        val video = file("a").copy(name = "video.bin", sourceId = "video", sha256 = "sha-video")
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(audio, video)))

        val report = drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        IngestOutcome.Accepted(
                            "srv-a",
                            IngestDescriptors.Listed(
                                files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "written") },
                            ),
                        )
                    } else {
                        IngestOutcome.Rejected(503, "temporary_unavailable")
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertEquals(QueueState.FAILED, store.row("a").state)
        assertEquals(503, store.row("a").lastStatusCode)
        assertEquals("retry", store.row("a").lastError)
    }

    @Test
    fun multiSourceHaltSeverityOverHardFail() {
        val audio = file("a").copy(name = "audio.bin", sourceId = "audio", sha256 = "sha-audio")
        val video = file("a").copy(name = "video.bin", sourceId = "video", sha256 = "sha-video")
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(audio, video)))

        val report = drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { _, _ ->
                listOf(
                    IngestOutcome.Rejected(401, "unauthorized"),
                )
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(SyncOutcome.FAILURE, report.workOutcome)
        assertEquals(QueueState.FAILED, store.row("a").state)
        assertEquals(401, store.row("a").lastStatusCode)
        assertEquals("auth halted", store.row("a").lastError)
    }

    @Test
    fun multiSourceHardFailSeverityOverRetry() {
        val audio = file("a").copy(name = "audio.bin", sourceId = "audio", sha256 = "sha-audio")
        val video = file("a").copy(name = "video.bin", sourceId = "video", sha256 = "sha-video")
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(audio, video)))

        drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        IngestOutcome.Accepted(
                            "srv-a",
                            IngestDescriptors.Listed(
                                files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "received_not_written") },
                            ),
                        )
                    } else {
                        IngestOutcome.Rejected(503, "retry")
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(QueueState.FAILED, store.row("a").state)
        assertEquals(422, store.row("a").lastStatusCode)
        assertEquals("custody_not_written", store.row("a").lastError)
    }

    @Test
    fun drainPersistsCustodyNotWrittenBackoff422() {
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))

        drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(
                    IngestOutcome.Accepted(
                        "srv-a",
                        IngestDescriptors.Listed(
                            listOf(IngestFileDescriptor("a.bin", "a.bin", 1L, "sha-a", "received_not_written")),
                        ),
                    ),
                )
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        val row = store.row("a")
        assertEquals(QueueState.FAILED, row.state)
        assertEquals(422, row.lastStatusCode)
        assertEquals("custody_not_written", row.lastError)
        assertEquals(1, row.attemptCount)

        val notDue = selectDrainSegments(store.segmentsForDrain(), NOW + 60 * 60_000L)
        assertTrue(notDue.isEmpty())

        val due = selectDrainSegments(store.segmentsForDrain(), NOW + 120 * 60_000L)
        assertEquals(listOf("a"), due.map { it.id })
    }

    @Test
    fun drainPersistsCustodyMismatchBackoff429() {
        val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))

        drainSegments(
            store = store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(
                    IngestOutcome.Accepted(
                        "srv-a",
                        IngestDescriptors.Listed(
                            listOf(IngestFileDescriptor("a.bin", "a.bin", 999L, "sha-a", "written")),
                        ),
                    ),
                )
            },
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        val row = store.row("a")
        assertEquals(QueueState.FAILED, row.state)
        assertEquals(429, row.lastStatusCode)
        assertEquals("custody_mismatch", row.lastError)
        assertEquals(1, row.attemptCount)

        val notDue = selectDrainSegments(store.segmentsForDrain(), NOW + 10 * 60_000L)
        assertTrue(notDue.isEmpty())

        val due = selectDrainSegments(store.segmentsForDrain(), NOW + 15 * 60_000L)
        assertEquals(listOf("a"), due.map { it.id })
    }

    @Test
    fun drainPersistsRemovedInJournalNoRetry() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(IngestOutcome.Rejected(500, """{"status":"error","reason_code":"segment_removed"}"""))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        val row = fixture.store.row(seg.id)
        assertEquals(QueueState.EVICTED, row.state)
        assertNull(row.lastError)
        assertFalse(Files.exists(dir))
        assertTrue(Files.exists(fixture.spool.resolve(DAY).resolve(MAIN_STREAM)))
        assertFalse(report.failedThisRun)
        assertTrue(report.cleanDrain)
        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
    }

    @Test
    fun segmentRemovedLoneRowResultsInCleanDrainAndLogged() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(IngestOutcome.Rejected(500, """{"status":"error","reason_code":"segment_removed"}"""))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertFalse(report.failedThisRun)
        assertEquals(0, fixture.store.pendingCount(MAIN_STREAM))
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
        assertFalse(fixture.store.logs.any { it.contains("segment removed") })
    }

    @Test
    fun segmentRemovedMixedWith503ReturnsRetry() {
        val fixture = TestFixture()
        val (segA, dirA) = fixture.createSegment("a", sealedAt = 1)
        val (segB, dirB) = fixture.createSegment("b", sealedAt = 2)

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                if (manifest.key.segment == "a") {
                    listOf(IngestOutcome.Rejected(500, """{"status":"error","reason_code":"segment_removed"}"""))
                } else {
                    listOf(IngestOutcome.Rejected(503, "temporary_unavailable"))
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertFalse(report.cleanDrain)
        assertTrue(report.failedThisRun)
        assertEquals(QueueState.EVICTED, fixture.store.row(segA.id).state)
        assertFalse(Files.exists(dirA))
        assertEquals(QueueState.FAILED, fixture.store.row(segB.id).state)
        assertEquals("retry", fixture.store.row(segB.id).lastError)
        assertTrue(Files.exists(dirB))
    }

    @Test
    fun receiptForEverySourceWithAlreadyHeldRemovesBeforeReturn() {
        val fixture = TestFixture()
        val f1 = BundleFile("audio", "audio.bin", "sha-1", 1, "audio/mp4", 1, 2)
        val f2 = BundleFile("video", "video.bin", "sha-2", 2, "video/mp4", 1, 2)
        val (seg, dir) = fixture.createSegment("a", files = listOf(f1, f2))

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    files.forEach { fileBytes(it).close() }
                    val disp = if (sourceId == "audio") "already_held" else "written"
                    val desc = files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, disp) }
                    IngestOutcome.Accepted("srv-a", IngestDescriptors.Listed(desc))
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun oneSourceReceiptedAndAnotherSegmentRemovedRemovesWithoutError() {
        val fixture = TestFixture()
        val f1 = BundleFile("audio", "audio.bin", "sha-1", 1, "audio/mp4", 1, 2)
        val f2 = BundleFile("video", "video.bin", "sha-2", 2, "video/mp4", 1, 2)
        val (seg, dir) = fixture.createSegment("a", files = listOf(f1, f2))

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        val desc = files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "written") }
                        IngestOutcome.Accepted("srv-a", IngestDescriptors.Listed(desc))
                    } else {
                        IngestOutcome.Rejected(500, """{"status":"error","reason_code":"segment_removed"}""")
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertNull(fixture.store.row(seg.id).lastError)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun oneSourceReceiptedAndAnotherRetryKeepsDirectoryAndNotEvicted() {
        val fixture = TestFixture()
        val f1 = BundleFile("audio", "audio.bin", "sha-1", 1, "audio/mp4", 1, 2)
        val f2 = BundleFile("video", "video.bin", "sha-2", 2, "video/mp4", 1, 2)
        val (seg, dir) = fixture.createSegment("a", files = listOf(f1, f2))

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        val desc = files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "written") }
                        IngestOutcome.Accepted("srv-a", IngestDescriptors.Listed(desc))
                    } else {
                        IngestOutcome.Rejected(503, "temporary_unavailable")
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertEquals(503, fixture.store.row(seg.id).lastStatusCode)
        assertEquals("retry", fixture.store.row(seg.id).lastError)
        assertTrue(Files.exists(dir))
    }

    @Test
    fun oneSourceReceiptedAndAnotherInvalidReceiptKeepsDirectory() {
        val fixture = TestFixture()
        val f1 = BundleFile("audio", "audio.bin", "sha-1", 1, "audio/mp4", 1, 2)
        val f2 = BundleFile("video", "video.bin", "sha-2", 2, "video/mp4", 1, 2)
        val (seg, dir) = fixture.createSegment("a", files = listOf(f1, f2))

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (sourceId, files) ->
                    files.forEach { fileBytes(it).close() }
                    if (sourceId == "audio") {
                        val desc = files.map { IngestFileDescriptor(it.name, it.name, it.byteSize, it.sha256, "written") }
                        IngestOutcome.Accepted("srv-a", IngestDescriptors.Listed(desc))
                    } else {
                        IngestOutcome.Accepted("srv-a", IngestDescriptors.NotAList)
                    }
                }
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertEquals(429, fixture.store.row(seg.id).lastStatusCode)
        assertEquals("custody_mismatch", fixture.store.row(seg.id).lastError)
        assertTrue(Files.exists(dir))
    }

    @Test
    fun http500WithoutReasonCodeSegmentRemovedRetriesAndKeepsDirectory() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(IngestOutcome.Rejected(500, """{"error":"internal_server_error"}"""))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertEquals(500, fixture.store.row(seg.id).lastStatusCode)
        assertEquals("retry", fixture.store.row(seg.id).lastError)
        assertTrue(Files.exists(dir))
    }

    @Test
    fun listingDifferentShaOrStatusReuploads() {
        val fixture = TestFixture()
        val sha = "a".repeat(64)
        val (seg, dir) = fixture.createSegment(
            "a",
            files = listOf(BundleFile("audio", "a.bin", sha, 3, "application/octet-stream", 1, 2)),
        )

        val fakeHttp = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(
                200,
                emptyMap(),
                """{"items":[{"key":"a","files":[{"name":"a.bin","size":3,"sha256":"${"b".repeat(64)}","status":"processed"}]}],"total":1,"protocol_version":3}"""
                    .toByteArray(),
            )
        }
        var ingestCount = 0

        val report = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(fakeHttp).diff(manifests, day) },
            ingest = { manifest, fileBytes ->
                ingestCount++
                manifest.files.forEach { fileBytes(it).close() }
                listOf(
                    IngestOutcome.Accepted(
                        "srv-a",
                        IngestDescriptors.Listed(listOf(IngestFileDescriptor("a.bin", "a.bin", 3L, sha, "written"))),
                    ),
                )
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(1, ingestCount)
        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun listingMatchingFileWithUnheldStatusPostsAndDoesNotRemove() {
        val fixture = TestFixture()
        val sha = "a".repeat(64)
        val (seg, dir) = fixture.createSegment(
            "a",
            files = listOf(BundleFile("audio", "a.bin", sha, 3, "application/octet-stream", 1, 2)),
        )

        val fakeHttp = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(
                200,
                emptyMap(),
                """{"items":[{"key":"a","files":[{"name":"a.bin","size":3,"sha256":"$sha","status":"missing"}]}],"total":1,"protocol_version":3}"""
                    .toByteArray(),
            )
        }
        var ingestCount = 0

        val report = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(fakeHttp).diff(manifests, day) },
            ingest = { manifest, fileBytes ->
                ingestCount++
                manifest.files.forEach { fileBytes(it).close() }
                listOf(IngestOutcome.Rejected(503, "temporary_unavailable"))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(1, ingestCount)
        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertTrue(Files.exists(dir))
    }

    @Test
    fun validReceiptWithUnprovenLocalCopyFailsWithBackoffInsteadOfReposting() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")
        Files.delete(dir.resolve("manifest"))
        var ingestCount = 0
        val ingest = acceptedIngest("srv-a")
        val countingIngest: (BundleManifest, (BundleFile) -> InputStream) -> List<IngestOutcome> = { manifest, fileBytes ->
            ingestCount++
            ingest(manifest, fileBytes)
        }

        val first = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = countingIngest,
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(1, ingestCount)
        assertEquals(SyncOutcome.RETRY, first.workOutcome)
        assertTrue(first.failedThisRun)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertEquals("local copy unproven: missing_manifest", fixture.store.row(seg.id).lastError)
        assertEquals("local copy unproven: missing_manifest", first.lastErrorReason)
        assertTrue(Files.exists(dir))
        assertTrue(fixture.store.logs.contains("confirmed copy refused ${seg.id} MISSING_MANIFEST"))

        val second = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = countingIngest,
            openPayload = openBytes,
            now = { NOW + 1 },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(1, ingestCount)
        // Unfixable local-copy-unproven rows are excluded from queued pendingCount and no longer block cleanDrain.
        assertTrue(second.cleanDrain)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertTrue(Files.exists(dir))
    }

    @Test
    fun listingProvenSegmentWithDirectoryAlreadyGoneFinishes() {
        val fixture = TestFixture()
        val sha = "a".repeat(64)
        val (seg, dir) = fixture.createSegment(
            "a",
            state = QueueState.UPLOADING,
            files = listOf(BundleFile("audio", "a.bin", sha, 3, "application/octet-stream", 1, 2)),
            writeDisk = false,
        )
        assertFalse(Files.exists(dir))

        val fakeHttp = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(
                200,
                emptyMap(),
                """{"items":[{"key":"a","files":[{"name":"a.bin","size":3,"sha256":"$sha","status":"present"}]}],"total":1,"protocol_version":3}"""
                    .toByteArray(),
            )
        }

        val report = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(fakeHttp).diff(manifests, day) },
            ingest = { _, _ -> error("ingest must not be called for a held segment") },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertEquals(0, fixture.store.pendingCount(MAIN_STREAM))
    }

    @Test
    fun recordUploadedHookCallsFinishPassWithoutThrow() {
        val root = Files.createTempDirectory("hook-test")
        val spool = root.resolve("spool")
        val segmentId = "$DAY/$MAIN_STREAM/a"
        val segmentDir = spool.resolve(segmentId)
        Files.createDirectories(segmentDir)
        Files.write(segmentDir.resolve("a.bin"), byteArrayOf(1))

        val manifestText = """
            solstone-bundle-manifest-v1
            day=$DAY
            segment=a
            startEpochMs=1
            endEpochMs=2
            zoneId=UTC
            utcOffsetSeconds=0
            [files]
            audio	a.bin	sha-a	1	application/octet-stream	1	2
            [gaps]
        """.trimIndent()
        Files.write(segmentDir.resolve("manifest"), manifestText.toByteArray())

        val segmentRow = segment(segmentId, QueueState.SEALED).copy(day = DAY, stream = MAIN_STREAM, segment = "a", dirSegment = "a")
        val store = FakeDrainStore(segmentRow, files = mapOf(segmentId to listOf(file(segmentId))))

        var finisherRef: ConfirmedCopyFinisher? = null
        var hookPasses = 0
        val dao = object : SegmentDaoWithoutIntake() {
            override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
            override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
            override fun insertSegment(segment: SegmentRow) = Unit
            override fun insertFiles(files: List<SegmentFileRow>) = Unit
            override fun segmentsByState(state: QueueState): List<SegmentRow> =
                store.allRows().filter { it.state == state }
            override fun segmentsForDrain(stream: String): List<SegmentRow> = store.segmentsForDrain().filter { it.stream == stream }
            override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
            override fun segmentById(id: String): SegmentRow? = store.rowOrNull(id)
            override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
            override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = store.filesBySegmentId(segmentId)
            override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = store.recordAttempt(id, attempts, at, homeInstanceId)
            override fun recordUploaded(id: String): Int {
                val res = store.recordUploaded(id)
                finisherRef?.let {
                    hookPasses += 1
                    it.finishPass()
                }
                return res
            }
            override fun recordFailure(id: String, code: Int?, error: String?): Int = store.recordFailure(id, code, error)
            override fun upsertSyncState(row: SyncStateRow) = store.upsertSyncState(row)
            override fun syncState(): SyncStateRow? = store.syncState()
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = store.pendingCount(stream, homeInstanceId)
            override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
            override fun segmentState(id: String): QueueState? = store.rowOrNull(id)?.state
            override fun updateState(id: String, state: QueueState): Int {
                val event = when (state) {
                    QueueState.EVICTED -> QueueEvent.FINISH
                    QueueState.UPLOADING -> QueueEvent.START_UPLOAD
                    QueueState.UPLOADED -> QueueEvent.MARK_UPLOADED
                    QueueState.FAILED -> QueueEvent.MARK_FAILED
                    QueueState.SEALED -> QueueEvent.SEAL
                    QueueState.RECORDING -> error("illegal")
                }
                store.advanceState(id, event)
                return 1
            }
            override fun deleteFilesBySegmentId(segmentId: String): Int = 0
        }
        val removedDirectories = mutableListOf<Path>()
        var removalCalls = 0
        val countingRemover = SpoolDirectoryRemover { directory ->
            removalCalls += 1
            if (Files.exists(directory, NOFOLLOW_LINKS) && directory.toFile().deleteRecursively()) {
                removedDirectories.add(directory)
            }
            if (Files.exists(directory, NOFOLLOW_LINKS)) DirectoryRemovalResult.Incomplete else DirectoryRemovalResult.ConfirmedAbsent
        }
        val finisher = ConfirmedCopyFinisher(spoolRoot = spool, dao = dao, directoryRemover = countingRemover)
        finisherRef = finisher

        // The drain writes through the hooked dao, so a finish pass runs between marking the
        // segment uploaded and the drain's own finish of it.
        val report = drainSegments(
            store = RoomDrainStore(dao),
            reconcile = uploadAll,
            ingest = acceptedIngest("srv-a"),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertEquals(1, hookPasses)
        assertEquals(QueueState.EVICTED, store.row(segmentId).state)
        assertFalse(Files.exists(segmentDir))
        assertEquals(listOf(segmentDir), removedDirectories)
        assertEquals(1, removalCalls)
    }

    @Test
    fun conflictVariantsAllResultInHardFailure409() {
        listOf(
            "content_conflict",
            "pairing_identity_unavailable",
            "not-json",
            null,
        ).forEach { reason ->
            val store = FakeDrainStore(segment("a"), files = mapOf("a" to listOf(file("a"))))

            drainSegments(
                store = store,
                reconcile = uploadAll,
                ingest = { manifest, fileBytes ->
                    manifest.files.forEach { fileBytes(it).close() }
                    listOf(IngestOutcome.Rejected(409, reason ?: ""))
                },
                openPayload = openBytes,
                now = { NOW },
                log = store::log,
                finisher = dummyFinisher(),
            )

            assertEquals(QueueState.FAILED, store.row("a").state)
            assertEquals(409, store.row("a").lastStatusCode)
            assertEquals("hard failure", store.row("a").lastError)
        }
    }

    @Test
    fun custodyMissingFollowedByProvenHeldSecondDrainSkipsIngest() {
        val fixture = TestFixture()
        val sha = "a".repeat(64)
        val (seg, dir) = fixture.createSegment(
            "a",
            files = listOf(BundleFile("audio", "a.bin", sha, 3, "application/octet-stream", 1, 2)),
        )

        // First drain: ingest succeeds with missing descriptors -> fails with custody_missing (408)
        val report1 = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(IngestOutcome.Accepted("srv-a", IngestDescriptors.Absent))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.RETRY, report1.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(seg.id).state)
        assertEquals(408, fixture.store.row(seg.id).lastStatusCode)
        assertEquals("custody_missing", fixture.store.row(seg.id).lastError)
        assertEquals(1, fixture.store.row(seg.id).attemptCount)
        assertTrue(Files.exists(dir))

        // Second drain after 15 minutes: Reconciler finds file processed on server -> skips ingest
        val fakeHttp = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(
                200,
                emptyMap(),
                """{"items":[{"key":"a","files":[{"name":"a.bin","size":3,"sha256":"$sha","status":"processed"}]}],"total":1,"protocol_version":3}"""
                    .toByteArray(),
            )
        }
        var secondIngestCount = 0

        val report2 = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(fakeHttp).diff(manifests, day) },
            ingest = { _, _ ->
                secondIngestCount++
                error("ingest should not be called")
            },
            openPayload = openBytes,
            now = { NOW + 15 * 60_000L },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(0, secondIngestCount)
        assertEquals(SyncOutcome.SUCCESS, report2.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertNull(fixture.store.row(seg.id).lastError)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun custodyMissingFollowedByUnprovenSecondDrainReuploads() {
        val fixture = TestFixture()
        val sha = "a".repeat(64)
        val (seg, dir) = fixture.createSegment(
            "a",
            files = listOf(BundleFile("audio", "a.bin", sha, 3, "application/octet-stream", 1, 2)),
        )

        // First drain fails with custody_missing
        drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, fileBytes ->
                manifest.files.forEach { fileBytes(it).close() }
                listOf(IngestOutcome.Accepted("srv-a", IngestDescriptors.Absent))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        // Second drain: server listing has different sha -> reconciler demands upload -> ingest succeeds with valid descriptors
        val fakeHttp = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(
                200,
                emptyMap(),
                """{"items":[{"key":"a","files":[{"name":"a.bin","size":3,"sha256":"${"b".repeat(64)}","status":"processed"}]}],"total":1,"protocol_version":3}"""
                    .toByteArray(),
            )
        }
        var secondIngestCount = 0

        val report2 = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(fakeHttp).diff(manifests, day) },
            ingest = { manifest, fileBytes ->
                secondIngestCount++
                manifest.files.forEach { fileBytes(it).close() }
                listOf(
                    IngestOutcome.Accepted(
                        "srv-a",
                        IngestDescriptors.Listed(
                            listOf(IngestFileDescriptor("a.bin", "a.bin", 3L, sha, "written")),
                        ),
                    ),
                )
            },
            openPayload = openBytes,
            now = { NOW + 15 * 60_000L },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(1, secondIngestCount)
        assertEquals(SyncOutcome.SUCCESS, report2.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertNull(fixture.store.row(seg.id).lastError)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun ambiguousPhysicalTwinsAndMissingOrMismatchedCustodyCannotFinishLocalCopy() {
        val cases = listOf(
            IngestDescriptors.Absent to "custody_missing",
            IngestDescriptors.Listed(listOf(IngestFileDescriptor("a.bin", "a.bin", 1, "b".repeat(64), "written"))) to "custody_mismatch",
            IngestDescriptors.Listed(listOf(IngestFileDescriptor("a.bin", "a.bin", 1, "a".repeat(64), "received_not_written"))) to "custody_not_written",
        )
        cases.forEach { (descriptors, expectedError) ->
            val fixture = TestFixture()
            val file = BundleFile("audio", "a.bin", "a".repeat(64), 1, "application/octet-stream", 1, 2)
            val (row, dir) = fixture.createSegment("a", files = listOf(file))
            val twins = listing(
                physicalItem("local-key", "local-key", row.segment, "audio", "a.bin", 1, file.sha256, "present"),
                physicalItem("opaque-alias", "local-key", row.segment, "audio", "a.bin", 1, file.sha256, "processed"),
            )
            var uploads = 0
            val report = drainSegments(
                store = fixture.store,
                reconcile = { manifests, day -> SegmentReconciler(httpReturning(twins)).diff(manifests, day) },
                ingest = { manifest, bytes ->
                    uploads++
                    manifest.files.forEach { bytes(it) }
                    listOf(IngestOutcome.Accepted("accepted", descriptors))
                },
                openPayload = openBytes,
                now = { NOW },
                log = fixture.store::log,
                finisher = fixture.finisher,
            )
            assertEquals(1, uploads)
            assertEquals(QueueState.FAILED, fixture.store.row(row.id).state)
            assertEquals(expectedError, fixture.store.row(row.id).lastError)
            assertTrue(Files.exists(dir))
            assertFalse(report.cleanDrain)
        }
    }

    @Test
    fun falseListingEvidenceForcesUploadAndCannotSubstituteForMissingPostCustody() {
        val fixture = TestFixture()
        val file = BundleFile("audio", "a.bin", "a".repeat(64), 1, "application/octet-stream", 1, 2)
        val (row, dir) = fixture.createSegment("a", files = listOf(file))
        val falseListing = listing(
            physicalItem("alias", "requested", row.segment, "audio", "a.bin", 1, file.sha256, "missing"),
        )
        var uploads = 0
        drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(httpReturning(falseListing)).diff(manifests, day) },
            ingest = { manifest, bytes ->
                uploads++
                manifest.files.forEach { bytes(it) }
                listOf(IngestOutcome.Accepted("accepted", IngestDescriptors.Absent))
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )
        assertEquals(1, uploads)
        assertEquals(QueueState.FAILED, fixture.store.row(row.id).state)
        assertEquals("custody_missing", fixture.store.row(row.id).lastError)
        assertTrue(Files.exists(dir))
    }

    @Test
    fun wrongPhysicalCoordinatesUploadAndMissingPostCustodyPreservesLocalCopy() {
        val mismatches: List<(SegmentRow) -> Pair<String, String>> = listOf(
            { row -> "${row.segment}-other" to "audio" },
            { row -> row.segment to "photo" },
        )
        mismatches.forEach { mismatch ->
            val fixture = TestFixture()
            val file = BundleFile("audio", "a.bin", "a".repeat(64), 1, "application/octet-stream", 1, 2)
            val (row, dir) = fixture.createSegment("a", files = listOf(file))
            val (remoteSegment, remoteStream) = mismatch(row)
            val falseListing = listing(
                physicalItem(
                    key = row.segment,
                    originalKey = "untrusted-original-key",
                    segment = remoteSegment,
                    stream = remoteStream,
                    name = file.name,
                    size = file.byteSize,
                    sha = file.sha256,
                    status = "present",
                ),
            )
            var uploads = 0

            drainSegments(
                store = fixture.store,
                reconcile = { manifests, day -> SegmentReconciler(httpReturning(falseListing)).diff(manifests, day) },
                ingest = { manifest, bytes ->
                    uploads++
                    manifest.files.forEach { bytes(it) }
                    listOf(IngestOutcome.Accepted("accepted", IngestDescriptors.Absent))
                },
                openPayload = openBytes,
                now = { NOW },
                log = fixture.store::log,
                finisher = fixture.finisher,
            )

            assertEquals(1, uploads)
            assertEquals(QueueState.FAILED, fixture.store.row(row.id).state)
            assertEquals("custody_missing", fixture.store.row(row.id).lastError)
            assertTrue(Files.exists(dir))
            assertTrue(Files.exists(dir.resolve(file.name)))
        }
    }

    @Test
    fun missingOrWrongTypedWrittenReceiptCannotConfirmOrRemoveLocalCopy() {
        val receipts = listOf(
            """{"status":"ok","segment":"accepted","file_descriptors":[{"submitted":"a.bin","size":1,"sha256":"${"a".repeat(64)}","disposition":"written"}]}""",
            """{"status":"ok","segment":"accepted","file_descriptors":[{"submitted":"a.bin","written":7,"size":1,"sha256":"${"a".repeat(64)}","disposition":"written"}]}""",
        )
        receipts.forEach { receipt ->
            val fixture = TestFixture()
            val file = BundleFile("audio", "a.bin", "a".repeat(64), 1, "application/octet-stream", 1, 2)
            val (row, dir) = fixture.createSegment("a", files = listOf(file))
            val forceUpload = listing(
                physicalItem(
                    key = "opaque",
                    originalKey = "untrusted-original-key",
                    segment = row.segment,
                    stream = file.sourceId,
                    name = file.name,
                    size = file.byteSize,
                    sha = file.sha256,
                    status = "missing",
                ),
            )
            var posts = 0
            val ingestClient = ObserverIngestClient(
                object : PlHttpClient {
                    override fun request(
                        method: String,
                        path: String,
                        headers: Map<String, String>,
                        body: ByteArray?,
                        maxResponseBytes: Int,
                    ): HttpResponse {
                        assertEquals("POST", method)
                        posts++
                        return HttpResponse(200, emptyMap(), receipt.toByteArray())
                    }
                },
            ) { "written-field-test" }

            val report = drainSegments(
                store = fixture.store,
                reconcile = { manifests, day -> SegmentReconciler(httpReturning(forceUpload)).diff(manifests, day) },
                ingest = { manifest, fileBytes -> ingestClient.ingest(manifest, fileBytes) },
                openPayload = openBytes,
                now = { NOW },
                log = fixture.store::log,
                finisher = fixture.finisher,
            )

            assertEquals(1, posts)
            assertEquals(SyncOutcome.RETRY, report.workOutcome)
            assertEquals(QueueState.FAILED, fixture.store.row(row.id).state)
            assertEquals("custody_mismatch", fixture.store.row(row.id).lastError)
            assertFalse(fixture.store.eventsFor(row.id).contains(QueueEvent.MARK_UPLOADED))
            assertTrue(Files.exists(dir))
            assertTrue(Files.exists(dir.resolve(file.name)))
        }
    }

    @Test
    fun exactReceiptForEverySourceConfirmsSkipThroughRealFinisher() {
        val fixture = TestFixture()
        val audio = BundleFile("audio", "audio.wav", "a".repeat(64), 1, "audio/wav", 1, 2)
        val photo = BundleFile("photo", "photo.jpg", "b".repeat(64), 1, "image/jpeg", 1, 2)
        val (row, dir) = fixture.createSegment("a", files = listOf(audio, photo))
        val client = object : PlHttpClient {
            override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
                val item = when {
                    path.endsWith("?source=audio") -> physicalItem(
                        "segment~audio", row.segment, row.segment, "audio", audio.name, audio.byteSize, audio.sha256, "present",
                    )
                    path.endsWith("?source=photo") -> physicalItem(
                        "segment~photo", row.segment, row.segment, "photo", photo.name, photo.byteSize, photo.sha256, "processed",
                    )
                    else -> error("source query required: $path")
                }
                return listing(item)
            }
        }
        val report = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(client).diff(manifests, day) },
            ingest = { _, _ -> error("exact current custody should skip upload") },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )
        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertEquals(QueueState.EVICTED, fixture.store.row(row.id).state)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun equalByteSiblingListedUnderAnotherKeyStillUploadsBeforeTheRealFinisherRemovesIt() {
        val fixture = TestFixture()
        val audio = BundleFile("audio", "audio.wav", "a".repeat(64), 1, "audio/wav", 1, 2)
        val (listed, listedDir) = fixture.createSegment("093000_60", files = listOf(audio))
        val (unlisted, unlistedDir) = fixture.createSegment("093100_60", files = listOf(audio), sealedAt = 2)
        val onlyListed = listing(
            """{"key":"${listed.segment}","files":[{"name":"${audio.name}","size":${audio.byteSize},"sha256":"${audio.sha256}","status":"present"}]}""",
        )
        val uploadedSegments = mutableListOf<String>()
        val report = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(httpReturning(onlyListed)).diff(manifests, day) },
            ingest = { manifest, bytes ->
                uploadedSegments += manifest.key.segment
                acceptedIngest("uploaded")(manifest, bytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )
        assertEquals(listOf(unlisted.segment), uploadedSegments)
        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertEquals(QueueState.EVICTED, fixture.store.row(listed.id).state)
        assertFalse(Files.exists(listedDir))
        assertEquals(QueueState.EVICTED, fixture.store.row(unlisted.id).state)
        assertFalse(Files.exists(unlistedDir))
    }

    @Test
    fun ordinaryUploadAndMixedSegmentRemovedCompletionReachTheRealFinisher() {
        val fixture = TestFixture()
        val (ordinary, ordinaryDir) = fixture.createSegment("ordinary")
        val emptyListing = listing()
        val ordinaryReport = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(httpReturning(emptyListing)).diff(manifests, day) },
            ingest = acceptedIngest("uploaded"),
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )
        assertEquals(SyncOutcome.SUCCESS, ordinaryReport.workOutcome)
        assertEquals(QueueState.EVICTED, fixture.store.row(ordinary.id).state)
        assertFalse(Files.exists(ordinaryDir))

        val audio = BundleFile("audio", "audio.wav", "a".repeat(64), 1, "audio/wav", 1, 2)
        val photo = BundleFile("photo", "photo.jpg", "b".repeat(64), 1, "image/jpeg", 1, 2)
        val (mixed, mixedDir) = fixture.createSegment("mixed", files = listOf(audio, photo), sealedAt = 2)
        val mixedReport = drainSegments(
            store = fixture.store,
            reconcile = { manifests, day -> SegmentReconciler(httpReturning(emptyListing)).diff(manifests, day) },
            ingest = { manifest, bytes ->
                manifest.files.forEach { bytes(it) }
                listOf(
                    IngestOutcome.Rejected(500, """{"status":"error","reason_code":"segment_removed"}"""),
                    IngestOutcome.Accepted(
                        "uploaded",
                        IngestDescriptors.Listed(listOf(IngestFileDescriptor(photo.name, photo.name, photo.byteSize, photo.sha256, "written"))),
                    ),
                )
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )
        assertEquals(SyncOutcome.SUCCESS, mixedReport.workOutcome)
        assertTrue(mixedReport.cleanDrain)
        assertEquals(QueueState.EVICTED, fixture.store.row(mixed.id).state)
        assertFalse(Files.exists(mixedDir))
    }

    @Test
    fun aSegmentCountsAsTakenInOnlyWhenTheJournalHasItAndItIsFinishedHere() {
        val audio = BundleFile("audio", "a.bin", "a".repeat(64), 1, "application/octet-stream", 1, 2)
        val photo = BundleFile("photo", "b.bin", "b".repeat(64), 1, "image/jpeg", 1, 2)
        fun receipt(file: BundleFile) =
            IngestDescriptors.Listed(listOf(IngestFileDescriptor(file.name, file.name, file.byteSize, file.sha256, "written")))
        val removed = IngestOutcome.Rejected(500, """{"status":"error","reason_code":"segment_removed"}""")

        fun takenIn(
            files: List<BundleFile>,
            vararg outcomes: IngestOutcome,
            needsUpload: Boolean = true,
            spoil: (Path) -> Unit = {},
        ): List<QueueState> {
            val fixture = TestFixture()
            val (row, dir) = fixture.createSegment("a", files = files)
            spoil(dir)
            val seen = mutableListOf<QueueState>()
            drainSegments(
                store = fixture.store,
                reconcile = { manifests, _ -> manifests.map { ReconcileVerdict(it.key, needsUpload) } },
                ingest = { _, _ -> outcomes.toList() },
                openPayload = openBytes,
                now = { NOW },
                log = fixture.store::log,
                finisher = fixture.finisher,
                onTakenIn = {
                    assertFalse(Files.exists(dir), "the copy here goes first")
                    seen += fixture.store.row(row.id).state
                },
            )
            return seen
        }

        val once = listOf(QueueState.EVICTED)
        assertEquals(once, takenIn(listOf(audio), IngestOutcome.Accepted("srv", receipt(audio))))
        assertEquals(once, takenIn(listOf(audio), IngestOutcome.Duplicate("srv", receipt(audio))))
        assertEquals(once, takenIn(listOf(audio), IngestOutcome.Collision("srv", receipt(audio))))
        assertEquals(once, takenIn(listOf(audio, photo), removed, IngestOutcome.Accepted("srv", receipt(photo))))
        assertEquals(once, takenIn(listOf(audio), needsUpload = false), "the listing proved that the journal has it")

        // These finish here or wait, and the journal took nothing in.
        assertEquals(emptyList(), takenIn(listOf(audio), removed))
        assertEquals(emptyList(), takenIn(emptyList()))
        assertEquals(emptyList(), takenIn(listOf(audio), IngestOutcome.Accepted("srv", IngestDescriptors.Absent)))
        for (status in listOf(401, 403, 422, 503)) {
            assertEquals(emptyList(), takenIn(listOf(audio), IngestOutcome.Rejected(status, "{}")), "$status")
        }
        assertEquals(emptyList(), takenIn(listOf(audio), IngestOutcome.Failed("calendar_note_invalid")))
        assertEquals(
            emptyList(),
            takenIn(listOf(audio), needsUpload = false, spoil = { Files.delete(it.resolve("manifest")) }),
            "nothing is finished here yet",
        )
    }

    private fun httpReturning(response: HttpResponse) = object : PlHttpClient {
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse = response
    }

    private fun listing(vararg items: String): HttpResponse = HttpResponse(
        200,
        emptyMap(),
        """{"items":[${items.joinToString(",")}],"total":${items.size},"protocol_version":3}""".toByteArray(),
    )

    private fun physicalItem(
        key: String,
        originalKey: String,
        segment: String,
        stream: String,
        name: String,
        size: Long,
        sha: String,
        status: String,
    ): String =
        """{"key":"$key","original_key":"$originalKey","segment":"$segment","stream":"$stream","files":[{"name":"$name","size":$size,"sha256":"$sha","status":"$status"}]}"""

    @Test
    fun drainFinishesConfirmedCopySynchronously() {
        val fixture = TestFixture()
        val (seg, dir) = fixture.createSegment("a")

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = acceptedIngest("srv-a"),
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertTrue(report.cleanDrain)
        assertEquals(QueueState.EVICTED, fixture.store.row(seg.id).state)
        assertFalse(Files.exists(dir))
    }

    @Test
    fun drainDrainsDaysInAscendingOrderAcrossDaylightTransitions() {
        val day1 = "20260307"
        val day2 = "20260308"
        val day3 = "20260309"
        val seg1 = segment("seg-1", sealedAt = 100).copy(day = day1)
        val seg2 = segment("seg-2", sealedAt = 200).copy(day = day2)
        val seg3 = segment("seg-3", sealedAt = 300).copy(day = day3)

        val store = FakeDrainStore(
            rows = listOf(seg2, seg3, seg1),
            files = mapOf("seg-1" to listOf(file("seg-1")), "seg-2" to listOf(file("seg-2")), "seg-3" to listOf(file("seg-3"))),
        )
        val drainedDays = mutableListOf<String>()

        drainSegments(
            store = store,
            reconcile = { manifests, day ->
                drainedDays.add(day)
                manifests.map { ReconcileVerdict(it.key, needsUpload = true) }
            },
            ingest = acceptedIngest("srv"),
            openPayload = openBytes,
            now = { NOW },
            log = store::log,
            finisher = dummyFinisher(),
        )

        assertEquals(listOf(day1, day2, day3), drainedDays)
    }

    @Test
    fun watchDrainPreservesStoredTimezoneWithoutCopyingScreenshotMetadata() {
        val fixture = TestFixture()
        fixture.createSegment("w1", stream = "watch", sealedAt = 1)
        var captured: BundleManifest? = null

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, bytes ->
                captured = manifest
                acceptedIngest("srv")(manifest, bytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
            readStoredZone = {
                StoredSegmentZone(
                    zoneId = "America/Denver",
                    utcOffsetSeconds = -25_200,
                    screenshotCapturedAt = "2026-11-09T12:00:00Z",
                    screenshotTakenFrom = "Screenshot",
                )
            },
        )

        assertEquals(SyncOutcome.SUCCESS, report.workOutcome)
        assertEquals("America/Denver", captured?.zoneId)
        assertEquals(-25_200, captured?.utcOffsetSeconds)
        assertNull(captured?.screenshotCapturedAt)
        assertNull(captured?.screenshotTakenFrom)
    }

    @Test
    fun watchFailureSetsFailedThisRunAndStopsFifoOnRetryAndNeedsAttention() {
        val failureCases: List<Pair<String, (BundleManifest, (BundleFile) -> InputStream) -> List<IngestOutcome>>> = listOf(
            "retry-503" to rejectedIngest(503, "busy"),
            "needs-attention" to { manifest, bytes ->
                manifest.files.forEach { bytes(it).close() }
                listOf(IngestOutcome.Failed("watch_note_invalid"))
            },
        )
        for ((label, failFirst) in failureCases) {
            val fixture = TestFixture()
            val (first, _) = fixture.createSegment("w1", stream = "watch", sealedAt = 1)
            val (second, _) = fixture.createSegment("w2", stream = "watch", sealedAt = 2)
            val attempted = mutableListOf<String>()

            val report = drainSegments(
                store = fixture.store,
                reconcile = uploadAll,
                ingest = { manifest, bytes ->
                    attempted += manifest.key.segment
                    if (manifest.key.segment == "w1") failFirst(manifest, bytes)
                    else acceptedIngest("srv")(manifest, bytes)
                },
                openPayload = openBytes,
                now = { NOW },
                log = fixture.store::log,
                finisher = fixture.finisher,
            )

            assertTrue(report.failedThisRun, label)
            assertFalse(report.cleanDrain, label)
            assertEquals(SyncOutcome.RETRY, report.workOutcome, label)
            assertEquals(listOf("w1"), attempted, label)
            assertEquals(QueueState.FAILED, fixture.store.row(first.id).state, label)
            assertEquals(QueueState.SEALED, fixture.store.row(second.id).state, label)
            assertEquals(0, fixture.store.row(second.id).attemptCount, label)
        }
    }

    @Test
    fun nonWatchTransientFailureStillDrainsDueWatchSegmentInSameRun() {
        val fixture = TestFixture()
        val (mainSeg, _) = fixture.createSegment("m1", stream = MAIN_STREAM, sealedAt = 1)
        val (watchSeg, _) = fixture.createSegment("w1", stream = "watch", sealedAt = 2)
        val attempted = mutableListOf<String>()

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, bytes ->
                attempted += manifest.key.segment
                if (manifest.key.segment == "m1") rejectedIngest(503, "busy")(manifest, bytes)
                else acceptedIngest("srv")(manifest, bytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(listOf("m1", "w1"), attempted)
        assertTrue(report.failedThisRun)
        assertFalse(report.cleanDrain)
        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertEquals(QueueState.FAILED, fixture.store.row(mainSeg.id).state)
        assertEquals(QueueState.EVICTED, fixture.store.row(watchSeg.id).state)
    }

    @Test
    fun watchPassRetainsIndependentCapWhenNonWatchFillsItsCap() {
        val fixture = TestFixture()
        repeat(DRAIN_SEGMENT_CAP + 1) { i ->
            fixture.createSegment("m${i.toString().padStart(2, '0')}", stream = MAIN_STREAM, sealedAt = i + 1L)
        }
        val (watchSeg, _) = fixture.createSegment("w1", stream = "watch", sealedAt = DRAIN_SEGMENT_CAP + 10L)
        var mainDrained = 0
        var watchDrained = 0

        val report = drainSegments(
            store = fixture.store,
            reconcile = uploadAll,
            ingest = { manifest, bytes ->
                if (manifest.key.segment.startsWith("w")) watchDrained++ else mainDrained++
                acceptedIngest("srv")(manifest, bytes)
            },
            openPayload = openBytes,
            now = { NOW },
            log = fixture.store::log,
            finisher = fixture.finisher,
        )

        assertEquals(DRAIN_SEGMENT_CAP, mainDrained)
        assertEquals(1, watchDrained)
        assertEquals(QueueState.EVICTED, fixture.store.row(watchSeg.id).state)
        assertEquals(SyncOutcome.RETRY, report.workOutcome)
        assertFalse(report.failedThisRun)
    }

    private class TestFixture(
        val root: Path = Files.createTempDirectory("drain-fixture"),
    ) {
        val spool: Path = root.resolve("spool")
        val store = FakeDrainStore()
        val dao = object : SegmentDaoWithoutIntake() {
            override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
            override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
            override fun insertSegment(segment: SegmentRow) = Unit
            override fun insertFiles(files: List<SegmentFileRow>) = Unit
            override fun segmentsByState(state: QueueState): List<SegmentRow> =
                store.segmentsForDrain().filter { it.state == state }
            override fun segmentsForDrain(stream: String): List<SegmentRow> = store.segmentsForDrain().filter { it.stream == stream }
            override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
            override fun segmentById(id: String): SegmentRow? = store.rowOrNull(id)
            override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
            override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = store.filesBySegmentId(segmentId)
            override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int = store.recordAttempt(id, attempts, at, homeInstanceId)
            override fun recordUploaded(id: String): Int = store.recordUploaded(id)
            override fun recordFailure(id: String, code: Int?, error: String?): Int = store.recordFailure(id, code, error)
            override fun upsertSyncState(row: SyncStateRow) = store.upsertSyncState(row)
            override fun syncState(): SyncStateRow? = store.syncState()
            override fun pendingCount(stream: String, homeInstanceId: String?): Int = store.pendingCount(stream, homeInstanceId)
            override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> = emptyList()
            override fun segmentState(id: String): QueueState? = store.rowOrNull(id)?.state
            override fun updateState(id: String, state: QueueState): Int {
                val event = when (state) {
                    QueueState.EVICTED -> QueueEvent.FINISH
                    QueueState.UPLOADING -> QueueEvent.START_UPLOAD
                    QueueState.UPLOADED -> QueueEvent.MARK_UPLOADED
                    QueueState.FAILED -> QueueEvent.MARK_FAILED
                    QueueState.SEALED -> QueueEvent.SEAL
                    QueueState.RECORDING -> error("illegal")
                }
                store.advanceState(id, event)
                return 1
            }
            override fun deleteFilesBySegmentId(segmentId: String): Int = 0
        }
        val finisher = ConfirmedCopyFinisher(spoolRoot = spool, dao = dao)

        fun createSegment(
            leaf: String,
            day: String = DAY,
            stream: String = MAIN_STREAM,
            state: QueueState = QueueState.SEALED,
            files: List<BundleFile> = listOf(BundleFile("audio", "$leaf.bin", "sha-$leaf", 1, "application/octet-stream", 1, 2)),
            sealedAt: Long = 1,
            attemptCount: Int = 0,
            lastAttemptAt: Long? = null,
            lastStatusCode: Int? = null,
            lastError: String? = null,
            writeDisk: Boolean = true,
        ): Pair<SegmentRow, Path> {
            val segmentId = "$day/$stream/$leaf"
            val segmentDir = spool.resolve(segmentId)
            if (writeDisk) {
                Files.createDirectories(segmentDir)
                files.forEach { file ->
                    Files.write(segmentDir.resolve(file.name), byteArrayOf(1))
                }
                val manifestText = buildString {
                    appendLine("solstone-bundle-manifest-v1")
                    appendLine("day=$day")
                    appendLine("segment=$leaf")
                    appendLine("startEpochMs=1")
                    appendLine("endEpochMs=2")
                    appendLine("zoneId=UTC")
                    appendLine("utcOffsetSeconds=0")
                    appendLine("[files]")
                    files.forEach { file ->
                        appendLine("${file.sourceId}\t${file.name}\t${file.sha256}\t${file.byteSize}\t${file.mediaType}\t${file.captureStartEpochMs}\t${file.captureEndEpochMs}")
                    }
                    appendLine("[gaps]")
                }
                Files.write(segmentDir.resolve("manifest"), manifestText.toByteArray())
            }
            val row = SegmentRow(
                id = segmentId,
                day = day,
                stream = stream,
                segment = leaf,
                dirSegment = leaf,
                state = state,
                byteSize = files.sumOf { it.byteSize },
                sealedAt = sealedAt,
                homeInstanceId = null,
                observerHandle = null,
                attemptCount = attemptCount,
                lastStatusCode = lastStatusCode,
                lastAttemptAt = lastAttemptAt,
                lastError = lastError,
            )
            val fileRows = files.map { file ->
                SegmentFileRow(
                    segmentId = segmentId,
                    sourceId = file.sourceId,
                    name = file.name,
                    sha256 = file.sha256,
                    byteSize = file.byteSize,
                    mediaType = file.mediaType,
                    captureStartEpochMs = file.captureStartEpochMs,
                    captureEndEpochMs = file.captureEndEpochMs,
                )
            }
            store.add(row, fileRows)
            return row to segmentDir
        }
    }

    private companion object {
        const val DAY = "20260617"
        const val NOW = 1_000_000L

        val uploadAll: (List<BundleManifest>, String) -> List<ReconcileVerdict> = { manifests, _ ->
            manifests.map { ReconcileVerdict(it.key, needsUpload = true) }
        }

        val openBytes: (SegmentRow, BundleFile) -> InputStream = { _, _ -> byteArrayOf(1).inputStream() }

        fun acceptedIngest(serverKey: String): (BundleManifest, (BundleFile) -> InputStream) -> List<IngestOutcome> =
            { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (_, files) ->
                    files.forEach { fileBytes(it).close() }
                    val descriptors = files.map { file ->
                        IngestFileDescriptor(
                            submitted = file.name,
                            written = file.name,
                            size = file.byteSize,
                            sha256 = file.sha256,
                            disposition = "written",
                        )
                    }
                    IngestOutcome.Accepted(serverKey, IngestDescriptors.Listed(descriptors))
                }
            }

        fun rejectedIngest(status: Int, reasonCode: String = "rejected"): (BundleManifest, (BundleFile) -> InputStream) -> List<IngestOutcome> =
            { manifest, fileBytes ->
                manifest.files.groupBy(BundleFile::sourceId).map { (_, files) ->
                    files.forEach { fileBytes(it).close() }
                    IngestOutcome.Rejected(status, reasonCode)
                }
            }
    }
}
