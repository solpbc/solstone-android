// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.spool.GapNoticeStore
import app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome
import app.solstone.observer.formfactor.phone.STATUS_CONNECTING
import app.solstone.observer.formfactor.phone.StatusPillKind
import app.solstone.observer.formfactor.phone.phoneStatusSnapshotOf
import app.solstone.observer.formfactor.phone.renderPhoneObserverWidget
import app.solstone.observer.formfactor.phone.statusPaneCopy
import app.solstone.observer.formfactor.phone.statusPillKind
import app.solstone.observer.formfactor.phone.statusPillText
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.platform.identity.file.CommitMarkerStatus
import app.solstone.platform.identity.file.PairingCommitMarker
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ColdGapStatusTest {
    @Test
    fun preUpgradeStoreSurfacesNoOwnerNoticeAndKeepsTechnicalDetailsAndDiag() {
        val root = Files.createTempDirectory("cold-gap-retired").toFile()
        try {
            val files = File(root, "files").apply { mkdirs() }
            val cache = File(root, "cache")
            commit(files)
            val sink = PhoneDiagLog.install(files)
            val now = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            val heldKey = "spool/.draft/2026-10-25/main/leaf"
            File(files, heldKey).mkdirs()
            val store = GapNoticeStore(
                directory = File(files, "gap").toPath(),
                clock = { now },
                zone = { zone },
                listener = phoneGapListener,
            )
            assertTrue(store.recordLoss("audio", "undeliverable", "rec-1", now))
            assertTrue(store.rewriteUnknown(listOf(heldKey)))
            File(files, "gap/opened").writeBytes(ByteArray(0))
            File(files, "gap/unknown-seen").writeText("spool/.draft/2026-10-24/main/old\n")
            File(files, "gap/seen-materials").writeText("audio\trec-old\n")

            val diag = sink.readAll()
            assertTrue(diag.contains("kind=loss source=audio reason=undeliverable material=rec-1"))

            val liveGaps = liveGapStatus(files, now, zone)
            assertTrue(liveGaps.unknownPresent)
            assertTrue(liveGaps.technicalDetails.contains("rec-1"))
            assertTrue(liveGaps.technicalDetails.contains("unknown items kept=1"))
            assertFalse(liveGaps.technicalDetails.contains("unseen="))

            val liveStatus = phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
                gaps = liveGaps,
            ).status
            assertEquals(StatusPillKind.CONNECTED, statusPillKind(liveStatus, now, zone))
            assertEquals("connected", statusPillText(liveStatus, now, zone))
            val livePane = statusPaneCopy(liveStatus, now, zone)!!
            assertEquals("nothing waiting to sync", livePane.lead)
            assertTrue(livePane.lines.isEmpty())
            assertFalse(livePane.lead.orEmpty().contains("gap"))
            assertFalse(livePane.lead.orEmpty().contains("unfinished"))

            val coldStatus = coldPhoneStatus(files, cache, now, zone)
            assertTrue(coldStatus.paired)
            assertFalse(coldStatus.connectivityKnown)
            assertTrue(coldStatus.unknownPresent)
            assertTrue(coldStatus.gapTechnicalDetails.contains("rec-1"))
            assertTrue(coldStatus.gapTechnicalDetails.contains("unknown items kept=1"))
            assertFalse(coldStatus.gapTechnicalDetails.contains("unseen="))
            val coldWidget = render(coldStatus)
            assertEquals(STATUS_CONNECTING, coldWidget.syncText)
            assertNull(coldWidget.syncDetail)
            assertFalse(coldWidget.needsAttention)
            val unattendedWidget = render(coldStatus, keptCurrent = false)
            assertNull(unattendedWidget.syncText)
            assertNull(unattendedWidget.syncDetail)
            assertFalse(unattendedWidget.needsAttention)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun coldStatusIsConnectingWhenPairedAndOnThisDeviceWithoutCommit() {
        val root = Files.createTempDirectory("cold-clean").toFile()
        try {
            val files = File(root, "files")
            val cache = File(root, "cache")
            val now = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            val absent = coldPhoneStatus(files, cache, now, zone)
            assertFalse(absent.paired)
            assertEquals("on this device", render(absent).syncText)

            commit(files, CommitMarkerStatus.ABSENT)
            File(files, "pl/identity.tsv").writeText("paired\n")
            assertFalse(coldPaired(files))

            File(files, "pl/pairing.commit").writeText(
                PairingCommitMarker(status = CommitMarkerStatus.COMMITTED, instanceId = "journal").toSerializedString(),
            )
            val clean = coldPhoneStatus(files, cache, now, zone)
            val rendered = render(clean)
            assertEquals(STATUS_CONNECTING, rendered.syncText, "a cold redraw has heard nothing, so it is connecting")
            assertNull(rendered.syncDetail)
            assertFalse(rendered.needsAttention)
            assertFalse(rendered.syncText.orEmpty().contains("syncing"))
            assertFalse(rendered.syncText == "connected")
            // Redrawn with no process behind it (a reboot, an app update), nothing is connecting,
            // and that word would stay up for as long as nothing else runs.
            assertNull(render(clean, keptCurrent = false).syncText)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unknownDraftClearsAfterSweepMilestoneAndReturnsToAllCaughtUp() {
        val root = Files.createTempDirectory("live-unknown-clear").toFile()
        try {
            val files = File(root, "files").apply { mkdirs() }
            val now = System.currentTimeMillis()
            val zone = ZoneId.systemDefault()
            val heldKey = "spool/.draft/2026-10-25/main/leaf"
            val heldDir = File(files, heldKey).apply { mkdirs() }
            val store = GapNoticeStore(File(files, "gap").toPath(), clock = { now }, zone = { zone })
            assertTrue(store.sweepMilestone(listOf(heldKey)))

            val withUnknown = liveGapStatus(files, now, zone)
            assertTrue(withUnknown.unknownPresent)
            assertTrue(withUnknown.technicalDetails.contains("unknown items kept=1"))
            assertFalse(withUnknown.technicalDetails.contains("unseen="))
            val statusWithUnknown = phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
                gaps = withUnknown,
            ).status
            assertEquals(StatusPillKind.CONNECTED, statusPillKind(statusWithUnknown, now, zone))
            val paneWithUnknown = statusPaneCopy(statusWithUnknown, now, zone)!!
            assertEquals("nothing waiting to sync", paneWithUnknown.lead)
            assertFalse("everything is in your journal" in paneWithUnknown.lines)

            assertTrue(heldDir.delete())
            assertTrue(store.sweepMilestone(emptyList()))
            val cleared = liveGapStatus(files, now, zone)
            assertFalse(cleared.unknownPresent)
            assertFalse(cleared.technicalDetails.contains("unknown items kept="))
            val statusCleared = phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList(), journalTookIn = true),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
                gaps = cleared,
            ).status
            assertEquals(StatusPillKind.CONNECTED, statusPillKind(statusCleared, now, zone))
            val paneCleared = statusPaneCopy(statusCleared, now, zone)!!
            assertEquals("all caught up", paneCleared.lead)
            assertEquals(listOf("everything is in your journal"), paneCleared.lines)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun unreadableGapStoreFailsClosedAndNothingKeptIsAllCaughtUpOnceSomethingWentIn() {
        val root = Files.createTempDirectory("gap-unreadable").toFile()
        try {
            val files = File(root, "files").apply { mkdirs() }
            val now = System.currentTimeMillis()
            val zone = ZoneId.of("UTC")
            File(files, "gap").writeText("blocked")

            val unreadableLive = liveGapStatus(files, now, zone)
            assertTrue(unreadableLive.unknownPresent)
            assertEquals("unreadable", unreadableLive.technicalDetails)
            val unreadableCold = coldPhoneStatus(files, File(root, "cache"), now, zone)
            assertTrue(unreadableCold.unknownPresent)
            assertEquals("unreadable", unreadableCold.gapTechnicalDetails)
            val unreadableStatus = phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
                gaps = unreadableLive,
            ).status
            assertEquals(StatusPillKind.CONNECTED, statusPillKind(unreadableStatus, now, zone))
            val unreadablePane = statusPaneCopy(unreadableStatus, now, zone)!!
            assertEquals("nothing waiting to sync", unreadablePane.lead)
            assertFalse("everything is in your journal" in unreadablePane.lines)

            val fresh = File(root, "fresh")
            val freshLive = liveGapStatus(fresh, now, zone)
            assertFalse(freshLive.unknownPresent)
            assertEquals("not run", freshLive.technicalDetails)
            val freshCold = coldPhoneStatus(fresh, File(root, "cache"), now, zone)
            assertFalse(freshCold.unknownPresent)
            assertEquals("not run", freshCold.gapTechnicalDetails)
            val freshStatus = phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList(), journalTookIn = true),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
                gaps = freshLive,
            ).status
            val freshPane = statusPaneCopy(freshStatus, now, zone)!!
            assertEquals("all caught up", freshPane.lead)
            assertEquals(listOf("everything is in your journal"), freshPane.lines)

            // Nothing is unknown here either, but the journal hasn't taken anything in.
            val newlyPaired = statusPaneCopy(freshStatus.copy(journalTookIn = false), now, zone)!!
            assertEquals("connected", newlyPaired.lead)
            assertEquals(listOf("nothing waiting to sync"), newlyPaired.lines)

            // A piece of a Garmin's glow that came damaged is kept here, and nothing asks for the owner.
            assertTrue(coldPhoneStatus(fresh, File(root, "cache"), now, zone, damagedGlows = 1).unknownPresent)
            val damagedPane = statusPaneCopy(freshStatus.copy(unknownPresent = liveGapStatus(fresh, now, zone, 1).unknownPresent), now, zone)!!
            assertEquals("nothing waiting to sync", damagedPane.lead)
            assertTrue(damagedPane.lines.isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun audioKeptAfterItsLossWasNotedIsNotInTheJournal() = withKeptRecordings { files ->
        val kept = File(files, "audio-source/rec-kept").apply { mkdirs() }
        File(kept, "record.txt").writeText("record")
        File(kept, "gap-loss").writeBytes(ByteArray(0))
        assertPane(files, "nothing waiting to sync")
        kept.deleteRecursively()
        assertPane(files, "all caught up", "everything is in your journal")

        File(files, "audio-source/legacy/old").apply { mkdirs() }.resolve("gap-loss").writeBytes(ByteArray(0))
        assertPane(files, "nothing waiting to sync")
    }

    @Test
    fun aScreenRecordingKeptAfterItsLossWasNotedIsNotInTheJournal() = withKeptRecordings { files ->
        val kept = File(files, "screen-source/rec-kept").apply { mkdirs() }
        File(kept, "gap-loss").writeBytes(ByteArray(0))
        assertPane(files, "nothing waiting to sync")
        kept.deleteRecursively()
        assertPane(files, "all caught up", "everything is in your journal")
    }

    @Test
    fun aScreenRecordingKeptForAnotherTryIsNotInTheJournal() = withKeptRecordings { files ->
        val kept = File(files, "screen-source/rec-kept").apply { mkdirs() }
        // No frame came before it ended: flag 4 is the codec's own setup.
        File(kept, "record.txt").writeText("record")
        File(kept, "screen.mp4").writeBytes(ByteArray(0))
        File(kept, "samples.idx").writeText("0,24,4\n")
        assertPane(files, "all caught up", "everything is in your journal")

        File(kept, "samples.idx").appendText("33000,900,1\n")
        assertPane(files, "connected")
        assertTrue(coldPhoneStatus(files, File(files, "no-cache"), 1_000L, ZoneId.of("UTC")).holdsBack)
        // The one being recorded now isn't kept.
        assertPane(files, "all caught up", "everything is in your journal", inFlight = setOf("rec-kept"))

        File(kept, "samples.idx").delete()
        File(kept, "screen.mp4").writeBytes(byteArrayOf(1))
        assertPane(files, "connected")
    }

    @Test
    fun garminAsideSegmentsMarkUnknownPresentAndFailClosedWhenUnreadable() = withKeptRecordings { root ->
        val files = File(root, "files").apply { mkdirs() }
        val noBackup = File(root, "no-backup").apply { mkdirs() }
        val cache = File(root, "cache")
        val zone = ZoneId.of("UTC")

        assertFalse(liveGapStatus(files, 1_000L, zone, noBackupFilesDir = noBackup).unknownPresent)

        // Active open segment dirs under garmin_slabs/dev_* are not set aside.
        val dev = File(noBackup, "garmin_slabs/dev_42").apply { mkdirs() }
        File(dev, "seg_1797200300_00001").mkdirs()
        File(dev, "state.properties").writeText("ackSeq=0\n")
        assertFalse(liveGapStatus(files, 1_000L, zone, noBackupFilesDir = noBackup).unknownPresent)

        // An aside_seg_* fragment sets unknownPresent on both live and cold reads.
        val aside = File(dev, "aside_seg_1797200300_00001").apply { mkdirs() }
        File(aside, "slab_0000000001.bin").writeBytes(byteArrayOf(1, 2, 3))
        val withAside = liveGapStatus(files, 1_000L, zone, noBackupFilesDir = noBackup)
        assertTrue(withAside.unknownPresent)
        assertTrue(coldPhoneStatus(files, cache, 1_000L, zone, noBackupFilesDir = noBackup).unknownPresent)
        val status = phoneStatusSnapshotOf(
            backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList(), journalTookIn = true),
            registered = emptyList(),
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            gaps = withAside,
        ).status
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(status, 1_000L, zone))
        val pane = statusPaneCopy(status, 1_000L, zone)!!
        assertEquals(app.solstone.core.i18n.phoneText("android.status.nothing.waiting.sync"), pane.lead)
        assertTrue(pane.lines.isEmpty())

        // Deleting the set-aside fragment clears unknownPresent.
        assertTrue(aside.deleteRecursively())
        assertFalse(liveGapStatus(files, 1_000L, zone, noBackupFilesDir = noBackup).unknownPresent)

        // Unreadable garmin_slabs fails closed.
        assertTrue(File(noBackup, "garmin_slabs").deleteRecursively())
        File(noBackup, "garmin_slabs").writeText("not-a-dir")
        assertTrue(liveGapStatus(files, 1_000L, zone, noBackupFilesDir = noBackup).unknownPresent)
        assertTrue(coldPhoneStatus(files, cache, 1_000L, zone, noBackupFilesDir = noBackup).unknownPresent)
    }

    private fun withKeptRecordings(test: (File) -> Unit) {
        val files = Files.createTempDirectory("kept-recordings").toFile()
        try {
            test(files)
        } finally {
            files.deleteRecursively()
        }
    }

    /** What status says with nothing waiting, on a journal that has taken something in. */
    private fun assertPane(files: File, lead: String, vararg lines: String, inFlight: Set<String> = emptySet()) {
        val zone = ZoneId.of("UTC")
        val status = phoneStatusSnapshotOf(
            backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList(), journalTookIn = true),
            registered = emptyList(),
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = audioAwaitingCustody(File(files, "no-cache"), files, emptySet()),
            gaps = liveGapStatus(files, 1_000L, zone, screensInFlight = inFlight),
        ).status
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(status, 1_000L, zone))
        val pane = statusPaneCopy(status, 1_000L, zone)!!
        assertEquals(lead, pane.lead)
        assertEquals(lines.toList(), pane.lines)
    }

    @Test
    fun custodyUnprovenAndSealFailedFoldersStillWait() {
        val root = Files.createTempDirectory("custody-shape").toFile()
        try {
            val files = File(root, "files")
            val audio = File(files, "audio-source").apply { mkdirs() }
            val unproven = File(audio, "rec-unproven").apply { mkdirs() }
            File(unproven, "record.txt").writeText("record")
            val sealFailed = File(audio, "rec-seal").apply { mkdirs() }
            File(sealFailed, "record.txt").writeText("record")
            assertFalse(File(unproven, "gap-loss").exists())
            assertFalse(File(sealFailed, "gap-loss").exists())
            assertTrue(audioAttemptStillWaiting(unproven))
            assertTrue(audioAttemptStillWaiting(sealFailed))
            assertTrue(audioAwaitingCustody(File(root, "cache"), files, emptySet()))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun custodySkipsALossFactAnEmptyRecordingAndAScreenDirectory() {
        val root = Files.createTempDirectory("custody").toFile()
        try {
            val files = File(root, "files")
            val cache = File(root, "cache")
            val audio = File(files, "audio-source")
            File(audio, "screen").apply { mkdirs(); File(this, "clip").writeText("x") }
            File(files, "screen-source/rec-screen").apply { mkdirs(); File(this, "record.txt").writeText("screen") }
            assertFalse(audioAwaitingCustody(cache, files, emptySet()))

            val kept = File(audio, "rec-kept").apply { mkdirs() }
            File(kept, "record.txt").writeText("record")
            File(kept, "gap-loss").writeBytes(ByteArray(0))
            val empty = File(audio, "rec-empty").apply { mkdirs() }
            File(empty, "capture.adts").writeBytes(ByteArray(0))
            assertFalse(audioAwaitingCustody(cache, files, emptySet()))

            File(audio, "rec-record").apply { mkdirs(); File(this, "record.txt").writeText("record") }
            assertTrue(audioAwaitingCustody(cache, files, emptySet()))
            assertFalse(audioAwaitingCustody(cache, files, setOf("rec-record")))

            File(audio, "rec-record").deleteRecursively()
            File(audio, "rec-bytes").apply { mkdirs(); File(this, "audio.m4a").writeBytes(byteArrayOf(1)) }
            assertTrue(audioAwaitingCustody(cache, files, emptySet()))

            val legacy = File(cache, "audio-source").apply { mkdirs() }
            assertFalse(audioAwaitingCustody(cache, File(root, "empty-files"), emptySet()))
            File(legacy, "old.m4a").writeBytes(byteArrayOf(1))
            assertTrue(audioAwaitingCustody(cache, File(root, "empty-files"), emptySet()))
            legacy.deleteRecursively()
            File(cache, "audio-source").writeText("unlisted")
            assertTrue(audioAwaitingCustody(cache, File(root, "empty-files"), emptySet()))
        } finally {
            root.deleteRecursively()
        }
    }

    private fun commit(files: File, status: CommitMarkerStatus = CommitMarkerStatus.COMMITTED) {
        File(files, "pl").mkdirs()
        File(files, "pl/identity.tsv").writeText("paired\n")
        File(files, "pl/pairing.commit").writeText(
            PairingCommitMarker(status = status, instanceId = "journal").toSerializedString(),
        )
    }

    private fun render(
        status: app.solstone.observer.formfactor.phone.PhoneStatusModel,
        keptCurrent: Boolean = true,
    ) = renderPhoneObserverWidget(
        readModel = SourcesReadModel(
            observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
            sources = emptyList(),
        ),
        statusModel = status,
        startOutcome = PhoneWidgetStartOutcome.None,
        keptCurrent = keptCurrent,
    )
}
