// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.pl.transport.conscrypt

import app.solstone.core.crypto.CaPinException
import app.solstone.core.crypto.assertCaPin
import app.solstone.core.crypto.buildCsrPem
import app.solstone.core.crypto.caSpkiFp16
import app.solstone.core.crypto.certificateFromPem
import app.solstone.core.crypto.deriveRk
import app.solstone.core.crypto.generateP256KeyPair
import app.solstone.core.crypto.hex
import app.solstone.core.crypto.jidFromCaPem
import app.solstone.core.crypto.pem
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PairRelayAccess
import app.solstone.core.pl.PairRequest
import app.solstone.core.pl.PairResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.PlStreamObserver
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.RelayAccessResponse
import app.solstone.core.pl.RelayDialObserver
import app.solstone.core.pl.RelayOrigin
import app.solstone.core.pl.RelayPairLink
import app.solstone.core.pl.advertisedDirectEndpoints
import app.solstone.core.pl.decodePairRelayAccess
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseProductionRelayOrigin
import app.solstone.core.pl.parseRelayAccessMap
import app.solstone.core.pl.parseRelayTokenReplacement
import app.solstone.core.pl.toJson
import app.solstone.core.rust.PhoneRust
import java.io.Closeable
import java.io.IOException
import java.security.KeyPair
import java.time.Instant
import java.util.concurrent.atomic.AtomicLong

const val SPL_USER_AGENT = "spl"
const val MAX_CONTROL_RESPONSE_BYTES = 64 * 1024

fun interface HttpsPoster {
    fun post(url: String, body: ByteArray, headers: Map<String, String>): HttpResponse
}

interface RelayDialSession : Closeable {
    val client: PlHttpClient
    val peerLeafCertificateDer: ByteArray?
    val peerCertificateChainDer: List<ByteArray>?
}

fun interface RelayPairDialer {
    fun open(host: String, port: Int, rk: ByteArray): RelayDialSession
}

internal object RustDefaultHttpsPoster : HttpsPoster {
    override fun post(url: String, body: ByteArray, headers: Map<String, String>): HttpResponse {
        throw UnsupportedOperationException(
            "Default HTTPS control requests are executed by shared Rust inside refreshDeviceToken and pairOverRelay",
        )
    }
}

internal class RustDefaultRelayPairDialer(
    val streamObserver: PlStreamObserver? = null,
    val dialObserver: RelayDialObserver? = null,
) : RelayPairDialer {
    override fun open(host: String, port: Int, rk: ByteArray): RelayDialSession {
        throw UnsupportedOperationException(
            "Default relay pair sessions are executed by shared Rust inside pairOverRelay",
        )
    }
}

fun defaultHttpsPoster(): HttpsPoster = RustDefaultHttpsPoster

fun defaultRelayPairDialer(
    streamObserver: PlStreamObserver? = null,
    dialObserver: RelayDialObserver? = null,
): RelayPairDialer = RustDefaultRelayPairDialer(
    streamObserver = streamObserver,
    dialObserver = dialObserver,
)

data class RelayPairResult(
    val handshakePinned: Boolean,
    val pairStatus: Int,
    val enrollStatus: Int?,
    val homeLabel: String,
    val relayOrigin: String,
    val relayHost: String,
    val connectionMode: RelayPairConnectionMode = RelayPairConnectionMode.PAIRING,
)

enum class RelayPairConnectionMode { PAIRING, ALREADY_CONNECTED, RECONNECTING }

class RelayPairWindowClosedException(cause: Throwable? = null) :
    IOException("The pairing window is closed, expired, or was already used. Ask for a fresh pair link and try again.", cause)

private val nextRelayPairOpId = AtomicLong(1_000_000L)

