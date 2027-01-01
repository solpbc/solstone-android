// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.screenshots

import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.screenshots.HistoryChoice
import app.solstone.core.screenshots.KnownFile
import app.solstone.core.screenshots.KnownVerdict
import app.solstone.core.screenshots.PauseSpan
import app.solstone.core.screenshots.PrivateScreens
import app.solstone.core.screenshots.ReceivedEnd
import app.solstone.core.screenshots.ReceivedHash
import app.solstone.core.screenshots.SCREENSHOT_HEAD_BYTES
import app.solstone.core.screenshots.SCREENSHOT_MAX_BYTES
import app.solstone.core.screenshots.ScreenshotBook
import app.solstone.core.screenshots.StagedShot
import app.solstone.core.screenshots.decodeBook
import app.solstone.core.screenshots.decodeKnown
import app.solstone.core.screenshots.encodeBook
import app.solstone.core.screenshots.encodeKnown
import app.solstone.core.screenshots.screenshotKeys
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.SegmentPayload
import app.solstone.core.sources.PayloadRef
import app.solstone.core.sources.SCREENSHOTS_STREAM
import app.solstone.platform.foldersync.DISCARDED_LOCALLY
import app.solstone.platform.foldersync.FolderDelivery
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.foldersync.journalHasSegment
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.time.ZoneId
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.CRC32
import kotlin.concurrent.thread
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 29)
class ScreenshotFolderListingTest {
    private lateinit var files: File
    private lateinit var context: Context
    private lateinit var database: SolstonePersistenceDatabase
    private lateinit var provider: FolderProvider
    private lateinit var session: ScreenshotSession
    private val tree = Uri.parse("content://app.solstone.test.folder/tree/root")
    private val prior = ScreenshotBook(
        treeUri = tree.toString(),
        confirmed = true,
        frozen = setOf("unsent", "not-staged"),
        staged = listOf(StagedShot("unsent", "hash", "2026-01-01T00:00:00Z", "file", "waiting", 1)),
        lastCheckedMs = 123,
    )
    private val cached = encodeKnown(listOf(KnownFile("other-photo", 10, 123, KnownVerdict.NotScreenshot)))
    private val bookFile get() = files.resolve("screenshots/book.txt")
    private val knownFile get() = files.resolve("screenshots/known.txt")
    @Volatile private var allowSealing = false
    @Volatile private var enabled = true
    @Volatile private var canSaveWish = true
    @Volatile private var canReadWish = true
    @Volatile private var stopped = false

