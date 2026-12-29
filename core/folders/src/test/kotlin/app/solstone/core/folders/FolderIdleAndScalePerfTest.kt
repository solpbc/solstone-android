// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PERF_TREE =
    "content://com.android.externalstorage.documents/tree/primary%3APerfFolder"
private const val PERF_TREE_MOVED =
    "content://com.android.externalstorage.documents/tree/primary%3APerfFolderMoved"

private class PerfClock(private var nowMs: Long, private val offsetS: Int = 0) : FolderClock {
    override fun nowMs(): Long = nowMs
    override fun offsetSecondsAt(epochMs: Long): Int = offsetS
    fun advanceMs(delta: Long) {
        nowMs += delta
    }
}

private class PerfFs : FolderFileSystem {
    data class Entry(
        val relPath: String,
        val documentId: String?,
        val bytes: ByteArray,
        val modifiedMs: Long,
        val isScreenshot: Boolean = false,
    )

    val trees = LinkedHashMap<String, MutableMap<String, Entry>>()
    var walkOverride: WalkOutcome? = null
    var walkComplete: Boolean = true
    var unreadTimes: Map<String, Long?> = emptyMap()
    var excludedPackages: List<String> = emptyList()
    var silentExcludedPackages: List<String> = emptyList()
    var failReadPaths: Set<String> = emptySet()
    var refusedPaths: Set<String> = emptySet()
    var duplicateEntries: List<Entry> = emptyList()

    fun put(
        treeUri: String,
        relPath: String,
        bytes: ByteArray,
        modifiedMs: Long,
        docId: String? = "doc:$relPath",
        isScreenshot: Boolean = false,
    ) {
        trees.getOrPut(treeUri) { LinkedHashMap() }[relPath] =
            Entry(relPath, docId, bytes, modifiedMs, isScreenshot)
    }

    fun putText(
        treeUri: String,
        relPath: String,
        text: String,
        modifiedMs: Long,
        docId: String? = "doc:$relPath",
    ) {
        put(treeUri, relPath, text.toByteArray(Charsets.UTF_8), modifiedMs, docId)
    }

    fun remove(treeUri: String, relPath: String) {
        trees[treeUri]?.remove(relPath)
    }

    fun rename(treeUri: String, oldRel: String, newRel: String, keepDocId: Boolean = true) {
        val map = trees[treeUri] ?: return
        val old = map.remove(oldRel) ?: return
        map[newRel] = old.copy(
            relPath = newRel,
            documentId = if (keepDocId) old.documentId else "doc:$newRel",
        )
    }

    override fun walk(treeUri: String): WalkOutcome = walk(treeUri, { false }, false)

    override fun walk(treeUri: String, shouldStop: () -> Boolean): WalkOutcome =
        walk(treeUri, shouldStop, false)

    override fun walk(
        treeUri: String,
        shouldStop: () -> Boolean,
        includeSoftwarePackages: Boolean,
    ): WalkOutcome {
        walkOverride?.let { return it }
        val raw = trees[treeUri]?.values.orEmpty().toList() + duplicateEntries
        val retire = if (includeSoftwarePackages) emptyList() else {
            SoftwarePackages.mergePrefixesCi(excludedPackages + silentExcludedPackages)
        }
        val walked = raw
            .filterNot { it.relPath in unreadTimes }
            .filterNot { !includeSoftwarePackages && SoftwarePackages.pathUnderPrefixesCi(it.relPath, retire) }
            .map { e ->
                WalkedFile(
                    relPath = e.relPath,
                    documentId = e.documentId,
                    sizeBytes = e.bytes.size.toLong(),
                    modifiedMs = e.modifiedMs,
                    metadata = PlatformMetadata(
                        sizeBytes = e.bytes.size.toLong(),
                        modifiedMs = e.modifiedMs,
                        extension = extensionLower(e.relPath),
                    ),
                    resident = true,
                )
            }
        return WalkOutcome.Ok(
            files = walked,
            unreadable = unreadTimes.size.toLong(),
            deferredPartials = 0L,
            complete = walkComplete && unreadTimes.isEmpty(),
            unreadTimes = unreadTimes,
            excludedPackages = if (includeSoftwarePackages) emptyList() else excludedPackages,
            silentExcludedPackages = if (includeSoftwarePackages) emptyList() else silentExcludedPackages,
            retirePackages = retire,
        )
    }

    override fun isScreenshot(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sizeBytes: Long,
        modifiedMs: Long,
    ): Boolean = trees[treeUri]?.get(relPath)?.isScreenshot ?: false

    override fun flushScreenshotCache() = Unit

    override fun readBytes(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): ByteArray? {
        if (relPath in failReadPaths || relPath in refusedPaths) return null
        val e = trees[treeUri]?.get(relPath) ?: return null
        return if (e.bytes.size.toLong() <= maxBytes) e.bytes else null
    }

    override fun sha256Hex(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): String? {
        if (relPath in failReadPaths || relPath in refusedPaths) return null
        val e = trees[treeUri]?.get(relPath) ?: return null
        return if (e.bytes.size.toLong() <= maxBytes) sha256Hex(e.bytes) else null
    }

    override fun isReadRefused(treeUri: String, documentId: String?, relPath: String): Boolean =
        relPath in refusedPaths

    override fun stat(treeUri: String, documentId: String?, relPath: String): PlatformMetadata? {
        val e = trees[treeUri]?.get(relPath) ?: return null
        return PlatformMetadata(
            sizeBytes = e.bytes.size.toLong(),
            modifiedMs = e.modifiedMs,
            extension = extensionLower(e.relPath),
        )
    }

    override fun checkExists(treeUri: String, documentId: String?, relPath: String): FileExistence =
        if (trees[treeUri]?.containsKey(relPath) == true) FileExistence.Present else FileExistence.Missing
}

