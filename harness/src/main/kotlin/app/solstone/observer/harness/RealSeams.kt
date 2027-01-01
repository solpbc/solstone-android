// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.pl.ClientReportedDescription
import app.solstone.core.pl.DialEventLog
import app.solstone.core.pl.DirectDialObserver
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.PlStreamObserver
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.RelayDialObserver
import app.solstone.core.pl.RelayPairLink
import app.solstone.core.sources.CALENDAR_STREAM
import app.solstone.core.sources.OBSIDIAN_STREAM
import app.solstone.core.sources.SCREENSHOTS_STREAM
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedClient
import app.solstone.platform.pl.transport.conscrypt.DirectPairConnectionMode
import app.solstone.platform.pl.transport.conscrypt.RelayPairConnectionMode
import app.solstone.platform.pl.transport.conscrypt.openRelaySyncClient
import app.solstone.platform.pl.transport.conscrypt.HttpsPoster
import app.solstone.platform.pl.transport.conscrypt.RelayPairDialer
import app.solstone.platform.pl.transport.conscrypt.defaultHttpsPoster
import app.solstone.platform.pl.transport.conscrypt.defaultRelayPairDialer
import app.solstone.platform.pl.transport.conscrypt.pairAndProbe as conscryptPairAndProbe
import app.solstone.platform.pl.transport.conscrypt.pairOverRelay as conscryptPairOverRelay
import app.solstone.core.identity.PairingPublisher
import app.solstone.platform.identity.file.JournalDelivery
import app.solstone.core.pl.HandshakeGuard
import app.solstone.core.pl.JournalAttempt
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.unknownJournalIn
import app.solstone.platform.work.SyncTransport
import app.solstone.platform.work.dialAddress
import app.solstone.platform.work.recordDial
import app.solstone.core.pl.displayAddress
import app.solstone.platform.work.selectSyncTransport
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.transportAccessStillCurrent
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.isDirectory

class RealHeartbeatFreshness : HeartbeatFreshness {
    override fun isFresh(): Boolean = ObserverForegroundService.isHeartbeatFresh()

    override fun hasStartEvidence(): Boolean = ObserverForegroundService.isStartObserved()
}

class RealPairProbe(
    private val credentialStore: ClientCredentialStore,
    private val identityStore: IdentityStore,
    private val endpointStore: EndpointStore,
    private val journalVersionStore: JournalVersionStore? = null,
    private val coordinator: JournalVersionRefreshCoordinator? = null,
    private val mutator: IdentityMutator? = null,
    private val relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    private val journalMarkStore: JournalMarkStore? = null,
    private val journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    private val publisher: PairingPublisher? = null,
    private val dialEvents: DialEventLog? = null,
    private val confirmation: JournalConfirmationStore? = null,
) : PairProbe {
    override fun pairAndProbe(pairLink: String, deviceLabel: String): HarnessPairProbeResult {
        val result = conscryptPairAndProbe(
            pairLink = pairLink,
            deviceLabel = deviceLabel,
            credentialStore = credentialStore,
            identityStore = identityStore,
            endpointStore = endpointStore,
            journalVersionStore = journalVersionStore,
            coordinator = coordinator,
            mutator = mutator,
            relayAccessCoordinator = relayAccessCoordinator,
            journalMarkStore = journalMarkStore,
            journalIdentityCoordinator = journalIdentityCoordinator,
            publisher = publisher,
            onDialOutcome = dialEvents?.let { events ->
                { endpoint, outcome -> events.recordPairDial(endpoint.host, endpoint.port, outcome) }
            },
            confirmation = confirmation,
        )
        return HarnessPairProbeResult(
            handshakePinned = result.handshakePinned,
            pairStatus = result.pairStatus,
            statusStatus = result.statusStatus,
            statusBody = result.statusBody,
            homeLabel = identityStore.load()?.homeLabel,
            endpointHost = result.endpoint.host,
            endpointPort = result.endpoint.port,
            connectionMode = when (result.connectionMode) {
                DirectPairConnectionMode.PAIRING -> PairConnectionMode.PAIRING
                DirectPairConnectionMode.ALREADY_CONNECTED -> PairConnectionMode.ALREADY_CONNECTED
                DirectPairConnectionMode.RECONNECTING -> PairConnectionMode.RECONNECTING
            },
        )
    }
}

