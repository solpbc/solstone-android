// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val PRIMARY_CAMERA_TREE =
    "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
private const val PRIMARY_MIXED_TREE =
    "content://com.android.externalstorage.documents/tree/primary%3AWork"
private const val CLOUD_TREE =
    "content://com.example.cloud.documents/tree/cloud-photos"

private class PhotoTestClock(private var nowMs: Long, private val offsetS: Int = -21_600) : FolderClock {
    override fun nowMs(): Long = nowMs
    override fun offsetSecondsAt(epochMs: Long): Int = offsetS
    fun advanceMs(delta: Long) {
        nowMs += delta
    }
}

private class TestPhotoFs : FolderFileSystem {
    data class FsFile(
        val relPath: String,
        val documentId: String?,
        val bytes: ByteArray,
        val modifiedMs: Long,
        val resident: Boolean = true,
        val isPlaceholder: Boolean = false,
        val isScreenshot: Boolean = false,
    )

    val trees = LinkedHashMap<String, MutableMap<String, FsFile>>()
    val walkOverrides = LinkedHashMap<String, WalkOutcome>()
    var walkComplete = true

    /** Files that are listed without a size or time. */
    var unread = emptySet<String>()
    var readBytesCalls = 0
    var sha256Calls = 0
    val sha256Paths = ArrayList<String>()

    fun put(
        treeUri: String,
        relPath: String,
        bytes: ByteArray,
        modifiedMs: Long,
        docId: String? = "primary:${relPath}",
        resident: Boolean = true,
        isPlaceholder: Boolean = false,
        isScreenshot: Boolean = false,
    ) {
        val map = trees.getOrPut(treeUri) { LinkedHashMap() }
        map[relPath] = FsFile(relPath, docId, bytes, modifiedMs, resident, isPlaceholder, isScreenshot)
    }

    fun remove(treeUri: String, relPath: String) {
        trees[treeUri]?.remove(relPath)
    }

    override fun walk(treeUri: String): WalkOutcome {
        walkOverrides[treeUri]?.let { return it }
        val entries = trees[treeUri]?.values.orEmpty()
        val files = ArrayList<WalkedFile>()
        val placeholders = ArrayList<WalkedFile>()
        for (e in entries) {
            if (e.relPath in unread) continue
            val wf = WalkedFile(
                relPath = e.relPath,
                documentId = e.documentId,
                sizeBytes = e.bytes.size.toLong(),
                modifiedMs = e.modifiedMs,
                metadata = PlatformMetadata(
                    sizeBytes = e.bytes.size.toLong(),
                    modifiedMs = e.modifiedMs,
                    extension = extensionLower(e.relPath),
                ),
                resident = e.resident,
            )
            if (e.isPlaceholder) {
                placeholders.add(wf)
            } else {
                files.add(wf)
            }
        }
        return WalkOutcome.Ok(
            files = files,
            unreadable = 0L,
            deferredPartials = 0L,
            complete = walkComplete && unread.isEmpty(),
            photoPlaceholders = placeholders,
            unreadTimes = unread.associateWith { null },
            listedUnreadPhotos = if (!walkComplete) null else entries.filter { it.relPath in unread }.map {
                PreOptInEntry(it.relPath, it.documentId, it.bytes.size.toLong(), it.modifiedMs)
            },
        )
    }

    override fun isScreenshot(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sizeBytes: Long,
        modifiedMs: Long,
    ): Boolean = trees[treeUri]?.get(relPath)?.isScreenshot ?: false

    override fun readBytes(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): ByteArray? {
        readBytesCalls++
        val e = trees[treeUri]?.get(relPath) ?: return null
        return if (e.bytes.size.toLong() <= maxBytes) e.bytes else null
    }

    override fun sha256Hex(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): String? {
        sha256Calls++
        sha256Paths.add(relPath)
        val e = trees[treeUri]?.get(relPath) ?: return null
        return if (e.bytes.size.toLong() <= maxBytes) app.solstone.core.folders.sha256Hex(e.bytes) else null
    }

    override fun stat(treeUri: String, documentId: String?, relPath: String): PlatformMetadata? {
        val e = trees[treeUri]?.get(relPath) ?: return null
        return PlatformMetadata(
            sizeBytes = e.bytes.size.toLong(),
            modifiedMs = e.modifiedMs,
            extension = extensionLower(relPath),
        )
    }

    override fun checkExists(treeUri: String, documentId: String?, relPath: String): FileExistence {
        val e = trees[treeUri]?.get(relPath) ?: return FileExistence.Missing
        return if (e.isPlaceholder) FileExistence.Unknown else FileExistence.Present
    }
}

private class TestPhotoEdge(
    private val fs: TestPhotoFs,
    val counters: PhotoIoCounters = PhotoIoCounters(),
) : PhotoEdge {
    var forceNonRegularOnUpload = false
    var mutateDuringRead: (() -> Unit)? = null
    var mediaLocationGranted = true
    var failHashUnavailable = false

    /** Photos that are listed and can't be opened. */
    var unopened = emptySet<String>()

    override fun safOriginalProvenNow(treeUri: String): Boolean =
        isExternalStorageTreeUri(treeUri) && mediaLocationGranted && !forceNonRegularOnUpload

    private fun minimalCleanJpeg(): ByteArray = byteArrayOf(
        0xFF.toByte(), 0xD8.toByte(),
        0xFF.toByte(), 0xC0.toByte(), 0x00, 0x0B, 0x08, 0x00, 0x10, 0x00, 0x10, 0x01, 0x01, 0x11, 0x00,
        0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x00,
        0xFF.toByte(), 0xD9.toByte(),
    )

    override fun inspectMetadata(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sidecarDocId: String?,
        sidecarRelPath: String?,
        sidecarState: SidecarPairingState,
        allowRemote: Boolean,
    ): PhotoEdgeMetadataResult {
        val entry = fs.trees[treeUri]?.get(relPath) ?: return PhotoEdgeMetadataResult.Unavailable
        if (relPath in unopened) return PhotoEdgeMetadataResult.Unavailable
        if ((!entry.resident || entry.isPlaceholder) && !allowRemote) {
            return PhotoEdgeMetadataResult.CloudOnly
        }
        if (!entry.resident || entry.isPlaceholder) counters.recordRemoteHydration()
        val parsed = inspectStillHeader(entry.bytes) ?: return PhotoEdgeMetadataResult.NotSupportedStill
        val sidecarBytes = sidecarRelPath?.let { fs.trees[treeUri]?.get(it)?.bytes }
        val finalized = finalizeEdgeMetadata(parsed, sidecarState, sidecarBytes, counters)
        val isExternal = isExternalStorageTreeUri(treeUri)
        val transformReason = when {
            !isExternal -> "non_external_storage_provider"
            finalized.gpsIfdRedacted -> "android_gps_redacted"
            !mediaLocationGranted -> "android_saf_unverified_original"
            else -> null
        }
        return PhotoEdgeMetadataResult.Extracted(
            metadata = finalized,
            sourceOriginalTrustworthy = transformReason == null,
            transformReason = transformReason,
            mediaLocationAccessHeld = isExternal && mediaLocationGranted,
        )
    }

    override fun statPhoto(treeUri: String, documentId: String?, relPath: String): PhotoFileStat {
        if (fs.walkOverrides[treeUri] == WalkOutcome.PermissionLost) return PhotoFileStat.PermissionLost
        val entry = fs.trees[treeUri]?.get(relPath) ?: return PhotoFileStat.Missing
        return PhotoFileStat.Present(
            documentId = entry.documentId,
            inodeKey = entry.documentId,
            sizeBytes = entry.bytes.size.toLong(),
            mtimeMs = entry.modifiedMs,
            resident = entry.resident,
            isPlaceholder = entry.isPlaceholder,
        )
    }

    override fun hashAccessibleOriginal(
        treeUri: String,
        documentId: String?,
        relPath: String,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<PhotoHashOutcome> {
        val entry = fs.trees[treeUri]?.get(relPath) ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
        if ((!entry.resident || entry.isPlaceholder) && !allowRemote) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
        }
        if (failHashUnavailable) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("simulated hash error"))
        }
        if (entry.bytes.size.toLong() > maxBytes) return PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
        if (!isExternalStorageTreeUri(treeUri)) {
            return PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed("non_external_storage_provider"))
        }
        if (forceNonRegularOnUpload) {
            return PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed("non_regular_file"))
        }
        val hdr = inspectStillHeader(entry.bytes)
        if (hdr?.gpsIfdRedacted == true) {
            return PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed("android_gps_redacted"))
        }
        if (!mediaLocationGranted) {
            return PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed("android_saf_unverified_original"))
        }
        counters.recordFullRead()
        counters.recordOriginalHash()
        return PhotoEdgeResult.Ok(PhotoHashOutcome.Trusted(sha256Hex(entry.bytes), entry.bytes.size.toLong()))
    }

    override fun preparePreview512(
        treeUri: String,
        documentId: String?,
        relPath: String,
        maxEdge: Int,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<ByteArray> {
        val entry = fs.trees[treeUri]?.get(relPath) ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
        if ((!entry.resident || entry.isPlaceholder) && !allowRemote) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
        }
        mutateDuringRead?.invoke()
        counters.recordPreviewPreparation()
        return PhotoEdgeResult.Ok(minimalCleanJpeg())
    }

    override fun stageOriginalForUpload(
        treeUri: String,
        documentId: String?,
        relPath: String,
        targetFile: File,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<StagedOriginalResult> {
        val entry = fs.trees[treeUri]?.get(relPath) ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
        if ((!entry.resident || entry.isPlaceholder) && !allowRemote) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
        }
        if (entry.bytes.size.toLong() > maxBytes) return PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
        FileOutputStream(targetFile).use { it.write(entry.bytes) }
        mutateDuringRead?.invoke()
        counters.recordFullRead()
        counters.recordOriginalPreparation()
        val transformReason = when {
            !isExternalStorageTreeUri(treeUri) -> "non_external_storage_provider"
            forceNonRegularOnUpload -> "non_regular_file"
            inspectStillHeader(entry.bytes)?.gpsIfdRedacted == true -> "android_gps_redacted"
            !mediaLocationGranted -> "android_saf_unverified_original"
            else -> null
        }
        val sha = if (transformReason == null) {
            counters.recordOriginalHash()
            sha256Hex(entry.bytes)
        } else {
            null
        }
        return PhotoEdgeResult.Ok(
            StagedOriginalResult(
                payload = PreparedPhotoPayload.StagedFile(targetFile, entry.bytes.size.toLong()),
                originalSha256 = sha,
                transformReason = transformReason,
            ),
        )
    }
}

private fun runPendingPhotoProbes(
    engine: FolderEngine,
    edge: PhotoEdge,
    mediaLocationAccessNow: Boolean = false,
    chunkSize: Int = Int.MAX_VALUE,
): Int {
    var total = 0
    for (folderId in engine.pendingPhotoWalkFolderIds()) {
        val planned = engine.planPendingPhotoProbes(folderId, mediaLocationAccessNow) ?: continue
        val (walk, reqs) = planned
        total += reqs.size
        val results = reqs.map { r ->
            PhotoMetadataProbeResult(
                request = r,
                outcome = edge.inspectMetadata(
                    treeUri = walk.treeUri,
                    documentId = r.documentId,
                    relPath = r.relPath,
                    sidecarDocId = r.sidecarDocId,
                    sidecarRelPath = r.sidecarPath,
                    sidecarState = r.sidecarState,
                    allowRemote = walk.allowRemote,
                ),
            )
        }
        val chunks = results.chunked(chunkSize).ifEmpty { listOf(emptyList()) }
        for ((i, chunk) in chunks.withIndex()) {
            engine.applyPendingPhotoProbesChunk(folderId, chunk, finalChunk = i == chunks.lastIndex, walkId = walk.walkId)
        }
    }
    return total
}

private fun fakeStatus(
    folderId: String,
    deviceCid: String = "dev-android-1",
    state: PhotoCollectionState = PhotoCollectionState.ON,
    upgradeState: FolderPhotoUpgradeState = FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE,
): PhotoCollectionStatus = PhotoCollectionStatus(
    contractVersion = 1,
    collection = PhotoCollectionRef.Folder(deviceCid = deviceCid, folderId = folderId),
    displayName = "Camera",
    state = state,
    substate = "ready",
    interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
    keepOriginals = false,
    counts = PhotoCollectionCounts(scannedTotal = 1),
    upgradeState = upgradeState,
)

class PhotoFolderEngineTest {

    private fun tempDir(): File = Files.createTempDirectory("photo-folder-test").toFile()

    // ── AC4: Delayed-write settling (45s window, in-place edits, confirm, batch isolation) ──

