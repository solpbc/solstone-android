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
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class KeyedJournalTest {
    private val state = KeyedJournal.State()
    private fun live() = state.acquire(pairing, { false }) { KeyedJournal.Empty }
    private val pairing = PairingGeneration("journal", "device")

    private inner class Fake : PlHttpClient, JournalBrowserUpstream {
        var closes = 0
        var requests = 0
        override var isPoisoned = false
        var removed = false
        var beforeReply: () -> Unit = {}
        var destroy: () -> Unit = {}

        fun adopt(): KeyedJournal.Admission =
            assertIs<KeyedJournal.Admission>(state.adopt(pairing, "ca", this, this, { removed }, { false }))

        override fun requestStreaming(
            method: String, path: String, headers: List<Pair<String, String>>,
            bodySource: BrowserRequestBodySource?, responseSink: BrowserResponseSink,
        ) {
            responseSink.onStatusAndHeaders(200, "OK", emptyList())
            beforeReply()
            responseSink.onBodyChunk(byteArrayOf(1), 0, 1)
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
        transport.isPoisoned = true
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
}
