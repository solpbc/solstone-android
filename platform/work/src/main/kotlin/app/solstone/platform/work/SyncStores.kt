// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import app.solstone.core.identity.AccessMutationResult
import app.solstone.core.identity.AccessSnapshot
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PairingRefusalStore
import app.solstone.core.identity.PersistenceIssue
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.PairingMigrationOwner
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.push.DistributorPort
import app.solstone.core.push.PushDeliveryState
import app.solstone.core.push.PushRegistrationCoordinator
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.platform.identity.file.AndroidKeyStoreProtector
import app.solstone.platform.identity.file.PairingBoundary
import app.solstone.platform.identity.file.FileJournalConfirmationStore
import app.solstone.platform.identity.file.FileJournalDeliveryStore
import app.solstone.platform.identity.file.FilePairingRefusalStore
import app.solstone.platform.identity.file.FileRefusalRecordStore
import app.solstone.core.pl.HandshakeGuard
import app.solstone.core.pl.browser.FileJournalBrowserOriginStore
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.HandshakeRefusalTracker
import app.solstone.platform.identity.file.FileJournalMarkStore
import app.solstone.platform.identity.file.FileJournalVersionStore
import app.solstone.platform.identity.file.FilePairingMigrationStore
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import java.io.File

data class SyncStores(
    val publisher: PairingPublisher,
    val pushKeys: PushKeyAccess,
    val endpointStore: EndpointStore,
    val credentialStore: ClientCredentialStore,
    val identityStore: IdentityStore,
    val identityMutator: IdentityMutator,
    val journalVersionStore: JournalVersionStore,
    val journalVersionCoordinator: JournalVersionRefreshCoordinator,
    val relayAccessCoordinator: RelayAccessRefreshCoordinator,
    val journalMarkStore: JournalMarkStore,
    val journalIdentityCoordinator: JournalIdentityRefreshCoordinator,
    val journalConfirmationStore: JournalConfirmationStore,
    val pushRegistration: PushRegistrationCoordinator? = null,
    val pairingMigrationOwner: PairingMigrationOwner? = null,
    val pairingRefusalStore: PairingRefusalStore? = null,
    /** The handshake-refusal rule shared by sync, the status probe and the journal browser. */
    val handshakeGuard: HandshakeGuard? = null,
    /** The in-app journal's origin for the current pairing, and the port it holds. One per process. */
    val journalBrowserOrigins: JournalBrowserOriginKeeper? = null,
    /** True when the host app offers the newer, keyed pairing. */
    val keyedEnabled: Boolean = false,
    /** The journal that last took something in from this device. One per process. */
    val journalDeliveryStore: FileJournalDeliveryStore? = null,
    internal val keyedJournalOverride: KeyedJournal? = null,
) {
    fun keyedJournal(): KeyedJournal =
        keyedJournalOverride ?: SyncStoresHolder.journalFor(publisher as FilePairingGraph)

    internal fun activeKeyedJournal(): KeyedJournal? = if (keyedEnabled) keyedJournal() else null

    val pushDeliveryState: PushDeliveryState
        get() = pushRegistration?.deliveryState ?: PushDeliveryState.Off

    fun addPushDeliveryStateListener(listener: (PushDeliveryState) -> Unit): () -> Unit =
        pushRegistration?.addDeliveryStateListener(listener) ?: { }

    /** The owner's own turn-on for notifications from the journal. Off until they turn it on. */
    val journalPushOn: Boolean
        get() = pushRegistration?.ownerOn ?: false

    fun setJournalPushOn(on: Boolean) {
        pushRegistration?.setOwnerOn(on)
    }
}

