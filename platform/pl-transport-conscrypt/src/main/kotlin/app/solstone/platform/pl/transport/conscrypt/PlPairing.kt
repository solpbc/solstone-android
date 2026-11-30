// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.CaPinException
import app.solstone.core.crypto.assertDirectPairIdentity
import app.solstone.core.crypto.buildCsrPem
import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.generateP256KeyPair
import app.solstone.core.crypto.pem
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.requireTls13
import app.solstone.core.crypto.sha256
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.crypto.startsWith
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PairingLease
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED
import app.solstone.core.pl.DialDecision
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectDialObserver
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.LocalIPv4Interface
import app.solstone.core.pl.MuxSession
import app.solstone.core.pl.PairRelayAccess
import app.solstone.core.pl.PairRequest
import app.solstone.core.pl.PairResponse
import app.solstone.core.pl.PlStreamObserver
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.RelayAccessResponse
import app.solstone.core.pl.SOCKET_TIMEOUT_MS
import app.solstone.core.pl.classifyDialFailure
import app.solstone.core.pl.classifyPairResponseStatus
import app.solstone.core.pl.journalRefusalIn
import app.solstone.core.pl.orderCandidatesBySubnet
import app.solstone.core.pl.parseDirectPairLink
import app.solstone.core.pl.parseRelayAccessMap
import app.solstone.core.pl.VerdictWindowDuplex
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.SSLSocket
import kotlin.concurrent.withLock

internal fun settleBeforeInstall(confirmation: JournalConfirmationStore?) {
    if (!JournalConfirmationPolicy.consults) return
    val store = confirmation ?: throw IllegalStateException("JournalConfirmationStore required when JournalConfirmationPolicy.consults is true")
    store.settle()
}

/**
 * Everything that must be true before a pairing is installed. An owner still has to answer for it,
 * so whatever it replaces is kept to come back to. An app that asks no question has nothing to wait for.
 */
internal fun prepareInstall(
    publisher: app.solstone.core.identity.PairingPublisher,
    confirmation: JournalConfirmationStore?,
    replacement: app.solstone.core.identity.PairingGeneration,
) {
    settleBeforeInstall(confirmation)
    if (JournalConfirmationPolicy.consults) publisher.holdPriorFor(replacement)
}

data class PairProbeResult(
    val handshakePinned: Boolean,
    val pairStatus: Int,
    val statusStatus: Int,
    val statusBody: String,
    val endpoint: DirectEndpoint,
    val connectionMode: DirectPairConnectionMode = DirectPairConnectionMode.PAIRING,
)

enum class DirectPairConnectionMode { PAIRING, ALREADY_CONNECTED, RECONNECTING }

class DirectPairEndpointException(
    val endpointHost: String,
    val endpointPort: Int,
    cause: Exception,
) : IOException("direct pair endpoint failed: $endpointHost:$endpointPort", cause)

/**
 * Something answered at this candidate, but it could not prove it is the journal the pairing code
 * names: its TLS chain, or the CA in its pair response, did not match the code's pin.
 */
class DirectPairNotVerifiedException(
    val endpointHost: String,
    val endpointPort: Int,
    message: String,
    cause: Throwable? = null,
) : SSLException(message, cause)

class DirectPairCodeExpiredException(
    val endpointHost: String,
    val endpointPort: Int,
    cause: Throwable? = null,
) : IOException("direct pairing code expired at $endpointHost:$endpointPort", cause)

internal data class DirectPairMaterial(
    val privateKeyPem: String,
    val publicKeySpki: ByteArray,
    val requestBody: ByteArray,
)

internal fun generateDirectPairMaterial(deviceLabel: String): DirectPairMaterial {
    val keyPair = generateP256KeyPair()
    val privateKeyPem = pem("PRIVATE KEY", keyPair.private.encoded)
    val csr = buildCsrPem(deviceLabel, keyPair)
    val body = PairRequest(csr, deviceLabel).toJson().toByteArray(Charsets.UTF_8)
    return DirectPairMaterial(privateKeyPem, keyPair.public.encoded, body)
}

private fun probeDirectStatus(endpoint: DirectEndpoint, credential: ClientCredential, publisher: PairingPublisher?): HttpResponse =
    openAuthenticatedClient(endpoint, credential).use { client ->
        val response = client.request("GET", "/app/network/api/status", emptyMap(), ByteArray(0))
        val snapshot = publisher?.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed
        if (publisher != null && snapshot != null) app.solstone.core.pl.refreshDirectEndpoints(client, publisher, snapshot, endpoint)
        response
    }

