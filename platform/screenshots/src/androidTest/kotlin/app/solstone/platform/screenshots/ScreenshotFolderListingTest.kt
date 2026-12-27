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
import app.solstone.core.screenshots.ReceivedEnd
import app.solstone.core.screenshots.ScreenshotBook
import app.solstone.core.screenshots.StagedShot
import app.solstone.core.screenshots.decodeBook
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
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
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
        database.close()
        files.deleteRecursively()
    }

    private fun startWith(book: ScreenshotBook) {
        bookFile.parentFile!!.mkdirs()
        bookFile.writeText(encodeBook(book))
        knownFile.writeText(cached)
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

    private enum class Listing { NULL, LOADING, ERROR, REPEATED_DIRECTORY, NESTED_FAILURE, EMPTY }

    private class FolderProvider : ContentProvider() {
        @Volatile var listing = Listing.EMPTY
        val files = linkedMapOf<String, File>()

        /** Whether [files] can be read one by one, and not only listed. */
        @Volatile var answersFiles = false
        @Volatile var onOpen: (String) -> Unit = {}

        private fun File.row(id: String) = arrayOf<Any?>(id, name, "image/png", 1_793_718_000_000L, length(), 0)

        override fun onCreate() = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            val directoryMime = DocumentsContract.Document.MIME_TYPE_DIR
            if (uri.lastPathSegment == "root") {
                return MatrixCursor(projection).apply { addRow(arrayOf<Any?>("root", "Screenshots", directoryMime, null, null, 0)) }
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