class RealRelayPairProbe(
    private val credentialStore: ClientCredentialStore,
    private val identityStore: IdentityStore,
    private val streamObserver: PlStreamObserver? = null,
    private val dialObserver: RelayDialObserver? = null,
    private val journalVersionStore: JournalVersionStore? = null,
    private val coordinator: JournalVersionRefreshCoordinator? = null,
    private val mutator: IdentityMutator? = null,
    private val relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    private val endpointStore: EndpointStore? = null,
    private val journalMarkStore: JournalMarkStore? = null,
    private val journalIdentityCoordinator: JournalIdentityRefreshCoordinator? = null,
    private val publisher: PairingPublisher? = null,
    private val confirmation: JournalConfirmationStore? = null,
    private val poster: HttpsPoster = defaultHttpsPoster(),
    private val dialer: RelayPairDialer? = null,
) : RelayPairProbe {
    override fun pairOverRelay(link: RelayPairLink, deviceLabel: String): HarnessPairProbeResult {
        val result = conscryptPairOverRelay(
            link = link,
            deviceLabel = deviceLabel,
            httpsPoster = poster,
            relayPairDialer = dialer ?: defaultRelayPairDialer(streamObserver, dialObserver),
            credentialStore = credentialStore,
            identityStore = identityStore,
            journalVersionStore = journalVersionStore,
            coordinator = coordinator,
            mutator = mutator,
            relayAccessCoordinator = relayAccessCoordinator,
            endpointStore = endpointStore,
            journalMarkStore = journalMarkStore,
            journalIdentityCoordinator = journalIdentityCoordinator,
            publisher = publisher,
            confirmation = confirmation,
        )
        return HarnessPairProbeResult(
            handshakePinned = result.handshakePinned,
            pairStatus = result.pairStatus,
            statusStatus = result.enrollStatus ?: result.pairStatus,
            statusBody = "",
            homeLabel = result.homeLabel,
            endpointHost = result.relayHost,
            endpointPort = app.solstone.core.pl.parseProductionRelayOrigin(result.relayOrigin)?.effectivePort ?: 443,
            connectionMode = when (result.connectionMode) {
                RelayPairConnectionMode.PAIRING -> PairConnectionMode.PAIRING
                RelayPairConnectionMode.ALREADY_CONNECTED -> PairConnectionMode.ALREADY_CONNECTED
                RelayPairConnectionMode.RECONNECTING -> PairConnectionMode.RECONNECTING
            },
        )
    }
}