fun pairAndProbe(
    pairLink: String,
    deviceLabel: String,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    endpointStore: EndpointStore,
    journalVersionStore: JournalVersionStore? = null,
    coordinator: JournalVersionRefreshCoordinator? = null,
    mutator: IdentityMutator? = null,
    relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    journalMarkStore: JournalMarkStore? = null,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    publisher: PairingPublisher? = null,
    onDialOutcome: ((DirectEndpoint, DialOutcome) -> Unit)? = null,
    confirmation: JournalConfirmationStore? = null,
): PairProbeResult = pairAndProbeWithCancel(
    pairLink = pairLink,
    deviceLabel = deviceLabel,
    credentialStore = credentialStore,
    identityStore = identityStore,
    endpointStore = endpointStore,
    sessionOpener = ::openCertlessSession,
    localInterfaces = readLocalIPv4Interfaces(),
    journalVersionStore = journalVersionStore,
    coordinator = coordinator,
    mutator = mutator,
    relayAccessCoordinator = relayAccessCoordinator,
    journalMarkStore = journalMarkStore,
    journalIdentityCoordinator = journalIdentityCoordinator,
    publisher = publisher,
    onDialOutcome = onDialOutcome,
    confirmation = confirmation,
    statusProbe = { ep, cred -> probeDirectStatus(ep, cred, publisher) },
)

internal fun pairAndProbe(
    pairLink: String,
    deviceLabel: String,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    endpointStore: EndpointStore,
    sessionOpener: (DirectEndpoint, ByteArray) -> CertlessSession,
    localInterfaces: List<LocalIPv4Interface>,
    materialFactory: (String) -> DirectPairMaterial = ::generateDirectPairMaterial,
    statusProbe: (DirectEndpoint, ClientCredential) -> HttpResponse = { ep, cred -> probeDirectStatus(ep, cred, null) },
    journalVersionStore: JournalVersionStore? = null,
    coordinator: JournalVersionRefreshCoordinator? = null,
    mutator: IdentityMutator? = null,
    relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    journalMarkStore: JournalMarkStore? = null,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    publisher: PairingPublisher? = null,
    onDialOutcome: ((DirectEndpoint, DialOutcome) -> Unit)? = null,
    confirmation: JournalConfirmationStore? = null,
    directDialStaggerMs: Long = DIRECT_DIAL_STAGGER_MS,
): PairProbeResult = pairAndProbeWithCancel(
    pairLink = pairLink,
    deviceLabel = deviceLabel,
    credentialStore = credentialStore,
    identityStore = identityStore,
    endpointStore = endpointStore,
    sessionOpener = { ep, caFp, _ -> sessionOpener(ep, caFp) },
    localInterfaces = localInterfaces,
    materialFactory = materialFactory,
    statusProbe = statusProbe,
    journalVersionStore = journalVersionStore,
    coordinator = coordinator,
    mutator = mutator,
    relayAccessCoordinator = relayAccessCoordinator,
    journalMarkStore = journalMarkStore,
    journalIdentityCoordinator = journalIdentityCoordinator,
    publisher = publisher,
    onDialOutcome = onDialOutcome,
    confirmation = confirmation,
    directDialStaggerMs = directDialStaggerMs,
)

