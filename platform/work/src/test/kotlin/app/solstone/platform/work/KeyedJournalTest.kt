// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserLifecycle
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserOriginRecord
import app.solstone.core.pl.browser.JournalBrowserOriginStore
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.push.DistributorPort
import app.solstone.core.push.DistributorResolution
import app.solstone.core.push.PushRegistrationCoordinator
import app.solstone.platform.identity.file.KeyedSetup
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
        var guardIntact = true
        var closeDropsIntact = false
        var chunkCount = 1
        var emitTrailers = false
        var beforeReply: () -> Unit = {}
        var destroy: () -> Unit = {}

        fun adopt(): KeyedJournal.Admission =
            assertIs<KeyedJournal.Admission>(
                state.adopt(
                    pairing, "ca", this, this,
                    { removed }, { false },
                    intact = { intact },
                    pairingIntact = { if (closeDropsIntact) guardIntact else intact },
                ),
            )

        fun adoptInto(
            journal: KeyedJournal,
            targetPairing: PairingGeneration = pairing,
            onBeforePublishHook: () -> Unit = {},
        ): KeyedJournal.Admission =
            assertIs<KeyedJournal.Admission>(
                journal.adoptClient(
                    pairing = targetPairing,
                    caFingerprint = "ca",
                    http = this,
                    browser = this,
                    removed = { removed },
                    cancelled = { false },
                    intact = { intact },
                    pairingIntact = { if (closeDropsIntact) guardIntact else intact },
                    onBeforePublishHook = onBeforePublishHook,
                ),
            )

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
            if (closeDropsIntact) intact = false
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

    @Test fun samePairingDropKeepsOriginEvictsPooledLoanAndReconnectsOnNewAdmission() {
        val stored = KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        val originInvalidations = AtomicInteger(0)
        val keeper = JournalBrowserOriginKeeper(object : JournalBrowserOriginStore {
            @Volatile var record: JournalBrowserOriginRecord? = null
            override fun read() = record
            override fun write(record: JournalBrowserOriginRecord) { this.record = record }
            override fun clear() { record = null }
        })
        val journal = KeyedJournal.forTest(
            confirmed = { stored },
            onCleared = { keeper.clear() },
            onOriginInvalidated = {
                originInvalidations.incrementAndGet()
                keeper.clear()
            },
        )
        fun sendGet(uri: URI): String? = Socket("127.0.0.1", uri.port).use { client ->
            client.soTimeout = 3000
            val request = "GET / HTTP/1.1\r\nHost: ${uri.authority}\r\nConnection: close\r\n\r\n"
            client.getOutputStream().write(request.encodeToByteArray())
            client.getInputStream().bufferedReader().readLine()
        }

        val first = Fake().apply { closeDropsIntact = true }
        val admissionA = first.adoptInto(journal)
        val viewerPair = checkNotNull(journal.currentBrowserViewer())
        assertEquals(pairing, viewerPair.first)
        val startEpoch = viewerPair.second
        val session = JournalBrowserSession(
            pairing = { pairing.takeIf { journal.pairingStillCurrent(pairing, startEpoch) } },
            accessStillCurrent = { journal.pairingStillCurrent(pairing, startEpoch) },
            upstreamFactory = { journal.browserUpstream(pairing, startEpoch) },
            diag = {},
            originKeeper = keeper,
        )
        var admissionB: KeyedJournal.Admission? = null
        try {
            val originUri = URI(session.start().url)
            // Request 1 succeeds through Admission A and populates UpstreamPool.idle.
            assertTrue(sendGet(originUri)?.contains(" 200 ") == true)
            assertEquals(1, first.requests)

            // Clean network drop: Connection.close() flips intact=false while guardIntact stays true.
            admissionA.close()
            assertSame(KeyedJournal.Empty, journal.observed.value)
            assertTrue(admissionA.isDropped())
            assertEquals(startEpoch, journal.sessionEpoch.value)
            assertEquals(0L, journal.cleared.value)
            assertEquals(0, originInvalidations.get())
            assertTrue(journal.pairingStillCurrent(pairing, startEpoch))

            // Offline request returns HTTP 502 without terminating the session or touching Admission A.
            assertTrue(sendGet(originUri)?.contains(" 502 ") == true)
            assertIs<JournalBrowserLifecycle.Live>(session.lifecycle)
            assertEquals(1, first.requests)

            // Reconnect with same pairing adopts Admission B; Request 2 evicts poisoned A.browser()
            // and serves 200 OK on the exact same session and origin.
            val second = Fake().apply { closeDropsIntact = true }
            admissionB = second.adoptInto(journal)
            assertEquals(startEpoch, journal.sessionEpoch.value)
            assertTrue(journal.pairingStillCurrent(pairing, startEpoch))
            assertTrue(sendGet(originUri)?.contains(" 200 ") == true)
            assertEquals(1, first.requests)
            assertEquals(1, second.requests)
            assertEquals(originUri.toString(), session.start().url)

            // Revoking Admission B invalidates epoch + origin and rejects further requests.
            second.removed = true
            admissionB.close()
            assertFalse(journal.pairingStillCurrent(pairing, startEpoch))
            assertTrue(journal.sessionEpoch.value > startEpoch)
            assertTrue(originInvalidations.get() >= 1)
            assertFalse(try { sendGet(originUri)?.contains(" 200 ") == true } catch (_: IOException) { false })
        } finally {
            session.stop()
            admissionB?.close()
            keeper.clear()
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

    @Test fun unavailableWindowAndFailedDestroyInvalidateImmediately() {
        val stored = KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        val executor = Executors.newSingleThreadExecutor()
        try {
            for (mode in listOf("deleteAndRetire", "notIntact", "removed")) {
                val invalidations = AtomicInteger(0)
                val journal = KeyedJournal.forTest(
                    confirmed = { stored },
                    onOriginInvalidated = { invalidations.incrementAndGet() },
                )
                val entering = CountDownLatch(1)
                val release = CountDownLatch(1)
                val fake = Fake().apply {
                    destroy = {
                        entering.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                    }
                }
                val admission = fake.adoptInto(journal)
                val startEpoch = checkNotNull(journal.currentBrowserViewer()).second
                val future = executor.submit {
                    when (mode) {
                        "deleteAndRetire" -> runCatching { admission.deleteAndRetire() }
                        "notIntact" -> {
                            fake.intact = false
                            admission.close()
                        }
                        "removed" -> {
                            fake.removed = true
                            admission.close()
                        }
                    }
                }
                assertTrue(entering.await(5, TimeUnit.SECONDS), "mode=$mode")
                assertSame(KeyedJournal.Unavailable, journal.observed.value, "mode=$mode")
                assertFalse(journal.pairingStillCurrent(pairing, startEpoch), "mode=$mode")
                assertFailsWith<JournalBrowserIdentityException>("mode=$mode") {
                    journal.browserUpstream(pairing, startEpoch)
                }
                assertTrue(invalidations.get() >= 1, "mode=$mode")
                assertTrue(journal.sessionEpoch.value > startEpoch, "mode=$mode")
                release.countDown()
                future.get(5, TimeUnit.SECONDS)
            }

            // Late guard failure discovered during upstream.close() upgrades DROPPED -> INVALIDATED.
            val lateInvalidations = AtomicInteger(0)
            val lateJournal = KeyedJournal.forTest(
                confirmed = { stored },
                onOriginInvalidated = { lateInvalidations.incrementAndGet() },
            )
            val lateFake = Fake().apply {
                closeDropsIntact = true
                destroy = { guardIntact = false }
            }
            val lateAdmission = lateFake.adoptInto(lateJournal)
            val lateStartEpoch = checkNotNull(lateJournal.currentBrowserViewer()).second
            lateAdmission.close()
            assertFalse(lateAdmission.isDropped())
            assertFalse(lateJournal.pairingStillCurrent(pairing, lateStartEpoch))
            assertTrue(lateJournal.sessionEpoch.value > lateStartEpoch)
            assertEquals(1, lateInvalidations.get())

            // Failed upstream.close() leaves observed === Unavailable permanently fenced and invalidated.
            val failInvalidations = AtomicInteger(0)
            val failJournal = KeyedJournal.forTest(
                confirmed = { stored },
                onOriginInvalidated = { failInvalidations.incrementAndGet() },
            )
            val brokenFake = Fake().apply { destroy = { throw IOException("destroy failed") } }
            val broken = brokenFake.adoptInto(failJournal)
            val failStartEpoch = checkNotNull(failJournal.currentBrowserViewer()).second
            assertFailsWith<IOException> { broken.close() }
            assertSame(KeyedJournal.Unavailable, failJournal.observed.value)
            assertFalse(failJournal.pairingStillCurrent(pairing, failStartEpoch))
            assertFailsWith<JournalBrowserIdentityException> {
                failJournal.browserUpstream(pairing, failStartEpoch)
            }
            assertEquals(1, failInvalidations.get())
            assertEquals(failStartEpoch + 1L, failJournal.sessionEpoch.value)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun duplicateCloseDeleteRaceAndAtomicCurrentBrowserViewer() {
        val stored = KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        val executor = Executors.newCachedThreadPool()
        try {
            // 1. Duplicate close() after retirement + successor adoption never bumps successor's epoch.
            for (mode in listOf("notIntact", "removed", "deleteAndRetire")) {
                val invalidations = AtomicInteger(0)
                val journal = KeyedJournal.forTest(
                    confirmed = { stored },
                    onOriginInvalidated = { invalidations.incrementAndGet() },
                )
                val fakeA = Fake()
                val admissionA = fakeA.adoptInto(journal)
                when (mode) {
                    "notIntact" -> {
                        fakeA.intact = false
                        admissionA.close()
                    }
                    "removed" -> {
                        fakeA.removed = true
                        admissionA.close()
                        val receipt = assertIs<KeyedJournal.Removed>(journal.observed.value)
                        assertTrue(journal.acknowledge(receipt))
                    }
                    "deleteAndRetire" -> runCatching { admissionA.deleteAndRetire() }
                }
                val fakeB = Fake()
                val admissionB = fakeB.adoptInto(journal)
                val epochB = checkNotNull(journal.currentBrowserViewer()).second
                val invBefore = invalidations.get()
                // Repeat and concurrent closes on dead A must be no-ops.
                val startGate = CountDownLatch(1)
                val tasks = List(4) {
                    executor.submit {
                        assertTrue(startGate.await(5, TimeUnit.SECONDS))
                        admissionA.close()
                    }
                }
                startGate.countDown()
                tasks.forEach { it.get(5, TimeUnit.SECONDS) }
                assertEquals(epochB, journal.sessionEpoch.value, "mode=$mode")
                assertEquals(invBefore, invalidations.get(), "mode=$mode")
                assertTrue(journal.pairingStillCurrent(pairing, epochB), "mode=$mode")
                admissionB.close()
            }

            // 2. Concurrent close() while deleteAndRetire() is paused in destroy is a no-op; epoch advances once.
            val raceInvalidations = AtomicInteger(0)
            val raceJournal = KeyedJournal.forTest(
                confirmed = { stored },
                onOriginInvalidated = { raceInvalidations.incrementAndGet() },
            )
            val inDestroy = CountDownLatch(1)
            val releaseDestroy = CountDownLatch(1)
            val raceFake = Fake().apply {
                destroy = {
                    inDestroy.countDown()
                    check(releaseDestroy.await(5, TimeUnit.SECONDS))
                }
            }
            val raceAdmission = raceFake.adoptInto(raceJournal)
            val startEpoch = raceJournal.sessionEpoch.value
            val delFuture = executor.submit { runCatching { raceAdmission.deleteAndRetire() } }
            assertTrue(inDestroy.await(5, TimeUnit.SECONDS))
            raceAdmission.close()
            assertEquals(startEpoch + 1L, raceJournal.sessionEpoch.value)
            assertEquals(1, raceInvalidations.get())
            releaseDestroy.countDown()
            delFuture.get(5, TimeUnit.SECONDS)
            assertEquals(startEpoch + 1L, raceJournal.sessionEpoch.value)
            assertEquals(1, raceInvalidations.get())

            // 3. Pausing !intact close() between onSessionInvalidated() and CAS(A, Unavailable)
            // still leaves currentBrowserViewer() == null (never mints torn (P, newEpoch)).
            val enteredInvalidation = CountDownLatch(1)
            val releaseInvalidation = CountDownLatch(1)
            lateinit var atomicJournal: KeyedJournal
            atomicJournal = KeyedJournal.forTest(
                confirmed = { stored },
                onOriginInvalidated = {
                    enteredInvalidation.countDown()
                    check(releaseInvalidation.await(5, TimeUnit.SECONDS))
                },
            )
            val atomicFake = Fake()
            val atomicAdmission = atomicFake.adoptInto(atomicJournal)
            atomicFake.intact = false
            val closeFuture = executor.submit { atomicAdmission.close() }
            assertTrue(enteredInvalidation.await(5, TimeUnit.SECONDS))
            // active is still atomicAdmission, sessionEpoch already incremented, retireState is INVALIDATED.
            assertSame(atomicAdmission, atomicJournal.observed.value)
            assertNull(atomicJournal.currentBrowserViewer())
            releaseInvalidation.countDown()
            closeFuture.get(5, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun browserUpstreamDistinguishesInvalidationFromCleanDropAndDifferentPairing() {
        val stored = KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        // 1a. Mid-open removed / !intact causing live.browser() to throw IOException is reclassified as JournalBrowserIdentityException.
        for (mode in listOf("removed", "notIntact")) {
            val journal = KeyedJournal.forTest(confirmed = { stored })
            val fake = Fake()
            fake.adoptInto(journal)
            val startEpoch = checkNotNull(journal.currentBrowserViewer()).second
            fake.onPoisonRead = {
                fake.poisoned = true
                if (mode == "removed") fake.removed = true else fake.intact = false
            }
            assertFailsWith<JournalBrowserIdentityException>("mode=$mode") {
                journal.browserUpstream(pairing, startEpoch)
            }
        }

        // 1b. Post-open invalidation (live.browser() succeeds, then !pairingStillCurrent before return) closes loan and throws JournalBrowserIdentityException.
        for (mode in listOf("removed", "notIntact")) {
            val journal = KeyedJournal.forTest(confirmed = { stored })
            val fake = Fake()
            fake.adoptInto(journal)
            val startEpoch = checkNotNull(journal.currentBrowserViewer()).second
            fake.onPoisonRead = {
                if (mode == "removed") fake.removed = true else fake.intact = false
            }
            assertFailsWith<JournalBrowserIdentityException>("post-open mode=$mode") {
                journal.browserUpstream(pairing, startEpoch)
            }
        }

        // 2. Negative twin: clean drop mid-open throws plain IOException (not identity exception).
        run {
            val journal = KeyedJournal.forTest(confirmed = { stored })
            val fake = Fake().apply { closeDropsIntact = true }
            val admission = fake.adoptInto(journal)
            val startEpoch = checkNotNull(journal.currentBrowserViewer()).second
            fake.onPoisonRead = { admission.close() }
            val thrown = assertFailsWith<IOException> {
                journal.browserUpstream(pairing, startEpoch)
            }
            assertFalse(thrown is JournalBrowserIdentityException)
            assertTrue(journal.pairingStillCurrent(pairing, startEpoch))
        }

        // 3. Different pairing fails pairingStillCurrent and throws JournalBrowserIdentityException.
        run {
            val other = PairingGeneration("other-journal", "other-device")
            val journal = KeyedJournal.forTest(
                confirmed = { KeyedSetup.StoredPairing(other, "ca-2", isRelay = false) },
            )
            val fake = Fake()
            val otherAdmission = fake.adoptInto(journal, targetPairing = other)
            val epoch = checkNotNull(journal.currentBrowserViewer()).second
            assertFalse(journal.pairingStillCurrent(pairing, epoch))
            assertFailsWith<JournalBrowserIdentityException> {
                journal.browserUpstream(pairing, epoch)
            }
            otherAdmission.close()
            assertFalse(journal.pairingStillCurrent(pairing, epoch))
            assertFailsWith<JournalBrowserIdentityException> {
                journal.browserUpstream(pairing, epoch)
            }
        }
    }

    @Test fun publishAuthoritativeAndAcknowledgeAdoptRaces() {
        val stored = KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
        val executor = Executors.newCachedThreadPool()
        try {
            // (a) Stale confirmedPairing()==null started before adopt(samePairing) does not clear or invalidate.
            run {
                val invalidations = AtomicInteger(0)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val journal = KeyedJournal.forTest(
                    confirmed = {
                        entered.countDown()
                        check(release.await(5, TimeUnit.SECONDS))
                        null
                    },
                    onOriginInvalidated = { invalidations.incrementAndGet() },
                )
                val staleFuture = executor.submit<KeyedSetup.StoredPairing?> { journal.confirmedPairing() }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val admission = Fake().adoptInto(journal)
                val epochAfterAdopt = journal.sessionEpoch.value
                release.countDown()
                assertEquals(stored, staleFuture.get(5, TimeUnit.SECONDS))
                assertEquals(stored, journal.peekConfirmedPairing())
                assertEquals(epochAfterAdopt, journal.sessionEpoch.value)
                assertEquals(0, invalidations.get())
                admission.close()
            }

            // (b) confirmedPairing()==null (SlotUnavailable) while adopt is paused between CAS(Empty, Unavailable)
            // and publishAuthoritative still leaves Admission B publishing StoredPairing(P).
            run {
                val invalidations = AtomicInteger(0)
                var backing: KeyedSetup.StoredPairing? = stored
                val journal = KeyedJournal.forTest(
                    confirmed = { backing },
                    onOriginInvalidated = { invalidations.incrementAndGet() },
                )
                assertEquals(stored, journal.confirmedPairing())
                val pausedBeforePublish = CountDownLatch(1)
                val resumePublish = CountDownLatch(1)
                val adoptFuture = executor.submit<KeyedJournal.Result> {
                    Fake().adoptInto(journal, onBeforePublishHook = {
                        pausedBeforePublish.countDown()
                        check(resumePublish.await(5, TimeUnit.SECONDS))
                    })
                }
                assertTrue(pausedBeforePublish.await(5, TimeUnit.SECONDS))
                assertSame(KeyedJournal.Unavailable, journal.observed.value)
                // Simulate SlotUnavailable read while adopt holds Unavailable.
                backing = null
                assertNull(journal.confirmedPairing())
                assertNull(journal.peekConfirmedPairing())
                assertEquals(1, invalidations.get())
                resumePublish.countDown()
                val adopted = assertIs<KeyedJournal.Admission>(adoptFuture.get(5, TimeUnit.SECONDS))
                assertEquals(stored, journal.peekConfirmedPairing())
                adopted.close()
            }

            // (c) acquire seeing KeyedSetup.Empty (both pre-warmed and cold-null cache) advances generation
            // and blocks racing stale confirmedPairing() from resurrecting P.
            for (preWarm in listOf(true, false)) {
                val invalidations = AtomicInteger(0)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val blockNext = AtomicBoolean(false)
                val journal = KeyedJournal.forTest(
                    confirmed = {
                        if (blockNext.get()) {
                            entered.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        stored
                    },
                    onOriginInvalidated = { invalidations.incrementAndGet() },
                )
                if (preWarm) {
                    assertEquals(stored, journal.confirmedPairing())
                }
                blockNext.set(true)
                val staleReader = executor.submit<KeyedSetup.StoredPairing?> { journal.confirmedPairing() }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                val emptyStart = journal.confirmStart()
                assertSame(KeyedJournal.Empty, journal.onConfirmedEmpty(emptyStart))
                assertNull(journal.peekConfirmedPairing())
                if (preWarm) {
                    assertEquals(1, invalidations.get())
                } else {
                    assertEquals(0, invalidations.get())
                }
                release.countDown()
                assertNull(staleReader.get(5, TimeUnit.SECONDS))
                assertNull(journal.peekConfirmedPairing())
            }

            // (d) acknowledge(oldRemoved) paused inside Removed -> Unavailable serializes adopt(newConnected).
            run {
                val journal = KeyedJournal.forTest(confirmed = { stored })
                val fakeOld = Fake()
                val old = fakeOld.adoptInto(journal)
                fakeOld.removed = true
                old.close()
                val receipt = assertIs<KeyedJournal.Removed>(journal.observed.value)

                val ackPaused = CountDownLatch(1)
                val releaseAck = CountDownLatch(1)
                val ackFuture = executor.submit<Boolean> {
                    journal.state.acknowledge(receipt) {
                        journal.noteCleared(runCallback = false)
                        ackPaused.countDown()
                        check(releaseAck.await(5, TimeUnit.SECONDS))
                    }
                }
                assertTrue(ackPaused.await(5, TimeUnit.SECONDS))
                assertSame(KeyedJournal.Unavailable, journal.observed.value)
                // Adopt during acknowledge fence must be rejected cleanly.
                val blockedFake = Fake()
                assertSame(
                    KeyedJournal.Unavailable,
                    journal.adoptClient(pairing, "ca", blockedFake, blockedFake, { false }, { false }),
                )
                assertEquals(1, blockedFake.closes)

                releaseAck.countDown()
                assertTrue(ackFuture.get(5, TimeUnit.SECONDS))
                assertSame(KeyedJournal.Empty, journal.observed.value)

                // Subsequent adopt succeeds cleanly and is never cleared or invalidated.
                val epochBefore = journal.sessionEpoch.value
                val newFake = Fake()
                val fresh = newFake.adoptInto(journal)
                assertEquals(stored, journal.peekConfirmedPairing())
                assertEquals(epochBefore, journal.sessionEpoch.value)
                assertTrue(journal.pairingStillCurrent(pairing, epochBefore))
                fresh.close()
            }

            // (e) adopt populates cachedConfirmed BEFORE observed exposes Admission.
            run {
                val journal = KeyedJournal.forTest(confirmed = { null })
                val seenAtExpose = AtomicReference<KeyedSetup.StoredPairing?>()
                val sawAdmission = AtomicBoolean(false)
                val fake = Fake()
                val adopted = assertIs<KeyedJournal.Admission>(
                    journal.adoptClient(
                        pairing = pairing,
                        caFingerprint = "ca",
                        http = fake,
                        browser = fake,
                        removed = { false },
                        cancelled = { false },
                        intact = {
                            if (journal.observed.value is KeyedJournal.Admission && sawAdmission.compareAndSet(false, true)) {
                                seenAtExpose.set(journal.peekConfirmedPairing())
                            }
                            true
                        },
                        onBeforePublishHook = {
                            assertSame(KeyedJournal.Unavailable, journal.observed.value)
                        },
                    ),
                )
                assertTrue(sawAdmission.get())
                assertSame(adopted, journal.observed.value)
                assertEquals(stored, seenAtExpose.get())
                adopted.close()
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun syncStoresHolderWiresLazyOriginInvalidationWithoutResettingPushOrVersion() {
        val tempDir = Files.createTempDirectory("sync-stores-origin-test").toFile()
        resetSyncStoresForTest()
        val versionClears = AtomicInteger(0)
        val pushUnregisters = AtomicInteger(0)
        val versionStore = object : JournalVersionStore {
            var record: JournalVersionRecord? = JournalVersionRecord(
                instanceId = "journal",
                caChainFingerprint = "ca",
                version = "2.0.120",
                versionSeenAt = 1L,
            )
            override fun load() = record
            override fun save(record: JournalVersionRecord) { this.record = record }
            override fun clear() {
                versionClears.incrementAndGet()
                record = null
            }
        }
        val jv = JournalVersionRefreshCoordinator(versionStore)
        val pushKeys = object : PushKeyAccess {
            override fun readPushKey(generation: PairingGeneration): ByteArray? = null
            override fun obtainPushKey(generation: PairingGeneration): ObtainResult = ObtainResult.Refused
        }
        val distributor = object : DistributorPort {
            override fun resolveDefault() = DistributorResolution.NoneAvailable
            override fun available() = emptyList<String>()
            override val ownPackage = "app.solstone.test"
            override fun save(pkg: String) {}
            override fun register(vapidKey: String) {}
            override fun unregister() { pushUnregisters.incrementAndGet() }
            override fun installedSince(pkg: String): Long? = null
        }
        val push = PushRegistrationCoordinator(
            directory = tempDir,
            port = distributor,
            enabled = true,
            pushKeys = pushKeys,
            pairingNow = { pairing },
            log = {},
            enqueue = {},
        )
        var origins: JournalBrowserOriginKeeper? = null
        try {
            val stored = KeyedSetup.StoredPairing(pairing, "ca", isRelay = false)
            // Create KeyedJournal BEFORE initializing journalBrowserOrigins (mirrors getPushCoordinator order).
            val journal = syncStoresKeyedJournalForTest(
                confirmed = { stored },
                journalVersionCoordinator = jv,
                pushRegistration = push,
            )
            val keeper = syncStoresJournalBrowserOriginsForTest(tempDir).also { origins = it }
            val kept = keeper.acquire(pairing)
            val originFile = File(tempDir, "journal_browser_origin.json")
            assertTrue(originFile.exists())
            // Listener is bound and accepting connections before invalidation.
            Socket("127.0.0.1", kept.record.port).use { }

            // Non-revocation origin invalidation clears origin/listener lazily without touching push or version.
            journal.noteOriginInvalidated()
            assertFalse(originFile.exists())
            // The listener's thread can still sit in accept() when close() returns, and the port lets
            // one more connection in until it wakes. That one is closed unanswered.
            val refusedBy = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (
                runCatching { Socket("127.0.0.1", kept.record.port).use { } }.isSuccess &&
                System.nanoTime() < refusedBy
            ) Thread.sleep(10)
            assertFailsWith<IOException> { Socket("127.0.0.1", kept.record.port).use { } }
            val reacquired = keeper.acquire(pairing)
            assertEquals("minted", reacquired.outcome)
            assertNotEquals(kept.record.token, reacquired.record.token)
            assertEquals(0, versionClears.get())
            assertEquals(0, pushUnregisters.get())
        } finally {
            origins?.clear()
            jv.close()
            push.close()
            resetSyncStoresForTest()
            tempDir.deleteRecursively()
        }
    }
}
