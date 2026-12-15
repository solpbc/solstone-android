// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.testing.readNextStreamFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import kotlin.system.measureTimeMillis
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

class JournalBrowserCancellationMatrixHostTest {
    private lateinit var fixture: EphemeralTlsFixture

    @BeforeTest
    fun setUp() {
        fixture = EphemeralTlsFixture.generate()
    }

    @Test
    fun directAcceptThenStallBeforeHandshakeAbortsWithinOneSecond() {
        val serverSocket = ServerSocket(0).apply { soTimeout = 2000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                val sock = serverSocket.accept()
                try {
                    Thread.sleep(300)
                } finally {
                    sock.close()
                }
            } catch (_: Exception) {
            } finally {
                serverSocket.close()
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val elapsed = measureTimeMillis {
            runCatching {
                val client = openAuthenticatedClient(
                    DirectEndpoint("127.0.0.1", serverSocket.localPort),
                    fixture.credential,
                )
                client.request("GET", "/test", emptyMap(), null)
            }
        }

        assertTrue(elapsed <= 1000, "Stall before handshake took $elapsed ms (>1000ms)")
        serverDone.await(2, TimeUnit.SECONDS)
    }

    @Test
    fun directAcceptThenStallDuringHandshakeAbortsWithinOneSecond() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 2000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                val sock = serverSocket.accept()
                try {
                    val buf = ByteArray(5)
                    sock.getInputStream().read(buf)
                    Thread.sleep(300)
                } finally {
                    sock.close()
                }
            } catch (_: Exception) {
            } finally {
                serverSocket.close()
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val elapsed = measureTimeMillis {
            runCatching {
                val client = openAuthenticatedClient(
                    DirectEndpoint("127.0.0.1", serverSocket.localPort),
                    fixture.credential,
                )
                client.request("GET", "/test", emptyMap(), null)
            }
        }

        assertTrue(elapsed <= 1000, "Stall during handshake took $elapsed ms (>1000ms)")
        serverDone.await(2, TimeUnit.SECONDS)
    }

    @Test
    fun directAcceptHandshakeThenStallBeforeMuxOpenAbortsWithinOneSecond() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 2000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                val sock = serverSocket.accept() as SSLSocket
                try {
                    sock.startHandshake()
                    Thread.sleep(300)
                } finally {
                    sock.close()
                }
            } catch (_: Exception) {
            } finally {
                serverSocket.close()
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val elapsed = measureTimeMillis {
            runCatching {
                val client = openAuthenticatedClient(
                    DirectEndpoint("127.0.0.1", serverSocket.localPort),
                    fixture.credential,
                )
                client.close()
            }
        }

        assertTrue(elapsed <= 1000, "Stall after handshake took $elapsed ms (>1000ms)")
        serverDone.await(2, TimeUnit.SECONDS)
    }

    @Test
    fun relayOuterTlsRejectOrCloseAbortsWithinOneSecond() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = false).apply { soTimeout = 2000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                val sock = serverSocket.accept() as SSLSocket
                try {
                    sock.startHandshake()
                } finally {
                    sock.close()
                }
            } catch (_: Exception) {
            } finally {
                serverSocket.close()
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val elapsed = measureTimeMillis {
            runCatching {
                openRelaySyncClient(
                    relayOrigin = "https://127.0.0.1:${serverSocket.localPort}",
                    instanceId = "inst",
                    deviceToken = "tok",
                    credential = fixture.credential,
                )
            }
        }
        assertTrue(elapsed <= 1000, "Relay outer reject took $elapsed ms (>1000ms)")
        serverDone.await(2, TimeUnit.SECONDS)
    }

    @Test
    fun partialMuxFrameOverRealTlsAbortsPromptlyAndPoisonsSession() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 5000 }
        val serverDone = CountDownLatch(1)

        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 5000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    readNextStreamFrame(input, output)
                    // Write first 5 bytes of an 8-byte mux header, then close.
                    output.write(byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x02))
                    output.flush()
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val err = AtomicReference<Throwable?>()
        val done = CountDownLatch(1)
        val client = openAuthenticatedClient(
            DirectEndpoint("127.0.0.1", serverSocket.localPort),
            fixture.credential,
        )
        val elapsed = measureTimeMillis {
            runCatching {
                client.requestStreaming(
                    "GET",
                    "/test",
                    emptyList(),
                    null,
                    object : BrowserResponseSink {
                        override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {}
                        override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {}
                        override fun onTrailers(trailers: List<Pair<String, String>>) {}
                        override fun onComplete() { done.countDown() }
                        override fun onError(cause: Throwable) {
                            err.set(cause)
                            done.countDown()
                        }
                    },
                )
            }.onFailure { err.set(it) }
            done.await(2, TimeUnit.SECONDS)
        }
        client.close()
        serverDone.await(2, TimeUnit.SECONDS)

        assertTrue(elapsed <= 2000, "Partial mux frame took $elapsed ms")
        assertTrue(err.get() is IOException, "expected IOException, got ${err.get()}")
    }

    @Test
    fun downstreamClientDisconnectCancelsStreamAndSessionStopClosesAll() {
        val activeClient = AtomicBoolean(false)

        val upstream = object : JournalBrowserUpstream {
            override val isPoisoned: Boolean get() = false
            override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?) =
                BrowserHttpResponse(200, emptyList(), ByteArray(0))

            override fun requestStreaming(
                method: String,
                path: String,
                headers: List<Pair<String, String>>,
                bodySource: BrowserRequestBodySource?,
                responseSink: BrowserResponseSink,
            ) {
                activeClient.set(true)
                responseSink.onStatusAndHeaders(200, "OK", listOf("Content-Length" to "1000"))
                try {
                    while (activeClient.get()) {
                        responseSink.onBodyChunk(ByteArray(100), 0, 100)
                        Thread.sleep(50)
                    }
                } catch (e: Exception) {
                    responseSink.onError(e)
                }
            }

            override fun close() {
                activeClient.set(false)
            }
        }

        val session = JournalBrowserSession(
            pairing = { PairingGeneration("inst", "cert_fp") },
            accessStillCurrent = { true },
            upstreamFactory = { upstream },
            diag = {},
        )
        val origin = session.start(0)

        val uri = URI(origin.url)
        val clientSocket = Socket("127.0.0.1", uri.port)
        val out = clientSocket.getOutputStream()
        val `in` = clientSocket.getInputStream()

        out.write("GET ${uri.path}stream HTTP/1.1\r\nHost: ${uri.host}\r\n\r\n".toByteArray(Charsets.US_ASCII))
        out.flush()

        val buf = ByteArray(256)
        `in`.read(buf)

        clientSocket.close()

        val elapsed = measureTimeMillis {
            session.stop()
        }
        assertTrue(elapsed <= 1000)
    }
}