class PublisherIdentityMutatorAdapter(
    private val publisher: PairingPublisher,
) : IdentityMutator {
    override fun <T> withMutationBoundary(block: () -> T): T =
        publisher.withMutationBoundary(block)

    override fun current(): PairedHome? =
        (publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.home

    override fun currentPairingGeneration(): PairingGeneration? =
        (publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.pairing

    override fun currentAccessMutationGen(): Long =
        (publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.revisions?.relayAccessRevision ?: 0L

    override fun isRelayLiveEligible(): Boolean =
        (publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.relayLiveEligible ?: false

    override fun disableRelayLive() {
        val snap = publisher.currentSnapshot() as? PairingGraphSnapshot.Committed ?: return
        publisher.revokeRelayAccess(snap.pairing)
    }

    override fun clearRelayAccess(snapshot: AccessSnapshot, stillCurrent: () -> Boolean): AccessMutationResult =
        withMutationBoundary {
            if (!stillCurrent() || accessSnapshot() != snapshot) {
                AccessMutationResult.Conflict("obsolete access")
            } else {
                // The graph disables and persists in one mutation. A separate disable would
                // advance the revision before mutate checks it, discarding the real result.
                mutate(snapshot.pairing, snapshot.generation) {
                    it.copy(relayOrigin = null, deviceToken = null, expiresAt = null)
                }
            }
        }

    override fun installNewPairing(home: PairedHome): Boolean = true

    override fun lastPersistenceIssue(): PersistenceIssue? =
        (publisher.currentSnapshot() as? PairingGraphSnapshot.Uncertain)?.reason

    override fun mutate(
        expectedPairing: PairingGeneration,
        expectedAccessMutationGen: Long,
        transform: (PairedHome) -> PairedHome,
    ): AccessMutationResult {
        val snap = publisher.currentSnapshot() as? PairingGraphSnapshot.Committed
            ?: return AccessMutationResult.Conflict("No committed pairing")
        if (snap.pairing != expectedPairing || snap.revisions.relayAccessRevision != expectedAccessMutationGen) {
            return AccessMutationResult.Conflict("obsolete access")
        }
        val transformed = transform(snap.home)
        val relayOrigin = transformed.relayOrigin
        val deviceToken = transformed.deviceToken
        if (relayOrigin != null && deviceToken != null) {
            val res = publisher.updateRelayAccess(
                expectedPairing = expectedPairing,
                relayOrigin = relayOrigin,
                deviceToken = deviceToken,
                expiresAt = transformed.expiresAt,
            )
            return when (res) {
                is GraphMutationResult.Applied -> AccessMutationResult.Applied((res.snapshot as PairingGraphSnapshot.Committed).home, res.snapshot.revisions.relayAccessRevision)
                is GraphMutationResult.Conflict -> AccessMutationResult.Conflict(res.reason)
                is GraphMutationResult.PersistenceFailed -> AccessMutationResult.PersistenceFailed(res.cause)
                is GraphMutationResult.DurabilityUncertain -> AccessMutationResult.Conflict("durability uncertain")
                is GraphMutationResult.Cleared -> AccessMutationResult.Conflict("cleared")
            }
        } else {
            val res = publisher.revokeRelayAccess(expectedPairing)
            return when (res) {
                is GraphMutationResult.Applied -> AccessMutationResult.Applied((res.snapshot as PairingGraphSnapshot.Committed).home, res.snapshot.revisions.relayAccessRevision)
                is GraphMutationResult.Conflict -> AccessMutationResult.Conflict(res.reason)
                is GraphMutationResult.PersistenceFailed -> AccessMutationResult.PersistenceFailed(res.cause, currentAccessMutationGen())
                is GraphMutationResult.DurabilityUncertain -> AccessMutationResult.DurabilityUncertain(res.cause, currentAccessMutationGen())
                is GraphMutationResult.Cleared -> AccessMutationResult.Conflict("cleared")
            }
        }
    }
}

private data class PushInstallConfig(
    val port: DistributorPort,
    val enabled: Boolean,
    val log: (String) -> Unit,
    val enqueue: () -> Unit,
    val pushPresentation: Boolean = false,
)

fun installPushRegistration(
    port: DistributorPort,
    enabled: Boolean,
    log: (String) -> Unit,
    enqueue: () -> Unit,
    pushPresentation: Boolean = false,
) {
    SyncStoresHolder.setPushInstall(PushInstallConfig(port, enabled, log, enqueue, pushPresentation))
}

private fun clearIdentityAndPush(
    pushRegistration: PushRegistrationCoordinator?,
    graph: FilePairingGraph?,
    journalVersionCoordinator: JournalVersionRefreshCoordinator?,
    relayAccessCoordinator: RelayAccessRefreshCoordinator?,
    journalIdentityCoordinator: JournalIdentityRefreshCoordinator?,
    journalBrowserOrigins: JournalBrowserOriginKeeper?,
) {
    // Clear push state and keyed push key first, and isolate each step so one failure cannot skip the rest.
    runCatching { pushRegistration?.reset() }.onFailure { workerLog("w", "push reset failed on clear", it) }
    runCatching { graph?.clearKeyedPushKey() }.onFailure { workerLog("w", "keyed push key delete failed on clear", it) }
    runCatching { journalVersionCoordinator?.onIdentityChanged() }.onFailure { workerLog("w", "journal version clear failed", it) }
    runCatching { relayAccessCoordinator?.onIdentityChanged() }.onFailure { workerLog("w", "relay access clear failed", it) }
    runCatching { journalIdentityCoordinator?.onIdentityChanged() }.onFailure { workerLog("w", "journal identity clear failed", it) }
    runCatching { journalBrowserOrigins?.clear() }.onFailure { workerLog("w", "journal browser origins clear failed", it) }
}

fun forgetPushAfterCleared(stores: SyncStores) {
    // When the unpair revoke could not reach the journal, that journal's push rows stay until an unpair from the journal side. The local reset still clears this phone.
    // The in-app journal's origin goes with the pairing it belonged to.
    clearIdentityAndPush(
        pushRegistration = stores.pushRegistration,
        graph = stores.publisher as? FilePairingGraph,
        journalVersionCoordinator = stores.journalVersionCoordinator,
        relayAccessCoordinator = stores.relayAccessCoordinator,
        journalIdentityCoordinator = stores.journalIdentityCoordinator,
        journalBrowserOrigins = stores.journalBrowserOrigins,
    )
}

internal fun resetSyncStoresForTest() = SyncStoresHolder.resetForTest()

internal fun syncStoresKeyedJournalForTest(
    state: KeyedJournal.State = KeyedJournal.State(),
    confirmed: () -> KeyedSetup.StoredPairing? = { null },
    journalVersionCoordinator: JournalVersionRefreshCoordinator? = null,
    pushRegistration: PushRegistrationCoordinator? = null,
): KeyedJournal = SyncStoresHolder.keyedJournalForTest(
    state = state,
    confirmed = confirmed,
    journalVersionCoordinator = journalVersionCoordinator,
    pushRegistration = pushRegistration,
)

internal fun syncStoresJournalBrowserOriginsForTest(dir: File): JournalBrowserOriginKeeper =
    SyncStoresHolder.getJournalBrowserOrigins(dir)

private object SyncStoresHolder {
    private var keyed: KeyedJournal? = null

    private fun clearKeyedBrowserOrigins() {
        runCatching { journalBrowserOrigins?.clear() }
            .onFailure { workerLog("w", "journal browser origins clear failed", it) }
    }

    private fun clearKeyedIdentityAndPush(graph: FilePairingGraph?) {
        clearIdentityAndPush(
            pushRegistration = pushCoordinator,
            graph = graph,
            journalVersionCoordinator = jvCoordinator,
            relayAccessCoordinator = raCoordinator,
            journalIdentityCoordinator = jiCoordinator,
            journalBrowserOrigins = journalBrowserOrigins,
        )
    }

    fun journalFor(graph: FilePairingGraph): KeyedJournal = synchronized(this) {
        check(graph === publisher)
        keyed ?: KeyedJournal(
            setup = graph.keyedSetup,
            onCleared = { clearKeyedIdentityAndPush(graph) },
            onOriginInvalidated = ::clearKeyedBrowserOrigins,
        ).also { keyed = it }
    }

    fun keyedJournalForTest(
        state: KeyedJournal.State = KeyedJournal.State(),
        confirmed: () -> KeyedSetup.StoredPairing? = { null },
        journalVersionCoordinator: JournalVersionRefreshCoordinator? = null,
        pushRegistration: PushRegistrationCoordinator? = null,
    ): KeyedJournal = synchronized(this) {
        if (journalVersionCoordinator != null) jvCoordinator = journalVersionCoordinator
        if (pushRegistration != null) pushCoordinator = pushRegistration
        KeyedJournal.forTest(
            state = state,
            confirmed = confirmed,
            onCleared = { clearKeyedIdentityAndPush(publisher) },
            onOriginInvalidated = ::clearKeyedBrowserOrigins,
        )
    }

    @Volatile
    private var publisher: FilePairingGraph? = null
    @Volatile
    private var mutator: IdentityMutator? = null
    @Volatile
    private var jvCoordinator: JournalVersionRefreshCoordinator? = null
    @Volatile
    private var raCoordinator: RelayAccessRefreshCoordinator? = null
    @Volatile
    private var jiCoordinator: JournalIdentityRefreshCoordinator? = null
    @Volatile
    private var journalConfirmationStore: FileJournalConfirmationStore? = null
    @Volatile
    private var pairingRefusalStore: FilePairingRefusalStore? = null
    @Volatile
    private var journalDeliveryStore: FileJournalDeliveryStore? = null
    @Volatile
    private var handshakeGuard: HandshakeGuard? = null
    @Volatile
    private var pairingMigrationOwner: PairingMigrationOwner? = null
    @Volatile
    private var pushCoordinator: PushRegistrationCoordinator? = null
    @Volatile
    private var pushAttempted = false
    @Volatile
    private var pushInstall: PushInstallConfig? = null

    fun setPushInstall(config: PushInstallConfig) = synchronized(this) {
        if (!pushAttempted) {
            pushInstall = config
        }
    }

    fun getJournalConfirmationStore(dir: File): FileJournalConfirmationStore =
        journalConfirmationStore ?: synchronized(this) {
            journalConfirmationStore ?: FileJournalConfirmationStore(File(dir, "journal_confirmation.json"))
                .also { journalConfirmationStore = it }
        }

    @Volatile
    private var journalBrowserOrigins: JournalBrowserOriginKeeper? = null

    fun getJournalBrowserOrigins(dir: File): JournalBrowserOriginKeeper =
        journalBrowserOrigins ?: synchronized(this) {
            journalBrowserOrigins ?: JournalBrowserOriginKeeper(
                FileJournalBrowserOriginStore(File(dir, "journal_browser_origin.json")),
            ).also { journalBrowserOrigins = it }
        }

    fun getPairingRefusalStore(dir: File): FilePairingRefusalStore =
        pairingRefusalStore ?: synchronized(this) {
            pairingRefusalStore ?: FilePairingRefusalStore(File(dir, "pairing_refusal.json"))
                .also { pairingRefusalStore = it }
        }

    fun getJournalDeliveryStore(dir: File): FileJournalDeliveryStore =
        journalDeliveryStore ?: synchronized(this) {
            journalDeliveryStore ?: FileJournalDeliveryStore(File(dir, "journal_delivery.json"))
                .also { journalDeliveryStore = it }
        }

    fun getHandshakeGuard(dir: File, publisher: PairingPublisher, refusalStore: PairingRefusalStore): HandshakeGuard =
        handshakeGuard ?: synchronized(this) {
            handshakeGuard ?: HandshakeGuard(
                tracker = HandshakeRefusalTracker(
                    store = FileRefusalRecordStore(File(dir, "handshake_refusal.json")),
                    wallMillis = System::currentTimeMillis,
                    monotonicMillis = refusalSpacingClock,
                    report = { message, error -> workerLog("w", message, error) },
                ),
                publisher = publisher,
                refusalStore = refusalStore,
                log = { message, error -> workerLog("w", message, error) },
            ).also { handshakeGuard = it }
        }

    fun getPairingMigrationOwner(publisher: PairingPublisher, file: File): PairingMigrationOwner =
        pairingMigrationOwner ?: synchronized(this) {
            pairingMigrationOwner ?: PairingMigrationOwner(
                publisher = publisher,
                store = FilePairingMigrationStore(file),
                openClient = app.solstone.core.pl.PairingMigrationClientOpener { lease -> openAuthenticatedLeaseClient(lease) },
            ).also { pairingMigrationOwner = it }
        }

    fun getPublisher(context: Context, dir: File, protector: AndroidKeyStoreProtector): FilePairingGraph =
        publisher ?: synchronized(this) {
            publisher ?: FilePairingGraph(
                boundary = PairingBoundary.device(context),
                prepareKeyed = { pairing ->
                    val app = context.applicationContext as? KeyedSyncHost
                    app != null && app.keyedSyncEnabled &&
                        preparePhoneSources(context.applicationContext, pairing) {
                            pushCoordinator?.reset()
                            publisher?.clearKeyedPushKey()
                            app.resetKeyedSources()
                        }
                },
                identityFile = File(dir, "identity.tsv"),
                credentialFile = File(dir, "credential.pem"),
                endpointFile = File(dir, "endpoint.txt"),
                commitMarkerFile = File(dir, "pairing.commit"),
                protector = protector,
                pushKeyFile = File(dir, "push-key.bin"),
                pushKeyProtector = AndroidKeyStoreProtector("app.solstone.push.wrap.v1"),
                keyedPushKeyFile = File(context.noBackupFilesDir, "push-key.bin"),
            ).also { publisher = it }
        }

    fun getMutator(publisher: PairingPublisher): IdentityMutator =
        mutator ?: synchronized(this) {
            mutator ?: PublisherIdentityMutatorAdapter(publisher).also { mutator = it }
        }

    fun getJvCoordinator(
        store: JournalVersionStore,
        onVersionChanged: (JournalVersionRecord) -> Unit = {},
    ): JournalVersionRefreshCoordinator =
        jvCoordinator ?: synchronized(this) {
            jvCoordinator ?: JournalVersionRefreshCoordinator(store, onVersionChanged = onVersionChanged).also { jvCoordinator = it }
        }

    fun getRaCoordinator(mutator: IdentityMutator): RelayAccessRefreshCoordinator =
        raCoordinator ?: synchronized(this) {
            raCoordinator ?: RelayAccessRefreshCoordinator(mutator).also { raCoordinator = it }
        }

    fun getJiCoordinator(
        store: JournalMarkStore,
        publisher: PairingPublisher,
    ): JournalIdentityRefreshCoordinator =
        jiCoordinator ?: synchronized(this) {
            jiCoordinator ?: JournalIdentityRefreshCoordinator(
                store = store,
                publisher = publisher,
            ).also { jiCoordinator = it }
        }

    fun getPushCoordinator(
        dir: File,
        graph: FilePairingGraph,
        mutator: IdentityMutator,
        keyedEnabled: Boolean,
    ): PushRegistrationCoordinator? =
        if (pushAttempted) {
            pushCoordinator
        } else {
            synchronized(this) {
                if (pushAttempted) {
                    pushCoordinator
                } else {
                    val config = pushInstall
                    pushAttempted = true
                    if (config != null) {
                        val keyed = if (keyedEnabled) journalFor(graph) else null
                        PushRegistrationCoordinator(
                            directory = dir,
                            port = config.port,
                            enabled = config.enabled,
                            pushKeys = graph,
                            pairingNow = { currentPushPairing(mutator, keyed, allowBlocking = true) },
                            log = config.log,
                            enqueue = config.enqueue,
                            pushPresentation = config.pushPresentation,
                        ).also { pushCoordinator = it }
                    } else {
                        null
                    }
                }
            }
        }

    fun resetForTest() = synchronized(this) {
        keyed = null
        publisher = null
        mutator = null
        jvCoordinator = null
        raCoordinator = null
        jiCoordinator = null
        journalConfirmationStore = null
        pairingRefusalStore = null
        journalDeliveryStore = null
        handshakeGuard = null
        pairingMigrationOwner = null
        pushCoordinator = null
        pushAttempted = false
        pushInstall = null
        journalBrowserOrigins = null
    }
}

/**
 * The clock that spaces counted refusals within a process. It must keep running while the phone
 * sleeps: `System.nanoTime` stops in deep sleep, so a cached process would see refusals hours
 * apart as seconds apart and the seventh refusal's stop would drift by however long it slept.
 */
internal val refusalSpacingClock: () -> Long = android.os.SystemClock::elapsedRealtime

fun plStoreDir(context: Context): File = File(context.filesDir, "pl")

fun syncStores(context: Context): SyncStores {
    val dir = plStoreDir(context)
    val protector = AndroidKeyStoreProtector()
    val journalVersionStore = FileJournalVersionStore(File(dir, "journal_version.tsv"))
    val journalMarkStore = FileJournalMarkStore(File(dir, "journal_mark.json"))
    val journalConfirmationStore = SyncStoresHolder.getJournalConfirmationStore(dir)
    val graph = SyncStoresHolder.getPublisher(context.applicationContext, dir, protector)
    val mutator = SyncStoresHolder.getMutator(graph)
    val keyedEnabled = (context.applicationContext as? KeyedSyncHost)?.keyedSyncEnabled == true
    val pushCoordinator = SyncStoresHolder.getPushCoordinator(dir, graph, mutator, keyedEnabled)
    return SyncStores(
        publisher = graph,
        pushKeys = graph,
        endpointStore = graph.legacyEndpoints,
        credentialStore = graph.legacyCredential,
        identityStore = graph.legacyIdentity,
        identityMutator = mutator,
        journalVersionStore = journalVersionStore,
        // A new journal version can release imports held for an older one: ask for a run after
        // the current one, which a running sync can't swallow.
        journalVersionCoordinator = SyncStoresHolder.getJvCoordinator(journalVersionStore) {
            SyncScheduler.enqueueFollowUp(context.applicationContext, MAIN_STREAM)
        },
        relayAccessCoordinator = SyncStoresHolder.getRaCoordinator(mutator),
        journalMarkStore = journalMarkStore,
        journalIdentityCoordinator = SyncStoresHolder.getJiCoordinator(journalMarkStore, graph),
        journalConfirmationStore = journalConfirmationStore,
        pushRegistration = pushCoordinator,
        pairingMigrationOwner = SyncStoresHolder.getPairingMigrationOwner(graph, File(dir, "pairing_migration.json")),
        pairingRefusalStore = SyncStoresHolder.getPairingRefusalStore(dir),
        handshakeGuard = SyncStoresHolder.getHandshakeGuard(dir, graph, SyncStoresHolder.getPairingRefusalStore(dir)),
        journalBrowserOrigins = SyncStoresHolder.getJournalBrowserOrigins(dir),
        keyedEnabled = keyedEnabled,
        journalDeliveryStore = SyncStoresHolder.getJournalDeliveryStore(dir),
    )
}
