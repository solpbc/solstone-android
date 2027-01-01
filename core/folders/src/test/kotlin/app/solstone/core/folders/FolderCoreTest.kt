// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class TestClock(private var nowMs: Long, private val offsetS: Int = 0) : FolderClock {
    override fun nowMs(): Long = nowMs
    override fun offsetSecondsAt(epochMs: Long): Int = offsetS
    fun advanceMs(delta: Long) {
        nowMs += delta
    }
}

private class FakeFolderFs(
    private val screenshotCache: FolderScreenshotCache? = null,
) : FolderFileSystem {
    data class Entry(
        val relPath: String,
        val documentId: String?,
        val bytes: ByteArray,
        val modifiedMs: Long,
        val isScreenshot: Boolean = false,
        val originUrl: String? = null,
    )

    val trees = LinkedHashMap<String, MutableMap<String, Entry>>()
    val walkOverrides = LinkedHashMap<String, WalkOutcome>()
    var statFailures = 0
    var readFailures = 0
    val reads = mutableListOf<String>()
    var hashes = 0
    var unreadableCount: Long = 0L
    var deferredPartials: Long = 0L
    var walkComplete: Boolean = true

    /** Files that are listed without a size or time. */
    var unread = emptySet<String>()

    /** Files another app has open just now. */
    var inUse = emptySet<String>()

    /** Files the app isn't allowed to read. */
    var refused = emptySet<String>()
    var screenshotProbeCount: Int = 0
    val screenshotProbedPaths = ArrayList<String>()
    val failScreenshotPaths = HashSet<String>()

    fun resetScreenshotProbes() {
        screenshotProbeCount = 0
        screenshotProbedPaths.clear()
    }

    fun put(
        treeUri: String,
        relPath: String,
        bytes: ByteArray,
        modifiedMs: Long,
        docId: String? = "doc:$relPath",
        isScreenshot: Boolean = false,
        originUrl: String? = null,
    ) {
        trees.getOrPut(treeUri) { LinkedHashMap() }[relPath] =
            Entry(relPath, docId, bytes, modifiedMs, isScreenshot, originUrl)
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

    /** The app finds a file by its document id, whatever name it has now. */
    fun find(treeUri: String, documentId: String?, relPath: String): Entry? {
        val entries = trees[treeUri] ?: return null
        val named = entries[relPath]
        if (documentId == null || named?.documentId == documentId) return named
        return entries.values.firstOrNull { it.documentId == documentId }
    }

    override fun walk(treeUri: String): WalkOutcome {
        walkOverrides[treeUri]?.let { return it }
        val entries = trees[treeUri]?.values.orEmpty()
        val files = entries.mapNotNull { e ->
            val name = e.relPath.substringAfterLast('/')
            if (isJunkEntry(name) || isPartialDownload(name) || e.relPath in unread) return@mapNotNull null
            WalkedFile(
                relPath = e.relPath,
                documentId = e.documentId,
                sizeBytes = e.bytes.size.toLong(),
                modifiedMs = e.modifiedMs,
                metadata = PlatformMetadata(
                    sizeBytes = e.bytes.size.toLong(),
                    modifiedMs = e.modifiedMs,
                    extension = extensionLower(e.relPath),
                    originUrl = e.originUrl,
                ),
            )
        }
        if (walkComplete && screenshotCache != null) {
            val liveIds = files.mapNotNullTo(HashSet(files.size)) { it.documentId }
            if (screenshotCache.retainForTree(treeUri, liveIds)) {
                screenshotCache.flush()
            }
        }
        return WalkOutcome.Ok(
            files = files,
            unreadable = unreadableCount,
            deferredPartials = deferredPartials,
            complete = walkComplete && unread.isEmpty(),
            unreadTimes = unread.associateWith { null },
        )
    }

    override fun isScreenshot(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sizeBytes: Long,
        modifiedMs: Long,
    ): Boolean? {
        if (documentId != null && screenshotCache != null) {
            screenshotCache.lookup(treeUri, documentId, sizeBytes, modifiedMs)?.let { return it }
        }
        screenshotProbeCount++
        screenshotProbedPaths.add(relPath)
        if (relPath in failScreenshotPaths) return null
        val verdict = trees[treeUri]?.get(relPath)?.isScreenshot ?: false
        if (documentId != null && screenshotCache != null) {
            screenshotCache.put(treeUri, documentId, sizeBytes, modifiedMs, verdict)
        }
        return verdict
    }

    override fun flushScreenshotCache() {
        screenshotCache?.flush()
    }

    override fun readBytes(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): ByteArray? {
        reads.add(relPath)
        if (readFailures > 0) {
            readFailures--
            return null
        }
        val entry = find(treeUri, documentId, relPath) ?: return null
        if (relPath in inUse + refused || entry.bytes.size.toLong() > maxBytes) return null
        return entry.bytes
    }

    override fun sha256Hex(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): String? =
        find(treeUri, documentId, relPath)?.bytes?.takeIf { it.size <= maxBytes && relPath !in inUse + refused }?.let {
            hashes++
            sha256Hex(it)
        }

    override fun isReadRefused(treeUri: String, documentId: String?, relPath: String): Boolean = relPath in refused

    override fun stat(treeUri: String, documentId: String?, relPath: String): PlatformMetadata? {
        if (statFailures > 0) {
            statFailures--
            return null
        }
        val e = find(treeUri, documentId, relPath) ?: return null
        return PlatformMetadata(
            sizeBytes = e.bytes.size.toLong(),
            modifiedMs = e.modifiedMs,
            extension = extensionLower(e.relPath),
            originUrl = e.originUrl,
        )
    }

    /** Android's own storage can't tell a file that is gone from one it can't read. */
    var goneIsUnknown = false
    var excluded = setOf<String>()
    override fun checkExists(treeUri: String, documentId: String?, relPath: String): FileExistence {
        if (relPath in excluded) return FileExistence.Excluded
        if (walkOverrides[treeUri] != null) return FileExistence.Unknown
        return when {
            find(treeUri, documentId, relPath) != null -> FileExistence.Present
            goneIsUnknown -> FileExistence.Unknown
            else -> FileExistence.Missing
        }
    }
}

private fun tempLedger(): File = File.createTempFile("folder-ledger-", ".json").apply {
    delete()
    deleteOnExit()
}

class FolderCoreTest {
    @Test
    fun aWaitingArrivalFollowsTheFileAndTheReceiptFollowsTheBytes() {
        val f = NoteFolder("one")
        val old = f.clock.nowMs() - 864_000_000L
        f.write("copy.md", "a note", old)
        f.write("copy.pdf", "%PDF-1.4 first", old)
        f.look()
        val first = f.clock.nowMs()
        val before = f.engine.folderById(f.id)!!.pending.single { it.relPath == "copy.pdf" }
        f.rename("copy.md", "moved.md")
        f.save("copy.pdf", "%PDF-1.4 second", old + 5000L)
        val pending = f.engine.folderById(f.id)!!.pending
        for (name in listOf("moved.md", "copy.pdf")) {
            val event = pending.single { it.relPath == name }
            assertEquals(false, event.alreadyThere)
            assertEquals(first, event.eventMs)
            if (name == "copy.pdf") assertTrue(event.id != before.id)
        }
    }

    @Test
    fun anEmptyConfirmationSurvivesRestartAndRestoredAccess() {
        val fs = FakeFolderFs()
        val clock = TestClock(1_795_689_610_000L)
        val ledger = tempLedger()
        val tree = "content://tree/primary:Notes"
        val initial = FolderEngine(ledger, fs, clock)
        val id = (initial.beginSetup(tree, "Notes", "Notes", "primary:Notes") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, initial.confirmFolder(id, FolderSpan.ALL))
        val engine = FolderEngine(ledger, fs, clock)
        fs.put(tree, "copy.md", "copy".toByteArray(), clock.nowMs() - 864_000_000L)
        assertTrue(engine.regrantAccess(id, tree))
        clock.advanceMs(310_000L)
        engine.scanAll()
        val event = engine.folderById(id)!!.pending.single()
        assertEquals(false, event.alreadyThere)
        assertEquals(clock.nowMs(), event.eventMs)
    }

    @Test
    fun onlyFilesAbsentAtAnEarlierLookArrived() {
        val f = NoteFolder("one")
        val old = f.clock.nowMs() - 864_000_000L
        f.remove("a.md")
        f.ledger.writeText(
            """{"v":1,"folders":[{"id":"${f.id}","tree_uri":"content://tree/primary:Notes","name":"Notes","mode":"on","last_checked_ms":1795689610000}]}""",
        )
        f.reopen()
        f.save("unknown.bin", "unknown", old)
        val unknown = f.next()
        assertEquals(old, unknown.events.single().eventMs)
        assertFalse(f.prepare(unknown).activityBytes.decodeToString().contains("already_there"))
        f.delivered(unknown)

        f.engine.setKinds(f.id, FolderKinds(other = false))
        f.save("skipped.bin", "skipped", old)
        f.reopen()
        f.engine.setKinds(f.id, FolderKinds())
        f.write("copy.bin", "copy", old)
        f.clock.advanceMs(10_000L)
        val fresh = f.clock.nowMs()
        f.write("fresh.md", "fresh", fresh)
        f.clock.advanceMs(86_400_000L)
        f.look()
        val seen = f.clock.nowMs()
        f.nextWindow()
        for ((path, ms) in listOf("copy.bin" to seen, "fresh.md" to fresh, "skipped.bin" to old)) {
            val segment = f.next()
            val event = segment.events.single()
            assertEquals(path, event.relPath)
            assertEquals(ms, event.eventMs)
            val line = parseJson(f.prepare(segment).activityBytes.decodeToString().trim()) as Map<*, *>
            assertEquals(path == "skipped.bin", line["already_there"])
            assertEquals(FolderStamp(ms, 0).window(), segment.window)
            assertEquals(FolderStamp(ms, 0).rfc3339(), line["at"])
            assertEquals(FolderStamp(seen, 0).rfc3339(), line["observed_at"])
            assertEquals(FolderStamp(if (path == "fresh.md") fresh else old, 0).rfc3339(), line["modified_at"])
            f.delivered(segment)
        }
    }

    @Test
    fun partialsAndJunkAreFilteredDeterministically() {
        assertTrue(isPartialDownload("archive.tar.xz.part"))
        assertTrue(isPartialDownload("app.apk.crdownload"))
        assertTrue(isPartialDownload("video.mp4.download"))
        assertTrue(isPartialDownload("draft.tmp"))
        assertFalse(isPartialDownload("report.pdf"))

        assertTrue(isJunkEntry(".DS_Store"))
        assertTrue(isJunkEntry(".git"))
        assertTrue(isJunkEntry("Thumbs.db"))
        assertTrue(isJunkEntry("~\$contract.docx"))
        assertTrue(isJunkEntry("notes.md~"))
        assertFalse(isJunkEntry("todo.md"))
    }

    @Test
    fun sortingTableRoutesEveryKindAndRespectsLimitsAndSwitches() {
        val supported = SupportedList()
        val allOn = FolderKinds()

        assertEquals(
            FileKind.NOTE to DeliveryMode.CONTENT,
            classifyFile("md", 120L, false, "short note".toByteArray(), allOn, supported),
        )
        assertEquals(
            FileKind.DOCUMENT to DeliveryMode.CONTENT,
            classifyFile("pdf", 400_000L, false, null, allOn, supported),
        )
        assertEquals(
            FileKind.TRANSCRIPT to DeliveryMode.CONTENT,
            classifyFile("vtt", 8_000L, false, null, allOn, supported),
        )
        assertEquals(
            FileKind.SCREENSHOT to DeliveryMode.CONTENT,
            classifyFile("png", 50_000L, true, null, allOn, supported),
        )
        assertEquals(
            FileKind.PHOTO to DeliveryMode.CONTENT,
            classifyFile("png", 50_000L, false, null, allOn, supported),
        )
        assertEquals(
            FileKind.PHOTO to DeliveryMode.CONTENT,
            classifyFile("heic", 50_000L, false, null, allOn, supported),
        )
        // Unsupported / Office / binary -> metadata only when `other` is on.
        assertEquals(
            FileKind.OTHER to DeliveryMode.METADATA_ONLY,
            classifyFile("docx", 50_000L, false, null, allOn, supported),
        )
        assertEquals(
            FileKind.OTHER to DeliveryMode.METADATA_ONLY,
            classifyFile("apk", 58_000_000L, false, null, allOn, supported),
        )
        // Over 64 MiB -> metadata only even for supported document.
        assertEquals(
            FileKind.DOCUMENT to DeliveryMode.METADATA_ONLY,
            classifyFile("pdf", supported.maxContentBytes + 1L, false, null, allOn, supported),
        )
        // Disabled documents with `other` on falls back to metadata only.
        assertEquals(FileKind.DOCUMENT to DeliveryMode.METADATA_ONLY,
            classifyFile("pdf", supported.maxContentBytes + 1L, false, null, allOn.copy(other = false), supported))
        val noDocs = allOn.copy(documents = false)
        assertEquals(
            FileKind.DOCUMENT to DeliveryMode.METADATA_ONLY,
            classifyFile("pdf", 10_000L, false, null, noDocs, supported),
        )
        // Disabled both documents and `other` ignores PDFs completely.
        val noDocsOrOther = noDocs.copy(other = false)
        assertEquals(
            FileKind.DOCUMENT to DeliveryMode.IGNORE,
            classifyFile("pdf", 10_000L, false, null, noDocsOrOther, supported),
        )
    }

    @Test
    fun structuredAndLongMarkdownPromoteToDocument() {
        val supported = SupportedList()
        val structured = buildString {
            append("# Chapter One\n\n## Section A\n\n")
            repeat(1_500) { append("prose ") }
        }
        assertEquals(FileKind.DOCUMENT, classifyTextFile(structured.toByteArray(), supported))

        val longProse = buildString { repeat(5_000) { append("word ") } }
        assertEquals(FileKind.DOCUMENT, classifyTextFile(longProse.toByteArray(), supported))

        val shortNote = "# Todo\n\n- check dates\n- send build\n".toByteArray()
        assertEquals(FileKind.NOTE, classifyTextFile(shortNote, supported))
    }

    @Test
    fun overlapDetectsObsidianScreenshotsParentChildAndDuplicate() {
        val vault = FolderIdentity("obs", "content://tree/primary:Vault", "primary:Vault", "field notes")
        val shots = FolderIdentity("shots", "content://tree/primary:Pictures/Screenshots", "primary:Pictures/Screenshots", "Screenshots")
        val existing = listOf(FolderIdentity("f1", "content://tree/primary:Downloads", "primary:Downloads", "Downloads"))

        assertEquals(
            OverlapOutcome.Overlap(OverlapTarget.Obsidian("field notes")),
            detectOverlap("content://tree/primary:Vault/notes", "primary:Vault/notes", vault, shots, existing),
        )
        assertEquals(
            OverlapOutcome.Overlap(OverlapTarget.Screenshots("Screenshots")),
            detectOverlap("content://tree/primary:Pictures", "primary:Pictures", vault, shots, existing),
        )
        assertEquals(
            OverlapOutcome.AlreadyAdded("f1", "Downloads"),
            detectOverlap("content://tree/primary:Downloads", "primary:Downloads", vault, shots, existing),
        )
        assertEquals(
            OverlapOutcome.Overlap(OverlapTarget.Folder("f1", "Downloads")),
            detectOverlap("content://tree/primary:Downloads/work", "primary:Downloads/work", vault, shots, existing),
        )
    }

    @Test
    fun todayStartsAtMidnightBeforeTheOffsetChange() {
        val zone = java.time.ZoneId.of("America/Denver")
        for ((now, expected) in listOf(
            "2026-03-08T19:00:00Z" to "2026-03-08T07:00:00Z",
            "2026-11-01T19:00:00Z" to "2026-11-01T06:00:00Z",
        )) {
            assertEquals(java.time.Instant.parse(expected).toEpochMilli(),
                spanStartMs(FolderSpan.TODAY, java.time.Instant.parse(now).toEpochMilli(), zone))
        }
    }

    @Test
    fun previewSendsNothingBeforeConfirmAndFiveMinuteWindowsGroupFiles() {
        val tBase = 1_795_689_600_000L // 2026-11-26T10:40:00Z
        val clock = TestClock(tBase + 360_000L, 0) // 10:46:00Z
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Work"
        fs.put(tree, "todo.md", "# todo\n- check dates\n".toByteArray(), tBase + 120_000L)
        fs.put(tree, "contract.pdf", "%PDF-1.4 sample".toByteArray(), tBase + 180_000L)
        fs.put(tree, "installer.apk", "binary".toByteArray(), tBase + 240_000L)
        fs.put(tree, "unfinished.crdownload", "partial".toByteArray(), tBase + 250_000L)
        fs.put(tree, ".hidden", "hidden".toByteArray(), tBase + 255_000L)

        val engine = FolderEngine(tempLedger(), fs, clock)
        val started = engine.beginSetup(tree, "Work", "Work", "primary:Work") as BeginSetupResult.Started
        val (preview, estimateItems) = engine.previewFolderWithItems(started.folderId, FolderSpan.LAST_30_DAYS)!!
        assertEquals(3L, preview.totalItems)
        assertEquals(1L, preview.notes)
        assertEquals(1L, preview.documents)
        assertEquals(1L, preview.other)
        assertEquals(2L, preview.contentItems)
        assertEquals(1L, preview.metadataOnlyItems)
        assertEquals(3, estimateItems.size)
        // Zero uploads queued before confirm!
        assertNull(engine.nextDelivery(false))

        assertEquals(ConfirmResult.Ok, engine.confirmFolder(started.folderId, FolderSpan.LAST_30_DAYS))
        val delivery = engine.nextDelivery(false)!!
        assertEquals(3, delivery.events.size)
        assertEquals(2, delivery.contentFiles.size)
        assertEquals("20261126", delivery.window.day)
        assertEquals("104000_300", delivery.window.segment)
    }

    @Test
    fun noteEditsCoalesceAndRevertCancelsWhileDocumentWaitsOneHourForRevision() {
        val t0 = 1_795_689_600_000L // 10:40:00Z
        val clock = TestClock(t0 + 60_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Work"
        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        fs.put(tree, "todo.md", "line 1\nline 2\n".toByteArray(), t0 + 10_000L)
        fs.put(tree, "proposal.pdf", "%PDF-1.4 v1".toByteArray(), t0 + 20_000L)
        engine.scanAll()
        assertNull(engine.nextDelivery(false))

        // Close 10:40 window (10:45:05Z) and deliver first sight.
        clock.advanceMs(245_000L)
        val first = engine.nextDelivery(false)!!
        assertEquals(2, first.events.size)
        engine.recordOutcome(first, DeliveryOutcome.Delivered)

        // Edit note twice in 10:45-10:50 window, and save a new PDF revision.
        val tEdit1 = clock.nowMs()
        fs.put(tree, "todo.md", "line 1\nline 2\nline 3 temp\n".toByteArray(), tEdit1)
        fs.put(tree, "proposal.pdf", "%PDF-1.4 v2".toByteArray(), tEdit1)
        clock.advanceMs(10_000L)
        engine.scanAll()

        val tEdit2 = clock.nowMs()
        fs.put(tree, "todo.md", "line 1\nline 2\nline 3 final\n".toByteArray(), tEdit2)
        clock.advanceMs(10_000L)
        engine.scanAll()

        // Close 10:45 window (10:50:25Z): coalesced note edit ready; PDF 1h cool-down not elapsed.
        clock.advanceMs(300_000L)
        val noteSeg = engine.nextDelivery(false)!!
        assertEquals(1, noteSeg.events.size)
        assertEquals("todo.md", noteSeg.events[0].relPath)
        assertEquals(ActivityVerb.EDITED, noteSeg.events[0].verb)
        assertTrue(noteSeg.events[0].notePayload!!.contains("line 3 final"))
        assertFalse(noteSeg.events[0].notePayload!!.contains("line 3 temp"))
        engine.recordOutcome(noteSeg, DeliveryOutcome.Delivered)

        // Edit and revert within the next window -> cancelled cleanly!
        val tRev = clock.nowMs()
        fs.put(tree, "todo.md", "line 1\nline 2\nline 3 final\ntemp\n".toByteArray(), tRev)
        clock.advanceMs(5_000L)
        engine.scanAll()
        fs.put(tree, "todo.md", "line 1\nline 2\nline 3 final\n".toByteArray(), clock.nowMs())
        clock.advanceMs(5_000L)
        engine.scanAll()
        clock.advanceMs(300_000L)
        assertNull(engine.nextDelivery(false))

        // At +50 min after PDF save: still waiting on 1-hour cool-down.
        clock.advanceMs(40L * 60_000L)
        engine.scanAll()
        assertNull(engine.nextDelivery(false))

        // At +65 min after PDF save: 1-hour cool-down elapsed -> revision queued and delivered!
        clock.advanceMs(20L * 60_000L)
        engine.scanAll()
        val revSeg = engine.nextDelivery(false)!!
        assertEquals(1, revSeg.events.size)
        assertEquals("proposal.pdf", revSeg.events[0].relPath)
        assertEquals(ActivityVerb.REVISED, revSeg.events[0].verb)
        assertTrue(revSeg.events[0].isRevision)
        // A save back to the last acknowledged document cancels a waiting revision.
        fs.put(tree, "proposal.pdf", "%PDF-1.4 v1".toByteArray(), clock.nowMs())
        clock.advanceMs(5_000L)
        engine.scanAll()
        clock.advanceMs(61L * 60_000L)
        engine.scanAll()
        assertNull(engine.nextDelivery(false))
        fs.put(tree, "proposal.pdf", "%PDF-1.4 v3".toByteArray(), clock.nowMs())
        clock.advanceMs(5_000L)
        engine.scanAll()
        engine.restartSetup()
        assertNull(engine.nextDelivery(false))
        clock.advanceMs(60L * 60_000L)
        engine.scanAll()
        assertEquals(ActivityVerb.REVISED, engine.nextDelivery(false)!!.events.first().verb)

    }

    private inner class Overlap(
        val enabled: Boolean = false,
        initial: SupportedList = SupportedList(documentExtensions = setOf("tsv", "pdf")),
    ) {
        val clock = TestClock(1_795_689_600_000L)
        val tree = "content://tree/primary:Drop"
        val path = "chat.tsv"
        val transcript = " start\tend\ttext \n0\t1\tHi".toByteArray()
        val ordinary = "x".repeat(transcript.size).toByteArray()
        val fs = FakeFolderFs()
        val ledger = tempLedger()
        val docs = SupportedList(documentExtensions = setOf("tsv", "pdf"))
        val both = docs.copy(transcriptExtensions = setOf("tsv"))
        val engine = reopen().apply { updateSupported(initial) }
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId

        init {
            assertTrue(engine.setKinds(id, FolderKinds(transcripts = enabled, other = false)))
        }

        fun reopen() = FolderEngine(ledger, fs, clock)
        fun put(bytes: ByteArray, name: String = path, document: String = "doc:$name") =
            fs.put(tree, name, bytes, clock.nowMs() - 310_000L, document)

        fun queue(bytes: ByteArray) {
            put(bytes)
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
            assertEquals(sha256Hex(bytes), engine.nextDelivery(false)!!.contentFiles.single().contentHash)
        }
    }

    @Test
    fun missingProbeIsUnreadableWithoutHashOrBaseline() {
        for (fresh in listOf(true, false)) with(Overlap()) {
            engine.updateSupported(both)
            if (!fresh) engine.confirmFolder(id, FolderSpan.ALL)
            put(ordinary)
            fs.readFailures = 2
            val (summary, estimates) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
            assertEquals(1L, summary.unreadable)
            assertTrue(estimates.isEmpty())
            if (fresh) engine.confirmFolder(id, FolderSpan.ALL) else engine.scanAll()
            assertEquals(0, fs.hashes)
            assertTrue(engine.folderById(id)!!.files.isEmpty())
            assertNull(engine.nextDelivery(false))
            engine.scanAll()
            engine.scanAll()
            assertEquals(sha256Hex(ordinary), engine.nextDelivery(false)!!.contentFiles.single().contentHash)
        }
    }

    @Test
    fun holdSurvivesStatThenReadFailureAndRestartWithoutBlockingSibling() {
        for (disabled in listOf(true, false)) with(Overlap()) {
            val bytes = if (disabled) transcript else ordinary
            put("sibling".toByteArray(), "safe.pdf")
            put(bytes)
            engine.confirmFolder(id, FolderSpan.ALL)
            val pendingId = engine.folderById(id)!!.pending.single { it.relPath == path }.id
            val current = reopen()
            fs.statFailures = 1
            fs.readFailures = 1
            current.updateSupported(both)
            val sibling = current.nextDelivery(false)!!
            assertEquals("safe.pdf", sibling.contentFiles.single().relPath)
            current.recordOutcome(sibling, DeliveryOutcome.Delivered)
            current.scanAll()
            assertNull(current.nextDelivery(false))
            assertEquals(pendingId, current.folderById(id)!!.pending.single().id)
            val again = reopen()
            again.updateSupported(both)
            again.scanAll()
            if (bytes.contentEquals(transcript)) {
                assertNull(again.nextDelivery(false))
                assertTrue(again.folderById(id)!!.pending.isEmpty())
            } else {
                val allowed = again.nextDelivery(false)!!.contentFiles.single()
                assertEquals(pendingId, allowed.eventId)
                assertEquals(sha256Hex(bytes), allowed.contentHash)
            }
        }
    }

    @Test
    fun refusedDocumentStaysDetailsOnlyEvenWhenNewKindEnabled() {
        for (outcome in listOf(
            DeliveryOutcome.AllFilesRefused(listOf("chat.tsv")),
            DeliveryOutcome.DeliveredWithRefusedContent(listOf("chat.tsv")),
        )) with(Overlap(enabled = true)) {
            queue(transcript)
            engine.recordOutcome(engine.nextDelivery(false)!!, outcome)
            for (current in listOf(engine, reopen())) {
                current.updateSupported(both)
                current.scanAll()
                val details = current.nextDelivery(false)!!
                assertTrue(details.contentFiles.isEmpty())
                val event = details.events.single()
                assertEquals(DeliveryMode.METADATA_ONLY, event.delivery)
                assertNull(event.contentHash)
                assertNull(event.notePayload)
                assertTrue(fs.reads.isEmpty())
            }
        }
    }

    @Test
    fun changedWhileHeldReconcilesOnSettledWalkIncludingRenameAndSameStat() {
        for (rename in listOf(false, true)) for (sameStat in listOf(false, true)) with(Overlap()) {
            queue(ordinary)
            fs.statFailures = 1
            engine.updateSupported(both)
            assertNull(engine.nextDelivery(false))
            if (!sameStat) clock.advanceMs(400_000L)
            val name = if (rename) "renamed.tsv" else path
            if (rename) fs.remove(tree, path)
            put(transcript, name, "doc:$path")
            engine.scanAll()
            assertNull(engine.nextDelivery(false))
            assertTrue(engine.folderById(id)!!.pending.isEmpty())
        }
    }

    @Test
    fun modifiedUnreadableDoesNotReleaseStaleContentAndCanRecover() {
        with(Overlap()) {
            engine.updateSupported(both)
            queue(ordinary)
            clock.advanceMs(400_000L)
            put("another document".toByteArray())
            fs.readFailures = 1
            engine.scanAll()
            assertNull(engine.nextDelivery(false))
            assertEquals(sha256Hex(ordinary), engine.folderById(id)!!.pending.single().contentHash)
            engine.scanAll()
            assertEquals(sha256Hex("another document".toByteArray()), engine.nextDelivery(false)!!.contentFiles.single().contentHash)
            clock.advanceMs(400_000L)
            put(transcript)
            engine.scanAll()
            assertNull(engine.nextDelivery(false))
        }
    }

    @Test
    fun ignoredChangeCannotSuppressReturnOfUnsentBytes() {
        for (restart in listOf(false, true)) with(Overlap()) {
            engine.updateSupported(both)
            queue(ordinary)
            clock.advanceMs(400_000L)
            put(transcript)
            engine.scanAll()
            assertNull(engine.nextDelivery(false))
            val current = if (restart) reopen().apply { updateSupported(both) } else engine
            clock.advanceMs(400_000L)
            put(ordinary)
            current.scanAll()
            current.scanAll()
            assertEquals(sha256Hex(ordinary), current.nextDelivery(false)!!.contentFiles.single().contentHash)
        }
    }

    @Test
    fun ignoredChangeCancelsCoolingButOnlyDeliveredHashSuppressesReturn() {
        for (restart in listOf(false, true)) for (revert in listOf(false, true)) with(Overlap()) {
            engine.updateSupported(both)
            queue(ordinary)
            engine.recordOutcome(engine.nextDelivery(false)!!, DeliveryOutcome.Delivered)
            val revision = "unsent revision".toByteArray()
            for (bytes in listOf(revision, transcript)) {
                clock.advanceMs(400_000L)
                put(bytes)
                engine.scanAll()
                assertNull(engine.nextDelivery(false))
            }
            val current = if (restart) reopen().apply { updateSupported(both) } else engine
            clock.advanceMs(400_000L)
            put(if (revert) ordinary else revision)
            current.scanAll()
            assertNull(current.nextDelivery(false))
            clock.advanceMs(3_600_000L)
            current.scanAll()
            if (revert) assertNull(current.nextDelivery(false))
            else assertEquals(sha256Hex(revision), current.nextDelivery(false)!!.contentFiles.single().contentHash)
        }
    }

    @Test
    fun incompleteWalkKeepsHoldUntilRemovalOrPolicyRefresh() {
        with(Overlap()) {
            queue(ordinary)
            fs.readFailures = 1
            engine.updateSupported(both)
            fs.remove(tree, path)
            fs.walkComplete = false
            engine.scanAll()
            assertNull(engine.nextDelivery(false))
            assertEquals(1, engine.folderById(id)!!.pending.size)
            fs.walkComplete = true
            engine.scanAll()
            assertTrue(engine.folderById(id)!!.pending.isEmpty())
            put(ordinary)
            engine.scanAll()
            clock.advanceMs(310_000L)
            assertEquals(path, engine.nextDelivery(false)!!.contentFiles.single().relPath)
        }
        with(Overlap()) {
            queue(transcript)
            fs.readFailures = 1
            engine.updateSupported(both)
            assertNull(engine.nextDelivery(false))
            engine.restartSetup()
            assertNull(engine.nextDelivery(false))
            // Returning setup keeps previously confirmed work. The new journal only accepts documents.
            engine.updateSupported(docs)
            assertEquals(path, engine.nextDelivery(false)!!.contentFiles.single().relPath)
            engine.confirmFolder(id, FolderSpan.ALL)
            assertEquals(path, engine.nextDelivery(false)!!.contentFiles.single().relPath)
        }
    }

    @Test
    fun revisedAndCoolingDocumentsNeedClassificationBeforeRelease() {
        for (released in listOf(true, false)) for (allowed in listOf(true, false)) with(Overlap(allowed)) {
            queue(ordinary)
            engine.recordOutcome(engine.nextDelivery(false)!!, DeliveryOutcome.Delivered)
            clock.advanceMs(400_000L)
            put(transcript)
            engine.scanAll()
            assertNull(engine.nextDelivery(false))
            if (released) {
                clock.advanceMs(3_600_000L)
                engine.scanAll()
                assertEquals(ActivityVerb.REVISED, engine.nextDelivery(false)!!.events.single().verb)
            }
            fs.readFailures = 1
            engine.updateSupported(both)
            assertNull(engine.nextDelivery(false))
            if (!released) {
                clock.advanceMs(3_600_000L)
                engine.scanAll()
                assertNull(engine.nextDelivery(false))
            }
            engine.scanAll()
            if (allowed) assertEquals(FileKind.TRANSCRIPT, engine.nextDelivery(false)!!.contentFiles.single().kind)
            else assertNull(engine.nextDelivery(false))
        }
    }

    @Test
    fun noteReclassificationUsesQueuedTextEvenWhenLiveBytesDiffer() {
        val notes = SupportedList(noteExtensions = setOf("tsv"))
        for (allowed in listOf(true, false)) with(Overlap(allowed, notes)) {
            queue(transcript)
            put(ordinary)
            fs.reads.clear()
            engine.updateSupported(notes.copy(transcriptExtensions = setOf("tsv")))
            assertTrue(fs.reads.isEmpty())
            if (allowed) {
                val part = engine.nextDelivery(false)!!.contentFiles.single()
                assertEquals(FileKind.TRANSCRIPT, part.kind)
                assertEquals(transcript.toString(Charsets.UTF_8), part.notePayload)
            } else assertNull(engine.nextDelivery(false))
        }
    }

    @Test
    fun intentionalNoProbeCasesStillUseExistingReadPlan() = with(Overlap(true)) {
        engine.updateSupported(both.copy(transcriptExtensions = setOf("srt", "vtt", "tsv"), maxContentBytes = 30))
        put(ByteArray(31))
        put(ordinary, "a.pdf")
        put(ordinary, "b.vtt")
        put(ordinary, "c.srt")
        engine.confirmFolder(id, FolderSpan.ALL)
        assertTrue(fs.reads.isEmpty())
        assertEquals(setOf("a.pdf", "b.vtt", "c.srt"), engine.nextDelivery(false)!!.contentFiles.map { it.relPath }.toSet())
    }

    @Test
    fun onlyOrdinaryTableIsEstimatedAndStagedWithTranscriptsOff() {
        val now = 1_795_689_600_000L
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val table = "id\tname\n0\tHi".toByteArray()
        fs.put(tree, "table.tsv", table, now - 310_000L)
        fs.put(tree, "valid.tsv", " start\tend\ttext \n0\t1\tHi".toByteArray(), now - 310_000L)
        fs.put(tree, "damaged.tsv", " start\tend\ttext \nx\t1\tHi".toByteArray(), now - 310_000L)
        fs.put(tree, "unfinished.tsv.part", table, now - 310_000L)
        val engine = FolderEngine(tempLedger(), fs, TestClock(now))
        engine.updateSupported(SupportedList(documentExtensions = setOf("tsv"), transcriptExtensions = setOf("tsv")))
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        engine.setKinds(id, FolderKinds(transcripts = false, other = false))
        val item = engine.previewFolderWithItems(id, FolderSpan.ALL)!!.second.single()
        assertEquals("table.tsv", item.path)
        assertTrue(item.hasContent)
        assertEquals("documents", item.kindHint)
        assertEquals(sha256Hex(table), item.contentHash)
        assertNull(engine.nextDelivery(false))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        engine.scanAll()
        val delivery = engine.nextDelivery(false)!!
        assertEquals("table.tsv", delivery.events.single().relPath)
        val staged = delivery.contentFiles.single()
        assertEquals("table.tsv", staged.relPath)
        assertEquals(sha256Hex(table), staged.contentHash)
    }

    @Test
    fun failedProbeLeavesNoLedgerEntryAndRetriesOnScan() {
        val now = 1_795_689_600_000L
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        fs.put(tree, "chat.tsv", "start\tend\ttext\n0\t1\tHi".toByteArray(), now - 310_000L)
        val engine = FolderEngine(tempLedger(), fs, TestClock(now))
        engine.updateSupported(SupportedList(documentExtensions = setOf("tsv"), transcriptExtensions = setOf("tsv")))
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        engine.recognizeTranscript = { _, _ -> Layout.FAILED }
        assertEquals(1L, engine.previewFolderWithItems(id, FolderSpan.TODAY)!!.first.unreadable)
        engine.confirmFolder(id, FolderSpan.TODAY)
        engine.scanAll()
        assertTrue(engine.folderById(id)!!.files.isEmpty())
        assertNull(engine.nextDelivery(false))
        engine.recognizeTranscript = ::transcriptLayout
        engine.scanAll()
        engine.scanAll()
        assertEquals(FileKind.TRANSCRIPT, engine.nextDelivery(false)!!.contentFiles.single().kind)
    }

    @Test
    fun failedRefreshHoldsPendingDocumentUntilRetry() {
        val now = 1_795_689_600_000L
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        fs.put(tree, "chat.tsv", "start\tend\ttext\n0\t1\tHi".toByteArray(), now - 310_000L)
        val engine = FolderEngine(tempLedger(), fs, TestClock(now))
        val docs = SupportedList(documentExtensions = setOf("tsv"))
        engine.updateSupported(docs)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        engine.confirmFolder(id, FolderSpan.TODAY)
        assertEquals(FileKind.DOCUMENT, engine.nextDelivery(false)!!.contentFiles.single().kind)
        val rules = docs.copy(transcriptExtensions = setOf("tsv"))
        engine.recognizeTranscript = { _, _ -> Layout.FAILED }
        engine.updateSupported(rules)
        assertNull(engine.nextDelivery(false))
        engine.recognizeTranscript = ::transcriptLayout
        engine.updateSupported(rules)
        assertEquals(FileKind.TRANSCRIPT, engine.nextDelivery(false)!!.contentFiles.single().kind)
    }

    @Test
    fun structuredExportsAboveTheNoteLimitUseTheirOwnProbeBound() {
        val now = 1_795_689_600_000L
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val padding = " ".repeat(5 * 1024 * 1024)
        fs.put(tree, "positive.json", """{"text":"hello","language":"en","segments":[${padding}{"start":0,"end":1,"text":"hello"}]}""".toByteArray(), now - 310_000L)
        fs.put(tree, "ordinary.json", """{"values":[${padding}1]}""".toByteArray(), now - 310_000L)
        val engine = FolderEngine(tempLedger(), fs, TestClock(now))
        val rules = SupportedList(transcriptExtensions = setOf("json"))
        engine.updateSupported(rules)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        engine.confirmFolder(id, FolderSpan.TODAY)
        val events = engine.nextDelivery(false)!!.events.associate { it.relPath to it.kind }
        assertEquals(mapOf("positive.json" to FileKind.TRANSCRIPT, "ordinary.json" to FileKind.OTHER), events)
        assertEquals(32L * 1024 * 1024, classificationLimit("json", rules))
        assertEquals(4L * 1024 * 1024, classificationLimit("txt", rules))
    }

    @Test
    fun newlyAdvertisedOfficeAndTextTypesApplyToWaitingMaterial() {
        val now = 1_795_689_600_000L
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        fs.put(tree, "chat.txt", "user: hello\nassistant: hi".toByteArray(), now - 310_000L)
        fs.put(tree, "presentation.pptx", "content".toByteArray(), now - 310_000L)
        val engine = FolderEngine(tempLedger(), fs, TestClock(now))
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        engine.confirmFolder(id, FolderSpan.TODAY)
        assertEquals(FileKind.NOTE, engine.nextDelivery(false)!!.contentFiles.single().kind)
        engine.updateSupported(SupportedList(documentExtensions = setOf("pdf", "pptx"), transcriptExtensions = setOf("txt")))
        assertEquals(setOf(FileKind.DOCUMENT, FileKind.TRANSCRIPT), engine.nextDelivery(false)!!.contentFiles.map { it.kind }.toSet())
    }

    @Test
    fun excludedReplacementDropsPendingDetailsAndCompanionWhileANeighborDelivers() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Private"
        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Private", "Private", "primary:Private") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        for (path in listOf("first.md", "second.md", "kept.md", "details.bin")) {
            fs.put(tree, path, "data".toByteArray(), t0 + 1000L)
        }
        engine.scanAll()
        clock.advanceMs(300_000L)
        fs.excluded = setOf("first.md", "details.bin")
        val staged = engine.nextDelivery(false)!!
        assertEquals(setOf("second.md", "kept.md"), staged.events.map { it.relPath }.toSet())
        val replaced = staged.contentFiles.single { it.relPath == "second.md" }
        engine.excludePending(id, checkNotNull(replaced.documentId))
        val accepted = engine.nextDelivery(false)!!
        assertEquals("kept.md", accepted.events.single().relPath)
        assertEquals("kept.md", accepted.contentFiles.single().relPath)
        engine.recordOutcome(accepted, DeliveryOutcome.Delivered)
        assertNull(engine.nextDelivery(false))
    }

    @Test
    fun deleteBeforeSendDropsUnsentFileAndEmitsRemovedAfterDelivery() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        fs.put(tree, "kept.md", "stay".toByteArray(), t0 + 1_000L)
        fs.put(tree, "temp.md", "gone before send".toByteArray(), t0 + 2_000L)
        fs.put(tree, "temp.bin", byteArrayOf(3), t0 + 2_000L)
        engine.scanAll()

        // Delete temp.md before the 5-minute window sends!
        fs.remove(tree, "temp.md")
        fs.remove(tree, "temp.bin")
        clock.advanceMs(300_000L)
        fs.walkOverrides[tree] = WalkOutcome.Unreadable
        assertNull(engine.nextDelivery(false))
        fs.walkOverrides.remove(tree)
        clock.advanceMs(60_000L)

        val seg = engine.nextDelivery(false)!!
        assertEquals(1, seg.events.size)
        assertEquals("kept.md", seg.events[0].relPath)
        engine.recordOutcome(seg, DeliveryOutcome.Delivered)

        // Delete kept.md AFTER delivery -> emits `removed` activity line.
        fs.remove(tree, "kept.md")
        clock.advanceMs(5_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)
        val rem = engine.nextDelivery(false)!!
        assertEquals(1, rem.events.size)
        assertEquals("kept.md", rem.events[0].relPath)
        assertEquals(ActivityVerb.REMOVED, rem.events[0].verb)
        assertEquals(DeliveryMode.METADATA_ONLY, rem.events[0].delivery)
    }

    @Test
    fun incompleteListingNeverMarksMissingFilesAsDeleted() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Shared"
        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Shared", "Shared", "primary:Shared") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        fs.put(tree, "note.md", "top".toByteArray(), t0 + 1_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)
        val first = engine.nextDelivery(false)!!
        engine.recordOutcome(first, DeliveryOutcome.Delivered)

        // Simulate incomplete SAF listing while file looks absent: must NOT emit `removed`.
        fs.walkComplete = false
        fs.unreadableCount = 1L
        fs.remove(tree, "note.md")
        clock.advanceMs(10_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)
        assertNull(engine.nextDelivery(false))
        assertEquals(1L, engine.folderById(id)!!.cantRead)
    }

    @Test
    fun backgroundUnreadableRequiresTwoPersistedStrikesWhileManualAndLossStayImmediate() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Docs"
        val ledgerFile = tempLedger()

        val engine1 = FolderEngine(ledgerFile, fs, clock)
        val id = (engine1.beginSetup(tree, "Docs", "Docs", "primary:Docs") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine1.confirmFolder(id, FolderSpan.TODAY))

        // Strike 1 background Unreadable persists unreadableStreak=1 without alarming.
        fs.walkOverrides[tree] = WalkOutcome.Unreadable
        assertTrue(engine1.scanAll())
        assertNull(engine1.folderById(id)!!.attention)
        assertEquals(1, engine1.folderById(id)!!.unreadableStreak)

        // Fresh FolderEngine reloads persisted streak=1; strike 2 background escalates to UNREADABLE.
        val engine2 = FolderEngine(ledgerFile, fs, clock)
        assertEquals(1, engine2.folderById(id)!!.unreadableStreak)
        assertTrue(engine2.scanAll())
        assertEquals(FolderAttention.UNREADABLE, engine2.folderById(id)!!.attention)

        // Ok walk clears attention and streak.
        fs.walkOverrides.remove(tree)
        assertTrue(engine2.scanAll())
        assertNull(engine2.folderById(id)!!.attention)
        assertEquals(0, engine2.folderById(id)!!.unreadableStreak)

        // Pre-existing PERMISSION_LOST is NOT erased by a single background Unreadable.
        fs.walkOverrides[tree] = WalkOutcome.PermissionLost
        assertTrue(engine2.scanAll())
        assertEquals(FolderAttention.PERMISSION_LOST, engine2.folderById(id)!!.attention)
        fs.walkOverrides[tree] = WalkOutcome.Unreadable
        assertTrue(engine2.scanAll())
        assertEquals(FolderAttention.PERMISSION_LOST, engine2.folderById(id)!!.attention)

        // Reset via Ok, then manual=true fails fast on strike 1.
        fs.walkOverrides.remove(tree)
        assertTrue(engine2.scanAll())
        fs.walkOverrides[tree] = WalkOutcome.Unreadable
        assertTrue(engine2.scanAll(onlyFolderId = id, manual = true))
        assertEquals(FolderAttention.UNREADABLE, engine2.folderById(id)!!.attention)

        // Missing stays immediate on strike 1.
        fs.walkOverrides.remove(tree)
        assertTrue(engine2.scanAll())
        fs.walkOverrides[tree] = WalkOutcome.Missing
        assertTrue(engine2.scanAll())
        assertEquals(FolderAttention.MISSING, engine2.folderById(id)!!.attention)
    }

    @Test
    fun renameEmitsSingleRenamedLineAfterDelivery() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Docs"
        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Docs", "Docs", "primary:Docs") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        fs.put(tree, "draft.pdf", "%PDF-1.4 body".toByteArray(), t0 + 1_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)
        val seg = engine.nextDelivery(false)!!
        engine.recordOutcome(seg, DeliveryOutcome.Delivered)

        fs.rename(tree, "draft.pdf", "proposal-final.pdf", keepDocId = false)
        clock.advanceMs(10_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)

        val ren = engine.nextDelivery(false)!!
        assertEquals(1, ren.events.size)
        assertEquals(ActivityVerb.RENAMED, ren.events[0].verb)
        assertEquals("draft.pdf", ren.events[0].previousPath)
        assertEquals("proposal-final.pdf", ren.events[0].relPath)
    }

    @Test
    fun pauseHoldsWithoutSkippingAndRestartSetupPreservesGrantsWithoutJournalIdentity() {
        val ledger = tempLedger()
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Notes"
        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(tree, "Notes", "Notes", "primary:Notes") as BeginSetupResult.Started).folderId
        engine.setFacet(id, FacetOption("work", "Work", "#2f6fdd"))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        assertTrue(engine.pauseFolder(id))
        fs.put(tree, "during-pause.md", "written while paused".toByteArray(), t0 + 15_000L)
        clock.advanceMs(310_000L)
        engine.scanAll()
        // Held while paused!
        assertNull(engine.nextDelivery(false))

        assertTrue(engine.resumeFolder(id))
        val seg = engine.nextDelivery(false)!!
        assertEquals(1, seg.events.size)
        assertEquals("during-pause.md", seg.events[0].relPath)

        // Ledger persistence carries ZERO journal identity keys.
        val rawLedger = ledger.readText(Charsets.UTF_8)
        assertFalse(rawLedger.contains("instance_id"))
        assertFalse(rawLedger.contains("fingerprint"))

        // Setup restarts, but previously confirmed material survives the new range choice.
        assertTrue(engine.restartSetup())
        val rec = engine.folderById(id)!!
        assertEquals(FolderMode.SETTING_UP, rec.mode)
        assertTrue(rec.returning)
        assertEquals("work", rec.facet?.name)
        assertEquals(seg.events, engine.nextDelivery(false)!!.events)
        clock.advanceMs(2L * 86_400_000L)
        val reopened = FolderEngine(ledger, fs, clock)
        fs.put(tree, "new.md", "after pairing".toByteArray(), clock.nowMs() - 310_000L)
        reopened.scanAll()
        val waiting = reopened.nextDelivery(false)!!
        assertEquals("during-pause.md", waiting.events.single().relPath)
        reopened.setKinds(id, FolderKinds(notes = false))
        val limited = reopened.nextDelivery(false)!!
        assertTrue(limited.contentFiles.isEmpty())
        assertEquals(DeliveryMode.METADATA_ONLY, limited.events.single().delivery)
        reopened.setKinds(id, FolderKinds(notes = false, other = false))
        assertNull(reopened.nextDelivery(false))
        reopened.setKinds(id, FolderKinds())
        assertNull(reopened.nextDelivery(false))
        assertEquals(ConfirmResult.Ok, reopened.confirmFolder(id, FolderSpan.TODAY))
        assertEquals("new.md", reopened.nextDelivery(false)!!.events.single().relPath)
    }

    @Test
    fun refusedContentFallsBackToDetailsOnlyAndChunksAtSixtyThreeParts() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        fs.put(tree, "corrupt.pdf", "not a valid pdf".toByteArray(), t0 + 2_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)

        val seg = engine.nextDelivery(false)!!
        assertEquals(1, seg.contentFiles.size)
        engine.recordOutcome(seg, DeliveryOutcome.AllFilesRefused(listOf("corrupt.pdf")))
        assertEquals(1L, engine.folderById(id)!!.fallbackToDetails)

        val retrySeg = engine.nextDelivery(false)!!
        assertEquals(1, retrySeg.events.size)
        assertEquals(DeliveryMode.METADATA_ONLY, retrySeg.events[0].delivery)
        assertTrue(retrySeg.contentFiles.isEmpty())
        engine.recordOutcome(retrySeg, DeliveryOutcome.Delivered)

        // Chunking check: 65 content files in one 5-minute window split cleanly into 63 + 2.
        val tBatch = clock.nowMs()
        for (i in 1..65) {
            fs.put(tree, "note_$i.md", "body $i".toByteArray(), tBatch)
        }
        clock.advanceMs(5_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)

        val chunk1 = engine.nextDelivery(false)!!
        assertEquals(63, chunk1.contentFiles.size)
        engine.recordOutcome(chunk1, DeliveryOutcome.Delivered)

        val chunk2 = engine.nextDelivery(false)!!
        assertEquals(2, chunk2.contentFiles.size)
        engine.recordOutcome(chunk2, DeliveryOutcome.Delivered)
        assertNull(engine.nextDelivery(false))
    }

    @Test
    fun partialDownloadPresentDoesNotBlockRenameOrDeleteBeforeSend() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Downloads/Drop"
        fs.put(tree, "partial.iso.crdownload", "partial".toByteArray(), t0 + 1_000L)
        fs.put(tree, "standup.vtt", "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi\n".toByteArray(), t0 + 2_000L)

        val engine = FolderEngine(tempLedger(), fs, clock)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Downloads/Drop") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        clock.advanceMs(310_000L)
        val initial = engine.nextDelivery(false)!!
        engine.recordOutcome(initial, DeliveryOutcome.Delivered)

        // With partial.iso.crdownload still present: add ephemeral note, scan, delete before window closes, and rename standup.vtt.
        val t1 = clock.nowMs()
        fs.put(tree, "ephemeral.md", "gone soon".toByteArray(), t1)
        clock.advanceMs(5_000L)
        engine.scanAll()
        fs.remove(tree, "ephemeral.md")
        fs.remove(tree, "standup.vtt")
        fs.put(tree, "weekly-sync.vtt", "WEBVTT\n\n00:00:01.000 --> 00:00:02.000\nHi\n".toByteArray(), t0 + 2_000L)
        clock.advanceMs(5_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)

        val next = engine.nextDelivery(false)!!
        assertEquals(1, next.events.size)
        assertEquals(ActivityVerb.RENAMED, next.events[0].verb)
        assertEquals("standup.vtt", next.events[0].previousPath)
        assertEquals("weekly-sync.vtt", next.events[0].relPath)
        assertTrue(next.contentFiles.isEmpty())
    }

    @Test
    fun wirePrepareAndMultipartConformToProtocolV3Contract() {
        val t0 = 1_795_701_900_000L // 2026-11-27T14:05:00Z
        val ev1 = PendingEvent(
            id = "e1",
            relPath = "notes/plan.md",
            documentId = "d1",
            verb = ActivityVerb.ADDED,
            kind = FileKind.NOTE,
            delivery = DeliveryMode.CONTENT,
            eventMs = t0 + 70_000L,
            observedMs = t0 + 72_000L,
            offsetSeconds = -7 * 3600,
            window = FolderStamp(t0 + 70_000L, -7 * 3600).window(),
            windowEndMs = FolderStamp(t0 + 70_000L, -7 * 3600).windowEndMs(),
            metadata = PlatformMetadata(sizeBytes = 12L, modifiedMs = t0 + 70_000L, extension = "md"),
            contentHash = sha256Hex("hello world\n".toByteArray()),
            notePayload = "hello world\n",
        )
        val ev2 = PendingEvent(
            id = "e2",
            relPath = "archive/installer.apk",
            documentId = "d2",
            verb = ActivityVerb.ADDED,
            kind = FileKind.OTHER,
            delivery = DeliveryMode.METADATA_ONLY,
            eventMs = t0 + 80_000L,
            observedMs = t0 + 82_000L,
            offsetSeconds = -7 * 3600,
            window = ev1.window,
            windowEndMs = ev1.windowEndMs,
            metadata = PlatformMetadata(sizeBytes = 9000L, modifiedMs = t0 + 80_000L, extension = "apk"),
        )
        val delivery = SegmentDelivery(
            folderId = "desktop-b2c3d4e5",
            treeUri = "content://tree/primary:Desktop",
            folderName = "Desktop",
            facet = "work",
            kinds = FolderKinds(),
            window = ev1.window,
            events = listOf(ev1, ev2),
            contentFiles = emptyList(),
        )
        val noteBytes = "hello world\n".toByteArray()
        val part1 = StagedPartPayload(
            eventId = "e1",
            partName = "c_01.md",
            contentHash = sha256Hex(noteBytes),
            mediaType = "text/markdown",
            byteLength = noteBytes.size.toLong(),
            openStream = { ByteArrayInputStream(noteBytes) },
        )
        val prepared = prepareFolderUpload(delivery, listOf(part1))
        assertTrue(prepared.activityFilename.matches(Regex("^folder_[0-9a-f]{64}\\.jsonl$")))
        assertEquals("folder_${sha256Hex(prepared.activityBytes)}.jsonl", prepared.activityFilename)

        val env = parseJson(prepared.envelopeJson) as Map<*, *>
        assertEquals("folder", env["source"])
        val meta = env["meta"] as Map<*, *>
        assertEquals(setOf("folder"), meta.keys)
        val folderMeta = meta["folder"] as Map<*, *>
        assertEquals(1, (folderMeta["v"] as Number).toInt())
        assertEquals("desktop-b2c3d4e5", folderMeta["id"])
        assertEquals("Desktop", folderMeta["name"])
        assertEquals("work", folderMeta["facet"])

        val lines = prepared.activityBytes.toString(Charsets.UTF_8).trimEnd('\n').split('\n')
        assertEquals(2, lines.size)
        val line1 = parseJson(lines[0]) as Map<*, *>
        assertEquals("c_01.md", line1["part"])
        assertEquals("notes", line1["kind_hint"])
        assertEquals(sha256Hex(noteBytes), line1["content_hash"])
        val line2 = parseJson(lines[1]) as Map<*, *>
        assertNull(line2["part"])
        assertNull(line2["kind_hint"])

        // Stream multipart body and confirm exact byte length matches declared contentLength.
        val body = buildFolderMultipartBody(prepared, "testBoundary123")
        val streamed = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        body.use {
            while (true) {
                val n = it.readChunk(buf, 0, buf.size)
                if (n < 0) break
                streamed.write(buf, 0, n)
            }
        }
        assertEquals(body.contentLength, streamed.size().toLong())
        val rawText = streamed.toString("UTF-8")
        assertTrue(rawText.contains("name=\"envelope\""))
        assertTrue(rawText.contains("filename=\"${prepared.activityFilename}\""))
        assertTrue(rawText.contains("filename=\"c_01.md\""))

        // Verify answers table parser.
        assertEquals(FolderUploadReply.AuthStop, classifyFolderIngestResponse(403, "{}"))
        assertEquals(
            FolderUploadReply.Outcome(DeliveryOutcome.Delivered, tookIn = true),
            classifyFolderIngestResponse(200, """{"status":"duplicate"}"""),
        )
        // A window the journal is removing is finished here, and the journal took none of it.
        for (status in listOf(400, 409)) {
            assertEquals(
                FolderUploadReply.Outcome(DeliveryOutcome.Delivered),
                classifyFolderIngestResponse(status, """{"reason_code":"segment_removed"}"""),
            )
            for (held in listOf("duplicate", "collision")) {
                assertEquals(
                    FolderUploadReply.Outcome(DeliveryOutcome.Delivered, tookIn = true),
                    classifyFolderIngestResponse(status, """{"reason_code":"$held"}"""),
                )
            }
        }
        assertEquals(
            FolderUploadReply.Outcome(DeliveryOutcome.DeliveredWithRefusedContent(listOf("bad.pdf")), tookIn = true),
            classifyFolderIngestResponse(200, """{"status":"ok","refused_files":[{"path":"bad.pdf","part":"c_01.pdf","reason_code":"folder_file_invalid"}]}"""),
        )
        assertEquals(
            FolderUploadReply.Outcome(DeliveryOutcome.AllFilesRefused(listOf("bad.pdf"))),
            classifyFolderIngestResponse(400, """{"reason_code":"folder_file_invalid","refused_files":[{"path":"bad.pdf"}]}"""),
        )
        assertEquals(
            FolderUploadReply.Outcome(DeliveryOutcome.Hold),
            classifyFolderIngestResponse(400, """{"reason_code":"folder_ahead"}"""),
        )
        assertEquals(
            FolderUploadReply.Outcome(DeliveryOutcome.InvalidPermanent),
            classifyFolderIngestResponse(400, """{"reason_code":"folder_invalid"}"""),
        )
        assertEquals(
            FolderUploadReply.Outcome(DeliveryOutcome.Hold),
            classifyFolderIngestResponse(503, """{"reason_code":"journal_read_failed"}"""),
        )
    }

    @Test
    fun wireDiscoveryEndpointsSendProtocolV3Header() {
        val seenHeaders = ArrayList<Pair<String, Map<String, String>>>()
        val fakeClient = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                seenHeaders.add(path to headers)
                return when (path) {
                    "/app/devices/ingest/folder/supported" -> HttpResponse(
                        200,
                        emptyMap(),
                        """{"version":1,"ruleset_version":8,"window_seconds":300,"max_file_bytes":67108864,"max_note_bytes":4194304,"max_image_pixels":67108864,"document_revision_cooldown_seconds":3600,"kinds":{"notes":{"extensions":["md","txt"]},"documents":{"extensions":["pdf","docx","md","txt"],"thresholds":{"structured_prose_min_words":1500,"structured_prose_min_heading_levels":2,"long_prose_min_words":5000}},"transcripts":{"extensions":["vtt","srt"]},"screenshots":{"extensions":["png","jpg"],"convert_to_png_on_device":["heic"]},"photos":{"extensions":["png","jpg"],"convert_to_png_on_device":["heic"]}}}""".toByteArray(),
                    )
                    "/app/devices/ingest/folder/facets" -> HttpResponse(
                        200,
                        emptyMap(),
                        """{"facets":[{"name":"work","title":"Work","color":"#2f6fdd"}]}""".toByteArray(),
                    )
                    "/app/devices/ingest/folder/estimate" -> HttpResponse(
                        200,
                        emptyMap(),
                        """{"segments":4,"days":2,"thoughts":3,"already_in_journal":1,"backfill_paused":false}""".toByteArray(),
                    )
                    else -> HttpResponse(404, emptyMap(), ByteArray(0))
                }
            }
        }
        val sup = fetchFolderSupported(fakeClient) as SupportedFetchResult.Loaded
        assertTrue("docx" in sup.supported.documentExtensions)
        val facets = fetchFolderFacets(fakeClient) as FacetsFetchResult.Loaded
        assertEquals(listOf(FacetOption("work", "Work", "#2f6fdd")), facets.facets)
        val est = fetchFolderEstimate(fakeClient, "work-1234", emptyList()) as EstimateFetchResult.Loaded
        assertEquals(4L, est.estimate.segments)
        assertEquals(2L, est.estimate.days)
        assertEquals(3L, est.estimate.thoughts)
        assertEquals(1L, est.estimate.alreadyInJournal)
        assertTrue(est.estimate.fromJournal)
        assertTrue(seenHeaders.all { (_, h) -> h["X-Solstone-Protocol-Version"] == "3" })
    }

    @Test
    fun unchangedSecondWalkAndRelaunchPerformNoImageReadsAndChangedImageReadsOnce() {
        val ledger = tempLedger()
        val cacheFile = File(ledger.parentFile, "${ledger.name}.shots.tsv").apply { deleteOnExit() }
        val tNow = 1_795_689_600_000L
        val clock = TestClock(tNow + 60_000L, 0)
        val tree = "content://tree/primary:Pictures"
        val fs = FakeFolderFs(FolderScreenshotCache(cacheFile))
        fs.put(tree, "shot.png", byteArrayOf(1, 2, 3, 4), tNow, docId = "doc:shot", isScreenshot = true)
        fs.put(tree, "photo.jpg", byteArrayOf(5, 6, 7, 8), tNow, docId = "doc:photo", isScreenshot = false)
        fs.put(tree, "note.md", "hi".toByteArray(), tNow, docId = "doc:note")

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(tree, "Pictures", "Pictures", "primary:Pictures") as BeginSetupResult.Started).folderId
        // Only screenshots enabled: photo.jpg resolves to IGNORE and stays untracked in ledger.files,
        // so subsequent walks rely on the persisted screenshot cache to avoid re-reading photo.jpg.
        assertTrue(engine.setKinds(id, FolderKinds(notes = false, documents = false, transcripts = false, screenshots = true, photos = false, other = false)))

        val (preview1, _) = engine.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)!!
        assertEquals(1L, preview1.screenshots)
        assertEquals(0L, preview1.photos)
        assertEquals(2, fs.screenshotProbeCount)

        // Second preview and confirm over unchanged images perform zero screenshot reads.
        fs.resetScreenshotProbes()
        val (preview2, _) = engine.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)!!
        assertEquals(preview1, preview2)
        assertEquals(0, fs.screenshotProbeCount)

        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        assertEquals(0, fs.screenshotProbeCount)

        // Steady-state scan performs zero reads, even for the ignored photo.jpg.
        engine.scanAll()
        assertEquals(0, fs.screenshotProbeCount)

        // Simulated relaunch (new cache + new engine from disk) performs zero reads.
        val fsAfterRelaunch = FakeFolderFs(FolderScreenshotCache(cacheFile))
        fsAfterRelaunch.trees[tree] = fs.trees[tree]!!.toMutableMap()
        val engineAfterRelaunch = FolderEngine(ledger, fsAfterRelaunch, clock)
        engineAfterRelaunch.scanAll()
        assertEquals(0, fsAfterRelaunch.screenshotProbeCount)

        // Changing photo.jpg's bytes/mtime into a screenshot reads it exactly once and reclassifies it.
        clock.advanceMs(10_000L)
        fsAfterRelaunch.put(
            tree,
            "photo.jpg",
            byteArrayOf(9, 10, 11, 12, 13),
            clock.nowMs() - 5_000L,
            docId = "doc:photo",
            isScreenshot = true,
        )
        engineAfterRelaunch.scanAll()
        assertEquals(1, fsAfterRelaunch.screenshotProbeCount)
        assertEquals(listOf("photo.jpg"), fsAfterRelaunch.screenshotProbedPaths)
        assertEquals(FileKind.SCREENSHOT, engineAfterRelaunch.folderById(id)!!.files["photo.jpg"]?.kind)

        // Subsequent walk performs zero reads again.
        fsAfterRelaunch.resetScreenshotProbes()
        engineAfterRelaunch.scanAll()
        assertEquals(0, fsAfterRelaunch.screenshotProbeCount)
    }

    @Test
    fun skippedImageUnderNarrowSpanOrDisabledKindsRemainsUnknownAndClassifiesLikeFreshReadLater() {
        val ledger = tempLedger()
        val cacheFile = File(ledger.parentFile, "${ledger.name}.skip.tsv").apply { deleteOnExit() }
        val tNow = 1_795_689_600_000L
        val recentMs = tNow - 2L * DAY_MS
        val olderMs = tNow - 45L * DAY_MS
        val clock = TestClock(tNow, 0)
        val tree = "content://tree/primary:Mix"
        val fs = FakeFolderFs(FolderScreenshotCache(cacheFile))
        fs.put(tree, "recent-shot.png", byteArrayOf(1, 2, 3, 4), recentMs, docId = "doc:recent-shot", isScreenshot = true)
        fs.put(tree, "older-shot.png", byteArrayOf(2, 3, 4, 5), olderMs, docId = "doc:older-shot", isScreenshot = true)
        fs.put(tree, "recent-photo.jpg", byteArrayOf(3, 4, 5, 6), recentMs, docId = "doc:recent-photo", isScreenshot = false)
        fs.put(tree, "note.md", "note".toByteArray(), recentMs, docId = "doc:note")

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(tree, "Mix", "Mix", "primary:Mix") as BeginSetupResult.Started).folderId

        // 1. All image kinds AND other off: no image is probed and cache stays empty (unknown).
        assertTrue(engine.setKinds(id, FolderKinds(notes = true, documents = false, transcripts = false, screenshots = false, photos = false, other = false)))
        val (notesOnlyPreview, _) = engine.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)!!
        assertEquals(1L, notesOnlyPreview.notes)
        assertEquals(0L, notesOnlyPreview.screenshots)
        assertEquals(0, fs.screenshotProbeCount)
        assertEquals(0, FolderScreenshotCache(cacheFile).size())

        // 2. Turn on details-only (`other = true`, screenshots/photos still false): classifyFile distinguishes
        // SCREENSHOT vs PHOTO even for details-only, so recent images are probed while older-shot stays skipped.
        assertTrue(engine.setKinds(id, FolderKinds(notes = true, documents = false, transcripts = false, screenshots = false, photos = false, other = true)))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        assertEquals(setOf("recent-shot.png", "recent-photo.jpg"), fs.screenshotProbedPaths.toSet())
        assertEquals(FileKind.SCREENSHOT, engine.folderById(id)!!.files["recent-shot.png"]?.kind)
        assertEquals(DeliveryMode.METADATA_ONLY, engine.folderById(id)!!.files["recent-shot.png"]?.delivery)
        assertEquals(FileKind.PHOTO, engine.folderById(id)!!.files["recent-photo.jpg"]?.kind)
        assertEquals(DeliveryMode.METADATA_ONLY, engine.folderById(id)!!.files["recent-photo.jpg"]?.delivery)
        // older-shot.png was excludedBeforeSpan and never probed; cache must still treat it as unknown.
        assertNull(FolderScreenshotCache(cacheFile).lookup(tree, "doc:older-shot", 4L, olderMs))

        // 3. Widen span to ALL ("bring in older files") with screenshots enabled: older-shot.png is probed once
        // and classifies identically to a fresh read (FileKind.SCREENSHOT, DeliveryMode.CONTENT).
        fs.resetScreenshotProbes()
        assertTrue(engine.setKinds(id, FolderKinds(notes = true, documents = false, transcripts = false, screenshots = true, photos = true, other = true)))
        val (widePreview, _) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertEquals(listOf("older-shot.png"), fs.screenshotProbedPaths)
        assertEquals(2L, widePreview.screenshots)
        assertEquals(1L, widePreview.photos)

        // Compare against a completely fresh engine + uncached fs.
        val freshFs = FakeFolderFs()
        freshFs.trees[tree] = fs.trees[tree]!!.toMutableMap()
        val freshEngine = FolderEngine(tempLedger(), freshFs, clock)
        val freshId = (freshEngine.beginSetup(tree, "Mix", "Mix", "primary:Mix") as BeginSetupResult.Started).folderId
        freshEngine.setKinds(freshId, FolderKinds(notes = true, documents = false, transcripts = false, screenshots = true, photos = true, other = true))
        val (freshPreview, _) = freshEngine.previewFolderWithItems(freshId, FolderSpan.ALL)!!
        assertEquals(freshPreview, widePreview)

        // Confirm ALL queues older-shot.png as SCREENSHOT without re-reading it.
        fs.resetScreenshotProbes()
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        assertEquals(0, fs.screenshotProbeCount)
        assertEquals(FileKind.SCREENSHOT, engine.folderById(id)!!.files["older-shot.png"]?.kind)
        assertEquals(DeliveryMode.CONTENT, engine.folderById(id)!!.files["older-shot.png"]?.delivery)
    }

    @Test
    fun needsScreenshotCheckMatchesClassifyFileSensitivityAcrossAllKindCombinations() {
        val supported = SupportedList()
        val imageExts = supported.acceptedImageExtensions + supported.convertibleImageExtensions
        for (ext in imageExts) {
            for (s in listOf(false, true)) {
                for (p in listOf(false, true)) {
                    for (o in listOf(false, true)) {
                        val kinds = FolderKinds(notes = true, documents = false, transcripts = false, screenshots = s, photos = p, other = o)
                        val asShot = classifyFile(ext, 1024L, true, null, kinds, supported)
                        val asPhoto = classifyFile(ext, 1024L, false, null, kinds, supported)
                        if (!needsScreenshotCheck(ext, kinds, supported)) {
                            assertEquals(DeliveryMode.IGNORE, asShot?.second)
                            assertEquals(DeliveryMode.IGNORE, asPhoto?.second)
                        }
                    }
                }
            }
        }
        assertFalse(needsScreenshotCheck("md", FolderKinds(), supported))
        assertFalse(needsScreenshotCheck("pdf", FolderKinds(), supported))
        assertFalse(needsScreenshotCheck(null, FolderKinds(), supported))

        // Overlapping dynamic SupportedList where an image extension also appears in noteExtensions:
        // documents=true can promote noteExtensions to DOCUMENT, so screenshot check is still needed.
        val overlapping = supported.copy(noteExtensions = supported.noteExtensions + "png")
        assertTrue(
            needsScreenshotCheck(
                "png",
                FolderKinds(notes = false, documents = true, transcripts = false, screenshots = false, photos = false, other = false),
                overlapping,
            ),
        )
    }

    @Test
    fun transientScreenshotProbeFailureLeavesFileUntrackedAndRetriesCleanly() {
        val ledger = tempLedger()
        val cacheFile = File(ledger.parentFile, "${ledger.name}.flaky.tsv").apply { deleteOnExit() }
        val tNow = 1_795_689_600_000L
        val clock = TestClock(tNow + 60_000L, 0)
        val tree = "content://tree/primary:Flaky"
        val fs = FakeFolderFs(FolderScreenshotCache(cacheFile))
        fs.put(tree, "shot.png", byteArrayOf(1, 2, 3, 4), tNow, docId = "doc:shot", isScreenshot = true)
        fs.failScreenshotPaths.add("shot.png")

        val engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(tree, "Flaky", "Flaky", "primary:Flaky") as BeginSetupResult.Started).folderId

        // Preview reports unreadable rather than misclassifying the screenshot as a photo.
        val (preview, _) = engine.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertEquals(0L, preview.screenshots)
        assertEquals(0L, preview.photos)
        assertEquals(1L, preview.unreadable)
        assertEquals(0, FolderScreenshotCache(cacheFile).size())

        // Confirm skips the unreadable screenshot (not recorded as PHOTO in files/pending) and sets cantRead.
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        assertNull(engine.folderById(id)!!.files["shot.png"])
        assertTrue(engine.folderById(id)!!.pending.isEmpty())
        assertEquals(1L, engine.folderById(id)!!.cantRead)

        // Scan while still unreadable leaves it untracked and keeps cantRead = 1.
        engine.scanAll()
        assertNull(engine.folderById(id)!!.files["shot.png"])
        assertEquals(1L, engine.folderById(id)!!.cantRead)

        // Once readable, next scan probes it once and classifies it as SCREENSHOT + CONTENT.
        fs.failScreenshotPaths.remove("shot.png")
        fs.resetScreenshotProbes()
        engine.scanAll()
        assertEquals(1, fs.screenshotProbeCount)
        assertEquals(0L, engine.folderById(id)!!.cantRead)
        assertEquals(FileKind.SCREENSHOT, engine.folderById(id)!!.files["shot.png"]?.kind)
        assertEquals(DeliveryMode.CONTENT, engine.folderById(id)!!.files["shot.png"]?.delivery)
        assertEquals(1, engine.folderById(id)!!.pending.size)

        // Modified image with transient probe failure preserves oldTracked and retries once readable.
        clock.advanceMs(10_000L)
        fs.put(tree, "shot.png", byteArrayOf(9, 8, 7, 6, 5), clock.nowMs() - 5_000L, docId = "doc:shot", isScreenshot = false)
        fs.failScreenshotPaths.add("shot.png")
        engine.scanAll()
        assertEquals(1L, engine.folderById(id)!!.cantRead)
        assertEquals(FileKind.SCREENSHOT, engine.folderById(id)!!.files["shot.png"]?.kind)
        assertEquals(4L, engine.folderById(id)!!.files["shot.png"]?.sizeBytes)

        fs.failScreenshotPaths.remove("shot.png")
        engine.scanAll()
        assertEquals(0L, engine.folderById(id)!!.cantRead)
        assertEquals(FileKind.PHOTO, engine.folderById(id)!!.files["shot.png"]?.kind)
        assertEquals(5L, engine.folderById(id)!!.files["shot.png"]?.sizeBytes)
    }
}