private fun pairAndProbeWithCancel(
    pairLink: String,
    deviceLabel: String,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    endpointStore: EndpointStore,
    sessionOpener: (DirectEndpoint, ByteArray, DialCancelSignal) -> CertlessSession,
    localInterfaces: List<LocalIPv4Interface>,
    materialFactory: (String) -> DirectPairMaterial = ::generateDirectPairMaterial,
    statusProbe: (DirectEndpoint, ClientCredential) -> HttpResponse = { ep, cred -> probeDirectStatus(ep, cred, null) },
    journalVersionStore: JournalVersionStore? = null,
    coordinator: JournalVersionRefreshCoordinator? = null,
    mutator: IdentityMutator? = null,
    relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    journalMarkStore: JournalMarkStore? = null,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    publisher: PairingPublisher? = null,
    onDialOutcome: ((DirectEndpoint, DialOutcome) -> Unit)? = null,
    confirmation: JournalConfirmationStore? = null,
    directDialStaggerMs: Long = DIRECT_DIAL_STAGGER_MS,
): PairProbeResult {

    val link = parseDirectPairLink(pairLink)
    val ordered = orderCandidatesBySubnet(link.candidates, localInterfaces)
    val material = materialFactory(deviceLabel)
    // Every candidate's outcome is reported, not only the last one's. Reporting must never change
    // the pairing itself.
    fun report(endpoint: DirectEndpoint, outcome: DialOutcome) {
        runCatching { onDialOutcome?.invoke(endpoint, outcome) }
    }

    // Per proto/pairing.md (multi-candidate form), stagger connection establishment across
    // candidates and commit at most one nonce-bearing pair request on the first connection up.
    val (endpoint, pairSession) = raceDirectDials(
        ordered = ordered,
        caFingerprintPrefix = link.caFingerprintPrefix,
        openSession = sessionOpener,
        staggerMs = directDialStaggerMs,
        report = ::report,
    )

    val pinned = pairSession.handshakePinned
    val peerLeafDer = pairSession.peerLeafDer
    val pairHttp = try {
        val pairPath = "/app/network/pair?token=" + link.nonce
        val pairHeaders = mapOf("content-type" to "application/json")
        val pairBody = material.requestBody
        pairSession.session.use { session ->
            session.request("POST", pairPath, pairHeaders, pairBody)
        }
    } catch (e: Exception) {
        val refusal = journalRefusalIn(e)
        if (refusal != null) {
            if (refusal.alertCode == ALERT_CERTIFICATE_REQUIRED) {
                report(endpoint, DialOutcome.CONNECTED)
                throw DirectPairCodeExpiredException(endpoint.host, endpoint.port, refusal)
            }
            val raw = (refusal.cause as? Exception) ?: e
            report(endpoint, classifyDialFailure(raw))
            throw directPairFailure(endpoint, raw)
        }
        report(endpoint, classifyDialFailure(e))
        throw directPairFailure(endpoint, e)
    }

    when (classifyPairResponseStatus(pairHttp.status)) {
        DialDecision.SUCCEED -> {
            val resp = PairResponse.fromJson(pairHttp.bodyText())
            val caDer = pemToDer(resp.caChain.first(), "CERTIFICATE")
            if (!startsWith(sha256(caDer), link.caFingerprintPrefix)) {
                report(endpoint, DialOutcome.NOT_VERIFIED)
                throw DirectPairNotVerifiedException(
                    endpoint.host,
                    endpoint.port,
                    "pair response CA fingerprint did not match QR pin",
                )
            }
            try {
                assertDirectPairIdentity(resp.instanceId, resp.caChain.first(), caDer, peerLeafDer)
            } catch (e: CaPinException) {
                report(endpoint, DialOutcome.NOT_VERIFIED)
                throw SSLException("direct pair response did not match the pinned CA", e)
            }
            report(endpoint, DialOutcome.CONNECTED)
            val clientCertificate = certificateFromPem(resp.clientCert)
            val clientDer = clientCertificate.encoded
            if ("sha256:" + sha256Hex(clientDer) != resp.fingerprint) {
                throw SSLException("pair response client fingerprint mismatch")
            }
            if (!clientCertificate.publicKey.encoded.contentEquals(material.publicKeySpki)) {
                throw SSLException("pair response client certificate key mismatch")
            }

            val bootstrapAccess = when (val access = resp.relayAccess) {
                is PairRelayAccess.Object -> {
                    when (val parsed = parseRelayAccessMap(access.fields, resp.instanceId)) {
                        is RelayAccessResponse.Ready -> parsed
                        else -> null
                    }
                }
                else -> null
            }

            val credential = ClientCredential(material.privateKeyPem, resp.clientCert, resp.caChain)
            val home = PairedHome(
                instanceId = resp.instanceId,
                homeLabel = resp.homeLabel,
                relayOrigin = bootstrapAccess?.relayOrigin,
                caChainFingerprint = "sha256:" + sha256Hex(caDer),
                clientCertFingerprint = "sha256:" + sha256Hex(clientDer),
                observerHandle = null,
                deviceToken = bootstrapAccess?.deviceToken,
                expiresAt = bootstrapAccess?.expiresAt,
                state = IdentityState.PAIRED,
            )
            return persistOrReturnDirectPairResult(
                home = home,
                credential = credential,
                endpoint = endpoint,
                knownEndpoints = (ordered + app.solstone.core.pl.advertisedDirectEndpoints(resp.localEndpoints)).distinct(),
                handshakePinned = pinned,
                pairStatus = pairHttp.status,
                credentialStore = credentialStore,
                identityStore = identityStore,
                endpointStore = endpointStore,
                statusProbe = statusProbe,
                journalVersionStore = journalVersionStore,
                coordinator = coordinator,
                mutator = mutator,
                relayAccessCoordinator = relayAccessCoordinator,
                journalMarkStore = journalMarkStore,
                journalIdentityCoordinator = journalIdentityCoordinator,
                publisher = publisher,
                confirmation = confirmation,
            )
        }
        DialDecision.TERMINAL -> {
            report(endpoint, DialOutcome.CONNECTED)
            throw DirectPairCodeExpiredException(endpoint.host, endpoint.port)
        }
        DialDecision.ADVANCE -> {
            report(endpoint, DialOutcome.CONNECTED)
            throw directPairFailure(
                endpoint,
                IOException("pair failed HTTP " + pairHttp.status),
            )
        }
    }
}

