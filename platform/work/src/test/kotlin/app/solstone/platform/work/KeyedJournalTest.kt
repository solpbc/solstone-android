// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.browser.JournalBrowserSession
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class KeyedJournalTest {
    private val state = KeyedJournal.State()
    private fun live() = state.acquire(pairing, { false }) { KeyedJournal.Empty }
    private val pairing = PairingGeneration("journal", "device")

    @Test
    fun segmentStatusReadsAdmissionWithoutReconnectingAndRejectsColdRemoval() {
        val absent = app.solstone.core.identity.PairingGraphSnapshot.Absent(0L)
        assertEquals(SegmentDestination(null, true), segmentDestination(absent, null))
        assertEquals(SegmentDestination("saved", false), segmentDestination(absent, KeyedJournal.Empty, "saved"))
        assertEquals(SegmentDestination("saved", false), segmentDestination(absent, KeyedJournal.Unavailable, "saved"))
        assertFalse(segmentDestination(absent, state.observed.value).canRemove)
        val client = Fake()
        client.adopt().use {
            assertEquals(SegmentDestination("journal", true), segmentDestination(absent, state.observed.value))
            assertEquals(0, client.requests)
        }
    }

    @Test
    fun staleObservedAdmissionsCannotAuthorizeRemoval() {
        val absent = app.solstone.core.identity.PairingGraphSnapshot.Absent(0L)
        for (removed in listOf(true, false)) {
            val client = Fake()
            client.adopt().use { admission ->
                client.removed = removed
                client.intact = removed
                assertSame(admission, state.observed.value)
                assertEquals(SegmentDestination(null, false), segmentDestination(absent, state.observed.value))
                assertEquals(0, client.requests)
            }
        }
    }

    private inner class Fake : PlHttpClient, JournalBrowserUpstream {
        var closes = 0
        var requests = 0
        var poisoned = false
        var poisonReads = 0
        var onPoisonRead: () -> Unit = {}
        override val isPoisoned: Boolean
            get() {
                poisonReads++
                onPoisonRead()
                return poisoned
            }
        var removed = false
        var intact = true
        var chunkCount = 1
        var emitTrailers = false
        var beforeReply: () -> Unit = {}
        var destroy: () -> Unit = {}

        fun adopt(): KeyedJournal.Admission =
            assertIs<KeyedJournal.Admission>(state.adopt(pairing, "ca", this, this, { removed }, { false }, intact = { intact }))

        override fun requestStreaming(
            method: String, path: String, headers: List<Pair<String, String>>,
            bodySource: BrowserRequestBodySource?, responseSink: BrowserResponseSink,
        ) {
            requests++
            responseSink.onStatusAndHeaders(200, "OK", listOf("Content-Length" to chunkCount.toString()))
            beforeReply()
            repeat(chunkCount) { responseSink.onBodyChunk(byteArrayOf(1), 0, 1) }
            if (emitTrailers) responseSink.onTrailers(listOf("X-Trailer" to "1"))
            responseSink.onComplete()
        }

        override fun request(
            method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int,
        ): HttpResponse {
            requests++
            beforeReply()
            return HttpResponse(403, emptyMap(), byteArrayOf())
        }

        override fun request(
            method: String, path: String, headers: Map<String, String>, body: ByteArray?,
        ): BrowserHttpResponse {
            requests++
            return BrowserHttpResponse(200, emptyList(), byteArrayOf())
        }

        override fun close() {
            closes++
            destroy()
        }
    }

    @Test fun aSourceReceiptIsSpecificToThePairingAndOnlyFollowsSuccessfulReset() {
        var receipt: ByteArray? = null
        var resets = 0
        var succeeds = false
        fun prepare(target: PairingGeneration) = prepareSources(
            target, { resets++; succeeds }, { checkNotNull(receipt) }, { receipt = it },
        )
        assertFalse(prepare(pairing))
        assertNull(receipt)
        succeeds = true
        assertTrue(prepare(pairing))
        assertEquals(32, receipt!!.size)
        assertTrue(prepare(pairing))
        assertEquals(2, resets)
        assertTrue(prepare(pairing.copy(clientCertFingerprint = "replacement")))
        assertTrue(prepare(pairing.copy(instanceId = "second")))
        receipt = byteArrayOf()
        assertTrue(prepare(pairing.copy(instanceId = "second")))
        assertEquals(5, resets)
        assertFalse(prepareSources(pairing, { true }, { byteArrayOf() }, {}))
    }

    @Test fun sameDeviceRejoinRetiresThePriorViewerAndCannotReopenItsListener() {
        fun viewer(entry: KeyedJournal.Admission) = JournalBrowserSession(
            pairing = { entry.pairing.takeIf { state.observed.value === entry } },
            accessStillCurrent = entry::isAlive, upstreamFactory = { entry.browser() },
            diag = {}, originKeeper = entry.origins,
        )
        fun read(uri: URI) = Socket("127.0.0.1", uri.port).use { client ->
            client.soTimeout = 3000
            val request = "GET / HTTP/1.1\r\nHost: ${uri.authority}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(request.encodeToByteArray())
            client.getInputStream().bufferedReader().readLine()?.contains(" 200 ") == true
        }
        val first = Fake().adopt()
        val previous = viewer(first)
        val original = URI(previous.start().url)
        assertTrue(read(original))
        first.close()
        assertSame(KeyedJournal.Empty, state.observed.value)
        val successor = Fake()
        val next = successor.adopt()
        val reopened = viewer(next)
        try {
            val fresh = URI(reopened.start().url)
            assertNotEquals(original.host, fresh.host)
            assertFalse(try { read(original) } catch (_: IOException) { false })
            assertEquals(0, successor.requests)
            assertTrue(read(fresh))
            assertEquals(1, successor.requests)
            assertFailsWith<IOException> { first.origins.acquire(first.pairing) }
            assertFailsWith<IOException> { first.browser() }
            assertTrue(next.current())
        } finally {
            previous.stop()
            reopened.stop()
            next.close()
        }
    }

    @Test fun cancelledImportStopsAtTheBodyReadAndLeavesOtherLoansUsable() {
        val fake = Fake()
        val entry = fake.adopt()
        var stopped = false
        val loan = entry.upload { stopped }
        var reads = 0
        var closes = 0
        val body = object : StreamingBody {
            override val contentLength = 3L
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                if (++reads == 2) stopped = true
                return if (reads > 3) -1 else 1
            }
            override fun close() { closes++ }
        }
        assertFailsWith<IOException> {
            loan.requestStreaming("POST", "/app/import/api/save", emptyMap(), body)
        }
        assertEquals(2, reads)
        assertEquals(1, closes)
        assertEquals(0, fake.requests)
        assertTrue(entry.current())
        entry.upload().use { assertEquals(403, it.request("GET", "/", emptyMap(), null).status) }
    }

    @Test fun delayedReplyCannotPublishOrRetireAnotherAdmissionOfTheSamePairing() {
        val first = Fake()
        val a = first.adopt()
        val old = a.browser()
        val next = Fake()
        first.beforeReply = {
            a.close()
            next.adopt()
        }
        a.upload().use {
            assertFailsWith<IOException> { it.request("GET", "/", emptyMap(), null) }
        }
        assertTrue(old.isPoisoned)
        assertFailsWith<IOException> { old.request("GET", "/", emptyMap(), null) }
        old.close()
        a.close()
        assertEquals(1, first.closes)
        assertSame(KeyedJournal.Unavailable, a.result())
        assertEquals(0, next.requests)
        val b = assertIs<KeyedJournal.Admission>(live())
        b.upload().use { assertEquals(403, it.request("GET", "/", emptyMap(), null).status) }
        b.browser().use { assertEquals(200, it.request("GET", "/", emptyMap(), null).status) }
        assertTrue(b.current())
        assertEquals(0, next.closes)
        b.close()
    }

    @Test fun rejectionClosesTheBodyWithoutForwardingIt() {
        val transport = Fake()
        val journal = transport.adopt()
        val loan = journal.upload()
        val browser = journal.browser()
        var released = 0
        val upload = object : StreamingBody {
            override val contentLength = 2L
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int = error("read")
            override fun close() { released++ }
        }
        transport.poisoned = true
        assertFailsWith<IOException> { loan.requestStreaming("POST", "/", emptyMap(), upload) }
        assertTrue(browser.isPoisoned)
        assertEquals(1, released)
        assertSame(KeyedJournal.Unavailable, journal.result())
        assertEquals(1, transport.closes)
        assertEquals(0, transport.requests)
    }

    @Test fun cancelledAdoptionKeepsRemovalUntilAcknowledgedOrSuperseded() {
        val old = Fake().also { it.destroy = { it.removed = true } }
        val saved = state.adopt(pairing, "ca", old, old, { old.removed }, { true })
        assertEquals(1, old.closes)
        assertIs<KeyedJournal.Removed>(saved)
        assertSame(saved, live())
        val next = Fake().adopt()
        assertFalse(state.acknowledge(saved))
        assertSame(next, live())
        next.close()
    }

    @Test fun oneWorkerRejoinsAndASimultaneousWorkerDefers() {
        val entering = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val first = executor.submit<KeyedJournal.Result> {
                state.acquire(pairing, { false }) {
                    entering.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    Fake().adopt()
                }
            }
            assertTrue(entering.await(5, TimeUnit.SECONDS))
            assertSame(KeyedJournal.Unavailable, live())
            release.countDown()
            val active = assertIs<KeyedJournal.Admission>(first.get(5, TimeUnit.SECONDS))
            assertSame(active, live())
            active.close()
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun aLateChunkCannotFollowTheViewerToAnotherAdmission() {
        for (replace in listOf(false, true)) {
            val old = Fake()
            val a = old.adopt()
            val viewer = a.browser()
            var delivered = 0
            old.beforeReply = {
                if (replace) {
                    a.close()
                    Fake().adopt()
                } else viewer.close()
            }
            val sink = object : BrowserResponseSink {
                override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {}
                override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) { delivered += length }
                override fun onComplete() = error("late completion")
            }
            assertFailsWith<IOException> { viewer.requestStreaming("GET", "/", emptyList(), null, sink) }
            assertEquals(0, delivered)
            val current = assertIs<KeyedJournal.Admission>(live())
            current.browser().use { assertEquals(200, it.request("GET", "/", emptyMap(), null).status) }
            current.close()
        }
    }

    @Test fun onlyPositiveDestructionReleasesAnOwnerAndPublishesRemoval() {
        val transport = Fake()
        val journal = transport.adopt()
        val draining = CountDownLatch(1)
        val release = CountDownLatch(1)
        transport.destroy = {
            transport.removed = true
            draining.countDown()
            check(release.await(5, TimeUnit.SECONDS))
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val done = executor.submit { journal.close() }
            assertTrue(draining.await(5, TimeUnit.SECONDS))
            assertSame(KeyedJournal.Unavailable, live())
            assertSame(KeyedJournal.Unavailable, journal.result())
            release.countDown()
            done.get(5, TimeUnit.SECONDS)
            val saved = assertIs<KeyedJournal.Removed>(live())
            assertEquals(pairing, saved.pairing)
            assertSame(saved, journal.result())
            assertTrue(state.acknowledge(saved))
            assertSame(KeyedJournal.Empty, live())
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
        val broken = Fake().also { it.destroy = { throw IOException() } }
        val fenced = broken.adopt()
        assertFailsWith<IOException> { fenced.close() }
        assertSame(KeyedJournal.Unavailable, fenced.result())
        assertSame(KeyedJournal.Unavailable, live())
        assertFailsWith<IOException> { fenced.browser() }
    }

    /** A page may stay up after its connection ends only when nothing says the pairing ended too. */
    @Test fun onlyALostConnectionCountsAsDropped() {
        val dropped = Fake().adopt()
        assertFalse(dropped.isDropped())
        dropped.close()
        assertTrue(dropped.isDropped())

        val refused = Fake()
        refused.adopt().let {
            refused.removed = true
            it.close()
            assertFalse(it.isDropped())
            assertTrue(state.acknowledge(assertIs<KeyedJournal.Removed>(live())))
        }
        // The answer can come while the connection is being taken down.
        val refusedLate = Fake()
        refusedLate.destroy = { refusedLate.removed = true }
        refusedLate.adopt().let {
            it.close()
            assertFalse(it.isDropped())
            assertTrue(state.acknowledge(assertIs<KeyedJournal.Removed>(live())))
        }
        val damaged = Fake()
        damaged.adopt().let {
            damaged.intact = false
            it.close()
            assertFalse(it.isDropped())
        }
        val unpaired = Fake().adopt()
        runCatching { unpaired.deleteAndRetire() }
        assertFalse(unpaired.isDropped())
    }

    @Test fun streamingAndUploadSkipPerChunkAndPostReplyPoisonChecks() {
        val fake = Fake().apply {
            chunkCount = 100
            emitTrailers = true
        }
        val admission = fake.adopt()
        assertEquals(1, fake.poisonReads)

        val browser = admission.browser()
        assertEquals(2, fake.poisonReads)
        var chunks = 0
        var hasTrailers = false
        var completed = false
        var callbackStartReads = -1
        val sink = object : BrowserResponseSink {
            override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                callbackStartReads = fake.poisonReads
                assertEquals(3, callbackStartReads)
            }
            override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                chunks++
                assertEquals(callbackStartReads, fake.poisonReads)
            }
            override fun onTrailers(trailers: List<Pair<String, String>>) {
                hasTrailers = trailers == listOf("X-Trailer" to "1")
                assertEquals(callbackStartReads, fake.poisonReads)
            }
            override fun onComplete() {
                completed = true
                assertEquals(callbackStartReads, fake.poisonReads)
            }
        }
        browser.requestStreaming("GET", "/stream", emptyList(), null, sink)
        assertEquals(100, chunks)
        assertTrue(hasTrailers)
        assertTrue(completed)
        assertEquals(3, fake.poisonReads)
        browser.close()

        val upload = admission.upload()
        assertEquals(4, fake.poisonReads)
        assertEquals(403, upload.request("GET", "/unary", emptyMap(), null).status)
        assertEquals(5, fake.poisonReads)

        var reads = 0
        val body = object : StreamingBody {
            override val contentLength = 3L
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                assertEquals(6, fake.poisonReads)
                if (++reads > 3) return -1
                target[offset] = reads.toByte()
                return 1
            }
            override fun close() {}
        }
        assertEquals(403, upload.requestStreaming("POST", "/upload", emptyMap(), body).status)
        assertEquals(4, reads)
        assertEquals(6, fake.poisonReads)
        upload.close()
        admission.close()
    }

    @Test fun midStreamRemovalAndIntactLossAbortWithoutClosingUpstream() {
        for (mode in listOf("removed", "intact")) {
            val fake = Fake().apply {
                chunkCount = 3
                emitTrailers = true
            }
            val admission = fake.adopt()
            val viewer = admission.browser()
            var delivered = 0
            var readsAtHeaders = 0
            fake.beforeReply = {
                if (mode == "removed") fake.removed = true else fake.intact = false
            }
            val sink = object : BrowserResponseSink {
                override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                    readsAtHeaders = fake.poisonReads
                }
                override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) { delivered += length }
                override fun onTrailers(trailers: List<Pair<String, String>>) = error("unexpected trailers")
                override fun onComplete() = error("unexpected complete")
            }
            assertFailsWith<IOException> { viewer.requestStreaming("GET", "/", emptyList(), null, sink) }
            assertEquals(0, delivered)
            assertEquals(0, fake.closes)
            assertEquals(readsAtHeaders, fake.poisonReads)
            if (mode == "removed") {
                val receipt = assertIs<KeyedJournal.Removed>(admission.result())
                assertTrue(state.acknowledge(receipt))
            } else {
                assertSame(KeyedJournal.Unavailable, admission.result())
            }
            assertEquals(1, fake.closes)
        }
    }

    @Test fun browserRejectsPrePoisonedHandlesBeforeForwarding() {
        val unary = Fake()
        val a1 = unary.adopt()
        val b1 = a1.browser()
        unary.poisoned = true
        assertFailsWith<IOException> { b1.request("GET", "/", emptyMap(), null) }
        assertEquals(0, unary.requests)

        val stream = Fake()
        val a2 = stream.adopt()
        val b2 = a2.browser()
        stream.poisoned = true
        val sink = object : BrowserResponseSink {
            override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) = error("headers")
            override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) = error("chunk")
            override fun onComplete() = error("complete")
        }
        assertFailsWith<IOException> { b2.requestStreaming("GET", "/", emptyList(), null, sink) }
        assertEquals(0, stream.requests)
    }

    @Test fun isAliveResultAndPublishRespectIntactFlag() {
        val fake = Fake()
        val admission = fake.adopt()
        val before = fake.poisonReads
        assertTrue(admission.isAlive())
        assertEquals(before, fake.poisonReads)

        fake.intact = false
        assertFalse(admission.isAlive())
        assertEquals(before, fake.poisonReads)
        assertSame(KeyedJournal.Unavailable, admission.result())
        assertEquals(1, fake.closes)

        val removedFake = Fake()
        val removedAdmission = removedFake.adopt()
        assertTrue(removedAdmission.isAlive())
        val rBefore = removedFake.poisonReads
        removedFake.removed = true
        assertFalse(removedAdmission.isAlive())
        assertEquals(rBefore, removedFake.poisonReads)
        removedAdmission.close()
        val receipt = assertIs<KeyedJournal.Removed>(state.observed.value)
        assertTrue(state.acknowledge(receipt))

        val retiredFake = Fake()
        val retired = retiredFake.adopt()
        assertTrue(retired.isAlive())
        val cBefore = retiredFake.poisonReads
        retired.close()
        assertFalse(retired.isAlive())
        val replacement = Fake().adopt()
        assertTrue(replacement.isAlive())
        assertFalse(retired.isAlive())
        assertEquals(cBefore, retiredFake.poisonReads)
        replacement.close()

        val racing = Fake()
        racing.onPoisonRead = { racing.intact = false }
        val result = state.adopt(pairing, "ca", racing, racing, { racing.removed }, { false }, intact = { racing.intact })
        assertSame(KeyedJournal.Unavailable, result)
        assertEquals(1, racing.closes)
    }

    @Test fun clearedAdvancesOnRemovalAndAcknowledgeNotOnTransientClose() {
        var stored: app.solstone.platform.identity.file.KeyedSetup.StoredPairing? =
            app.solstone.platform.identity.file.KeyedSetup.StoredPairing(pairing, "ca", isRelay = true)
        val journal = KeyedJournal.forTest(confirmed = { stored })
        assertEquals(0L, journal.cleared.value)
        assertEquals(stored, journal.confirmedPairing())
        assertEquals(stored, journal.peekConfirmedPairing())

        val fake = Fake()
        val admission = assertIs<KeyedJournal.Admission>(
            journal.state.adopt(pairing, "ca", fake, fake, { fake.removed }, { false }, isRelay = true, onRemoved = journal::noteCleared),
        )
        assertTrue(admission.isRelay)
        admission.close()
        assertSame(KeyedJournal.Empty, journal.observed.value)
        assertEquals(0L, journal.cleared.value)
        assertEquals(stored, journal.peekConfirmedPairing())

        val revokedFake = Fake()
        val revoked = assertIs<KeyedJournal.Admission>(
            journal.state.adopt(pairing, "ca", revokedFake, revokedFake, { revokedFake.removed }, { false }, onRemoved = journal::noteCleared),
        )
        revokedFake.removed = true
        revoked.close()
        val receipt = assertIs<KeyedJournal.Removed>(journal.observed.value)
        val afterRemove = journal.cleared.value
        assertTrue(afterRemove >= 1L)
        assertNull(journal.peekConfirmedPairing())

        assertTrue(journal.acknowledge(receipt))
        assertTrue(journal.cleared.value > afterRemove)
        assertSame(KeyedJournal.Empty, journal.observed.value)

        // Confirmed pairing reflects updated backing slot after explicit clear.
        stored = null
        assertNull(journal.confirmedPairing())
    }

    @Test fun confirmedPairingDoesNotResurrectEntryClearedMidLoad() {
        val entry = app.solstone.platform.identity.file.KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val journal = KeyedJournal.forTest(
            confirmed = {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                entry
            },
        )
        val loaded = java.util.concurrent.atomic.AtomicReference<Any?>("unset")
        val reader = Thread { loaded.set(journal.confirmedPairing()) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        journal.noteCleared()
        release.countDown()
        reader.join(5_000)
        assertNull(loaded.get())
        assertNull(journal.peekConfirmedPairing())
    }

    @Test fun staleNullConfirmedPairingDoesNotOverwriteNewerPublishedPairingAndNoteRevokedClears() {
        val entry = app.solstone.platform.identity.file.KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        val staleEntered = CountDownLatch(1)
        val staleRelease = CountDownLatch(1)
        val firstCall = java.util.concurrent.atomic.AtomicBoolean(true)
        val journal = KeyedJournal.forTest(
            confirmed = {
                if (firstCall.compareAndSet(true, false)) {
                    staleEntered.countDown()
                    assertTrue(staleRelease.await(5, TimeUnit.SECONDS))
                    null
                } else {
                    entry
                }
            },
        )
        val staleResult = java.util.concurrent.atomic.AtomicReference<Any?>("unset")
        val staleReader = Thread { staleResult.set(journal.confirmedPairing()) }.apply { start() }
        assertTrue(staleEntered.await(5, TimeUnit.SECONDS))
        // A newer read/adopt publishes entry while the earlier empty read is still in flight.
        assertEquals(entry, journal.confirmedPairing())
        staleRelease.countDown()
        staleReader.join(5_000)
        assertEquals(entry, staleResult.get())
        assertEquals(entry, journal.peekConfirmedPairing())

        val beforeCleared = journal.cleared.value
        journal.noteRevoked()
        assertEquals(beforeCleared + 1L, journal.cleared.value)
        assertNull(journal.peekConfirmedPairing())
    }
}