class FolderExportTest {
    @Test
    fun calendarRangesClampMonthEndsAndLeapYears() {
        val zone = java.time.ZoneId.of("UTC")
        fun ms(s: String) = java.time.Instant.parse(s).toEpochMilli()
        for ((span, now, first) in listOf(
            Triple(FolderSpan.LAST_6_MONTHS, "2024-08-31T18:00:00Z", "2024-02-29T00:00:00Z"),
            Triple(FolderSpan.LAST_YEAR, "2024-02-29T18:00:00Z", "2023-02-28T00:00:00Z"),
            Triple(FolderSpan.LAST_30_DAYS, "2024-03-01T18:00:00Z", "2024-01-31T00:00:00Z"),
        )) assertEquals(ms(first), spanStartMs(span, ms(now), zone))
    }

    @Test
    fun telegramExportsAcceptServiceRowsAndJoinedMessageClasses() {
        val messages = """{"type":"personal_chat","messages":[{"type":"service","date":"2026-04-01"},{"type":"message","date":"2026-04-01","from_id":"user101","text":"Ready?"}]}"""
        assertEquals(Layout.NO_MATCH, transcriptLayout("json", messages.toByteArray()))
        val dated = messages.replace("2026-04-01", "2026-04-01T11:05:00")
        assertEquals(Layout.TRANSCRIPT, transcriptLayout("json", dated.toByteArray()))
        assertEquals(Layout.NO_MATCH, transcriptLayout("json", """{"type":"personal_chat","messages":[{"type":"service","date":"2026-04-01"}]}""".toByteArray()))
        val html = """<html><body><div class="page_body chat_page"><div class="history"><div class="message default clearfix"><div class="body"><div class="pull_right date details" title="01.04.2026 11:05:00 UTC+03:00">11:05</div><div class="text">Ready?</div></div></div></div></div></body></html>"""
        assertEquals(Layout.TRANSCRIPT, transcriptLayout("html", html.toByteArray()))
        assertEquals(Layout.TRANSCRIPT, transcriptLayout("html", html.replace("01.04.2026", "next week").toByteArray()))
    }