/**
 * Per-dial cancellation latch that closes registered sockets immediately when a sibling candidate
 * wins or the pairing is interrupted, unblocking [Socket.connect] and [SSLSocket.startHandshake].
 */
internal class DialCancelSignal {
    private val lock = Any()
    private var cancelled = false
    private val resources = mutableListOf<AutoCloseable>()

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    fun register(resource: AutoCloseable) {
        val closeNow = synchronized(lock) {
            if (cancelled) {
                true
            } else {
                if (resources.none { it === resource }) {
                    resources += resource
                }
                false
            }
        }
        if (closeNow) runCatching { resource.close() }
    }

    fun unregister(resource: AutoCloseable) {
        synchronized(lock) { resources.removeAll { it === resource } }
    }

    fun cancel() {
        val toClose = synchronized(lock) {
            if (cancelled) return
            cancelled = true
            resources.toList().also { resources.clear() }
        }
        toClose.forEach { runCatching { it.close() } }
    }
}

/**
 * Opens a certless CA-pinned connection to one candidate in [ordered], without writing any
 * request bytes. Dials start in order, each [staggerMs] after the newest or immediately when the
 * newest in-flight dial fails (or none remain in flight). The first connection up is returned;
 * every other dial is cancelled and any late connection is closed before any request byte is sent.
 */
