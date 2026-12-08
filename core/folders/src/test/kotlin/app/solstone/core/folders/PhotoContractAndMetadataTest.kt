// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val EXPECTED_FIXTURE_SHA256 =
    "2caf58096dd5ffb59f1a86d62a800e6ad49c91ae03ec57892f4dc8f54a82bdd7"

class PhotoContractAndMetadataTest {

    // ── AC1: Contract & fixture parity + falsification ──────────────────────

    @Test
    fun canonicalFixtureMatchesPinnedSha256AndRoundTripsEverySection() {
        val stream = javaClass.classLoader!!.getResourceAsStream("photo-collections.json")
        assertNotNull(stream, "photo-collections.json test resource missing")
        val rawBytes = stream.use { it.readBytes() }
        assertEquals(EXPECTED_FIXTURE_SHA256, sha256Hex(rawBytes))

        val root = parseJson(rawBytes.toString(Charsets.UTF_8)) as Map<*, *>
        assertEquals(1, asJsonInt(root["contract_version"]))

        val collections = asJsonList(root["collections"])!!
        assertTrue(collections.size >= 2)
        for (raw in collections) {
            val parsed = PhotoCollectionRef.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, PhotoCollectionRef.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val owners = asJsonList(root["inventories"])!!
        assertTrue(owners.isNotEmpty())
        for (raw in owners) {
            val parsed = InventoryOwner.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, InventoryOwner.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val aliases = asJsonMap(root["source_aliases"])!!
        assertTrue(aliases.size >= 4)
        for ((_, raw) in aliases) {
            val parsed = SourceAlias.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, SourceAlias.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val digests = asJsonList(root["digest_evidence_cases"])!!
        assertTrue(digests.size >= 4)
        for (raw in digests) {
            val caseMap = asJsonMap(raw)!!
            val parsed = DigestEvidence.fromJson(caseMap["evidence"])!!
            parsed.validate()
            assertEquals(parsed, DigestEvidence.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val folderFixtures = asJsonMap(root["folder_selection_fixtures"])!!
        for ((_, groupRaw) in folderFixtures) {
            val groupMap = asJsonMap(groupRaw)!!
            val cands = asJsonList(groupMap["candidates"])!!
            assertTrue(cands.isNotEmpty())
            for (raw in cands) {
                val parsed = FolderPhotoCandidate.fromJson(raw)!!
                parsed.validate()
                assertEquals(parsed, FolderPhotoCandidate.fromJson(parseJson(toJson(parsed.toJsonMap()))))
            }
        }

        val wanted = asJsonList(root["wanted_items"])!!
        assertTrue(wanted.size >= 2)
        for (raw in wanted) {
            val parsed = CollectionWantedItem.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, CollectionWantedItem.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val nonCopies = asJsonList(root["non_copy_reports"])!!
        assertTrue(nonCopies.isNotEmpty())
        for (raw in nonCopies) {
            val parsed = WantedNonCopyReport.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, WantedNonCopyReport.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val metaAcks = asJsonList(root["metadata_acks"])!!
        assertTrue(metaAcks.isNotEmpty())
        for (raw in metaAcks) {
            val metaAck = MetadataAck.fromJson(raw)!!
            metaAck.validate()
            assertFalse(metaAck.releasesPendingPixels)
            assertEquals(metaAck, MetadataAck.fromJson(parseJson(toJson(metaAck.toJsonMap()))))
        }

        val pixelAcks = asJsonList(root["pixel_receipt_acks"])!!
        assertTrue(pixelAcks.size >= 2)
        for (raw in pixelAcks) {
            val parsed = PixelReceiptAck.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, PixelReceiptAck.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val statuses = asJsonList(root["status_snapshots"])!!
        assertTrue(statuses.size >= 2)
        for (raw in statuses) {
            val parsed = PhotoCollectionStatus.fromJson(raw)!!
            parsed.validate()
            assertEquals(parsed, PhotoCollectionStatus.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }

        val compat = asJsonList(root["compatibility_matrix"])!!
        assertTrue(compat.size >= 5)
        for (raw in compat) {
            val parsed = CompatibilityMatrixRow.fromJson(raw)!!
            assertEquals(parsed, CompatibilityMatrixRow.fromJson(parseJson(toJson(parsed.toJsonMap()))))
        }
    }

    @Test
    fun contractValidationRejectsMalformedAcksDigestsAndExtensions() {
        val folderCol = PhotoCollectionRef.Folder(deviceCid = "dev-1", folderId = "camera-1")
        val coord = PhotoSegmentCoordinate(day = "20260715", stream = "folder", segment = "120000_300")

        // MetadataAck with releases_pending_pixels = true is rejected at both parse & validate time.
        val badMetaJson = linkedMapOf(
            "ack_kind" to "metadata_activity",
            "releases_pending_pixels" to true,
            "collection" to folderCol.toJsonMap(),
            "segment" to coord.toJsonMap(),
            "events_accepted" to 1,
            "pending_pixels_remaining" to 1,
        )
        assertNull(MetadataAck.fromJson(badMetaJson))
        assertFailsWith<PhotoContractException> {
            MetadataAck(
                releasesPendingPixels = true,
                collection = folderCol,
                segment = coord,
                eventsAccepted = 1,
                pendingPixelsRemaining = 1,
            ).validate()
        }

        // MetadataAck with wrong ack_kind is rejected.
        val wrongKindMeta = linkedMapOf(
            "ack_kind" to "pixel_receipt",
            "releases_pending_pixels" to false,
            "collection" to folderCol.toJsonMap(),
            "segment" to coord.toJsonMap(),
            "events_accepted" to 1,
            "pending_pixels_remaining" to 0,
        )
        assertNull(MetadataAck.fromJson(wrongKindMeta))

        // DigestEvidence claiming resolved_by_original with sender_reported_original must fail.
        val validSha = "a".repeat(64)
        assertFailsWith<PhotoContractException> {
            DigestEvidence(
                original = OriginalDigest(validSha, 100L, OriginalDigestTrust.SENDER_REPORTED_ORIGINAL),
                resolutionState = IdentityResolutionState.RESOLVED_BY_ORIGINAL,
            ).validate()
        }

        // Invalid SHA-256 fails validation.
        assertFailsWith<PhotoContractException> {
            OriginalDigest("not-a-sha", 10L, OriginalDigestTrust.JOURNAL_VERIFIED_ORIGINAL).validate()
        }

        // Non-finite GPS & rating rejected.
        assertFailsWith<PhotoContractException> {
            FolderPhotoCandidate(
                candidateId = "fp-1",
                itemId = "fp-1",
                relativePath = "a.jpg",
                location = CandidateLocation(latitude = 91.0, longitude = 0.0),
            ).validate()
        }
        assertFailsWith<PhotoContractException> {
            FolderPhotoCandidate(
                candidateId = "fp-1",
                itemId = "fp-1",
                relativePath = "a.jpg",
                rating = RatedValue(Double.NaN, MetadataProvenance.EMBEDDED_XMP),
            ).validate()
        }

        // originalSubmittedFilename accepts only jpg|jpeg|png|webp|gif.
        assertEquals("photo_original.jpg", originalSubmittedFilename("JPG"))
        assertEquals("photo_original.jpeg", originalSubmittedFilename(".jpeg"))
        assertEquals("photo_original.png", originalSubmittedFilename("png"))
        assertEquals("photo_original.webp", originalSubmittedFilename("webp"))
        assertEquals("photo_original.gif", originalSubmittedFilename("gif"))
        assertNull(originalSubmittedFilename("heic"))
        assertNull(originalSubmittedFilename("heif"))
        assertNull(originalSubmittedFilename("tif"))
        assertNull(originalSubmittedFilename("tiff"))
        assertNull(originalSubmittedFilename("bmp"))
        assertNull(originalSubmittedFilename("cr2"))
    }

    // ── AC2: Bounded metadata parsing, sidecars, Takeout, JPEG strip, GPS redaction ──

    @Test
    fun parsesJpegExifDatesCameraGpsAndStripsMetadataSegments() {
        val jpeg = buildSyntheticJpeg(
            width = 1600,
            height = 1200,
            ifd0DateTime = "2026:08:01 11:00:00",
            dateTimeOriginal = "2026:07:15 09:14:22",
            offsetTimeOriginal = "-06:00",
            make = "Pixel",
            model = "Pixel 11 Pro",
            gpsMode = GpsMode.VALID_DENVER,
            xmpText = """<x:xmpmeta><rdf:RDF><rdf:Description xmp:Rating="4" xmp:Label="Green"><dc:description><rdf:Alt><rdf:li>Mountain trail</rdf:li></rdf:Alt></dc:description><dc:subject><rdf:Bag><rdf:li>hike</rdf:li><rdf:li>summer</rdf:li></rdf:Bag></dc:subject></rdf:Description></rdf:RDF></x:xmpmeta>""",
        )

        val meta = inspectStillHeader(jpeg)
        assertNotNull(meta)
        assertEquals(StillFormat.JPEG, meta.format)
        assertEquals(1600, meta.width)
        assertEquals(1200, meta.height)
        assertEquals("Pixel", meta.cameraMake)
        assertEquals("Pixel 11 Pro", meta.cameraModel)
        assertFalse(meta.gpsIfdRedacted)
        assertTrue(meta.headerBytesRead <= MAX_HEADER_READ_BYTES)

        // DateTimeOriginal wins over IFD0 DateTime.
        val ct = meta.captureTime as CaptureTimeEvidence.ExactInstant
        assertEquals("2026-07-15T15:14:22Z", ct.instant)
        assertEquals(-21_600, ct.recordedOffsetSeconds)
        assertEquals(CaptureTimeProvenance.EMBEDDED_EXIF, ct.provenance)

        // Valid Denver GPS parsed accurately.
        val loc = meta.location
        assertNotNull(loc)
        assertTrue(loc.latitude in 39.73..39.75)
        assertTrue(loc.longitude in -105.00..-104.98)

        // Embedded XMP extracted.
        assertEquals(4.0, meta.rating?.value)
        assertEquals("Green", meta.label?.value)
        assertEquals("Mountain trail", meta.caption?.value)
        assertEquals(listOf("hike", "summer"), meta.keywords.map { it.value })

        // JPEG metadata stripping removes APP1..APP15 and COM cleanly.
        assertTrue(jpegHasMetadataSegments(jpeg))
        val stripped = stripJpegMetadata(jpeg)
        assertNotNull(stripped)
        assertFalse(jpegHasMetadataSegments(stripped))
        val afterStrip = inspectStillHeader(stripped)
        assertNotNull(afterStrip)
        assertEquals(1600, afterStrip.width)
        assertEquals(1200, afterStrip.height)
        assertEquals(CaptureTimeEvidence.Missing, afterStrip.captureTime)
        assertNull(afterStrip.location)
    }

    @Test
    fun ifd0DateTimeAloneIsNeverUsedAsCaptureTime() {
        val jpeg = buildSyntheticJpeg(
            width = 800,
            height = 600,
            ifd0DateTime = "2026:08:01 11:00:00",
            dateTimeOriginal = null,
            offsetTimeOriginal = null,
        )
        val meta = inspectStillHeader(jpeg)
        assertNotNull(meta)
        assertEquals(CaptureTimeEvidence.Missing, meta.captureTime)
    }

    @Test
    fun pngTrailingExifAfterLargeIdatIsParsedBySeekingUnderBudget() {
        val exifPayload = buildTiffExif(
            dateTimeOriginal = "2026:05:10 18:30:00",
            offsetTimeOriginal = "+00:00",
            make = "TestCam",
            model = "PNG-1",
            gpsMode = GpsMode.NONE,
        )
        val png = buildSyntheticPngWithLargeIdatAndTrailingExif(
            width = 1024,
            height = 768,
            idatSizeBytes = 1_500_000, // 1.5 MiB IDAT — must be skipped via seek!
            exifPayload = exifPayload,
        )
        val source = CountingSeekableSource(png)
        val meta = inspectStillHeader(source)
        assertNotNull(meta)
        assertEquals(StillFormat.PNG, meta.format)
        assertEquals(1024, meta.width)
        assertEquals(768, meta.height)
        assertEquals("TestCam", meta.cameraMake)
        val ct = meta.captureTime as CaptureTimeEvidence.ExactInstant
        assertEquals("2026-05-10T18:30:00Z", ct.instant)
        assertTrue(
            source.totalBytesRead <= MAX_HEADER_READ_BYTES,
            "expected bounded seek read <= 256 KB, read ${source.totalBytesRead}",
        )
        assertTrue(source.totalBytesRead < 32_768L, "expected tiny seek read, got ${source.totalBytesRead}")
    }

    @Test
    fun heicTrailingMetaAfterLargeMdatIsParsedBySeekingUnderBudget() {
        val exifTiff = buildTiffExif(
            dateTimeOriginal = "2026:06:20 14:05:00",
            offsetTimeOriginal = "-07:00",
            make = "Apple",
            model = "TestHEIC",
            gpsMode = GpsMode.VALID_DENVER,
        )
        val heic = buildSyntheticHeic(
            mdatSizeBytes = 1_200_000,
            exifTiff = exifTiff,
            zeroedLociBox = false,
        )
        val source = CountingSeekableSource(heic)
        val meta = inspectStillHeader(source)
        assertNotNull(meta)
        assertEquals(StillFormat.HEIF, meta.format)
        assertEquals("Apple", meta.cameraMake)
        assertFalse(meta.gpsIfdRedacted)
        assertNotNull(meta.location)
        val ct = meta.captureTime as CaptureTimeEvidence.ExactInstant
        assertEquals("2026-06-20T21:05:00Z", ct.instant)
        assertTrue(source.totalBytesRead <= MAX_HEADER_READ_BYTES)
        assertTrue(source.totalBytesRead < 32_768L)
    }

    @Test
    fun gpsRedactionDetectorDistinguishesZeroedRedactionFromEmptyIfdAndNullIsland() {
        // Positive twin 1: JPEG with AOSP zero-filled GPS rational tags (0/0).
        val redactedJpeg = buildSyntheticJpeg(
            width = 640,
            height = 480,
            dateTimeOriginal = "2026:07:15 09:00:00",
            gpsMode = GpsMode.REDACTED_ZERO_FILLED,
        )
        val redactedMeta = inspectStillHeader(redactedJpeg)!!
        assertTrue(redactedMeta.gpsIfdRedacted, "zero-filled GPS rational tags must flag gpsIfdRedacted")
        assertNull(redactedMeta.location)

        // Positive twin 2: HEIC with zero-filled Exif GPS AND HEIC with zeroed `loci` box.
        val redactedHeicExif = buildSyntheticHeic(
            mdatSizeBytes = 64,
            exifTiff = buildTiffExif(gpsMode = GpsMode.REDACTED_ZERO_FILLED),
            zeroedLociBox = false,
        )
        assertTrue(inspectStillHeader(redactedHeicExif)!!.gpsIfdRedacted)

        val redactedHeicLoci = buildSyntheticHeic(
            mdatSizeBytes = 64,
            exifTiff = buildTiffExif(gpsMode = GpsMode.NONE),
            zeroedLociBox = true,
        )
        assertTrue(inspectStillHeader(redactedHeicLoci)!!.gpsIfdRedacted)

        // Negative twin 1: Empty GPS IFD (count == 0, 6 zero bytes) -> NOT redacted.
        val emptyGpsJpeg = buildSyntheticJpeg(
            width = 640,
            height = 480,
            dateTimeOriginal = "2026:07:15 09:00:00",
            gpsMode = GpsMode.EMPTY_GPS_IFD,
        )
        val emptyGpsMeta = inspectStillHeader(emptyGpsJpeg)!!
        assertFalse(emptyGpsMeta.gpsIfdRedacted, "empty GPS IFD (count == 0) must not false-positive")
        assertNull(emptyGpsMeta.location)

        // Negative twin 2: Valid Null Island (0/1, 0/1, 0/1) -> NOT redacted, parses (0.0, 0.0).
        val nullIslandJpeg = buildSyntheticJpeg(
            width = 640,
            height = 480,
            dateTimeOriginal = "2026:07:15 09:00:00",
            gpsMode = GpsMode.VALID_NULL_ISLAND,
        )
        val nullIslandMeta = inspectStillHeader(nullIslandJpeg)!!
        assertFalse(nullIslandMeta.gpsIfdRedacted, "valid Null Island (0/1) must not false-positive")
        assertNotNull(nullIslandMeta.location)
        assertEquals(0.0, nullIslandMeta.location!!.latitude)
        assertEquals(0.0, nullIslandMeta.location!!.longitude)
    }

    @Test
    fun sidecarPairingTakeoutDetectionAndPackageExclusions() {
        val paired = pairXmpSidecars(
            listOf(
                "solo.jpg",
                "solo.xmp",
                "exact.jpg",
                "exact.jpg.xmp",
                "exact.xmp",
                "ambig.jpg",
                "ambig.cr2",
                "ambig.xmp",
            ),
        )
        assertEquals(SidecarMatch.Unique("solo.xmp"), paired["solo.jpg"])
        assertEquals(SidecarMatch.Unique("exact.jpg.xmp"), paired["exact.jpg"])
        assertEquals(SidecarMatch.Ambiguous, paired["ambig.jpg"])

        // Ambiguous sidecar must suppress all sidecar fields when merging.
        val base = ExtractedPhotoMetadata(format = StillFormat.JPEG)
        val xmpBytes = """<x:xmpmeta><rdf:RDF><rdf:Description xmp:Rating="5" xmp:Label="Red"/></rdf:RDF></x:xmpmeta>""".toByteArray()
        val mergedUnique = mergeSidecarXmp(base, SidecarPairingState.UNIQUE, xmpBytes)
        assertEquals(5.0, mergedUnique.rating?.value)
        assertEquals(MetadataProvenance.SIDECAR_XMP, mergedUnique.rating?.provenance)
        val mergedAmbig = mergeSidecarXmp(base, SidecarPairingState.AMBIGUOUS, xmpBytes)
        assertNull(mergedAmbig.rating)
        assertNull(mergedAmbig.label)

        // Package directory exclusions.
        assertTrue(isPhotoLibraryPackageDir("Photos Library.photoslibrary"))
        assertTrue(isPhotoLibraryPackagePath("nested/Catalog.lrdata/previews/a.jpg"))
        assertFalse(isPhotoLibraryPackagePath("DCIM/Camera/IMG_0001.jpg"))

        // Google Takeout detection vs ordinary JSON.
        assertNull(detectRecognizedExport(listOf("IMG_1.jpg", "notes.json", "metadata.json")))
        val takeout = detectRecognizedExport(
            listOf(
                "Takeout/Google Photos/Photos from 2025/IMG_001.jpg",
                "Takeout/Google Photos/Photos from 2025/IMG_001.jpg.supplemental-metadata.json",
            ),
        )
        assertNotNull(takeout)
        assertEquals("google_takeout", takeout.kind)
    }

    // ── AC3: Android camera allowlist & both screenshot subtrees ────────────

    @Test
    fun androidCameraAllowlistAndScreenshotSubtreesAcrossPrimarySdAndCloud() {
        val primaryDcimTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM"
        val primaryCameraTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
        val sdDcimTree = "content://com.android.externalstorage.documents/tree/1A2B-3C4D%3ADCIM"
        val cloudCameraTree = "content://com.example.cloud.documents/tree/primary%3ADCIM%2FCamera"

        // Trusted camera folders on ExternalStorageProvider (primary & SD card).
        assertEquals(
            FolderOriginSignal.TRUSTED_CAMERA_FOLDER,
            androidFolderOriginSignal(primaryCameraTree, "primary:DCIM/Camera", "PXL_20260715_120000.jpg"),
        )
        assertEquals(
            FolderOriginSignal.TRUSTED_CAMERA_FOLDER,
            androidFolderOriginSignal(primaryDcimTree, "primary:DCIM", "Camera/IMG_0001.jpg"),
        )
        assertEquals(
            FolderOriginSignal.TRUSTED_CAMERA_FOLDER,
            androidFolderOriginSignal(sdDcimTree, "1A2B-3C4D:DCIM", "100ANDRO/DSC_0001.jpg"),
        )
        assertEquals(
            FolderOriginSignal.TRUSTED_CAMERA_FOLDER,
            androidFolderOriginSignal(sdDcimTree, "1A2B-3C4D:DCIM", "100MEDIA/IMG_0001.jpg"),
        )

        // Strict allowlist rejections under DCIM/ and on non-ExternalStorageProvider URIs.
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(primaryDcimTree, "primary:DCIM", "Screenshots/Screenshot_1.png"),
        )
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(primaryDcimTree, "primary:DCIM", "Instagram/IMG_1.jpg"),
        )
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(primaryDcimTree, "primary:DCIM", "WhatsApp/IMG_1.jpg"),
        )
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(primaryDcimTree, "primary:DCIM", "Shared/IMG_1.jpg"),
        )
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(cloudCameraTree, "primary:DCIM/Camera", "IMG_0001.jpg"),
        )
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(
                "content://com.android.externalstorage.documents/tree/primary%3APictures",
                "primary:Pictures",
                "Screenshots/shot.png",
            ),
        )

        // Screenshot subtree detection across both Samsung (DCIM/Screenshots) and Pixel (Pictures/Screenshots).
        assertTrue(isAndroidScreenshotSubtree("primary:DCIM", "Screenshots/shot.png"))
        assertTrue(isAndroidScreenshotSubtree("primary:DCIM/Screenshots", "shot.png"))
        assertTrue(isAndroidScreenshotSubtree("primary:Pictures", "Screenshots/shot.png"))
        assertTrue(isAndroidScreenshotSubtree("primary:Pictures/Screenshots", "shot.png"))
        assertTrue(isAndroidScreenshotSubtree("1A2B-3C4D:DCIM", "Screenshots/nested/shot.png"))
        assertFalse(isAndroidScreenshotSubtree("primary:DCIM/Camera", "IMG_0001.jpg"))

        // Suggested interpretation: PERSONAL_PHOTO_COLLECTION ONLY for DCIM/Camera on ExternalStorageProvider.
        assertEquals(
            FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            suggestFolderInterpretation(primaryCameraTree, "primary:DCIM/Camera"),
        )
        assertEquals(
            FolderInterpretation.MIXED,
            suggestFolderInterpretation(primaryDcimTree, "primary:DCIM"),
        )
        assertEquals(
            FolderInterpretation.MIXED,
            suggestFolderInterpretation(cloudCameraTree, "primary:DCIM/Camera"),
        )
        // Nested Downloads/DCIM/Camera MUST NOT receive TRUSTED_CAMERA_FOLDER.
        assertEquals(
            FolderOriginSignal.NONE,
            androidFolderOriginSignal(
                "content://com.android.externalstorage.documents/tree/primary%3ADownloads",
                "primary:Downloads",
                "DCIM/Camera/IMG_0001.jpg",
            ),
        )
    }

    @Test
    fun heifIinfOverflowGuardTrailingBytesAndGpsAuxiliaryZeroRational() {
        // 1. Crafted HEIF iinf box with 0x7FFF_FFFF entry size must never throw ArrayIndexOutOfBoundsException.
        val malformedIinf = ByteArrayOutputStream().apply {
            write(byteArrayOf(0, 0, 0, 0, 0, 1)) // version=0, flags=0, count=1
            writeU32BE(0x7FFF_FFFF) // Int.MAX_VALUE would overflow signed Int when added to pos=6
            write("infe".toByteArray(Charsets.US_ASCII))
            write(ByteArray(16))
        }.toByteArray()
        val ftyp = bmffBox("ftyp", "heic\u0000\u0000\u0000\u0000mif1heic".toByteArray(Charsets.US_ASCII))
        val ispePayload = ByteArrayOutputStream().apply {
            write(ByteArray(4))
            writeU32BE(800)
            writeU32BE(600)
        }.toByteArray()
        val iprp = bmffBox("iprp", bmffBox("ipco", bmffBox("ispe", ispePayload)))
        val meta = bmffBox("meta", ByteArray(4) + bmffBox("iinf", malformedIinf) + iprp)
        val craftedHeic = ftyp + meta
        val parsedCrafted = inspectStillHeader(craftedHeic)
        assertNotNull(parsedCrafted)
        assertEquals(800, parsedCrafted.width)
        assertEquals(600, parsedCrafted.height)

        // 2. Valid HEIC with appended trailing Motion-Photo / vendor bytes after mdat must still parse.
        val validHeicWithTrailer = buildSyntheticHeic(
            mdatSizeBytes = 128,
            exifTiff = buildTiffExif(dateTimeOriginal = "2026:07:15 09:14:22"),
            zeroedLociBox = false,
        ) + byteArrayOf(0x00, 0x00, 0x00, 0x01, 'j'.code.toByte(), 'u'.code.toByte(), 'n'.code.toByte(), 'k'.code.toByte()) +
            ByteArray(24) { 0xFF.toByte() }
        val parsedTrailer = inspectStillHeader(validHeicWithTrailer)
        assertNotNull(parsedTrailer)
        assertEquals(StillFormat.HEIF, parsedTrailer.format)
        assertEquals(1600, parsedTrailer.width)
        assertEquals(1200, parsedTrailer.height)

        // 3. Valid lat/lon paired with an unset 0/0 GPSAltitude must NOT false-positive gpsIfdRedacted.
        val validWithZeroAlt = buildSyntheticJpeg(gpsMode = GpsMode.VALID_DENVER_WITH_ZERO_ALTITUDE)
        val altMeta = inspectStillHeader(validWithZeroAlt)!!
        assertNotNull(altMeta.location)
        assertFalse(altMeta.gpsIfdRedacted)

        // 4. Screenshot EXIF UserComment without camera make/model sets hasScreenshotMark = true.
        val markedShot = buildSyntheticJpeg(make = null, model = null, userComment = "Screenshot")
        val shotMeta = inspectStillHeader(markedShot)!!
        assertTrue(shotMeta.hasScreenshotMark)

        // 5. GPS-ASCII-only zero-filled tags (e.g. AOSP redacting GPSLatitudeRef/GPSMapDatum/GPSDateStamp without rationals)
        //    and zero-filled APP1 XMP segments MUST both be flagged as gpsIfdRedacted = true.
        val asciiRedacted = buildSyntheticJpeg(gpsMode = GpsMode.REDACTED_ASCII_ONLY)
        val asciiMeta = inspectStillHeader(asciiRedacted)!!
        assertTrue(asciiMeta.gpsIfdRedacted)
        assertNull(asciiMeta.location)

        val rawPlain = buildSyntheticJpeg(gpsMode = GpsMode.NONE)
        val zeroApp1Payload = ByteArray(128) // all 0x00 (Samsung/OEM FUSE APP1 XMP zero-fill)
        val zeroApp1Seg = ByteArrayOutputStream().apply {
            write(0xFF); write(0xE1)
            val len = 2 + zeroApp1Payload.size
            write((len ushr 8) and 0xFF); write(len and 0xFF)
            write(zeroApp1Payload)
        }.toByteArray()
        val xmpZeroedJpeg = rawPlain.copyOfRange(0, 2) + zeroApp1Seg + rawPlain.copyOfRange(2, rawPlain.size)
        val xmpZeroMeta = inspectStillHeader(xmpZeroedJpeg)!!
        assertTrue(xmpZeroMeta.gpsIfdRedacted)

        val xmpNulWiped = buildSyntheticJpeg(
            gpsMode = GpsMode.NONE,
            xmpText = "<x:xmpmeta><rdf:RDF><rdf:Description exif:GPSLatitude=\"\u0000\u0000\u0000\u0000\u0000\u0000\"/></rdf:RDF></x:xmpmeta>",
        )
        assertTrue(inspectStillHeader(xmpNulWiped)!!.gpsIfdRedacted)
    }
}

private fun bmffBox(type: String, payload: ByteArray): ByteArray = ByteArrayOutputStream().apply {
    writeU32BE(8 + payload.size)
    write(type.toByteArray(Charsets.US_ASCII))
    write(payload)
}.toByteArray()

// ── Synthetic binary image builders for deterministic pure-JVM tests ────────

internal enum class GpsMode {
    NONE,
    VALID_DENVER,
    VALID_DENVER_WITH_ZERO_ALTITUDE,
    VALID_NULL_ISLAND,
    EMPTY_GPS_IFD,
    REDACTED_ZERO_FILLED,
    REDACTED_ASCII_ONLY,
}

private class CountingSeekableSource(private val data: ByteArray) : SeekableByteSource {
    var totalBytesRead: Long = 0L
        private set

    override val length: Long get() = data.size.toLong()

    override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, count: Int): Int {
        if (offset < 0 || offset >= data.size) return -1
        val avail = minOf(count, data.size - offset.toInt())
        System.arraycopy(data, offset.toInt(), dest, destOffset, avail)
        totalBytesRead += avail.toLong()
        return avail
    }
}

internal fun buildSyntheticJpeg(
    width: Int = 640,
    height: Int = 480,
    ifd0DateTime: String? = null,
    dateTimeOriginal: String? = "2026:07:15 09:14:22",
    offsetTimeOriginal: String? = "-06:00",
    make: String? = "SolCam",
    model: String? = "ModelX",
    gpsMode: GpsMode = GpsMode.NONE,
    xmpText: String? = null,
    userComment: String? = null,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))