private val PERF_PNG = byteArrayOf(
    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
    0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
    0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(),
    0x89.toByte(), 0x00, 0x00, 0x00, 0x0D, 0x49, 0x44, 0x41,
    0x54, 0x78, 0x9C.toByte(), 0x63, 0x60, 0xF8.toByte(), 0xCF.toByte(), 0xC0.toByte(),
    0xF0.toByte(), 0x1F, 0x00, 0x05, 0x00, 0x01, 0xFF.toByte(), 0x89.toByte(),
    0x99.toByte(), 0x3D, 0x1D, 0x00, 0x00, 0x00, 0x00, 0x49,
    0x45, 0x4E, 0x44, 0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
)

private fun perfLedgerFile(): File {
    val dir = Files.createTempDirectory("folder-perf-test-").toFile().apply { deleteOnExit() }
    return File(dir, "ledger.json")
}

private fun fileKeyOf(file: File): Any =
    Files.readAttributes(file.toPath(), BasicFileAttributes::class.java).fileKey()

private fun unblockSaves(blocker: File) {
    blocker.deleteRecursively()
}

private fun drainAll(engine: FolderEngine) {
    while (true) {
        val next = engine.nextDelivery(appPaused = false) ?: break
        engine.recordOutcome(next, DeliveryOutcome.Delivered)
    }
}

class FolderIdleAndScalePerfTest {

    @Test
    fun idleScansAndPhotoProbesDoZeroDurableWritesAdvanceHeartbeatAndNegativeTwinWritesBoth() {
        val t0 = 1_795_689_600_000L
        val clock = PerfClock(t0)
        val fs = PerfFs()
        val ledgerFile = perfLedgerFile()

        // Existing note + pre-opt-in photo held out on prospective photo opt-in
        fs.putText(PERF_TREE, "notes/a.md", "hello", t0 - 60_000L)
        fs.put(PERF_TREE, "pics/old.png", PERF_PNG, t0 - 60_000L, docId = "stable-photo-id")

        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val id = (engine.beginSetup(PERF_TREE, "Perf", "Perf", "primary:PerfFolder") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        assertTrue(engine.optInFolderPhotos(id))
        drainAll(engine)

        // One initial scan + probe cycle to settle photo walk state
        clock.advanceMs(30_000L)
        engine.scanAll()
        val initialPlan = engine.planPendingPhotoProbes(id)
        assertNotNull(initialPlan)
        engine.applyPendingPhotoProbesChunk(id, emptyList(), finalChunk = true)

        val photoStateFile = File(File(ledgerFile.parentFile, "photos"), "$id.json")
        assertTrue(ledgerFile.exists())
        assertTrue(photoStateFile.exists())

        // Reload fresh FolderEngine and block writes to BOTH ledger.json and photos/<id>.json
        val reloaded = FolderEngine(ledgerFile, fs, clock)
        reloaded.setJournalSupportsFolderPhotos(true)
        val ledgerKeyBefore = fileKeyOf(ledgerFile)
        val photoKeyBefore = fileKeyOf(photoStateFile)
        val ledgerBlocker = blockSaves(ledgerFile)
        val photoBlocker = blockSaves(photoStateFile)

        val writeCalls = mutableListOf<Pair<String, Boolean>>()
        reloaded.onReplaceFileForTest = { f, fsync -> writeCalls.add(f.name to fsync) }
        try {
            repeat(10) {
                clock.advanceMs(30_000L)
                assertFalse(reloaded.scanAll(), "idle scan must not trigger structural ledger save")
                val planned = reloaded.planPendingPhotoProbes(id)
                assertNotNull(planned)
                assertTrue(planned.second.isEmpty())
                assertFalse(reloaded.applyPendingPhotoProbesChunk(id, emptyList(), finalChunk = true))
            }
            assertFalse(reloaded.isListUnsaved)
            assertFalse(reloaded.owesLook)
            assertEquals(ledgerKeyBefore, fileKeyOf(ledgerFile), "ledger.json must not be rewritten on idle")
            assertEquals(photoKeyBefore, fileKeyOf(photoStateFile), "photos/<id>.json must not be rewritten on idle")
            assertTrue(FolderLedgerStore.checkedFile(ledgerFile).exists())
            assertTrue(
                writeCalls.isNotEmpty() && writeCalls.all { (name, fsync) -> name == "ledger.json.checked.json" && !fsync },
                "idle cycles must only touch checked sidecar with fsync=false, saw $writeCalls",
            )
        } finally {
            reloaded.onReplaceFileForTest = null
            unblockSaves(ledgerBlocker)
            unblockSaves(photoBlocker)
        }

        // Second reload picks up advanced lastCheckedMs AND inventory.through from sidecar
        val expectedCheckedMs = clock.nowMs()
        val afterReload = FolderEngine(ledgerFile, fs, clock)
        afterReload.setJournalSupportsFolderPhotos(true)
        val rec = requireNotNull(afterReload.folderById(id))
        assertEquals(expectedCheckedMs, rec.lastCheckedMs)
        assertEquals(expectedCheckedMs, rec.inventory.through)

        // Verify inventory.through semantics: a newly copied old-mtime file is dated at now with alreadyThere=false
        val arrivalNow = expectedCheckedMs + 5_000L
        val oldFile = WalkedFile(
            relPath = "notes/copied-old.md",
            documentId = "doc:copied-old",
            sizeBytes = 5L,
            modifiedMs = t0 - 1_000_000L,
            metadata = PlatformMetadata(5L, t0 - 1_000_000L, extension = "md"),
        )
        val sight = rec.inventory.sight(oldFile, arrivalNow)
        assertEquals(false, sight.alreadyThere)
        assertEquals(arrivalNow, sight.atMs)

        // Negative twin: 1 structural change + 1 held-out photo rename MUST write & fsync both files and clear sidecar
        clock.advanceMs(30_000L)
        fs.putText(PERF_TREE, "notes/new.md", "new note", clock.nowMs() - 5_000L)
        fs.rename(PERF_TREE, "pics/old.png", "pics/renamed-old.png", keepDocId = true)

        val negativeWrites = mutableListOf<Pair<String, Boolean>>()
        afterReload.onReplaceFileForTest = { f, fsync -> negativeWrites.add(f.name to fsync) }
        try {
            assertTrue(afterReload.scanAll())
            val planned = requireNotNull(afterReload.planPendingPhotoProbes(id))
            assertTrue(planned.second.isEmpty(), "renamed held-out photo must stay excluded")
            afterReload.applyPendingPhotoProbesChunk(id, emptyList(), finalChunk = true)
        } finally {
            afterReload.onReplaceFileForTest = null
        }

        assertNotEquals(ledgerKeyBefore, fileKeyOf(ledgerFile), "structural change must rewrite ledger.json")
        assertNotEquals(photoKeyBefore, fileKeyOf(photoStateFile), "followHeldOut rename must rewrite photos/<id>.json")
        assertFalse(FolderLedgerStore.checkedFile(ledgerFile).exists(), "checked sidecar must be deleted after ledger save")
        assertTrue(negativeWrites.any { it == ("ledger.json" to true) }, "ledger save must fsync=true: $negativeWrites")
        assertTrue(negativeWrites.any { it == ("$id.json" to true) }, "photo state save must fsync=true: $negativeWrites")
    }

    @Test
    fun repeatedUnchangedErrorScansDoZeroLedgerWritesAndCapUnreadableStreak() {
        val t0 = 1_795_689_600_000L
        val clock = PerfClock(t0)
        val fs = PerfFs()
        val ledgerFile = perfLedgerFile()

        val engine = FolderEngine(ledgerFile, fs, clock)
        val id = (engine.beginSetup(PERF_TREE, "Perf", "Perf", "primary:PerfFolder") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))

        // First PermissionLost writes structurally; subsequent identical PermissionLost scans write sidecar only
        clock.advanceMs(30_000L)
        fs.walkOverride = WalkOutcome.PermissionLost
        assertTrue(engine.scanAll())
        val keyAfterPerm = fileKeyOf(ledgerFile)
        val blocker1 = blockSaves(ledgerFile)
        try {
            repeat(5) {
                clock.advanceMs(30_000L)
                assertFalse(engine.scanAll())
            }
            assertFalse(engine.isListUnsaved)
            assertEquals(keyAfterPerm, fileKeyOf(ledgerFile))
        } finally {
            unblockSaves(blocker1)
        }

        // First Missing writes structurally; subsequent identical Missing scans write sidecar only
        clock.advanceMs(30_000L)
        fs.walkOverride = WalkOutcome.Missing
        assertTrue(engine.scanAll())
        val keyAfterMissing = fileKeyOf(ledgerFile)
        val blocker2 = blockSaves(ledgerFile)
        try {
            repeat(5) {
                clock.advanceMs(30_000L)
                assertFalse(engine.scanAll())
            }
            assertFalse(engine.isListUnsaved)
            assertEquals(keyAfterMissing, fileKeyOf(ledgerFile))
        } finally {
            unblockSaves(blocker2)
        }

        // Unreadable escalates on strike 1 & 2, then caps at BACKGROUND_UNREADABLE_THRESHOLD with 0 ledger writes
        clock.advanceMs(30_000L)
        fs.walkOverride = WalkOutcome.Unreadable
        assertTrue(engine.scanAll()) // strike 1 (streak 0 -> 1)
        clock.advanceMs(30_000L)
        assertTrue(engine.scanAll()) // strike 2 (streak 1 -> 2, attention = UNREADABLE)
        assertEquals(BACKGROUND_UNREADABLE_THRESHOLD, engine.folderById(id)!!.unreadableStreak)
        val keyAfterUnreadable = fileKeyOf(ledgerFile)
        val blocker3 = blockSaves(ledgerFile)
        try {
            repeat(5) {
                clock.advanceMs(30_000L)
                assertFalse(engine.scanAll())
            }
            assertFalse(engine.isListUnsaved)
            assertEquals(BACKGROUND_UNREADABLE_THRESHOLD, engine.folderById(id)!!.unreadableStreak)
            assertEquals(keyAfterUnreadable, fileKeyOf(ledgerFile))
        } finally {
            unblockSaves(blocker3)
        }
    }