    /** While this is there, the record of what came in can be read and not saved. */
    private val blocker get() = files.resolve("screenshots/book.txt.tmp")

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        runCatching {
            androidx.work.WorkManager.getInstance(app)
                .cancelUniqueWork(SCREENSHOTS_WORK_NAME)
                .result
                .get(5, TimeUnit.SECONDS)
        }
        files = Files.createTempDirectory(app.cacheDir.toPath(), "screenshots-listing-").toFile()
        context = object : ContextWrapper(app) {
            override fun getApplicationContext(): Context = this
            override fun getFilesDir(): File = files
        }
        database = Room.inMemoryDatabaseBuilder(app, SolstonePersistenceDatabase::class.java).build()
        provider = FolderProvider().apply {
            attachInfo(app, ProviderInfo().apply {
                authority = tree.authority
                exported = false
                applicationInfo = app.applicationInfo
            })
        }
    }

    @After fun tearDown() {
        if (::session.isInitialized) session.close()
        runCatching {
            androidx.work.WorkManager.getInstance(ApplicationProvider.getApplicationContext())
                .cancelUniqueWork(SCREENSHOTS_WORK_NAME)
                .result
                .get(5, TimeUnit.SECONDS)
        }
        database.close()
        files.deleteRecursively()
    }

    private val hashCalls = AtomicInteger(0)

    private fun testSha256(bytes: ByteArray): String {
        hashCalls.incrementAndGet()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun startWith(book: ScreenshotBook, initialKnown: String = cached) {
        bookFile.parentFile!!.mkdirs()
        bookFile.writeText(encodeBook(book))
        knownFile.writeText(initialKnown)
        book.lastCheckedMs?.let { files.resolve("screenshots/checked.txt").writeText(it.toString()) }
        openSession()
    }

    private fun openSession() {
        session = ScreenshotSession(
            context, database, files.resolve("spool").toPath(),
            wishOn = { enabled }, setEnabled = { if (canSaveWish) enabled = it; canSaveWish },
            ownerStopped = { stopped }, onSealed = { check(allowSealing) { "unexpected delivery" } }, onChanged = {},
            folder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            isTurnedOff = { canReadWish && !enabled },
            hasher = ::testSha256,
        )
    }

    @Test fun incompleteListingsKeepTheBackfillAndKnownFiles() {
        startWith(prior)
        for (result in Listing.entries.filter { it != Listing.EMPTY }) {
            provider.listing = result
            assertFalse(result.name, session.runCheckBlocking())
            assertTrue(result.name, session.ui.countFailed)
            assertEquals(result.name, 0, session.ui.backfillDone)
            assertEquals(result.name, 1, session.ui.waiting)
            assertEquals(result.name, encodeBook(prior), bookFile.readText())
            assertEquals(result.name, cached, knownFile.readText())
            assertEquals(result.name, 123L, session.ui.lastChecked)
        }

        // A complete inventory can still confirm a real absence and drops its waiting item.
        provider.listing = Listing.EMPTY
        assertTrue(session.runCheckBlocking())
        assertFalse(session.ui.countFailed)
        val after = decodeBook(bookFile.readText())
        assertEquals(
            prior.frozen,
            after.marks.filter { it.end == ReceivedEnd.GONE }.map { it.documentId }.toSet(),
        )
        assertTrue(after.staged.isEmpty())
        assertEquals(0, session.ui.waiting)
        assertEquals("", knownFile.readText())
    }

    @Test fun aCompleteListingDropsStagedQueueAndSpoolBytesWhileAnIncompleteListingKeepsThem() {
        val spool = files.resolve("spool").toPath()
        val delivery = FolderDelivery(spool, database)
        val frozenId = sealFixture(delivery, "2026-11-03T14:32:07Z", byteArrayOf(1, 2, 3, 4))
        val liveId = sealFixture(delivery, "2026-11-03T14:32:09Z", byteArrayOf(5, 6, 7, 8))
        val frozenRow = requireNotNull(database.segmentDao().segmentById(frozenId))
        val liveRow = requireNotNull(database.segmentDao().segmentById(liveId))
        val frozenDir = spool.resolve(frozenRow.day).resolve(frozenRow.stream).resolve(frozenRow.dirSegment)
        val liveDir = spool.resolve(liveRow.day).resolve(liveRow.stream).resolve(liveRow.dirSegment)
        assertTrue(Files.isRegularFile(frozenDir.resolve("screenshot_screen.png")))
        assertTrue(Files.isRegularFile(liveDir.resolve("screenshot_screen.png")))

        val book = ScreenshotBook(
            treeUri = tree.toString(),
            confirmed = true,
            frozen = setOf("frozen-shot"),
            staged = listOf(
                StagedShot("frozen-shot", "hash-frozen", "2026-11-03T14:32:07Z", "platform", frozenId, 1, tree.toString()),
                StagedShot("live-shot", "hash-live", "2026-11-03T14:32:09Z", "platform", liveId, 2, tree.toString()),
            ),
            lastCheckedMs = 123,
        )
        startWith(book)

        for (result in Listing.entries.filter { it != Listing.EMPTY }) {
            provider.listing = result
            assertFalse(result.name, session.runCheckBlocking())
            assertEquals(result.name, 2, session.ui.waiting)
            assertEquals(result.name, 2, database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).size)
            assertEquals(result.name, 2, database.segmentDao().pendingCount(SCREENSHOTS_STREAM))
            assertTrue(result.name, Files.isRegularFile(frozenDir.resolve("screenshot_screen.png")))
            assertTrue(result.name, Files.isRegularFile(liveDir.resolve("screenshot_screen.png")))
        }

        provider.listing = Listing.EMPTY
        assertTrue(session.runCheckBlocking())
        val after = decodeBook(bookFile.readText())
        assertTrue(after.staged.isEmpty())
        assertTrue(after.received.isEmpty())
        assertEquals(0, session.ui.waiting)
        assertEquals(1, session.ui.backfillDone)
        assertEquals(1, session.ui.backfillTotal)
        assertEquals(listOf(ReceivedEnd.GONE), after.marks.map { it.end })
        assertTrue(database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).isEmpty())
        assertEquals(0, database.segmentDao().pendingCount(SCREENSHOTS_STREAM))
        for (id in listOf(frozenId, liveId)) {
            val row = requireNotNull(database.segmentDao().segmentById(id))
            assertEquals(QueueState.EVICTED, row.state)
            assertEquals(DISCARDED_LOCALLY, row.lastError)
            assertTrue(row.localCopyAbsent)
            assertFalse(row.journalHasSegment())
        }
        assertFalse(Files.exists(frozenDir))
        assertFalse(Files.exists(liveDir))
    }

    @Test fun deliveredAndOtherFolderStagedScreenshotsAreNotDiscardedAsDeleted() {
        val spool = files.resolve("spool").toPath()
        val delivery = FolderDelivery(spool, database)
        val uploadedId = sealFixture(delivery, "2026-11-03T14:35:00Z", byteArrayOf(9, 10, 11))
        val otherFolderId = sealFixture(delivery, "2026-11-03T14:35:05Z", byteArrayOf(12, 13, 14))
        database.segmentDao().updateState(uploadedId, QueueState.UPLOADED)
        database.segmentDao().recordUploaded(uploadedId)

        val otherFolderShot = StagedShot(
            "other-doc", "hash-other", "2026-11-03T14:35:05Z", "platform",
            otherFolderId, 2, "content://app.solstone.test.folder/tree/previous",
        )
        val book = ScreenshotBook(
            treeUri = tree.toString(),
            confirmed = true,
            frozen = setOf("uploaded-doc"),
            staged = listOf(
                StagedShot("uploaded-doc", "hash-uploaded", "2026-11-03T14:35:00Z", "platform", uploadedId, 1, tree.toString()),
                otherFolderShot,
            ),
        )
        startWith(book)

        provider.listing = Listing.EMPTY
        assertTrue(session.runCheckBlocking())
        val after = decodeBook(bookFile.readText())
        assertEquals(listOf(otherFolderShot), after.staged)
        assertFalse(session.allowsDelivery(otherFolderId))
        assertEquals(1, session.ui.waiting)
        assertEquals(listOf("hash-uploaded"), after.received.filter { it.end == ReceivedEnd.DELIVERED }.map { it.sha256 })
        assertEquals(listOf(ReceivedEnd.DELIVERED), after.marks.map { it.end })
        assertTrue(database.segmentDao().segmentById(uploadedId).journalHasSegment())
        assertEquals(listOf(otherFolderId), database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).map { it.id })
    }

    @Test fun prepareDeliveryDropsDeletedStagedScreenshotBeforeDrainWhileIncompleteListingKeepsIt() {
        val spool = files.resolve("spool").toPath()
        val delivery = FolderDelivery(spool, database)
        val shotId = sealFixture(delivery, "2026-11-03T14:40:00Z", byteArrayOf(21, 22, 23))
        val row = requireNotNull(database.segmentDao().segmentById(shotId))
        val shotDir = spool.resolve(row.day).resolve(row.stream).resolve(row.dirSegment)
        assertTrue(Files.isRegularFile(shotDir.resolve("screenshot_screen.png")))

        val book = ScreenshotBook(
            treeUri = tree.toString(),
            confirmed = true,
            staged = listOf(
                StagedShot("waiting-shot", "hash-waiting", "2026-11-03T14:40:00Z", "platform", shotId, 1, tree.toString()),
            ),
        )
        startWith(book)
        val client = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(200, emptyMap(), """{"capabilities":["screenshots"]}""".toByteArray())
        }

        for (result in Listing.entries.filter { it != Listing.EMPTY }) {
            provider.listing = result
            assertTrue(result.name, session.prepareDelivery(client, pairingCurrent = { true }))
            assertEquals(result.name, 1, database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).size)
            assertTrue(result.name, Files.isRegularFile(shotDir.resolve("screenshot_screen.png")))
        }

        provider.listing = Listing.EMPTY
        assertTrue(session.prepareDelivery(client, pairingCurrent = { true }))
        val after = decodeBook(bookFile.readText())
        assertTrue(after.staged.isEmpty())
        assertEquals(0, session.ui.waiting)
        assertTrue(database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).isEmpty())
        assertEquals(0, database.segmentDao().pendingCount(SCREENSHOTS_STREAM))
        val afterRow = requireNotNull(database.segmentDao().segmentById(shotId))
        assertEquals(QueueState.EVICTED, afterRow.state)
        assertEquals(DISCARDED_LOCALLY, afterRow.lastError)
        assertTrue(afterRow.localCopyAbsent)
        assertFalse(Files.exists(shotDir))
    }

    private fun sealFixture(delivery: FolderDelivery, capturedAt: String, bytes: ByteArray): String {
        val keys = screenshotKeys(capturedAt)
        val segment = SealedSegment(
            stream = SCREENSHOTS_STREAM,
            key = SegmentKey(keys.day, keys.segment),
            wireKeys = keys,
            payloads = listOf(
                SegmentPayload(
                    sourceId = SCREENSHOTS_STREAM,
                    ref = PayloadRef("screenshot_screen.png", "image/png", bytes.size.toLong(), null),
                    captureStartEpochMs = keys.startEpochMs,
                    captureEndEpochMs = keys.endEpochMs,
                ),
            ),
            gaps = emptyList(),
            metadata = mapOf(
                "screenshotCapturedAt" to capturedAt,
                "screenshotTakenFrom" to "platform",
            ),
        )
        return requireNotNull(delivery.seal(segment, bytes))
    }

    @Test fun aListingThatFailsAtConfirmationDoesNotStartAnEmptyBackfill() {
        enabled = false
        val unconfirmed = prior.copy(confirmed = false, frozen = emptySet())
        startWith(unconfirmed)
        provider.listing = Listing.NULL
        session.confirm()
        // Join the actor without asking it to check a disabled source.
        assertTrue(session.runCheckBlocking())
        assertTrue(session.ui.countFailed)
        assertFalse(session.ui.confirmed)
        assertFalse(enabled)
        assertEquals(encodeBook(unconfirmed), bookFile.readText())
    }

    private fun pngWithSoftware(software: String): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        fun chunk(type: String, data: ByteArray): ByteArray {
            val crc = java.util.zip.CRC32()
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            crc.update(typeBytes)
            crc.update(data)
            return java.nio.ByteBuffer.allocate(8).putInt(data.size).put(typeBytes).array() +
                data +
                java.nio.ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
        }
        val ihdr = java.nio.ByteBuffer.allocate(13).putInt(2).putInt(2).put(8).put(2).put(0).put(0).put(0).array()
        val text = "Software".toByteArray(Charsets.US_ASCII) + 0 + software.toByteArray(Charsets.UTF_8)
        return sig + chunk("IHDR", ihdr) + chunk("tEXt", text) + chunk("IEND", byteArrayOf())
    }

    private fun waitingScreenshot(newPairing: Boolean = false): Pair<File, String> {
        val original = pngWithSoftware("Android 15")
        val file = files.resolve("shot.png").apply { writeBytes(original) }
        provider.files["unsent"] = file
        provider.answersFiles = true
        val delivery = FolderDelivery(files.resolve("spool").toPath(), database)
        val id = sealFixture(delivery, "2026-11-03T15:00:00Z", original)
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(original)
            .joinToString("") { "%02x".format(it) }
        val waiting = prior.copy(history = HistoryChoice.ALL, frozen = setOf("unsent"), staged = listOf(
            prior.staged.single().copy(sha256 = hash, segmentId = id, treeUri = tree.toString()),
        ))
        enabled = !newPairing
        startWith(if (newPairing) app.solstone.core.screenshots.firstSetupAgain(waiting) else waiting)
        if (!newPairing) waitUntil("session enabled") { session.ui.enabled }
        return file to id
    }

    @Test fun aWaitingShotStillCountsInThePreviewAfterPairingAgain() {
        val (_, id) = waitingScreenshot(newPairing = true)
        provider.onOpen = { throw SecurityException("folder access lost") }
        session.check()
        waitUntil("access lost") { session.ui.accessLost }
        assertFalse(session.ui.confirmed)
        assertEquals(QueueState.SEALED, database.segmentDao().segmentById(id)?.state)
        provider.onOpen = {}
        session.check()
        waitUntil("preview") { !session.ui.accessLost && session.ui.previewCount == 1 }
        assertEquals(1, session.ui.previewCount)
    }

    @Test fun deliveryChecksCurrentBytesEvenWhenSizeAndDateStayTheSame() {
        val (file, id) = waitingScreenshot()
        assertTrue(session.allowsDelivery(id))
        assertFalse(session.allowsDelivery("unbound"))
        provider.answersFiles = false
        assertFalse(session.allowsDelivery(id))
        assertEquals(QueueState.SEALED, database.segmentDao().segmentById(id)?.state)
        provider.answersFiles = true
        assertTrue(session.allowsDelivery(id))
        file.writeBytes(pngWithSoftware("Android 16"))
        assertFalse(session.allowsDelivery(id))
        assertTrue(database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).isEmpty())
        assertTrue(decodeBook(bookFile.readText()).staged.isEmpty())
    }

    @Test fun editReplacesTheStagedCopyDuringTheOrdinaryCheck() {
        val (file, id) = waitingScreenshot()
        allowSealing = true
        file.writeBytes(pngWithSoftware("Android 16"))
        assertTrue(session.runCheckBlocking())
        assertEquals(DISCARDED_LOCALLY, database.segmentDao().segmentById(id)?.lastError)
        val replacement = database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).single()
        assertTrue(session.allowsDelivery(replacement.id))
        assertEquals(replacement.id, decodeBook(bookFile.readText()).staged.single().segmentId)
    }

    @Test fun anEditWithoutScreenshotProofSettlesTheBackfillAndDropsTheWaitingCopy() {
        val (file, id) = waitingScreenshot()
        file.writeBytes(pngWithSoftware("Other"))
        assertTrue(session.runCheckBlocking())
        assertEquals(DISCARDED_LOCALLY, database.segmentDao().segmentById(id)?.lastError)
        assertTrue(database.segmentDao().segmentsForDrain(SCREENSHOTS_STREAM).isEmpty())
        assertEquals(1, session.ui.backfillDone)
    }

    @Test fun unfixableFailedAndRetiredScreenshotsDoNotCountAsWaitingOrResealAcrossScans() {
        val spool = files.resolve("spool").toPath()
        val delivery = FolderDelivery(spool, database)

        val failedBytes = pngWithSoftware("Android 15")
        val unprovenBytes = pngWithSoftware("Android 16")
        val failedSha = java.security.MessageDigest.getInstance("SHA-256").digest(failedBytes)
            .joinToString("") { "%02x".format(it) }
        val unprovenSha = java.security.MessageDigest.getInstance("SHA-256").digest(unprovenBytes)
            .joinToString("") { "%02x".format(it) }

        val failedFile = files.resolve("failed-shot.png").apply { writeBytes(failedBytes) }
        val unprovenFile = files.resolve("unproven-shot.png").apply { writeBytes(unprovenBytes) }
        provider.files["failed-doc"] = failedFile
        provider.files["unproven-doc"] = unprovenFile

        val failedId = sealFixture(delivery, "2026-11-03T15:00:00Z", failedBytes)
        val unprovenId = sealFixture(delivery, "2026-11-03T15:05:00Z", unprovenBytes)
        database.segmentDao().updateState(failedId, QueueState.FAILED)
        database.segmentDao().recordFailure(failedId, 422, "hard failure")
        database.segmentDao().updateState(unprovenId, QueueState.FAILED)
        database.segmentDao().recordFailure(unprovenId, null, "local copy unproven: symlink")

        val book = ScreenshotBook(
            treeUri = tree.toString(),
            confirmed = true,
            frozen = setOf("failed-doc", "unproven-doc"),
            staged = listOf(
                StagedShot("failed-doc", failedSha, "2026-11-03T15:00:00Z", "file", failedId, 1_793_718_000_000L, tree.toString()),
                StagedShot("unproven-doc", unprovenSha, "2026-11-03T15:05:00Z", "file", unprovenId, 1_793_718_300_000L, tree.toString()),
            ),
        )
        startWith(book)
        provider.listing = Listing.EMPTY

        // Pass 1: unproven settles to DELIVERED; failed stays staged (so not re-sealed!) and excluded from ui.waiting.
        assertTrue(session.runCheckBlocking())
        assertEquals(0, session.ui.waiting)
        assertEquals(0, session.ui.refusedSize)
        assertEquals(0, session.ui.refusedUnread)
        val afterFirst = decodeBook(bookFile.readText())
        assertEquals(listOf("failed-doc"), afterFirst.staged.map { it.documentId })
        assertTrue(afterFirst.received.any { it.sha256 == unprovenSha && it.end == ReceivedEnd.DELIVERED })
        assertEquals(2, database.segmentDao().segmentsByState(QueueState.FAILED).size)
        assertEquals(0, database.segmentDao().pendingCount(SCREENSHOTS_STREAM))

        // Retire the failed screenshot via FailedSegmentRetirer -> EVICTED + DISCARDED_LOCALLY.
        val retireResult = app.solstone.platform.persistence.room.FailedSegmentRetirer(spool, database.segmentDao())
            .retire(failedId)
        assertEquals(app.solstone.platform.persistence.room.FailedSegmentRetirementResult.Retired, retireResult)

        // Pass 2 & Pass 3: records DISCARDED, drops staged, settles backfill, and NEVER re-seals on follow-up scans.
        assertTrue(session.runCheckBlocking())
        assertTrue(session.runCheckBlocking())
        val afterRetire = decodeBook(bookFile.readText())
        assertTrue(afterRetire.staged.isEmpty())
        assertTrue(afterRetire.received.any { it.sha256 == failedSha && it.end == ReceivedEnd.DISCARDED })
        assertEquals(2, session.ui.backfillDone)
        assertEquals(0, session.ui.waiting)
        assertEquals(0, session.ui.refusedSize)
        assertEquals(0, session.ui.refusedUnread)
        assertEquals(0, database.segmentDao().pendingCount(SCREENSHOTS_STREAM))
        assertEquals(0, database.segmentDao().segmentsByState(QueueState.SEALED).size)
    }

    private fun waitUntil(label: String, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (!predicate()) {
            assertTrue("timed out waiting for: $label", System.currentTimeMillis() < deadline)
            Thread.sleep(25)
        }
    }

    /** Twenty files to read. [onFirst] runs while the first one is read. Returns the ones read so far. */
    private fun manyFiles(onFirst: () -> Unit): Set<String> {
        repeat(20) { provider.files["photo-$it"] = files.resolve("photo-$it.png").apply { writeText("not a picture") } }
        provider.answersFiles = true
        val opened = Collections.synchronizedSet(LinkedHashSet<String>())
        provider.onOpen = { id -> if (opened.add(id) && opened.size == 1) onFirst() }
        return opened
    }

    @Test fun offThatCantBeSavedCountsAndIsSavedAtALaterCheck() {
        for (blocksWish in listOf(true, false)) {
            enabled = true
            startWith(prior)
            if (blocksWish) canSaveWish = false else assertTrue(blocker.resolve("in the way").mkdirs())
            session.turnOff()
            // The background check still comes, although nothing is on.
            assertTrue(session.runCheckBlocking())
            assertFalse(session.ui.enabled)
            assertTrue(session.ui.isChoiceUnsaved)

            canSaveWish = true
            blocker.deleteRecursively()
            assertTrue(session.runCheckBlocking())
            assertFalse(session.ui.isChoiceUnsaved)
            session.close()
            openSession()
            assertTrue(session.runCheckBlocking())
            assertFalse(enabled || session.ui.enabled)
            assertFalse(decodeBook(bookFile.readText()).confirmed)
            session.close()
        }
    }

    @Test fun offHoldsAfterARestartWhenOnlyTheBookOrTheSwitchCouldBeSaved() {
        for (blocksWish in listOf(true, false)) {
            enabled = true
            startWith(prior.copy(staged = emptyList()))
            if (blocksWish) canSaveWish = false else assertTrue(blocker.resolve("in the way").mkdirs())
            session.turnOff()
            assertTrue(session.runCheckBlocking())
            session.close()

            val opened = manyFiles {}
            openSession()
            assertTrue(session.runCheckBlocking())
            assertFalse(session.ui.enabled || session.ui.confirmed)
            // The page asks how far back again, as after any Off.
            assertTrue(session.ui.reconfirm)
            assertTrue(opened.isEmpty())
            session.close()

            canSaveWish = true
            blocker.deleteRecursively()
        }
    }

    /** The app starts again while its record is there and can't be read. Run what this returns to give it back. */
    private fun restartWithoutTheRecord(pauses: List<PauseSpan> = emptyList()): () -> Unit {
        startWith(prior.copy(staged = emptyList(), pauses = pauses))
        session.close()
        val aside = files.resolve("screenshots/aside")
        assertTrue(bookFile.renameTo(aside))
        assertTrue(bookFile.mkdir())
        openSession()
        return {
            assertTrue(bookFile.delete())
            assertTrue(aside.renameTo(bookFile))
        }
    }

    @Test fun aRecordThatCantBeReadIsLeftAloneAndReadAtALaterLook() {
        val giveBack = restartWithoutTheRecord()
        val opened = manyFiles {}
        assertTrue(session.runCheckBlocking())
        session.setHistory(HistoryChoice.ALL)
        assertTrue(session.runCheckBlocking())
        assertTrue(enabled)
        assertTrue(session.ui.isChoiceNotSaved)
        assertFalse(session.ui.isChoiceUnsaved)
        assertTrue(opened.isEmpty())

        giveBack()
        assertTrue(session.runCheckBlocking())
        assertTrue(enabled && session.ui.enabled && session.ui.confirmed)
        assertEquals(prior.history, session.ui.history)
        assertFalse(session.ui.isChoiceUnsaved)
        assertTrue(session.ui.isChoiceNotSaved)
    }

    @Test fun offHoldsWhenTheRecordCantBeRead() {
        val giveBack = restartWithoutTheRecord()
        session.turnOff()
        assertTrue(session.runCheckBlocking())
        assertFalse(enabled)

        giveBack()
        assertTrue(session.runCheckBlocking())
        assertFalse(enabled || session.ui.enabled || session.ui.confirmed)
        assertFalse(decodeBook(bookFile.readText()).confirmed)
    }

    @Test fun offHoldsWhenNeitherTheRecordNorTheSwitchWorks() {
        for (switchWorksFirst in listOf(true, false)) {
            enabled = true
            canSaveWish = false
            val giveBack = restartWithoutTheRecord()
            session.turnOff()
            assertTrue(session.runCheckBlocking())
            assertTrue(enabled && session.ui.isChoiceUnsaved)

            canSaveWish = true
            if (switchWorksFirst) {
                assertTrue(session.runCheckBlocking())
                assertFalse(enabled || session.ui.isChoiceUnsaved)
            }
            giveBack()
            assertTrue(session.runCheckBlocking())
            assertFalse(enabled || session.ui.enabled || session.ui.confirmed)
            assertTrue(session.ui.reconfirm)
            assertFalse(decodeBook(bookFile.readText()).confirmed)
            session.close()
        }
    }

    @Test fun aStopWhileTheRecordCantBeReadKeepsItsTimes() {
        for (before in listOf(emptyList<PauseSpan>(), listOf(PauseSpan(10L, null)))) {
            val giveBack = restartWithoutTheRecord(before)
            val from = System.currentTimeMillis()
            stopped = true
            session.onOwnerStopRequested()
            assertTrue(session.runCheckBlocking())
            stopped = false
            session.onPauseChanged()
            assertTrue(session.runCheckBlocking())
            val times = from..System.currentTimeMillis()

            Thread.sleep(20)
            giveBack()
            assertTrue(session.runCheckBlocking())
            assertTrue(session.ui.enabled && !session.ui.paused)
            val pause = decodeBook(bookFile.readText()).pauses.single()
            // One that was already open goes on until the stop ends.
            assertTrue(if (before.isEmpty()) pause.startInclusiveMs in times else pause.startInclusiveMs == 10L)
            assertTrue(pause.endExclusiveMs!! in times)
            session.close()
        }
    }

    @Test fun aFolderPickedWhileTheRecordCantBeReadIsNotApplied() {
        val giveBack = restartWithoutTheRecord()
        assertTrue(session.runCheckBlocking())
        assertTrue(session.ui.isUnread)

        giveBack()
        session.choose(tree)
        assertTrue(session.runCheckBlocking())
        assertTrue(enabled && session.ui.enabled && session.ui.confirmed)
        assertFalse(session.ui.isUnread)
    }

    @Test fun nothingIsReadFromTheFolderWhileTheSwitchCantBeRead() {
        canReadWish = false
        enabled = false
        startWith(prior.copy(staged = emptyList()))
        val opened = manyFiles {}
        session.check()
        assertTrue(session.runCheckBlocking())
        assertTrue(session.ui.confirmed)
        assertTrue(opened.isEmpty())

        canReadWish = true
        enabled = true
        assertTrue(session.runCheckBlocking())
        assertTrue(session.ui.enabled)
        assertFalse(opened.isEmpty())
    }

    @Test fun aReceiptThatCantBeSavedIsSavedAtALaterCheckWithoutANotice() {
        val delivery = FolderDelivery(files.resolve("spool").toPath(), database)
        val sentId = sealFixture(delivery, "2026-11-03T14:35:00Z", byteArrayOf(1, 2, 3))
        database.segmentDao().updateState(sentId, QueueState.UPLOADED)
        database.segmentDao().recordUploaded(sentId)
        val staged = StagedShot("sent-doc", "hash-sent", "2026-11-03T14:35:00Z", "platform", sentId, 1, tree.toString())
        startWith(ScreenshotBook(treeUri = tree.toString(), confirmed = true, staged = listOf(staged)))

        assertTrue(blocker.resolve("in the way").mkdirs())
        assertTrue(session.runCheckBlocking())
        assertFalse(session.ui.isChoiceUnsaved)
        assertEquals(listOf(staged), decodeBook(bookFile.readText()).staged)

        blocker.deleteRecursively()
        assertTrue(session.runCheckBlocking())
        val saved = decodeBook(bookFile.readText())
        assertTrue(saved.staged.isEmpty())
        assertEquals(listOf(ReceivedEnd.DELIVERED), saved.received.map { it.end })
    }

    @Test fun offDoesntWaitForTheRestOfALongLook() {
        val opened = manyFiles {
            session.turnOff()
            session.onForeground(false)
        }
        startWith(prior.copy(staged = emptyList()))
        session.check()
        waitUntil("off") { !enabled }
        assertTrue(session.runCheckBlocking())
        assertEquals(1, opened.size)
        assertFalse(decodeBook(bookFile.readText()).confirmed)
    }

    @Test fun aSetupMakesWayForALaterChoiceOnceTheAppIsPutAway() {
        enabled = false
        val readBefore = AtomicReference<Int>()
        val opened = manyFiles {
            session.setHistory(HistoryChoice.ALL)
            session.onForeground(false)
        }
        startWith(prior.copy(confirmed = false, frozen = emptySet(), staged = emptyList()))
        session.setListener {
            if (session.ui.history == HistoryChoice.ALL) readBefore.compareAndSet(null, opened.size)
        }
        session.confirm()
        waitUntil("the later choice") { readBefore.get() != null }
        assertEquals(1, readBefore.get())
        assertTrue(session.runCheckBlocking())
        assertFalse(enabled || session.ui.confirmed)
        val saved = decodeBook(bookFile.readText())
        assertFalse(saved.confirmed)
        assertEquals(HistoryChoice.ALL, saved.history)
    }

    @Test fun aSetupMakesWayForANewPairing() {
        enabled = false
        val isReset = AtomicReference<Boolean>()
        val reset = Thread { isReset.set(session.restartFirstSetup()) }
        manyFiles {
            reset.start()
            waitUntil("the new pairing waits") { reset.state == Thread.State.TIMED_WAITING }
        }
        startWith(prior.copy(confirmed = false, frozen = emptySet(), staged = emptyList()))
        val wasOn = AtomicReference(false)
        session.setListener { if (session.ui.enabled) wasOn.set(true) }
        session.confirm()
        waitUntil("the new pairing") { isReset.get() != null }
        assertEquals(true, isReset.get())
        assertTrue(session.runCheckBlocking())
        assertFalse(wasOn.get() || session.ui.confirmed)
    }

    @Test fun nothingMoreIsSentFromTheTapOnOffOrPause() {
        for (hold in listOf<(ScreenshotSession) -> Unit>({ it.turnOff() }, { it.pause() })) {
            enabled = true
            val couldSend = AtomicReference<Pair<Boolean, Boolean>>()
            manyFiles {
                val before = session.allowsDelivery()
                hold(session)
                couldSend.set(before to session.allowsDelivery())
            }
            startWith(prior.copy(staged = emptyList()))
            session.check()
            waitUntil("the tap") { couldSend.get() != null }
            assertEquals(true to false, couldSend.get())
            assertTrue(session.runCheckBlocking())
            assertFalse(session.allowsDelivery())
            session.close()
        }
    }

    @Test fun offDoesntWaitForAJournalThatDoesntAnswer() {
        startWith(prior.copy(staged = emptyList()))
        val asked = CountDownLatch(1)
        val answer = CountDownLatch(1)
        val client = object : PlHttpClient {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse {
                asked.countDown()
                answer.await(30, TimeUnit.SECONDS)
                return HttpResponse(200, emptyMap(), """{"capabilities":["screenshots"]}""".toByteArray())
            }
        }
        val maySend = AtomicReference<Boolean>()
        val sender = thread { maySend.set(session.prepareDelivery(client, pairingCurrent = { true })) }
        try {
            assertTrue(asked.await(5, TimeUnit.SECONDS))
            session.turnOff()
            waitUntil("off") { !enabled }
        } finally {
            answer.countDown()
            sender.join()
        }
        assertEquals(false, maySend.get())
    }

    private fun buildScreenshotPng(software: String, extraPad: Int = 0, width: Int = 2, height: Int = 2): ByteArray {
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        fun chunk(type: String, data: ByteArray): ByteArray {
            val crc = CRC32()
            val tb = type.toByteArray(Charsets.US_ASCII)
            crc.update(tb)
            crc.update(data)
            val head = ByteBuffer.allocate(8).putInt(data.size).put(tb).array()
            val tail = ByteBuffer.allocate(4).putInt(crc.value.toInt()).array()
            return head + data + tail
        }
        val ihdr = ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(2).put(0).put(0).put(0).array()
        val text = "Software".toByteArray(Charsets.US_ASCII) + 0 + software.toByteArray(Charsets.UTF_8)
        val padChunk = if (extraPad > 0) chunk("tEXt", ("Pad\u0000").toByteArray(Charsets.US_ASCII) + ByteArray(extraPad)) else byteArrayOf()
        return sig + chunk("IHDR", ihdr) + chunk("tEXt", text) + padChunk + chunk("IEND", byteArrayOf())
    }

    private fun addFixtureFile(
        docId: String,
        bytes: ByteArray,
        mtimeMs: Long,
        reportedSize: Long? = null,
    ): File {
        provider.answersFiles = true
        val dir = files.resolve("fixture-docs").apply { mkdirs() }
        val f = File(dir, "$docId.png").apply { writeBytes(bytes) }
        provider.files[docId] = f
        provider.mtimes[docId] = mtimeMs
        if (reportedSize != null) provider.reportedSizes[docId] = reportedSize else provider.reportedSizes.remove(docId)
        return f
    }

    private fun runUnconfirmedPreviewCheck() {
        var sawCounting = false
        val done = CountDownLatch(1)
        session.setListener {
            if (session.ui.counting) {
                sawCounting = true
            } else if (sawCounting) {
                done.countDown()
            }
        }
        try {
            session.check()
            assertTrue("unconfirmed preview check timed out", done.await(15, TimeUnit.SECONDS))
        } finally {
            session.setListener {}
        }
    }

    @Test fun coldScanDefersSha256AndPersistedHeaderCacheSkipsRereadsAcrossRestart() {
        allowSealing = true
        val now = System.currentTimeMillis()
        val lower = now - 30L * 86_400_000L
        val pauseStart = now - 500_000L
        val pauseEnd = now - 400_000L
        val privStart = now - 300_000L
        val privEnd = now - 200_000L

        val prevPrivate = PrivateScreens.current
        val privDir = files.resolve("private-screens")
        val priv = PrivateScreens(privDir).apply {
            begin("span-1", privStart, 1, ZoneId.systemDefault())
            close("span-1", privEnd)
        }
        PrivateScreens.current = priv
        try {
            addFixtureFile("not-shot", buildScreenshotPng("CameraApp"), now - 60_000L)
            addFixtureFile("old-shot", buildScreenshotPng("Android 16"), lower - 10_000L)
            addFixtureFile("paused-shot", buildScreenshotPng("Android 16"), pauseStart + 10_000L)
            addFixtureFile("priv-shot", buildScreenshotPng("Android 16"), privStart + 10_000L)
            addFixtureFile(
                "oversize-shot",
                buildScreenshotPng("Android 16", extraPad = SCREENSHOT_HEAD_BYTES + 128),
                now - 50_000L,
                reportedSize = SCREENSHOT_MAX_BYTES + 1L,
            )
            addFixtureFile("unread-frozen", buildScreenshotPng("Android 16", width = 0, height = 0), now - 45_000L)
            addFixtureFile("unread-post", buildScreenshotPng("Android 16", width = 0, height = 0), now - 42_000L)
            addFixtureFile("eligible-shot", buildScreenshotPng("Android 16"), now - 30_000L)

            val opened = Collections.synchronizedList(mutableListOf<String>())
            provider.onOpen = { opened += it }
            hashCalls.set(0)

            startWith(
                ScreenshotBook(
                    treeUri = tree.toString(),
                    confirmed = true,
                    lowerBoundMs = lower,
                    frozen = setOf("not-shot", "oversize-shot", "unread-frozen", "eligible-shot"),
                    pauses = listOf(PauseSpan(pauseStart, pauseEnd)),
                ),
                initialKnown = "",
            )
            assertTrue(session.runCheckBlocking())

            // Cold check #1: hasher ran ONLY on eligible-shot + unreadable/oversize? Wait: oversize has bytes=null,
            // unreadable has bytes!=null and is eligible by time, so eligible-shot + unread-frozen + unread-post hash;
            // NOT not-shot, old-shot, paused-shot, or priv-shot!
            assertEquals(3, hashCalls.get())
            assertEquals(1, session.ui.refusedSize)
            assertEquals(2, session.ui.refusedUnread)
            val b1 = decodeBook(bookFile.readText())
            assertEquals(1, b1.staged.size)
            assertEquals("eligible-shot", b1.staged.single().documentId)
            assertTrue(b1.marks.any { it.documentId == "not-shot" && it.end == ReceivedEnd.GONE })
            assertTrue(b1.marks.any { it.documentId == "oversize-shot" && it.end == ReceivedEnd.REFUSED_SIZE })
            assertTrue(b1.marks.any { it.documentId == "unread-frozen" && it.end == ReceivedEnd.UNREADABLE })
            val savedKnown = decodeKnown(knownFile.readText())
            assertTrue(savedKnown["old-shot"]?.verdict is KnownVerdict.Header)
            assertTrue(savedKnown["paused-shot"]?.verdict is KnownVerdict.Header)
            assertTrue(savedKnown["priv-shot"]?.verdict is KnownVerdict.Header)
            assertTrue(savedKnown["oversize-shot"]?.verdict is KnownVerdict.Header)
            assertTrue(savedKnown["unread-frozen"]?.verdict is KnownVerdict.Header)
            assertTrue(savedKnown["unread-post"]?.verdict is KnownVerdict.Header)

            // Reopen fresh session (cold restart): check #2 must do 0 folder.read() and 0 hasher calls on unchanged files!
            session.close()
            bookFile.writeText(
                encodeBook(
                    b1.copy(
                        staged = emptyList(),
                        received = listOf(ReceivedHash(b1.staged.single().sha256, ReceivedEnd.DELIVERED)),
                    ),
                ),
            )
            val updatedKnown = savedKnown.toMutableMap()
            updatedKnown["eligible-shot"] = KnownFile(
                "eligible-shot",
                provider.files["eligible-shot"]!!.length(),
                provider.mtimes["eligible-shot"]!!,
                KnownVerdict.InJournal,
            )
            knownFile.writeText(encodeKnown(updatedKnown.values))

            opened.clear()
            hashCalls.set(0)
            openSession()
            assertTrue(session.runCheckBlocking())
            assertTrue("expected 0 reads on unchanged cached files, saw $opened", opened.isEmpty())
            assertEquals(0, hashCalls.get())
            assertEquals(1, session.ui.refusedSize)
            assertEquals(2, session.ui.refusedUnread)
            val b2 = decodeBook(bookFile.readText())
            assertTrue(b2.marks.any { it.documentId == "oversize-shot" && it.end == ReceivedEnd.REFUSED_SIZE })
            assertTrue(b2.marks.any { it.documentId == "unread-frozen" && it.end == ReceivedEnd.UNREADABLE })

            // retryUnread() MUST bypass Header cache for BOTH frozen AND post-confirm (non-frozen!) unreadable shots!
            val beforeRetryChecked = session.ui.lastChecked ?: 0L
            Thread.sleep(2)
            opened.clear()
            val retryDone = CountDownLatch(1)
            session.setListener {
                if ((session.ui.lastChecked ?: 0L) > beforeRetryChecked &&
                    "unread-frozen" in opened && "unread-post" in opened
                ) retryDone.countDown()
            }
            session.retryUnread()
            assertTrue("retryUnread must re-read both frozen and post-confirm unreadable shots, saw $opened", retryDone.await(15, TimeUnit.SECONDS))
            session.setListener {}
            assertTrue("unread-frozen" in opened)
            assertTrue("unread-post" in opened)

            // Negative twin: adding a brand-new eligible screenshot opens, hashes, and seals it
            opened.clear()
            hashCalls.set(0)
            addFixtureFile("new-shot", buildScreenshotPng("Android 16", extraPad = 4), now - 10_000L)
            assertTrue(session.runCheckBlocking())
            assertEquals(listOf("new-shot"), opened)
            assertEquals(1, hashCalls.get())
            assertEquals("new-shot", decodeBook(bookFile.readText()).staged.single().documentId)
        } finally {
            PrivateScreens.current = prevPrivate
        }
    }

    @Test fun headerCacheHonorsDynamicPrivateScreensPauseEqualStatReplacementAndEligibleIdsReuse() {
        allowSealing = true
        val now = System.currentTimeMillis()
        val tShot = now - 60_000L

        val prevPrivate = PrivateScreens.current
        val privDir = files.resolve("private-screens-dyn")
        val priv = PrivateScreens(privDir).apply {
            begin("span-a", tShot - 5_000L, 1, ZoneId.systemDefault())
            close("span-a", tShot + 5_000L)
        }
        PrivateScreens.current = priv
        try {
            // 1. Pre-confirm preview caches Header even when excluded by PrivateScreens or >30d, and confirm() reuses Header in eligibleIds()
            addFixtureFile("dyn-shot", buildScreenshotPng("Android 16"), tShot)
            addFixtureFile("ok-shot", buildScreenshotPng("Android 16", extraPad = 7), now - 20_000L)
            addFixtureFile("will-be-hidden", buildScreenshotPng("Android 16", extraPad = 9), now - 18_000L)
            addFixtureFile("older-than-30d", buildScreenshotPng("Android 16", extraPad = 11), now - 45L * 86_400_000L)

            val opened = Collections.synchronizedList(mutableListOf<String>())
            provider.onOpen = { opened += it }
            enabled = false
            startWith(
                ScreenshotBook(treeUri = tree.toString(), confirmed = false, history = HistoryChoice.LAST_30_DAYS),
                initialKnown = "",
            )
            runUnconfirmedPreviewCheck()
            assertEquals(2, session.ui.previewCount)
            assertEquals(4, opened.size)

            // Widening history to ALL re-evaluates Header-cached older-than-30d with 0 re-reads!
            opened.clear()
            var sawWideCounting = false
            val wideDone = CountDownLatch(1)
            session.setListener {
                if (session.ui.counting) sawWideCounting = true
                else if (sawWideCounting && session.ui.history == HistoryChoice.ALL) wideDone.countDown()
            }
            session.setHistory(HistoryChoice.ALL)
            assertTrue("setHistory(ALL) preview check timed out", wideDone.await(15, TimeUnit.SECONDS))
            session.setListener {}
            assertEquals(3, session.ui.previewCount)
            assertTrue("widening history to ALL must use Header cache with 0 reads, saw $opened", opened.isEmpty())

            // Narrow back to LAST_30_DAYS + bidirectional PrivateScreens direction 1: adding a covering span hides will-be-hidden with 0 reads!
            priv.begin("span-b", now - 19_000L, 1, ZoneId.systemDefault())
            priv.close("span-b", now - 17_000L)
            opened.clear()
            var sawNarrowCounting = false
            val narrowDone = CountDownLatch(1)
            session.setListener {
                if (session.ui.counting) sawNarrowCounting = true
                else if (sawNarrowCounting && session.ui.history == HistoryChoice.LAST_30_DAYS) narrowDone.countDown()
            }
            session.setHistory(HistoryChoice.LAST_30_DAYS)
            assertTrue("setHistory(LAST_30_DAYS) preview check timed out", narrowDone.await(15, TimeUnit.SECONDS))
            session.setListener {}
            assertEquals(1, session.ui.previewCount)
            assertTrue("preview check after PrivateScreens + history change should read 0 files, saw $opened", opened.isEmpty())

            // confirm() calls eligibleIds() using cached Header with 0 reads, then its own checkNow seals ok-shot
            // (confirm() also enqueues WorkManager's periodic worker which may run an immediate checkNow() and
            // hash-verify the already-staged ok-shot, so assert strictly on the set of opened document IDs).
            opened.clear()
            session.confirm()
            waitUntil("confirm check sealed ok-shot") { session.ui.confirmed && session.ui.waiting == 1 }
            runCatching {
                androidx.work.WorkManager.getInstance(ApplicationProvider.getApplicationContext())
                    .cancelUniqueWork(SCREENSHOTS_WORK_NAME)
                    .result
                    .get(5, TimeUnit.SECONDS)
            }
            assertEquals(setOf("ok-shot"), opened.toSet())
            assertEquals(setOf("ok-shot"), decodeBook(bookFile.readText()).frozen)

            // Bidirectional PrivateScreens direction 2: clearing PrivateScreens admits previously excluded dyn-shot & will-be-hidden dynamically!
            PrivateScreens.current = null
            opened.clear()
            assertTrue(session.runCheckBlocking())
            val stagedIds = decodeBook(bookFile.readText()).staged.map { it.documentId }.toSet()
            assertTrue("dyn-shot" in stagedIds)
            assertTrue("will-be-hidden" in stagedIds)

            // Pause & resume semantics (aligned to whole-second boundaries since modifiedWhen() truncates to whole seconds):
            session.pause()
            waitUntil("paused") { session.ui.sourcePaused && session.ui.paused }
            val duringPauseMs = ((System.currentTimeMillis() / 1_000L) + 1L) * 1_000L
            while (System.currentTimeMillis() <= duringPauseMs) Thread.sleep(25)
            addFixtureFile("during-pause", buildScreenshotPng("Android 16", extraPad = 15), duringPauseMs)
            assertTrue(session.runCheckBlocking())
            assertFalse("during-pause" in decodeBook(bookFile.readText()).staged.map { it.documentId })
            // Resume AFTER duringPauseMs so closed pause span [startInclusiveMs, endExclusiveMs) strictly contains duringPauseMs;
            // place after-resume on the next whole-second boundary AFTER endExclusiveMs!
            while (System.currentTimeMillis() <= duringPauseMs + 50L) Thread.sleep(25)
            session.resume()
            waitUntil("resumed") { !session.ui.sourcePaused && !session.ui.paused }
            val afterResumeMs = ((System.currentTimeMillis() / 1_000L) + 1L) * 1_000L
            while (System.currentTimeMillis() <= afterResumeMs) Thread.sleep(25)
            addFixtureFile("after-resume", buildScreenshotPng("Android 16", extraPad = 21), afterResumeMs)
            assertTrue(session.runCheckBlocking())
            val afterResumeIds = decodeBook(bookFile.readText()).staged.map { it.documentId }.toSet()
            assertFalse("during-pause" in afterResumeIds)
            assertTrue("after-resume" in afterResumeIds)

            // Equal-stat replacement on fall-through: cache eligible Header for eq-shot, then overwrite
            // with IDENTICAL length & mtime using CameraApp! (NotScreenshot) -> must seal 0 segments!
            val shotBytes = buildScreenshotPng("Android 16")
            val camBytes = buildScreenshotPng("CameraApp!")
            assertEquals(shotBytes.size, camBytes.size)
            val eqMtime = now - 15_000L
            val eqFile = addFixtureFile("eq-shot", shotBytes, eqMtime)
            val currentKnown = decodeKnown(knownFile.readText()).toMutableMap()
            currentKnown["eq-shot"] = KnownFile(
                "eq-shot",
                eqFile.length(),
                eqMtime,
                KnownVerdict.Header(app.solstone.core.screenshots.ShotKind.PNG, null, null, null),
            )
            session.close()
            knownFile.writeText(encodeKnown(currentKnown.values))
            eqFile.writeBytes(camBytes)

            val stagedBefore = decodeBook(bookFile.readText()).staged.size
            openSession()
            assertTrue(session.runCheckBlocking())
            assertEquals(stagedBefore, decodeBook(bookFile.readText()).staged.size)
            assertEquals(KnownVerdict.NotScreenshot, decodeKnown(knownFile.readText())["eq-shot"]?.verdict)

            // choose(newTree) MUST clear known so a colliding relative documentId ("eq-shot") with identical
            // (size, mtime) cached as NotScreenshot on tree 1 is re-read and counted as a real screenshot on tree 2!
            val otherTree = Uri.parse("content://app.solstone.test.folder/tree/other")
            assertEquals(KnownVerdict.NotScreenshot, decodeKnown(knownFile.readText())["eq-shot"]?.verdict)
            session.close()
            // Replace tree 2's contents with ONLY a real screenshot reusing "eq-shot" and identical (size, mtime)!
            provider.files.clear()
            provider.mtimes.clear()
            provider.reportedSizes.clear()
            addFixtureFile("eq-shot", shotBytes, eqMtime)
            opened.clear()
            session = ScreenshotSession(
                context, database, files.resolve("spool").toPath(),
                wishOn = { enabled }, setEnabled = { if (canSaveWish) enabled = it; canSaveWish },
                ownerStopped = { stopped }, onSealed = { check(allowSealing) { "unexpected delivery" } }, onChanged = {},
                folder = SafFolder(
                    ContentResolver.wrap(provider),
                    takeGrant = {},
                    hasGrant = { it == tree || it == otherTree },
                ),
                isTurnedOff = { canReadWish && !enabled },
                hasher = ::testSha256,
            )
            var sawSwitchCounting = false
            val switchDone = CountDownLatch(1)
            session.setListener {
                if (session.ui.counting) sawSwitchCounting = true
                else if (sawSwitchCounting && session.grantedTreeUri() == otherTree.toString()) switchDone.countDown()
            }
            session.choose(otherTree)
            assertTrue("choose(otherTree) preview check timed out", switchDone.await(15, TimeUnit.SECONDS))
            session.setListener {}
            assertEquals(listOf("eq-shot"), opened)
            assertEquals(1, session.ui.previewCount)
            assertTrue(decodeKnown(knownFile.readText())["eq-shot"]?.verdict is KnownVerdict.Header)
        } finally {
            PrivateScreens.current = prevPrivate
        }
    }

    @Test fun preConfirmCountWithNonEmptyReceivedDeduplicatesAlreadyDeliveredCachedShots() {
        val now = System.currentTimeMillis()
        val shotBytes = buildScreenshotPng("Android 16")
        val sha = testSha256(shotBytes)
        addFixtureFile("dup-shot", shotBytes, now - 30_000L)
        val knownLine = encodeKnown(
            listOf(
                KnownFile(
                    "dup-shot",
                    shotBytes.size.toLong(),
                    provider.mtimes["dup-shot"]!!,
                    KnownVerdict.Header(app.solstone.core.screenshots.ShotKind.PNG, null, null, null),
                ),
            ),
        )
        val opened = Collections.synchronizedList(mutableListOf<String>())
        provider.onOpen = { opened += it }
        hashCalls.set(0)
        enabled = false
        startWith(
            ScreenshotBook(
                treeUri = tree.toString(),
                confirmed = false,
                history = HistoryChoice.LAST_30_DAYS,
                received = listOf(ReceivedHash(sha, ReceivedEnd.DELIVERED)),
            ),
            initialKnown = knownLine,
        )
        runUnconfirmedPreviewCheck()
        assertEquals(listOf("dup-shot"), opened)
        assertEquals(1, hashCalls.get())
        assertEquals(0, session.ui.previewCount)
    }

    @Test fun midScanCancellationPersistsStagedDiscardReplacedMarksAndKnownWithoutPartialRetainAll() {
        allowSealing = true
        val now = System.currentTimeMillis()
        val spool = files.resolve("spool").toPath()
        val delivery = FolderDelivery(spool, database)
        val discardedSegId = sealFixture(delivery, "2026-11-03T14:32:07Z", byteArrayOf(1, 2, 3))
        val deliveredSegId = sealFixture(delivery, "2026-11-03T14:32:08Z", byteArrayOf(4, 5, 6))

        val replacedDiscardBytes = buildScreenshotPng("Android 16", extraPad = 11)
        val replacedDeliverBytes = buildScreenshotPng("Android 16", extraPad = 13)
        val freshBytes = buildScreenshotPng("Android 16", extraPad = 17)
        val cancelBytes = buildScreenshotPng("Android 16", extraPad = 19)

        addFixtureFile("shot-discard", replacedDiscardBytes, now - 40_000L)
        addFixtureFile("shot-deliver", replacedDeliverBytes, now - 35_000L)
        addFixtureFile("shot-fresh", freshBytes, now - 30_000L)
        addFixtureFile("shot-cancel", cancelBytes, now - 25_000L)

        var sealedSignals = 0
        var shouldCancel = false
        var flippedDelivered = false
        provider.onOpen = { docId ->
            // Flip deliveredSegId to UPLOADED AFTER observeStaged() ran, right before discardReplaced()!
            if (docId == "shot-deliver" && !flippedDelivered) {
                flippedDelivered = true
                assertEquals(1, database.segmentDao().updateState(deliveredSegId, QueueState.UPLOADED))
            }
            if (docId == "shot-cancel") {
                shouldCancel = true
                throw android.os.OperationCanceledException("mid-scan cancel")
            }
        }
        val priorKnown = encodeKnown(listOf(KnownFile("unseen-yet", 10, 123, KnownVerdict.NotScreenshot)))
        bookFile.parentFile!!.mkdirs()
        bookFile.writeText(
            encodeBook(
                ScreenshotBook(
                    treeUri = tree.toString(),
                    confirmed = true,
                    lowerBoundMs = now - 86_400_000L,
                    frozen = setOf("shot-deliver", "unseen-frozen"),
                    staged = listOf(
                        StagedShot("shot-discard", "old-sha-discard", "2026-11-03T14:32:07Z", "platform", discardedSegId, 1, tree.toString()),
                        StagedShot("shot-deliver", "old-sha-deliver", "2026-11-03T14:32:08Z", "platform", deliveredSegId, 2, tree.toString()),
                    ),
                ),
            ),
        )
        knownFile.writeText(priorKnown)
        session = ScreenshotSession(
            context, database, spool,
            wishOn = { enabled }, setEnabled = { if (canSaveWish) enabled = it; canSaveWish },
            ownerStopped = { stopped }, onSealed = { sealedSignals++ }, onChanged = {},
            folder = SafFolder(ContentResolver.wrap(provider)) { it == tree },
            isTurnedOff = { canReadWish && !enabled },
            hasher = ::testSha256,
        )

        assertFalse(session.runCheckBlocking(stopped = { shouldCancel }))
        assertTrue(flippedDelivered)
        assertTrue(sealedSignals >= 1)

        val savedBook = decodeBook(bookFile.readText())
        assertFalse(savedBook.staged.any { it.segmentId == discardedSegId })
        assertFalse(savedBook.staged.any { it.segmentId == deliveredSegId })
        assertEquals(setOf("shot-discard", "shot-deliver", "shot-fresh"), savedBook.staged.map { it.documentId }.toSet())
        // ALREADY_DELIVERED mark & received row from discardReplaced(..., batch) persisted cleanly across cancellation!
        assertTrue(savedBook.received.any { it.sha256 == "old-sha-deliver" && it.end == ReceivedEnd.DELIVERED })
        assertTrue(savedBook.marks.any { it.documentId == "shot-deliver" && it.end == ReceivedEnd.DELIVERED })
        assertFalse(savedBook.marks.any { it.documentId == "unseen-frozen" })
        val savedKnown = decodeKnown(knownFile.readText())
        assertTrue("unseen-yet" in savedKnown)
        assertTrue(savedKnown["shot-fresh"]?.verdict is KnownVerdict.Header)
    }

    @Test fun persistedRefusalsAndReturningSetupSurviveReopenAndClearCleanly() {
        val now = System.currentTimeMillis()
        val spool = files.resolve("spool").toPath()
        val delivery = FolderDelivery(spool, database)

        // 1. Pre-spool REFUSED_SIZE persists across reopen BEFORE any new walk and stays true on cached walks.
        addFixtureFile(
            "oversize-shot",
            buildScreenshotPng("Android 16", extraPad = SCREENSHOT_HEAD_BYTES + 128),
            now - 50_000L,
            reportedSize = SCREENSHOT_MAX_BYTES + 100L,
        )
        enabled = true
        startWith(
            ScreenshotBook(
                treeUri = tree.toString(),
                confirmed = true,
                lowerBoundMs = now - 86_400_000L,
            ),
            initialKnown = "",
        )
        assertTrue(session.runCheckBlocking())
        assertTrue(session.hasRefused())
        assertFalse(session.holdsBack())
        assertTrue(decodeBook(bookFile.readText()).hasRefused)

        // Reopen without running a walk: hasRefused stays true immediately.
        session.close()
        openSession()
        assertTrue(session.hasRefused())
        // Subsequent cached walk keeps hasRefused true while the oversized file remains.
        assertTrue(session.runCheckBlocking())
        assertTrue(session.hasRefused())

        // Removing the oversized file clears hasRefused on the next completed walk.
        provider.files.remove("oversize-shot")
        provider.reportedSizes.remove("oversize-shot")
        assertTrue(session.runCheckBlocking())
        assertFalse(session.hasRefused())
        assertFalse(decodeBook(bookFile.readText()).hasRefused)

        // 2. UNREADABLE sets hasRefused and survives reopen.
        addFixtureFile("unread-shot", buildScreenshotPng("Android 16", width = 0, height = 0), now - 40_000L)
        assertTrue(session.runCheckBlocking())
        assertTrue(session.hasRefused())
        session.close()
        openSession()
        assertTrue(session.hasRefused())
        provider.files.remove("unread-shot")
        assertTrue(session.runCheckBlocking())
        assertFalse(session.hasRefused())

        // 3. observeStaged() with REFUSED_TYPE sets hasRefused, persists across reopen, and survives ALREADY walk.
        val refusedBytes = buildScreenshotPng("Android 16", extraPad = 23)
        val refusedSha = testSha256(refusedBytes)
        val refusedSegId = sealFixture(delivery, "2026-11-03T14:40:00Z", refusedBytes)
        database.segmentDao().updateState(refusedSegId, QueueState.FAILED)
        database.segmentDao().recordFailure(refusedSegId, 400, "screenshot_invalid")
        addFixtureFile("type-refused", refusedBytes, now - 30_000L)
        session.close()
        startWith(
            ScreenshotBook(
                treeUri = tree.toString(),
                confirmed = true,
                lowerBoundMs = now - 86_400_000L,
                staged = listOf(
                    StagedShot("type-refused", refusedSha, "2026-11-03T14:40:00Z", "platform", refusedSegId, now - 30_000L, tree.toString()),
                ),
            ),
            initialKnown = "",
        )
        val observed = CountDownLatch(1)
        session.setListener { if (session.hasRefused()) observed.countDown() }
        session.observeDelivery()
        assertTrue("observeDelivery did not publish hasRefused", observed.await(5, TimeUnit.SECONDS))
        session.setListener {}
        assertTrue(decodeBook(bookFile.readText()).hasRefused)
        // Reopen BEFORE any walk: still hasRefused.
        session.close()
        openSession()
        assertTrue(session.hasRefused())
        // Subsequent walk hits ShotFate.ALREADY with ReceivedEnd.REFUSED_TYPE and preserves hasRefused.
        assertTrue(session.runCheckBlocking())
        assertTrue(session.hasRefused())

        // 4. restartFirstSetup() on confirmed book clears hasRefused and sets holdsBack = true (persisting across reopen).
        assertTrue(session.restartFirstSetup())
        assertFalse(session.hasRefused())
        assertTrue(session.holdsBack())
        assertTrue(decodeBook(bookFile.readText()).returningSetup)
        session.close()
        openSession()
        assertTrue(session.holdsBack())

        // 5. turnOff() clears holdsBack even though reconfirm == true.
        val offDone = CountDownLatch(1)
        session.setListener { if (session.ui.reconfirm && !session.holdsBack()) offDone.countDown() }
        session.turnOff()
        assertTrue("turnOff did not clear holdsBack", offDone.await(5, TimeUnit.SECONDS))
        session.setListener {}
        assertTrue(session.ui.reconfirm)
        assertFalse(session.holdsBack())
        assertFalse(session.hasRefused())
        assertFalse(decodeBook(bookFile.readText()).returningSetup)

        // 6. restartFirstSetup() on an unconfirmed book keeps holdsBack == false.
        assertTrue(session.restartFirstSetup())
        assertFalse(session.holdsBack())
    }

    private enum class Listing { NULL, LOADING, ERROR, REPEATED_DIRECTORY, NESTED_FAILURE, EMPTY }

    private class FolderProvider : ContentProvider() {
        @Volatile var listing = Listing.EMPTY
        val files = linkedMapOf<String, File>()
        val mtimes = linkedMapOf<String, Long>()
        val reportedSizes = linkedMapOf<String, Long>()

        /** Whether [files] can be read one by one, and not only listed. */
        @Volatile var answersFiles = false
        @Volatile var onOpen: (String) -> Unit = {}

        private fun File.row(id: String) = arrayOf<Any?>(
            id,
            name,
            "image/png",
            mtimes[id] ?: 1_793_718_000_000L,
            reportedSizes[id] ?: length(),
            0,
        )

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val directoryMime = DocumentsContract.Document.MIME_TYPE_DIR
            if (uri.lastPathSegment == "root" || uri.lastPathSegment == "other") {
                return MatrixCursor(projection).apply { addRow(arrayOf<Any?>(uri.lastPathSegment, "Screenshots", directoryMime, null, null, 0)) }
            }
            files[uri.lastPathSegment]?.takeIf { answersFiles }?.let { file ->
                return MatrixCursor(projection).apply { addRow(file.row(uri.lastPathSegment!!)) }
            }
            check(uri.lastPathSegment == "children")
            if (uri.pathSegments[uri.pathSegments.lastIndex - 1] == "nested") return null
            return when (listing) {
                Listing.NULL -> null
                Listing.LOADING -> MatrixCursor(projection).apply {
                    addRow(arrayOf<Any?>("partial", "file.png", "image/png", 123, 10, 0))
                    extras = Bundle().apply { putBoolean(DocumentsContract.EXTRA_LOADING, true) }
                }
                Listing.ERROR -> MatrixCursor(projection).apply {
                    extras = Bundle().apply { putString(DocumentsContract.EXTRA_ERROR, "unavailable") }
                }
                Listing.REPEATED_DIRECTORY -> MatrixCursor(projection).apply {
                    addRow(arrayOf<Any?>("root", "cycle", directoryMime, null, null, 0))
                }
                Listing.NESTED_FAILURE -> MatrixCursor(projection).apply {
                    addRow(arrayOf<Any?>("partial", "file.png", "image/png", 123, 10, 0))
                    addRow(arrayOf<Any?>("nested", "Nested", directoryMime, null, null, 0))
                }
                Listing.EMPTY -> MatrixCursor(projection).apply {
                    for ((docId, file) in files) addRow(file.row(docId))
                }
            }
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
            val docId = uri.lastPathSegment ?: return null
            val file = files[docId] ?: return null
            onOpen(docId)
            return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun getType(uri: Uri): String = DocumentsContract.Document.MIME_TYPE_DIR
        override fun insert(uri: Uri, values: ContentValues?): Uri? = error("folder write")
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = error("folder write")
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = error("folder write")
    }
}
