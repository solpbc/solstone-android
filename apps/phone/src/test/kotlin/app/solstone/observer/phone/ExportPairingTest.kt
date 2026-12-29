// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.parseJson
import app.solstone.platform.work.JournalBrowserUpstreamAdapter
import app.solstone.platform.work.holdsPairing
import app.solstone.platform.work.openPairedBrowser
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

/** An export is continued, shown and ended only for the pairing it was started on. */
class ExportPairingTest {
    private val bytes = "abcdefgh".encodeToByteArray()
    private val first = pairingOf("first")
    private val second = pairingOf("second")
    private val contract = assertNotNull(
        parseExportHostContract(File("src/main/assets/journal-web-host/export-host-contract.json").readBytes()),
    )
    private val dirs = mutableListOf<File>()

    @AfterTest
    fun removeFiles() {
        dirs.forEach { it.deleteRecursively() }
    }

    private fun request(id: String) = JournalExportStartRequest(
        exportId = id,
        downloadPath = "/app/export/api/ready/$id/download",
        filename = "$id.zip",
        sizeBytes = bytes.size.toLong(),
        sha256 = sha256().apply { update(bytes) }.hex(),
        etag = "\"$id-tag\"",
        mode = "full",
    )

    /**
     * One phone. With [older] its pairing is on disk and is reached through the app's own stores and
     * adapter. Otherwise [paired] and [offline] stand for what the newer pairing answers.
     */
    private inner class Phone(private val older: Boolean = false) {
        private val dir = Files.createTempDirectory("export-pairing").toFile().also { dirs += it }
        private val graph = pairingOnDisk(dir)
        private val stores = ImportPaneSourceSnapshotTest().buildStores(graph, null)
        val state = ExportStateStore(File(dir, "active.json"))
        val doc = FileExportDestination(File(dir, "exp_a.zip"))
        val cleanup = mutableListOf<Runnable>()
        private var paired: PairingGeneration? = null
        var offline = false
        var due = 0

        /** Everything a journal was sent, as `<journal> <method> <path> <headers>`. */
        val told = mutableListOf<String>()
        var opens = 0
        var closes = 0
        var stopAfter: Int? = null
        var status = 200
        var whileAsking: () -> Unit = {}
        var duringOpening: (stop: () -> Boolean) -> Unit = {}
        var afterOpening: () -> Unit = {}
        var atHeaders: () -> Unit = {}
        var answer: () -> BrowserHttpResponse = { error("no state request expected") }

        init {
            pair(first)
        }

        var manager = open()
        val shown get() = manager.currentSnapshot()

        fun pair(journal: PairingGeneration) {
            paired = journal
            if (older) graph.pair(journal.instanceId)
        }

        private fun holds(journal: PairingGeneration): Boolean? {
            whileAsking()
            return if (older) stores.holdsPairing(journal) else if (paired != journal) false else if (offline) null else true
        }

        private fun connect(journal: PairingGeneration): OpenedExportUpstream {
            val upstream = if (older) {
                stores.openPairedBrowser(journal) { onLegOpened ->
                    JournalBrowserUpstreamAdapter(
                        publisher = graph,
                        directClientOpener = { endpoint, _, _ -> Connection(endpoint.host.removeSuffix(".invalid")) },
                        relayClientOpener = { _, _, _, _, _ -> error("the direct address answers") },
                        dialEvents = null,
                        onLegOpened = onLegOpened,
                    )
                }.upstream
            } else {
                if (paired != journal || offline) throw IOException("offline")
                Connection(journal.instanceId)
            }
            afterOpening()
            return OpenedExportUpstream(upstream, "local")
        }

        fun open() = JournalExportTransferManager(
            upstreamOpener = { journal, stop ->
                duringOpening(stop)
                connect(journal)
            },
            holds = ::holds,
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
        )

        fun run() {
            while (due > 0) {
                due -= 1
                manager.runTransferAttemptBlocking()
            }
            clean()
        }

        fun clean() {
            while (cleanup.isNotEmpty()) cleanup.removeAt(0).run()
        }

        /** Leaves the first journal's export paused at three of its eight bytes. */
        fun paused(restart: Boolean = false) = apply {
            stopAfter = 3
            page(first).start("exp_a")
            run()
            assertEquals("paused", shown.phase)
            assertEquals("abc", doc.file.readText())
            stopAfter = null
            told.clear()
            opens = 0
            closes = 0
            if (restart) manager = open()
        }

        fun page(journal: PairingGeneration, picked: ExportDestination? = doc) = Page(journal, picked)

        inner class Page(journal: PairingGeneration, private val picked: ExportDestination?) {
            var picking: () -> Unit = {}
            val events = mutableListOf<Map<*, *>>()
            private val host = JournalExportHost(
                contract,
                manager,
                PageJournal(journal, stillCurrent = { paired == journal }, open = { Connection(journal.instanceId) }),
            ) { _, onPicked ->
                picking()
                onPicked(picked)
            }.also { host -> host.attachEventSink { events += (parseJson(it) as Map<*, *>)["detail"] as Map<*, *> } }

            private fun send(type: String, vararg fields: Pair<String, Any?>): Map<String, Any?> {
                var reply: Map<String, Any?>? = null
                host.handle(mapOf("type" to type, "id" to "1", *fields)) { reply = it }
                return assertNotNull(reply)
            }

            fun status() = send(contract.status)
            fun pause(id: String? = "exp_a") = send(contract.pause, "export_id" to id)
            fun resume(id: String? = "exp_a") = send(contract.resume, "export_id" to id)
            fun cancel(id: String? = "exp_a") = send(contract.cancel, "export_id" to id)
            fun start(id: String) = request(id).let {
                send(
                    contract.start, "export_id" to it.exportId, "download_path" to it.downloadPath,
                    "filename" to it.filename, "size_bytes" to it.sizeBytes.toBigDecimal(), "sha256" to it.sha256,
                    "etag" to it.etag, "mode" to it.mode,
                )
            }

            /** Nothing this page was told, in a reply or an event, is about the export. */
            fun assertSeesNothing(case: String) {
                for (reply in listOf(status(), pause(), resume(), cancel(), pause(null), resume(null), cancel(null))) {
                    assertEquals(IDLE_REPLY, reply, case)
                }
                assertTrue(events.all { it["phase"] == "idle" && it["export_id"] == null }, "$case $events")
            }
        }

        fun assertLeft(case: String) {
            assertEquals(JournalExportStatusSnapshot.IDLE, shown, case)
            assertNull(state.load(), case)
        }

        private inner class Connection(private val journal: String) : JournalBrowserUpstream {
            private var closed = false

            init {
                opens += 1
            }
            override val isPoisoned: Boolean get() = closed
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
            ): BrowserHttpResponse {
                // An older pairing's connection starts by asking its own journal for that journal's addresses.
                if (path == "/app/network/local-endpoints") return BrowserHttpResponse(404, emptyList(), ByteArray(0))
                told += "$journal $method $path $headers ${body?.size}"
                return answer()
            }

            override fun requestStreaming(
                method: String,
                path: String,
                headers: List<Pair<String, String>>,
                bodySource: BrowserRequestBodySource?,
                responseSink: BrowserResponseSink,
            ) {
                told += "$journal $method $path $headers"
                atHeaders()
                val from = headers.firstOrNull { it.first == "Range" }?.second
                    ?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
                val etag = "\"${path.substringAfter("ready/").substringBefore('/')}-tag\""
                val length = listOf("Content-Length" to "${bytes.size - from}", "ETag" to etag)
                if (status != 200 || from == 0) {
                    responseSink.onStatusAndHeaders(status, "", length)
                } else {
                    val range = "Content-Range" to "bytes $from-${bytes.size - 1}/${bytes.size}"
                    responseSink.onStatusAndHeaders(206, "", length + range)
                }
                if (status == 200) {
                    for (at in from until bytes.size) {
                        if (closed || at == stopAfter) throw IOException("connection lost")
                        responseSink.onBodyChunk(bytes, at, 1)
                    }
                }
                responseSink.onComplete()
            }

            override fun close() {
                if (!closed) closes += 1
                closed = true
            }
        }
    }

    private val resumed = "first GET /app/export/api/ready/exp_a/download " +
        "[(Range, bytes=3-), (If-Range, \"exp_a-tag\")]"

    @Test
    fun anotherJournalIsToldNothingAfterARestart() {
        val edits: Map<String, (FileExportDestination) -> Unit> = mapOf(
            "unchanged" to {},
            "edited" to { it.edit("xyz") },
            "undated" to { it.undated = true },
            "unreadable" to { it.allowReadBack = false },
        )
        for (older in listOf(true, false)) {
            for (noticed in listOf(true, false)) {
                for ((name, change) in edits) {
                    val case = "$name older=$older noticed=$noticed"
                    val phone = Phone(older).paused()
                    change(phone.doc)
                    phone.pair(second)
                    phone.manager = phone.open()
                    // The change is noticed when the app's stores are followed, or by the attempt itself.
                    if (noticed) phone.manager.followPairing()
                    phone.manager.resume("exp_a")
                    phone.run()
                    assertEquals(0, phone.opens, case)
                    assertEquals(emptyList(), phone.told, case)
                    phone.assertLeft(case)
                    assertEquals(name == "unchanged", phone.doc.deleted, case)
                }
            }
        }
    }

    @Test
    fun anotherJournalIsToldNothingWhenItArrivesDuringOpening() {
        for (older in listOf(true, false)) {
            val phone = Phone(older).paused(restart = true)
            phone.afterOpening = { phone.pair(second) }
            phone.manager.resume("exp_a")
            phone.run()
            assertEquals(1 to 1, phone.opens to phone.closes, "older=$older")
            assertEquals(emptyList(), phone.told, "older=$older")
            phone.assertLeft("older=$older")
            assertTrue(phone.doc.deleted, "older=$older")
        }
    }

    @Test
    fun theSameJournalContinuesAfterARestart() {
        for (older in listOf(true, false)) {
            val phone = Phone(older).paused(restart = true)
            phone.manager.followPairing()
            assertEquals("paused", phone.page(first).status()["phase"])
            phone.manager.resume("exp_a")
            phone.run()
            assertEquals(listOf(resumed), phone.told)
            assertEquals("saved", phone.shown.phase)
            assertContentEquals(bytes, phone.doc.file.readBytes())
        }
    }

    @Test
    fun notBeingAbleToTellKeepsTheExport() {
        val phone = Phone().paused(restart = true)
        phone.offline = true
        phone.manager.followPairing()
        phone.manager.resume("exp_a")
        phone.run()
        assertEquals("disconnected", phone.shown.pauseReason)

        // The connection can also drop once it has opened.
        phone.offline = false
        phone.afterOpening = { phone.offline = true }
        phone.manager.resume("exp_a")
        phone.run()
        assertEquals("disconnected", phone.shown.pauseReason)
        assertEquals(1 to 1, phone.opens to phone.closes)

        assertEquals(emptyList(), phone.told)
        assertEquals("abc", phone.doc.file.readText())
        assertEquals(first, phone.state.load()?.journal)
        phone.offline = false
        phone.afterOpening = {}
        phone.manager.resume("exp_a")
        phone.run()
        assertEquals(listOf(resumed), phone.told)
        assertContentEquals(bytes, phone.doc.file.readBytes())
        assertEquals("saved", phone.shown.phase)
    }

    @Test
    fun aRefusalWhileOpeningOnlyCountsFromTheJournalStillPaired() {
        val changes: Map<String, Phone.() -> Unit> = mapOf(
            "error" to {},
            "idle" to { pair(second) },
            "paused" to { offline = true },
        )
        for ((phase, change) in changes) {
            val phone = Phone().paused(restart = true)
            phone.duringOpening = {
                phone.change()
                throw JournalBrowserIdentityException()
            }
            phone.manager.resume("exp_a")
            phone.run()
            assertEquals(phase, phone.shown.phase)
            assertEquals(if (phase == "error") "export_requester_revoked" else null, phone.shown.errorCode)
            assertEquals(phase != "paused", phone.doc.deleted, phase)
            assertEquals(emptyList(), phone.told, phase)
        }
    }

    @Test
    fun openingStopsOnceTheOwnerDoes() {
        val stops: List<JournalExportTransferManager.() -> Unit> = listOf({ pause("exp_a") }, { cancel("exp_a") })
        for (stopIt in stops) {
            val phone = Phone().paused(restart = true)
            val asked = mutableListOf<Boolean>()
            phone.duringOpening = { stop ->
                asked += stop()
                phone.manager.stopIt()
                asked += stop()
            }
            phone.manager.resume("exp_a")
            phone.run()
            assertEquals(listOf(false, true), asked)
            assertEquals(emptyList(), phone.told)
            assertEquals(phone.opens, phone.closes)
        }
    }

    @Test
    fun aForgetThatCouldNotBeConfirmedStillEndsTheExport() {
        val phone = Phone().paused(restart = true)
        phone.offline = true
        phone.manager.followPairing()
        assertEquals("paused", phone.shown.phase)
        phone.manager.followPairing(forgotten = true)
        phone.clean()
        phone.assertLeft("forgotten")
        assertTrue(phone.doc.deleted)
        val held = Phone().paused(restart = true)
        held.manager.followPairing(forgotten = true)
        assertEquals("paused", held.shown.phase)
    }

    @Test
    fun aRunningExportEndsWithItsPairing() {
        val phone = Phone()
        phone.atHeaders = {
            phone.pair(second)
            phone.manager.followPairing()
        }
        phone.page(first).start("exp_a")
        phone.run()
        assertEquals(1 to 1, phone.opens to phone.closes)
        phone.assertLeft("running")
        assertTrue(phone.doc.deleted)
    }

    @Test
    fun aPageSeesOnlyItsOwnJournalsExport() {
        val ends: Map<String, Phone.() -> Unit> = mapOf(
            "paused" to { paused() },
            "saved" to { page(first).start("exp_a").also { run() } },
            "handed_off" to {
                doc.allowReadBack = false
                page(first).start("exp_a")
                run()
            },
            "error" to {
                status = 404
                page(first).start("exp_a")
                run()
            },
        )
        for ((phase, reach) in ends) {
            val phone = Phone().apply(reach)
            assertEquals(phase, phone.page(first).status()["phase"])
            val before = phone.shown
            phone.pair(second)
            // Before the change is noticed, and after.
            phone.page(second).assertSeesNothing(phase)
            assertEquals(before, phone.shown, "the other journal's page changed nothing")
            phone.manager.followPairing()
            phone.page(second).assertSeesNothing(phase)
            phone.assertLeft(phase)
        }

        // While it runs, and while its picker is open.
        val phone = Phone()
        val watching = phone.page(second)
        val own = phone.page(first)
        own.picking = {
            assertEquals("picking", own.status()["phase"])
            watching.assertSeesNothing("picking")
        }
        phone.atHeaders = {
            assertEquals("transferring", own.status()["phase"])
            watching.assertSeesNothing("transferring")
        }
        own.start("exp_a")
        phone.run()
        assertEquals("saved", phone.shown.phase)
        assertEquals("saved", own.events.last()["phase"])
        watching.assertSeesNothing("saved")
        assertEquals(emptyList<Map<*, *>>(), watching.events)
    }

    @Test
    fun theNextJournalCanExportWhileAnOldOneIsPaused() {
        val phone = Phone().paused()
        phone.pair(second)
        assertEquals(IDLE_REPLY, phone.page(first).start("exp_c"), "a page left open can't start one")
        val target = FileExportDestination(File(dirs.last(), "exp_b.zip"))
        val page = phone.page(second, target)
        page.start("exp_b")
        phone.run()
        assertEquals("saved", page.status()["phase"])
        assertEquals("exp_b", page.status()["export_id"])
        assertContentEquals(bytes, target.file.readBytes())
        assertTrue(phone.told.all { it.startsWith("second GET /app/export/api/ready/exp_b/") }, "${phone.told}")
    }

    @Test
    fun aPairingThatChangesWhileThePickerIsOpenStartsNothing() {
        for (older in listOf(true, false)) {
            for (noticed in listOf(true, false)) {
                val case = "older=$older noticed=$noticed"
                val phone = Phone(older)
                val page = phone.page(first)
                page.picking = {
                    phone.pair(second)
                    if (noticed) phone.manager.followPairing()
                }
                page.start("exp_a")
                phone.run()
                assertEquals(0, phone.opens, case)
                phone.assertLeft(case)
                assertTrue(phone.doc.deleted, case)
            }
        }
    }

    @Test
    fun aLatePickLeavesTheNextJournalsExportAlone() {
        val phone = Phone()
        val target = FileExportDestination(File(dirs.last(), "exp_b.zip"))
        val page = phone.page(first)
        page.picking = {
            phone.pair(second)
            phone.page(second, target).start("exp_b")
        }
        assertEquals(IDLE_REPLY, page.start("exp_a"))
        phone.run()
        assertEquals("exp_b" to "saved", phone.shown.exportId to phone.shown.phase)
        assertContentEquals(bytes, target.file.readBytes())
        assertTrue(phone.doc.deleted, "the document picked for the first one was new and empty")
    }

    @Test
    fun aLateAnswerLeavesTheNextExportAlone() {
        val phone = Phone().paused()
        val target = FileExportDestination(File(dirs.last(), "exp_b.zip"))
        phone.pair(second)
        phone.whileAsking = {
            phone.whileAsking = {}
            phone.page(second, target).start("exp_b")
        }
        phone.manager.followPairing()
        assertEquals("exp_b", phone.shown.exportId)
        assertEquals("transferring", phone.shown.phase)
        phone.run()
        assertEquals("saved", phone.shown.phase)
    }

    @Test
    fun aRecordNamesItsJournalInFullOrNotAtAll() {
        val phone = Phone().paused()
        val saved = assertNotNull(phone.state.load())
        assertEquals(first, saved.journal)
        val file = File(dirs.last(), "active.json")
        val text = file.readText()
        for (field in listOf("\"journal_instance\":\"first\"", "\"journal_certificate\":\"sha256:first\"")) {
            for (broken in listOf(field.substringBefore(':') + ":null", field.substringBefore(':') + ":\"\"")) {
                assertTrue(field in text, text)
                file.writeText(text.replace(field, broken))
                assertEquals(saved.copy(journal = null), phone.state.load(), broken)
            }
        }
    }

    /** A phone whose paused export was saved by a version that recorded neither its journal nor what it wrote. */
    private fun unclaimed(older: Boolean = false) = Phone(older).paused().apply {
        state.save(assertNotNull(state.load()).copy(journal = null, written = null))
        manager = open()
    }

    private fun stateReply(
        status: String = "ready",
        ready: JournalExportStartRequest? = request("exp_a"),
        downloadPath: String? = ready?.downloadPath,
        code: Int = 200,
    ): () -> BrowserHttpResponse = {
        val body = ready?.let {
            """{"export_id":"${it.exportId}","download_path":"$downloadPath","filename":"${it.filename}",""" +
                """"size_bytes":${it.sizeBytes},"sha256":"${it.sha256}","etag":"\"${it.etag.trim('"')}\"","mode":"full"}"""
        }
        BrowserHttpResponse(code, emptyList(), """{"status":"$status","ready":$body}""".encodeToByteArray())
    }

    private val asked = "first GET /app/export/api/state {} null"

    @Test
    fun anOlderRecordIsHiddenAndStillUntilAJournalClaimsIt() {
        val phone = unclaimed()
        val record = phone.state.load()
        phone.manager.followPairing()
        phone.manager.resume("exp_a")
        phone.manager.resume(null)
        phone.manager.pause("exp_a")
        phone.manager.pauseForOsStop()
        assertFalse(phone.manager.runTransferAttemptBlocking())
        phone.manager.rescheduleIfTransferring()
        assertEquals(0, phone.due)
        assertEquals(JournalExportStatusSnapshot.IDLE, phone.shown)
        assertNull(phone.manager.activeFilename())
        val page = phone.page(first)
        page.assertSeesNothing("unclaimed")
        assertEquals(record, phone.state.load())
        assertEquals("abc", phone.doc.file.readText())
        assertEquals(emptyList(), phone.told)
    }

    @Test
    fun theJournalThatMadeAnOlderExportContinuesIt() {
        for (older in listOf(true, false)) {
            val phone = unclaimed(older)
            phone.answer = stateReply()
            val page = phone.page(first)
            assertEquals(IDLE_REPLY, page.status())
            phone.clean()
            assertEquals(listOf(asked), phone.told)
            assertEquals("exp_a" to "paused", page.events.last().let { it["export_id"] to it["phase"] })
            assertEquals(first, phone.state.load()?.journal)
            page.resume()
            phone.run()
            // Without a record of what was written, the journal's bytes are compared with the file from the start.
            assertEquals(listOf(asked, "first GET /app/export/api/ready/exp_a/download []"), phone.told)
            assertEquals("saved", page.status()["phase"])
            assertContentEquals(bytes, phone.doc.file.readBytes())
            assertEquals(phone.opens, phone.closes)
        }
    }

    @Test
    fun onlyAClearAnswerForgetsAnOlderExport() {
        val same = request("exp_a")
        val forgets = mapOf(
            "another export" to stateReply(ready = request("exp_b")),
            "another size" to stateReply(ready = same.copy(sizeBytes = 9L)),
            "another digest" to stateReply(ready = same.copy(sha256 = "0".repeat(64))),
            "another tag" to stateReply(ready = same.copy(etag = "\"other\"")),
            "idle" to stateReply("idle", ready = null),
            "preparing" to stateReply("preparing", ready = null),
            "expired" to stateReply("expired", ready = null),
            "failed" to stateReply("failed", ready = null),
            "cancelled" to stateReply("cancelled", ready = null),
            "erased" to stateReply("erased_invalidated", ready = null),
        )
        val keeps = mapOf(
            "unavailable" to stateReply("unavailable", ready = null),
            "unknown" to stateReply("resting"),
            "ready without an export" to stateReply(ready = null),
            "not its own path" to stateReply(downloadPath = "/app/export/api/ready/exp_b/download"),
            "server error" to stateReply(code = 503),
            "not JSON" to { BrowserHttpResponse(200, emptyList(), "<html>".encodeToByteArray()) },
            "a list" to { BrowserHttpResponse(200, emptyList(), "[]".encodeToByteArray()) },
            "offline" to { throw IOException("offline") },
        )
        for ((name, reply) in forgets + keeps) {
            val phone = unclaimed()
            val record = phone.state.load()
            phone.answer = reply
            val page = phone.page(first)
            page.status()
            phone.clean()
            assertEquals(listOf(asked), phone.told, name)
            assertEquals(if (name in keeps) record else null, phone.state.load(), name)
            assertEquals("abc", phone.doc.file.readText(), name)
            assertFalse(phone.doc.deleted, name)
            page.assertSeesNothing(name)
            phone.clean()
            if (name in keeps) {
                // The next page asks again.
                phone.answer = stateReply()
                phone.page(first).status()
                phone.clean()
                assertEquals("paused", phone.shown.phase, name)
            }
        }
        val elsewhere = unclaimed()
        elsewhere.state.save(assertNotNull(elsewhere.state.load()).copy(downloadPath = "/app/other"))
        elsewhere.manager = elsewhere.open()
        elsewhere.answer = stateReply()
        elsewhere.page(first).status()
        elsewhere.clean()
        assertNull(elsewhere.state.load(), "a record of any other path is no journal's export")
        assertEquals(JournalExportStatusSnapshot.IDLE, elsewhere.shown)
    }

    @Test
    fun anAnswerThatComesTooLateBindsNothing() {
        // Paired with another journal while the first one was answering: neither bound nor forgotten.
        for (reply in listOf(stateReply(), stateReply("idle", ready = null))) {
            val changed = unclaimed()
            val record = assertNotNull(changed.state.load())
            changed.answer = {
                changed.pair(second)
                reply()
            }
            changed.page(first).status()
            changed.clean()
            assertEquals(record, changed.state.load())
            assertEquals(JournalExportStatusSnapshot.IDLE, changed.shown)
            changed.answer = stateReply("idle", ready = null)
            changed.page(second).status()
            changed.clean()
            assertNull(changed.state.load())
            assertEquals(listOf(asked, asked.replace("first", "second")), changed.told)
            assertEquals("abc", changed.doc.file.readText())
        }

        // Already on another journal when the question's turn comes.
        val late = unclaimed()
        late.page(first).status()
        late.pair(second)
        late.clean()
        assertEquals(emptyList(), late.told)
        assertNotNull(late.state.load())

        // Another export started, or this one was cancelled, while the journal was answering.
        val target = FileExportDestination(File(dirs.last(), "exp_b.zip"))
        val replaced = unclaimed()
        replaced.answer = {
            replaced.page(first, target).start("exp_b")
            stateReply()()
        }
        replaced.page(first).status()
        replaced.run()
        replaced.run()
        assertEquals("exp_b" to "saved", replaced.shown.exportId to replaced.shown.phase)
        assertEquals("abc", replaced.doc.file.readText())

        val cancelled = unclaimed()
        var afterAnother: PersistedExportState? = null
        cancelled.answer = {
            cancelled.manager.cancel("exp_other")
            afterAnother = cancelled.state.load()
            cancelled.manager.cancel("exp_a")
            stateReply()()
        }
        cancelled.page(first).status()
        cancelled.clean()
        assertNotNull(afterAnother, "cancelling another export leaves this one")
        cancelled.assertLeft("cancelled")
        assertEquals("abc", cancelled.doc.file.readText())
        assertFalse(cancelled.doc.deleted)
    }

    private companion object {
        val IDLE_REPLY = JournalExportStatusSnapshot.IDLE.toMap(replyId = "1")
    }
}
