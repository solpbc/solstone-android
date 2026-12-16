// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.hex
import app.solstone.core.crypto.pem
import app.solstone.core.crypto.sha256
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.DirectPairLink
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HandshakeRefusalTracker
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.PairLinkAcceptance
import app.solstone.core.pl.RefusalRecord
import app.solstone.core.pl.RefusalRecordRead
import app.solstone.core.pl.RefusalRecordStore
import app.solstone.core.pl.RelayPairLink
import app.solstone.core.pl.RelayTransportFailure
import app.solstone.core.pl.acceptPairLink
import app.solstone.core.pl.classifyDialFailure
import app.solstone.core.pl.handshakeFailureOf
import app.solstone.core.pl.journalRefusalIn
import app.solstone.core.pl.parsePairLink
import app.solstone.core.pl.toJson
import app.solstone.core.rust.PhoneRust
import app.solstone.testing.FLAG_PING
import app.solstone.testing.FLAG_PONG
import app.solstone.testing.encodeFrame
import app.solstone.testing.readRawMuxFrame
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.UnknownHostException
import java.security.SecureRandom
import javax.net.ssl.SSLSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.tls.Certificate
import org.bouncycastle.tls.DefaultTlsServer
import org.bouncycastle.tls.HashAlgorithm
import org.bouncycastle.tls.ProtocolVersion
import org.bouncycastle.tls.SignatureAlgorithm
import org.bouncycastle.tls.SignatureAndHashAlgorithm
import org.bouncycastle.tls.TlsCredentials
import org.bouncycastle.tls.TlsServerProtocol
import org.bouncycastle.tls.crypto.TlsCryptoParameters
import org.bouncycastle.tls.crypto.impl.bc.BcDefaultTlsCredentialedSigner
import org.bouncycastle.tls.crypto.impl.bc.BcTlsCrypto

/**
 * Security-boundary and transport contract proofs for the Android shared Rust SPL/1 transport:
 * 1. Inner TLS 1.3-only, no ALPN, no mTLS session resumption (verified after a completed TLS 1.3 handshake
 *    and NewSessionTicket on the same session), and hybrid group offered.
 * 2. Outer relay error barrier (never counts as a journal verdict) + pre-dial non-HTTPS/trailing-slash refusal.
 * 3. Typed IO/DNS exception mapping & connect-phase vs post-connect relay timeout separation.
 * 4. 73-vector strict-native pair-link JNI parity directly between Kotlin parsePairLink and Rust.
 * 5. Secret-redaction scanner with negative-control sentinel + zeroize buffer wiping proof.
 * 6. Pre-migration PEM credential format round-trip onto Rust mTLS.
 */