private fun raceDirectDials(
    ordered: List<DirectEndpoint>,
    caFingerprintPrefix: ByteArray,
    openSession: (DirectEndpoint, ByteArray, DialCancelSignal) -> CertlessSession,
    staggerMs: Long,
    report: (DirectEndpoint, DialOutcome) -> Unit,
): Pair<DirectEndpoint, CertlessSession> {
    if (ordered.isEmpty()) {
        throw IOException("all pair candidates exhausted")
    }

    val lock = ReentrantLock()
    val stateChanged = lock.newCondition()
    val cancelSignals = Array(ordered.size) { DialCancelSignal() }
    val dialThreads = arrayOfNulls<Thread>(ordered.size)

    var nextIndex = 0
    var inFlight = 0
    var settled = false
    var winner: Pair<Int, CertlessSession>? = null
    var closedWindowRefusal: Pair<Int, Throwable>? = null
    var fatalThrowable: Throwable? = null
    val failures = ArrayList<Pair<Int, Exception>>(ordered.size)
    var reportedFailureCount = 0
    var nextStaggerDeadlineNanos = 0L
    val staggerNanos = TimeUnit.MILLISECONDS.toNanos(staggerMs.coerceAtLeast(0L))

    fun startNextDialLocked() {
        if (Thread.currentThread().isInterrupted) {
            throw InterruptedException()
        }
        val index = nextIndex++
        val endpoint = ordered[index]
        val signal = cancelSignals[index]
        inFlight++
        if (nextIndex < ordered.size) {
            nextStaggerDeadlineNanos = System.nanoTime() + staggerNanos
        }
        val thread = Thread(
            {
                if (signal.isCancelled) {
                    lock.withLock {
                        inFlight--
                        stateChanged.signalAll()
                    }
                    return@Thread
                }
                try {
                    val session = openSession(endpoint, caFingerprintPrefix, signal)
                    var mustClose = false
                    lock.withLock {
                        inFlight--
                        if (settled) {
                            mustClose = true
                        } else {
                            settled = true
                            winner = index to session
                            stateChanged.signalAll()
                        }
                    }
                    if (mustClose) {
                        runCatching { session.session.close() }
                    }
                } catch (e: Exception) {
                    lock.withLock {
                        inFlight--
                        if (!settled) {
                            val refusal = journalRefusalIn(e)
                            if (refusal != null && refusal.alertCode == ALERT_CERTIFICATE_REQUIRED) {
                                settled = true
                                closedWindowRefusal = index to refusal
                            } else {
                                val recorded = if (refusal != null) (refusal.cause as? Exception) ?: e else e
                                failures.add(index to recorded)
                            }
                            stateChanged.signalAll()
                        }
                    }
                } catch (t: Throwable) {
                    lock.withLock {
                        inFlight--
                        if (!settled) {
                            settled = true
                            fatalThrowable = t
                            stateChanged.signalAll()
                        }
                    }
                }
            },
            "direct-pair-dial-$index",
        ).apply { isDaemon = true }
        dialThreads[index] = thread
        try {
            thread.start()
        } catch (t: Throwable) {
            dialThreads[index] = null
            inFlight--
            throw t
        }
    }

    fun cancelOtherDials(keepIndex: Int) {
        for (i in ordered.indices) {
            if (i == keepIndex) continue
            cancelSignals[i].cancel()
            dialThreads[i]?.interrupt()
        }
    }

    fun abortAllLocked() {
        var lateWinner: CertlessSession? = null
        lock.withLock {
            settled = true
            lateWinner = winner?.second
            winner = null
        }
        lateWinner?.let { runCatching { it.session.close() } }
        cancelOtherDials(keepIndex = -1)
    }

    try {
        if (Thread.currentThread().isInterrupted) {
            lock.withLock { settled = true }
            throw InterruptedIOException("direct pairing interrupted")
        }

        lock.withLock {
            startNextDialLocked()
        }

        while (true) {
            var toReport: List<Pair<Int, Exception>> = emptyList()
            var done = false
            lock.withLock {
                if (reportedFailureCount < failures.size) {
                    toReport = failures.subList(reportedFailureCount, failures.size).toList()
                    reportedFailureCount = failures.size
                }
                if (
                    !settled &&
                    toReport.isNotEmpty() &&
                    nextIndex < ordered.size &&
                    (inFlight == 0 || toReport.any { it.first == nextIndex - 1 })
                ) {
                    startNextDialLocked()
                }
                if (settled || (inFlight == 0 && nextIndex == ordered.size)) {
                    settled = true
                    done = true
                }
            }
            for ((idx, err) in toReport) {
                report(ordered[idx], classifyDialFailure(err))
            }
            if (done) break

            lock.withLock {
                while (!settled && reportedFailureCount == failures.size && (inFlight > 0 || nextIndex < ordered.size)) {
                    if (Thread.currentThread().isInterrupted) {
                        throw InterruptedException()
                    }
                    if (nextIndex < ordered.size) {
                        val remaining = nextStaggerDeadlineNanos - System.nanoTime()
                        if (remaining <= 0L) {
                            startNextDialLocked()
                            continue
                        }
                        stateChanged.awaitNanos(remaining)
                    } else {
                        stateChanged.await()
                    }
                }
            }
        }
    } catch (_: InterruptedException) {
        abortAllLocked()
        Thread.currentThread().interrupt()
        throw InterruptedIOException("direct pairing interrupted")
    } catch (t: Throwable) {
        abortAllLocked()
        throw t
    }

    val won = winner
    if (won != null) {
        cancelOtherDials(keepIndex = won.first)
        if (Thread.currentThread().isInterrupted) {
            runCatching { won.second.session.close() }
            throw InterruptedIOException("direct pairing interrupted")
        }
        return ordered[won.first] to won.second
    }

    cancelOtherDials(keepIndex = -1)

    fatalThrowable?.let { throw it }

    closedWindowRefusal?.let { (index, refusal) ->
        val endpoint = ordered[index]
        report(endpoint, DialOutcome.CONNECTED)
        throw DirectPairCodeExpiredException(endpoint.host, endpoint.port, refusal)
    }

    // Pick the final error in dial order, not finish order.
    val orderedFailures = failures.sortedBy { it.first }
    val firstCaMismatch = orderedFailures.firstOrNull { (_, err) ->
        err is SSLException && err.message == PAIR_TLS_CA_PIN_MISMATCH
    }?.let { (index, _) -> ordered[index] }
    if (firstCaMismatch != null) {
        throw DirectPairNotVerifiedException(
            firstCaMismatch.host,
            firstCaMismatch.port,
            "scanned a pair link whose host did not match its CA pin",
        )
    }
    val last = orderedFailures.lastOrNull()
    val endpoint = last?.let { ordered[it.first] }
    val failure = last?.second ?: IOException("all pair candidates exhausted")
    throw directPairFailure(endpoint, failure)
}

