// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.RelayAccessResponse
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseRelayAccessMap
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DirectPairRelayAccessTest {
    @Test
    fun firstWinningPairRetainsSecondCandidateAndAdvertisedAddressesForFallback() {
        val credentials = FakeCredentialStore()
        val identity = FakeIdentityStore()
        val endpoints = FakeEndpointStore()
        val publisher = FakePairingPublisher(identity, credentials, endpoints)
        val first = DirectEndpoint("10.0.0.2", 7657)
        val second = DirectEndpoint("10.0.0.3", 7657)
        val advertised = DirectEndpoint("journal.example.test", 7657)
        val token = v2Jwt(PAIR_TEST_CA_JID, 100, 2000000000)

        persistOrReturnDirectPairResult(
            home = pairedHome(relayOrigin = "https://link.solstone.app", deviceToken = token, expiresAt = "2033-05-18T03:33:20Z"),
            credential = ClientCredential("KEY", PAIR_TEST_LEAF_PEM, listOf(PAIR_TEST_CA_PEM)),
            endpoint = first,
            knownEndpoints = listOf(first, second, advertised),
            handshakePinned = true,
            pairStatus = 200,
            credentialStore = credentials,
            identityStore = identity,
            endpointStore = endpoints,
            statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
            publisher = publisher,
            confirmation = FakeJournalConfirmationStore(),
        )
        assertEquals(listOf(first, second, advertised), (publisher.currentSnapshot() as PairingGraphSnapshot.Committed).directEndpoints)
        val dialed = mutableListOf<app.solstone.core.model.DirectEndpoint>()
        app.solstone.core.pl.openPairingClient(publisher) { lease ->
            val direct = lease as app.solstone.core.identity.PairingLease.Direct
            dialed += direct.endpoint
            if (direct.endpoint == first) throw java.net.ConnectException("gone")
            object : app.solstone.core.pl.PlHttpClient, java.io.Closeable {
                override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int) = HttpResponse(503, emptyMap(), ByteArray(0))
                override fun close() = Unit
            }
        }.close()
        assertEquals<List<app.solstone.core.model.DirectEndpoint>>(listOf(first, second), dialed)
    }

    @Test
    fun failedPublicationStopsBeforeStatusAndLeavesStoresEmpty() {
        val credentials = FakeCredentialStore()
        val identity = FakeIdentityStore()
        val endpoints = FakeEndpointStore()
        val publisher = FakePairingPublisher(identity, credentials, endpoints, failPublication = true)
        var statusRequests = 0

        assertFailsWith<IOException> {
            persistOrReturnDirectPairResult(
                home = pairedHome(),
                credential = ClientCredential("KEY", PAIR_TEST_LEAF_PEM, listOf(PAIR_TEST_CA_PEM)),
                endpoint = DirectEndpoint("10.0.0.2", 7657),
                handshakePinned = true,
                pairStatus = 200,
                credentialStore = credentials,
                identityStore = identity,
                endpointStore = endpoints,
                statusProbe = { _, _ -> statusRequests++; HttpResponse(200, emptyMap(), ByteArray(0)) },
                publisher = publisher,
                confirmation = FakeJournalConfirmationStore(),
            )
        }
        assertEquals(0, statusRequests)
        assertNull(identity.load())
        assertNull(credentials.load())
        assertNull(endpoints.load())
    }

    @Test
    fun directPairWithReadyBootstrapAttachesRelayOriginAndDeviceToken() {
        val credStore = FakeCredentialStore()
        val identStore = FakeIdentityStore()
        val endpStore = FakeEndpointStore()
        val bootstrapToken = v2Jwt(PAIR_TEST_CA_JID, 100, 2000000000)
        val publisher = FakePairingPublisher(identStore, credStore, endpStore)

        val result = persistOrReturnDirectPairResult(
            home = pairedHome(relayOrigin = "https://link.solstone.app", deviceToken = bootstrapToken, expiresAt = "2033-05-18T03:33:20Z"),
            credential = ClientCredential("KEY", PAIR_TEST_LEAF_PEM, listOf(PAIR_TEST_CA_PEM)),
            endpoint = DirectEndpoint("10.0.0.2", 7657),
            handshakePinned = true,
            pairStatus = 200,
            credentialStore = credStore,
            identityStore = identStore,
            endpointStore = endpStore,
            statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
            publisher = publisher,
            confirmation = FakeJournalConfirmationStore(),
        )

        assertEquals(200, result.pairStatus)
        assertEquals(DirectPairConnectionMode.PAIRING, result.connectionMode)
        assertEquals(PairingProvenance.FRESH_LINK, (publisher.currentSnapshot() as PairingGraphSnapshot.Committed).provenance)
        val home = assertNotNull(identStore.load())
        assertEquals("https://link.solstone.app", home.relayOrigin)
        assertEquals(bootstrapToken, home.deviceToken)
    }

    @Test
    fun directPairWithNonDefaultProductionOriginAttachesOriginAndToken() {
        val credStore = FakeCredentialStore()
        val identStore = FakeIdentityStore()
        val endpStore = FakeEndpointStore()
        val bootstrapToken = v2Jwt(PAIR_TEST_CA_JID, 100, 2000000000)
        val publisher = FakePairingPublisher(identStore, credStore, endpStore)

        val result = persistOrReturnDirectPairResult(
            home = pairedHome(relayOrigin = "https://custom-relay.solstone.app:8443", deviceToken = bootstrapToken, expiresAt = "2033-05-18T03:33:20Z"),
            credential = ClientCredential("KEY", PAIR_TEST_LEAF_PEM, listOf(PAIR_TEST_CA_PEM)),
            endpoint = DirectEndpoint("10.0.0.2", 7657),
            handshakePinned = true,
            pairStatus = 200,
            credentialStore = credStore,
            identityStore = identStore,
            endpointStore = endpStore,
            statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
            publisher = publisher,
            confirmation = FakeJournalConfirmationStore(),
        )

        assertEquals(200, result.pairStatus)
        val home = assertNotNull(identStore.load())
        assertEquals("https://custom-relay.solstone.app:8443", home.relayOrigin)
        assertEquals(bootstrapToken, home.deviceToken)
    }

    @Test
    fun directPairBootstrapParserRejectsUnknownExpiredAndMalformedPayloads() {
        val expiredToken = v2Jwt(PAIR_TEST_CA_JID, 100, 200)
        val badPayloads = listOf(
            """{"protocol_version":99,"status":"unknown_status","relay_origin":"https://link.solstone.app","instance_id":"$PAIR_TEST_CA_JID","device_token":"tok"}""",
            """{"protocol_version":2,"status":"ready","relay_origin":"https://link.solstone.app","instance_id":"$PAIR_TEST_CA_JID","device_token":"$expiredToken","expires_at":"1970-01-01T00:03:20Z"}""",
            """{"invalid":"shape"}""",
        )
        for (raw in badPayloads) {
            val map = parseJson(raw) as Map<*, *>
            val parsed = parseRelayAccessMap(map, PAIR_TEST_CA_JID)
            assertEquals(false, parsed is RelayAccessResponse.Ready, "payload should not be Ready: $raw")
        }
    }

    @Test
    fun directPairSameHomeWithReadyBootstrapMutatesPriorHome() {
        val priorHome = pairedHome()
        val credStore = FakeCredentialStore(ClientCredential("KEY", PAIR_TEST_LEAF_PEM, listOf(PAIR_TEST_CA_PEM)))
        val identStore = FakeIdentityStore(priorHome)
        val endpStore = FakeEndpointStore()
        val publisher = FakePairingPublisher(identStore, credStore, endpStore)
        val bootstrapToken = v2Jwt(PAIR_TEST_CA_JID, 100, 2000000000)

        val result = persistOrReturnDirectPairResult(
            home = pairedHome(relayOrigin = "https://link.solstone.app", deviceToken = bootstrapToken, expiresAt = "2033-05-18T03:33:20Z"),
            credential = ClientCredential("KEY", PAIR_TEST_LEAF_PEM, listOf(PAIR_TEST_CA_PEM)),
            endpoint = DirectEndpoint("10.0.0.2", 7657),
            handshakePinned = true,
            pairStatus = 200,
            credentialStore = credStore,
            identityStore = identStore,
            endpointStore = endpStore,
            statusProbe = { _, _ -> HttpResponse(200, emptyMap(), "ok".toByteArray()) },
            publisher = publisher,
            confirmation = FakeJournalConfirmationStore(),
        )

        assertEquals(DirectPairConnectionMode.ALREADY_CONNECTED, result.connectionMode)
        val updated = assertNotNull(identStore.load())
        assertEquals("https://link.solstone.app", updated.relayOrigin)
        assertEquals(bootstrapToken, updated.deviceToken)
    }

    private fun pairedHome(
        relayOrigin: String? = null,
        deviceToken: String? = null,
        expiresAt: String? = null,
    ): PairedHome = PairedHome(
        instanceId = PAIR_TEST_CA_JID,
        homeLabel = "My Home",
        relayOrigin = relayOrigin,
        caChainFingerprint = "sha256:" + sha256Hex(pemToDer(PAIR_TEST_CA_PEM, "CERTIFICATE")),
        clientCertFingerprint = "sha256:" + sha256Hex(certificateFromPem(PAIR_TEST_LEAF_PEM).encoded),
        observerHandle = null,
        deviceToken = deviceToken,
        expiresAt = expiresAt,
        state = IdentityState.PAIRED,
    )

    private fun v2Jwt(instanceId: String, iat: Long, exp: Long): String {
        val payload = """{"iss":"https://link.solstone.app","sub":"instance:$instanceId","aud":"spl-relay","scope":"session.dial","ver":2,"instance_id":"$instanceId","iat":$iat,"exp":$exp,"jti":"test-jti"}"""
        val enc = Base64.getUrlEncoder().withoutPadding()
        return "${enc.encodeToString("{}".toByteArray())}.${enc.encodeToString(payload.toByteArray())}.sig"
    }

    private class FakeCredentialStore(var value: ClientCredential? = null) : ClientCredentialStore {
        override fun save(credential: ClientCredential) { value = credential }
        override fun load(): ClientCredential? = value
        override fun clear() { value = null }
    }

    private class FakeIdentityStore(var value: PairedHome? = null) : IdentityStore {
        override fun save(home: PairedHome) { value = home }
        override fun load(): PairedHome? = value
        override fun clear() { value = null }
    }

    private class FakeEndpointStore(var value: DirectEndpoint? = null) : EndpointStore {
        override fun save(endpoint: DirectEndpoint) { value = endpoint }
        override fun load(): DirectEndpoint? = value
        override fun clear() { value = null }
    }
}