    @Test
    fun textConversationLayouts() {
        val bar = "=".repeat(62)
        for ((text, expected) in listOf(
            "--- Log opened Tue Sep 3 00:00:00 2024\n00:00 -!- lio has joined\n00:01 <@lio> Ready.\n00:01 < val> Over here.\n00:02 <@lio> Coming.\n" to true,
            "${bar}\nGuild: Potters\nChannel: firing\n${bar}\n\n[4/7/2025 10:02 AM] lio\nReady.\n\n[4/7/2025 10:03 AM] val\nComing.\n\n${bar}\nExported 2 message(s)\n${bar}\n" to true,
            "Unknown Speaker  0:04\nThe wind is picking up.\nUnknown Speaker  2:13\nThe smaller boats have tied up.\nTranscribed by https://otter.ai\n" to true,
            "---\ntitle: Kiln\n---\n\n# First firing\n\n#### You:\nIs the glaze dry?\n\n#### ChatGPT:\nIt takes a day.\n" to true,
            "I meant to find this later.\nTranscribed by https://otter.ai\n" to false,
        )) assertEquals(expected, transcriptLayout("txt", text.toByteArray()) == Layout.TRANSCRIPT)
    }

    @Test
    fun requiresAnAdvertisedConversationLayoutForGenericFileTypes() {
        val list = SupportedList(transcriptExtensions = setOf("json", "tsv"))
        for ((ext, text, kind) in listOf(
            Triple("tsv", "start\tend\ttext\n0\t1000\tHello\n", FileKind.TRANSCRIPT),
            Triple("tsv", "id\tvalue\n1\twidget\n", FileKind.OTHER),
            Triple("json", """{"text":"Hi","language":"en","segments":[{"start":0,"end":1,"text":"Hi"}]}""", FileKind.TRANSCRIPT),
            Triple("json", """{"name":"Hi","values":[1]}""", FileKind.OTHER),
        )) {
            assertEquals(kind, classifyFile(ext, text.length.toLong(), false, text.toByteArray(), FolderKinds(), list)?.first)
        }
    }

