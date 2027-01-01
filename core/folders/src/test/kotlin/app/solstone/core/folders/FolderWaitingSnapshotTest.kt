// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FolderWaitingSnapshotTest {
    @Test
    fun folderWaitingSnapshotEvaluatesWindowEndAndCapabilityFlags() {
        val snap = FolderWaitingSnapshot(
            pendingWindowEndMs = listOf(1_000L, 2_000L, 5_000L),
            eligiblePhotoWantedCount = 2,
        )
        assertEquals(2, snap.sealedPendingCount(nowMs = 999L))
        assertEquals(4, snap.sealedPendingCount(nowMs = 2_000L))
        assertEquals(5, snap.sealedPendingCount(nowMs = 5_000L))
        assertEquals(0, snap.sealedPendingCount(nowMs = 5_000L, includeFolderSegments = false, includeFolderPhotos = false))
        assertEquals(3, snap.sealedPendingCount(nowMs = 5_000L, includeFolderSegments = true, includeFolderPhotos = false))
    }

    @Test
    fun photoAttentionWantedRevisionSurvivesReloadAndClearsOnResolutionOrRevisionAdvance() {
        val tempDir = createTempDirectory("photo-attention-state").toFile()
        try {
            val stateFile = File(tempDir, "folder-1.json")
            val ref = PhotoCollectionRef.Folder(deviceCid = "dev-1", folderId = "folder-1")
            val state = PhotoFolderState()
            val item1 = CollectionWantedItem(
                candidateId = "fp-1",
                submitterLocalId = "fp-1",
                wantedRevision = "rev-1",
                selectionRevision = "sel-1",
                deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                maxBytes = 1_048_576L,
                reasonKind = "keep",
                canReportGone = true,
            )
            val item2 = CollectionWantedItem(
                candidateId = "fp-2",
                submitterLocalId = "fp-2",
                wantedRevision = "rev-2",
                selectionRevision = "sel-1",
                deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                maxBytes = 1_048_576L,
                reasonKind = "keep",
                canReportGone = true,
            )
            state.recordWantedBatch(ref, listOf(item1, item2))
            assertEquals(2, state.eligiblePendingWantedCount())

            state.markWantedAttention("fp-1", "rev-1")
            assertEquals(1, state.eligiblePendingWantedCount())

            // Survives JSON save/load.
            state.saveToFile(stateFile)
            val reloaded = PhotoFolderState.loadFromFile(stateFile)
            assertEquals(1, reloaded.eligiblePendingWantedCount())

            reloaded.recordWantedBatch(ref, listOf(item1, item2))
            assertEquals(listOf(item2), reloaded.pendingWanted.values.filter(reloaded::isEligible).map { it.item })
            assertEquals(1L, reloaded.waitingCount())
            val legacy = File(tempDir, "legacy.json")
            legacy.writeText(stateFile.readText().replace("refused_wanted_revisions", "attention_wanted_revisions"))
            assertEquals(2, PhotoFolderState.loadFromFile(legacy).eligiblePendingWantedCount())

            // Advancing wantedRevision un-suppresses fp-1.
            reloaded.recordWantedBatch(ref, listOf(item1.copy(wantedRevision = "rev-1b")))
            assertEquals(2, reloaded.eligiblePendingWantedCount())

            // Mark fp-2 attention, then clear on releaseWantedNotWanted.
            reloaded.markWantedAttention("fp-2", "rev-2")
            assertEquals(1, reloaded.eligiblePendingWantedCount())
            reloaded.releaseWantedNotWanted("fp-2", "rev-2")
            assertEquals(1, reloaded.eligiblePendingWantedCount())
            assertEquals(false, reloaded.attentionWantedRevisions.containsKey("fp-2"))

            // Mark fp-1 attention, then clear on restartSetup (re-pair).
            reloaded.markWantedAttention("fp-1", "rev-1b")
            assertEquals(0, reloaded.eligiblePendingWantedCount())
            reloaded.restartSetup()
            assertEquals(true, reloaded.attentionWantedRevisions.isEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun folderEngineWaitingSnapshotFiltersByModeAttentionClassificationWindowAndPhotoState() {
        val tempDir = createTempDirectory("folder-engine-waiting").toFile()
        try {
            val t0 = 1_795_689_600_000L
            var nowMs = t0
            val clock = object : FolderClock {
                override fun nowMs(): Long = nowMs
                override fun offsetSecondsAt(epochMs: Long): Int = 0
            }
            val trees = LinkedHashMap<String, List<WalkedFile>>()
            val walkOverrides = LinkedHashMap<String, WalkOutcome>()
            val fs = object : FolderFileSystem {
                override fun walk(treeUri: String): WalkOutcome =
                    walkOverrides[treeUri] ?: WalkOutcome.Ok(
                        files = trees[treeUri].orEmpty(),
                        unreadable = 0L,
                        deferredPartials = 0L,
                        complete = true,
                    )
                override fun stat(treeUri: String, documentId: String?, relPath: String): PlatformMetadata? = null
                override fun readBytes(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): ByteArray =
                    "hello".toByteArray()
                override fun sha256Hex(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): String? = null
                override fun checkExists(treeUri: String, documentId: String?, relPath: String): FileExistence =
                    FileExistence.Present
            }
            val onTree = "content://com.android.externalstorage.documents/tree/primary%3AOnFolder"
            val pausedTree = "content://com.android.externalstorage.documents/tree/primary%3APausedFolder"
            val offTree = "content://com.android.externalstorage.documents/tree/primary%3AOffFolder"
            val attentionTree = "content://com.android.externalstorage.documents/tree/primary%3AAttentionFolder"
            val setupTree = "content://com.android.externalstorage.documents/tree/primary%3ASetupFolder"
            fun md(name: String, mtime: Long) = WalkedFile(
                relPath = name,
                documentId = "doc:$name",
                sizeBytes = 5L,
                modifiedMs = mtime,
                metadata = PlatformMetadata(sizeBytes = 5L, modifiedMs = mtime, extension = "md"),
            )
            trees[onTree] = listOf(md("a.md", t0 - 1_000L))
            trees[pausedTree] = listOf(md("p.md", t0 - 1_000L))
            trees[offTree] = listOf(md("o.md", t0 - 1_000L))
            trees[attentionTree] = listOf(md("att.md", t0 - 1_000L))
            trees[setupTree] = listOf(md("s.md", t0 - 1_000L))

            val engine = FolderEngine(File(tempDir, "ledger.json"), fs, clock)
            val onId = (engine.beginSetup(onTree, "On", "On", "primary:OnFolder") as BeginSetupResult.Started).folderId
            val pausedId = (engine.beginSetup(pausedTree, "Paused", "Paused", "primary:PausedFolder") as BeginSetupResult.Started).folderId
            val offId = (engine.beginSetup(offTree, "Off", "Off", "primary:OffFolder") as BeginSetupResult.Started).folderId
            val attentionId = (engine.beginSetup(attentionTree, "Att", "Att", "primary:AttentionFolder") as BeginSetupResult.Started).folderId
            val setupId = (engine.beginSetup(setupTree, "Setup", "Setup", "primary:SetupFolder") as BeginSetupResult.Started).folderId

            val noteKinds = FolderKinds(notes = true, documents = false, transcripts = false, screenshots = false, photos = false, other = false)
            for (id in listOf(onId, pausedId, offId, attentionId, setupId)) {
                engine.setKinds(id, noteKinds)
            }
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(onId, FolderSpan.ALL))
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(pausedId, FolderSpan.ALL))
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(offId, FolderSpan.ALL))
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(attentionId, FolderSpan.ALL))

            engine.pauseFolder(pausedId)
            engine.turnOffFolder(offId)
            walkOverrides[attentionTree] = WalkOutcome.PermissionLost
            engine.scanAll(onlyFolderId = attentionId)
            assertEquals(FolderAttention.PERMISSION_LOST, engine.folderById(attentionId)?.attention)

            // Only onId is eligible; before its 5-minute window closes, sealedPendingCount is 0.
            val snap = engine.waitingSnapshot()
            assertEquals(1, snap.pendingWindowEndMs.size)
            val windowEnd = snap.pendingWindowEndMs.single()
            assertEquals(0, snap.sealedPendingCount(nowMs = windowEnd - 1L))
            assertEquals(1, snap.sealedPendingCount(nowMs = windowEnd))

            // The paused folder and the one needing access keep theirs, and the one that is off keeps nothing.
            assertEquals(2, snap.heldWindowEndMs.size)
            assertFalse(snap.holdsBack(nowMs = windowEnd - 1L))
            assertTrue(snap.holdsBack(nowMs = windowEnd))
            engine.turnOffFolder(pausedId)
            assertTrue(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            engine.turnOffFolder(attentionId)
            val none = engine.waitingSnapshot()
            assertFalse(none.holdsBack(nowMs = windowEnd))
            // What can go is held too while the journal doesn't take folders.
            assertTrue(none.holdsBack(nowMs = windowEnd, includeFolderSegments = false))

            // Turning off a folder clears photo attention state and excludes both pending items and photos.
            engine.setKinds(onId, noteKinds.copy(photos = true))
            engine.setPhotoPathOptedIn(onId, true)
            val photoState = requireNotNull(engine.photoState(onId))
            val ref = PhotoCollectionRef.Folder(deviceCid = "dev-1", folderId = onId)
            val wanted = CollectionWantedItem(
                candidateId = "cand-1",
                submitterLocalId = "cand-1",
                wantedRevision = "rev-1",
                selectionRevision = "sel-1",
                deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                maxBytes = 1_048_576L,
                reasonKind = "keep",
                canReportGone = true,
            )
            photoState.recordWantedBatch(ref, listOf(wanted))
            assertEquals(1, engine.waitingSnapshot().eligiblePhotoWantedCount)
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            photoState.journalPaused = true
            assertEquals(0, engine.waitingSnapshot().eligiblePhotoWantedCount)
            assertTrue(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            photoState.journalPaused = false
            photoState.markWantedAttention("cand-1", "rev-1")
            assertEquals(0, engine.waitingSnapshot().eligiblePhotoWantedCount)
            assertTrue(engine.waitingSnapshot().hasRefusedItem)
            // One set aside for the owner isn't on its way, so it doesn't hold status back.
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))

            // While the folder is stopped, the journal's own count covers what it chose but hasn't asked for.
            fun journalWaitsFor(photos: Long) = PhotoCollectionStatus(
                contractVersion = 1,
                collection = ref,
                displayName = "On",
                state = PhotoCollectionState.ON,
                substate = "ready",
                keepOriginals = false,
                counts = PhotoCollectionCounts(selected = photos, waitingOnDevice = photos),
            )
            photoState.journalPaused = true
            photoState.lastStatus = journalWaitsFor(1L)
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd), "only the one set aside")
            assertTrue(engine.waitingSnapshot().hasRefusedItem)
            assertEquals(0L, engine.summaries(false).first { it.id == onId }.photoStatus?.counts?.waitingOnDevice)
            photoState.lastStatus = journalWaitsFor(3L)
            assertEquals(2, engine.waitingSnapshot().heldPhotoWantedCount)
            photoState.journalPaused = false

            // The journal keeps counting a photo this phone said it can't copy. That holds nothing while the folder is on.
            assertTrue(engine.releasePhotoWantedAfterNonCopy(onId, "cand-1", "rev-1", WantedNonCopyStatus.UNSUPPORTED_ORIGINAL))
            assertFalse(engine.waitingSnapshot().hasRefusedItem)
            photoState.lastStatus = journalWaitsFor(1L)
            assertEquals(0, engine.waitingSnapshot().heldPhotoWantedCount)
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            assertTrue(engine.pauseFolder(onId))
            assertEquals(1, engine.waitingSnapshot().heldPhotoWantedCount)
            assertTrue(engine.waitingSnapshot().holdsBack(nowMs = windowEnd - 1L), "the photo holds it, not the note")

            // Resuming clears it, at once or when the journal answers if it had said the folder is paused.
            photoState.journalPaused = true
            assertTrue(engine.resumeFolder(onId))
            assertEquals(1, engine.waitingSnapshot().heldPhotoWantedCount)
            assertTrue(engine.recordPhotoWanted(onId, ref, emptyList(), paused = false))
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            engine.turnOffFolder(onId)
            assertEquals(true, photoState.attentionWantedRevisions.isEmpty())
            assertEquals(0, engine.waitingSnapshot().sealedPendingCount(nowMs = windowEnd))

            // First-time setup (returning == false) and OFF do not hold back.
            assertFalse(engine.waitingSnapshot().awaitingSetup)
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))

            // Returning setup (after restartSetup or turnOnFolder) holds back until confirmed or turned off.
            assertTrue(engine.turnOnFolder(onId))
            assertTrue(engine.waitingSnapshot().awaitingSetup)
            assertTrue(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(onId, FolderSpan.TODAY))
            assertFalse(engine.waitingSnapshot().awaitingSetup)
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))

            assertTrue(engine.restartSetup())
            assertTrue(engine.waitingSnapshot().awaitingSetup)
            assertTrue(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
            // First-time setup folder stays returning == false across restartSetup; turning off onId alone clears holdsBack.
            assertEquals(FolderMode.SETTING_UP, engine.folderById(setupId)?.mode)
            assertEquals(false, engine.folderById(setupId)?.returning)
            assertTrue(engine.turnOffFolder(onId))
            assertFalse(engine.waitingSnapshot().awaitingSetup)
            assertFalse(engine.waitingSnapshot().holdsBack(nowMs = windowEnd))
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