fun pairOverRelay(
    link: RelayPairLink,
    deviceLabel: String,
    httpsPoster: HttpsPoster,
    relayPairDialer: RelayPairDialer,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    journalVersionStore: JournalVersionStore? = null,
    coordinator: JournalVersionRefreshCoordinator? = null,
    mutator: IdentityMutator? = null,
    relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    endpointStore: EndpointStore? = null,
    journalMarkStore: JournalMarkStore? = null,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    publisher: PairingPublisher? = null,
    keyPairFactory: () -> KeyPair = { generateP256KeyPair() },
    confirmation: JournalConfirmationStore? = null,
): RelayPairResult = publisher?.reserveLegacy().use {
    val rawOrigin = link.relayOrigin ?: DEFAULT_RELAY_ORIGIN
    if (rawOrigin.endsWith("/")) {
        throw IOException("relay origin invalid")
    }
    val origin = parseProductionRelayOrigin(rawOrigin)
        ?: throw IOException("relay origin invalid")
    val relayOrigin = origin.httpsBase
    val relayHost = origin.host

    if (relayPairDialer is RustDefaultRelayPairDialer) {
        return@use pairOverRelayRust(
            link = link,
            origin = origin,
            deviceLabel = deviceLabel,
            httpsPoster = httpsPoster,
            dialObserver = relayPairDialer.dialObserver,
            credentialStore = credentialStore,
            identityStore = identityStore,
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

    val rk = deriveRk(link.s)
    val keyPair = keyPairFactory()
    val privateKeyPem = pem("PRIVATE KEY", keyPair.private.encoded)
    val csr = buildCsrPem(deviceLabel, keyPair)

    val pairBody = PairRequest(csr, deviceLabel).toJson().toByteArray(Charsets.UTF_8)
    val pairResponse: PairResponse
    val pairStatus: Int
    val session = try {
        relayPairDialer.open(origin.host, origin.effectivePort, rk)
    } catch (e: RelayPairWindowUnavailableException) {
        if (e.statusCode == 401) {
            throw RelayPairWindowClosedException(e)
        }
        throw e
    }
    try {
        pinInnerPeerBeforeSend(session.peerCertificateChainDer, session.peerLeafCertificateDer, link.caFpSpki)
        val pairHttp = session.client.request(
            "POST",
            "/app/network/pair?token=${hex(link.s)}",
            JSON_HEADERS,
            pairBody,
        )
        pairStatus = pairHttp.status
        if (pairHttp.status != 200) {
            throw IOException("relay inner pair failed")
        }
        pairResponse = PairResponse.fromJson(pairHttp.bodyText())
        assertCaPin(pairResponse.caChain.first(), link.caFpSpki, session.peerLeafCertificateDer)
        val expectedJid = jidFromCaPem(pairResponse.caChain.first())
        if (pairResponse.instanceId != expectedJid) {
            throw IOException("relay pair response instance_id did not match pinned CA identity")
        }
        val clientCertObj = certificateFromPem(pairResponse.clientCert)
        val clientDer = clientCertObj.encoded
        if ("sha256:" + sha256Hex(clientDer) != pairResponse.fingerprint) {
            throw IOException("relay pair response client fingerprint mismatch")
        }
        if (!clientCertObj.publicKey.encoded.contentEquals(keyPair.public.encoded)) {
            throw IOException("pair response client certificate key mismatch")
        }
    } finally {
        session.close()
    }

    val relayAccessDecoded = if (pairResponse.relayAccess is PairRelayAccess.Omitted) {
        null
    } else {
        val decoded = decodePairRelayAccess(pairResponse.relayAccess, pairResponse.instanceId, origin)
        if (decoded !is RelayAccessResponse.Ready) {
            throw IOException("relay pair bootstrap invalid")
        }
        decoded
    }

    val clientDer = certificateFromPem(pairResponse.clientCert).encoded
    val clientCertFingerprint = "sha256:" + sha256Hex(clientDer)
    val caDer = pemToDer(pairResponse.caChain.first(), "CERTIFICATE")
    val caChainFingerprint = "sha256:" + sha256Hex(caDer)
    val credential = ClientCredential(privateKeyPem, pairResponse.clientCert, pairResponse.caChain)
    val admitted = advertisedDirectEndpoints(pairResponse.localEndpoints)

    commitRelayPairAndOptionallyEnroll(
        origin = origin,
        relayOrigin = relayOrigin,
        relayHost = relayHost,
        instanceId = pairResponse.instanceId,
        homeLabel = pairResponse.homeLabel,
        caChainFingerprint = caChainFingerprint,
        clientCertFingerprint = clientCertFingerprint,
        credential = credential,
        admitted = admitted,
        pairStatus = pairStatus,
        bootstrapOrigin = relayAccessDecoded?.relayOrigin,
        bootstrapToken = relayAccessDecoded?.deviceToken,
        bootstrapExpiresAt = relayAccessDecoded?.expiresAt,
        homeAttestation = pairResponse.homeAttestation,
        httpsPoster = httpsPoster,
        credentialStore = credentialStore,
        identityStore = identityStore,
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

private fun pairOverRelayRust(
    link: RelayPairLink,
    origin: RelayOrigin,
    deviceLabel: String,
    httpsPoster: HttpsPoster,
    dialObserver: RelayDialObserver?,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    journalVersionStore: JournalVersionStore?,
    coordinator: JournalVersionRefreshCoordinator?,
    mutator: IdentityMutator?,
    relayAccessCoordinator: RelayAccessRefreshCoordinator?,
    journalMarkStore: JournalMarkStore?,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator?,
    publisher: PairingPublisher?,
    confirmation: JournalConfirmationStore?,
): RelayPairResult {
    try {
        dialObserver?.onRelayDialAttempt(1, origin.host, origin.effectivePort)
    } catch (_: Throwable) {
        // Optional telemetry must never alter production pairing.
    }
    val opId = nextRelayPairOpId.incrementAndGet()
    val reqJson = toJson(
        mapOf(
            "op_id" to opId,
            "relay" to mapOf(
                "s_hex" to hex(link.s),
                "ca_fp_spki_hex" to hex(link.caFpSpki),
                "relay_origin" to origin.httpsBase,
            ),
            "device_label" to deviceLabel,
            "additional_fields" to mapOf("platform" to PairRequest.PLATFORM),
            "strict_https" to true,
            "skip_enroll" to true,
        ),
    )

    val value = when (val env = runCancellableSplPairStart(reqJson, opId, publisher)) {
        is SplEnvelope.Ok -> env.value
        is SplEnvelope.Err -> {
            val err = env.error
            if (err.windowClosed == true || err.relayError == "pair_window_closed") {
                throw RelayPairWindowClosedException(
                    RelayPairWindowUnavailableException(err.relayUpgradeStatus ?: 401),
                )
            }
            if (err.code == "pairing") {
                throw CaPinException(err.message)
            }
            throw mapSplError(
                err = err,
                isRelay = true,
                directAddress = null,
                verdictListener = null,
            )
        }
    }

    val credMap = value["credential"] as? Map<*, *>
        ?: throw IOException("spl_pair_start missing credential")
    val pairStatus = (value["pair_status"] as? Number)?.toInt() ?: 200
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
    val deviceToken = credMap["device_token"] as? String
    val bootstrapOrigin = if (deviceToken != null) (credMap["relay_origin"] as? String) ?: origin.httpsBase else null
    val expiresAtUnix = (credMap["device_token_expires_at"] as? Number)?.toLong()
    val bootstrapExpiresAt = expiresAtUnix?.let { Instant.ofEpochSecond(it).toString() }
    val homeAttestation = credMap["home_attestation"] as? String
    val admitted = advertisedDirectEndpoints(parseLocalEndpoints(credMap["local_endpoints"]))

    val clientDer = certificateFromPem(clientCertPem).encoded
    val clientCertFingerprint = "sha256:" + sha256Hex(clientDer)
    val caDer = pemToDer(caChainPem.first(), "CERTIFICATE")
    val caChainFingerprint = "sha256:" + sha256Hex(caDer)
    val credential = ClientCredential(privateKeyPem, clientCertPem, caChainPem)

    return commitRelayPairAndOptionallyEnroll(
        origin = origin,
        relayOrigin = origin.httpsBase,
        relayHost = origin.host,
        instanceId = instanceId,
        homeLabel = homeLabel,
        caChainFingerprint = caChainFingerprint,
        clientCertFingerprint = clientCertFingerprint,
        credential = credential,
        admitted = admitted,
        pairStatus = pairStatus,
        bootstrapOrigin = bootstrapOrigin,
        bootstrapToken = deviceToken,
        bootstrapExpiresAt = bootstrapExpiresAt,
        homeAttestation = homeAttestation,
        httpsPoster = httpsPoster,
        credentialStore = credentialStore,
        identityStore = identityStore,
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

private fun commitRelayPairAndOptionallyEnroll(
    origin: RelayOrigin,
    relayOrigin: String,
    relayHost: String,
    instanceId: String,
    homeLabel: String,
    caChainFingerprint: String,
    clientCertFingerprint: String,
    credential: ClientCredential,
    admitted: List<DirectEndpoint>,
    pairStatus: Int,
    bootstrapOrigin: String?,
    bootstrapToken: String?,
    bootstrapExpiresAt: String?,
    homeAttestation: String?,
    httpsPoster: HttpsPoster,
    credentialStore: ClientCredentialStore,
    identityStore: IdentityStore,
    journalVersionStore: JournalVersionStore?,
    coordinator: JournalVersionRefreshCoordinator?,
    mutator: IdentityMutator?,
    relayAccessCoordinator: RelayAccessRefreshCoordinator?,
    journalMarkStore: JournalMarkStore?,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator?,
    publisher: PairingPublisher?,
    confirmation: JournalConfirmationStore?,
): RelayPairResult {
    val activePublisher = requireNotNull(publisher) { "PairingPublisher is required" }
    val prior = (activePublisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed)?.home
        ?: (if (mutator != null) mutator.current() else identityStore.load())
    val isSameCert = prior?.instanceId == instanceId &&
        prior.clientCertFingerprint == clientCertFingerprint &&
        prior.state == IdentityState.PAIRED

    if (isSameCert) {
        val current = activePublisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed
        if (current != null && admitted.isNotEmpty()) activePublisher.replaceDirectEndpoints(current, admitted)
        if (bootstrapOrigin != null && bootstrapToken != null) {
            val res = activePublisher.updateRelayAccess(
                expectedPairing = app.solstone.core.identity.PairingGeneration(prior.instanceId, prior.clientCertFingerprint),
                relayOrigin = bootstrapOrigin,
                deviceToken = bootstrapToken,
                expiresAt = bootstrapExpiresAt,
            )
            if (res !is app.solstone.core.identity.GraphMutationResult.Applied) {
                if (res is app.solstone.core.identity.GraphMutationResult.PersistenceFailed) {
                    throw res.cause as? Exception ?: IOException("pairing graph update failed", res.cause)
                }
                throw IOException("pairing graph update failed")
            }
        }
        val cred = credentialStore.load()
        val currentHome = (activePublisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed)?.home
            ?: (if (mutator != null) mutator.current() else identityStore.load())
        val curOrigin = currentHome?.relayOrigin
        val curToken = currentHome?.deviceToken
        if (cred != null && curToken != null && curOrigin != null) {
            coordinator?.onUsableConnection(prior.instanceId, prior.caChainFingerprint, prior.clientCertFingerprint) {
                app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint)) { openRelaySyncClient(curOrigin, prior.instanceId, curToken, cred) }
            }
            relayAccessCoordinator?.onUsableConnection(prior.instanceId, prior.caChainFingerprint, prior.clientCertFingerprint) {
                app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint)) { openRelaySyncClient(curOrigin, prior.instanceId, curToken, cred) }
            }
        }
        return RelayPairResult(
            handshakePinned = true,
            pairStatus = pairStatus,
            enrollStatus = null,
            homeLabel = prior.homeLabel,
            relayOrigin = relayOrigin,
            relayHost = relayHost,
            connectionMode = RelayPairConnectionMode.ALREADY_CONNECTED,
        )
    }

    val connectionMode = if (prior?.instanceId == instanceId) {
        coordinator?.onPairingChanged()
        relayAccessCoordinator?.onPairingChanged()
        journalIdentityCoordinator?.onPairingChanged()
        RelayPairConnectionMode.RECONNECTING
    } else {
        coordinator?.onIdentityChanged() ?: journalVersionStore?.clear()
        relayAccessCoordinator?.onIdentityChanged()
        journalIdentityCoordinator?.onIdentityChanged() ?: journalMarkStore?.clear()
        RelayPairConnectionMode.PAIRING
    }

    val firstAdmitted = admitted.firstOrNull()

    if (bootstrapOrigin != null && bootstrapToken != null) {
        val home = PairedHome(
            instanceId = instanceId,
            homeLabel = homeLabel,
            relayOrigin = bootstrapOrigin,
            caChainFingerprint = caChainFingerprint,
            clientCertFingerprint = clientCertFingerprint,
            observerHandle = null,
            deviceToken = bootstrapToken,
            expiresAt = bootstrapExpiresAt,
            state = IdentityState.PAIRED,
        )
        val res = activePublisher.withMutationBoundary {
            prepareInstall(activePublisher, confirmation, app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint))
            activePublisher.installOrReplace(
                home,
                credential,
                firstAdmitted,
                isDirectAssociated = admitted.isNotEmpty(),
                directEndpoints = admitted,
                provenance = app.solstone.core.identity.PairingProvenance.FRESH_LINK,
            )
        }
        if (res !is app.solstone.core.identity.GraphMutationResult.Applied) {
            if (res is app.solstone.core.identity.GraphMutationResult.PersistenceFailed) {
                throw res.cause as? Exception ?: IOException("pairing graph install failed", res.cause)
            }
            throw IOException("pairing graph install failed")
        }

        coordinator?.onUsableConnection(home.instanceId, home.caChainFingerprint, home.clientCertFingerprint) {
            app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint)) { openRelaySyncClient(bootstrapOrigin, instanceId, bootstrapToken, credential) }
        }
        relayAccessCoordinator?.onUsableConnection(home.instanceId, home.caChainFingerprint, home.clientCertFingerprint) {
            app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint)) { openRelaySyncClient(bootstrapOrigin, instanceId, bootstrapToken, credential) }
        }

        return RelayPairResult(
            handshakePinned = true,
            pairStatus = pairStatus,
            enrollStatus = null,
            homeLabel = homeLabel,
            relayOrigin = relayOrigin,
            relayHost = relayHost,
            connectionMode = connectionMode,
        )
    }

    // Omitted relay_access: commit pairing FIRST, then transitional enroll.
    val homeInitial = PairedHome(
        instanceId = instanceId,
        homeLabel = homeLabel,
        relayOrigin = null,
        caChainFingerprint = caChainFingerprint,
        clientCertFingerprint = clientCertFingerprint,
        observerHandle = null,
        deviceToken = null,
        expiresAt = null,
        state = IdentityState.PAIRED,
    )
    val res = activePublisher.withMutationBoundary {
        prepareInstall(activePublisher, confirmation, app.solstone.core.identity.PairingGeneration(homeInitial.instanceId, homeInitial.clientCertFingerprint))
        activePublisher.installOrReplace(
            homeInitial,
            credential,
            firstAdmitted,
            isDirectAssociated = admitted.isNotEmpty(),
            directEndpoints = admitted,
            provenance = app.solstone.core.identity.PairingProvenance.FRESH_LINK,
        )
    }
    if (res !is app.solstone.core.identity.GraphMutationResult.Applied) {
        if (res is app.solstone.core.identity.GraphMutationResult.PersistenceFailed) {
            throw res.cause as? Exception ?: IOException("pairing graph install failed", res.cause)
        }
        throw IOException("pairing graph install failed")
    }

    var enrollStatus: Int? = null
    if (!homeAttestation.isNullOrEmpty()) {
        try {
            val enrolled: Pair<Int?, Pair<String, String?>?> = if (httpsPoster === RustDefaultHttpsPoster) {
                enrollDeviceViaRust(origin.httpsBase, instanceId, homeAttestation)
            } else {
                enrollDeviceViaPoster(httpsPoster, origin, instanceId, homeAttestation)
            }
            enrollStatus = enrolled.first
            val parsedAccess = enrolled.second
            if (enrollStatus == 200 && parsedAccess != null) {
                val (deviceToken, expiresAt) = parsedAccess
                val updatedHome = homeInitial.copy(
                    relayOrigin = origin.httpsBase,
                    deviceToken = deviceToken,
                    expiresAt = expiresAt,
                )
                val accessResult = activePublisher.updateRelayAccess(
                    expectedPairing = app.solstone.core.identity.PairingGeneration(homeInitial.instanceId, homeInitial.clientCertFingerprint),
                    relayOrigin = origin.httpsBase,
                    deviceToken = deviceToken,
                    expiresAt = expiresAt,
                )
                if (accessResult !is app.solstone.core.identity.GraphMutationResult.Applied) {
                    throw IOException("pairing graph update failed")
                }

                coordinator?.onUsableConnection(updatedHome.instanceId, updatedHome.caChainFingerprint, updatedHome.clientCertFingerprint) {
                    app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint)) { openRelaySyncClient(origin.httpsBase, instanceId, deviceToken, credential) }
                }
                relayAccessCoordinator?.onUsableConnection(updatedHome.instanceId, updatedHome.caChainFingerprint, updatedHome.clientCertFingerprint) {
                    app.solstone.core.pl.openAddressRefreshingClient(activePublisher, app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint)) { openRelaySyncClient(origin.httpsBase, instanceId, deviceToken, credential) }
                }
            } else if (firstAdmitted != null) {
                activePublisher.associateDirectIfProven(
                    expectedPairing = app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint),
                    endpoint = firstAdmitted,
                    proof = { true },
                )
            }
        } catch (_: Exception) {
            if (firstAdmitted != null) {
                activePublisher.associateDirectIfProven(
                    expectedPairing = app.solstone.core.identity.PairingGeneration(instanceId, clientCertFingerprint),
                    endpoint = firstAdmitted,
                    proof = { true },
                )
            }
        }
    }

    return RelayPairResult(
        handshakePinned = true,
        pairStatus = pairStatus,
        enrollStatus = enrollStatus,
        homeLabel = homeLabel,
        relayOrigin = relayOrigin,
        relayHost = relayHost,
        connectionMode = connectionMode,
    )
}