    @Test
    fun settlingAfterSetupKeepsTheFirstSightThroughRestart() {
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val ledger = File(tempDir(), "ledger.json")
        fun open() = FolderEngine(ledger, fs, clock, photoSettleMs = 45_000L).apply {
            setJournalSupportsFolderPhotos(true)
        }
        val engine = open()
        val id = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "DCIM/Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        val old = clock.nowMs() - 864_000_000L
        fs.put(PRIMARY_CAMERA_TREE, "there.jpg", buildSyntheticJpeg(dateTimeOriginal = "2026:07:01 10:00:00"), modifiedMs = old)
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.TODAY))
        clock.advanceMs(5_000L)
        val fresh = clock.nowMs()
        fs.put(PRIMARY_CAMERA_TREE, "new.jpg", buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 12:00:00"), modifiedMs = fresh)
        engine.scanAll(id)
        assertNotNull(engine.nextPhotoSettleDelayMs())
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        clock.advanceMs(50_000L)
        val restarted = open()
        restarted.scanAll(id)
        val pending = restarted.folderById(id)!!.pending
        val previous = pending.single { it.relPath == "there.jpg" }
        assertEquals(true, previous.alreadyThere)
        assertEquals(old, previous.eventMs)
        val addition = pending.single { it.relPath == "new.jpg" }
        assertEquals(false, addition.alreadyThere)
        assertEquals(fresh, addition.eventMs)
    }

    @Test
    fun delayedWriteSettlingProtectsProvisionalWritesAndInPlaceEditsWithoutBlockingSettledItems() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock, photoSettleMs = 45_000L)
        engine.setJournalSupportsFolderPhotos(true)

        // Existing stable photo (> 45s old) + freshly written photo (< 45s old) at confirm time.
        val stableJpeg = buildSyntheticJpeg(dateTimeOriginal = "2026:07:10 10:00:00")
        val freshJpegV1 = buildSyntheticJpeg(width = 320, height = 240, dateTimeOriginal = "2026:07:15 12:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "stable.jpg", stableJpeg, modifiedMs = clock.nowMs() - 120_000L)
        fs.put(PRIMARY_CAMERA_TREE, "fresh.jpg", freshJpegV1, modifiedMs = clock.nowMs() - 2_000L)

        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "DCIM/Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        // Stable photo probed immediately; fresh photo deferred (0 probes for fresh.jpg).
        val ps = engine.photoState(folderId)!!
        assertEquals(1, ps.items.size)
        assertEquals("stable.jpg", ps.items.values.single().relPath)
        assertEquals(1L, edge.counters.snapshot().headerReads)
        assertNotNull(engine.nextPhotoSettleDelayMs())

        // Fresh photo overwritten at t+10s and finalized at t+25s; still settling through t+69s.
        clock.advanceMs(10_000L)
        val freshJpegV2 = buildSyntheticJpeg(width = 640, height = 480, dateTimeOriginal = "2026:07:15 12:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "fresh.jpg", freshJpegV2, modifiedMs = clock.nowMs())
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertEquals(1, ps.items.size)
        assertEquals(1L, edge.counters.snapshot().headerReads)

        clock.advanceMs(15_000L) // t=25s
        val freshJpegFinal = buildSyntheticJpeg(width = 1600, height = 1200, dateTimeOriginal = "2026:07:15 12:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "fresh.jpg", freshJpegFinal, modifiedMs = clock.nowMs())
        clock.advanceMs(44_000L) // t=69s (44s since final write)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertEquals(1, ps.items.size)
        assertEquals(1L, edge.counters.snapshot().headerReads)

        // At t=70s (45s since final write): fresh.jpg probed ONCE with final dimensions!
        clock.advanceMs(1_000L)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertEquals(2, ps.items.size)
        val freshTracked = ps.items.values.first { it.relPath == "fresh.jpg" }
        assertEquals(1600, freshTracked.candidate.width)
        assertEquals(2L, edge.counters.snapshot().headerReads)

        // Finish full scan and lease BOTH items.
        val (_, _, _) = engine.nextPhotoFullScan(folderId, "Pixel")!!
        val collection = PhotoCollectionRef.Folder("dev-1", folderId)
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        assertNotNull(engine.nextPhotoConfigure(folderId, false))
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))
        val stableCid = ps.items.values.first { it.relPath == "stable.jpg" }.candidateId
        val freshCid = freshTracked.candidateId
        engine.recordPhotoWanted(
            folderId,
            collection,
            listOf(
                CollectionWantedItem(
                    candidateId = freshCid,
                    wantedRevision = "wrev-fresh",
                    selectionRevision = "srev-1",
                    deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                    maxBytes = PREVIEW_512_MAX_BYTES,
                    reasonKind = "keep",
                ),
                CollectionWantedItem(
                    candidateId = stableCid,
                    wantedRevision = "wrev-stable",
                    selectionRevision = "srev-1",
                    deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                    maxBytes = PREVIEW_512_MAX_BYTES,
                    reasonKind = "keep",
                ),
            ),
        )

        // Now overwrite already-tracked fresh.jpg in-place (HDR/edit rewrite) and run complete walk 10s later.
        fs.put(PRIMARY_CAMERA_TREE, "fresh.jpg", freshJpegFinal, modifiedMs = clock.nowMs())
        clock.advanceMs(10_000L)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)

        // Already-tracked settling file MUST NOT be removed or lose its pendingWanted lease!
        assertTrue(ps.items.containsKey(freshCid))
        assertTrue(ps.pendingRemovedIds.isEmpty())
        assertTrue(ps.pendingWanted.containsKey(freshCid))
        assertEquals(2L, edge.counters.snapshot().headerReads) // no premature re-probe

        // In prepareWantedUpload: settling freshCid returns HoldSettling while settled stableCid uploads cleanly!
        val prepCtx = engine.photoWantedPrepContext(folderId, appPaused = false)!!
        val stageDir = File(dir, "stage")
        val freshOut = prepCtx.photoState.prepareWantedUpload(
            edge,
            PRIMARY_CAMERA_TREE,
            prepCtx.items.first { it.candidateId == freshCid },
            stageDir,
            allowRemote = false,
            folderHealthy = true,
            nowMs = clock.nowMs(),
            photoSettleMs = 45_000L,
        )
        assertTrue(freshOut is WantedPreparationOutcome.HoldSettling)
        assertEquals(clock.nowMs() - 10_000L + 45_000L, freshOut.settleAtMs)
        // Recording the settle hold suppresses immediate sync re-queue spin while scheduling foreground wake.
        engine.notePhotoSettleHold(folderId, freshOut.settleAtMs)
        assertTrue(engine.nextPhotoSettleDelayMs() != null)
        // Remove the settled item so only the settling item remains in pendingWanted -> hasPendingPhotoSyncWork stays false!
        engine.releasePhotoWantedNotWanted(folderId, stableCid, "wrev-s")
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))
        // Once the settle deadline passes, hasPendingPhotoSyncWork becomes true again.
        clock.advanceMs(40_000L)
        assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false))
        clock.advanceMs(-40_000L)
        engine.recordPhotoWanted(
            folderId,
            PhotoCollectionRef.Folder("dev-android-1", folderId),
            listOf(
                CollectionWantedItem(
                    candidateId = stableCid,
                    wantedRevision = "wrev-s",
                    selectionRevision = "srev-1",
                    deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                    maxBytes = PREVIEW_512_MAX_BYTES,
                    reasonKind = "keep",
                ),
            ),
        )

        val stableOut = prepCtx.photoState.prepareWantedUpload(
            edge,
            PRIMARY_CAMERA_TREE,
            prepCtx.items.first { it.candidateId == stableCid },
            stageDir,
            allowRemote = false,
            folderHealthy = true,
            nowMs = clock.nowMs(),
            photoSettleMs = 45_000L,
        )
        assertTrue(stableOut is WantedPreparationOutcome.Upload)
    }

    // ── AC5: Cold-start safety, zero unselected full reads, preview photos count, placeholder non-deadlock ──

    @Test
    fun coldStartCapabilityNullNeverFallsBackToInlinePhotoReadsAndPlaceholdersNeverBlockMixedFolder() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")

        val photoBytes = buildSyntheticJpeg(dateTimeOriginal = "2026:07:10 08:00:00")
        fs.put(PRIMARY_MIXED_TREE, "photo.jpg", photoBytes, modifiedMs = clock.nowMs() - 600_000L)
        fs.put(PRIMARY_MIXED_TREE, "note.md", "# Daily note\nhello".toByteArray(), modifiedMs = clock.nowMs() - 600_000L)
        fs.put(PRIMARY_MIXED_TREE, "cloud.jpg", ByteArray(4096), modifiedMs = clock.nowMs() - 600_000L, resident = false, isPlaceholder = true)

        val engine1 = FolderEngine(ledgerFile, fs, clock)
        engine1.setJournalSupportsFolderPhotos(true)
        val folderId = (engine1.beginSetup(PRIMARY_MIXED_TREE, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId

        // Preview must count photo under `photos` (NOT `other`) with zero full photo hashes.
        val (preview, _) = engine1.previewFolderWithItems(folderId, FolderSpan.LAST_30_DAYS)!!
        assertEquals(1L, preview.photos)
        assertEquals(1L, preview.notes)
        assertEquals(0L, preview.other)
        assertEquals(0, fs.sha256Calls)

        assertEquals(ConfirmResult.Ok, engine1.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine1, edge)
        assertEquals(0L, edge.counters.snapshot().fullReads)
        assertEquals(0L, edge.counters.snapshot().originalHashes)
        assertEquals(0L, edge.counters.snapshot().remoteHydrations)

        // Placeholder photo recorded as CLOUD_ONLY with zero opens, AND note.md delivers cleanly!
        val ps1 = engine1.photoState(folderId)!!
        assertEquals(CloudAvailability.CLOUD_ONLY, ps1.items.values.first { it.relPath == "cloud.jpg" }.candidate.availability)
        val seg1 = engine1.nextDelivery(appPaused = false)!!
        assertEquals(listOf("note.md"), seg1.contentFiles.map { it.relPath })
        assertTrue(seg1.events.any { it.relPath == "photo.jpg" && it.delivery == DeliveryMode.METADATA_ONLY })
        assertFalse(seg1.events.any { it.relPath == "cloud.jpg" })

        // Cold restart: new FolderEngine has journalSupportsFolderPhotos == null (network not checked yet).
        val engine2 = FolderEngine(ledgerFile, fs, clock)
        assertNull(engine2.journalSupportsFolderPhotos)
        fs.put(PRIMARY_MIXED_TREE, "photo2.jpg", buildSyntheticJpeg(dateTimeOriginal = "2026:07:12 09:00:00"), modifiedMs = clock.nowMs() - 600_000L)
        val shaBefore = fs.sha256Calls
        engine2.scanAll(folderId)
        assertEquals(shaBefore, fs.sha256Calls, "cold-start capability==null must never hash photo.jpg")
        val seg2 = engine2.nextDelivery(appPaused = false)!!
        assertTrue(seg2.contentFiles.none { it.kind == FileKind.PHOTO })
        assertFalse(seg2.events.any { it.relPath == "photo2.jpg" }, "photo2.jpg waits for the journal's answer")
        // The app listed photo2 on this look. Its addition waits in the current window.
        val arrival = engine2.folderById(folderId)!!.pending.single { it.relPath == "photo2.jpg" }
        assertEquals(false, arrival.alreadyThere)
        assertEquals(clock.nowMs(), arrival.eventMs)
        engine2.setJournalSupportsFolderPhotos(true)
        clock.advanceMs(310_000L)
        val seg3 = engine2.nextDelivery(appPaused = false)!!
        assertTrue(seg3.events.any { it.relPath == "photo2.jpg" && it.delivery == DeliveryMode.METADATA_ONLY })
    }

    /** A folder with a template note and three cloud-only photos, and a place where [there] is with the same note. */
    private fun countsAsTheSameWithCloudOnlyPhotos(there: List<String>): Boolean {
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val engine = FolderEngine(File(tempDir(), "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val chosen = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FWork"
        for ((tree, photos) in listOf(PRIMARY_MIXED_TREE to listOf("a.jpg", "b.jpg", "c.jpg"), chosen to there)) {
            fs.put(tree, "template.md", "# Day\n".toByteArray(), modifiedMs = clock.nowMs() - 600_000L)
            for (name in photos) {
                fs.put(tree, name, ByteArray(4096), modifiedMs = clock.nowMs() - 600_000L, resident = false, isPlaceholder = true)
            }
        }
        val id = (engine.beginSetup(PRIMARY_MIXED_TREE, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, TestPhotoEdge(fs))
        return engine.regrantAccess(id, chosen)
    }

    @Test
    fun oneSharedTemplateBesideCloudOnlyPhotosDoesntMakeAnotherFolderTheSame() {
        assertFalse(countsAsTheSameWithCloudOnlyPhotos(there = listOf("x.jpg", "y.jpg", "z.jpg")))
    }

    @Test
    fun itsOwnCloudOnlyPhotosDontKeepAMovedFolderFromBeingTheSame() {
        assertTrue(countsAsTheSameWithCloudOnlyPhotos(there = listOf("a.jpg", "b.jpg", "c.jpg")))
    }

    @Test
    fun optInFolderPhotosDowngradesPreQueuedLegacyPhotoContentEvents() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val ledgerFile = File(dir, "ledger.json")

        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(false) // legacy journal first
        fs.put(PRIMARY_MIXED_TREE, "legacy.jpg", buildSyntheticJpeg(), modifiedMs = clock.nowMs() - 600_000L)
        val folderId = (engine.beginSetup(PRIMARY_MIXED_TREE, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        assertEquals(DeliveryMode.CONTENT, engine.folderById(folderId)!!.pending.single().delivery)

        // Now journal upgrades and owner opts in: pre-queued legacy photo CONTENT event downgrades!
        engine.setJournalSupportsFolderPhotos(true)
        assertTrue(engine.optInFolderPhotos(folderId))
        val pendingAfter = engine.folderById(folderId)!!.pending.single()
        assertEquals(DeliveryMode.METADATA_ONLY, pendingAfter.delivery)
        assertNull(pendingAfter.contentHash)
        val delivery = engine.nextDelivery(appPaused = false)!!
        assertTrue(delivery.contentFiles.isEmpty())
    }

    // ── AC6: Strict separation of MetadataAck vs PixelReceiptAck ────────────

    @Test
    fun metadataAckNeverReleasesPendingWantedAndPhoto200WithoutPixelReceiptHolds() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val engine = FolderEngine(File(dir, "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", buildSyntheticJpeg(), modifiedMs = clock.nowMs() - 600_000L)
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "DCIM/Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val col = PhotoCollectionRef.Folder("dev-1", folderId)
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        assertNotNull(engine.nextPhotoConfigure(folderId, false))
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))
        val cid = engine.photoState(folderId)!!.items.keys.single()
        engine.recordPhotoWanted(
            folderId,
            col,
            listOf(
                CollectionWantedItem(
                    candidateId = cid,
                    wantedRevision = "wrev-1",
                    selectionRevision = "srev-1",
                    deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                    maxBytes = PREVIEW_512_MAX_BYTES,
                    reasonKind = "keep",
                ),
            ),
        )

        // 1. Valid source="folder" 200 OK with metadata_ack preserves pendingWanted.
        val goodFolderReply = classifyFolderIngestResponse(
            200,
            toJson(
                linkedMapOf(
                    "status" to "ok",
                    "metadata_ack" to MetadataAck(
                        collection = col,
                        segment = PhotoSegmentCoordinate("20260715", "folder", "120000_300"),
                        eventsAccepted = 1,
                        pendingPixelsRemaining = 1,
                    ).toJsonMap(),
                ),
            ),
        ) as FolderUploadReply.Outcome
        assertEquals(DeliveryOutcome.Delivered, goodFolderReply.outcome)
        assertNotNull(goodFolderReply.metadataAck)
        assertTrue(engine.applyPhotoMetadataAck(folderId, goodFolderReply.metadataAck!!).isSuccess)
        assertTrue(engine.photoState(folderId)!!.pendingWanted.containsKey(cid))

        // 2. Malformed metadata_ack (releases_pending_pixels = true) on source="folder" 200 OK
        //    MUST NOT fail the ordinary delivery into Hold and MUST NOT touch pendingWanted.
        val malformedFolderReply = classifyFolderIngestResponse(
            200,
            toJson(
                linkedMapOf(
                    "status" to "ok",
                    "metadata_ack" to linkedMapOf(
                        "ack_kind" to "metadata_activity",
                        "releases_pending_pixels" to true,
                        "collection" to col.toJsonMap(),
                        "segment" to PhotoSegmentCoordinate("20260715", "folder", "120000_300").toJsonMap(),
                        "events_accepted" to 1,
                        "pending_pixels_remaining" to 0,
                    ),
                ),
            ),
        ) as FolderUploadReply.Outcome
        assertEquals(DeliveryOutcome.Delivered, malformedFolderReply.outcome)
        assertNull(malformedFolderReply.metadataAck)
        assertTrue(engine.photoState(folderId)!!.pendingWanted.containsKey(cid))

        // 3. source="photos" 200 OK with ONLY metadata_ack MUST classify as Hold!
        val photoMetaOnly200 = classifyPhotoUploadResponse(
            200,
            toJson(
                linkedMapOf(
                    "status" to "ok",
                    "metadata_ack" to MetadataAck(
                        collection = col,
                        segment = PhotoSegmentCoordinate("20260715", "photos", "120000_1"),
                        eventsAccepted = 1,
                        pendingPixelsRemaining = 1,
                    ).toJsonMap(),
                ),
            ),
        )
        assertTrue(photoMetaOnly200 is PhotoUploadOutcome.Hold)
        assertTrue(engine.photoState(folderId)!!.pendingWanted.containsKey(cid))

        // 4. Mismatched wantedRevision, wrong collection, or HOLD/ATTENTION PixelReceiptAck must not release.
        val baseAck = PixelReceiptAck(
            collection = col,
            candidateId = cid,
            wantedRevision = "wrev-1",
            rendition = RenditionIdentity(RenditionKind.PREVIEW),
            clientClass = PixelReceiptClientClass.DELIVERED,
        )
        assertFalse(engine.applyPhotoReceiptAck(folderId, baseAck.copy(wantedRevision = "wrev-wrong")))
        assertFalse(engine.applyPhotoReceiptAck(folderId, baseAck.copy(collection = PhotoCollectionRef.Folder("other-dev", folderId))))
        assertFalse(engine.applyPhotoReceiptAck(folderId, baseAck.copy(clientClass = PixelReceiptClientClass.HOLD)))
        assertFalse(engine.applyPhotoReceiptAck(folderId, baseAck.copy(clientClass = PixelReceiptClientClass.ATTENTION)))
        assertTrue(engine.photoState(folderId)!!.pendingWanted.containsKey(cid))

        val refused = baseAck.copy(clientClass = PixelReceiptClientClass.ATTENTION)
        val upload = MetaPhotoUpload(
            assetId = cid, collection = col, wantedRevision = "wrev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512, renditionKind = RenditionKind.PREVIEW,
        )
        fun refusal(status: Int, ack: Any) = classifyPhotoUploadResponse(
            status, toJson(mapOf("pixel_receipt_ack" to ack, "reason_code" to "envelope_invalid")), upload,
        )
        assertTrue(refusal(400, refused.toJsonMap()) is PhotoUploadOutcome.Attention)
        assertTrue(refusal(403, refused.toJsonMap()) is PhotoUploadOutcome.AuthStop)
        assertTrue(refusal(400, refused.copy(candidateId = "other").toJsonMap()) is PhotoUploadOutcome.Hold)
        assertTrue(refusal(400, "bad") is PhotoUploadOutcome.Hold)
        fun withdrawn(ack: Any) = classifyPhotoUploadResponse(
            409, toJson(mapOf("reason_code" to "photo_not_wanted", "pixel_receipt_ack" to ack)), upload,
        )
        val released = baseAck.copy(clientClass = PixelReceiptClientClass.NOT_WANTED)
        assertTrue(withdrawn(released.toJsonMap()) is PhotoUploadOutcome.NotWanted)
        assertTrue(withdrawn(released.copy(wantedRevision = "other").toJsonMap()) is PhotoUploadOutcome.Hold)
        assertTrue(withdrawn(refused.toJsonMap()) is PhotoUploadOutcome.Hold)
        assertTrue(withdrawn("bad") is PhotoUploadOutcome.Hold)
        assertTrue(classifyPhotoUploadResponse(400, """{"reason_code":"multipart_malformed"}""") is PhotoUploadOutcome.Hold)
        assertTrue(classifyPhotoUploadResponse(413, """{"reason_code":"multipart_part_too_large"}""") is PhotoUploadOutcome.Attention)

        // A receipt puts a photo in the journal only when it names where. A photo it left out settles too.
        fun receipt(ack: PixelReceiptAck) = classifyPhotoUploadResponse(
            200,
            toJson(linkedMapOf("status" to "duplicate", "pixel_receipt_ack" to ack.toJsonMap())),
        ) as PhotoUploadOutcome.Receipt
        assertFalse(receipt(baseAck).tookIn)
        assertTrue(receipt(baseAck.copy(coordinate = PhotoSegmentCoordinate("20260715", "photos", "120000_1"))).tookIn)

        // 5. Exact matching DELIVERED PixelReceiptAck releases pendingWanted[cid]!
        assertTrue(engine.applyPhotoReceiptAck(folderId, baseAck))
        assertTrue(engine.photoState(folderId)!!.pendingWanted.isEmpty())
    }

    // ── AC7: Same-length edit, kept-lease non-clobber, restart recovery, TOCTOU, unknown identity ──

    @Test
    fun sameLengthEditRestartRecoveryToctouAndProviderTransformedIdentityRules() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val stageDir = File(dir, "stage")

        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val v1Bytes = buildSyntheticJpeg(dateTimeOriginal = "2026:07:10 10:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "edit.jpg", v1Bytes, modifiedMs = clock.nowMs() - 600_000L)

        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "DCIM/Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val col = PhotoCollectionRef.Folder("dev-1", folderId)
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        assertNotNull(engine.nextPhotoConfigure(folderId, false))
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))

        val cid = engine.photoState(folderId)!!.items.keys.single()
        val wantedV1 = CollectionWantedItem(
            candidateId = cid,
            wantedRevision = "wrev-v1",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        engine.recordPhotoWanted(folderId, col, listOf(wantedV1))

        // Same-length edit (same byte count, mtime changed): old lease MUST return REVISION_CHANGED
        // BEFORE any pixel read or hash!
        val v2Bytes = v1Bytes.copyOf()
        v2Bytes[v2Bytes.lastIndex - 2] = (v2Bytes[v2Bytes.lastIndex - 2].toInt() xor 0x01).toByte()
        assertEquals(v1Bytes.size, v2Bytes.size)
        fs.put(PRIMARY_CAMERA_TREE, "edit.jpg", v2Bytes, modifiedMs = clock.nowMs() - 300_000L)

        val prepBefore = edge.counters.snapshot()
        val prep1 = engine.photoWantedPrepContext(folderId, false)!!
        val out1 = prep1.photoState.prepareWantedUpload(edge, PRIMARY_CAMERA_TREE, wantedV1, stageDir, false, true, clock.nowMs())
        assertTrue(out1 is WantedPreparationOutcome.NonCopy)
        assertEquals(WantedNonCopyStatus.REVISION_CHANGED, out1.report.status)
        assertEquals(prepBefore.fullReads, edge.counters.snapshot().fullReads)
        assertEquals(prepBefore.originalHashes, edge.counters.snapshot().originalHashes)
        engine.markPhotoRevisionChanged(folderId, cid, out1.report.currentRevision)
        engine.releasePhotoWantedAfterNonCopy(folderId, cid, "wrev-v1", WantedNonCopyStatus.REVISION_CHANGED)

        // Scan + scan/changes updates revision; fresh lease delivers RenditionKind.EDITED via StagedFile!
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val changes = engine.nextPhotoChanges(folderId)
        assertEquals(1, changes.size)
        engine.markPhotoChangesApplied(folderId, changes[0], fakeStatus(folderId, "dev-1"))

        // Kept-lease non-clobber check: rejecting stale unbound lease must NOT clobber newly acknowledged syncedRevision!
        val syncedAfterB = engine.photoState(folderId)!!.items[cid]!!.syncedRevision!!
        assertFalse(engine.photoState(folderId)!!.noteRevisionChanged(cid, syncedAfterB))
        assertEquals(syncedAfterB, engine.photoState(folderId)!!.items[cid]!!.syncedRevision)

        val wantedV2 = wantedV1.copy(wantedRevision = "wrev-v2")
        engine.recordPhotoWanted(folderId, col, listOf(wantedV2))

        // Mid-read TOCTOU: file mutates while staging original -> deletes staged file & reports REVISION_CHANGED.
        edge.mutateDuringRead = {
            fs.put(PRIMARY_CAMERA_TREE, "edit.jpg", v2Bytes, modifiedMs = clock.nowMs() - 200_000L)
        }
        val toctouPrep = engine.photoWantedPrepContext(folderId, false)!!
        val toctouOut = toctouPrep.photoState.prepareWantedUpload(edge, PRIMARY_CAMERA_TREE, wantedV2, stageDir, false, true, clock.nowMs())
        edge.mutateDuringRead = null
        assertTrue(toctouOut is WantedPreparationOutcome.NonCopy)
        assertEquals(WantedNonCopyStatus.REVISION_CHANGED, toctouOut.report.status)
        assertTrue(stageDir.listFiles().orEmpty().isEmpty(), "TOCTOU must delete staged temp file")

        // Re-sync after TOCTOU, then upload ORIGINAL cleanly via streaming StagedFile!
        engine.markPhotoRevisionChanged(folderId, cid, null)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val changes2 = engine.nextPhotoChanges(folderId)
        assertEquals(1, changes2.size)
        engine.markPhotoChangesApplied(folderId, changes2[0], fakeStatus(folderId, "dev-1"))
        val wantedV3 = wantedV1.copy(wantedRevision = "wrev-v3")
        engine.recordPhotoWanted(folderId, col, listOf(wantedV3))

        val okPrep = engine.photoWantedPrepContext(folderId, false)!!
        val okOut = okPrep.photoState.prepareWantedUpload(edge, PRIMARY_CAMERA_TREE, wantedV3, stageDir, false, true, clock.nowMs())
        assertTrue(okOut is WantedPreparationOutcome.Upload)
        assertTrue(okOut.payload is PreparedPhotoPayload.StagedFile)
        assertEquals(RenditionKind.EDITED, okOut.metaPhoto.renditionKind)
        assertEquals(sha256Hex(v2Bytes), okOut.metaPhoto.senderOriginalSha256)
        okOut.payload.close()

        // Restart recovery: unbound persisted lease forces REVISION_CHANGED before pixel read.
        val psReloaded = PhotoFolderState.fromJsonText(
            engine.photoState(folderId)!!.toJsonText().replace("\"bound_revision\"", "\"ignored_old_field\""),
        )
        psReloaded.hydrateCollection(col)
        assertNull(psReloaded.pendingWanted[cid]!!.boundRevision)
        val afterRestartOut = psReloaded.prepareWantedUpload(edge, PRIMARY_CAMERA_TREE, wantedV3, stageDir, false, true, clock.nowMs())
        assertTrue(afterRestartOut is WantedPreparationOutcome.NonCopy)
        assertEquals(WantedNonCopyStatus.REVISION_CHANGED, afterRestartOut.report.status)

        // Upload-time non_regular_file -> PROVIDER_TRANSFORMED with null original SHA-256 on BOTH Original & Preview512!
        edge.forceNonRegularOnUpload = true
        val nonRegOrig = engine.photoWantedPrepContext(folderId, false)!!.photoState.prepareWantedUpload(
            edge, PRIMARY_CAMERA_TREE, wantedV3, stageDir, false, true, clock.nowMs(),
        )
        assertTrue(nonRegOrig is WantedPreparationOutcome.Upload)
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, nonRegOrig.metaPhoto.renditionKind)
        assertNull(nonRegOrig.metaPhoto.senderOriginalSha256)
        assertEquals("non_regular_file", nonRegOrig.metaPhoto.rendition?.transformReason)
        nonRegOrig.payload.close()

        val previewWanted = wantedV3.copy(deliveryMode = PhotoDeliveryMode.PREVIEW_512, maxBytes = PREVIEW_512_MAX_BYTES)
        engine.recordPhotoWanted(folderId, col, listOf(previewWanted))
        val nonRegPrev = engine.photoWantedPrepContext(folderId, false)!!.photoState.prepareWantedUpload(
            edge, PRIMARY_CAMERA_TREE, previewWanted, stageDir, false, true, clock.nowMs(),
        )
        assertTrue(nonRegPrev is WantedPreparationOutcome.Upload)
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, nonRegPrev.metaPhoto.renditionKind)
        assertNull(nonRegPrev.metaPhoto.senderOriginalSha256)
        assertEquals("non_regular_file", nonRegPrev.metaPhoto.rendition?.transformReason)
        edge.forceNonRegularOnUpload = false

        // Non-ExternalStorageProvider URI -> PROVIDER_TRANSFORMED + null original SHA-256!
        val cloudBytes = buildSyntheticJpeg(dateTimeOriginal = "2026:07:10 10:00:00")
        fs.put(CLOUD_TREE, "cloud.jpg", cloudBytes, modifiedMs = clock.nowMs() - 600_000L, resident = true)
        val cloudFolderId = (engine.beginSetup(CLOUD_TREE, "Cloud", "Cloud", "cloud") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(cloudFolderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val cloudCol = PhotoCollectionRef.Folder("dev-1", cloudFolderId)
        engine.markPhotoFullScanCompleted(cloudFolderId, fakeStatus(cloudFolderId, "dev-1"))
        assertNotNull(engine.nextPhotoConfigure(cloudFolderId, false))
        engine.markPhotoConfigureApplied(cloudFolderId, fakeStatus(cloudFolderId, "dev-1"))
        val cloudCid = engine.photoState(cloudFolderId)!!.items.keys.single()
        val cloudWanted = CollectionWantedItem(
            candidateId = cloudCid,
            wantedRevision = "wrev-cloud",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
        )
        engine.recordPhotoWanted(cloudFolderId, cloudCol, listOf(cloudWanted))
        val cloudOut = engine.photoWantedPrepContext(cloudFolderId, false)!!.photoState.prepareWantedUpload(
            edge, CLOUD_TREE, cloudWanted, stageDir, false, true, clock.nowMs(),
        )
        assertTrue(cloudOut is WantedPreparationOutcome.Upload)
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, cloudOut.metaPhoto.renditionKind)
        assertNull(cloudOut.metaPhoto.senderOriginalSha256)
        assertEquals("non_external_storage_provider", cloudOut.metaPhoto.rendition?.transformReason)
    }

    // ── AC8: Prospective opt-in, realistic rename, activity-span isolation, Photos-off, partial walk, grant loss, restartSetup, old-peer ──

    @Test
    fun prospectiveOptInRenameExclusionActivitySpanIsolationPhotosOffGrantLossAndRestartSetup() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)

        // Start as an existing legacy folder with 2 pre-existing photos.
        val old1 = buildSyntheticJpeg(width = 1000, height = 800, dateTimeOriginal = "2026:01:10 10:00:00")
        val old2 = buildSyntheticJpeg(width = 1200, height = 900, dateTimeOriginal = "2026:02:10 10:00:00")
        val old1Mtime = clock.nowMs() - 10L * DAY_MS
        val old2Mtime = clock.nowMs() - 8L * DAY_MS
        fs.put(PRIMARY_MIXED_TREE, "old1.jpg", old1, modifiedMs = old1Mtime, docId = "primary:Work/old1.jpg")
        fs.put(PRIMARY_MIXED_TREE, "old2.jpg", old2, modifiedMs = old2Mtime, docId = "opaque-doc-2")

        val folderId = (engine.beginSetup(PRIMARY_MIXED_TREE, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))

        // Journal enables folder_photos; existing folder stays PENDING_CHOICE until opted in!
        engine.setJournalSupportsFolderPhotos(true)
        assertEquals(FolderPhotoUpgradeState.PENDING_CHOICE, engine.summaries(false).single().photoUpgradeState)

        // Prospective opt-in: 0-item bootstrap scan + range="none", pre-existing photos excluded.
        assertTrue(engine.optInFolderPhotos(folderId))
        val (bootStart, bootBatches, bootFinish) = engine.nextPhotoFullScan(folderId, "Pixel")!!
        assertEquals(0L, bootStart.totalItems)
        assertTrue(bootBatches.isEmpty())
        assertEquals(0L, bootFinish.itemsChecked)
        val col = PhotoCollectionRef.Folder("dev-1", folderId)
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        val bootCfg = engine.nextPhotoConfigure(folderId, false)!!
        assertEquals(RangeSpec.none(), bootCfg.initialRange)
        assertNull(bootCfg.range)
        assertNull(bootCfg.widenRange)
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))

        // Rename BOTH pre-existing photos:
        // 1) AOSP ExternalStorageProvider path-changing rename (both relPath AND documentId change!)
        // 2) Opaque-ID provider rename (relPath changes, documentId stays "opaque-doc-2")
        fs.remove(PRIMARY_MIXED_TREE, "old1.jpg")
        fs.put(PRIMARY_MIXED_TREE, "renamed_old1.jpg", old1, modifiedMs = old1Mtime, docId = "primary:Work/renamed_old1.jpg")
        fs.remove(PRIMARY_MIXED_TREE, "old2.jpg")
        fs.put(PRIMARY_MIXED_TREE, "renamed_old2.jpg", old2, modifiedMs = old2Mtime, docId = "opaque-doc-2")
        // Plus one genuine post-opt-in arrival:
        val arrival = buildSyntheticJpeg(width = 800, height = 600, dateTimeOriginal = "2026:07:15 10:00:00") + ByteArray(64)
        fs.put(PRIMARY_MIXED_TREE, "new_arrival.jpg", arrival, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:Work/new_arrival.jpg")

        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)

        val ps = engine.photoState(folderId)!!
        assertEquals(listOf("new_arrival.jpg"), ps.items.values.map { it.relPath })
        val chg = engine.nextPhotoChanges(folderId)
        assertEquals(1, chg.size)
        assertEquals(listOf("new_arrival.jpg"), chg[0].addedOrUpdated.map { it.relativePath })
        engine.markPhotoChangesApplied(folderId, chg[0], fakeStatus(folderId, "dev-1"))

        // Activity-span isolation: calling confirmFolder(ALL) ("Bring in older files") MUST leave
        // preOptInExcluded historical photos completely untouched!
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.ALL))
        runPendingPhotoProbes(engine, edge)
        assertEquals(2, ps.preOptInExcluded.size)
        assertEquals(listOf("new_arrival.jpg"), ps.items.values.map { it.relPath })
        assertFalse(engine.folderById(folderId)!!.hasPhotoHistory())

        // Incomplete walk MUST NOT drop tracked items or send removed_ids.
        fs.walkComplete = false
        fs.remove(PRIMARY_MIXED_TREE, "new_arrival.jpg")
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertEquals(1, ps.items.size)
        assertTrue(ps.pendingRemovedIds.isEmpty())
        fs.walkComplete = true
        fs.put(PRIMARY_MIXED_TREE, "new_arrival.jpg", arrival, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:Work/new_arrival.jpg")

        // Grant loss reports revoked/grant_lost via status and holds wanted items without reporting gone.
        val arrivalCid = ps.items.keys.single()
        val lease = CollectionWantedItem(
            candidateId = arrivalCid,
            wantedRevision = "wrev-a",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
            canReportGone = true,
        )
        engine.recordPhotoWanted(folderId, col, listOf(lease))
        fs.walkOverrides[PRIMARY_MIXED_TREE] = WalkOutcome.PermissionLost
        engine.scanAll(folderId)
        val statusReq = engine.nextPhotoStatusReport(folderId, "Pixel", false)!!
        assertEquals("revoked", statusReq.accessState)
        assertEquals("grant_lost", statusReq.attentionCode)
        val prepOffline = engine.photoWantedPrepContext(folderId, false)!!
        assertEquals(
            WantedPreparationOutcome.HoldOffline,
            prepOffline.photoState.prepareWantedUpload(edge, PRIMARY_MIXED_TREE, lease, File(dir, "st"), false, prepOffline.folderHealthy, clock.nowMs()),
        )
        // Regrant recovers cleanly!
        fs.walkOverrides.remove(PRIMARY_MIXED_TREE)
        assertTrue(engine.regrantAccess(folderId, PRIMARY_MIXED_TREE))
        engine.scanAll(folderId)
        assertNull(engine.folderById(folderId)!!.attention)

        // Explicit unlockPhotoHistory unlocks the 2 historical photos (after walk + probe).
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.all()))
        assertNull(engine.nextPhotoFullScan(folderId, "Pixel"), "must wait for fresh walk before unlocked full scan")
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertEquals(3, ps.items.size)
        val (unlockStart, _, _) = engine.nextPhotoFullScan(folderId, "Pixel")!!
        assertEquals(3L, unlockStart.totalItems)

        // Zero journal identity in persisted ledger.json AND photos/<folder_id>.json!
        val ledgerText = ledgerFile.readText()
        val photoStateText = File(dir, "photos/$folderId.json").readText()
        assertFalse("dev-1" in ledgerText)
        assertFalse("dev-1" in photoStateText)

        // Photos-off toggle on capable journal clears pendingWanted & queues pendingPhotoTurnOffs while keeping notes!
        assertTrue(engine.setKinds(folderId, FolderKinds(photos = false)))
        assertTrue(engine.hasPendingPhotoTurnOffs())
        assertEquals(listOf(folderId), engine.pendingPhotoTurnOffs())
        assertTrue(ps.pendingWanted.isEmpty())
        engine.markPhotoTurnOffCompleted(folderId)
        assertFalse(engine.hasPendingPhotoTurnOffs())

        // restartSetup clears server cursors while keeping grants/settings.
        assertTrue(engine.setKinds(folderId, FolderKinds(photos = true)))
        assertTrue(engine.restartSetup())
        assertEquals(FolderMode.SETTING_UP, engine.folderById(folderId)!!.mode)
        assertNull(engine.photoState(folderId)!!.runtimeCollection)
        assertTrue(engine.photoState(folderId)!!.needsFullScan)
    }

    @Test
    fun oldPeerJournalWithNoFolderPhotosMakesZeroPhotoCallsAndKeepsLegacyInlinePhotos() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val engine = FolderEngine(File(dir, "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(false)

        fs.put(PRIMARY_MIXED_TREE, "pic.jpg", buildSyntheticJpeg(), modifiedMs = clock.nowMs() - 600_000L)
        val folderId = (engine.beginSetup(PRIMARY_MIXED_TREE, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))

        assertTrue(engine.photoSyncFolderIds().isEmpty())
        assertFalse(engine.hasPendingPhotoSyncWork(false))
        assertEquals(FolderPhotoUpgradeState.LEGACY_INLINE_ONLY, engine.summaries(false).single().photoUpgradeState)

        // Legacy inline CONTENT photo delivery remains completely intact.
        val delivery = engine.nextDelivery(appPaused = false)!!
        assertEquals(listOf("pic.jpg"), delivery.contentFiles.map { it.relPath })
        assertEquals(FileKind.PHOTO, delivery.contentFiles.single().kind)
    }

    @Test
    fun photoWireCapabilitiesAndStreamingPhotoUploadWorkCleanly() {
        var lastMethod = ""
        var lastPath = ""
        var lastBodyBytes = ByteArray(0)
        val client = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                lastMethod = method
                lastPath = path
                return when (path) {
                    "/api/system/status" -> HttpResponse(
                        200,
                        emptyMap(),
                        """{"capabilities":["folder","folder_photos"]}""".toByteArray(),
                    )
                    else -> HttpResponse(404, emptyMap(), """{"reason_code":"folder_photos_disabled"}""".toByteArray())
                }
            }

            override fun requestStreaming(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: StreamingBody,
                maxResponseBytes: Int,
            ): HttpResponse {
                lastMethod = method
                lastPath = path
                val out = ByteArrayOutputStream()
                val buf = ByteArray(1024)
                body.use {
                    while (true) {
                        val n = it.readChunk(buf, 0, buf.size)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                lastBodyBytes = out.toByteArray()
                assertEquals(body.contentLength, lastBodyBytes.size.toLong())
                val col = PhotoCollectionRef.Folder("dev-1", "cam-1")
                val ack = PixelReceiptAck(
                    collection = col,
                    candidateId = "fp-1",
                    wantedRevision = "wrev-1",
                    rendition = RenditionIdentity(RenditionKind.ORIGINAL),
                    receiptId = "rcpt-1",
                    coordinate = PhotoSegmentCoordinate("20260715", "photos", "091422_1"),
                    clientClass = PixelReceiptClientClass.DELIVERED,
                )
                return HttpResponse(
                    200,
                    emptyMap(),
                    toJson(
                        linkedMapOf(
                            "status" to "ok",
                            "segment" to "091422_1",
                            "pixel_receipt_ack" to ack.toJsonMap(),
                        ),
                    ).toByteArray(),
                )
            }
        }

        val caps = fetchFolderCapabilities(client)
        assertEquals(true, caps.folder)
        assertEquals(true, caps.folderPhotos)
        assertEquals(PhotoRouteOutcome.Disabled, photoWanted(client, "cam-1"))

        val staged = File.createTempFile("orig-stream-", ".jpg")
        try {
            val payloadBytes = buildSyntheticJpeg()
            staged.writeBytes(payloadBytes)
            val payload = PreparedPhotoPayload.StagedFile(staged, payloadBytes.size.toLong())
            val meta = MetaPhotoUpload(
                assetId = "fp-1",
                collection = PhotoCollectionRef.Folder("dev-1", "cam-1"),
                wantedRevision = "wrev-1",
                deliveryMode = PhotoDeliveryMode.ORIGINAL,
                renditionKind = RenditionKind.ORIGINAL,
                senderOriginalSha256 = sha256Hex(payloadBytes),
            )
            val outcome = payload.use {
                uploadCollectionPhoto(
                    client = client,
                    submittedFilename = "photo_original.jpg",
                    payload = it,
                    metaPhoto = meta,
                    capturedAt = "2026-07-15T09:14:22-06:00",
                    nowMs = 1_780_000_000_000L,
                )
            }
            assertEquals("POST", lastMethod)
            assertEquals("/app/devices/ingest", lastPath)
            assertTrue(outcome is PhotoUploadOutcome.Receipt)
            assertEquals("rcpt-1", outcome.ack.receiptId)
            val bodyText = lastBodyBytes.toString(Charsets.ISO_8859_1)
            assertTrue("\"day\":\"20260715\"" in bodyText)
            assertTrue("\"segment\":\"091422_1\"" in bodyText)
            assertTrue("\"source\":\"photos\"" in bodyText)
            assertTrue("filename=\"photo_original.jpg\"" in bodyText)
        } finally {
            staged.delete()
        }
    }

    @Test
    fun scanOlderPhotosClearsHeldOutHistoryMetadataOnlyWithoutWideningRange() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val engine = FolderEngine(File(dir, "ledger.json"), fs, clock)

        val oldPhoto = buildSyntheticJpeg(dateTimeOriginal = "2026:01:10 10:00:00")
        fs.put(PRIMARY_MIXED_TREE, "old.jpg", oldPhoto, modifiedMs = clock.nowMs() - 10L * DAY_MS)
        fs.put(PRIMARY_MIXED_TREE, "notes.md", "# Existing notes\n".toByteArray(), modifiedMs = clock.nowMs() - 5L * DAY_MS)

        val folderId = (engine.beginSetup(PRIMARY_MIXED_TREE, "Work", "Work", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        engine.setJournalSupportsFolderPhotos(true)

        // Opting in prospectively excludes only the pre-existing photo (not notes.md).
        assertTrue(engine.optInFolderPhotos(folderId))
        assertEquals(listOf("old.jpg"), engine.photoState(folderId)!!.preOptInExcluded.map { it.relPath })
        assertTrue(engine.summaries(false).single().hasHeldOutPhotoHistory)

        // Complete 0-item bootstrap scan & range=none configure.
        assertNotNull(engine.nextPhotoFullScan(folderId, "Pixel"))
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        val bootCfg = engine.nextPhotoConfigure(folderId, false)!!
        assertEquals(RangeSpec.none(), bootCfg.initialRange)
        assertNull(bootCfg.range)
        assertNull(bootCfg.widenRange)
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))

        // Explicit scanOlderPhotos releases preOptInExcluded for metadata-only full scan while
        // keeping photoHistoryOptedIn=false and NOT sending widen_range.
        assertTrue(engine.scanOlderPhotos(folderId))
        val summaryAfterScanTrigger = engine.summaries(false).single()
        assertFalse(summaryAfterScanTrigger.hasHeldOutPhotoHistory)
        assertFalse(summaryAfterScanTrigger.photoHistoryOptedIn)
        assertNull(engine.nextPhotoFullScan(folderId, "Pixel"), "must wait for fresh walk first")

        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val (rescanStart, _, _) = engine.nextPhotoFullScan(folderId, "Pixel")!!
        assertEquals(1L, rescanStart.totalItems)
        assertNull(engine.nextPhotoConfigure(folderId, false), "metadata-only scan must not widen range")
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        assertNull(engine.nextPhotoConfigure(folderId, false))
        assertFalse(engine.summaries(false).single().photoHistoryOptedIn)
    }

    @Test
    fun freshEyesRegressionsStaleWalkIdTurnOffReactivateWalkPendingPersistenceAndPreSpanScreenshotMark() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val oldShot = buildSyntheticJpeg(make = null, model = null, userComment = "Screenshot")
        val normalPic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:10 10:00:00")
        // Pre-span (>30 days old) screenshot in mixed folder whose EXIF UserComment marks Screenshot.
        fs.put(PRIMARY_MIXED_TREE, "old_shot.jpg", oldShot, modifiedMs = clock.nowMs() - 60L * DAY_MS)
        fs.put(PRIMARY_MIXED_TREE, "recent.jpg", normalPic, modifiedMs = clock.nowMs() - 600_000L)

        val folderId = (engine.beginSetup(PRIMARY_MIXED_TREE, "Mixed", "Mixed", "primary:Mixed") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))

        // 1. Stale walkId chunk must be rejected without clobbering a newer walk.
        val (walk1, _) = engine.planPendingPhotoProbes(folderId)!!
        fs.put(PRIMARY_MIXED_TREE, "second.jpg", normalPic, modifiedMs = clock.nowMs() - 500_000L)
        engine.scanAll(folderId) // replaces pendingPhotoWalks[folderId] with walk2
        val (walk2, reqs2) = engine.planPendingPhotoProbes(folderId)!!
        assertTrue(walk2.walkId > walk1.walkId)
        assertFalse(
            engine.applyPendingPhotoProbesChunk(folderId, emptyList(), finalChunk = true, walkId = walk1.walkId),
            "stale walkId must be ignored",
        )
        assertTrue(folderId in engine.pendingPhotoWalkFolderIds(), "newer walk must remain pending")

        // Apply walk2 cleanly and verify pre-span screenshot carries screenshot=true via extracted.hasScreenshotMark!
        val results2 = reqs2.map { r ->
            PhotoMetadataProbeResult(
                request = r,
                outcome = edge.inspectMetadata(walk2.treeUri, r.documentId, r.relPath, r.sidecarDocId, r.sidecarPath, r.sidecarState, walk2.allowRemote),
            )
        }
        assertTrue(engine.applyPendingPhotoProbesChunk(folderId, results2, finalChunk = true, walkId = walk2.walkId))
        val shotCandidate = engine.photoState(folderId)!!.items.values.first { it.relPath == "old_shot.jpg" }.candidate
        assertTrue(shotCandidate.screenshot, "pre-span screenshot must retain screenshot=true from EXIF mark")
        val normalCandidate = engine.photoState(folderId)!!.items.values.first { it.relPath == "recent.jpg" }.candidate
        assertFalse(normalCandidate.screenshot)

        // Complete full scan & configure.
        assertNotNull(engine.nextPhotoFullScan(folderId, "Pixel"))
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        assertNotNull(engine.nextPhotoConfigure(folderId, false))
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))

        // 2. turnOff -> turnOff ack -> turnOn -> confirm MUST re-run full scan (activate=true) to avoid COLLECTION_TURNED_OFF!
        assertTrue(engine.turnOffFolder(folderId))
        assertTrue(engine.hasPendingPhotoTurnOffs())
        engine.markPhotoTurnOffCompleted(folderId)
        assertTrue(engine.turnOnFolder(folderId))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        // Must wait for walk+probe first, then emit nextPhotoFullScan (activate=true).
        assertNull(engine.nextPhotoFullScan(folderId, "Pixel"))
        runPendingPhotoProbes(engine, edge)
        assertNotNull(engine.nextPhotoFullScan(folderId, "Pixel"), "reactivated folder must re-run scan/start")
        engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"))
        assertNotNull(engine.nextPhotoConfigure(folderId, false))
        engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"))

        // 3. walkPending persists across process death / FolderEngine reload!
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.all()))
        val reloaded = FolderEngine(ledgerFile, fs, clock)
        reloaded.setJournalSupportsFolderPhotos(true)
        assertTrue(reloaded.photoState(folderId)!!.walkPending)
        assertNull(
            reloaded.nextPhotoFullScan(folderId, "Pixel"),
            "persisted walkPending must block empty/stale full scan across process restart",
        )
        reloaded.scanAll(folderId)
        runPendingPhotoProbes(reloaded, edge)
        assertFalse(reloaded.photoState(folderId)!!.walkPending)
        assertNotNull(reloaded.nextPhotoFullScan(folderId, "Pixel"))
    }

    @Test
    fun receiptAckAndEmptyWantedTriggerStatusRefreshAndCapabilityFlipUpdatesSetupPreview() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:14:22")
        fs.put(PRIMARY_MIXED_TREE, "sample.jpg", pic, modifiedMs = clock.nowMs() - 120_000L)

        // 1. Setup preview updates when folder_photos flips true -> false before confirmation.
        val setupId = (engine.beginSetup(PRIMARY_MIXED_TREE, "Mixed", "Mixed", "primary:Mixed") as BeginSetupResult.Started).folderId
        val capPreview = engine.previewFolderWithItems(setupId, FolderSpan.LAST_30_DAYS)!!.first
        assertEquals(0L, capPreview.contentItems)
        assertEquals(1L, capPreview.metadataOnlyItems)
        assertEquals(1L, capPreview.photos)

        engine.setJournalSupportsFolderPhotos(false)
        val oldPeerPreview = engine.previewFolderWithItems(setupId, FolderSpan.LAST_30_DAYS)!!.first
        assertEquals(1L, oldPeerPreview.contentItems)
        assertEquals(0L, oldPeerPreview.metadataOnlyItems)
        assertEquals(1L, oldPeerPreview.photos)

        // 2. Flip back to capable, confirm, complete scan + choose, and verify statusRefreshPending.
        engine.setJournalSupportsFolderPhotos(true)
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(setupId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val col = PhotoCollectionRef.Folder("dev-1", setupId)
        val waitingStatus = fakeStatus(setupId, "dev-1").copy(
            counts = PhotoCollectionCounts(
                scannedTotal = 1L,
                selected = 1L,
                received = 0L,
                waitingOnDevice = 1L,
            ),
        )
        assertNotNull(engine.nextPhotoFullScan(setupId, "Pixel"))
        engine.markPhotoFullScanCompleted(setupId, waitingStatus)
        assertNotNull(engine.nextPhotoConfigure(setupId, false))
        engine.markPhotoConfigureApplied(setupId, waitingStatus)
        assertNull(engine.nextPhotoStatusReport(setupId, "Pixel", false), "quiet tick must not emit redundant status report")

        val cid = engine.photoState(setupId)!!.items.keys.single()
        val wanted = CollectionWantedItem(
            candidateId = cid,
            wantedRevision = "wrev-1",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
        )
        engine.recordPhotoWanted(setupId, col, listOf(wanted))
        assertTrue(
            engine.applyPhotoReceiptAck(
                setupId,
                PixelReceiptAck(
                    collection = col,
                    candidateId = cid,
                    wantedRevision = "wrev-1",
                    rendition = RenditionIdentity(
                        renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                        transformReason = "android_saf_unverified_original",
                    ),
                    clientClass = PixelReceiptClientClass.DELIVERED,
                    receiptId = "rcpt-1",
                ),
            ),
        )
        val postReceiptReq = engine.nextPhotoStatusReport(setupId, "Pixel", false)
        assertNotNull(postReceiptReq, "receipt ack must trigger immediate photoStatus refresh")
        assertEquals(0L, postReceiptReq.waitingCount)

        val landedStatus = waitingStatus.copy(
            counts = PhotoCollectionCounts(
                scannedTotal = 1L,
                selected = 1L,
                received = 1L,
                waitingOnDevice = 0L,
            ),
        )
        engine.markPhotoStatusReported(setupId, postReceiptReq.accessState, postReceiptReq.attentionCode, landedStatus)
        assertNull(engine.nextPhotoStatusReport(setupId, "Pixel", false), "hydrated status must clear refresh flag")
        assertEquals(1L, engine.summaries(false).single().photoStatus?.counts?.received)
        assertEquals(0L, engine.summaries(false).single().photoStatus?.counts?.waitingOnDevice)

        // 3. Empty wanted batch while cached status still reports waiting > 0 also triggers refresh.
        engine.photoState(setupId)!!.hydrateStatus(waitingStatus)
        engine.recordPhotoWanted(setupId, col, emptyList())
        assertNotNull(
            engine.nextPhotoStatusReport(setupId, "Pixel", false),
            "empty wanted batch with stale waitingOnDevice > 0 must trigger status refresh",
        )
    }

    @Test
    fun photoAuthEpochAndAuthorizationCoverAllTransitionsAndNegativeTwins() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:14:22")
        val siblingTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FSibling"
        val regrantTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCameraMoved"
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")
        fs.put(siblingTree, "b.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Sibling/b.jpg")
        fs.put(regrantTree, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/CameraMoved/a.jpg")

        // Seed two opted-in folders on disk, then simulate cold-start reload where capability starts null.
        val setupEngine = FolderEngine(ledgerFile, fs, clock)
        setupEngine.setJournalSupportsFolderPhotos(true)
        val idA = (setupEngine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        val idB = (setupEngine.beginSetup(siblingTree, "Sibling", "Sibling", "primary:DCIM/Sibling") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, setupEngine.confirmFolder(idA, FolderSpan.LAST_30_DAYS))
        assertEquals(ConfirmResult.Ok, setupEngine.confirmFolder(idB, FolderSpan.LAST_30_DAYS))

        // Cold-start engine reload (journalSupportsFolderPhotos == null) scans locally without queueing photo reads;
        // discovering capability null -> true must preserve the epoch, and the next look queues them.
        val engine = FolderEngine(ledgerFile, fs, clock)
        assertNull(engine.journalSupportsFolderPhotos)
        engine.scanAll()
        assertFalse(idA in engine.pendingPhotoWalkFolderIds())
        val epochBeforeDiscovery = engine.photoAuthEpoch(idA)
        val epochBInitial = engine.photoAuthEpoch(idB)
        engine.setJournalSupportsFolderPhotos(true)
        assertEquals(epochBeforeDiscovery, engine.photoAuthEpoch(idA), "cold-start null -> true must preserve epoch")
        engine.scanAll()
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())
        // Idempotent true -> true preserves epoch and pending walk.
        engine.setJournalSupportsFolderPhotos(true)
        assertEquals(epochBeforeDiscovery, engine.photoAuthEpoch(idA), "idempotent true -> true must preserve epoch")
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())

        // True -> false bumps epoch and clears pending walk; false -> false is idempotent; false -> true bumps.
        engine.setJournalSupportsFolderPhotos(false)
        val epochAfterFalse = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterFalse > epochBeforeDiscovery)
        assertFalse(idA in engine.pendingPhotoWalkFolderIds())
        engine.setJournalSupportsFolderPhotos(false)
        assertEquals(epochAfterFalse, engine.photoAuthEpoch(idA), "idempotent false -> false must preserve epoch")
        engine.setJournalSupportsFolderPhotos(true)
        val epochAfterBackToTrue = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterBackToTrue > epochAfterFalse)

        // True -> null bumps; null -> false bumps; false -> null bumps.
        engine.setJournalSupportsFolderPhotos(null)
        val epochAfterNull = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterNull > epochAfterBackToTrue)
        engine.setJournalSupportsFolderPhotos(false)
        val epochAfterNullToFalse = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterNullToFalse > epochAfterNull)
        engine.setJournalSupportsFolderPhotos(null)
        val epochAfterFalseToNull = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterFalseToNull > epochAfterNullToFalse)
        engine.setJournalSupportsFolderPhotos(true)

        // Prepare both folders through scan + configure + wanted lease.
        engine.scanAll()
        runPendingPhotoProbes(engine, edge)
        val colA = PhotoCollectionRef.Folder("dev-1", idA)
        val colB = PhotoCollectionRef.Folder("dev-1", idB)
        engine.markPhotoFullScanCompleted(idA, fakeStatus(idA, "dev-1"))
        engine.markPhotoConfigureApplied(idA, fakeStatus(idA, "dev-1"))
        engine.markPhotoFullScanCompleted(idB, fakeStatus(idB, "dev-1"))
        engine.markPhotoConfigureApplied(idB, fakeStatus(idB, "dev-1"))
        val cidA = engine.photoState(idA)!!.items.keys.single()
        val cidB = engine.photoState(idB)!!.items.keys.single()
        val wantedA = CollectionWantedItem(
            candidateId = cidA,
            wantedRevision = "wrev-a",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        val wantedB = CollectionWantedItem(
            candidateId = cidB,
            wantedRevision = "wrev-b",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        assertTrue(engine.recordPhotoWanted(idA, colA, listOf(wantedA)))
        assertTrue(engine.recordPhotoWanted(idB, colB, listOf(wantedB)))

        val epochA = engine.photoAuthEpoch(idA)
        val epochB = engine.photoAuthEpoch(idB)
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA))
        // Wrong wantedRevision or unknown candidate fails pixel delivery only.
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA.copy(wantedRevision = "wrev-other")))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA.copy(candidateId = "missing")))

        // appPaused = true allows metadata pass, blocks pixel delivery.
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = true, requirePixelDelivery = false))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = true, requirePixelDelivery = true, wantedItem = wantedA))

        // pauseFolder allows metadata pass, blocks pixel delivery, preserves epoch.
        assertTrue(engine.pauseFolder(idA))
        assertEquals(epochA, engine.photoAuthEpoch(idA))
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA))
        assertTrue(engine.resumeFolder(idA))
        engine.markPhotoConfigureApplied(idA, fakeStatus(idA, "dev-1"))

        // configDirty (pending field edit), needsFullScan, !scanCompleted, and attention != null block pixel delivery only.
        engine.photoState(idA)!!.pauseDirty = true
        assertTrue(engine.photoState(idA)!!.configDirty)
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA))
        engine.photoState(idA)!!.pauseDirty = false
        assertFalse(engine.photoState(idA)!!.configDirty)

        engine.photoState(idA)!!.needsFullScan = true
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA))
        engine.photoState(idA)!!.needsFullScan = false

        engine.photoState(idA)!!.scanCompleted = false
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA))
        engine.photoState(idA)!!.scanCompleted = true

        fs.walkOverrides[PRIMARY_CAMERA_TREE] = WalkOutcome.PermissionLost
        engine.scanAll(idA)
        assertEquals(FolderAttention.PERMISSION_LOST, engine.folderById(idA)!!.attention)
        assertTrue(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true))
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = true, wantedItem = wantedA))
        fs.walkOverrides.remove(PRIMARY_CAMERA_TREE)

        // Negative twin: regrantAccess with identical treeUri preserves epoch.
        assertTrue(engine.regrantAccess(idA, PRIMARY_CAMERA_TREE))
        assertEquals(epochA, engine.photoAuthEpoch(idA), "unchanged treeUri regrant must preserve epoch")
        engine.scanAll(idA)
        assertNull(engine.folderById(idA)!!.attention)

        // Positive: regrantAccess with changed treeUri bumps epoch and clears pending walk.
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())
        assertTrue(engine.regrantAccess(idA, regrantTree))
        val epochAfterRegrant = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterRegrant > epochA)
        assertFalse(idA in engine.pendingPhotoWalkFolderIds())
        assertFalse(engine.isPhotoPassAuthorized(idA, epochA, appPaused = false, requirePixelDelivery = false))
        assertEquals(epochB, engine.photoAuthEpoch(idB), "sibling folder epoch must be unaffected")
        assertTrue(engine.isPhotoPassAuthorized(idB, epochB, appPaused = false, requirePixelDelivery = true, wantedItem = wantedB))
        assertTrue(engine.regrantAccess(idA, PRIMARY_CAMERA_TREE))
        engine.scanAll(idA)
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())

        // Negative twin: setKinds toggling non-photo kinds preserves epoch and pending walk.
        val epochBeforeNonPhotoKind = engine.photoAuthEpoch(idA)
        assertTrue(engine.setKinds(idA, FolderKinds(notes = false, documents = false, photos = true)))
        assertEquals(epochBeforeNonPhotoKind, engine.photoAuthEpoch(idA))
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())

        // Positive: setKinds toggling photos off and back on bumps both times and clears walk.
        assertTrue(engine.setKinds(idA, FolderKinds(photos = false)))
        val epochAfterPhotosOff = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterPhotosOff > epochBeforeNonPhotoKind)
        assertFalse(idA in engine.pendingPhotoWalkFolderIds())
        assertTrue(engine.setKinds(idA, FolderKinds(photos = true)))
        val epochAfterPhotosOn = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterPhotosOn > epochAfterPhotosOff)

        // setReadRemoteContents: changing value bumps epoch and clears pending walk; unchanged is no-op.
        engine.scanAll(idA)
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())
        val epochBeforeRemote = engine.photoAuthEpoch(idA)
        assertTrue(engine.setReadRemoteContents(idA, true))
        val epochAfterRemote = engine.photoAuthEpoch(idA)
        assertTrue(epochAfterRemote > epochBeforeRemote)
        assertFalse(idA in engine.pendingPhotoWalkFolderIds())
        engine.scanAll(idA)
        assertTrue(idA in engine.pendingPhotoWalkFolderIds())
        assertTrue(engine.setReadRemoteContents(idA, true))
        assertEquals(epochAfterRemote, engine.photoAuthEpoch(idA), "unchanged readRemoteContents must preserve epoch")
        assertTrue(idA in engine.pendingPhotoWalkFolderIds(), "unchanged readRemoteContents must preserve pending walk")

        // setPhotoPathOptedIn(false) -> setPhotoPathOptedIn(true) and false -> optInFolderPhotos both bump on each step.
        val eOpt0 = engine.photoAuthEpoch(idA)
        assertTrue(engine.setPhotoPathOptedIn(idA, false))
        val eOpt1 = engine.photoAuthEpoch(idA)
        assertTrue(eOpt1 > eOpt0)
        assertTrue(engine.setPhotoPathOptedIn(idA, true))
        val eOpt2 = engine.photoAuthEpoch(idA)
        assertTrue(eOpt2 > eOpt1)
        assertTrue(engine.setPhotoPathOptedIn(idA, false))
        val eOpt3 = engine.photoAuthEpoch(idA)
        assertTrue(eOpt3 > eOpt2)
        assertTrue(engine.optInFolderPhotos(idA))
        val eOpt4 = engine.photoAuthEpoch(idA)
        assertTrue(eOpt4 > eOpt3)

        // turnOffFolder and turnOnFolder bump epoch.
        assertTrue(engine.turnOffFolder(idA))
        val eOff = engine.photoAuthEpoch(idA)
        assertTrue(eOff > eOpt4)
        assertTrue(engine.turnOnFolder(idA))
        val eOn = engine.photoAuthEpoch(idA)
        assertTrue(eOn > eOff)
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(idA, FolderSpan.LAST_30_DAYS))

        // restartSetup bumps epoch for all folders.
        val ePreRestartA = engine.photoAuthEpoch(idA)
        val ePreRestartB = engine.photoAuthEpoch(idB)
        assertTrue(engine.restartSetup())
        assertTrue(engine.photoAuthEpoch(idA) > ePreRestartA)
        assertTrue(engine.photoAuthEpoch(idB) > ePreRestartB)

        // removeFolder -> beginSetup of same treeUri yields same deterministic folderId with strictly greater epoch (never reused).
        val eBeforeRemove = engine.photoAuthEpoch(idA)
        assertNotNull(engine.removeFolder(idA))
        val eAfterRemove = engine.photoAuthEpoch(idA)
        assertTrue(eAfterRemove > eBeforeRemove)
        val readded = engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started
        assertEquals(idA, readded.folderId)
        assertTrue(engine.photoAuthEpoch(readded.folderId) > eAfterRemove, "re-added folder must never reuse prior epoch")
        assertTrue(epochBInitial < engine.photoAuthEpoch(idB))
    }

    @Test
    fun staleEpochCommitsRejectAtomicallyAcrossAllPhotoMutatorsAndOptInResetsRuntimeFields() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:14:22")
        val movedTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera2"
        fs.put(PRIMARY_CAMERA_TREE, "p1.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/p1.jpg")
        fs.put(movedTree, "p1.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera2/p1.jpg")

        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val col = PhotoCollectionRef.Folder("dev-1", folderId)
        val initialStatus = fakeStatus(folderId, "dev-1")
        assertNotNull(engine.nextPhotoFullScanPlan(folderId, "Pixel"))
        assertTrue(engine.markPhotoFullScanCompleted(folderId, initialStatus))
        assertNotNull(engine.nextPhotoConfigurePlan(folderId, false))
        assertTrue(engine.markPhotoConfigureApplied(folderId, initialStatus))

        val ps = engine.photoState(folderId)!!
        val cid = ps.items.keys.single()
        val lease = CollectionWantedItem(
            candidateId = cid,
            wantedRevision = "wrev-1",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        assertTrue(engine.recordPhotoWanted(folderId, col, listOf(lease)))
        assertTrue(engine.notePhotoSettleHold(folderId, clock.nowMs() + 30_000L))
        val originalSettleHold = ps.settleHoldUntilMs
        assertNotNull(originalSettleHold)
        val originalSyncedRev = ps.items[cid]!!.syncedRevision
        assertNotNull(originalSyncedRev)

        // Revoke via regrantAccess(movedTree): keeps live photoStates[folderId] and pendingWanted non-empty
        // so every epoch guard is non-vacuously tested against live state!
        val staleEpoch = engine.photoAuthEpoch(folderId)
        assertTrue(engine.regrantAccess(folderId, movedTree))
        assertTrue(engine.photoAuthEpoch(folderId) > staleEpoch)
        assertTrue(ps.pendingWanted.containsKey(cid))

        val otherCol = PhotoCollectionRef.Folder("dev-stale", folderId)
        val otherStatus = fakeStatus(folderId, "dev-stale")
        assertFalse(engine.markPhotoStatusReported(folderId, "revoked", "grant_lost", otherStatus, expectedEpoch = staleEpoch))
        assertEquals("authorized" to null, ps.lastReportedAccess)

        assertFalse(engine.hydratePhotoCollection(folderId, otherCol, expectedEpoch = staleEpoch))
        assertEquals(col, ps.runtimeCollection)

        assertFalse(engine.markPhotoFullScanCompleted(folderId, otherStatus, expectedEpoch = staleEpoch))
        assertEquals(col, ps.runtimeCollection)

        ps.pauseDirty = true
        assertFalse(engine.markPhotoConfigureApplied(folderId, otherStatus, expectedEpoch = staleEpoch))
        assertTrue(ps.configDirty)
        ps.pauseDirty = false

        val fakeChangeReq = FolderPhotoScanChangesRequest(
            folderId = folderId,
            addedOrUpdated = emptyList(),
            removedIds = listOf(cid),
            completeListing = true,
        )
        assertFalse(engine.markPhotoChangesApplied(folderId, fakeChangeReq, otherStatus, expectedEpoch = staleEpoch))

        val extraLease = CollectionWantedItem(
            candidateId = "fp-999",
            wantedRevision = "wrev-999",
            selectionRevision = "srev-9",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        assertFalse(engine.recordPhotoWanted(folderId, otherCol, listOf(extraLease), expectedEpoch = staleEpoch, appPaused = false))
        assertFalse(ps.pendingWanted.containsKey("fp-999"))

        val receipt = PixelReceiptAck(
            collection = col,
            candidateId = cid,
            wantedRevision = "wrev-1",
            rendition = RenditionIdentity(RenditionKind.PROVIDER_TRANSFORMED, transformReason = "android_saf_unverified_original"),
            clientClass = PixelReceiptClientClass.DELIVERED,
            receiptId = "rcpt-stale",
        )
        assertFalse(engine.applyPhotoReceiptAck(folderId, receipt, expectedEpoch = staleEpoch))
        assertTrue(ps.pendingWanted.containsKey(cid))
        assertEquals(0L, engine.folderById(folderId)!!.itemsTakenIn)

        assertFalse(engine.releasePhotoWantedNotWanted(folderId, cid, "wrev-1", expectedEpoch = staleEpoch))
        assertTrue(ps.pendingWanted.containsKey(cid))

        assertFalse(engine.releasePhotoWantedAfterNonCopy(folderId, cid, "wrev-1", WantedNonCopyStatus.GONE, expectedEpoch = staleEpoch))
        assertTrue(ps.pendingWanted.containsKey(cid))

        assertFalse(engine.markPhotoRevisionChanged(folderId, cid, null, expectedEpoch = staleEpoch, appPaused = false, wantedItem = lease))
        assertEquals(originalSyncedRev, ps.items[cid]!!.syncedRevision)
        assertFalse(ps.items[cid]!!.reprobeRequired)

        assertFalse(engine.notePhotoSettleHold(folderId, clock.nowMs() + 99_000L, expectedEpoch = staleEpoch, appPaused = false, wantedItem = lease))
        assertEquals(originalSettleHold, ps.settleHoldUntilMs)

        assertFalse(engine.clearPhotoSettleHold(folderId, expectedEpoch = staleEpoch))
        assertEquals(originalSettleHold, ps.settleHoldUntilMs)

        assertFalse(engine.markPhotoRetryBackoff(folderId, expectedEpoch = staleEpoch))
        assertNull(ps.retryAfterMs)

        assertFalse(engine.markPhotoScanRestart(folderId, expectedEpoch = staleEpoch))
        assertFalse(ps.needsFullScan)

        // Probe chunk with stale epoch must be rejected even when a newer walk exists.
        engine.scanAll(folderId)
        val (liveWalk, _) = engine.planPendingPhotoProbes(folderId)!!
        assertFalse(engine.applyPendingPhotoProbesChunk(folderId, emptyList(), finalChunk = true, walkId = liveWalk.walkId, expectedEpoch = staleEpoch))
        assertTrue(folderId in engine.pendingPhotoWalkFolderIds())

        // Step 1 off -> on -> off turn-off race: completing turn-off for epoch1 preserves epoch3's pending turn-off.
        assertTrue(engine.setPhotoPathOptedIn(folderId, false))
        val turnOffEpoch1 = engine.photoAuthEpoch(folderId)
        assertTrue(folderId in engine.pendingPhotoTurnOffs())
        assertTrue(engine.optInFolderPhotos(folderId))
        assertFalse(folderId in engine.pendingPhotoTurnOffs())
        assertTrue(engine.setPhotoPathOptedIn(folderId, false))
        val turnOffEpoch2 = engine.photoAuthEpoch(folderId)
        assertTrue(turnOffEpoch2 > turnOffEpoch1)
        assertTrue(folderId in engine.pendingPhotoTurnOffs())
        assertFalse(engine.markPhotoTurnOffCompleted(folderId, expectedEpoch = turnOffEpoch1))
        assertTrue(folderId in engine.pendingPhotoTurnOffs(), "stale turn-off completion must not clear newer opt-out")
        assertTrue(engine.markPhotoTurnOffCompleted(folderId, expectedEpoch = turnOffEpoch2))
        assertFalse(folderId in engine.pendingPhotoTurnOffs())

        // optInExistingFolder resets all 6 transient runtime fields.
        val dirtyState = PhotoFolderState().apply {
            runtimeCollection = col
            lastStatus = initialStatus
            retryAfterMs = clock.nowMs() + 10_000L
            settleHoldUntilMs = clock.nowMs() + 20_000L
            lastReportedAccess = "revoked" to "grant_lost"
            statusRefreshPending = true
        }
        dirtyState.optInExistingFolder(emptyList())
        assertNull(dirtyState.runtimeCollection)
        assertNull(dirtyState.lastStatus)
        assertNull(dirtyState.retryAfterMs)
        assertNull(dirtyState.settleHoldUntilMs)
        assertNull(dirtyState.lastReportedAccess)
        assertFalse(dirtyState.statusRefreshPending)
    }

    @Test
    fun concurrentFullScanChangesConfigureAndTimeoutMappingPreserveNewerState() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val picA = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        val picB = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:01:00")
        val picBEdited = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:01:30") + ByteArray(64) { 7 }
        val picC = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:02:00")
        val picD = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:03:00")
        val picE = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:04:00")

        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", picA, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", picB, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/b.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "c.jpg", picC, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/c.jpg")

        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val ps = engine.photoState(folderId)!!
        val cidA = ps.items.values.first { it.relPath == "a.jpg" }.candidateId
        val cidB = ps.items.values.first { it.relPath == "b.jpg" }.candidateId
        val cidC = ps.items.values.first { it.relPath == "c.jpg" }.candidateId
        assertNull(ps.items[cidA]!!.syncedRevision)

        // 1. Build Step 3 full-scan plan, then mutate concurrently (add d.jpg, edit b.jpg, delete unsynced a.jpg, unlockPhotoHistory).
        val epoch = engine.photoAuthEpoch(folderId)
        val scanPlan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertEquals(3, scanPlan.sentCandidates.size)

        fs.remove(PRIMARY_CAMERA_TREE, "a.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", picBEdited, modifiedMs = clock.nowMs() - 60_000L, docId = "primary:DCIM/Camera/b.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "d.jpg", picD, modifiedMs = clock.nowMs() - 60_000L, docId = "primary:DCIM/Camera/d.jpg")
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.all()))
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)

        // Complete the earlier full scan with its snapshotted plan.
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = scanPlan))
        val cidD = ps.items.values.first { it.relPath == "d.jpg" }.candidateId
        assertEquals(ps.items[cidC]!!.revision, ps.items[cidC]!!.syncedRevision, "unchanged sent item must be marked synced")
        assertTrue(ps.items[cidB]!!.syncedRevision != ps.items[cidB]!!.revision, "concurrently edited item must NOT be marked synced at new revision")
        assertNull(ps.items[cidD]!!.syncedRevision, "concurrently added item must NOT be marked synced")
        assertTrue(cidA in ps.pendingRemovedIds, "unsynced item deleted during in-flight full scan must be queued for removal to prevent ghost")
        assertTrue(ps.needsFullScan, "concurrent unlockPhotoHistory must preserve needsFullScan")

        // Finish the follow-up full scan cleanly.
        val scanPlan2 = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = scanPlan2))
        assertFalse(ps.needsFullScan)
        assertTrue(ps.pendingRemovedIds.isEmpty())

        // 2. Step 5 concurrent unsynced deletion during in-flight scan/changes prevents ghost candidate.
        fs.put(PRIMARY_CAMERA_TREE, "e.jpg", picE, modifiedMs = clock.nowMs() - 60_000L, docId = "primary:DCIM/Camera/e.jpg")
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val cidE = ps.items.values.first { it.relPath == "e.jpg" }.candidateId
        assertNull(ps.items[cidE]!!.syncedRevision)
        val changes = engine.nextPhotoChanges(folderId)
        assertEquals(1, changes.size)
        assertEquals(listOf(cidE), changes[0].addedOrUpdated.map { it.candidateId })
        fs.remove(PRIMARY_CAMERA_TREE, "e.jpg")
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertNull(ps.items[cidE])
        assertTrue(engine.markPhotoChangesApplied(folderId, changes[0], fakeStatus(folderId, "dev-1"), expectedEpoch = epoch))
        assertTrue(cidE in ps.pendingRemovedIds, "unsynced candidate deleted during in-flight scan/changes must be recorded in pendingRemovedIds")
        val removalChanges = engine.nextPhotoChanges(folderId)
        assertEquals(listOf(cidE), removalChanges.single().removedIds)
        assertTrue(engine.markPhotoChangesApplied(folderId, removalChanges.single(), fakeStatus(folderId, "dev-1"), expectedEpoch = epoch))
        assertTrue(ps.pendingRemovedIds.isEmpty())

        // 3. Step 4 configure and unlockHistory mutual exclusion (even if in-flight configure fails with 503 or succeeds later).
        ps.pendingRange = RangeSpec.none()
        ps.pendingWidenRange = null
        assertTrue(ps.configDirty)
        val cfgPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(RangeSpec.none(), cfgPlan.request.range)
        assertNull(cfgPlan.request.widenRange)

        // Concurrent unlockPhotoHistory clears pendingRange immediately so range and widenRange NEVER coexist.
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.all()))
        assertNull(ps.pendingRange, "unlockHistory must clear mutually exclusive pendingRange immediately")
        assertEquals(RangeSpec.all(), ps.pendingWidenRange)

        // When earlier configure(range=none) succeeds, configDirty and newer pendingWidenRange survive.
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = cfgPlan))
        assertTrue(ps.configDirty, "concurrent unlockPhotoHistory must keep configDirty=true")
        assertNull(ps.pendingRange)
        assertEquals(RangeSpec.all(), ps.pendingWidenRange)

        // Drain the follow-up scan & configure, then verify concurrent owner mutations preserve their dirty flags.
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val scanPlan3 = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = scanPlan3))
        val drainWiden = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = drainWiden))
        assertFalse(ps.configDirty)

        val ownerMutations: List<() -> Unit> = listOf(
            { assertTrue(engine.pauseFolder(folderId)) },
            { assertTrue(engine.resumeFolder(folderId)) },
            { assertTrue(engine.setPhotoKeepOriginals(folderId, true)) },
            { assertTrue(engine.setPhotoInterpretation(folderId, FolderInterpretation.MIXED)) },
            { assertTrue(engine.setFacet(folderId, FacetOption("work", "Work"))) },
        )
        for (mutate in ownerMutations) {
            ps.pendingInitialRange = RangeSpec.none()
            val p = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
            mutate()
            assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = p))
            assertNull(ps.pendingInitialRange, "applied initial_range must clear even when another field mutated concurrently")
            assertTrue(ps.configDirty, "concurrent owner mutation during in-flight configure must keep configDirty=true")
            val followUp = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
            assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), expectedEpoch = epoch, plan = followUp))
            assertFalse(ps.configDirty)
        }

        // 4. resolvePhotoAuthStatus mapping (timeout fails closed distinctly from revoked and pairing-left).
        assertEquals(
            PhotoAuthStatus.TIMED_OUT,
            resolvePhotoAuthStatus(pairingBefore = true, folderPhotosEnabled = true, actorResult = null, pairingAfter = true),
        )
        assertEquals(
            PhotoAuthStatus.PAIRING_LEFT,
            resolvePhotoAuthStatus(pairingBefore = true, folderPhotosEnabled = true, actorResult = null, pairingAfter = false),
        )
        assertEquals(
            PhotoAuthStatus.PAIRING_LEFT,
            resolvePhotoAuthStatus(pairingBefore = false, folderPhotosEnabled = true, actorResult = true, pairingAfter = true),
        )
        assertEquals(
            PhotoAuthStatus.REVOKED,
            resolvePhotoAuthStatus(pairingBefore = true, folderPhotosEnabled = false, actorResult = true, pairingAfter = true),
        )
        assertEquals(
            PhotoAuthStatus.REVOKED,
            resolvePhotoAuthStatus(pairingBefore = true, folderPhotosEnabled = true, actorResult = false, pairingAfter = true),
        )
        assertEquals(
            PhotoAuthStatus.AUTHORIZED,
            resolvePhotoAuthStatus(pairingBefore = true, folderPhotosEnabled = true, actorResult = true, pairingAfter = true),
        )
    }

    @Test
    fun automaticInitialRangeStaysDistinctFromExplicitRangeAndHandlesHFirstRetryAndPriorJournal() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:14:22")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")

        // 1. Automatic confirmFolder bootstrap uses initial_range="none" (never ordinary range="none").
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val ps = engine.photoState(folderId)!!
        assertEquals(RangeSpec.none(), ps.pendingInitialRange)
        assertNull(ps.pendingRange)
        assertNull(ps.pendingWidenRange)

        assertNotNull(engine.nextPhotoFullScanPlan(folderId, "Pixel"))
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1")))
        val autoPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(RangeSpec.none(), autoPlan.request.initialRange)
        assertNull(autoPlan.request.range)
        assertNull(autoPlan.request.widenRange)
        val autoJson = autoPlan.request.toJsonMap()
        assertEquals("none", autoJson["initial_range"])
        assertFalse(autoJson.containsKey("range"))
        assertFalse(autoJson.containsKey("widen_range"))

        // 2. Concurrent explicit setInitialRange(RangeSpec.none()) stays 100% distinct from automatic initial_range="none"!
        ps.setInitialRange(RangeSpec.none())
        assertNull(ps.pendingInitialRange)
        assertEquals(RangeSpec.none(), ps.pendingRange)
        assertNull(ps.pendingWidenRange)
        // Earlier automatic configure(initial_range="none") returning 200 OK must NOT clear explicit pendingRange="none"!
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = autoPlan))
        assertTrue(ps.configDirty)
        assertNull(ps.pendingInitialRange)
        assertEquals(RangeSpec.none(), ps.pendingRange)
        // Complete follow-up scan, then verify explicit RangeSpec.none() serializes as "range":"none" (NOT "initial_range").
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1")))
        val explicitNonePlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertNull(explicitNonePlan.request.initialRange)
        assertEquals(RangeSpec.none(), explicitNonePlan.request.range)
        assertNull(explicitNonePlan.request.widenRange)
        val explicitNoneJson = explicitNonePlan.request.toJsonMap()
        assertEquals("none", explicitNoneJson["range"])
        assertFalse(explicitNoneJson.containsKey("initial_range"))
        assertFalse(explicitNoneJson.containsKey("widen_range"))

        // 3. Persistence distinguishes explicit none vs automatic none AND migrates legacy pre-upgrade pending_range="none".
        val reloadedExplicit = PhotoFolderState.fromJsonText(ps.toJsonText())
        assertEquals(RangeSpec.none(), reloadedExplicit.pendingRange)
        assertNull(reloadedExplicit.pendingInitialRange)

        val autoState = PhotoFolderState(pendingInitialRange = RangeSpec.none())
        val reloadedAuto = PhotoFolderState.fromJsonText(autoState.toJsonText())
        assertEquals(RangeSpec.none(), reloadedAuto.pendingInitialRange)
        assertNull(reloadedAuto.pendingRange)

        val legacyPreUpgradeJson = """{"schema":1,"next_seq":1,"items":{},"scan_completed":false,"needs_full_scan":true,"config_dirty":true,"pending_range":"none"}"""
        val migratedLegacy = PhotoFolderState.fromJsonText(legacyPreUpgradeJson)
        assertEquals(RangeSpec.none(), migratedLegacy.pendingInitialRange)
        assertNull(migratedLegacy.pendingRange)
        assertFalse(migratedLegacy.interpretationDirty)
        assertFalse(migratedLegacy.keepOriginalsDirty)
        assertFalse(migratedLegacy.pauseDirty)
        assertFalse(migratedLegacy.facetDirty)
        assertFalse(migratedLegacy.activateNextScan, "migration must never invent activate=true")

        val corruptHistoricalInitialJson = """{"schema":1,"next_seq":1,"items":{},"scan_completed":true,"needs_full_scan":false,"config_dirty":true,"pending_initial_range":"30d"}"""
        val sanitizedCorrupt = PhotoFolderState.fromJsonText(corruptHistoricalInitialJson)
        assertNull(sanitizedCorrupt.pendingInitialRange)
        assertNull(sanitizedCorrupt.pendingRange)
        assertNull(sanitizedCorrupt.pendingWidenRange)

        // 4. Prior journal (ignores initial_range="none", returns substate="choose", hasChosenRange()==false):
        //    clears pendingInitialRange without falling back to range="none", and explicit unlockPhotoHistory
        //    sends explicit "range" (NOT "widen_range", which would 400 collection_no_chosen_range).
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = explicitNonePlan))
        assertTrue(engine.optInFolderPhotos(folderId))
        val optInScan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        val priorUnchosenStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-1", folderId),
            displayName = "Camera",
            state = PhotoCollectionState.SETTING_UP,
            substate = "choose",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
            counts = PhotoCollectionCounts(scannedTotal = 0L),
            historyEstimates = mapOf(
                "none" to CollectionRangeEstimate(covered = false),
                "30d" to CollectionRangeEstimate(photos = 1L, covered = false),
            ),
        )
        assertFalse(priorUnchosenStatus.hasChosenRange())
        assertTrue(engine.markPhotoFullScanCompleted(folderId, priorUnchosenStatus, plan = optInScan))
        val priorAutoPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(RangeSpec.none(), priorAutoPlan.request.initialRange)
        assertNull(priorAutoPlan.request.range)
        assertTrue(engine.markPhotoConfigureApplied(folderId, priorUnchosenStatus, plan = priorAutoPlan))
        assertNull(ps.pendingInitialRange)
        assertNull(ps.pendingRange)
        assertFalse(ps.configDirty)
        assertNull(engine.nextPhotoConfigurePlan(folderId, appPaused = false), "must not retry or fall back to range=none on prior journal")

        // Explicit unlock on unchosen prior journal emits explicit "range" (even when unlocking 30d or none).
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.days30()))
        assertNull(ps.pendingInitialRange)
        assertEquals(RangeSpec.days30(), ps.pendingRange)
        assertNull(ps.pendingWidenRange)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, priorUnchosenStatus))
        val priorExplicitPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertNull(priorExplicitPlan.request.initialRange)
        assertEquals(RangeSpec.days30(), priorExplicitPlan.request.range)
        assertNull(priorExplicitPlan.request.widenRange)

        // Once journal has a chosen range (e.g. "30d" covered), explicit unlockPhotoHistory emits "widen_range".
        val chosen30dStatus = priorUnchosenStatus.copy(
            state = PhotoCollectionState.ON,
            substate = "steady",
            historyEstimates = mapOf("30d" to CollectionRangeEstimate(photos = 1L, covered = true)),
        )
        assertTrue(chosen30dStatus.hasChosenRange())
        assertTrue(engine.markPhotoConfigureApplied(folderId, chosen30dStatus, plan = priorExplicitPlan))
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.all()))
        assertNull(ps.pendingInitialRange)
        assertNull(ps.pendingRange)
        assertEquals(RangeSpec.all(), ps.pendingWidenRange)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, chosen30dStatus))
        val widenPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertNull(widenPlan.request.initialRange)
        assertNull(widenPlan.request.range)
        assertEquals(RangeSpec.all(), widenPlan.request.widenRange)

        // 5. scanOlderPhotos before scanCompleted keeps automatic pendingInitialRange="none" (never ordinary pendingRange).
        val freshState = PhotoFolderState(scanCompleted = false, needsFullScan = true)
        freshState.scanOlderPhotos()
        assertEquals(RangeSpec.none(), freshState.pendingInitialRange)
        assertNull(freshState.pendingRange)
        assertNull(freshState.pendingWidenRange)
    }

    @Test
    fun receiptAckBindingRejectsWrongCandidateCollectionOrRevisionAndAllowsCrossSourceDuplicateRendition() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val engine = FolderEngine(File(dir, "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic1 = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        val pic2 = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:01:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic1, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", pic2, modifiedMs = clock.nowMs() - 110_000L, docId = "primary:DCIM/Camera/b.jpg")

        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val col = PhotoCollectionRef.Folder("dev-1", folderId)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1")))
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1")))

        val ps = engine.photoState(folderId)!!
        val cidA = ps.items.values.first { it.relPath == "a.jpg" }.candidateId
        val cidB = ps.items.values.first { it.relPath == "b.jpg" }.candidateId
        val leaseA = CollectionWantedItem(cidA, wantedRevision = "wrev-a", selectionRevision = "srev-1", deliveryMode = PhotoDeliveryMode.ORIGINAL, maxBytes = ORIGINAL_MAX_BYTES, reasonKind = "keep")
        val leaseB = CollectionWantedItem(cidB, wantedRevision = "wrev-b", selectionRevision = "srev-1", deliveryMode = PhotoDeliveryMode.ORIGINAL, maxBytes = ORIGINAL_MAX_BYTES, reasonKind = "keep")
        assertTrue(engine.recordPhotoWanted(folderId, col, listOf(leaseA, leaseB)))
        val epoch = engine.photoAuthEpoch(folderId)

        // 1. Upload A receiving a valid ACK naming queued item B MUST be rejected and must NOT release B or A!
        val ackForB = PixelReceiptAck(
            collection = col,
            candidateId = cidB,
            wantedRevision = "wrev-b",
            rendition = RenditionIdentity(RenditionKind.PROVIDER_TRANSFORMED, transformReason = "android_saf_unverified_original"),
            clientClass = PixelReceiptClientClass.DELIVERED,
            receiptId = "rcpt-b",
        )
        assertFalse(
            engine.applyPhotoReceiptAck(
                folderId = folderId,
                ack = ackForB,
                expectedEpoch = epoch,
                expectedCollection = col,
                expectedCandidateId = cidA,
                expectedWantedRevision = "wrev-a",
            ),
        )
        assertTrue(ps.pendingWanted.containsKey(cidA))
        assertTrue(ps.pendingWanted.containsKey(cidB))
        assertEquals(0L, engine.folderById(folderId)!!.itemsTakenIn)

        // 2. Wrong collection or wrong wantedRevision MUST be rejected!
        val ackWrongCol = ackForB.copy(
            collection = PhotoCollectionRef.Folder("dev-other", folderId),
            candidateId = cidA,
            wantedRevision = "wrev-a",
        )
        assertFalse(
            engine.applyPhotoReceiptAck(
                folderId = folderId,
                ack = ackWrongCol,
                expectedEpoch = epoch,
                expectedCollection = col,
                expectedCandidateId = cidA,
                expectedWantedRevision = "wrev-a",
            ),
        )
        val ackWrongRev = ackForB.copy(candidateId = cidA, wantedRevision = "wrev-wrong")
        assertFalse(
            engine.applyPhotoReceiptAck(
                folderId = folderId,
                ack = ackWrongRev,
                expectedEpoch = epoch,
                expectedCollection = col,
                expectedCandidateId = cidA,
                expectedWantedRevision = "wrev-a",
            ),
        )
        assertEquals(2, ps.pendingWanted.size)
        assertEquals(0L, engine.folderById(folderId)!!.itemsTakenIn)

        // 3. Cross-source duplicate ACK echoing request-scoped (col, cidA, wrev-a) with canonical ORIGINAL rendition + digest SUCCEEDS!
        val crossSourceDupAck = PixelReceiptAck(
            collection = col,
            candidateId = cidA,
            wantedRevision = "wrev-a",
            rendition = RenditionIdentity(renditionKind = RenditionKind.ORIGINAL, revision = "canonical-orig-rev"),
            digests = DigestEvidence(
                original = OriginalDigest(
                    sha256 = "a".repeat(64),
                    bytes = 12_345L,
                    trust = OriginalDigestTrust.JOURNAL_VERIFIED_ORIGINAL,
                ),
                resolutionState = IdentityResolutionState.RESOLVED_BY_ORIGINAL,
            ),
            clientClass = PixelReceiptClientClass.DELIVERED,
            receiptId = "rcpt-dup-a",
        )
        assertTrue(
            engine.applyPhotoReceiptAck(
                folderId = folderId,
                ack = crossSourceDupAck,
                expectedEpoch = epoch,
                expectedCollection = col,
                expectedCandidateId = cidA,
                expectedWantedRevision = "wrev-a",
            ),
        )
        assertFalse(ps.pendingWanted.containsKey(cidA))
        assertTrue(ps.pendingWanted.containsKey(cidB), "queued item B must stay pending after A commits")
        assertEquals(1L, engine.folderById(folderId)!!.itemsTakenIn)
    }

    @Test
    fun automaticSetupRepeatScansAndSingleEditsPreserveJournalSettingsAndTombstone() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        val pic2 = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:05:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")

        // 1. Default fresh setup: scan/start sends activate=true + interpretation (omits keep_originals & facet);
        //    configure sends strictly {"folder_id", "initial_range": "none"} even while appPaused=true.
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val firstScan = engine.nextPhotoFullScanPlan(folderId, "Pixel", consumeActivation = true)!!
        val firstScanJson = firstScan.start.toJsonMap()
        assertEquals(true, firstScanJson["activate"])
        assertEquals("personal_photo_collection", firstScanJson["interpretation"])
        assertFalse(firstScanJson.containsKey("keep_originals"))
        assertFalse(firstScanJson.containsKey("facet"))
        // One-shot consumeActivation persists activateNextScan=false BEFORE the request leaves the device,
        // so a retry after a lost reply sends activate=false (never replaying activate=true over a later turn-off).
        assertFalse(engine.photoState(folderId)!!.activateNextScan)
        val reloadedAfterConsume = FolderEngine(ledgerFile, fs, clock)
        reloadedAfterConsume.setJournalSupportsFolderPhotos(true)
        assertFalse(reloadedAfterConsume.photoState(folderId)!!.activateNextScan)
        assertEquals(false, reloadedAfterConsume.nextPhotoFullScanPlan(folderId, "Pixel", consumeActivation = true)!!.start.activate)

        assertTrue(engine.hydratePhotoCollection(folderId, PhotoCollectionRef.Folder("dev-1", folderId), plan = firstScan))

        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = firstScan))
        // Incremental scan/changes must wait until initial_range="none" commits.
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", pic2, modifiedMs = clock.nowMs() - 90_000L, docId = "primary:DCIM/Camera/b.jpg")
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.nextPhotoChanges(folderId).isEmpty(), "buildPendingChanges must wait while pendingInitialRange is pending")

        val autoCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = true)!!
        assertEquals(
            linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
            autoCfg.request.toJsonMap(),
        )
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = autoCfg))
        assertEquals(1, engine.nextPhotoChanges(folderId).size, "buildPendingChanges must resume once initial_range clears")
        engine.markPhotoChangesApplied(folderId, engine.nextPhotoChanges(folderId).single(), fakeStatus(folderId, "dev-1"))

        // 2. Explicit single-setting edits emit ONLY the edited field; appPaused=true never injects paused.
        assertTrue(engine.setFacet(folderId, FacetOption("work", "Work")))
        val facetCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = true)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "facet" to "work"), facetCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = facetCfg))

        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        val keepCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = true)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "keep_originals" to true), keepCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = keepCfg))

        assertTrue(engine.setPhotoInterpretation(folderId, FolderInterpretation.MIXED))
        val interpCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = true)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "interpretation" to "mixed"), interpCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = interpCfg))

        assertTrue(engine.pauseFolder(folderId))
        val pauseCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to true), pauseCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = pauseCfg))

        // resumeFolder while appPaused=true still sends paused=false (never appPaused=true).
        assertTrue(engine.resumeFolder(folderId))
        val resumeCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = true)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to false), resumeCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = resumeCfg))

        // 3. Routine rescans (409 scan_restart, scanOlderPhotos, unlockPhotoHistory) send activate=false and omit keep_originals/facet.
        assertTrue(engine.markPhotoScanRestart(folderId))
        val restartScan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        val restartScanJson = restartScan.start.toJsonMap()
        assertEquals(false, restartScanJson["activate"])
        assertFalse(restartScanJson.containsKey("keep_originals"))
        assertFalse(restartScanJson.containsKey("facet"))
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = restartScan))
        assertNull(engine.nextPhotoConfigurePlan(folderId, appPaused = false))

        assertTrue(engine.scanOlderPhotos(folderId))
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val olderScan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertEquals(false, olderScan.start.activate)
        assertNull(olderScan.start.keepOriginals)
        assertNull(olderScan.start.facet)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = olderScan))
        assertNull(engine.nextPhotoConfigurePlan(folderId, appPaused = false))

        // Explicit setPhotoKeepOriginals(false) during a pending full scan omits keep_originals on scan/start and sends false on configure.
        assertTrue(engine.markPhotoScanRestart(folderId))
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        val scanWithKeepOff = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertNull(scanWithKeepOff.start.keepOriginals)
        assertEquals(false, scanWithKeepOff.start.activate)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = scanWithKeepOff))
        val keepOffCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "keep_originals" to false), keepOffCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = keepOffCfg))

        // unlockPhotoHistory sends activate=false on scan/start and ONLY widen_range on configure.
        assertTrue(engine.unlockPhotoHistory(folderId, RangeSpec.all()))
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val unlockScan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertEquals(false, unlockScan.start.activate)
        assertNull(unlockScan.start.keepOriginals)
        assertNull(unlockScan.start.facet)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = unlockScan))
        val widenCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "widen_range" to "all"), widenCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = widenCfg))

        // 4. Explicit dirty named->none emits literal JSON null on configure.facet, clears cleanly without pixel deadlock,
        //    while redundant none->none and automatic configure omit facet completely.
        val epoch = engine.photoAuthEpoch(folderId)
        assertTrue(engine.setFacet(folderId, FacetOption("personal", "Personal")))
        assertTrue(engine.photoState(folderId)!!.facetDirty)
        val setFacetPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals("""{"folder_id":"$folderId","facet":"personal"}""", toJson(setFacetPlan.request.toJsonMap()))
        assertFalse(setFacetPlan.request.clearFacet)
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = setFacetPlan))
        assertFalse(engine.photoState(folderId)!!.facetDirty)

        // Explicit named -> none marks facetDirty and serializes {"folder_id": "...", "facet": null} (no new field/route).
        assertTrue(engine.setFacet(folderId, null))
        assertTrue(engine.photoState(folderId)!!.facetDirty)
        assertTrue(engine.photoState(folderId)!!.hasPendingConfigure())
        val clearFacetPlan = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertNull(clearFacetPlan.request.facet)
        assertTrue(clearFacetPlan.request.clearFacet)
        val clearFacetJson = toJson(clearFacetPlan.request.toJsonMap())
        assertEquals("""{"folder_id":"$folderId","facet":null}""", clearFacetJson)
        val parsedClear = parseJson(clearFacetJson) as Map<*, *>
        assertTrue(parsedClear.containsKey("facet"))
        assertNull(parsedClear["facet"])
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = clearFacetPlan))
        assertFalse(engine.photoState(folderId)!!.facetDirty)
        assertFalse(engine.photoState(folderId)!!.hasPendingConfigure())
        assertNull(engine.nextPhotoConfigurePlan(folderId, appPaused = false))
        assertTrue(engine.isPhotoPassAuthorized(folderId, epoch, appPaused = false, requirePixelDelivery = true))

        // Redundant none -> none does NOT mark facetDirty or send facet:null.
        assertTrue(engine.setFacet(folderId, null))
        assertFalse(engine.photoState(folderId)!!.facetDirty)
        assertFalse(engine.photoState(folderId)!!.hasPendingConfigure())
        assertNull(engine.nextPhotoConfigurePlan(folderId, appPaused = false))

        // Automatic configure with clearFacet=false omits facet key completely.
        val autoOnlyJson = toJson(FolderPhotoConfigureRequest(folderId = folderId, initialRange = RangeSpec.none()).toJsonMap())
        assertEquals("""{"folder_id":"$folderId","initial_range":"none"}""", autoOnlyJson)
        assertFalse((parseJson(autoOnlyJson) as Map<*, *>).containsKey("facet"))
    }

    @Test
    fun nondefaultSetupRestartSetupSteadyConfirmAndPerFieldConcurrencyWorkCleanly() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val ledgerFile = File(dir, "ledger.json")
        val engine = FolderEngine(ledgerFile, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")

        // 1. Fresh setup with nondefault choices (keepOriginals=true, MIXED, facet="work"):
        //    initial scan/start seeds interpretation + keep_originals=true + facet="work" + activate=true;
        //    automatic configure sends strictly initial_range="none" (omits interpretation/keep_originals/facet/paused/display_name).
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        assertTrue(engine.setPhotoInterpretation(folderId, FolderInterpretation.MIXED))
        assertTrue(engine.setFacet(folderId, FacetOption("work", "Work")))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val scan1 = engine.nextPhotoFullScanPlan(folderId, "Pixel", consumeActivation = true)!!
        assertEquals(true, scan1.start.activate)
        assertEquals(FolderInterpretation.MIXED, scan1.start.interpretation)
        assertEquals(true, scan1.start.keepOriginals)
        assertEquals("work", scan1.start.facet)
        assertEquals(InitialSetupSeedState.RECONCILE, engine.photoState(folderId)!!.initialSeedState)
        assertTrue(engine.hydratePhotoCollection(folderId, PhotoCollectionRef.Folder("dev-1", folderId), plan = scan1))
        assertEquals(InitialSetupSeedState.NONE, engine.photoState(folderId)!!.initialSeedState)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = scan1))
        val cfg1 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(
            linkedMapOf<String, Any?>(
                "folder_id" to folderId,
                "initial_range" to "none",
            ),
            cfg1.request.toJsonMap(),
        )
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = cfg1))
        assertFalse(engine.photoState(folderId)!!.configDirty)

        // 2. restartSetup of a PAUSED folder -> confirmFolder restores PAUSED; full scan is withheld while PAUSED
        //    (no sync storm, photoScanning=false), then runs on resume without inventing activate=true and without
        //    leaking setup-time keep_originals/interpretation edits into configure.
        assertTrue(engine.pauseFolder(folderId))
        val pCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = pCfg))
        assertTrue(engine.restartSetup())
        assertFalse(engine.photoState(folderId)!!.activateNextScan, "restartSetup must not invent activate=true")
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        assertTrue(engine.setPhotoInterpretation(folderId, FolderInterpretation.PERSONAL_PHOTO_COLLECTION))
        assertTrue(engine.setFacet(folderId, null))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        assertEquals(FolderMode.PAUSED, engine.folderById(folderId)!!.mode)
        runPendingPhotoProbes(engine, edge)
        assertNull(engine.nextPhotoFullScanPlan(folderId, "Pixel"), "PAUSED folder must withhold full scan")
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false), "PAUSED folder awaiting scan must not spin onQueued")
        assertFalse(engine.summaries(appPaused = false).single().photoScanning, "PAUSED folder must not read photoScanning=true")

        assertTrue(engine.resumeFolder(folderId))
        assertEquals(FolderMode.ON, engine.folderById(folderId)!!.mode)
        val scan2 = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertEquals(false, scan2.start.activate, "restartSetup / branch restart must not invent activate=true")
        assertEquals(FolderInterpretation.PERSONAL_PHOTO_COLLECTION, scan2.start.interpretation)
        assertNull(scan2.start.keepOriginals)
        assertNull(scan2.start.facet)
        // Ordinary repoint via regrantAccess also never invents activate=true.
        val movedTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCameraRepoint"
        fs.put(movedTree, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/CameraRepoint/a.jpg")
        assertTrue(engine.regrantAccess(folderId, movedTree))
        assertFalse(engine.photoState(folderId)!!.activateNextScan, "ordinary repoint must not invent activate=true")
        assertTrue(engine.regrantAccess(folderId, PRIMARY_CAMERA_TREE))
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = scan2))
        val cfg2 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(
            linkedMapOf<String, Any?>(
                "folder_id" to folderId,
                "initial_range" to "none",
                "paused" to false,
            ),
            cfg2.request.toJsonMap(),
        )
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = cfg2))
        assertTrue(engine.pauseFolder(folderId))
        val pauseCfg2 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to true), pauseCfg2.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = pauseCfg2))

        // 3. Negative twin: steady-state confirmFolder ("Bring in older files", mode=ON) while !scanCompleted
        //    MUST preserve explicit in-flight interpretationDirty and keepOriginalsDirty edits.
        assertTrue(engine.resumeFolder(folderId))
        val resumeCfg2 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to false), resumeCfg2.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = resumeCfg2))
        assertTrue(engine.restartSetup())
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        assertEquals(FolderMode.ON, engine.folderById(folderId)!!.mode)
        assertFalse(engine.photoState(folderId)!!.scanCompleted)
        // Owner edits interpretation and keepOriginals while initial scan hasn't finished yet, then taps "Bring in older files".
        assertTrue(engine.setPhotoInterpretation(folderId, FolderInterpretation.MIXED))
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.ALL))
        assertTrue(engine.photoState(folderId)!!.interpretationDirty, "steady-state confirmFolder must preserve interpretationDirty")
        assertTrue(engine.photoState(folderId)!!.keepOriginalsDirty, "steady-state confirmFolder must preserve keepOriginalsDirty")
        runPendingPhotoProbes(engine, edge)
        val scan3 = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = scan3))
        val cfg3 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(
            linkedMapOf<String, Any?>(
                "folder_id" to folderId,
                "interpretation" to "mixed",
                "keep_originals" to false,
                "initial_range" to "none",
            ),
            cfg3.request.toJsonMap(),
        )
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = cfg3))

        // 4. Per-field concurrent edits & ABA edit + offline persistence + legacy migration + facet_dirty sanitization.
        assertTrue(engine.pauseFolder(folderId))
        val inFlightPause = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        // Concurrent edit to keepOriginals (field B) while pause (field A) is in flight: A clears, B stays!
        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = inFlightPause))
        assertFalse(engine.photoState(folderId)!!.pauseDirty, "applied field A must clear even when field B mutated")
        assertTrue(engine.photoState(folderId)!!.keepOriginalsDirty, "concurrently mutated field B must stay dirty")

        // ABA edit on same field while in flight keeps field dirty.
        val inFlightKeep = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = inFlightKeep))
        assertTrue(engine.photoState(folderId)!!.keepOriginalsDirty, "ABA edit on same field must keep field dirty")

        // Offline reload preserves single-field dirty flag and contains zero journal identity.
        val photoFile = File(dir, "photos/$folderId.json")
        val persistedText = photoFile.readText()
        assertTrue("\"keep_originals_dirty\":true" in persistedText)
        assertFalse("interpretation_dirty" in persistedText)
        assertFalse("pause_dirty" in persistedText)
        assertFalse("dev-1" in persistedText)
        val reloaded = FolderEngine(ledgerFile, fs, clock)
        reloaded.setJournalSupportsFolderPhotos(true)
        val reloadedCfg = reloaded.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "keep_originals" to true), reloadedCfg.request.toJsonMap())

        // Legacy bare config_dirty=true with no range or dirty fields does not infer dirty flags or deadlock,
        // and absent activate_next_scan defaults to !scanCompleted.
        val legacyScanned = PhotoFolderState.fromJsonText(
            """{"schema":1,"next_seq":1,"items":{},"scan_completed":true,"needs_full_scan":false,"config_dirty":true}""",
        )
        assertFalse(legacyScanned.configDirty)
        assertFalse(legacyScanned.activateNextScan)
        assertFalse(legacyScanned.interpretationDirty)
        assertFalse(legacyScanned.keepOriginalsDirty)
        assertFalse(legacyScanned.pauseDirty)
        assertFalse(legacyScanned.facetDirty)

        // Persisted facet_dirty=true when FolderRecord.facet==null (offline named->none clear) survives reload
        // and flushes explicit {"folder_id": "...", "facet": null} without deadlock.
        photoFile.writeText(
            """{"schema":1,"next_seq":2,"items":{},"scan_completed":true,"needs_full_scan":false,"config_dirty":true,"facet_dirty":true}""",
        )
        val persistedClearEngine = FolderEngine(ledgerFile, fs, clock)
        persistedClearEngine.setJournalSupportsFolderPhotos(true)
        assertTrue(persistedClearEngine.photoState(folderId)!!.facetDirty)
        assertTrue(persistedClearEngine.photoState(folderId)!!.configDirty)
        val persistedClearPlan = persistedClearEngine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(persistedClearPlan.request.clearFacet)
        assertNull(persistedClearPlan.request.facet)
        assertEquals("""{"folder_id":"$folderId","facet":null}""", toJson(persistedClearPlan.request.toJsonMap()))
        // Concurrent setFacet("work") while clear is in flight keeps facetDirty=true and sends "work" next.
        assertTrue(persistedClearEngine.setFacet(folderId, FacetOption("work", "Work")))
        assertTrue(persistedClearEngine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = persistedClearPlan))
        assertTrue(persistedClearEngine.photoState(folderId)!!.facetDirty)
        val followUpSetPlan = persistedClearEngine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals("""{"folder_id":"$folderId","facet":"work"}""", toJson(followUpSetPlan.request.toJsonMap()))
        assertTrue(persistedClearEngine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = followUpSetPlan))
        assertFalse(persistedClearEngine.photoState(folderId)!!.facetDirty)
        assertNull(persistedClearEngine.nextPhotoConfigurePlan(folderId, appPaused = false))
    }

    @Test
    fun journalPausedAndOffNonChurnCachedLeaseSuppressionTurnOffResetAndSummariesTruthfulness() {
        val dir = tempDir()
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val engine = FolderEngine(File(dir, "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")

        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val col = PhotoCollectionRef.Folder("dev-1", folderId)
        val onWaitingStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = col,
            displayName = "Camera",
            state = PhotoCollectionState.ON,
            substate = "steady",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = true,
            counts = PhotoCollectionCounts(scannedTotal = 1L, selected = 1L, waitingOnDevice = 1L),
        )
        val pausedWaitingStatus = onWaitingStatus.copy(state = PhotoCollectionState.PAUSED, substate = "paused")
        val chooseStatus = onWaitingStatus.copy(state = PhotoCollectionState.SETTING_UP, substate = "choose")
        val attentionStatus = onWaitingStatus.copy(state = PhotoCollectionState.NEEDS_ATTENTION, substate = "attention")
        val offStatus = onWaitingStatus.copy(state = PhotoCollectionState.OFF, substate = "turned_off", keepOriginals = false)

        val scan1 = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertTrue(engine.markPhotoFullScanCompleted(folderId, onWaitingStatus, plan = scan1))
        val cfg1 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus, plan = cfg1))

        val ps = engine.photoState(folderId)!!
        val cid = ps.items.keys.single()
        val lease = CollectionWantedItem(
            candidateId = cid,
            wantedRevision = "wrev-1",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        assertTrue(engine.recordPhotoWanted(folderId, col, listOf(lease), paused = false, backpressured = false))

        // 1. summaries() prefers hydrated lastStatus when synced & not dirty, prefers FolderRecord when dirty, and never mutates FolderRecord.
        val sHydrated = engine.summaries(false).single()
        assertEquals(FolderInterpretation.MIXED, sHydrated.photoInterpretation)
        assertTrue(sHydrated.keepOriginals)
        assertFalse(engine.folderById(folderId)!!.keepsOriginals(), "summaries must not mutate FolderRecord")
        // Negative twin: dirty local edit overrides hydrated lastStatus immediately.
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        assertFalse(engine.summaries(false).single().keepOriginals)
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus))

        // 2. Journal pauses after leasing: recordPhotoWanted(paused=true) sets journalPaused=true, refreshes ONCE (ON -> PAUSED),
        //    blocks photoWantedPrepContext / wantedItem auth / hasPendingPhotoSyncWork, while keeping canPollPhotoWanted active.
        val epoch = engine.photoAuthEpoch(folderId)
        assertTrue(engine.recordPhotoWanted(folderId, col, emptyList(), paused = true, backpressured = false))
        assertTrue(ps.journalPaused)
        assertTrue(ps.statusRefreshPending, "first ON->paused transition must refresh status once")
        assertNull(engine.photoWantedPrepContext(folderId, appPaused = false), "cached leases must not upload while journal is paused")
        assertFalse(engine.isPhotoPassAuthorized(folderId, epoch, appPaused = false, requirePixelDelivery = true, wantedItem = lease))
        assertTrue(engine.canPollPhotoWanted(folderId, appPaused = false), "wanted polling must stay active to discover unpause")
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))

        // Once status reconciles to PAUSED, subsequent paused /wanted replies do NOT trigger statusRefreshPending.
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, pausedWaitingStatus))
        assertFalse(ps.statusRefreshPending)
        assertTrue(engine.recordPhotoWanted(folderId, col, emptyList(), paused = true, backpressured = false))
        assertFalse(ps.statusRefreshPending, "steady paused /wanted must not trigger POST /status churn")

        // Shadowed states (SETTING_UP/choose, NEEDS_ATTENTION) preserve journalPaused and never churn POST /status.
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, chooseStatus))
        assertTrue(ps.journalPaused, "hydrateStatus(SETTING_UP) must preserve journalPaused")
        assertTrue(engine.recordPhotoWanted(folderId, col, emptyList(), paused = true, backpressured = false))
        assertFalse(ps.statusRefreshPending, "SETTING_UP + paused must not churn POST /status")
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, attentionStatus))
        assertTrue(ps.journalPaused, "hydrateStatus(NEEDS_ATTENTION) must preserve journalPaused")
        assertTrue(engine.recordPhotoWanted(folderId, col, emptyList(), paused = true, backpressured = false))
        assertFalse(ps.statusRefreshPending, "NEEDS_ATTENTION + paused must not churn POST /status")

        // Unpause while lastStatus is PAUSED triggers statusRefreshPending even when pendingWanted is non-empty or backpressured=true.
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, pausedWaitingStatus))
        assertTrue(engine.recordPhotoWanted(folderId, col, emptyList(), paused = false, backpressured = true))
        assertFalse(ps.journalPaused)
        assertTrue(ps.statusRefreshPending, "journalPaused true->false while PAUSED must refresh even when backpressured with cached lease")
        assertNotNull(engine.photoWantedPrepContext(folderId, appPaused = false), "cached leases resume once unpaused")

        // Steady backpressured=true while ON suppresses stale cachedWaiting statusRefreshPending.
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, onWaitingStatus))
        ps.pendingWanted.clear()
        assertTrue(engine.recordPhotoWanted(folderId, col, emptyList(), paused = false, backpressured = true))
        assertFalse(ps.statusRefreshPending, "backpressured empty wanted must not trigger statusRefreshPending")

        // A new selection can reoffer the same local bytes. Refresh the old count once.
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, onWaitingStatus.copy(selectionRevision = "srev-1")))
        ps.recordWantedBatch(col, listOf(lease))
        assertNotNull(ps.pendingWanted[cid]?.boundRevision)
        ps.markWantedAttention(cid, lease.wantedRevision)
        ps.recordWantedBatch(col, listOf(lease.copy(selectionRevision = "srev-2", wantedRevision = "wrev-2")))
        assertEquals(0, ps.eligiblePendingWantedCount())
        assertTrue(ps.statusRefreshPending)
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, onWaitingStatus.copy(selectionRevision = "srev-2")))
        ps.recordWantedBatch(col, emptyList())
        assertFalse(ps.statusRefreshPending)
        assertEquals(0L, ps.waitingWithoutRefusals(1L))

        // Journal OFF status clears pendingWanted and never masks local keepOriginals=true in summaries().
        assertTrue(engine.recordPhotoWanted(folderId, col, listOf(lease), paused = false, backpressured = false))
        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        assertTrue(engine.markPhotoConfigureApplied(folderId, offStatus))
        assertTrue(ps.pendingWanted.isEmpty(), "hydrateStatus(OFF) must clear pendingWanted")
        assertTrue(engine.summaries(false).single().keepOriginals, "OFF lastStatus must not mask local keepOriginals=true")

        // 3. markPhotoTurnOffCompleted resets full state for BOTH turnOffFolder and setKinds(photos=false).
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, onWaitingStatus))
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus))
        assertTrue(engine.turnOffFolder(folderId))
        assertTrue(engine.markPhotoTurnOffCompleted(folderId))
        assertFalse(ps.scanCompleted)
        assertNull(ps.lastStatus)
        assertNull(ps.runtimeCollection)
        assertFalse(ps.statusRefreshPending)
        assertNull(ps.items[cid]?.syncedRevision)
        assertTrue(engine.turnOnFolder(folderId))
        assertFalse(engine.summaries(false).single().keepOriginals, "after completed turnOff, summaries must show FolderRecord defaults")
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val afterTurnOnScan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertEquals(true, afterTurnOnScan.start.activate)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, onWaitingStatus, plan = afterTurnOnScan))
        val afterTurnOnCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"), afterTurnOnCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus, plan = afterTurnOnCfg))

        // Same reset via setKinds(photos: true -> false) + markPhotoTurnOffCompleted -> setKinds(photos: false -> true).
        assertTrue(engine.setKinds(folderId, FolderKinds(photos = false)))
        assertTrue(engine.markPhotoTurnOffCompleted(folderId))
        assertFalse(ps.scanCompleted)
        assertNull(ps.lastStatus)
        assertTrue(engine.setKinds(folderId, FolderKinds(photos = true)))
        assertTrue(ps.activateNextScan)
        assertEquals(RangeSpec.none(), ps.pendingInitialRange)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        val afterKindsScan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertEquals(true, afterKindsScan.start.activate)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, onWaitingStatus, plan = afterKindsScan))
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus, plan = engine.nextPhotoConfigurePlan(folderId, false)!!))

        // Offline-cancelled setKinds(photos: true -> false -> true) leaves all 4 setting dirty flags false.
        assertTrue(engine.setKinds(folderId, FolderKinds(photos = false)))
        assertTrue(engine.setKinds(folderId, FolderKinds(photos = true)))
        assertTrue(ps.scanCompleted)
        assertTrue(ps.activateNextScan)
        assertFalse(ps.interpretationDirty)
        assertFalse(ps.keepOriginalsDirty)
        assertFalse(ps.pauseDirty)
        assertFalse(ps.facetDirty)
        engine.scanAll(folderId)
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, onWaitingStatus, plan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!))
        val offlineKindsCfg = engine.nextPhotoConfigurePlan(folderId, false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"), offlineKindsCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus, plan = offlineKindsCfg))

        // 4. Offline-cancelled turnOff -> turnOn -> confirm on a locally PAUSED folder flushes paused=false,
        //    whereas negative twin (ON folder paused only in Sources) leaves pauseDirty=false.
        assertTrue(engine.pauseFolder(folderId))
        assertTrue(engine.markPhotoConfigureApplied(folderId, pausedWaitingStatus))
        assertTrue(engine.turnOffFolder(folderId)) // offline: turnOff not flushed!
        assertTrue(engine.turnOnFolder(folderId))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, pausedWaitingStatus, plan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!))
        val unpauseAfterOfflineTurnOff = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(
            linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none", "paused" to false),
            unpauseAfterOfflineTurnOff.request.toJsonMap(),
        )
        assertTrue(engine.markPhotoConfigureApplied(folderId, onWaitingStatus, plan = unpauseAfterOfflineTurnOff))

        // Negative twin: ON folder paused only on journal -> offline turnOff -> turnOn -> confirm omits paused!
        assertTrue(engine.markPhotoStatusReported(folderId, "authorized", null, pausedWaitingStatus))
        assertEquals(FolderMode.ON, engine.folderById(folderId)!!.mode)
        assertTrue(engine.turnOffFolder(folderId))
        assertTrue(engine.turnOnFolder(folderId))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.markPhotoFullScanCompleted(folderId, pausedWaitingStatus, plan = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!))
        val sourcesPausedCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(
            linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
            sourcesPausedCfg.request.toJsonMap(),
        )
    }

    @Test
    fun oneShotActivationSpendPersistenceFailureSuppressesScanAndPreservesPriorState() {
        // 1. PhotoFolderState.saveToFile preserves the prior durable record on BOTH temp-write
        //    failure and replace/move failure (no destructive delete-before-retry fallback).
        val stateDir = tempDir()
        run {
            val stateFile = File(stateDir, "camera.json")
            val originalState = PhotoFolderState(
                activateNextScan = true,
                needsFullScan = true,
                pendingInitialRange = RangeSpec.none(),
            )
            assertTrue(originalState.saveToFile(stateFile))
            val priorBytes = stateFile.readBytes()
            assertTrue(PhotoFolderState.loadFromFile(stateFile).activateNextScan)

            val updatedState = PhotoFolderState(
                activateNextScan = false,
                needsFullScan = true,
                pendingInitialRange = RangeSpec.none(),
            )

            // (a) Temp-write blocked by a directory at <name>.tmp -> returns false, prior file intact.
            val tmpPath = File(stateDir, "${stateFile.name}.tmp")
            assertTrue(tmpPath.mkdir())
            try {
                assertFalse(updatedState.saveToFile(stateFile))
                assertTrue(stateFile.isFile)
                assertEquals(priorBytes.toList(), stateFile.readBytes().toList())
                assertTrue(PhotoFolderState.loadFromFile(stateFile).activateNextScan)
            } finally {
                tmpPath.delete()
            }

            // (b) Replace/move blocked (pre-existing writable .tmp inside read-only parent dir) ->
            //     temp write + fd.sync succeed, atomic move fails -> returns false, prior file intact!
            tmpPath.writeText("stale-tmp")
            assertTrue(tmpPath.setWritable(true, true))
            val madeReadOnly = stateDir.setWritable(false)
            try {
                if (madeReadOnly && !stateDir.canWrite()) {
                    assertFalse(updatedState.saveToFile(stateFile))
                    assertTrue(stateFile.isFile)
                    assertEquals(priorBytes.toList(), stateFile.readBytes().toList())
                    assertTrue(PhotoFolderState.loadFromFile(stateFile).activateNextScan)
                }
            } finally {
                stateDir.setWritable(true)
                tmpPath.delete()
            }

            // Once writable again, save succeeds atomically and persists activateNextScan=false.
            assertTrue(updatedState.saveToFile(stateFile))
            assertFalse(PhotoFolderState.loadFromFile(stateFile).activateNextScan)
        }

        // 2. FolderEngine.nextPhotoFullScanPlanOutcome checks savePhotoState when consuming
        //    one-shot activateNextScan: a failed write suppresses scan/start, restores in-memory
        //    activateNextScan=true, preserves prior on-disk state, and a retry after recovery
        //    durably spends activateNextScan=false before emitting activate=true.
        val root = tempDir()
        val ledger = File(root, "ledger.json")
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "IMG_001.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/IMG_001.jpg")

        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val stateFile = File(File(root, "photos"), "$folderId.json")
        assertTrue(stateFile.isFile)
        val priorBytes = stateFile.readBytes()
        assertTrue(PhotoFolderState.loadFromFile(stateFile).activateNextScan)
        assertTrue(engine.photoState(folderId)!!.activateNextScan)

        val tmpBlocker = File(stateFile.parentFile, "${stateFile.name}.tmp")
        assertTrue(tmpBlocker.mkdir())
        try {
            assertEquals(
                PhotoFullScanPlanOutcome.PersistenceFailed,
                engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true),
            )
            assertNull(engine.nextPhotoFullScanPlan(folderId, "Pixel", consumeActivation = true))
            assertTrue(engine.photoState(folderId)!!.activateNextScan)
            assertTrue(stateFile.isFile)
            assertEquals(priorBytes.toList(), stateFile.readBytes().toList())

            // Reloading from disk after the failed spend still sees the preserved activate_next_scan=true.
            val reloaded = FolderEngine(ledger, fs, clock)
            reloaded.setJournalSupportsFolderPhotos(true)
            assertTrue(reloaded.photoState(folderId)!!.activateNextScan)
        } finally {
            tmpBlocker.delete()
        }

        // Retry after disk recovers: spends & persists activate_next_scan=false before sending activate=true.
        val ready = engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(true, ready.plan.start.activate)
        assertFalse(engine.photoState(folderId)!!.activateNextScan)
        assertFalse(PhotoFolderState.loadFromFile(stateFile).activateNextScan)

        // A subsequent retry (e.g. lost scan/start reply) must emit activate=false.
        val retryAfterLostReply = engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(false, retryAfterLostReply.plan.start.activate)
    }

    @Test
    fun folderPhotosCapabilityPredicateAcceptsOldOnlyNewOnlyAndRejectsNeither() {
        fun clientWithStatus(status: Int, responseBody: String): PlHttpClient = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(status, emptyMap(), responseBody.toByteArray(Charsets.UTF_8))

            override fun requestStreaming(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: StreamingBody,
                maxResponseBytes: Int,
            ): HttpResponse = error("unused")
        }

        // Shared predicate checks: old-only, new-only, both, neither, unknown.
        assertTrue(hasFolderPhotosCapability(listOf("folder", "folder_photos")))
        assertTrue(hasFolderPhotosCapability(listOf("folder", "folder_photos_v2")))
        assertTrue(hasFolderPhotosCapability(listOf("folder", "folder_photos", "folder_photos_v2")))
        assertFalse(hasFolderPhotosCapability(listOf("folder")))
        assertFalse(hasFolderPhotosCapability(listOf("folder", "folder_photos_v3")))
        assertFalse(hasFolderPhotosCapability(emptyList()))

        // Old-only journal (`folder_photos`): accepted.
        val oldOnlyBody = """{"capabilities":["folder","folder_photos"]}"""
        assertEquals(true, parseFolderPhotosCapability(200, oldOnlyBody))
        val oldOnlyCaps = fetchFolderCapabilities(clientWithStatus(200, oldOnlyBody))
        assertEquals(true, oldOnlyCaps.folder)
        assertEquals(true, oldOnlyCaps.folderPhotos)

        // New-only journal (`folder_photos_v2`): accepted.
        val newOnlyBody = """{"capabilities":["folder","folder_photos_v2"]}"""
        assertEquals(true, parseFolderPhotosCapability(200, newOnlyBody))
        val newOnlyCaps = fetchFolderCapabilities(clientWithStatus(200, newOnlyBody))
        assertEquals(true, newOnlyCaps.folder)
        assertEquals(true, newOnlyCaps.folderPhotos)

        // Neither marker (`["folder"]`, missing `capabilities`, or unrelated marker): rejected (false).
        val neitherBody = """{"capabilities":["folder"]}"""
        assertEquals(false, parseFolderPhotosCapability(200, neitherBody))
        val neitherCaps = fetchFolderCapabilities(clientWithStatus(200, neitherBody))
        assertEquals(true, neitherCaps.folder)
        assertEquals(false, neitherCaps.folderPhotos)

        assertEquals(false, parseFolderPhotosCapability(200, """{}"""))
        assertEquals(false, parseFolderPhotosCapability(200, """{"capabilities":["folder","folder_photos_v3"]}"""))

        // Non-200 or malformed payloads stay unknown (`null`).
        assertNull(parseFolderPhotosCapability(503, newOnlyBody))
        assertNull(parseFolderPhotosCapability(200, "not-json"))
        assertNull(parseFolderPhotosCapability(200, """{"capabilities":[123]}"""))

        // Scoped /app/devices/ingest/folder/photos/* routes carry X-Solstone-Folder-Photos: 2
        // via the common transport helper; ordinary folder routes and multipart photo upload do NOT.
        val capturedHeaders = ArrayList<Pair<String, Map<String, String>>>()
        val recordingClient = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                capturedHeaders += path to headers
                return HttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
            }

            override fun requestStreaming(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: StreamingBody,
                maxResponseBytes: Int,
            ): HttpResponse {
                capturedHeaders += path to headers
                body.close()
                return HttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
            }
        }
        val fid = "camera-headers"
        val col = PhotoCollectionRef.Folder("dev-1", fid)
        photoScanStart(
            recordingClient,
            FolderPhotoScanStartRequest(
                folderId = fid,
                scanId = "scan-1",
                displayName = "Camera",
                deviceName = "Pixel",
                deviceKind = ANDROID_DEVICE_KIND,
                interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
                totalItems = 0L,
                activate = false,
            ),
        )
        photoScanBatch(recordingClient, FolderPhotoScanBatchRequest(folderId = fid, scanId = "scan-1", batchIndex = 0, candidates = emptyList(), itemsChecked = 0L))
        photoScanFinish(recordingClient, FolderPhotoScanFinishRequest(folderId = fid, scanId = "scan-1", itemsChecked = 0L))
        photoScanChanges(recordingClient, FolderPhotoScanChangesRequest(folderId = fid, addedOrUpdated = emptyList(), removedIds = emptyList(), completeListing = true))
        photoStatus(
            recordingClient,
            FolderPhotoStatusRequest(
                folderId = fid,
                deviceName = "Pixel",
                deviceKind = ANDROID_DEVICE_KIND,
                accessState = "authorized",
            ),
        )
        photoConfigure(recordingClient, FolderPhotoConfigureRequest(folderId = fid, initialRange = RangeSpec.none()))
        photoWanted(recordingClient, fid, limit = 10)
        photoNonCopy(
            recordingClient,
            WantedNonCopyReport(
                collection = col,
                candidateId = "fp-1",
                wantedRevision = "wrev-1",
                status = WantedNonCopyStatus.UNAVAILABLE,
                detail = "not_local",
            ),
        )
        assertEquals(8, capturedHeaders.size)
        for ((path, headers) in capturedHeaders) {
            assertTrue(path.startsWith("/app/devices/ingest/folder/photos/"), "unexpected path $path")
            assertEquals("2", headers[FOLDER_PHOTOS_VERSION_HEADER], "missing v2 header on $path")
            assertEquals(FOLDER_PROTOCOL_VERSION, headers["X-Solstone-Protocol-Version"], "missing protocol header on $path")
        }

        // Ordinary folder routes and multipart photo receipt must NOT carry X-Solstone-Folder-Photos.
        capturedHeaders.clear()
        fetchFolderSupported(recordingClient)
        fetchFolderFacets(recordingClient)
        val payloadBytes = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        uploadCollectionPhoto(
            client = recordingClient,
            submittedFilename = "IMG_001.jpg",
            payload = PreparedPhotoPayload.InMemory(payloadBytes),
            metaPhoto = MetaPhotoUpload(
                collection = col,
                assetId = "fp-1",
                wantedRevision = "wrev-1",
                deliveryMode = PhotoDeliveryMode.ORIGINAL,
                renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                rendition = RenditionIdentity(
                    renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                    transformReason = "android_saf_unverified_original",
                ),
            ),
            capturedAt = "2026-07-15T09:00:00Z",
            nowMs = 1_780_000_000_000L,
        )
        assertEquals(3, capturedHeaders.size)
        for ((path, headers) in capturedHeaders) {
            assertFalse(
                headers.containsKey(FOLDER_PHOTOS_VERSION_HEADER),
                "non-folder-photos route $path must not send $FOLDER_PHOTOS_VERSION_HEADER",
            )
        }
    }

    @Test
    fun nondefaultInitialSetupReconcilesMissingVsExistingCollectionAndPreservesInFlightEdits() {
        val dir = tempDir()
        val ledger = File(dir, "ledger.json")
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")

        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        assertTrue(engine.setPhotoInterpretation(folderId, FolderInterpretation.MIXED))
        assertTrue(engine.setFacet(folderId, FacetOption("work", "Work")))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)

        val stateFile = File(File(dir, "photos"), "$folderId.json")
        assertEquals(InitialSetupSeedState.PENDING, engine.photoState(folderId)!!.initialSeedState)
        assertNull(engine.nextPhotoInitialSeedReconcileProbe(folderId))

        // 1. Pre-send persistence puts initial_seed_state="reconcile" on disk before wire send.
        val firstAttempt = engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(true, firstAttempt.plan.start.activate)
        assertEquals(true, firstAttempt.plan.start.keepOriginals)
        assertEquals("work", firstAttempt.plan.start.facet)
        assertEquals(InitialSetupSeedState.RECONCILE, engine.photoState(folderId)!!.initialSeedState)
        assertEquals(InitialSetupSeedState.RECONCILE, PhotoFolderState.loadFromFile(stateFile).initialSeedState)

        // 2. Ambiguous retry where journal reports ready_to_set_up / never_set_up (first request never created collection):
        //    read-only probe recovers initialSeedState=PENDING so retry re-seeds keep_originals=true & facet="work"!
        val probeReq = engine.nextPhotoInitialSeedReconcileProbe(folderId)!!
        assertEquals(
            linkedMapOf<String, Any?>("folder_id" to folderId, "source_enabled" to false),
            probeReq.toJsonMap(),
        )
        val neverSetUpStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-1", folderId),
            displayName = "Camera",
            state = PhotoCollectionState.READY_TO_SET_UP,
            substate = "never_set_up",
            keepOriginals = false,
            counts = PhotoCollectionCounts(),
        )
        assertTrue(engine.reconcilePhotoInitialSeed(folderId, neverSetUpStatus))
        assertEquals(InitialSetupSeedState.PENDING, engine.photoState(folderId)!!.initialSeedState)
        assertEquals(InitialSetupSeedState.PENDING, PhotoFolderState.loadFromFile(stateFile).initialSeedState)
        val recoveredAttempt = engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(false, recoveredAttempt.plan.start.activate)
        assertEquals(true, recoveredAttempt.plan.start.keepOriginals)
        assertEquals("work", recoveredAttempt.plan.start.facet)
        assertEquals(InitialSetupSeedState.RECONCILE, engine.photoState(folderId)!!.initialSeedState)

        // 3. Ambiguous retry where journal reports existing saved collection (lost 200 OK reply):
        //    reconcile clears initialSeedState=NONE so retry omits keep_originals & facet!
        val existingStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("dev-1", folderId),
            displayName = "Camera",
            state = PhotoCollectionState.SETTING_UP,
            substate = "scanning",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = false,
            counts = PhotoCollectionCounts(),
        )
        assertTrue(engine.reconcilePhotoInitialSeed(folderId, existingStatus))
        assertEquals(InitialSetupSeedState.NONE, engine.photoState(folderId)!!.initialSeedState)
        assertEquals(InitialSetupSeedState.NONE, PhotoFolderState.loadFromFile(stateFile).initialSeedState)
        assertNull(engine.nextPhotoInitialSeedReconcileProbe(folderId))
        val retryAfterLostReply = engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(false, retryAfterLostReply.plan.start.activate)
        assertNull(retryAfterLostReply.plan.start.keepOriginals)
        assertNull(retryAfterLostReply.plan.start.facet)

        // 4. In-flight post-confirm edit while initial scan/start is in flight (RECONCILE) is NOT dropped
        //    when hydratePhotoCollection clears initialSeedState=NONE.
        val engine2 = FolderEngine(File(tempDir(), "ledger2.json"), fs, clock)
        engine2.setJournalSupportsFolderPhotos(true)
        val fid2 = (engine2.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertTrue(engine2.setPhotoKeepOriginals(fid2, true))
        assertTrue(engine2.setFacet(fid2, FacetOption("work", "Work")))
        assertEquals(ConfirmResult.Ok, engine2.confirmFolder(fid2, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine2, edge)
        val inFlightScan = engine2.nextPhotoFullScanPlanOutcome(fid2, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(InitialSetupSeedState.RECONCILE, engine2.photoState(fid2)!!.initialSeedState)
        // Explicit post-confirm edit arrives while scan/start is in flight!
        assertTrue(engine2.setPhotoKeepOriginals(fid2, false))
        assertTrue(engine2.photoState(fid2)!!.keepOriginalsDirty)
        assertTrue(engine2.hydratePhotoCollection(fid2, PhotoCollectionRef.Folder("dev-1", fid2), plan = inFlightScan.plan))
        assertEquals(InitialSetupSeedState.NONE, engine2.photoState(fid2)!!.initialSeedState)
        assertTrue(engine2.photoState(fid2)!!.keepOriginalsDirty)
        assertTrue(engine2.markPhotoFullScanCompleted(fid2, fakeStatus(fid2, "dev-1"), plan = inFlightScan.plan))
        val cfgAfterInFlight = engine2.nextPhotoConfigurePlan(fid2, appPaused = false)!!
        assertEquals(
            linkedMapOf<String, Any?>(
                "folder_id" to fid2,
                "keep_originals" to false,
                "initial_range" to "none",
            ),
            cfgAfterInFlight.request.toJsonMap(),
        )
    }

    @Test
    fun mediaLocationGrantRefreshesUngrantedItemsWithoutBreakingLeasesOrLoopingOnRedactedFiles() {
        val dir = tempDir()
        val tNow = 1_780_000_000_000L
        val oldMs = tNow - 120_000L
        val clock = PhotoTestClock(nowMs = tNow)

        val plainJpeg = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:14:22", gpsMode = GpsMode.NONE)
        val redactedJpeg = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:14:22", gpsMode = GpsMode.REDACTED_ZERO_FILLED)
        val geotaggedJpeg = buildSyntheticJpeg(
            dateTimeOriginal = "2026:07:15 09:14:22",
            gpsMode = GpsMode.VALID_DENVER,
            xmpText = """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:description><rdf:Alt><rdf:li xml:lang="x-default">Denver skyline</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>""",
        )

        // Match byte length between pre-grant redacted geo.jpg and post-grant unredacted geo.jpg so
        // size + mtime (and therefore revision) stay identical, modeling Android MediaProvider FUSE unredaction.
        val targetLen = maxOf(redactedJpeg.size, geotaggedJpeg.size)
        val geoRedactedSameLen = redactedJpeg + ByteArray(targetLen - redactedJpeg.size)
        val geoUnredactedSameLen = geotaggedJpeg + ByteArray(targetLen - geotaggedJpeg.size)

        val fs = TestPhotoFs()
        fs.put(PRIMARY_CAMERA_TREE, "plain.jpg", plainJpeg, oldMs)
        fs.put(PRIMARY_CAMERA_TREE, "zeroed.jpg", redactedJpeg, oldMs)
        fs.put(PRIMARY_CAMERA_TREE, "geo.jpg", geoRedactedSameLen, oldMs)
        val edge = TestPhotoEdge(fs).apply { mediaLocationGranted = false }
        val engine = FolderEngine(File(dir, "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val fid = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(fid, FolderSpan.LAST_30_DAYS))
        assertEquals(3, runPendingPhotoProbes(engine, edge, mediaLocationAccessNow = false))

        // Active folder has items probed without media location; OFF/SETTING_UP/cloud folders are excluded.
        assertTrue(engine.hasActiveLocalPhotosNeedingMediaLocationRefresh())

        val scanPlan = engine.nextPhotoFullScanPlanOutcome(fid, "Pixel", consumeActivation = true) as PhotoFullScanPlanOutcome.Ready
        assertEquals(3, scanPlan.plan.batches.sumOf { it.candidates.size })
        assertTrue(engine.markPhotoFullScanCompleted(fid, fakeStatus(fid, "dev-1"), plan = scanPlan.plan))
        assertNotNull(engine.nextPhotoConfigurePlan(fid, false))
        assertTrue(engine.markPhotoConfigureApplied(fid, fakeStatus(fid, "dev-1")))

        val psBefore = engine.photoState(fid)!!
        val geoBefore = psBefore.items.values.first { it.relPath == "geo.jpg" }
        val plainBefore = psBefore.items.values.first { it.relPath == "plain.jpg" }
        val zeroedBefore = psBefore.items.values.first { it.relPath == "zeroed.jpg" }
        assertTrue(geoBefore.probedWithoutMediaLocation)
        assertTrue(plainBefore.probedWithoutMediaLocation)
        assertTrue(zeroedBefore.probedWithoutMediaLocation)
        assertNull(geoBefore.candidate.location)
        assertEquals("android_saf_unverified_original", plainBefore.transformReason)
        assertEquals("android_gps_redacted", zeroedBefore.transformReason)

        // Record an active pendingWanted lease before grant and verify JSON reload preserves boundRevision.
        val col = PhotoCollectionRef.Folder("dev-1", fid)
        val wanted = CollectionWantedItem(
            candidateId = geoBefore.candidateId,
            wantedRevision = "wrev-geo",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
        )
        assertTrue(engine.recordPhotoWanted(fid, col, listOf(wanted)))
        assertEquals(geoBefore.revision, engine.photoState(fid)!!.pendingWanted[geoBefore.candidateId]!!.boundRevision)

        // Backward-compat ledger test: older JSON lacking probed_without_media_location and metadata_dirty
        // infers probedWithoutMediaLocation=true from android_saf_unverified_original/android_gps_redacted.
        val rawJson = engine.photoState(fid)!!.toJsonText()
        val strippedLegacyJson = rawJson
            .replace(",\"probed_without_media_location\":true", "")
            .replace("\"probed_without_media_location\":true,", "")
            .replace(",\"probed_without_media_location\":false", "")
            .replace("\"probed_without_media_location\":false,", "")
        val reloadedLegacy = PhotoFolderState.fromJsonText(strippedLegacyJson)
        assertTrue(reloadedLegacy.items[geoBefore.candidateId]!!.probedWithoutMediaLocation)
        assertTrue(reloadedLegacy.items[plainBefore.candidateId]!!.probedWithoutMediaLocation)
        assertTrue(reloadedLegacy.items[zeroedBefore.candidateId]!!.probedWithoutMediaLocation)
        assertFalse(reloadedLegacy.items[geoBefore.candidateId]!!.metadataDirty)
        assertEquals(geoBefore.revision, reloadedLegacy.pendingWanted[geoBefore.candidateId]!!.boundRevision)

        // Grant media location: swap geo.jpg to identical-length unredacted bytes with GPS + XMP caption;
        // plain.jpg stays unchanged, zeroed.jpg STILL has genuinely zeroed GPS IFD.
        fs.put(PRIMARY_CAMERA_TREE, "geo.jpg", geoUnredactedSameLen, oldMs)
        edge.mediaLocationGranted = true

        // Walk + probe with mediaLocationAccessNow=true refreshes all 3 items once.
        engine.scanAll(fid)
        assertEquals(3, runPendingPhotoProbes(engine, edge, mediaLocationAccessNow = true))
        assertFalse(engine.hasActiveLocalPhotosNeedingMediaLocationRefresh())

        val psAfter = engine.photoState(fid)!!
        val geoAfter = psAfter.items[geoBefore.candidateId]!!
        val plainAfter = psAfter.items[plainBefore.candidateId]!!
        val zeroedAfter = psAfter.items[zeroedBefore.candidateId]!!
        assertFalse(geoAfter.probedWithoutMediaLocation)
        assertFalse(plainAfter.probedWithoutMediaLocation)
        assertFalse(zeroedAfter.probedWithoutMediaLocation)
        assertNotNull(geoAfter.candidate.location)
        assertEquals("Denver skyline", geoAfter.candidate.caption?.value)

        // Genuinely zeroed file keeps android_gps_redacted, yet stays probedWithoutMediaLocation=false across reload!
        assertEquals("android_gps_redacted", zeroedAfter.transformReason)
        val reloadedAfter = PhotoFolderState.fromJsonText(psAfter.toJsonText())
        assertFalse(reloadedAfter.items[zeroedBefore.candidateId]!!.probedWithoutMediaLocation)
        assertEquals(geoBefore.revision, reloadedAfter.pendingWanted[geoBefore.candidateId]!!.boundRevision)

        // Repeat walk performs ZERO probes (no infinite loop on zeroed.jpg or plain.jpg!).
        engine.scanAll(fid)
        assertEquals(0, runPendingPhotoProbes(engine, edge, mediaLocationAccessNow = true))

        // Only geo.jpg (candidate metadata actually changed) is emitted in buildPendingChanges;
        // plain.jpg (only transformReason changed) emits zero spurious changes; geo.jpg is NOT marked edited!
        assertFalse(geoAfter.edited)
        assertEquals(geoBefore.revision, geoAfter.syncedRevision)
        assertTrue(geoAfter.metadataDirty)
        assertFalse(plainAfter.metadataDirty)
        assertFalse(zeroedAfter.metadataDirty)
        val changes = engine.nextPhotoChanges(fid)
        assertEquals(1, changes.size)
        assertEquals(listOf(geoBefore.candidateId), changes[0].addedOrUpdated.map { it.candidateId })
        assertEquals("Denver skyline", changes[0].addedOrUpdated[0].caption?.value)
        assertNotNull(changes[0].addedOrUpdated[0].location)

        // In-flight metadata update during changes HTTP call preserves metadataDirty=true!
        val staleChange = changes[0]
        psAfter.items[geoBefore.candidateId]!!.candidate = geoAfter.candidate.copy(
            caption = TextFieldWithProvenance("Updated in flight", MetadataProvenance.EMBEDDED_XMP),
        )
        assertTrue(engine.markPhotoChangesApplied(fid, staleChange, fakeStatus(fid, "dev-1")))
        assertTrue(engine.photoState(fid)!!.items[geoBefore.candidateId]!!.metadataDirty)
        val nextChanges = engine.nextPhotoChanges(fid)
        assertEquals(1, nextChanges.size)
        assertTrue(engine.markPhotoChangesApplied(fid, nextChanges[0], fakeStatus(fid, "dev-1")))
        assertFalse(engine.photoState(fid)!!.items[geoBefore.candidateId]!!.metadataDirty)
        assertTrue(engine.nextPhotoChanges(fid).isEmpty())

        // In-flight metadata update during full scan preserves metadataDirty=true when sentCandidates is stale.
        val psFull = engine.photoState(fid)!!
        val staleCand = psFull.items[geoBefore.candidateId]!!.candidate.copy(
            caption = TextFieldWithProvenance("Stale scan caption", MetadataProvenance.EMBEDDED_XMP),
        )
        psFull.items[geoBefore.candidateId]!!.metadataDirty = true
        psFull.markFullScanCompleted(fakeStatus(fid, "dev-1"), sentCandidates = listOf(staleCand))
        assertTrue(psFull.items[geoBefore.candidateId]!!.metadataDirty)
        psFull.markFullScanCompleted(fakeStatus(fid, "dev-1"), sentCandidates = listOf(psFull.items[geoBefore.candidateId]!!.candidate))
        assertFalse(psFull.items[geoBefore.candidateId]!!.metadataDirty)

        // Active pendingWanted lease still builds a clean Upload (no spurious REVISION_CHANGED!).
        val prepCtx = engine.photoWantedPrepContext(fid, appPaused = false)!!
        val uploadRes = prepCtx.photoState.prepareWantedUpload(
            edge = edge,
            treeUri = PRIMARY_CAMERA_TREE,
            item = prepCtx.items.first(),
            stageDir = File(dir, "stage"),
            allowRemote = false,
            folderHealthy = true,
            nowMs = tNow,
        )
        assertTrue(uploadRes is WantedPreparationOutcome.Upload)
        val upload = uploadRes as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PREVIEW, upload.metaPhoto.renditionKind)
        assertEquals(sha256Hex(geoUnredactedSameLen), upload.metaPhoto.senderOriginalSha256)

        // Mid-use revocation on PREVIEW_512 Err(Unavailable) branch -> PROVIDER_TRANSFORMED + null SHA!
        edge.mediaLocationGranted = false
        edge.failHashUnavailable = true
        val revokedPreviewRes = prepCtx.photoState.prepareWantedUpload(
            edge = edge,
            treeUri = PRIMARY_CAMERA_TREE,
            item = prepCtx.items.first(),
            stageDir = File(dir, "stage-rev"),
            allowRemote = false,
            folderHealthy = true,
            nowMs = tNow,
        )
        assertTrue(revokedPreviewRes is WantedPreparationOutcome.Upload)
        val revokedUpload = revokedPreviewRes as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, revokedUpload.metaPhoto.renditionKind)
        assertNull(revokedUpload.metaPhoto.senderOriginalSha256)
        assertEquals("android_saf_unverified_original", revokedUpload.metaPhoto.rendition?.transformReason)

        // Mid-use revocation on PREVIEW_512 > ORIGINAL_MAX_BYTES branch (hash skipped completely) ->
        // post-preview safOriginalProvenNow check still forces PROVIDER_TRANSFORMED + null SHA!
        val oversizedSize = ORIGINAL_MAX_BYTES + 1L
        val oversizedState = PhotoFolderState.fromJsonText(psAfter.toJsonText()).apply {
            runtimeCollection = psAfter.runtimeCollection
        }
        val oversizedTracked = oversizedState.items[geoBefore.candidateId]!!
        val oversizedRev = buildPhotoRevision(oversizedSize, oldMs, null)
        oversizedTracked.sizeBytes = oversizedSize
        oversizedTracked.revision = oversizedRev
        oversizedTracked.syncedRevision = oversizedRev
        oversizedState.pendingWanted[geoBefore.candidateId] = oversizedState.pendingWanted[geoBefore.candidateId]!!.copy(
            boundRevision = oversizedRev,
        )
        val oversizedRevokedEdge = object : PhotoEdge by edge {
            override fun statPhoto(treeUri: String, documentId: String?, relPath: String): PhotoFileStat =
                PhotoFileStat.Present(
                    documentId = oversizedTracked.documentId,
                    inodeKey = oversizedTracked.documentId,
                    sizeBytes = oversizedSize,
                    mtimeMs = oldMs,
                    resident = true,
                    isPlaceholder = false,
                )

            override fun safOriginalProvenNow(treeUri: String): Boolean = false
        }
        val oversizedRes = oversizedState.prepareWantedUpload(
            edge = oversizedRevokedEdge,
            treeUri = PRIMARY_CAMERA_TREE,
            item = prepCtx.items.first(),
            stageDir = File(dir, "stage-oversized-rev"),
            allowRemote = false,
            folderHealthy = true,
            nowMs = tNow,
        )
        assertTrue(oversizedRes is WantedPreparationOutcome.Upload)
        val oversizedUpload = oversizedRes as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, oversizedUpload.metaPhoto.renditionKind)
        assertNull(oversizedUpload.metaPhoto.senderOriginalSha256)
        assertEquals("android_saf_unverified_original", oversizedUpload.metaPhoto.rendition?.transformReason)

        // OFF folder is excluded from hasActiveLocalPhotosNeedingMediaLocationRefresh().
        engine.photoState(fid)!!.items[plainBefore.candidateId]!!.probedWithoutMediaLocation = true
        assertTrue(engine.hasActiveLocalPhotosNeedingMediaLocationRefresh())
        assertTrue(engine.turnOffFolder(fid))
        assertFalse(engine.hasActiveLocalPhotosNeedingMediaLocationRefresh())
    }

    @Test
    fun pausedPhotoFolderWithholdsScanAndChangesPersistsAcrossReloadAndResumesCleanly() {
        val dir = tempDir()
        val ledger = File(dir, "ledger.json")
        val clock = PhotoTestClock(nowMs = 1_795_837_800_000L)
        val fs = TestPhotoFs()
        val pic1 = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        val pic2 = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:01:00")
        val pic2Edited = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:02:00", width = 1200)
        val pic3 = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:03:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic1, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", pic2, modifiedMs = clock.nowMs() - 110_000L, docId = "primary:DCIM/Camera/b.jpg")
        val edge = TestPhotoEdge(fs)
        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        runPendingPhotoProbes(engine, edge)
        val scan1 = engine.nextPhotoFullScanPlan(folderId, "Pixel")!!
        assertTrue(engine.hydratePhotoCollection(folderId, PhotoCollectionRef.Folder("dev-1", folderId), plan = scan1))
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = scan1))
        val cfg1 = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = cfg1))

        // Pause folder -> configure(paused=true) flushes cleanly.
        assertTrue(engine.pauseFolder(folderId))
        assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false))
        val pauseCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to true), pauseCfg.request.toJsonMap())
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = pauseCfg))
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))

        // While PAUSED: add c.jpg, modify b.jpg, delete a.jpg -> tracked locally, ZERO scan/change work emitted!
        clock.advanceMs(120_000L)
        fs.put(PRIMARY_CAMERA_TREE, "c.jpg", pic3, modifiedMs = clock.nowMs() - 60_000L, docId = "primary:DCIM/Camera/c.jpg")
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", pic2Edited, modifiedMs = clock.nowMs() - 55_000L, docId = "primary:DCIM/Camera/b.jpg")
        fs.remove(PRIMARY_CAMERA_TREE, "a.jpg")
        engine.scanAll()
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false), "pendingPhotoWalks must not wake network sync while PAUSED")
        runPendingPhotoProbes(engine, edge)
        assertEquals(2L, engine.summaries(appPaused = false).single().photoScannedCount)
        assertFalse(engine.summaries(appPaused = false).single().photoScanning)
        assertTrue(engine.nextPhotoChanges(folderId).isEmpty(), "PAUSED folder must withhold scan/changes")
        assertNull(engine.nextPhotoFullScanPlan(folderId, "Pixel"), "PAUSED folder must withhold full scan")
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false), "PAUSED folder with local edits must not spin onQueued")

        val epoch = engine.photoAuthEpoch(folderId)
        assertFalse(engine.isPhotoPassAuthorized(folderId, epoch, appPaused = false, requireScanMetadata = true))
        assertTrue(engine.isPhotoPassAuthorized(folderId, epoch, appPaused = false, requireScanMetadata = false))

        // Process-death reload while PAUSED -> still emits zero scan/change work until resume!
        val reloaded = FolderEngine(ledger, fs, clock)
        reloaded.setJournalSupportsFolderPhotos(true)
        val statusReq = reloaded.nextPhotoStatusReport(folderId, "Pixel", appPaused = false)!!
        assertTrue(statusReq.scanPaused)
        assertTrue(reloaded.markPhotoStatusReported(folderId, statusReq.accessState, statusReq.attentionCode, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED)))
        assertTrue(reloaded.nextPhotoChanges(folderId).isEmpty())
        assertFalse(reloaded.hasPendingPhotoSyncWork(appPaused = false))

        // Resume + scanAll -> configure(paused=false) and all local add/edit/delete changes emit cleanly!
        reloaded.scanAll()
        runPendingPhotoProbes(reloaded, edge)
        assertTrue(reloaded.resumeFolder(folderId))
        val resumedEpoch = reloaded.photoAuthEpoch(folderId)
        assertTrue(reloaded.isPhotoPassAuthorized(folderId, resumedEpoch, appPaused = false, requireScanMetadata = true))
        assertFalse(reloaded.isPhotoPassAuthorized(folderId, resumedEpoch, appPaused = true, requireScanMetadata = true))
        assertTrue(reloaded.hasPendingPhotoSyncWork(appPaused = false))
        val resumeCfg = reloaded.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to false), resumeCfg.request.toJsonMap())
        assertTrue(reloaded.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = resumeCfg))
        val changes = reloaded.nextPhotoChanges(folderId, appPaused = false)
        assertEquals(1, changes.size)
        val addedPaths = changes.single().addedOrUpdated.map { it.relativePath }.toSet()
        assertEquals(setOf("b.jpg", "c.jpg"), addedPaths)
        assertEquals(1, changes.single().removedIds.size)
    }

    @Test
    fun appPausedAndPausedBeforeFirstScanAndAttentionStatesNeverSpinSyncWork() {
        val dir = tempDir()
        val ledger = File(dir, "ledger.json")
        val clock = PhotoTestClock(nowMs = 1_795_837_800_000L)
        val fs = TestPhotoFs()
        val pic = buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:00:00")
        fs.put(PRIMARY_CAMERA_TREE, "a.jpg", pic, modifiedMs = clock.nowMs() - 120_000L, docId = "primary:DCIM/Camera/a.jpg")
        val edge = TestPhotoEdge(fs)
        val engine = FolderEngine(ledger, fs, clock)
        engine.setJournalSupportsFolderPhotos(true)
        val folderId = (engine.beginSetup(PRIMARY_CAMERA_TREE, "Camera", "Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId

        // 1. Cold-started / paused-before-first-scan PAUSED folder with lastReportedAccess == null, attention == null, !scanCompleted:
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))
        assertTrue(engine.pauseFolder(folderId))
        runPendingPhotoProbes(engine, edge)
        assertEquals(FolderMode.PAUSED, engine.folderById(folderId)!!.mode)
        assertNull(engine.photoState(folderId)!!.lastReportedAccess)
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false), "cold paused-before-scan folder must not spin onQueued")
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = true))
        assertFalse(engine.summaries(appPaused = false).single().photoScanning)
        assertNull(engine.nextPhotoFullScanPlan(folderId, "Pixel"))

        // 2. Resume -> prove appPaused=true and FolderMode.PAUSED block scan, initial-seed reconcile probe, changes, and photoScanning, while allowing configure.
        assertTrue(engine.resumeFolder(folderId))
        val scan1 = engine.nextPhotoFullScanPlan(folderId, "Pixel", appPaused = true)
        assertNull(scan1, "appPaused=true must block full scan")
        assertFalse(engine.summaries(appPaused = true).single().photoScanning, "appPaused=true must suppress photoScanning")
        // Trigger InitialSetupSeedState.RECONCILE via a non-default setup option + consumeActivation=true without completing:
        assertTrue(engine.setPhotoKeepOriginals(folderId, true))
        val reconcileAttempt = engine.nextPhotoFullScanPlanOutcome(folderId, "Pixel", consumeActivation = true)
            as PhotoFullScanPlanOutcome.Ready
        assertEquals(InitialSetupSeedState.RECONCILE, engine.photoState(folderId)!!.initialSeedState)
        assertNull(
            engine.nextPhotoInitialSeedReconcileProbe(folderId, appPaused = true),
            "appPaused=true must block initial-seed reconcile probe",
        )
        assertTrue(engine.pauseFolder(folderId))
        assertNull(
            engine.nextPhotoInitialSeedReconcileProbe(folderId, appPaused = false),
            "FolderMode.PAUSED must block initial-seed reconcile probe",
        )
        assertTrue(engine.resumeFolder(folderId))
        assertNotNull(
            engine.nextPhotoInitialSeedReconcileProbe(folderId, appPaused = false),
            "ON && !appPaused must emit initial-seed reconcile probe",
        )
        assertTrue(engine.hydratePhotoCollection(folderId, PhotoCollectionRef.Folder("dev-1", folderId), plan = reconcileAttempt.plan))
        assertTrue(engine.markPhotoFullScanCompleted(folderId, fakeStatus(folderId, "dev-1"), plan = reconcileAttempt.plan))
        assertTrue(engine.setPhotoKeepOriginals(folderId, false))
        // Configure still allowed while appPaused=true.
        val cfgAppPaused = engine.nextPhotoConfigurePlan(folderId, appPaused = true)!!
        assertTrue(engine.hasPendingPhotoSyncWork(appPaused = true))
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1"), plan = cfgAppPaused))
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = true))

        // Add local photo while appPaused=true -> nextPhotoChanges(appPaused=true) is empty and hasPendingPhotoSyncWork(true) is false.
        clock.advanceMs(120_000L)
        fs.put(PRIMARY_CAMERA_TREE, "b.jpg", buildSyntheticJpeg(dateTimeOriginal = "2026:07:15 09:05:00"), modifiedMs = clock.nowMs() - 60_000L, docId = "primary:DCIM/Camera/b.jpg")
        engine.scanAll()
        runPendingPhotoProbes(engine, edge)
        assertTrue(engine.nextPhotoChanges(folderId, appPaused = true).isEmpty())
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = true))
        assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false))

        // 3. Attention states (both PERMISSION_LOST "revoked" and MISSING "unavailable") while PAUSED:
        assertTrue(engine.pauseFolder(folderId))
        val pauseCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
        assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = pauseCfg))

        // 3a. Non-vacuous PAUSED attention-recovery wake-up with NO pending configure (!hasPendingConfigure()):
        fs.walkOverrides[PRIMARY_CAMERA_TREE] = WalkOutcome.PermissionLost
        engine.scanAll()
        assertEquals(FolderAttention.PERMISSION_LOST, engine.folderById(folderId)!!.attention)
        assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false))
        val lostOnly = engine.nextPhotoStatusReport(folderId, "Pixel", appPaused = false)!!
        assertTrue(engine.markPhotoStatusReported(folderId, lostOnly.accessState, lostOnly.attentionCode, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED)))
        assertFalse(engine.photoState(folderId)!!.hasPendingConfigure())
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))
        fs.walkOverrides.remove(PRIMARY_CAMERA_TREE)
        assertTrue(engine.regrantAccess(folderId, PRIMARY_CAMERA_TREE))
        assertNull(engine.folderById(folderId)!!.attention)
        assertEquals(FolderMode.PAUSED, engine.folderById(folderId)!!.mode)
        assertFalse(engine.photoState(folderId)!!.hasPendingConfigure(), "must prove accessChanged wake-up without pending configure")
        assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false), "PAUSED recovery with no pending configure must queue /status")
        val recOnly = engine.nextPhotoStatusReport(folderId, "Pixel", appPaused = false)!!
        assertEquals("authorized", recOnly.accessState)
        assertNull(recOnly.attentionCode)
        assertTrue(recOnly.scanPaused)
        assertTrue(engine.markPhotoStatusReported(folderId, recOnly.accessState, recOnly.attentionCode, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED)))
        assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))

        // 3b. Both PERMISSION_LOST ("revoked") and MISSING ("unavailable") with pending configure while PAUSED must NOT spin:

        for (attention in listOf(FolderAttention.PERMISSION_LOST, FolderAttention.MISSING)) {
            fs.walkOverrides[PRIMARY_CAMERA_TREE] = when (attention) {
                FolderAttention.PERMISSION_LOST -> WalkOutcome.PermissionLost
                FolderAttention.MISSING -> WalkOutcome.Missing
                else -> error("unexpected")
            }
            engine.scanAll()
            assertEquals(attention, engine.folderById(folderId)!!.attention)
            assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false), "unreported $attention must queue /status")
            val attStatus = engine.nextPhotoStatusReport(folderId, "Pixel", appPaused = false)!!
            assertTrue(attStatus.scanPaused)
            assertTrue(engine.markPhotoStatusReported(folderId, attStatus.accessState, attStatus.attentionCode, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED)))

            // Add pending configure edit while attention is active -> must NOT spin onQueued!
            assertTrue(engine.setPhotoKeepOriginals(folderId, true))
            assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false), "already-reported $attention with pending configure must not spin")
            assertFalse(engine.hasPendingPhotoSyncWork(appPaused = true), "already-reported $attention with appPaused=true must not spin")

            // Clear attention via regrantAccess while STILL PAUSED -> must queue /status recovery ("authorized", null)!
            fs.walkOverrides.remove(PRIMARY_CAMERA_TREE)
            assertTrue(engine.regrantAccess(folderId, PRIMARY_CAMERA_TREE))
            assertNull(engine.folderById(folderId)!!.attention)
            assertEquals(FolderMode.PAUSED, engine.folderById(folderId)!!.mode)
            assertTrue(engine.hasPendingPhotoSyncWork(appPaused = false), "PAUSED recovery from $attention must queue /status")
            val recStatus = engine.nextPhotoStatusReport(folderId, "Pixel", appPaused = false)!!
            assertEquals("authorized", recStatus.accessState)
            assertNull(recStatus.attentionCode)
            assertTrue(recStatus.scanPaused)
            assertTrue(engine.markPhotoStatusReported(folderId, recStatus.accessState, recStatus.attentionCode, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED)))
            val keepCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
            assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = keepCfg))
            assertFalse(engine.hasPendingPhotoSyncWork(appPaused = false))
            // Reset keepOriginals for next loop iteration
            assertTrue(engine.setPhotoKeepOriginals(folderId, false))
            val resetCfg = engine.nextPhotoConfigurePlan(folderId, appPaused = false)!!
            assertTrue(engine.markPhotoConfigureApplied(folderId, fakeStatus(folderId, "dev-1", state = PhotoCollectionState.PAUSED), plan = resetCfg))
        }
    }

    // ── Photo choices ───────────────────────────────────────────────────────

    /** A confirmed folder, opened again before the journal has been asked anything. */
    private inner class ChoicesFolder(photoChoicesOn: Boolean = true, olderPhoto: String? = null) {
        private val dir = tempDir()
        val ledgerFile = File(dir, "ledger.json")
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val edge = TestPhotoEdge(fs)
        var engine = FolderEngine(ledgerFile, fs, clock)
        val id: String
        val stateFile: File
        val unreadStateFile: File
        val record get() = engine.folderById(id)!!
        val state get() = engine.photoState(id)!!
        val offersOlderPhotos get() = engine.summaries(false).single().hasHeldOutPhotoHistory
        val isChoiceUnsaved get() = engine.summaries(false).single().isChoiceUnsaved

        init {
            olderPhoto?.let { fs.put(PRIMARY_MIXED_TREE, it, "jpeg".toByteArray(), clock.nowMs() - 40L * DAY_MS) }
            engine.setJournalSupportsFolderPhotos(photoChoicesOn)
            id = (engine.beginSetup(PRIMARY_MIXED_TREE, "Trip", "Trip", "primary:Work") as BeginSetupResult.Started).folderId
            assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
            assertEquals(if (photoChoicesOn) true else null, record.photoPathOptedIn)
            stateFile = File(dir, "photos/$id.json")
            unreadStateFile = File(dir, "photos/$id.json.unread")
            open(null)
        }

        fun open(answer: Boolean?) {
            engine = FolderEngine(ledgerFile, fs, clock)
            answer?.let(engine::setJournalSupportsFolderPhotos)
        }

        /** The document id is the file's path unless [docId] is given, as for most folders on a phone. */
        fun save(name: String, text: String, docId: String = "primary:Work/$name") {
            fs.put(PRIMARY_MIXED_TREE, name, text.toByteArray(), clock.nowMs(), docId)
            clock.advanceMs(120_000L)
        }

        fun rename(from: String, to: String) {
            val file = fs.trees.getValue(PRIMARY_MIXED_TREE).getValue(from)
            fs.remove(PRIMARY_MIXED_TREE, from)
            val docId = if (file.documentId == "primary:Work/$from") "primary:Work/$to" else file.documentId
            fs.put(PRIMARY_MIXED_TREE, to, file.bytes, file.modifiedMs, docId)
        }

        /** Every file sent, and whether its bytes went. */
        fun sendAll(): List<Pair<String, Boolean>> {
            clock.advanceMs(310_000L)
            return generateSequence { engine.nextDelivery(appPaused = false) }.flatMap { segment ->
                engine.recordOutcome(segment, DeliveryOutcome.Delivered)
                val withBytes = segment.contentFiles.map { it.eventId }
                segment.events.map { it.relPath to (it.id in withBytes) }
            }.toList()
        }

        /** The photos a look would ask about, which are the ones not held out. */
        fun newPhotos(): List<String> {
            engine.scanAll(id)
            return engine.planPendingPhotoProbes(id)?.second?.map { it.relPath }.orEmpty()
        }
    }

    @Test
    fun optedInPhotosWaitUnreadUntilTheJournalSaysHowTheyGo() {
        for ((answer, bytesGo) in listOf(true to false, false to true)) {
            val folder = ChoicesFolder()
            folder.save("a.jpg", "jpeg")
            folder.save("a.md", "note\n")
            folder.engine.scanAll()
            folder.save("a.jpg", "jpeg, edited")
            folder.engine.scanAll()
            folder.rename("a.jpg", "b.jpg")
            folder.engine.scanAll()
            assertTrue(folder.fs.sha256Paths.none { it.endsWith(".jpg") })
            assertEquals(listOf("a.md" to true), folder.sendAll(), "only the photo waits")
            assertTrue(folder.engine.hasPendingPhotoSyncWork(appPaused = false), "the journal still has to be asked")

            folder.open(null)
            folder.engine.scanAll()
            assertEquals(emptyList<Pair<String, Boolean>>(), folder.sendAll())
            assertEquals(listOf("b.jpg"), folder.record.pending.map { it.relPath })

            folder.engine.setJournalSupportsFolderPhotos(answer)
            folder.engine.scanAll()
            assertEquals(listOf("b.jpg" to bytesGo), folder.sendAll())
        }

        // A folder without photo choices sends its photos whatever is known.
        for (answer in listOf(null, false, true)) {
            val folder = ChoicesFolder(photoChoicesOn = false)
            folder.open(answer)
            folder.save("a.jpg", "jpeg")
            folder.engine.scanAll()
            assertEquals(listOf("a.jpg" to true), folder.sendAll())
        }
    }

    @Test
    fun anEditedPhotoThatWentAsDetailsNeedsNoAnswer() {
        val folder = ChoicesFolder()
        folder.open(true)
        folder.save("a.jpg", "jpeg")
        folder.engine.scanAll()
        assertEquals(listOf("a.jpg" to false), folder.sendAll())
        folder.open(null)
        folder.save("a.jpg", "jpeg, edited")
        folder.engine.scanAll()
        assertEquals(listOf("a.jpg" to false), folder.sendAll())
    }

    @Test
    fun turningPhotoChoicesOnChangesWaitingPhotosOnlyOnceTheJournalHasSaidYes() {
        for ((answer, bytesGo) in listOf(true to false, false to true)) {
            for (askedFirst in listOf(true, false)) {
                val folder = ChoicesFolder(photoChoicesOn = false)
                folder.save("a.jpg", "jpeg")
                folder.engine.scanAll()
                if (askedFirst) folder.engine.setJournalSupportsFolderPhotos(answer)
                assertTrue(folder.engine.optInFolderPhotos(folder.id))
                if (!askedFirst) {
                    assertEquals(emptyList<Pair<String, Boolean>>(), folder.sendAll())
                    folder.engine.setJournalSupportsFolderPhotos(answer)
                }
                assertEquals(listOf("a.jpg" to bytesGo), folder.sendAll())
            }
        }
    }

    @Test
    fun aWaitingPhotoFromBeforeTheChosenDaysGoesWhenMoreAreChosen() {
        val folder = ChoicesFolder(olderPhoto = "old.jpg")
        assertTrue(folder.record.files.getValue("old.jpg").excludedBeforeSpan)
        assertEquals(ConfirmResult.Ok, folder.engine.confirmFolder(folder.id, FolderSpan.ALL))
        assertEquals(emptyList<Pair<String, Boolean>>(), folder.sendAll())
        folder.engine.setJournalSupportsFolderPhotos(false)
        assertEquals(listOf("old.jpg" to true), folder.sendAll())
    }

    @Test
    fun photosAlreadyThereStayHeldOutWhenTheFolderCantBeListedWhole() {
        for (listsPart in listOf(false, true)) {
            val folder = ChoicesFolder(photoChoicesOn = false)
            folder.open(true)
            folder.save("a.jpg", "jpeg a", docId = "1")
            folder.save("b.jpg", "jpeg bb", docId = "2")
            folder.fs.walkComplete = false
            if (!listsPart) folder.fs.walkOverrides[PRIMARY_MIXED_TREE] = WalkOutcome.Unreadable
            assertTrue(folder.engine.optInFolderPhotos(folder.id))
            assertTrue(folder.offersOlderPhotos, "even with nothing listed yet")
            folder.fs.walkOverrides.clear()

            // Still can't see all of it, then can. Nothing there by then is new.
            folder.open(true)
            folder.save("c.jpg", "jpeg ccc", docId = "3")
            assertEquals(emptyList<String>(), folder.newPhotos())
            folder.fs.walkComplete = true
            assertEquals(emptyList<String>(), folder.newPhotos())
            assertTrue(folder.offersOlderPhotos)

            folder.open(true)
            folder.save("d.jpg", "jpeg dddd", docId = "4")
            assertEquals(listOf("d.jpg"), folder.newPhotos())
        }
    }

    @Test
    fun persistedExclusionGainsCurrentIdentityBeforeInventorySettles() {
        for ((stable, priorSize) in listOf(true to 0L, false to 0L, false to 12L)) {
            val folder = ChoicesFolder(photoChoicesOn = false)
            folder.open(true)
            val id = if (stable) "old" else "primary:Work/old.jpg"
            folder.save("old.jpg", "older", docId = id)
            folder.fs.unread = setOf("old.jpg")
            folder.fs.walkComplete = false
            assertTrue(folder.engine.optInFolderPhotos(folder.id))
            val prior = folder.state
            assertTrue(prior.inventoryOwed)
            prior.preOptInExcluded.clear()
            prior.preOptInExcluded.add(PreOptInEntry("old.jpg", sizeBytes = priorSize, modifiedMs = 42L))
            assertTrue(prior.saveToFile(folder.stateFile))

            folder.open(true)
            folder.fs.walkComplete = true
            assertEquals(emptyList<String>(), folder.newPhotos())
            folder.open(true)
            assertFalse(folder.state.inventoryOwed)
            if (priorSize > 0L) {
                assertTrue(folder.state.preOptInExcluded.any { it.isGone && it.sizeBytes == priorSize })
            }
            folder.rename("old.jpg", "renamed.jpg")
            folder.fs.unread = emptySet()
            folder.save("new.jpg", "new", docId = "new")
            assertEquals(listOf("new.jpg"), folder.newPhotos())
        }
    }

    @Test
    fun listedUnreadOlderPhotoDoesNotHoldBackLaterPhotos() {
        for (partial in listOf(false, true)) {
            val folder = ChoicesFolder(photoChoicesOn = false)
            folder.open(true)
            folder.save("old.jpg", "older", docId = "old")
            folder.fs.unread = setOf("old.jpg")
            folder.fs.walkComplete = !partial
            assertTrue(folder.engine.optInFolderPhotos(folder.id))
            if (partial) {
                folder.fs.walkComplete = true
                assertEquals(emptyList<String>(), folder.newPhotos())
            }
            folder.open(true)
            folder.save("new.jpg", "new", docId = "new")
            assertEquals(listOf("new.jpg"), folder.newPhotos())
            folder.rename("old.jpg", "renamed.jpg")
            folder.fs.unread = emptySet()
            assertEquals(listOf("new.jpg"), folder.newPhotos())
        }
    }

    @Test
    fun olderPhotosCanBeScannedWhilePartOfTheFolderCantBeRead() {
        val folder = ChoicesFolder(photoChoicesOn = false)
        folder.open(true)
        folder.fs.put(PRIMARY_MIXED_TREE, "a.jpg", buildSyntheticJpeg(), folder.clock.nowMs() - DAY_MS)
        folder.fs.put(PRIMARY_MIXED_TREE, "b.jpg", buildSyntheticJpeg(), folder.clock.nowMs() - 2L * DAY_MS)
        folder.fs.unread = setOf("b.jpg")
        assertTrue(folder.engine.optInFolderPhotos(folder.id))
        assertNotNull(folder.engine.nextPhotoFullScan(folder.id, "Pixel"))
        folder.engine.markPhotoFullScanCompleted(folder.id, fakeStatus(folder.id))
        folder.engine.markPhotoConfigureApplied(folder.id, fakeStatus(folder.id))
        assertEquals(emptyList<String>(), folder.newPhotos())

        assertTrue(folder.offersOlderPhotos)
        assertTrue(folder.engine.scanOlderPhotos(folder.id))
        folder.open(true)
        assertFalse(folder.offersOlderPhotos)
        folder.engine.scanAll()
        runPendingPhotoProbes(folder.engine, folder.edge)
        assertEquals(1L, folder.engine.nextPhotoFullScan(folder.id, "Pixel")?.first?.totalItems)

        // The one that couldn't be read is still an older one when it can.
        assertTrue(folder.offersOlderPhotos)
        folder.fs.unread = emptySet()
        assertEquals(emptyList<String>(), folder.newPhotos())
        assertTrue(folder.state.isPreOptInExcluded("b.jpg"))
    }

    @Test
    fun aPhotoThatCouldntBeReadAtSetupIsntNewOnceItCan() {
        for ((isTurnedOnAgain, hasTime) in listOf(false to false, true to false, false to true, true to true)) {
            val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
            val fs = TestPhotoFs()
            val edge = TestPhotoEdge(fs)
            val engine = FolderEngine(File(tempDir(), "ledger.json"), fs, clock)
            engine.setJournalSupportsFolderPhotos(true)
            val id = (engine.beginSetup(PRIMARY_MIXED_TREE, "Trip", "Trip", "primary:Work") as BeginSetupResult.Started).folderId
            fun put(name: String, days: Long) =
                fs.put(PRIMARY_MIXED_TREE, name, buildSyntheticJpeg(), clock.nowMs() - days * DAY_MS)
            fun cantRead(name: String?) {
                val names = setOfNotNull(name)
                if (hasTime) edge.unopened = names else fs.unread = names
            }
            fun tellJournal(photos: Long) {
                runPendingPhotoProbes(engine, edge, chunkSize = 1)
                assertEquals(photos, engine.nextPhotoFullScan(id, "Pixel")!!.first.totalItems)
                engine.markPhotoFullScanCompleted(id, fakeStatus(id))
                engine.markPhotoConfigureApplied(id, fakeStatus(id))
            }
            fun setUp(photos: Long) {
                assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
                tellJournal(photos)
            }
            fun photosAfterALook(): List<String> {
                engine.scanAll()
                runPendingPhotoProbes(engine, edge)
                return engine.nextPhotoChanges(id).flatMap { it.addedOrUpdated }.map { it.relativePath }
            }

            put("first.jpg", days = 3L)
            if (isTurnedOnAgain) {
                setUp(photos = 1L)
                engine.turnOffFolder(id)
                assertTrue(engine.markPhotoTurnOffCompleted(id) && engine.turnOnFolder(id))
            }
            put("older.jpg", days = 2L)
            put("last.jpg", days = 1L)
            cantRead("older.jpg")
            setUp(photos = 2L)

            cantRead(null)
            assertEquals(emptyList<String>(), photosAfterALook())
            assertTrue(engine.summaries(false).single().hasHeldOutPhotoHistory)

            // Older photos are asked for. A look already under way left it out, so that one doesn't count.
            engine.scanAll()
            val underWay = engine.planPendingPhotoProbes(id)!!.first
            assertTrue(engine.scanOlderPhotos(id))
            engine.applyPendingPhotoProbesChunk(id, emptyList(), finalChunk = true, walkId = underWay.walkId)
            assertNull(engine.nextPhotoFullScan(id, "Pixel"))

            // It can't be read in the next one either.
            cantRead("older.jpg")
            engine.scanAll()
            tellJournal(photos = 2L)
            cantRead(null)
            assertEquals(emptyList<String>(), photosAfterALook())

            // One added after that is new, even if it can't be read at first.
            put("new.jpg", days = 1L)
            cantRead("new.jpg")
            assertEquals(emptyList<String>(), photosAfterALook())
            cantRead(null)
            assertEquals(listOf("new.jpg"), photosAfterALook())
        }
    }

    @Test
    fun theJournalHearsNothingUntilALookHasGoneThroughThePhotos() {
        // The app stopped right after setup.
        val folder = ChoicesFolder()
        folder.open(true)
        folder.fs.put(PRIMARY_MIXED_TREE, "a.jpg", buildSyntheticJpeg(), folder.clock.nowMs() - DAY_MS)
        folder.fs.walkOverrides[PRIMARY_MIXED_TREE] = WalkOutcome.Unreadable
        folder.engine.scanAll()
        assertNull(folder.engine.nextPhotoFullScan(folder.id, "Pixel"))

        folder.fs.walkOverrides.clear()
        folder.engine.scanAll()
        runPendingPhotoProbes(folder.engine, folder.edge)
        assertEquals(1L, folder.engine.nextPhotoFullScan(folder.id, "Pixel")!!.first.totalItems)
    }

    @Test
    fun aPhotoSavedAfterChoicesWereTurnedOnIsNewEvenOffline() {
        val folder = ChoicesFolder(photoChoicesOn = false)
        folder.save("old.jpg", "jpeg", docId = "1")
        assertTrue(folder.engine.optInFolderPhotos(folder.id))

        // While the journal can't be asked, a rename is still followed.
        folder.rename("old.jpg", "moved.jpg")
        folder.engine.scanAll()
        folder.save("old.jpg", "another", docId = "2")
        folder.engine.scanAll()
        folder.open(true)
        assertEquals(listOf("old.jpg"), folder.newPhotos())
        assertTrue(folder.state.isPreOptInExcluded("moved.jpg"))

        // Deleted, and its name used again later.
        folder.fs.remove(PRIMARY_MIXED_TREE, "moved.jpg")
        folder.engine.scanAll()
        folder.newPhotos()
        folder.save("moved.jpg", "a later one", docId = "3")
        assertEquals(setOf("old.jpg", "moved.jpg"), folder.newPhotos().toSet())
    }

    @Test
    fun lostPhotoStateHoldsOutWhatIsThereAndKeepsItsBytes() {
        for (damaged in listOf(null, """{"schema":99}""")) {
            val folder = ChoicesFolder()
            assertTrue(folder.stateFile.isFile)
            if (damaged != null) folder.stateFile.writeText(damaged) else folder.stateFile.delete()
            folder.save("old.jpg", "jpeg")
            repeat(2) {
                folder.open(true)
                assertEquals(emptyList<String>(), folder.newPhotos())
                assertTrue(folder.state.isPreOptInExcluded("old.jpg"))
            }
            assertEquals(damaged, folder.unreadStateFile.takeIf { it.exists() }?.readText())

            // The journal may know the first ids already.
            folder.fs.put(PRIMARY_MIXED_TREE, "new.jpg", buildSyntheticJpeg(), folder.clock.nowMs() - 60_000L)
            folder.engine.scanAll()
            runPendingPhotoProbes(folder.engine, folder.edge)
            assertEquals(listOf("new.jpg"), folder.state.items.values.map { it.relPath })
            assertFalse("fp-1" in folder.state.items)

            assertTrue(folder.engine.scanOlderPhotos(folder.id))
            assertFalse(folder.offersOlderPhotos)
            folder.engine.setPhotoPathOptedIn(folder.id, false)
            assertFalse(folder.unreadStateFile.exists())
        }
    }

    @Test
    fun photoStateThatCantBeReadJustNowIsLeftAloneUntilItCan() {
        val folder = ChoicesFolder()
        val aside = File(folder.stateFile.parentFile.parentFile, "kept.json")
        // A folder where the file should be can't be read as one.
        assertTrue(folder.stateFile.renameTo(aside) && folder.stateFile.mkdir())
        folder.open(true)
        folder.save("new.jpg", "jpeg")
        folder.save("a.md", "note\n")
        repeat(2) { folder.engine.scanAll() }
        assertNull(folder.engine.photoState(folder.id))
        assertEquals(listOf("a.md" to true), folder.sendAll())
        assertTrue(folder.stateFile.isDirectory && !folder.unreadStateFile.exists())

        assertTrue(folder.stateFile.delete() && aside.renameTo(folder.stateFile))
        assertEquals(listOf("new.jpg"), folder.newPhotos())
        assertFalse(folder.offersOlderPhotos)
        assertEquals(listOf("new.jpg" to false), folder.sendAll())

        // A new choice doesn't wait for it.
        assertTrue(folder.stateFile.delete() && folder.stateFile.mkdir())
        folder.open(true)
        assertTrue(folder.engine.setPhotoKeepOriginals(folder.id, true))
        assertTrue(folder.offersOlderPhotos)
        assertTrue(folder.stateFile.isFile && folder.unreadStateFile.isDirectory)
    }

    @Test
    fun photoIdsDontStartAgainWhenChoicesAreTurnedOffAndOn() {
        val folder = ChoicesFolder()
        folder.open(true)
        folder.engine.setPhotoPathOptedIn(folder.id, false)
        assertTrue(folder.engine.optInFolderPhotos(folder.id))
        folder.fs.put(PRIMARY_MIXED_TREE, "new.jpg", buildSyntheticJpeg(), folder.clock.nowMs() - 60_000L)
        folder.engine.scanAll()
        runPendingPhotoProbes(folder.engine, folder.edge)
        assertEquals(listOf("new.jpg"), folder.state.items.values.map { it.relPath })
        assertFalse("fp-1" in folder.state.items)
    }

    @Test
    fun photoChoicesThatCantBeSavedCountAndAreSavedAtALaterLook() {
        for (blocksPhotos in listOf(true, false)) {
            val folder = ChoicesFolder(photoChoicesOn = false)
            folder.open(true)
            folder.save("a.jpg", "jpeg")
            folder.engine.scanAll()
            val blocker = blockSaves(if (blocksPhotos) folder.stateFile else folder.ledgerFile)
            assertTrue(folder.engine.optInFolderPhotos(folder.id))
            assertTrue(folder.isChoiceUnsaved && folder.engine.owesLook)
            assertTrue(folder.state.isPreOptInExcluded("a.jpg"))
            assertEquals(listOf("a.jpg" to false), folder.sendAll())

            assertTrue(blocker.deleteRecursively())
            folder.engine.scanAll()
            assertFalse(folder.isChoiceUnsaved || folder.engine.owesLook)
            folder.open(true)
            assertEquals(true, folder.record.photoPathOptedIn)
            assertTrue(folder.state.isPreOptInExcluded("a.jpg"))
        }
    }

    @Test
    fun aPhotoSettingThatCantBeSavedIsSavedAtALaterLook() {
        val folder = ChoicesFolder()
        folder.open(true)
        val blocker = blockSaves(folder.stateFile)
        assertTrue(folder.engine.setPhotoKeepOriginals(folder.id, true))
        assertTrue(folder.isChoiceUnsaved)
        assertTrue(blocker.deleteRecursively())
        folder.engine.scanAll()
        assertFalse(folder.isChoiceUnsaved)
        folder.open(true)
        assertTrue(folder.state.keepOriginalsDirty, "the journal still has to hear of it")
    }

    @Test
    fun whatIsSavedAboutPhotosStaysUntilLettingItGoIsSaved() {
        val choices = listOf<(ChoicesFolder) -> Unit>(
            { it.engine.setPhotoPathOptedIn(it.id, false) },
            { it.engine.removeFolder(it.id) },
        )
        for (choose in choices) {
            val folder = ChoicesFolder()
            folder.open(true)
            val blocker = blockSaves(folder.ledgerFile)
            choose(folder)
            folder.engine.scanAll()
            assertTrue(folder.stateFile.isFile)

            // A restart goes back to the choice that was saved, which still needs it.
            folder.open(true)
            assertEquals(true, folder.record.photoPathOptedIn)
            assertFalse(folder.offersOlderPhotos)

            choose(folder)
            assertTrue(blocker.deleteRecursively())
            folder.engine.scanAll()
            assertFalse(folder.stateFile.exists())
            folder.open(true)
            assertTrue(folder.engine.folderRecords().none { it.photoPathOptedIn == true })
        }
    }

    @Test
    fun aLookThatStopsForAChoiceDoesntSayWhichPhotosAreNew() {
        val folder = ChoicesFolder()
        folder.open(true)
        folder.save("a.md", "note\n")
        folder.save("b.jpg", "jpeg")
        var asked = 0
        folder.engine.calledAway = { CalledAway(choice = asked++ > 0) }
        assertEquals(emptyList<String>(), folder.newPhotos())
        folder.engine.calledAway = { CalledAway() }
        assertEquals(listOf("b.jpg"), folder.newPhotos())
    }

    @Test
    fun aFolderFoundAtItsNewPlaceKeepsItsOlderPhotosHeldOut() {
        val folder = ChoicesFolder(photoChoicesOn = false)
        folder.open(true)
        folder.save("a.jpg", "jpeg a")
        folder.save("b.jpg", "jpeg bb")
        folder.engine.scanAll()
        assertTrue(folder.engine.optInFolderPhotos(folder.id))

        val newTree = "content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FWork"
        for ((name, file) in folder.fs.trees.getValue(PRIMARY_MIXED_TREE)) {
            folder.fs.put(newTree, name, file.bytes, file.modifiedMs, "primary:Documents/Work/$name")
        }
        assertTrue(folder.engine.regrantAccess(folder.id, newTree))
        assertEquals(emptyList<String>(), folder.newPhotos())
        assertTrue(folder.offersOlderPhotos)
        folder.fs.put(newTree, "c.jpg", "jpeg ccc".toByteArray(), folder.clock.nowMs() - 60_000L, "primary:Documents/Work/c.jpg")
        assertEquals(listOf("c.jpg"), folder.newPhotos())
    }

    @Test
    fun aPhotoStillInTheCloudAtSetupStaysOutWhenItIsOlderThanTheChosenDays() {
        val clock = PhotoTestClock(nowMs = 1_780_000_000_000L)
        val fs = TestPhotoFs()
        val engine = FolderEngine(File(tempDir(), "ledger.json"), fs, clock)
        fun put(name: String, days: Long, inCloud: Boolean) =
            fs.put(PRIMARY_MIXED_TREE, name, name.toByteArray(), clock.nowMs() - days * DAY_MS, isPlaceholder = inCloud)
        put("old.jpg", days = 40L, inCloud = true)
        put("recent.jpg", days = 10L, inCloud = true)
        val id = (engine.beginSetup(PRIMARY_MIXED_TREE, "Trip", "Trip", "primary:Work") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        engine.scanAll()

        put("old.jpg", days = 40L, inCloud = false)
        put("recent.jpg", days = 10L, inCloud = false)
        engine.scanAll()
        assertEquals(listOf("recent.jpg"), engine.folderById(id)!!.pending.map { it.relPath })
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        assertEquals(setOf("recent.jpg", "old.jpg"), engine.folderById(id)!!.pending.map { it.relPath }.toSet())
    }
}