class RustSplSecurityContractHostTest {
    @Test
    fun innerTlsRejectsTls12ServerAndClientHelloEnforcesTls13NoAlpnNoResumptionAndHybridGroup() {
        val pki = TestJournalPki.generate()
        val fixture = EphemeralTlsFixture.generate()

        // Part A: TLS 1.2-only server MUST be rejected by Rust inner mTLS.
        val tls12Listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val tls12Done = CountDownLatch(1)
        val bcCrypto = BcTlsCrypto(SecureRandom())
        Thread {
            try {
                tls12Listener.accept().use { sock ->
                    sock.soTimeout = 5000
                    val proto = TlsServerProtocol(sock.getInputStream(), sock.getOutputStream())
                    val server = object : DefaultTlsServer(bcCrypto) {
                        override fun getSupportedVersions(): Array<ProtocolVersion> = ProtocolVersion.TLSv12.only()
                        override fun getCredentials(): TlsCredentials {
                            val certs = listOf(pki.serverDer, pki.caDer)
                                .map { bcCrypto.createCertificate(it) }
                                .toTypedArray()
                            return BcDefaultTlsCredentialedSigner(
                                TlsCryptoParameters(context),
                                bcCrypto,
                                PrivateKeyFactory.createKey(pki.serverKeys.private.encoded),
                                Certificate(certs),
                                SignatureAndHashAlgorithm.getInstance(HashAlgorithm.sha256, SignatureAlgorithm.ecdsa),
                            )
                        }
                    }
                    runCatching { proto.accept(server) }
                }
            } catch (_: Exception) {
            } finally {
                runCatching { tls12Listener.close() }
                tls12Done.countDown()
            }
        }.apply { isDaemon = true; start() }

        assertFailsWith<IOException> {
            openAuthenticatedClient(DirectEndpoint("127.0.0.1", tls12Listener.localPort), pki.credential)
        }
        assertTrue(tls12Done.await(5, TimeUnit.SECONDS))

        // Part B: Complete a full TLS 1.3 handshake (which issues NewSessionTicket) on ONE SplSession
        // through a 2-connection loopback proxy, drop connection 1, and reconnect that exact session
        // (same rustls ClientConfig) so pre_shared_key (0x0029) absence is tested non-vacuously.
        val tls13Server = fixture.createServerSslServerSocket(0, needClientAuth = true).apply { soTimeout = 5000 }
        val closeFirstConn = CountDownLatch(1)
        val firstHandshakeDone = CountDownLatch(1)
        Thread {
            try {
                (tls13Server.accept() as SSLSocket).use { sock ->
                    sock.soTimeout = 5000
                    sock.startHandshake()
                    val input = BufferedInputStream(sock.getInputStream())
                    val output = BufferedOutputStream(sock.getOutputStream())
                    // Answer the verdict PING so splSessionConnect succeeds and tickets flush.
                    val ping = readRawMuxFrame(input)
                    if (ping != null && ping.streamId == 0 && ping.flags == FLAG_PING) {
                        output.write(encodeFrame(0, FLAG_PONG, ping.payload))
                        output.flush()
                    }
                    closeFirstConn.await(5, TimeUnit.SECONDS)
                }
            } catch (_: Exception) {
            } finally {
                runCatching { tls13Server.close() }
                firstHandshakeDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val capturedHello = AtomicReference<ByteArray?>(null)
        val proxyServer = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1")).apply { soTimeout = 5000 }
        val firstProxyDone = CountDownLatch(1)
        val captureDone = CountDownLatch(1)
        Thread {
            try {
                // Connection 1: forward raw TLS 1.3 bytes to tls13Server until backend closes.
                proxyServer.accept().use { client1 ->
                    Socket("127.0.0.1", tls13Server.localPort).use { backend ->
                        val up = Thread {
                            runCatching {
                                client1.getInputStream().copyTo(backend.getOutputStream())
                                backend.shutdownOutput()
                            }
                        }.apply { isDaemon = true; start() }
                        runCatching {
                            backend.getInputStream().copyTo(client1.getOutputStream())
                            client1.shutdownOutput()
                        }
                        runCatching { client1.close() }
                        runCatching { backend.close() }
                        up.join(2000)
                    }
                }
                firstProxyDone.countDown()

                // Connection 2: same SplSession reconnects — capture raw ClientHello.
                proxyServer.accept().use { client2 ->
                    client2.soTimeout = 5000
                    capturedHello.set(readTlsRecord(client2.getInputStream()))
                }
            } catch (_: Exception) {
            } finally {
                runCatching { proxyServer.close() }
                firstProxyDone.countDown()
                captureDone.countDown()
            }
        }.apply { isDaemon = true; start() }

        val createReq = toJson(
            mapOf(
                "credential" to credentialPayloadMap(
                    credential = fixture.credential,
                    instanceId = "",
                    endpoints = listOf(mapOf("host" to "127.0.0.1", "port" to proxyServer.localPort)),
                    relayOrigin = null,
                    deviceToken = null,
                ),
                "mode" to "direct_only",
                "max_direct_attempts" to 1,
                "max_relay_attempts" to 0,
                "auto_refresh" to false,
                "strict_https_relay" to true,
                "no_redial_on_drop" to false,
                "direct_verdict_timeout_ms" to 5_000L,
            ),
        )
        val sessionId = when (val env = invokeSpl(createReq) { PhoneRust.splSessionCreate(it) }) {
            is SplEnvelope.Ok -> (env.value["session_id"] as Number).toLong()
            is SplEnvelope.Err -> error("splSessionCreate failed: ${env.error}")
        }
        try {
            val conn1 = invokeSplNoReq { PhoneRust.splSessionConnect(sessionId, null) }
            assertIs<SplEnvelope.Ok>(conn1, "initial TLS 1.3 handshake must succeed before reconnect probe")
            closeFirstConn.countDown()
            assertTrue(firstHandshakeDone.await(5, TimeUnit.SECONDS))
            assertTrue(firstProxyDone.await(5, TimeUnit.SECONDS))

            val deadline = System.currentTimeMillis() + 3_000L
            while (System.currentTimeMillis() < deadline) {
                val status = invokeSplNoReq { PhoneRust.splSessionStatus(sessionId, System.currentTimeMillis()) }
                if (status is SplEnvelope.Ok && status.value["connected"] == false) break
                Thread.sleep(10)
            }

            // Reconnect on the same session_id -> same rustls ClientConfig dials connection 2.
            invokeSplNoReq { PhoneRust.splSessionConnect(sessionId, null) }
            assertTrue(captureDone.await(5, TimeUnit.SECONDS))
        } finally {
            closeFirstConn.countDown()
            runCatching { invokeSplNoReq { PhoneRust.splSessionDestroy(sessionId) } }
        }

        val hello = assertNotNull(capturedHello.get(), "reconnect ClientHello was not captured")
        val extensions = parseClientHelloExtensions(hello)
        val supportedVersions = extensions[0x002b]
        assertNotNull(supportedVersions, "reconnect hello missing supported_versions")
        val versions = parseUint16List(supportedVersions, offset = 1)
        assertTrue(0x0304 in versions, "reconnect hello must offer TLS 1.3 (0x0304): $versions")
        assertFalse(0x0303 in versions, "reconnect hello must NOT offer TLS 1.2 (0x0303): $versions")

        assertNull(extensions[0x0010], "reconnect hello must NOT send ALPN extension")
        assertNull(extensions[0x0029], "reconnect hello after completed TLS 1.3 handshake must NOT send pre_shared_key")

        val supportedGroups = extensions[0x000a]
        assertNotNull(supportedGroups, "reconnect hello missing supported_groups")
        val groups = parseUint16List(supportedGroups, offset = 2)
        assertTrue(0x11ec in groups, "reconnect hello must offer X25519MLKEM768 (0x11ec): $groups")
    }

    @Test
    fun outerRelayErrorsNeverInvokeVerdictListenerOrCountTowardRefusalStop() {
        var now = 1_000_000_000L
        val tracker = HandshakeRefusalTracker(MemoryRecords(), wallMillis = { now }, monotonicMillis = { now })
        val credFp = "sha256:client-outer-barrier"
        val heard = RecordingVerdicts()
        val listener = object : JournalVerdictListener {
            override fun onAccepted() {
                heard.onAccepted()
                tracker.accepted(credFp)
            }

            override fun onRefused(refusal: JournalRefusalException) {
                heard.onRefused(refusal)
                tracker.failed(credFp, refusal.failure)
            }
        }

        // Outer relay close 4401, outer HTTP 401, outer stalled, and outer abnormal carrying an alertCode=49
        // MUST NEVER notify verdictListener or count as a journal refusal.
        val cases = listOf(
            SplAbiError(code = "relay_unauthorized", message = "closed", relayWsClose = 4401, relayError = "unauthorized", alertCode = 49, failure = "tls_access_denied"),
            SplAbiError(code = "relay_unauthorized", message = "http 401", relayUpgradeStatus = 401, relayError = "unauthorized"),
            SplAbiError(code = "relay_stalled", message = "stalled", relayError = "stalled"),
            SplAbiError(code = "relay_abnormal", message = "outer tls alert 49", relayError = "abnormal", alertCode = 49, failure = "tls_access_denied"),
            SplAbiError(code = "io", message = "Connection refused (os error 111)", failure = "unreachable"),
        )
        for (err in cases) {
            val mapped = mapSplError(err, isRelay = true, directAddress = null, verdictListener = listener)
            assertEquals(HandshakeFailure.UNREACHABLE, handshakeFailureOf(mapped), "outer error leaked refusal: $err -> $mapped")
            assertNull(journalRefusalIn(mapped))
            now += 400_000L
        }
        assertTrue(heard.heard.isEmpty(), "outer relay errors must never trigger verdictListener: ${heard.heard}")
        assertEquals(0, tracker.current(credFp)?.refusals ?: 0)
        assertNull(tracker.stop(credFp))

        // Positive control: inner (non-relay-error) post-Finished alert 49 MUST trigger verdict & stop.
        val inner49 = SplAbiError(code = "tls_access_denied", message = "access denied", alertCode = 49, failure = "tls_access_denied")
        val keyed = mapSplError(inner49, true, null, listener, keyed = true)
        assertEquals(app.solstone.core.pl.SESSION_UNUSABLE, keyed.message)
        assertNull(keyed.cause)
        assertNull(journalRefusalIn(keyed))
        assertTrue(heard.heard.isEmpty())

        val mapped49 = mapSplError(inner49, isRelay = true, directAddress = null, verdictListener = listener)
        assertIs<JournalRefusalException>(mapped49)
        assertEquals(HandshakeFailure.TLS_ACCESS_DENIED, handshakeFailureOf(mapped49))
        assertEquals(49, mapped49.alertCode)
        assertEquals(listOf("refused TLS_ACCESS_DENIED 49"), heard.heard)
    }

    @Test
    fun lateOpenIsCancelledBeforeAnyStreamConsumerReceivesIt() {
        val cancelled = mutableListOf<Long>()
        val reply = mapOf("stream_handle" to 23L, "stream_id" to 5)
        assertFailsWith<IOException> {
            acceptStream(reply, { throw IOException("closed during open") }) { cancelled.add(it) }
        }
        assertEquals(listOf(23L), cancelled)
        assertEquals(23L to 5, acceptStream(reply, {}) { error("unexpected cancellation") })
    }

    @Test
    fun preDialNonHttpsRefusalTouchesZeroSocketsAcrossRelayEntryPoints() {
        val listener = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val accepted = AtomicInteger(0)
        val acceptThread = Thread {
            runCatching {
                listener.soTimeout = 1000
                while (true) {
                    listener.accept().close()
                    accepted.incrementAndGet()
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            val httpOrigin = "http://127.0.0.1:${listener.localPort}"
            val trailingSlashOrigin = "https://127.0.0.1:${listener.localPort}/"
            val fixture = EphemeralTlsFixture.generate()

            assertFailsWith<IllegalStateException> {
                openRelaySyncClient(httpOrigin, "inst", "tok", fixture.credential)
            }
            assertEquals(
                DeviceTokenRefresh.TransientError,
                refreshDeviceToken("a.b.c", httpOrigin, defaultHttpsPoster()),
            )
            for (badOrigin in listOf(httpOrigin, trailingSlashOrigin)) {
                assertFailsWith<IOException>(badOrigin) {
                    pairOverRelay(
                        link = RelayPairLink(ByteArray(8) { 1 }, ByteArray(16) { 2 }, badOrigin),
                        deviceLabel = "phone",
                        httpsPoster = defaultHttpsPoster(),
                        relayPairDialer = defaultRelayPairDialer(),
                        credentialStore = NoOpCredentialStore,
                        identityStore = NoOpIdentityStore,
                    )
                }
            }
            assertEquals(0, accepted.get(), "non-HTTPS and trailing-slash origins must fail pre-dial without opening any socket")
        } finally {
            runCatching { listener.close() }
            acceptThread.join(1500)
        }
    }

    /**
     * 73-vector strict-native pair-link parity test proving pure-Kotlin [parsePairLink]
     * (retained for minSdk 23 compatibility) matches Rust `PhoneRust.splParsePairLink`
     * on every valid and invalid v04/v05/v06 case.
     */
    @Test
    fun seventyThreeVectorPairLinkStrictNativeJniParity() {
        val vectors = buildPairLinkParityVectors()
        assertEquals(73, vectors.size, "expected exactly 73 parity vectors")
        var validCount = 0
        var invalidCount = 0

        vectors.forEachIndexed { idx, (label, link, expectedValid) ->
            val kotlinResult = runCatching { parsePairLink(link) }
            val rustEnv = invokeSpl(
                toJson(mapOf("link" to link, "admission" to "strict_native", "normalize_zero_port" to true)),
            ) { PhoneRust.splParsePairLink(it) }

            val kotlinOk = kotlinResult.isSuccess
            val rustOk = rustEnv is SplEnvelope.Ok
            assertEquals(
                expectedValid,
                kotlinOk,
                "vector #$idx ($label) Kotlin expectation mismatch for '$link': kotlin=$kotlinResult",
            )
            assertEquals(
                expectedValid,
                rustOk,
                "vector #$idx ($label) Rust expectation mismatch for '$link': rust=$rustEnv",
            )
            if (expectedValid) validCount++ else invalidCount++
            if (kotlinOk && rustEnv is SplEnvelope.Ok) {
                when (val k = kotlinResult.getOrThrow()) {
                    is DirectPairLink -> {
                        assertEquals("direct", rustEnv.value["kind"], "vector #$idx ($label)")
                        assertEquals(k.nonce, rustEnv.value["nonce_hex"], "vector #$idx ($label)")
                        assertEquals(hex(k.caFingerprintPrefix), rustEnv.value["ca_fp_prefix_hex"], "vector #$idx ($label)")
                        val rustCandidates = (rustEnv.value["candidates"] as List<*>).map {
                            val m = it as Map<*, *>
                            DirectEndpoint(m["host"] as String, (m["port"] as Number).toInt())
                        }
                        assertEquals(k.candidates, rustCandidates, "vector #$idx ($label)")
                    }
                    is RelayPairLink -> {
                        assertEquals("relay", rustEnv.value["kind"], "vector #$idx ($label)")
                        assertEquals(hex(k.s), rustEnv.value["s_hex"], "vector #$idx ($label)")
                        assertEquals(hex(k.caFpSpki), rustEnv.value["ca_fp_spki_hex"], "vector #$idx ($label)")
                        assertEquals(k.relayOrigin, rustEnv.value["relay_origin"], "vector #$idx ($label)")
                    }
                }
            }
        }
        assertTrue(validCount >= 30 && invalidCount >= 30, "expected balanced corpus, got valid=$validCount invalid=$invalidCount")
        // Android's URL wrapper rejects bare fragments before calling Rust (native wrapper policy),
        // while spl-core accepts bare fragments directly.
        val bareFragment = vectors.first { it.first == "v06-custom-https" }.second.substringAfter('#')
        assertEquals(PairLinkAcceptance.Rejected, acceptPairLink(bareFragment))
        assertTrue(runCatching { parsePairLink(bareFragment) }.isFailure)
        assertIs<SplEnvelope.Ok>(
            invokeSpl(toJson(mapOf("link" to bareFragment, "admission" to "strict_native", "normalize_zero_port" to true))) {
                PhoneRust.splParsePairLink(it)
            },
        )
    }

    @Test
    fun rustIoAndConnectTimeoutErrorsPreserveTypedJavaExceptionsAndRelayBarrier() {
        // 1. Direct IO mapping preserves ConnectException / NoRouteToHostException / UnknownHostException / SocketException.
        val ep = DirectEndpoint("127.0.0.1", 7657)
        val refused = assertIs<DirectPairEndpointException>(
            mapDirectPairError(SplAbiError(code = "io", message = "Connection refused (os error 111)"), listOf(ep)),
        )
        assertIs<ConnectException>(refused.cause)

        val noRoute = assertIs<DirectPairEndpointException>(
            mapDirectPairError(SplAbiError(code = "io", message = "No route to host (os error 113)"), listOf(ep)),
        )
        assertIs<NoRouteToHostException>(noRoute.cause)
        assertEquals(DialOutcome.NO_ANSWER, classifyDialFailure(noRoute))

        val dns = assertIs<DirectPairEndpointException>(
            mapDirectPairError(SplAbiError(code = "io", message = "failed to lookup address information: Name or service not known"), listOf(ep)),
        )
        assertIs<UnknownHostException>(dns.cause)
        assertEquals(DialOutcome.NO_ANSWER, classifyDialFailure(dns))

        val genericIo = assertIs<DirectPairEndpointException>(
            mapDirectPairError(SplAbiError(code = "io", message = "Connection reset by peer"), listOf(ep)),
        )
        assertIs<SocketException>(genericIo.cause)

        // 2. Relay IO mapping keeps RelayTransportFailure barrier AND typed connectivity cause.
        val relayDns = mapSplError(
            SplAbiError(code = "io", message = "failed to lookup address information: Name or service not known", failure = "unreachable"),
            isRelay = true,
            directAddress = null,
            verdictListener = null,
        )
        assertIs<RelayTransportFailure>(relayDns)
        assertIs<UnknownHostException>(relayDns.cause)
        assertEquals(HandshakeFailure.UNREACHABLE, handshakeFailureOf(relayDns))
        assertEquals(DialOutcome.NO_ANSWER, classifyDialFailure(relayDns))

        // 3. Connect-phase relay timed_out/stalled (readIdleTimeoutMillis = 0L) MUST map to RelayDialWaitingException,
        // while post-connect stream errors (readIdleTimeoutMillis > 0L) map to RelayReadIdleTimeoutException.
        for (err in listOf(
            SplAbiError(code = "timed_out", message = "waiting timeout", timedOut = true),
            SplAbiError(code = "relay_stalled", message = "stalled", relayError = "stalled"),
        )) {
            val connectMapped = mapSplError(
                err = err,
                isRelay = true,
                directAddress = null,
                verdictListener = null,
                waitingTimeoutMillis = 15_000L,
                readIdleTimeoutMillis = 0L,
            )
            assertIs<RelayDialWaitingException>(connectMapped, "connect-phase $err must map to RelayDialWaitingException")

            val postConnectMapped = mapSplError(
                err = err,
                isRelay = true,
                directAddress = null,
                verdictListener = null,
                waitingTimeoutMillis = 15_000L,
                readIdleTimeoutMillis = 60_000L,
            )
            assertIs<RelayReadIdleTimeoutException>(postConnectMapped, "post-connect $err must map to RelayReadIdleTimeoutException")
        }

        // 4. Live closed-port direct pair + live silent-connect relay timeout with readIdleTimeoutMillis > 0.
        val closedPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val directLink = directPairLinkForTest(port = closedPort, caDer = ByteArray(32) { 1 })
        val liveDirect = assertFailsWith<DirectPairEndpointException> {
            pairAndProbeInternal(
                pairLink = directLink,
                deviceLabel = "phone",
                credentialStore = NoOpCredentialStore,
                identityStore = NoOpIdentityStore,
                endpointStore = NoOpEndpointStore,
                localInterfaces = emptyList(),
            )
        }
        assertIs<ConnectException>(liveDirect.cause)

        val silentServer = ServerSocket(0, 2, InetAddress.getByName("127.0.0.1"))
        val acceptSilent = Thread {
            runCatching { silentServer.accept().use { Thread.sleep(800) } }
        }.apply { isDaemon = true; start() }
        try {
            val fixture = EphemeralTlsFixture.generate()
            val err = assertFailsWith<IOException> {
                RustSplSession.openRelay(
                    relayOrigin = "https://127.0.0.1:${silentServer.localPort}",
                    instanceId = "inst",
                    deviceToken = "tok",
                    credential = fixture.credential,
                    waitingTimeoutMillis = 300L,
                    readIdleTimeoutMillis = 60_000L,
                ).use { }
            }
            assertFalse(
                err is RelayReadIdleTimeoutException,
                "connect-phase failure must never throw RelayReadIdleTimeoutException: $err",
            )
        } finally {
            runCatching { silentServer.close() }
            acceptSilent.join(1500)
        }
    }

    @Test
    fun zeroizeHelpersWipeBuffersOnBothNormalReturnAndException() {
        val capturedNormal = AtomicReference<ByteArray>()
        val result = PhoneRust.withZeroedUtf8Bytes("super-secret-private-key-material") { bytes ->
            capturedNormal.set(bytes)
            assertTrue(bytes.any { it != 0.toByte() })
            42
        }
        assertEquals(42, result)
        assertTrue(capturedNormal.get().all { it == 0.toByte() }, "buffer was not zeroed on normal return")

        val capturedThrow = AtomicReference<ByteArray>()
        assertFailsWith<IllegalStateException> {
            PhoneRust.withZeroedUtf8Bytes("secret-device-token-jwt") { bytes ->
                capturedThrow.set(bytes)
                assertTrue(bytes.any { it != 0.toByte() })
                error("simulated failure")
            }
        }
        assertTrue(capturedThrow.get().all { it == 0.toByte() }, "buffer was not zeroed on exception")

        val raw = "another-secret-payload".toByteArray(Charsets.UTF_8)
        PhoneRust.withZeroedBytes(raw) { it.size }
        assertTrue(raw.all { it == 0.toByte() }, "raw ByteArray was not zeroed")
    }

    @Test
    fun secretRedactionScannerWithNegativeControlSentinel() {
        val sentinelKey = "SENTINEL_PRIVATE_KEY_9f8e7d6c5b4a"
        val sentinelToken = "SENTINEL_DEVICE_TOKEN_1a2b3c4d5e6f"
        val sentinelNonce = "deadbeefcafebabe0123456789abcdef"
        val secrets = listOf(sentinelKey, sentinelToken, sentinelNonce)

        fun scanForSecrets(text: String): List<String> = secrets.filter { text.contains(it) }

        // Negative control: prove the scanner actually detects an intentional leak.
        assertEquals(
            listOf(sentinelToken),
            scanForSecrets("leaked diagnostic line containing $sentinelToken"),
            "negative control failed: scanner missed intentional sentinel",
        )

        // Check DeviceTokenRefresh.Refreshed.toString() redacts token.
        val refreshed = DeviceTokenRefresh.Refreshed(sentinelToken, "2027-01-01T00:00:00Z")
        assertTrue(scanForSecrets(refreshed.toString()).isEmpty())

        // Check Rust error envelopes never echo private key or token secrets back on malformed input.
        val badReq = toJson(
            mapOf(
                "credential" to mapOf(
                    "client_key_pem" to sentinelKey,
                    "client_cert_pem" to "not-a-cert",
                    "ca_chain_pem" to listOf("not-a-ca"),
                    "ca_fp_prefix" to List(16) { 0 },
                    "instance_id" to "inst",
                    "home_label" to "h",
                    "endpoints" to emptyList<Any>(),
                    "device_token" to sentinelToken,
                ),
                "mode" to "direct_only",
            ),
        )
        val env = invokeSpl(badReq) { PhoneRust.splSessionCreate(it) }
        assertTrue(env is SplEnvelope.Err)
        assertTrue(
            scanForSecrets(env.error.message).isEmpty(),
            "Rust error leaked secret: ${env.error.message}",
        )
    }

    @Test
    fun preMigrationRawPemConcatenationCredentialLoadsIntoRustMtls() {
        // Exact pre-migration PEM blob layout persisted by FileClientCredentialStore (private key +
        // client cert + CA chain concatenated verbatim).
        val pki = TestJournalPki.generate()
        val persistedBlob = pki.credential.privateKeyPem +
            pki.credential.clientCertPem +
            pki.credential.caChainPem.joinToString("")
        val blocks = Regex("-----BEGIN [A-Z0-9 ]+-----[\\s\\S]*?-----END [A-Z0-9 ]+-----\\n?")
            .findAll(persistedBlob)
            .map { it.value }
            .toList()
        assertEquals(3, blocks.size)
        val restored = app.solstone.core.identity.ClientCredential(
            privateKeyPem = blocks[0],
            clientCertPem = blocks[1],
            caChainPem = blocks.drop(2),
        )
        val server = ChosenAlertTlsServer(listOf(pki.serverDer, pki.caDer), pki.serverKeys)
        try {
            val done = server.serveOnce(ChosenAlertTlsServer.Ending.AlertAfterClientFinished(49))
            val result = dialDirect(server.port, restored, RecordingVerdicts())
            ChosenAlertTlsServer.await(done)
            assertEquals(HandshakeFailure.TLS_ACCESS_DENIED, result.failure)
            assertEquals(49, result.alertCode)
        } finally {
            server.close()
        }
    }

    private fun buildPairLinkParityVectors(): List<Triple<String, String, Boolean>> {
        val out = mutableListOf<Triple<String, String, Boolean>>()
        val nonce = ByteArray(16) { (0x10 + it).toByte() }
        val caFp = ByteArray(16) { (0xa0 + it).toByte() }
        val relayS = ByteArray(8) { (0x20 + it).toByte() }

        fun v04(ip: ByteArray, port: Int): String {
            val b = ByteArray(40)
            b[0] = 0x04
            b[1] = 0x01
            ip.copyInto(b, 2)
            b[6] = ((port shr 8) and 0xff).toByte()
            b[7] = (port and 0xff).toByte()
            nonce.copyInto(b, 8)
            caFp.copyInto(b, 24)
            return "https://go.solstone.app/p#${encodeCrockford(b)}"
        }

        fun v05(ips: List<ByteArray>, port: Int, addrType: Int = 1): String {
            val b = ByteArray(37 + 4 * ips.size)
            b[0] = 0x05
            b[1] = addrType.toByte()
            b[2] = ips.size.toByte()
            b[3] = ((port shr 8) and 0xff).toByte()
            b[4] = (port and 0xff).toByte()
            ips.forEachIndexed { idx, ip -> ip.copyInto(b, 5 + 4 * idx) }
            nonce.copyInto(b, 5 + 4 * ips.size)
            caFp.copyInto(b, 5 + 4 * ips.size + 16)
            return "https://go.solstone.app/p#${encodeCrockford(b)}"
        }

        fun v06(origin: String?, fpTag: Int = 0x01): String {
            val originBytes = origin?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val b = ByteArray(27 + originBytes.size)
            b[0] = 0x06
            relayS.copyInto(b, 1)
            b[9] = fpTag.toByte()
            caFp.copyInto(b, 10)
            b[26] = originBytes.size.toByte()
            originBytes.copyInto(b, 27)
            return "https://go.solstone.app/p#${encodeCrockford(b)}"
        }

        // 1..15: Valid v04 direct links (RFC1918, CGNAT, link-local, loopback, public, port 0 normalization, lowercase)
        val validIps = listOf(
            "10.0.0.1" to byteArrayOf(10, 0, 0, 1),
            "10.255.255.254" to byteArrayOf(10, 255.toByte(), 255.toByte(), 254.toByte()),
            "172.16.0.1" to byteArrayOf(172.toByte(), 16, 0, 1),
            "172.31.255.254" to byteArrayOf(172.toByte(), 31, 255.toByte(), 254.toByte()),
            "192.168.1.50" to byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
            "100.64.0.1" to byteArrayOf(100, 64, 0, 1),
            "127.0.0.1" to byteArrayOf(127, 0, 0, 1),
            "169.254.1.1" to byteArrayOf(169.toByte(), 254.toByte(), 1, 1),
            "192.0.2.42" to byteArrayOf(192.toByte(), 0, 2, 42),
            "198.51.100.10" to byteArrayOf(198.toByte(), 51, 100, 10),
            "203.0.113.5" to byteArrayOf(203.toByte(), 0, 113, 5),
        )
        validIps.forEach { (name, ip) -> out += Triple("v04-valid-$name", v04(ip, 7657), true) }
        out += Triple("v04-port-0-norm", v04(byteArrayOf(10, 0, 0, 5), 0), true)
        out += Triple("v04-port-443", v04(byteArrayOf(10, 0, 0, 6), 443), true)
        out += Triple("v04-port-65535", v04(byteArrayOf(10, 0, 0, 7), 65535), true)
        out += Triple(
            "v04-lowercase-fragment",
            v04(byteArrayOf(10, 0, 0, 9), 7657).let {
                it.substringBefore('#') + "#" + it.substringAfter('#').lowercase()
            },
            true,
        )

        // 16..27: Disallowed IPv4 ranges & length errors on v04 (0.0.0.0/8, 224.0.0.0/3, surplus byte)
        val disallowedIps = listOf(
            "0.0.0.0" to byteArrayOf(0, 0, 0, 0),
            "0.1.2.3" to byteArrayOf(0, 1, 2, 3),
            "224.0.0.1" to byteArrayOf(224.toByte(), 0, 0, 1),
            "224.0.0.251" to byteArrayOf(224.toByte(), 0, 0, 251.toByte()),
            "239.255.255.250" to byteArrayOf(239.toByte(), 255.toByte(), 255.toByte(), 250.toByte()),
            "240.0.0.1" to byteArrayOf(240.toByte(), 0, 0, 1),
            "250.1.2.3" to byteArrayOf(250.toByte(), 1, 2, 3),
            "255.255.255.255" to byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte()),
        )
        disallowedIps.forEach { (name, ip) -> out += Triple("v04-disallowed-$name", v04(ip, 7657), false) }
        out += Triple("v04-trailing-byte", "https://go.solstone.app/p#${encodeCrockford(ByteArray(41).also { it[0] = 4; it[1] = 1; it[2] = 10 })}", false)
        out += Triple("v05-mixed-disallowed-multicast", v05(listOf(byteArrayOf(10, 0, 0, 2), byteArrayOf(224.toByte(), 0, 0, 1)), 7657), false)
        out += Triple("v05-mixed-disallowed-broadcast", v05(listOf(byteArrayOf(10, 0, 0, 2), byteArrayOf(255.toByte(), 255.toByte(), 255.toByte(), 255.toByte())), 7657), false)
        out += Triple("v05-mixed-disallowed-zero", v05(listOf(byteArrayOf(10, 0, 0, 2), byteArrayOf(0, 0, 0, 0)), 7657), false)

        // 28..37: Valid v05 multi-candidate (1..4 candidates, duplicates coalesced, port 0)
        out += Triple("v05-1-cand", v05(listOf(byteArrayOf(10, 0, 0, 1)), 7657), true)
        out += Triple("v05-2-cand", v05(listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(192.toByte(), 168.toByte(), 1, 2)), 7657), true)
        out += Triple("v05-3-cand", v05(listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(10, 0, 0, 2), byteArrayOf(10, 0, 0, 3)), 7657), true)
        out += Triple("v05-4-cand", v05(listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(10, 0, 0, 2), byteArrayOf(10, 0, 0, 3), byteArrayOf(10, 0, 0, 4)), 7657), true)
        out += Triple("v05-dup-coalesce", v05(listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(10, 0, 0, 2), byteArrayOf(10, 0, 0, 1)), 7657), true)
        out += Triple("v05-all-same-dup", v05(listOf(byteArrayOf(10, 0, 0, 5), byteArrayOf(10, 0, 0, 5)), 7657), true)
        out += Triple("v05-port-0-norm", v05(listOf(byteArrayOf(10, 0, 0, 1), byteArrayOf(10, 0, 0, 2)), 0), true)
        out += Triple("v05-public-and-lan", v05(listOf(byteArrayOf(192.toByte(), 0, 2, 10), byteArrayOf(192.toByte(), 168.toByte(), 0, 10)), 8443), true)
        out += Triple("v05-loopback-cand", v05(listOf(byteArrayOf(127, 0, 0, 1), byteArrayOf(127, 0, 0, 2)), 7657), true)
        out += Triple("v05-crockford-il-aliases", v05(listOf(byteArrayOf(10, 0, 0, 1)), 7657).replace('1', 'i').replace('0', 'o'), true)

