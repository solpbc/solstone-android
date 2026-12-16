// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.hex
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.DirectDialObserver
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HandshakeFailure
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.LocalIPv4Interface
import app.solstone.core.pl.PairRequest
import app.solstone.core.pl.PlStreamObserver
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.advertisedDirectEndpoints
import app.solstone.core.pl.orderCandidatesBySubnet
import app.solstone.core.pl.parseDirectPairLink
import app.solstone.core.pl.toJson
import app.solstone.core.rust.PhoneRust
import java.io.IOException
import java.io.InterruptedIOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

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
    publisher: PairingPublisher,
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

private val nextPairOpId = AtomicLong(1L)

internal fun runCancellableSplPairStart(reqJson: String, opId: Long, publisher: PairingPublisher?): SplEnvelope {
    if (Thread.currentThread().isInterrupted) {
        throw InterruptedIOException("pairing interrupted")
    }
    val responseRef = AtomicReference<ByteArray?>(null)
    val errorRef = AtomicReference<Throwable?>(null)
    val abandoned = AtomicBoolean(false)
    val done = CountDownLatch(1)
    Thread(
        {
            try {
                // Cancellation can return to the caller before the native operation exits.
                val res = publisher?.reserveLegacy().use {
                    if (abandoned.get()) return@Thread
                    PhoneRust.withZeroedUtf8Bytes(reqJson) { PhoneRust.splPairStart(it) }
                }
                if (!responseRef.compareAndSet(null, res)) {
                    res.fill(0)
                } else if (abandoned.get()) {
                    responseRef.getAndSet(null)?.fill(0)
                }
            } catch (t: Throwable) {
                errorRef.set(t)
            } finally {
                done.countDown()
            }
        },
        "spl-pair-$opId",
    ).apply {
        isDaemon = true
        start()
    }
    try {
        done.await()
    } catch (_: InterruptedException) {
        abandoned.set(true)
        try {
            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var cancelledRegistered = false
            while (true) {
                if (!cancelledRegistered) {
                    val env = runCatching { invokeSplNoReq { PhoneRust.splPairCancel(opId) } }.getOrNull()
                    if (env is SplEnvelope.Ok && env.value["cancelled"] == true) {
                        cancelledRegistered = true
                    }
                }
                val remainingNanos = deadlineNanos - System.nanoTime()
                if (remainingNanos <= 0L) break
                val stepNanos = if (cancelledRegistered) {
                    remainingNanos
                } else {
                    minOf(remainingNanos, TimeUnit.MILLISECONDS.toNanos(20))
                }
                val finished = try {
                    done.await(stepNanos, TimeUnit.NANOSECONDS)
                } catch (_: InterruptedException) {
                    false
                }
                if (finished) break
            }
        } finally {
            responseRef.getAndSet(null)?.fill(0)
            Thread.currentThread().interrupt()
        }
        throw InterruptedIOException("pairing interrupted")
    }
    errorRef.get()?.let { err ->
        responseRef.getAndSet(null)?.fill(0)
        throw err
    }
    val bytes = responseRef.getAndSet(null)
        ?: throw IOException("spl_pair_start produced no response")
    return PhoneRust.withZeroedBytes(bytes) { parseSplEnvelopeBytes(it) }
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
): PairProbeResult = pairAndProbeInternal(
    pairLink = pairLink,
    deviceLabel = deviceLabel,
    credentialStore = credentialStore,
    identityStore = identityStore,
    endpointStore = endpointStore,
    localInterfaces = readLocalIPv4Interfaces(),
    statusProbe = { ep, cred -> probeDirectStatus(ep, cred, publisher) },
    journalVersionStore = journalVersionStore,
    coordinator = coordinator,
    mutator = mutator,
    relayAccessCoordinator = relayAccessCoordinator,
    journalMarkStore = journalMarkStore,
    journalIdentityCoordinator = journalIdentityCoordinator,
    publisher = publisher,
    onDialOutcome = onDialOutcome,
    confirmation = confirmation,
    directDialStaggerMs = DIRECT_DIAL_STAGGER_MS,
)