    @Test
    fun structuredDeliveryUsesTheMatchingSwitch() {
        val list = SupportedList.parse("""{"kinds":{"documents":{"extensions":["csv","tsv","html"]},"transcripts":{"extensions":["json","csv","tsv","html"]}}}""")!!
        val header = "start\tend\ttext\n0\t1\t"
        val html = """<div class="page_body chat_page"><div class="history"><div class="message default"><div class="text">"""
        val csv = "Speaker,Start Time,End Time,Sentence\nA,00:01,00:03,"
        for ((ext, text, expected) in listOf(
            Triple("tsv", " start\tend\ttext \n0\t1\tHi", FileKind.TRANSCRIPT),
            Triple("tsv", header + "a".repeat(8168), FileKind.TRANSCRIPT),
            Triple("tsv", header + "a".repeat(8169), FileKind.OTHER),
            Triple("tsv", header + "   ", FileKind.OTHER),
            Triple("tsv", "start\tend\ttext\nx\t1\tHi", FileKind.OTHER),
            Triple("tsv", "start\tend\ttext\n0\t2592001000\tHi", FileKind.OTHER),
            Triple("tsv", "id\tname\n0\tHi", FileKind.DOCUMENT),
            Triple("csv", csv + "Hi", FileKind.TRANSCRIPT),
            Triple("csv", csv + "\"open", FileKind.OTHER),
            Triple("csv", "a,b\n1,2", FileKind.DOCUMENT),
            Triple("html", html + "Hi</div></div></div></div>", FileKind.TRANSCRIPT),
            Triple("html", html, FileKind.OTHER),
            Triple("html", "<p>Hi</p>", FileKind.DOCUMENT),
        )) {
            for (transcripts in listOf(true, false)) for (other in listOf(true, false)) {
                val kinds = FolderKinds(documents = !transcripts, transcripts = transcripts, other = other)
                val enabled = if (expected == FileKind.TRANSCRIPT) transcripts else expected == FileKind.DOCUMENT && !transcripts
                val mode = if (enabled) DeliveryMode.CONTENT else if (other) DeliveryMode.METADATA_ONLY else DeliveryMode.IGNORE
                assertEquals(expected to mode, classifyFile(ext, text.length.toLong(), false, text.toByteArray(), kinds, list))
            }
        }
    }
}

/** What a line says: its event, its name or `old -> new`, and any text it carries. */
private typealias Sent = Triple<String, String, String?>

/** A file with a note's name that holds something else, so only its details go. */
private const val NOT_TEXT = "not text\u0000"

private val RETRY_STEPS_MS = listOf(30_000L, 120_000L, 300_000L, 900_000L, 1_800_000L)

/**
 * A folder that is on, with [text] in `a.md` already in the journal. Android's own storage gives a
 * renamed file a new id, other providers may keep it.
 */
private class NoteFolder(text: String, private val keepIds: Boolean = true) {
    private val tree = "content://tree/primary:Notes"
    private val dir = Files.createTempDirectory("folder-notes-").toFile().apply { deleteOnExit() }
    val ledger = File(dir, "ledger.json")
    private var nextId = 0
    val clock = TestClock(1_795_689_610_000L)
    val fs = FakeFolderFs().apply { goneIsUnknown = !keepIds }
    var engine = FolderEngine(ledger, fs, clock)
    val id = (engine.beginSetup(tree, "Notes", "Notes", "primary:Notes") as BeginSetupResult.Started).folderId

    init {
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        save("a.md", text)
        assertEquals(listOf(Sent("added", "a.md", text)), take())
    }

    fun write(name: String, text: String, ms: Long = clock.nowMs()) {
        val known = fs.trees[tree]?.get(name)?.documentId
        fs.put(tree, name, text.toByteArray(), ms, known ?: if (keepIds) "id:${nextId++}" else "doc:$name")
    }

