// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.folders.BeginSetupResult
import app.solstone.core.folders.CloudAvailability
import app.solstone.core.folders.CollectionWantedItem
import app.solstone.core.folders.ConfirmResult
import app.solstone.core.folders.FolderClock
import app.solstone.core.folders.FolderEngine
import app.solstone.core.folders.FolderInterpretation
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderScreenshotCache
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.ORIGINAL_MAX_BYTES
import app.solstone.core.folders.PREVIEW_512_MAX_BYTES
import app.solstone.core.folders.PREVIEW_512_MAX_EDGE
import app.solstone.core.folders.PhotoCollectionCounts
import app.solstone.core.folders.PhotoCollectionRef
import app.solstone.core.folders.PhotoCollectionState
import app.solstone.core.folders.PhotoCollectionStatus
import app.solstone.core.folders.PhotoDeliveryMode
import app.solstone.core.folders.PhotoEdgeMetadataResult
import app.solstone.core.folders.PhotoEdgeResult
import app.solstone.core.folders.PhotoHashOutcome
import app.solstone.core.folders.PhotoMetadataProbeResult
import app.solstone.core.folders.PixelReceiptAck
import app.solstone.core.folders.PixelReceiptClientClass
import app.solstone.core.folders.PreparedPhotoPayload
import app.solstone.core.folders.RenditionIdentity
import app.solstone.core.folders.RenditionKind
import app.solstone.core.folders.SidecarPairingState
import app.solstone.core.folders.StillFormat
import app.solstone.core.folders.WantedPreparationOutcome
import app.solstone.core.folders.inspectStillHeader
import app.solstone.core.folders.jpegHasMetadataSegments
import app.solstone.core.folders.sha256Hex
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.platform.foldersync.SafFolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32

@RunWith(AndroidJUnit4::class)
class PhotoFolderAndroidTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun preparePreview512OrientsExif6AvoidsUpscalingStripsMetadataAndDecodesHeic() {
        // 1. Rectangular 1200x600 JPEG tagged with EXIF Orientation=6 (90 deg CW -> upright 256x512).
        val rawLandscape = createCornerMarkedBitmap(1200, 600)
        val jpegNoExif = ByteArrayOutputStream().also {
            rawLandscape.compress(Bitmap.CompressFormat.JPEG, 92, it)
        }.toByteArray()
        rawLandscape.recycle()
        val jpegOrient6 = injectExifApp1(jpegNoExif, orientation = 6, redactedGps = false)
        assertTrue(jpegHasMetadataSegments(jpegOrient6))

        val src6 = File(temp.root, "orient6.jpg").apply { writeBytes(jpegOrient6) }
        val out6 = File(temp.root, "orient6_preview.jpg")
        assertTrue(FolderImageConverter.preparePreview512(src6, out6))
        val out6Bytes = out6.readBytes()
        assertTrue(out6Bytes.size.toLong() <= PREVIEW_512_MAX_BYTES)
        assertFalse(jpegHasMetadataSegments(out6Bytes))
        val bmp6 = BitmapFactory.decodeByteArray(out6Bytes, 0, out6Bytes.size)!!
        assertEquals(256, bmp6.width)
        assertEquals(512, bmp6.height)
        bmp6.recycle()

        // 2. Small 200x150 JPEG must NOT be upscaled.
        val smallBmp = createCornerMarkedBitmap(200, 150)
        val srcSmall = File(temp.root, "small.jpg")
        FileOutputStream(srcSmall).use { smallBmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        smallBmp.recycle()
        val outSmall = File(temp.root, "small_preview.jpg")
        assertTrue(FolderImageConverter.preparePreview512(srcSmall, outSmall))
        val outSmallBytes = outSmall.readBytes()
        assertFalse(jpegHasMetadataSegments(outSmallBytes))
        val decodedSmall = BitmapFactory.decodeByteArray(outSmallBytes, 0, outSmallBytes.size)!!
        assertEquals(200, decodedSmall.width)
        assertEquals(150, decodedSmall.height)
        decodedSmall.recycle()

        // 3. Committed synthetic .heic test fixture decodes via real Android ImageDecoder to 512x384 stripped JPEG.
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val heicBytes = testCtx.assets.open("synthetic_sample.heic").use { it.readBytes() }
        val heicMeta = inspectStillHeader(heicBytes)
        assertNotNull(heicMeta)
        assertEquals(StillFormat.HEIF, heicMeta!!.format)
        assertEquals("SolCam", heicMeta.cameraMake)
        assertEquals("HEIC-Test", heicMeta.cameraModel)

        val srcHeic = File(temp.root, "sample.heic").apply { writeBytes(heicBytes) }
        val outHeic = File(temp.root, "sample_heic_preview.jpg")
        assertTrue(FolderImageConverter.preparePreview512(srcHeic, outHeic))
        val outHeicBytes = outHeic.readBytes()
        assertTrue(outHeicBytes.size.toLong() <= PREVIEW_512_MAX_BYTES)
        assertFalse(jpegHasMetadataSegments(outHeicBytes))
        val decodedHeic = BitmapFactory.decodeByteArray(outHeicBytes, 0, outHeicBytes.size)!!
        assertEquals(PREVIEW_512_MAX_EDGE, decodedHeic.width)
        assertEquals(384, decodedHeic.height)
        decodedHeic.recycle()
    }

