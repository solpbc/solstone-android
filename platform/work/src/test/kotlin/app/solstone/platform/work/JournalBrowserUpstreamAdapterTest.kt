// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.SecretProtector
import java.io.IOException
import javax.net.ssl.SSLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class JournalBrowserUpstreamAdapterTest {
    @get:Rule val temp = TemporaryFolder()
    private val endpoint = DirectEndpoint("192.0.2.1", 7657)
    private val relay = "https://relay.example"

    @Test
    fun prefersDirectWhenBothRoutesAreAvailable() {
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(endpoint, relay),
            dialEvents = null,
            directClientOpener = { ep, _, _ ->
                assertEquals(endpoint, ep)
                FakeJournalBrowserUpstream()
            },
            relayClientOpener = { _, _, _, _, _ -> error("unexpected relay") },
        )

        adapter.open().close()
        assertTrue(adapter.isAccessStillCurrent())
    }

    @Test
    fun selectsRelayWhenNoAddressIsSaved() {
        val opened = mutableListOf<Boolean>()
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(null, relay),
            directClientOpener = { _, _, _ -> error("unexpected direct connection") },
            relayClientOpener = { origin, inst, tok, _, _ ->
                assertEquals(relay, origin)
                assertEquals("home", inst)
                assertEquals("tok123", tok)
                FakeJournalBrowserUpstream()
            },
            onLegOpened = { opened.add(it) },
        )

        adapter.open().close()
        assertEquals(listOf(true), opened)
        assertTrue(adapter.isAccessStillCurrent())
    }

    @Test
    fun absentPairingCannotOpen() {
        val graph = temp.browserGraph()
        val adapter = JournalBrowserUpstreamAdapter(graph)
        assertIs<PairingGraphSnapshot.Absent>(graph.currentSnapshot())
        assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
        assertFalse(adapter.isAccessStillCurrent())
        assertIs<PairingGraphSnapshot.Absent>(graph.currentSnapshot())
    }

    @Test
    fun missingCredentialPreventsDialingEvenWithSavedRoutes() {
        val graph = temp.pairedBrowser(endpoint, relay)
        assertNotNull(graph.acquireDirectLease())
        assertNotNull(graph.acquireRelayLease())
        graph.legacyCredential.clear()
        val saved = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = graph,
            directClientOpener = { _, _, _ -> error("unexpected direct connection") },
            relayClientOpener = { _, _, _, _, _ -> error("unexpected relay") },
        )
        assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
        assertNull(graph.legacyCredential.load())
        assertEquals(saved, graph.currentSnapshot())
        assertEquals(saved.home, graph.legacyIdentity.load())
        assertEquals(endpoint, graph.legacyEndpoints.load())
    }

    // Inverted from the old rule, under which any TLS exception routed the browser to pairing
    // repair. A TLS failure at a saved address is not the journal's verdict: the open moves on to
    // the relay, and never reads as an identity failure. Falsified by the old classifier.
    @Test
    fun aTlsFailureAtTheSavedAddressIsNotAnIdentityFailureAndTheRelayIsTried() {
        val attempts = mutableListOf<String>()
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(endpoint, relay),
            dialEvents = null,
            directClientOpener = { _, _, _ ->
                attempts.add("direct")
                throw SSLException("Certificate verification failed")
            },
            relayClientOpener = { _, _, _, _, _ ->
                attempts.add("relay")
                FakeJournalBrowserUpstream()
            },
        )

        adapter.open().close()
        assertEquals(listOf("direct", "relay"), attempts)

        val directOnly = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(endpoint),
            dialEvents = null,
            directClientOpener = { _, _, _ -> throw SSLException("Certificate verification failed") },
            relayClientOpener = { _, _, _, _, _ -> FakeJournalBrowserUpstream() },
        )
        assertFailsWith<SSLException> { directOnly.open() }
    }

    // A page opens several carriers. Only the first may spend a connect timeout at a saved address
    // that doesn't answer; the rest start where it got through.
    @Test
    fun laterCarriersStartAtTheLegThatAnswered() {
        var directTries = 0
        var relayTries = 0
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(endpoint, relay),
            dialEvents = null,
            directClientOpener = { _, _, _ ->
                directTries++
                throw IOException("no answer")
            },
            relayClientOpener = { _, _, _, _, _ ->
                relayTries++
                FakeJournalBrowserUpstream()
            },
        )

        adapter.open().close()
        adapter.open().close()
        adapter.open().close()

        assertEquals(1, directTries)
        assertEquals(3, relayTries)
    }

    // The leg that answered is only tried first. When it stops answering, the address comes back.
    @Test
    fun aLegThatStopsAnsweringFallsBackToTheRestOfTheWalk() {
        var directAnswers = false
        var relayAnswers = true
        var directTries = 0
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(endpoint, relay),
            dialEvents = null,
            directClientOpener = { _, _, _ ->
                directTries++
                if (!directAnswers) throw IOException("no answer")
                FakeJournalBrowserUpstream()
            },
            relayClientOpener = { _, _, _, _, _ ->
                if (!relayAnswers) throw IOException("relay gone")
                FakeJournalBrowserUpstream()
            },
        )
        adapter.open().close()
        assertEquals(1, directTries)

        directAnswers = true
        relayAnswers = false
        adapter.open().close()

        assertEquals(2, directTries)
    }

    // The app's own sync has usually just found which leg answers, so the first carrier starts there.
    @Test
    fun theFirstCarrierStartsAtTheLastSuccessfulDial() {
        val events = DialDiagnostics.events
        events.record("link.solstone.app", 443, DialOutcome.CONNECTED, throughRelay = true)
        try {
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = temp.pairedBrowser(endpoint, "https://link.solstone.app"),
                directClientOpener = { _, _, _ -> error("expected last successful dial first") },
                relayClientOpener = { _, _, _, _, _ -> FakeJournalBrowserUpstream() },
            )
            adapter.open().close()
        } finally {
            events.record("link.solstone.app", 443, DialOutcome.NO_ANSWER)
        }
    }

    @Test
    fun refreshAddsTheAdvertisedAddressAndKeepsTheDeliveringAddress() {
        val graph = temp.pairedBrowser(endpoint)
        val upstream = FakeJournalBrowserUpstream { advertised }
        val opened = mutableListOf<Boolean>()
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = graph,
            directClientOpener = { _, _, _ -> upstream },
            onLegOpened = { opened.add(it) },
        )

        adapter.open().use {
            assertFalse(upstream.closed)
            assertEquals(listOf(false), opened)
            assertEquals(listOf(DirectEndpoint("192.0.2.2", 7657), endpoint), graph.acquireDirectLeases().map { it.endpoint })
        }
        assertTrue(upstream.closed)
    }

    @Test
    fun replacementDuringOpenClosesTheConnectionBeforeRefresh() {
        val graph = temp.pairedBrowser(endpoint)
        val lease = assertNotNull(graph.acquireDirectLease())
        assertStaleOpen(graph, duringOpen = {
            assertIs<GraphMutationResult.Applied>(graph.installOrReplace(lease.snapshot.home, lease.credential, replacement, true))
        })
        assertEquals(replacement, graph.acquireDirectLease()?.endpoint)
    }

    @Test
    fun changingOnlyTheAddressDuringOpenInvalidatesTheDirectLease() {
        val graph = temp.pairedBrowser(endpoint)
        val lease = assertNotNull(graph.acquireDirectLease())
        assertStaleOpen(graph, duringOpen = {
            assertIs<GraphMutationResult.Applied>(graph.replaceDirectEndpoints(lease.snapshot, listOf(replacement)))
        })
        assertEquals(replacement, graph.acquireDirectLease()?.endpoint)
    }

    @Test
    fun refreshCannotOverwriteOrOpenAReinstalledPairingWithTheSameIdentity() {
        val graph = temp.pairedBrowser(endpoint)
        val lease = assertNotNull(graph.acquireDirectLease())
        assertStaleOpen(graph, duringRefresh = {
            assertIs<GraphMutationResult.Applied>(graph.installOrReplace(lease.snapshot.home, lease.credential, replacement, true))
            advertised
        })
        assertEquals(listOf(replacement), graph.acquireDirectLeases().map { it.endpoint })
    }

    @Test
    fun tokenRotationDuringRefreshClosesTheOldRelayConnection() {
        val graph = temp.pairedBrowser(null, relay)
        val lease = assertNotNull(graph.acquireRelayLease())
        assertStaleOpen(graph, duringRefresh = {
            assertIs<GraphMutationResult.Applied>(graph.updateRelayAccess(lease.snapshot.pairing, relay, "renewed", null))
            emptyAddresses
        })
        assertEquals("renewed", graph.acquireRelayLease()?.deviceToken)
    }

    private val replacement = DirectEndpoint("192.0.2.3", 7657)
    private val advertised = """{"v":2,"endpoints":[{"ip":"192.0.2.2","port":7657,"scope":"lan"}]}"""

    private fun assertStaleOpen(
        graph: FilePairingGraph,
        duringOpen: () -> Unit = {},
        duringRefresh: (() -> String)? = null,
    ) {
        val upstream = FakeJournalBrowserUpstream {
            assertNotNull(duringRefresh, "stale connection reached address refresh").invoke()
        }
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = graph,
            directClientOpener = { _, _, _ -> upstream.also { duringOpen() } },
            relayClientOpener = { _, _, _, _, _ -> upstream.also { duringOpen() } },
            onLegOpened = { error("stale connection reported as open") },
        )
        val failure = assertFailsWith<IOException> { adapter.open() }
        assertFalse(failure is JournalBrowserIdentityException)
        assertTrue(upstream.closed)
    }

    private class FakeJournalBrowserUpstream(
        private val refresh: () -> String = { emptyAddresses },
    ) : JournalBrowserUpstream {
        var closed = false
        override val isPoisoned: Boolean = false
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?): BrowserHttpResponse {
            assertEquals("GET", method)
            assertEquals("/app/network/local-endpoints", path)
            return BrowserHttpResponse(200, emptyList(), refresh().toByteArray())
        }
        override fun close() { closed = true }
    }
}