    /** Save a file, then look once it has settled. */
    fun save(name: String, text: String, ms: Long = clock.nowMs()) {
        write(name, text, ms)
        look()
    }

    fun rename(from: String, to: String) = fs.rename(tree, from, to, keepIds)

    fun remove(name: String) = fs.remove(tree, name)

    fun look() {
        clock.advanceMs(5_000L)
        engine.scanAll()
    }

    /** A look that couldn't read all of the folder. */
    fun lookPartly() {
        fs.walkComplete = false
        look()
        fs.walkComplete = true
    }

    fun nextWindow() = clock.advanceMs(310_000L)

    fun reopen() {
        engine = FolderEngine(ledger, fs, clock)
    }

    /** Open the list as an earlier version saved it, without the time of the last note change. */
    fun reopenEarlierList(waiting: List<PendingEvent> = engine.folderById(id)!!.pending.toList()) {
        engine.folderById(id)!!.pending.apply {
            clear()
            addAll(waiting)
        }
        engine.save()
        ledger.writeText(ledger.readText().replace(Regex(""","last_note_ms":(null|[0-9]+)"""), ""))
        reopen()
    }

    /** What the app saved, as it is in the file. */
    fun saved(): String = ledger.readText()

    /** The next upload, prepared as the app does. A part that no longer matches its file can't go. */
    fun nextOrNull(): SegmentDelivery? = engine.nextDelivery(false)?.also { prepare(it) }

    fun next(): SegmentDelivery = checkNotNull(nextOrNull())

    fun prepare(segment: SegmentDelivery): PreparedFolderUpload {
        val parts = segment.contentFiles.mapIndexed { index, file ->
            val bytes = file.notePayload?.toByteArray()
                ?: checkNotNull(fs.find(tree, file.documentId, file.relPath)?.bytes) { "${file.relPath} is gone" }
            val hash = sha256Hex(bytes)
            if (file.notePayload == null) assertEquals(file.contentHash, hash, "${file.relPath} has changed")
            val name = "c_0${index + 1}.${extensionLower(file.relPath)}"
            StagedPartPayload(file.eventId, name, hash, mediaTypeForPartName(name), bytes.size.toLong()) {
                ByteArrayInputStream(bytes)
            }
        }
        return prepareFolderUpload(segment, parts)
    }

    fun delivered(segment: SegmentDelivery): List<Sent> {
        engine.recordOutcome(segment, DeliveryOutcome.Delivered)
        return segment.events.map { ev ->
            Sent(ev.verb.wire, listOfNotNull(ev.previousPath, ev.relPath).joinToString(" -> "), ev.notePayload)
        }
    }

    /** Everything that goes once the current window closes, in order. */
    fun take(): List<Sent> {
        nextWindow()
        return takeNow()
    }

    /** Everything that can go already. */
    fun takeNow(): List<Sent> {
        val out = ArrayList<Sent>()
        var segment = nextOrNull()
        while (segment != null) {
            out.addAll(delivered(segment))
            segment = nextOrNull()
        }
        return out
    }
}

class FolderNoteChangesTest {
    @Test
    fun bringingInOlderFilesLeavesAPausedFolderPausedAndAnOffOneOff() {
        val tree = "content://tree/primary:Notes"
        val clock = TestClock(1_795_689_610_000L)
        val ledger = tempLedger()
        val fs = FakeFolderFs()
        fs.put(tree, "old.md", "old\n".toByteArray(), clock.nowMs() - 7 * 86_400_000L)
        var engine = FolderEngine(ledger, fs, clock)
        val id = (engine.beginSetup(tree, "Notes", "Notes", "primary:Notes") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        fun takeAll(): List<String> {
            engine.scanAll()
            clock.advanceMs(310_000L)
            return generateSequence { engine.nextDelivery(false) }.flatMap { segment ->
                engine.recordOutcome(segment, DeliveryOutcome.Delivered)
                segment.events.map { it.relPath }
            }.toList()
        }
        assertEquals(emptyList<String>(), takeAll())

        assertTrue(engine.pauseFolder(id))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        repeat(2) {
            assertEquals(FolderMode.PAUSED, engine.folderById(id)!!.mode)
            assertEquals(emptyList<String>(), takeAll())
            engine = FolderEngine(ledger, fs, clock)
        }
        assertTrue(engine.resumeFolder(id))
        assertEquals(listOf("old.md"), takeAll())

        assertTrue(engine.turnOffFolder(id))
        fs.put(tree, "new.md", "new\n".toByteArray(), clock.nowMs())
        engine.confirmFolder(id, FolderSpan.ALL)
        assertEquals(FolderMode.OFF, engine.folderById(id)!!.mode)
        assertEquals(emptyList<String>(), takeAll())
    }

    @Test
    fun aNoteRenamedAndEditedBeforeTheNextLookSendsItsNewText() = with(NoteFolder("one\n")) {
        save("plain.md", "same\n")
        take()

        fs.reads.clear()
        fs.hashes = 0
        rename("a.md", "b.md")
        rename("plain.md", "moved.md")
        save("b.md", "one\ntwo\n")
        assertEquals(listOf("b.md"), fs.reads, "only the edited note is read")
        assertEquals(0, fs.hashes)
        reopen()
        look()
        nextWindow()
        val segment = next()
        val lines = prepare(segment).activityBytes.toString(Charsets.UTF_8)
            .trim().lines().map { parseJson(it) as Map<*, *> }
        assertEquals(2, lines.size)
        assertEquals("renamed", lines[0]["event"])
        assertEquals("a.md", lines[0]["previous_path"])
        assertEquals("b.md", lines[0]["path"])
        assertEquals("c_01.md", lines[0]["part"])
        assertEquals(sha256Hex("one\ntwo\n".toByteArray()), lines[0]["content_hash"])
        assertEquals("plain.md", lines[1]["previous_path"])
        assertNull(lines[1]["part"], "a plain rename carries no text")
        delivered(segment)

        reopen()
        look()
        assertEquals(emptyList<Sent>(), take())
        save("b.md", "one\ntwo\nthree\n")
        assertEquals(listOf(Sent("edited", "b.md", "one\ntwo\nthree\n")), take())
    }

    @Test
    fun aRenamedAndEditedFileWithANewIdIsARemovalAndANewNote() = with(NoteFolder("one\n", keepIds = false)) {
        rename("a.md", "b.md")
        save("b.md", "one\ntwo\n")
        assertEquals(listOf(Sent("added", "b.md", "one\ntwo\n"), Sent("removed", "a.md", null)), take())
    }

    @Test
    fun aWaitingEditGoesWithTheNoteWhenItIsRenamed() {
        for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            save("a.md", "two\n")
            nextWindow()
            fs.reads.clear()
            rename("a.md", "b.md")
            look()
            assertEquals(emptyList<String>(), fs.reads)
            assertEquals(listOf(Sent("renamed", "a.md -> b.md", "two\n")), take())
        }
    }

    @Test
    fun anEditAfterARenameGoesInItsLineOrAfterIt() = with(NoteFolder("one\n")) {
        rename("a.md", "b.md")
        look()
        save("b.md", "two\n")
        assertEquals(listOf(Sent("renamed", "a.md -> b.md", "two\n")), take())

        // An edit in a later window goes after the rename.
        rename("b.md", "a.md")
        look()
        nextWindow()
        save("a.md", "2\n")
        assertEquals(listOf(Sent("renamed", "b.md -> a.md", null), Sent("edited", "a.md", "2\n")), take())

        // Taking the edit back leaves the rename.
        rename("a.md", "b.md")
        look()
        save("b.md", "three\n")
        save("b.md", "2\n")
        assertEquals(listOf(Sent("renamed", "a.md -> b.md", null)), take())
    }