        // 38..45: Invalid v05 counts / address types
        out += Triple("v05-count-0", v05(emptyList(), 7657), false)
        out += Triple("v05-count-5", v05((1..5).map { byteArrayOf(10, 0, 0, it.toByte()) }, 7657), false)
        out += Triple("v05-count-8", v05((1..8).map { byteArrayOf(10, 0, 0, it.toByte()) }, 7657), false)
        out += Triple("v05-bad-addrtype-0", v05(listOf(byteArrayOf(10, 0, 0, 1)), 7657, addrType = 0), false)
        out += Triple("v05-bad-addrtype-2", v05(listOf(byteArrayOf(10, 0, 0, 1)), 7657, addrType = 2), false)
        out += Triple("v05-bad-addrtype-ff", v05(listOf(byteArrayOf(10, 0, 0, 1)), 7657, addrType = 0xff), false)
        out += Triple("v05-truncated", "https://go.solstone.app/p#${encodeCrockford(byteArrayOf(0x05, 0x01, 0x01, 0x1d, 0xe9.toByte()))}", false)
        out += Triple("v05-trailing-byte", "https://go.solstone.app/p#${encodeCrockford(ByteArray(42).also { it[0] = 5; it[1] = 1; it[2] = 1; it[5] = 10 })}", false)

