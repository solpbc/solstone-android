// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED
import app.solstone.core.pl.ByteDuplex
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.FLAG_CLOSE
import app.solstone.core.pl.FLAG_DATA
import app.solstone.core.pl.FLAG_OPEN
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.LocalIPv4Interface
import app.solstone.core.pl.MuxSession
import app.solstone.core.pl.VerdictWindowDuplex
import app.solstone.core.pl.encodeFrame
import app.solstone.core.pl.journalRefusalIn
import app.solstone.core.pl.toJson
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import javax.net.ssl.SSLProtocolException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Staggered direct-pairing dial behaviour (`proto/pairing.md`, multi-candidate form).
 */
class DirectPairStaggeredDialTest {
    private val caPrefix: ByteArray = sha256(pemToDer(PAIR_TEST_CA_PEM, "CERTIFICATE")).copyOf(16)
    private val materialPublicKey: ByteArray = certificateFromPem(PAIR_TEST_LEAF_PEM).publicKey.encoded
    private val responseJson: String = pairResponse()

    // Falsified by dialling four silent candidates sequentially (4 * 300ms = 1200ms) instead of
    // staggering them (300ms + 3 * 50ms = ~450ms).
    @Test
    fun fourSilentCandidatesFailInRoughlyOneTimeoutNotFour() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
                byteArrayOf(10, 0, 0, 3),
                byteArrayOf(10, 0, 0, 4),
            ),
        )
        val started = Collections.synchronizedList(mutableListOf<DirectEndpoint>())
        val outcomes = Collections.synchronizedList(mutableListOf<Pair<DirectEndpoint, DialOutcome>>())
        val startNanos = System.nanoTime()

        val failure = assertFailsWith<DirectPairEndpointException> {
            runPair(
                link = link,
                staggerMs = 50L,
                onDialOutcome = { ep, outcome -> outcomes += ep to outcome },
            ) { endpoint, _ ->
                started += endpoint
                Thread.sleep(300L)
                throw SocketTimeoutException("connect timed out ${endpoint.host}")
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertTrue(
            elapsedMs < 950L,
            "four silent 300ms dials with 50ms stagger took ${elapsedMs}ms (sequential would be >= 1200ms)",
        )
        assertEquals(4, started.size)
        assertEquals(4, outcomes.size)
        assertTrue(outcomes.all { it.second == DialOutcome.NO_ANSWER })
        assertEquals("10.0.0.4", failure.endpointHost)
    }

    // Falsified by blocking on a silent first candidate until its full timeout instead of
    // staggering into a later answering candidate, cancelling the silent dial, and omitting
    // cancelled losers from onDialOutcome.
    @Test
    fun laterAnsweringCandidateWinsWhileEarlierSilentDialIsCancelledAndUnreported() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
                byteArrayOf(10, 0, 0, 3),
            ),
        )
        val firstEntered = CountDownLatch(1)
        val firstInterrupted = CountDownLatch(1)
        val started = Collections.synchronizedList(mutableListOf<DirectEndpoint>())
        val outcomes = Collections.synchronizedList(mutableListOf<Pair<DirectEndpoint, DialOutcome>>())
        val requestsSent = AtomicInteger(0)
        val startNanos = System.nanoTime()

        val result = runPair(
            link = link,
            staggerMs = 150L,
            onDialOutcome = { ep, outcome -> outcomes += ep to outcome },
        ) { endpoint, _ ->
            if (endpoint.host != "10.0.0.1") {
                assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
            }
            started += endpoint
            when (endpoint.host) {
                "10.0.0.1" -> {
                    firstEntered.countDown()
                    try {
                        Thread.sleep(5_000L)
                    } catch (_: InterruptedException) {
                        firstInterrupted.countDown()
                        throw InterruptedIOException("cancelled")
                    }
                    throw SocketTimeoutException("should have been cancelled")
                }
                "10.0.0.2" -> CertlessSession(
                    MuxSession(responseDuplex(200, responseJson, requestsSent)),
                    true,
                )
                else -> error("third candidate must not be needed")
            }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertEquals("10.0.0.2", result.endpoint.host)
        assertEquals(1, requestsSent.get())
        assertTrue(elapsedMs < 1_000L, "expected fast win on second candidate, took ${elapsedMs}ms")
        assertTrue(
            firstInterrupted.await(1, TimeUnit.SECONDS),
            "losing silent dial should be interrupted when second candidate wins",
        )
        assertEquals(
            listOf(DirectEndpoint("10.0.0.1", 7657), DirectEndpoint("10.0.0.2", 7657)),
            started,
        )
        // Cancelled candidate 10.0.0.1 must not emit a spurious failure outcome; only winner reports CONNECTED.
        assertEquals(listOf(DirectEndpoint("10.0.0.2", 7657) to DialOutcome.CONNECTED), outcomes)
    }

    // Falsified by starting a second candidate before the stagger interval when the first answers
    // quickly.
    @Test
    fun fastFirstCandidateIsOnlyConnectionOpened() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
            ),
        )
        val opens = AtomicInteger(0)
        val requestsSent = AtomicInteger(0)

        val result = runPair(link = link, staggerMs = 400L) { endpoint, _ ->
            opens.incrementAndGet()
            assertEquals("10.0.0.1", endpoint.host)
            CertlessSession(MuxSession(responseDuplex(200, responseJson, requestsSent)), true)
        }

        assertEquals("10.0.0.1", result.endpoint.host)
        assertEquals(1, opens.get())
        assertEquals(1, requestsSent.get())
    }

    // Falsified by allowing two concurrently established connections to both send a pair request or
    // by leaking the losing session without closing it.
    @Test
    fun concurrentConnectionsSendOneRequestAndCloseLoserWithoutWriting() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
            ),
        )
        val bothStarted = CountDownLatch(2)
        val release = CountDownLatch(1)
        val loserClosed = CountDownLatch(1)
        val requestsSent = AtomicInteger(0)
        val loserRequestsSent = AtomicInteger(0)

        val releaser = Thread {
            if (bothStarted.await(2, TimeUnit.SECONDS)) {
                release.countDown()
            }
        }.apply { isDaemon = true; start() }

        val result = runPair(link = link, staggerMs = 30L) { endpoint, _ ->
            bothStarted.countDown()
            assertTrue(release.await(2, TimeUnit.SECONDS))
            if (endpoint.host == "10.0.0.1") {
                CertlessSession(
                    MuxSession(responseDuplex(200, responseJson, requestsSent)),
                    true,
                )
            } else {
                // Wait until candidate 1 settles and interrupts us, then return a late
                // CertlessSession to prove the coordinator closes late losers without writing.
                try {
                    Thread.sleep(5_000L)
                } catch (_: InterruptedException) {
                    // Expected once candidate 1 wins.
                }
                val duplex = responseDuplex(200, responseJson, loserRequestsSent, onClose = { loserClosed.countDown() })
                CertlessSession(MuxSession(duplex), true)
            }
        }
        releaser.join(2_000L)

        assertEquals("10.0.0.1", result.endpoint.host)
        assertEquals(1, requestsSent.get())
        assertEquals(0, loserRequestsSent.get())
        assertTrue(loserClosed.await(2, TimeUnit.SECONDS), "losing session must be closed")
    }

    // Falsified by waiting the full stagger interval after an immediate connect refusal instead of
    // advancing to the next candidate right away.
    @Test
    fun fastFailureStartsNextCandidateImmediatelyWithoutWaitingStagger() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
            ),
        )
        val requestsSent = AtomicInteger(0)
        val startNanos = System.nanoTime()

        val result = runPair(link = link, staggerMs = 2_000L) { endpoint, _ ->
            if (endpoint.host == "10.0.0.1") {
                throw ConnectException("refused")
            }
            CertlessSession(MuxSession(responseDuplex(200, responseJson, requestsSent)), true)
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos)

        assertEquals("10.0.0.2", result.endpoint.host)
        assertEquals(1, requestsSent.get())
        assertTrue(elapsedMs < 800L, "expected immediate advance after fast failure, took ${elapsedMs}ms")
    }

    // Falsified if an older dial failing shortly after a newer candidate started robs that newer
    // candidate of its stagger window and launches candidate 3 prematurely.
    @Test
    fun olderDialFailureDoesNotCutShortNewerCandidatesStaggerWindow() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
                byteArrayOf(10, 0, 0, 3),
            ),
        )
        val secondStarted = CountDownLatch(1)
        val started = Collections.synchronizedList(mutableListOf<DirectEndpoint>())
        val requestsSent = AtomicInteger(0)

        val result = runPair(link = link, staggerMs = 250L) { endpoint, _ ->
            started += endpoint
            when (endpoint.host) {
                "10.0.0.1" -> {
                    // Fail right after candidate 2 starts.
                    assertTrue(secondStarted.await(2, TimeUnit.SECONDS))
                    throw ConnectException("slow older failure")
                }
                "10.0.0.2" -> {
                    secondStarted.countDown()
                    // Answer within candidate 2's stagger window (250 ms), after candidate 1 failed.
                    Thread.sleep(60L)
                    CertlessSession(MuxSession(responseDuplex(200, responseJson, requestsSent)), true)
                }
                else -> error("third candidate must not start during candidate 2's stagger window")
            }
        }

        assertEquals("10.0.0.2", result.endpoint.host)
        assertEquals(1, requestsSent.get())
        assertEquals(
            listOf(DirectEndpoint("10.0.0.1", 7657), DirectEndpoint("10.0.0.2", 7657)),
            started,
        )
    }

    // Falsified by choosing the exhausted error in finish order instead of dial order, or by
    // letting a faster non-CA failure mask an earlier slow CA-pin mismatch.
    @Test
    fun exhaustedErrorFollowsDialOrderAndPreservesCaMismatchPrecedence() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
            ),
        )

        // Case 1: candidate 2 finishes strictly before candidate 1; final error still names
        // candidate 2 (last in dial order), not candidate 1 (last to finish).
        val secondFinished = CountDownLatch(1)
        val orderedFailure = assertFailsWith<DirectPairEndpointException> {
            runPair(link = link, staggerMs = 30L) { endpoint, _ ->
                if (endpoint.host == "10.0.0.1") {
                    assertTrue(secondFinished.await(2, TimeUnit.SECONDS))
                    Thread.sleep(20L)
                    throw SocketTimeoutException("slow first")
                }
                secondFinished.countDown()
                throw ConnectException("fast second")
            }
        }
        assertEquals("10.0.0.2", orderedFailure.endpointHost)
        assertEquals("fast second", orderedFailure.cause?.message)

        // Case 2: candidate 1 finishes strictly after candidate 2 with a CA mismatch while
        // candidate 2 fails fast with a timeout; firstCaMismatch in dial order still wins and
        // names candidate 1.
        val secondTimedOut = CountDownLatch(1)
        val caMismatch = assertFailsWith<DirectPairNotVerifiedException> {
            runPair(link = link, staggerMs = 30L) { endpoint, _ ->
                if (endpoint.host == "10.0.0.1") {
                    assertTrue(secondTimedOut.await(2, TimeUnit.SECONDS))
                    Thread.sleep(20L)
                    throw SSLException(PAIR_TLS_CA_PIN_MISMATCH)
                }
                secondTimedOut.countDown()
                throw SocketTimeoutException("fast second timeout")
            }
        }
        assertEquals("10.0.0.1", caMismatch.endpointHost)
    }

    // Falsified by letting remaining candidates start or continue after the journal answers with a
    // closed pairing window (alert 116), either during prepare or via VerdictWindowDuplex on send.
    @Test
    fun closedWindowRefusalCancelsEarlierSilentDialAndStopsRemainingCandidates() {
        val link = directLink(
            listOf(
                byteArrayOf(10, 0, 0, 1),
                byteArrayOf(10, 0, 0, 2),
                byteArrayOf(10, 0, 0, 3),
            ),
        )

        // Case 1: refusal raised from session opener.
        val firstEntered = CountDownLatch(1)
        val firstCancelled = CountDownLatch(1)
        val started = Collections.synchronizedList(mutableListOf<DirectEndpoint>())
        val failure = assertFailsWith<DirectPairCodeExpiredException> {
            runPair(link = link, staggerMs = 150L) { endpoint, _ ->
                if (endpoint.host != "10.0.0.1") {
                    assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
                }
                started += endpoint
                when (endpoint.host) {
                    "10.0.0.1" -> {
                        firstEntered.countDown()
                        try {
                            Thread.sleep(5_000L)
                        } catch (_: InterruptedException) {
                            firstCancelled.countDown()
                            throw InterruptedIOException("cancelled")
                        }
                        throw SocketTimeoutException("should have been cancelled")
                    }
                    "10.0.0.2" -> throw JournalRefusalException(
                        HandshakeFailure.TLS_REFUSED,
                        ALERT_CERTIFICATE_REQUIRED,
                        SSLException("alert 116"),
                    )
                    else -> error("third candidate must not start after window-closed refusal")
                }
            }
        }
        assertEquals("10.0.0.2", failure.endpointHost)
        assertTrue(firstCancelled.await(1, TimeUnit.SECONDS))
        assertEquals(
            listOf(DirectEndpoint("10.0.0.1", 7657), DirectEndpoint("10.0.0.2", 7657)),
            started,
        )

        // Case 2: real TLS 1.3 shape — candidate 2 completes handshake and wins the race,
        // candidate 1 is cancelled, then VerdictWindowDuplex reads alert 116 during send().
        val firstEntered2 = CountDownLatch(1)
        val firstCancelled2 = CountDownLatch(1)
        val started2 = Collections.synchronizedList(mutableListOf<DirectEndpoint>())
        val alert116Duplex = object : ByteDuplex {
            override val input: InputStream = object : InputStream() {
                override fun read(): Int =
                    throw SSLProtocolException("Received fatal alert: certificate_required")

                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    throw SSLProtocolException("Received fatal alert: certificate_required")
            }
            override val output: OutputStream = ByteArrayOutputStream()
            override fun close() = Unit
        }
        val wireFailure = assertFailsWith<DirectPairCodeExpiredException> {
            runPair(link = link, staggerMs = 150L) { endpoint, _ ->
                if (endpoint.host != "10.0.0.1") {
                    assertTrue(firstEntered2.await(2, TimeUnit.SECONDS))
                }
                started2 += endpoint
                when (endpoint.host) {
                    "10.0.0.1" -> {
                        firstEntered2.countDown()
                        try {
                            Thread.sleep(5_000L)
                        } catch (_: InterruptedException) {
                            firstCancelled2.countDown()
                            throw InterruptedIOException("cancelled")
                        }
                        throw SocketTimeoutException("should have been cancelled")
                    }
                    "10.0.0.2" -> CertlessSession(
                        MuxSession(VerdictWindowDuplex(alert116Duplex, listener = null)),
                        true,
                    )
                    else -> error("third candidate must not start after post-handshake alert 116")
                }
            }
        }
        assertEquals("10.0.0.2", wireFailure.endpointHost)
        assertEquals(ALERT_CERTIFICATE_REQUIRED, journalRefusalIn(wireFailure)?.alertCode)
        assertTrue(firstCancelled2.await(1, TimeUnit.SECONDS))
        assertEquals(
            listOf(DirectEndpoint("10.0.0.1", 7657), DirectEndpoint("10.0.0.2", 7657)),
            started2,
        )
    }

    // Falsified by a cancelled/interrupted pairing continuing to start remaining dials, hanging
    // on a single-candidate link, reporting a spurious dial outcome, or sending a pair request.
    @Test
    fun interruptedPairingCancelsInFlightDialsOnSingleAndMultiCandidateLinks() {
        for (ips in listOf(
            listOf(byteArrayOf(10, 0, 0, 1)),
            listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(10, 0, 0, 2), byteArrayOf(10, 0, 0, 3)),
        )) {
            val link = directLink(ips)
            val firstStarted = CountDownLatch(1)
            val firstCancelled = CountDownLatch(1)
            val started = Collections.synchronizedList(mutableListOf<DirectEndpoint>())
            val outcomes = Collections.synchronizedList(mutableListOf<Pair<DirectEndpoint, DialOutcome>>())
            val requestsSent = AtomicInteger(0)
            val outcome = AtomicReference<Throwable?>(null)

            val caller = Thread {
                try {
                    runPair(
                        link = link,
                        staggerMs = 500L,
                        onDialOutcome = { ep, o -> outcomes += ep to o },
                    ) { endpoint, _ ->
                        started += endpoint
                        firstStarted.countDown()
                        try {
                            Thread.sleep(5_000L)
                        } catch (_: InterruptedException) {
                            firstCancelled.countDown()
                            throw InterruptedIOException("cancelled")
                        }
                        CertlessSession(MuxSession(responseDuplex(200, responseJson, requestsSent)), true)
                    }
                } catch (t: Throwable) {
                    outcome.set(t)
                }
            }.apply { isDaemon = true; start() }

            assertTrue(firstStarted.await(2, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(2_000L)

            assertIs<InterruptedIOException>(outcome.get())
            assertTrue(firstCancelled.await(1, TimeUnit.SECONDS))
            assertEquals(listOf(DirectEndpoint("10.0.0.1", 7657)), started)
            assertEquals(0, requestsSent.get())
            assertTrue(outcomes.isEmpty(), "interrupted pairing must not report dial outcomes: $outcomes")
        }
    }

    // Falsified if a fatal Error in a dial worker hangs the coordinator or leaves sibling dials running.
    @Test
    fun fatalErrorInWorkerPropagatesAndCancelsSiblingDial() {
        val link = directLink(listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(10, 0, 0, 2)))
        val firstCancelled = CountDownLatch(1)
        val firstEntered = CountDownLatch(1)

        val err = assertFailsWith<AssertionError> {
            runPair(link = link, staggerMs = 50L) { endpoint, _ ->
                if (endpoint.host == "10.0.0.1") {
                    firstEntered.countDown()
                    try {
                        Thread.sleep(5_000L)
                    } catch (_: InterruptedException) {
                        firstCancelled.countDown()
                        throw InterruptedIOException("cancelled")
                    }
                    throw SocketTimeoutException("should have been cancelled")
                }
                assertTrue(firstEntered.await(2, TimeUnit.SECONDS))
                throw AssertionError("boom")
            }
        }
        assertEquals("boom", err.message)
        assertTrue(firstCancelled.await(1, TimeUnit.SECONDS))
    }

    // Falsified if DialCancelSignal fails to close sockets registered before/after cancel(), or if
    // duplicate register() prevents unregister() from releasing ownership.
    @Test
    fun cancelSignalHandlesRegisterUnregisterAndDuplicateRegistration() {
        val before = ServerSocket(0)
        val after = ServerSocket(0)
        val unregistered = ServerSocket(0)
        try {
            val signal = DialCancelSignal()
            signal.register(before)
            signal.register(unregistered)
            signal.register(unregistered)
            signal.unregister(unregistered)
            assertTrue(!before.isClosed)
            assertTrue(!unregistered.isClosed)

            signal.cancel()
            assertTrue(before.isClosed)
            assertTrue(!unregistered.isClosed, "unregistered socket must stay open after cancel()")

            signal.register(after)
            assertTrue(after.isClosed)
        } finally {
            runCatching { before.close() }
            runCatching { after.close() }
            runCatching { unregistered.close() }
        }
    }

    // Falsified if cancelling a real openCertlessSession blocked in TLS startHandshake() hangs or
    // leaves the socket open until CONNECT_TIMEOUT_MS (5 s).
    @Test
    fun realSocketStalledTlsHandshakeUnblocksPromptlyOnCancel() {
        val silentServer = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val accepted = CountDownLatch(1)
        val acceptedSocket = AtomicReference<java.net.Socket?>(null)
        val acceptor = Thread {
            runCatching {
                val peer = silentServer.accept()
                acceptedSocket.set(peer)
                accepted.countDown()
                // Hold the TCP connection open without sending any TLS bytes.
                Thread.sleep(10_000L)
            }
        }.apply { isDaemon = true; start() }

        val signal = DialCancelSignal()
        val dialResult = AtomicReference<Throwable?>(null)
        val dialDone = CountDownLatch(1)
        val dialThread = Thread {
            try {
                openCertlessSession(
                    DirectEndpoint("127.0.0.1", silentServer.localPort),
                    caPrefix,
                    signal,
                )
            } catch (t: Throwable) {
                dialResult.set(t)
            } finally {
                dialDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        try {
            assertTrue(accepted.await(2, TimeUnit.SECONDS), "silent TCP server should accept dial")
            val cancelStartNanos = System.nanoTime()
            signal.cancel()
            dialThread.interrupt()
            assertTrue(dialDone.await(2, TimeUnit.SECONDS), "stalled TLS handshake did not abort on cancel")
            val abortMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - cancelStartNanos)
            assertTrue(abortMs < 1_500L, "real-socket TLS cancel took ${abortMs}ms (timeout is 5000ms)")
            assertTrue(dialResult.get() != null, "cancelled dial must fail rather than succeed")
        } finally {
            acceptor.interrupt()
            runCatching { acceptedSocket.get()?.close() }
            runCatching { silentServer.close() }
        }
    }

    private fun runPair(
        link: String,
        staggerMs: Long,
        localInterfaces: List<LocalIPv4Interface> = emptyList(),
        onDialOutcome: ((DirectEndpoint, DialOutcome) -> Unit)? = null,
        sessionOpener: (DirectEndpoint, ByteArray) -> CertlessSession,
    ): PairProbeResult {
        val identityStore = InMemoryIdentityStore()
        val credentialStore = InMemoryCredentialStore()
        val endpointStore = InMemoryEndpointStore()
        val publisher = FakePairingPublisher(
            identityStore = identityStore,
            credentialStore = credentialStore,
            endpointStore = endpointStore,
        )
        return pairAndProbe(
            pairLink = link,
            deviceLabel = "test phone",
            credentialStore = credentialStore,
            identityStore = identityStore,
            endpointStore = endpointStore,
            sessionOpener = sessionOpener,
            localInterfaces = localInterfaces,
            materialFactory = {
                DirectPairMaterial("PRIVATE-KEY", materialPublicKey, "CSR".toByteArray())
            },
            statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
            publisher = publisher,
            onDialOutcome = onDialOutcome,
            confirmation = FakeJournalConfirmationStore(),
            directDialStaggerMs = staggerMs,
        )
    }

    private fun directLink(ips: List<ByteArray>, port: Int = 7657): String {
        val bytes = ByteArray(37 + 4 * ips.size)
        bytes[0] = 0x05
        bytes[1] = 0x01
        bytes[2] = ips.size.toByte()
        bytes[3] = ((port shr 8) and 0xff).toByte()
        bytes[4] = (port and 0xff).toByte()
        ips.forEachIndexed { index, ip -> ip.copyInto(bytes, 5 + 4 * index) }
        val nonceOffset = 5 + 4 * ips.size
        ByteArray(16) { 0x11 }.copyInto(bytes, nonceOffset)
        caPrefix.copyInto(bytes, nonceOffset + 16)
        return "https://go.solstone.app/p#${encodeCrockford(bytes)}"
    }

    private fun encodeCrockford(bytes: ByteArray): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val output = StringBuilder()
        var buffer = 0
        var bits = 0
        bytes.forEach { raw ->
            buffer = (buffer shl 8) or (raw.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                output.append(alphabet[(buffer shr bits) and 31])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0) output.append(alphabet[(buffer shl (5 - bits)) and 31])
        return output.toString()
    }

    private fun pairResponse(): String {
        val leafDer = certificateFromPem(PAIR_TEST_LEAF_PEM).encoded
        return """
            {
              "ca_chain":[${toJson(PAIR_TEST_CA_PEM)}],
              "client_cert":${toJson(PAIR_TEST_LEAF_PEM)},
              "instance_id":"$PAIR_TEST_CA_JID",
              "home_label":"test-home",
              "home_attestation":"attestation.jwt",
              "fingerprint":"sha256:${sha256Hex(leafDer)}"
            }
        """.trimIndent()
    }

    private fun responseDuplex(
        status: Int,
        body: String,
        requestsSent: AtomicInteger,
        onClose: (() -> Unit)? = null,
    ): ByteDuplex {
        val reason = if (status == 200) "OK" else "Failure"
        val response = "HTTP/1.1 $status $reason\r\nContent-Length: ${body.length}\r\n\r\n$body"
            .toByteArray(Charsets.US_ASCII)
        val inputStream = ByteArrayInputStream(encodeFrame(1, FLAG_DATA or FLAG_CLOSE, response))
        return object : ByteDuplex {
            override val input: InputStream = inputStream
            override val output: OutputStream = object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (len >= 8 && (b[off + 4].toInt() and FLAG_OPEN) != 0) {
                        requestsSent.incrementAndGet()
                    }
                    super.write(b, off, len)
                }
            }

            override fun close() {
                inputStream.close()
                onClose?.invoke()
            }
        }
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