    // APP1 Exif
    val tiff = buildTiffExif(ifd0DateTime, dateTimeOriginal, offsetTimeOriginal, make, model, gpsMode, userComment)
    val exifHeader = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
    val app1Len = 2 + exifHeader.size + tiff.size
    out.write(0xFF)
    out.write(0xE1)
    out.write((app1Len ushr 8) and 0xFF)
    out.write(app1Len and 0xFF)
    out.write(exifHeader)
    out.write(tiff)

    // Optional APP1 XMP
    if (xmpText != null) {
        val xmpPrefix = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
        val xmpBytes = xmpText.toByteArray(Charsets.UTF_8)
        val len = 2 + xmpPrefix.size + xmpBytes.size
        out.write(0xFF)
        out.write(0xE1)
        out.write((len ushr 8) and 0xFF)
        out.write(len and 0xFF)
        out.write(xmpPrefix)
        out.write(xmpBytes)
    }

    // SOF0 with width & height
    out.write(0xFF)
    out.write(0xC0)
    out.write(0x00)
    out.write(0x0B)
    out.write(0x08) // precision
    out.write((height ushr 8) and 0xFF)
    out.write(height and 0xFF)
    out.write((width ushr 8) and 0xFF)
    out.write(width and 0xFF)
    out.write(0x01)
    out.write(0x01)
    out.write(0x11)
    out.write(0x00)