private fun enrollDeviceViaRust(
    relayOrigin: String,
    instanceId: String,
    homeAttestation: String,
): Pair<Int?, Pair<String, String?>?> {
    val reqJson = toJson(
        mapOf(
            "relay_origin" to relayOrigin,
            "instance_id" to instanceId,
            "home_attestation" to homeAttestation,
            "strict_https" to true,
        ),
    )
    return when (val env = invokeSpl(reqJson) { PhoneRust.splEnrollDevice(it) }) {
        is SplEnvelope.Ok -> {
            val status = (env.value["status"] as? Number)?.toInt() ?: 200
            val token = env.value["device_token"] as? String
            val expiresAt = (env.value["expires_at"] as? String)
                ?: (env.value["expires_at_unix"] as? Number)?.toLong()?.let { Instant.ofEpochSecond(it).toString() }
            status to token?.let { it to expiresAt }
        }
        is SplEnvelope.Err -> env.error.httpStatus to null
    }
}

private fun enrollDeviceViaPoster(
    httpsPoster: HttpsPoster,
    origin: RelayOrigin,
    instanceId: String,
    homeAttestation: String,
): Pair<Int?, Pair<String, String?>?> {
    val enrollBody = toJson(
        mapOf(
            "instance_id" to instanceId,
            "home_attestation" to homeAttestation,
            "protocol_version" to 2,
        ),
    ).toByteArray(Charsets.UTF_8)
    val enrollHttp = try {
        httpsPoster.post("${origin.httpsBase}/enroll/device", enrollBody, JSON_HEADERS)
    } finally {
        enrollBody.fill(0)
    }
    if (enrollHttp.status != 200) {
        return enrollHttp.status to null
    }
    val root = runCatching { parseJson(enrollHttp.bodyText()) as? Map<*, *> }.getOrNull()
        ?: return enrollHttp.status to null
    val parsedAccess: Pair<String, String?>? = run {
        val status = root["status"] as? String
        if (status != null) {
            when (val access = parseRelayAccessMap(root, instanceId)) {
                is RelayAccessResponse.Ready -> {
                    val parsedOrigin = parseProductionRelayOrigin(access.relayOrigin)
                    if (parsedOrigin != null &&
                        parsedOrigin.scheme == origin.scheme &&
                        parsedOrigin.host == origin.host &&
                        parsedOrigin.effectivePort == origin.effectivePort
                    ) {
                        Pair(access.deviceToken, access.expiresAt)
                    } else null
                }
                else -> null
            }
        } else {
            val replacement = parseRelayTokenReplacement(root, instanceId, false, System.currentTimeMillis())
                ?: return@run null
            Pair(replacement.token, replacement.expiresAt)
        }
    }
    return enrollHttp.status to parsedAccess
}