        // 46..54: Valid v06 relay links
        out += Triple("v06-default-origin", v06(null), true)
        out += Triple("v06-explicit-default", v06("https://link.solstone.app"), true)
        out += Triple("v06-custom-https", v06("https://relay.example.com"), true)
        out += Triple("v06-custom-port", v06("https://relay.example.com:8443"), true)
        out += Triple("v06-custom-port-443", v06("https://relay.example.com:443"), true)
        out += Triple("v06-ipv4-origin", v06("https://192.0.2.50:8443"), true)
        out += Triple("v06-ipv6-origin", v06("https://[2001:db8::1]:8443"), true)
        out += Triple("v06-uppercase-host", v06("https://RELAY.EXAMPLE.COM:8443"), true)
        out += Triple("v06-alabel-origin", v06("https://xn--9ca.example:8443"), true)

        // 55..67: Invalid v06 relay links (non-HTTPS, trailing slash, path, query, userinfo, bad tag, truncated)
        out += Triple("v06-http-origin", v06("http://relay.example.com"), false)
        out += Triple("v06-ws-origin", v06("ws://relay.example.com"), false)
        out += Triple("v06-wss-origin", v06("wss://relay.example.com"), false)
        out += Triple("v06-trailing-slash", v06("https://relay.example.com/"), false)
        out += Triple("v06-path", v06("https://relay.example.com/path"), false)
        out += Triple("v06-query", v06("https://relay.example.com?a=1"), false)
        out += Triple("v06-fragment", v06("https://relay.example.com#frag"), false)
        out += Triple("v06-userinfo", v06("https://user@relay.example.com"), false)
        out += Triple("v06-empty-host", v06("https://:8443"), false)
        out += Triple("v06-port-0", v06("https://relay.example.com:0"), false)
        out += Triple("v06-bad-tag-0", v06(null, fpTag = 0x00), false)
        out += Triple("v06-bad-tag-2", v06(null, fpTag = 0x02), false)
        out += Triple("v06-truncated", "https://go.solstone.app/p#${encodeCrockford(ByteArray(20).also { it[0] = 0x06; it[9] = 0x01 })}", false)

