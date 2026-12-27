// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserUpstream
import java.io.IOException
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class JournalBrowserUpstreamAdapterStreamingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun defaultAdapterUsesProductionOpeners() {
        val serverSocket = ServerSocket(0).apply { soTimeout = 3000 }
        val port = serverSocket.localPort
        val firstTlsByte = AtomicInteger(-1)
        val serverDone = CountDownLatch(1)

        val serverThread = Thread {
            try {
                val sock = serverSocket.accept()
                try {
                    firstTlsByte.set(sock.getInputStream().read())
                } finally {
                    sock.close()
                }
            } catch (_: Exception) {
            } finally {
                serverSocket.close()
                serverDone.countDown()
            }
        }
        serverThread.start()

        val adapter = JournalBrowserUpstreamAdapter(temp.pairedBrowser(DirectEndpoint("127.0.0.1", port)))

        try {
            assertFailsWith<IOException> {
                adapter.open()
            }
        } finally {
            serverDone.await(3, TimeUnit.SECONDS)
            serverThread.join(1000)
        }

        assertEquals(0x16, firstTlsByte.get(), "Default adapter should invoke production openAuthenticatedClient sending TLS ClientHello (0x16)")
    }

    @Test
    fun plantedOpenerIsDetectableAsFake() {
        var fakeDirectCalled = false
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = temp.pairedBrowser(DirectEndpoint("127.0.0.1", 9999)),
            directClientOpener = { _, _, _ ->
                fakeDirectCalled = true
                object : JournalBrowserUpstream {
                    override val isPoisoned: Boolean get() = false
                    override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?) = BrowserHttpResponse(200, emptyList(), ByteArray(0))
                    override fun requestStreaming(method: String, path: String, headers: List<Pair<String, String>>, bodySource: BrowserRequestBodySource?, responseSink: BrowserResponseSink) {}
                    override fun close() {}
                }
            },
        )

        val upstream = adapter.open()
        assertTrue(fakeDirectCalled, "Injected fake opener was called")
        upstream.close()
    }

    @Test
    fun trustRefusalStillJournalBrowserIdentityExceptionAndStoresUntouched() {
        val endpoint = DirectEndpoint("192.0.2.1", 7657)
        val graph = temp.pairedBrowser(endpoint, "https://relay.example")
        val lease = assertNotNull(graph.acquireDirectLease())
        val revoked = assertIs<GraphMutationResult.Applied>(graph.revokePairing(lease.snapshot.pairing)).snapshot
        val adapter = JournalBrowserUpstreamAdapter(graph)

        assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
        assertFalse(adapter.isAccessStillCurrent())
        assertEquals(revoked, graph.currentSnapshot())
        assertEquals(IdentityState.REVOKED, graph.legacyIdentity.load()?.state)
        assertEquals(lease.credential, graph.legacyCredential.load())
        assertEquals(endpoint, graph.legacyEndpoints.load())
    }
}
