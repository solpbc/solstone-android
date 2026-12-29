// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.runtime.Composable
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.work.JournalBrowserUpstreamAdapter
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A file saved from a page is whole and from that page's journal, or it is not saved. The cases about
 * the pairing and the connection run through both of the app's bindings: a host's admission, and a
 * pairing committed to disk.
 */
class PageDownloadTest {
    private val dir = Files.createTempDirectory("page-download").toFile()
    private var made = 0

    @AfterTest
    fun removeFiles() {
        dir.deleteRecursively()
    }

    private val keyed = listOf(true, false)

    /** The page's journal: what it answers, and what happens to its pairing on the way. */
    private inner class Journal(keyed: Boolean) {
        var opens = 0
        var requests = 0
        var viewers: (KeyedViewer) -> Flow<KeyedViewer?> = { error("unexpected wait") }
        var closes = 0
        var status = 200
        var insideOpen: () -> Unit = {}
        var atHeaders: () -> Unit = {}
        var afterHeaders: () -> Unit = {}
        var empty = false
        var afterFirstChunk: () -> Unit = {}
        var beforeEnd: () -> Unit = {}
        var completes = true
        var askedFor: String? = null

        /** Pairs the phone with another journal while the page is still open. */
        val replace: () -> Unit

        /** This journal revokes the phone, which keeps the pairing on record. */
        val revoke: () -> Unit
        val page: PageJournal

        init {
            if (keyed) {
                val host = AdmittingHost {
                    insideOpen()
                    connection()
                }
                val viewer = KeyedViewer(host.pairing, host.epoch)
                host.changes = { viewers(viewer) }
                page = keyedPageJournal(host, viewer)
                replace = { host.epoch += 1L }
                revoke = replace
            } else {
                val graph = committedPairing("first")
                val adapter = JournalBrowserUpstreamAdapter(
                    publisher = graph,
                    directClientOpener = { _, _, _ -> connection() },
                    relayClientOpener = { _, _, _, _, _ -> error("the direct address answers") },
                    dialEvents = null,
                )
                val pairing = (graph.currentSnapshot() as PairingGraphSnapshot.Committed).pairing
                page = committedPageJournal(pairing, graph::currentSnapshot) {
                    insideOpen()
                    adapter.open()
                }
                replace = { graph.pair("second") }
                revoke = {
                    graph.revokePairing(pairing)
                    val kept = graph.currentSnapshot() as PairingGraphSnapshot.Committed
                    assertEquals(pairing to IdentityState.REVOKED, kept.pairing to kept.home.state)
                }
            }
        }

        private fun connection(): JournalBrowserUpstream {
            opens += 1
            return object : JournalBrowserUpstream {
                override val isPoisoned: Boolean get() = false
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                ): BrowserHttpResponse = BrowserHttpResponse(404, emptyList(), ByteArray(0))

                override fun requestStreaming(
                    method: String,
                    path: String,
                    headers: List<Pair<String, String>>,
                    bodySource: BrowserRequestBodySource?,
                    responseSink: BrowserResponseSink,
                ) {
                    requests++
                    askedFor = path
                    atHeaders()
                    responseSink.onStatusAndHeaders(status, "", emptyList())
                    responseSink.onBodyChunk(ByteArray(0), 0, 0)
                    afterHeaders()
                    if (!empty) {
                        responseSink.onBodyChunk("..abcd..".encodeToByteArray(), 2, 4)
                        afterFirstChunk()
                        responseSink.onBodyChunk("efgh".encodeToByteArray(), 0, 4)
                    }
                    beforeEnd()
                    if (completes) responseSink.onComplete()
                }

                override fun close() {
                    closes += 1
                }
            }
        }
    }

    private class AdmittingHost(private val connect: () -> JournalBrowserUpstream) : KeyedJournalBrowserHost {
        val pairing = pairingOf("first")
        var epoch = 1L
        lateinit var changes: () -> Flow<KeyedViewer?>
        override val viewerChanges get() = changes()

        @Composable
        override fun collectSnapshot(): KeyedBrowserSnapshot = error("not shown")
        override val originKeeper: JournalBrowserOriginKeeper? = null
        override fun confirmedPairing(): KeyedSetup.StoredPairing? = null
        override fun peekConfirmedPairing(): KeyedSetup.StoredPairing? = null
        override fun vacant(): Boolean = false
        override fun currentAdmittedViewer(): KeyedViewer = KeyedViewer(pairing, epoch)
        override fun pairingStillCurrent(expected: PairingGeneration, startEpoch: Long): Boolean =
            expected == pairing && startEpoch == epoch
        override fun browserUpstream(expected: PairingGeneration, startEpoch: Long): JournalBrowserUpstream = connect()
        override fun reconnectIfConfirmed() {}
    }

    private fun committedPairing(instance: String): FilePairingGraph =
        pairingOnDisk(File(dir, "pairing-${made++}").apply { mkdirs() }).also { it.pair(instance) }

    private fun picked(content: String = ""): File = File(dir, "picked-${made++}").apply { writeText(content) }

    @Test
    fun filesCanReturnBeforeOrAfterTheSameJournalReconnects() {
        for (alreadyBack in listOf(true, false)) {
            val journal = Journal(keyed = true)
            var attempts = 0
            journal.insideOpen = { if (++attempts == 1) throw IOException("offline") }
            journal.viewers = { viewer ->
                flow {
                    if (!alreadyBack) {
                        emit(null) // offline
                        emit(null) // admission in progress
                    }
                    emit(viewer)
                }
            }
            val doc = FileExportDestination(picked())
            assertTrue(savePageDownload(journal.page, "/file", doc))
            assertEquals("abcdefgh", doc.file.readText())
            assertEquals(2, attempts)
            assertEquals(1, journal.requests)
            assertEquals(1, journal.closes)
        }
    }

    @Test
    fun onlyTheOriginalViewerCanReopenAndOnlyBeforeTheRequest() {
        for (case in listOf("identity", "epoch", "another", "timeout", "offline twice", "during reopen", "stream")) {
            val journal = Journal(keyed = true)
            var attempts = 0
            var waits = 0
            journal.insideOpen = {
                attempts++
                if (case == "identity") throw JournalBrowserIdentityException()
                if (attempts == 1 || case == "offline twice") throw IOException("offline")
                if (case == "during reopen") journal.replace()
            }
            var reachedInvalidation = false
            journal.viewers = { viewer ->
                waits++
                flow {
                    emit(null)
                    when (case) {
                        "epoch" -> {
                            journal.replace()
                            reachedInvalidation = true
                            emit(null)
                            reachedInvalidation = false
                        }
                        "another" -> emit(viewer.copy(pairing = pairingOf("another")))
                        "timeout" -> awaitCancellation()
                        else -> emit(viewer)
                    }
                }
            }
            if (case == "stream") journal.afterFirstChunk = { throw IOException("lost") }
            val doc = FileExportDestination(picked("mine"))
            assertFalse(savePageDownload(journal.page, "/file", doc), case)
            assertEquals(if (case == "identity") 0 else 1, waits, case)
            if (case == "epoch") assertTrue(reachedInvalidation)
            assertEquals(if (case in listOf("offline twice", "during reopen", "stream")) 2 else 1, attempts, case)
            assertEquals(if (case == "stream") 1 else 0, journal.requests, case)
            assertEquals(journal.opens, journal.closes, case)
            if (case != "stream") {
                assertEquals("mine", doc.file.readText(), case)
                assertEquals(0, doc.writerOpens, case)
            }
        }
    }

    @Test
    fun aCompleteFileReplacesWhatWasPicked() {
        for (kind in keyed) {
            for (before in listOf("", "something much longer than the file")) {
                for (empty in listOf(false, true)) {
                    val journal = Journal(kind).also { it.empty = empty }
                    val doc = FileExportDestination(picked(before))
                    assertTrue(savePageDownload(journal.page, "/app/file?id=1", doc), "keyed=$kind empty=$empty")
                    assertEquals(if (empty) "" else "abcdefgh", doc.file.readText())
                    assertEquals("/app/file?id=1", journal.askedFor)
                    assertFalse(doc.deleted)
                }
            }
        }
    }

    @Test
    fun nothingShortOfTheWholeFileFromThatJournalIsSaved() {
        val failures: Map<String, (Journal) -> Unit> = mapOf(
            "replaced before opening" to { it.replace() },
            "replaced while opening" to { it.insideOpen = it.replace },
            "replaced at the headers" to { it.atHeaders = it.replace },
            "replaced after the headers" to { it.afterHeaders = it.replace },
            "replaced before the end" to { it.beforeEnd = it.replace },
            "revoked before opening" to { it.revoke() },
            "revoked at the headers" to { it.atHeaders = it.revoke },
            "revoked after the headers" to { it.afterHeaders = it.revoke },
            "revoked before the end" to { it.beforeEnd = it.revoke },
            "an empty file, replaced before the end" to {
                it.empty = true
                it.beforeEnd = it.replace
            },
            "an empty file, ends early" to {
                it.empty = true
                it.completes = false
            },
            "refused on the way" to { it.afterFirstChunk = { throw JournalBrowserIdentityException() } },
            "connection lost after the headers" to { it.afterHeaders = { throw IOException("lost") } },
            "connection lost" to { it.afterFirstChunk = { throw IOException("lost") } },
            "refused" to { it.status = 404 },
            "ends early" to { it.completes = false },
        )
        val beforeOpening = setOf("replaced before opening", "revoked before opening")
        val beforeTheRequest = beforeOpening + "replaced while opening"
        val beforeTheFirstByte = beforeTheRequest + setOf(
            "replaced at the headers", "revoked at the headers", "refused",
            "replaced after the headers", "revoked after the headers", "connection lost after the headers",
            "an empty file, replaced before the end", "an empty file, ends early",
        )
        for (kind in keyed) {
            for ((name, fail) in failures) {
                val case = "$name, keyed=$kind"
                val journal = Journal(kind).also(fail)
                val doc = FileExportDestination(picked())
                assertFalse(savePageDownload(journal.page, "/file", doc), case)
                assertTrue(doc.deleted, "$case: leaves nothing behind")
                assertEquals(if (name in beforeOpening) 0 else 1, journal.opens, case)
                assertEquals(journal.opens, journal.closes, case)
                assertEquals(if (name in beforeTheRequest) null else "/file", journal.askedFor, case)

                // The owner chose to replace a file of theirs. It is never removed, and is untouched
                // unless the journal had begun to send the new one.
                val mine = FileExportDestination(picked("mine"))
                assertFalse(savePageDownload(Journal(kind).also(fail).page, "/file", mine), case)
                assertFalse(mine.deleted, case)
                if (name in beforeTheFirstByte) assertEquals("mine", mine.file.readText(), case)
            }
        }
    }

    @Test
    fun anEmptyDocumentFilledBeforeTheFirstByteIsKept() {
        for (empty in listOf(false, true)) {
            val moments: Map<String, Journal.(() -> Unit) -> Unit> = mapOf(
                "while opening" to { insideOpen = it },
                "at the headers" to { atHeaders = it },
                "after the headers" to { afterHeaders = it },
            )
            for ((moment, at) in moments) {
                val case = "$moment, empty=$empty"
                val doc = FileExportDestination(picked())
                val journal = Journal(keyed = true).also { it.empty = empty }
                journal.at { doc.edit("mine") }
                assertFalse(savePageDownload(journal.page, "/file", doc), case)
                assertEquals("mine", doc.file.readText(), case)
                assertFalse(doc.deleted, case)
                assertEquals(0, doc.writerOpens, case)
            }
        }
    }

    @Test
    fun aProviderThatDoesNotKeepTheFileFailsTheSave() {
        val flush = FileExportDestination(picked(), failOnFlushMessage = "flush failed")
        assertFalse(savePageDownload(Journal(keyed = true).page, "/file", flush))
        assertTrue(flush.deleted)
        val close = FileExportDestination(picked(), failOnClose = true)
        assertFalse(savePageDownload(Journal(keyed = true).page, "/file", close))
        assertTrue(close.deleted)
        val full = FileExportDestination(picked()).apply { failWriteAfter = 2 }
        assertFalse(savePageDownload(Journal(keyed = true).page, "/file", full))
        assertTrue(full.deleted)
        val shorter = FileExportDestination(picked(), truncateStoredOnCloseTo = 2L)
        assertFalse(savePageDownload(Journal(keyed = true).page, "/file", shorter))
    }

    @Test
    fun aDocumentChangedDuringAFailedSaveIsKept() {
        for (text in listOf("wxyz", "someone else's words")) {
            val doc = FileExportDestination(picked())
            val journal = Journal(keyed = true).apply {
                afterFirstChunk = {
                    doc.edit(text)
                    throw IOException("lost")
                }
            }
            assertFalse(savePageDownload(journal.page, "/file", doc))
            assertEquals(text, doc.file.readText())
            assertFalse(doc.deleted)
        }
    }
}