        // 68..73: Envelope / version / Crockford syntax errors
        out += Triple("empty-string", "", false)
        out += Triple("empty-fragment", "https://go.solstone.app/p#", false)
        out += Triple("unsupported-v03", "https://go.solstone.app/p#${encodeCrockford(ByteArray(39).also { it[0] = 0x03 })}", false)
        out += Triple("unsupported-v07", "https://go.solstone.app/p#${encodeCrockford(ByteArray(39).also { it[0] = 0x07 })}", false)
        out += Triple("invalid-symbol-U", "https://go.solstone.app/p#UUUUUUUU", false)
        out += Triple("non-zero-padding", "https://go.solstone.app/p#01", false)

        return out
    }

    private fun readTlsRecord(input: java.io.InputStream): ByteArray? {
        val header = ByteArray(5)
        var off = 0
        while (off < 5) {
            val n = input.read(header, off, 5 - off)
            if (n < 0) return null
            off += n
        }
        val length = ((header[3].toInt() and 0xff) shl 8) or (header[4].toInt() and 0xff)
        val body = ByteArray(length)
        off = 0
        while (off < length) {
            val n = input.read(body, off, length - off)
            if (n < 0) return null
            off += n
        }
        return body
    }

    private fun parseClientHelloExtensions(handshake: ByteArray): Map<Int, ByteArray> {
        assertEquals(0x01, handshake[0].toInt() and 0xff, "expected ClientHello handshake type 0x01")
        var pos = 4 // type(1) + len(3)
        pos += 2 // legacy_version
        pos += 32 // random
        val sessionIdLen = handshake[pos].toInt() and 0xff
        pos += 1 + sessionIdLen
        val cipherSuitesLen = ((handshake[pos].toInt() and 0xff) shl 8) or (handshake[pos + 1].toInt() and 0xff)
        pos += 2 + cipherSuitesLen
        val compLen = handshake[pos].toInt() and 0xff
        pos += 1 + compLen
        val extTotalLen = ((handshake[pos].toInt() and 0xff) shl 8) or (handshake[pos + 1].toInt() and 0xff)
        pos += 2
        val end = pos + extTotalLen
        val map = LinkedHashMap<Int, ByteArray>()
        while (pos + 4 <= end) {
            val extType = ((handshake[pos].toInt() and 0xff) shl 8) or (handshake[pos + 1].toInt() and 0xff)
            val extLen = ((handshake[pos + 2].toInt() and 0xff) shl 8) or (handshake[pos + 3].toInt() and 0xff)
            pos += 4
            map[extType] = handshake.copyOfRange(pos, pos + extLen)
            pos += extLen
        }
        return map
    }

    private fun parseUint16List(data: ByteArray, offset: Int): List<Int> {
        val out = mutableListOf<Int>()
        var i = offset
        while (i + 1 < data.size) {
            out += ((data[i].toInt() and 0xff) shl 8) or (data[i + 1].toInt() and 0xff)
            i += 2
        }
        return out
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

    private class MemoryRecords : RefusalRecordStore {
        private var record: RefusalRecord? = null
        override fun read(): RefusalRecordRead = record?.let { RefusalRecordRead.Present(it) } ?: RefusalRecordRead.Absent
        override fun write(record: RefusalRecord) {
            this.record = record
        }
    }
}