fun relayPairEndpoint(link: RelayPairLink): DirectEndpoint {
    val rawOrigin = link.relayOrigin ?: DEFAULT_RELAY_ORIGIN
    if (rawOrigin.endsWith("/")) {
        throw IOException("relay origin invalid")
    }
    val origin = parseProductionRelayOrigin(rawOrigin)
        ?: throw IOException("relay origin invalid")
    return DirectEndpoint(origin.host, origin.effectivePort)
}

private const val RELAY_SYNC_WAITING_TIMEOUT_MS = 30_000L

fun openRelaySyncClient(
    relayOrigin: String,
    instanceId: String,
    deviceToken: String,
    credential: ClientCredential,
    streamObserver: PlStreamObserver? = null,
    dialObserver: RelayDialObserver? = null,
    verdictListener: JournalVerdictListener? = null,
    readIdleTimeoutMillis: Long = 0L,
): ConscryptPlHttpClient =
    ConscryptPlHttpClient(
        RustSplSession.openRelay(
            relayOrigin = relayOrigin,
            instanceId = instanceId,
            deviceToken = deviceToken,
            credential = credential,
            streamObserver = streamObserver,
            dialObserver = dialObserver,
            verdictListener = verdictListener,
            waitingTimeoutMillis = RELAY_SYNC_WAITING_TIMEOUT_MS,
            readIdleTimeoutMillis = readIdleTimeoutMillis,
        ),
    )

internal fun normalizeRelayOrigin(relayOrigin: String): String = relayOrigin.trimEnd('/')

private fun pinInnerPeerBeforeSend(
    chainDer: List<ByteArray>?,
    leafDer: ByteArray?,
    caFpSpki: ByteArray,
) {
    if (chainDer.isNullOrEmpty()) {
        throw CaPinException("relay inner TLS presented no peer certificate chain")
    }
    val matchedCaPem = chainDer
        .map { pem("CERTIFICATE", it) }
        .firstOrNull { caSpkiFp16(it).contentEquals(caFpSpki) }
        ?: throw CaPinException("relay inner TLS chain contained no CA matching the QR pin")
    assertCaPin(matchedCaPem, caFpSpki, leafDer)
}

internal val JSON_HEADERS = mapOf("content-type" to "application/json")
internal const val DEFAULT_RELAY_ORIGIN = "https://link.solstone.app"