    @Test
    fun previouslyMaskedScanOneMutationsPersistDurablyAcrossReload() {
        val t0 = 1_795_689_600_000L
        val clock = PerfClock(t0)
        val fs = PerfFs()
        val ledgerFile = perfLedgerFile()

        fs.putText(PERF_TREE, "a.md", "alpha", t0 - 60_000L, docId = "doc-1")
        fs.put(PERF_TREE, "pic.png", PERF_PNG, t0 - 60_000L, docId = "doc-pic")
        fs.putText(PERF_TREE, "app/node_modules/pkg/index.js", "module.exports={}", t0 - 60_000L, docId = "doc-pkg")
        // Unread files at setup with null mtime (< fromMs) get UNREAD_SIZE (-1L) sentinel
        fs.unreadTimes = mapOf("late-old.md" to null, "late-new.md" to null)

        val engine = FolderEngine(ledgerFile, fs, clock)
        val id = (engine.beginSetup(PERF_TREE, "Perf", "Perf", "primary:PerfFolder") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        // Confirm UNREAD_SIZE sentinels actually exist on disk before resolving them!
        assertEquals(-1L, FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["late-old.md"]?.sizeBytes)
        assertEquals(-1L, FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["late-new.md"]?.sizeBytes)
        drainAll(engine)

        // 1. followNewIds: isolated documentId change on tracked file -> must write ledger.json
        clock.advanceMs(30_000L)
        fs.putText(PERF_TREE, "a.md", "alpha", t0 - 60_000L, docId = "doc-1-new")
        assertTrue(engine.scanAll())
        assertEquals("doc-1-new", FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["a.md"]?.documentId)

        // 2a. UNREAD_SIZE resolution (older than span -> holdOutOlder persisted)
        clock.advanceMs(30_000L)
        fs.unreadTimes = mapOf("late-new.md" to null)
        fs.putText(PERF_TREE, "late-old.md", "old", t0 - 10 * 86_400_000L, docId = "doc-late-old")
        assertTrue(engine.scanAll())
        val reloadedOld = FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["late-old.md"]
        assertNotNull(reloadedOld)
        assertTrue(reloadedOld.excludedBeforeSpan)
        assertEquals(3L, reloadedOld.sizeBytes)

        // 2b. UNREAD_SIZE resolution (newer than span & currently settling -> removed from files & persisted)
        clock.advanceMs(30_000L)
        fs.unreadTimes = emptyMap()
        fs.putText(PERF_TREE, "late-new.md", "fresh", clock.nowMs() - 500L, docId = "doc-late-new")
        assertTrue(engine.scanAll())
        val afterLateNew = FolderEngine(ledgerFile, fs, clock).folderById(id)!!
        assertNull(afterLateNew.files["late-new.md"])
        assertTrue("late-new.md" in afterLateNew.inventory.settling)
        // Let late-new.md settle and deliver so subsequent checks are completely isolated!
        clock.advanceMs(30_000L)
        assertTrue(engine.scanAll())
        drainAll(engine)

        // 3. modifiedCandidates same-hash mtime update (isolated) -> must write ledger.json
        val newMtime = clock.nowMs() - 5_000L
        clock.advanceMs(30_000L)
        fs.putText(PERF_TREE, "a.md", "alpha", newMtime, docId = "doc-1-new")
        assertTrue(engine.scanAll())
        assertEquals(newMtime, FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["a.md"]?.modifiedMs)

        // 4. modifiedCandidates else branch: already-delivered photo modified on disk (isolated) -> must write ledger.json
        val picNewMtime = clock.nowMs() - 4_000L
        clock.advanceMs(30_000L)
        val modifiedPng = PERF_PNG + byteArrayOf(0x00)
        fs.put(PERF_TREE, "pic.png", modifiedPng, picNewMtime, docId = "doc-pic")
        assertTrue(engine.scanAll())
        assertEquals(modifiedPng.size.toLong(), FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["pic.png"]?.sizeBytes)

        // 5. extraUnreadable isolated on an already-tracked modified file (inventory.skipped & settling unchanged!)
        clock.advanceMs(30_000L)
        fs.putText(PERF_TREE, "a.md", "alpha-changed", clock.nowMs() - 5_000L, docId = "doc-1-new")
        fs.failReadPaths = setOf("a.md")
        val invBeforeExtra = engine.folderById(id)!!.inventory
        assertTrue(engine.scanAll())
        val afterExtra = FolderEngine(ledgerFile, fs, clock).folderById(id)!!
        assertEquals(invBeforeExtra.skipped, afterExtra.inventory.skipped)
        assertEquals(invBeforeExtra.settling, afterExtra.inventory.settling)
        assertEquals(1L, afterExtra.cantRead)
        fs.failReadPaths = emptySet()
        // Reconcile a.md cleanly before next isolated check
        clock.advanceMs(30_000L)
        assertTrue(engine.scanAll())
        drainAll(engine)

        // 6. retireSoftwarePackages (with REAL tracked entry under app/node_modules!) isolated -> must write ledger.json
        assertNotNull(engine.folderById(id)!!.files["app/node_modules/pkg/index.js"])
        clock.advanceMs(30_000L)
        fs.excludedPackages = listOf("app/node_modules")
        assertTrue(engine.scanAll())
        val afterRetire = FolderEngine(ledgerFile, fs, clock).folderById(id)!!
        assertEquals(listOf("app/node_modules"), afterRetire.excludedPackages)
        assertTrue(afterRetire.files["app/node_modules/pkg/index.js"]?.excludedSoftwarePackage == true)

        // 7. inventory.skipped isolated (add an ignored file type that enters inventory.skipped without adding to files)
        assertTrue(engine.setKinds(id, FolderKinds(notes = true, documents = false, transcripts = false, screenshots = false, photos = false, other = false)))
        clock.advanceMs(30_000L)
        fs.putText(PERF_TREE, "ignored.bin", "bytes", clock.nowMs() - 5_000L)
        assertTrue(engine.scanAll())
        assertTrue("ignored.bin" in FolderEngine(ledgerFile, fs, clock).folderById(id)!!.inventory.skipped)

        // 8. Deleting an excludedBeforeSpan file removes it from files -> must write ledger.json
        clock.advanceMs(30_000L)
        fs.remove(PERF_TREE, "late-old.md")
        assertTrue(engine.scanAll())
        assertNull(FolderEngine(ledgerFile, fs, clock).folderById(id)!!.files["late-old.md"])

        // 9. dropLeftBehind isolated: drain any open-window pending events first, then inject an orphan pending event
        clock.advanceMs(600_000L)
        drainAll(engine)
        val currentRec = FolderEngine(ledgerFile, fs, clock).folderById(id)!!
        assertTrue(currentRec.pending.isEmpty(), "expected clean pending queue before orphan injection, saw ${currentRec.pending}")
        val stamp = clock.stampAt(clock.nowMs() - 10_000L)
        val orphanEv = PendingEvent(
            id = "orphan-ev-1",
            relPath = "ghost.md",
            documentId = "doc:ghost",
            verb = ActivityVerb.ADDED,
            kind = FileKind.NOTE,
            delivery = DeliveryMode.CONTENT,
            eventMs = stamp.epochMs,
            observedMs = clock.nowMs(),
            offsetSeconds = stamp.offsetSeconds,
            window = stamp.window(),
            windowEndMs = stamp.windowEndMs(),
            metadata = PlatformMetadata(4L, stamp.epochMs, extension = "md"),
            contentHash = "deadbeef",
            notePayload = "text",
        )
        currentRec.pending.add(orphanEv)
        FolderLedgerStore.save(ledgerFile, listOf(currentRec))
        val orphanEngine = FolderEngine(ledgerFile, fs, clock)
        assertEquals(1, orphanEngine.folderById(id)!!.pending.size)
        clock.advanceMs(30_000L)
        assertTrue(orphanEngine.scanAll())
        assertTrue(FolderEngine(ledgerFile, fs, clock).folderById(id)!!.pending.isEmpty())

        // 10. modifiedCandidates stranded removal + DeliveryMode.IGNORE + endImportIfDone() isolated:
        // Enable documents ONLY (notes=false); confirm a long structured .md file (classifies as DOCUMENT,
        // live CONTENT backfill event with notePayload=null), then edit it to short text so scanOne
        // reclassifies it as NOTE -> DeliveryMode.IGNORE -> removes stranded backfill & clears backfillTotal!
        val strandedLedger = perfLedgerFile()
        val sFs = PerfFs()
        val sClock = PerfClock(t0)
        val longDocBody = "# Section 1\n## Sub\n" + "word ".repeat(2_000)
        sFs.putText(PERF_TREE, "report.md", longDocBody, t0 - 600_000L, docId = "doc-report")
        val sEngine = FolderEngine(strandedLedger, sFs, sClock)
        val sId = (sEngine.beginSetup(PERF_TREE, "S", "S", "primary:S") as BeginSetupResult.Started).folderId
        assertTrue(
            sEngine.setKinds(
                sId,
                FolderKinds(notes = false, documents = true, transcripts = false, screenshots = false, photos = false, other = false),
            ),
        )
        assertEquals(ConfirmResult.Ok, sEngine.confirmFolder(sId, FolderSpan.ALL))
        assertEquals(1, sEngine.folderById(sId)!!.pending.size)
        assertEquals(FileKind.DOCUMENT, sEngine.folderById(sId)!!.pending.single().kind)
        assertEquals(1L, sEngine.folderById(sId)!!.backfillTotal)
        // Edit report.md to short text -> scanOne classifies as NOTE (notes=false -> IGNORE) -> removes stranded event & clears backfillTotal!
        sClock.advanceMs(30_000L)
        sFs.putText(PERF_TREE, "report.md", "short note", sClock.nowMs() - 5_000L, docId = "doc-report")
        assertTrue(sEngine.scanAll())
        val afterStrand = FolderEngine(strandedLedger, sFs, sClock).folderById(sId)!!
        assertTrue(afterStrand.pending.isEmpty(), "stranded backfill content event must be removed and persisted")
        assertEquals(0L, afterStrand.backfillTotal, "endImportIfDone() must clear backfillTotal durably")
        assertEquals(0L, afterStrand.files["report.md"]?.modifiedMs, "stranded tracking reset must persist modifiedMs=0")
    }

    @Test
    fun sidecarLifecycleHandlesCorruptSidecarResetFailuresAndStateTransitions() {
        val t0 = 1_795_689_600_000L
        val clock = PerfClock(t0)
        val fs = PerfFs()
        val ledgerFile = perfLedgerFile()
        val checkedFile = FolderLedgerStore.checkedFile(ledgerFile)

        fs.putText(PERF_TREE, "doc.md", "hello", t0 - 60_000L)
        fs.putText(PERF_TREE, "doc2.md", "world", t0 - 60_000L)
        val engine = FolderEngine(ledgerFile, fs, clock)
        val id = (engine.beginSetup(PERF_TREE, "Perf", "Perf", "primary:PerfFolder") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        drainAll(engine)

        // Idle scan creates sidecar
        clock.advanceMs(30_000L)
        assertFalse(engine.scanAll())
        assertTrue(checkedFile.exists())

        // Corrupt sidecar never breaks load
        checkedFile.writeText("{corrupt json")
        val afterCorrupt = FolderEngine(ledgerFile, fs, clock)
        assertTrue(afterCorrupt.isListUsable)
        assertEquals(t0, afterCorrupt.folderById(id)!!.lastCheckedMs)

        // Sidecar write failure never sets isListUnsaved or owesLook
        val sidecarBlocker = blockSaves(checkedFile)
        try {
            clock.advanceMs(30_000L)
            assertFalse(afterCorrupt.scanAll())
            assertFalse(afterCorrupt.isListUnsaved)
            assertFalse(afterCorrupt.owesLook)
        } finally {
            unblockSaves(sidecarBlocker)
        }

        // Write a real sidecar, then verify non-vacuous isListUnsaved == true suppresses sidecar writes while PAUSED
        clock.advanceMs(30_000L)
        assertFalse(afterCorrupt.scanAll())
        assertTrue(checkedFile.exists())
        checkedFile.delete()
        val ledgerBlocker = blockSaves(ledgerFile)
        try {
            assertTrue(afterCorrupt.pauseFolder(id)) // keeps folder in PAUSED so scanOne still runs!
            assertEquals(FolderMode.PAUSED, afterCorrupt.folderById(id)!!.mode)
            assertTrue(afterCorrupt.isListUnsaved)
            clock.advanceMs(30_000L)
            assertFalse(afterCorrupt.scanAll()) // scanOne runs and returns HEARTBEAT_ONLY!
            assertFalse(checkedFile.exists(), "sidecar MUST NOT be written while isListUnsaved == true")
        } finally {
            unblockSaves(ledgerBlocker)
        }
        afterCorrupt.settleWhatIsOwed()
        assertTrue(afterCorrupt.resumeFolder(id))

        // regrantAccess(movedTree): resets inventory.through to null while mode==ON && lastCheckedMs!=null;
        // stale sidecar MUST NOT resurrect inventory.through!
        fs.putText(PERF_TREE_MOVED, "doc.md", "hello", t0 - 60_000L)
        fs.putText(PERF_TREE_MOVED, "doc2.md", "world", t0 - 60_000L)
        assertTrue(afterCorrupt.regrantAccess(id, PERF_TREE_MOVED, "PerfMoved", "PerfMoved", "primary:PerfFolderMoved"))
        assertFalse(checkedFile.exists())
        checkedFile.writeText("""{"v":1,"folders":{"$id":{"last_checked_ms":${t0 + 999_000L},"through":${t0 + 999_000L}}}}""")
        val reloadMoved = FolderEngine(ledgerFile, fs, clock)
        assertNull(reloadMoved.folderById(id)!!.inventory.through, "stale sidecar must never resurrect null inventory.through after regrantAccess(movedTree)")
        checkedFile.delete()

        // turnOffFolder deletes sidecar; stale sidecar for OFF folder is ignored while persisted lastCheckedMs stands
        clock.advanceMs(30_000L)
        assertTrue(reloadMoved.scanAll()) // first complete walk on moved tree sets inventory.through
        clock.advanceMs(30_000L)
        assertFalse(reloadMoved.scanAll()) // creates sidecar at clock.nowMs()
        assertTrue(checkedFile.exists())
        val expectedBeforeOff = clock.nowMs()
        assertTrue(reloadMoved.turnOffFolder(id))
        assertFalse(checkedFile.exists())
        checkedFile.writeText("""{"v":1,"folders":{"$id":{"last_checked_ms":${t0 + 999_000L},"through":${t0 + 999_000L}}}}""")
        val reloadOff = FolderEngine(ledgerFile, fs, clock)
        assertNull(reloadOff.folderById(id)!!.inventory.through)
        assertEquals(expectedBeforeOff, reloadOff.folderById(id)!!.lastCheckedMs)

        // Healthy-ledger restartSetup() deletes sidecar and resets inventory/mode to SETTING_UP
        assertTrue(reloadOff.turnOnFolder(id))
        assertEquals(ConfirmResult.Ok, reloadOff.confirmFolder(id, FolderSpan.ALL))
        clock.advanceMs(30_000L)
        assertFalse(reloadOff.scanAll())
        assertTrue(checkedFile.exists())
        assertTrue(reloadOff.restartSetup())
        assertFalse(checkedFile.exists(), "healthy restartSetup must delete sidecar via save()")
        assertEquals(FolderMode.SETTING_UP, FolderEngine(ledgerFile, fs, clock).folderById(id)!!.mode)

        // removeFolder() + re-add never inherits stale sidecar timestamps
        val removedUri = reloadOff.removeFolder(id)
        assertEquals(PERF_TREE_MOVED, removedUri)
        checkedFile.writeText("""{"v":1,"folders":{"$id":{"last_checked_ms":${t0 + 999_000L},"through":${t0 + 999_000L}}}}""")
        val readdedId = (reloadOff.beginSetup(PERF_TREE_MOVED, "PerfMoved", "PerfMoved", "primary:PerfFolderMoved") as BeginSetupResult.Started).folderId
        val reloadReadded = FolderEngine(ledgerFile, fs, clock)
        assertNull(reloadReadded.folderById(readdedId)!!.lastCheckedMs)
        assertNull(reloadReadded.folderById(readdedId)!!.inventory.through)

        // startNewList() deletes sidecar on corrupt-ledger recovery
        checkedFile.writeText("""{"v":1,"folders":{"$readdedId":{"last_checked_ms":${t0 + 999_000L},"through":${t0 + 999_000L}}}}""")
        ledgerFile.writeText("not-json-at-all")
        val corruptEngine = FolderEngine(ledgerFile, fs, clock)
        assertFalse(corruptEngine.isListUsable)
        assertTrue(corruptEngine.restartSetup())
        assertFalse(checkedFile.exists(), "startNewList must delete stale checked sidecar")
    }

    @Test
    fun rustKotlinSiblingDependentImmediateDirsMatchTwoDirectionallyAndPathInPrefixMatchesAsciiLower() {
        // Locate vendor/solstone-folder-eligibility/src/software_packages.rs relative to repo root
        var dir: File? = File(".").absoluteFile
        var rustFile: File? = null
        while (dir != null) {
            val candidate = File(dir, "vendor/solstone-folder-eligibility/src/software_packages.rs")
            if (candidate.isFile) {
                rustFile = candidate
                break
            }
            dir = dir.parentFile
        }
        val sourceFile = requireNotNull(rustFile) {
            "Could not locate vendor/solstone-folder-eligibility/src/software_packages.rs from ${File(".").absolutePath}"
        }
        val text = sourceFile.readText()
        val fnStart = text.indexOf("fn match_tier1(")
        assertTrue(fnStart >= 0, "fn match_tier1 not found")
        val matchStart = text.indexOf("match dir_name_lower {", fnStart)
        assertTrue(matchStart > fnStart, "match dir_name_lower not found in match_tier1")
        val fnEnd = text.indexOf("pub fn classify_immediate_dir(", matchStart)
        assertTrue(fnEnd > matchStart, "classify_immediate_dir not found after match_tier1")

        val preamble = text.substring(fnStart, matchStart)
        val sigEnd = preamble.indexOf(") -> Option<bool> {")
        assertTrue(sigEnd > 0)
        val preMatchBody = preamble.substring(sigEnd)
        assertFalse(
            preMatchBody.contains("sibling_dirs") || preMatchBody.contains("sibling_files"),
            "match_tier1 now reads siblings BEFORE match dir_name_lower — update SoftwarePackages.SIBLING_DEPENDENT_IMMEDIATE_DIRS!",
        )

        val matchOpenBrace = matchStart + "match dir_name_lower {".length - 1
        var matchDepth = 0
        var matchCloseBrace = matchOpenBrace
        while (matchCloseBrace < fnEnd) {
            when (text[matchCloseBrace]) {
                '{' -> matchDepth++
                '}' -> {
                    matchDepth--
                    if (matchDepth == 0) break
                }
            }
            matchCloseBrace++
        }
        assertEquals(0, matchDepth, "unbalanced braces in match dir_name_lower")
        val postMatchBody = text.substring(matchCloseBrace + 1, fnEnd)
        assertFalse(
            postMatchBody.contains("sibling_dirs") || postMatchBody.contains("sibling_files"),
            "match_tier1 reads siblings AFTER match dir_name_lower!",
        )

        val matchBody = text.substring(matchOpenBrace + 1, matchCloseBrace)
        val parsedSiblingNames = LinkedHashSet<String>()
        var i = 0
        while (i < matchBody.length) {
            val arrow = matchBody.indexOf("=>", i)
            if (arrow < 0) break
            val header = matchBody.substring(i, arrow)
            // Fail closed on match guards referencing siblings
            assertFalse(
                header.contains("sibling_dirs") || header.contains("sibling_files"),
                "match arm header/guard references siblings — parser must be updated: $header",
            )
            val openBrace = matchBody.indexOf('{', arrow)
            assertTrue(openBrace > arrow, "expected braced arm after => near: $header")
            // Fail closed on brace-less arms: only whitespace permitted between => and {
            val between = matchBody.substring(arrow + 2, openBrace)
            assertTrue(between.isBlank(), "unexpected non-whitespace between => and { (brace-less arm?): $between")

            var depth = 0
            var closeBrace = openBrace
            while (closeBrace < matchBody.length) {
                when (matchBody[closeBrace]) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) break
                    }
                }
                closeBrace++
            }
            assertEquals(0, depth, "unbalanced arm braces near: $header")
            val armBody = matchBody.substring(openBrace + 1, closeBrace)
            if (armBody.contains("sibling_dirs") || armBody.contains("sibling_files")) {
                val namesInArm = Regex("\"([^\"]+)\"").findAll(header).map { it.groupValues[1] }.toList()
                // Fail closed on wildcard `_ => { ... }` arm reading siblings
                assertTrue(
                    namesInArm.isNotEmpty(),
                    "arm referencing siblings had zero quoted string literals (wildcard arm?): $header",
                )
                parsedSiblingNames.addAll(namesInArm)
            }
            i = closeBrace + 1
        }

