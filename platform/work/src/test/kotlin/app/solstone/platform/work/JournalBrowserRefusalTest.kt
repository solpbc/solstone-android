// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DialEventLog
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HandshakeGuard
import app.solstone.core.pl.HandshakeRefusalTracker
import app.solstone.core.pl.HandshakeStop
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.REFUSAL_LIMIT
import app.solstone.core.pl.REFUSAL_SPACING_MILLIS
import app.solstone.core.pl.UnknownJournalException
import app.solstone.core.pl.UnknownJournalSightings
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.BrowserTerminalClass
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserLifecycle
import app.solstone.core.pl.browser.JournalBrowserSession
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.FilePairingRefusalStore
import app.solstone.platform.identity.file.FileRefusalRecordStore
import app.solstone.platform.identity.file.SecretProtector
import java.io.File
import java.io.IOException
import java.net.Socket
import java.net.URI
import java.security.cert.CertificateException
import java.util.concurrent.Executor
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The journal browser under the refusal rule it shares with sync and the status probe. */
class JournalBrowserRefusalTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val protector = object : SecretProtector {
        override fun protect(plaintext: ByteArray) = plaintext
        override fun unprotect(wrapped: ByteArray) = wrapped
    }
    private var now = 1_700_000_000_000L

    // Falsified by routing a 46 to pairing repair: an owner whose journal briefly could not read
    // its pairing records would be walked through a re-pair nothing required.
    @Test
    fun theBrowserDoesNotRouteACertificateUnknownToPairingRepair() {
        val (graph, guard) = paired()
        val session = JournalBrowserSession(
            publisher = graph,
            upstreamFactory = JournalBrowserUpstreamAdapter(graph, guard, refusingWith(46), refusingRelay()),
            diag = {},
        )
        val origin = URI(session.start().url)
        val response = get(origin)
        assertTrue(response.startsWith("HTTP/1.1 502"), response)
        val lifecycle = session.lifecycle
        assertIs<JournalBrowserLifecycle.Live>(lifecycle, "$lifecycle")
        assertEquals(IdentityState.PAIRED, state(graph))
        session.stop()
    }

    // A 49 stops the credential: the browser goes to pairing repair, the identity reads revoked, and
    // the next open dials nothing. Falsified by a stop the browser does not honour, or by a
    // browser-only refusal state the other callers never see.
    @Test
    fun anAccessDeniedStopsAndRoutesToPairingRepairAndNothingIsDialledAfter() {
        val (graph, guard) = paired()
        var dials = 0
        val adapter = JournalBrowserUpstreamAdapter(
            graph,
            guard,
            { _, _, listener ->
                dials++
                RefusingUpstream(listener, JournalRefusalException(HandshakeFailure.TLS_ACCESS_DENIED, 49))
            },
            refusingRelay(),
        )
        assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
        assertEquals(IdentityState.REVOKED, state(graph))
        assertTrue(guard.stopped(PairingGeneration(HOME, CERT)))

        assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
        assertEquals(1, dials)

        val session = JournalBrowserSession(publisher = graph, upstreamFactory = adapter, diag = {})
        runCatching { session.start() }
        val terminal = assertIs<JournalBrowserLifecycle.Terminal>(session.lifecycle)
        assertEquals(BrowserTerminalClass.IDENTITY_AUTH_REFUSAL, terminal.reason.classification)
        assertEquals(1, dials)

        // A fresh process reads the same stop from disk and dials nothing either.
        val (reopened, freshGuard) = reopen()
        val freshAdapter = JournalBrowserUpstreamAdapter(
            reopened,
            freshGuard,
            { _, _, _ ->
                dials++
                error("a stopped credential must not be dialled")
            },
            refusingRelay(),
        )
        assertFailsWith<JournalBrowserIdentityException> { freshAdapter.open() }
        assertEquals(1, dials)
    }

    // A refusal below the limit is retried, not repaired, and counted in the record sync and the
    // probe share. Falsified by a browser-local count, or by routing it to repair.
    @Test
    fun aCountedRefusalBelowTheLimitIsAnOrdinaryFailureCountedInTheSharedRecord() {
        val (graph, guard) = paired()
        val adapter = JournalBrowserUpstreamAdapter(graph, guard, refusingWith(80), refusingRelay())
        val failure = assertFailsWith<java.io.IOException> { adapter.open() }
        assertFalse(failure is JournalBrowserIdentityException)
        assertEquals(1, tracker().current(CERT)?.refusals)
        assertEquals(IdentityState.PAIRED, state(graph))
    }

    // Connect-time 46 decides the attempt without bumping pairingRevision, so remaining saved LAN
    // addresses and the relay must not be dialled — directly or through JournalBrowserSession retry.
    @Test
    fun eagerCertificateUnknownStopsLegWalkAcrossDirectAndSession() {
        for (notifyListener in listOf(true, false)) {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            var legOpenedCalls = 0
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, listener ->
                    dialed += "${ep.host}:${ep.port}"
                    val refusal = JournalRefusalException(
                        HandshakeFailure.TLS_CERTIFICATE_UNKNOWN,
                        46,
                        if (notifyListener) SSLException("alert 46") else null,
                    )
                    if (notifyListener) listener.onRefused(refusal)
                    throw refusal
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled after an eager 46 verdict")
                },
                dialEvents = h.dialEvents,
                onLegOpened = { legOpenedCalls++ },
            )

            assertFailsWith<JournalRefusalException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657"), dialed, "notifyListener=$notifyListener")
            assertEquals(0, legOpenedCalls, "notifyListener=$notifyListener")
            assertEquals(IdentityState.PAIRED, state(h.graph), "notifyListener=$notifyListener")
            assertEquals(0, h.tracker.current(CERT)?.refusals ?: 0, "notifyListener=$notifyListener")
            assertNull(h.tracker.stop(CERT), "notifyListener=$notifyListener")
            assertFalse(h.refusalStore.refusedFor(h.pairing), "notifyListener=$notifyListener")
        }

        // Through JournalBrowserSession, GET / attempts initial open + one idempotent retry;
        // both stop at the first saved address without dialing the second LAN address or relay.
        val h = multiLegHarness()
        val dialed = mutableListOf<String>()
        val adapter = JournalBrowserUpstreamAdapter(
            publisher = h.graph,
            guard = h.guard,
            directClientOpener = { ep, _, listener ->
                dialed += "${ep.host}:${ep.port}"
                val refusal = JournalRefusalException(
                    HandshakeFailure.TLS_CERTIFICATE_UNKNOWN,
                    46,
                    SSLException("alert 46"),
                )
                listener.onRefused(refusal)
                throw refusal
            },
            relayClientOpener = { _, _, _, _, _ ->
                dialed += "relay"
                error("the relay must not be dialled after an eager 46 verdict")
            },
            dialEvents = h.dialEvents,
        )
        val session = JournalBrowserSession(publisher = h.graph, upstreamFactory = adapter, diag = {})
        try {
            val origin = URI(session.start().url)
            val response = get(origin)
            assertTrue(response.startsWith("HTTP/1.1 502"), response)
            assertIs<JournalBrowserLifecycle.Live>(session.lifecycle, "${session.lifecycle}")
            assertEquals(IdentityState.PAIRED, state(h.graph))
            assertEquals(listOf("10.0.0.1:7657", "10.0.0.1:7657"), dialed)
        } finally {
            session.stop()
        }
    }

    // Eager sub-limit 80, listener-only refusal, and relay-first eager verdicts each latch
    // attempt.decided without bumping pairingRevision and must stop the walk immediately.
    @Test
    fun eagerRefusalBelowLimitListenerOnlyAndRelayFirstStopLegWalk() {
        for (notifyListener in listOf(true, false)) {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            var legOpenedCalls = 0
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, listener ->
                    dialed += "${ep.host}:${ep.port}"
                    val refusal = JournalRefusalException(
                        HandshakeFailure.TLS_REFUSED,
                        80,
                        if (notifyListener) SSLException("alert 80") else null,
                    )
                    if (notifyListener) listener.onRefused(refusal)
                    throw refusal
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled after an eager 80 verdict")
                },
                dialEvents = h.dialEvents,
                onLegOpened = { legOpenedCalls++ },
            )

            assertFailsWith<JournalRefusalException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657"), dialed, "notifyListener=$notifyListener")
            assertEquals(0, legOpenedCalls, "notifyListener=$notifyListener")
            assertEquals(1, h.tracker.current(CERT)?.refusals, "notifyListener=$notifyListener")
            assertEquals(IdentityState.PAIRED, state(h.graph), "notifyListener=$notifyListener")
            assertFalse(h.refusalStore.refusedFor(h.pairing), "notifyListener=$notifyListener")
        }

        // Listener-only refusal: listener.onRefused latches decided, followed by plain IOException.
        run {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, listener ->
                    dialed += "${ep.host}:${ep.port}"
                    listener.onRefused(JournalRefusalException(HandshakeFailure.TLS_REFUSED, 80))
                    throw IOException("aborted after refusal")
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled after listener-only refusal")
                },
                dialEvents = h.dialEvents,
            )

            val failure = assertFailsWith<IOException> { adapter.open() }
            assertFalse(failure is JournalBrowserIdentityException)
            assertEquals(listOf("10.0.0.1:7657"), dialed)
            assertEquals(1, h.tracker.current(CERT)?.refusals)
            assertEquals(IdentityState.PAIRED, state(h.graph))
        }

        // Relay-first ordering (via lastConnectedAddress): eager 46 and sub-limit 80 on relay must
        // stop the walk before dialing either saved LAN endpoint.
        for ((code, failureKind, expectedRefusals) in listOf(
            Triple(46, HandshakeFailure.TLS_CERTIFICATE_UNKNOWN, 0),
            Triple(80, HandshakeFailure.TLS_REFUSED, 1),
        )) {
            val h = multiLegHarness()
            h.dialEvents.record("link.solstone.app", 443, DialOutcome.CONNECTED, throughRelay = true)
            val dialed = mutableListOf<String>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, _ ->
                    dialed += "${ep.host}:${ep.port}"
                    error("direct addresses must not be dialled after a relay verdict ($code)")
                },
                relayClientOpener = { _, _, _, _, listener ->
                    dialed += "relay"
                    val refusal = JournalRefusalException(failureKind, code, SSLException("alert $code"))
                    listener.onRefused(refusal)
                    throw refusal
                },
                dialEvents = h.dialEvents,
            )

            assertFailsWith<JournalRefusalException> { adapter.open() }
            assertEquals(listOf("relay"), dialed, "code=$code")
            assertEquals(IdentityState.PAIRED, state(h.graph), "code=$code")
            assertEquals(expectedRefusals, h.tracker.current(CERT)?.refusals ?: 0, "code=$code")
            assertFalse(h.refusalStore.refusedFor(h.pairing), "code=$code")
        }
    }

    // Eager 49 and 7th counted 80 revoke and throw JournalBrowserIdentityException with 0 extra
    // dials; untracked (guard = null) still stops on !attempt.decided without relying on revocation.
    @Test
    fun eagerAccessDeniedLimitExhaustionAndUntrackedGuardStopLegWalk() {
        // 1. Eager 49 revokes pairing and blocks subsequent opens.
        run {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, listener ->
                    dialed += "${ep.host}:${ep.port}"
                    val refusal = JournalRefusalException(
                        HandshakeFailure.TLS_ACCESS_DENIED,
                        49,
                        SSLException("alert 49"),
                    )
                    listener.onRefused(refusal)
                    throw refusal
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled after an eager 49")
                },
                dialEvents = h.dialEvents,
            )

            assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657"), dialed)
            assertEquals(IdentityState.REVOKED, state(h.graph))
            assertTrue(h.guard.stopped(h.pairing))
            assertTrue(h.refusalStore.refusedFor(h.pairing))

            assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657"), dialed)
        }

        // 2. Eager 7th counted 80 exhausts REFUSAL_LIMIT, revokes pairing, and stops before leg 2/relay.
        run {
            val h = multiLegHarness()
            repeat(REFUSAL_LIMIT - 1) {
                assertNull(h.tracker.failed(CERT, HandshakeFailure.TLS_REFUSED))
                now += REFUSAL_SPACING_MILLIS + 1_000L
            }
            val dialed = mutableListOf<String>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, listener ->
                    dialed += "${ep.host}:${ep.port}"
                    val refusal = JournalRefusalException(
                        HandshakeFailure.TLS_REFUSED,
                        80,
                        SSLException("alert 80"),
                    )
                    listener.onRefused(refusal)
                    throw refusal
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled after 7th eager 80")
                },
                dialEvents = h.dialEvents,
            )

            assertFailsWith<JournalBrowserIdentityException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657"), dialed)
            assertEquals(IdentityState.REVOKED, state(h.graph))
            assertEquals(HandshakeStop.REFUSALS_EXHAUSTED, h.tracker.stop(CERT))
            assertTrue(h.refusalStore.refusedFor(h.pairing))
        }

        // 3. Untracked (guard = null): pairingRevision never bumps, yet !attempt.decided stops both 46 and 49.
        for ((code, failureKind) in listOf(
            46 to HandshakeFailure.TLS_CERTIFICATE_UNKNOWN,
            49 to HandshakeFailure.TLS_ACCESS_DENIED,
        )) {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = null,
                directClientOpener = { ep, _, listener ->
                    dialed += "${ep.host}:${ep.port}"
                    val refusal = JournalRefusalException(failureKind, code, SSLException("alert $code"))
                    listener.onRefused(refusal)
                    throw refusal
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled when untracked attempt decided ($code)")
                },
                dialEvents = h.dialEvents,
            )

            assertFailsWith<JournalRefusalException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657"), dialed, "guard=null code=$code")
            assertEquals(IdentityState.PAIRED, state(h.graph), "guard=null code=$code")
        }
    }

    // Non-verdict UnknownJournalException and pre-Finished SSLException keep attempt.decided false,
    // advancing across remaining saved LAN endpoints and onto the relay while recording sightings.
    @Test
    fun nonVerdictTlsAndUnknownJournalStillWalkRemainingDirectLegsAndRelay() {
        // 1. Leg 1 unknown journal -> Leg 2 pre-Finished SSLException -> Relay accepts and opens.
        run {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            val openedOnRelay = mutableListOf<Boolean>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, _ ->
                    val addr = "${ep.host}:${ep.port}"
                    dialed += addr
                    when (ep.host) {
                        "10.0.0.1" -> {
                            val ssl = SSLHandshakeException("untrusted").apply {
                                initCause(CertificateException("wrong ca"))
                            }
                            throw UnknownJournalException(addr, "journal-other", ssl)
                        }
                        "10.0.0.2" -> throw SSLException("pre-finished alert")
                        else -> error("unexpected direct endpoint $addr")
                    }
                },
                relayClientOpener = { _, _, _, _, listener ->
                    dialed += "relay"
                    listener.onAccepted()
                    HealthyUpstream()
                },
                dialEvents = h.dialEvents,
                onLegOpened = { openedOnRelay += it },
            )

            adapter.open().close()
            assertEquals(listOf("10.0.0.1:7657", "10.0.0.2:7657", "relay"), dialed)
            assertEquals(listOf(true), openedOnRelay)
            assertEquals(IdentityState.PAIRED, state(h.graph))
            assertEquals(0, h.tracker.current(CERT)?.refusals ?: 0)
            val sightings = h.sightings.current()
            assertEquals(1, sightings.size)
            assertEquals("10.0.0.1:7657", sightings[0].address)
            assertEquals("journal-other", sightings[0].claimedJournalId)
            assertTrue(
                h.logLines.any { it.contains("outcome=unknown-journal") && it.contains("claimed-journal=journal-other") },
                "expected unknown-journal dial log, got: ${h.logLines}",
            )
        }

        // 2. Leg 1 unknown journal advances to Leg 2, which returns eager 46 and stops before relay.
        run {
            val h = multiLegHarness()
            val dialed = mutableListOf<String>()
            val adapter = JournalBrowserUpstreamAdapter(
                publisher = h.graph,
                guard = h.guard,
                directClientOpener = { ep, _, listener ->
                    val addr = "${ep.host}:${ep.port}"
                    dialed += addr
                    when (ep.host) {
                        "10.0.0.1" -> throw UnknownJournalException(addr, "journal-other")
                        "10.0.0.2" -> {
                            val refusal = JournalRefusalException(
                                HandshakeFailure.TLS_CERTIFICATE_UNKNOWN,
                                46,
                                SSLException("alert 46"),
                            )
                            listener.onRefused(refusal)
                            throw refusal
                        }
                        else -> error("unexpected direct endpoint $addr")
                    }
                },
                relayClientOpener = { _, _, _, _, _ ->
                    dialed += "relay"
                    error("the relay must not be dialled after leg 2 eager 46 verdict")
                },
                dialEvents = h.dialEvents,
            )

            assertFailsWith<JournalRefusalException> { adapter.open() }
            assertEquals(listOf("10.0.0.1:7657", "10.0.0.2:7657"), dialed)
            assertEquals(IdentityState.PAIRED, state(h.graph))
            val sightings = h.sightings.current()
            assertEquals(1, sightings.size)
            assertEquals("10.0.0.1:7657", sightings[0].address)
            assertEquals("journal-other", sightings[0].claimedJournalId)
        }
    }

    private class MultiLegHarness(
        val graph: FilePairingGraph,
        val guard: HandshakeGuard,
        val tracker: HandshakeRefusalTracker,
        val refusalStore: FilePairingRefusalStore,
        val sightings: UnknownJournalSightings,
        val dialEvents: DialEventLog,
        val logLines: MutableList<String>,
        val pairing: PairingGeneration,
    )

    private fun multiLegHarness(): MultiLegHarness {
        val dir = temp.newFolder()
        val logLines = mutableListOf<String>()
        val sightings = UnknownJournalSightings(
            derive = { error("mark derivation not expected") },
            executor = Executor { it.run() },
        )
        val dialEvents = DialEventLog(sightings) { logLines += it }
        val refusalStore = FilePairingRefusalStore(File(dir, "pairing_refusal.json"))
        val tracker = HandshakeRefusalTracker(
            FileRefusalRecordStore(File(dir, "handshake_refusal.json")),
            { now },
            { now },
        )
        val graph = FilePairingGraph(
            identityFile = File(dir, "identity.tsv"),
            credentialFile = File(dir, "credential.pem"),
            endpointFile = File(dir, "endpoint.txt"),
            commitMarkerFile = File(dir, "pairing.commit"),
            protector = protector,
        )
        val ep1 = DirectEndpoint("10.0.0.1", 7657)
        val ep2 = DirectEndpoint("10.0.0.2", 7657)
        graph.installOrReplace(
            PairedHome(HOME, "Home", "https://link.solstone.app", "sha256:ca", CERT, null, "token-1", null, IdentityState.PAIRED),
            ClientCredential(
                "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
                "-----BEGIN CERTIFICATE-----\n${CERT.removePrefix("sha256:")}\n-----END CERTIFICATE-----\n",
                listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
            ),
            ep1,
            true,
            directEndpoints = listOf(ep1, ep2),
        )
        return MultiLegHarness(
            graph = graph,
            guard = HandshakeGuard(tracker, graph, refusalStore),
            tracker = tracker,
            refusalStore = refusalStore,
            sightings = sightings,
            dialEvents = dialEvents,
            logLines = logLines,
            pairing = PairingGeneration(HOME, CERT),
        )
    }

    private class HealthyUpstream : JournalBrowserUpstream {
        override val isPoisoned: Boolean = false
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?): BrowserHttpResponse =
            BrowserHttpResponse(200, emptyList(), """{"v":2,"endpoints":[]}""".toByteArray())
        override fun close() = Unit
    }

    private fun paired(): Pair<FilePairingGraph, HandshakeGuard> {
        val graph = FilePairingGraph(
            identityFile = File(temp.root, "identity.tsv"),
            credentialFile = File(temp.root, "credential.pem"),
            endpointFile = File(temp.root, "endpoint.txt"),
            commitMarkerFile = File(temp.root, "pairing.commit"),
            protector = protector,
        )
        graph.installOrReplace(
            PairedHome(HOME, "Home", "https://link.solstone.app", "sha256:ca", CERT, null, "token-1", null, IdentityState.PAIRED),
            ClientCredential(
                "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
                "-----BEGIN CERTIFICATE-----\n${CERT.removePrefix("sha256:")}\n-----END CERTIFICATE-----\n",
                listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
            ),
            DirectEndpoint("10.0.0.1", 7657),
            true,
        )
        return graph to HandshakeGuard(tracker(), graph, FilePairingRefusalStore(File(temp.root, "pairing_refusal.json")))
    }

    private fun reopen(): Pair<FilePairingGraph, HandshakeGuard> {
        val graph = FilePairingGraph(
            identityFile = File(temp.root, "identity.tsv"),
            credentialFile = File(temp.root, "credential.pem"),
            endpointFile = File(temp.root, "endpoint.txt"),
            commitMarkerFile = File(temp.root, "pairing.commit"),
            protector = protector,
        )
        return graph to HandshakeGuard(tracker(), graph)
    }

    private fun tracker() = HandshakeRefusalTracker(FileRefusalRecordStore(File(temp.root, "handshake_refusal.json")), { now }, { now })

    private fun state(graph: FilePairingGraph) = (graph.currentSnapshot() as PairingGraphSnapshot.Committed).home.state

    private fun refusingWith(code: Int): (app.solstone.core.pl.DirectEndpoint, ClientCredential, JournalVerdictListener) -> JournalBrowserUpstream {
        val failure = when (code) {
            46 -> HandshakeFailure.TLS_CERTIFICATE_UNKNOWN
            49 -> HandshakeFailure.TLS_ACCESS_DENIED
            else -> HandshakeFailure.TLS_REFUSED
        }
        return { _, _, listener -> RefusingUpstream(listener, JournalRefusalException(failure, code)) }
    }

    private fun refusingRelay(): (String, String, String, ClientCredential, JournalVerdictListener) -> JournalBrowserUpstream =
        { _, _, _, _, _ -> error("the relay must not be dialled after a verdict") }

    /** A connection whose journal refuses this device on the first read, as the transport reports it. */
    private class RefusingUpstream(
        private val listener: JournalVerdictListener,
        private val refusal: JournalRefusalException,
    ) : JournalBrowserUpstream {
        override val isPoisoned: Boolean = false

        private fun refuse(): Nothing {
            listener.onRefused(refusal)
            throw refusal
        }

        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?): BrowserHttpResponse = refuse()

        override fun requestStreaming(
            method: String,
            path: String,
            headers: List<Pair<String, String>>,
            bodySource: BrowserRequestBodySource?,
            responseSink: BrowserResponseSink,
        ) = refuse()

        override fun close() = Unit
    }

    private fun get(origin: URI): String =
        Socket("127.0.0.1", origin.port).use { socket ->
            socket.soTimeout = 10_000
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: ${origin.host}:${origin.port}\r\nConnection: close\r\n\r\n".toByteArray())
            socket.getInputStream().readBytes().toString(Charsets.US_ASCII)
        }

    private companion object {
        const val HOME = "home-1"
        const val CERT = "sha256:cert-1"
    }
}
