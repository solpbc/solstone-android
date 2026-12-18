// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.DialEventLog
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.HandshakeGuard
import app.solstone.core.pl.JournalAttempt
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.openPairingClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseProductionRelayOrigin
import app.solstone.core.pl.unknownJournalIn
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedClient
import app.solstone.platform.pl.transport.conscrypt.openRelaySyncClient
import app.solstone.platform.work.DialDiagnostics
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.SyncStores
import app.solstone.platform.work.openAuthorizedClient
import java.io.Closeable
import java.io.IOException
import kotlinx.coroutines.CancellationException

internal const val SOCIAL_STATUS_PATH = "/app/experiences/api/social/status"
internal const val SOCIAL_STATUS_MAX_BYTES = 64 * 1024

internal enum class JoinHeldReason {
    NeedsUpdate,
    NotReady,
}

internal sealed interface SocialStatusProbeResult {
    data object Supported : SocialStatusProbeResult
    data class Held(val reason: JoinHeldReason) : SocialStatusProbeResult
    data object Unreachable : SocialStatusProbeResult
    data object PairingStopped : SocialStatusProbeResult
}

internal fun classifySocialStatusResponse(status: Int, body: String): SocialStatusProbeResult = when (status) {
    200 -> if (runCatching { parseJson(body) as? Map<*, *> }.getOrNull() != null) {
        SocialStatusProbeResult.Supported
    } else {
        SocialStatusProbeResult.Unreachable
    }
    404, 501 -> SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate)
    302 -> SocialStatusProbeResult.Held(JoinHeldReason.NotReady)
    else -> SocialStatusProbeResult.Unreachable
}

/**
 * Probes the paired journal for social-invite readiness over an already authenticated
 * [PlHttpClient] without following redirects, bypassing caches, and enforcing the 64 KiB cap.
 */
