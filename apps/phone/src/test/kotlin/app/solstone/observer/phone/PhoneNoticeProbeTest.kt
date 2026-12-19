// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.push.NOTICE_TEST_PAIRED_BODY
import app.solstone.core.push.NOTICE_TEST_PATH
import app.solstone.core.push.NoticeProbe
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLHandshakeException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException

class PhoneNoticeProbeTest {
    private val validId = "0123456789abcdef0123456789abcdef"
    private val validBody = """{"v":1,"id":"$validId","requested":true}"""

    private class RecordingCloseableClient(
        private val responder: (String, String) -> HttpResponse,
    ) : PlHttpClient, Closeable {
        data class Call(
            val method: String,
            val path: String,
            val headers: Map<String, String>,
            val body: String?,
            val maxResponseBytes: Int,
        )

        val calls = mutableListOf<Call>()
        var closed = false

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            calls += Call(method, path, headers, body?.toString(Charsets.UTF_8), maxResponseBytes)
            return responder(method, path)
        }

        override fun close() {
            closed = true
        }
    }

    private class TestPairingPublisher(
        private val snapshot: PairingGraphSnapshot,
        private val directEndpoints: List<DirectEndpoint> = listOf(DirectEndpoint("127.0.0.1", 8443)),
        private val relayOrigin: String? = "https://relay.invalid",
    ) : PairingPublisher {
        private val credential = ClientCredential(
            privateKeyPem = "key",
            clientCertPem = "cert",
            caChainPem = listOf("ca"),
        )

        override fun currentSnapshot(): PairingGraphSnapshot = snapshot
        override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle = SubscriptionHandle {}
        override fun <T> withMutationBoundary(block: () -> T): T = block()
        override fun acquireDirectLease(): PairingLease.Direct? {
            val committed = snapshot as? PairingGraphSnapshot.Committed ?: return null
            val first = directEndpoints.firstOrNull() ?: return null
            return PairingLease.Direct(committed, credential, first)
        }
        override fun acquireDirectLeases(): List<PairingLease.Direct> {
            val committed = snapshot as? PairingGraphSnapshot.Committed ?: return emptyList()
            return directEndpoints.map { PairingLease.Direct(committed, credential, it) }
        }
        override fun acquireRelayLease(): PairingLease.Relay? {
            val committed = snapshot as? PairingGraphSnapshot.Committed ?: return null
            val origin = relayOrigin ?: return null
            return PairingLease.Relay(committed, credential, origin, committed.home.instanceId, "tok")
        }
        override fun validateLease(lease: PairingLease): Boolean =
            snapshot is PairingGraphSnapshot.Committed && lease.snapshot.pairing == snapshot.pairing
        override fun installOrReplace(
            home: PairedHome,
            credential: ClientCredential,
            directEndpoint: DirectEndpoint?,
            isDirectAssociated: Boolean,
            provenance: PairingProvenance,
            directEndpoints: List<DirectEndpoint>,
        ): GraphMutationResult = error("unused")
        override fun replaceDirectEndpoints(
            expected: PairingGraphSnapshot.Committed,
            endpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Applied(expected)
        override fun updateRelayAccess(
            expectedPairing: PairingGeneration,
            relayOrigin: String,
            deviceToken: String,
            expiresAt: String?,
        ): GraphMutationResult = error("unused")
        override fun revokeRelayAccess(expectedPairing: PairingGeneration): GraphMutationResult = error("unused")
        override fun forget(): GraphMutationResult = error("unused")
        override fun associateDirectIfProven(
            expectedPairing: PairingGeneration,
            endpoint: DirectEndpoint,
            proof: () -> Boolean,
        ): Boolean = true
    }

    private fun committed(
        state: IdentityState = IdentityState.PAIRED,
        fingerprint: String = "fp-1",
    ): PairingGraphSnapshot.Committed = PairingGraphSnapshot.Committed(
        sequenceNumber = 1L,
        revisions = GraphRevisions(1L, 1L, 1L),
        home = PairedHome(
            instanceId = "inst-1",
            homeLabel = "Journal",
            relayOrigin = "https://relay.invalid",
            caChainFingerprint = "ca-fp",
            clientCertFingerprint = fingerprint,
            observerHandle = "obs-1",
            deviceToken = "tok",
            expiresAt = null,
            state = state,
        ),
        hasDirectEndpoint = true,
        directAssociated = true,
        relayLiveEligible = true,
        directEndpoints = listOf(DirectEndpoint("127.0.0.1", 8443)),
    )

    @Test
    fun pairedTestPostsExactPayloadAndAcceptsValidResponseWithoutReadyPage() {
        val client = RecordingCloseableClient { method, path ->
            assertEquals("POST", method)
            assertEquals(NOTICE_TEST_PATH, path)
            HttpResponse(200, mapOf("content-type" to "application/json"), validBody.toByteArray(Charsets.UTF_8))
        }
        val publisher = TestPairingPublisher(committed())
        val ok = postPairedNoticeTestWithGate(
            publisher = publisher,
            confirmed = { it == "fp-1" },
            refused = { false },
            handshakeStopped = { false },
            openLeaseClient = { client },
        )
        assertTrue(ok)
        assertTrue(client.closed)
        val post = client.calls.single { it.path == NOTICE_TEST_PATH }
        assertEquals("POST", post.method)
        assertEquals(NOTICE_TEST_PAIRED_BODY, post.body)
        assertEquals("application/json", post.headers["Content-Type"])
        assertEquals("application/json", post.headers["Accept"])
        assertEquals("no-store", post.headers["Cache-Control"])
        assertEquals(NOTICE_PROBE_MAX_BYTES, post.maxResponseBytes)
        assertTrue(client.calls.none { it.path == NOTICE_READY_PATH || it.path == "/api/push/test" || it.path.endsWith("/view") || it.path.endsWith("/read") })
    }

    @Test
    fun pairedTestGateBlocksAbsentRevokedUnconfirmedRefusedAndStoppedWithoutOpeningClient() {
        var opened = 0
        fun run(
            snapshot: PairingGraphSnapshot = committed(),
            confirmed: (String) -> Boolean = { true },
            refused: (PairingGeneration) -> Boolean = { false },
            stopped: (PairingGeneration) -> Boolean = { false },
        ): Boolean = postPairedNoticeTestWithGate(
            publisher = TestPairingPublisher(snapshot),
            confirmed = confirmed,
            refused = refused,
            handshakeStopped = stopped,
            openLeaseClient = {
                opened += 1
                error("should not open")
            },
        )

        assertFalse(run(snapshot = PairingGraphSnapshot.Absent(1L)))
        assertFalse(run(snapshot = committed(state = IdentityState.REVOKED)))
        assertFalse(run(confirmed = { it == "other-fp" }))
        assertFalse(run(refused = { true }))
        assertFalse(run(stopped = { true }))
        assertEquals(0, opened)
    }

    @Test
    fun pairedTestStopsWalkOnTrustRefusal() {
        val attempts = mutableListOf<String>()
        val ok = postPairedNoticeTestWithGate(
            publisher = TestPairingPublisher(committed()),
            confirmed = { true },
            refused = { false },
            handshakeStopped = { false },
            openLeaseClient = { lease ->
                attempts += lease.javaClass.simpleName
                throw SSLHandshakeException("untrusted")
            },
        )
        assertFalse(ok)
        assertEquals(listOf("Direct"), attempts)
    }

    @Test
    fun pairedTestRejectsErrorsBadBodiesAndTimeoutsWithoutRetrying() {
        for (status in listOf(400, 403, 404, 409, 503)) {
            val client = RecordingCloseableClient { _, _ ->
                HttpResponse(status, emptyMap(), validBody.toByteArray(Charsets.UTF_8))
            }
            assertFalse(sendPairedNoticeTest(client), "status=$status")
            assertEquals(1, client.calls.size)
        }
        for (body in listOf(
            """{"v":1.0,"id":"$validId","requested":true}""",
            """{"v":"1","id":"$validId","requested":true}""",
            """{"v":1,"id":"${validId.dropLast(1)}","requested":true}""",
            """{"v":1,"id":"${"z".repeat(32)}","requested":true}""",
            """{"v":1,"id":"$validId","requested":false}""",
        )) {
            val client = RecordingCloseableClient { _, _ ->
                HttpResponse(200, emptyMap(), body.toByteArray(Charsets.UTF_8))
            }
            assertFalse(sendPairedNoticeTest(client), "body=$body")
            assertEquals(1, client.calls.size)
        }
        val timeoutClient = RecordingCloseableClient { _, _ -> throw SocketTimeoutException("timeout") }
        assertFalse(sendPairedNoticeTest(timeoutClient))
        assertEquals(1, timeoutClient.calls.size)

        val ioClient = RecordingCloseableClient { _, _ -> throw IOException("offline") }
        assertFalse(sendPairedNoticeTest(ioClient))
        assertEquals(1, ioClient.calls.size)

        val cancelledClient = RecordingCloseableClient { _, _ -> throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> { sendPairedNoticeTest(cancelledClient) }
    }

    @Test
    fun pairedTestFailureCatalogKeyResolvesDistinctFromLocalSettingsKey() {
        val text = phoneText("android.phone.notice.test.failed")
        assertTrue(text.isNotBlank())
        assertTrue(text != phoneText("android.shelf.couldn.t.send.test.notification"))
    }

    @Test
    fun probePairedNoticeFailsClosedOnTrustRefusalAndFallsThroughOnNonTlsIo() {
        val tlsAttempts = mutableListOf<String>()
        val refused = probePairedNoticeWithGate(
            publisher = TestPairingPublisher(committed()),
            confirmed = { true },
            refused = { false },
            handshakeStopped = { false },
            openLeaseClient = { lease ->
                tlsAttempts += lease.javaClass.simpleName
                throw SSLHandshakeException("ca pin mismatch")
            },
        )
        assertEquals(NoticeProbe.Offline, refused)
        assertEquals(listOf("Direct"), tlsAttempts)

        // Negative twin: a non-TLS IOException still walks to relay and succeeds.
        val ioAttempts = mutableListOf<String>()
        val listBody = """{"protocol_version":1,"generation":"g1","revision":1,"unread_total":0,"cursor":null,"items":[]}"""
        val relayClient = RecordingCloseableClient { _, path ->
            when (path) {
                NOTICE_LIST_PATH -> HttpResponse(200, emptyMap(), listBody.toByteArray(Charsets.UTF_8))
                NOTICE_READY_PATH -> HttpResponse(200, emptyMap(), """{"protocol_version":1}""".toByteArray(Charsets.UTF_8))
                else -> HttpResponse(200, emptyMap(), """{"endpoints":[]}""".toByteArray(Charsets.UTF_8))
            }
        }
        val probed = probePairedNoticeWithGate(
            publisher = TestPairingPublisher(committed()),
            confirmed = { true },
            refused = { false },
            handshakeStopped = { false },
            openLeaseClient = { lease ->
                ioAttempts += lease.javaClass.simpleName
                if (lease is PairingLease.Direct) throw IOException("lan unreachable")
                relayClient
            },
        )
        assertEquals(NoticeProbe.PageReady, probed)
        assertEquals(listOf("Direct", "Relay"), ioAttempts)
        assertTrue(relayClient.closed)
    }

    @Test
    fun pairingNoticeTransportReusesSessionReconnectsOnceFailsClosedAndClosesOffThread() {
        var snapshot = committed()
        val publisher = object : PairingPublisher by TestPairingPublisher(snapshot) {
            override fun currentSnapshot(): PairingGraphSnapshot = snapshot
            override fun acquireDirectLeases(): List<PairingLease.Direct> =
                TestPairingPublisher(snapshot).acquireDirectLeases()
            override fun acquireRelayLease(): PairingLease.Relay? =
                TestPairingPublisher(snapshot).acquireRelayLease()
            override fun validateLease(lease: PairingLease): Boolean =
                lease.snapshot.pairing == snapshot.pairing
        }

        val clients = mutableListOf<RecordingCloseableClient>()
        var failNextRequest = false
        val closeThread = AtomicReference<String>()
        val closedLatch = CountDownLatch(1)
        val bgClose = Executor { task ->
            Thread {
                closeThread.set(Thread.currentThread().name)
                task.run()
                closedLatch.countDown()
            }.apply { name = "test-close-thread"; isDaemon = true }.start()
        }
        val transport = PairingNoticeTransport(
            publisher = publisher,
            eligiblePairing = { snapshot.pairing },
            openLeaseClient = { _ ->
                RecordingCloseableClient { _, path ->
                    if (failNextRequest) {
                        failNextRequest = false
                        throw IOException("stale socket")
                    }
                    if (path == "/app/network/local-endpoints") {
                        HttpResponse(200, emptyMap(), """{"endpoints":[]}""".toByteArray(Charsets.UTF_8))
                    } else {
                        HttpResponse(200, emptyMap(), """{"ok":true}""".toByteArray(Charsets.UTF_8))
                    }
                }.also { clients += it }
            },
            closeExecutor = bgClose,
        )

        // Probe -> snapshot -> changes all reuse ONE openPairingClient session.
        assertEquals(200, transport.get(NOTICE_LIST_PATH).status)
        assertEquals(200, transport.get("/api/notifications?limit=50").status)
        assertEquals(200, transport.get("/api/notifications/changes?generation=g1&since=1&wait=20").status)
        assertEquals(1, clients.size)
        // Probes use 64 KiB cap; feed fetches use 512 KiB cap.
        assertEquals(NOTICE_PROBE_MAX_BYTES, clients[0].calls.first { it.path == NOTICE_LIST_PATH }.maxResponseBytes)
        assertEquals(NOTICE_FEED_MAX_BYTES, clients[0].calls.first { it.path == "/api/notifications?limit=50" }.maxResponseBytes)

        // Reused client throwing IOException evicts stale session and reconnects once transparently.
        failNextRequest = true
        assertEquals(200, transport.get("/api/notifications/changes?generation=g1&since=2&wait=20").status)
        assertEquals(2, clients.size)
        assertTrue(closedLatch.await(3, TimeUnit.SECONDS))
        assertTrue(clients[0].closed)
        assertEquals("test-close-thread", closeThread.get())

        // TLS trust refusal stops immediately on Direct leg without trying Relay.
        val tlsLegs = mutableListOf<String>()
        val tlsTransport = PairingNoticeTransport<RecordingCloseableClient>(
            publisher = TestPairingPublisher(committed()),
            eligiblePairing = { committed().pairing },
            openLeaseClient = { lease ->
                tlsLegs += lease.javaClass.simpleName
                throw SSLHandshakeException("untrusted")
            },
        )
        assertEquals(null, tlsTransport.get(NOTICE_LIST_PATH).status)
        assertEquals(listOf("Direct"), tlsLegs)

        // Cancel closes cached client off caller thread.
        val cancelClosed = CountDownLatch(1)
        val cancelThread = AtomicReference<String>()
        val cancelTransport = PairingNoticeTransport(
            publisher = publisher,
            eligiblePairing = { snapshot.pairing },
            openLeaseClient = {
                RecordingCloseableClient { _, _ ->
                    HttpResponse(200, emptyMap(), """{"endpoints":[]}""".toByteArray(Charsets.UTF_8))
                }.also { clients += it }
            },
            closeExecutor = Executor { task ->
                Thread {
                    cancelThread.set(Thread.currentThread().name)
                    task.run()
                    cancelClosed.countDown()
                }.apply { name = "test-cancel-close"; isDaemon = true }.start()
            },
        )
        assertEquals(200, cancelTransport.get(NOTICE_LIST_PATH).status)
        val cachedClient = clients.last()
        cancelTransport.cancel()
        assertTrue(cancelClosed.await(3, TimeUnit.SECONDS))
        assertTrue(cachedClient.closed)
        assertEquals("test-cancel-close", cancelThread.get())

        // Mid-walk cancel aborts remaining legs and closes any late-opened client immediately.
        val walkLegs = mutableListOf<String>()
        lateinit var midWalkTransport: PairingNoticeTransport<RecordingCloseableClient>
        val lateClientClosed = CountDownLatch(1)
        midWalkTransport = PairingNoticeTransport(
            publisher = TestPairingPublisher(committed()),
            eligiblePairing = { committed().pairing },
            openLeaseClient = { lease ->
                walkLegs += lease.javaClass.simpleName
                midWalkTransport.cancel()
                throw IOException("direct failed after cancel")
            },
        )
        assertEquals(null, midWalkTransport.get(NOTICE_LIST_PATH).status)
        assertEquals(listOf("Direct"), walkLegs)

        lateinit var lateCancelTransport: PairingNoticeTransport<RecordingCloseableClient>
        var lateClient: RecordingCloseableClient? = null
        lateCancelTransport = PairingNoticeTransport(
            publisher = TestPairingPublisher(committed()),
            eligiblePairing = { committed().pairing },
            openLeaseClient = {
                RecordingCloseableClient { _, _ ->
                    HttpResponse(200, emptyMap(), """{"endpoints":[]}""".toByteArray(Charsets.UTF_8))
                }.also {
                    lateClient = it
                    lateCancelTransport.cancel()
                }
            },
            closeExecutor = Executor { task ->
                task.run()
                lateClientClosed.countDown()
            },
        )
        assertEquals(null, lateCancelTransport.get(NOTICE_LIST_PATH).status)
        assertTrue(lateClientClosed.await(3, TimeUnit.SECONDS))
        assertTrue(lateClient?.closed == true)
    }

    @Test
    fun stepNoticeLiveCycleSeparatesBackgroundConsentAndUnpaired() {
        var unpaired = 0
        var noConsent = 0
        var background = 0
        var active = 0

        // Backgrounded with consent ON: closes transport & parks ONLY (no unpair, no consent cancel).
        assertEquals(
            app.solstone.core.push.NOTICE_PARK_MS,
            stepNoticeLiveCycle("inst\nfp", consent = true, foreground = false, { unpaired++ }, { noConsent++ }, { background++ }, { active++; 0L }),
        )
        assertEquals(0, unpaired)
        assertEquals(0, noConsent)
        assertEquals(1, background)
        assertEquals(0, active)

        // Unpaired: runs pairingChanged & parks.
        assertEquals(
            app.solstone.core.push.NOTICE_PARK_MS,
            stepNoticeLiveCycle("", consent = true, foreground = true, { unpaired++ }, { noConsent++ }, { background++ }, { active++; 0L }),
        )
        assertEquals(1, unpaired)

        // Consent OFF: runs withdrawConsent & parks.
        assertEquals(
            app.solstone.core.push.NOTICE_PARK_MS,
            stepNoticeLiveCycle("inst\nfp", consent = false, foreground = true, { unpaired++ }, { noConsent++ }, { background++ }, { active++; 0L }),
        )
        assertEquals(1, noConsent)

        // Foreground + consent + paired: runs active step.
        assertEquals(
            5_000L,
            stepNoticeLiveCycle("inst\nfp", consent = true, foreground = true, { unpaired++ }, { noConsent++ }, { background++ }, { active++; 5_000L }),
        )
        assertEquals(1, active)
    }

    @Test
    fun withKeyedNoticeClientUsesActiveOrAcquiredAndClosesLoan() {
        val gen = PairingGeneration("keyed-home", "sha256:keyed-dev")
        var acquireCalls = 0
        val client = RecordingCloseableClient { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) }

        // Active keyed pairing skips acquire and closes loan on success.
        val result = withKeyedNoticeClient(
            activeKeyed = { gen },
            acquireKeyed = { acquireCalls++; null },
            openClient = { client },
            block = { it.request("GET", NOTICE_LIST_PATH, emptyMap(), null, NOTICE_PROBE_MAX_BYTES).status },
        )
        assertEquals(200, result)
        assertEquals(0, acquireCalls)
        assertTrue(client.closed)

        // Falls back to acquire when active is null, and closes loan on exception.
        val throwingClient = RecordingCloseableClient { _, _ -> throw IOException("boom") }
        val failed = withKeyedNoticeClient(
            activeKeyed = { null },
            acquireKeyed = { acquireCalls++; gen },
            openClient = { throwingClient },
            block = { it.request("GET", NOTICE_LIST_PATH, emptyMap(), null, NOTICE_PROBE_MAX_BYTES) },
        )
        assertEquals(null, failed)
        assertEquals(1, acquireCalls)
        assertTrue(throwingClient.closed)

        // Rethrows CancellationException while closing loan.
        val cancelClient = RecordingCloseableClient { _, _ -> throw CancellationException("cancelled") }
        assertFailsWith<CancellationException> {
            withKeyedNoticeClient(
                activeKeyed = { gen },
                acquireKeyed = { null },
                openClient = { cancelClient },
                block = { it.request("GET", NOTICE_LIST_PATH, emptyMap(), null, NOTICE_PROBE_MAX_BYTES) },
            )
        }
        assertTrue(cancelClient.closed)
    }

    @Test
    fun handleNoticeScopeChangeSeedsColdStartWithoutWipingLinks() {
        val seen = AtomicReference<String?>(null)
        var changed = 0
        var kicked = 0

        // Initial cold-start warm seeds seen without firing pairingChanged.
        handleNoticeScopeChange(seen, "home\nsha256:a", { changed++ }, { kicked++ })
        assertEquals("home\nsha256:a", seen.get())
        assertEquals(0, changed)
        assertEquals(1, kicked)

        // Same scope (e.g., Empty -> Admission) kicks without firing pairingChanged.
        handleNoticeScopeChange(seen, "home\nsha256:a", { changed++ }, { kicked++ })
        assertEquals(0, changed)
        assertEquals(2, kicked)

        // Real transition fires pairingChanged and kicks.
        handleNoticeScopeChange(seen, "", { changed++ }, { kicked++ })
        assertEquals(1, changed)
        assertEquals(3, kicked)

        handleNoticeScopeChange(seen, "home\nsha256:b", { changed++ }, { kicked++ })
        assertEquals(2, changed)
        assertEquals(4, kicked)
    }

    @Test
    fun keyedOrLegacyNoticeTransportEnforcesMaxBytesClosesAndCancels() {
        val gen = PairingGeneration("keyed-home", "sha256:keyed-dev")
        var active: PairingGeneration? = gen
        var keyedOnly = true
        var legacyGets = 0
        var legacyCancels = 0
        val legacy = object : app.solstone.core.push.NoticeTransport {
            override fun get(path: String): app.solstone.core.push.NoticeFetch {
                legacyGets++
                return app.solstone.core.push.NoticeFetch(204, "")
            }
            override fun cancel() { legacyCancels++ }
        }
        val opened = mutableListOf<RecordingCloseableClient>()
        lateinit var transport: KeyedOrLegacyNoticeTransport
        var cancelDuringRequest = false
        transport = KeyedOrLegacyNoticeTransport(
            activeKeyed = { active },
            isKeyedOnly = { keyedOnly },
            openClient = { _, _ ->
                RecordingCloseableClient { _, _ ->
                    if (cancelDuringRequest) transport.cancel()
                    HttpResponse(200, emptyMap(), "{}".toByteArray())
                }.also { opened += it }
            },
            legacy = legacy,
        )

        // Probe path uses 64 KB; feed path uses 512 KB; both close loan.
        assertEquals(200, transport.get(NOTICE_LIST_PATH).status)
        assertEquals(NOTICE_PROBE_MAX_BYTES, opened.last().calls.single().maxResponseBytes)
        assertTrue(opened.last().closed)

        assertEquals(200, transport.get("/api/notifications/changes?wait=20").status)
        assertEquals(NOTICE_FEED_MAX_BYTES, opened.last().calls.single().maxResponseBytes)
        assertTrue(opened.last().closed)

        // Cancel mid-request discards response, closes loan, and forwards cancel to legacy.
        cancelDuringRequest = true
        assertEquals(null, transport.get("/api/notifications/changes?wait=20").status)
        assertTrue(opened.last().closed)
        assertEquals(1, legacyCancels)
        assertEquals(0, legacyGets)

        // Keyed-only offline returns empty without touching legacy.
        cancelDuringRequest = false
        active = null
        keyedOnly = true
        assertEquals(null, transport.get(NOTICE_LIST_PATH).status)
        assertEquals(0, legacyGets)

        // Legacy mode delegates to legacy transport.
        keyedOnly = false
        assertEquals(204, transport.get(NOTICE_LIST_PATH).status)
        assertEquals(1, legacyGets)
    }
}