internal fun directPairFailure(endpoint: DirectEndpoint?, failure: Exception): Exception =
    if (endpoint == null) failure else DirectPairEndpointException(endpoint.host, endpoint.port, failure)

internal fun persistOrReturnDirectPairResult(
    home: PairedHome,
    credential: ClientCredential,
    endpoint: DirectEndpoint,
    handshakePinned: Boolean,
    pairStatus: Int,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    endpointStore: EndpointStore,
    statusProbe: (DirectEndpoint, ClientCredential) -> HttpResponse,
    journalVersionStore: JournalVersionStore? = null,
    coordinator: JournalVersionRefreshCoordinator? = null,
    mutator: IdentityMutator? = null,
    relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    journalMarkStore: JournalMarkStore? = null,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    publisher: app.solstone.core.identity.PairingPublisher? = null,
    confirmation: JournalConfirmationStore? = null,
    knownEndpoints: List<DirectEndpoint> = listOf(endpoint),
): PairProbeResult {
    val activePublisher = requireNotNull(publisher) { "PairingPublisher is required" }
    val prior = (activePublisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed)?.home
        ?: (if (mutator != null) mutator.current() else identityStore.load())
    val isSameCert = prior?.instanceId == home.instanceId &&
        prior.clientCertFingerprint == home.clientCertFingerprint &&
        prior.state == IdentityState.PAIRED

    if (isSameCert) {
        if (home.deviceToken != null && home.relayOrigin != null) {
            val res = activePublisher.updateRelayAccess(
                expectedPairing = app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint),
                relayOrigin = requireNotNull(home.relayOrigin),
                deviceToken = requireNotNull(home.deviceToken),
                expiresAt = home.expiresAt,
            )
            if (res !is app.solstone.core.identity.GraphMutationResult.Applied) {
                if (res is app.solstone.core.identity.GraphMutationResult.PersistenceFailed) {
                    throw res.cause as? Exception ?: IOException("pairing graph update failed", res.cause)
                }
                throw IOException("pairing graph update failed")
            }
        }
        val current = activePublisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed
        if (current != null) activePublisher.replaceDirectEndpoints(current, knownEndpoints)
        val targetEndpoint = endpoint
        val retainedCredential = credentialStore.load()
        if (retainedCredential != null) {
            coordinator?.onUsableConnection(prior.instanceId, prior.caChainFingerprint, prior.clientCertFingerprint) {
                app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(prior.instanceId, prior.clientCertFingerprint), targetEndpoint) { openAuthenticatedClient(targetEndpoint, retainedCredential) }
            }
            relayAccessCoordinator?.onUsableConnection(prior.instanceId, prior.caChainFingerprint, prior.clientCertFingerprint) {
                app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(prior.instanceId, prior.clientCertFingerprint), targetEndpoint) { openAuthenticatedClient(targetEndpoint, retainedCredential) }
            }
        }
        return PairProbeResult(
            handshakePinned = handshakePinned,
            pairStatus = pairStatus,
            statusStatus = 200,
            statusBody = "",
            endpoint = targetEndpoint,
            connectionMode = DirectPairConnectionMode.ALREADY_CONNECTED,
        )
    }
    val connectionMode = if (prior?.instanceId == home.instanceId) {
        coordinator?.onPairingChanged()
        relayAccessCoordinator?.onPairingChanged()
        journalIdentityCoordinator?.onPairingChanged()
        DirectPairConnectionMode.RECONNECTING
    } else {
        coordinator?.onIdentityChanged() ?: journalVersionStore?.clear()
        relayAccessCoordinator?.onIdentityChanged()
        journalIdentityCoordinator?.onIdentityChanged() ?: journalMarkStore?.clear()
        DirectPairConnectionMode.PAIRING
    }

    val res = activePublisher.withMutationBoundary {
        prepareInstall(activePublisher, confirmation, app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint))
        activePublisher.installOrReplace(
            home = home,
            credential = credential,
            directEndpoint = endpoint,
            directEndpoints = knownEndpoints,
            isDirectAssociated = false,
            provenance = app.solstone.core.identity.PairingProvenance.FRESH_LINK,
        )
    }
    if (res !is app.solstone.core.identity.GraphMutationResult.Applied) {
        if (res is app.solstone.core.identity.GraphMutationResult.PersistenceFailed) {
            throw res.cause as? Exception ?: IOException("pairing graph install failed", res.cause)
        }
        throw IOException("pairing graph install failed")
    }

    val statusHttp = try {
        statusProbe(endpoint, credential)
    } catch (e: Exception) {
        runCatching {
            activePublisher.associateDirectIfProven(
                expectedPairing = app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint),
                endpoint = endpoint,
                proof = { true },
            )
        }
        throw e
    }
    val isAssociated = statusHttp.status == 200

    if (isAssociated) {
        val associated = activePublisher.associateDirectIfProven(
            expectedPairing = app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint),
            endpoint = endpoint,
            proof = { true },
        )
        if (!associated) throw IOException("direct route association failed")
        coordinator?.onUsableConnection(home.instanceId, home.caChainFingerprint, home.clientCertFingerprint) {
            app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint), endpoint) { openAuthenticatedClient(endpoint, credential) }
        }
        relayAccessCoordinator?.onUsableConnection(home.instanceId, home.caChainFingerprint, home.clientCertFingerprint) {
            app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint), endpoint) { openAuthenticatedClient(endpoint, credential) }
        }
    }
    return PairProbeResult(
        handshakePinned = handshakePinned,
        pairStatus = pairStatus,
        statusStatus = statusHttp.status,
        statusBody = statusHttp.bodyText(),
        endpoint = endpoint,
        connectionMode = connectionMode,
    )
}



