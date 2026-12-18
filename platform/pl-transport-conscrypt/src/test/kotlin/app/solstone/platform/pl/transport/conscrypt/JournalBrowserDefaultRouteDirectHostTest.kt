// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.DirectDialObserver
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlStreamObserver
import app.solstone.core.pl.SESSION_UNUSABLE
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.testing.FLAG_CLOSE
import app.solstone.testing.FLAG_DATA
import app.solstone.testing.FLAG_OPEN
import app.solstone.testing.FLAG_PING
import app.solstone.testing.FLAG_PONG
import app.solstone.testing.FLAG_RESERVED
import app.solstone.testing.FLAG_RESET
import app.solstone.testing.FLAG_WINDOW
import app.solstone.testing.Frame
import app.solstone.testing.INITIAL_SEND_WINDOW
import app.solstone.testing.MAX_DATA_CHUNK_BYTES
import app.solstone.testing.decodeWindowCredit
import app.solstone.testing.encodeFrame
import app.solstone.testing.encodeWindowCredit
import app.solstone.testing.readNextStreamFrame
import app.solstone.testing.readRawMuxFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JournalBrowserDefaultRouteDirectHostTest {
    private lateinit var fixture: EphemeralTlsFixture

    @BeforeTest
    fun setUp() {
        fixture = EphemeralTlsFixture.generate()
    }

    private class RecordingStreamObserver : PlStreamObserver {
        val streamOpened = AtomicInteger(0)
        val streamClosed = AtomicInteger(0)
        val bytesReceived = AtomicLong(0)

        override fun onStreamOpened(streamId: Int) {
            streamOpened.incrementAndGet()
        }

        override fun onResponseDataConsumed(streamId: Int, deltaBytes: Int, cumulativeBytes: Int) {
            bytesReceived.addAndGet(deltaBytes.toLong())
        }

        override fun onStreamTerminated(streamId: Int, successful: Boolean) {
            streamClosed.incrementAndGet()
        }
    }

    private class RecordingDialObserver : DirectDialObserver {
        val dialedHosts = mutableListOf<String>()
        val dialedPorts = mutableListOf<Int>()

        override fun onDirectDialAttempt(host: String, port: Int) {
            dialedHosts.add(host)
            dialedPorts.add(port)
        }
    }

    private fun readStreamFrame(input: InputStream, output: OutputStream): Frame {
        return readNextStreamFrame(input, output) ?: throw EOFException("EOF while reading mux frame")
    }

    /** Read all frames belonging to one request stream until FLAG_CLOSE, answering stream-0 PING. */
    private fun readFullRequest(
        input: InputStream,
        output: OutputStream,
        expectedStreamId: Int? = null,
        early: ArrayDeque<Frame> = ArrayDeque(),
    ): Pair<Int, ByteArray> {
        val out = ByteArrayOutputStream()
        var sid = expectedStreamId ?: -1
        while (true) {
            val frame = early.removeFirstOrNull() ?: readStreamFrame(input, output)
            if (sid < 0) sid = frame.streamId
            assertEquals(sid, frame.streamId)
            if ((frame.flags and (FLAG_OPEN or FLAG_DATA)) != 0 && frame.payload.isNotEmpty()) {
                out.write(frame.payload)
            }
            if ((frame.flags and FLAG_CLOSE) != 0) {
                return sid to out.toByteArray()
            }
        }
    }

    @Test
    fun streamsOverOneHundredFourMegabytesWithoutHeapExhaustion() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15000 }
        val totalPayloadBytes = 105 * 1024 * 1024L // 105 MiB > 104 MiB
        val serverDone = CountDownLatch(1)
        val clientFinished = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 15000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())
                    val outLock = Any()

                    val reqFrame = readStreamFrame(input, output)
                    assertEquals(1, reqFrame.streamId)
                    assertTrue((reqFrame.flags and FLAG_OPEN) != 0)

                    val windowLock = Object()
                    var sendWindow = INITIAL_SEND_WINDOW.toLong()
                    var peerClosed = false

                    // Drain client WINDOW/PING/CLOSE frames concurrently and replenish sendWindow.
                    val drainThread = Thread {
                        try {
                            while (!sslSocket.isClosed) {
                                val f = readRawMuxFrame(input) ?: break
                                if (f.streamId == 0 && f.flags == FLAG_PING) {
                                    synchronized(outLock) {
                                        output.write(encodeFrame(0, FLAG_PONG, f.payload))
                                        output.flush()
                                    }
                                } else if (f.streamId == 1 && f.flags == FLAG_WINDOW) {
                                    val grant = decodeWindowCredit(f.payload)
                                    synchronized(windowLock) {
                                        sendWindow += grant
                                        windowLock.notifyAll()
                                    }
                                }
                            }
                        } catch (_: Exception) {
                        } finally {
                            synchronized(windowLock) {
                                peerClosed = true
                                windowLock.notifyAll()
                            }
                        }
                    }.apply { isDaemon = true; start() }

                    val headers = "HTTP/1.1 200 OK\r\nContent-Length: $totalPayloadBytes\r\nContent-Type: application/octet-stream\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                    synchronized(windowLock) { sendWindow -= headers.size.toLong() }
                    synchronized(outLock) {
                        output.write(encodeFrame(1, FLAG_DATA, headers))
                        output.flush()
                    }

                    val chunk = ByteArray(MAX_DATA_CHUNK_BYTES) { (it % 251).toByte() }
                    var sent = 0L
                    while (sent < totalPayloadBytes) {
                        val remaining = totalPayloadBytes - sent
                        val toSend = synchronized(windowLock) {
                            while (sendWindow <= 0L && !peerClosed) {
                                windowLock.wait(500)
                            }
                            if (peerClosed) 0 else minOf(chunk.size.toLong(), remaining, sendWindow).toInt().also {
                                sendWindow -= it.toLong()
                            }
                        }
                        if (toSend <= 0) break
                        val isLast = (sent + toSend) == totalPayloadBytes
                        val flags = if (isLast) (FLAG_DATA or FLAG_CLOSE) else FLAG_DATA
                        val payload = if (toSend == chunk.size) chunk else chunk.copyOf(toSend)
                        synchronized(outLock) {
                            output.write(encodeFrame(1, flags, payload))
                            if (isLast || sendWindow == 0L) output.flush()
                        }
                        sent += toSend
                    }
                    clientFinished.await(15, TimeUnit.SECONDS)
                    drainThread.interrupt()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val streamObs = RecordingStreamObserver()
        val dialObs = RecordingDialObserver()

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
            streamObserver = streamObs,
            directDialObserver = dialObs,
        )

        val receivedBytes = AtomicLong(0)
        val completeLatch = CountDownLatch(1)

        client.requestStreaming(
            method = "GET",
            path = "/large-journal",
            headers = listOf("Host" to "127.0.0.1"),
            bodySource = null,
            responseSink = object : BrowserResponseSink {
                override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                    assertEquals(200, status)
                }

                override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                    receivedBytes.addAndGet(length.toLong())
                }

                override fun onTrailers(trailers: List<Pair<String, String>>) {}
                override fun onComplete() { completeLatch.countDown() }
                override fun onError(cause: Throwable) { completeLatch.countDown() }
            },
        )

        clientFinished.countDown()
        assertTrue(completeLatch.await(15, TimeUnit.SECONDS), "Stream failed to complete within timeout")
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
        assertEquals(totalPayloadBytes, receivedBytes.get())
        assertEquals(1, dialObs.dialedHosts.size)
        assertEquals("127.0.0.1", dialObs.dialedHosts[0])
        assertTrue(streamObs.bytesReceived.get() > 0)

        client.close()
    }

    @Test
    fun streamsChunkedResponseWithDigestTrailerAndFiltersDeclaredTrailers() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 10000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val (sid, _) = readFullRequest(input, output, expectedStreamId = 1)
                    val headers = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nTrailer: Digest, X-Allowed\r\n\r\n"
                        .toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid, FLAG_DATA, headers))
                    output.write(encodeFrame(sid, FLAG_DATA, "5\r\nhello\r\n".toByteArray(Charsets.US_ASCII)))
                    output.write(encodeFrame(sid, FLAG_DATA, "6\r\n world\r\n".toByteArray(Charsets.US_ASCII)))
                    val trailers = "0\r\nDigest: SHA-256=4re8vU8y\r\nX-Allowed: yes\r\nX-Unallowed: evil\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid, FLAG_DATA or FLAG_CLOSE, trailers))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val bodyAcc = ByteArrayOutputStream()
        val receivedTrailers = mutableListOf<Pair<String, String>>()
        val done = CountDownLatch(1)

        client.requestStreaming(
            method = "GET",
            path = "/chunked",
            headers = emptyList(),
            bodySource = null,
            responseSink = object : BrowserResponseSink {
                override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                    assertEquals(200, status)
                }

                override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                    bodyAcc.write(chunk, offset, length)
                }

                override fun onTrailers(trailers: List<Pair<String, String>>) {
                    receivedTrailers.addAll(trailers)
                }

                override fun onComplete() { done.countDown() }
                override fun onError(cause: Throwable) { done.countDown() }
            },
        )

        assertTrue(done.await(5, TimeUnit.SECONDS))
        serverDone.await(5, TimeUnit.SECONDS)
        assertEquals("hello world", bodyAcc.toString(Charsets.US_ASCII.name()))
        assertTrue(receivedTrailers.any { it.first.equals("Digest", ignoreCase = true) })
        assertTrue(receivedTrailers.any { it.first.equals("X-Allowed", ignoreCase = true) })
        assertFalse(receivedTrailers.any { it.first.equals("X-Unallowed", ignoreCase = true) })

        client.close()
    }

    @Test
    fun earlyInterim103HintsFollowedBy200Ok() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 10000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val (sid, _) = readFullRequest(input, output, expectedStreamId = 1)
                    val hints = "HTTP/1.1 103 Early Hints\r\nLink: </style.css>; rel=preload\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid, FLAG_DATA, hints))
                    output.flush()

                    Thread.sleep(20)

                    val ok = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid, FLAG_DATA or FLAG_CLOSE, ok))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val statuses = mutableListOf<Int>()
        val done = CountDownLatch(1)

        client.requestStreaming(
            method = "GET",
            path = "/hints",
            headers = emptyList(),
            bodySource = null,
            responseSink = object : BrowserResponseSink {
                override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                    statuses.add(status)
                }

                override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {}
                override fun onTrailers(trailers: List<Pair<String, String>>) {}
                override fun onComplete() { done.countDown() }
                override fun onError(cause: Throwable) { done.countDown() }
            },
        )

        assertTrue(done.await(5, TimeUnit.SECONDS))
        serverDone.await(5, TimeUnit.SECONDS)
        assertEquals(listOf(103, 200), statuses)

        client.close()
    }

    @Test
    fun headAndSpecialStatusMatrixBehaviors() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 10000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val (sid1, _) = readFullRequest(input, output, expectedStreamId = 1)
                    output.write(encodeFrame(sid1, FLAG_DATA or FLAG_CLOSE, "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n".toByteArray(Charsets.US_ASCII)))
                    output.flush()

                    val (sid3, _) = readFullRequest(input, output, expectedStreamId = 3)
                    output.write(encodeFrame(sid3, FLAG_DATA or FLAG_CLOSE, "HTTP/1.1 304 Not Modified\r\nContent-Length: 50\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray(Charsets.US_ASCII)))
                    output.flush()

                    val (sid5, _) = readFullRequest(input, output, expectedStreamId = 5)
                    output.write(encodeFrame(sid5, FLAG_DATA or FLAG_CLOSE, "HTTP/1.1 205 Reset Content\r\n\r\n".toByteArray(Charsets.US_ASCII)))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        // HEAD test
        val headDone = CountDownLatch(1)
        var headStatus = 0
        var headCl: String? = null
        var headBytes = 0
        client.requestStreaming("HEAD", "/item", emptyList(), null, object : BrowserResponseSink {
            override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                headStatus = status
                headCl = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }?.second
            }
            override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) { headBytes += length }
            override fun onTrailers(trailers: List<Pair<String, String>>) {}
            override fun onComplete() { headDone.countDown() }
            override fun onError(cause: Throwable) { headDone.countDown() }
        })
        assertTrue(headDone.await(5, TimeUnit.SECONDS))
        assertEquals(200, headStatus)
        assertEquals("100", headCl)
        assertEquals(0, headBytes)

        // 304 test
        val notModifiedDone = CountDownLatch(1)
        var notModHeaders: List<Pair<String, String>> = emptyList()
        client.requestStreaming("GET", "/item304", emptyList(), null, object : BrowserResponseSink {
            override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                notModHeaders = headers
            }
            override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {}
            override fun onTrailers(trailers: List<Pair<String, String>>) {}
            override fun onComplete() { notModifiedDone.countDown() }
            override fun onError(cause: Throwable) { notModifiedDone.countDown() }
        })
        assertTrue(notModifiedDone.await(5, TimeUnit.SECONDS))
        assertTrue(notModHeaders.any { it.first.equals("Content-Length", ignoreCase = true) })
        assertFalse(notModHeaders.any { it.first.equals("Transfer-Encoding", ignoreCase = true) })

        // 205 test
        val resetDone = CountDownLatch(1)
        var resetCl: String? = null
        client.requestStreaming("GET", "/item205", emptyList(), null, object : BrowserResponseSink {
            override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                resetCl = headers.firstOrNull { it.first.equals("Content-Length", ignoreCase = true) }?.second
            }
            override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {}
            override fun onTrailers(trailers: List<Pair<String, String>>) {}
            override fun onComplete() { resetDone.countDown() }
            override fun onError(cause: Throwable) { resetDone.countDown() }
        })
        assertTrue(resetDone.await(5, TimeUnit.SECONDS))
        assertEquals("0", resetCl)

        client.close()
        assertTrue(serverDone.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun range206And200Responses() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 10000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 10000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val (sid1, _) = readFullRequest(input, output, expectedStreamId = 1)
                    val res206 = "HTTP/1.1 206 Partial Content\r\nContent-Range: bytes 0-4/10\r\nContent-Length: 5\r\n\r\nPART1".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid1, FLAG_DATA or FLAG_CLOSE, res206))
                    output.flush()

                    val (sid3, _) = readFullRequest(input, output, expectedStreamId = 3)
                    val res200 = "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nFULL".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid3, FLAG_DATA or FLAG_CLOSE, res200))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val res1 = client.request("GET", "/media", mapOf("Range" to "bytes=0-4"), null)
        assertEquals(206, res1.status)
        assertEquals("PART1", res1.bodyText())

        val res2 = client.request("GET", "/media", mapOf("Range" to "bytes=0-"), null)
        assertEquals(200, res2.status)
        assertEquals("FULL", res2.bodyText())

        client.close()
        serverDone.await(5, TimeUnit.SECONDS)
    }

    @Test
    fun streamingThreeMegabyteUploadWithCreditStallAndVerification() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15000 }
        val serverDone = CountDownLatch(1)
        val peerError = AtomicReference<Throwable?>(null)
        val totalBytes = 3 * 1024 * 1024L

        val bodyData = ByteArray(totalBytes.toInt()) { (it % 251).toByte() }
        val sourceReadCount = AtomicLong(0)
        val bodyCloseCount = AtomicInteger(0)

        val body = object : StreamingBody {
            override val contentLength: Long = totalBytes
            private var sourceOffset = 0
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                if (sourceOffset >= bodyData.size) return -1
                val toRead = minOf(length, bodyData.size - sourceOffset)
                System.arraycopy(bodyData, sourceOffset, target, offset, toRead)
                sourceOffset += toRead
                sourceReadCount.addAndGet(toRead.toLong())
                return toRead
            }
            override fun close() {
                bodyCloseCount.incrementAndGet()
            }
        }

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 15000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val openFrame = readStreamFrame(input, output)
                    assertEquals(1, openFrame.streamId)
                    assertTrue((openFrame.flags and FLAG_OPEN) != 0)
                    val openPayload = openFrame.payload.toString(Charsets.US_ASCII)
                    assertEquals(1, openPayload.split("\r\n").count { it.startsWith("Content-Length:", ignoreCase = true) })
                    assertTrue(openPayload.contains("Content-Length: 3145728\r\n", ignoreCase = true))
                    assertFalse(openPayload.contains("Transfer-Encoding", ignoreCase = true))
                    assertTrue(openPayload.contains("accept: application/json", ignoreCase = true))

                    val receivedBytes = ByteArrayOutputStream()
                    val headerMarker = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    val headSplit = app.solstone.testing.indexOf(openFrame.payload, headerMarker)
                    if (headSplit >= 0 && headSplit + 4 < openFrame.payload.size) {
                        receivedBytes.write(openFrame.payload, headSplit + 4, openFrame.payload.size - (headSplit + 4))
                    }
                    var frameCount = 0
                    while (receivedBytes.size() + (headSplit + 4) < INITIAL_SEND_WINDOW) {
                        val frame = readStreamFrame(input, output)
                        assertEquals(1, frame.streamId)
                        receivedBytes.write(frame.payload)
                        frameCount++
                    }
                    assertTrue(frameCount > 1, "Expected body to arrive in multiple frames")

                    sslSocket.soTimeout = 300
                    var extraFrame: Frame? = null
                    try {
                        extraFrame = readStreamFrame(input, output)
                    } catch (_: java.net.SocketTimeoutException) {
                    }
                    sslSocket.soTimeout = 15000
                    assertEquals(null, extraFrame, "Expected stall, but received unexpected frame")
                    val bytesReadBeforeCredit = sourceReadCount.get()
                    assertTrue(
                        bytesReadBeforeCredit < totalBytes / 2,
                        "Source read count $bytesReadBeforeCredit should remain bounded before credit grant",
                    )

                    val creditNeeded = (totalBytes - receivedBytes.size() + 65536).toInt()
                    output.write(encodeFrame(1, FLAG_WINDOW, encodeWindowCredit(creditNeeded)))
                    output.flush()

                    var closeSeen = false
                    while (!closeSeen) {
                        val frame = readStreamFrame(input, output)
                        assertEquals(1, frame.streamId)
                        if ((frame.flags and FLAG_DATA) != 0) {
                            receivedBytes.write(frame.payload)
                        }
                        if ((frame.flags and FLAG_CLOSE) != 0) {
                            closeSeen = true
                        }
                    }

                    assertEquals(totalBytes.toInt(), receivedBytes.size())
                    assertTrue(bodyData.contentEquals(receivedBytes.toByteArray()))

                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(1, FLAG_DATA or FLAG_CLOSE, resp))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val resp = client.requestStreaming(
            method = "POST",
            path = "/upload-3mb",
            headers = emptyMap(),
            body = body,
        )

        assertEquals(200, resp.status)
        assertEquals("OK", resp.bodyText())
        assertEquals(1, bodyCloseCount.get())

        client.close()
        assertTrue(serverDone.await(15, TimeUnit.SECONDS))
        peerError.get()?.let { throw it }
    }

    @Test
    fun early413WhileParkedOnCreditDoesNotPoisonAndFollowupSucceeds() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15000 }
        val serverDone = CountDownLatch(1)
        val peerError = AtomicReference<Throwable?>(null)
        val totalBytes = 3 * 1024 * 1024L

        val sourceBytesRead = AtomicLong(0)
        val bodyCloseCount = AtomicInteger(0)
        val body = object : StreamingBody {
            override val contentLength: Long = totalBytes
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                sourceBytesRead.addAndGet(length.toLong())
                return length
            }
            override fun close() {
                bodyCloseCount.incrementAndGet()
            }
        }

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 15000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val openFrame = readStreamFrame(input, output)
                    assertEquals(1, openFrame.streamId)
                    var bytesReceived = openFrame.payload.size
                    while (bytesReceived < INITIAL_SEND_WINDOW) {
                        val frame = readStreamFrame(input, output)
                        bytesReceived += frame.payload.size
                    }

                    val resp413 = "HTTP/1.1 413 Payload Too Large\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(1, FLAG_DATA or FLAG_CLOSE, resp413))
                    output.flush()

                    // Drain until RESET(0x05) on stream 1.
                    while (true) {
                        val f = readStreamFrame(input, output)
                        assertEquals(1, f.streamId)
                        if (f.flags == FLAG_RESET) {
                            assertEquals(byteArrayOf(0x05).toList(), f.payload.toList())
                            break
                        }
                    }

                    val (sid3, _) = readFullRequest(input, output, expectedStreamId = 3)
                    val resp200 = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid3, FLAG_DATA or FLAG_CLOSE, resp200))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val resp = client.requestStreaming(
            method = "POST",
            path = "/early-413",
            headers = emptyMap(),
            body = body,
        )

        assertEquals(413, resp.status)
        val bytesAtReturn = sourceBytesRead.get()
        Thread.sleep(50)
        assertEquals(bytesAtReturn, sourceBytesRead.get(), "Source was read after return")
        assertEquals(1, bodyCloseCount.get())
        assertFalse(client.isPoisoned)

        val followupResp = client.request("GET", "/after-413", emptyMap(), null)
        assertEquals(200, followupResp.status)
        assertEquals("OK", followupResp.bodyText())

        client.close()
        assertTrue(serverDone.await(15, TimeUnit.SECONDS))
        peerError.get()?.let { throw it }
    }

    @Test
    fun badSourcesMatrixWithWindowResetNotPoisonedAndFollowupSucceeds() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15000 }
        val serverDone = CountDownLatch(1)
        val peerError = AtomicReference<Throwable?>(null)
        val resets = Semaphore(0)
        val declaredLength = INITIAL_SEND_WINDOW + 2 * 1024 * 1024L

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 15000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    var streamId = 1
                    for (faultIndex in 1..3) {
                        val openFrame = readStreamFrame(input, output)
                        assertEquals(streamId, openFrame.streamId)
                        var bytesReceived = openFrame.payload.size.toLong()
                        while (bytesReceived < INITIAL_SEND_WINDOW) {
                            val frame = readStreamFrame(input, output)
                            bytesReceived += frame.payload.size
                        }

                        output.write(encodeFrame(streamId, FLAG_WINDOW, encodeWindowCredit(2 * 1024 * 1024)))
                        output.flush()

                        var closeSeen = false
                        // Streams are independent: the next request can open before this one's RESET is written.
                        val early = ArrayDeque<Frame>()
                        while (true) {
                            val frame = readStreamFrame(input, output)
                            if (frame.streamId == streamId + 2) {
                                early.add(frame)
                                continue
                            }
                            assertEquals(streamId, frame.streamId)
                            if ((frame.flags and FLAG_CLOSE) != 0) closeSeen = true
                            if (frame.flags == FLAG_RESET) {
                                assertEquals(byteArrayOf(0x05).toList(), frame.payload.toList())
                                break
                            }
                        }
                        assertFalse(closeSeen, "Peer should never see CLOSE on bad source (fault $faultIndex)")
                        resets.release()

                        streamId += 2
                        val (followSid, _) = readFullRequest(input, output, expectedStreamId = streamId, early = early)
                        assertTrue(early.isEmpty(), "Frames after CLOSE on stream $followSid")
                        val ok = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII)
                        output.write(encodeFrame(followSid, FLAG_DATA or FLAG_CLOSE, ok))
                        output.flush()
                        streamId += 2
                    }
                    Thread.sleep(50)
                }
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val executor = Executors.newSingleThreadExecutor()
        // Session pings keep the peer's read alive, so a RESET that never comes has to be bounded here.
        fun awaitReset() {
            if (resets.tryAcquire(15, TimeUnit.SECONDS)) return
            throw peerError.get() ?: AssertionError("No RESET for the cancelled stream within 15 seconds")
        }
        fun followUp(path: String) = executor.submit<HttpResponse> { client.request("GET", path, emptyMap(), null) }
        try {
            // Fault 1: short by 1 byte
            val shortBodyClose = AtomicInteger(0)
            val shortBody = object : StreamingBody {
                override val contentLength: Long = declaredLength
                var produced = 0L
                override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                    val remaining = (declaredLength - 1) - produced
                    if (remaining <= 0) return -1
                    val toRead = minOf(length.toLong(), remaining).toInt()
                    produced += toRead
                    return toRead
                }
                override fun close() { shortBodyClose.incrementAndGet() }
            }
            val future1 = executor.submit<HttpResponse> {
                client.requestStreaming("POST", "/bad1", emptyMap(), shortBody)
            }
            try {
                val err = assertFailsWith<ExecutionException> { future1.get(5, TimeUnit.SECONDS) }
                assertTrue(err.cause is IOException)
            } catch (e: TimeoutException) {
                client.close()
                throw e
            }
            assertEquals(1, shortBodyClose.get())
            assertFalse(client.isPoisoned)
            // After faults 1 and 3 the RESET must come on its own; after fault 2 the next request races it.
            awaitReset()
            assertEquals(200, followUp("/ok1").get(15, TimeUnit.SECONDS).status)

            // Fault 2: long by 1 byte
            val longBodyClose = AtomicInteger(0)
            val longBody = object : StreamingBody {
                override val contentLength: Long = declaredLength
                var produced = 0L
                override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                    val remaining = declaredLength - produced
                    if (remaining > 0) {
                        val toRead = minOf(length.toLong(), remaining).toInt()
                        produced += toRead
                        return toRead
                    }
                    return 1
                }
                override fun close() { longBodyClose.incrementAndGet() }
            }
            val future2 = executor.submit<HttpResponse> {
                client.requestStreaming("POST", "/bad2", emptyMap(), longBody)
            }
            try {
                val err = assertFailsWith<ExecutionException> { future2.get(5, TimeUnit.SECONDS) }
                assertTrue(err.cause is IOException)
            } catch (e: TimeoutException) {
                client.close()
                throw e
            }
            assertEquals(1, longBodyClose.get())
            assertFalse(client.isPoisoned)
            val ok2 = followUp("/ok2")
            awaitReset()
            assertEquals(200, ok2.get(15, TimeUnit.SECONDS).status)

            // Fault 3: throws after grant
            val throwingBodyClose = AtomicInteger(0)
            val throwingBody = object : StreamingBody {
                override val contentLength: Long = declaredLength
                var produced = 0L
                override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                    if (produced >= INITIAL_SEND_WINDOW + 1536 * 1024L) {
                        throw IOException("source exploded after grant")
                    }
                    val toRead = minOf(length.toLong(), (INITIAL_SEND_WINDOW + 1536 * 1024L) - produced).toInt()
                    produced += toRead
                    return toRead
                }
                override fun close() { throwingBodyClose.incrementAndGet() }
            }
            val future3 = executor.submit<HttpResponse> {
                client.requestStreaming("POST", "/bad3", emptyMap(), throwingBody)
            }
            try {
                val err = assertFailsWith<ExecutionException> { future3.get(5, TimeUnit.SECONDS) }
                assertTrue(err.cause is IOException)
            } catch (e: TimeoutException) {
                client.close()
                throw e
            }
            assertEquals(1, throwingBodyClose.get())
            assertFalse(client.isPoisoned)
            awaitReset()
            assertEquals(200, followUp("/ok3").get(15, TimeUnit.SECONDS).status)
        } finally {
            client.close()
            executor.shutdownNow()
        }

        client.close()
        assertTrue(serverDone.await(15, TimeUnit.SECONDS))
        peerError.get()?.let { throw it }
    }

    @Test
    fun webViewPostThroughJournalBrowserSessionToConscryptClient() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15000 }
        val serverDone = CountDownLatch(1)
        val peerError = AtomicReference<Throwable?>(null)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 15000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    val (sid, reqBytes) = readFullRequest(input, output, expectedStreamId = 1)
                    val fullReq = reqBytes.toString(Charsets.US_ASCII)
                    assertTrue(fullReq.contains("Content-Length: 5\r\n", ignoreCase = true))
                    assertFalse(fullReq.contains("Transfer-Encoding", ignoreCase = true))
                    assertTrue(fullReq.endsWith("\r\n\r\nhello"))

                    val resp = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid, FLAG_DATA or FLAG_CLOSE, resp))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val session = JournalBrowserSession(
            pairing = { PairingGeneration("inst1", "sha256:client") },
            accessStillCurrent = { true },
            upstreamFactory = {
                object : JournalBrowserUpstream {
                    override val isPoisoned: Boolean get() = client.isPoisoned
                    override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?): BrowserHttpResponse = error("Not used")
                    override fun requestStreaming(
                        method: String,
                        path: String,
                        headers: List<Pair<String, String>>,
                        bodySource: BrowserRequestBodySource?,
                        responseSink: BrowserResponseSink,
                    ) {
                        client.requestStreaming(method, path, headers, bodySource, responseSink)
                    }
                    override fun close() { client.close() }
                }
            },
            diag = {},
        )
        val origin = session.start()
        val uri = URI(origin.url)

        val socket = Socket("127.0.0.1", uri.port)
        val out = socket.getOutputStream()
        val `in` = socket.getInputStream()
        out.write("POST /post HTTP/1.1\r\nHost: ${uri.host}:${uri.port}\r\nContent-Length: 5\r\n\r\nhello".toByteArray(Charsets.US_ASCII))
        out.flush()

        val respText = String(`in`.readBytes(), Charsets.US_ASCII)
        assertTrue(respText.contains("200 OK"))
        assertTrue(respText.contains("OK"))
        socket.close()
        session.stop()

        client.close()
        assertTrue(serverDone.await(15, TimeUnit.SECONDS))
        peerError.get()?.let { throw it }
    }

    @Test
    fun callerSetAcceptPreservedPoisonedClientAndIntMaxPlusOneStreaming() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 15000 }
        val serverDone = CountDownLatch(1)
        val peerError = AtomicReference<Throwable?>(null)
        val resetSeen = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sslSocket ->
                    sslSocket.soTimeout = 15000
                    sslSocket.startHandshake()
                    val input = BufferedInputStream(sslSocket.getInputStream())
                    val output = BufferedOutputStream(sslSocket.getOutputStream())

                    // 1. Caller-set Accept on stream 1
                    val (sid1, req1) = readFullRequest(input, output, expectedStreamId = 1)
                    val req1Str = req1.toString(Charsets.US_ASCII)
                    assertTrue(req1Str.contains("Accept: text/plain", ignoreCase = true))
                    assertFalse(req1Str.contains("application/json"))
                    val resp200 = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".toByteArray(Charsets.US_ASCII)
                    output.write(encodeFrame(sid1, FLAG_DATA or FLAG_CLOSE, resp200))
                    output.flush()

                    // 2. contentLength = Int.MAX_VALUE + 1 on stream 3
                    val open3 = readStreamFrame(input, output)
                    assertEquals(3, open3.streamId)
                    val open3Payload = open3.payload.toString(Charsets.US_ASCII)
                    assertTrue(open3Payload.contains("Content-Length: 2147483648\r\n", ignoreCase = true))
                    val reset3 = readStreamFrame(input, output)
                    assertEquals(3, reset3.streamId)
                    assertEquals(FLAG_RESET, reset3.flags)
                    assertEquals(byteArrayOf(0x05).toList(), reset3.payload.toList())
                    resetSeen.countDown()

                    // 3. Poison the session: on stream 5, send FLAG_RESERVED
                    val (sid5, _) = readFullRequest(input, output, expectedStreamId = 5)
                    output.write(encodeFrame(sid5, FLAG_RESERVED or FLAG_DATA, ByteArray(16)))
                    output.flush()
                    Thread.sleep(50)
                }
            } catch (t: Throwable) {
                peerError.set(t)
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )

        val customBody = object : StreamingBody {
            override val contentLength: Long = 2L
            private var read = false
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                if (read) return -1
                target[offset] = 'o'.code.toByte()
                target[offset + 1] = 'k'.code.toByte()
                read = true
                return 2
            }
            override fun close() {}
        }
        val customResp = client.requestStreaming(
            method = "POST",
            path = "/accept",
            headers = mapOf("Accept" to "text/plain"),
            body = customBody,
        )
        assertEquals(200, customResp.status)

        val bigBodyReadCalled = AtomicBoolean(false)
        val bigBodyCloseCount = AtomicInteger(0)
        val bigBody = object : StreamingBody {
            override val contentLength: Long = Int.MAX_VALUE.toLong() + 1L
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                bigBodyReadCalled.set(true)
                return -1
            }
            override fun close() { bigBodyCloseCount.incrementAndGet() }
        }
        assertFailsWith<IOException> {
            client.requestStreaming("POST", "/big", emptyMap(), bigBody)
        }
        assertTrue(bigBodyReadCalled.get())
        assertEquals(1, bigBodyCloseCount.get())
        assertFalse(client.isPoisoned)

        // The next request could otherwise open before stream 3's RESET is written.
        if (!resetSeen.await(15, TimeUnit.SECONDS)) {
            val error = peerError.get() ?: AssertionError("No RESET for the cancelled stream within 15 seconds")
            client.close()
            throw error
        }
        assertFailsWith<IOException> {
            client.request("GET", "/trigger-poison", emptyMap(), null)
        }
        assertTrue(client.isPoisoned)

        val poisonedBodyReadCalled = AtomicBoolean(false)
        val poisonedBodyCloseCount = AtomicInteger(0)
        val poisonedBody = object : StreamingBody {
            override val contentLength: Long = 10L
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                poisonedBodyReadCalled.set(true)
                return -1
            }
            override fun close() { poisonedBodyCloseCount.incrementAndGet() }
        }
        val err = assertFailsWith<IOException> {
            client.requestStreaming("POST", "/after-poison", emptyMap(), poisonedBody)
        }
        assertTrue(err.message?.contains(SESSION_UNUSABLE) == true, "Expected message to contain '$SESSION_UNUSABLE'")
        assertFalse(poisonedBodyReadCalled.get())
        assertEquals(1, poisonedBodyCloseCount.get())

        client.close()
        assertTrue(serverDone.await(15, TimeUnit.SECONDS))
        peerError.get()?.let { throw it }
    }
}