internal fun probeSocialStatus(
    client: PlHttpClient,
    attempt: JournalAttempt? = null,
): SocialStatusProbeResult {
    val response = try {
        client.request(
            method = "GET",
            path = SOCIAL_STATUS_PATH,
            headers = mapOf(
                "Cache-Control" to "no-cache",
                "Accept" to "application/json",
            ),
            body = null,
            maxResponseBytes = SOCIAL_STATUS_MAX_BYTES,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        attempt?.legFailed(e)
        attempt?.finish()
        return if (attempt?.stop != null) {
            SocialStatusProbeResult.PairingStopped
        } else {
            SocialStatusProbeResult.Unreachable
        }
    }
    attempt?.answered()
    return classifySocialStatusResponse(response.status, response.bodyText())
}

/**
 * Opens an authenticated mTLS client to the currently paired, confirmed, non-refused journal
 * under the shared [HandshakeGuard] refusal rule and classifies `GET /app/experiences/api/social/status`.
 *
 * Each saved address is tried, then the relay, with the last-connected leg tried first. A peer
 * that is not the paired journal or a pre-verdict TLS error moves on to the remaining legs; the
 * first authenticated verdict from the journal decides the attempt and ends the walk.
 */
internal fun <T> probePairedSocialStatusWithGate(
    publisher: PairingPublisher,
    confirmed: (String) -> Boolean,
    refused: (PairingGeneration) -> Boolean,
    handshakeGuard: HandshakeGuard?,
    dialEvents: DialEventLog?,
    openLeaseClient: (PairingLease, JournalVerdictListener) -> T,
): SocialStatusProbeResult where T : PlHttpClient, T : Closeable {
    val snapshot = publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
        ?: return SocialStatusProbeResult.Unreachable
    val pairing = snapshot.pairing
    if (!confirmed(pairing.clientCertFingerprint)) {
        return SocialStatusProbeResult.Unreachable
    }
    // Evaluate stopped() before refused() so a persisted stop still heals a stale PAIRED snapshot
    // to REVOKED even if the refusal store already recorded this pairing.
    val stopped = handshakeGuard?.stopped(pairing) == true
    if (snapshot.home.state == IdentityState.REVOKED || stopped || refused(pairing)) {
        return SocialStatusProbeResult.PairingStopped
    }
    if (snapshot.home.state != IdentityState.PAIRED) {
        return SocialStatusProbeResult.Unreachable
    }
    val attempt = handshakeGuard?.begin(pairing) ?: JournalAttempt.untracked(pairing)
    val sightingsStartedAt = dialEvents?.sightingEpoch()
    return try {
        val lastConnected = dialEvents?.lastConnectedAddress()
        val client = openPairingClient(
            publisher = publisher,
            nextLegAfter = { !attempt.decided },
            order = { leases ->
                if (lastConnected == null) {
                    leases
                } else {
                    val (host, port) = lastConnected
                    val (first, rest) = leases.partition { lease ->
                        when (lease) {
                            is PairingLease.Direct -> lease.endpoint.host == host && lease.endpoint.port == port
                            is PairingLease.Relay -> parseProductionRelayOrigin(lease.relayOrigin)
                                ?.let { it.host == host && it.effectivePort == port } == true
                        }
                    }
                    first + rest
                }
            },
        ) { lease ->
            if (lease.snapshot.pairing != pairing) throw IOException("pairing changed")
            try {
                openLeaseClient(lease, attempt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                attempt.legFailed(e)
                noteSocialProbeSighting(dialEvents, lease, e, sightingsStartedAt)
                throw e
            }
        }
        client.use { opened ->
            // Address refresh inside openPairingClient may have been the connection's first read,
            // and so its verdict.
            if (attempt.decided && attempt.refusal != null) {
                return if (attempt.stop != null) {
                    SocialStatusProbeResult.PairingStopped
                } else {
                    SocialStatusProbeResult.Unreachable
                }
            }
            probeSocialStatus(opened, attempt)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        attempt.finish()
        if (attempt.stop != null) {
            SocialStatusProbeResult.PairingStopped
        } else {
            SocialStatusProbeResult.Unreachable
        }
    }
}

private fun noteSocialProbeSighting(
    dialEvents: DialEventLog?,
    lease: PairingLease,
    failure: Exception,
    startedAt: Long?,
) {
    val unknown = unknownJournalIn(failure) ?: return
    val log = dialEvents ?: return
    val (host, port) = when (lease) {
        is PairingLease.Direct -> lease.endpoint.host to lease.endpoint.port
        is PairingLease.Relay -> {
            val origin = parseProductionRelayOrigin(lease.relayOrigin) ?: return
            origin.host to origin.effectivePort
        }
    }
    log.recordUnknownJournal(
        host = host,
        port = port,
        claimedJournalId = unknown.claimedJournalId,
        throughRelay = lease is PairingLease.Relay,
        startedAt = startedAt,
    )
}

/**
 * Opens an authenticated mTLS client to the currently paired, confirmed, non-refused journal
 * and classifies `GET /app/experiences/api/social/status`.
 */
internal fun probePairedSocialStatus(stores: SyncStores): SocialStatusProbeResult {
    if (stores.keyedEnabled) {
        val keyed = stores.keyedJournal()
        when (val state = keyed.observed.value) {
            is KeyedJournal.Admission -> {
                if (AgeSignalGate.closed() || !state.isAlive()) return SocialStatusProbeResult.Unreachable
                return try {
                    val client = stores.openAuthorizedClient(state.pairing, allowed = { !AgeSignalGate.closed() })
                    if (client is Closeable) client.use { probeSocialStatus(it) } else probeSocialStatus(client)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    SocialStatusProbeResult.Unreachable
                }
            }
            is KeyedJournal.Removed -> return SocialStatusProbeResult.PairingStopped
            KeyedJournal.Unavailable -> return SocialStatusProbeResult.Unreachable
            KeyedJournal.Empty -> {
                if (keyed.confirmedPairing() != null ||
                    stores.publisher.currentSnapshot() !is PairingGraphSnapshot.Committed
                ) {
                    return SocialStatusProbeResult.Unreachable
                }
            }
        }
    }
    return probePairedSocialStatusWithGate(
        publisher = stores.publisher,
        confirmed = { fingerprint ->
            confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                fingerprint,
            )
        },
        refused = { pairing -> stores.pairingRefusalStore?.refusedFor(pairing) == true },
        handshakeGuard = stores.handshakeGuard,
        dialEvents = DialDiagnostics.events,
        openLeaseClient = { lease, verdictListener ->
            when (lease) {
                is PairingLease.Direct -> openAuthenticatedClient(
                    DirectEndpoint(lease.endpoint.host, lease.endpoint.port),
                    lease.credential,
                    verdictListener = verdictListener,
                )
                is PairingLease.Relay -> openRelaySyncClient(
                    lease.relayOrigin,
                    lease.instanceId,
                    lease.deviceToken,
                    lease.credential,
                    verdictListener = verdictListener,
                )
            }
        },
    )
}