    @Test
    fun legacyPreviewDecodeHandlesAllExifOrientations1Through8IncludingFlips() {
        val raw = createCornerMarkedBitmap(800, 400)
        val src = File(temp.root, "legacy_orient.png")
        FileOutputStream(src).use { raw.compress(Bitmap.CompressFormat.PNG, 100, it) }
        raw.recycle()

        for (orientation in 1..8) {
            val bmp = FolderImageConverter.decodeAndOrientPreviewBitmapLegacy(src, orientation, PREVIEW_512_MAX_EDGE)
            assertNotNull("orientation $orientation returned null", bmp)
            val rotated = orientation in 5..8
            if (rotated) {
                assertEquals("orientation $orientation width", 256, bmp!!.width)
                assertEquals("orientation $orientation height", 512, bmp.height)
            } else {
                assertEquals("orientation $orientation width", 512, bmp!!.width)
                assertEquals("orientation $orientation height", 256, bmp.height)
            }
            // Verify top-left red marker landed in the expected corner for each orientation.
            val redCorner = when (orientation) {
                1 -> bmp.getPixel(4, 4) // top-left
                2 -> bmp.getPixel(bmp.width - 5, 4) // flip H -> top-right
                3 -> bmp.getPixel(bmp.width - 5, bmp.height - 5) // rot 180 -> bottom-right
                4 -> bmp.getPixel(4, bmp.height - 5) // flip V -> bottom-left
                5 -> bmp.getPixel(4, 4) // transpose -> top-left
                6 -> bmp.getPixel(bmp.width - 5, 4) // rot 90 CW -> top-right
                7 -> bmp.getPixel(bmp.width - 5, bmp.height - 5) // transverse -> bottom-right
                8 -> bmp.getPixel(4, bmp.height - 5) // rot 270 CW -> bottom-left
                else -> Color.BLACK
            }
            assertTrue(
                "orientation $orientation expected red corner, got #${Integer.toHexString(redCorner)}",
                Color.red(redCorner) > 200 && Color.blue(redCorner) < 60,
            )
            bmp.recycle()
        }
    }

