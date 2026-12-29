// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.confirmedFor
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalAttempt
import app.solstone.core.pl.LegOutcome
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.journalRefusalIn
import app.solstone.core.pl.unknownJournalIn
import app.solstone.platform.pl.transport.conscrypt.HttpsPoster
import app.solstone.platform.pl.transport.conscrypt.RelayDialWaitingException
import app.solstone.platform.pl.transport.conscrypt.RelayWebSocketClosedException
import app.solstone.platform.pl.transport.conscrypt.defaultHttpsPoster
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Wraps a [CloseablePlHttpClient] so every request/streamed request observes HTTP answers,
 * relay WebSocket closes, and classified/IO transport failures even when an inner HTTP client
 * catches [IOException] into domain retry outcomes.
 */
internal class ObservingPlHttpClient(
    private val delegate: CloseablePlHttpClient,
    private val attempt: JournalAttempt,
) : CloseablePlHttpClient {
    private val closed = AtomicBoolean(false)
    private val failureLock = Any()
    private var firstLegFailureRank = 0

    @Volatile
    var wsClosed: RelayWebSocketClosedException? = null
        private set

    @Volatile
    var firstLegFailure: Throwable? = null
        private set

    override fun request(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxResponseBytes: Int,
    ): HttpResponse {
        wsClosed?.let { throw it }
        return try {
            delegate.request(method, path, headers, body, maxResponseBytes).also {
                val failure = firstLegFailure
                if (failure == null || journalRefusalIn(failure) == null) {
                    attempt.answered()
                }
            }
        } catch (e: RelayWebSocketClosedException) {
            if (wsClosed == null) wsClosed = e
            throw e
        } catch (t: Throwable) {
            recordFailure(t)
            throw t
        }
    }

    override fun requestStreaming(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: StreamingBody,
        maxResponseBytes: Int,
    ): HttpResponse {
        wsClosed?.let {
            runCatching { body.close() }
            throw it
        }
        return try {
            delegate.requestStreaming(method, path, headers, body, maxResponseBytes).also {
                val failure = firstLegFailure
                if (failure == null || journalRefusalIn(failure) == null) {
                    attempt.answered()
                }
            }
        } catch (e: RelayWebSocketClosedException) {
            if (wsClosed == null) wsClosed = e
            throw e
        } catch (t: Throwable) {
            recordFailure(t)
            throw t
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            delegate.close()
        }
    }

    private fun recordFailure(t: Throwable) {
        val rank = when {
            journalRefusalIn(t) != null -> 3
            unknownJournalIn(t) != null -> 2
            t is IOException -> 1
            else -> 0
        }
        if (rank == 0) return
        synchronized(failureLock) {
            if (rank > firstLegFailureRank) {
                firstLegFailureRank = rank
                firstLegFailure = t
            }
        }
    }
}

internal data class ConfirmedLegacyPairing(
    val credentials: SyncCredentials.Ready,
    val pairing: PairingGeneration,
)

/**
 * Recover legacy credentials only when the pairing is confirmed, not refused, and not stopped
 * by the handshake guard. Optionally enforces [expectedInstanceId] before checking refusal state.
 */
internal fun recoverConfirmedLegacyCredentials(
    stores: SyncStores,
    expectedInstanceId: String? = null,
): ConfirmedLegacyPairing? {
    val (credentials, allowsOwnerMaterial) = stores.publisher.withMutationBoundary {
        val creds = recoverSyncCredentials(stores.publisher)
        val allows = when (creds) {
            is SyncCredentials.Ready -> confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                creds.identity.clientCertFingerprint,
            )
            else -> false
        }
        creds to allows
    }
    if (credentials !is SyncCredentials.Ready || !allowsOwnerMaterial) return null
    if (expectedInstanceId != null && credentials.identity.instanceId != expectedInstanceId) return null
    val pairing = PairingGeneration(credentials.identity.instanceId, credentials.identity.clientCertFingerprint)
    if (stores.pairingRefusalStore?.refusedFor(pairing) == true) return null
    val guard = stores.handshakeGuard
    if (guard != null && guard.stopped(pairing)) return null
    return ConfirmedLegacyPairing(credentials, pairing)
}

internal enum class DirectOrRelayFailure {
    NO_ACCESS,
    ACCESS_STALE,
    RETRY,
    STOPPED,
    FATAL,
    RELAY_RECONNECT_NEEDED,
}

