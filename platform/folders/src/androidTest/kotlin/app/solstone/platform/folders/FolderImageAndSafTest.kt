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
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.folders.StagedPartPayload
import app.solstone.core.folders.prepareFolderUpload
import app.solstone.core.folders.buildFolderMultipartBody
import app.solstone.core.folders.mediaTypeForPartName
import app.solstone.core.folders.FileExistence
import app.solstone.core.folders.BeginSetupResult
import app.solstone.core.folders.ConfirmResult
import app.solstone.core.folders.DeliveryMode
import app.solstone.core.folders.FileKind
import app.solstone.core.folders.FolderClock
import app.solstone.core.folders.FolderEngine
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderScreenshotCache
import app.solstone.core.screenshots.PrivateScreens
import java.time.ZoneOffset
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.SupportedList
import app.solstone.core.folders.WalkOutcome
import app.solstone.core.folders.sha256Hex
import app.solstone.core.screenshots.SCREENSHOT_HEAD_BYTES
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
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.CRC32

@RunWith(AndroidJUnit4::class)
class FolderImageAndSafTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun imageConverterProducesValidPngForScreenshotAndJpegForPhoto() {
        val src = temp.newFile("sample.png")
        val bmp = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        FileOutputStream(src).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()

        val shotOut = File(temp.root, "c_01.png")
        assertTrue(FolderImageConverter.convert(src, "png", FileKind.SCREENSHOT, shotOut))
        assertTrue(shotOut.isFile && shotOut.length() > 8L)
        val shotBytes = shotOut.readBytes()
        assertEquals(0x89.toByte(), shotBytes[0])
        assertEquals('P'.code.toByte(), shotBytes[1])