        assertEquals(
            parsedSiblingNames,
            SoftwarePackages.SIBLING_DEPENDENT_IMMEDIATE_DIRS,
            "Kotlin SIBLING_DEPENDENT_IMMEDIATE_DIRS drifted from Rust match_tier1!",
        )

        for (name in parsedSiblingNames) {
            assertTrue(SoftwarePackages.needsSiblingsForImmediateDir(name))
            assertTrue(SoftwarePackages.needsSiblingsForImmediateDir(name.uppercase()))
        }
        for (nonSibling in listOf("deriveddata", "DerivedData", "node_modules", "docs", "photos", "", "build2")) {
            assertFalse(SoftwarePackages.needsSiblingsForImmediateDir(nonSibling), "unexpected match for '$nonSibling'")
        }

        // pathInPrefix parity including boundary and Unicode fold traps (must match asciiLower, NOT Kotlin ignoreCase!)
        val cases = listOf(
            "a/b" to "",
            "node_modules" to "node_modules",
            "NODE_MODULES/pkg/a.js" to "node_modules",
            "node_modules_2/a.js" to "node_modules",
            "node_module" to "node_modules",
            "İ/a.txt" to "i",
            "ı/a.txt" to "I",
            "Ä/a.txt" to "ä",
            "Ä/a.txt" to "Ä",
            "Foo/Bar/Baz.md" to "foo/bar",
            "Foo/BarBaz/x.md" to "foo/bar",
        )
        for ((rel, prefix) in cases) {
            val expected = if (prefix.isEmpty()) false else {
                val r = SoftwarePackages.asciiLower(rel)
                val p = SoftwarePackages.asciiLower(prefix)
                r == p || (r.length > p.length && r.startsWith(p) && r[p.length] == '/')
            }
            assertEquals(expected, SoftwarePackages.pathInPrefix(rel, prefix), "mismatch for rel='$rel' prefix='$prefix'")
        }
    }

    @Test
    fun confirmFolderBackfillAndBulkDeletionPreserveExactEventsAndOrderAtScale() {
        val t0 = 1_795_689_600_000L
        val clock = PerfClock(t0)
        val fs = PerfFs()
        val ledgerFile = perfLedgerFile()

        // 2,000 files + duplicate relPath in walk + pre-existing unrelated pending + pre-existing plain RENAMED
        val fileCount = 2_000
        for (i in 0 until fileCount) {
            val path = "dir${i / 100}/file_${i.toString().padStart(4, '0')}.md"
            fs.putText(PERF_TREE, path, "note $i", t0 - 60_000L - i * 10L)
        }
        fs.duplicateEntries = listOf(
            PerfFs.Entry(
                relPath = "dir0/file_0000.md",
                documentId = "doc:dir0/file_0000.md",
                bytes = "note 0".toByteArray(Charsets.UTF_8),
                modifiedMs = t0 - 60_000L,
            ),
        )

        val setupEngine = FolderEngine(ledgerFile, fs, clock)
        val id = (setupEngine.beginSetup(PERF_TREE, "Scale", "Scale", "primary:Scale") as BeginSetupResult.Started).folderId
        // Inject pre-existing unrelated pending event AND plain METADATA_ONLY RENAMED at dir0/file_0001.md
        // (simulating returning folder after restartSetup) before confirmFolder!
        val setupRec = setupEngine.folderById(id)!!
        val stamp = clock.stampAt(t0 - 120_000L)
        val unrelatedPending = PendingEvent(
            id = "retained-unrelated",
            relPath = "retained/unrelated.md",
            documentId = "doc:retained",
            verb = ActivityVerb.REMOVED,
            kind = FileKind.NOTE,
            delivery = DeliveryMode.METADATA_ONLY,
            eventMs = stamp.epochMs,
            observedMs = t0,
            offsetSeconds = stamp.offsetSeconds,
            window = stamp.window(),
            windowEndMs = stamp.windowEndMs(),
            metadata = PlatformMetadata(5L, stamp.epochMs, extension = "md"),
        )
        val plainRenameAtFile1 = PendingEvent(
            id = "plain-rename-file1",
            relPath = "dir0/file_0001.md",
            previousPath = "dir0/old_0001.md",
            documentId = "doc:dir0/file_0001.md",
            verb = ActivityVerb.RENAMED,
            kind = FileKind.NOTE,
            delivery = DeliveryMode.METADATA_ONLY,
            eventMs = stamp.epochMs,
            observedMs = t0,
            offsetSeconds = stamp.offsetSeconds,
            window = stamp.window(),
            windowEndMs = stamp.windowEndMs(),
            metadata = PlatformMetadata(6L, stamp.epochMs, extension = "md"),
        )
        setupRec.pending.add(unrelatedPending)
        setupRec.pending.add(plainRenameAtFile1)
        FolderLedgerStore.save(ledgerFile, listOf(setupRec))

        val engine = FolderEngine(ledgerFile, fs, clock)
        val confirmStartNs = System.nanoTime()
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        val confirmMs = (System.nanoTime() - confirmStartNs) / 1_000_000L

        fs.duplicateEntries = emptyList()
        val confirmed = requireNotNull(engine.folderById(id))
        // Unrelated event retained; plain RENAMED at file_0001.md replaced by ADDED; duplicate file_0000.md moved to end!
        assertEquals(fileCount + 1, confirmed.pending.size)
        assertEquals("retained-unrelated", confirmed.pending.first().id)
        assertFalse(confirmed.pending.any { it.id == "plain-rename-file1" })
        assertEquals("dir0/file_0001.md", confirmed.pending[1].relPath)
        assertEquals(ActivityVerb.ADDED, confirmed.pending[1].verb)
        assertEquals("dir0/file_0000.md", confirmed.pending.last().relPath)

        // Reload and deliver all pending events
        val reloaded = FolderEngine(ledgerFile, fs, clock)
        assertEquals(fileCount + 1, reloaded.folderById(id)!!.pending.size)
        drainAll(reloaded)
        assertTrue(reloaded.folderById(id)!!.pending.isEmpty())

        // Exercise BOTH hasOther branches on renamed notes interacting on knownAs in one bulk deletion scan:
        // - file_0000.md renamed to file_0000_moved.md AND a NEW delivered file occupies dir0/file_0000.md with NO pending events -> hasOther == true -> NO REMOVED for dir0/file_0000.md!
        // - file_0001.md renamed to file_0001_moved.md AND a NEW delivered file occupies dir0/file_0001.md WITH a pending event at dir0/file_0001.md -> hasOther == false -> REMOVED emitted for dir0/file_0001.md!
        // - file_0002.md renamed to file_0002_moved.md (original name empty) -> hasOther == false -> REMOVED emitted for dir0/file_0002.md!
        clock.advanceMs(30_000L)
        fs.rename(PERF_TREE, "dir0/file_0000.md", "dir0/file_0000_moved.md", keepDocId = true)
        fs.rename(PERF_TREE, "dir0/file_0001.md", "dir0/file_0001_moved.md", keepDocId = true)
        fs.rename(PERF_TREE, "dir0/file_0002.md", "dir0/file_0002_moved.md", keepDocId = true)
        assertTrue(reloaded.scanAll())

        // Put new files at dir0/file_0000.md and dir0/file_0001.md and mark them delivered on disk while keeping the waiting RENAMED events!
        clock.advanceMs(30_000L)
        fs.putText(PERF_TREE, "dir0/file_0000.md", "replacement 0", clock.nowMs() - 5_000L, docId = "doc:rep0")
        fs.putText(PERF_TREE, "dir0/file_0001.md", "replacement 1", clock.nowMs() - 5_000L, docId = "doc:rep1")
        assertTrue(reloaded.scanAll())
        // Mark both replacements delivered in ledger, keep pending event ONLY on dir0/file_0001.md (remove pending for dir0/file_0000.md)
        val preDelRec = reloaded.folderById(id)!!
        preDelRec.files["dir0/file_0000.md"] = preDelRec.files["dir0/file_0000.md"]!!.copy(deliveredToJournal = true)
        preDelRec.files["dir0/file_0001.md"] = preDelRec.files["dir0/file_0001.md"]!!.copy(deliveredToJournal = true)
        preDelRec.pending.removeAll { it.relPath == "dir0/file_0000.md" }
        FolderLedgerStore.save(ledgerFile, listOf(preDelRec))
        val delEngine = FolderEngine(ledgerFile, fs, clock)
        assertTrue(delEngine.folderById(id)!!.pending.any { it.relPath == "dir0/file_0001.md" && it.verb == ActivityVerb.ADDED })
        assertFalse(delEngine.folderById(id)!!.pending.any { it.relPath == "dir0/file_0000.md" })

        // Now bulk-delete 500 files: the 3 moved notes + 497 other delivered files (indices 3..499)
        clock.advanceMs(30_000L)
        fs.remove(PERF_TREE, "dir0/file_0000_moved.md")
        fs.remove(PERF_TREE, "dir0/file_0001_moved.md")
        fs.remove(PERF_TREE, "dir0/file_0002_moved.md")
        for (i in 3 until 500) {
            val path = "dir${i / 100}/file_${i.toString().padStart(4, '0')}.md"
            fs.remove(PERF_TREE, path)
        }
        val deleteStartNs = System.nanoTime()
        assertTrue(delEngine.scanAll())
        val deleteMs = (System.nanoTime() - deleteStartNs) / 1_000_000L

        val afterDelete = requireNotNull(delEngine.folderById(id))
        // dir0/file_0000.md had delivered replacement with 0 pending -> hasOther == true -> NO REMOVED!
        assertFalse(
            afterDelete.pending.any { it.relPath == "dir0/file_0000.md" && it.verb == ActivityVerb.REMOVED },
            "occupied delivered knownAs with 0 pending must suppress REMOVED (hasOther == true)",
        )
        // dir0/file_0001.md had delivered replacement WITH pending event -> hasOther == false -> REMOVED emitted!
        assertTrue(
            afterDelete.pending.any { it.relPath == "dir0/file_0001.md" && it.verb == ActivityVerb.REMOVED },
            "occupied delivered knownAs WITH pending event must emit REMOVED (hasOther == false)",
        )
        // dir0/file_0002.md had no replacement -> REMOVED emitted targeting knownAs!
        assertTrue(afterDelete.pending.any { it.relPath == "dir0/file_0002.md" && it.verb == ActivityVerb.REMOVED })
        assertFalse(afterDelete.pending.any { it.relPath.endsWith("_moved.md") })
        // Total REMOVED events: 500 - 1 (suppressed file_0000.md) = 499!
        assertEquals(499, afterDelete.pending.count { it.verb == ActivityVerb.REMOVED })
        assertTrue(confirmMs < 30_000L, "2,000-file backfill took ${confirmMs}ms")
        assertTrue(deleteMs < 30_000L, "500-file bulk delete took ${deleteMs}ms")
    }
}