    @Test
    fun whatHappensAtTheOldNameStaysInOrderWithARename() {
        for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            // Something new at the old name, then an edit at the new one.
            rename("a.md", "b.md")
            look()
            save("a.md", "new\n")
            nextWindow()
            save("b.md", "two\n")
            assertEquals(
                listOf(Sent("renamed", "a.md -> b.md", null), Sent("added", "a.md", "new\n"), Sent("edited", "b.md", "two\n")),
                take(),
            )

            // Renamed away and back: nothing is new.
            rename("b.md", "c.md")
            look()
            rename("c.md", "b.md")
            look()
            assertEquals(emptyList<Sent>(), take())

            // Renamed, then gone before that went: the journal knows the old name.
            rename("b.md", "c.md")
            look()
            remove("c.md")
            look()
            assertEquals(listOf(Sent("removed", "b.md", null)), take())

            // Gone, back and renamed before any of it went.
            remove("a.md")
            look()
            save("a.md", "back\n")
            rename("a.md", "d.md")
            look()
            assertEquals(listOf(Sent("removed", "a.md", null), Sent("added", "d.md", "back\n")), take())
        }
    }

    @Test
    fun twoNotesThatSwapNamesBothKeepTheirText() {
        for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            save("c.md", "three\n")
            take()
            for ((from, to) in listOf("a.md" to "tmp.md", "c.md" to "a.md", "tmp.md" to "c.md")) {
                rename(from, to)
                look()
            }
            save("c.md", "one, edited\n")
            save("a.md", "three, edited\n")
            assertEquals(
                listOf(
                    Sent("renamed", "a.md -> c.md", null),
                    Sent("renamed", "c.md -> a.md", "three, edited\n"),
                    Sent("edited", "c.md", "one, edited\n"),
                ),
                take(),
            )
        }
    }

    @Test
    fun aNoteRenamedOntoADeletedOneGoesAfterThatRemoval() {
        for (editedFirst in listOf(true, false)) for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            save("c.md", "three\n")
            take()
            rename("a.md", "b.md")
            look()
            if (editedFirst) save("b.md", "one, edited\n")
            remove("c.md")
            look()
            nextWindow()
            rename("b.md", "c.md")
            look()
            if (!editedFirst) save("c.md", "one, edited\n")
            assertEquals(
                listOf(
                    Sent("renamed", "a.md -> c.md", null),
                    Sent("removed", "c.md", null),
                    Sent("edited", "c.md", "one, edited\n"),
                ),
                take(),
            )
        }
    }

    @Test
    fun aNewNoteRenamedOntoANameJustLeftEndsThere() {
        for (keepIds in listOf(true, false)) {
            for (inALaterWindow in listOf(false, true)) with(NoteFolder("one\n", keepIds)) {
                save("n.md", "new\n")
                if (inALaterWindow) nextWindow()
                remove("a.md")
                look()
                rename("n.md", "a.md")
                look()
                assertEquals(listOf(Sent("removed", "a.md", null), Sent("added", "a.md", "new\n")), take())
            }

            with(NoteFolder("one\n", keepIds)) {
                save("n.md", "new\n")
                save("a.md", "one, edited\n")
                rename("a.md", "aside.md")
                look()
                rename("n.md", "a.md")
                look()
                assertEquals(
                    listOf(Sent("renamed", "a.md -> aside.md", "one, edited\n"), Sent("added", "a.md", "new\n")),
                    take(),
                )
            }
        }
    }

    @Test
    fun aDeletedNoteStaysDeletedWhateverHadItsNameSince() {
        for (keepIds in listOf(true, false)) {
            with(NoteFolder("one\n", keepIds)) {
                remove("a.md")
                look()
                save("a.md", "new\n")
                save("a.md", "new, edited\n")
                remove("a.md")
                look()
                assertEquals(listOf(Sent("removed", "a.md", null)), take())
            }

            // Another note's edit and undo at that name.
            with(NoteFolder("one\n", keepIds)) {
                save("c.md", "three\n")
                take()
                remove("c.md")
                look()
                rename("a.md", "c.md")
                look()
                save("c.md", "one, edited\n")
                save("c.md", "one\n")
                assertEquals(listOf(Sent("removed", "c.md", null), Sent("renamed", "a.md -> c.md", null)), take())
            }

            // Renamed, then deleted while something else is at the old name.
            for (olderCopy in listOf(false, true)) with(NoteFolder("one\n", keepIds)) {
                val saved = clock.nowMs()
                rename("a.md", "b.md")
                look()
                remove("b.md")
                save("a.md", "other\n", if (olderCopy) saved else clock.nowMs())
                if (!olderCopy) {
                    remove("a.md")
                    look()
                }
                val added = if (olderCopy) listOf(Sent("added", "a.md", "other\n")) else emptyList<Sent>()
                assertEquals(listOf(Sent("removed", "a.md", null)) + added, take())
            }
        }
    }

    /** Some storage uses a file's path as its id, and says plainly when nothing is there. */
    private fun folderWithPathIds(): NoteFolder =
        NoteFolder("one\n", keepIds = false).apply { fs.goneIsUnknown = false }

    @Test
    fun aWaitingNoteThatMovesJustBeforeASendLeavesNothingBehind() {
        with(folderWithPathIds()) {
            save("n.md", "new\n")
            nextWindow()
            save("n.md", "new, edited\n")
            rename("n.md", "moved.md")
            assertNull(engine.nextDelivery(false))
            rename("a.md", "n.md")
            look()
            assertEquals(
                listOf(Sent("added", "moved.md", "new, edited\n"), Sent("renamed", "a.md -> n.md", null)),
                take(),
            )

            // The same when the last look couldn't read all of the folder. The moved note has text the
            // journal hasn't had, so it is a new one.
            save("n.md", "one, edited\n")
            lookPartly()
            nextWindow()
            rename("n.md", "again.md")
            assertNull(engine.nextDelivery(false))
            look()
            assertEquals(listOf(Sent("added", "again.md", "one, edited\n"), Sent("removed", "n.md", null)), take())

            // An undone edit doesn't come back when the note moves again.
            rename("again.md", "b.md")
            look()
            nextWindow()
            save("b.md", "undone\n")
            lookPartly()
            write("b.md", "one, edited\n")
            rename("b.md", "d.md")
            assertNull(engine.nextDelivery(false))
            look()
            assertEquals(listOf(Sent("added", "d.md", "one, edited\n"), Sent("removed", "again.md", null)), take())

            // A note deleted then goes by the name the journal knows.
            rename("d.md", "e.md")
            look()
            save("e.md", "last\n")
            lookPartly()
            nextWindow()
            remove("e.md")
            assertNull(engine.nextDelivery(false))
            look()
            assertEquals(listOf(Sent("removed", "d.md", null)), take())

            // A document's waiting change leaves nothing either.
            save("a.pdf", "%PDF-1.4")
            take()
            save("a.pdf", "%PDF-1.4 more")
            clock.advanceMs(3_900_000L)
            look()
            assertEquals(1, engine.pendingCount())
            lookPartly()
            rename("a.pdf", "b.pdf")
            assertNull(engine.nextDelivery(false))
            look()
            assertEquals(listOf(Sent("removed", "a.pdf", null), Sent("added", "b.pdf", null)), take())
        }

        // A new note is at the old name, so the journal's copy is no longer the moved one's.
        with(folderWithPathIds()) {
            rename("a.md", "b.md")
            look()
            save("a.md", "new\n")
            lookPartly()
            nextWindow()
            rename("b.md", "c.md")
            assertEquals(listOf(Sent("added", "a.md", "new\n")), delivered(next()))
            look()
            assertEquals(listOf(Sent("added", "c.md", "one\n")), take())
        }
    }

    @Test
    fun aFileReplacedUnderItsNameStillGoes() {
        for (partly in listOf(false, true)) with(NoteFolder("one\n")) {
            // Another app can save a file by putting a new one in its place, which has its own id.
            fun replace(name: String, text: String) {
                remove(name)
                write(name, text)
                if (partly) lookPartly() else look()
            }
            save("a.md", "two\n")
            nextWindow()
            replace("a.md", "three\n")
            assertEquals(listOf(Sent("edited", "a.md", "two\n"), Sent("edited", "a.md", "three\n")), take())

            rename("a.md", "b.md")
            look()
            nextWindow()
            replace("b.md", "four\n")
            assertEquals(listOf(Sent("renamed", "a.md -> b.md", null), Sent("edited", "b.md", "four\n")), take())
        }
    }

    @Test
    fun whatAnEarlierVersionLeftBehindHoldsNothing() {
        for (keepIds in listOf(true, false)) {
            // Renamed and back, both kept. The note had the other name only for a moment.
            for (partly in listOf(false, true)) with(NoteFolder("one\n", keepIds)) {
                rename("a.md", "b.md")
                look()
                val there = engine.folderById(id)!!.pending.last()
                rename("b.md", "a.md")
                look()
                val now = clock.nowMs()
                val back = there.copy(id = "back", relPath = "a.md", previousPath = "b.md", eventMs = now, observedMs = now)
                reopenEarlierList(listOf(there, back))
                nextWindow()
                write("a.md", "two\n")
                if (partly) lookPartly() else look()
                assertEquals(listOf(Sent("renamed", "b.md -> a.md", null), Sent("edited", "a.md", "two\n")), take())
                assertEquals(0, engine.pendingCount())
            }

            // Edited, then renamed: the text stayed at the old name.
            with(NoteFolder("one\n", keepIds)) {
                save("a.md", "two\n")
                val edit = engine.folderById(id)!!.pending.last()
                rename("a.md", "b.md")
                look()
                val renamed = engine.folderById(id)!!.pending.last()
                reopenEarlierList(listOf(edit, renamed.copy(delivery = DeliveryMode.METADATA_ONLY, notePayload = null)))
                nextWindow()
                look()
                assertEquals(listOf(Sent("renamed", "a.md -> b.md", null), Sent("edited", "b.md", "two\n")), take())
                assertEquals(0, engine.pendingCount())
            }

            // Any other file renamed twice: its first rename stayed at the name it had for a moment.
            for (type in listOf("pdf", "png")) with(NoteFolder("one\n", keepIds)) {
                save("a.$type", "bytes")
                take()
                rename("a.$type", "b.$type")
                look()
                val first = engine.folderById(id)!!.pending.single()
                rename("b.$type", "c.$type")
                look()
                val last = engine.folderById(id)!!.pending.single()
                val now = clock.nowMs()
                val second = last.copy(id = "second", previousPath = "b.$type", eventMs = now, observedMs = now)
                reopenEarlierList(listOf(first, second))
                look()
                assertEquals(listOf(Sent("renamed", "b.$type -> c.$type", null)), take())
                assertEquals(0, engine.pendingCount())
            }

            // The same for a document, with something new at its old name since.
            with(NoteFolder("one\n", keepIds)) {
                save("a.pdf", "%PDF-1.4 v1")
                take()
                save("a.pdf", "%PDF-1.4 v2")
                clock.advanceMs(3_900_000L)
                look()
                val revised = engine.folderById(id)!!.pending.single()
                rename("a.pdf", "b.pdf")
                look()
                val renamed = engine.folderById(id)!!.pending.single { it.verb == ActivityVerb.RENAMED }
                reopenEarlierList(listOf(revised, renamed))
                nextWindow()
                save("a.pdf", "%PDF-1.4 new")
                assertEquals(
                    setOf(
                        Sent("renamed", "a.pdf -> b.pdf", null),
                        Sent("revised", "b.pdf", null),
                        Sent("added", "a.pdf", null),
                    ),
                    take().toSet(),
                )
            }
        }
    }

    @Test
    fun aNewerNoteAnEarlierVersionSentFirstSurvivesTheOldOnesRemoval() = with(NoteFolder("one\n")) {
        rename("a.md", "b.md")
        look()
        nextWindow()
        save("a.md", "new\n")
        val folder = engine.folderById(id)!!
        folder.pending.removeAll { it.verb != ActivityVerb.RENAMED }
        folder.files["a.md"] = folder.files.getValue("a.md").copy(deliveredToJournal = true)
        remove("b.md")
        look()
        assertEquals(emptyList<Sent>(), take())
    }

    @Test
    fun aNewlyPairedJournalGetsANoteWhoseRenameWasWaiting() {
        for (sentBeforeSetup in listOf(false, true)) with(NoteFolder("one\n")) {
            rename("a.md", "b.md")
            look()
            engine.restartSetup()
            if (sentBeforeSetup) assertEquals(listOf(Sent("renamed", "a.md -> b.md", null)), take())
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
            assertEquals(listOf(Sent("added", "b.md", "one\n")), take())
        }
    }

    @Test
    fun importProgressFinishesWhenAWaitingFileChanges() {
        fun finishes(text: String, sent: List<Sent>, change: NoteFolder.() -> Unit) = with(folderWithPathIds()) {
            // It is the only file left to bring in.
            remove("a.md")
            look()
            take()
            write("old.md", text, clock.nowMs() - 86_400_000L)
            engine.restartSetup()
            engine.confirmFolder(id, FolderSpan.ALL)
            assertEquals(1L, engine.folderById(id)!!.backfillTotal)
            change()
            look()
            assertEquals(sent, take())
            assertEquals(0L, engine.folderById(id)!!.backfillTotal)
        }
        finishes("old\n", listOf(Sent("added", "new.md", "old\n"))) { rename("old.md", "new.md") }
        finishes("old\n", listOf(Sent("added", "old.md", "edited\n"))) {
            write("old.md", "edited\n", clock.nowMs() - 86_399_000L)
        }
        // Renamed just before it goes, which leaves nothing waiting until the next look.
        finishes("old\n", listOf(Sent("added", "new.md", "old\n"))) {
            rename("old.md", "new.md")
            assertNull(engine.nextDelivery(false))
        }
        // A document that is edited, can only go as details, or isn't taken in any more.
        finishes(longNote(2), listOf(Sent("added", "old.md", null))) { write("old.md", longNote(2) + "more\n") }
        finishes(longNote(2), listOf(Sent("edited", "old.md", null))) { write("old.md", NOT_TEXT) }
        finishes(longNote(2), emptyList<Sent>()) {
            engine.setKinds(id, FolderKinds(other = false))
            write("old.md", NOT_TEXT)
        }
    }

    @Test
    fun aNewNoteAtTheOldNameWaitsForARenameThatIsLeftOut() = with(NoteFolder("one\n", keepIds = false)) {
        rename("a.md", "b.md")
        look()
        save("b.md", "two\n")
        save("a.md", "new\n")
        nextWindow()
        rename("b.md", "aside.md")
        assertNull(engine.nextDelivery(false))
        rename("aside.md", "b.md")
        assertEquals(listOf(Sent("renamed", "a.md -> b.md", "two\n"), Sent("added", "a.md", "new\n")), take())

        // An earlier removal that has to try again holds the two after it.
        remove("b.md")
        look()
        nextWindow()
        val removal = next()
        engine.recordOutcome(removal, DeliveryOutcome.Hold)
        rename("a.md", "b.md")
        look()
        save("a.md", "newer\n")
        nextWindow()
        engine.folderById(id)!!.pending.replaceAll { ev ->
            if (ev.id == removal.events.single().id) ev.copy(retryAtMs = clock.nowMs() + 60_000L) else ev
        }
        assertNull(engine.nextDelivery(false))
        assertEquals(
            listOf(
                Sent("removed", "b.md", null),
                Sent("renamed", "a.md -> b.md", null),
                Sent("added", "a.md", "newer\n"),
            ),
            take(),
        )
    }

    @Test
    fun aNoteRenamedAfterTheLookStillSendsWhatWasWaiting() {
        for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            // A file that keeps its id is still found, so its text goes under the name it had.
            save("a.md", "two\n")
            nextWindow()
            rename("a.md", "b.md")
            assertEquals(if (keepIds) listOf(Sent("edited", "a.md", "two\n")) else emptyList<Sent>(), takeNow())
            look()
            assertEquals(listOf(Sent("renamed", "a.md -> b.md", if (keepIds) null else "two\n")), take())

            // The same for a note the journal hasn't had yet.
            save("fresh.md", "first\n")
            nextWindow()
            rename("fresh.md", "kept.md")
            assertEquals(if (keepIds) listOf(Sent("added", "fresh.md", "first\n")) else emptyList<Sent>(), takeNow())
            look()
            val renamed = Sent("renamed", "fresh.md -> kept.md", null)
            assertEquals(listOf(if (keepIds) renamed else Sent("added", "kept.md", "first\n")), take())

            // Part of the folder can't be read, so the next look couldn't say where it went.
            save("b.md", "three\n")
            nextWindow()
            lookPartly()
            remove("b.md")
            assertNull(engine.nextDelivery(false))
            assertEquals(if (keepIds) 0 else 1, engine.pendingCount())
        }
    }

    @Test
    fun aDetailsOnlyFileRenamedAndEditedKeepsItsRename() = with(NoteFolder("one\n")) {
        save("a.zip", "zip")
        take()
        rename("a.zip", "b.zip")
        save("b.zip", "zip, longer")
        assertEquals(listOf(Sent("edited", "b.zip", null), Sent("renamed", "a.zip -> b.zip", null)), take())
    }

    @Test
    fun aRenamedNoteStillBeingWrittenIsNotARemoval() = with(NoteFolder("one\n")) {
        rename("a.md", "b.md")
        write("b.md", "two\n")
        engine.scanAll()
        look()
        assertEquals(listOf(Sent("renamed", "a.md -> b.md", "two\n")), take())
    }

    @Test
    fun aDeliveredDocumentRenamedAndEditedKeepsItsOneHourWait() = with(NoteFolder("one\n")) {
        save("draft.pdf", "%PDF-1.4 v1")
        take()
        rename("draft.pdf", "final.pdf")
        save("final.pdf", "%PDF-1.4 v2")
        assertEquals(listOf(Sent("renamed", "draft.pdf -> final.pdf", null)), take())
        clock.advanceMs(3_600_000L)
        look()
        assertEquals(listOf(Sent("revised", "final.pdf", null)), take())

        // A revision already waiting follows its document.
        save("final.pdf", "%PDF-1.4 v3")
        clock.advanceMs(3_900_000L)
        look()
        rename("final.pdf", "sent.pdf")
        look()
        assertEquals(listOf(Sent("renamed", "final.pdf -> sent.pdf", null), Sent("revised", "sent.pdf", null)), take())
    }

    @Test
    fun noteUndoRequiresExactTextAndKeepsTheChangedBytes() {
        val cases = listOf(
            "" to "",
            "" to "\n",
            "a" to "",
            "a" to "a\n",
            "a\n" to "a\n\n",
            "a\nb\n" to "a\r\nb\r\n",
            "a\n" to "a\r",
            "café\n" to "cafe\u0301\n",
            "x\n".repeat(501) to "y\n".repeat(501),
        )
        for ((before, after) in cases) {
            with(NoteFolder(before)) {
                save("a.md", "temporary")
                save("a.md", after)
                nextWindow()
                if (before == after) {
                    assertNull(nextOrNull())
                } else {
                    val edit = next()
                    val part = prepare(edit).companionParts.single()
                    assertTrue(part.openStream().use { it.readBytes() }.contentEquals(after.toByteArray()))
                    assertEquals(listOf(Sent("edited", "a.md", after)), delivered(edit))
                    assertNull(nextOrNull())
                }
            }
        }
    }

    @Test
    fun anEditUndoneInALaterWindowEndsOnTheRestoredText() = with(NoteFolder("A\n")) {
        // Undone in the same window: nothing to say.
        save("a.md", "B\n")
        save("a.md", "A\n")
        assertEquals(emptyList<Sent>(), take())

        save("a.md", "B\n")
        nextWindow()
        save("a.md", "A\n")
        save("other.md", "newest\n")
        reopen()
        nextWindow()

        // The edit is waiting to try again: its undo waits with it, others go on.
        val newest = next()
        assertEquals("other.md", newest.events.single().relPath)
        delivered(newest)
        val edit = next()
        assertEquals("B\n", edit.events.single().notePayload)
        engine.recordOutcome(edit, DeliveryOutcome.Hold)
        assertNull(engine.nextDelivery(false))
        assertFalse(engine.hasReadyDelivery(false))

        assertEquals(listOf(Sent("edited", "a.md", "B\n"), Sent("edited", "a.md", "A\n")), take())
        reopen()
        look()
        assertEquals(emptyList<Sent>(), take())
    }

    @Test
    fun aNoteInAWindowThatKeepsFailingGoesOnItsOwnInOrder() = with(NoteFolder("A\n")) {
        save("a.md", "B\n")
        save("bad.pdf", "%PDF-1.4")
        nextWindow()
        save("a.md", "A\n")
        nextWindow()
        for (step in RETRY_STEPS_MS) {
            val both = next()
            assertEquals(listOf("a.md", "bad.pdf"), both.events.map { it.relPath })
            engine.recordOutcome(both, DeliveryOutcome.Hold)
            assertNull(engine.nextDelivery(false), "the undo waits")
            clock.advanceMs(step)
        }
        for (text in listOf("B\n", "A\n")) {
            assertEquals(listOf(Sent("edited", "a.md", text)), delivered(next()))
        }
        assertEquals(listOf(Sent("added", "bad.pdf", null)), take())
    }

    @Test
    fun aNewNoteIsntHeldByAFailingWindowTwoChangesBack() = with(NoteFolder("one\n")) {
        save("c.md", "three\n")
        take()
        save("bad.pdf", "%PDF-1.4")
        remove("c.md")
        look()
        rename("a.md", "c.md")
        look()
        nextWindow()
        save("a.md", "new\n")
        nextWindow()
        for (step in RETRY_STEPS_MS) {
            val all = next()
            assertEquals(3, all.events.size)
            engine.recordOutcome(all, DeliveryOutcome.Hold)
            clock.advanceMs(step)
        }
        val names = ArrayList<String>()
        var segment = nextOrNull()
        while (segment != null) {
            val paths = segment.events.map { it.relPath }
            names.addAll(paths)
            val outcome = if ("bad.pdf" in paths) DeliveryOutcome.Hold else DeliveryOutcome.Delivered
            engine.recordOutcome(segment, outcome)
            segment = nextOrNull()
        }
        assertEquals(listOf("c.md", "c.md", "a.md", "bad.pdf"), names)
    }

    @Test
    fun anOlderCopyPutBackIsNewerThanWhatTheJournalHas() = with(NoteFolder("A\n")) {
        val first = clock.nowMs() - 60_000L
        save("a.md", "B\n")
        nextWindow()
        val edit = next()
        delivered(edit)
        var held = edit.events.single().eventMs
        val second = clock.nowMs() - 300_000L
        for ((text, ms) in listOf("A\n" to first, "B\n" to second)) {
            if (text == "A\n") reopenEarlierList()
            save("a.md", text, ms)
            nextWindow()
            val copy = next()
            val event = copy.events.single()
            assertEquals(text, event.notePayload)
            assertTrue(event.eventMs > held)
            assertEquals(clock.stampAt(event.eventMs).window(), copy.window)
            held = event.eventMs
            delivered(copy)
        }

        // Moved out and back with its own time, before its removal has gone.
        remove("a.md")
        look()
        save("a.md", "B\n", second)
        assertEquals(listOf(Sent("removed", "a.md", null), Sent("added", "a.md", "B\n")), take())
    }

    @Test
    fun aRestoredCopyWithAnOlderFileTimeGoesAfterTheEditItUndoes() = with(NoteFolder("A\n")) {
        val saved = clock.nowMs()
        nextWindow()
        save("a.md", "B\n")
        nextWindow()
        save("a.md", "A\n", saved)
        assertEquals(listOf(Sent("edited", "a.md", "B\n"), Sent("edited", "a.md", "A\n")), take())
    }

    @Test
    fun aNoteDeletedAndPutBackEndsInTheJournal() = with(NoteFolder("A\n")) {
        remove("a.md")
        look()
        nextWindow()
        save("a.md", "A\n")
        assertEquals(listOf(Sent("removed", "a.md", null), Sent("added", "a.md", "A\n")), take())
    }

    @Test
    fun aNoteWithoutStoredTextGivesWayToANewerOne() = with(NoteFolder("A\n")) {
        save("a.md", "couldn't be read\n")
        reopenEarlierList(engine.folderById(id)!!.pending.map { it.copy(notePayload = null) })
        assertNull(engine.folderById(id)!!.pending.single().notePayload)
        nextWindow()
        save("a.md", "B\n")
        assertEquals(listOf(Sent("edited", "a.md", "B\n")), take())
    }

    @Test
    fun aLateReceiptLeavesANewerEditWaiting() {
        for (laterWindow in listOf(false, true)) with(NoteFolder("A\n")) {
            save("a.md", "B\n")
            nextWindow()
            val sending = next()
            save("a.md", "C\n")
            delivered(sending)
            if (laterWindow) nextWindow()
            save("a.md", "B\n")
            val expected = if (laterWindow) listOf(Sent("edited", "a.md", "C\n"), Sent("edited", "a.md", "B\n")) else emptyList<Sent>()
            assertEquals(expected, take(), "the journal ends on the text put back")
        }

        // Put back while the edit is on its way, with a file time from the same window.
        with(NoteFolder("A\n")) {
            val edited = clock.nowMs()
            save("a.md", "B\n")
            nextWindow()
            val sending = next()
            save("a.md", "A\n", edited + 20_000L)
            delivered(sending)
            assertEquals(listOf(Sent("edited", "a.md", "A\n")), take())
        }
    }

    @Test
    fun aChangeSentWithoutAnAnswerIsFollowedNotRewritten() = with(NoteFolder("one\n")) {
        // An undone edit: the journal may have it, so the text goes again.
        save("a.md", "two\n")
        var later = clock.nowMs() + 1_000L
        nextWindow()
        engine.recordOutcome(next(), DeliveryOutcome.Hold)
        save("a.md", "one\n", later)
        assertEquals(listOf(Sent("edited", "a.md", "one\n")), take())

        // A rename with its text: a later edit gets its own line.
        rename("a.md", "b.md")
        save("b.md", "two\n")
        save("a.md", "new\n")
        later = clock.nowMs() + 1_000L
        nextWindow()
        engine.recordOutcome(next(), DeliveryOutcome.Hold)
        save("b.md", "three\n", later)
        assertEquals(
            listOf(
                Sent("renamed", "a.md -> b.md", "two\n"),
                Sent("added", "a.md", "new\n"),
                Sent("edited", "b.md", "three\n"),
            ),
            take(),
        )
    }

    @Test
    fun aChangeSentWithoutAnAnswerIsStillUndoneAfterARename() = with(NoteFolder("one\n")) {
        save("a.md", "two\n")
        nextWindow()
        engine.recordOutcome(next(), DeliveryOutcome.Hold)
        rename("a.md", "b.md")
        look()
        save("b.md", "one\n")
        assertEquals(listOf(Sent("renamed", "a.md -> b.md", "one\n")), take())
    }

    /** Enough prose to count as a document once it has two levels of heading. */
    private fun longNote(headings: Int): String = buildString {
        append("# Part one\n")
        for (n in 1..180) append("This is an ordinary sentence of prose, number $n, in a long note.\n")
        if (headings > 1) append("## Part two\n")
    }

    @Test
    fun aNoteThatWasADocumentForAWhileHoldsNothing() {
        with(NoteFolder("one\n")) {
            save("a.md", longNote(1))
            assertEquals(listOf(Sent("edited", "a.md", longNote(1))), take())

            // Undone before its one-hour wait is over.
            save("a.md", longNote(2))
            assertEquals(FileKind.DOCUMENT, engine.folderById(id)!!.files.getValue("a.md").kind)
            assertEquals(emptyList<Sent>(), take())
            save("a.md", longNote(1))
            clock.advanceMs(3_900_000L)
            look()
            save("other.md", "other\n")
            assertEquals(listOf(Sent("added", "other.md", "other\n")), take())
            assertEquals(0, engine.pendingCount())

            // Undone after it was sent without an answer: the journal may have it.
            save("a.md", longNote(2))
            clock.advanceMs(3_900_000L)
            look()
            engine.recordOutcome(next(), DeliveryOutcome.Hold)
            save("a.md", longNote(1))
            assertEquals(listOf(Sent("edited", "a.md", longNote(1))), take())
        }

        // Never sent, and cut short in a later window.
        with(NoteFolder("one\n")) {
            save("draft.md", longNote(2))
            save("beside.md", "beside\n")
            nextWindow()
            save("draft.md", "short\n")
            assertEquals(listOf(Sent("added", "draft.md", "short\n"), Sent("added", "beside.md", "beside\n")), take())
        }
    }

    @Test
    fun aChangeLeftForALongerVersionOfANoteHoldsNothing() {
        // Never sent, and cut short in a later window.
        with(NoteFolder("one\n")) {
            save("draft.md", longNote(2))
            save("beside.md", "beside\n")
            val left = engine.folderById(id)!!.pending.toList()
            nextWindow()
            save("draft.md", "short\n")
            reopenEarlierList(left + engine.folderById(id)!!.pending.last())
            assertEquals(listOf(Sent("added", "draft.md", "short\n"), Sent("added", "beside.md", "beside\n")), take())
        }

        // Sent before, and cut short within the hour. Its wait may be over when the app is updated,
        // and then the change is marked as the note that the file is now.
        val cases = listOf("short\n" to false, "short\n" to true, NOT_TEXT to false)
        for ((shorter, waitOver) in cases) with(NoteFolder(longNote(1))) {
            save("a.md", longNote(2))
            val files = engine.folderById(id)!!.files
            val document = files.getValue("a.md")
            save("a.md", shorter)
            assertEquals(listOf(Sent("edited", "a.md", shorter.takeIf { it != NOT_TEXT })), take())
            files["a.md"] = files.getValue("a.md").copy(
                pendingRevisionSaveMs = document.pendingRevisionSaveMs,
                pendingRevisionHash = document.pendingRevisionHash,
            )
            clock.advanceMs(3_900_000L)
            if (waitOver) {
                look()
                assertEquals(FileKind.NOTE, engine.folderById(id)!!.pending.single().kind)
            }
            reopenEarlierList()
            save("beside.md", "beside\n")
            assertEquals(listOf(Sent("added", "beside.md", "beside\n")), take())
            assertEquals(0, engine.pendingCount())
        }
    }

    @Test
    fun aNoteThatBecameADocumentAndBackEndsInTheJournal() {
        for (backWhileSending in listOf(false, true)) with(NoteFolder(longNote(1))) {
            save("a.md", longNote(2))
            clock.advanceMs(3_900_000L)
            look()
            val sending = next()
            if (backWhileSending) save("a.md", longNote(1))
            assertEquals(listOf(Sent("revised", "a.md", null)), delivered(sending))
            if (!backWhileSending) save("a.md", longNote(1))
            val verb = if (backWhileSending) "edited" else "added"
            assertEquals(listOf(Sent(verb, "a.md", longNote(1))), take())
        }
    }

    @Test
    fun aNoteDeletedOnceItIsADocumentLeavesTheJournal() {
        for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            rename("a.md", "b.md")
            look()
            save("b.md", longNote(2))
            // Something new has its old name, and is gone too before it is sent.
            remove("b.md")
            save("a.md", "new\n")
            remove("a.md")
            look()
            assertEquals(listOf(Sent("removed", "a.md", null)), take())
        }
    }

    @Test
    fun aDocumentGoesAfterTheNoteItWas() {
        for (renamed in listOf(false, true)) {
            for (laterWindow in listOf(false, true)) with(NoteFolder("one\n")) {
                save("a.md", "one\ntwo\n")
                if (laterWindow) {
                    // The note's upload never gets an answer.
                    nextWindow()
                    next()
                }
                save("a.md", longNote(2))
                clock.advanceMs(3_900_000L)
                look()
                if (renamed) {
                    rename("a.md", "b.md")
                    look()
                }
                val note = if (renamed) {
                    Sent("renamed", "a.md -> b.md", "one\ntwo\n")
                } else {
                    Sent("edited", "a.md", "one\ntwo\n")
                }
                val document = Sent("revised", if (renamed) "b.md" else "a.md", null)
                assertEquals(listOf(note, document), take(), "renamed: $renamed, later window: $laterWindow")
            }
        }

        // The note's receipt comes after it became a document.
        with(NoteFolder("one\n")) {
            save("a.md", "one\ntwo\n")
            nextWindow()
            val sending = next()
            save("a.md", longNote(2))
            delivered(sending)
            assertEquals(emptyList<Sent>(), take())
            clock.advanceMs(3_900_000L)
            look()
            assertEquals(listOf(Sent("revised", "a.md", null)), take())
        }
    }

    @Test
    fun aNewNoteGoesAfterTheRemovalOfADocumentWithItsName() {
        for (olderFile in listOf(false, true)) with(NoteFolder("one\n")) {
            val old = clock.nowMs() - 60_000L
            save("a.md", longNote(2))
            clock.advanceMs(3_900_000L)
            look()
            assertEquals(listOf(Sent("revised", "a.md", null)), take())
            remove("a.md")
            look()
            nextWindow()
            save("a.md", "new\n", if (olderFile) old else clock.nowMs())
            assertEquals(listOf(Sent("removed", "a.md", null), Sent("added", "a.md", "new\n")), take())
        }
    }

    @Test
    fun aNewNoteGoesAfterTheRemovalOfAnyFileWithItsName() {
        for (olderFile in listOf(false, true)) with(NoteFolder("one\n")) {
            save("b.md", NOT_TEXT)
            assertEquals(listOf(Sent("added", "b.md", null)), take())
            val old = clock.nowMs()
            remove("b.md")
            look()
            nextWindow()
            save("b.md", "new\n", if (olderFile) old else clock.nowMs())
            assertEquals(listOf(Sent("removed", "b.md", null), Sent("added", "b.md", "new\n")), take())
        }
    }

    @Test
    fun aRenamedDocumentCutDownToANoteGoesAfterItsRename() {
        with(NoteFolder("one\n")) {
            save("draft.md", longNote(2))
            take()
            rename("draft.md", "final.md")
            look()
            nextWindow()
            save("final.md", "short\n")
            nextWindow()
            // Only the first upload goes before the note is deleted.
            assertEquals(listOf(Sent("renamed", "draft.md -> final.md", null)), delivered(next()))
            remove("final.md")
            look()
            assertEquals(listOf(Sent("removed", "final.md", null)), take())
        }

        // A new note at the old name waits for the rename, even in the same upload.
        with(NoteFolder("one\n", keepIds = false)) {
            save("draft.md", longNote(2))
            take()
            rename("draft.md", "final.md")
            look()
            save("draft.md", "new\n")
            nextWindow()
            rename("final.md", "aside.md")
            assertNull(engine.nextDelivery(false))
            rename("aside.md", "final.md")
            assertEquals(
                listOf(Sent("renamed", "draft.md -> final.md", null), Sent("added", "draft.md", "new\n")),
                take(),
            )
        }
    }

    @Test
    fun aWaitingDocumentThatCanOnlyGoAsDetailsHoldsNothing() {
        for ((wasSent, takesOther) in listOf(false to true, true to true, false to false)) with(NoteFolder("one\n")) {
            engine.setKinds(id, FolderKinds(other = takesOther))
            save("essay.md", longNote(2))
            if (wasSent) {
                take()
                save("essay.md", longNote(2) + "more\n")
                clock.advanceMs(3_900_000L)
                look()
                assertTrue(engine.folderById(id)!!.pending.single().isRevision)
            }
            save("beside.md", "beside\n")
            nextWindow()
            save("essay.md", NOT_TEXT)
            val details = if (takesOther) listOf(Sent("edited", "essay.md", null)) else emptyList<Sent>()
            assertEquals(details + Sent("added", "beside.md", "beside\n"), take())
            assertEquals(0, engine.pendingCount())
        }
    }

    @Test
    fun aLongNoteCutShortAndUndoneStillGoesWhenNotesAreOff() {
        for (wasSent in listOf(false, true)) with(NoteFolder("one\n")) {
            engine.setKinds(id, FolderKinds(notes = false, other = false))
            var essay = longNote(2)
            var saved = clock.nowMs()
            save("essay.md", essay)
            if (wasSent) {
                take()
                essay += "more\n"
                saved = clock.nowMs()
                save("essay.md", essay)
                clock.advanceMs(3_900_000L)
                look()
            }
            save("essay.md", "short\n")
            assertEquals(0, engine.pendingCount())
            // The undo gives it its old time back too.
            save("essay.md", essay, saved)
            clock.advanceMs(3_900_000L)
            look()
            assertEquals(listOf(Sent(if (wasSent) "revised" else "added", "essay.md", null)), take())
        }
    }

    @Test
    fun aPictureEditedBeforeItGoesIsSentAsItIsNow() {
        for (fromEarlierVersion in listOf(false, true)) with(NoteFolder("one\n")) {
            save("photo.png", "first")
            val first = engine.folderById(id)!!.pending.toList()
            save("beside.md", "beside\n")
            save("photo.png", "second, cropped")
            if (fromEarlierVersion) {
                reopenEarlierList(first + engine.folderById(id)!!.pending.filter { it.relPath != "photo.png" })
                look()
            }
            nextWindow()
            val sending = next()
            val picture = sending.contentFiles.single { it.relPath == "photo.png" }
            assertEquals(sha256Hex("second, cropped".toByteArray()), picture.contentHash)
            assertEquals(2, delivered(sending).size)
            assertEquals(0, engine.pendingCount())

            // Once sent, a later edit to it isn't.
            save("photo.png", "third")
            assertEquals(emptyList<Sent>(), take())
        }
    }

    @Test
    fun aDocumentAnEarlierVersionRenamedAndEditedAtOnceStillGoes() {
        for (now in listOf(longNote(2) + "more\n", "short\n")) with(NoteFolder("one\n")) {
            save("draft.md", longNote(2))
            save("beside.md", "beside\n")
            rename("draft.md", "final.md")
            look()
            // It kept the first bytes' hash with the new size and time.
            write("final.md", now)
            val files = engine.folderById(id)!!.files
            files["final.md"] = files.getValue("final.md")
                .copy(sizeBytes = now.toByteArray().size.toLong(), modifiedMs = clock.nowMs())
            reopenEarlierList()
            look()
            val text = now.takeIf { it == "short\n" }
            assertEquals(
                setOf(Sent("added", "beside.md", "beside\n"), Sent("added", "final.md", text)),
                take().toSet(),
            )
            assertEquals(0, engine.pendingCount())
        }
    }

    @Test
    fun aDocumentEditUndoneDuringItsUploadHoldsNothingAfterAnUpdate() = with(NoteFolder("one\n")) {
        save("essay.pdf", "%PDF-1.4 v1")
        nextWindow()
        val sending = next()
        save("essay.pdf", "%PDF-1.4 v2")
        val left = engine.folderById(id)!!.pending.single()
        delivered(sending)
        save("essay.pdf", "%PDF-1.4 v1")
        // An earlier version kept the edit's change.
        reopenEarlierList(listOf(left))
        look()
        save("beside.md", "beside\n")
        assertEquals(listOf(Sent("added", "beside.md", "beside\n")), take())
        assertEquals(0, engine.pendingCount())
    }

    @Test
    fun aDocumentAnEarlierVersionSentCanBeCutBackToTheNoteItWas() = with(NoteFolder("one\n")) {
        save("a.md", longNote(2))
        clock.advanceMs(3_900_000L)
        look()
        assertEquals(listOf(Sent("revised", "a.md", null)), take())
        // It kept the text from before.
        val files = engine.folderById(id)!!.files
        files["a.md"] = files.getValue("a.md").copy(lastNoteText = "one\n")
        reopenEarlierList()
        save("a.md", "one\n")
        assertEquals(listOf(Sent("added", "a.md", "one\n")), take())
    }

    @Test
    fun aNoteAnEarlierVersionPutBackGoesAfterItsRemoval() {
        for (editedSince in listOf(false, true)) with(NoteFolder("one\n")) {
            val saved = clock.nowMs()
            remove("a.md")
            nextWindow()
            look()
            save("a.md", "older copy\n", saved)
            // It gave the note its own old time.
            val stamp = clock.stampAt(saved)
            engine.folderById(id)!!.pending.replaceAll { ev ->
                if (ev.verb == ActivityVerb.ADDED) {
                    ev.copy(eventMs = saved, window = stamp.window(), windowEndMs = stamp.windowEndMs())
                } else {
                    ev
                }
            }
            val expected = mutableListOf(Sent("removed", "a.md", null), Sent("added", "a.md", "older copy\n"))
            if (editedSince) {
                nextWindow()
                save("a.md", "newer\n")
                expected.add(Sent("added", "a.md", "newer\n"))
            }
            nextWindow()
            reopenEarlierList()
            assertEquals(expected, take())
        }
    }

    @Test
    fun onlyNamesANoteCanHaveAreRemembered() = with(NoteFolder("one\n")) {
        save("report.pdf", "%PDF-1.4")
        save("b.TXT", "two\n")
        take()
        for (name in listOf("a.md", "b.TXT", "report.pdf")) remove(name)
        look()
        assertEquals(3, take().size)
        val folder = ((parseJson(saved()) as Map<*, *>)["folders"] as List<*>).single() as Map<*, *>
        assertEquals(setOf("a.md", "b.TXT"), (folder["left_names"] as Map<*, *>).keys)
    }

    @Test
    fun aNotePutBackWithItsOldTimeAfterItsRemovalWentIsANewChange() {
        for (gone in listOf("removed", "renamed with text", "removed as a document")) {
            for (offAndOn in listOf(false, true)) with(NoteFolder("one\n")) {
                val case = "$gone, off and on: $offAndOn"
                if (gone == "removed as a document") {
                    save("a.md", longNote(2))
                    clock.advanceMs(3_900_000L)
                    look()
                    take()
                }
                val fileMs = engine.folderById(id)!!.files.getValue("a.md").modifiedMs
                if (gone == "renamed with text") {
                    rename("a.md", "b.md")
                    save("b.md", "one\ntwo\n")
                } else {
                    remove("a.md")
                    look()
                }
                assertEquals(1, take().size, case)

                if (offAndOn) {
                    engine.turnOffFolder(id)
                    engine.turnOnFolder(id)
                }
                reopen()
                val putBack = clock.nowMs()
                write("a.md", "one\n", fileMs)
                if (offAndOn) assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
                look()
                val back = engine.folderById(id)!!.pending.single()
                assertTrue(back.eventMs >= putBack, case)
                assertEquals(listOf(Sent("added", "a.md", "one\n")), take(), case)
                assertFalse("left_names" in saved(), "something is there again")
            }
        }

        // A newly paired journal has seen no name left.
        with(NoteFolder("one\n")) {
            val fileMs = engine.folderById(id)!!.files.getValue("a.md").modifiedMs
            remove("a.md")
            look()
            take()
            engine.restartSetup()
            write("a.md", "one\n", fileMs)
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
            assertEquals(fileMs, engine.folderById(id)!!.pending.single().eventMs)
        }
    }

    @Test
    fun aFileRenamedOrRemovedWhileItIsBeingSentIsSeenAfterItsReceipt() {
        for (keepIds in listOf(true, false)) with(NoteFolder("one\n", keepIds)) {
            save("first.md", "new\n")
            save("gone.md", "short-lived\n")
            nextWindow()
            var sending = next()
            rename("first.md", "second.md")
            remove("gone.md")
            look()
            delivered(sending)
            look()
            assertEquals(
                setOf(Sent("removed", "gone.md", null), Sent("renamed", "first.md -> second.md", null)),
                take().toSet(),
            )

            // The second rename starts from the name the journal has now.
            rename("a.md", "b.md")
            look()
            nextWindow()
            sending = next()
            rename("b.md", "c.md")
            look()
            delivered(sending)
            look()
            assertEquals(listOf(Sent("renamed", "b.md -> c.md", null)), take())

            // A receipt that never comes doesn't hold the rename for good.
            save("c.md", "two\n")
            nextWindow()
            next()
            rename("c.md", "d.md")
            clock.advanceMs(600_000L)
            look()
            assertEquals(listOf(Sent("renamed", "c.md -> d.md", "two\n")), take())
        }
    }

    @Test
    fun textForARenameThatIsBeingSentGoesAfterIt() = with(NoteFolder("one\n")) {
        rename("a.md", "b.md")
        look()
        val renamed = clock.nowMs()
        save("a.md", "new\n")
        nextWindow()
        val sending = next()
        save("b.md", "two\n", renamed + 20_000L)
        assertEquals(listOf(Sent("renamed", "a.md -> b.md", null), Sent("added", "a.md", "new\n")), delivered(sending))
        assertEquals(listOf(Sent("edited", "b.md", "two\n")), take())
    }

    /** A folder with three notes in the journal, whose access was then lost with a change waiting. */
    private inner class LostFolder {
        private val now = 1_795_689_600_000L
        private val oldTree = "content://tree/primary:Notes"
        val newTree = "content://tree/primary:Documents/Notes"
        val clock = TestClock(now)
        val fs = FakeFolderFs()
        val engine = FolderEngine(tempLedger(), fs, clock)
        private val notes = mapOf("todo.md" to "- milk\n", "trip.md" to "# Trip\n", "work/plan.md" to "# Plan\n")
        val id: String
        val record get() = engine.folderById(id)!!

        init {
            for ((name, text) in notes) fs.put(oldTree, name, text.toByteArray(), now - 400_000L)
            id = (engine.beginSetup(oldTree, "Notes", "Notes", "primary:Notes") as BeginSetupResult.Started).folderId
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
            sendAll()
            fs.put(oldTree, "trip.md", "# Trip\nTuesday\n".toByteArray(), now)
            clock.advanceMs(10_000L)
            engine.scanAll()
            fs.walkOverrides[oldTree] = WalkOutcome.PermissionLost
            engine.scanAll()
            assertEquals(FolderAttention.PERMISSION_LOST, record.attention)
        }

        fun sendAll(): List<String> = generateSequence { engine.nextDelivery(appPaused = false) }.flatMap { segment ->
            engine.recordOutcome(segment, DeliveryOutcome.Delivered)
            segment.events.map { "${it.verb.name.lowercase()} ${it.relPath}" }
        }.toList()

        /** Puts the folder's files at its new place, with new times unless [keepTimes]. */
        fun move(keepTimes: Boolean) {
            for ((name, file) in fs.trees.getValue(oldTree)) {
                val modifiedMs = if (keepTimes) file.modifiedMs else clock.nowMs() - 60_000L
                fs.put(newTree, name, file.bytes, modifiedMs, docId = "moved:$name")
            }
        }
    }

    @Test
    fun anotherFolderIsNotTakenForTheOneThatWasLost() {
        for (sharesOneNote in listOf(false, true)) with(LostFolder()) {
            val lost = record
            val waiting = lost.pending.toList()
            assertEquals(1, waiting.size)
            // Many folders have a list with this name, and one file may well be a copy.
            fs.put(newTree, "todo.md", (if (sharesOneNote) "- milk\n" else "- eggs\n").toByteArray(), clock.nowMs() - 60_000L)
            fs.put(newTree, "recipes.md", "# Bread\n".toByteArray(), clock.nowMs() - 60_000L)

            assertFalse(engine.regrantAccess(id, newTree))
            assertEquals(lost.treeUri, record.treeUri)
            assertEquals(FolderAttention.PERMISSION_LOST, record.attention)
            assertEquals(waiting, record.pending)

            val other = engine.beginSetup(newTree, "Notes", "Documents › Notes", "primary:Documents/Notes")
            assertTrue((other as BeginSetupResult.Started).folderId != id)
            assertEquals(FolderMode.SETTING_UP, engine.folderById(other.folderId)!!.mode)
            assertFalse(engine.regrantAccess(id, newTree), "it is a folder of its own now")
        }
    }

    @Test
    fun aFolderFoundAtItsNewPlaceKeepsItsHistory() {
        for (keepTimes in listOf(true, false)) with(LostFolder()) {
            move(keepTimes)
            fs.put(newTree, "new.md", "# New\n".toByteArray(), clock.nowMs() - 60_000L)
            assertTrue(engine.regrantAccess(id, newTree))
            assertNull(record.attention)
            engine.scanAll()
            clock.advanceMs(310_000L)
            assertEquals(setOf("edited trip.md", "added new.md"), sendAll().toSet())
        }
    }

    /** Whether a folder set up with [files] counts as the one with the files [there]. An `old-` file is from before its range. */
    private fun countsAsTheSame(
        files: Set<String>,
        there: Set<String>,
        kinds: FolderKinds = FolderKinds(),
        unreadThere: Set<String> = emptySet(),
    ): Boolean {
        val now = 1_795_689_600_000L
        val fs = FakeFolderFs()
        val engine = FolderEngine(tempLedger(), fs, TestClock(now))
        val lost = "content://tree/primary:Notes"
        val chosen = "content://tree/primary:Documents/Notes"
        for ((tree, names) in listOf(lost to files, chosen to there)) {
            for (name in names) {
                val age = if (name.startsWith("old-")) 90L * 86_400_000L else 400_000L
                fs.put(tree, name, "$name\n".toByteArray(), now - age)
            }
        }
        val id = (engine.beginSetup(lost, "Notes", "Notes", "primary:Notes") as BeginSetupResult.Started).folderId
        assertTrue(engine.setKinds(id, kinds))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        val readBefore = fs.hashes + fs.reads.size
        fs.unread = unreadThere
        return engine.regrantAccess(id, chosen).also { assertEquals(readBefore, fs.hashes + fs.reads.size) }
    }

    private val threeNotes = setOf("a.md", "b.md", "c.md")

    @Test
    fun oneSharedTemplateDoesntMakeAnotherFolderTheSame() {
        assertFalse(countsAsTheSame(setOf("template.md"), there = setOf("template.md", "a.md", "b.md")))
    }

    @Test
    fun oneSharedTemplateBesideFilesThatCantBeListedDoesntMakeAnotherFolderTheSame() {
        assertFalse(countsAsTheSame(setOf("template.md"), there = setOf("template.md"), unreadThere = threeNotes))
    }

    @Test
    fun aMovedFolderWithANewFileIsTheSame() {
        assertTrue(countsAsTheSame(threeNotes, there = threeNotes + "new.md"))
    }

    @Test
    fun filesOfAKindThatIsOffDontKeepAMovedFolderFromBeingTheSame() {
        val files = threeNotes + (1..9).map { "scan-$it.pdf" }
        assertTrue(countsAsTheSame(files, there = files, kinds = FolderKinds(documents = false, other = false)))
    }

    @Test
    fun filesFromBeforeTheRangeDontKeepAMovedFolderFromBeingTheSame() {
        val files = threeNotes + (1..9).map { "old-$it.md" }
        assertTrue(countsAsTheSame(files, there = files))
    }

    @Test
    fun aFolderWithNothingKnownIsntTakenForAnother() {
        val fs = FakeFolderFs()
        val engine = FolderEngine(tempLedger(), fs, TestClock(1_795_689_600_000L))
        val tree = "content://tree/primary:Empty"
        val id = (engine.beginSetup(tree, "Empty", "Empty", "primary:Empty") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        fs.put("content://tree/primary:Notes", "a.md", "a\n".toByteArray(), 1_795_689_000_000L)
        assertFalse(engine.regrantAccess(id, "content://tree/primary:Notes"))
        assertTrue(engine.regrantAccess(id, tree))
    }

    @Test
    fun startingFromTodayKeepsAChangeThatIsWaitingToBeSeen() {
        val now = 1_795_689_600_000L
        val clock = TestClock(now)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val engine = FolderEngine(tempLedger(), fs, clock)
        fs.put(tree, "before.md", "before\n".toByteArray(), now - 172_800_000L)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        // It arrives with its old time, and older files are asked for before the next look.
        fs.put(tree, "copied.md", "copied\n".toByteArray(), now - 172_800_000L)
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        engine.scanAll()
        assertEquals(listOf("copied.md"), engine.folderById(id)!!.pending.map { it.relPath })
    }

    @Test
    fun aFileThatCouldntBeReadAtSetupGoesByTheDaysChosenThen() {
        for (choosesMoreLater in listOf(false, true)) {
            val now = 1_795_689_600_000L
            val fs = FakeFolderFs()
            val tree = "content://tree/primary:Drop"
            val engine = FolderEngine(tempLedger(), fs, TestClock(now))
            val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
            // Everything was chosen before it was turned off, and only today when it was turned on again.
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
            assertTrue(engine.turnOffFolder(id) && engine.turnOnFolder(id))
            fs.put(tree, "older.md", "older\n".toByteArray(), now - 172_800_000L)
            fs.unread = setOf("older.md")
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
            engine.scanAll()
            if (choosesMoreLater) assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))

            fs.unread = emptySet()
            engine.scanAll()
            assertEquals(
                if (choosesMoreLater) listOf("older.md") else emptyList<String>(),
                engine.folderById(id)!!.pending.map { it.relPath },
            )
        }
    }

    @Test
    fun anUploadIsOutOfDateOnceAFileInItGoesAsDetailsOnly() = with(NoteFolder("one\n")) {
        save("b.md", "two\n")
        nextWindow()
        val picked = next()
        assertTrue(engine.isStillWaiting(picked))
        val detailsOnly = picked.events.map { it.copy(delivery = DeliveryMode.METADATA_ONLY) }
        assertFalse(engine.isStillWaiting(picked.copy(events = detailsOnly)))
    }
}

