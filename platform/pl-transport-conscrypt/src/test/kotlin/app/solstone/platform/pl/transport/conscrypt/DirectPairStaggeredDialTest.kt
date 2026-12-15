// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.LocalIPv4Interface
import app.solstone.testing.JournalLoopbackStandIn
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Staggered direct-pairing dial and cancellation behavior executed through shared Rust
 * `spl_pair_start` + `spl_pair_cancel` over JNI.
 */
class DirectPairStaggeredDialTest {
    @Test
    fun laterAnsweringCandidateWinsWhileEarlierSilentDialIsCancelledAndUnreported() {
        JournalLoopbackStandIn().use { standIn ->
            val port = standIn.port
            // Bind a silent TCP acceptor on 127.0.0.2 at the same port as standIn on 127.0.0.1.
            val silentServer = ServerSocket(port, 2, InetAddress.getByName("127.0.0.2"))
            val silentAccepted = CountDownLatch(1)
            val silentPeer = AtomicReference<Socket?>(null)
            val acceptor = Thread {
                runCatching {
                    val peer = silentServer.accept()
                    silentPeer.set(peer)
                    silentAccepted.countDown()
                    Thread.sleep(5_000L)
                }
            }.apply { isDaemon = true; start() }

            try {
                val link = directPairLinkForTest(
                    port = port,
                    caDer = standIn.caCert.encoded,
                    ips = listOf(byteArrayOf(127, 0, 0, 2), byteArrayOf(127, 0, 0, 1)),
                )
                val idStore = InMemoryIdentityStore()
                val credStore = InMemoryCredentialStore()
                val epStore = InMemoryEndpointStore()
                val publisher = FakePairingPublisher(idStore, credStore, epStore)
                val outcomes = Collections.synchronizedList(mutableListOf<Pair<DirectEndpoint, DialOutcome>>())
                val startNanos = System.nanoTime()

                val result = pairAndProbeInternal(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = credStore,
                    identityStore = idStore,
                    endpointStore = epStore,
                    localInterfaces = listOf(LocalIPv4Interface("127.0.0.2", 32)),
                    statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
                    publisher = publisher,
                    onDialOutcome = { ep, o -> outcomes += ep to o },
                    confirmation = FakeJournalConfirmationStore(),
                    directDialStaggerMs = 150L,
                )
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

                assertTrue(silentAccepted.await(2, TimeUnit.SECONDS), "first silent candidate should have been dialed")
                assertEquals("127.0.0.1", result.endpoint.host)
                assertEquals(port, result.endpoint.port)
                assertEquals(200, result.pairStatus)
                assertTrue(elapsedMs < 2_500L, "expected stagger win on candidate 2, took ${elapsedMs}ms")
                // Cancelled silent candidate 127.0.0.2 must not report a spurious failure outcome.
                assertEquals(listOf(DirectEndpoint("127.0.0.1", port) to DialOutcome.CONNECTED), outcomes)
            } finally {
                acceptor.interrupt()
                runCatching { silentPeer.get()?.close() }
                runCatching { silentServer.close() }
            }
        }
    }