    @Test
    fun androidPhotoEdgeZeroOpensOnRepeatAndPlaceholderNonDeadlockAndTransformedProviders() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-photo-edge-test")
        val extTree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera")
        val cloudTree = Uri.parse("content://com.example.cloud.documents/tree/cloud-root")
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val extProvider = FakeSafPhotoProvider(backingDir, "primary:DCIM/Camera").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = extTree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val baseBmp = createCornerMarkedBitmap(640, 480)
        val rawJpeg = ByteArrayOutputStream().also { baseBmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        baseBmp.recycle()

        val normalJpeg = injectExifApp1(rawJpeg, orientation = 1, redactedGps = false)
        val redactedJpeg = injectExifApp1(rawJpeg, orientation = 1, redactedGps = true)
        val largeNonShotPng = buildLargeNonShotPng(600_000)

        extProvider.put("primary:DCIM/Camera/good.jpg", "good.jpg", "image/jpeg", normalJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/redacted.jpg", "redacted.jpg", "image/jpeg", redactedJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/note.md", "note.md", "text/markdown", "# Field note\nhello".toByteArray(), oldMs, flags = 0)
        extProvider.put(
            "primary:DCIM/Camera/virtual.jpg",
            "virtual.jpg",
            "image/jpeg",
            ByteArray(2048),
            oldMs,
            flags = Document.FLAG_VIRTUAL_DOCUMENT,
        )
        extProvider.put("primary:DCIM/Camera/big.png", "big.png", "image/png", largeNonShotPng, oldMs, flags = 0)

        val extSaf = SafFolder(ContentResolver.wrap(extProvider)) { it == extTree }
        val fs = AndroidFolderFileSystem(extSaf, FolderScreenshotCache(File(temp.root, "shot-cache.tsv")))
        val edge = AndroidPhotoEdge(extSaf, temp.newFolder("edge-cache"))
        val clock = TestAndroidClock(tNow)
        val engine = FolderEngine(File(temp.root, "ledger.json"), fs, clock)
        engine.setJournalSupportsFolderPhotos(true)

        val folderId = (engine.beginSetup(
            extTree.toString(),
            "Camera",
            "DCIM › Camera",
            "primary:DCIM/Camera",
        ) as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(folderId, FolderSpan.LAST_30_DAYS))

        // Seekable PNG screenshot check on ExternalStorageProvider used 1 open for big.png (not 2!).
        assertEquals(1, extProvider.opensFor("primary:DCIM/Camera/big.png"))
        // Placeholder photo was NEVER opened!
        assertEquals(0, extProvider.opensFor("primary:DCIM/Camera/virtual.jpg"))

        // Run out-of-lock photo metadata probes.
        runEdgeProbes(engine, edge)
        assertEquals(0, extProvider.opensFor("primary:DCIM/Camera/virtual.jpg"))
        assertEquals(0L, edge.counters.snapshot().fullReads)
        assertEquals(0L, edge.counters.snapshot().originalHashes)
        assertEquals(0L, edge.counters.snapshot().remoteHydrations)

        // Mixed-folder note segment delivers cleanly even while virtual.jpg is a placeholder!
        val seg = engine.nextDelivery(appPaused = false)
        assertNotNull(seg)
        assertEquals(listOf("note.md"), seg!!.contentFiles.map { it.relPath })
        assertFalse(seg.events.any { it.relPath == "virtual.jpg" })

        val ps = engine.photoState(folderId)!!
        assertEquals(
            CloudAvailability.CLOUD_ONLY,
            ps.items.values.first { it.relPath == "virtual.jpg" }.candidate.availability,
        )

        // Repeat scan of unchanged files performs ZERO opens!
        extProvider.openCount.set(0)
        engine.scanAll(folderId)
        runEdgeProbes(engine, edge)
        assertEquals(0, extProvider.openCount.get())

        // Complete scan & configure, then prepare BOTH normal & GPS-redacted uploads.
        val col = PhotoCollectionRef.Folder("dev-android", folderId)
        val status = PhotoCollectionStatus(
            contractVersion = 1,
            collection = col,
            displayName = "Camera",
            state = PhotoCollectionState.ON,
            substate = "ready",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
            counts = PhotoCollectionCounts(scannedTotal = ps.items.size.toLong()),
        )
        engine.markPhotoFullScanCompleted(folderId, status)
        engine.markPhotoConfigureApplied(folderId, status)

        val goodCid = ps.items.values.first { it.relPath == "good.jpg" }.candidateId
        val redactedCid = ps.items.values.first { it.relPath == "redacted.jpg" }.candidateId
        val goodWanted = CollectionWantedItem(
            candidateId = goodCid,
            wantedRevision = "wrev-good",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        val redactedWanted = CollectionWantedItem(
            candidateId = redactedCid,
            wantedRevision = "wrev-redacted",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
        )
        engine.recordPhotoWanted(folderId, col, listOf(goodWanted, redactedWanted))

        val prep = engine.photoWantedPrepContext(folderId, false)!!
        val stageDir = temp.newFolder("orig-stage")

        // Fail-closed Android SAF provenance: a negative redaction detector does NOT prove unmodified
        // original bytes on Android SAF without ACCESS_MEDIA_LOCATION, even under keep_originals!
        // Streaming StagedFile still delivers full bytes, omitting sender_original_sha256 and labeling
        // the rendition PROVIDER_TRANSFORMED with transform_reason = android_saf_unverified_original.
        val goodOut = prep.photoState.prepareWantedUpload(edge, extTree.toString(), goodWanted, stageDir, false, true, tNow)
        assertTrue(goodOut is WantedPreparationOutcome.Upload)
        val goodUpload = goodOut as WantedPreparationOutcome.Upload
        assertTrue(goodUpload.payload is PreparedPhotoPayload.StagedFile)
        assertEquals(normalJpeg.size.toLong(), goodUpload.payload.byteLength)
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, goodUpload.metaPhoto.renditionKind)
        assertNull(goodUpload.metaPhoto.senderOriginalSha256)
        assertEquals("android_saf_unverified_original", goodUpload.metaPhoto.rendition?.transformReason)
        goodUpload.payload.close()

        // Direct hashAccessibleOriginal on negative-detector SAF JPEG also fails closed (no Trusted SHA).
        val goodHash = edge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false)
        assertTrue(goodHash is PhotoEdgeResult.Ok)
        assertEquals(PhotoHashOutcome.Transformed("android_saf_unverified_original"), (goodHash as PhotoEdgeResult.Ok).value)

        // Unknown / truncated header (inspectStillHeader == null) NEVER promotes to Trusted or non-null SHA!
        val truncBytes = normalJpeg.copyOf(64)
        extProvider.put("primary:DCIM/Camera/trunc.jpg", "trunc.jpg", "image/jpeg", truncBytes, oldMs, flags = 0)
        val truncHash = edge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/trunc.jpg", "trunc.jpg", ORIGINAL_MAX_BYTES, false)
        assertTrue(truncHash is PhotoEdgeResult.Ok)
        assertEquals(PhotoHashOutcome.Transformed("android_saf_unverified_header"), (truncHash as PhotoEdgeResult.Ok).value)
        val truncStage = File(stageDir, "trunc_stage.bin")
        val truncStaged = edge.stageOriginalForUpload(extTree.toString(), "primary:DCIM/Camera/trunc.jpg", "trunc.jpg", truncStage, ORIGINAL_MAX_BYTES, false)
        assertTrue(truncStaged is PhotoEdgeResult.Ok)
        val truncStagedVal = (truncStaged as PhotoEdgeResult.Ok).value
        assertNull(truncStagedVal.originalSha256)
        assertEquals("android_saf_unverified_header", truncStagedVal.transformReason)
        truncStagedVal.payload.close()

