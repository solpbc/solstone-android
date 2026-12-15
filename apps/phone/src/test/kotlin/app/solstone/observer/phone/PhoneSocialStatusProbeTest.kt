// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DialEventLog
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HandshakeGuard
import app.solstone.core.pl.HandshakeRefusalTracker
import app.solstone.core.pl.HandshakeStop
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.REFUSAL_LIMIT
import app.solstone.core.pl.REFUSAL_SPACING_MILLIS
import app.solstone.core.pl.RefusalRecord
import app.solstone.core.pl.UnknownJournalException
import app.solstone.core.pl.UnknownJournalSightings
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.FilePairingRefusalStore
import app.solstone.platform.identity.file.FileRefusalRecordStore
import app.solstone.platform.identity.file.SecretProtector
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.cert.CertificateException
import java.util.concurrent.Executor
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException

class PhoneSocialStatusProbeTest {
    private val passThroughProtector = object : SecretProtector {
        override fun protect(plaintext: ByteArray): ByteArray = plaintext
        override fun unprotect(wrapped: ByteArray): ByteArray = wrapped
    }

    private class RecordingClient(
        private val responder: () -> HttpResponse,
    ) : PlHttpClient {
        var method: String? = null
        var path: String? = null
        var headers: Map<String, String> = emptyMap()
        var body: ByteArray? = null
        var maxResponseBytes: Int = -1

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            this.method = method
            this.path = path
            this.headers = headers
            this.body = body
            this.maxResponseBytes = maxResponseBytes
            return responder()
        }
    }

    private class RecordingCloseableClient(
        private val responder: (String, String) -> HttpResponse,
    ) : PlHttpClient, Closeable {
        val requestedPaths = mutableListOf<String>()
        var closed = false

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            requestedPaths += path
            return responder(method, path)
        }

        override fun close() {
            closed = true
        }
    }

    private class ProbeHarness(
        private val dir: File,
        private val protector: SecretProtector,
        val directEndpoint: DirectEndpoint? = DirectEndpoint("192.0.2.1", 7657),
        val relayOrigin: String? = "https://link.solstone.app",
        val deviceToken: String? = "tok-1",
        val initialState: IdentityState = IdentityState.PAIRED,
        installPairing: Boolean = true,
    ) : Closeable {
        var now: Long = 1_700_000_000_000L
        val logLines = mutableListOf<String>()
        val sightings = UnknownJournalSightings(
            derive = { error("mark derivation not expected") },
            executor = Executor { it.run() },
        )
        val dialEvents = DialEventLog(sightings) { logLines += it }
        val graph = FilePairingGraph(
            identityFile = File(dir, "identity.tsv"),
            credentialFile = File(dir, "credential.pem"),
            endpointFile = File(dir, "endpoint.txt"),
            commitMarkerFile = File(dir, "pairing.commit"),
            protector = protector,
        )
        val recordStore = FileRefusalRecordStore(File(dir, "handshake_refusal.json"))
        val refusalStore = FilePairingRefusalStore(File(dir, "pairing_refusal.json"))
        val tracker = HandshakeRefusalTracker(recordStore, { now }, { now })
        val guard = HandshakeGuard(tracker, graph, refusalStore)
        val pairing = PairingGeneration(HOME_ID, CLIENT_FP)
        val credential = ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )

        init {
            if (installPairing) {
                val home = PairedHome(
                    instanceId = HOME_ID,
                    homeLabel = "Home",
                    relayOrigin = relayOrigin,
                    caChainFingerprint = "sha256:ca",
                    clientCertFingerprint = CLIENT_FP,
                    observerHandle = "obs-1",
                    deviceToken = deviceToken,
                    expiresAt = null,
                    state = initialState,
                )
                val res = graph.installOrReplace(
                    home = home,
                    credential = credential,
                    directEndpoint = directEndpoint,
                    isDirectAssociated = directEndpoint != null,
                )
                assertTrue(res is GraphMutationResult.Applied, "install failed: $res")
            }
        }

        fun state(): IdentityState =
            (graph.currentSnapshot() as PairingGraphSnapshot.Committed).home.state

        fun seedRefusals(count: Int) {
            repeat(count) { i ->
                now += REFUSAL_SPACING_MILLIS + 1_000L
                val stop = tracker.failed(CLIENT_FP, HandshakeFailure.TLS_REFUSED)
                assertNull(stop, "unexpected stop on refusal ${i + 1}")
            }
            assertEquals(count, tracker.current(CLIENT_FP)?.refusals)
        }

        override fun close() {
            dir.deleteRecursively()
        }
    }

    private fun withHarness(
        directEndpoint: DirectEndpoint? = DirectEndpoint("192.0.2.1", 7657),
        relayOrigin: String? = "https://link.solstone.app",
        deviceToken: String? = "tok-1",
        initialState: IdentityState = IdentityState.PAIRED,
        installPairing: Boolean = true,
        block: (ProbeHarness) -> Unit,
    ) {
        val dir = Files.createTempDirectory("social-status-probe-test").toFile()
        ProbeHarness(
            dir = dir,
            protector = passThroughProtector,
            directEndpoint = directEndpoint,
            relayOrigin = relayOrigin,
            deviceToken = deviceToken,
            initialState = initialState,
            installPairing = installPairing,
        ).use(block)
    }

    private fun supportedClient(): RecordingCloseableClient = RecordingCloseableClient { _, path ->
        when (path) {
            SOCIAL_STATUS_PATH -> HttpResponse(
                status = 200,
                headers = mapOf("content-type" to "application/json"),
                body = """{"built":true,"signed_in":true}""".toByteArray(Charsets.UTF_8),
            )
            else -> HttpResponse(200, emptyMap(), """{"v":2,"endpoints":[]}""".toByteArray(Charsets.UTF_8))
        }
    }

    @Test
    fun probeSendsGetNoCacheAndSixtyFourKibCap() {
        val client = RecordingClient {
            HttpResponse(
                status = 200,
                headers = mapOf("content-type" to "application/json"),
                body = """{"built":true,"signed_in":false}""".toByteArray(Charsets.UTF_8),
            )
        }

        val result = probeSocialStatus(client)

        assertEquals(SocialStatusProbeResult.Supported, result)
        assertEquals("GET", client.method)
        assertEquals(SOCIAL_STATUS_PATH, client.path)
        assertEquals("no-cache", client.headers["Cache-Control"])
        assertEquals("application/json", client.headers["Accept"])
        assertNull(client.body)
        assertEquals(64 * 1024, client.maxResponseBytes)
    }

    @Test
    fun classifies200ValidJsonAsSupportedAndNonJsonAsUnreachable() {
        assertEquals(
            SocialStatusProbeResult.Supported,
            classifySocialStatusResponse(200, """{"built":true,"signed_in":true}"""),
        )
        assertEquals(
            SocialStatusProbeResult.Supported,
            classifySocialStatusResponse(200, "{}"),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            classifySocialStatusResponse(200, "<!doctype html><html></html>"),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            classifySocialStatusResponse(200, ""),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            classifySocialStatusResponse(200, "[1,2,3]"),
        )
    }

    @Test
    fun classifies404And501AsNeedsUpdate() {
        assertEquals(
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate),
            probeSocialStatus(RecordingClient { HttpResponse(404, emptyMap(), ByteArray(0)) }),
        )
        assertEquals(
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate),
            probeSocialStatus(RecordingClient { HttpResponse(501, emptyMap(), ByteArray(0)) }),
        )
    }

    @Test
    fun classifies302AsNotReadyWithoutFollowingRedirect() {
        val client = RecordingClient {
            HttpResponse(302, mapOf("location" to "/init"), ByteArray(0))
        }
        assertEquals(
            SocialStatusProbeResult.Held(JoinHeldReason.NotReady),
            probeSocialStatus(client),
        )
    }

    @Test
    fun classifiesServerAndOtherStatusesAsUnreachable() {
        listOf(500, 502, 503, 504, 401, 403, 301, 204).forEach { status ->
            assertEquals(
                SocialStatusProbeResult.Unreachable,
                classifySocialStatusResponse(status, "{}"),
                "status=$status",
            )
        }
    }

    @Test
    fun classifiesTransportAndTimeoutErrorsAsUnreachable() {
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            probeSocialStatus(RecordingClient { throw IOException("offline") }),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            probeSocialStatus(RecordingClient { throw SocketTimeoutException("timeout") }),
        )
    }

    @Test
    fun joinHeldCatalogKeysResolveForAllReasonsAndStatusLines() {
        val reasonKeys = JoinHeldReason.entries.flatMap { reason ->
            listOf(joinHeldTitleKey(reason), joinHeldBodyKey(reason))
        }
        val statusKeys = JoinHeldStatusLine.entries.map(::joinHeldStatusKey)
        val buttonKeys = listOf(
            "android.journal.join.held.try.again",
            "android.journal.join.held.open.journal",
            "android.journal.join.held.discard",
            "android.journal.join.held.save.failed",
            "android.journal.join.held.cleanup.failed",
        )
        val allKeys = (reasonKeys + statusKeys + buttonKeys).distinct()
        assertEquals(14, allKeys.size)
        allKeys.forEach { key ->
            assertTrue(key.startsWith("android.journal.join.held."), key)
            assertTrue(phoneText(key).isNotBlank(), key)
        }
    }

    @Test
    fun preDialGateIsolatesAbsentUnconfirmedRevokedRefusedAndStoppedWithSplitStateHeal() {
        // 1. Absent snapshot -> Unreachable, 0 dials.
        withHarness(installPairing = false) { h ->
            var opens = 0
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ -> opens++; supportedClient() },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(0, opens)
        }

        // 2. Unconfirmed fingerprint while PAIRED, not refused, not stopped -> Unreachable, 0 dials.
        withHarness { h ->
            var opens = 0
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { it != CLIENT_FP },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ -> opens++; supportedClient() },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(0, opens)
        }

        // 3. REVOKED state with handshakeGuard = null (isolating explicit REVOKED branch) -> PairingStopped, 0 dials.
        withHarness(initialState = IdentityState.REVOKED) { h ->
            var opens = 0
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = null,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ -> opens++; supportedClient() },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(0, opens)
        }

        // 4. refused(pairing) == true while PAIRED, confirmed, no tracker stop -> PairingStopped, 0 dials.
        withHarness { h ->
            var opens = 0
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { true },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ -> opens++; supportedClient() },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(0, opens)
        }

        // 5. Persisted stop in FileRefusalRecordStore while FilePairingGraph stays PAIRED & refused == false.
        withHarness { h ->
            h.recordStore.write(
                RefusalRecord(
                    credential = CLIENT_FP,
                    refusals = 0,
                    lastCountedAtMillis = null,
                    stop = HandshakeStop.TLS_ACCESS_DENIED,
                ),
            )
            assertEquals(IdentityState.PAIRED, h.state())
            var opens = 0
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ -> opens++; supportedClient() },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(0, opens)
            assertEquals(IdentityState.REVOKED, h.state())
        }

        // 6. Split-state heal: persisted stop + refused == true while FilePairingGraph is still PAIRED.
        // stopped() runs before refused(), healing FilePairingGraph to REVOKED.
        withHarness { h ->
            h.recordStore.write(
                RefusalRecord(
                    credential = CLIENT_FP,
                    refusals = 0,
                    lastCountedAtMillis = null,
                    stop = HandshakeStop.TLS_ACCESS_DENIED,
                ),
            )
            assertEquals(IdentityState.PAIRED, h.state())
            var opens = 0
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { true },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ -> opens++; supportedClient() },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(0, opens)
            assertEquals(IdentityState.REVOKED, h.state())
        }
    }

    @Test
    fun staleLanUnknownJournalAndBareSslWalkToRelayAndRecordSighting() {
        // 1. UnknownJournalException wrapping SSLHandshakeException(CertificateException) walks to relay & records sighting.
        withHarness { h ->
            val attempts = mutableListOf<String>()
            val relayClient = supportedClient()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    when (lease) {
                        is PairingLease.Direct -> {
                            val ssl = SSLHandshakeException("untrusted").apply {
                                initCause(CertificateException("wrong ca"))
                            }
                            throw UnknownJournalException("192.0.2.1:7657", "journal-other", ssl)
                        }
                        is PairingLease.Relay -> relayClient
                    }
                },
            )
            assertEquals(SocialStatusProbeResult.Supported, res)
            assertEquals(listOf("Direct", "Relay"), attempts)
            assertTrue(relayClient.closed)
            assertEquals(IdentityState.PAIRED, h.state())
            assertEquals(0, h.tracker.current(CLIENT_FP)?.refusals ?: 0)
            assertTrue(
                h.logLines.any { it.contains("outcome=unknown-journal") && it.contains("claimed-journal=journal-other") },
                "expected unknown-journal dial log, got: ${h.logLines}",
            )
            val recorded = h.sightings.current()
            assertEquals(1, recorded.size)
            assertEquals("192.0.2.1:7657", recorded[0].address)
            assertEquals("journal-other", recorded[0].claimedJournalId)
        }

        // 2. Bare non-verdict SSLException at direct leg also walks to relay.
        withHarness { h ->
            val attempts = mutableListOf<String>()
            val relayClient = supportedClient()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    when (lease) {
                        is PairingLease.Direct -> throw SSLException("pre-finished alert")
                        is PairingLease.Relay -> relayClient
                    }
                },
            )
            assertEquals(SocialStatusProbeResult.Supported, res)
            assertEquals(listOf("Direct", "Relay"), attempts)
            assertTrue(relayClient.closed)
        }

        // 3. Relay leg UnknownJournalException with valid HTTPS relayOrigin records relay sighting (address == null).
        withHarness(directEndpoint = null) { h ->
            val attempts = mutableListOf<String>()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    throw UnknownJournalException(null, "journal-relay-other")
                },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(listOf("Relay"), attempts)
            assertTrue(
                h.logLines.any { it.contains("outcome=unknown-journal") && it.contains("claimed-journal=journal-relay-other") },
                "expected relay unknown-journal dial log, got: ${h.logLines}",
            )
            val recorded = h.sightings.current()
            assertEquals(1, recorded.size)
            assertNull(recorded[0].address)
            assertEquals("journal-relay-other", recorded[0].claimedJournalId)
        }

        // 4. Relay leg with unparseable relayOrigin returns Unreachable without recording sighting or log line.
        withHarness(directEndpoint = null) { h ->
            val baseCommitted = h.graph.currentSnapshot() as PairingGraphSnapshot.Committed
            val badOrigin = "http://not-https.invalid"
            val badCommitted = baseCommitted.copy(
                home = baseCommitted.home.copy(relayOrigin = badOrigin),
                relayLiveEligible = true,
            )
            val badOriginPublisher = object : PairingPublisher by h.graph {
                override fun currentSnapshot(): PairingGraphSnapshot = badCommitted
                override fun acquireDirectLeases(): List<PairingLease.Direct> = emptyList()
                override fun acquireRelayLease(): PairingLease.Relay =
                    PairingLease.Relay(badCommitted, h.credential, badOrigin, badCommitted.home.instanceId, "tok-1")
                override fun validateLease(lease: PairingLease): Boolean = true
            }
            val attempts = mutableListOf<String>()
            val res = probePairedSocialStatusWithGate(
                publisher = badOriginPublisher,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    throw UnknownJournalException(null, "journal-relay-other")
                },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(listOf("Relay"), attempts)
            assertTrue(h.sightings.current().isEmpty())
            assertTrue(h.logLines.none { it.contains("outcome=unknown-journal") })
        }
    }

    @Test
    fun eagerRefusalOnOpenLeaseClientStopsWalkAndFeedsHandshakeGuard() {
        // 1. Alert 49 stops walk (no relay), revokes pairing, marks refusal store, and blocks subsequent probe.
        withHarness { h ->
            val attempts = mutableListOf<String>()
            val first = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    throw JournalRefusalException(HandshakeFailure.TLS_ACCESS_DENIED, 49)
                },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, first)
            assertEquals(listOf("Direct"), attempts)
            assertEquals(IdentityState.REVOKED, h.state())
            assertTrue(h.refusalStore.refusedFor(h.pairing))

            val second = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    supportedClient()
                },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, second)
            assertEquals(listOf("Direct"), attempts)
        }

        // 2. Alert 46 stops walk (no relay), keeps PAIRED, neither counts nor stops.
        withHarness { h ->
            val attempts = mutableListOf<String>()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    throw JournalRefusalException(HandshakeFailure.TLS_CERTIFICATE_UNKNOWN, 46)
                },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(listOf("Direct"), attempts)
            assertEquals(IdentityState.PAIRED, h.state())
            assertEquals(0, h.tracker.current(CLIENT_FP)?.refusals ?: 0)
            assertFalse(h.refusalStore.refusedFor(h.pairing))
        }

        // 3. Sub-limit alert 80 stops walk (no relay), increments shared refusal count to 1, stays PAIRED.
        withHarness { h ->
            val attempts = mutableListOf<String>()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    throw JournalRefusalException(HandshakeFailure.TLS_REFUSED, 80)
                },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(listOf("Direct"), attempts)
            assertEquals(IdentityState.PAIRED, h.state())
            assertEquals(1, h.tracker.current(CLIENT_FP)?.refusals)
            assertFalse(h.refusalStore.refusedFor(h.pairing))
        }

        // 4. REFUSAL_LIMIT exhaustion on 7th counted alert 80 -> PairingStopped, REVOKED, no relay dial.
        withHarness { h ->
            h.seedRefusals(REFUSAL_LIMIT - 1)
            h.now += REFUSAL_SPACING_MILLIS + 1_000L
            val attempts = mutableListOf<String>()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    throw JournalRefusalException(HandshakeFailure.TLS_REFUSED, 80)
                },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(listOf("Direct"), attempts)
            assertEquals(IdentityState.REVOKED, h.state())
            assertTrue(h.refusalStore.refusedFor(h.pairing))
            assertEquals(HandshakeStop.REFUSALS_EXHAUSTED, h.tracker.stop(CLIENT_FP))
        }

        // 5. Listener-only refusal (verdictListener.onRefused called, plain IOException thrown) stops walk.
        withHarness { h ->
            val attempts = mutableListOf<String>()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, listener ->
                    attempts += lease.javaClass.simpleName
                    listener.onRefused(JournalRefusalException(HandshakeFailure.TLS_REFUSED, 80))
                    throw IOException("aborted after refusal")
                },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertEquals(listOf("Direct"), attempts)
            assertEquals(1, h.tracker.current(CLIENT_FP)?.refusals)
            assertEquals(IdentityState.PAIRED, h.state())
        }
    }

    @Test
    fun firstReadRefusalDuringRefreshDirectEndpointsAndProbeSocialStatusFeedsHandshakeGuard() {
        // 1. Alert 49 during refreshDirectEndpoints on non-loopback direct endpoint -> PairingStopped, no social status call.
        withHarness(directEndpoint = DirectEndpoint("192.0.2.1", 7657)) { h ->
            val attempts = mutableListOf<String>()
            var openedClient: RecordingCloseableClient? = null
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, listener ->
                    attempts += lease.javaClass.simpleName
                    RecordingCloseableClient { _, path ->
                        if (path == "/app/network/local-endpoints") {
                            val err = JournalRefusalException(HandshakeFailure.TLS_ACCESS_DENIED, 49)
                            listener.onRefused(err)
                            throw err
                        }
                        error("unexpected request after refusal: $path")
                    }.also { openedClient = it }
                },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(listOf("Direct"), attempts)
            assertEquals(IdentityState.REVOKED, h.state())
            assertTrue(openedClient!!.closed)
            assertEquals(listOf("/app/network/local-endpoints"), openedClient!!.requestedPaths)
            assertFalse(openedClient!!.requestedPaths.contains(SOCIAL_STATUS_PATH))
        }

        // 2. Non-stop alert 46 and sub-limit alert 80 during refreshDirectEndpoints (pairingRevision unchanged so
        // openPairingClient returns client -> directly exercises post-open attempt.decided && attempt.refusal != null).
        listOf(
            Triple(HandshakeFailure.TLS_CERTIFICATE_UNKNOWN, 46, 0),
            Triple(HandshakeFailure.TLS_REFUSED, 80, 1),
        ).forEach { (failure, code, expectedRefusals) ->
            withHarness(directEndpoint = DirectEndpoint("192.0.2.1", 7657)) { h ->
                val attempts = mutableListOf<String>()
                var openedClient: RecordingCloseableClient? = null
                val res = probePairedSocialStatusWithGate(
                    publisher = h.graph,
                    confirmed = { true },
                    refused = { h.refusalStore.refusedFor(it) },
                    handshakeGuard = h.guard,
                    dialEvents = h.dialEvents,
                    openLeaseClient = { lease, listener ->
                        attempts += lease.javaClass.simpleName
                        RecordingCloseableClient { _, path ->
                            if (path == "/app/network/local-endpoints") {
                                val err = JournalRefusalException(failure, code)
                                listener.onRefused(err)
                                throw err
                            }
                            error("SOCIAL_STATUS_PATH must not be requested after refusal ($code): $path")
                        }.also { openedClient = it }
                    },
                )
                assertEquals(SocialStatusProbeResult.Unreachable, res, "code=$code")
                assertEquals(listOf("Direct"), attempts, "code=$code")
                assertEquals(IdentityState.PAIRED, h.state(), "code=$code")
                assertEquals(expectedRefusals, h.tracker.current(CLIENT_FP)?.refusals ?: 0, "code=$code")
                assertTrue(openedClient!!.closed, "code=$code")
                assertEquals(listOf("/app/network/local-endpoints"), openedClient!!.requestedPaths, "code=$code")
                assertFalse(openedClient!!.requestedPaths.contains(SOCIAL_STATUS_PATH), "code=$code")
            }
        }

        // 3. First read during probeSocialStatus on loopback (refreshDirectEndpoints skipped), WITHOUT invoking
        // verdictListener.onRefused -> attempt.legFailed(e) revokes pairing and returns PairingStopped.
        withHarness(directEndpoint = DirectEndpoint("127.0.0.1", 7657), relayOrigin = null, deviceToken = null) { h ->
            var openedClient: RecordingCloseableClient? = null
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { h.refusalStore.refusedFor(it) },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ ->
                    RecordingCloseableClient { _, path ->
                        if (path == SOCIAL_STATUS_PATH) {
                            throw JournalRefusalException(HandshakeFailure.TLS_ACCESS_DENIED, 49)
                        }
                        error("unexpected path on loopback: $path")
                    }.also { openedClient = it }
                },
            )
            assertEquals(SocialStatusProbeResult.PairingStopped, res)
            assertEquals(IdentityState.REVOKED, h.state())
            assertTrue(h.refusalStore.refusedFor(h.pairing))
            assertTrue(openedClient!!.closed)
            assertEquals(listOf(SOCIAL_STATUS_PATH), openedClient!!.requestedPaths)
            assertFalse(openedClient!!.requestedPaths.contains("/app/network/local-endpoints"))
        }
    }

    @Test
    fun httpAnswerClearsPriorRefusalCountAndNonVerdictIoPreservesCount() {
        // Any HTTP answer (200, 404, 500) without verdictListener.onAccepted() clears prior refusal count 1 -> 0.
        listOf(
            Triple(200, """{"built":true}""", SocialStatusProbeResult.Supported),
            Triple(404, "", SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)),
            Triple(500, "", SocialStatusProbeResult.Unreachable),
        ).forEach { (status, body, expected) ->
            withHarness(directEndpoint = DirectEndpoint("127.0.0.1", 7657), relayOrigin = null, deviceToken = null) { h ->
                h.seedRefusals(1)
                var openedClient: RecordingCloseableClient? = null
                val res = probePairedSocialStatusWithGate(
                    publisher = h.graph,
                    confirmed = { true },
                    refused = { false },
                    handshakeGuard = h.guard,
                    dialEvents = h.dialEvents,
                    openLeaseClient = { _, _ ->
                        RecordingCloseableClient { _, _ ->
                            HttpResponse(status, emptyMap(), body.toByteArray(Charsets.UTF_8))
                        }.also { openedClient = it }
                    },
                )
                assertEquals(expected, res, "status=$status")
                assertTrue(openedClient!!.closed, "status=$status")
                assertEquals(0, h.tracker.current(CLIENT_FP)?.refusals ?: 0, "status=$status")
            }
        }

        // Negative twin: non-verdict IOException on SOCIAL_STATUS_PATH keeps prior refusal count at 1.
        withHarness(directEndpoint = DirectEndpoint("127.0.0.1", 7657), relayOrigin = null, deviceToken = null) { h ->
            h.seedRefusals(1)
            var openedClient: RecordingCloseableClient? = null
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { _, _ ->
                    RecordingCloseableClient { _, _ ->
                        throw IOException("connection reset")
                    }.also { openedClient = it }
                },
            )
            assertEquals(SocialStatusProbeResult.Unreachable, res)
            assertTrue(openedClient!!.closed)
            assertEquals(1, h.tracker.current(CLIENT_FP)?.refusals)
        }
    }

    @Test
    fun cancellationPropagatesFromOpenAndRequestWithoutAlteringRefusalCount() {
        // 1. Cancellation from openLeaseClient.
        withHarness { h ->
            h.seedRefusals(1)
            assertFailsWith<CancellationException> {
                probePairedSocialStatusWithGate(
                    publisher = h.graph,
                    confirmed = { true },
                    refused = { false },
                    handshakeGuard = h.guard,
                    dialEvents = h.dialEvents,
                    openLeaseClient = { _, _ -> throw CancellationException("cancelled during open") },
                )
            }
            assertEquals(1, h.tracker.current(CLIENT_FP)?.refusals)
        }

        // 2. Cancellation from client.request on loopback (refreshDirectEndpoints skipped).
        withHarness(directEndpoint = DirectEndpoint("127.0.0.1", 7657), relayOrigin = null, deviceToken = null) { h ->
            h.seedRefusals(1)
            var openedClient: RecordingCloseableClient? = null
            assertFailsWith<CancellationException> {
                probePairedSocialStatusWithGate(
                    publisher = h.graph,
                    confirmed = { true },
                    refused = { false },
                    handshakeGuard = h.guard,
                    dialEvents = h.dialEvents,
                    openLeaseClient = { _, _ ->
                        RecordingCloseableClient { _, path ->
                            assertEquals(SOCIAL_STATUS_PATH, path)
                            throw CancellationException("cancelled during request")
                        }.also { openedClient = it }
                    },
                )
            }
            assertTrue(openedClient!!.closed)
            assertEquals(listOf(SOCIAL_STATUS_PATH), openedClient!!.requestedPaths)
            assertEquals(1, h.tracker.current(CLIENT_FP)?.refusals)
        }
    }

    @Test
    fun injectedDialEventLogOrdersLastConnectedLegFirstWithFallback() {
        withHarness { h ->
            h.dialEvents.record("link.solstone.app", 443, DialOutcome.CONNECTED, throughRelay = true)
            val attempts = mutableListOf<String>()
            val directClient = supportedClient()
            val res = probePairedSocialStatusWithGate(
                publisher = h.graph,
                confirmed = { true },
                refused = { false },
                handshakeGuard = h.guard,
                dialEvents = h.dialEvents,
                openLeaseClient = { lease, _ ->
                    attempts += lease.javaClass.simpleName
                    when (lease) {
                        is PairingLease.Relay -> throw IOException("relay unreachable")
                        is PairingLease.Direct -> directClient
                    }
                },
            )
            assertEquals(SocialStatusProbeResult.Supported, res)
            assertEquals(listOf("Relay", "Direct"), attempts)
            assertTrue(directClient.closed)
        }
    }

    private companion object {
        const val HOME_ID = "home-1"
        const val CLIENT_FP = "sha256:client-fp-1"
    }
}
