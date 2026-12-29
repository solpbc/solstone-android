// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserUpstream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A saved export is continued, truncated or removed only while it holds what this app wrote. */
class ExportOwnershipTest {
    private val bytes = "abcdefgh".encodeToByteArray()
    private val etag = "\"a\""
    private val request = JournalExportStartRequest(
        exportId = "exp_test",
        downloadPath = "/app/export/api/ready/exp_test/download",
        filename = "test.zip",
        sizeBytes = bytes.size.toLong(),
        sha256 = sha256().apply { update(bytes) }.hex(),
        etag = etag,
        mode = "full",
    )
    private val dirs = mutableListOf<File>()

    @AfterTest
    fun removeFiles() {
        dirs.forEach { it.deleteRecursively() }
    }

    /** One phone saving one export. Scheduled attempts wait in [due] until [run]. */
    private inner class Phone(seekable: Boolean = true) {
        private val dir = Files.createTempDirectory("export-ownership").toFile().also { dirs += it }
        val stateFile = File(dir, "state.json")
        val state = ExportStateStore(stateFile)
        val doc = FileExportDestination(File(dir, "test.zip"), supportsRandomWrite = seekable)
        val cleanup = mutableListOf<Runnable>()
        val statuses = mutableListOf<JournalExportStatusSnapshot>()
        var due = 0

        // The journal's side.
        val asked = mutableListOf<String?>()
        var status: Int? = null
        var ranges = true
        var stopAfter: Int? = null
        var chunkSize = 1
        var beforeHeaders: () -> Unit = {}
        var afterHeaders: () -> Unit = {}

        var manager = open()
        val shown get() = manager.currentSnapshot()

        fun open() = JournalExportTransferManager(
            holds = { true },
            upstreamOpener = { _, _ -> OpenedExportUpstream(Connection(), "local") },
            spaceProbe = { 500_000_000L },
            destinationReopener = { _, _ -> doc },
            stateStore = state,
            drainClosed = { false },
            scheduleCleanup = { cleanup += it },
            schedulerFactory = {
                object : ExportExecutionScheduler {
                    override fun scheduleRun(estimatedRemainingBytes: Long) {
                        due += 1
                    }
                    override fun onProgressUpdated(snapshot: JournalExportStatusSnapshot, filename: String) {}
                    override fun onEnded(snapshot: JournalExportStatusSnapshot) {}
                }
            },
        ).also { it.addStatusListener { status -> statuses += status } }

        fun run() {
            while (due > 0) {
                due -= 1
                manager.runTransferAttemptBlocking()
            }
        }

        fun start() {
            manager.start(request, { _, picked -> picked(doc) }) {}
            run()
        }

        /** Leaves an export paused with its first [count] bytes on disk, then forgets what was asked. */
        fun partial(count: Int, restart: Boolean = false) = apply {
            stopAfter = count
            start()
            assertEquals("paused", shown.phase)
            assertContentEquals(bytes.copyOf(count), doc.file.readBytes())
            stopAfter = null
            asked.clear()
            if (restart) manager = open()
        }

        fun resume() {
            manager.resume(request.exportId)
            run()
        }

        fun cancel() {
            manager.cancel(request.exportId)
            cleanup.forEach(Runnable::run)
            cleanup.clear()
        }

        fun assertSaved(message: String? = null) {
            assertEquals("saved", shown.phase, message)
            assertContentEquals(bytes, doc.file.readBytes(), message)
        }

        fun assertKept(text: String, error: String, message: String? = null) {
            assertEquals(error, shown.errorCode, message)
            assertEquals(text, doc.file.readText(), message)
            assertFalse(doc.deleted, message)
            assertNull(state.load(), message)
        }

        private inner class Connection : JournalBrowserUpstream {
            private var closed = false
            override val isPoisoned: Boolean get() = closed
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
            ): BrowserHttpResponse = error("streaming expected")

            override fun requestStreaming(
                method: String,
                path: String,
                headers: List<Pair<String, String>>,
                bodySource: BrowserRequestBodySource?,
                responseSink: BrowserResponseSink,
            ) {
                val range = headers.firstOrNull { it.first == "Range" }?.second
                asked += range
                beforeHeaders()
                status?.let {
                    responseSink.onStatusAndHeaders(it, "", emptyList())
                    responseSink.onComplete()
                    return
                }
                val span = range?.takeIf { ranges }?.removePrefix("bytes=")
                val first = span?.substringBefore('-')?.toInt() ?: 0
                val last = span?.substringAfter('-')?.toIntOrNull() ?: (bytes.size - 1)
                val length = listOf("Content-Length" to "${last - first + 1}", "ETag" to etag)
                if (span == null) {
                    responseSink.onStatusAndHeaders(200, "OK", length)
                } else {
                    responseSink.onStatusAndHeaders(
                        206, "Partial Content", length + ("Content-Range" to "bytes $first-$last/${bytes.size}"),
                    )
                }
                afterHeaders()
                var at = first
                while (at <= last) {
                    if (closed || at == stopAfter) throw IOException("connection lost")
                    val size = minOf(chunkSize, last - at + 1, (stopAfter ?: Int.MAX_VALUE) - at)
                    responseSink.onBodyChunk(bytes, at, size)
                    at += size
                }
                if (closed) throw IOException("connection lost")
                responseSink.onComplete()
            }

            override fun close() {
                closed = true
            }
        }
    }

    @Test
    fun aWriteOnlyDocumentCannotBeHandedOffWithTheWrongBytes() {
        val phone = Phone()
        phone.doc.allowReadBack = false
        bytes[0] = 'x'.code.toByte() // The request still expects the original bytes.
        phone.start()
        assertEquals(1, phone.doc.closeCalls)
        assertEquals("error", phone.shown.phase)
        assertFalse(phone.shown.verified)
        phone.assertKept("xbcdefgh", "checksum_mismatch")
    }

    @Test
    fun aChangedPartialIsKeptWithoutAskingTheJournal() {
        for (restart in listOf(false, true)) {
            for (text in listOf("xyz", "edited!")) {
                val phone = Phone().partial(3, restart)
                phone.doc.edit(text)
                phone.resume()
                assertEquals(emptyList(), phone.asked)
                phone.assertKept(text, "dest_write_failed", "restart=$restart $text")
            }
        }
    }

    @Test
    fun aShorterPartialIsComparedFromTheStart() {
        for (restart in listOf(false, true)) {
            val edited = Phone().partial(3, restart)
            edited.doc.edit("x")
            edited.resume()
            assertEquals(listOf<String?>(null), edited.asked)
            edited.assertKept("x", "dest_write_failed")
            assertEquals(1, edited.doc.writerOpens)

            for ((status, code) in listOf(404 to "export_expired", 410 to "export_invalidated_by_erasure")) {
                val expired = Phone().partial(3, restart)
                expired.doc.edit("x")
                expired.status = status
                expired.resume()
                expired.assertKept("x", code)
            }

            val cut = Phone().partial(3, restart)
            cut.doc.edit("ab")
            cut.resume()
            cut.assertSaved()
        }
    }

    @Test
    fun anUnchangedPartialIsRemovedWhenTheExportIsGone() {
        for (restart in listOf(false, true)) {
            val phone = Phone().partial(3, restart)
            phone.status = 404
            phone.resume()
            assertEquals(listOf<String?>("bytes=3-"), phone.asked)
            assertEquals("export_expired", phone.shown.errorCode)
            assertTrue(phone.doc.deleted, "restart=$restart")
        }
    }

    @Test
    fun anEditAfterTheProofStopsTheFirstWrite() {
        for (seekable in listOf(true, false)) {
            for (ranges in listOf(true, false)) {
                for (undated in listOf(false, true)) {
                    val case = "seekable=$seekable ranges=$ranges undated=$undated"
                    val edited = Phone(seekable).partial(3)
                    edited.doc.undated = undated
                    edited.ranges = ranges
                    edited.beforeHeaders = { edited.doc.edit("xyz") }
                    edited.resume()
                    edited.assertKept("xyz", "dest_write_failed", case)
                    assertEquals(1, edited.doc.writerOpens, case)

                    val same = Phone(seekable).partial(3)
                    same.doc.undated = undated
                    same.ranges = ranges
                    same.resume()
                    same.assertSaved(case)
                }
            }
        }
    }

    @Test
    fun nothingIsWrittenAfterAChangeOrAPauseDuringTheLastRead() {
        // A partial is read to prove it and again before the write. One that ran ahead of its record is
        // also read in between, to compare it.
        for ((stored, lastRead) in listOf("abc" to 2, "abcde" to 3)) {
            for (ranges in listOf(true, false)) {
                for (undated in listOf(true, false)) {
                    val case = "stored=$stored ranges=$ranges undated=$undated"
                    fun during(atStart: Phone.() -> Unit = {}, atEnd: Phone.() -> Unit = {}): Phone {
                        val phone = Phone().partial(3, restart = true)
                        phone.doc.edit(stored)
                        phone.doc.undated = undated
                        phone.ranges = ranges
                        // The same bytes with a new write time, so a dated document is read again too.
                        phone.beforeHeaders = { phone.doc.edit(stored) }
                        var reads = 0
                        phone.doc.onReadStart = { if (++reads == lastRead) phone.atStart() }
                        phone.doc.onReadEnd = { if (reads == lastRead) phone.atEnd() }
                        phone.resume()
                        assertEquals(lastRead, reads, case)
                        assertEquals(1, phone.doc.writerOpens, case)
                        phone.beforeHeaders = {}
                        phone.doc.onReadStart = {}
                        phone.doc.onReadEnd = {}
                        return phone
                    }

                    during(atStart = { doc.edit("$stored!") }).assertKept("$stored!", "dest_write_failed", case)
                    during(atEnd = { doc.edit("$stored!") }).assertKept("$stored!", "dest_write_failed", case)

                    if (!undated) {
                        // The same size, so only the write time shows it. The next attempt finds out.
                        val rewritten = during(atEnd = { doc.edit("x".repeat(stored.length)) })
                        assertEquals("disconnected", rewritten.shown.pauseReason, case)
                        rewritten.resume()
                        rewritten.assertKept("x".repeat(stored.length), "dest_write_failed", case)
                    }

                    fun paused() = during(atStart = { manager.pause(request.exportId) }).also {
                        assertEquals("paused", it.shown.pauseReason, case)
                        assertEquals(stored, it.doc.file.readText(), case)
                        assertEquals(stored.length.toLong(), it.state.load()?.written?.bytes, case)
                    }
                    paused().apply { resume() }.assertSaved(case)
                    val cancelled = paused().apply { cancel() }
                    assertEquals(!undated, cancelled.doc.deleted, case)
                }
            }
        }
    }

    @Test
    fun aProviderThatKeepsMovingTheWriteTimeStillSaves() {
        for (ranges in listOf(true, false)) {
            val fresh = Phone()
            fresh.doc.restless = true
            assertTrue(fresh.doc.file.createNewFile(), "the picker leaves an empty document")
            fresh.start()
            fresh.assertSaved("new")

            val continued = Phone()
            continued.doc.restless = true
            continued.ranges = ranges
            continued.partial(3, restart = true).resume()
            continued.assertSaved("ranges=$ranges")

            val edited = Phone()
            edited.doc.restless = true
            edited.ranges = ranges
            edited.partial(3)
            edited.beforeHeaders = { edited.doc.edit("xyz") }
            edited.resume()
            edited.assertKept("xyz", "dest_write_failed", "ranges=$ranges")
        }
    }

    @Test
    fun anEditAfterTheOwnershipReadStopsTheDelete() {
        for (text in listOf("xyz", "longer")) {
            for (cancelled in listOf(false, true)) {
                val phone = Phone().partial(3)
                phone.status = 404
                var reads = 0
                // The ownership check reads twice: what was written, then that nothing follows it.
                phone.doc.onReadEnd = {
                    if ((cancelled || phone.asked.isNotEmpty()) && ++reads == 2) phone.doc.edit(text)
                }
                if (cancelled) phone.cancel() else phone.resume()
                assertEquals(2, reads)
                assertEquals(text, phone.doc.file.readText())
                assertFalse(phone.doc.deleted, "$text cancelled=$cancelled")
            }
        }
    }

    @Test
    fun aPartialThatCannotBeDatedOrReadIsKept() {
        for (cancelled in listOf(false, true)) {
            for (hide in listOf<(FileExportDestination) -> Unit>({ it.undated = true }, { it.allowReadBack = false })) {
                val phone = Phone().partial(3)
                phone.status = 404
                phone.beforeHeaders = { hide(phone.doc) }
                if (cancelled) {
                    hide(phone.doc)
                    phone.cancel()
                } else {
                    phone.resume()
                    assertEquals("export_expired", phone.shown.errorCode)
                }
                assertEquals("abc", phone.doc.file.readText())
                assertFalse(phone.doc.deleted)
            }
        }
    }

    @Test
    fun cancellingKeepsAnEditOfTheSameLength() {
        for (restart in listOf(false, true)) {
            val phone = Phone().partial(3, restart)
            phone.doc.edit("xyz")
            phone.cancel()
            assertEquals("idle", phone.shown.phase)
            assertEquals("xyz", phone.doc.file.readText())
            assertFalse(phone.doc.deleted)
        }
    }

    @Test
    fun aDocumentAheadOfItsRecordIsComparedThenContinued() {
        for (ranges in listOf(true, false)) {
            for (chunk in listOf(1, 8)) {
                val killed = Phone().partial(3, restart = true)
                killed.doc.edit("abcde")
                killed.ranges = ranges
                killed.chunkSize = chunk
                killed.resume()
                assertEquals(listOf<String?>("bytes=3-"), killed.asked)
                killed.assertSaved("ranges=$ranges chunk=$chunk")

                val edited = Phone().partial(3, restart = true)
                edited.doc.edit("abcdX")
                edited.ranges = ranges
                edited.chunkSize = chunk
                edited.resume()
                edited.assertKept("abcdX", "dest_write_failed", "ranges=$ranges chunk=$chunk")
                assertEquals(1, edited.doc.writerOpens)
            }
        }
    }

    @Test
    fun aDocumentThatCannotBeContinuedInPlaceIsProvenBeforeItIsReplaced() {
        val phone = Phone(seekable = false).partial(3, restart = true)
        phone.doc.edit("abcde")
        phone.resume()
        assertEquals("disconnected", phone.shown.pauseReason)
        assertEquals("abcde", phone.doc.file.readText())
        assertEquals(5L, phone.state.load()?.written?.bytes)
        phone.resume()
        phone.assertSaved()
    }

    @Test
    fun aReplacedDocumentForgetsTheBytesItNoLongerHolds() {
        val phone = Phone(seekable = false).partial(3)
        phone.stopAfter = 0
        phone.resume()
        assertEquals("disconnected", phone.shown.pauseReason)
        assertEquals(0L, phone.doc.file.length())
        assertEquals(WrittenPrefix.NONE, phone.state.load()?.written)
        phone.stopAfter = null
        phone.resume()
        phone.assertSaved()

        val cancelled = Phone(seekable = false).partial(3)
        cancelled.afterHeaders = {
            assertEquals(0L, cancelled.doc.file.length())
            assertEquals(WrittenPrefix.NONE, cancelled.state.load()?.written)
            cancelled.cancel()
        }
        cancelled.resume()
        assertTrue(cancelled.doc.deleted, "cancelling before the first new byte leaves no empty file")
        assertEquals("idle", cancelled.shown.phase)
    }

    private val journalFields = ""","journal_instance":"home","journal_certificate":"sha256:home""""

    private fun olderState(phone: Phone, extra: String = "") {
        phone.stateFile.writeText(
            """{"export_id":"exp_test","download_path":"/app/export/api/ready/exp_test/download",""" +
                """"filename":"test.zip","size_bytes":8,"sha256":"${request.sha256}","etag":"\"a\"","mode":"full",""" +
                """"uri":"${phone.doc.uriString}","display_name":"test.zip","bytes_written":3,""" +
                """"initial_transport":"local","pause_reason":"paused","owns_created_document":true$extra}""",
        )
        phone.manager = phone.open()
    }

    @Test
    fun aPartialFromAnOlderVersionIsProvenAgainstTheJournalOrKept() {
        val same = Phone()
        same.doc.file.writeText("abc")
        olderState(same, journalFields)
        same.resume()
        assertEquals(listOf<String?>(null), same.asked)
        same.assertSaved()

        val edited = Phone()
        edited.doc.file.writeText("abX")
        olderState(edited, journalFields)
        edited.resume()
        edited.assertKept("abX", "dest_write_failed")
        assertEquals(0, edited.doc.writerOpens)

        val cancelled = Phone()
        cancelled.doc.file.writeText("abc")
        olderState(cancelled, journalFields)
        cancelled.cancel()
        assertEquals("abc", cancelled.doc.file.readText())
        assertFalse(cancelled.doc.deleted)
    }

    @Test
    fun aDamagedRecordIsNoProof() {
        val digest = "a".repeat(64)
        val phone = Phone()
        for (extra in listOf(
            "", ""","written_bytes":3""", ""","written_sha256":"$digest"""",
            ""","written_bytes":"3","written_sha256":"$digest"""", ""","written_bytes":1.5,"written_sha256":"$digest"""",
            ""","written_bytes":-1,"written_sha256":"$digest"""", ""","written_bytes":9,"written_sha256":"$digest"""",
            ""","written_bytes":3,"written_sha256":"${digest.uppercase()}"""",
        )) {
            olderState(phone, extra)
            assertNull(assertNotNull(phone.state.load(), extra).written, extra)
        }
        olderState(phone, ""","written_bytes":3,"written_sha256":"$digest"""")
        assertEquals(WrittenPrefix(3L, digest), phone.state.load()?.written)
    }

    @Test
    fun aFullDiskPartWayThroughAWriteLeavesNothingBehind() {
        for (failing in listOf(1, 2)) {
            for (readable in listOf(true, false)) {
                val phone = Phone()
                phone.chunkSize = 4
                phone.doc.allowReadBack = readable
                var writes = 0
                phone.doc.beforeWrite = { if (++writes == failing) phone.doc.failWriteAfter = 2 }
                phone.start()
                assertEquals("insufficient_device_space", phone.shown.errorCode)
                assertEquals(readable, phone.doc.deleted, "write=$failing readable=$readable")
                if (!readable) assertEquals(4L * failing - 2L, phone.doc.file.length())
            }
        }
    }

    @Test
    fun aPauseDuringAWriteStaysPausedUntilTheOwnerResumes() {
        fun pausedInTheFirstWrite() = Phone().apply {
            doc.beforeWrite = {
                doc.beforeWrite = {}
                manager.pause(request.exportId)
            }
            start()
            assertEquals("paused", shown.phase)
            assertEquals("paused", shown.pauseReason)
            assertEquals(1L, state.load()?.written?.bytes)
        }
        val resumed = pausedInTheFirstWrite()
        resumed.resume()
        assertEquals(listOf(null, "bytes=1-"), resumed.asked)
        resumed.assertSaved()

        val cancelled = pausedInTheFirstWrite()
        cancelled.cancel()
        assertEquals("idle", cancelled.shown.phase)
        assertTrue(cancelled.doc.deleted)
    }

    @Test
    fun aResumeBeforeThePausedWriteEndsStartsANewAttempt() {
        val phone = Phone()
        phone.doc.beforeWrite = {
            phone.doc.beforeWrite = {}
            phone.manager.pause(request.exportId)
            phone.manager.resume(request.exportId)
        }
        phone.start()
        phone.assertSaved()
        assertEquals(listOf(null, "bytes=1-"), phone.asked)
        assertTrue(phone.statuses.none { it.pauseReason == "disconnected" })
    }

    @Test
    fun aStopDuringTheFirstReadOpensNoConnection() {
        val paused = Phone().partial(3)
        paused.doc.onReadStart = { paused.manager.pause(request.exportId) }
        paused.resume()
        assertEquals("paused", paused.shown.phase)
        assertEquals(emptyList(), paused.asked)

        val cancelled = Phone().partial(3)
        cancelled.doc.onReadStart = {
            cancelled.doc.onReadStart = {}
            cancelled.manager.cancel(request.exportId)
        }
        cancelled.resume()
        assertEquals("idle", cancelled.shown.phase)
        assertEquals(emptyList(), cancelled.asked)
    }
}