/** While this is there, [file] can still be read and nothing can be saved over it. */
internal fun blockSaves(file: File): File = File(file.path + ".tmp").also { assertTrue(File(it, "in the way").mkdirs()) }

class FolderSavedListTest {
    private val NoteFolder.record get() = engine.folderById(id)!!
    private val NoteFolder.isChoiceUnsaved get() = engine.summaries(false).single().isChoiceUnsaved

    private fun FolderEngine.add(name: String): BeginSetupResult =
        beginSetup("content://tree/primary:$name", name, name, "primary:$name")

    @Test
    fun aListThatCantBeReadIsLeftAloneUntilItCan() = with(NoteFolder("one\n")) {
        save("a.md", "one\ntwo\n")
        // A folder where the file should be can't be read as one.
        val aside = File(ledger.path + ".aside")
        assertTrue(ledger.renameTo(aside) && ledger.mkdir())
        reopen()
        look()
        assertEquals(emptyList<Sent>(), take())
        assertFalse(engine.add("Other") is BeginSetupResult.Started)
        assertTrue(ledger.isDirectory && ledger.list()!!.isEmpty())
        assertTrue(engine.owesLook, "it is read again even with no folder on")

        assertTrue(ledger.delete() && aside.renameTo(ledger))
        look()
        assertFalse(engine.owesLook)
        assertEquals(listOf(Sent("edited", "a.md", "one\ntwo\n")), take())
        assertTrue(engine.add("Other") is BeginSetupResult.Started)
        reopen()
        assertEquals(listOf("Notes", "Other"), engine.folderRecords().map { it.name })
    }

