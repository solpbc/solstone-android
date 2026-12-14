// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun fakeBody(len: Long): StreamingBody = object : StreamingBody {
    override val contentLength: Long = len
    override fun readChunk(target: ByteArray, offset: Int, length: Int): Int = -1
    override fun close() = Unit
}

class TransferActivityTrackerTest {
    @Test
    fun closeableForwardingReadOnlySilenceFailedStreamAndRollingDecay() {
        var nowMs = 10_000L
        val tracker = TransferActivityTracker(windowMs = 15_000L, clockMs = { nowMs })
        val changes = AtomicInteger(0)
        val reg = tracker.addOnChangeListener { changes.incrementAndGet() }

        val closed = AtomicBoolean(false)
        var nextStatus = 200
        val delegate = object : PlHttpClient, Closeable {
            override fun request(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: ByteArray?,
                maxResponseBytes: Int,
            ): HttpResponse = HttpResponse(200, emptyMap(), ByteArray(0))

            override fun requestStreaming(
                method: String,
                path: String,
                headers: Map<String, String>,
                body: StreamingBody,
                maxResponseBytes: Int,
            ): HttpResponse {
                assertEquals(1, tracker.inFlight())
                assertTrue(tracker.isActivelyTransferring(nowMs))
                return HttpResponse(nextStatus, emptyMap(), ByteArray(0))
            }

            override fun close() {
                closed.set(true)
            }
        }

        val tracked = TransferTrackingPlHttpClient(delegate, tracker)

        // Read-only GET must not activate tracker.
        tracked.request("GET", "/app/network/api/status", emptyMap(), null)
        assertFalse(tracker.isActivelyTransferring(nowMs))
        assertNull(tracker.nextDecayAtMs(nowMs))

        // Failed 500 streaming upload unwinds inFlight and records 0 bytes.
        nextStatus = 500
        val failed = tracked.requestStreaming(
            "POST",
            "/app/devices/ingest",
            emptyMap(),
            fakeBody(4_096L),
        )
        assertEquals(500, failed.status)
        assertEquals(0, tracker.inFlight())
        assertFalse(tracker.isActivelyTransferring(nowMs))
        assertEquals(0.0, tracker.recentBytesPerSecond(nowMs))

        // Successful 200 streaming upload activates tracker and decays at nowMs + 15_000.
        nextStatus = 200
        val ok = tracked.requestStreaming(
            "POST",
            "/app/devices/ingest",
            emptyMap(),
            fakeBody(3_000L),
        )
        assertEquals(200, ok.status)
        assertEquals(0, tracker.inFlight())
        assertTrue(tracker.isActivelyTransferring(nowMs))
        assertEquals(25_000L, tracker.nextDecayAtMs(nowMs))
        assertTrue(tracker.recentBytesPerSecond(nowMs) > 0.0)

        nowMs = 24_999L
        assertTrue(tracker.isActivelyTransferring(nowMs))
        nowMs = 25_000L
        assertFalse(tracker.isActivelyTransferring(nowMs))
        assertNull(tracker.nextDecayAtMs(nowMs))

        // Closeable forwards to underlying client.
        assertFalse(closed.get())
        tracked.close()
        assertTrue(closed.get())
        assertTrue(changes.get() > 0)
        reg.close()
    }
}