class RealPlStatusProbe(
    private val endpointStore: EndpointStore,
    private val credentialStore: ClientCredentialStore,
    private val identityStore: IdentityStore,
    private val streamObserver: PlStreamObserver? = null,
    private val dialObserver: RelayDialObserver? = null,
    private val directDialObserver: DirectDialObserver? = null,
    private val coordinator: JournalVersionRefreshCoordinator? = null,
    private val relayAccessCoordinator: RelayAccessRefreshCoordinator? = null,
    private val mutator: IdentityMutator? = null,
    private val localDescriptionProvider: (() -> ClientReportedDescription)? = null,
    private val openTransport: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    private val dialEvents: DialEventLog? = null,
    private val publisher: app.solstone.core.identity.PairingPublisher? = null,
    private val handshakeGuard: HandshakeGuard? = null,
    private val onReconcileImports: ((PairedHome, () -> PlHttpClient) -> Unit)? = null,
) : PlStatusProbe {
    private var wasReachable: Boolean? = null

    private fun openClientFor(
        t: SyncTransport,
        credential: ClientCredential,
        verdictListener: JournalVerdictListener? = null,
    ): PlHttpClient =
        openTransport?.invoke(t, credential) ?: when (t) {
            is SyncTransport.Direct -> openAuthenticatedClient(
                t.endpoint,
                credential,
                streamObserver,
                directDialObserver,
                verdictListener,
            )
            is SyncTransport.Relay -> openRelaySyncClient(
                t.relayOrigin,
                t.instanceId,
                t.deviceToken,
                credential,
                streamObserver,
                dialObserver,
                verdictListener,
            )
        }

    override fun probe(): HarnessPlStatus {
        val initial = if (mutator != null) {
            mutator.withMutationBoundary {
                val access = mutator.accessSnapshot()
                Triple(credentialStore.load(), access?.home, access)
            }
        } else {
            Triple(credentialStore.load(), identityStore.load(), null)
        }
        val (credential, identity, access) = initial
        val pairingSnapshot = publisher?.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed
        if (credential == null && identity == null && endpointStore.load() == null) {
            handleReachabilityTransition(false, null, null)
            return HarnessPlStatus.NotPaired
        }
        if (credential == null) {
            handleReachabilityTransition(false, null, null)
            return HarnessPlStatus.PairedButUnreachable("missing credential")
        }
        if (identity == null) {
            handleReachabilityTransition(false, null, null)
            return HarnessPlStatus.PairedButUnreachable("missing identity")
        }
        if (identity.state != IdentityState.PAIRED) {
            handleReachabilityTransition(false, null, null)
            return HarnessPlStatus.PairedButUnreachable(
                "identity not paired",
                stopped = identity.state == IdentityState.REVOKED,
            )
        }
        val relayLiveEligible = access?.relayLiveEligible ?: false
        val transport = selectSyncTransport(identity, endpointStore, relayLiveEligible)
        if (transport == null) {
            handleReachabilityTransition(false, null, null)
            return HarnessPlStatus.PairedButUnreachable(if (identity.relayOrigin != null) "missing device token" else "missing endpoint")
        }

        val pairing = PairingGeneration(identity.instanceId, identity.clientCertFingerprint)
        if (handshakeGuard?.stopped(pairing) == true) {
            // The journal stopped accepting this credential: nothing dials it until a re-pair.
            handleReachabilityTransition(false, null, null)
            return HarnessPlStatus.PairedButUnreachable("identity not paired", stopped = true)
        }
        // One attempt across every leg: each saved address, then the relay.
        val attempt = handshakeGuard?.begin(pairing) ?: JournalAttempt.untracked(pairing)

        // The first address actually dialed, so a failed check can name it. Stays null when the
        // check stopped before any dial.
        var dialedAddress: String? = null

        fun tryTransport(t: SyncTransport): Pair<Int?, Throwable?> {
            return try {
                if (mutator != null && !transportAccessStillCurrent(t, identity, access, mutator)) {
                    throw java.io.IOException("missing identity")
                }
                if (dialedAddress == null) {
                    dialedAddress = t.dialAddress()?.let { displayAddress(it.host, it.port) }
                }
                val client = recordDial(dialEvents, t) { openClientFor(t, credential, attempt) }
                try {
                    val status = client.request("GET", "/app/network/api/status", emptyMap(), ByteArray(0)).status
                    // Any HTTP answer is the journal's acceptance at the TLS layer.
                    attempt.answered()
                    if (publisher != null && pairingSnapshot != null && status == 200) {
                        app.solstone.core.pl.refreshDirectEndpoints(client, publisher, pairingSnapshot, (t as? SyncTransport.Direct)?.endpoint)
                        publisher.withMutationBoundary {
                            val current = publisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed
                            if (t is SyncTransport.Direct && current?.pairing == pairingSnapshot.pairing && current.revisions.pairingRevision == pairingSnapshot.revisions.pairingRevision && !current.directAssociated) {
                                publisher.associateDirectIfProven(current.pairing, t.endpoint) { true }
                            }
                        }
                    }
                    status to null
                } finally {
                    (client as? java.io.Closeable)?.close()
                }
            } catch (e: Throwable) {
                attempt.legFailed(e)
                null to e
            }
        }

        // A leg moves on only when it ended without a verdict: unreachable, or a peer that is not
        // the paired journal. The first verdict on any leg decides the check.
        fun nextLeg(failure: Throwable?): Boolean =
            failure != null && !attempt.decided && (failure is java.io.IOException || unknownJournalIn(failure) != null)

        var (status, failure) = tryTransport(transport)
        var usedTransport = transport
        if (status == null && transport is SyncTransport.Direct && nextLeg(failure)) {
            for (endpoint in endpointStore.loadAll().drop(1)) {
                val candidate = SyncTransport.Direct(endpoint)
                val result = tryTransport(candidate)
                status = result.first
                failure = result.second
                usedTransport = candidate
                if (status != null || !nextLeg(failure)) break
            }
        }

        // Every direct leg ended without a verdict: try the relay once, when it is live-eligible.
        if (status == null && transport is SyncTransport.Direct && relayLiveEligible && nextLeg(failure)) {
            val relayOrigin = identity.relayOrigin
            val deviceToken = identity.deviceToken
            if (relayOrigin != null && deviceToken != null) {
                val relayTransport = SyncTransport.Relay(relayOrigin, identity.instanceId, deviceToken)
                val (relayStatus, relayFailure) = tryTransport(relayTransport)
                if (relayStatus != null) {
                    status = relayStatus
                    failure = null
                    usedTransport = relayTransport
                } else {
                    failure = relayFailure
                }
            }
        }
        attempt.finish()

        if (mutator != null && !transportAccessStillCurrent(usedTransport, identity, access, mutator)) {
            handleReachabilityTransition(false, null, null)
            // A stop this check produced is also what took the access away.
            return HarnessPlStatus.PairedButUnreachable("missing identity", stopped = attempt.stop != null)
        }
        if (status != null) {
            val reachable = status == 200
            handleReachabilityTransition(reachable, identity, credential) {
                val currentTransport = if (mutator != null) {
                    app.solstone.platform.work.currentOptionalTransport(usedTransport, identity, mutator)
                        ?: throw java.io.IOException("missing identity")
                } else usedTransport
                if (publisher != null) app.solstone.core.pl.openAddressRefreshingClient(
                    publisher, PairingGeneration(identity.instanceId, identity.clientCertFingerprint),
                    (currentTransport as? SyncTransport.Direct)?.endpoint,
                ) { openClientFor(currentTransport, credential) } else openClientFor(currentTransport, credential)
            }
            return HarnessPlStatus.Reachable(status)
        } else {
            handleReachabilityTransition(false, null, null)
            val err = failure ?: IllegalStateException("probe failed")
            return HarnessPlStatus.PairedButUnreachable(
                plFailureDetail(err),
                dialedAddress,
                attempt.sightings.firstOrNull()?.let { UnknownJournalAnswer(it.address) },
                stopped = attempt.stop != null,
                journalAnswered = attempt.decided,
            )
        }
    }

    private fun handleReachabilityTransition(
        reachable: Boolean,
        identity: PairedHome?,
        credential: ClientCredential?,
        openClient: (() -> PlHttpClient)? = null,
    ) {
        val previous = wasReachable
        wasReachable = reachable
        if (previous != true && reachable && identity != null && openClient != null) {
            val snapshotPairing = PairingGeneration(identity.instanceId, identity.clientCertFingerprint)
            coordinator?.onUsableConnection(
                instanceId = identity.instanceId,
                caChainFingerprint = identity.caChainFingerprint,
                clientCertFingerprint = identity.clientCertFingerprint,
                localDescriptionProvider = localDescriptionProvider,
                pairingMatches = { mutator?.currentPairingGeneration() == snapshotPairing },
                openClient = openClient,
            )
            relayAccessCoordinator?.onUsableConnection(
                instanceId = identity.instanceId,
                caChainFingerprint = identity.caChainFingerprint,
                clientCertFingerprint = identity.clientCertFingerprint,
                openClient = openClient,
            )
            onReconcileImports?.invoke(identity, openClient)
        } else if (previous == true && !reachable) {
            coordinator?.onConnectionLost()
            relayAccessCoordinator?.onConnectionLost()
        }
    }
}