    @Test
    fun fastFirstCandidateWinsWithoutOpeningSecondCandidate() {
        JournalLoopbackStandIn().use { standIn ->
            val port = standIn.port
            val secondServer = ServerSocket(port, 2, InetAddress.getByName("127.0.0.2"))
            val secondAccepted = CountDownLatch(1)
            val acceptor = Thread {
                runCatching {
                    secondServer.accept().use {
                        secondAccepted.countDown()
                    }
                }
            }.apply { isDaemon = true; start() }

            try {
                val link = directPairLinkForTest(
                    port = port,
                    caDer = standIn.caCert.encoded,
                    ips = listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)),
                )
                val idStore = InMemoryIdentityStore()
                val credStore = InMemoryCredentialStore()
                val epStore = InMemoryEndpointStore()
                val publisher = FakePairingPublisher(idStore, credStore, epStore)

                val result = pairAndProbeInternal(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = credStore,
                    identityStore = idStore,
                    endpointStore = epStore,
                    localInterfaces = emptyList(),
                    statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
                    publisher = publisher,
                    confirmation = FakeJournalConfirmationStore(),
                    directDialStaggerMs = 600L,
                )

                assertEquals("127.0.0.1", result.endpoint.host)
                assertEquals(200, result.pairStatus)
                assertTrue(!secondAccepted.await(200, TimeUnit.MILLISECONDS), "second candidate must not be dialed")
            } finally {
                acceptor.interrupt()
                runCatching { secondServer.close() }
            }
        }
    }

    @Test
    fun interruptedPairingCancelsStalledRustTlsHandshakePromptlyViaSplPairCancel() {
        val silentServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val acceptedSocket = AtomicReference<Socket?>(null)
        val acceptor = Thread {
            runCatching {
                val peer = silentServer.accept()
                acceptedSocket.set(peer)
                accepted.countDown()
                Thread.sleep(10_000L)
            }
        }.apply { isDaemon = true; start() }

        val link = directPairLinkForTest(
            port = silentServer.localPort,
            caDer = TestJournalPki.generate().caDer,
        )
        val outcomes = Collections.synchronizedList(mutableListOf<Pair<DirectEndpoint, DialOutcome>>())
        val thrown = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(1)
        val caller = Thread {
            try {
                pairAndProbeInternal(
                    pairLink = link,
                    deviceLabel = "test phone",
                    credentialStore = NoOpCredentialStore,
                    identityStore = NoOpIdentityStore,
                    endpointStore = NoOpEndpointStore,
                    onDialOutcome = { ep, o -> outcomes += ep to o },
                    directDialStaggerMs = 500L,
                )
            } catch (t: Throwable) {
                thrown.set(t)
            } finally {
                done.countDown()
            }
        }.apply { isDaemon = true; start() }

        try {
            assertTrue(accepted.await(2, TimeUnit.SECONDS), "silent TCP server should accept dial")
            val cancelStartNanos = System.nanoTime()
            caller.interrupt()
            assertTrue(done.await(2, TimeUnit.SECONDS), "stalled TLS handshake did not abort on cancel")
            val abortMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNanos)
            assertTrue(abortMs < 1_500L, "Rust pair cancel took ${abortMs}ms")
            assertIs<InterruptedIOException>(thrown.get())
            assertTrue(outcomes.isEmpty(), "cancelled pairing must not report outcomes: $outcomes")
        } finally {
            acceptor.interrupt()
            runCatching { acceptedSocket.get()?.close() }
            runCatching { silentServer.close() }
        }
    }

    @Test
    fun mapDirectPairErrorPreservesDialOrderAndCaMismatchPrecedence() {
        val ordered = listOf(DirectEndpoint("10.0.0.1", 7657), DirectEndpoint("10.0.0.2", 7657))
        val caMismatchErr = SplAbiError(
            code = "unknown_journal",
            message = "unknown journal",
            failure = "unknown_journal",
            outcomes = listOf(
                SplCandidateOutcome(0, "10.0.0.1", 7657, false, "unknown_journal", null, null),
                SplCandidateOutcome(1, "10.0.0.2", 7657, false, "timed_out", null, null),
            ),
        )
        val mapped = mapDirectPairError(caMismatchErr, ordered)
        val notVerified = assertIs<DirectPairNotVerifiedException>(mapped)
        assertEquals("10.0.0.1", notVerified.endpointHost)
    }

    private class InMemoryCredentialStore : ClientCredentialStore {
        private var stored: ClientCredential? = null
        override fun save(credential: ClientCredential) { stored = credential }
        override fun load(): ClientCredential? = stored
        override fun clear() { stored = null }
    }

    private class InMemoryIdentityStore : IdentityStore {
        private var stored: PairedHome? = null
        override fun save(home: PairedHome) { stored = home }
        override fun load(): PairedHome? = stored
        override fun clear() { stored = null }
    }

    private class InMemoryEndpointStore : EndpointStore {
        private var stored: DirectEndpoint? = null
        override fun save(endpoint: DirectEndpoint) { stored = endpoint }
        override fun load(): DirectEndpoint? = stored
        override fun clear() { stored = null }
    }
}
