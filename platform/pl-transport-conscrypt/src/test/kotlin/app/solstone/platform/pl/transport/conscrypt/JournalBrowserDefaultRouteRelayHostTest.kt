// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.RelayDialObserver
import app.solstone.core.pl.handshakeFailureOf
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Outer relay trust boundary on the shared Rust transport (`webpki-roots` only, zero custom
 * outer-CA override). Full loopback outer-WSS + HTTP 101 + inner-mux relay streaming tests live
 * in `spl-rust` `cargo test` where test-only outer TLS configs exist without leaking into the
 * shipped mobile library.
 */
class JournalBrowserDefaultRouteRelayHostTest {
    private lateinit var fixture: EphemeralTlsFixture

    @BeforeTest
    fun setUp() {
        fixture = EphemeralTlsFixture.generate()
    }

    @Test
    fun relayClientRejectsSelfSignedOuterCertificateUnderWebpkiRootsAsUnreachable() {
        val serverSocket = fixture.createServerSslServerSocket(0, needClientAuth = false).apply { soTimeout = 5000 }
        val serverDone = CountDownLatch(1)
        val serverSawClient = CountDownLatch(1)
        Thread {
            try {
                (serverSocket.accept() as SSLSocket).use { sock ->
                    serverSawClient.countDown()
                    sock.soTimeout = 5000
                    runCatching { sock.startHandshake() }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { serverSocket.close() }
                serverDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val attempts = AtomicInteger(0)
        val failure = assertFailsWith<IOException> {
            openRelaySyncClient(
                relayOrigin = "https://127.0.0.1:${serverSocket.localPort}",
                instanceId = "inst-1",
                deviceToken = "tok-1",
                credential = fixture.credential,
                dialObserver = RelayDialObserver { attempt, _, _ -> attempts.set(attempt) },
            )
        }

        assertTrue(serverSawClient.await(3, TimeUnit.SECONDS))
        assertTrue(serverDone.await(3, TimeUnit.SECONDS))
        assertEquals(1, attempts.get())
        // Untrusted outer cert is never a journal verdict refusal.
        assertEquals(HandshakeFailure.UNREACHABLE, handshakeFailureOf(failure))
    }

    @Test
    fun relayClientRefusesNonHttpsOriginPreDial() {
        val attempts = AtomicInteger(0)
        assertFailsWith<IllegalStateException> {
            openRelaySyncClient(
                relayOrigin = "http://127.0.0.1:7657",
                instanceId = "inst-1",
                deviceToken = "tok-1",
                credential = fixture.credential,
                dialObserver = RelayDialObserver { attempt, _, _ -> attempts.set(attempt) },
            )
        }
        assertEquals(0, attempts.get())
    }
}