internal fun plFailureDetail(exception: Throwable): String {
    val type = exception.javaClass.simpleName
    return exception.message?.takeIf(String::isNotBlank)?.let { "$type: $it" } ?: type
}

class RealSyncEnqueue(private val context: Context, private val streamType: String) : SyncEnqueue {
    override fun enqueuePeriodic() {
        SyncScheduler.enqueuePeriodic(context, streamType)
    }

    override fun enqueueNow() {
        SyncScheduler.enqueueNow(context, streamType)
    }
}

internal data class NetworkTransition(
    val fireLost: Boolean,
    val fireUsable: Boolean,
)

/**
 * Pure state tracker behind [AndroidNetworkAvailability]. Tracks all concurrently usable networks
 * and their `NET_CAPABILITY_VALIDATED` status so same-network RSSI/bandwidth chatter and
 * dual-network handover chatter are deduplicated, while captive-portal/WAN validation transitions,
 * failover on loss of one network while another remains usable, and post-stop callback rejection
 * are handled deterministically.
 */
internal class NetworkAvailabilityTracker<K : Any> {
    private val lock = Any()
    private var activeToken: Any? = null
    private val usableNetworks = LinkedHashMap<K, Boolean>()

    fun begin(token: Any) {
        synchronized(lock) {
            activeToken = token
            usableNetworks.clear()
        }
    }

