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
import java.io.Closeable
import java.io.IOException
import java.net.SocketTimeoutException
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
        assertEquals(NOTICE_FETCH_MAX_BYTES, post.maxResponseBytes)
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
}