/**
 * Open an authenticated mTLS PL session to [endpoint] using a previously persisted
 * [credential] and wrap it as a reusable [ConscryptPlHttpClient]. This is the seam a
 * paired observer reuses across process restarts to register, ingest, and reconcile —
 * pairing happens once (see [pairAndProbe]); every later request opens an authenticated
 * client from the stored credential. Caller owns the returned client and must close it.
 */
fun openAuthenticatedClient(
    endpoint: DirectEndpoint,
    credential: ClientCredential,
    streamObserver: PlStreamObserver? = null,
    directDialObserver: DirectDialObserver? = null,
    verdictListener: app.solstone.core.pl.JournalVerdictListener? = null,
): ConscryptPlHttpClient =
    ConscryptPlHttpClient(
        openAuthenticatedSession(
            endpoint,
            credential,
            streamObserver,
            directDialObserver,
            verdictListener,
        ),
    )

/** Open through the already committed direct or relay lease selected by the pairing graph. */
fun openAuthenticatedLeaseClient(lease: PairingLease): ConscryptPlHttpClient = when (lease) {
    is PairingLease.Direct -> openAuthenticatedClient(
        DirectEndpoint(lease.endpoint.host, lease.endpoint.port),
        lease.credential,
    )
    is PairingLease.Relay -> openRelaySyncClient(
        lease.relayOrigin,
        lease.instanceId,
        lease.deviceToken,
        lease.credential,
    )
}

internal class CertlessSession(
    val session: MuxSession,
    val handshakePinned: Boolean,
    /** The leaf the handshake proved. The real opener always sets it. */
    val peerLeafDer: ByteArray? = null,
)

/**
 * The handshake checks the peer's certificate chain against the pairing link's CA pin before this
 * client's Finished (`proto/session.md` § 7). Once it completes, the journal's pairing-window
 * verdict is still to come, so the session reads through a [VerdictWindowDuplex] that surfaces a
 * received fatal alert before the journal's first application byte.
 */
internal fun openCertlessSession(
    endpoint: DirectEndpoint,
    caFingerprintPrefix: ByteArray,
    cancelSignal: DialCancelSignal? = null,
): CertlessSession {
    if (cancelSignal?.isCancelled == true) {
        throw InterruptedIOException("direct pair dial cancelled")
    }
    val check = DirectPairingPeerCheck(caFingerprintPrefix)
    val socket = connectedSslSocket(
        directPairingFactory(check),
        endpoint.host,
        endpoint.port,
        cancelSignal = cancelSignal,
    )
    try {
        // Bound the TLS handshake to CONNECT_TIMEOUT_MS too so a peer that completes TCP and
        // stalls TLS does not hold the dial for SOCKET_TIMEOUT_MS, then restore SOCKET_TIMEOUT_MS
        // before handing the session to the pair request.
        socket.soTimeout = CONNECT_TIMEOUT_MS
        socket.enabledProtocols = requireTls13(socket.supportedProtocols)
        try {
            socket.startHandshake()
        } catch (e: Exception) {
            check.pinMismatch?.let { throw SSLException(PAIR_TLS_CA_PIN_MISMATCH, it) }
            throw e
        }
        val leafDer = check.peerLeafDer
        if (!check.verified || leafDer == null) {
            throw SSLException(PAIR_TLS_CA_PIN_MISMATCH)
        }
        if (cancelSignal?.isCancelled == true) {
            throw InterruptedIOException("direct pair dial cancelled")
        }
        socket.soTimeout = SOCKET_TIMEOUT_MS
        val duplex = VerdictWindowDuplex(SocketByteDuplex(socket), listener = null)
        val session = MuxSession(duplex)
        // Ownership transfers to the race coordinator only once the session is constructed.
        cancelSignal?.unregister(socket)
        return CertlessSession(session, true, leafDer)
    } catch (t: Throwable) {
        cancelSignal?.unregister(socket)
        runCatching { socket.close() }
        throw t
    }
}

