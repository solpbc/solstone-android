// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.openPairingClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseProductionRelayOrigin
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import app.solstone.platform.work.DialDiagnostics
import app.solstone.platform.work.SyncStores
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
internal fun probeSocialStatus(client: PlHttpClient): SocialStatusProbeResult {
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
    } catch (_: Exception) {
        return SocialStatusProbeResult.Unreachable
    }
    return classifySocialStatusResponse(response.status, response.bodyText())
}

/**
 * Opens an authenticated mTLS client to the currently paired, confirmed, non-refused journal
 * and classifies `GET /app/experiences/api/social/status`.
 */
internal fun probePairedSocialStatus(stores: SyncStores): SocialStatusProbeResult {
    val snapshot = stores.publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
        ?: return SocialStatusProbeResult.Unreachable
    val pairing = snapshot.pairing
    val confirmed = confirmedFor(
        JournalConfirmationPolicy.consults,
        stores.journalConfirmationStore,
        pairing.clientCertFingerprint,
    )
    if (snapshot.home.state != IdentityState.PAIRED ||
        !confirmed ||
        stores.pairingRefusalStore?.refusedFor(pairing) == true ||
        stores.handshakeGuard?.stopped(pairing) == true
    ) {
        return SocialStatusProbeResult.Unreachable
    }
    return try {
        val lastConnected = DialDiagnostics.events.lastConnectedAddress()
        val client = openPairingClient(
            publisher = stores.publisher,
            nextLegAfter = { true },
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
            openAuthenticatedLeaseClient(lease)
        }
        client.use { probeSocialStatus(it) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        SocialStatusProbeResult.Unreachable
    }
}