internal fun pairAndProbeInternal(
    pairLink: String,
    deviceLabel: String,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    endpointStore: EndpointStore,
    localInterfaces: List<LocalIPv4Interface> = readLocalIPv4Interfaces(),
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
    onPairOpAllocated: ((Long) -> Unit)? = null,
): PairProbeResult = publisher?.reserveLegacy().use {
    val link = parseDirectPairLink(pairLink)
    val ordered = orderCandidatesBySubnet(link.candidates, localInterfaces)
    if (ordered.isEmpty()) {
        throw IOException("all pair candidates exhausted")
    }

    fun report(endpoint: DirectEndpoint, outcome: DialOutcome) {
        runCatching { onDialOutcome?.invoke(endpoint, outcome) }
    }

    fun reportOutcome(outcome: SplCandidateOutcome) {
        val ep = DirectEndpoint(outcome.host, outcome.port)
        val dialOutcome = when {
            outcome.succeeded || outcome.errorCode == "pair_window_closed" -> DialOutcome.CONNECTED
            outcome.errorCode == "unknown_journal" || outcome.errorCode == "tls" || outcome.alertCode != null -> DialOutcome.NOT_VERIFIED
            outcome.errorCode == "timed_out" -> DialOutcome.NO_ANSWER
            else -> DialOutcome.FAILED
        }
        report(ep, dialOutcome)
    }

    val opId = nextPairOpId.incrementAndGet()
    onPairOpAllocated?.invoke(opId)
    val reqJson = toJson(
        mapOf(
            "op_id" to opId,
            "direct" to mapOf(
                "candidates" to ordered.map { mapOf("host" to it.host, "port" to it.port) },
                "nonce_hex" to link.nonce,
                "ca_fp_prefix_hex" to hex(link.caFingerprintPrefix),
            ),
            "device_label" to deviceLabel,
            "additional_fields" to mapOf("platform" to PairRequest.PLATFORM),
            "stagger_ms" to directDialStaggerMs.coerceAtLeast(0L),
            "strict_https" to true,
        ),
    )

    when (val env = runCancellableSplPairStart(reqJson, opId, publisher)) {
        is SplEnvelope.Ok -> {
            val outcomes = parseOutcomesList(env.value["outcomes"])
            outcomes.forEach(::reportOutcome)

            val credMap = env.value["credential"] as? Map<*, *>
                ?: throw IOException("spl_pair_start missing credential")
            val winningMap = env.value["winning_endpoint"] as? Map<*, *>
            val winningEndpoint = if (winningMap != null) {
                DirectEndpoint(
                    (winningMap["host"] as? String) ?: ordered.first().host,
                    (winningMap["port"] as? Number)?.toInt() ?: ordered.first().port,
                )
            } else {
                ordered.first()
            }
            val pairStatus = (env.value["pair_status"] as? Number)?.toInt() ?: 200
            val privateKeyPem = credMap["client_key_pem"] as? String
                ?: throw IOException("spl_pair_start credential missing client_key_pem")
            val clientCertPem = credMap["client_cert_pem"] as? String
                ?: throw IOException("spl_pair_start credential missing client_cert_pem")
            val caChainPem = (credMap["ca_chain_pem"] as? List<*>)?.mapNotNull { it as? String }
                ?.takeIf { it.isNotEmpty() }
                ?: throw IOException("spl_pair_start credential missing ca_chain_pem")
            val instanceId = credMap["instance_id"] as? String
                ?: throw IOException("spl_pair_start credential missing instance_id")
            val homeLabel = (credMap["home_label"] as? String) ?: ""
            val relayOrigin = credMap["relay_origin"] as? String
            val deviceToken = credMap["device_token"] as? String
            val expiresAtUnix = (credMap["device_token_expires_at"] as? Number)?.toLong()
            val expiresAt = expiresAtUnix?.let { Instant.ofEpochSecond(it).toString() }
            val localEndpointsRaw = parseLocalEndpoints(credMap["local_endpoints"])

            val caDer = pemToDer(caChainPem.first(), "CERTIFICATE")
            val clientDer = certificateFromPem(clientCertPem).encoded
            val credential = ClientCredential(privateKeyPem, clientCertPem, caChainPem)
            val home = PairedHome(
                instanceId = instanceId,
                homeLabel = homeLabel,
                relayOrigin = relayOrigin,
                caChainFingerprint = "sha256:" + sha256Hex(caDer),
                clientCertFingerprint = "sha256:" + sha256Hex(clientDer),
                observerHandle = null,
                deviceToken = deviceToken,
                expiresAt = expiresAt,
                state = IdentityState.PAIRED,
            )
            persistOrReturnDirectPairResult(
                home = home,
                credential = credential,
                endpoint = winningEndpoint,
                knownEndpoints = (ordered + advertisedDirectEndpoints(localEndpointsRaw)).distinct(),
                handshakePinned = true,
                pairStatus = pairStatus,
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
        is SplEnvelope.Err -> {
            val err = env.error
            if (err.code == "cancelled") {
                throw InterruptedIOException("direct pairing interrupted")
            }
            err.outcomes.forEach(::reportOutcome)
            throw mapDirectPairError(err, ordered)
        }
    }
}

internal fun mapDirectPairError(err: SplAbiError, ordered: List<DirectEndpoint>): Exception {
    val winnerOutcome = err.outcomes.firstOrNull { it.succeeded }
    val windowClosedOutcome = err.outcomes.firstOrNull {
        it.succeeded || it.errorCode == "pair_window_closed" || it.alertCode == ALERT_CERTIFICATE_REQUIRED
    }
    if (err.windowClosed == true) {
        val ep = windowClosedOutcome?.let { DirectEndpoint(it.host, it.port) } ?: ordered.first()
        val cause = if (err.alertCode == ALERT_CERTIFICATE_REQUIRED || err.code == "pair_window_closed") {
            JournalRefusalException(
                HandshakeFailure.TLS_REFUSED,
                ALERT_CERTIFICATE_REQUIRED,
                SSLException(err.message),
            )
        } else {
            null
        }
        return DirectPairCodeExpiredException(ep.host, ep.port, cause)
    }

    if (err.code == "unknown_journal" ||
        err.failure == "unknown_journal" ||
        err.unknownJournalAddress != null ||
        err.unknownJournalJid != null
    ) {
        val ep = err.outcomes
            .sortedBy { it.ordinal }
            .firstOrNull { it.errorCode == "unknown_journal" }
            ?.let { DirectEndpoint(it.host, it.port) }
            ?: ordered.first()
        return DirectPairNotVerifiedException(
            ep.host,
            ep.port,
            "scanned a pair link whose host did not match its CA pin",
        )
    }

    if (err.code == "pairing") {
        if (err.message.contains("direct pinned ca not found", ignoreCase = true)) {
            val ep = winnerOutcome?.let { DirectEndpoint(it.host, it.port) } ?: ordered.first()
            return DirectPairNotVerifiedException(
                ep.host,
                ep.port,
                "pair response CA fingerprint did not match QR pin",
            )
        }
        return SSLException(err.message)
    }

    if (err.code == "pair_link") {
        return IllegalArgumentException(err.message)
    }

    val ep = winnerOutcome?.let { DirectEndpoint(it.host, it.port) }
        ?: err.outcomes.maxByOrNull { it.ordinal }?.let { DirectEndpoint(it.host, it.port) }
        ?: ordered.lastOrNull()
    val cause: Exception = when {
        err.httpStatus != null -> IOException("pair failed HTTP ${err.httpStatus}")
        err.alertCode != null || err.code == "tls" -> SSLException(err.message)
        err.timedOut == true || err.code == "timed_out" -> SocketTimeoutException(err.message)
        err.code == "io" -> mapRustIoException(err.message)
        else -> IOException(err.message)
    }
    return directPairFailure(ep, cause)
}

internal fun parseOutcomesList(raw: Any?): List<SplCandidateOutcome> =
    (raw as? List<*>)?.mapNotNull { item ->
        val map = item as? Map<*, *> ?: return@mapNotNull null
        val host = map["host"] as? String ?: return@mapNotNull null
        val port = (map["port"] as? Number)?.toInt() ?: return@mapNotNull null
        SplCandidateOutcome(
            ordinal = (map["ordinal"] as? Number)?.toInt() ?: 0,
            host = host,
            port = port,
            succeeded = map["succeeded"] == true,
            errorCode = map["error_code"] as? String,
            alertCode = (map["alert_code"] as? Number)?.toInt(),
            unknownJournalJid = map["unknown_journal_jid"] as? String,
        )
    }.orEmpty()

internal fun parseLocalEndpoints(raw: Any?): List<Map<String, Any?>> =
    (raw as? List<*>)?.mapNotNull { item ->
        val map = item as? Map<*, *> ?: return@mapNotNull null
        LinkedHashMap<String, Any?>().also { out ->
            for ((k, v) in map) {
                if (k is String) out[k] = v
            }
        }
    }.orEmpty()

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
    publisher: PairingPublisher? = null,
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
 * [credential] and wrap it as a reusable [ConscryptPlHttpClient].
 */
fun openAuthenticatedClient(
    endpoint: DirectEndpoint,
    credential: ClientCredential,
    streamObserver: PlStreamObserver? = null,
    directDialObserver: DirectDialObserver? = null,
    verdictListener: JournalVerdictListener? = null,
): ConscryptPlHttpClient =
    ConscryptPlHttpClient(
        RustSplSession.openDirect(
            endpoint = endpoint,
            credential = credential,
            streamObserver = streamObserver,
            directDialObserver = directDialObserver,
            verdictListener = verdictListener,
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

private const val DIRECT_DIAL_STAGGER_MS = 500L