        // GPS-redacted JPEG -> PROVIDER_TRANSFORMED with null original SHA-256 and android_gps_redacted!
        val redOut = prep.photoState.prepareWantedUpload(edge, extTree.toString(), redactedWanted, stageDir, false, true, tNow)
        assertTrue(redOut is WantedPreparationOutcome.Upload)
        val redUpload = redOut as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, redUpload.metaPhoto.renditionKind)
        assertNull(redUpload.metaPhoto.senderOriginalSha256)
        assertEquals("android_gps_redacted", redUpload.metaPhoto.rendition?.transformReason)

        // Non-ExternalStorageProvider cloud provider -> 0 opens when allowRemote == false,
        // and PROVIDER_TRANSFORMED + null original SHA-256 when allowRemote == true!
        val cloudProvider = FakeSafPhotoProvider(temp.newFolder("cloud-backing"), "cloud-root").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = cloudTree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        cloudProvider.put("cloud-doc-1", "cloud.jpg", "image/jpeg", normalJpeg, oldMs, flags = 0)
        val cloudSaf = SafFolder(ContentResolver.wrap(cloudProvider)) { it == cloudTree }
        val cloudEdge = AndroidPhotoEdge(cloudSaf, temp.newFolder("cloud-cache"))
        val cloudResOff = cloudEdge.inspectMetadata(
            cloudTree.toString(),
            "cloud-doc-1",
            "cloud.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = false,
        )
        assertEquals(PhotoEdgeMetadataResult.CloudOnly, cloudResOff)
        assertEquals(0, cloudProvider.openCount.get())

        val cloudResOn = cloudEdge.inspectMetadata(
            cloudTree.toString(),
            "cloud-doc-1",
            "cloud.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = true,
        )
        assertTrue(cloudResOn is PhotoEdgeMetadataResult.Extracted)
        val extMeta = cloudResOn as PhotoEdgeMetadataResult.Extracted
        assertFalse(extMeta.sourceOriginalTrustworthy)
        assertEquals("non_external_storage_provider", extMeta.transformReason)

        // Large (>256 KB) JPEG on ExternalStorageProvider MUST NOT be double-opened by PNG seek check.
        val largeJpeg = ByteArray(300 * 1024) { 0x55 }.also {
            System.arraycopy(normalJpeg, 0, it, 0, normalJpeg.size)
        }
        extProvider.put("primary:DCIM/Camera/BIG_CAM.jpg", "BIG_CAM.jpg", "image/jpeg", largeJpeg, oldMs, flags = 0)
        val opensBeforeLarge = extProvider.openCount.get()
        val shotCache = FolderScreenshotCache(File(temp.newFolder("shot-cache"), "cache.tsv"))
        val androidFs = AndroidFolderFileSystem(extSaf, shotCache)
        assertEquals(
            false,
            androidFs.isScreenshot(extTree.toString(), "primary:DCIM/Camera/BIG_CAM.jpg", "BIG_CAM.jpg", largeJpeg.size.toLong(), oldMs),
        )
        assertEquals(
            "large JPEG on ExternalStorageProvider must only open once during screenshot check",
            1,
            extProvider.openCount.get() - opensBeforeLarge,
        )
    }

    @Test
    fun foldersSessionEstimateDerivesItemsUnderCurrentCapabilityAfterFacetsFlipAndSkipsVanishedSetup() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-session-estimate-race")
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FOldPeer")
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val provider = FakeSafPhotoProvider(backingDir, "primary:DCIM/OldPeer").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = treeUri.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val bmp = createCornerMarkedBitmap(640, 480)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()
        provider.put(
            "primary:DCIM/OldPeer/pic.jpg",
            "pic.jpg",
            "image/jpeg",
            injectExifApp1(rawJpeg, orientation = 1, redactedGps = false),
            oldMs,
            flags = 0,
        )

        val advertiseFolderPhotos = AtomicBoolean(true)
        val estimateBodies = CopyOnWriteArrayList<String>()
        val firstEstimateDone = CountDownLatch(1)
        val holdSecondFacets = AtomicBoolean(false)
        val secondFacetsEntered = CountDownLatch(1)
        val releaseSecondFacets = CountDownLatch(1)
        val clientCloseCount = AtomicInteger(0)
        val secondEstimateFinished = AtomicReference<CountDownLatch?>(null)

        fun openClient(): PlHttpClient = object : PlHttpClient, Closeable {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                return when {
                    path == "/api/system/status" -> {
                        if (holdSecondFacets.compareAndSet(true, false)) {
                            secondFacetsEntered.countDown()
                            assertTrue(releaseSecondFacets.await(5, TimeUnit.SECONDS))
                        }
                        val caps = if (advertiseFolderPhotos.get()) {
                            listOf("folder", "folder_photos")
                        } else {
                            listOf("folder")
                        }
                        HttpResponse(200, emptyMap(), toJson(mapOf("capabilities" to caps)).toByteArray(Charsets.UTF_8))
                    }
                    path == "/app/devices/ingest/folder/facets" ->
                        HttpResponse(200, emptyMap(), toJson(mapOf("facets" to emptyList<Any>())).toByteArray(Charsets.UTF_8))
                    path == "/app/devices/ingest/folder/supported" ->
                        HttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    path == "/app/devices/ingest/folder/estimate" -> {
                        estimateBodies.add(body?.toString(Charsets.UTF_8).orEmpty())
                        firstEstimateDone.countDown()
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("segments" to 1, "days" to 1, "thoughts" to 1, "already_in_journal" to 0)).toByteArray(Charsets.UTF_8),
                        )
                    }
                    else -> HttpResponse(404, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                }
            }

            override fun close() {
                clientCloseCount.incrementAndGet()
                secondEstimateFinished.get()?.countDown()
            }
        }

        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = ::openClient,
            clock = TestAndroidClock(tNow),
            ledgerFile = File(temp.newFolder("ledger-est"), "ledger.json"),
            safFolder = SafFolder(ContentResolver.wrap(provider)) { it == treeUri },
        )

        // 1. Seed session capability to folder_photos = true (cap A).
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(openClient(), { true }, "fp-cap-a"))
        assertEquals(true, session.ui.folderPhotosCapability)

        // 2. Flip journal capability to folder_photos = false (cap B) before addFolder.
        // addFolder builds initial preview under cap A, then enqueues refreshFacetsAsync() ahead of
        // requestJournalEstimateAsync() on networkExecutor. refreshFacetsAsync updates
        // folderPhotosCapability to B BEFORE requestJournalEstimateAsync starts; the estimate task
        // must STILL derive items under cap B (has_content=true, kind_hint="photo"), never stale A.
        advertiseFolderPhotos.set(false)
        session.addFolder(treeUri)
        assertTrue("expected estimate POST after capability flip", firstEstimateDone.await(5, TimeUnit.SECONDS))

        assertEquals(1, estimateBodies.size)
        val estPayload = parseJson(estimateBodies[0]) as Map<*, *>
        val sentItems = estPayload["items"] as List<*>
        assertEquals(1, sentItems.size)
        val sentPic = sentItems[0] as Map<*, *>
        assertEquals("pic.jpg", sentPic["path"])
        assertEquals(true, sentPic["has_content"])
        assertEquals("photos", sentPic["kind_hint"])

        waitUntil("preview updates to contentItems=1 and fromJournal=true") {
            val f = session.ui.folders.singleOrNull()
            f?.preview?.contentItems == 1L &&
                f.preview?.metadataOnlyItems == 0L &&
                f.preview?.estimate?.fromJournal == true
        }
        val firstId = session.ui.folders.single().id
        session.remove(firstId)
        waitUntil("first folder removed") { session.ui.folders.isEmpty() }

        // 3. Vanished setup: remove folder while refreshFacetsAsync is blocked ahead of
        // requestJournalEstimateAsync -> estimate task must skip POST /estimate completely.
        holdSecondFacets.set(true)
        val closeBarrier = CountDownLatch(2) // refreshFacetsAsync + requestJournalEstimateAsync
        secondEstimateFinished.set(closeBarrier)
        session.addFolder(treeUri)
        assertTrue("refreshFacetsAsync entered", secondFacetsEntered.await(5, TimeUnit.SECONDS))
        waitUntil("second setup folder visible") { session.ui.folders.size == 1 }
        val vanishedId = session.ui.folders.single().id
        session.remove(vanishedId)
        waitUntil("vanished setup folder removed") { session.ui.folders.isEmpty() }
        releaseSecondFacets.countDown()
        assertTrue("both network tasks finished", closeBarrier.await(5, TimeUnit.SECONDS))
        assertEquals("estimate must be skipped when setup vanished", 1, estimateBodies.size)
    }

    @Test
    fun foldersSessionPostUploadStatusRefreshReconcilesCountsAndRetriesOnTransientFailure() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-session-status-refresh")
        val treeUri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera")
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val provider = FakeSafPhotoProvider(backingDir, "primary:DCIM/Camera").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = treeUri.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val bmp = createCornerMarkedBitmap(640, 480)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()
        val pic1 = injectExifApp1(rawJpeg, orientation = 1, redactedGps = false)
        provider.put("primary:DCIM/Camera/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)

        val devCid = "sha256:dev-session-test"
        val receivedIds = LinkedHashSet<String>()
        val knownCandidateIds = LinkedHashSet<String>()
        val statusWaitingCounts = CopyOnWriteArrayList<Long>()
        val eventLog = CopyOnWriteArrayList<String>()
        val failNextStatus = AtomicBoolean(false)
        var activeFolderId = ""

        fun statusJson(folderId: String): Map<String, Any?> {
            val selected = knownCandidateIds.size.toLong()
            val received = receivedIds.size.toLong()
            val waiting = (selected - received).coerceAtLeast(0L)
            return PhotoCollectionStatus(
                contractVersion = 1,
                collection = PhotoCollectionRef.Folder(devCid, folderId),
                displayName = "Camera",
                state = PhotoCollectionState.ON,
                substate = "ready",
                interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
                keepOriginals = false,
                counts = PhotoCollectionCounts(
                    scannedTotal = selected,
                    selected = selected,
                    received = received,
                    waitingOnDevice = waiting,
                ),
            ).toJsonMap()
        }

        val fakeClient = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                val bodyText = body?.toString(Charsets.UTF_8).orEmpty()
                eventLog.add("$method $path")
                return when {
                    path == "/api/system/status" ->
                        HttpResponse(200, emptyMap(), toJson(mapOf("capabilities" to listOf("folder", "folder_photos"))).toByteArray(Charsets.UTF_8))
                    path == "/app/devices/ingest/folder/supported" ->
                        HttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    path == "/app/devices/ingest/folder/facets" ->
                        HttpResponse(200, emptyMap(), toJson(mapOf("facets" to emptyList<Any>())).toByteArray(Charsets.UTF_8))
                    path == "/app/devices/ingest/folder/estimate" ->
                        HttpResponse(200, emptyMap(), toJson(mapOf("segments" to 1, "days" to 1, "thoughts" to 0)).toByteArray(Charsets.UTF_8))
                    path == "/app/devices/ingest/folder/photos/scan/start" -> {
                        val req = parseJson(bodyText) as Map<*, *>
                        activeFolderId = req["folder_id"] as String
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("ok" to true, "collection" to PhotoCollectionRef.Folder(devCid, activeFolderId).toJsonMap())).toByteArray(Charsets.UTF_8),
                        )
                    }
                    path == "/app/devices/ingest/folder/photos/scan/batch" -> {
                        val req = parseJson(bodyText) as Map<*, *>
                        val cands = req["candidates"] as List<*>
                        for (c in cands) {
                            knownCandidateIds.add((c as Map<*, *>)["candidate_id"] as String)
                        }
                        HttpResponse(200, emptyMap(), toJson(mapOf("ok" to true, "accepted" to cands.size)).toByteArray(Charsets.UTF_8))
                    }
                    path == "/app/devices/ingest/folder/photos/scan/finish" ->
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("ok" to true, "selection_revision" to "srev-1", "status" to statusJson(activeFolderId))).toByteArray(Charsets.UTF_8),
                        )
                    path == "/app/devices/ingest/folder/photos/scan/changes" -> {
                        val req = parseJson(bodyText) as Map<*, *>
                        val added = req["added_or_updated"] as? List<*> ?: emptyList<Any?>()
                        for (c in added) {
                            knownCandidateIds.add((c as Map<*, *>)["candidate_id"] as String)
                        }
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("ok" to true, "selection_revision" to "srev-2", "status" to statusJson(activeFolderId))).toByteArray(Charsets.UTF_8),
                        )
                    }
                    path == "/app/devices/ingest/folder/photos/configure" ->
                        HttpResponse(200, emptyMap(), toJson(statusJson(activeFolderId)).toByteArray(Charsets.UTF_8))
                    path.startsWith("/app/devices/ingest/folder/photos/wanted") -> {
                        val pending = knownCandidateIds.filter { it !in receivedIds }.map { cid ->
                            CollectionWantedItem(
                                candidateId = cid,
                                wantedRevision = "wrev-$cid",
                                selectionRevision = "srev-1",
                                deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                                maxBytes = PREVIEW_512_MAX_BYTES,
                                reasonKind = "keep",
                            ).toJsonMap()
                        }
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(
                                mapOf(
                                    "collection" to PhotoCollectionRef.Folder(devCid, activeFolderId).toJsonMap(),
                                    "selection_revision" to "srev-1",
                                    "remaining" to 0,
                                    "wanted" to pending,
                                ),
                            ).toByteArray(Charsets.UTF_8),
                        )
                    }
                    path == "/app/devices/ingest/folder/photos/status" -> {
                        val req = parseJson(bodyText) as Map<*, *>
                        val waiting = (req["waiting_count"] as Number).toLong()
                        statusWaitingCounts.add(waiting)
                        eventLog.add("status:$waiting")
                        if (failNextStatus.compareAndSet(true, false)) {
                            HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                        } else {
                            HttpResponse(200, emptyMap(), toJson(mapOf("ok" to true, "status" to statusJson(activeFolderId))).toByteArray(Charsets.UTF_8))
                        }
                    }
                    path == "/app/devices/ingest" -> {
                        if (Regex("\"source\"\\s*:\\s*\"photos\"").containsMatchIn(bodyText)) {
                            val cidMatch = Regex("\"asset_id\"\\s*:\\s*\"([^\"]+)\"").find(bodyText)
                            val cid = cidMatch?.groupValues?.get(1) ?: error("missing asset_id in photo ingest")
                            receivedIds.add(cid)
                            eventLog.add("upload:$cid")
                            val ack = PixelReceiptAck(
                                collection = PhotoCollectionRef.Folder(devCid, activeFolderId),
                                candidateId = cid,
                                wantedRevision = "wrev-$cid",
                                rendition = RenditionIdentity(
                                    renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                                    transformReason = "android_saf_unverified_original",
                                ),
                                clientClass = PixelReceiptClientClass.DELIVERED,
                                receiptId = "rcpt-$cid",
                            )
                            HttpResponse(
                                200,
                                emptyMap(),
                                toJson(mapOf("status" to "ok", "pixel_receipt_ack" to ack.toJsonMap())).toByteArray(Charsets.UTF_8),
                            )
                        } else {
                            HttpResponse(200, emptyMap(), toJson(mapOf("status" to "ok")).toByteArray(Charsets.UTF_8))
                        }
                    }
                    else -> HttpResponse(404, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                }
            }
        }

        val clock = TestAndroidClock(tNow)
        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = { fakeClient },
            clock = clock,
            ledgerFile = File(temp.newFolder("ledger-status"), "ledger.json"),
            safFolder = SafFolder(ContentResolver.wrap(provider)) { it == treeUri },
        )

        // Seed capability = true, add & confirm DCIM/Camera folder.
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(fakeClient, { true }, "fp-init"))
        session.addFolder(treeUri)
        waitUntil("camera folder added") { session.ui.folders.size == 1 }
        val folderId = session.ui.folders.single().id
        session.confirm(folderId, FolderSpan.LAST_30_DAYS)
        waitUntil("camera folder confirmed") { session.ui.folders.single().mode == FolderMode.ON }

        // Case A: Single deliverStage uploads pic1 and immediately calls post-upload photoStatus
        // in the SAME sync pass so UI counts reconcile from 0/1 waiting=1 -> 1/1 waiting=0.
        val resA = session.deliverStage(fakeClient, { true }, "fp-a")
        assertEquals("trace=$eventLog", FolderStageResult.CLEAN, resA)
        val countsA = session.ui.folders.single().photoStatus?.counts
        assertNotNull(countsA)
        assertEquals(1L, countsA!!.received)
        assertEquals(0L, countsA.waitingOnDevice)
        assertEquals(listOf(0L), statusWaitingCounts.toList())
        val uploadIdx = eventLog.indexOf("upload:fp-1")
        val statusIdx = eventLog.indexOf("status:0")
        assertTrue("expected status:0 after upload:fp-1, got $eventLog", uploadIdx >= 0 && statusIdx > uploadIdx)

        // Case B: Post-upload photoStatus transient 503 preserves retry WITHOUT backoff-blocking Step 2.
        provider.put("primary:DCIM/Camera/pic2.jpg", "pic2.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0)
        assertTrue(session.runCheckBlocking { false })
        failNextStatus.set(true)
        assertEquals(
            "transient post-upload photoStatus 503 must return RETRY",
            FolderStageResult.RETRY,
            session.deliverStage(fakeClient, { true }, "fp-b1"),
        )
        assertEquals(1L, session.ui.folders.single().photoStatus?.counts?.received)

        // Immediate retry at same clock.nowMs (not blocked by backoff) reconciles Step 2 -> CLEAN!
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(fakeClient, { true }, "fp-b2"))
        val countsB = session.ui.folders.single().photoStatus?.counts
        assertEquals(2L, countsB?.received)
        assertEquals(0L, countsB?.waitingOnDevice)
        assertEquals(3, statusWaitingCounts.size)

        // Quiet tick issues ZERO extra photoStatus calls.
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(fakeClient, { true }, "fp-quiet"))
        assertEquals(3, statusWaitingCounts.size)
    }

    private fun waitUntil(label: String, timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25)
        }
        assertTrue("timed out waiting for: $label", predicate())
    }

    private fun runEdgeProbes(engine: FolderEngine, edge: AndroidPhotoEdge) {
        for (folderId in engine.pendingPhotoWalkFolderIds()) {
            val (walk, reqs) = engine.planPendingPhotoProbes(folderId) ?: continue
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
            engine.applyPendingPhotoProbesChunk(folderId, results, finalChunk = true, walkId = walk.walkId)
        }
    }

    private class TestAndroidClock(var now: Long) : FolderClock {
        override fun nowMs(): Long = now
        override fun offsetSecondsAt(epochMs: Long): Int = 0
    }

    private data class DocRec(
        val id: String,
        val name: String,
        val mime: String,
        val file: File,
        val modifiedMs: Long,
        val flags: Int,
    )

    private class FakeSafPhotoProvider(
        private val dir: File,
        private val rootId: String,
    ) : ContentProvider() {
        private val docs = LinkedHashMap<String, DocRec>()
        private val perDocOpens = HashMap<String, AtomicInteger>()
        val openCount = AtomicInteger(0)

        fun put(id: String, name: String, mime: String, bytes: ByteArray, modifiedMs: Long, flags: Int) {
            val safeName = id.replace('/', '_').replace(':', '_')
            val f = File(dir, "$safeName.bin")
            f.writeBytes(bytes)
            docs[id] = DocRec(id, name, mime, f, modifiedMs, flags)
        }

        fun opensFor(id: String): Int = perDocOpens[id]?.get() ?: 0

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_LAST_MODIFIED,
                Document.COLUMN_SIZE,
                Document.COLUMN_FLAGS,
            )
            val last = uri.lastPathSegment
            return when {
                last == rootId -> MatrixCursor(cols).apply {
                    addRow(arrayOf<Any?>(rootId, "Camera", Document.MIME_TYPE_DIR, null, null, 0))
                }
                last == "children" -> MatrixCursor(cols).apply {
                    for (d in docs.values) {
                        addRow(arrayOf<Any?>(d.id, d.name, d.mime, d.modifiedMs, d.file.length(), d.flags))
                    }
                }
                else -> MatrixCursor(cols).apply {
                    val d = docs[last]
                    if (d != null) {
                        addRow(arrayOf<Any?>(d.id, d.name, d.mime, d.modifiedMs, d.file.length(), d.flags))
                    }
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openFile(uri, mode, null)

        override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            val id = uri.lastPathSegment ?: throw FileNotFoundException("missing id")
            val d = docs[id] ?: throw FileNotFoundException("missing $id")
            openCount.incrementAndGet()
            perDocOpens.getOrPut(id) { AtomicInteger(0) }.incrementAndGet()
            return ParcelFileDescriptor.open(d.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("ro")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("ro")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("ro")
    }

    companion object {
        private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        private fun createCornerMarkedBitmap(w: Int, h: Int): Bitmap {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.rgb(30, 80, 160))
            val markW = maxOf(24, w / 8)
            val markH = maxOf(24, h / 8)
            for (y in 0 until markH) {
                for (x in 0 until markW) {
                    bmp.setPixel(x, y, Color.rgb(245, 25, 25))
                }
            }
            return bmp
        }

        private fun injectExifApp1(jpeg: ByteArray, orientation: Int, redactedGps: Boolean): ByteArray {
            val tiff = buildExifTiff(orientation, redactedGps)
            val payload = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff
            val len = payload.size + 2
            val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((len ushr 8) and 0xFF).toByte(), (len and 0xFF).toByte()) + payload
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + jpeg.copyOfRange(2, jpeg.size)
        }

        private fun buildExifTiff(orientation: Int, redactedGps: Boolean): ByteArray {
            val make = "SolCam\u0000".toByteArray(Charsets.US_ASCII)
            val dto = "2026:07:15 09:14:22\u0000".toByteArray(Charsets.US_ASCII)
            val ifd0Count = if (redactedGps) 4 else 3
            val exifOffset = 8 + 2 + ifd0Count * 12 + 4
            val gpsOffset = exifOffset + 2 + 12 + 4
            val dataOffset = if (redactedGps) gpsOffset + 2 + 2 * 12 + 4 else gpsOffset
            val makeOff = dataOffset
            val dtoOff = makeOff + make.size + (make.size % 2)
            val gpsLatOff = dtoOff + dto.size + (dto.size % 2)

            val out = ByteArrayOutputStream()
            fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
            fun u32(v: Int) {
                out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
            }

            out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0))
            u32(8)
            // IFD0
            u16(ifd0Count)
            u16(0x010F); u16(2); u32(make.size); u32(makeOff)
            u16(0x0112); u16(3); u32(1); u16(orientation); u16(0)
            u16(0x8769); u16(4); u32(1); u32(exifOffset)
            if (redactedGps) {
                u16(0x8825); u16(4); u32(1); u32(gpsOffset)
            }
            u32(0)
            // ExifIFD
            u16(1)
            u16(0x9003); u16(2); u32(dto.size); u32(dtoOff)
            u32(0)
            // Optional zero-filled GPS IFD (AOSP redaction signature)
            if (redactedGps) {
                u16(2)
                u16(0x0001); u16(2); u32(2); u32(0)
                u16(0x0002); u16(5); u32(3); u32(gpsLatOff)
                u32(0)
            }
            out.write(make)
            if (make.size % 2 != 0) out.write(0)
            out.write(dto)
            if (dto.size % 2 != 0) out.write(0)
            if (redactedGps) out.write(ByteArray(24))
            return out.toByteArray()
        }

        private fun buildLargeNonShotPng(idatBytes: Int): ByteArray {
            fun chunk(type: String, data: ByteArray): ByteArray {
                val crc = CRC32()
                val tb = type.toByteArray(Charsets.US_ASCII)
                crc.update(tb)
                crc.update(data)
                return ByteBuffer.allocate(8).putInt(data.size).put(tb).array() +
                    data +
                    ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
            }
            val ihdr = ByteBuffer.allocate(13).putInt(800).putInt(600).put(8).put(2).put(0).put(0).put(0).array()
            val text = "Software\u0000Blender 4.2".toByteArray(Charsets.UTF_8)
            return PNG_SIG +
                chunk("IHDR", ihdr) +
                chunk("IDAT", ByteArray(idatBytes) { 0x44 }) +
                chunk("tEXt", text) +
                chunk("IEND", ByteArray(0))
        }
    }
}