    fun end(): Any? = synchronized(lock) {
        val prev = activeToken
        activeToken = null
        usableNetworks.clear()
        prev
    }

    fun isActive(token: Any): Boolean = synchronized(lock) { activeToken === token }

    fun onCapabilities(
        token: Any,
        network: K,
        hasInternet: Boolean,
        validated: Boolean,
    ): NetworkTransition = synchronized(lock) {
        if (activeToken !== token) return NetworkTransition(fireLost = false, fireUsable = false)
        if (!hasInternet) {
            val wasPresent = usableNetworks.remove(network) != null
            if (!wasPresent) return NetworkTransition(fireLost = false, fireUsable = false)
            return if (usableNetworks.isEmpty()) {
                NetworkTransition(fireLost = true, fireUsable = false)
            } else {
                NetworkTransition(fireLost = true, fireUsable = true)
            }
        }
        val hadExisting = usableNetworks.isNotEmpty()
        val prevValidated = usableNetworks.put(network, validated)
        val joinedAlongsideExisting = prevValidated == null && hadExisting
        val newlyValidated = prevValidated == false && validated
        return when {
            joinedAlongsideExisting || newlyValidated ->
                NetworkTransition(fireLost = true, fireUsable = true)
            prevValidated == null ->
                NetworkTransition(fireLost = false, fireUsable = true)
            else ->
                NetworkTransition(fireLost = false, fireUsable = false)
        }
    }

    fun onLost(token: Any, network: K): NetworkTransition = synchronized(lock) {
        if (activeToken !== token) return NetworkTransition(fireLost = false, fireUsable = false)
        val wasPresent = usableNetworks.remove(network) != null
        if (!wasPresent) return NetworkTransition(fireLost = false, fireUsable = false)
        if (usableNetworks.isEmpty()) {
            NetworkTransition(fireLost = true, fireUsable = false)
        } else {
            NetworkTransition(fireLost = true, fireUsable = true)
        }
    }
}

@SuppressLint("MissingPermission")
class AndroidNetworkAvailability(context: Context) : NetworkAvailability {
    private val connectivityManager = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private val tracker = NetworkAvailabilityTracker<Network>()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var dispatchExecutor: java.util.concurrent.ExecutorService? = null

    override fun start(onUsableNetwork: () -> Unit) {
        start(onUsableNetwork, onNetworkLost = {})
    }