    // SOS + minimal scan + EOI
    out.write(byteArrayOf(0xFF.toByte(), 0xDA.toByte(), 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x00, 0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

private fun buildTiffExif(
    ifd0DateTime: String? = null,
    dateTimeOriginal: String? = null,
    offsetTimeOriginal: String? = null,
    make: String? = null,
    model: String? = null,
    gpsMode: GpsMode = GpsMode.NONE,
    userComment: String? = null,
): ByteArray {
    // Little-endian TIFF header: "II", 42, IFD0 offset = 8
    val buf = ByteArrayOutputStream()
    val payload = ByteArrayOutputStream()

    data class Entry(val tag: Int, val type: Int, val count: Int, val inlineOrDeferred: ByteArray, val isDeferredOffset: Boolean = false)

    // Build Exif sub-IFD entries first if needed.
    val exifEntries = ArrayList<Entry>()
    if (dateTimeOriginal != null) {
        val b = (dateTimeOriginal + "\u0000").toByteArray(Charsets.US_ASCII)
        exifEntries.add(Entry(0x9003, 2, b.size, b, b.size > 4))
    }
    if (offsetTimeOriginal != null) {
        val b = (offsetTimeOriginal + "\u0000").toByteArray(Charsets.US_ASCII)
        exifEntries.add(Entry(0x9011, 2, b.size, b, b.size > 4))
    }
    if (userComment != null) {
        val b = ("ASCII\u0000\u0000\u0000" + userComment).toByteArray(Charsets.US_ASCII)
        exifEntries.add(Entry(0x9286, 7, b.size, b, b.size > 4))
    }

    // Build GPS sub-IFD entries if needed.
    val gpsEntries = ArrayList<Entry>()
    val includeGpsIfd = gpsMode != GpsMode.NONE
    when (gpsMode) {
        GpsMode.NONE, GpsMode.EMPTY_GPS_IFD -> Unit
        GpsMode.VALID_DENVER -> {
            gpsEntries.add(Entry(0x0001, 2, 2, byteArrayOf('N'.code.toByte(), 0, 0, 0), false))
            gpsEntries.add(Entry(0x0002, 5, 3, rationalsLE(39, 1, 44, 1, 21, 1), true))
            gpsEntries.add(Entry(0x0003, 2, 2, byteArrayOf('W'.code.toByte(), 0, 0, 0), false))
            gpsEntries.add(Entry(0x0004, 5, 3, rationalsLE(104, 1, 59, 1, 25, 1), true))
        }
        GpsMode.VALID_DENVER_WITH_ZERO_ALTITUDE -> {
            gpsEntries.add(Entry(0x0001, 2, 2, byteArrayOf('N'.code.toByte(), 0, 0, 0), false))
            gpsEntries.add(Entry(0x0002, 5, 3, rationalsLE(39, 1, 44, 1, 21, 1), true))
            gpsEntries.add(Entry(0x0003, 2, 2, byteArrayOf('W'.code.toByte(), 0, 0, 0), false))
            gpsEntries.add(Entry(0x0004, 5, 3, rationalsLE(104, 1, 59, 1, 25, 1), true))
            gpsEntries.add(Entry(0x0006, 5, 1, ByteArray(8), true)) // 0/0 unset GPSAltitude
        }
        GpsMode.VALID_NULL_ISLAND -> {
            gpsEntries.add(Entry(0x0001, 2, 2, byteArrayOf('N'.code.toByte(), 0, 0, 0), false))
            gpsEntries.add(Entry(0x0002, 5, 3, rationalsLE(0, 1, 0, 1, 0, 1), true))
            gpsEntries.add(Entry(0x0003, 2, 2, byteArrayOf('E'.code.toByte(), 0, 0, 0), false))
            gpsEntries.add(Entry(0x0004, 5, 3, rationalsLE(0, 1, 0, 1, 0, 1), true))
        }
        GpsMode.REDACTED_ZERO_FILLED -> {
            gpsEntries.add(Entry(0x0001, 2, 2, byteArrayOf(0, 0, 0, 0), false))
            gpsEntries.add(Entry(0x0002, 5, 3, ByteArray(24), true)) // 0/0, 0/0, 0/0 (AOSP zero-fill)
            gpsEntries.add(Entry(0x0003, 2, 2, byteArrayOf(0, 0, 0, 0), false))
            gpsEntries.add(Entry(0x0004, 5, 3, ByteArray(24), true))
        }
        GpsMode.REDACTED_ASCII_ONLY -> {
            gpsEntries.add(Entry(0x0001, 2, 2, ByteArray(4), false)) // GPSLatitudeRef zeroed
            gpsEntries.add(Entry(0x0003, 2, 2, ByteArray(4), false)) // GPSLongitudeRef zeroed
            gpsEntries.add(Entry(0x0012, 2, 7, ByteArray(7), true))  // GPSMapDatum zeroed
            gpsEntries.add(Entry(0x001D, 2, 11, ByteArray(11), true)) // GPSDateStamp zeroed
        }
    }

    val ifd0Entries = ArrayList<Entry>()
    if (make != null) {
        val b = (make + "\u0000").toByteArray(Charsets.US_ASCII)
        ifd0Entries.add(Entry(0x010F, 2, b.size, b, b.size > 4))
    }
    if (model != null) {
        val b = (model + "\u0000").toByteArray(Charsets.US_ASCII)
        ifd0Entries.add(Entry(0x0110, 2, b.size, b, b.size > 4))
    }
    if (ifd0DateTime != null) {
        val b = (ifd0DateTime + "\u0000").toByteArray(Charsets.US_ASCII)
        ifd0Entries.add(Entry(0x0132, 2, b.size, b, b.size > 4))
    }
    val hasExifIfd = exifEntries.isNotEmpty()
    val ifd0Count = ifd0Entries.size + (if (hasExifIfd) 1 else 0) + (if (includeGpsIfd) 1 else 0)
    val ifd0Size = 2 + ifd0Count * 12 + 4
    val exifIfdOffset = 8 + ifd0Size
    val exifIfdSize = if (hasExifIfd) 2 + exifEntries.size * 12 + 4 else 0
    val gpsIfdOffset = exifIfdOffset + exifIfdSize
    val gpsIfdSize = if (includeGpsIfd) 2 + gpsEntries.size * 12 + 4 else 0
    val dataStartOffset = gpsIfdOffset + gpsIfdSize

    fun writeIfd(entries: List<Entry>, extraPointers: List<Pair<Int, Int>>) {
        val total = entries.size + extraPointers.size
        buf.writeU16LE(total)
        for (e in entries) {
            buf.writeU16LE(e.tag)
            buf.writeU16LE(e.type)
            buf.writeU32LE(e.count)
            if (e.isDeferredOffset) {
                val off = dataStartOffset + payload.size()
                payload.write(e.inlineOrDeferred)
                if (e.inlineOrDeferred.size % 2 != 0) payload.write(0)
                buf.writeU32LE(off)
            } else {
                val padded = ByteArray(4)
                System.arraycopy(e.inlineOrDeferred, 0, padded, 0, minOf(4, e.inlineOrDeferred.size))
                buf.write(padded)
            }
        }
        for ((tag, ptr) in extraPointers) {
            buf.writeU16LE(tag)
            buf.writeU16LE(4) // LONG
            buf.writeU32LE(1)
            buf.writeU32LE(ptr)
        }
        buf.writeU32LE(0) // next IFD = 0
    }

    // Header
    buf.write(byteArrayOf('I'.code.toByte(), 'I'.code.toByte(), 42, 0))
    buf.writeU32LE(8)

    val extra = ArrayList<Pair<Int, Int>>()
    if (hasExifIfd) extra.add(0x8769 to exifIfdOffset)
    if (includeGpsIfd) extra.add(0x8825 to gpsIfdOffset)
    writeIfd(ifd0Entries, extra)
    if (hasExifIfd) writeIfd(exifEntries, emptyList())
    if (includeGpsIfd) writeIfd(gpsEntries, emptyList())
    buf.write(payload.toByteArray())
    return buf.toByteArray()
}

private fun rationalsLE(vararg numsAndDens: Int): ByteArray {
    val bb = ByteBuffer.allocate(numsAndDens.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    for (v in numsAndDens) bb.putInt(v)
    return bb.array()
}

private fun ByteArrayOutputStream.writeU16LE(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
}

private fun ByteArrayOutputStream.writeU32LE(v: Int) {
    write(v and 0xFF)
    write((v ushr 8) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 24) and 0xFF)
}

private fun ByteArrayOutputStream.writeU32BE(v: Int) {
    write((v ushr 24) and 0xFF)
    write((v ushr 16) and 0xFF)
    write((v ushr 8) and 0xFF)
    write(v and 0xFF)
}

private fun buildSyntheticPngWithLargeIdatAndTrailingExif(
    width: Int,
    height: Int,
    idatSizeBytes: Int,
    exifPayload: ByteArray,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))

    fun writeChunk(type: String, data: ByteArray) {
        out.writeU32BE(data.size)
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(data)
        out.writeU32BE(0) // CRC (not validated by header scanner)
    }

    val ihdr = ByteArrayOutputStream().apply {
        writeU32BE(width)
        writeU32BE(height)
        write(byteArrayOf(8, 2, 0, 0, 0))
    }.toByteArray()
    writeChunk("IHDR", ihdr)
    writeChunk("IDAT", ByteArray(idatSizeBytes))
    writeChunk("eXIf", exifPayload)
    writeChunk("IEND", ByteArray(0))
    return out.toByteArray()
}

private fun buildSyntheticHeic(
    mdatSizeBytes: Int,
    exifTiff: ByteArray,
    zeroedLociBox: Boolean,
): ByteArray {
    fun box(type: String, body: ByteArray): ByteArray = ByteArrayOutputStream().apply {
        writeU32BE(8 + body.size)
        write(type.toByteArray(Charsets.US_ASCII))
        write(body)
    }.toByteArray()

    val ftyp = box(
        "ftyp",
        "heic".toByteArray(Charsets.US_ASCII) +
            byteArrayOf(0, 0, 0, 0) +
            "mif1heic".toByteArray(Charsets.US_ASCII),
    )

    // Exif item stored inside mdat at offset 0 of mdat payload: [4-byte tiff_hdr_offset=0] + exifTiff
    val exifItem = ByteArrayOutputStream().apply {
        writeU32BE(0)
        write(exifTiff)
    }.toByteArray()
    val mdatBody = ByteArray(maxOf(mdatSizeBytes, exifItem.size))
    System.arraycopy(exifItem, 0, mdatBody, 0, exifItem.size)
    val mdat = box("mdat", mdatBody)
    val exifItemFileOffset = ftyp.size + 8 // start of mdat payload

    // iinf with 1 infe (version 2, itemId = 2, itemType = "Exif")
    val infeBody = ByteArrayOutputStream().apply {
        write(byteArrayOf(2, 0, 0, 0)) // version 2, flags 0
        write(byteArrayOf(0, 2)) // item_id = 2
        write(byteArrayOf(0, 0)) // protection = 0
        write("Exif".toByteArray(Charsets.US_ASCII))
        write(0)
    }.toByteArray()
    val iinfBody = ByteArrayOutputStream().apply {
        write(byteArrayOf(0, 0, 0, 0)) // version 0
        write(byteArrayOf(0, 1)) // entry count = 1
        write(box("infe", infeBody))
    }.toByteArray()
    val iinf = box("iinf", iinfBody)

    // iloc (version 0, offset_size=4, length_size=4, base_offset_size=0, item_count=1)
    val ilocBody = ByteArrayOutputStream().apply {
        write(byteArrayOf(0, 0, 0, 0)) // version 0, flags 0
        write(0x44) // offset_size=4, length_size=4
        write(0x00) // base_offset_size=0, reserved=0
        write(byteArrayOf(0, 1)) // item_count = 1
        write(byteArrayOf(0, 2)) // item_id = 2
        write(byteArrayOf(0, 0)) // data_reference_index = 0
        write(byteArrayOf(0, 1)) // extent_count = 1
        writeU32BE(exifItemFileOffset)
        writeU32BE(exifItem.size)
    }.toByteArray()
    val iloc = box("iloc", ilocBody)

    val ispeBody = ByteArrayOutputStream().apply {
        write(byteArrayOf(0, 0, 0, 0)) // version + flags
        writeU32BE(1600)
        writeU32BE(1200)
    }.toByteArray()
    val iprp = box("iprp", box("ipco", box("ispe", ispeBody)))

    val metaChildren = ByteArrayOutputStream().apply {
        write(byteArrayOf(0, 0, 0, 0)) // full-box version + flags
        write(iinf)
        write(iloc)
        write(iprp)
        if (zeroedLociBox) {
            write(box("loci", ByteArray(16)))
        }
    }.toByteArray()
    val meta = box("meta", metaChildren)

    return ByteArrayOutputStream().apply {
        write(ftyp)
        write(mdat)
        write(meta)
    }.toByteArray()
}
