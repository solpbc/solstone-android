// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.ByteDuplex
import app.solstone.core.pl.MuxSession
import app.solstone.core.pl.VerdictWindowDuplex
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okio.ByteString

class DuplexLivenessHostTest {
    private class StubBinaryWebSocket : BinaryWebSocket {
        override fun send(bytes: ByteString): Boolean = true
        override fun close(code: Int, reason: String?) {}
    }

    @Test
    fun okHttpWebSocketDuplexFailureAndCloseFlipMuxSessionIsPoisoned() {
        val failed = OkHttpWebSocketDuplex(StubBinaryWebSocket())
        val failedMux = MuxSession(failed)
        assertFalse(failed.isClosedOrFailed)
        assertFalse(failedMux.isPoisoned)
        failed.fail(IOException("ping timeout"))
        assertTrue(failed.isClosedOrFailed)
        assertTrue(failedMux.isPoisoned)

        val closedClean = OkHttpWebSocketDuplex(StubBinaryWebSocket())
        val closedCleanMux = MuxSession(closedClean)
        assertFalse(closedCleanMux.isPoisoned)
        closedClean.closeFromWebSocket(1000, "normal closure")
        assertTrue(closedClean.isClosedOrFailed)
        assertTrue(closedCleanMux.isPoisoned)

        val closedError = OkHttpWebSocketDuplex(StubBinaryWebSocket())
        val closedErrorMux = MuxSession(closedError)
        closedError.closeFromWebSocket(1006, "abnormal")
        assertTrue(closedError.isClosedOrFailed)
        assertTrue(closedErrorMux.isPoisoned)

        val localClose = OkHttpWebSocketDuplex(StubBinaryWebSocket())
        val localCloseMux = MuxSession(localClose)
        localClose.close()
        assertTrue(localClose.isClosedOrFailed)
        assertTrue(localCloseMux.isPoisoned)
    }

    @Test
    fun socketByteDuplexLocalCloseFlipsMuxSessionIsPoisoned() {
        val fixture = EphemeralTlsFixture.generate()
        fixture.createServerSslServerSocket(port = 0, needClientAuth = false).use { server ->
            val acceptThread = thread(start = true) {
                runCatching {
                    (server.accept() as SSLSocket).use { peer ->
                        peer.startHandshake()
                        peer.inputStream.read()
                    }
                }
            }
            val clientCtx = fixture.createServerSslContext(needClientAuth = true)
            val clientSocket = clientCtx.socketFactory.createSocket(
                InetAddress.getLoopbackAddress(),
                server.localPort,
            ) as SSLSocket
            clientSocket.enabledProtocols = arrayOf("TLSv1.3")
            clientSocket.startHandshake()

            val duplex = SocketByteDuplex(clientSocket)
            val wrapped = VerdictWindowDuplex(duplex, listener = null)
            val mux = MuxSession(wrapped)
            assertFalse(duplex.isClosedOrFailed)
            assertFalse(wrapped.isClosedOrFailed)
            assertFalse(mux.isPoisoned)

            clientSocket.close()
            assertTrue(duplex.isClosedOrFailed)
            assertTrue(wrapped.isClosedOrFailed)
            assertTrue(mux.isPoisoned)
            acceptThread.join(2000)
        }
    }

    @Test
    fun tlsEngineDuplexCloseAndRawFailureFlipMuxSessionIsPoisoned() {
        val fixture = EphemeralTlsFixture.generate()
        val serverCtx = fixture.createServerSslContext(needClientAuth = false)
        val clientCtx = fixture.createServerSslContext(needClientAuth = true)

        // Pair 1: local close() on TlsEngineDuplex flips isClosedOrFailed and MuxSession.isPoisoned.
        val c2sIn = PipedInputStream(64 * 1024)
        val c2sOut = PipedOutputStream(c2sIn)
        val s2cIn = PipedInputStream(64 * 1024)
        val s2cOut = PipedOutputStream(s2cIn)
        val rawFailed = java.util.concurrent.atomic.AtomicBoolean(false)
        val clientRaw = object : ByteDuplex {
            override val input = s2cIn
            override val output = c2sOut
            override val isClosedOrFailed: Boolean get() = rawFailed.get()
            override fun close() {
                rawFailed.set(true)
                runCatching { c2sOut.close() }
                runCatching { s2cIn.close() }
            }
        }
        val serverRaw = object : ByteDuplex {
            override val input = c2sIn
            override val output = s2cOut
            override fun close() {
                runCatching { s2cOut.close() }
                runCatching { c2sIn.close() }
            }
        }

        val serverEngine = serverCtx.createSSLEngine().apply {
            useClientMode = false
            enabledProtocols = arrayOf("TLSv1.3")
        }
        val clientEngine = clientCtx.createSSLEngine("localhost", 7657).apply {
            useClientMode = true
            enabledProtocols = arrayOf("TLSv1.3")
        }

        var serverTls: TlsEngineDuplex? = null
        val serverThread = thread(start = true) {
            serverTls = TlsEngineDuplex(serverEngine, serverRaw)
        }
        val clientTls = TlsEngineDuplex(clientEngine, clientRaw)
        serverThread.join(5000)

        try {
            val mux = MuxSession(VerdictWindowDuplex(clientTls, listener = null))
            assertFalse(clientTls.isClosedOrFailed)
            assertFalse(mux.isPoisoned)

            // Propagating raw duplex failure (as when OkHttpWebSocketDuplex fails asynchronously).
            rawFailed.set(true)
            assertTrue(clientTls.isClosedOrFailed)
            assertTrue(mux.isPoisoned)

            // Clearing rawFailed and closing TlsEngineDuplex locally still keeps it poisoned.
            rawFailed.set(false)
            assertFalse(clientTls.isClosedOrFailed)
            clientTls.close()
            assertTrue(clientTls.isClosedOrFailed)
            assertTrue(mux.isPoisoned)
        } finally {
            runCatching { clientTls.close() }
            runCatching { serverTls?.close() }
        }
    }
}
