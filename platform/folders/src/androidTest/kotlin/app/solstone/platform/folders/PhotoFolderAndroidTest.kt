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
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.folders.BeginSetupResult
import app.solstone.core.folders.CloudAvailability
import app.solstone.core.folders.CollectionRangeEstimate
import app.solstone.core.folders.CollectionWantedItem
import app.solstone.core.folders.ConfirmResult
import app.solstone.core.folders.DEFAULT_PHOTO_SETTLE_MS
import app.solstone.core.folders.DigestEvidence
import app.solstone.core.folders.FacetOption
import app.solstone.core.folders.FolderAttention
import app.solstone.core.folders.FolderClock
import app.solstone.core.folders.FolderEngine
import app.solstone.core.folders.FolderInterpretation
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderScreenshotCache
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.IdentityResolutionState
import app.solstone.core.folders.ORIGINAL_MAX_BYTES
import app.solstone.core.folders.OriginalDigest
import app.solstone.core.folders.OriginalDigestTrust
import app.solstone.core.folders.PREVIEW_512_MAX_BYTES
import app.solstone.core.folders.PREVIEW_512_MAX_EDGE
import app.solstone.core.folders.PhotoCollectionCounts
import app.solstone.core.folders.PhotoCollectionRef
import app.solstone.core.folders.PhotoCollectionState
import app.solstone.core.folders.PhotoCollectionStatus
import app.solstone.core.folders.PhotoDeliveryMode
import app.solstone.core.folders.PhotoEdge
import app.solstone.core.folders.PhotoEdgeMetadataResult
import app.solstone.core.folders.PhotoEdgeResult
import app.solstone.core.folders.PhotoFileStat
import app.solstone.core.folders.PhotoFolderState
import app.solstone.core.folders.PhotoHashOutcome
import app.solstone.core.folders.PhotoIoCounters
import app.solstone.core.folders.PhotoMetadataProbeResult
import app.solstone.core.folders.PhotoPrepareFailure
import app.solstone.core.folders.PhotoSegmentCoordinate
import app.solstone.core.folders.PixelReceiptAck
import app.solstone.core.folders.PixelReceiptClientClass
import app.solstone.core.folders.PreparedPhotoPayload
import app.solstone.core.folders.RangeSpec
import app.solstone.core.folders.RenditionIdentity
import app.solstone.core.folders.RenditionKind
import app.solstone.core.folders.SidecarPairingState
import app.solstone.core.folders.StagedOriginalResult
import app.solstone.core.folders.StillFormat
import app.solstone.core.folders.WalkedPhotoFile
import app.solstone.core.folders.WantedPreparationOutcome
import app.solstone.core.folders.inspectStillHeader
import app.solstone.core.folders.jpegHasMetadataSegments
import app.solstone.core.folders.sha256Hex
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.screenshots.PrivateScreens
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
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZoneOffset
import java.util.Collections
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
    fun keyedHomesNeverShareFolderDiscoveryEvenWithPrivateStatusReads() {
        val session = FoldersSession(
            context = ApplicationProvider.getApplicationContext<Context>(),
            wishOn = { true }, setEnabled = { true }, ownerStopped = { false },
            onQueued = {}, onChanged = {}, ledgerFile = File(temp.newFolder(), "ledger.json"),
        )
        val paths = mutableListOf<String>()
        var failAt = ""
        val client = object : PlHttpClient {
            override fun request(
                method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int,
            ): HttpResponse {
                val key = path.substringAfterLast('/')
                paths.add(key)
                if (key == failAt) return HttpResponse(503, emptyMap(), byteArrayOf())
                val data = when (key) {
                    "status" -> """{"capabilities":["folder"]}"""
                    "supported" -> "{}"
                    "facets" -> """{"facets":[]}"""
                    else -> error("unexpected upload")
                }
                return HttpResponse(200, emptyMap(), data.toByteArray())
            }
        }
        fun drain(id: String) = session.deliverStage(client, { true }, id, statusKey = "")
        assertEquals(FolderStageResult.CLEAN, drain("first"))
        assertTrue("supported" in paths && "facets" in paths)
        paths.clear()
        failAt = "status"
        assertEquals(FolderStageResult.RETRY, drain("second"))
        assertEquals(listOf("status"), paths)
        paths.clear()
        failAt = "supported"
        assertEquals(FolderStageResult.RETRY, drain("second"))
        assertEquals(listOf("status", "supported"), paths)
        paths.clear()
        failAt = ""
        assertEquals(FolderStageResult.CLEAN, drain("second"))
        assertTrue("supported" in paths && "facets" in paths)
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

    @Test
    fun foldersSessionOptOutDuringPreparationAbortsUploadAndRestOfBatch() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-session-optout-race")
        val treeA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCameraRaceA")
        val treeB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCameraRaceB")
        val rootA = "primary:DCIM/CameraRaceA"
        val rootB = "primary:DCIM/CameraRaceB"
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val provider = FakeSafPhotoProvider(
            dir = backingDir,
            roots = linkedMapOf(rootA to "CameraRaceA", rootB to "CameraRaceB"),
        ).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = treeA.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val pic1 = makeSampleJpeg(orientation = 1)
        val pic2 = makeSampleJpeg(orientation = 6)
        provider.put("$rootA/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0, parentRootId = rootA)
        provider.put("$rootA/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, oldMs + 1000L, flags = 0, parentRootId = rootA)
        provider.put("$rootB/sib1.jpg", "sib1.jpg", "image/jpeg", pic1, oldMs + 2000L, flags = 0, parentRootId = rootB)

        val server = FakePhotoJournalServer("sha256:dev-optout-race")
        val saf = SafFolder(ContentResolver.wrap(provider)) { it == treeA || it == treeB }
        val counters = PhotoIoCounters()
        val realEdge = AndroidPhotoEdge(saf, temp.newFolder("edge-optout-cache"), counters)
        val prepEntered = CountDownLatch(1)
        val resumePrep = CountDownLatch(1)
        val barrierArmed = AtomicBoolean(true)
        val stageCallsA = AtomicInteger(0)
        val stageCallsB = AtomicInteger(0)
        val stagedFileRef = AtomicReference<File?>(null)
        val stagedFileExistedAtBarrier = AtomicBoolean(false)

        val barrierEdge = object : PhotoEdge by realEdge {
            override fun stageOriginalForUpload(
                treeUri: String,
                documentId: String?,
                relPath: String,
                targetFile: File,
                maxBytes: Long,
                allowRemote: Boolean,
            ): PhotoEdgeResult<StagedOriginalResult> {
                if (treeUri == treeA.toString()) stageCallsA.incrementAndGet() else stageCallsB.incrementAndGet()
                val res = realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
                if (treeUri == treeA.toString() && barrierArmed.compareAndSet(true, false)) {
                    stagedFileRef.set(targetFile)
                    stagedFileExistedAtBarrier.set(targetFile.isFile && targetFile.length() > 0L)
                    prepEntered.countDown()
                    assertTrue("preparation barrier timed out", resumePrep.await(10, TimeUnit.SECONDS))
                }
                return res
            }
        }

        val ledgerDir = temp.newFolder("ledger-optout-race")
        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = { server },
            clock = TestAndroidClock(tNow),
            ledgerFile = File(ledgerDir, "ledger.json"),
            safFolder = saf,
            photoCounters = counters,
            photoEdgeOverride = barrierEdge,
        )

        assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
        session.addFolder(treeA)
        waitUntil("folderA added") { session.ui.folders.size == 1 }
        val folderA = session.ui.folders.single().id
        session.confirm(folderA, FolderSpan.LAST_30_DAYS)
        waitUntil("folderA confirmed") { session.ui.folders.single { it.id == folderA }.mode == FolderMode.ON }

        session.addFolder(treeB)
        waitUntil("folderB added") { session.ui.folders.size == 2 }
        val folderB = session.ui.folders.single { it.id != folderA }.id
        session.confirm(folderB, FolderSpan.LAST_30_DAYS)
        waitUntil("folderB confirmed") { session.ui.folders.single { it.id == folderB }.mode == FolderMode.ON }

        val deliverResult = AtomicReference<FolderStageResult?>(null)
        val deliverError = AtomicReference<Throwable?>(null)
        val deliverThread = Thread {
            try {
                deliverResult.set(session.deliverStage(server, { true }, "fp-race"))
            } catch (t: Throwable) {
                deliverError.set(t)
            }
        }
        deliverThread.start()

        assertTrue("expected preparation barrier to be reached", prepEntered.await(10, TimeUnit.SECONDS))
        assertTrue("expected staged original file to exist during preparation", stagedFileExistedAtBarrier.get())
        assertEquals(1L, session.photoIoSnapshot().originalPreparations)

        // Call setPhotoPathOptedIn(folderA, false) while folderA stays ON and wait until applied.
        // Because IO stays off the checks actor, this applies immediately while preparation is blocked.
        val photoStateFileA = File(ledgerDir, "photos/$folderA.json")
        session.setPhotoPathOptedIn(folderA, false)
        waitUntil("opt-out applied while preparation blocked") {
            val f = session.ui.folders.firstOrNull { it.id == folderA }
            f != null && f.mode == FolderMode.ON && !f.photoPathOptedIn && !photoStateFileA.exists()
        }
        val statusCountBeforeResumeA = server.statusRequests.count { it["folder_id"] == folderA }
        val itemsTakenBeforeA = session.ui.folders.single { it.id == folderA }.itemsTakenIn
        val itemsTakenBeforeB = session.ui.folders.single { it.id == folderB }.itemsTakenIn

        resumePrep.countDown()
        deliverThread.join(10_000L)
        assertFalse("deliverStage thread hung", deliverThread.isAlive)
        assertNull("unexpected deliverStage throwable: ${deliverError.get()}", deliverError.get())
        assertEquals(FolderStageResult.CLEAN, deliverResult.get())

        val uploadsA = server.photoIngestCalls.filter { it.startsWith("$folderA:") }
        val uploadsB = server.photoIngestCalls.filter { it.startsWith("$folderB:") }
        val snapshot = session.photoIoSnapshot()
        assertEquals(
            "expected zero photo ingest uploads after opt-out for folderA (got $uploadsA, stageCallsA=${stageCallsA.get()}, fullReads=${snapshot.fullReads})",
            0,
            uploadsA.size,
        )
        assertEquals("expected zero non-copy calls after opt-out", 0, server.nonCopyCalls.size)
        assertEquals(
            "expected zero post-revocation status calls for folderA",
            statusCountBeforeResumeA,
            server.statusRequests.count { it["folder_id"] == folderA },
        )
        assertEquals(
            "expected only the already-running item in folderA to read/stage (0 full reads for rest of batch)",
            1,
            stageCallsA.get(),
        )
        assertEquals("expected sibling folderB to stage and deliver 1 photo in same pass", 1, stageCallsB.get())
        assertEquals(1, uploadsB.size)
        assertEquals(
            "expected exactly 2 fullReads total (1 already-running folderA item + 1 sibling folderB item)",
            2L,
            snapshot.fullReads,
        )
        val stagedFile = stagedFileRef.get()
        assertNotNull(stagedFile)
        assertFalse("staged original file must be disposed after opt-out", stagedFile!!.exists())
        val stageDirA = File(app.cacheDir, "photo-upload-stage/$folderA")
        assertFalse("stage dir must be cleaned up after opt-out", stageDirA.exists())
        assertFalse("removed photo state file must not be recreated", photoStateFileA.exists())

        val finalA = session.ui.folders.single { it.id == folderA }
        val finalB = session.ui.folders.single { it.id == folderB }
        assertEquals(FolderMode.ON, finalA.mode)
        assertFalse(finalA.photoPathOptedIn)
        assertEquals("revoked folderA must get zero photo receipt increments", itemsTakenBeforeA, finalA.itemsTakenIn)
        assertEquals("sibling folderB must increment itemsTakenIn by 1 photo receipt", itemsTakenBeforeB + 1L, finalB.itemsTakenIn)
        assertEquals(1L, finalB.photoStatus?.counts?.received)

        // Follow-up deliverStage flushes configure(turn_off = true) for folderA without recreating photos/<folderA>.json.
        server.configureRequests.clear()
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-turnoff"))
        assertTrue(
            "expected follow-up configure(turn_off=true) for folderA, got ${server.configureRequests}",
            server.configureRequests.any { it["folder_id"] == folderA && it["turn_off"] == true },
        )
        assertFalse("turn-off flush must not recreate removed photo state", photoStateFileA.exists())
    }

    @Test
    fun foldersSessionOptOutAndRevocationDuringNonCopyAndHoldSettlingEmitZeroEffects() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)
        val pic1Mutated = makeSampleJpeg(orientation = 6) + ByteArray(32) { 9 }

        // Part 1: Plain setPhotoPathOptedIn(false) during NonCopy(REVISION_CHANGED) preparation -> 0 /non-copy, 0 /status, state absent.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FNonCopyOptOut")
            val root = "primary:DCIM/NonCopyOptOut"
            val provider = FakeSafPhotoProvider(temp.newFolder("nc-optout"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0)

            val server = FakePhotoJournalServer("sha256:dev-nc-optout")
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
            val counters = PhotoIoCounters()
            val realEdge = AndroidPhotoEdge(saf, temp.newFolder("nc-optout-cache"), counters)
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val armed = AtomicBoolean(true)

            val barrierEdge = object : PhotoEdge by realEdge {
                override fun stageOriginalForUpload(
                    treeUri: String,
                    documentId: String?,
                    relPath: String,
                    targetFile: File,
                    maxBytes: Long,
                    allowRemote: Boolean,
                ): PhotoEdgeResult<StagedOriginalResult> {
                    val res = realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
                    if (armed.compareAndSet(true, false)) {
                        // Mutate backing file before returning so post-read afterStat produces real NonCopy(REVISION_CHANGED).
                        provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1Mutated, oldMs + 5000L, flags = 0)
                        entered.countDown()
                        assertTrue(resume.await(10, TimeUnit.SECONDS))
                    }
                    return res
                }
            }

            val ledgerDir = temp.newFolder("ledger-nc-optout")
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(ledgerDir, "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
                photoEdgeOverride = barrierEdge,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            val resultRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-nc1") }
                    .onSuccess { resultRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val stateFile = File(ledgerDir, "photos/$folderId.json")
            session.setPhotoPathOptedIn(folderId, false)
            waitUntil("opt-out applied") { !session.ui.folders.single().photoPathOptedIn && !stateFile.exists() }
            val statusBefore = server.statusRequests.size
            resume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals(FolderStageResult.CLEAN, resultRef.get())
            assertEquals(0, server.nonCopyCalls.size)
            assertEquals(0, server.photoIngestCalls.size)
            assertEquals(statusBefore, server.statusRequests.size)
            assertFalse(stateFile.exists())
        }

        // Part 2: Revocation with live photoStates retained (setKinds(photos = false)) during NonCopy(REVISION_CHANGED):
        // proves zero /non-copy, zero post-revocation /status, and zero mutation to syncedRevision/reprobeRequired/edited!
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FNonCopyKinds")
            val root = "primary:DCIM/NonCopyKinds"
            val provider = FakeSafPhotoProvider(temp.newFolder("nc-kinds"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0)

            val server = FakePhotoJournalServer("sha256:dev-nc-kinds")
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
            val counters = PhotoIoCounters()
            val realEdge = AndroidPhotoEdge(saf, temp.newFolder("nc-kinds-cache"), counters)
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val armed = AtomicBoolean(true)

            val barrierEdge = object : PhotoEdge by realEdge {
                override fun stageOriginalForUpload(
                    treeUri: String,
                    documentId: String?,
                    relPath: String,
                    targetFile: File,
                    maxBytes: Long,
                    allowRemote: Boolean,
                ): PhotoEdgeResult<StagedOriginalResult> {
                    val res = realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
                    if (armed.compareAndSet(true, false)) {
                        provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1Mutated, oldMs + 5000L, flags = 0)
                        entered.countDown()
                        assertTrue(resume.await(10, TimeUnit.SECONDS))
                    }
                    return res
                }
            }

            val ledgerDir = temp.newFolder("ledger-nc-kinds")
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(ledgerDir, "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
                photoEdgeOverride = barrierEdge,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            val resultRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-nc2") }
                    .onSuccess { resultRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val stateFile = File(ledgerDir, "photos/$folderId.json")
            session.setKinds(folderId, FolderKinds(notes = true, photos = false))
            waitUntil("photos kind turned off") { !session.ui.folders.single().kinds.photos }
            assertTrue("photo state file remains present on setKinds(photos=false)", stateFile.isFile)
            val persistedBefore = PhotoFolderState.loadFromFile(stateFile).items.values.first { it.relPath == "pic1.jpg" }
            assertNotNull(persistedBefore.syncedRevision)
            val statusBefore = server.statusRequests.size

            resume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals(FolderStageResult.CLEAN, resultRef.get())
            assertEquals(0, server.nonCopyCalls.size)
            assertEquals(0, server.photoIngestCalls.size)
            assertEquals(statusBefore, server.statusRequests.size)
            val persistedAfter = PhotoFolderState.loadFromFile(stateFile).items.values.first { it.relPath == "pic1.jpg" }
            assertEquals(persistedBefore.syncedRevision, persistedAfter.syncedRevision)
            assertFalse(persistedAfter.reprobeRequired)
            assertFalse(persistedAfter.edited)
        }

        // Part 3: HoldSettling during off/on revocation (live fresh state exists) -> 0 uploads, 0 status, fresh state untouched.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FHoldSettling")
            val root = "primary:DCIM/HoldSettling"
            val provider = FakeSafPhotoProvider(temp.newFolder("hs-offon"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0)

            val server = FakePhotoJournalServer("sha256:dev-hs")
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
            val counters = PhotoIoCounters()
            val realEdge = AndroidPhotoEdge(saf, temp.newFolder("hs-cache"), counters)
            val entered = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val armed = AtomicBoolean(true)
            val statCalls = AtomicInteger(0)

            val barrierEdge = object : PhotoEdge by realEdge {
                override fun statPhoto(treeUri: String, documentId: String?, relPath: String): PhotoFileStat {
                    statCalls.incrementAndGet()
                    val real = realEdge.statPhoto(treeUri, documentId, relPath)
                    if (armed.compareAndSet(true, false) && real is PhotoFileStat.Present) {
                        entered.countDown()
                        assertTrue(resume.await(10, TimeUnit.SECONDS))
                        return real.copy(mtimeMs = tNow - 1_000L) // triggers HoldSettling
                    }
                    return real
                }
            }

            val ledgerDir = temp.newFolder("ledger-hs")
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(ledgerDir, "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
                photoEdgeOverride = barrierEdge,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            val resultRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-hs") }
                    .onSuccess { resultRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val stateFile = File(ledgerDir, "photos/$folderId.json")
            session.setPhotoPathOptedIn(folderId, false)
            waitUntil("opt-out applied") { !session.ui.folders.single().photoPathOptedIn && !stateFile.exists() }
            session.optInFolderPhotos(folderId)
            waitUntil("re-opt-in applied") {
                val f = session.ui.folders.single()
                f.photoPathOptedIn && f.hasHeldOutPhotoHistory && stateFile.isFile
            }
            val statusBefore = server.statusRequests.size

            resume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals(FolderStageResult.CLEAN, resultRef.get())
            assertEquals("must stop after revoked HoldSettling item without touching item 2", 1, statCalls.get())
            assertEquals(0, server.photoIngestCalls.size)
            assertEquals(0, server.nonCopyCalls.size)
            assertEquals(statusBefore, server.statusRequests.size)
            val finalSummary = session.ui.folders.single()
            assertTrue(finalSummary.hasHeldOutPhotoHistory)
            assertEquals(0, finalSummary.photoPendingWantedCount)
            assertNull(finalSummary.collectionDeviceCid)
        }
    }

    @Test
    fun foldersSessionOffOnDuringPreparationRevokesPriorPassForBothSwitchPaths() {
        for (useSteadyStateOptIn in listOf(false, true)) {
            val tag = if (useSteadyStateOptIn) "optin" else "setter"
            val app = ApplicationProvider.getApplicationContext<Context>()
            val treeA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FOffOnA_$tag")
            val treeB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FOffOnB_$tag")
            val rootA = "primary:DCIM/OffOnA_$tag"
            val rootB = "primary:DCIM/OffOnB_$tag"
            val tNow = 1_795_837_800_000L
            val oldMs = tNow - 600_000L

            val provider = FakeSafPhotoProvider(
                dir = temp.newFolder("saf-offon-$tag"),
                roots = linkedMapOf(rootA to "OffOnA", rootB to "OffOnB"),
            ).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = treeA.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            val pic1 = makeSampleJpeg(orientation = 1)
            val pic2 = makeSampleJpeg(orientation = 6)
            provider.put("$rootA/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0, parentRootId = rootA)
            provider.put("$rootA/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, oldMs + 1000L, flags = 0, parentRootId = rootA)
            provider.put("$rootB/sib.jpg", "sib.jpg", "image/jpeg", pic1, oldMs + 2000L, flags = 0, parentRootId = rootB)

            val server = FakePhotoJournalServer("sha256:dev-offon-$tag")
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == treeA || it == treeB }
            val counters = PhotoIoCounters()
            val realEdge = AndroidPhotoEdge(saf, temp.newFolder("edge-offon-$tag"), counters)
            val prepEntered = CountDownLatch(1)
            val resumePrep = CountDownLatch(1)
            val barrierArmed = AtomicBoolean(true)
            val stageCallsA = AtomicInteger(0)
            val stagedFileRef = AtomicReference<File?>(null)

            val barrierEdge = object : PhotoEdge by realEdge {
                override fun stageOriginalForUpload(
                    treeUri: String,
                    documentId: String?,
                    relPath: String,
                    targetFile: File,
                    maxBytes: Long,
                    allowRemote: Boolean,
                ): PhotoEdgeResult<StagedOriginalResult> {
                    if (treeUri == treeA.toString()) stageCallsA.incrementAndGet()
                    val res = realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
                    if (treeUri == treeA.toString() && barrierArmed.compareAndSet(true, false)) {
                        stagedFileRef.set(targetFile)
                        prepEntered.countDown()
                        assertTrue(resumePrep.await(10, TimeUnit.SECONDS))
                    }
                    return res
                }
            }

            val ledgerDir = temp.newFolder("ledger-offon-$tag")
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(ledgerDir, "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
                photoEdgeOverride = barrierEdge,
            )

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init-$tag"))
            session.addFolder(treeA)
            waitUntil("folderA added ($tag)") { session.ui.folders.size == 1 }
            val folderA = session.ui.folders.single().id
            session.confirm(folderA, FolderSpan.LAST_30_DAYS)
            waitUntil("folderA ON ($tag)") { session.ui.folders.single { it.id == folderA }.mode == FolderMode.ON }

            session.addFolder(treeB)
            waitUntil("folderB added ($tag)") { session.ui.folders.size == 2 }
            val folderB = session.ui.folders.single { it.id != folderA }.id
            session.confirm(folderB, FolderSpan.LAST_30_DAYS)
            waitUntil("folderB ON ($tag)") { session.ui.folders.single { it.id == folderB }.mode == FolderMode.ON }

            val deliverResult = AtomicReference<FolderStageResult?>()
            val deliverError = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-race-$tag") }
                    .onSuccess { deliverResult.set(it) }
                    .onFailure { deliverError.set(it) }
            }
            t.start()
            assertTrue("prep barrier entered ($tag)", prepEntered.await(10, TimeUnit.SECONDS))

            val photoStateFileA = File(ledgerDir, "photos/$folderA.json")
            session.setPhotoPathOptedIn(folderA, false)
            waitUntil("off applied ($tag)") {
                val f = session.ui.folders.single { it.id == folderA }
                !f.photoPathOptedIn && !photoStateFileA.exists()
            }
            if (useSteadyStateOptIn) {
                session.optInFolderPhotos(folderA)
            } else {
                session.setPhotoPathOptedIn(folderA, true)
            }
            waitUntil("re-on applied ($tag)") {
                val f = session.ui.folders.single { it.id == folderA }
                f.photoPathOptedIn && f.hasHeldOutPhotoHistory && photoStateFileA.isFile
            }
            val statusBeforeResumeA = server.statusRequests.count { it["folder_id"] == folderA }
            val itemsTakenBeforeA = session.ui.folders.single { it.id == folderA }.itemsTakenIn

            resumePrep.countDown()
            t.join(10_000L)
            assertNull(deliverError.get())
            assertEquals("pass 1 ($tag)", FolderStageResult.CLEAN, deliverResult.get())

            assertEquals("zero uploads for revoked folderA ($tag)", 0, server.photoIngestCalls.count { it.startsWith("$folderA:") })
            assertEquals("sibling folderB delivers 1 photo ($tag)", 1, server.photoIngestCalls.count { it.startsWith("$folderB:") })
            assertEquals("zero full reads for item 2 of folderA ($tag)", 1, stageCallsA.get())
            assertFalse("staged file disposed ($tag)", stagedFileRef.get()!!.exists())
            assertFalse("stage dir removed ($tag)", File(app.cacheDir, "photo-upload-stage/$folderA").exists())
            assertEquals(
                "zero post-revocation status calls for folderA ($tag)",
                statusBeforeResumeA,
                server.statusRequests.count { it["folder_id"] == folderA },
            )
            val summaryA = session.ui.folders.single { it.id == folderA }
            assertTrue("fresh prospective state preserved ($tag)", summaryA.hasHeldOutPhotoHistory)
            assertEquals("zero stale pendingWanted ($tag)", 0, summaryA.photoPendingWantedCount)
            assertNull("fresh prospective state has no stale deviceCid ($tag)", summaryA.collectionDeviceCid)
            assertEquals("revoked folderA must get zero photo receipt increments ($tag)", itemsTakenBeforeA, summaryA.itemsTakenIn)

            // Follow-up deliverStage performs wire-pinned 0-item prospective bootstrap scan with range=none and 0 uploads.
            server.scanStartRequests.clear()
            server.scanBatchRequests.clear()
            server.configureRequests.clear()
            server.photoIngestCalls.clear()
            assertEquals("pass 2 ($tag)", FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-followup-$tag"))

            val startsA = server.scanStartRequests.filter { it["folder_id"] == folderA }
            assertEquals("expected one bootstrap scan/start for folderA ($tag)", 1, startsA.size)
            assertEquals(0L, (startsA[0]["total_items"] as Number).toLong())
            assertEquals(true, startsA[0]["activate"])
            assertEquals(
                "expected zero scan/batch requests for prospective zero-scan ($tag)",
                0,
                server.scanBatchRequests.count { it["folder_id"] == folderA },
            )
            val cfgsA = server.configureRequests.filter { it["folder_id"] == folderA }
            assertTrue("expected configure with initial_range=none (and no range/widen_range) for folderA ($tag), got $cfgsA", cfgsA.any {
                it["initial_range"] == "none" && !it.containsKey("range") && !it.containsKey("widen_range")
            })
            assertEquals("expected zero photo uploads for prospective folderA ($tag)", 0, server.photoIngestCalls.count { it.startsWith("$folderA:") })
        }
    }

    @Test
    fun foldersSessionRevocationDuringInFlightWantedDoesNotRecordOrLeakMoreWanted() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        // Part 1: Off/on during folderA's in-flight GET /wanted -> 0 reads, 0 uploads, 0 pendingWanted, null deviceCid, sibling folderB delivers.
        run {
            val treeB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FWantedSibB1")
            val treeA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FWantedRevA1")
            val rootB = "primary:DCIM/WantedSibB1"
            val rootA = "primary:DCIM/WantedRevA1"
            val provider = FakeSafPhotoProvider(
                dir = temp.newFolder("saf-wanted-1"),
                roots = linkedMapOf(rootB to "WantedSibB1", rootA to "WantedRevA1"),
            ).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = treeA.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$rootB/sib.jpg", "sib.jpg", "image/jpeg", pic1, oldMs, flags = 0, parentRootId = rootB)
            provider.put("$rootA/a1.jpg", "a1.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0, parentRootId = rootA)

            val wantedEntered = CountDownLatch(1)
            val wantedResume = CountDownLatch(1)
            val targetFolderRef = AtomicReference<String?>(null)
            val server = FakePhotoJournalServer("sha256:dev-wanted-1").apply {
                onWantedHook = { fid ->
                    if (fid == targetFolderRef.get()) {
                        wantedEntered.countDown()
                        assertTrue(wantedResume.await(10, TimeUnit.SECONDS))
                    }
                }
                remainingOverride = { fid -> if (fid == targetFolderRef.get()) 4L else 0L }
            }

            val saf = SafFolder(ContentResolver.wrap(provider)) { it == treeA || it == treeB }
            val counters = PhotoIoCounters()
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-wanted-1"), "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(treeB)
            waitUntil("folderB added") { session.ui.folders.size == 1 }
            val folderB = session.ui.folders.single().id
            session.confirm(folderB, FolderSpan.LAST_30_DAYS)
            waitUntil("folderB ON") { session.ui.folders.single { it.id == folderB }.mode == FolderMode.ON }

            session.addFolder(treeA)
            waitUntil("folderA added") { session.ui.folders.size == 2 }
            val folderA = session.ui.folders.single { it.id != folderB }.id
            targetFolderRef.set(folderA)
            session.confirm(folderA, FolderSpan.LAST_30_DAYS)
            waitUntil("folderA ON") { session.ui.folders.single { it.id == folderA }.mode == FolderMode.ON }

            val resRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-w1") }
                    .onSuccess { resRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue("wanted barrier entered", wantedEntered.await(10, TimeUnit.SECONDS))
            session.setPhotoPathOptedIn(folderA, false)
            waitUntil("opt-out applied") { !session.ui.folders.single { it.id == folderA }.photoPathOptedIn }
            session.optInFolderPhotos(folderA)
            waitUntil("re-opt-in applied") {
                val f = session.ui.folders.single { it.id == folderA }
                f.photoPathOptedIn && f.hasHeldOutPhotoHistory
            }
            wantedResume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals(FolderStageResult.CLEAN, resRef.get())
            assertEquals(0, server.photoIngestCalls.count { it.startsWith("$folderA:") })
            assertEquals(1, server.photoIngestCalls.count { it.startsWith("$folderB:") })
            assertEquals("only folderB should have performed a full read", 1L, session.photoIoSnapshot().fullReads)
            val summaryA = session.ui.folders.single { it.id == folderA }
            assertEquals(0, summaryA.photoPendingWantedCount)
            assertNull(summaryA.collectionDeviceCid)
            assertTrue(summaryA.hasHeldOutPhotoHistory)
        }

        // Part 2: Non-vacuous moreWanted non-leakage — folderB uploads 1 photo first (uploadedThisSync=1, remaining=0),
        // then restartFirstSetup() runs during folderA's in-flight /wanted returning remaining > 0 -> onQueued MUST NOT fire!
        run {
            val treeB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FWantedSibB2")
            val treeA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FWantedRevA2")
            val rootB = "primary:DCIM/WantedSibB2"
            val rootA = "primary:DCIM/WantedRevA2"
            val provider = FakeSafPhotoProvider(
                dir = temp.newFolder("saf-wanted-2"),
                roots = linkedMapOf(rootB to "WantedSibB2", rootA to "WantedRevA2"),
            ).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = treeA.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$rootB/sib.jpg", "sib.jpg", "image/jpeg", pic1, oldMs, flags = 0, parentRootId = rootB)
            provider.put("$rootA/a1.jpg", "a1.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0, parentRootId = rootA)

            val wantedEntered = CountDownLatch(1)
            val wantedResume = CountDownLatch(1)
            val targetFolderRef = AtomicReference<String?>(null)
            val server = FakePhotoJournalServer("sha256:dev-wanted-2").apply {
                onWantedHook = { fid ->
                    if (fid == targetFolderRef.get()) {
                        wantedEntered.countDown()
                        assertTrue(wantedResume.await(10, TimeUnit.SECONDS))
                    }
                }
                remainingOverride = { fid -> if (fid == targetFolderRef.get()) 5L else 0L }
            }

            val queuedCount = AtomicInteger(0)
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == treeA || it == treeB }
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = { queuedCount.incrementAndGet() },
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-wanted-2"), "ledger.json"),
                safFolder = saf,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(treeB)
            waitUntil("folderB added") { session.ui.folders.size == 1 }
            val folderB = session.ui.folders.single().id
            session.confirm(folderB, FolderSpan.LAST_30_DAYS)
            waitUntil("folderB ON") { session.ui.folders.single { it.id == folderB }.mode == FolderMode.ON }

            session.addFolder(treeA)
            waitUntil("folderA added") { session.ui.folders.size == 2 }
            val folderA = session.ui.folders.single { it.id != folderB }.id
            targetFolderRef.set(folderA)
            session.confirm(folderA, FolderSpan.LAST_30_DAYS)
            waitUntil("folderA ON") { session.ui.folders.single { it.id == folderA }.mode == FolderMode.ON }

            val resRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-w2") }
                    .onSuccess { resRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue("wanted barrier entered", wantedEntered.await(10, TimeUnit.SECONDS))
            // folderB has already uploaded 1 photo (uploadedThisSync == 1). Now restart setup for all folders.
            assertEquals(1, server.photoIngestCalls.count { it.startsWith("$folderB:") })
            session.restartFirstSetup()
            waitUntil("restartFirstSetup applied") {
                session.ui.folders.all { it.mode == FolderMode.SETTING_UP }
            }
            // Reset queued counter after restartFirstSetup so only deliverStage's end-of-pass onQueued() is measured.
            queuedCount.set(0)
            wantedResume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals(FolderStageResult.CLEAN, resRef.get())
            assertEquals("revoked folderA remaining>0 must NOT leak moreWanted into onQueued()", 0, queuedCount.get())
            assertEquals(0, server.photoIngestCalls.count { it.startsWith("$folderA:") })
            assertEquals(0, session.ui.folders.single { it.id == folderA }.photoPendingWantedCount)
        }
    }

    @Test
    fun foldersSessionMidUploadPauseCommitsReceiptWhileOptOutAndOffOnRejectStaleCommit() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)
        val pic2 = makeSampleJpeg(orientation = 6)

        // Part 1: Mid-upload ownerStopped=true commits item 1 receipt, skips item 2 (0 reads/uploads),
        // sends fresh scan_paused=true on Step 8, and preserves pre-existing settleHoldUntilMs!
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FMidPause")
            val root = "primary:DCIM/MidPause"
            val provider = FakeSafPhotoProvider(temp.newFolder("mid-pause"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, oldMs + 1000L, flags = 0)

            val ownerStoppedFlag = AtomicBoolean(false)
            val queuedCount = AtomicInteger(0)
            val uploadEntered = CountDownLatch(1)
            val uploadResume = CountDownLatch(1)
            val holdUploadOnPass2 = AtomicBoolean(false)
            val failNextUpload503 = AtomicBoolean(true)

            val server = FakePhotoJournalServer("sha256:dev-mid-pause").apply {
                onPhotoUploadHook = { _, _ ->
                    if (failNextUpload503.compareAndSet(true, false)) {
                        HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    } else {
                        if (holdUploadOnPass2.compareAndSet(true, false)) {
                            uploadEntered.countDown()
                            assertTrue(uploadResume.await(10, TimeUnit.SECONDS))
                        }
                        null // proceed with normal 200 receipt ack
                    }
                }
            }

            val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
            val counters = PhotoIoCounters()
            val realEdge = AndroidPhotoEdge(saf, temp.newFolder("edge-mid-pause"), counters)
            val forceSettlingForPic1 = AtomicBoolean(true)
            val stageCalls = AtomicInteger(0)

            val edge = object : PhotoEdge by realEdge {
                override fun statPhoto(treeUri: String, documentId: String?, relPath: String): PhotoFileStat {
                    val res = realEdge.statPhoto(treeUri, documentId, relPath)
                    if (relPath == "pic1.jpg" && forceSettlingForPic1.get() && res is PhotoFileStat.Present) {
                        return res.copy(mtimeMs = tNow - 1_000L) // sets settleHoldUntilMs on pass 1 (fp-1 runs first in TreeMap)
                    }
                    return res
                }

                override fun stageOriginalForUpload(
                    treeUri: String,
                    documentId: String?,
                    relPath: String,
                    targetFile: File,
                    maxBytes: Long,
                    allowRemote: Boolean,
                ): PhotoEdgeResult<StagedOriginalResult> {
                    stageCalls.incrementAndGet()
                    return realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
                }
            }

            val clock = TestAndroidClock(tNow)
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { ownerStoppedFlag.get() },
                onQueued = { queuedCount.incrementAndGet() },
                onChanged = {},
                openLiveClient = { server },
                clock = clock,
                ledgerFile = File(temp.newFolder("ledger-mid-pause"), "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
                photoEdgeOverride = edge,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            // Pass 1: pendingWanted iterates [fp-1 (pic1, settling -> sets settleHoldUntilMs), fp-2 (pic2, 503 Hold -> RETRY)].
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-p1"))
            assertEquals(2, session.ui.folders.single().photoPendingWantedCount)

            // Pass 2: pic1 is settled and runs first (settledHoldCount == 0); flip ownerStopped=true while pic1 upload is on the wire.
            forceSettlingForPic1.set(false)
            holdUploadOnPass2.set(true)
            stageCalls.set(0)
            server.photoIngestCalls.clear()
            server.statusRequests.clear()

            val resRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-p2") }
                    .onSuccess { resRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue("pic1 upload entered", uploadEntered.await(10, TimeUnit.SECONDS))
            val itemsTakenBeforeUpload = session.ui.folders.single().itemsTakenIn
            ownerStoppedFlag.set(true)
            uploadResume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals(FolderStageResult.CLEAN, resRef.get())

            // Item 1 receipt committed; item 2 had 0 reads and 0 uploads; Step 8 sent fresh scan_paused=true!
            assertEquals(1, server.photoIngestCalls.size)
            assertEquals(1, stageCalls.get())
            val summary = session.ui.folders.single()
            assertEquals("item 1 receipt must increment itemsTakenIn by 1", itemsTakenBeforeUpload + 1L, summary.itemsTakenIn)
            assertEquals(1, summary.photoPendingWantedCount)
            assertTrue(
                "expected post-upload status with fresh scan_paused=true, got ${server.statusRequests}",
                server.statusRequests.any { it["folder_id"] == folderId && it["scan_paused"] == true },
            )

            // Prove pre-existing settleHoldUntilMs survived early loop break (not cleared by clearPhotoSettleHold!):
            // Unpause and runCheckBlocking: scanAll queues once (for pendingPhotoWalks), then drainPendingPhotoProbesBlocking's
            // queueWhenDone sees pendingWanted held by settleHoldUntilMs -> does NOT queue a second time (delta == 1).
            ownerStoppedFlag.set(false)
            queuedCount.set(0)
            assertTrue(session.runCheckBlocking { false })
            assertEquals("settleHoldUntilMs must still hold pendingWanted before deadline", 1, queuedCount.get())

            // Advancing clock past DEFAULT_PHOTO_SETTLE_MS releases the hold -> queueWhenDone DOES fire (delta == 2).
            clock.now += DEFAULT_PHOTO_SETTLE_MS + 1_000L
            queuedCount.set(0)
            assertTrue(session.runCheckBlocking { false })
            assertEquals("expired settleHoldUntilMs must allow queueing pendingWanted", 2, queuedCount.get())
        }

        // Part 2: Mid-upload opt-out (alone and off/on) -> item 2 has 0 reads/uploads, 0 state recreation/corruption, 0 itemsTakenIn.
        for (doReOptIn in listOf(false, true)) {
            val tag = if (doReOptIn) "offon" else "optout"
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FMidRev_$tag")
            val root = "primary:DCIM/MidRev_$tag"
            val provider = FakeSafPhotoProvider(temp.newFolder("mid-rev-$tag"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, oldMs + 1000L, flags = 0)

            val uploadEntered = CountDownLatch(1)
            val uploadResume = CountDownLatch(1)
            val holdOnce = AtomicBoolean(true)
            val server = FakePhotoJournalServer("sha256:dev-mid-rev-$tag").apply {
                onPhotoUploadHook = { _, _ ->
                    if (holdOnce.compareAndSet(true, false)) {
                        uploadEntered.countDown()
                        assertTrue(uploadResume.await(10, TimeUnit.SECONDS))
                    }
                    null
                }
            }
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
            val counters = PhotoIoCounters()
            val realEdge = AndroidPhotoEdge(saf, temp.newFolder("edge-mid-rev-$tag"), counters)
            val stageCalls = AtomicInteger(0)
            val edge = object : PhotoEdge by realEdge {
                override fun stageOriginalForUpload(
                    treeUri: String,
                    documentId: String?,
                    relPath: String,
                    targetFile: File,
                    maxBytes: Long,
                    allowRemote: Boolean,
                ): PhotoEdgeResult<StagedOriginalResult> {
                    stageCalls.incrementAndGet()
                    return realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
                }
            }

            val ledgerDir = temp.newFolder("ledger-mid-rev-$tag")
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(ledgerDir, "ledger.json"),
                safFolder = saf,
                photoCounters = counters,
                photoEdgeOverride = edge,
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init-$tag"))
            session.addFolder(tree)
            waitUntil("folder added ($tag)") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON ($tag)") { session.ui.folders.single().mode == FolderMode.ON }

            val resRef = AtomicReference<FolderStageResult?>()
            val errRef = AtomicReference<Throwable?>()
            val t = Thread {
                runCatching { session.deliverStage(server, { true }, "fp-rev-$tag") }
                    .onSuccess { resRef.set(it) }
                    .onFailure { errRef.set(it) }
            }
            t.start()
            assertTrue("upload barrier entered ($tag)", uploadEntered.await(10, TimeUnit.SECONDS))

            val stateFile = File(ledgerDir, "photos/$folderId.json")
            session.setPhotoPathOptedIn(folderId, false)
            waitUntil("opt-out applied ($tag)") { !session.ui.folders.single().photoPathOptedIn && !stateFile.exists() }
            if (doReOptIn) {
                session.optInFolderPhotos(folderId)
                waitUntil("re-opt-in applied ($tag)") {
                    val f = session.ui.folders.single()
                    f.photoPathOptedIn && f.hasHeldOutPhotoHistory && stateFile.isFile
                }
            }
            val statusBefore = server.statusRequests.size
            val itemsTakenBeforeUpload = session.ui.folders.single().itemsTakenIn

            uploadResume.countDown()
            t.join(10_000L)
            assertNull(errRef.get())
            assertEquals("deliverStage ($tag)", FolderStageResult.CLEAN, resRef.get())
            assertEquals("item 2 must not be staged/read ($tag)", 1, stageCalls.get())
            assertEquals("item 2 must not be uploaded ($tag)", 1, server.photoIngestCalls.size)
            assertEquals("stale receipt must not increment itemsTakenIn ($tag)", itemsTakenBeforeUpload, session.ui.folders.single().itemsTakenIn)
            assertEquals("zero post-revocation status calls ($tag)", statusBefore, server.statusRequests.size)
            if (doReOptIn) {
                val f = session.ui.folders.single()
                assertTrue(f.hasHeldOutPhotoHistory)
                assertEquals(0, f.photoPendingWantedCount)
                assertNull(f.collectionDeviceCid)
            } else {
                assertFalse("removed photo state must not be recreated", stateFile.exists())
                assertFalse(session.ui.folders.single().photoPathOptedIn)
            }
        }
    }

    @Test
    fun foldersSessionSkipsOnlyTheRefusedPhotoOnReoffer() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FRefusalTest")
            val root = "primary:DCIM/RefusalTest"
            val provider = FakeSafPhotoProvider(temp.newFolder("refusal-saf"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)

            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val server = FakePhotoJournalServer("sha256:dev-refusal").apply {
                onPhotoUploadHook = { fid, cid ->
                    if (cid != "fp-1") null else {
                        val ack = PixelReceiptAck(
                            collection = PhotoCollectionRef.Folder("sha256:dev-refusal", fid),
                            candidateId = cid, wantedRevision = "wrev-$fid-$cid",
                            rendition = RenditionIdentity(RenditionKind.PREVIEW),
                            clientClass = PixelReceiptClientClass.ATTENTION,
                        )
                        HttpResponse(400, emptyMap(), toJson(mapOf("pixel_receipt_ack" to ack.toJsonMap())).toByteArray())
                    }
                }
            }
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-refusal"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            assertEquals(listOf("$folderId:fp-1", "$folderId:fp-2"), server.photoIngestCalls.toList())
            assertEquals(0, session.ui.folders.single().photoPendingWantedCount)
            assertEquals(1L, session.ui.folders.single().photoStatus?.counts?.received)
            assertTrue(session.hasRefusedFolderPhoto())
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            assertEquals(2, server.photoIngestCalls.size)
            assertTrue(session.hasRefusedFolderPhoto())
            assertFalse(session.holdsBack())
        }
    }

    @Test
    fun foldersSessionPreservesReceiptRetryAndOlderJournalInlineFallback() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        // Part 1: Transient 503 on photo upload returns RETRY, keeps item leased, and delivers cleanly on retry.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FRetryTest")
            val root = "primary:DCIM/RetryTest"
            val provider = FakeSafPhotoProvider(temp.newFolder("retry-saf"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)

            val failOnce = AtomicBoolean(true)
            val server = FakePhotoJournalServer("sha256:dev-retry").apply {
                onPhotoUploadHook = { _, _ ->
                    if (failOnce.compareAndSet(true, false)) {
                        HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    } else {
                        null
                    }
                }
            }
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-retry"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-r1"))
            assertEquals(1, session.ui.folders.single().photoPendingWantedCount)
            val itemsTakenBeforePhotoRetry = session.ui.folders.single().itemsTakenIn
            assertNull(session.ui.folders.single().photoStatus?.counts?.received?.takeIf { it > 0L })

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-r2"))
            assertEquals(0, session.ui.folders.single().photoPendingWantedCount)
            assertEquals(itemsTakenBeforePhotoRetry + 1L, session.ui.folders.single().itemsTakenIn)
            assertEquals(1L, session.ui.folders.single().photoStatus?.counts?.received)
        }

        // Part 2: Older journal (["folder"] only) performs ZERO /folder/photos/* calls and delivers inline photo part.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FLegacyPeer")
            val root = "primary:DCIM/LegacyPeer"
            val provider = FakeSafPhotoProvider(temp.newFolder("legacy-saf"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/legacy.jpg", "legacy.jpg", "image/jpeg", pic1, oldMs, flags = 0)

            val server = FakePhotoJournalServer("sha256:dev-legacy", advertiseFolderPhotos = false)
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-legacy"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            assertEquals(false, session.ui.folderPhotosCapability)

            session.addFolder(tree)
            waitUntil("legacy folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("legacy folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-legacy"))
            assertEquals(
                "older journal must make zero /folder/photos/* calls, got ${server.photoRoutePaths}",
                0,
                server.photoRoutePaths.size,
            )
            assertEquals(0, server.photoIngestCalls.size)
            assertEquals(1, server.legacyFolderIngestBodies.size)
            val legacyBody = server.legacyFolderIngestBodies.single()
            assertTrue("expected source=folder in legacy ingest", Regex("\"source\"\\s*:\\s*\"folder\"").containsMatchIn(legacyBody))
            assertTrue("expected inline photo content part c_01.jpg in legacy ingest", legacyBody.contains("c_01.jpg"))
        }
    }

    @Test
    fun androidPhotoEdgePreview512RecordsFullReadsOnlyOnSuccessfulRead() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPreviewCount")
        val root = "primary:DCIM/PreviewCount"
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val provider = FakeSafPhotoProvider(temp.newFolder("preview-count"), root).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val pic = makeSampleJpeg(orientation = 1)
        provider.put("$root/resident.jpg", "resident.jpg", "image/jpeg", pic, oldMs, flags = 0)
        provider.put("$root/placeholder.jpg", "placeholder.jpg", "image/jpeg", ByteArray(1024), oldMs, flags = Document.FLAG_VIRTUAL_DOCUMENT)

        val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
        val counters = PhotoIoCounters()
        val edge = AndroidPhotoEdge(saf, temp.newFolder("preview-count-cache"), counters)

        val okRes = edge.preparePreview512(
            treeUri = tree.toString(),
            documentId = "$root/resident.jpg",
            relPath = "resident.jpg",
            maxEdge = PREVIEW_512_MAX_EDGE,
            maxBytes = PREVIEW_512_MAX_BYTES,
            allowRemote = false,
        )
        assertTrue("expected Ok preview, got $okRes", okRes is PhotoEdgeResult.Ok)
        assertEquals(1L, counters.snapshot().fullReads)
        assertEquals(1L, counters.snapshot().previewPreparations)

        val placeholderRes = edge.preparePreview512(
            treeUri = tree.toString(),
            documentId = "$root/placeholder.jpg",
            relPath = "placeholder.jpg",
            maxEdge = PREVIEW_512_MAX_EDGE,
            maxBytes = PREVIEW_512_MAX_BYTES,
            allowRemote = false,
        )
        assertEquals(PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting), placeholderRes)
        assertEquals("placeholder refusal must not increment fullReads", 1L, counters.snapshot().fullReads)
        assertEquals(1L, counters.snapshot().previewPreparations)
    }

    @Test
    fun foldersSessionMultiChunkPhotoProbeStopsOnOptOutAndContinuesZeroChangeAndSibling() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val treeA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FChunkA")
        val treeB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FChunkB")
        val rootA = "primary:DCIM/ChunkA"
        val rootB = "primary:DCIM/ChunkB"
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val provider = FakeSafPhotoProvider(
            dir = temp.newFolder("saf-chunks"),
            roots = linkedMapOf(rootA to "ChunkA", rootB to "ChunkB"),
        ).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = treeA.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val pic = makeSampleJpeg(orientation = 1)
        val server = FakePhotoJournalServer("sha256:dev-chunks")
        val saf = SafFolder(ContentResolver.wrap(provider)) { it == treeA || it == treeB }
        val counters = PhotoIoCounters()
        val realEdge = AndroidPhotoEdge(saf, temp.newFolder("edge-chunks"), counters)

        val probesA = AtomicInteger(0)
        val probesB = AtomicInteger(0)
        val chunk1EnteredA = CountDownLatch(1)
        val chunk1ResumeA = CountDownLatch(1)
        val armOptOutOnA = AtomicBoolean(false)

        val probeEdge = object : PhotoEdge by realEdge {
            override fun inspectMetadata(
                treeUri: String,
                documentId: String?,
                relPath: String,
                sidecarDocId: String?,
                sidecarRelPath: String?,
                sidecarState: SidecarPairingState,
                allowRemote: Boolean,
            ): PhotoEdgeMetadataResult {
                if (treeUri == treeA.toString()) {
                    val n = probesA.incrementAndGet()
                    if (n == 1 && armOptOutOnA.compareAndSet(true, false)) {
                        chunk1EnteredA.countDown()
                        assertTrue(chunk1ResumeA.await(10, TimeUnit.SECONDS))
                    }
                    return realEdge.inspectMetadata(treeUri, documentId, relPath, sidecarDocId, sidecarRelPath, sidecarState, allowRemote)
                }
                val nB = probesB.incrementAndGet()
                // First 64 items (entire chunk 1) of folderB return Unavailable, so chunk 1 finds no photo while the walk
                // is STILL active; chunk 2 (6 items) must still run and extract all 6!
                return if (nB <= 64) {
                    PhotoEdgeMetadataResult.Unavailable
                } else {
                    realEdge.inspectMetadata(treeUri, documentId, relPath, sidecarDocId, sidecarRelPath, sidecarState, allowRemote)
                }
            }
        }

        val ledgerDir = temp.newFolder("ledger-chunks")
        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = { server },
            clock = TestAndroidClock(tNow),
            ledgerFile = File(ledgerDir, "ledger.json"),
            safFolder = saf,
            photoCounters = counters,
            photoEdgeOverride = probeEdge,
        )
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))

        // Confirm both folders while empty so initial confirm triggers zero background probes.
        session.addFolder(treeA)
        waitUntil("folderA added") { session.ui.folders.size == 1 }
        val folderA = session.ui.folders.single().id
        session.confirm(folderA, FolderSpan.LAST_30_DAYS)
        waitUntil("folderA ON") { session.ui.folders.single { it.id == folderA }.mode == FolderMode.ON }

        session.addFolder(treeB)
        waitUntil("folderB added") { session.ui.folders.size == 2 }
        val folderB = session.ui.folders.single { it.id != folderA }.id
        session.confirm(folderB, FolderSpan.LAST_30_DAYS)
        waitUntil("folderB ON") { session.ui.folders.single { it.id == folderB }.mode == FolderMode.ON }

        // Populate 70 photos (> 64 chunk size) in BOTH folders, then run runCheckBlocking (suppresses async probes).
        for (i in 1..70) {
            val name = "img_${i.toString().padStart(3, '0')}.jpg"
            provider.put("$rootA/$name", name, "image/jpeg", pic, oldMs - i * 1000L, flags = 0, parentRootId = rootA)
            provider.put("$rootB/$name", name, "image/jpeg", pic, oldMs - i * 1000L, flags = 0, parentRootId = rootB)
        }
        probesA.set(0)
        probesB.set(0)
        armOptOutOnA.set(true)

        val checkOk = AtomicReference<Boolean?>()
        val checkErr = AtomicReference<Throwable?>()
        val t = Thread {
            runCatching { session.runCheckBlocking { false } }
                .onSuccess { checkOk.set(it) }
                .onFailure { checkErr.set(it) }
        }
        t.start()

        assertTrue("expected chunk 1 probe of folderA to enter", chunk1EnteredA.await(10, TimeUnit.SECONDS))
        val stateFileA = File(ledgerDir, "photos/$folderA.json")
        session.setPhotoPathOptedIn(folderA, false)
        waitUntil("opt-out applied during chunk 1") {
            !session.ui.folders.single { it.id == folderA }.photoPathOptedIn && !stateFileA.exists()
        }
        chunk1ResumeA.countDown()
        t.join(20_000L)
        assertNull(checkErr.get())
        assertEquals(true, checkOk.get())

        assertEquals("opted-out folderA must stop after chunk 1 (0 chunk-2 probes)", 64, probesA.get())
        assertFalse("opted-out folderA photo state must not be recreated", stateFileA.exists())
        assertEquals("sibling folderB must complete BOTH chunks although chunk 1 found no photo", 70, probesB.get())
        waitUntil("folderB scanned count updated to 6 chunk-2 items") {
            session.ui.folders.single { it.id == folderB }.photoScannedCount == 6L
        }
    }

    @Test
    fun foldersSessionAutomaticInitialRangePreservesHFirstHandlesRetryAndPriorJournal() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        // Scenario A: H-first race on new journal (15.10.0) -> late automatic initial_range="none" preserves H's confirmed "30d"!
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FHFirstNew")
            val root = "primary:DCIM/HFirstNew"
            val provider = FakeSafPhotoProvider(temp.newFolder("hfirst-new"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)

            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-hfirst-new",
                enforceRangeLifecycle = true,
                supportsInitialRange = true,
            )
            server.onScanFinishHook = { fid ->
                // Simulate H dashboard confirming 30d at T=1000 right after scan/finish and before Android's configure.
                server.simulateDashboardConfirmRange(fid, "30d", atMs = 1_000L)
            }
            server.serverNowMs = 5_000L

            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-hfirst-new"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-hfirst"))
            assertEquals(1, server.configureRequests.size)
            val cfgReq = server.configureRequests.single()
            assertEquals("none", cfgReq["initial_range"])
            assertFalse(cfgReq.containsKey("range"))
            assertFalse(cfgReq.containsKey("widen_range"))
            assertEquals("H-confirmed 30d must survive late automatic initial_range=none", "30d", server.chosenRanges[folderId])
            assertEquals("H-confirmed chosen_at must not be re-anchored", 1_000L, server.chosenAtMs[folderId])
            assertEquals(true, session.ui.folders.single().photoStatus?.historyEstimates?.get("30d")?.covered)

            // Quiet follow-up sends zero redundant configure requests.
            server.configureRequests.clear()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-quiet"))
            assertEquals(0, server.configureRequests.size)
        }

        // Scenario B: Lost reply & retry on new journal (15.10.0) + explicit widen_range preserved.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FLostReply")
            val root = "primary:DCIM/LostReply"
            val provider = FakeSafPhotoProvider(temp.newFolder("lost-reply"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)

            val dropFirstReplyAfterCommit = AtomicBoolean(true)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-lost-reply",
                enforceRangeLifecycle = true,
                supportsInitialRange = true,
            )
            server.serverNowMs = 2_000L
            server.onConfigureAfterCommitHook = { _ ->
                if (dropFirstReplyAfterCommit.compareAndSet(true, false)) {
                    HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                } else {
                    null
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
                openLiveClient = { server },
                clock = clock,
                ledgerFile = File(temp.newFolder("ledger-lost-reply"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

            // First configure commits initial_range="none" at T1=2000, then reply is lost -> RETRY.
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-drop"))
            assertEquals("none", server.chosenRanges[folderId])
            assertEquals(2_000L, server.chosenAtMs[folderId])

            // Advance client clock past backoff and server clock to T2=9000 -> retry sends initial_range="none" again;
            // server preserves T1=2000 (no re-anchoring), returns 200 OK -> CLEAN.
            clock.now += 20_000L
            server.serverNowMs = 9_000L
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-retry-ok"))
            assertEquals(2, server.configureRequests.size)
            assertTrue(server.configureRequests.all { it["initial_range"] == "none" && !it.containsKey("range") })
            assertEquals("none", server.chosenRanges[folderId])
            assertEquals("retry must not re-anchor chosen_at", 2_000L, server.chosenAtMs[folderId])

            // Explicit Android widen_range submission still works cleanly after automatic bootstrap.
            server.configureRequests.clear()
            session.unlockPhotoHistory(folderId, RangeSpec.all())
            waitUntil("unlockPhotoHistory queued") { session.ui.folders.single().photoHistoryOptedIn }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-widen"))
            assertEquals(1, server.configureRequests.size)
            val widenReq = server.configureRequests.single()
            assertEquals("all", widenReq["widen_range"])
            assertFalse(widenReq.containsKey("initial_range"))
            assertFalse(widenReq.containsKey("range"))
            assertEquals("all", server.chosenRanges[folderId])
            assertEquals(1, server.photoIngestCalls.size)
        }

        // Scenario C: Prior journal (pre-initial_range, 15.9.0 semantics) — BOTH H-first preservation AND unchosen fail-closed + explicit unlock.
        run {
            val treeH = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPriorHFirst")
            val treeU = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPriorUnchosen")
            val rootH = "primary:DCIM/PriorHFirst"
            val rootU = "primary:DCIM/PriorUnchosen"
            val provider = FakeSafPhotoProvider(
                dir = temp.newFolder("prior-journal"),
                roots = linkedMapOf(rootH to "PriorHFirst", rootU to "PriorUnchosen"),
            ).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = treeH.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$rootH/h1.jpg", "h1.jpg", "image/jpeg", pic1, oldMs, flags = 0, parentRootId = rootH)
            provider.put("$rootU/u1.jpg", "u1.jpg", "image/jpeg", pic1, oldMs + 1000L, flags = 0, parentRootId = rootU)

            val hFolderRef = AtomicReference<String?>(null)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-prior",
                enforceRangeLifecycle = true,
                supportsInitialRange = false, // prior journal ignores unknown initial_range!
            )
            server.onScanFinishHook = { fid ->
                if (fid == hFolderRef.get()) {
                    server.simulateDashboardConfirmRange(fid, "30d", atMs = 3_000L)
                }
            }

            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-prior"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == treeH || it == treeU },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
            session.addFolder(treeH)
            waitUntil("folderH added") { session.ui.folders.size == 1 }
            val folderH = session.ui.folders.single().id
            hFolderRef.set(folderH)
            session.confirm(folderH, FolderSpan.LAST_30_DAYS)
            waitUntil("folderH ON") { session.ui.folders.single { it.id == folderH }.mode == FolderMode.ON }

            session.addFolder(treeU)
            waitUntil("folderU added") { session.ui.folders.size == 2 }
            val folderU = session.ui.folders.single { it.id != folderH }.id
            session.confirm(folderU, FolderSpan.LAST_30_DAYS)
            waitUntil("folderU ON") { session.ui.folders.single { it.id == folderU }.mode == FolderMode.ON }

            // Pass 1 against prior journal:
            // - folderH (H confirmed 30d): unknown initial_range ignored -> 30d preserved, photo delivers!
            // - folderU (unchosen): unknown initial_range ignored -> stays unchosen (substate="choose"), 0 uploads!
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-prior-1"))
            assertEquals("30d", server.chosenRanges[folderH])
            assertEquals(3_000L, server.chosenAtMs[folderH])
            assertEquals(1, server.photoIngestCalls.count { it.startsWith("$folderH:") })
            assertNull("unchosen folder on prior journal must stay unchosen (no range=none fallback)", server.chosenRanges[folderU])
            assertEquals(0, server.photoIngestCalls.count { it.startsWith("$folderU:") })
            val summaryU = session.ui.folders.single { it.id == folderU }
            assertEquals(PhotoCollectionState.SETTING_UP, summaryU.photoStatus?.state)
            assertEquals("choose", summaryU.photoStatus?.substate)

            // Pass 2 quiet tick: Android fails closed without falling back to unconditional range="none" or retrying configure.
            server.configureRequests.clear()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-prior-quiet"))
            assertEquals(0, server.configureRequests.size)
            assertNull(server.chosenRanges[folderU])
            assertEquals(0, server.photoIngestCalls.count { it.startsWith("$folderU:") })

            // Explicit Android unlockPhotoHistory on the unchosen prior journal sends explicit "range":"30d" (NOT widen_range) and delivers!
            session.unlockPhotoHistory(folderU, RangeSpec.days30())
            waitUntil("folderU explicit unlock queued") { session.ui.folders.single { it.id == folderU }.photoHistoryOptedIn }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-prior-unlock"))
            val unlockCfgs = server.configureRequests.filter { it["folder_id"] == folderU }
            assertEquals(1, unlockCfgs.size)
            assertEquals("30d", unlockCfgs[0]["range"])
            assertFalse(unlockCfgs[0].containsKey("initial_range"))
            assertFalse(unlockCfgs[0].containsKey("widen_range"))
            assertEquals("30d", server.chosenRanges[folderU])
            assertEquals(1, server.photoIngestCalls.count { it.startsWith("$folderU:") })
        }
    }

    @Test
    fun foldersSessionPreservesSourcesPauseOriginalsInterpretationFacetAcrossBothJournalsAndLostReplyRetry() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        // 1. Sources-first race on BOTH 15.10.0 (supportsInitialRange=true) and 15.9.0 (supportsInitialRange=false):
        //    scan/finish returns unchosen status, THEN Sources sets chosen_range=30d, paused=true,
        //    keep_originals=true, interpretation=MIXED, facet="personal" before delayed automatic configure arrives.
        for (supportsInitialRange in listOf(true, false)) {
            val tag = if (supportsInitialRange) "v1510" else "v1509"
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FSourcesFirst$tag")
            val root = "primary:DCIM/SourcesFirst$tag"
            val provider = FakeSafPhotoProvider(temp.newFolder("sources-first-$tag"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)

            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-sources-$tag",
                enforceRangeLifecycle = true,
                supportsInitialRange = supportsInitialRange,
            )
            server.serverNowMs = 5_000L
            server.onAfterScanFinishResponseHook = { fid ->
                server.simulateSourcesSettings(
                    folderId = fid,
                    rangeKey = "30d",
                    chosenAtMs = 1_000L,
                    paused = true,
                    keepOriginals = true,
                    interpretation = FolderInterpretation.MIXED,
                    facet = "personal",
                )
            }

            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-sources-$tag"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init-$tag"))
            session.addFolder(tree)
            waitUntil("folder added $tag") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON $tag") { session.ui.folders.single().mode == FolderMode.ON }

            val writesBeforeConfigure = AtomicInteger(0)
            server.onBeforeConfigureHook = { fid ->
                writesBeforeConfigure.set(server.collectionSnapshot(fid)!!.stateWrites)
            }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-sync-$tag"))
            assertEquals(1, server.configureRawBodies.size)
            val rawCfg = parseJson(server.configureRawBodies.single()) as Map<*, *>
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
                rawCfg,
            )
            val snap = server.collectionSnapshot(folderId)!!
            assertEquals("30d", snap.chosenRange)
            assertEquals(1_000L, snap.chosenAtMs)
            assertEquals(true, snap.paused)
            assertEquals(true, snap.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, snap.interpretation)
            assertEquals("personal", snap.facet)
            assertEquals(
                "automatic configure must perform zero state writes when Sources already configured ($tag)",
                writesBeforeConfigure.get(),
                snap.stateWrites,
            )
            assertEquals("zero historical uploads while paused ($tag)", 0, server.photoIngestCalls.size)
            val summary = session.ui.folders.single()
            assertEquals(PhotoCollectionState.PAUSED, summary.photoStatus?.state)
            assertEquals(true, summary.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, summary.photoInterpretation)

            // Quiet follow-up ticks while paused in Sources produce zero configure calls, zero POST /status churn, zero uploads.
            server.configureRequests.clear()
            server.statusRequests.clear()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-quiet-$tag"))
            assertEquals(0, server.configureRequests.size)
            assertEquals("no POST /status churn while paused in Sources ($tag)", 0, server.statusRequests.size)
            assertEquals(writesBeforeConfigure.get(), server.collectionSnapshot(folderId)!!.stateWrites)
            assertEquals(0, server.photoIngestCalls.size)
        }

        // 2. Prior 15.9.0 paused-before-choose (status.state=SETTING_UP/choose while paused=true):
        //    repeated ticks must NOT churn POST /status!
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPausedChoose")
            val root = "primary:DCIM/PausedChoose"
            val provider = FakeSafPhotoProvider(temp.newFolder("paused-choose"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-paused-choose",
                enforceRangeLifecycle = true,
                supportsInitialRange = false,
            )
            server.onAfterScanFinishResponseHook = { fid ->
                server.simulateSourcesSettings(folderId = fid, paused = true)
            }
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-paused-choose"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pc-init"))
            session.addFolder(tree)
            waitUntil("folder added pc") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON pc") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pc-1"))
            assertEquals(PhotoCollectionState.SETTING_UP, session.ui.folders.single().photoStatus?.state)
            assertEquals("choose", session.ui.folders.single().photoStatus?.substate)
            assertEquals(true, server.collectionSnapshot(folderId)!!.paused)
            assertEquals(0, server.statusRequests.size)
            val writesAfterFirst = server.collectionSnapshot(folderId)!!.stateWrites
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pc-2"))
            assertEquals(0, server.statusRequests.size)
            assertEquals(writesAfterFirst, server.collectionSnapshot(folderId)!!.stateWrites)
        }

        // 3. Lost-reply retry on 15.10.0 where Sources pauses, enables originals, flips interpretation & facet before retry.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FLostReplySettings")
            val root = "primary:DCIM/LostReplySettings"
            val provider = FakeSafPhotoProvider(temp.newFolder("lost-reply-settings"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val dropped = AtomicBoolean(true)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-lost-settings",
                enforceRangeLifecycle = true,
                supportsInitialRange = true,
            )
            server.serverNowMs = 2_000L
            server.onConfigureAfterCommitHook = { _ ->
                if (dropped.compareAndSet(true, false)) {
                    HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                } else {
                    null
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
                openLiveClient = { server },
                clock = clock,
                ledgerFile = File(temp.newFolder("ledger-lost-settings"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lr-init"))
            session.addFolder(tree)
            waitUntil("folder added lr") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON lr") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-lr-drop"))
            assertEquals("none", server.collectionSnapshot(folderId)!!.chosenRange)
            assertEquals(2_000L, server.collectionSnapshot(folderId)!!.chosenAtMs)

            // Before retry arrives at T2=9000, Sources sets paused=true, keep_originals=true, interpretation=MIXED, facet=personal.
            server.simulateSourcesSettings(
                folderId = folderId,
                paused = true,
                keepOriginals = true,
                interpretation = FolderInterpretation.MIXED,
                facet = "personal",
            )
            clock.now += 20_000L
            server.serverNowMs = 9_000L
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lr-retry"))
            assertEquals(2, server.configureRawBodies.size)
            assertTrue(
                server.configureRawBodies.all {
                    parseJson(it) == linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none")
                },
            )
            val snap = server.collectionSnapshot(folderId)!!
            assertEquals("none", snap.chosenRange)
            assertEquals(2_000L, snap.chosenAtMs)
            assertEquals(true, snap.paused)
            assertEquals(true, snap.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, snap.interpretation)
            assertEquals("personal", snap.facet)
            assertEquals(0, server.photoIngestCalls.size)
        }
    }

    @Test
    fun foldersSessionNondefaultSetupRepeatScansSingleEditsAppPauseAndTurnOffTombstone() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        // Part A + C + D on 15.10.0: nondefault setup, restart survival, repeat full scans, single edits, app pause, Sources turn-off & re-enable.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FFullLifecycle")
            val root = "primary:DCIM/FullLifecycle"
            val provider = FakeSafPhotoProvider(temp.newFolder("full-lifecycle"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val ledgerFile = File(temp.newFolder("ledger-full-lifecycle"), "ledger.json")
            val appPaused = AtomicBoolean(false)
            val clock = TestAndroidClock(tNow)
            val counters = PhotoIoCounters()
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-full",
                enforceRangeLifecycle = true,
                supportsInitialRange = true,
            )

            fun makeSession() = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { appPaused.get() },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = clock,
                ledgerFile = ledgerFile,
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
                photoCounters = counters,
            )

            var session = makeSession()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-full-init"))
            session.addFolder(tree)
            waitUntil("folder added full") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.setPhotoKeepOriginals(folderId, true)
            session.setPhotoInterpretation(folderId, FolderInterpretation.MIXED)
            session.setFacet(folderId, FacetOption("work", "Work"))
            waitUntil("nondefault setup choices persisted") {
                val f = session.ui.folders.single()
                f.keepOriginals && f.photoInterpretation == FolderInterpretation.MIXED && f.facet?.name == "work"
            }
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON full") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-full-1"))
            val firstStart = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
            assertEquals(true, firstStart["activate"])
            assertEquals("mixed", firstStart["interpretation"])
            assertEquals(true, firstStart["keep_originals"])
            assertEquals("work", firstStart["facet"])
            val firstCfg = parseJson(server.configureRawBodies.single()) as Map<*, *>
            assertEquals(
                linkedMapOf<String, Any?>(
                    "folder_id" to folderId,
                    "initial_range" to "none",
                ),
                firstCfg,
            )
            // Every setup field appears at most once across scan/start + configure.
            for (field in listOf("display_name", "interpretation", "keep_originals", "facet", "paused")) {
                val count = (if (firstStart.containsKey(field)) 1 else 0) + (if (firstCfg.containsKey(field)) 1 else 0)
                assertTrue("setup field $field must be sent at most once across scan/start+configure (got $count)", count <= 1)
            }
            val snapAfterSetup = server.collectionSnapshot(folderId)!!
            assertEquals("none", snapAfterSetup.chosenRange)
            assertEquals(true, snapAfterSetup.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, snapAfterSetup.interpretation)
            assertEquals("work", snapAfterSetup.facet)
            assertEquals(false, snapAfterSetup.paused)

            // Process restart after Sources edits (including conflicting facet="personal" vs local facet="work") preserves all Sources settings.
            server.simulateSourcesSettings(
                folderId = folderId,
                rangeKey = "30d",
                chosenAtMs = 4_000L,
                paused = true,
                keepOriginals = true,
                interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
                facet = "personal",
            )
            server.configureRawBodies.clear()
            server.scanStartRawBodies.clear()
            session = makeSession()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-full-restart"))
            assertEquals(0, server.configureRawBodies.size)
            assertEquals(0, server.photoIngestCalls.size)
            val snapAfterRestart = server.collectionSnapshot(folderId)!!
            assertEquals("30d", snapAfterRestart.chosenRange)
            assertEquals(true, snapAfterRestart.paused)
            assertEquals(true, snapAfterRestart.keepOriginals)
            assertEquals(FolderInterpretation.PERSONAL_PHOTO_COLLECTION, snapAfterRestart.interpretation)
            assertEquals("personal", snapAfterRestart.facet)

            // Repeat full scan (scanOlderPhotos + 409 photos_scan_restart) on 15.10.0:
            // sends activate=false, omits keep_originals & facet, emits zero configure, preserves all Sources settings.
            server.scanStartRawBodies.clear()
            server.configureRawBodies.clear()
            session.scanOlderPhotos(folderId)
            waitUntil("scanOlderPhotos queued") { session.ui.folders.single().photoScanning }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-full-rescan1"))
            assertEquals(1, server.scanStartRawBodies.size)
            val rescan1 = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
            assertEquals(false, rescan1["activate"])
            assertFalse(rescan1.containsKey("keep_originals"))
            assertFalse(rescan1.containsKey("facet"))
            assertEquals(0, server.configureRawBodies.size)
            val snapAfterRescan1 = server.collectionSnapshot(folderId)!!
            assertEquals(true, snapAfterRescan1.keepOriginals)
            assertEquals(true, snapAfterRescan1.paused)
            assertEquals("personal", snapAfterRescan1.facet)

            // Force 409 photos_scan_restart on /wanted -> triggers restart full scan on next pass with activate=false!
            val restartOnce = AtomicBoolean(true)
            server.scanStartRawBodies.clear()
            server.configureRawBodies.clear()
            server.onWantedResponseOverride = { _ ->
                if (restartOnce.compareAndSet(true, false)) {
                    HttpResponse(409, emptyMap(), toJson(mapOf("reason_code" to "photos_scan_restart")).toByteArray(Charsets.UTF_8))
                } else {
                    null
                }
            }
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-full-409"))
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-full-after409"))
            assertEquals(1, server.scanStartRawBodies.size)
            val rescan2 = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
            assertEquals(false, rescan2["activate"])
            assertFalse(rescan2.containsKey("keep_originals"))
            assertFalse(rescan2.containsKey("facet"))
            assertEquals(0, server.configureRawBodies.size)
            assertEquals(true, server.collectionSnapshot(folderId)!!.keepOriginals)
            assertEquals(true, server.collectionSnapshot(folderId)!!.paused)
            assertEquals("personal", server.collectionSnapshot(folderId)!!.facet)

            // Single-setting explicit Android edits against conflicting Sources settings:
            // (a) keep_originals=false only -> paused=true, interpretation=PERSONAL, facet=personal survive!
            server.configureRawBodies.clear()
            session.setPhotoKeepOriginals(folderId, false)
            waitUntil("keepOriginals=false applied locally") { !session.ui.folders.single().keepOriginals }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-edit-keep"))
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "keep_originals" to false),
                parseJson(server.configureRawBodies.single()),
            )
            assertEquals(false, server.collectionSnapshot(folderId)!!.keepOriginals)
            assertEquals(true, server.collectionSnapshot(folderId)!!.paused)
            assertEquals(FolderInterpretation.PERSONAL_PHOTO_COLLECTION, server.collectionSnapshot(folderId)!!.interpretation)
            assertEquals("personal", server.collectionSnapshot(folderId)!!.facet)

            // (b) interpretation=MIXED only while Sources holds keep_originals=true, paused=true, facet=personal.
            server.simulateSourcesSettings(folderId = folderId, keepOriginals = true)
            server.configureRawBodies.clear()
            session.setPhotoInterpretation(folderId, FolderInterpretation.MIXED)
            waitUntil("interpretation=MIXED applied locally") {
                session.ui.folders.single().photoInterpretation == FolderInterpretation.MIXED
            }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-edit-interp"))
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "interpretation" to "mixed"),
                parseJson(server.configureRawBodies.single()),
            )
            assertEquals(FolderInterpretation.MIXED, server.collectionSnapshot(folderId)!!.interpretation)
            assertEquals(true, server.collectionSnapshot(folderId)!!.keepOriginals)
            assertEquals(true, server.collectionSnapshot(folderId)!!.paused)
            assertEquals("personal", server.collectionSnapshot(folderId)!!.facet)

            // (c) pauseFolder then resumeFolder WHILE ownerStopped=true (appPaused=true):
            //     resume sends paused=false (NEVER true!), preserves keep_originals/interpretation/facet, and uploads 0 until ownerStopped clears!
            server.simulateSourcesSettings(folderId = folderId, paused = false)
            server.configureRawBodies.clear()
            session.pause(folderId)
            waitUntil("folder paused") { session.ui.folders.single().mode == FolderMode.PAUSED }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-edit-pause"))
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to true),
                parseJson(server.configureRawBodies.single()),
            )
            assertEquals(true, server.collectionSnapshot(folderId)!!.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, server.collectionSnapshot(folderId)!!.interpretation)
            assertEquals("personal", server.collectionSnapshot(folderId)!!.facet)

            appPaused.set(true)
            server.configureRawBodies.clear()
            session.resume(folderId)
            waitUntil("folder resumed locally") { session.ui.folders.single().mode == FolderMode.ON }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-edit-resume-apppaused"))
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to false),
                parseJson(server.configureRawBodies.single()),
            )
            assertEquals(false, server.collectionSnapshot(folderId)!!.paused)
            assertEquals(true, server.collectionSnapshot(folderId)!!.keepOriginals)
            assertEquals("ownerStopped=true must still block pixel uploads", 0, server.photoIngestCalls.size)

            // Unpausing app delivers the photo cleanly!
            appPaused.set(false)
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-app-unpaused"))
            assertEquals(1, server.photoIngestCalls.size)

            // (d) setFacet("work") only while Sources holds keep_originals=true, paused=true, interpretation=MIXED.
            server.simulateSourcesSettings(folderId = folderId, paused = true)
            server.configureRawBodies.clear()
            session.setFacet(folderId, FacetOption("work", "Work"))
            waitUntil("facet set") { session.ui.folders.single().facet?.name == "work" }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-edit-facet"))
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "facet" to "work"),
                parseJson(server.configureRawBodies.single()),
            )
            assertEquals("work", server.collectionSnapshot(folderId)!!.facet)
            assertEquals(true, server.collectionSnapshot(folderId)!!.paused)
            assertEquals(true, server.collectionSnapshot(folderId)!!.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, server.collectionSnapshot(folderId)!!.interpretation)

            // (e) unlockPhotoHistory(all): sends activate=false on scan/start and strictly widen_range="all" on configure;
            //     preserves keep_originals=true, interpretation=MIXED, facet="work" while explicit widen unpauses on 15.10.0.
            server.scanStartRawBodies.clear()
            server.configureRawBodies.clear()
            session.unlockPhotoHistory(folderId, RangeSpec.all())
            waitUntil("unlock queued") { session.ui.folders.single().photoHistoryOptedIn }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-edit-unlock"))
            val unlockStart = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
            assertEquals(false, unlockStart["activate"])
            assertFalse(unlockStart.containsKey("keep_originals"))
            assertFalse(unlockStart.containsKey("facet"))
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "widen_range" to "all"),
                parseJson(server.configureRawBodies.single()),
            )
            val snapAfterUnlock = server.collectionSnapshot(folderId)!!
            assertEquals("all", snapAfterUnlock.chosenRange)
            assertEquals(false, snapAfterUnlock.paused)
            assertEquals(true, snapAfterUnlock.keepOriginals)
            assertEquals(FolderInterpretation.MIXED, snapAfterUnlock.interpretation)
            assertEquals("work", snapAfterUnlock.facet)

            // (f) Cached-lease suppression: lease a new photo while unpaused, Sources pauses before upload -> 0 uploads while paused,
            //     then Sources unpauses -> delivers cleanly!
            val pic2 = makeSampleJpeg(orientation = 6)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, oldMs + 5_000L, flags = 0)
            val pauseAfterLease = AtomicBoolean(true)
            val failUploadOnce = AtomicBoolean(true)
            server.onPhotoUploadHook = { fid, _ ->
                if (failUploadOnce.compareAndSet(true, false)) {
                    // Transient 503 leaves pic2 leased in pendingWanted, then Sources pauses collection before next pass!
                    if (pauseAfterLease.compareAndSet(true, false)) {
                        server.simulateSourcesSettings(folderId = fid, paused = true)
                    }
                    HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                } else {
                    null
                }
            }
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-lease-hold"))
            val uploadsBeforePausedTick = server.photoIngestCalls.size
            val opensBeforePausedTick = provider.openCount.get()
            val fullReadsBeforePausedTick = counters.fullReads.get()
            val origPrepsBeforePausedTick = counters.originalPreparations.get()
            val prevPrepsBeforePausedTick = counters.previewPreparations.get()
            assertEquals(1, session.ui.folders.single().photoPendingWantedCount)
            clock.now += 20_000L
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lease-paused"))
            assertEquals("retained lease must not upload while paused in Sources", uploadsBeforePausedTick, server.photoIngestCalls.size)
            assertEquals("retained lease must not open/read photo while paused in Sources", opensBeforePausedTick, provider.openCount.get())
            assertEquals("retained lease must not full-read while paused in Sources", fullReadsBeforePausedTick, counters.fullReads.get())
            assertEquals("retained lease must not prepare original while paused in Sources", origPrepsBeforePausedTick, counters.originalPreparations.get())
            assertEquals("retained lease must not prepare preview while paused in Sources", prevPrepsBeforePausedTick, counters.previewPreparations.get())
            assertEquals("retained lease must stay queued for resume", 1, session.ui.folders.single().photoPendingWantedCount)
            server.simulateSourcesSettings(folderId = folderId, paused = false)
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lease-resumed"))
            assertEquals(uploadsBeforePausedTick + 1, server.photoIngestCalls.size)
            assertEquals(0, session.ui.folders.single().photoPendingWantedCount)

            // Part D: Sources Turn off tombstone racing routine full rescan/retry, followed by normal explicit Android re-enable!
            val uploadsBeforeOff = server.photoIngestCalls.size
            server.simulateSourcesTurnOff(folderId)
            assertTrue(folderId in server.turnedOffFolders)

            // Routine rescan via scanOlderPhotos sends activate=false -> 400 -> tombstone intact, 0 pixels!
            server.scanStartRawBodies.clear()
            session.scanOlderPhotos(folderId)
            waitUntil("scanOlder queued off") { session.ui.folders.single().photoScanning }
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-off-rescan"))
            assertEquals(1, server.scanStartRawBodies.size)
            assertEquals(false, (parseJson(server.scanStartRawBodies.single()) as Map<*, *>)["activate"])
            assertTrue("routine rescan must leave journal turned_off tombstone intact", folderId in server.turnedOffFolders)
            assertEquals(uploadsBeforeOff, server.photoIngestCalls.size)

            // Normal explicit re-enable Path 1: turnOff -> turnOn -> confirm clears backoff, sends activate=true,
            // removes tombstone, initializes initial_range="none", and resumes cleanly!
            server.scanStartRawBodies.clear()
            server.configureRawBodies.clear()
            session.turnOff(folderId)
            waitUntil("folder OFF locally") { session.ui.folders.single().mode == FolderMode.OFF }
            session.turnOn(folderId)
            waitUntil("folder SETTING_UP locally") { session.ui.folders.single().mode == FolderMode.SETTING_UP }
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON after re-enable") { session.ui.folders.single().mode == FolderMode.ON }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-reenable-1"))
            assertEquals(true, (parseJson(server.scanStartRawBodies.single()) as Map<*, *>)["activate"])
            assertFalse("explicit re-enable must clear tombstone", folderId in server.turnedOffFolders)
            assertEquals(
                linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
                parseJson(server.configureRawBodies.single()),
            )
            assertEquals("none", server.collectionSnapshot(folderId)!!.chosenRange)
            assertEquals(PhotoCollectionState.ON, session.ui.folders.single().photoStatus?.state)

            // Normal explicit re-enable Path 2: Sources turns off again -> routine scan_restart retry leaves tombstone ->
            // setKinds(photos=false) -> setKinds(photos=true) sends activate=true and resumes!
            server.simulateSourcesTurnOff(folderId)
            assertTrue(folderId in server.turnedOffFolders)
            val restartOff = AtomicBoolean(true)
            server.onWantedResponseOverride = { _ ->
                if (restartOff.compareAndSet(true, false)) {
                    HttpResponse(409, emptyMap(), toJson(mapOf("reason_code" to "photos_scan_restart")).toByteArray(Charsets.UTF_8))
                } else {
                    null
                }
            }
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-off-409"))
            server.scanStartRawBodies.clear()
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-off-409-retry"))
            assertEquals(false, (parseJson(server.scanStartRawBodies.single()) as Map<*, *>)["activate"])
            assertTrue("restarted full scan must leave tombstone intact", folderId in server.turnedOffFolders)

            server.scanStartRawBodies.clear()
            server.configureRawBodies.clear()
            session.setKinds(folderId, FolderKinds(photos = false))
            waitUntil("photos kind off") { !session.ui.folders.single().kinds.photos }
            session.setKinds(folderId, FolderKinds(photos = true))
            waitUntil("photos kind on") { session.ui.folders.single().kinds.photos }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-reenable-2"))
            assertEquals(true, (parseJson(server.scanStartRawBodies.single()) as Map<*, *>)["activate"])
            assertFalse("setKinds re-enable must clear tombstone", folderId in server.turnedOffFolders)
            assertEquals("none", server.collectionSnapshot(folderId)!!.chosenRange)

            // Lost-reply one-shot activation proof: explicit re-enable sends activate=true, journal accepts and clears
            // tombstone, reply drops (503), THEN Sources turns off AGAIN before Android retries ->
            // retry MUST send activate=false so the new tombstone survives and zero pixels upload!
            server.simulateSourcesTurnOff(folderId)
            assertTrue(folderId in server.turnedOffFolders)
            val dropScanStartReply = AtomicBoolean(true)
            server.onScanStartAfterCommitHook = { fid ->
                if (dropScanStartReply.compareAndSet(true, false)) {
                    // Journal already accepted activate=true (tombstone cleared); simulate lost reply, then Sources turns off again!
                    assertFalse("first accepted activate=true cleared old tombstone", fid in server.turnedOffFolders)
                    server.simulateSourcesTurnOff(fid)
                    HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                } else {
                    null
                }
            }
            server.scanStartRawBodies.clear()
            session.turnOff(folderId)
            waitUntil("folder OFF before lost-reply re-enable") { session.ui.folders.single().mode == FolderMode.OFF }
            session.turnOn(folderId)
            waitUntil("folder SETTING_UP before lost-reply re-enable") { session.ui.folders.single().mode == FolderMode.SETTING_UP }
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON before lost-reply re-enable") { session.ui.folders.single().mode == FolderMode.ON }

            // Pass 1: one-shot activate=true is accepted, reply lost, Sources re-writes tombstone -> RETRY.
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-lost-act-1"))
            assertEquals(1, server.scanStartRawBodies.size)
            assertEquals(true, (parseJson(server.scanStartRawBodies[0]) as Map<*, *>)["activate"])
            assertTrue("Sources turn-off after lost reply wrote fresh tombstone", folderId in server.turnedOffFolders)

            // Pass 2 after backoff: retry MUST send activate=false, leaving the new tombstone intact!
            clock.now += 20_000L
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-lost-act-2"))
            assertEquals(2, server.scanStartRawBodies.size)
            assertEquals(
                "retry after lost scan/start reply must NOT replay activate=true",
                false,
                (parseJson(server.scanStartRawBodies[1]) as Map<*, *>)["activate"],
            )
            assertTrue("new Sources tombstone must survive lost-reply retry", folderId in server.turnedOffFolders)
            server.onScanStartAfterCommitHook = null

            // Failed one-shot activation spend persistence suppresses scan/start, preserves prior on-disk
            // photo state record intact, returns RETRY, and a subsequent retry after disk recovery spends
            // activate=true cleanly and resumes the folder.
            session.turnOff(folderId)
            waitUntil("folder OFF before persist-fail re-enable") { session.ui.folders.single().mode == FolderMode.OFF }
            session.turnOn(folderId)
            waitUntil("folder SETTING_UP before persist-fail re-enable") { session.ui.folders.single().mode == FolderMode.SETTING_UP }
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON before persist-fail re-enable") { session.ui.folders.single().mode == FolderMode.ON }
            // Wait until background photo probe has settled and written photo state to disk.
            val photoStateFile = File(File(ledgerFile.parentFile, "photos"), "$folderId.json")
            waitUntil("photo state probed and persisted with activate_next_scan=true") {
                photoStateFile.isFile && PhotoFolderState.loadFromFile(photoStateFile).let { loaded ->
                    loaded.activateNextScan && !loaded.walkPending
                }
            }
            val priorStateBytes = photoStateFile.readBytes()
            val tmpBlocker = File(photoStateFile.parentFile, "${photoStateFile.name}.tmp")
            assertTrue(tmpBlocker.mkdir())
            try {
                server.scanStartRawBodies.clear()
                assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-act-persist-fail"))
                assertEquals(
                    "scan/start must be suppressed when persisting one-shot activation spend fails",
                    0,
                    server.scanStartRawBodies.size,
                )
                assertTrue("tombstone must remain untouched when scan/start is suppressed", folderId in server.turnedOffFolders)
                assertTrue("prior on-disk state file must survive failed save", photoStateFile.isFile)
                assertEquals(
                    "prior on-disk state bytes must remain intact after failed save",
                    priorStateBytes.toList(),
                    photoStateFile.readBytes().toList(),
                )
            } finally {
                tmpBlocker.delete()
            }

            // Retry after disk recovers: persists activate_next_scan=false, sends activate=true, clears tombstone.
            server.scanStartRawBodies.clear()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-act-persist-retry"))
            assertEquals(1, server.scanStartRawBodies.size)
            assertEquals(true, (parseJson(server.scanStartRawBodies.single()) as Map<*, *>)["activate"])
            assertFalse("activate_next_scan must be persisted false after retry", PhotoFolderState.loadFromFile(photoStateFile).activateNextScan)
            assertFalse("explicit re-enable after persistence recovery must clear tombstone", folderId in server.turnedOffFolders)
            assertEquals(PhotoCollectionState.ON, session.ui.folders.single().photoStatus?.state)
        }

        // Part B on 15.9.0 (supportsInitialRange=false, unconditional scan/start keep_originals & facet):
        // repeat full scan (scanOlderPhotos + 409 photos_scan_restart) with local facet="work" and keepOriginals=false
        // MUST preserve Sources keep_originals=true, paused=true, interpretation=MIXED, facet="personal"!
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FRepeat1509")
            val root = "primary:DCIM/Repeat1509"
            val provider = FakeSafPhotoProvider(temp.newFolder("repeat-1509"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-repeat-1509",
                enforceRangeLifecycle = true,
                supportsInitialRange = false,
            )
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-repeat-1509"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-r1509-init"))
            session.addFolder(tree)
            waitUntil("folder added r1509") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.setFacet(folderId, FacetOption("work", "Work"))
            waitUntil("facet work set r1509") { session.ui.folders.single().facet?.name == "work" }
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON r1509") { session.ui.folders.single().mode == FolderMode.ON }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-r1509-setup"))

            // Sources now sets 30d, keep_originals=true, paused=true, interpretation=MIXED, facet="personal" (conflicting with local facet="work"!).
            server.simulateSourcesSettings(
                folderId = folderId,
                rangeKey = "30d",
                chosenAtMs = 7_000L,
                paused = true,
                keepOriginals = true,
                interpretation = FolderInterpretation.MIXED,
                facet = "personal",
            )
            server.scanStartRawBodies.clear()
            server.configureRawBodies.clear()
            session.scanOlderPhotos(folderId)
            waitUntil("scanOlder r1509") { session.ui.folders.single().photoScanning }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-r1509-older"))
            val s1 = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
            assertEquals(false, s1["activate"])
            assertFalse(s1.containsKey("keep_originals"))
            assertFalse(s1.containsKey("facet"))
            assertEquals(0, server.configureRawBodies.size)
            val snap1 = server.collectionSnapshot(folderId)!!
            assertEquals("30d", snap1.chosenRange)
            assertEquals(true, snap1.keepOriginals)
            assertEquals(true, snap1.paused)
            assertEquals(FolderInterpretation.MIXED, snap1.interpretation)
            assertEquals("personal", snap1.facet)

            val restartOnce = AtomicBoolean(true)
            server.scanStartRawBodies.clear()
            server.onWantedResponseOverride = { _ ->
                if (restartOnce.compareAndSet(true, false)) {
                    HttpResponse(409, emptyMap(), toJson(mapOf("reason_code" to "photos_scan_restart")).toByteArray(Charsets.UTF_8))
                } else {
                    null
                }
            }
            assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-r1509-409"))
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-r1509-409-retry"))
            val s2 = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
            assertEquals(false, s2["activate"])
            assertFalse(s2.containsKey("keep_originals"))
            assertFalse(s2.containsKey("facet"))
            assertEquals(0, server.configureRawBodies.size)
            val snap2 = server.collectionSnapshot(folderId)!!
            assertEquals(true, snap2.keepOriginals)
            assertEquals(true, snap2.paused)
            assertEquals(FolderInterpretation.MIXED, snap2.interpretation)
            assertEquals("personal", snap2.facet)
            assertEquals(0, server.photoIngestCalls.size)
        }
    }

    @Test
    fun foldersSessionWrongReceiptAckPreservesBothLeasesRetriesAndAcceptsCrossSourceDuplicateRendition() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FAckBind")
        val root = "primary:DCIM/AckBind"
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        val provider = FakeSafPhotoProvider(temp.newFolder("ack-bind"), root).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val pic1 = makeSampleJpeg(orientation = 1)
        val pic2 = makeSampleJpeg(orientation = 6)
        provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
        provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, oldMs + 1000L, flags = 0)

        val devCid = "sha256:dev-ack-bind"
        val uploadAttempt = AtomicInteger(0)
        val server = FakePhotoJournalServer(devCid).apply {
            onPhotoUploadHook = { fid, cid ->
                when (uploadAttempt.incrementAndGet()) {
                    1 -> {
                        // Attempt 1 (upload for fp-1): return a misrouted ACK naming queued item fp-2!
                        assertEquals("fp-1", cid)
                        val wrongCandidateAck = PixelReceiptAck(
                            collection = PhotoCollectionRef.Folder(devCid, fid),
                            candidateId = "fp-2",
                            wantedRevision = "wrev-$fid-fp-2",
                            rendition = RenditionIdentity(
                                renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                                transformReason = "android_saf_unverified_original",
                            ),
                            clientClass = PixelReceiptClientClass.DELIVERED,
                            receiptId = "rcpt-wrong-candidate",
                        )
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("status" to "ok", "pixel_receipt_ack" to wrongCandidateAck.toJsonMap())).toByteArray(Charsets.UTF_8),
                        )
                    }
                    2 -> {
                        // Attempt 2 (retry for fp-1): return a wrong-collection ACK!
                        assertEquals("fp-1", cid)
                        val wrongCollectionAck = PixelReceiptAck(
                            collection = PhotoCollectionRef.Folder("sha256:other-device", fid),
                            candidateId = cid,
                            wantedRevision = "wrev-$fid-$cid",
                            rendition = RenditionIdentity(
                                renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                                transformReason = "android_saf_unverified_original",
                            ),
                            clientClass = PixelReceiptClientClass.DELIVERED,
                            receiptId = "rcpt-wrong-col",
                        )
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("status" to "ok", "pixel_receipt_ack" to wrongCollectionAck.toJsonMap())).toByteArray(Charsets.UTF_8),
                        )
                    }
                    3 -> {
                        // Attempt 3 (valid retry for fp-1): cross-source duplicate ACK echoing request-scoped
                        // (collection, fp-1, wantedRevision) while describing retained canonical ORIGINAL rendition + digest!
                        assertEquals("fp-1", cid)
                        receivedIds.getOrPut(fid) { LinkedHashSet() }.add(cid)
                        val crossSourceDupAck = PixelReceiptAck(
                            collection = PhotoCollectionRef.Folder(devCid, fid),
                            candidateId = cid,
                            wantedRevision = "wrev-$fid-$cid",
                            rendition = RenditionIdentity(
                                renditionKind = RenditionKind.ORIGINAL,
                                revision = "canonical-orig-rev",
                            ),
                            digests = DigestEvidence(
                                original = OriginalDigest(
                                    sha256 = "b".repeat(64),
                                    bytes = 12_345L,
                                    trust = OriginalDigestTrust.JOURNAL_VERIFIED_ORIGINAL,
                                ),
                                resolutionState = IdentityResolutionState.RESOLVED_BY_ORIGINAL,
                            ),
                            clientClass = PixelReceiptClientClass.DELIVERED,
                            receiptId = "rcpt-dup-fp1",
                        )
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("status" to "ok", "pixel_receipt_ack" to crossSourceDupAck.toJsonMap())).toByteArray(Charsets.UTF_8),
                        )
                    }
                    else -> null // Attempt 4 (fp-2): normal valid matching ACK!
                }
            }
        }

        val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
        val counters = PhotoIoCounters()
        val realEdge = AndroidPhotoEdge(saf, temp.newFolder("edge-ack-bind"), counters)
        val stageCalls = AtomicInteger(0)
        val edge = object : PhotoEdge by realEdge {
            override fun stageOriginalForUpload(
                treeUri: String,
                documentId: String?,
                relPath: String,
                targetFile: File,
                maxBytes: Long,
                allowRemote: Boolean,
            ): PhotoEdgeResult<StagedOriginalResult> {
                stageCalls.incrementAndGet()
                return realEdge.stageOriginalForUpload(treeUri, documentId, relPath, targetFile, maxBytes, allowRemote)
            }
        }

        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = { server },
            clock = TestAndroidClock(tNow),
            ledgerFile = File(temp.newFolder("ledger-ack-bind"), "ledger.json"),
            safFolder = saf,
            photoCounters = counters,
            photoEdgeOverride = edge,
        )
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-init"))
        session.addFolder(tree)
        waitUntil("folder added") { session.ui.folders.size == 1 }
        val folderId = session.ui.folders.single().id
        session.confirm(folderId, FolderSpan.LAST_30_DAYS)
        waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }

        // Pass 1: upload fp-1 gets wrong ACK naming queued fp-2 -> RETRY, BOTH leases preserved, 0 receipt increments, fp-2 NOT staged!
        assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-wrong-cand"))
        assertEquals(1, stageCalls.get())
        assertEquals(1, server.photoIngestCalls.size)
        val afterPass1 = session.ui.folders.single()
        assertEquals("both leases must survive wrong-candidate ACK", 2, afterPass1.photoPendingWantedCount)
        val itemsTakenAfterMetadata = afterPass1.itemsTakenIn

        // Pass 2: retry fp-1 gets wrong-collection ACK -> RETRY, BOTH leases still preserved, 0 increments!
        assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-wrong-col"))
        assertEquals(2, stageCalls.get())
        assertEquals(2, server.photoIngestCalls.size)
        assertEquals(2, session.ui.folders.single().photoPendingWantedCount)
        assertEquals(itemsTakenAfterMetadata, session.ui.folders.single().itemsTakenIn)

        // Pass 3: valid retry for fp-1 (with cross-source duplicate canonical ORIGINAL rendition) + valid fp-2 -> CLEAN!
        assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-valid"))
        assertEquals(4, stageCalls.get())
        assertEquals(listOf("$folderId:fp-1", "$folderId:fp-1", "$folderId:fp-1", "$folderId:fp-2"), server.photoIngestCalls.toList())
        val finalSummary = session.ui.folders.single()
        assertEquals(0, finalSummary.photoPendingWantedCount)
        assertEquals(itemsTakenAfterMetadata + 2L, finalSummary.itemsTakenIn)
        assertEquals(2L, finalSummary.photoStatus?.counts?.received)
    }

    @Test
    fun foldersSessionSaysOnlyWhatTheJournalTookIn() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L

        // Delivers two photos, as folder windows or through the shared photo path, and lists the uploads in
        // order with "taken in" after each one that counted.
        fun deliver(tag: String, sharedPhotos: Boolean, answer: (upload: Int, body: String) -> HttpResponse?): List<String> {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2F$tag")
            val root = "primary:DCIM/$tag"
            val provider = FakeSafPhotoProvider(temp.newFolder("saf-$tag"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            // Ten minutes apart, so that each has a window of its own.
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", makeSampleJpeg(orientation = 1), oldMs - 600_000L, flags = 0)
            provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", makeSampleJpeg(orientation = 6), oldMs, flags = 0)
            val server = FakePhotoJournalServer("sha256:dev-$tag", advertiseFolderPhotos = sharedPhotos)
            val events = CopyOnWriteArrayList<String>()
            val uploads = AtomicInteger(0)
            val client = object : PlHttpClient {
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                    maxResponseBytes: Int,
                ): HttpResponse {
                    if (path != "/app/devices/ingest") return server.request(method, path, headers, body, maxResponseBytes)
                    val bodyText = body?.toString(Charsets.UTF_8).orEmpty()
                    val isPhoto = Regex("\"source\"\\s*:\\s*\"photos\"").containsMatchIn(bodyText)
                    if (isPhoto != sharedPhotos) return server.request(method, path, headers, body, maxResponseBytes)
                    val upload = uploads.incrementAndGet()
                    events.add("upload $upload")
                    return answer(upload, bodyText) ?: server.request(method, path, headers, body, maxResponseBytes)
                }
            }
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { client },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-$tag"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            val takenIn = { events.add("taken in"); Unit }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(client, { true }, "fp-init", onTakenIn = takenIn))
            session.addFolder(tree)
            waitUntil("$tag added") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("$tag ON") { session.ui.folders.single().mode == FolderMode.ON }
            assertEquals("nothing has gone", emptyList<String>(), events.toList())
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(client, { true }, "fp-$tag", onTakenIn = takenIn))
            return events.toList()
        }

        val windows = deliver("TookWindows", sharedPhotos = false) { upload, _ ->
            if (upload == 1) {
                HttpResponse(409, emptyMap(), toJson(mapOf("reason_code" to "segment_removed")).toByteArray(Charsets.UTF_8))
            } else {
                null
            }
        }
        assertEquals("a window the journal is removing isn't in it", listOf("upload 1", "upload 2", "taken in"), windows)

        // The fake journal's own receipt names no place in the journal, as when the journal leaves a photo out.
        val photos = deliver("TookPhotos", sharedPhotos = true) { upload, body ->
            if (upload == 1) return@deliver null
            fun field(name: String) =
                checkNotNull(Regex("\"$name\"\\s*:\\s*\"([^\"]+)\"").find(body)) { name }.groupValues[1]
            val fid = field("folder_id")
            val cid = field("asset_id")
            val ack = PixelReceiptAck(
                collection = PhotoCollectionRef.Folder("sha256:dev-TookPhotos", fid),
                candidateId = cid,
                wantedRevision = "wrev-$fid-$cid",
                rendition = RenditionIdentity(
                    renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                    transformReason = "android_saf_unverified_original",
                ),
                coordinate = PhotoSegmentCoordinate("20261113", "photos", "120000_1"),
                clientClass = PixelReceiptClientClass.DELIVERED,
                receiptId = "rcpt-$cid",
            )
            HttpResponse(
                200,
                emptyMap(),
                toJson(mapOf("status" to "ok", "pixel_receipt_ack" to ack.toJsonMap())).toByteArray(Charsets.UTF_8),
            )
        }
        // The folder's own windows go first, and count.
        assertEquals("taken in", photos.first())
        assertEquals(listOf("upload 1", "upload 2", "taken in"), photos.dropWhile { it == "taken in" })
    }

    @Test
    fun foldersSessionAcceptsOldOnlyNewOnlyAndRejectsNeitherFolderPhotosCapability() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        data class CapCase(
            val tag: String,
            val capabilities: List<String>,
            val expectFolderPhotos: Boolean,
            val requireV2Header: Boolean = false,
        )
        val cases = listOf(
            CapCase("old-only", listOf("folder", "folder_photos"), expectFolderPhotos = true, requireV2Header = false),
            CapCase("new-only", listOf("folder", "folder_photos_v2"), expectFolderPhotos = true, requireV2Header = true),
            CapCase("neither", listOf("folder"), expectFolderPhotos = false, requireV2Header = false),
        )
        for (c in cases) {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCap${c.tag}")
            val root = "primary:DCIM/Cap${c.tag}"
            val provider = FakeSafPhotoProvider(temp.newFolder("cap-${c.tag}"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-cap-${c.tag}",
                advertiseFolderPhotos = c.expectFolderPhotos,
                advertisedCapabilities = c.capabilities,
                requireFolderPhotosV2Header = c.requireV2Header,
                enforceRangeLifecycle = true,
                supportsInitialRange = true,
            )
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = File(temp.newFolder("ledger-cap-${c.tag}"), "ledger.json"),
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-cap-init-${c.tag}"))
            assertEquals("capability mismatch for ${c.tag}", c.expectFolderPhotos, session.ui.folderPhotosCapability)

            session.addFolder(tree)
            waitUntil("folder added ${c.tag}") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("folder ON ${c.tag}") { session.ui.folders.single().mode == FolderMode.ON }

            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-cap-sync-${c.tag}"))
            if (c.expectFolderPhotos) {
                assertEquals("expected scan/start for ${c.tag}", 1, server.scanStartRawBodies.size)
                assertEquals("expected configure for ${c.tag}", 1, server.configureRawBodies.size)
                assertEquals(
                    linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
                    parseJson(server.configureRawBodies.single()),
                )
                assertTrue("expected scoped folder-photos headers for ${c.tag}", server.photoRouteHeaders.isNotEmpty())
                assertTrue(
                    "every /app/devices/ingest/folder/photos/* call must carry X-Solstone-Folder-Photos: 2 (${c.tag})",
                    server.photoRouteHeaders.all { (_, hdrs) -> hdrs["X-Solstone-Folder-Photos"] == "2" },
                )
                if (c.requireV2Header) {
                    // Also prove multipart photo receipt succeeds without X-Solstone-Folder-Photos on v2-only journal.
                    server.simulateSourcesSettings(folderId = folderId, rangeKey = "30d", paused = false)
                    assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-cap-upload-${c.tag}"))
                    assertEquals(1, server.photoIngestCalls.size)
                }
            } else {
                assertEquals("expected zero photo route calls for ${c.tag}", 0, server.photoRoutePaths.size)
                assertEquals(0, server.scanStartRawBodies.size)
                assertEquals(0, server.configureRawBodies.size)
            }
            assertTrue(
                "ordinary folder, status, and multipart ingest routes must never send X-Solstone-Folder-Photos (${c.tag})",
                server.nonPhotoRouteHeaders.none { (_, hdrs) -> hdrs.containsKey("X-Solstone-Folder-Photos") },
            )
        }
    }

    @Test
    fun foldersSessionNondefaultInitialSetupReconcilesMissingVsLostReplyAndInFlightEditOn159And1510() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        for (supportsInitialRange in listOf(true, false)) {
            val gen = if (supportsInitialRange) "1510" else "1509"

            // Case 1: Transient failure BEFORE first scan/start reaches journal -> read-only status probe
            // returns ready_to_set_up/never_set_up -> recovers owner's keep_originals=true & facet="work"!
            run {
                val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPreReceipt$gen")
                val root = "primary:DCIM/PreReceipt$gen"
                val provider = FakeSafPhotoProvider(temp.newFolder("pre-receipt-$gen"), root).apply {
                    attachInfo(app, ProviderInfo().apply {
                        authority = tree.authority
                        exported = false
                        applicationInfo = app.applicationInfo
                    })
                }
                provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
                val clock = TestAndroidClock(tNow)
                val server = FakePhotoJournalServer(
                    devCid = "sha256:dev-pre-$gen",
                    advertisedCapabilities = if (supportsInitialRange) listOf("folder", "folder_photos_v2") else listOf("folder", "folder_photos"),
                    requireFolderPhotosV2Header = supportsInitialRange,
                    enforceRangeLifecycle = true,
                    supportsInitialRange = supportsInitialRange,
                )
                val failBeforeCommitOnce = AtomicBoolean(true)
                server.onScanStartBeforeCommitHook = { _ ->
                    if (failBeforeCommitOnce.compareAndSet(true, false)) {
                        HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    } else {
                        null
                    }
                }
                val session = FoldersSession(
                    context = app,
                    wishOn = { true },
                    setEnabled = { true },
                    ownerStopped = { false },
                    onQueued = {},
                    onChanged = {},
                    openLiveClient = { server },
                    clock = clock,
                    ledgerFile = File(temp.newFolder("ledger-pre-$gen"), "ledger.json"),
                    safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
                )
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pre-init-$gen"))
                session.addFolder(tree)
                waitUntil("added pre $gen") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.setPhotoKeepOriginals(folderId, true)
                session.setPhotoInterpretation(folderId, FolderInterpretation.MIXED)
                session.setFacet(folderId, FacetOption("work", "Work"))
                waitUntil("nondefault pre $gen") {
                    val f = session.ui.folders.single()
                    f.keepOriginals && f.photoInterpretation == FolderInterpretation.MIXED && f.facet?.name == "work"
                }
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                waitUntil("on pre $gen") { session.ui.folders.single().mode == FolderMode.ON }

                assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-pre-fail-$gen"))
                assertEquals("collection must not exist after pre-receipt failure ($gen)", null, server.collectionSnapshot(folderId))

                clock.now += 20_000L
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pre-recover-$gen"))
                assertEquals(
                    "reconcile must send read-only status probe with source_enabled=false ($gen)",
                    linkedMapOf<String, Any?>("folder_id" to folderId, "source_enabled" to false),
                    server.statusRequests.single(),
                )
                assertEquals(2, server.scanStartRawBodies.size)
                val recoveredStart = parseJson(server.scanStartRawBodies[1]) as Map<*, *>
                assertEquals("recovered scan/start must carry keep_originals=true ($gen)", true, recoveredStart["keep_originals"])
                assertEquals("recovered scan/start must carry facet=work ($gen)", "work", recoveredStart["facet"])
                assertEquals(
                    "automatic configure must stay strictly initial_range=none ($gen)",
                    linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
                    parseJson(server.configureRawBodies.single()),
                )
                val snap = server.collectionSnapshot(folderId)!!
                assertEquals(true, snap.keepOriginals)
                assertEquals("work", snap.facet)
                assertEquals(FolderInterpretation.MIXED, snap.interpretation)
            }

            // Case 2: Lost successful scan/start reply where Sources changes keep_originals true->false
            // and facet work->personal before retry -> read-only status sees saved collection ->
            // retry omits keep_originals & facet, preserving Sources on BOTH 15.9 and 15.10/16.0!
            run {
                val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FLostStart$gen")
                val root = "primary:DCIM/LostStart$gen"
                val provider = FakeSafPhotoProvider(temp.newFolder("lost-start-$gen"), root).apply {
                    attachInfo(app, ProviderInfo().apply {
                        authority = tree.authority
                        exported = false
                        applicationInfo = app.applicationInfo
                    })
                }
                provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
                val clock = TestAndroidClock(tNow)
                val server = FakePhotoJournalServer(
                    devCid = "sha256:dev-ls-$gen",
                    advertisedCapabilities = if (supportsInitialRange) listOf("folder", "folder_photos_v2") else listOf("folder", "folder_photos"),
                    requireFolderPhotosV2Header = supportsInitialRange,
                    enforceRangeLifecycle = true,
                    supportsInitialRange = supportsInitialRange,
                )
                val dropStartOnce = AtomicBoolean(true)
                server.onScanStartAfterCommitHook = { fid ->
                    if (dropStartOnce.compareAndSet(true, false)) {
                        server.simulateSourcesSettings(folderId = fid, keepOriginals = false, facet = "personal")
                        HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    } else {
                        null
                    }
                }
                val session = FoldersSession(
                    context = app,
                    wishOn = { true },
                    setEnabled = { true },
                    ownerStopped = { false },
                    onQueued = {},
                    onChanged = {},
                    openLiveClient = { server },
                    clock = clock,
                    ledgerFile = File(temp.newFolder("ledger-ls-$gen"), "ledger.json"),
                    safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
                )
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ls-init-$gen"))
                session.addFolder(tree)
                waitUntil("added ls $gen") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.setPhotoKeepOriginals(folderId, true)
                session.setFacet(folderId, FacetOption("work", "Work"))
                waitUntil("nondefault ls $gen") {
                    val f = session.ui.folders.single()
                    f.keepOriginals && f.facet?.name == "work"
                }
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                waitUntil("on ls $gen") { session.ui.folders.single().mode == FolderMode.ON }

                assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-ls-drop-$gen"))
                clock.now += 20_000L
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ls-retry-$gen"))
                assertEquals(2, server.scanStartRawBodies.size)
                val retryStart = parseJson(server.scanStartRawBodies[1]) as Map<*, *>
                assertFalse("retry scan/start must omit keep_originals when collection already exists ($gen)", retryStart.containsKey("keep_originals"))
                assertFalse("retry scan/start must omit facet when collection already exists ($gen)", retryStart.containsKey("facet"))
                assertEquals(
                    linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"),
                    parseJson(server.configureRawBodies.single()),
                )
                val snap = server.collectionSnapshot(folderId)!!
                assertEquals("Sources keep_originals=false must survive lost scan/start retry ($gen)", false, snap.keepOriginals)
                assertEquals("Sources facet=personal must survive lost scan/start retry ($gen)", "personal", snap.facet)
            }

            // Case 3: Lost successful automatic configure reply after nondefault setup (keep_originals=true, facet=work),
            // where owner changes keep_originals true->false and facet work->personal and pauses in Sources before retry!
            run {
                val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FLostCfgNonDef$gen")
                val root = "primary:DCIM/LostCfgNonDef$gen"
                val provider = FakeSafPhotoProvider(temp.newFolder("lost-cfg-nondef-$gen"), root).apply {
                    attachInfo(app, ProviderInfo().apply {
                        authority = tree.authority
                        exported = false
                        applicationInfo = app.applicationInfo
                    })
                }
                provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
                val clock = TestAndroidClock(tNow)
                val server = FakePhotoJournalServer(
                    devCid = "sha256:dev-lcn-$gen",
                    advertisedCapabilities = if (supportsInitialRange) listOf("folder", "folder_photos_v2") else listOf("folder", "folder_photos"),
                    requireFolderPhotosV2Header = supportsInitialRange,
                    enforceRangeLifecycle = true,
                    supportsInitialRange = supportsInitialRange,
                )
                val dropCfgOnce = AtomicBoolean(true)
                server.onConfigureAfterCommitHook = { fid ->
                    if (dropCfgOnce.compareAndSet(true, false)) {
                        server.simulateSourcesSettings(
                            folderId = fid,
                            keepOriginals = false,
                            facet = "personal",
                            paused = true,
                        )
                        HttpResponse(503, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                    } else {
                        null
                    }
                }
                val session = FoldersSession(
                    context = app,
                    wishOn = { true },
                    setEnabled = { true },
                    ownerStopped = { false },
                    onQueued = {},
                    onChanged = {},
                    openLiveClient = { server },
                    clock = clock,
                    ledgerFile = File(temp.newFolder("ledger-lcn-$gen"), "ledger.json"),
                    safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
                )
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lcn-init-$gen"))
                session.addFolder(tree)
                waitUntil("added lcn $gen") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.setPhotoKeepOriginals(folderId, true)
                session.setFacet(folderId, FacetOption("work", "Work"))
                waitUntil("nondefault lcn $gen") {
                    val f = session.ui.folders.single()
                    f.keepOriginals && f.facet?.name == "work"
                }
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                waitUntil("on lcn $gen") { session.ui.folders.single().mode == FolderMode.ON }

                assertEquals(FolderStageResult.RETRY, session.deliverStage(server, { true }, "fp-lcn-drop-$gen"))
                clock.now += 20_000L
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lcn-retry-$gen"))
                assertEquals(2, server.configureRawBodies.size)
                assertTrue(
                    "both configure attempts must send strictly initial_range=none ($gen)",
                    server.configureRawBodies.all {
                        parseJson(it) == linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none")
                    },
                )
                val snap = server.collectionSnapshot(folderId)!!
                assertEquals("Sources keep_originals=false must survive lost configure retry ($gen)", false, snap.keepOriginals)
                assertEquals("Sources facet=personal must survive lost configure retry ($gen)", "personal", snap.facet)
                assertEquals("Sources paused=true must survive lost configure retry ($gen)", true, snap.paused)
            }

            // Case 4: In-flight explicit post-confirm device edit during initial scan/start is preserved
            // and flushed on configure (never dropped when scan/start completes).
            run {
                val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FInFlightEdit$gen")
                val root = "primary:DCIM/InFlightEdit$gen"
                val provider = FakeSafPhotoProvider(temp.newFolder("inflight-edit-$gen"), root).apply {
                    attachInfo(app, ProviderInfo().apply {
                        authority = tree.authority
                        exported = false
                        applicationInfo = app.applicationInfo
                    })
                }
                provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
                val server = FakePhotoJournalServer(
                    devCid = "sha256:dev-ife-$gen",
                    advertisedCapabilities = if (supportsInitialRange) listOf("folder", "folder_photos_v2") else listOf("folder", "folder_photos"),
                    requireFolderPhotosV2Header = supportsInitialRange,
                    enforceRangeLifecycle = true,
                    supportsInitialRange = supportsInitialRange,
                )
                val session = FoldersSession(
                    context = app,
                    wishOn = { true },
                    setEnabled = { true },
                    ownerStopped = { false },
                    onQueued = {},
                    onChanged = {},
                    openLiveClient = { server },
                    clock = TestAndroidClock(tNow),
                    ledgerFile = File(temp.newFolder("ledger-ife-$gen"), "ledger.json"),
                    safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
                )
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ife-init-$gen"))
                session.addFolder(tree)
                waitUntil("added ife $gen") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.setPhotoKeepOriginals(folderId, true)
                waitUntil("nondefault ife $gen") { session.ui.folders.single().keepOriginals }
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                waitUntil("on ife $gen") { session.ui.folders.single().mode == FolderMode.ON }

                val toggledInFlight = AtomicBoolean(false)
                server.onScanStartAfterCommitHook = { fid ->
                    if (toggledInFlight.compareAndSet(false, true)) {
                        session.setPhotoKeepOriginals(fid, false)
                        waitUntil("in-flight toggle applied $gen") { !session.ui.folders.single().keepOriginals }
                    }
                    null
                }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ife-sync-$gen"))
                assertTrue(toggledInFlight.get())
                val startMap = parseJson(server.scanStartRawBodies.single()) as Map<*, *>
                assertEquals(true, startMap["keep_originals"])
                val cfgMap = parseJson(server.configureRawBodies.single()) as Map<*, *>
                assertEquals(
                    linkedMapOf<String, Any?>("folder_id" to folderId, "keep_originals" to false, "initial_range" to "none"),
                    cfgMap,
                )
                assertEquals(false, server.collectionSnapshot(folderId)!!.keepOriginals)
            }
        }
    }

    @Test
    fun explicitDirtyFacetClearSendsJsonNullWhileAutomaticAndNoOpOmitFacet() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 120_000L
        val pic1 = makeSampleJpeg(orientation = 1)

        for (supportsInitialRange in listOf(true, false)) {
            val gen = if (supportsInitialRange) "v16" else "v159"
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FFacetClear$gen")
            val root = "primary:DCIM/FacetClear$gen"
            val provider = FakeSafPhotoProvider(temp.newFolder("facet-clear-$gen"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-fclr-$gen",
                advertisedCapabilities = if (supportsInitialRange) listOf("folder", "folder_photos_v2") else listOf("folder", "folder_photos"),
                requireFolderPhotosV2Header = supportsInitialRange,
                enforceRangeLifecycle = true,
                supportsInitialRange = supportsInitialRange,
            )
            val ledgerDir = temp.newFolder("ledger-fclr-$gen")
            val ledgerFile = File(ledgerDir, "ledger.json")
            val clock = TestAndroidClock(tNow)
            val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = clock,
                ledgerFile = ledgerFile,
                safFolder = saf,
            )

            // 1. Fresh setup with facet="work": scan/start seeds "work", automatic configure OMITS "facet".
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-init-$gen"))
            session.addFolder(tree)
            waitUntil("added fclr $gen") { session.ui.folders.size == 1 }
            val folderId = session.ui.folders.single().id
            session.setFacet(folderId, FacetOption("work", "Work"))
            waitUntil("setup facet work $gen") { session.ui.folders.single().facet?.name == "work" }
            session.confirm(folderId, FolderSpan.LAST_30_DAYS)
            waitUntil("on fclr $gen") { session.ui.folders.single().mode == FolderMode.ON }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-setup-$gen"))

            val autoCfgBody = server.configureRawBodies.single()
            val autoCfgMap = parseJson(autoCfgBody) as Map<*, *>
            assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "initial_range" to "none"), autoCfgMap)
            assertFalse("automatic configure must omit facet ($gen)", autoCfgMap.containsKey("facet"))
            assertEquals("work", server.collectionSnapshot(folderId)!!.facet)

            // 2. Explicit dirty named -> none serializes literal {"folder_id":"...","facet":null} (no new field/route).
            //    New journal clears facet to null; old 15.9 ignores explicit null and returns 200 OK cleanly.
            server.configureRawBodies.clear()
            session.setFacet(folderId, null)
            waitUntil("facet cleared locally $gen") { session.ui.folders.single().facet == null }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-clear-$gen"))

            val clearBody = server.configureRawBodies.single()
            assertEquals("""{"folder_id":"$folderId","facet":null}""", clearBody)
            val clearMap = parseJson(clearBody) as Map<*, *>
            assertTrue("explicit clear must include facet key ($gen)", clearMap.containsKey("facet"))
            assertNull("explicit clear must send JSON null ($gen)", clearMap["facet"])
            if (supportsInitialRange) {
                assertNull("new journal must clear facet to null", server.collectionSnapshot(folderId)!!.facet)
            } else {
                assertEquals("old 15.9 ignores explicit null", "work", server.collectionSnapshot(folderId)!!.facet)
            }
            // Subsequent pass sends zero extra configures (facetDirty cleared on 200 OK on both generations).
            server.configureRawBodies.clear()
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-settled-$gen"))
            assertEquals(0, server.configureRawBodies.size)

            // 3. Redundant none -> none AND unrelated single-field edit MUST omit facet and preserve Sources facet!
            server.simulateSourcesSettings(folderId = folderId, facet = "personal")
            server.configureRawBodies.clear()
            session.setFacet(folderId, null)
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-noop-$gen"))
            assertEquals("none -> none must send zero configures ($gen)", 0, server.configureRawBodies.size)
            assertEquals("personal", server.collectionSnapshot(folderId)!!.facet)

            session.setPhotoKeepOriginals(folderId, true)
            waitUntil("keep_originals toggled $gen") { session.ui.folders.single().keepOriginals }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-other-$gen"))
            val otherMap = parseJson(server.configureRawBodies.single()) as Map<*, *>
            assertEquals(linkedMapOf<String, Any?>("folder_id" to folderId, "keep_originals" to true), otherMap)
            assertFalse("unrelated single-field edit must omit facet ($gen)", otherMap.containsKey("facet"))
            assertEquals("personal", server.collectionSnapshot(folderId)!!.facet)

            // 4. Offline named -> none persists facet_dirty across process restart and flushes JSON null on reconnect.
            server.configureRawBodies.clear()
            session.setFacet(folderId, FacetOption("work", "Work"))
            waitUntil("re-assigned work $gen") { session.ui.folders.single().facet?.name == "work" }
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-fclr-set2-$gen"))
            assertEquals("work", server.collectionSnapshot(folderId)!!.facet)

            server.configureRawBodies.clear()
            session.setFacet(folderId, null)
            waitUntil("cleared offline $gen") { session.ui.folders.single().facet == null }
            val restarted = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = clock,
                ledgerFile = ledgerFile,
                safFolder = saf,
            )
            assertEquals(FolderStageResult.CLEAN, restarted.deliverStage(server, { true }, "fp-fclr-restarted-$gen"))
            assertEquals("""{"folder_id":"$folderId","facet":null}""", server.configureRawBodies.single())
            if (supportsInitialRange) {
                assertNull("restarted flush must clear facet on new journal", server.collectionSnapshot(folderId)!!.facet)
            } else {
                assertEquals("old 15.9 ignores restarted explicit null", "work", server.collectionSnapshot(folderId)!!.facet)
            }
        }
    }

    private fun makeSampleJpeg(orientation: Int): ByteArray {
        val bmp = createCornerMarkedBitmap(320, 240)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()
        return injectExifApp1(rawJpeg, orientation = orientation, redactedGps = false)
    }

    @Test
    fun androidPhotoEdgeGrantedOriginalProvesExactShaAndAllSixFalsificationTwinsFailClosed() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        // Real AppOpsManager + checkSelfPermission check on instrumentation context without grant fails closed.
        assertFalse(hasAndroidMediaLocationAccess(app))

        val backingDir = temp.newFolder("saf-medialoc-edge-test")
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

        val goodJpeg = injectExifApp1(rawJpeg, orientation = 1, redactedGps = false)
        val redactedJpeg = injectExifApp1(rawJpeg, orientation = 1, redactedGps = true)
        val truncJpeg = goodJpeg.copyOf(64)

        extProvider.put("primary:DCIM/Camera/good.jpg", "good.jpg", "image/jpeg", goodJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/redacted.jpg", "redacted.jpg", "image/jpeg", redactedJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/trunc.jpg", "trunc.jpg", "image/jpeg", truncJpeg, oldMs, flags = 0)

        val extSaf = SafFolder(ContentResolver.wrap(extProvider)) { it == extTree }
        val grantedFlag = AtomicBoolean(true)
        val grantedEdge = AndroidPhotoEdge(
            saf = extSaf,
            cacheDir = temp.newFolder("granted-edge-cache"),
            safOriginalBytesProvenProvider = { grantedFlag.get() },
        )

        // Positive: granted ExternalStorageProvider regular JPEG proves exact SHA-256 and ORIGINAL/PREVIEW.
        assertTrue(grantedEdge.safOriginalProvenNow(extTree.toString()))
        val goodMeta = grantedEdge.inspectMetadata(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertTrue(goodMeta.sourceOriginalTrustworthy)
        assertTrue(goodMeta.mediaLocationAccessHeld)
        assertNull(goodMeta.transformReason)

        val goodHash = grantedEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Trusted(sha256Hex(goodJpeg), goodJpeg.size.toLong()), goodHash.value)

        val stageDir = temp.newFolder("granted-stage")
        val stagedGood = grantedEdge.stageOriginalForUpload(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            File(stageDir, "good_orig.jpg"),
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(sha256Hex(goodJpeg), stagedGood.value.originalSha256)
        assertNull(stagedGood.value.transformReason)
        stagedGood.value.payload.close()

        // Twin 1: gpsIfdRedacted=true STILL fails closed even when permission is granted!
        val redMeta = grantedEdge.inspectMetadata(
            extTree.toString(),
            "primary:DCIM/Camera/redacted.jpg",
            "redacted.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertFalse(redMeta.sourceOriginalTrustworthy)
        assertTrue(redMeta.mediaLocationAccessHeld)
        assertEquals("android_gps_redacted", redMeta.transformReason)
        val redHash = grantedEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/redacted.jpg",
            "redacted.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("android_gps_redacted"), redHash.value)
        val stagedRed = grantedEdge.stageOriginalForUpload(
            extTree.toString(),
            "primary:DCIM/Camera/redacted.jpg",
            "redacted.jpg",
            File(stageDir, "red_orig.jpg"),
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertNull(stagedRed.value.originalSha256)
        assertEquals("android_gps_redacted", stagedRed.value.transformReason)
        stagedRed.value.payload.close()

        // Twin 2: Non-ExternalStorageProvider STILL fails closed even when permission is granted!
        val cloudProvider = FakeSafPhotoProvider(temp.newFolder("granted-cloud"), "cloud-root").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = cloudTree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        cloudProvider.put("cloud-doc-1", "cloud.jpg", "image/jpeg", goodJpeg, oldMs, flags = 0)
        val cloudSaf = SafFolder(ContentResolver.wrap(cloudProvider)) { it == cloudTree }
        val cloudGrantedEdge = AndroidPhotoEdge(
            saf = cloudSaf,
            cacheDir = temp.newFolder("cloud-granted-cache"),
            safOriginalBytesProvenProvider = { true },
        )
        assertFalse(cloudGrantedEdge.safOriginalProvenNow(cloudTree.toString()))
        val cloudMeta = cloudGrantedEdge.inspectMetadata(
            cloudTree.toString(),
            "cloud-doc-1",
            "cloud.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = true,
        ) as PhotoEdgeMetadataResult.Extracted
        assertFalse(cloudMeta.sourceOriginalTrustworthy)
        assertFalse(cloudMeta.mediaLocationAccessHeld)
        assertEquals("non_external_storage_provider", cloudMeta.transformReason)
        val cloudHash = cloudGrantedEdge.hashAccessibleOriginal(
            cloudTree.toString(),
            "cloud-doc-1",
            "cloud.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = true,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("non_external_storage_provider"), cloudHash.value)
        val cloudStage = cloudGrantedEdge.stageOriginalForUpload(
            cloudTree.toString(),
            "cloud-doc-1",
            "cloud.jpg",
            File(stageDir, "cloud_orig.jpg"),
            ORIGINAL_MAX_BYTES,
            allowRemote = true,
        ) as PhotoEdgeResult.Ok
        assertNull(cloudStage.value.originalSha256)
        assertEquals("non_external_storage_provider", cloudStage.value.transformReason)
        cloudStage.value.payload.close()

        // Twin 3: Truncated/unparseable header STILL fails closed even when permission is granted!
        val truncHash = grantedEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/trunc.jpg",
            "trunc.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("android_saf_unverified_header"), truncHash.value)
        val truncStage = grantedEdge.stageOriginalForUpload(
            extTree.toString(),
            "primary:DCIM/Camera/trunc.jpg",
            "trunc.jpg",
            File(stageDir, "trunc_orig.jpg"),
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertNull(truncStage.value.originalSha256)
        assertEquals("android_saf_unverified_header", truncStage.value.transformReason)
        truncStage.value.payload.close()

        // Twin 4: false -> true TOCTOU across open/read fails closed in inspectMetadata AND stageOriginalForUpload!
        val ftSeq = AtomicInteger(0)
        val falseToTrueEdge = AndroidPhotoEdge(
            saf = extSaf,
            cacheDir = temp.newFolder("toctou-ft-cache"),
            safOriginalBytesProvenProvider = { ftSeq.getAndIncrement() % 2 == 1 },
        )
        val ftMeta = falseToTrueEdge.inspectMetadata(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertFalse(ftMeta.sourceOriginalTrustworthy)
        assertFalse(ftMeta.mediaLocationAccessHeld)
        assertEquals("android_saf_unverified_original", ftMeta.transformReason)

        ftSeq.set(0)
        val ftStage = falseToTrueEdge.stageOriginalForUpload(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            File(stageDir, "ft_orig.jpg"),
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertNull(ftStage.value.originalSha256)
        assertEquals("android_saf_unverified_original", ftStage.value.transformReason)
        ftStage.value.payload.close()

        // Twin 5: true -> false TOCTOU across open/read fails closed in hashAccessibleOriginal AND stageOriginalForUpload,
        // AND pre-hash !provenBefore short-circuit keeps fullReads == 0 and opens == 0!
        val tfSeq = AtomicInteger(0)
        val trueToFalseEdge = AndroidPhotoEdge(
            saf = extSaf,
            cacheDir = temp.newFolder("toctou-tf-cache"),
            safOriginalBytesProvenProvider = { tfSeq.getAndIncrement() % 2 == 0 },
        )
        val tfHash = trueToFalseEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("android_saf_unverified_original"), tfHash.value)

        tfSeq.set(0)
        val tfStage = trueToFalseEdge.stageOriginalForUpload(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            File(stageDir, "tf_orig.jpg"),
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertNull(tfStage.value.originalSha256)
        assertEquals("android_saf_unverified_original", tfStage.value.transformReason)
        tfStage.value.payload.close()

        val deniedEdge = AndroidPhotoEdge(
            saf = extSaf,
            cacheDir = temp.newFolder("denied-shortcircuit-cache"),
            safOriginalBytesProvenProvider = { false },
        )
        val opensBeforeShortCircuit = extProvider.openCount.get()
        val scHash = deniedEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("android_saf_unverified_original"), scHash.value)
        assertEquals(0L, deniedEdge.counters.snapshot().fullReads)
        assertEquals(0L, deniedEdge.counters.snapshot().originalHashes)
        assertEquals(opensBeforeShortCircuit + 1, extProvider.openCount.get())

        // Twin 6: Mid-use revocation flips subsequent prepareWantedUpload from ORIGINAL + SHA to PROVIDER_TRANSFORMED + null SHA.
        val fs = AndroidFolderFileSystem(extSaf, FolderScreenshotCache(File(temp.root, "shot-cache-rev.tsv")))
        val engine = FolderEngine(File(temp.root, "ledger-rev.json"), fs, TestAndroidClock(tNow))
        engine.setJournalSupportsFolderPhotos(true)
        val fid = (engine.beginSetup(extTree.toString(), "Camera", "DCIM › Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(fid, FolderSpan.LAST_30_DAYS))
        runEdgeProbes(engine, grantedEdge, mediaLocationAccessNow = true)
        val col = PhotoCollectionRef.Folder("dev-android", fid)
        val st = PhotoCollectionStatus(
            contractVersion = 1,
            collection = col,
            displayName = "Camera",
            state = PhotoCollectionState.ON,
            substate = "ready",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = true,
            counts = PhotoCollectionCounts(scannedTotal = 3),
        )
        engine.markPhotoFullScanCompleted(fid, st)
        engine.markPhotoConfigureApplied(fid, st)
        val goodCid = engine.photoState(fid)!!.items.values.first { it.relPath == "good.jpg" }.candidateId
        val wantedOrig = CollectionWantedItem(
            candidateId = goodCid,
            wantedRevision = "wrev-good-1",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
            reasonKind = "keep",
        )
        engine.recordPhotoWanted(fid, col, listOf(wantedOrig))
        val prep = engine.photoWantedPrepContext(fid, false)!!

        val firstUpload = prep.photoState.prepareWantedUpload(grantedEdge, extTree.toString(), wantedOrig, stageDir, false, true, tNow)
            as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.ORIGINAL, firstUpload.metaPhoto.renditionKind)
        assertEquals(sha256Hex(goodJpeg), firstUpload.metaPhoto.senderOriginalSha256)
        assertNull(firstUpload.metaPhoto.rendition?.transformReason)
        firstUpload.payload.close()

        // Revoke permission mid-use and re-prepare the same wanted item -> must immediately fail closed!
        grantedFlag.set(false)
        assertFalse(grantedEdge.safOriginalProvenNow(extTree.toString()))
        val secondUpload = prep.photoState.prepareWantedUpload(grantedEdge, extTree.toString(), wantedOrig, stageDir, false, true, tNow)
            as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, secondUpload.metaPhoto.renditionKind)
        assertNull(secondUpload.metaPhoto.senderOriginalSha256)
        assertEquals("android_saf_unverified_original", secondUpload.metaPhoto.rendition?.transformReason)
        secondUpload.payload.close()
    }

    @Test
    fun foldersSessionMediaLocationAccessChangeRefreshesPreGrantPhotosOnActorThread() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-session-medialoc-refresh")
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
        val bmp = createCornerMarkedBitmap(320, 240)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()
        val preGrantJpeg = injectExifApp1(rawJpeg, orientation = 1, redactedGps = true)
        val postGrantJpegBase = injectXmpApp1(
            injectExifApp1(rawJpeg, orientation = 1, redactedGps = false),
            """<x:xmpmeta xmlns:x="adobe:ns:meta/"><rdf:RDF xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#"><rdf:Description xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:description><rdf:Alt><rdf:li xml:lang="x-default">Denver sunset</rdf:li></rdf:Alt></dc:description></rdf:Description></rdf:RDF></x:xmpmeta>""",
        )
        val sameLen = maxOf(preGrantJpeg.size, postGrantJpegBase.size)
        val preGrantSameLen = preGrantJpeg + ByteArray(sameLen - preGrantJpeg.size)
        val postGrantSameLen = postGrantJpegBase + ByteArray(sameLen - postGrantJpegBase.size)
        provider.put("primary:DCIM/Camera/trip.jpg", "trip.jpg", "image/jpeg", preGrantSameLen, oldMs, flags = 0)

        val granted = AtomicBoolean(false)
        val server = FakePhotoJournalServer(devCid = "dev-medialoc", deliveryMode = PhotoDeliveryMode.ORIGINAL)
        val ledgerDir = temp.newFolder("ledger-session-medialoc")
        val ledgerFile = File(ledgerDir, "ledger.json")
        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = { server },
            clock = TestAndroidClock(tNow),
            ledgerFile = ledgerFile,
            safFolder = SafFolder(ContentResolver.wrap(provider)) { it == treeUri },
            hasMediaLocationAccess = { granted.get() },
        )

        try {
            // Seed capability, add and confirm folder while media location is denied.
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ml-1"))
            session.addFolder(treeUri)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val fid = session.ui.folders.single().id
            session.confirm(fid, FolderSpan.LAST_30_DAYS)
            waitUntil("initial scan finished") {
                session.deliverStage(server, { true }, "fp-ml-1")
                server.scanBatchRequests.isNotEmpty()
            }
            val stateFile = File(File(ledgerDir, "photos"), "$fid.json")
            waitUntil("persisted pre-grant item flagged probedWithoutMediaLocation") {
                stateFile.isFile && PhotoFolderState.loadFromFile(stateFile).items.values.any { it.probedWithoutMediaLocation }
            }
            assertNull(PhotoFolderState.loadFromFile(stateFile).items.values.single().candidate.caption)

            // Now grant ACCESS_MEDIA_LOCATION and swap bytes in place (same size + mtime, modeling FUSE unredaction).
            provider.put("primary:DCIM/Camera/trip.jpg", "trip.jpg", "image/jpeg", postGrantSameLen, oldMs, flags = 0)
            granted.set(true)
            session.onMediaLocationAccessChanged()

            waitUntil("actor-thread refresh clears probedWithoutMediaLocation and extracts XMP caption") {
                val loaded = PhotoFolderState.loadFromFile(stateFile)
                val item = loaded.items.values.singleOrNull()
                item != null && !item.probedWithoutMediaLocation && item.candidate.caption?.value == "Denver sunset"
            }

            // Next deliverStage ships the updated metadata via scan/changes!
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ml-1"))
            assertTrue(
                "expected scan/changes request with refreshed caption",
                server.scanChangesRequests.any { req ->
                    val added = req["added_or_updated"] as? List<*> ?: emptyList<Any?>()
                    added.any { (it as? Map<*, *>)?.get("relative_path") == "trip.jpg" }
                },
            )

            // Calling onMediaLocationAccessChanged again once refreshed performs ZERO extra opens!
            val opensBeforeNoOp = provider.openCount.get()
            session.onMediaLocationAccessChanged()
            Thread.sleep(250)
            assertEquals(opensBeforeNoOp, provider.openCount.get())
        } finally {
            session.close()
        }
    }

    @Test
    fun mediaStoreOpenerClassifiesAllExceptionsAndRethrowsPreAndPostCancellation() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val fakeUri = Uri.parse("content://media/external/images/media/42")

        // Pre-resolve cancellation rethrows OperationCanceledException.
        val preCanceled = CancellationSignal().apply { cancel() }
        var threwPre = false
        try {
            openMediaStoreOriginalWith(
                signal = preCanceled,
                resolveMediaUri = { error("must not resolve when canceled") },
                wrapRequireOriginal = { it },
                openPfd = { _, _ -> null },
            )
        } catch (_: OperationCanceledException) {
            threwPre = true
        }
        assertTrue(threwPre)

        // Post-resolve cancellation rethrows OperationCanceledException before wrapRequireOriginal/openPfd.
        val postCanceled = CancellationSignal()
        var threwPost = false
        try {
            openMediaStoreOriginalWith(
                signal = postCanceled,
                resolveMediaUri = {
                    postCanceled.cancel()
                    fakeUri
                },
                wrapRequireOriginal = { error("must not wrap after cancel") },
                openPfd = { _, _ -> error("must not open after cancel") },
            )
        } catch (_: OperationCanceledException) {
            threwPost = true
        }
        assertTrue(threwPost)

        val notIndexedExceptions = listOf(
            SecurityException("denied"),
            UnsupportedOperationException("no media location"),
            IllegalArgumentException("bad uri"),
            FileNotFoundException("gone"),
            NullPointerException("ipc"),
        )
        for (ex in notIndexedExceptions) {
            assertEquals(
                MediaStoreOpenResult.NotIndexedOrRefused,
                openMediaStoreOriginalWith(
                    signal = null,
                    resolveMediaUri = { throw ex },
                    wrapRequireOriginal = { it },
                    openPfd = { _, _ -> null },
                ),
            )
        }
        assertEquals(
            MediaStoreOpenResult.NotIndexedOrRefused,
            openMediaStoreOriginalWith(
                signal = null,
                resolveMediaUri = { null },
                wrapRequireOriginal = { it },
                openPfd = { _, _ -> null },
            ),
        )

        val transientExceptions = listOf(
            IOException("fuse busy"),
            IllegalStateException("volume transitioning"),
        )
        for (ex in transientExceptions) {
            assertEquals(
                MediaStoreOpenResult.TransientUnavailable,
                openMediaStoreOriginalWith(
                    signal = null,
                    resolveMediaUri = { throw ex },
                    wrapRequireOriginal = { it },
                    openPfd = { _, _ -> null },
                ),
            )
        }
        assertEquals(
            MediaStoreOpenResult.TransientUnavailable,
            openMediaStoreOriginalWith(
                signal = null,
                resolveMediaUri = { fakeUri },
                wrapRequireOriginal = { it },
                openPfd = { _, _ -> null },
            ),
        )

        val realFile = File(temp.root, "opener_ok.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val opened = openMediaStoreOriginalWith(
            signal = null,
            resolveMediaUri = { fakeUri },
            wrapRequireOriginal = { it },
            openPfd = { _, _ -> ParcelFileDescriptor.open(realFile, ParcelFileDescriptor.MODE_READ_ONLY) },
        ) as MediaStoreOpenResult.Opened
        opened.descriptor.close()

        // Direct openAndroidMediaStoreOriginalDescriptor: already-canceled signal rethrows; non-MediaStore URI returns NotIndexedOrRefused.
        var threwDirectCancel = false
        try {
            openAndroidMediaStoreOriginalDescriptor(
                context = app,
                treeUri = Uri.parse("content://com.example.cloud.documents/tree/root"),
                documentId = "doc-1",
                signal = CancellationSignal().apply { cancel() },
            )
        } catch (_: OperationCanceledException) {
            threwDirectCancel = true
        }
        assertTrue(threwDirectCancel)

        assertEquals(
            MediaStoreOpenResult.NotIndexedOrRefused,
            openAndroidMediaStoreOriginalDescriptor(
                context = app,
                treeUri = Uri.parse("content://com.example.cloud.documents/tree/root"),
                documentId = "doc-1",
                signal = null,
            ),
        )
    }

    @Test
    fun mediaStoreOriginalRouteProvesUnredactedGpsAndCoversAllFalsificationAndFailureTwins() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-ms-route-test")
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
        val bmp = createCornerMarkedBitmap(320, 240)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()

        // Equal-length redacted SAF bytes vs unredacted MediaStore bytes (exact FUSE redaction model).
        val unredactedJpeg = injectGeoExifApp1(rawJpeg, redactedGps = false)
        val redactedJpeg = injectGeoExifApp1(rawJpeg, redactedGps = true)
        assertEquals(unredactedJpeg.size, redactedJpeg.size)
        val truncJpeg = unredactedJpeg.copyOf(64)

        val msDir = temp.newFolder("ms-backing")
        val msUnredactedFile = File(msDir, "good_ms.jpg").apply { writeBytes(unredactedJpeg) }
        val msRedactedFile = File(msDir, "redacted_ms.jpg").apply { writeBytes(redactedJpeg) }
        val msTruncFile = File(msDir, "trunc_ms.jpg").apply { writeBytes(truncJpeg) }
        val msMismatchFile = File(msDir, "mismatch_ms.jpg").apply { writeBytes(unredactedJpeg + byteArrayOf(0, 1, 2, 3)) }

        extProvider.put("primary:DCIM/Camera/good.jpg", "good.jpg", "image/jpeg", redactedJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/nomedia.jpg", "nomedia.jpg", "image/jpeg", redactedJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/redacted_ms.jpg", "redacted_ms.jpg", "image/jpeg", redactedJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/trunc_ms.jpg", "trunc_ms.jpg", "image/jpeg", truncJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/placeholder.jpg", "placeholder.jpg", "image/jpeg", redactedJpeg, oldMs, flags = Document.FLAG_PARTIAL)

        val extSaf = SafFolder(ContentResolver.wrap(extProvider)) { it == extTree }
        val grantedFlag = AtomicBoolean(true)
        val openerCalls = AtomicInteger(0)
        val openerMode = AtomicReference<String>("default")

        fun buildMsEdge(
            provenProvider: () -> Boolean = { grantedFlag.get() },
            opener: (Uri, String, CancellationSignal?) -> MediaStoreOpenResult = { _, docId, _ ->
                openerCalls.incrementAndGet()
                when (openerMode.get()) {
                    "transient" -> MediaStoreOpenResult.TransientUnavailable
                    "size_mismatch" -> MediaStoreOpenResult.Opened(
                        ParcelFileDescriptor.open(msMismatchFile, ParcelFileDescriptor.MODE_READ_ONLY),
                    )
                    "closed_fd" -> {
                        val pfd = ParcelFileDescriptor.open(msUnredactedFile, ParcelFileDescriptor.MODE_READ_ONLY)
                        pfd.close()
                        MediaStoreOpenResult.Opened(pfd)
                    }
                    "pipe" -> {
                        val pipe = ParcelFileDescriptor.createPipe()
                        Thread {
                            try {
                                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(unredactedJpeg) }
                            } catch (_: Throwable) {
                            }
                        }.start()
                        MediaStoreOpenResult.Opened(pipe[0])
                    }
                    else -> when (docId) {
                        "primary:DCIM/Camera/good.jpg" -> MediaStoreOpenResult.Opened(
                            ParcelFileDescriptor.open(msUnredactedFile, ParcelFileDescriptor.MODE_READ_ONLY),
                        )
                        "primary:DCIM/Camera/redacted_ms.jpg" -> MediaStoreOpenResult.Opened(
                            ParcelFileDescriptor.open(msRedactedFile, ParcelFileDescriptor.MODE_READ_ONLY),
                        )
                        "primary:DCIM/Camera/trunc_ms.jpg" -> MediaStoreOpenResult.Opened(
                            ParcelFileDescriptor.open(msTruncFile, ParcelFileDescriptor.MODE_READ_ONLY),
                        )
                        else -> MediaStoreOpenResult.NotIndexedOrRefused
                    }
                }
            },
        ) = AndroidPhotoEdge(
            saf = extSaf,
            cacheDir = temp.newFolder("ms-edge-cache-${System.nanoTime()}"),
            safOriginalBytesProvenProvider = provenProvider,
            requiresMediaStoreOriginalRoute = true,
            openMediaStoreOriginalDescriptor = opener,
        )

        val msEdge = buildMsEdge()
        val stageDir = temp.newFolder("ms-stage")

        // 1. safOriginalProvenNow MUST be false on MediaStore route even when granted!
        assertFalse(msEdge.safOriginalProvenNow(extTree.toString()))

        // 2. Positive MediaStore twin: SAF holds redacted bytes, MediaStore returns unredacted GPS + exact SHA.
        val goodMeta = msEdge.inspectMetadata(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            null,
            null,
            SidecarPairingState.NONE,
            allowRemote = false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertTrue(goodMeta.sourceOriginalTrustworthy)
        assertTrue(goodMeta.mediaLocationAccessHeld)
        assertNull(goodMeta.transformReason)
        assertNotNull("MediaStore route must extract real GPS", goodMeta.metadata.location)
        assertEquals(39.7392, goodMeta.metadata.location!!.latitude, 0.01)

        val goodHash = msEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Trusted(sha256Hex(unredactedJpeg), unredactedJpeg.size.toLong()), goodHash.value)

        val goodStagedFile = File(stageDir, "good_ms_orig.jpg")
        val goodStage = msEdge.stageOriginalForUpload(
            extTree.toString(),
            "primary:DCIM/Camera/good.jpg",
            "good.jpg",
            goodStagedFile,
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(sha256Hex(unredactedJpeg), goodStage.value.originalSha256)
        assertNull(goodStage.value.transformReason)
        assertEquals(sha256Hex(unredactedJpeg), sha256Hex(goodStagedFile.readBytes()))
        goodStage.value.payload.close()

        // 3. .nomedia non-loop end-to-end twin: persists probed_without_media_location=false, zero reprobes,
        //    zero fullReads in hashAccessibleOriginal, and PROVIDER_TRANSFORMED + null SHA for PREVIEW_512 and ORIGINAL.
        val nomediaCountersEdge = buildMsEdge()
        val fs = AndroidFolderFileSystem(extSaf, FolderScreenshotCache(File(temp.root, "shot-ms-nomedia.tsv")))
        val engine = FolderEngine(File(temp.root, "ledger-ms-nomedia.json"), fs, TestAndroidClock(tNow))
        engine.setJournalSupportsFolderPhotos(true)
        val fid = (engine.beginSetup(extTree.toString(), "Camera", "DCIM › Camera", "primary:DCIM/Camera") as BeginSetupResult.Started).folderId
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(fid, FolderSpan.LAST_30_DAYS))
        runEdgeProbes(engine, nomediaCountersEdge, mediaLocationAccessNow = true)
        val col = PhotoCollectionRef.Folder("dev-ms", fid)
        val st = PhotoCollectionStatus(
            contractVersion = 1,
            collection = col,
            displayName = "Camera",
            state = PhotoCollectionState.ON,
            substate = "ready",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = true,
            counts = PhotoCollectionCounts(scannedTotal = 4),
        )
        engine.markPhotoFullScanCompleted(fid, st)
        engine.markPhotoConfigureApplied(fid, st)

        val nomediaCid = engine.photoState(fid)!!.items.values.first { it.relPath == "nomedia.jpg" }.candidateId
        val goodCid = engine.photoState(fid)!!.items.values.first { it.relPath == "good.jpg" }.candidateId
        val nomediaPreviewWanted = CollectionWantedItem(
            candidateId = nomediaCid,
            wantedRevision = "wrev-nm-prev",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
        )
        val goodPreviewWanted = CollectionWantedItem(
            candidateId = goodCid,
            wantedRevision = "wrev-good-prev-transient",
            selectionRevision = "srev-1",
            deliveryMode = PhotoDeliveryMode.PREVIEW_512,
            maxBytes = PREVIEW_512_MAX_BYTES,
            reasonKind = "keep",
        )
        engine.recordPhotoWanted(fid, col, listOf(nomediaPreviewWanted, goodPreviewWanted))

        val rawState = engine.photoState(fid)!!
        val persistedRoundTrip = PhotoFolderState.fromJsonText(rawState.toJsonText()).apply {
            runtimeCollection = col
        }
        val nomediaItem = persistedRoundTrip.items.values.first { it.relPath == "nomedia.jpg" }
        assertFalse("nomedia must persist probedWithoutMediaLocation=false", nomediaItem.probedWithoutMediaLocation)
        assertEquals("android_gps_redacted", nomediaItem.transformReason)
        val nomediaWalked = listOf(
            WalkedPhotoFile(
                relPath = "nomedia.jpg",
                documentId = "primary:DCIM/Camera/nomedia.jpg",
                sizeBytes = redactedJpeg.size.toLong(),
                mtimeMs = oldMs,
                resident = true,
                isPlaceholder = false,
                isScreenshot = false,
                extension = "jpg",
            ),
        )
        assertTrue(
            "reloaded PhotoFolderState must emit ZERO reprobes for granted .nomedia item",
            persistedRoundTrip.planMetadataProbes(
                allWalkedFiles = nomediaWalked,
                photoFiles = nomediaWalked,
                allowRemote = false,
                completeListing = true,
                mediaLocationAccessNow = true,
            ).isEmpty(),
        )
        assertFalse(engine.hasActiveLocalPhotosNeedingMediaLocationRefresh())

        val fullReadsBeforeNomediaHash = nomediaCountersEdge.counters.snapshot().fullReads
        val nomediaHash = nomediaCountersEdge.hashAccessibleOriginal(
            extTree.toString(),
            "primary:DCIM/Camera/nomedia.jpg",
            "nomedia.jpg",
            ORIGINAL_MAX_BYTES,
            allowRemote = false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("android_saf_unverified_original"), nomediaHash.value)
        assertEquals(fullReadsBeforeNomediaHash, nomediaCountersEdge.counters.snapshot().fullReads)

        val nomediaPrevUpload = persistedRoundTrip.prepareWantedUpload(
            nomediaCountersEdge,
            extTree.toString(),
            nomediaPreviewWanted,
            stageDir,
            false,
            true,
            tNow,
        ) as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, nomediaPrevUpload.metaPhoto.renditionKind)
        assertNull(nomediaPrevUpload.metaPhoto.senderOriginalSha256)
        nomediaPrevUpload.payload.close()

        val nomediaOrigWanted = nomediaPreviewWanted.copy(
            wantedRevision = "wrev-nm-orig",
            deliveryMode = PhotoDeliveryMode.ORIGINAL,
            maxBytes = ORIGINAL_MAX_BYTES,
        )
        engine.recordPhotoWanted(fid, col, listOf(nomediaOrigWanted))
        val nomediaOrigUpload = engine.photoWantedPrepContext(fid, false)!!.photoState.prepareWantedUpload(
            nomediaCountersEdge,
            extTree.toString(),
            nomediaOrigWanted,
            stageDir,
            false,
            true,
            tNow,
        ) as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, nomediaOrigUpload.metaPhoto.renditionKind)
        assertNull(nomediaOrigUpload.metaPhoto.senderOriginalSha256)
        nomediaOrigUpload.payload.close()

        // 4. PREVIEW_512 when hashAccessibleOriginal hits TransientUnavailable (Err(Unavailable)) -> safOriginalProvenNow=false
        //    must force PROVIDER_TRANSFORMED + null SHA rather than PREVIEW!
        openerMode.set("transient")
        val previewOnTransientHash = persistedRoundTrip.prepareWantedUpload(
            msEdge,
            extTree.toString(),
            goodPreviewWanted,
            stageDir,
            false,
            true,
            tNow,
        ) as WantedPreparationOutcome.Upload
        assertEquals(RenditionKind.PROVIDER_TRANSFORMED, previewOnTransientHash.metaPhoto.renditionKind)
        assertNull(previewOnTransientHash.metaPhoto.senderOriginalSha256)
        assertEquals("android_saf_unverified_original", previewOnTransientHash.metaPhoto.rendition?.transformReason)
        previewOnTransientHash.payload.close()

        // 5. TransientUnavailable returns Unavailable (never NotSupportedStill or Transformed) and cleans targetFile.
        assertEquals(
            PhotoEdgeMetadataResult.Unavailable,
            msEdge.inspectMetadata(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", null, null, SidecarPairingState.NONE, false),
        )
        assertTrue(
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false)
                as PhotoEdgeResult.Err).failure is PhotoPrepareFailure.Unavailable,
        )
        val transientStageTarget = File(stageDir, "transient_stage.jpg")
        assertTrue(
            (msEdge.stageOriginalForUpload(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", transientStageTarget, ORIGINAL_MAX_BYTES, false)
                as PhotoEdgeResult.Err).failure is PhotoPrepareFailure.Unavailable,
        )
        assertFalse(transientStageTarget.exists())

        // 6. MediaStore PFD throwing IOException/ErrnoException (closed FD) -> Unavailable (never NotSupportedStill or android_saf_unverified_header).
        openerMode.set("closed_fd")
        assertEquals(
            PhotoEdgeMetadataResult.Unavailable,
            msEdge.inspectMetadata(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", null, null, SidecarPairingState.NONE, false),
        )
        assertTrue(
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false)
                as PhotoEdgeResult.Err).failure is PhotoPrepareFailure.Unavailable,
        )
        val closedFdTarget = File(stageDir, "closed_fd_stage.jpg")
        assertTrue(
            (msEdge.stageOriginalForUpload(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", closedFdTarget, ORIGINAL_MAX_BYTES, false)
                as PhotoEdgeResult.Err).failure is PhotoPrepareFailure.Unavailable,
        )
        assertFalse(closedFdTarget.exists())

        // 7. MediaStore PFD that is redacted, truncated, or non-regular (!S_ISREG pipe) still fails closed.
        openerMode.set("default")
        val msRedMeta = msEdge.inspectMetadata(
            extTree.toString(), "primary:DCIM/Camera/redacted_ms.jpg", "redacted_ms.jpg", null, null, SidecarPairingState.NONE, false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertFalse(msRedMeta.sourceOriginalTrustworthy)
        assertEquals("android_gps_redacted", msRedMeta.transformReason)
        assertEquals(
            PhotoHashOutcome.Transformed("android_gps_redacted"),
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/redacted_ms.jpg", "redacted_ms.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Ok).value,
        )
        assertEquals(
            PhotoHashOutcome.Transformed("android_saf_unverified_header"),
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/trunc_ms.jpg", "trunc_ms.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Ok).value,
        )

        openerMode.set("pipe")
        val pipeHash = msEdge.hashAccessibleOriginal(
            extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false,
        ) as PhotoEdgeResult.Ok
        assertEquals(PhotoHashOutcome.Transformed("non_regular_file"), pipeHash.value)
        val pipeStageFile = File(stageDir, "pipe_stage.jpg")
        val pipeStage = msEdge.stageOriginalForUpload(
            extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", pipeStageFile, ORIGINAL_MAX_BYTES, false,
        ) as PhotoEdgeResult.Ok
        assertNull(pipeStage.value.originalSha256)
        assertEquals("non_regular_file", pipeStage.value.transformReason)
        pipeStage.value.payload.close()

        // 8. Size mismatch between SAF before and MediaStore fstat -> Unavailable (inspect) / RevisionChanged + delete (hash/stage);
        //    ExceedsMaxBytes deletes targetFile and does not invoke opener.
        openerMode.set("size_mismatch")
        assertEquals(
            PhotoEdgeMetadataResult.Unavailable,
            msEdge.inspectMetadata(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", null, null, SidecarPairingState.NONE, false),
        )
        assertEquals(
            PhotoPrepareFailure.RevisionChanged,
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Err).failure,
        )
        val mismatchTarget = File(stageDir, "mismatch_stage.jpg")
        assertEquals(
            PhotoPrepareFailure.RevisionChanged,
            (msEdge.stageOriginalForUpload(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", mismatchTarget, ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Err).failure,
        )
        assertFalse(mismatchTarget.exists())

        openerMode.set("default")
        val callsBeforePrecheck = openerCalls.get()
        val oversizeTarget = File(stageDir, "oversize_stage.jpg")
        assertEquals(
            PhotoPrepareFailure.ExceedsMaxBytes,
            (msEdge.stageOriginalForUpload(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", oversizeTarget, 64L, false) as PhotoEdgeResult.Err).failure,
        )
        assertFalse(oversizeTarget.exists())
        assertEquals(
            PhotoPrepareFailure.Missing,
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/missing.jpg", "missing.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Err).failure,
        )
        assertEquals(
            PhotoPrepareFailure.CloudWaiting,
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/placeholder.jpg", "placeholder.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Err).failure,
        )
        assertEquals("SAF precheck failures must perform ZERO MediaStore opener calls", callsBeforePrecheck, openerCalls.get())

        // 9. Ungranted (provenBefore=false), cloud SAF URI, and false->true TOCTOU perform ZERO MediaStore opener calls.
        val callsBeforeUngranted = openerCalls.get()
        grantedFlag.set(false)
        val fullReadsBeforeUngranted = msEdge.counters.snapshot().fullReads
        assertEquals(
            PhotoHashOutcome.Transformed("android_saf_unverified_original"),
            (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Ok).value,
        )
        assertEquals(fullReadsBeforeUngranted, msEdge.counters.snapshot().fullReads)
        val ungrantedStageFile = File(stageDir, "ungranted_ms.jpg")
        val ungrantedStage = msEdge.stageOriginalForUpload(
            extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ungrantedStageFile, ORIGINAL_MAX_BYTES, false,
        ) as PhotoEdgeResult.Ok
        assertNull(ungrantedStage.value.originalSha256)
        assertEquals("android_gps_redacted", ungrantedStage.value.transformReason)
        ungrantedStage.value.payload.close()
        assertEquals(callsBeforeUngranted, openerCalls.get())

        val ftSeq = AtomicInteger(0)
        val ftOpenerCalls = AtomicInteger(0)
        val ftEdge = buildMsEdge(
            provenProvider = { ftSeq.getAndIncrement() % 2 == 1 },
            opener = { _, _, _ ->
                ftOpenerCalls.incrementAndGet()
                MediaStoreOpenResult.NotIndexedOrRefused
            },
        )
        val ftMeta = ftEdge.inspectMetadata(
            extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", null, null, SidecarPairingState.NONE, false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertFalse(ftMeta.mediaLocationAccessHeld)
        assertFalse(ftMeta.sourceOriginalTrustworthy)
        assertEquals(0, ftOpenerCalls.get())

        // 10. inspectMetadata mid-read revocation (NotIndexedOrRefused + provenAfter=false) sets mediaLocationAccessHeld=false!
        val tfSeq = AtomicInteger(0)
        val revInspectEdge = buildMsEdge(
            provenProvider = { tfSeq.getAndIncrement() == 0 },
            opener = { _, _, _ -> MediaStoreOpenResult.NotIndexedOrRefused },
        )
        val revMeta = revInspectEdge.inspectMetadata(
            extTree.toString(), "primary:DCIM/Camera/nomedia.jpg", "nomedia.jpg", null, null, SidecarPairingState.NONE, false,
        ) as PhotoEdgeMetadataResult.Extracted
        assertFalse("mid-read revocation must set mediaLocationAccessHeld=false", revMeta.mediaLocationAccessHeld)
        assertFalse(revMeta.sourceOriginalTrustworthy)

        // Cloud SAF URI performs ZERO MediaStore opener calls.
        val cloudProvider = FakeSafPhotoProvider(temp.newFolder("ms-cloud"), "cloud-root").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = cloudTree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        cloudProvider.put("cloud-1", "cloud.jpg", "image/jpeg", unredactedJpeg, oldMs, flags = 0)
        val cloudOpenerCalls = AtomicInteger(0)
        val cloudMsEdge = AndroidPhotoEdge(
            saf = SafFolder(ContentResolver.wrap(cloudProvider)) { it == cloudTree },
            cacheDir = temp.newFolder("ms-cloud-cache"),
            safOriginalBytesProvenProvider = { true },
            requiresMediaStoreOriginalRoute = true,
            openMediaStoreOriginalDescriptor = { _, _, _ ->
                cloudOpenerCalls.incrementAndGet()
                MediaStoreOpenResult.NotIndexedOrRefused
            },
        )
        cloudMsEdge.inspectMetadata(cloudTree.toString(), "cloud-1", "cloud.jpg", null, null, SidecarPairingState.NONE, allowRemote = true)
        cloudMsEdge.hashAccessibleOriginal(cloudTree.toString(), "cloud-1", "cloud.jpg", ORIGINAL_MAX_BYTES, allowRemote = true)
        assertEquals(0, cloudOpenerCalls.get())

        // 11. Mid-read SAF SecurityException on post-read documentMetadata -> PermissionLost + deletes targetFile!
        grantedFlag.set(true)
        val queryCount = AtomicInteger(0)
        extProvider.queryHook = {
            if (queryCount.incrementAndGet() == 2) throw SecurityException("SAF grant revoked mid-read")
        }
        try {
            assertEquals(
                PhotoPrepareFailure.PermissionLost,
                (msEdge.hashAccessibleOriginal(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Err).failure,
            )
            queryCount.set(0)
            val revokedTarget = File(stageDir, "revoked_after_read.jpg")
            assertEquals(
                PhotoPrepareFailure.PermissionLost,
                (msEdge.stageOriginalForUpload(extTree.toString(), "primary:DCIM/Camera/good.jpg", "good.jpg", revokedTarget, ORIGINAL_MAX_BYTES, false) as PhotoEdgeResult.Err).failure,
            )
            assertFalse("revoked post-read must delete staged targetFile", revokedTarget.exists())
        } finally {
            extProvider.queryHook = null
        }
    }

    @Test
    fun androidFolderFileSystemMediaStoreRouteHandlesStillPhotosFallbackCancelAndNonPhotos() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-fs-ms-test")
        val extTree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera")
        val oldMs = 1_795_837_000_000L

        val extProvider = FakeSafPhotoProvider(backingDir, "primary:DCIM/Camera").apply {
            attachInfo(app, ProviderInfo().apply {
                authority = extTree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val bmp = createCornerMarkedBitmap(160, 120)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()
        val unredactedJpeg = injectGeoExifApp1(rawJpeg, redactedGps = false)
        val redactedJpeg = injectGeoExifApp1(rawJpeg, redactedGps = true)
        val noteBytes = "hello note\n".toByteArray(Charsets.UTF_8)

        val msFile = File(temp.newFolder("fs-ms-backing"), "photo.jpg").apply { writeBytes(unredactedJpeg) }
        extProvider.put("primary:DCIM/Camera/photo.jpg", "photo.jpg", "image/jpeg", redactedJpeg, oldMs, flags = 0)
        extProvider.put("primary:DCIM/Camera/note.md", "note.md", "text/markdown", noteBytes, oldMs, flags = 0)

        val saf = SafFolder(ContentResolver.wrap(extProvider)) { it == extTree }
        val granted = AtomicBoolean(true)
        val mode = AtomicReference("opened")
        val openerCalls = AtomicInteger(0)
        val activeSig = AtomicReference<CancellationSignal?>(null)

        val fs = AndroidFolderFileSystem(
            saf = saf,
            hasMediaLocationAccess = { granted.get() },
            requiresMediaStoreOriginalRoute = true,
            openMediaStoreOriginalDescriptor = { _, _, _ ->
                openerCalls.incrementAndGet()
                when (mode.get()) {
                    "opened" -> MediaStoreOpenResult.Opened(ParcelFileDescriptor.open(msFile, ParcelFileDescriptor.MODE_READ_ONLY))
                    "transient" -> MediaStoreOpenResult.TransientUnavailable
                    else -> MediaStoreOpenResult.NotIndexedOrRefused
                }
            },
            currentSignal = { activeSig.get() },
        )

        val outDir = temp.newFolder("fs-ms-out")
        // 1. Local still photo uses MediaStore unredacted bytes in both sha256Hex and copyToFileAndHash.
        assertEquals(sha256Hex(unredactedJpeg), fs.sha256Hex(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", ORIGINAL_MAX_BYTES))
        val copiedUnredacted = File(outDir, "unredacted.jpg")
        assertEquals(
            sha256Hex(unredactedJpeg),
            fs.copyToFileAndHash(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", copiedUnredacted, ORIGINAL_MAX_BYTES),
        )
        assertEquals(sha256Hex(unredactedJpeg), sha256Hex(copiedUnredacted.readBytes()))

        // 2. Non-photo (.md) never calls MediaStore opener.
        val callsBeforeNote = openerCalls.get()
        assertEquals(sha256Hex(noteBytes), fs.sha256Hex(extTree.toString(), "primary:DCIM/Camera/note.md", "note.md", ORIGINAL_MAX_BYTES))
        val copiedNote = File(outDir, "note.md")
        assertEquals(
            sha256Hex(noteBytes),
            fs.copyToFileAndHash(extTree.toString(), "primary:DCIM/Camera/note.md", "note.md", copiedNote, ORIGINAL_MAX_BYTES),
        )
        assertEquals(callsBeforeNote, openerCalls.get())

        // 3. NotIndexedOrRefused falls back to SAF.
        mode.set("not_indexed")
        assertEquals(sha256Hex(redactedJpeg), fs.sha256Hex(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", ORIGINAL_MAX_BYTES))
        val copiedFallback = File(outDir, "fallback.jpg")
        assertEquals(
            sha256Hex(redactedJpeg),
            fs.copyToFileAndHash(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", copiedFallback, ORIGINAL_MAX_BYTES),
        )

        // 4. TransientUnavailable returns null and deletes targetFile.
        mode.set("transient")
        val transientOut = File(outDir, "transient.jpg")
        assertNull(fs.copyToFileAndHash(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", transientOut, ORIGINAL_MAX_BYTES))
        assertFalse(transientOut.exists())

        // 5. Cancellation rethrows OperationCanceledException and deletes targetFile on BOTH MediaStore and SAF fallback branches!
        mode.set("opened")
        activeSig.set(CancellationSignal().apply { cancel() })
        val canceledMsOut = File(outDir, "cancel_ms.jpg")
        var threwMsCancel = false
        try {
            fs.copyToFileAndHash(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", canceledMsOut, ORIGINAL_MAX_BYTES)
        } catch (_: OperationCanceledException) {
            threwMsCancel = true
        }
        assertTrue(threwMsCancel)
        assertFalse(canceledMsOut.exists())

        granted.set(false)
        val canceledSafOut = File(outDir, "cancel_saf.jpg")
        var threwSafCancel = false
        try {
            fs.copyToFileAndHash(extTree.toString(), "primary:DCIM/Camera/photo.jpg", "photo.jpg", canceledSafOut, ORIGINAL_MAX_BYTES)
        } catch (_: OperationCanceledException) {
            threwSafCancel = true
        }
        assertTrue(threwSafCancel)
        assertFalse(canceledSafOut.exists())
        activeSig.set(null)
    }

    @Test
    fun foldersSessionLegacyFolderMediaStoreRouteSurvivesRouteFlipWithoutLivelockAndDeliversUnredactedJpgAndHeic() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val testCtx = InstrumentationRegistry.getInstrumentation().context
        val backingDir = temp.newFolder("saf-legacy-flip-test")
        val legacyTree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FLegacy")
        val optInTree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FSelected")
        val tBase = 1_795_837_800_000L
        val clock = TestAndroidClock(tBase)

        val provider = FakeSafPhotoProvider(
            backingDir,
            linkedMapOf("primary:DCIM/Legacy" to "Legacy", "primary:DCIM/Selected" to "Selected"),
        ).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = legacyTree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val bmp = createCornerMarkedBitmap(240, 180)
        val rawJpeg = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        bmp.recycle()
        val unredactedJpeg = injectGeoExifApp1(rawJpeg, redactedGps = false)
        val redactedJpeg = injectGeoExifApp1(rawJpeg, redactedGps = true)
        val heicUnredacted = testCtx.assets.open("synthetic_sample.heic").use { it.readBytes() }
        // Equal-length fake redacted HEIC bytes (same size + mtime, differing hash before grant).
        val heicRedacted = heicUnredacted.copyOf().also { copy ->
            copy[copy.size - 1] = (copy[copy.size - 1].toInt() xor 0xFF).toByte()
        }

        val msDir = temp.newFolder("legacy-flip-ms")
        val msJpgFile = File(msDir, "one.jpg").apply { writeBytes(unredactedJpeg) }
        val msHeicFile = File(msDir, "two.heic").apply { writeBytes(heicUnredacted) }
        val msThreeFile = File(msDir, "three.jpg").apply { writeBytes(unredactedJpeg) }
        val msSelectedFile = File(msDir, "sel.jpg").apply { writeBytes(unredactedJpeg) }

        provider.put(
            "primary:DCIM/Selected/sel.jpg", "sel.jpg", "image/jpeg", redactedJpeg, tBase - 600_000L, flags = 0,
            parentRootId = "primary:DCIM/Selected",
        )

        val granted = AtomicBoolean(false)
        val server = FakePhotoJournalServer(devCid = "dev-legacy-flip", deliveryMode = PhotoDeliveryMode.ORIGINAL)
        val ledgerDir = temp.newFolder("ledger-legacy-flip")
        val session = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            openLiveClient = { server },
            clock = clock,
            ledgerFile = File(ledgerDir, "ledger.json"),
            safFolder = SafFolder(ContentResolver.wrap(provider)) { it == legacyTree || it == optInTree },
            photoSettleMs = 0L,
            hasMediaLocationAccess = { granted.get() },
            requiresMediaStoreOriginalRoute = true,
            openMediaStoreOriginalDescriptor = { _, docId, _ ->
                when (docId) {
                    "primary:DCIM/Legacy/one.jpg" -> MediaStoreOpenResult.Opened(
                        ParcelFileDescriptor.open(msJpgFile, ParcelFileDescriptor.MODE_READ_ONLY),
                    )
                    "primary:DCIM/Legacy/two.heic" -> MediaStoreOpenResult.Opened(
                        ParcelFileDescriptor.open(msHeicFile, ParcelFileDescriptor.MODE_READ_ONLY),
                    )
                    "primary:DCIM/Legacy/three.jpg" -> MediaStoreOpenResult.Opened(
                        ParcelFileDescriptor.open(msThreeFile, ParcelFileDescriptor.MODE_READ_ONLY),
                    )
                    "primary:DCIM/Selected/sel.jpg" -> MediaStoreOpenResult.Opened(
                        ParcelFileDescriptor.open(msSelectedFile, ParcelFileDescriptor.MODE_READ_ONLY),
                    )
                    else -> MediaStoreOpenResult.NotIndexedOrRefused
                }
            },
        )

        try {
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lf-1"))
            session.addFolder(legacyTree)
            session.addFolder(optInTree)
            waitUntil("both folders added") { session.ui.folders.size == 2 }
            val legacyId = session.ui.folders.first { it.treeUri == legacyTree.toString() }.id
            val optInId = session.ui.folders.first { it.treeUri == optInTree.toString() }.id

            // Legacy folder has photoPathOptedIn=false (confirmed TODAY so pre-existing files stay outside backfill);
            // selected folder has photoPathOptedIn=true.
            session.setPhotoPathOptedIn(legacyId, false)
            session.confirm(legacyId, FolderSpan.TODAY)
            session.confirm(optInId, FolderSpan.LAST_30_DAYS)
            waitUntil("both confirmed") { session.ui.folders.all { it.mode == FolderMode.ON } }

            // Add fresh legacy photos while ungranted (H_redacted recorded in pending with exact mtime=tAdd).
            val ledgerFile = File(ledgerDir, "ledger.json")
            val tAdd = tBase + 10_000L
            clock.now = tAdd + 5_000L // past SETTLE_MS so checkNow queues immediately
            provider.put(
                "primary:DCIM/Legacy/one.jpg", "one.jpg", "image/jpeg", redactedJpeg, tAdd, flags = 0,
                parentRootId = "primary:DCIM/Legacy",
            )
            provider.put(
                "primary:DCIM/Legacy/two.heic", "two.heic", "image/heic", heicRedacted, tAdd, flags = 0,
                parentRootId = "primary:DCIM/Legacy",
            )
            session.checkNow(legacyId)
            waitUntil("pending legacy events queued with redacted hash") {
                session.ui.pendingCount >= 2 && ledgerFile.isFile && ledgerFile.readText().contains(sha256Hex(redactedJpeg))
            }

            // Flip permissions GRANTED while items sit in pending (H_redacted -> H_unredacted, identical size+mtime!).
            granted.set(true)
            clock.now = tAdd + 400_000L // close 5-minute window
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lf-1"))
            assertTrue("expected legacy segment delivery without IOException livelock", server.legacyFolderIngestBodies.isNotEmpty())
            val joinedLegacy = server.legacyFolderIngestBodies.joinToString("\n")
            assertTrue(
                "direct .jpg must upload unredacted MediaStore SHA-256",
                joinedLegacy.contains(sha256Hex(unredactedJpeg)),
            )
            assertFalse(
                "direct .jpg must not upload redacted SAF SHA-256",
                joinedLegacy.contains(sha256Hex(redactedJpeg)),
            )
            assertTrue("converted .heic must also deliver cleanly", joinedLegacy.contains("two.heic"))
            assertTrue("Step 5 syncFolderPhotos must not be starved", server.scanBatchRequests.isNotEmpty())

            // Symmetric direction: add brand-new photo while granted (H_unredacted), then REVOKE before delivery (H_redacted).
            val bodiesBeforeRevoke = server.legacyFolderIngestBodies.size
            val tRevokeAdd = clock.now + 10_000L
            clock.now = tRevokeAdd + 5_000L // past SETTLE_MS so checkNow queues immediately
            provider.put(
                "primary:DCIM/Legacy/three.jpg", "three.jpg", "image/jpeg", redactedJpeg, tRevokeAdd, flags = 0,
                parentRootId = "primary:DCIM/Legacy",
            )
            session.checkNow(legacyId)
            waitUntil("granted legacy event queued with unredacted hash") {
                session.ui.pendingCount > 0 && ledgerFile.readText().contains(sha256Hex(unredactedJpeg))
            }
            granted.set(false)
            clock.now = tRevokeAdd + 400_000L
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-lf-1"))
            assertTrue("revoked route flip must deliver without livelock", server.legacyFolderIngestBodies.size > bodiesBeforeRevoke)
            val afterRevokeBody = server.legacyFolderIngestBodies.drop(bodiesBeforeRevoke).joinToString("\n")
            assertTrue(
                "revoked delivery must upload the staged redacted SAF SHA-256",
                afterRevokeBody.contains(sha256Hex(redactedJpeg)),
            )
        } finally {
            session.close()
        }
    }

    /** A session over one folder on the phone, with no journal to ask unless a test delivers to one. */
    private inner class TripFolder {
        private val app = ApplicationProvider.getApplicationContext<Context>()
        val tree: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FTrip")
        val otherTree: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AWork")
        @Volatile var canRead = true
        val ledgerFile = File(temp.newFolder(), "ledger.json")
        private val startMs = 1_795_837_800_000L
        val clock = TestAndroidClock(startMs)
        val provider = FakeSafPhotoProvider(
            temp.newFolder(),
            linkedMapOf("primary:DCIM/Trip" to "Trip", "primary:Work" to "Work"),
        ).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val photos = mapOf("one.jpg" to makeSampleJpeg(orientation = 1), "two.jpg" to makeSampleJpeg(orientation = 6))

        fun openSession() = FoldersSession(
            context = app,
            wishOn = { true },
            setEnabled = { true },
            ownerStopped = { false },
            onQueued = {},
            onChanged = {},
            clock = clock,
            ledgerFile = ledgerFile,
            safFolder = SafFolder(ContentResolver.wrap(provider)) { it == otherTree || (it == tree && canRead) },
            photoSettleMs = 0L,
        )

        fun setUp(session: FoldersSession, server: PlHttpClient): String {
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-trip"))
            session.addFolder(tree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val id = session.ui.folders.single().id
            session.confirm(id, FolderSpan.TODAY)
            waitUntil("folder on") { session.ui.folders.single().mode == FolderMode.ON }
            return id
        }

        fun saveNoteAndPhotos(session: FoldersSession, id: String) {
            val savedMs = startMs + 10_000L
            for ((name, bytes) in photos) {
                provider.put("primary:DCIM/Trip/$name", name, "image/jpeg", bytes, savedMs, flags = 0)
            }
            provider.put("primary:DCIM/Trip/a.md", "a.md", "text/markdown", "# Trip\n".toByteArray(), savedMs, flags = 0)
            clock.now = savedMs + 5_000L
            session.checkNow(id)
            waitUntil("all three waiting") { session.ui.pendingCount == 3 }
            clock.now = savedMs + 400_000L
        }

        /** Twenty notes in [parent]. [onFirst] runs while the first one is read. Returns the ones read so far. */
        fun manyNotes(parent: String, onFirst: () -> Unit): Set<String> {
            val ids = List(20) { "$parent/note-$it.md" }
            val read = Collections.synchronizedSet(LinkedHashSet<String>())
            provider.openHook = { id -> if (id in ids && read.add(id) && read.size == 1) onFirst() }
            for (id in ids) {
                provider.put(id, id.substringAfterLast('/'), "text/markdown", id.toByteArray(), clock.now, 0, parent)
            }
            clock.now += 5_000L
            return read
        }

        fun assertOnlyDetailsOfPhotosSent(server: FakePhotoJournalServer) {
            val sent = server.legacyFolderIngestBodies.joinToString("\n")
            assertTrue("a.md" in sent)
            for ((name, bytes) in photos) {
                assertTrue(name in sent)
                assertFalse("$name was sent whole", sha256Hex(bytes) in sent)
            }
        }
    }

    private fun FoldersSession.modeOf(id: String): FolderMode? = ui.folders.firstOrNull { it.id == id }?.mode

    @Test
    fun turningTheOnlyFolderOffIsSavedOnceItCanBe() {
        val laterLooks = listOf<(FoldersSession) -> Unit>({ it.onForeground(false) }, { it.runCheckBlocking { false } })
        for (lookAgain in laterLooks) {
            val folder = TripFolder()
            var session = folder.openSession()
            try {
                val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
                val blocker = File(folder.ledgerFile.path + ".tmp")
                assertTrue(File(blocker, "in the way").mkdirs())
                session.turnOff(id)
                waitUntil("off and not saved") {
                    session.ui.folders.single().let { it.mode == FolderMode.OFF && it.isChoiceUnsaved }
                }
                assertTrue(blocker.deleteRecursively())
                lookAgain(session)
                waitUntil("saved") { !session.ui.folders.single().isChoiceUnsaved }

                session.close()
                session = folder.openSession()
                session.onProcessStart()
                waitUntil("the saved folder") { session.ui.folders.size == 1 }
                assertEquals(FolderMode.OFF, session.modeOf(id))
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun aFileInUseWaitsForTheNextLookAndOneTheAppMayNotReadGoesByName() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val server = FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false)
            val id = folder.setUp(session, server)
            val inUse = AtomicBoolean(true)
            folder.provider.openHook = { doc ->
                if (doc.endsWith("open.pdf") && inUse.get()) throw FileNotFoundException("in use")
                if (doc.endsWith("private.pdf")) throw SecurityException("not allowed")
            }
            for (name in listOf("open.pdf", "private.pdf")) {
                folder.provider.put("primary:DCIM/Trip/$name", name, "application/pdf", name.toByteArray(), folder.clock.now, flags = 0)
            }
            folder.clock.now += 5_000L
            session.checkNow(id)
            waitUntil("the one that can't be read") { session.ui.pendingCount == 1 }
            inUse.set(false)
            session.checkNow(id)
            waitUntil("both") { session.ui.pendingCount == 2 }
            folder.clock.now += 400_000L
            assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-trip"))
            val sent = server.legacyFolderIngestBodies.joinToString("\n")
            assertTrue("private.pdf" in sent)
            assertFalse(sha256Hex("private.pdf".toByteArray()) in sent)
            assertTrue(sha256Hex("open.pdf".toByteArray()) in sent)
        } finally {
            session.close()
        }
    }

    @Test
    fun offDoesntWaitForTheRestOfALongLook() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
            val read = folder.manyNotes("primary:DCIM/Trip") {
                session.turnOff(id)
                session.onForeground(false)
            }
            session.checkNow(id)
            waitUntil("off") { session.modeOf(id) == FolderMode.OFF }
            assertEquals(1, read.size)
            assertTrue("\"mode\":\"off\"" in folder.ledgerFile.readText())
        } finally {
            session.close()
        }
    }

    @Test
    fun offDoesntWaitForAListingThatReadsEveryFile() {
        val before = PrivateScreens.current
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
            // Once a screen has been private, a listing reads each file, to leave out screenshots of it.
            PrivateScreens.current = PrivateScreens(temp.newFolder()).apply {
                begin("one", 1_000L, 1, ZoneOffset.UTC)
                close("one", 2_000L)
            }
            val read = folder.manyNotes("primary:DCIM/Trip") {
                session.turnOff(id)
                session.onForeground(false)
            }
            session.checkNow(id)
            waitUntil("off") { session.modeOf(id) == FolderMode.OFF }
            assertEquals(1, read.size)
            assertNull(session.ui.folders.single().attention)
        } finally {
            session.close()
            PrivateScreens.current = before
        }
    }

    @Test
    fun offDoesntWaitForAnotherFoldersSetupOnceTheAppIsPutAway() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
            session.addFolder(folder.otherTree)
            waitUntil("second folder") { session.ui.folders.size == 2 }
            val other = session.ui.folders.single { it.id != id }.id
            val readBefore = AtomicInteger(-1)
            val read = folder.manyNotes("primary:Work") {
                session.turnOff(id)
                session.onForeground(false)
            }
            session.setListener { if (session.modeOf(id) == FolderMode.OFF) readBefore.compareAndSet(-1, read.size) }
            session.confirm(other, FolderSpan.ALL)
            waitUntil("off") { readBefore.get() >= 0 }
            assertEquals(1, readBefore.get())
            // The app wasn't ended after all, so the setup goes on.
            waitUntil("second folder on") { session.modeOf(other) == FolderMode.ON }
            assertEquals(FolderMode.OFF, session.modeOf(id))
        } finally {
            session.close()
        }
    }

    @Test
    fun aSetupThatMadeWayForANewPairingDoesntGoOnAfterIt() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            session.addFolder(folder.otherTree)
            waitUntil("folder added") { session.ui.folders.size == 1 }
            val id = session.ui.folders.single().id
            val wasOn = AtomicBoolean(false)
            session.setListener { if (session.modeOf(id) == FolderMode.ON) wasOn.set(true) }
            val isReset = AtomicReference<Boolean>()
            val reset = Thread { isReset.set(session.restartFirstSetup()) }
            folder.manyNotes("primary:Work") {
                reset.start()
                waitUntil("the new pairing waits") { reset.state == Thread.State.TIMED_WAITING }
            }
            session.confirm(id, FolderSpan.ALL)
            waitUntil("the new pairing") { isReset.get() != null }
            assertEquals(true, isReset.get())
            // By the end of this look, the setup that stopped has had its turn too.
            session.runCheckBlocking { false }
            assertEquals(FolderMode.SETTING_UP, session.modeOf(id))
            assertFalse(wasOn.get())
        } finally {
            session.close()
        }
    }

    @Test
    fun offDoesntWaitForAnUpload() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val server = FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false)
            val id = folder.setUp(session, server)
            folder.saveNoteAndPhotos(session, id)
            val slow = object : PlHttpClient by server {
                override fun requestStreaming(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: StreamingBody,
                    maxResponseBytes: Int,
                ): HttpResponse {
                    session.turnOff(id)
                    waitUntil("off while the upload goes") { session.modeOf(id) == FolderMode.OFF }
                    return server.requestStreaming(method, path, headers, body, maxResponseBytes)
                }
            }
            session.deliverStage(slow, { true }, "fp-trip")
            assertEquals(1, server.legacyFolderIngestBodies.size)
            assertEquals(FolderMode.OFF, session.modeOf(id))
            assertTrue("\"mode\":\"off\"" in folder.ledgerFile.readText())
        } finally {
            session.close()
        }
    }

    @Test
    fun turningPhotoChoicesOnWhileAnUploadIsPreparedTakesThePhotosOutOfIt() {
        // Before the second photo is read, and once both were but before the upload leaves.
        for (afterReading in listOf(false, true)) {
            val folder = TripFolder()
            val session = folder.openSession()
            try {
                val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
                folder.saveNoteAndPhotos(session, id)

                val second = "primary:DCIM/Trip/two.jpg"
                val opensBefore = folder.provider.opensFor(second)
                val sender = Thread.currentThread()
                val turnedOn = AtomicBoolean(false)
                folder.provider.queryHook = {
                    val isMoment = !afterReading || folder.provider.opensFor(second) > opensBefore
                    if (Thread.currentThread() === sender && isMoment && turnedOn.compareAndSet(false, true)) {
                        session.optInFolderPhotos(id)
                    }
                }
                val server = FakePhotoJournalServer("dev-trip")
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-trip"))
                assertTrue(turnedOn.get())
                assertEquals(if (afterReading) 1 else 0, folder.provider.opensFor(second) - opensBefore)
                folder.assertOnlyDetailsOfPhotosSent(server)
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun photosSavedOfflineGoAsDetailsOnceTheJournalAnswersInTheSameSession() {
        val folder = TripFolder()
        val server = FakePhotoJournalServer("dev-trip")
        val first = folder.openSession()
        val id = try {
            folder.setUp(first, server)
        } finally {
            first.close()
        }
        val session = folder.openSession()
        try {
            folder.saveNoteAndPhotos(session, id)
            val offline = object : PlHttpClient {
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                    maxResponseBytes: Int,
                ): HttpResponse = throw IOException("offline")
            }
            runCatching { session.deliverStage(offline, { true }, "fp-trip") }
            assertEquals(3, session.ui.pendingCount)
            session.deliverStage(server, { true }, "fp-trip")
            folder.assertOnlyDetailsOfPhotosSent(server)
        } finally {
            session.close()
        }
    }

    @Test
    fun anotherFolderChosenForALostOneIsSetUpOnItsOwn() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
            folder.saveNoteAndPhotos(session, id)
            folder.canRead = false
            session.checkNow(id)
            waitUntil("access lost") { session.ui.folders.single().attention == FolderAttention.PERMISSION_LOST }

            // The two folders share a file name.
            folder.provider.put(
                "primary:Work/a.md", "a.md", "text/markdown", "# Work\n".toByteArray(), folder.clock.now - 60_000L,
                flags = 0, parentRootId = "primary:Work",
            )
            session.regrantFolder(id, folder.otherTree)
            waitUntil("both folders listed") { session.ui.folders.size == 2 }
            val lost = session.ui.folders.first { it.id == id }
            assertEquals(folder.tree.toString(), lost.treeUri)
            assertEquals(FolderAttention.PERMISSION_LOST, lost.attention)
            assertEquals(3, lost.waiting)
            val other = session.ui.folders.first { it.id != id }
            assertEquals(folder.otherTree.toString(), other.treeUri)
            assertEquals(FolderMode.SETTING_UP, other.mode)
            assertEquals(other.id, session.ui.newlyAddedFolderId)

            session.consumeNewlyAddedFolderId()
            folder.canRead = true
            session.regrantFolder(id, folder.tree)
            waitUntil("access back") { session.ui.folders.first { it.id == id }.attention == null }
            assertEquals(2, session.ui.folders.size)
            assertEquals(3, session.ui.folders.first { it.id == id }.waiting)
            assertNull(session.ui.newlyAddedFolderId)
        } finally {
            session.close()
        }
    }

    @Test
    fun aFailedChoiceForALostFolderAddsNothing() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
            folder.saveNoteAndPhotos(session, id)
            session.consumeNewlyAddedFolderId()
            folder.canRead = false
            session.checkNow(id)
            waitUntil("access lost") { session.ui.folders.single().attention == FolderAttention.PERMISSION_LOST }

            // No access to the one chosen, then one that can't be listed, then the lost one itself.
            folder.provider.queryHook = { uri ->
                if (uri.lastPathSegment == "children" && "primary:Work" in uri.pathSegments) throw IllegalStateException("not now")
            }
            val refused = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AElsewhere")
            for ((tree, notice) in listOf(
                refused to FolderPickerNotice.ProviderRefused(null),
                folder.otherTree to FolderPickerNotice.ProviderRefused("Work"),
                folder.tree to FolderPickerNotice.ProviderRefused(null),
            )) {
                session.clearPickerNotice()
                session.regrantFolder(id, tree)
                waitUntil("$tree refused") { session.ui.pickerNotice == notice }
                val lost = session.ui.folders.single()
                assertEquals(id, lost.id)
                assertEquals(FolderAttention.PERMISSION_LOST, lost.attention)
                assertEquals(3, lost.waiting)
                assertNull(session.ui.newlyAddedFolderId)
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun aFileWithNoTimeAtSetupStaysOutWhenItTurnsOutToBeOlder() {
        val folder = TripFolder()
        val session = folder.openSession()
        try {
            val dayMs = 86_400_000L
            folder.provider.put(
                "primary:DCIM/Trip/old.md", "old.md", "text/markdown", "old\n".toByteArray(), folder.clock.now - 10 * dayMs, flags = 0,
            )
            folder.provider.withoutTime = "primary:DCIM/Trip/old.md"
            val id = folder.setUp(session, FakePhotoJournalServer("dev-trip", advertiseFolderPhotos = false))
            folder.provider.withoutTime = null
            folder.saveNoteAndPhotos(session, id)
            assertEquals(3, session.ui.pendingCount)
        } finally {
            session.close()
        }
    }

    @Test
    fun pausedFolderWithholdsScanDetailsSurvivesConfigureRecoveryMidScanAndMidChangesPause() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tNow = 1_795_837_800_000L
        val oldMs = tNow - 600_000L
        val pic1 = makeSampleJpeg(orientation = 1)
        val pic2 = makeSampleJpeg(orientation = 6)

        // (1) Paused folder: configure(paused=true) survives, regrantFolder() recovery flushes /status,
        //     local new photo sends ZERO scan/* requests with ZERO onQueued() spin, and resume + onPauseChanged()
        //     delivers queued changes + pixels cleanly.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPausedWithhold")
            val root = "primary:DCIM/PausedWithhold"
            val provider = FakeSafPhotoProvider(temp.newFolder("paused-withhold"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val ledgerFile = File(temp.newFolder("ledger-paused-withhold"), "ledger.json")
            val appPaused = AtomicBoolean(false)
            val treeGrantHeld = AtomicBoolean(true)
            val queuedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val clock = TestAndroidClock(tNow)
            val server = FakePhotoJournalServer(
                devCid = "sha256:dev-paused",
            )
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { appPaused.get() },
                onQueued = { queuedCount.incrementAndGet() },
                onChanged = {},
                openLiveClient = { server },
                clock = clock,
                ledgerFile = ledgerFile,
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree && treeGrantHeld.get() },
            )
            try {
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-init"))
                session.addFolder(tree)
                waitUntil("folder added") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                waitUntil("folder ON") { session.ui.folders.single().mode == FolderMode.ON }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-1"))
                assertEquals(1, server.scanStartRequests.size)
                assertEquals(1, server.scanFinishRequests.size)
                assertEquals(1, server.photoIngestCalls.size)

                // Pause folder -> Step 4 MUST still flush configure(paused=true) (Step 3a/3b do NOT continue past Step 4).
                server.configureRawBodies.clear()
                server.scanStartRequests.clear()
                server.scanBatchRequests.clear()
                server.scanFinishRequests.clear()
                server.scanChangesRequests.clear()
                server.changesRawBodies.clear()
                server.photoIngestCalls.clear()
                session.pause(folderId)
                waitUntil("folder paused") { session.ui.folders.single().mode == FolderMode.PAUSED }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-pause"))
                assertEquals(
                    linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to true),
                    parseJson(server.configureRawBodies.single()),
                )

                // Lose and regain permission while STILL PAUSED -> POST /status reports revoked then authorized (scan_paused=true), zero scan/*.
                server.statusRequests.clear()
                treeGrantHeld.set(false)
                session.checkNow(folderId)
                waitUntil("permission lost recorded") { session.ui.folders.single().attention == FolderAttention.PERMISSION_LOST }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-lost"))
                assertEquals("revoked", server.statusRequests.last()["access_state"])
                assertEquals(true, server.statusRequests.last()["scan_paused"])

                server.statusRequests.clear()
                queuedCount.set(0)
                treeGrantHeld.set(true)
                session.regrantFolder(folderId, tree)
                waitUntil("permission regranted while paused") {
                    session.ui.folders.single().attention == null && session.ui.folders.single().mode == FolderMode.PAUSED
                }
                assertTrue("PAUSED attention recovery must trigger onQueued()", queuedCount.get() > 0)
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-regrant"))
                assertEquals("authorized", server.statusRequests.last()["access_state"])
                assertEquals(true, server.statusRequests.last()["scan_paused"])
                assertEquals(0, server.scanStartRequests.size)
                assertEquals(0, server.scanChangesRequests.size)

                // Add brand-new photo while PAUSED -> tracked locally (photoScannedCount == 2), ZERO scan/* POSTs, ZERO onQueued() storm!
                clock.now += 120_000L
                provider.put("$root/pic2.jpg", "pic2.jpg", "image/jpeg", pic2, clock.now - 60_000L, flags = 0)
                session.checkNow(folderId)
                waitUntil("paused local walk counts 2 photos") {
                    session.ui.folders.single().photoScannedCount == 2L
                }
                queuedCount.set(0)
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-add"))
                assertEquals(0, server.scanStartRequests.size)
                assertEquals(0, server.scanBatchRequests.size)
                assertEquals(0, server.scanFinishRequests.size)
                assertEquals(0, server.scanChangesRequests.size)
                assertEquals(0, server.photoIngestCalls.size)
                assertEquals("idle paused folder must not loop onQueued()", 0, queuedCount.get())

                // Resume folder while appPaused=true -> configure(paused=false) flushes, still ZERO scan/changes/pixels!
                appPaused.set(true)
                server.configureRawBodies.clear()
                session.resume(folderId)
                waitUntil("folder ON under appPaused") { session.ui.folders.single().mode == FolderMode.ON }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-res-apppaused"))
                assertEquals(
                    linkedMapOf<String, Any?>("folder_id" to folderId, "paused" to false),
                    parseJson(server.configureRawBodies.single()),
                )
                assertEquals(0, server.scanChangesRequests.size)
                assertEquals(0, server.photoIngestCalls.size)

                // Flip appPaused -> false via onPauseChanged() -> onQueued() fires immediately and deliverStage ships queued changes + pixels!
                queuedCount.set(0)
                appPaused.set(false)
                session.onPauseChanged()
                waitUntil("onPauseChanged re-queued withheld changes") { queuedCount.get() > 0 }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-pw-unpaused"))
                assertEquals(1, server.scanChangesRequests.size)
                assertEquals(1, server.photoIngestCalls.size)
            } finally {
                session.close()
            }
        }

        // (2) Pause during setup -> ZERO scan requests, ZERO onQueued() spin, photoScanning=false.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FPauseSetup")
            val root = "primary:DCIM/PauseSetup"
            val provider = FakeSafPhotoProvider(temp.newFolder("pause-setup"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val ledgerFile = File(temp.newFolder("ledger-pause-setup"), "ledger.json")
            val queuedCount = java.util.concurrent.atomic.AtomicInteger(0)
            val server = FakePhotoJournalServer(devCid = "sha256:dev-ps", enforceRangeLifecycle = true, supportsInitialRange = true)
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = { queuedCount.incrementAndGet() },
                onChanged = {},
                openLiveClient = { server },
                clock = TestAndroidClock(tNow),
                ledgerFile = ledgerFile,
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            )
            try {
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ps-init"))
                session.addFolder(tree)
                waitUntil("setup folder added") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                session.pause(folderId)
                waitUntil("setup folder PAUSED") { session.ui.folders.single().mode == FolderMode.PAUSED }
                assertFalse(session.ui.folders.single().photoScanning)
                queuedCount.set(0)
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-ps-1"))
                assertEquals(0, server.scanStartRequests.size)
                assertEquals(0, server.scanBatchRequests.size)
                assertEquals(0, server.scanFinishRequests.size)
                assertEquals("pauseDuringSetup must not trigger onQueued() loop", 0, queuedCount.get())
                assertFalse(session.ui.folders.single().photoScanning)
            } finally {
                session.close()
            }
        }

        // (3) Mid-scan pause (right after scan/start 200 OK) AND non-vacuous >=2-chunk mid-changes pause.
        run {
            val tree = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FMidPause")
            val root = "primary:DCIM/MidPause"
            val provider = FakeSafPhotoProvider(temp.newFolder("mid-pause"), root).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            provider.put("$root/pic1.jpg", "pic1.jpg", "image/jpeg", pic1, oldMs, flags = 0)
            val ledgerFile = File(temp.newFolder("ledger-mid-pause"), "ledger.json")
            val clock = TestAndroidClock(tNow)
            val server = FakePhotoJournalServer(devCid = "sha256:dev-mp", enforceRangeLifecycle = true, supportsInitialRange = true)
            val session = FoldersSession(
                context = app,
                wishOn = { true },
                setEnabled = { true },
                ownerStopped = { false },
                onQueued = {},
                onChanged = {},
                openLiveClient = { server },
                clock = clock,
                ledgerFile = ledgerFile,
                safFolder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
                photoChangesChunkLimit = 2,
            )
            try {
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-mp-init"))
                session.addFolder(tree)
                waitUntil("mid-pause folder added") { session.ui.folders.size == 1 }
                val folderId = session.ui.folders.single().id
                session.confirm(folderId, FolderSpan.LAST_30_DAYS)
                waitUntil("mid-pause folder ON") { session.ui.folders.single().mode == FolderMode.ON }

                // Pause right after scan/start 200 OK -> zero scan/batch and zero scan/finish!
                val pauseOnStart = AtomicBoolean(true)
                server.onScanStartAfterCommitHook = { fid ->
                    if (pauseOnStart.compareAndSet(true, false)) {
                        session.pause(fid)
                        waitUntil("paused mid-scan") { session.ui.folders.single().mode == FolderMode.PAUSED }
                    }
                    null
                }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-mp-scan"))
                assertEquals(1, server.scanStartRequests.size)
                assertEquals("mid-scan pause must stop scan/batch", 0, server.scanBatchRequests.size)
                assertEquals("mid-scan pause must stop scan/finish", 0, server.scanFinishRequests.size)

                // Resume -> full scan completes cleanly.
                server.onScanStartAfterCommitHook = null
                session.resume(folderId)
                waitUntil("resumed after mid-scan") { session.ui.folders.single().mode == FolderMode.ON }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-mp-scan-resume"))
                assertEquals(1, server.scanFinishRequests.size)

                // Add 5 photos with chunkLimit=2 -> 3 chunks planned; pause after chunk 1 returns 200 OK!
                clock.now += 120_000L
                for (idx in 2..6) {
                    val bytes = makeSampleJpeg(orientation = if (idx % 2 == 0) 6 else 1)
                    provider.put("$root/pic$idx.jpg", "pic$idx.jpg", "image/jpeg", bytes, clock.now - 60_000L - (idx * 1000L), flags = 0)
                }
                session.checkNow(folderId)
                waitUntil("5 new photos walked locally") { session.ui.folders.single().photoScannedCount == 6L }
                server.scanChangesRequests.clear()
                server.changesRawBodies.clear()
                val pauseAfterChunk1 = AtomicBoolean(true)
                server.onScanChangesAfterCommitHook = { fid ->
                    if (pauseAfterChunk1.compareAndSet(true, false)) {
                        session.pause(fid)
                        waitUntil("paused mid-changes") { session.ui.folders.single().mode == FolderMode.PAUSED }
                    }
                }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-mp-chg-1"))
                assertEquals("mid-changes pause must stop after chunk 1", 1, server.changesRawBodies.size)

                // Resume -> remaining 2 chunks (3 photos) deliver cleanly!
                server.onScanChangesAfterCommitHook = null
                session.resume(folderId)
                waitUntil("resumed after mid-changes") { session.ui.folders.single().mode == FolderMode.ON }
                assertEquals(FolderStageResult.CLEAN, session.deliverStage(server, { true }, "fp-mp-chg-2"))
                assertEquals("all 3 chunks (2+2+1) delivered after resume", 3, server.changesRawBodies.size)
            } finally {
                session.close()
            }
        }
    }

    private data class FakeCollectionState(
        var interpretation: FolderInterpretation? = null,
        var keepOriginals: Boolean = false,
        var keepOriginalsSinceMs: Long? = null,
        var paused: Boolean = false,
        var facet: String? = null,
        var chosenRange: String? = null,
        var chosenAtMs: Long? = null,
        var scanActive: Boolean = false,
        var scanComplete: Boolean = false,
        var stateWrites: Int = 0,
    )

    private class FakePhotoJournalServer(
        private val devCid: String,
        private val advertiseFolderPhotos: Boolean = true,
        private val advertisedCapabilities: List<String>? = null,
        private val requireFolderPhotosV2Header: Boolean = false,
        private val deliveryMode: PhotoDeliveryMode = PhotoDeliveryMode.ORIGINAL,
        private val enforceRangeLifecycle: Boolean = false,
        private val supportsInitialRange: Boolean = true,
    ) : PlHttpClient {
        val knownCandidates = LinkedHashMap<String, LinkedHashSet<String>>()
        val receivedIds = LinkedHashMap<String, LinkedHashSet<String>>()
        val collections = LinkedHashMap<String, FakeCollectionState>()
        val turnedOffFolders = LinkedHashSet<String>()
        val chosenRanges: Map<String, String>
            get() = collections.mapNotNull { (k, v) -> v.chosenRange?.let { k to it } }.toMap()
        val chosenAtMs: Map<String, Long>
            get() = collections.mapNotNull { (k, v) -> v.chosenAtMs?.let { k to it } }.toMap()
        var serverNowMs: Long = 1_000L
        val photoIngestCalls = CopyOnWriteArrayList<String>()
        val legacyFolderIngestBodies = CopyOnWriteArrayList<String>()
        val nonCopyCalls = CopyOnWriteArrayList<String>()
        val photoRoutePaths = CopyOnWriteArrayList<String>()
        val photoRouteHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val nonPhotoRouteHeaders = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
        val scanStartRequests = CopyOnWriteArrayList<Map<*, *>>()
        val scanStartRawBodies = CopyOnWriteArrayList<String>()
        val scanBatchRequests = CopyOnWriteArrayList<Map<*, *>>()
        val scanFinishRequests = CopyOnWriteArrayList<Map<*, *>>()
        val scanChangesRequests = CopyOnWriteArrayList<Map<*, *>>()
        val changesRawBodies = CopyOnWriteArrayList<String>()
        val configureRequests = CopyOnWriteArrayList<Map<*, *>>()
        val configureRawBodies = CopyOnWriteArrayList<String>()
        val statusRequests = CopyOnWriteArrayList<Map<*, *>>()
        var onScanFinishHook: ((folderId: String) -> Unit)? = null
        var onScanStartBeforeCommitHook: ((folderId: String) -> HttpResponse?)? = null
        var onScanStartAfterCommitHook: ((folderId: String) -> HttpResponse?)? = null
        var onScanChangesAfterCommitHook: ((folderId: String) -> Unit)? = null
        var onAfterScanFinishResponseHook: ((folderId: String) -> Unit)? = null
        var onBeforeConfigureHook: ((folderId: String) -> Unit)? = null
        var onConfigureAfterCommitHook: ((folderId: String) -> HttpResponse?)? = null
        var onWantedHook: ((folderId: String) -> Unit)? = null
        var onWantedResponseOverride: ((folderId: String) -> HttpResponse?)? = null
        var remainingOverride: ((folderId: String) -> Long)? = null
        var onPhotoUploadHook: ((folderId: String, candidateId: String) -> HttpResponse?)? = null

        fun collectionSnapshot(folderId: String): FakeCollectionState? = collections[folderId]?.copy()

        fun simulateDashboardConfirmRange(folderId: String, rangeKey: String, atMs: Long) {
            turnedOffFolders.remove(folderId)
            val st = collections.getOrPut(folderId) { FakeCollectionState(scanComplete = true) }
            st.chosenRange = rangeKey
            st.chosenAtMs = atMs
        }

        fun simulateSourcesSettings(
            folderId: String,
            rangeKey: String? = null,
            chosenAtMs: Long? = null,
            paused: Boolean? = null,
            keepOriginals: Boolean? = null,
            interpretation: FolderInterpretation? = null,
            facet: String? = null,
        ) {
            turnedOffFolders.remove(folderId)
            val st = collections.getOrPut(folderId) { FakeCollectionState(scanComplete = true) }
            if (rangeKey != null) st.chosenRange = rangeKey
            if (chosenAtMs != null) st.chosenAtMs = chosenAtMs
            if (paused != null) st.paused = paused
            if (keepOriginals != null) {
                st.keepOriginals = keepOriginals
                st.keepOriginalsSinceMs = if (keepOriginals) serverNowMs else null
            }
            if (interpretation != null) st.interpretation = interpretation
            if (facet != null) st.facet = facet
        }

        fun simulateSourcesTurnOff(folderId: String) {
            collections.remove(folderId)
            knownCandidates.remove(folderId)
            receivedIds.remove(folderId)
            turnedOffFolders.add(folderId)
        }

        private fun statusJson(folderId: String): Map<String, Any?> {
            val selected = knownCandidates[folderId]?.size?.toLong() ?: 0L
            val received = receivedIds[folderId]?.size?.toLong() ?: 0L
            val st = collections[folderId]
            val chosen = st?.chosenRange
            val state: PhotoCollectionState
            val substate: String
            val estimates: Map<String, CollectionRangeEstimate>
            if (enforceRangeLifecycle) {
                if (folderId in turnedOffFolders) {
                    state = PhotoCollectionState.OFF
                    substate = "off"
                    estimates = emptyMap()
                } else if (st == null) {
                    state = PhotoCollectionState.READY_TO_SET_UP
                    substate = "never_set_up"
                    estimates = emptyMap()
                } else if (chosen == null) {
                    state = PhotoCollectionState.SETTING_UP
                    substate = if (st.scanActive) "scanning" else "choose"
                    estimates = linkedMapOf(
                        "none" to CollectionRangeEstimate(covered = false),
                        "30d" to CollectionRangeEstimate(photos = selected, covered = false),
                        "all" to CollectionRangeEstimate(photos = selected, covered = false),
                    )
                } else {
                    if (st.paused) {
                        state = PhotoCollectionState.PAUSED
                        substate = "paused"
                    } else {
                        state = PhotoCollectionState.ON
                        substate = "steady"
                    }
                    estimates = linkedMapOf(
                        "none" to CollectionRangeEstimate(covered = chosen == "none"),
                        "30d" to CollectionRangeEstimate(photos = selected, covered = chosen == "30d" || chosen == "all"),
                        "all" to CollectionRangeEstimate(photos = selected, covered = chosen == "all"),
                    )
                }
            } else {
                state = PhotoCollectionState.ON
                substate = "ready"
                estimates = emptyMap()
            }
            val effectiveInterp = if (enforceRangeLifecycle) {
                st?.interpretation ?: FolderInterpretation.PERSONAL_PHOTO_COLLECTION
            } else {
                FolderInterpretation.PERSONAL_PHOTO_COLLECTION
            }
            val effectiveKeepOrig = if (enforceRangeLifecycle) {
                st?.keepOriginals ?: false
            } else {
                deliveryMode == PhotoDeliveryMode.ORIGINAL
            }
            val activeSelected = !enforceRangeLifecycle || (folderId !in turnedOffFolders && chosen != null && chosen != "none")
            return PhotoCollectionStatus(
                contractVersion = 1,
                collection = PhotoCollectionRef.Folder(devCid, folderId),
                displayName = folderId,
                state = state,
                substate = substate,
                interpretation = effectiveInterp,
                keepOriginals = effectiveKeepOrig,
                counts = PhotoCollectionCounts(
                    scannedTotal = selected,
                    selected = if (activeSelected) selected else 0L,
                    received = received,
                    waitingOnDevice = if (activeSelected) (selected - received).coerceAtLeast(0L) else 0L,
                ),
                historyEstimates = estimates,
            ).toJsonMap()
        }

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            val bodyText = body?.toString(Charsets.UTF_8).orEmpty()
            if (path.startsWith("/app/devices/ingest/folder/photos/")) {
                photoRoutePaths.add(path)
                photoRouteHeaders.add(path to HashMap(headers))
                if (requireFolderPhotosV2Header && headers["X-Solstone-Folder-Photos"] != "2") {
                    return HttpResponse(
                        404,
                        emptyMap(),
                        toJson(mapOf("reason_code" to "folder_photos_v2_required")).toByteArray(Charsets.UTF_8),
                    )
                }
            } else {
                nonPhotoRouteHeaders.add(path to HashMap(headers))
            }
            return when {
                path == "/api/system/status" -> {
                    val caps = advertisedCapabilities
                        ?: if (advertiseFolderPhotos) listOf("folder", "folder_photos") else listOf("folder")
                    HttpResponse(200, emptyMap(), toJson(mapOf("capabilities" to caps)).toByteArray(Charsets.UTF_8))
                }
                path == "/app/devices/ingest/folder/supported" ->
                    HttpResponse(200, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
                path == "/app/devices/ingest/folder/facets" ->
                    HttpResponse(200, emptyMap(), toJson(mapOf("facets" to emptyList<Any>())).toByteArray(Charsets.UTF_8))
                path == "/app/devices/ingest/folder/estimate" ->
                    HttpResponse(200, emptyMap(), toJson(mapOf("segments" to 1, "days" to 1, "thoughts" to 0)).toByteArray(Charsets.UTF_8))
                path == "/app/devices/ingest/folder/photos/scan/start" -> {
                    val req = parseJson(bodyText) as Map<*, *>
                    scanStartRawBodies.add(bodyText)
                    scanStartRequests.add(req)
                    val fid = req["folder_id"] as String
                    onScanStartBeforeCommitHook?.invoke(fid)?.let { return it }
                    val activate = (req["activate"] as? Boolean) ?: true
                    if (enforceRangeLifecycle) {
                        if (!activate && fid in turnedOffFolders) {
                            return HttpResponse(
                                400,
                                emptyMap(),
                                toJson(mapOf("reason_code" to "invalid_request", "detail" to "photo collection is turned off")).toByteArray(Charsets.UTF_8),
                            )
                        }
                        if (activate) {
                            turnedOffFolders.remove(fid)
                        }
                        val isFresh = collections[fid] == null
                        val st = collections.getOrPut(fid) { FakeCollectionState() }
                        val reqInterp = (req["interpretation"] as? String)?.let { FolderInterpretation.fromWire(it) }
                        if (st.interpretation == null && reqInterp != null) {
                            st.interpretation = reqInterp
                        }
                        val reqKeepOrig = req["keep_originals"] as? Boolean
                        if (reqKeepOrig != null && (!supportsInitialRange || isFresh) && reqKeepOrig != st.keepOriginals) {
                            st.keepOriginals = reqKeepOrig
                            if (reqKeepOrig) st.keepOriginalsSinceMs = serverNowMs
                        }
                        val reqFacet = req["facet"] as? String
                        if (reqFacet != null) {
                            st.facet = reqFacet
                        }
                        st.scanActive = true
                        st.scanComplete = false
                        st.stateWrites += 1
                    }
                    knownCandidates.getOrPut(fid) { LinkedHashSet() }.clear()
                    onScanStartAfterCommitHook?.invoke(fid)?.let { return it }
                    HttpResponse(
                        200,
                        emptyMap(),
                        toJson(mapOf("ok" to true, "collection" to PhotoCollectionRef.Folder(devCid, fid).toJsonMap())).toByteArray(Charsets.UTF_8),
                    )
                }
                path == "/app/devices/ingest/folder/photos/scan/batch" -> {
                    val req = parseJson(bodyText) as Map<*, *>
                    scanBatchRequests.add(req)
                    val fid = req["folder_id"] as String
                    if (enforceRangeLifecycle && fid in turnedOffFolders) {
                        return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "invalid_request", "detail" to "photo collection is turned off")).toByteArray(Charsets.UTF_8))
                    }
                    val cands = req["candidates"] as List<*>
                    val set = knownCandidates.getOrPut(fid) { LinkedHashSet() }
                    for (c in cands) set.add((c as Map<*, *>)["candidate_id"] as String)
                    HttpResponse(200, emptyMap(), toJson(mapOf("ok" to true, "accepted" to cands.size)).toByteArray(Charsets.UTF_8))
                }
                path == "/app/devices/ingest/folder/photos/scan/finish" -> {
                    val req = parseJson(bodyText) as Map<*, *>
                    scanFinishRequests.add(req)
                    val fid = req["folder_id"] as String
                    if (enforceRangeLifecycle && fid in turnedOffFolders) {
                        return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "invalid_request", "detail" to "photo collection is turned off")).toByteArray(Charsets.UTF_8))
                    }
                    collections[fid]?.let {
                        it.scanActive = false
                        it.scanComplete = true
                    }
                    onScanFinishHook?.invoke(fid)
                    val responseBytes = toJson(mapOf("ok" to true, "selection_revision" to "srev-1", "status" to statusJson(fid))).toByteArray(Charsets.UTF_8)
                    onAfterScanFinishResponseHook?.invoke(fid)
                    HttpResponse(200, emptyMap(), responseBytes)
                }
                path == "/app/devices/ingest/folder/photos/scan/changes" -> {
                    val req = parseJson(bodyText) as Map<*, *>
                    changesRawBodies.add(bodyText)
                    scanChangesRequests.add(req)
                    val fid = req["folder_id"] as String
                    if (enforceRangeLifecycle && fid in turnedOffFolders) {
                        return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "invalid_request", "detail" to "photo collection is turned off")).toByteArray(Charsets.UTF_8))
                    }
                    val added = req["added_or_updated"] as? List<*> ?: emptyList<Any?>()
                    val set = knownCandidates.getOrPut(fid) { LinkedHashSet() }
                    for (c in added) set.add((c as Map<*, *>)["candidate_id"] as String)
                    val resp = HttpResponse(
                        200,
                        emptyMap(),
                        toJson(mapOf("ok" to true, "selection_revision" to "srev-2", "status" to statusJson(fid))).toByteArray(Charsets.UTF_8),
                    )
                    onScanChangesAfterCommitHook?.invoke(fid)
                    resp
                }
                path == "/app/devices/ingest/folder/photos/configure" -> {
                    val req = parseJson(bodyText) as Map<*, *>
                    val fid = req["folder_id"] as String
                    onBeforeConfigureHook?.invoke(fid)
                    configureRawBodies.add(bodyText)
                    configureRequests.add(req)
                    if (enforceRangeLifecycle) {
                        val initR = req["initial_range"] as? String
                        val expR = req["range"] as? String
                        val widenR = req["widen_range"] as? String
                        if (supportsInitialRange && initR != null) {
                            if (expR != null || widenR != null || req["turn_off"] == true) {
                                return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "collection_conflicting_range")).toByteArray(Charsets.UTF_8))
                            }
                            if (initR != "none") {
                                return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "collection_unsupported_initial_range")).toByteArray(Charsets.UTF_8))
                            }
                        }
                        if (req["turn_off"] == true) {
                            simulateSourcesTurnOff(fid)
                            return HttpResponse(200, emptyMap(), toJson(statusJson(fid)).toByteArray(Charsets.UTF_8))
                        }
                        if (fid in turnedOffFolders) {
                            return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "invalid_request", "detail" to "photo collection is turned off")).toByteArray(Charsets.UTF_8))
                        }
                        val st = collections[fid]
                            ?: return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "collection_not_set_up")).toByteArray(Charsets.UTF_8))
                        val specified = listOfNotNull(if (supportsInitialRange) initR else null, expR, widenR).size
                        if (specified > 1) {
                            return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "collection_conflicting_range")).toByteArray(Charsets.UTF_8))
                        }
                        val reqInterp = (req["interpretation"] as? String)?.let { FolderInterpretation.fromWire(it) }
                        val effectiveInterp = reqInterp ?: st.interpretation
                        if ((expR != null || widenR != null || (supportsInitialRange && initR != null)) && effectiveInterp == null) {
                            return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "collection_no_interpretation")).toByteArray(Charsets.UTF_8))
                        }
                        if (widenR != null && st.chosenRange == null) {
                            return HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to "collection_no_chosen_range")).toByteArray(Charsets.UTF_8))
                        }

                        var mutated = false
                        if (req.containsKey("facet")) {
                            val rawFacet = req["facet"]
                            if (rawFacet is String) {
                                if (st.facet != rawFacet) {
                                    st.facet = rawFacet
                                    mutated = true
                                }
                            } else if (rawFacet == null && supportsInitialRange) {
                                if (st.facet != null) {
                                    st.facet = null
                                    mutated = true
                                }
                            }
                        }
                        if (reqInterp != null && st.interpretation != reqInterp) {
                            st.interpretation = reqInterp
                            mutated = true
                        }
                        val reqKeepOrig = req["keep_originals"] as? Boolean
                        if (reqKeepOrig != null && st.keepOriginals != reqKeepOrig) {
                            st.keepOriginals = reqKeepOrig
                            st.keepOriginalsSinceMs = if (reqKeepOrig) serverNowMs else null
                            mutated = true
                        }
                        val reqPaused = req["paused"] as? Boolean
                        if (expR != null) {
                            st.chosenRange = expR
                            st.chosenAtMs = serverNowMs
                            if (reqPaused == null) st.paused = false
                            mutated = true
                        }
                        if (widenR != null) {
                            st.chosenRange = widenR
                            if (reqPaused == null) st.paused = false
                            mutated = true
                        }
                        if (supportsInitialRange && initR != null && st.chosenRange == null) {
                            st.chosenRange = "none"
                            st.chosenAtMs = serverNowMs
                            mutated = true
                        }
                        if (reqPaused != null && st.paused != reqPaused) {
                            st.paused = reqPaused
                            mutated = true
                        }
                        if (mutated) {
                            st.stateWrites += 1
                        }
                        onConfigureAfterCommitHook?.invoke(fid)?.let { return it }
                    }
                    HttpResponse(200, emptyMap(), toJson(statusJson(fid)).toByteArray(Charsets.UTF_8))
                }
                path == "/app/devices/ingest/folder/photos/status" -> {
                    val req = parseJson(bodyText) as Map<*, *>
                    statusRequests.add(req)
                    val fid = req["folder_id"] as String
                    val sourceEnabled = (req["source_enabled"] as? Boolean) ?: true
                    if (enforceRangeLifecycle && fid !in turnedOffFolders && sourceEnabled) {
                        collections[fid]?.let { it.stateWrites += 1 }
                    }
                    HttpResponse(200, emptyMap(), toJson(mapOf("ok" to true, "status" to statusJson(fid))).toByteArray(Charsets.UTF_8))
                }
                path.startsWith("/app/devices/ingest/folder/photos/wanted") -> {
                    val fid = Uri.parse("http://local$path").getQueryParameter("folder_id")!!
                    onWantedHook?.invoke(fid)
                    onWantedResponseOverride?.invoke(fid)?.let { return it }
                    val done = receivedIds[fid].orEmpty()
                    val st = collections[fid]
                    val pausedFlag = enforceRangeLifecycle && fid !in turnedOffFolders && (st?.paused == true)
                    val allowWanted = !enforceRangeLifecycle ||
                        (fid !in turnedOffFolders && st != null && !st.paused && st.chosenRange != null && st.chosenRange != "none")
                    val ordered = if (allowWanted) knownCandidates[fid].orEmpty().filter { it !in done } else emptyList()
                    val effDelivery = if (enforceRangeLifecycle) {
                        if (st?.keepOriginals == true) PhotoDeliveryMode.ORIGINAL else PhotoDeliveryMode.PREVIEW_512
                    } else {
                        deliveryMode
                    }
                    val maxBytes = if (effDelivery == PhotoDeliveryMode.ORIGINAL) ORIGINAL_MAX_BYTES else PREVIEW_512_MAX_BYTES
                    val pending = ordered.map { cid ->
                        CollectionWantedItem(
                            candidateId = cid,
                            wantedRevision = "wrev-$fid-$cid",
                            selectionRevision = "srev-1",
                            deliveryMode = effDelivery,
                            maxBytes = maxBytes,
                            reasonKind = "keep",
                        ).toJsonMap()
                    }
                    val remaining = remainingOverride?.invoke(fid) ?: 0L
                    HttpResponse(
                        200,
                        emptyMap(),
                        toJson(
                            mapOf(
                                "collection" to PhotoCollectionRef.Folder(devCid, fid).toJsonMap(),
                                "selection_revision" to "srev-1",
                                "paused" to pausedFlag,
                                "remaining" to remaining,
                                "wanted" to pending,
                            ),
                        ).toByteArray(Charsets.UTF_8),
                    )
                }
                path == "/app/devices/ingest/folder/photos/non-copy" -> {
                    nonCopyCalls.add(bodyText)
                    HttpResponse(200, emptyMap(), toJson(mapOf("ok" to true)).toByteArray(Charsets.UTF_8))
                }
                path == "/app/devices/ingest" -> {
                    if (Regex("\"source\"\\s*:\\s*\"photos\"").containsMatchIn(bodyText)) {
                        val cid = Regex("\"asset_id\"\\s*:\\s*\"([^\"]+)\"").find(bodyText)?.groupValues?.get(1) ?: "unknown"
                        val fid = Regex("\"folder_id\"\\s*:\\s*\"([^\"]+)\"").find(bodyText)?.groupValues?.get(1) ?: "unknown"
                        photoIngestCalls.add("$fid:$cid")
                        onPhotoUploadHook?.invoke(fid, cid)?.let { return it }
                        receivedIds.getOrPut(fid) { LinkedHashSet() }.add(cid)
                        val ack = PixelReceiptAck(
                            collection = PhotoCollectionRef.Folder(devCid, fid),
                            candidateId = cid,
                            wantedRevision = "wrev-$fid-$cid",
                            rendition = RenditionIdentity(
                                renditionKind = RenditionKind.PROVIDER_TRANSFORMED,
                                transformReason = "android_saf_unverified_original",
                            ),
                            clientClass = PixelReceiptClientClass.DELIVERED,
                            receiptId = "rcpt-$fid-$cid",
                        )
                        HttpResponse(
                            200,
                            emptyMap(),
                            toJson(mapOf("status" to "ok", "pixel_receipt_ack" to ack.toJsonMap())).toByteArray(Charsets.UTF_8),
                        )
                    } else {
                        legacyFolderIngestBodies.add(bodyText)
                        HttpResponse(200, emptyMap(), toJson(mapOf("status" to "ok")).toByteArray(Charsets.UTF_8))
                    }
                }
                else -> HttpResponse(404, emptyMap(), "{}".toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun waitUntil(label: String, timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(25)
        }
        assertTrue("timed out waiting for: $label", predicate())
    }

    private fun runEdgeProbes(
        engine: FolderEngine,
        edge: AndroidPhotoEdge,
        mediaLocationAccessNow: Boolean = false,
    ) {
        for (folderId in engine.pendingPhotoWalkFolderIds()) {
            val (walk, reqs) = engine.planPendingPhotoProbes(folderId, mediaLocationAccessNow) ?: continue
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
        val parentRootId: String,
    )

    private class FakeSafPhotoProvider(
        private val dir: File,
        private val roots: Map<String, String>,
    ) : ContentProvider() {
        constructor(dir: File, rootId: String) : this(dir, linkedMapOf(rootId to "Camera"))

        private val docs = LinkedHashMap<String, DocRec>()
        private val perDocOpens = HashMap<String, AtomicInteger>()
        val openCount = AtomicInteger(0)
        @Volatile var queryHook: ((Uri) -> Unit)? = null
        @Volatile var openHook: ((String) -> Unit)? = null
        /** The document listed without its time, as some providers do. */
        @Volatile var withoutTime: String? = null

        private fun DocRec.row(): Array<Any?> =
            arrayOf(id, name, mime, modifiedMs.takeIf { id != withoutTime }, file.length(), flags)

        fun put(
            id: String,
            name: String,
            mime: String,
            bytes: ByteArray,
            modifiedMs: Long,
            flags: Int,
            parentRootId: String = roots.keys.first(),
        ) {
            val safeName = id.replace('/', '_').replace(':', '_')
            val f = File(dir, "$safeName.bin")
            f.writeBytes(bytes)
            docs[id] = DocRec(id, name, mime, f, modifiedMs, flags, parentRootId)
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
            queryHook?.invoke(uri)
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
                last != null && last in roots -> MatrixCursor(cols).apply {
                    addRow(arrayOf<Any?>(last, roots[last], Document.MIME_TYPE_DIR, null, null, 0))
                }
                last == "children" -> MatrixCursor(cols).apply {
                    val parentId = uri.pathSegments.getOrNull(uri.pathSegments.size - 2)
                    for (d in docs.values) {
                        if (roots.size == 1 || d.parentRootId == parentId) {
                            addRow(d.row())
                        }
                    }
                }
                else -> MatrixCursor(cols).apply {
                    val d = docs[last]
                    if (d != null) {
                        addRow(d.row())
                    }
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openFile(uri, mode, null)

        override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            val id = uri.lastPathSegment ?: throw FileNotFoundException("missing id")
            val d = docs[id] ?: throw FileNotFoundException("missing $id")
            openHook?.invoke(id)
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

        private fun injectXmpApp1(jpeg: ByteArray, xmpXml: String): ByteArray {
            val payload = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII) + xmpXml.toByteArray(Charsets.UTF_8)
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

        /**
         * Injects an EXIF APP1 block containing a GPS IFD of identical byte length whether synthetic
         * test coordinates or AOSP zero-filled redacted GPS bytes are written.
         */
        private fun injectGeoExifApp1(jpeg: ByteArray, redactedGps: Boolean): ByteArray {
            val make = "SolCam\u0000".toByteArray(Charsets.US_ASCII)
            val dto = "2026:07:15 09:14:22\u0000".toByteArray(Charsets.US_ASCII)
            val ifd0Count = 4
            val exifOffset = 8 + 2 + ifd0Count * 12 + 4
            val gpsOffset = exifOffset + 2 + 12 + 4
            val dataOffset = gpsOffset + 2 + 4 * 12 + 4
            val makeOff = dataOffset
            val dtoOff = makeOff + make.size + (make.size % 2)
            val gpsLatOff = dtoOff + dto.size + (dto.size % 2)
            val gpsLonOff = gpsLatOff + 24

            val out = ByteArrayOutputStream()
            fun u16(v: Int) { out.write(v and 0xFF); out.write((v ushr 8) and 0xFF) }
            fun u32(v: Int) {
                out.write(v and 0xFF); out.write((v ushr 8) and 0xFF)
                out.write((v ushr 16) and 0xFF); out.write((v ushr 24) and 0xFF)
            }

            out.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0))
            u32(8)
            u16(ifd0Count)
            u16(0x010F); u16(2); u32(make.size); u32(makeOff)
            u16(0x0112); u16(3); u32(1); u16(1); u16(0)
            u16(0x8769); u16(4); u32(1); u32(exifOffset)
            u16(0x8825); u16(4); u32(1); u32(gpsOffset)
            u32(0)
            u16(1)
            u16(0x9003); u16(2); u32(dto.size); u32(dtoOff)
            u32(0)
            // GPS IFD: LatitudeRef, Latitude (3 rationals), LongitudeRef, Longitude (3 rationals)
            u16(4)
            u16(0x0001); u16(2); u32(2); if (redactedGps) u32(0) else { out.write('N'.code); out.write(0); u16(0) }
            u16(0x0002); u16(5); u32(3); u32(gpsLatOff)
            u16(0x0003); u16(2); u32(2); if (redactedGps) u32(0) else { out.write('W'.code); out.write(0); u16(0) }
            u16(0x0004); u16(5); u32(3); u32(gpsLonOff)
            u32(0)
            out.write(make)
            if (make.size % 2 != 0) out.write(0)
            out.write(dto)
            if (dto.size % 2 != 0) out.write(0)
            if (redactedGps) {
                out.write(ByteArray(48))
            } else {
                // 39° 44' 21.12" N (39.7392), 104° 59' 25.08" W (-104.9903)
                u32(39); u32(1); u32(44); u32(1); u32(2112); u32(100)
                u32(104); u32(1); u32(59); u32(1); u32(2508); u32(100)
            }
            val payload = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + out.toByteArray()
            val len = payload.size + 2
            val app1 = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), ((len ushr 8) and 0xFF).toByte(), (len and 0xFF).toByte()) + payload
            return byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + jpeg.copyOfRange(2, jpeg.size)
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