/**
 * The handshake checks the journal's certificate against the pinned CA before this client's
 * Finished. Once it completes, the journal's verdict on this device is still to come, so the
 * session reads through a [VerdictWindowDuplex] that names a refusal and tells [verdictListener].
 */
private fun openAuthenticatedSession(
    endpoint: DirectEndpoint,
    credential: ClientCredential,
    streamObserver: PlStreamObserver?,
    directDialObserver: DirectDialObserver?,
    verdictListener: app.solstone.core.pl.JournalVerdictListener?,
): MuxSession {
    val check = JournalPeerCheck(credential)
    val socket = connectedSslSocket(
        authenticatedFactory(credential, check),
        endpoint.host,
        endpoint.port,
        directDialObserver,
    )
    try {
        configureSocket(socket)
        try {
            socket.startHandshake()
        } catch (e: Exception) {
            throw check.explain(e, app.solstone.core.pl.displayAddress(endpoint.host, endpoint.port))
        }
        val raw = SocketByteDuplex(socket)
        val duplex = if (check.verified) VerdictWindowDuplex(raw, verdictListener) else raw
        return MuxSession(duplex, streamObserver)
    } catch (e: Exception) {
        socket.close()
        throw e
    }
}

private fun notifyDirectDialObserver(
    observer: DirectDialObserver?,
    endpoint: DirectEndpoint,
) {
    try {
        observer?.onDirectDialAttempt(endpoint.host, endpoint.port)
    } catch (_: Throwable) {
        // Optional gate telemetry must never change the production direct dial.
    }
}

private fun connectedSslSocket(
    factory: SSLSocketFactory,
    host: String,
    port: Int,
    directDialObserver: DirectDialObserver? = null,
    cancelSignal: DialCancelSignal? = null,
): SSLSocket {
    val plainSocket = Socket()
    cancelSignal?.register(plainSocket)
    try {
        if (cancelSignal?.isCancelled == true) {
            throw InterruptedIOException("direct pair dial cancelled")
        }
        notifyDirectDialObserver(directDialObserver, DirectEndpoint(host, port))
        plainSocket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        val sslSocket = factory.createSocket(plainSocket, host, port, true) as SSLSocket
        cancelSignal?.register(sslSocket)
        cancelSignal?.unregister(plainSocket)
        return sslSocket
    } catch (t: Throwable) {
        cancelSignal?.unregister(plainSocket)
        runCatching { plainSocket.close() }
        throw t
    }
}

fun readLocalIPv4Interfaces(): List<LocalIPv4Interface> {
    return try {
        val out = mutableListOf<LocalIPv4Interface>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (interfaces.hasMoreElements()) {
            val networkInterface = interfaces.nextElement()
            if (!networkInterface.isUp || networkInterface.isLoopback) {
                continue
            }
            networkInterface.interfaceAddresses.forEach { interfaceAddress ->
                val address = interfaceAddress.address
                if (address is Inet4Address) {
                    val hostAddress = address.hostAddress ?: return@forEach
                    if (!hostAddress.startsWith("127.") && !hostAddress.startsWith("169.254.")) {
                        out.add(LocalIPv4Interface(hostAddress, interfaceAddress.networkPrefixLength.toInt()))
                    }
                }
            }
        }
        out
    } catch (_: SocketException) {
        emptyList()
    }
}

private fun configureSocket(socket: SSLSocket) {
    socket.soTimeout = SOCKET_TIMEOUT_MS
    socket.enabledProtocols = requireTls13(socket.supportedProtocols)
}

private const val CONNECT_TIMEOUT_MS = 5000
private const val DIRECT_DIAL_STAGGER_MS = 500L
internal const val PAIR_TLS_CA_PIN_MISMATCH = "pair TLS peer chain did not match QR CA pin"