    @Test
    fun aListThatCantBeUsedIsKeptBesideTheNewOne() = with(NoteFolder("one\n")) {
        val unusable = listOf("", """{"v":1,"folders":[""", """{"v":2,"folders":[]}""", """{"folders":[]}""", "[]")
        for ((i, text) in unusable.withIndex()) {
            ledger.writeText(text)
            reopen()
            look()
            engine.save()
            assertEquals(text, saved(), "it stays until the owner adds a folder")
            assertFalse(engine.owesLook)

            assertTrue(engine.add("Other") is BeginSetupResult.Started)
            val aside = File(ledger.path + ".unread" + if (i == 0) "" else "-${i + 1}")
            assertEquals(text, aside.readText())
            reopen()
            assertEquals(listOf("Other"), engine.folderRecords().map { it.name })
        }
    }

    @Test
    fun rowsThatCantBeReadStayInTheListAsTheyWere() = with(NoteFolder("one\n")) {
        save("a.md", "two\n")
        val folderRow = """{"id":"later","shape":"new"}"""
        val fileRow = """{"path":"b.md"}"""
        val waitingRow = """{"id":"later-change"}"""
        ledger.writeText(
            saved()
                .replaceFirst("\"folders\":[", "\"folders\":[$folderRow,")
                .replaceFirst("\"files\":[", "\"files\":[$fileRow,")
                .replaceFirst("\"pending\":[", "\"pending\":[$waitingRow,"),
        )
        val photos = File(ledger.parentFile, "photos/later.json").apply {
            parentFile.mkdirs()
            writeText("{}")
        }
        repeat(2) {
            reopen()
            save("c.md", "$it\n")
        }
        for (row in listOf(folderRow, fileRow, waitingRow)) assertTrue(row in saved(), row)
        assertTrue(photos.isFile, "the folder that couldn't be read still has its photos")
        assertEquals(listOf("a.md", "c.md"), take().map { it.second }.sorted())

        // Nothing waits once the folder is off.
        engine.turnOffFolder(id)
        assertFalse(waitingRow in saved())
    }

    @Test
    fun aChoiceThatCantBeSavedCountsAndIsSavedAtALaterLook() {
        savedLater({ it.engine.turnOffFolder(it.id) }) { it.mode == FolderMode.OFF }
        savedLater({ it.engine.pauseFolder(it.id) }) { it.mode == FolderMode.PAUSED }
        savedLater({ it.engine.setKinds(it.id, FolderKinds(notes = false)) }) { !it.kinds.notes }
    }

    private fun savedLater(choose: (NoteFolder) -> Unit, isChosen: (FolderRecord) -> Boolean) {
        val folder = NoteFolder("one\n")
        folder.save("a.md", "two\n")
        val blocker = blockSaves(folder.ledger)
        choose(folder)
        repeat(2) {
            assertTrue(isChosen(folder.record) && folder.isChoiceUnsaved && folder.engine.owesLook)
            assertTrue(folder.take().none { it.third != null }, "it counts at once")
            folder.look()
        }

        assertTrue(blocker.deleteRecursively())
        folder.look()
        assertFalse(folder.isChoiceUnsaved || folder.engine.owesLook)
        folder.reopen()
        assertTrue(isChosen(folder.record))
    }

    @Test
    fun aRemovalThatCantBeSavedIsSavedAtALaterLook() = with(NoteFolder("one\n")) {
        val blocker = blockSaves(ledger)
        assertNotNull(engine.removeFolder(id))
        assertTrue(engine.hasUnsavedChoice && engine.owesLook)
        assertTrue(blocker.deleteRecursively())
        look()
        assertFalse(engine.hasUnsavedChoice || engine.owesLook)
        reopen()
        assertTrue(engine.folderRecords().isEmpty())
    }

    @Test
    fun aReceiptThatCantBeSavedIsSavedAtALaterLookWithoutANotice() = with(NoteFolder("one\n")) {
        save("a.md", "two\n")
        val blocker = blockSaves(ledger)
        assertEquals(1, take().size)
        assertFalse(isChoiceUnsaved)
        assertTrue(engine.owesLook)
        engine.turnOffFolder(id)
        assertTrue(blocker.deleteRecursively())
        // Off by now, so nothing but this is left to do.
        look()
        reopen()
        assertTrue(record.mode == FolderMode.OFF && record.pending.isEmpty())
        assertTrue(record.files.getValue("a.md").deliveredToJournal)
        assertEquals(sha256Hex("two\n".toByteArray()), record.files.getValue("a.md").lastSentHash)
    }

    @Test
    fun aNewJournalStartsSetupAgainEvenWhenThatCantBeSavedAtOnce() = with(NoteFolder("one\n")) {
        save("a.md", "two\n")
        val blocker = blockSaves(ledger)
        assertFalse(engine.restartSetup())
        assertEquals(FolderMode.SETTING_UP, record.mode)

        // After a restart the saved list still says that the folder is on.
        assertTrue("\"mode\":\"on\"" in saved())
        reopen()
        assertEquals(FolderMode.SETTING_UP, record.mode)
        save("b.md", "found before setup\n")
        assertTrue(record.pending.none { it.relPath == "b.md" })

        assertTrue(blocker.deleteRecursively())
        look()
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        reopen()
        assertEquals(FolderMode.ON, record.mode, "it isn't done twice")
    }

    @Test
    fun aNewJournalWaitsForAListThatCantBeReadAndReplacesOneThatCantBeUsed() = with(NoteFolder("one\n")) {
        val aside = File(ledger.path + ".aside")
        assertTrue(ledger.renameTo(aside) && ledger.mkdir())
        reopen()
        assertFalse(engine.restartSetup())
        assertTrue(ledger.delete() && aside.renameTo(ledger))
        reopen()
        assertEquals(FolderMode.SETTING_UP, record.mode)

        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        ledger.writeText("{")
        reopen()
        assertTrue(engine.restartSetup())
        assertEquals("{", File(ledger.path + ".unread").readText())
        reopen()
        assertTrue(engine.isListUsable && engine.folderRecords().isEmpty())
    }

    @Test
    fun aLookLeavesTheRestForLaterWhenAChoiceIsWaiting() = with(NoteFolder("one\n")) {
        save("report.pdf", "pdf")
        take()
        write("a.md", "two\n")
        write("b.md", "new\n")
        write("c.md", "also new\n")
        rename("report.pdf", "moved.pdf")
        var asked = 0
        // By the time one file has been taken in, a choice is waiting.
        engine.calledAway = { CalledAway(choice = asked++ > 1) }
        look()
        assertTrue(engine.takeCutShortLook())
        assertEquals(1, record.pending.count { it.delivery == DeliveryMode.CONTENT })

        engine.calledAway = { CalledAway() }
        look()
        assertFalse(engine.takeCutShortLook())
        assertEquals(
            listOf("added b.md", "added c.md", "edited a.md", "renamed report.pdf -> moved.pdf"),
            take().map { "${it.first} ${it.second}" }.sorted(),
        )
    }

    @Test
    fun aSetupMakesWayForALaterChoiceOnlyBeforeTheAppEnds() {
        for (isOn in listOf(false, true)) for (isStopping in listOf(false, true)) with(NoteFolder("one\n")) {
            val tree = "content://tree/primary:Other"
            val other = (engine.add("Other") as BeginSetupResult.Started).folderId
            for (name in listOf("a.md", "b.md")) {
                fs.put(tree, name, "$name\n".toByteArray(), clock.nowMs() - 172_800_000L)
            }
            if (isOn) assertEquals(ConfirmResult.Ok, engine.confirmFolder(other, FolderSpan.TODAY))
            val before = engine.folderById(other)!!.let { it.copy(files = LinkedHashMap(it.files), pending = ArrayList(it.pending)) }
            val savedBefore = saved()

            var asked = 0
            engine.calledAway = { CalledAway(choice = asked++ > 0, stopping = isStopping) }
            val result = engine.confirmFolder(other, FolderSpan.ALL)
            if (isStopping) {
                assertEquals(ConfirmResult.Stopped, result)
                assertEquals(before, engine.folderById(other))
                assertEquals(savedBefore, saved())
                assertTrue(engine.turnOffFolder(id), "the choice that was waiting")
                reopen()
                assertEquals(FolderMode.OFF, record.mode)
                assertEquals(before.mode, engine.folderById(other)!!.mode)
            } else {
                assertEquals(ConfirmResult.Ok, result)
                assertEquals(2, engine.folderById(other)!!.pending.size)
            }
        }
    }

    @Test
    fun aRowThatNamesNoFolderKeepsNoAccess() {
        val ledger = tempLedger()
        val notes = "content://tree/primary:Notes"
        val other = "content://tree/primary:Other"
        ledger.writeText("""{"v":1,"folders":[{"id":"later"},{"id":"notes","tree_uri":"$notes"}]}""")
        assertTrue(FolderLedgerStore.usesTree(ledger, notes))
        assertFalse(FolderLedgerStore.usesTree(ledger, other))

        ledger.writeText("{")
        assertTrue(runCatching { FolderLedgerStore.usesTree(ledger, other) }.isFailure)
    }

    @Test
    fun aListingThatStopsPartWayChangesNothing() = with(NoteFolder("one\n")) {
        save("report.pdf", "pdf")
        take()
        val before = record.copy(files = LinkedHashMap(record.files), pending = ArrayList(record.pending))
        fs.walkOverrides[record.treeUri] = WalkOutcome.Stopped
        look()
        assertEquals(null, engine.previewFolderWithItems(id, FolderSpan.ALL))
        assertEquals(ConfirmResult.Stopped, engine.confirmFolder(id, FolderSpan.ALL))
        assertEquals(before, record)

        fs.walkOverrides.clear()
        save("b.md", "new\n")
        assertEquals(listOf("b.md"), take().map { it.second })
    }

    @Test
    fun aFileInUseIsLeftForTheNextLook() {
        for (name in listOf("a.md", "b.md", "report.pdf")) with(NoteFolder("one\n")) {
            fs.inUse = setOf(name)
            save(name, "two\n")
            assertEquals(emptyList<Sent>(), take())
            assertEquals(1L, engine.summaries(false).single().cantRead)
            fs.inUse = emptySet()
            look()
            assertEquals(listOf(name), take().map { it.second })
        }
    }

    @Test
    fun aRenamedFileInUseIsStillFollowed() = with(NoteFolder("one\n", keepIds = false)) {
        save("report.pdf", "pdf")
        take()
        rename("report.pdf", "moved.pdf")
        fs.inUse = setOf("moved.pdf")
        look()
        assertEquals(emptyList<Sent>(), take())
        fs.inUse = emptySet()
        look()
        assertEquals(listOf("renamed" to "report.pdf -> moved.pdf"), take().map { it.first to it.second })
    }

    @Test
    fun aFileInUseWhileOlderOnesAreBroughtInComesWithTheNextLook() {
        val now = 1_795_689_600_000L
        val clock = TestClock(now)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val engine = FolderEngine(tempLedger(), fs, clock)
        fs.put(tree, "older.pdf", "older".toByteArray(), now - 172_800_000L)
        val id = (engine.add("Drop") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        fs.inUse = setOf("older.pdf")
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        assertTrue(engine.folderById(id)!!.pending.isEmpty())
        fs.inUse = emptySet()
        engine.scanAll()
        assertEquals("older.pdf", engine.nextDelivery(false)!!.contentFiles.single().relPath)
    }

    @Test
    fun aFileTheAppMayNotReadGoesByItsNameAndDate() = with(NoteFolder("one\n")) {
        fs.refused = setOf("a.md", "b.md", "report.pdf")
        for (name in fs.refused) save(name, "two\n")
        nextWindow()
        val sent = generateSequence { nextOrNull()?.also { delivered(it) } }.toList()
        assertTrue(sent.all { it.contentFiles.isEmpty() })
        assertEquals(fs.refused, sent.flatMap { segment -> segment.events.map { it.relPath } }.toSet())
    }

    @Test
    fun aNewVersionThatWasWaitingIsReadAgainAfterAnUpdate() = with(NoteFolder("one\n")) {
        save("report.pdf", "first")
        take()
        save("report.pdf", "second")
        clock.advanceMs(3_600_000L)
        look()
        // An earlier version could give the change the hash of the version before it.
        val oldHash = sha256Hex("first".toByteArray())
        record.files.replaceAll { path, file -> if (path == "report.pdf") file.copy(contentHash = oldHash) else file }
        reopenEarlierList(record.pending.map { it.copy(contentHash = oldHash) })
        look()
        assertEquals(listOf("report.pdf"), take().map { it.second })
    }

    @Test
    fun refusedFolderFilesPersistAcrossFallbackAndClearOnCleanContentEditRemoveRenameKindOffOrRestart() {
        val t0 = 1_795_689_600_000L
        val clock = TestClock(t0 + 10_000L, 0)
        val fs = FakeFolderFs()
        val tree = "content://tree/primary:Drop"
        val ledgerFile = tempLedger()
        val engine = FolderEngine(ledgerFile, fs, clock)
        val id = (engine.beginSetup(tree, "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))

        // Legacy ledger JSON without "refused_files" decodes to emptySet().
        val preChangeJson = ledgerFile.readText()
        assertFalse(preChangeJson.contains("refused_files"))
        assertEquals(emptySet(), FolderLedgerStore.load(ledgerFile).single().refusedFiles)

        // 1. AllFilesRefused marks refused, persists across reload, and metadata-only Delivered MUST NOT clear it.
        fs.put(tree, "bad.pdf", "bad-pdf-1".toByteArray(), t0 + 2_000L)
        engine.scanAll()
        clock.advanceMs(310_000L)
        val seg1 = engine.nextDelivery(false)!!
        engine.recordOutcome(seg1, DeliveryOutcome.AllFilesRefused(listOf("bad.pdf")))
        assertTrue(engine.waitingSnapshot().hasRefusedItem)
        assertTrue(ledgerFile.readText().contains("refused_files"))

        val reloaded = FolderEngine(ledgerFile, fs, clock)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        assertEquals(setOf("bad.pdf"), reloaded.folderById(id)!!.refusedFiles)

        val fallbackSeg = reloaded.nextDelivery(false)!!
        assertEquals(DeliveryMode.METADATA_ONLY, fallbackSeg.events.single().delivery)
        reloaded.recordOutcome(fallbackSeg, DeliveryOutcome.Delivered)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem, "metadata-only fallback acceptance must not clear refusedFiles")

        // 2. Rename carries refusedFiles to the new name; removing the renamed file clears it.
        fs.rename(tree, "bad.pdf", "still-bad.pdf")
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        assertEquals(setOf("still-bad.pdf"), reloaded.folderById(id)!!.refusedFiles)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        fs.remove(tree, "still-bad.pdf")
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        assertEquals(emptySet(), reloaded.folderById(id)!!.refusedFiles)
        assertFalse(reloaded.waitingSnapshot().hasRefusedItem)

        // 3. DeliveredWithRefusedContent marks refused; editing the file clears it; clean CONTENT delivery also clears it.
        val t2 = clock.nowMs()
        fs.put(tree, "good.md", "good note".toByteArray(), t2)
        fs.put(tree, "part.pdf", "corrupt".toByteArray(), t2)
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        clock.advanceMs(310_000L)
        val mixed = reloaded.nextDelivery(false)!!
        reloaded.recordOutcome(mixed, DeliveryOutcome.DeliveredWithRefusedContent(listOf("part.pdf")))
        assertEquals(setOf("part.pdf"), reloaded.folderById(id)!!.refusedFiles)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        val partFallback = reloaded.nextDelivery(false)!!
        reloaded.recordOutcome(partFallback, DeliveryOutcome.Delivered)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)

        // Editing part.pdf clears refusal.
        fs.put(tree, "part.pdf", "fixed pdf content".toByteArray(), clock.nowMs())
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        assertFalse(reloaded.waitingSnapshot().hasRefusedItem)

        // Clean CONTENT delivery directly clears refusedFiles if still recorded for that path.
        val tClean = clock.nowMs()
        fs.put(tree, "clean.md", "body".toByteArray(), tClean)
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        clock.advanceMs(310_000L)
        val cleanSeg = reloaded.nextDelivery(false)!!
        reloaded.recordOutcome(cleanSeg, DeliveryOutcome.DeliveredWithRefusedContent(listOf("clean.md")))
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        val contentRetry = cleanSeg.copy(events = cleanSeg.events.map { it.copy(delivery = DeliveryMode.CONTENT) })
        reloaded.recordOutcome(contentRetry, DeliveryOutcome.Delivered)
        assertFalse(reloaded.waitingSnapshot().hasRefusedItem)

        // 4. InvalidPermanent marks non-Removed path as refused; disabling that kind clears it.
        val t3 = clock.nowMs()
        fs.put(tree, "inv.pdf", "invalid".toByteArray(), t3)
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        clock.advanceMs(310_000L)
        val invSeg = reloaded.nextDelivery(false)!!
        reloaded.recordOutcome(invSeg, DeliveryOutcome.InvalidPermanent)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        assertTrue(reloaded.setKinds(id, reloaded.folderById(id)!!.kinds.copy(documents = false)))
        assertFalse(reloaded.waitingSnapshot().hasRefusedItem)

        // 5. Re-enable documents, trigger refusal again, then verify turnOffFolder and restartSetup clear it.
        assertTrue(reloaded.setKinds(id, reloaded.folderById(id)!!.kinds.copy(documents = true)))
        fs.put(tree, "inv2.pdf", "invalid-2".toByteArray(), clock.nowMs())
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        clock.advanceMs(310_000L)
        reloaded.recordOutcome(reloaded.nextDelivery(false)!!, DeliveryOutcome.InvalidPermanent)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        assertTrue(reloaded.restartSetup())
        assertFalse(reloaded.waitingSnapshot().hasRefusedItem)
        assertTrue(reloaded.waitingSnapshot().awaitingSetup)

        // Re-confirm, trigger refusal again, and verify turnOffFolder clears it.
        assertEquals(ConfirmResult.Ok, reloaded.confirmFolder(id, FolderSpan.TODAY))
        fs.put(tree, "inv3.pdf", "invalid-3".toByteArray(), clock.nowMs())
        clock.advanceMs(5_000L)
        reloaded.scanAll()
        clock.advanceMs(310_000L)
        reloaded.recordOutcome(reloaded.nextDelivery(false)!!, DeliveryOutcome.InvalidPermanent)
        assertTrue(reloaded.waitingSnapshot().hasRefusedItem)
        assertTrue(reloaded.turnOffFolder(id))
        assertFalse(reloaded.waitingSnapshot().hasRefusedItem)
    }
}
