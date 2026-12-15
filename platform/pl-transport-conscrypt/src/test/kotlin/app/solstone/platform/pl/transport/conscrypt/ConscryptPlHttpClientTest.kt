// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.PlStreamObserver
import app.solstone.testing.FLAG_CLOSE
import app.solstone.testing.FLAG_DATA
import app.solstone.testing.encodeFrame
import app.solstone.testing.readNextStreamFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConscryptPlHttpClientTest {
    private lateinit var fixture: EphemeralTlsFixture

    @BeforeTest
    fun setUp() {
        fixture = EphemeralTlsFixture.generate()
    }

    @Test
    fun returnsRedirectStatusWithoutFollowing() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10_000 }
        val serverDone = CountDownLatch(1)
        val serverThread = Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val req = readNextStreamFrame(input, output)!!
                    val rawResponse = ("HTTP/1.1 302 Found\r\n" +
                        "Location: /redirected\r\n" +
                        "Content-Length: 0\r\n\r\n").toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(req.streamId, FLAG_DATA or FLAG_CLOSE, rawResponse))
                    output.flush()
                    Thread.sleep(100)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        openAuthenticatedClient(DirectEndpoint("127.0.0.1", serverSocket.localPort), fixture.credential).use { client ->
            val response = client.request("GET", "/initial", emptyMap(), null)
            assertEquals(302, response.status)
            assertEquals("/redirected", response.headers["location"])
            assertEquals(0, response.body.size)
        }
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        serverThread.join(1000)
    }

    @Test
    fun closeClosesUnderlyingRustSessionAndMarksPoisoned() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10_000 }
        val serverDone = CountDownLatch(1)
        val peerSawEof = AtomicBoolean(false)
        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val req = readNextStreamFrame(input, output)!!
                    val rawResponse = ("HTTP/1.1 200 OK\r\n" +
                        "Content-Length: 2\r\n\r\nOK").toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(req.streamId, FLAG_DATA or FLAG_CLOSE, rawResponse))
                    output.flush()
                    while (input.read() >= 0) Unit
                    peerSawEof.set(true)
                }
            } catch (_: Exception) {
                peerSawEof.set(true)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(DirectEndpoint("127.0.0.1", serverSocket.localPort), fixture.credential)
        val response = client.request("GET", "/path", emptyMap(), null)
        assertEquals(200, response.status)
        assertEquals("OK", response.bodyText())
        assertFalse(client.isPoisoned)

        client.close()
        assertTrue(client.isPoisoned)
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertTrue(peerSawEof.get())
    }

    /**
     * Proves the G3 gate-driver contract on [ConscryptPlHttpClient.request]:
     * [PlStreamObserver.onResponseDataConsumed] fires incrementally mid-response (before the
     * remainder arrives), and cutting the carrier while blocked inside that callback fails the
     * request and emits [PlStreamObserver.onStreamTerminated] with `successful = false`.
     */
    @Test
    fun incrementalResponseObserverFiresMidDownloadAndCleansUpOnMidStreamCut() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10_000 }
        val totalSize = 128 * 1024
        val firstChunkSize = 32 * 1024
        val peerSocket = AtomicReference<SSLSocket?>(null)
        val firstChunkObserved = CountDownLatch(1)
        val cutApplied = CountDownLatch(1)
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    peerSocket.set(sock)
                    sock.soTimeout = 10_000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    val req = readNextStreamFrame(input, output)!!
                    val head = "HTTP/1.1 200 OK\r\nContent-Length: $totalSize\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(req.streamId, FLAG_DATA, head))
                    output.write(encodeFrame(req.streamId, FLAG_DATA, ByteArray(firstChunkSize) { 0x41 }))
                    output.flush()
                    assertTrue(firstChunkObserved.await(5, TimeUnit.SECONDS))
                    // Simulate mid-download network cut.
                    sock.setSoLinger(true, 0)
                    sock.close()
                    cutApplied.countDown()
                }
            } catch (_: Exception) {
                cutApplied.countDown()
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val opened = AtomicInteger(0)
        val terminated = AtomicInteger(0)
        val failedTerminations = AtomicInteger(0)
        val partialBytes = AtomicInteger(0)
        val observer = object : PlStreamObserver {
            override fun onStreamOpened(streamId: Int) {
                opened.incrementAndGet()
            }

            override fun onResponseDataConsumed(streamId: Int, deltaBytes: Int, cumulativeBytes: Int) {
                if (cumulativeBytes in 1 until totalSize && partialBytes.compareAndSet(0, cumulativeBytes)) {
                    firstChunkObserved.countDown()
                    cutApplied.await(5, TimeUnit.SECONDS)
                }
            }

            override fun onStreamTerminated(streamId: Int, successful: Boolean) {
                terminated.incrementAndGet()
                if (!successful) failedTerminations.incrementAndGet()
            }
        }

        openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
            streamObserver = observer,
        ).use { client ->
            assertFailsWith<IOException> {
                client.request("GET", "/segments/20261214", emptyMap(), null)
            }
        }

        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertTrue(partialBytes.get() in 1 until totalSize, "expected mid-response partial observation, got ${partialBytes.get()}")
        assertEquals(1, opened.get())
        assertEquals(1, terminated.get())
        assertEquals(1, failedTerminations.get())
    }
}