/**
 * Execute one legacy direct-or-relay transport pass with consistent access checks, dial
 * diagnostics, handshake-attempt accounting, reactive 4401 relay token refresh, and direct-to-relay
 * fallback without imposing an extra `/app/network/api/status` probe on callers that do not want one.
 */
internal fun <R> runDirectOrRelayTransport(
    stores: SyncStores,
    credentials: SyncCredentials.Ready,
    attemptPairing: PairingGeneration,
    openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    poster: HttpsPoster = defaultHttpsPoster(),
    cancelled: () -> Boolean = { false },
    setPhase: (String) -> Unit = {},
    onBeforeAttempt: (SyncTransport) -> Unit = {},
    attachClient: (CloseablePlHttpClient) -> Unit = {},
    detachClient: (CloseablePlHttpClient) -> Unit = {},
    recordSwallowedLegFailures: Boolean = true,
    onAttemptFinished: (JournalAttempt) -> Unit = {},
    log: (String, Throwable?) -> Unit = { message, throwable -> workerLog("w", message, throwable) },
    shouldRetryOrFallback: (R) -> Boolean,
    onFailure: (DirectOrRelayFailure) -> R,
    runLeg: (connectedRoute: SyncTransport, client: CloseablePlHttpClient, attempt: JournalAttempt) -> R,
): R {
    val guard = stores.handshakeGuard
    val attempt = guard?.begin(attemptPairing) ?: JournalAttempt.untracked(attemptPairing)
    val dial = DirectSyncDial(attempt, DialDiagnostics.events)
    try {
        fun tryTransport(selectedTransport: SyncTransport, propagateWsClosed: Boolean): R {
            onBeforeAttempt(selectedTransport)
            if (cancelled()) return onFailure(DirectOrRelayFailure.RETRY)
            val access = stores.identityMutator.accessSnapshot()
                ?: return onFailure(DirectOrRelayFailure.NO_ACCESS)
            val pairingMatches = access.pairing == attemptPairing
            val relayMatches = if (selectedTransport is SyncTransport.Relay) {
                relaySnapshot(credentials.identity, selectedTransport, stores.identityMutator) == access
            } else {
                true
            }
            val accessStillCurrent = transportAccessStillCurrent(
                selectedTransport, credentials.identity, access, stores.identityMutator,
            )
            if (!pairingMatches || !relayMatches || !accessStillCurrent) {
                return onFailure(DirectOrRelayFailure.ACCESS_STALE)
            }
            var connectedRoute: SyncTransport = selectedTransport
            val rawClient = try {
                dial.openWorkerClient(
                    selectedTransport, credentials, stores.identityMutator,
                    openClient, cancelled,
                ) { connectedRoute = it }
            } catch (e: RelayWebSocketClosedException) {
                if (propagateWsClosed) throw e
                log("relay ws closed; retry", e)
                return onFailure(DirectOrRelayFailure.RETRY)
            } catch (e: RelayDialWaitingException) {
                attempt.legFailed(e)
                log("home offline, waiting; will retry", e)
                return onFailure(DirectOrRelayFailure.RETRY)
            } catch (t: Throwable) {
                if (journalRefusalIn(t) == null && unknownJournalIn(t) == null && t !is IOException) {
                    log("fatal error opening client", t)
                    return onFailure(DirectOrRelayFailure.FATAL)
                }
                return when (attempt.legFailed(t)) {
                    LegOutcome.STOPPED -> {
                        log("journal stopped accepting this device opening client", t)
                        onFailure(DirectOrRelayFailure.STOPPED)
                    }
                    LegOutcome.DECIDED -> {
                        val message = if (attempt.refusal == null) "journal connection interrupted" else "journal refused this device"
                        log("$message opening client; retry", t)
                        onFailure(DirectOrRelayFailure.RETRY)
                    }
                    LegOutcome.NEXT_LEG -> {
                        log("journal not reached opening client; retry", t)
                        onFailure(DirectOrRelayFailure.RETRY)
                    }
                }
            }

            val observer = ObservingPlHttpClient(rawClient, attempt)
            attachClient(observer)
            try {
                var caughtWsClosed: RelayWebSocketClosedException? = null
                var caughtRetryableFailure: Throwable? = null
                var legResult: R? = null
                var hasLegResult = false
                try {
                    observer.use { client ->
                        legResult = runLeg(connectedRoute, client, attempt)
                        hasLegResult = true
                    }
                } catch (e: RelayWebSocketClosedException) {
                    caughtWsClosed = e
                } catch (e: RelayDialWaitingException) {
                    attempt.legFailed(e)
                    log("home offline, waiting; will retry", e)
                    return onFailure(DirectOrRelayFailure.RETRY)
                } catch (e: IOException) {
                    caughtRetryableFailure = e
                }

                val wsClosed = caughtWsClosed ?: observer.wsClosed
                if (wsClosed != null &&
                    (caughtWsClosed != null || (hasLegResult && shouldRetryOrFallback(legResult as R)))
                ) {
                    if (propagateWsClosed) throw wsClosed
                    log("relay ws closed; retry", wsClosed)
                    return onFailure(DirectOrRelayFailure.RETRY)
                }

                if (caughtRetryableFailure != null) {
                    log("transport io; retry", caughtRetryableFailure)
                    if (recordSwallowedLegFailures) {
                        if (attempt.legFailed(caughtRetryableFailure) == LegOutcome.STOPPED) {
                            return onFailure(DirectOrRelayFailure.STOPPED)
                        }
                    }
                    return onFailure(DirectOrRelayFailure.RETRY)
                }

                @Suppress("UNCHECKED_CAST")
                val finalResult = legResult as R
                val legFailure = observer.firstLegFailure
                if (recordSwallowedLegFailures && legFailure != null) {
                    if (attempt.legFailed(legFailure) == LegOutcome.STOPPED) {
                        return onFailure(DirectOrRelayFailure.STOPPED)
                    }
                }
                return finalResult
            } finally {
                detachClient(observer)
            }
        }

        fun tryRelay(relayTransport: SyncTransport.Relay, isFallback: Boolean): R {
            setPhase("checking relay access")
            val maintained = maintainRelayToken(
                identity = credentials.identity,
                transport = relayTransport,
                poster = poster,
                mutator = stores.identityMutator,
            )
            return when (maintained) {
                is RelayTokenResult.Ready -> {
                    var lastResult: R? = null
                    var hasResult = false
                    val dialOutcome = dialWithReactiveRefresh(
                        identity = credentials.identity,
                        transport = maintained.transport,
                        poster = poster,
                        mutator = stores.identityMutator,
                        dial = RelayDial { refreshed ->
                            val res = tryTransport(refreshed, propagateWsClosed = true)
                            lastResult = res
                            hasResult = true
                            if (shouldRetryOrFallback(res)) SyncOutcome.RETRY else SyncOutcome.SUCCESS
                        },
                        log = log,
                    )
                    when (dialOutcome) {
                        SyncOutcome.FAILURE -> onFailure(
                            if (isFallback) DirectOrRelayFailure.RETRY else DirectOrRelayFailure.RELAY_RECONNECT_NEEDED,
                        )
                        SyncOutcome.SUCCESS, SyncOutcome.RETRY -> {
                            if (hasResult) {
                                @Suppress("UNCHECKED_CAST")
                                lastResult as R
                            } else {
                                onFailure(DirectOrRelayFailure.RETRY)
                            }
                        }
                    }
                }
                RelayTokenResult.ReconnectNeeded -> onFailure(
                    if (isFallback) DirectOrRelayFailure.RETRY else DirectOrRelayFailure.RELAY_RECONNECT_NEEDED,
                )
                RelayTokenResult.Obsolete -> onFailure(DirectOrRelayFailure.RETRY)
            }
        }

        var outcome = when (val transport = credentials.transport) {
            is SyncTransport.Direct -> tryTransport(transport, propagateWsClosed = false)
            is SyncTransport.Relay -> tryRelay(transport, isFallback = false)
        }

        if (!cancelled() &&
            shouldRetryOrFallback(outcome) &&
            credentials.transport is SyncTransport.Direct &&
            dial.canFallBack(credentials, stores.identityMutator)
        ) {
            val relayTransport = relayFallbackTransport(
                identity = credentials.identity,
                relayLiveEligible = stores.identityMutator.accessSnapshot()?.let {
                    it.pairing == attemptPairing && it.relayLiveEligible
                } ?: false,
            )
            if (relayTransport != null) {
                outcome = tryRelay(relayTransport, isFallback = true)
            }
        }
        return outcome
    } finally {
        attempt.finish()
        onAttemptFinished(attempt)
    }
}