    override fun start(onUsableNetwork: () -> Unit, onNetworkLost: () -> Unit) {
        val manager = connectivityManager ?: error("connectivity manager unavailable")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "solstone-net-avail").apply { isDaemon = true }
        }
        val networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = manager.getNetworkCapabilities(network) ?: return
                dispatch(
                    this,
                    tracker.onCapabilities(
                        token = this,
                        network = network,
                        hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    ),
                    executor,
                    onUsableNetwork,
                    onNetworkLost,
                )
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                dispatch(
                    this,
                    tracker.onCapabilities(
                        token = this,
                        network = network,
                        hasInternet = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                        validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    ),
                    executor,
                    onUsableNetwork,
                    onNetworkLost,
                )
            }

            override fun onLost(network: Network) {
                dispatch(
                    this,
                    tracker.onLost(token = this, network = network),
                    executor,
                    onUsableNetwork,
                    onNetworkLost,
                )
            }
        }
        val priorCallback: ConnectivityManager.NetworkCallback?
        val priorExecutor: java.util.concurrent.ExecutorService?
        synchronized(lock) {
            priorCallback = callback
            priorExecutor = dispatchExecutor
            callback = networkCallback
            dispatchExecutor = executor
            tracker.begin(networkCallback)
        }
        priorCallback?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        priorExecutor?.shutdown()
        try {
            manager.registerNetworkCallback(
                NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                networkCallback,
            )
        } catch (t: Throwable) {
            synchronized(lock) {
                if (callback === networkCallback) {
                    callback = null
                    dispatchExecutor = null
                    tracker.end()
                }
            }
            executor.shutdown()
            throw t
        }
    }

    override fun stop() {
        val manager = connectivityManager ?: return
        val registered: ConnectivityManager.NetworkCallback?
        val executor: java.util.concurrent.ExecutorService?
        synchronized(lock) {
            registered = callback
            executor = dispatchExecutor
            callback = null
            dispatchExecutor = null
            tracker.end()
        }
        registered?.let { runCatching { manager.unregisterNetworkCallback(it) } }
        executor?.shutdown()
    }

    override fun isUsableNow(): Boolean {
        val manager = connectivityManager ?: return false
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    // ⚠ Not [isUsableNow]: a journal on a LAN with no internet sits behind a network Android never
    // validates. Only no default network at all (airplane mode, no signal, a blocked app) is no network.
    override fun hasNetwork(): Boolean = connectivityManager?.activeNetwork != null

    private fun dispatch(
        token: Any,
        transition: NetworkTransition,
        executor: java.util.concurrent.ExecutorService,
        onUsableNetwork: () -> Unit,
        onNetworkLost: () -> Unit,
    ) {
        if (!transition.fireLost && !transition.fireUsable) return
        try {
            executor.execute {
                if (!tracker.isActive(token)) return@execute
                if (transition.fireLost) {
                    runCatching { onNetworkLost() }
                }
                if (transition.fireUsable && tracker.isActive(token)) {
                    runCatching { onUsableNetwork() }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
        }
    }
}

internal data class PendingBacklogCounts(
    val mainPending: Int,
    val watchPending: Int,
    val calendarPending: Int,
    val calendarHeldForJournal: Boolean,
    val obsidianPending: Int,
    val screenshotsPending: Int,
    val foldersPending: Int,
    val glowPending: Int,
    val importPending: Int,
    /** Segments the journal is too old to take, which the counts above leave out. */
    val segmentsHeldBack: Boolean = false,
) {
    val totalPending: Int
        get() = mainPending + calendarPending + obsidianPending + screenshotsPending + foldersPending + glowPending + watchPending + importPending
}

internal fun countPendingBacklog(
    dao: SegmentDao,
    instance: String?,
    calendarHeld: Boolean = false,
    obsidianSupported: Boolean = true,
    screenshotsSupported: Boolean = true,
    pendingFolders: Int = 0,
    pendingGlows: Int = 0,
    pendingImports: Int = 0,
): PendingBacklogCounts {
    val rawCalendarPending = dao.pendingCount(CALENDAR_STREAM, instance)
    val calendarHeldForJournal = calendarHeld && rawCalendarPending > 0
    val rawObsidianPending = dao.pendingCount(OBSIDIAN_STREAM, instance)
    val rawScreenshotsPending = dao.pendingCount(SCREENSHOTS_STREAM, instance)
    return PendingBacklogCounts(
        mainPending = dao.pendingCount(MAIN_STREAM, instance),
        watchPending = dao.pendingCount(WATCH_STREAM, instance),
        calendarPending = if (calendarHeldForJournal) 0 else rawCalendarPending,
        calendarHeldForJournal = calendarHeldForJournal,
        obsidianPending = if (obsidianSupported) rawObsidianPending else 0,
        screenshotsPending = if (screenshotsSupported) rawScreenshotsPending else 0,
        foldersPending = pendingFolders,
        glowPending = pendingGlows,
        importPending = pendingImports,
        segmentsHeldBack = (!obsidianSupported && rawObsidianPending > 0) ||
            (!screenshotsSupported && rawScreenshotsPending > 0),
    )
}

class RealEvidenceReader(
    private val dao: SegmentDao,
    private val currentJournalId: () -> String? = { null },
    private val pendingImports: () -> Int = { 0 },
    private val pendingFolders: () -> Int = { 0 },
    private val pendingGlows: () -> Int = { 0 },
) : EvidenceReader {
    override fun listEvidence(): List<HarnessEvidenceSegment> =
        dao.segmentsByState(QueueState.SEALED).map { row ->
            HarnessEvidenceSegment(
                id = row.id,
                day = row.day,
                stream = row.stream,
                segment = row.segment,
                dirSegment = row.dirSegment,
                state = row.state,
                byteSize = row.byteSize,
                sealedAt = row.sealedAt,
                files = dao.filesBySegmentId(row.id).map { file ->
                    HarnessEvidenceFile(
                        sourceId = file.sourceId,
                        name = file.name,
                        mediaType = file.mediaType,
                        sha256 = file.sha256,
                        byteSize = file.byteSize,
                    )
                },
            )
        }

    // Wake truth intentionally does not suppress streams on cached unsupported journal capabilities,
    // so network recovery still wakes sync to re-probe after a journal upgrade.
    override fun pendingCount(): Int =
        countPendingBacklog(
            dao = dao,
            instance = currentJournalId(),
            pendingFolders = pendingFolders(),
            pendingGlows = pendingGlows(),
            pendingImports = pendingImports(),
        ).totalPending

    override fun syncState(): HarnessSyncState {
        val row = dao.syncState()
        return HarnessSyncState(
            pendingCount = pendingCount(),
            lastSuccessAt = row?.lastSuccessAt,
            lastFailureAt = row?.lastFailureAt,
        )
    }
}

class RealBacklogStatusReader(
    private val dao: SegmentDao,
    private val plStatus: () -> HarnessPlStatus,
    private val identityStore: IdentityStore? = null,
    private val coordinator: JournalVersionRefreshCoordinator? = null,
    private val imports: (() -> HarnessImportBacklog)? = null,
    private val calendarCapability: (String, String) -> Int? = { _, _ -> null },
    private val obsidianCapability: () -> Boolean? = { null },
    private val screenshotsCapability: () -> Boolean? = { null },
    private val pendingFolders: () -> Int = { 0 },
    private val pendingGlows: () -> Int = { 0 },
    private val glowsHeld: () -> Boolean = { false },
    private val activelyTransferring: () -> Boolean = { false },
    private val present: ((Int, Boolean) -> PresentedStatus)? = null,
    private val publisher: PairingPublisher? = null,
    private val currentJournalId: () -> String? = { null },
    /** The keyed pairing's journal and its CA fingerprint, read only when there is no older pairing. */
    private val keyedJournal: () -> Pair<String, String>? = { null },
    private val lastDelivery: () -> JournalDelivery? = { null },
    private val obsidianHoldsBack: () -> Boolean = { false },
    private val foldersHoldBack: () -> Boolean = { false },
    private val screenshotsHoldsBack: () -> Boolean = { false },
    private val calendarHoldsBack: () -> Boolean = { false },
    private val glowsHoldBack: () -> Boolean = { false },
    private val foldersHasRefused: () -> Boolean = { false },
    private val screenshotsHasRefused: () -> Boolean = { false },
    private val obsidianHasRefused: () -> Boolean = { false },
    private val glowsHasRefused: () -> Boolean = { false },
) : BacklogStatusReader {
    override fun read(): HarnessBacklogStatus {
        val status = plStatus()
        val snapshot = publisher?.currentSnapshot()
        val identity = if (publisher != null) {
            (snapshot as? PairingGraphSnapshot.Committed)?.home
        } else {
            identityStore?.load()
        }
        val journal = identity?.let { it.instanceId to it.caChainFingerprint }
            ?: if (snapshot == null || snapshot is PairingGraphSnapshot.Absent) keyedJournal() else null
        val journalVersion = if (journal != null && coordinator != null) {
            coordinator.currentReading(journal.first, journal.second)
        } else {
            null
        }
        val importBacklog = imports?.let { runCatching(it).getOrNull() }
        val instance = if (snapshot is PairingGraphSnapshot.Uncertain) {
            null
        } else {
            identity?.instanceId ?: currentJournalId() ?: journal?.first
        }
        val counts = countPendingBacklog(
            dao = dao,
            instance = instance,
            calendarHeld = journal != null && calendarCapability(journal.first, journal.second) == 0,
            obsidianSupported = obsidianCapability() != false,
            screenshotsSupported = screenshotsCapability() != false,
            pendingFolders = pendingFolders(),
            pendingGlows = pendingGlows(),
            pendingImports = importBacklog?.pendingCount ?: 0,
        )
        // Imports keep their own record of the last one a journal took. The newer of the two says which
        // journal has what this device last sent: an older one may have missed what came after.
        val newestDelivery = listOfNotNull(
            lastDelivery(),
            importBacklog?.lastDelivery?.let { JournalDelivery(it.instanceId, it.at) },
        ).maxByOrNull { it.at }
        val pendingCount = counts.totalPending
        val transferring = activelyTransferring() || (importBacklog?.sending == true)
        val presented = present?.invoke(pendingCount, transferring)
        val pendingSourceIds = buildList {
            if (counts.mainPending > 0) addAll(dao.pendingSourceIds(MAIN_STREAM, instance))
            if (counts.watchPending > 0) addAll(dao.pendingSourceIds(WATCH_STREAM, instance))
            if (counts.calendarPending > 0) add(CALENDAR_STREAM)
            if (counts.obsidianPending > 0) add(OBSIDIAN_STREAM)
            if (counts.screenshotsPending > 0) add(SCREENSHOTS_STREAM)
            if (counts.foldersPending > 0) add(app.solstone.core.sources.FOLDERS_SOURCE_ID)
            if (counts.glowPending > 0) add("glow")
        }.distinct()
        val backlog = HarnessBacklogStatus(
            plStatus = status,
            pendingCount = presented?.pendingCount ?: pendingCount,
            pendingCountKnown = imports == null || importBacklog != null,
            pendingSourceIds = pendingSourceIds,
            journalVersion = journalVersion,
            imports = importBacklog,
            calendarHeldForJournal = counts.calendarHeldForJournal,
            glowsHeldForJournal = glowsHeld(),
            activelyTransferring = transferring,
            syncingLingers = presented?.syncingLingers ?: false,
            networkPresent = presented?.networkPresent ?: false,
            journalTookIn = instance != null && newestDelivery?.instanceId == instance,
            hasRefusedItem = dao.hasRefusedSegment(instance) ||
                foldersHasRefused() ||
                screenshotsHasRefused() ||
                obsidianHasRefused() ||
                glowsHasRefused(),
            holdsBack = counts.segmentsHeldBack ||
                obsidianHoldsBack() ||
                foldersHoldBack() ||
                screenshotsHoldsBack() ||
                calendarHoldsBack() ||
                glowsHoldBack(),
        )
        return if (presented != null) backlog.copy(connection = presented.connection) else backlog
    }
}

interface BundleFileOp {
    fun copyDirectory(source: Path, destination: Path): Int
}

class NioBundleFileOp : BundleFileOp {
    override fun copyDirectory(source: Path, destination: Path): Int {
        var count = 0
        if (destination.exists()) {
            destination.deleteRecursively()
        }
        Files.createDirectories(destination)
        Files.walk(source).use { paths ->
            paths.forEach { path ->
                val target = destination.resolve(source.relativize(path).toString())
                if (path.isDirectory()) {
                    Files.createDirectories(target)
                } else {
                    Files.createDirectories(target.parent)
                    Files.copy(path, target, StandardCopyOption.REPLACE_EXISTING)
                    count += 1
                }
            }
        }
        return count
    }
}

class RealBundleExport(
    private val spoolBaseDir: Path,
    private val externalFilesDir: Path,
    private val fileOp: BundleFileOp = NioBundleFileOp(),
) : BundleExport {
    override fun export(segment: HarnessEvidenceSegment): HarnessExportResult {
        val source = spoolBaseDir.resolve(segment.day).resolve(segment.stream).resolve(segment.dirSegment).normalize()
        require(source.startsWith(spoolBaseDir.normalize())) { "segment path escaped spool base" }
        val destination = externalFilesDir
            .resolve("exports")
            .resolve(segment.day)
            .resolve(segment.stream)
            .resolve(segment.dirSegment)
            .normalize()
        require(destination.startsWith(externalFilesDir.normalize())) { "export path escaped external files dir" }
        val count = fileOp.copyDirectory(source, destination)
        return HarnessExportResult(
            sourcePath = source.toString(),
            destinationPath = destination.toString(),
            copiedFileCount = count,
        )
    }
}

private fun Path.deleteRecursively() {
    Files.walk(this).use { paths ->
        paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
    }
}