        val photoOut = File(temp.root, "c_02.jpg")
        assertTrue(FolderImageConverter.convert(src, "png", FileKind.PHOTO, photoOut))
        assertTrue(photoOut.isFile && photoOut.length() > 4L)
        val decoded = BitmapFactory.decodeFile(photoOut.absolutePath)
        assertNotNull(decoded)
        assertEquals(16, decoded!!.width)
        assertEquals(12, decoded.height)
        decoded.recycle()
    }

    @Test
    fun imageConverterRejectsOversizedPixelBudget() {
        val src = temp.newFile("tiny.png")
        val bmp = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
        FileOutputStream(src).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()

        val out = File(temp.root, "refused.jpg")
        assertFalse(FolderImageConverter.convert(src, "png", FileKind.PHOTO, out, maxPixels = 100L))
    }

    @Test
    fun canonicalPathAndFriendlyLabelNormalizeExternalStorageTreeIds() {
        val uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FWork")
        assertEquals("primary:Documents/Work", AndroidFolderFileSystem.canonicalPathFor(uri, "primary:Documents/Work"))
        assertEquals("Documents › Work", AndroidFolderFileSystem.friendlyLabelFor(uri, "primary:Documents/Work", "Work"))
    }

    @Test
    fun paddedTranscriptMultipart() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val tree = Uri.parse("content://app.solstone.test.folders.cache/tree/root")
        val now = 1_795_689_600_000L
        val both = SupportedList(documentExtensions = setOf("tsv"), transcriptExtensions = setOf("tsv"))
        val transcript = " start\tend\ttext \n0\t1\tHi".toByteArray()
        val ordinary = "id\tname\n0\tHi".toByteArray()
        for (trial in listOf("stat", "open", "fresh", "ordinary")) {
            val dir = temp.newFolder(trial)
            val provider = FakeDocumentsProvider(dir).apply {
                attachInfo(app, ProviderInfo().apply {
                    authority = tree.authority
                    exported = false
                    applicationInfo = app.applicationInfo
                })
            }
            val bytes = if (trial == "ordinary") ordinary else transcript
            provider.put("valid", "valid.tsv", "text/tab-separated-values", bytes, now - 310_000L)
            val fs = AndroidFolderFileSystem(
                SafFolder(ContentResolver.wrap(provider)) { it == tree },
                FolderScreenshotCache(File(dir, "cache")),
            )
            val ledger = File(dir, "ledger.json")
            fun setup(list: SupportedList): FolderEngine {
                val engine = FolderEngine(ledger, fs, MutableClock(now))
                engine.updateSupported(list)
                val id = (engine.beginSetup(tree.toString(), "Drop", "Drop", "primary:Drop") as BeginSetupResult.Started).folderId
                assertTrue(engine.setKinds(id, FolderKinds(transcripts = false, other = false)))
                assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
                return engine
            }

            val engine = if (trial == "fresh") {
                provider.failOpenOnce = true
                setup(both)
            } else {
                // Reconstruct a document queued before the padded header was recognized.
                val legacy = setup(both.copy(transcriptExtensions = emptySet()))
                assertEquals(FileKind.DOCUMENT, legacy.nextDelivery(false)!!.contentFiles.single().kind)
                provider.failQueryOnce = trial == "stat"
                provider.failOpenOnce = trial != "stat"
                FolderEngine(ledger, fs, MutableClock(now)).apply { updateSupported(both) }
            }
            assertFalse(provider.failQueryOnce || provider.failOpenOnce)
            assertNull(trial, engine.nextDelivery(false))
            engine.scanAll()
            val delivery = engine.nextDelivery(false)
            if (trial != "ordinary") {
                assertNull(trial, delivery)
                continue
            }

            val part = delivery!!.contentFiles.single()
            val staged = File(dir, "c_01.tsv")
            val hash = fs.copyToFileAndHash(delivery.treeUri, part.documentId, part.relPath, staged, both.maxContentBytes)!!
            assertEquals(part.contentHash, hash)
            assertEquals(sha256Hex(ordinary), hash)
            assertEquals(FileExistence.Present, fs.checkExists(delivery.treeUri, part.documentId, part.relPath))
            val item = StagedPartPayload(part.eventId, staged.name, hash, mediaTypeForPartName(staged.name), staged.length()) {
                staged.inputStream()
            }
            val body = buildFolderMultipartBody(prepareFolderUpload(delivery, listOf(item)), "test-boundary")
            val buffer = ByteArray(100)
            val stream = java.io.ByteArrayOutputStream()
            try {
                while (true) {
                    val n = body.readChunk(buffer, 0, buffer.size)
                    if (n < 0) break
                    stream.write(buffer, 0, n)
                }
            } finally {
                body.close()
            }
            val ending = "\r\n\r\n" + ordinary.toString(Charsets.UTF_8) + "\r\n--test-boundary--\r\n"
            assertTrue(stream.toByteArray().toString(Charsets.UTF_8).endsWith(ending))
        }
    }

    @Test
    fun documentsOnlyWithOverlappingTranscriptTypes() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-cache-test")
        val tree = Uri.parse("content://app.solstone.test.folders.cache/tree/root")
        val tNow = 1_795_837_800_000L
        val recentMs = tNow - 2L * 86_400_000L

        val provider = FakeDocumentsProvider(backingDir).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val table = "id\tname\n0\tHi".toByteArray()
        provider.put("table", "table.tsv", "text/tab-separated-values", table, recentMs)
        for ((name, start) in listOf("valid" to "0", "broken" to "x")) {
            val bytes = " start\tend\ttext \n$start\t1\tHi".toByteArray()
            provider.put(name, "$name.tsv", "text/tab-separated-values", bytes, recentMs)
        }
        provider.put("cloud", "cloud.tsv", "text/tab-separated-values", table, recentMs)
        provider.partialIds.add("cloud")
        var granted = true
        val saf = SafFolder(ContentResolver.wrap(provider)) { granted && it == tree }
        val fs = AndroidFolderFileSystem(saf, FolderScreenshotCache(File(temp.root, "cache.tsv")))
        val engine = FolderEngine(File(temp.root, "ledger.json"), fs, MutableClock(tNow))
        engine.updateSupported(SupportedList(documentExtensions = setOf("tsv"), transcriptExtensions = setOf("tsv")))
        val id = (engine.beginSetup(tree.toString(), "Mix", "Mix", "primary:Mix") as BeginSetupResult.Started).folderId
        assertTrue(engine.setKinds(id, FolderKinds(transcripts = false, other = false)))
        assertEquals(ConfirmResult.Ok, engine.confirmFolder(id, FolderSpan.ALL))
        engine.scanAll()
        assertTrue("table" in provider.openedIds)
        assertFalse("cloud" in provider.openedIds)
        val file = engine.nextDelivery(false)!!.contentFiles.single()
        assertEquals("table.tsv", file.relPath)
        assertEquals(sha256Hex(table), file.contentHash)
        val staged = File(temp.root, "c_01.tsv")
        val hash = fs.copyToFileAndHash(tree.toString(), file.documentId, file.relPath, staged, SupportedList().maxContentBytes)
        assertEquals(file.contentHash, hash)
        assertTrue(table.contentEquals(staged.readBytes()))
        assertFalse("cloud" in provider.openedIds)

        granted = false
        provider.openedIds.clear()
        engine.scanAll()
        assertTrue(provider.openedIds.isEmpty())
    }

    @Test
    fun screenshotCacheReusesVerdictsAcrossWalksAndRelaunchAndRereadsOnlyChangedImages() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-cache-test")
        val tree = Uri.parse("content://app.solstone.test.folders.cache/tree/root")
        val tNow = 1_795_837_800_000L
        val recentMs = tNow - 2L * 86_400_000L
        val olderMs = tNow - 45L * 86_400_000L

        val provider = FakeDocumentsProvider(backingDir).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        provider.put("shot-recent", "shot-recent.png", "image/png", buildPng(30_000, "Android 16", trailing = false), recentMs)
        provider.put("photo-recent", "photo-recent.jpg", "image/jpeg", buildJpegWithExif(300_000, "HDR+ 1.0", "samsung"), recentMs)
        provider.put("shot-older-tail", "shot-older-tail.png", "image/png", buildPng(SCREENSHOT_HEAD_BYTES + 40_000, "Android 16", trailing = true), olderMs)
        provider.put("photo-stripped", "photo-stripped.jpg", "image/jpeg", buildStrippedJpeg(300_000), recentMs)

        val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
        val ledger = File(temp.root, "ledger.json")
        val cacheFile = File(temp.root, "screenshot-cache.tsv")
        val clock = MutableClock(tNow)

        val fs1 = AndroidFolderFileSystem(saf, FolderScreenshotCache(cacheFile))
        val engine1 = FolderEngine(ledger, fs1, clock)

        // Pure walk performs zero image reads.
        val testWalk = fs1.walk(tree.toString())
        assertTrue(testWalk is WalkOutcome.Ok)
        assertEquals(0, provider.openCount.get())

        val id = (engine1.beginSetup(tree.toString(), "Mix", "Mix", "primary:Mix") as BeginSetupResult.Started).folderId

        // Disabled image kinds + other off: zero reads and nothing cached (stays unknown).
        assertTrue(engine1.setKinds(id, FolderKinds(notes = true, documents = false, transcripts = false, screenshots = false, photos = false, other = false)))
        engine1.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)
        assertEquals(0, provider.openCount.get())
        assertEquals(0, FolderScreenshotCache(cacheFile).size())

        // Enable screenshots only (photos + other off): reads only the 3 recent images (1 open each;
        // photo-stripped stops at 256 KB head; shot-older-tail is outside LAST_30_DAYS and stays unknown).
        assertTrue(engine1.setKinds(id, FolderKinds(notes = false, documents = false, transcripts = false, screenshots = true, photos = false, other = false)))
        val (preview30, _) = engine1.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)!!
        assertEquals(1L, preview30.screenshots)
        assertEquals(0L, preview30.photos)
        assertEquals(3, provider.openCount.get())
        assertNull(FolderScreenshotCache(cacheFile).lookup(tree.toString(), "shot-older-tail", provider.sizeOf("shot-older-tail"), olderMs))

        // Second preview over unchanged images performs zero reads.
        provider.openCount.set(0)
        val (preview30Again, _) = engine1.previewFolderWithItems(id, FolderSpan.LAST_30_DAYS)!!
        assertEquals(preview30, preview30Again)
        assertEquals(0, provider.openCount.get())

        // Confirm LAST_30_DAYS reads only the 1 screenshot once for sha256Hex (zero screenshot probes).
        provider.openCount.set(0)
        assertEquals(ConfirmResult.Ok, engine1.confirmFolder(id, FolderSpan.LAST_30_DAYS))
        assertEquals(1, provider.openCount.get())

        // Steady-state scan performs zero reads, even though photo-recent and photo-stripped are ignored/untracked.
        provider.openCount.set(0)
        engine1.scanAll()
        assertEquals(0, provider.openCount.get())

        // Simulated relaunch (brand-new cache + fs + engine from disk) performs zero reads.
        val fs2 = AndroidFolderFileSystem(saf, FolderScreenshotCache(cacheFile))
        val engine2 = FolderEngine(ledger, fs2, clock)
        provider.openCount.set(0)
        engine2.scanAll()
        assertEquals(0, provider.openCount.get())

        // Widen span to ALL ("bring in older files"): reads ONLY the previously-skipped trailing-tEXt PNG
        // (head + full = 2 opens) and classifies it as SCREENSHOT.
        provider.openCount.set(0)
        val (previewAll, _) = engine2.previewFolderWithItems(id, FolderSpan.ALL)!!
        assertEquals(2L, previewAll.screenshots)
        assertEquals(2, provider.openCount.get())

        // Mutate photo-recent into a real Android screenshot with new size + mtime -> read once for screenshot
        // classification (+ once for sha256Hex since screenshots are enabled), then 0 reads on next scan.
        clock.now += 10_000L
        provider.put("photo-recent", "photo-recent.jpg", "image/jpeg", buildPng(32_000, "Android 16", trailing = false), clock.now - 5_000L)
        provider.openCount.set(0)
        engine2.scanAll()
        assertEquals(FileKind.SCREENSHOT, engine2.folderById(id)!!.files["photo-recent.jpg"]?.kind)
        assertEquals(2, provider.openCount.get()) // 1 screenshot probe + 1 sha256Hex for newly accepted CONTENT

        provider.openCount.set(0)
        engine2.scanAll()
        assertEquals(0, provider.openCount.get())

        // Incomplete walk must NOT prune cache; complete walk after delete MUST prune deleted entry.
        provider.errorListing = true
        assertEquals(WalkOutcome.Unreadable, fs2.walk(tree.toString()))
        assertEquals(4, FolderScreenshotCache(cacheFile).size())

        provider.errorListing = false
        provider.remove("photo-stripped")
        assertTrue(fs2.walk(tree.toString()) is WalkOutcome.Ok)
        assertEquals(3, FolderScreenshotCache(cacheFile).size())
        assertNull(FolderScreenshotCache(cacheFile).lookup(tree.toString(), "photo-stripped", 300_000L, recentMs))
    }

    @Test
    fun transientReadFailureIsNotCachedOrMisclassifiedAndRetriesOnNextScan() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-transient-test")
        val tree = Uri.parse("content://app.solstone.test.folders.transient/tree/root")
        val tNow = 1_795_837_800_000L
        val recentMs = tNow - 60_000L

        val provider = FakeDocumentsProvider(backingDir).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        val shotBytes = buildPng(24_000, "Android 16", trailing = false)
        provider.put("flaky-shot", "flaky-shot.png", "image/png", shotBytes, recentMs)
        provider.failOpenIds.add("flaky-shot")

        val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
        val cacheFile = File(temp.root, "transient-cache.tsv")
        val fs = AndroidFolderFileSystem(saf, FolderScreenshotCache(cacheFile))

        // Direct probe returns null (unknown) and writes nothing to cache.
        assertNull(fs.isScreenshot(tree.toString(), "flaky-shot", "flaky-shot.png", shotBytes.size.toLong(), recentMs))
        fs.flushScreenshotCache()
        assertEquals(0, FolderScreenshotCache(cacheFile).size())

        // Engine under default FolderKinds() AND under (screenshots=true, photos=false, other=true)
        // must NOT record flaky-shot as PHOTO or METADATA_ONLY while unreadable.
        val engineDefault = FolderEngine(File(temp.root, "transient-default.json"), fs, MutableClock(tNow))
        val idDefault = (engineDefault.beginSetup(tree.toString(), "D", "D", "primary:D") as BeginSetupResult.Started).folderId
        val (previewFail, _) = engineDefault.previewFolderWithItems(idDefault, FolderSpan.ALL)!!
        assertEquals(0L, previewFail.screenshots)
        assertEquals(0L, previewFail.photos)
        assertEquals(1L, previewFail.unreadable)
        assertEquals(ConfirmResult.Ok, engineDefault.confirmFolder(idDefault, FolderSpan.ALL))
        assertNull(engineDefault.folderById(idDefault)!!.files["flaky-shot.png"])
        assertEquals(1L, engineDefault.folderById(idDefault)!!.cantRead)

        val engineShotsAndOther = FolderEngine(File(temp.root, "transient-other.json"), fs, MutableClock(tNow))
        val idOther = (engineShotsAndOther.beginSetup(tree.toString(), "O", "O", "primary:O") as BeginSetupResult.Started).folderId
        engineShotsAndOther.setKinds(idOther, FolderKinds(notes = false, documents = false, transcripts = false, screenshots = true, photos = false, other = true))
        assertEquals(ConfirmResult.Ok, engineShotsAndOther.confirmFolder(idOther, FolderSpan.ALL))
        assertNull(engineShotsAndOther.folderById(idOther)!!.files["flaky-shot.png"])
        assertTrue(engineShotsAndOther.folderById(idOther)!!.pending.isEmpty())
        assertEquals(1L, engineShotsAndOther.folderById(idOther)!!.cantRead)
        assertEquals(0, FolderScreenshotCache(cacheFile).size())

        // Once readable, both engines classify it accurately as (SCREENSHOT, CONTENT) and cache true.
        provider.failOpenIds.remove("flaky-shot")
        engineDefault.scanAll()
        assertEquals(FileKind.SCREENSHOT, engineDefault.folderById(idDefault)!!.files["flaky-shot.png"]?.kind)
        assertEquals(DeliveryMode.CONTENT, engineDefault.folderById(idDefault)!!.files["flaky-shot.png"]?.delivery)
        assertEquals(0L, engineDefault.folderById(idDefault)!!.cantRead)
        assertEquals(true, FolderScreenshotCache(cacheFile).lookup(tree.toString(), "flaky-shot", shotBytes.size.toLong(), recentMs))

        // Second engine reuses cached screenshot verdict (1 open only for sha256Hex, zero screenshot probes).
        provider.openCount.set(0)
        engineShotsAndOther.scanAll()
        assertEquals(1, provider.openCount.get())
        assertEquals(FileKind.SCREENSHOT, engineShotsAndOther.folderById(idOther)!!.files["flaky-shot.png"]?.kind)
        assertEquals(DeliveryMode.CONTENT, engineShotsAndOther.folderById(idOther)!!.files["flaky-shot.png"]?.delivery)
        assertEquals(0L, engineShotsAndOther.folderById(idOther)!!.cantRead)

        // Details-only (`other = true`, screenshots/photos off) still classifies SCREENSHOT accurately from cache.
        val engineMetaOnly = FolderEngine(File(temp.root, "transient-meta.json"), fs, MutableClock(tNow))
        val idMeta = (engineMetaOnly.beginSetup(tree.toString(), "M", "M", "primary:M") as BeginSetupResult.Started).folderId
        engineMetaOnly.setKinds(idMeta, FolderKinds(notes = false, documents = false, transcripts = false, screenshots = false, photos = false, other = true))
        provider.openCount.set(0)
        assertEquals(ConfirmResult.Ok, engineMetaOnly.confirmFolder(idMeta, FolderSpan.ALL))
        assertEquals(0, provider.openCount.get())
        assertEquals(FileKind.SCREENSHOT, engineMetaOnly.folderById(idMeta)!!.files["flaky-shot.png"]?.kind)
        assertEquals(DeliveryMode.METADATA_ONLY, engineMetaOnly.folderById(idMeta)!!.files["flaky-shot.png"]?.delivery)
    }

    @Test
    fun privateScreensWalkCachesNonScreenshotsAcrossRestartAndAvoidsThrashWithExcludedShot() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-private-cache")
        val spansDir = temp.newFolder("private-spans")
        val tree = Uri.parse("content://app.solstone.test.folders.privatecache/tree/root")
        val tNow = 1_795_837_800_000L
        val excludedMs = tNow - 60_000L
        val keptShotMs = tNow - 300_000L
        val photoMs = tNow - 120_000L

        val provider = FakeDocumentsProvider(backingDir).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        provider.put("photo-1", "photo-1.jpg", "image/jpeg", buildJpegWithExif(120_000, "HDR+ 1.0", "samsung"), photoMs)
        provider.put("note-1", "note-1.txt", "text/plain", "hello world".toByteArray(), photoMs)
        provider.put("shot-excluded", "shot-excluded.png", "image/png", buildPng(30_000, "Android 16", trailing = false), excludedMs)
        provider.put("shot-kept", "shot-kept.png", "image/png", buildPng(30_000, "Android 16", trailing = false), keptShotMs)

        val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
        val cacheFile = File(temp.root, "private-screenshot-cache.tsv")
        val privateScreens = PrivateScreens(spansDir).apply {
            begin("span-1", excludedMs - 1_000L, 100, ZoneOffset.UTC)
            close("span-1", excludedMs + 1_000L)
        }
        val priorPrivateScreens = PrivateScreens.current
        PrivateScreens.current = privateScreens
        try {
            val fs1 = AndroidFolderFileSystem(saf, FolderScreenshotCache(cacheFile))
            val walk1 = fs1.walk(tree.toString()) as WalkOutcome.Ok
            assertEquals(setOf("photo-1.jpg", "note-1.txt", "shot-kept.png"), walk1.files.map { it.relPath }.toSet())
            assertTrue(cacheFile.exists())
            val cacheBytesAfterWalk1 = cacheFile.readBytes()
            val cacheMtimeAfterWalk1 = cacheFile.lastModified()

            // Reload from disk (simulated process restart): non-screenshots perform 0 SAF opens
            // and the excluded screenshot does not trigger cache-file rewrite thrashing.
            provider.openedIds.clear()
            provider.openCount.set(0)
            val fs2 = AndroidFolderFileSystem(saf, FolderScreenshotCache(cacheFile))
            val walk2 = fs2.walk(tree.toString()) as WalkOutcome.Ok
            assertEquals(setOf("photo-1.jpg", "note-1.txt", "shot-kept.png"), walk2.files.map { it.relPath }.toSet())
            assertFalse("photo-1" in provider.openedIds)
            assertFalse("note-1" in provider.openedIds)
            assertEquals(cacheMtimeAfterWalk1, cacheFile.lastModified())
            assertEquals(cacheBytesAfterWalk1.toList(), cacheFile.readBytes().toList())

            // Modifying photo-1 (new size/mtime) triggers re-detection once.
            provider.put("photo-1", "photo-1.jpg", "image/jpeg", buildJpegWithExif(125_000, "HDR+ 1.0", "samsung"), photoMs + 5_000L)
            provider.openedIds.clear()
            val walk3 = fs2.walk(tree.toString()) as WalkOutcome.Ok
            assertTrue("photo-1" in provider.openedIds)
            assertFalse("note-1" in provider.openedIds)
            assertTrue(walk3.files.any { it.relPath == "photo-1.jpg" })

            // Adding a new PrivateScreens span covering shot-kept excludes the previously cached screenshot.
            privateScreens.begin("span-2", keptShotMs - 1_000L, 100, ZoneOffset.UTC)
            privateScreens.close("span-2", keptShotMs + 1_000L)
            val walk4 = fs2.walk(tree.toString()) as WalkOutcome.Ok
            assertEquals(setOf("photo-1.jpg", "note-1.txt"), walk4.files.map { it.relPath }.toSet())
        } finally {
            PrivateScreens.current = priorPrivateScreens
        }
    }

    @Test
    fun privateScreensWalkFlushesReadableCacheEntriesWhenSiblingFileFailsOpen() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val backingDir = temp.newFolder("saf-private-partial")
        val spansDir = temp.newFolder("private-spans-partial")
        val tree = Uri.parse("content://app.solstone.test.folders.privatepartial/tree/root")
        val tNow = 1_795_837_800_000L

        val provider = FakeDocumentsProvider(backingDir).apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
        provider.put("good-photo", "good-photo.jpg", "image/jpeg", buildJpegWithExif(120_000, "HDR+ 1.0", "samsung"), tNow - 60_000L)
        provider.put("flaky-file", "flaky-file.png", "image/png", buildPng(30_000, "Android 16", trailing = false), tNow - 60_000L)
        provider.failOpenIds.add("flaky-file")

        val saf = SafFolder(ContentResolver.wrap(provider)) { it == tree }
        val cacheFile = File(temp.root, "private-partial-cache.tsv")
        val privateScreens = PrivateScreens(spansDir).apply {
            begin("span-p", tNow - 10_000L, 100, ZoneOffset.UTC)
            close("span-p", tNow - 5_000L)
        }
        val priorPrivateScreens = PrivateScreens.current
        PrivateScreens.current = privateScreens
        try {
            val fs1 = AndroidFolderFileSystem(saf, FolderScreenshotCache(cacheFile))
            val walk1 = fs1.walk(tree.toString()) as WalkOutcome.Ok
            assertFalse(walk1.complete)
            assertEquals(1L, walk1.unreadable)
            assertEquals(listOf("good-photo.jpg"), walk1.files.map { it.relPath })

            // Reload from disk: good-photo was flushed even though walk1.complete == false,
            // and flaky-file was never cached.
            val reloadedCache = FolderScreenshotCache(cacheFile)
            assertEquals(false, reloadedCache.lookup(tree.toString(), "good-photo", provider.sizeOf("good-photo"), tNow - 60_000L))
            assertNull(reloadedCache.lookup(tree.toString(), "flaky-file", provider.sizeOf("flaky-file"), tNow - 60_000L))

            provider.failOpenIds.clear()
            provider.openedIds.clear()
            val fs2 = AndroidFolderFileSystem(saf, reloadedCache)
            val walk2 = fs2.walk(tree.toString()) as WalkOutcome.Ok
            assertTrue(walk2.complete)
            assertFalse("good-photo" in provider.openedIds)
            assertTrue("flaky-file" in provider.openedIds)
        } finally {
            PrivateScreens.current = priorPrivateScreens
        }
    }

    private class MutableClock(var now: Long) : FolderClock {
        override fun nowMs(): Long = now
        override fun offsetSecondsAt(epochMs: Long): Int = 0
    }

    private data class DocEntry(
        val id: String,
        val name: String,
        val mime: String,
        val file: File,
        val modifiedMs: Long,
    )

    private class FakeDocumentsProvider(private val dir: File) : ContentProvider() {
        private val docs = LinkedHashMap<String, DocEntry>()
        @Volatile var failQueryOnce = false
        @Volatile var failOpenOnce = false
        val partialIds = HashSet<String>()
        val openedIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private fun flags(id: String) = if (id in partialIds) Document.FLAG_PARTIAL else 0
        val openCount = AtomicInteger(0)
        val failOpenIds = HashSet<String>()
        @Volatile var errorListing = false

        fun put(id: String, name: String, mime: String, bytes: ByteArray, modifiedMs: Long) {
            val f = File(dir, "$id.bin")
            f.writeBytes(bytes)
            docs[id] = DocEntry(id, name, mime, f, modifiedMs)
        }

        fun remove(id: String) {
            docs.remove(id)?.file?.delete()
        }

        fun sizeOf(id: String): Long = docs[id]!!.file.length()

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf(
                Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
                Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE, Document.COLUMN_FLAGS,
            )
            val last = uri.lastPathSegment
            return when (last) {
                "root" -> MatrixCursor(cols).apply {
                    addRow(arrayOf<Any?>("root", "Root", Document.MIME_TYPE_DIR, null, null, 0))
                }
                "children" -> MatrixCursor(cols).apply {
                    if (errorListing) {
                        extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "offline") }
                    } else {
                        for (d in docs.values) {
                            addRow(arrayOf<Any?>(d.id, d.name, d.mime, d.modifiedMs, d.file.length(), flags(d.id)))
                        }
                    }
                }
                else -> MatrixCursor(cols).apply {
                    if (last == "valid" && failQueryOnce) {
                        failQueryOnce = false
                        throw IllegalStateException("one synthetic query failure")
                    }
                    val d = docs[last]
                    if (d != null) {
                        addRow(arrayOf<Any?>(d.id, d.name, d.mime, d.modifiedMs, d.file.length(), flags(d.id)))
                    }
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = openFile(uri, mode, null)

        override fun openFile(uri: Uri, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
            val id = uri.lastPathSegment ?: throw FileNotFoundException("missing id")
            if (id == "valid" && failOpenOnce) {
                failOpenOnce = false
                throw FileNotFoundException("one synthetic open failure")
            }
            openedIds.add(id)
            if (id in failOpenIds) throw FileNotFoundException("simulated transient failure for $id")
            val d = docs[id] ?: throw FileNotFoundException("missing $id")
            openCount.incrementAndGet()
            return ParcelFileDescriptor.open(d.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("ro")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("ro")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("ro")
    }

    companion object {
        private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        private fun buildPng(totalSize: Int, software: String?, trailing: Boolean): ByteArray {
            val ihdr = ByteBuffer.allocate(13).putInt(1080).putInt(2340).put(8).put(2).put(0).put(0).put(0).array()
            val ihdrChunk = pngChunk("IHDR", ihdr)
            val textChunk = software?.let {
                pngChunk("tEXt", "Software".toByteArray(Charsets.US_ASCII) + 0 + it.toByteArray(Charsets.UTF_8))
            } ?: ByteArray(0)
            val iendChunk = pngChunk("IEND", ByteArray(0))
            val overhead = PNG_SIG.size + ihdrChunk.size + textChunk.size + iendChunk.size + 12
            val idatChunk = pngChunk("IDAT", ByteArray((totalSize - overhead).coerceAtLeast(32)) { 0x33 })
            return if (trailing) {
                PNG_SIG + ihdrChunk + idatChunk + textChunk + iendChunk
            } else {
                PNG_SIG + ihdrChunk + textChunk + idatChunk + iendChunk
            }
        }

        private fun buildJpegWithExif(totalSize: Int, software: String, make: String): ByteArray {
            val exif = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII) + tiff(software, make)
            val app1 = jpegSegment(0xE1, exif)
            val sof = jpegSegment(0xC0, byteArrayOf(8, 0, 10, 0, 10, 1, 0x11, 0))
            val sos = jpegSegment(0xDA, byteArrayOf(1, 1, 0, 0, 63, 0))
            val header = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + app1 + sof + sos
            return header + ByteArray((totalSize - header.size - 2).coerceAtLeast(16)) { 0x11 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        }

        private fun buildStrippedJpeg(totalSize: Int): ByteArray {
            val sof = jpegSegment(0xC0, byteArrayOf(8, 0, 10, 0, 10, 1, 0x11, 0))
            val sos = jpegSegment(0xDA, byteArrayOf(1, 1, 0, 0, 63, 0))
            val header = byteArrayOf(0xFF.toByte(), 0xD8.toByte()) + sof + sos
            return header + ByteArray((totalSize - header.size - 2).coerceAtLeast(16)) { 0x22 } + byteArrayOf(0xFF.toByte(), 0xD9.toByte())
        }

        private fun pngChunk(type: String, data: ByteArray): ByteArray {
            val crc = CRC32()
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            crc.update(typeBytes)
            crc.update(data)
            val head = ByteBuffer.allocate(8).putInt(data.size).put(typeBytes).array()
            val tail = ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
            return head + data + tail
        }

        private fun jpegSegment(marker: Int, payload: ByteArray): ByteArray {
            val length = payload.size + 2
            return byteArrayOf(0xFF.toByte(), marker.toByte()) +
                ByteBuffer.allocate(2).putShort(length.toShort()).array() + payload
        }

        private fun tiff(software: String, make: String): ByteArray {
            val fields = listOf(0x010F to make, 0x0131 to software).sortedBy { it.first }
            val header = 8
            val ifdBytes = 2 + fields.size * 12 + 4
            val data = ArrayList<ByteArray>()
            var cursor = header + ifdBytes
            val entries = fields.map { (tag, text) ->
                val raw = (text + "\u0000").toByteArray(Charsets.US_ASCII)
                val value = if (raw.size <= 4) {
                    raw + ByteArray(4 - raw.size)
                } else {
                    val at = cursor
                    data += raw
                    cursor += raw.size
                    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(at).array()
                }
                ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(tag.toShort()).putShort(2).putInt(raw.size).put(value).array()
            }
            val out = ByteBuffer.allocate(cursor).order(ByteOrder.LITTLE_ENDIAN)
            out.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
            out.putShort(fields.size.toShort())
            entries.forEach { out.put(it) }
            out.putInt(0)
            data.forEach { out.put(it) }
            return out.array()
        }
    }
}