private const val emptyAddresses = """{"v":2,"endpoints":[]}"""

internal fun TemporaryFolder.browserGraph(): FilePairingGraph {
    val dir = newFolder()
    return FilePairingGraph(
        identityFile = dir.resolve("identity.tsv"),
        credentialFile = dir.resolve("credential.pem"),
        endpointFile = dir.resolve("endpoint.txt"),
        commitMarkerFile = dir.resolve("pairing.commit"),
        protector = object : SecretProtector {
            override fun protect(plaintext: ByteArray) = plaintext
            override fun unprotect(wrapped: ByteArray) = wrapped
        },
    )
}

internal fun TemporaryFolder.pairedBrowser(endpoint: DirectEndpoint?, relayOrigin: String? = null) =
    browserGraph().apply {
        val credential = ClientCredential(TEST_PRIVATE_KEY_PEM, TEST_CLIENT_CERT_PEM, listOf(TEST_ROOT_CERT_PEM))
        val fingerprint = "sha256:" + sha256Hex(certificateFromPem(credential.clientCertPem).encoded)
        val home = PairedHome(
            instanceId = "home",
            homeLabel = "Home",
            relayOrigin = relayOrigin,
            caChainFingerprint = "sha256:ca",
            clientCertFingerprint = fingerprint,
            observerHandle = "handle",
            deviceToken = relayOrigin?.let { "tok123" },
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        assertIs<GraphMutationResult.Applied>(installOrReplace(home, credential, endpoint, endpoint != null))
    }

private const val TEST_PRIVATE_KEY_PEM = """-----BEGIN PRIVATE KEY-----
MIGHAgEAMBMGByqGSM49AgEGCCqGSM49AwEHBG0wawIBAQQg+qMFOOvzSEoSsmnF
1C4hRkGycvgh6JYUc+E0clyh8RyhRANCAAQbqfHWrZacqrd8shfL9DAF/QLEyQcd
A+ck4mg5niVnRf4i1CwTu7+ZI0jzKoc1/uNS3nwgN43qD+ZRSOzlQTfm
-----END PRIVATE KEY-----
"""

private const val TEST_CLIENT_CERT_PEM = """-----BEGIN CERTIFICATE-----
MIIBgDCCASagAwIBAgIUPHnu1UmhAJQEWvnkfnhJysFbhvMwCgYIKoZIzj0EAwIw
HTEbMBkGA1UEAwwSc29sc3RvbmUtdGVzdC1yb290MB4XDTI2MDYxNjIwMTgyN1oX
DTM2MDYxMzIwMTgyN1owHzEdMBsGA1UEAwwUc29sc3RvbmUtdGVzdC1jbGllbnQw
WTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQbqfHWrZacqrd8shfL9DAF/QLEyQcd
A+ck4mg5niVnRf4i1CwTu7+ZI0jzKoc1/uNS3nwgN43qD+ZRSOzlQTfmo0IwQDAd
BgNVHQ4EFgQUH6ADnRjFChv7N3ETgd+zYI2ThCUwHwYDVR0jBBgwFoAU/MNAu41T
MZkbAIOVdCN4RBHOi+QwCgYIKoZIzj0EAwIDSAAwRQIgLD/R7i5e/wZ0djNR4uz6
+9OhQ/YaEeg/9+PwE4AblE4CIQDvxF8TolKPOT1Aud4GvqSPC93WjY9nRsaNJeL8
RssZUQ==
-----END CERTIFICATE-----
"""

private const val TEST_ROOT_CERT_PEM = """-----BEGIN CERTIFICATE-----
MIIBjjCCATWgAwIBAgIUSUGOs8jjRKxvugydDhY6NaOCITswCgYIKoZIzj0EAwIw
HTEbMBkGA1UEAwwSc29sc3RvbmUtdGVzdC1yb290MB4XDTI2MDYxNjIwMTgyN1oX
DTM2MDYxMzIwMTgyN1owHTEbMBkGA1UEAwwSc29sc3RvbmUtdGVzdC1yb290MFkw
EwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEYtpHGllY66cH2hexTmmaWdO9GQfk48y9
hhl6IqHmMgtw3xMPiGCcQKIjZQmOrFWZMtBkxsmpF7IUJ3clVTLs3aNTMFEwHQYD
VR0OBBYEFPzDQLuNUzGZGwCDlXQjeEQRzovkMB8GA1UdIwQYMBaAFPzDQLuNUzGZ
GwCDlXQjeEQRzovkMA8GA1UdEwEB/wQFMAMBAf8wCgYIKoZIzj0EAwIDRwAwRAIg
V9jU1ex9tPW047hf3YcLaUCVtEi7sCzJN1tWm+Ao9AMCIEsE+l+FIGFYPmUDZOgJ
myy/KG7HMOZ3GDzOlcdOZGHs
-----END CERTIFICATE-----
"""
