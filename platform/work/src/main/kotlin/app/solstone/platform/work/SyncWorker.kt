// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import app.solstone.core.identity.ClientCredential
import app.solstone.core.model.BundleFile
import app.solstone.core.observer.MobileImportClient
import app.solstone.core.observer.ResumableAbortOutcome
import app.solstone.core.observer.abortUpload
import app.solstone.core.observer.uploadStatus
import app.solstone.core.observer.ResumableStatusOutcome
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TransferActivityTracker
import app.solstone.core.pl.TransferTrackingPlHttpClient
import app.solstone.core.pl.ClientReportedDescription
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.pl.fetchJournalVersion
import kotlinx.coroutines.isActive
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.JournalAttempt
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.pl.clientAppVersion
import app.solstone.core.spool.parseManifest
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ConfirmedCopyFinisher
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.platform.pl.transport.conscrypt.RelayDialWaitingException
import app.solstone.platform.pl.transport.conscrypt.RelayWebSocketClosedException
import app.solstone.platform.pl.transport.conscrypt.defaultHttpsPoster
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedClient
import app.solstone.platform.pl.transport.conscrypt.openRelaySyncClient
import java.io.IOException
import java.io.InputStream
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

import app.solstone.core.push.PushRegistrationCoordinator

import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.QueueState
import app.solstone.platform.persistence.room.EventRow
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentDaoWithoutIntake
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.SyncStateRow

private const val TAG = "SyncWorker"
private const val LONG_SYNC_MS = 60_000L
// Outer WebSocket pings can still succeed while the inner journal stream makes no progress.
private const val RELAY_READ_IDLE_MS = 60_000L

fun scheduleOptionalJobsIfPairingCurrent(
    snapshotIdentity: PairedHome,
    mutator: IdentityMutator,
    journalVersionCoordinator: JournalVersionRefreshCoordinator,
    relayAccessCoordinator: RelayAccessRefreshCoordinator,
    pushRegistration: PushRegistrationCoordinator?,
    localDescriptionProvider: () -> ClientReportedDescription,
    openClient: () -> PlHttpClient,
    allowsOwnerMaterial: Boolean,
): Boolean {
    val currentPairing = mutator.currentPairingGeneration()
    val snapshotPairing = PairingGeneration(snapshotIdentity.instanceId, snapshotIdentity.clientCertFingerprint)
    if (currentPairing != snapshotPairing) {
        return false
    }
    journalVersionCoordinator.onUsableConnection(
        instanceId = snapshotIdentity.instanceId,
        caChainFingerprint = snapshotIdentity.caChainFingerprint,
        clientCertFingerprint = snapshotIdentity.clientCertFingerprint,
        localDescriptionProvider = localDescriptionProvider,
        pairingMatches = { mutator.currentPairingGeneration() == snapshotPairing },
        openClient = openClient,
    )
    relayAccessCoordinator.onUsableConnection(
        instanceId = snapshotIdentity.instanceId,
        caChainFingerprint = snapshotIdentity.caChainFingerprint,
        clientCertFingerprint = snapshotIdentity.clientCertFingerprint,
        openClient = openClient,
    )
    if (allowsOwnerMaterial) {
        pushRegistration?.onUsableConnection(
            generation = snapshotPairing,
            openClient = openClient,
            pairingNow = { mutator.currentPairingGeneration() },
        )
    }
    return true
}

@Volatile
internal var workerLog: (level: String, message: String, throwable: Throwable?) -> Unit = { level, message, throwable ->
    try {
        when (level) {
            "i" -> if (throwable != null) Log.i(TAG, message, throwable) else Log.i(TAG, message)
            "w" -> if (throwable != null) Log.w(TAG, message, throwable) else Log.w(TAG, message)
            "e" -> if (throwable != null) Log.e(TAG, message, throwable) else Log.e(TAG, message)
        }
    } catch (_: RuntimeException) {
        // Fallback for JVM unit tests where android.util.Log is not mocked
    }
}

data class SyncRunExecutionResult(
    val outcome: SyncOutcome,
    val heldUnconfirmed: Boolean,
    val gateBusy: Boolean = false,
    val importRetryScheduled: Boolean = false,
)

private data class SyncCallResult(
    val outcome: SyncOutcome,
    val importRetryScheduled: Boolean = false,
)

// Only a phone build with the full keyed UI and delivery graph can opt in.
interface KeyedSyncHost {
    val keyedSyncEnabled: Boolean
    fun resetKeyedSources(): Boolean
}

internal fun executeSyncRun(
    stores: SyncStores,
    context: Context? = null,
    db: SolstonePersistenceDatabase? = null,
    spoolDir: File? = null,
    openSealedFile: (File, SegmentRow, BundleFile) -> InputStream = ::openPayloadFor,
    deviceLabel: String = "android",
    drainStore: DrainStore? = null,
    openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    afterCredentialsFrozen: (() -> Unit)? = null,
    localDescriptionProvider: (() -> ClientReportedDescription)? = null,
    customImportStore: ImportCustodyStore? = null,
    now: () -> Long = System::currentTimeMillis,
    scheduleImportRetry: ((delayMs: Long, allowAppendIfRunning: Boolean) -> Boolean)? = null,
    setPhase: (String) -> Unit = {},
    importTimeBudgetMs: Long = WORKMANAGER_IMPORT_BUDGET_MS,
    scheduleFollowUp: (() -> Unit)? = null,
    cancelled: () -> Boolean = { false },
    glowHost: GlowWorkerHost? = context?.applicationContext as? GlowWorkerHost,
    acquireKeyed: ((() -> Boolean) -> KeyedJournal.Result)? =
        if ((context?.applicationContext as? KeyedSyncHost)?.keyedSyncEnabled == true) {
            { stop -> stores.keyedJournal().acquire(null, stop) }
        } else null,
): SyncRunExecutionResult {
    if (!SyncDrainGate.tryAcquire()) {
        workerLog("i", "identity boundary already in use; deferring", null)
        return SyncRunExecutionResult(SyncOutcome.RETRY, false, gateBusy = true)
    }
    var reservation: java.io.Closeable? = null
    try {
        setPhase("waiting for pairing state")
        // A WorkManager wakeup carries no destination. Freeze one route here.
        // Never consult legacy credentials on an unsuccessful keyed acquisition.
        val snapshot = if (acquireKeyed != null) stores.publisher.currentSnapshot() else null
        val admission = if (acquireKeyed != null && snapshot !is PairingGraphSnapshot.Committed) {
            if (snapshot !is PairingGraphSnapshot.Absent) return SyncRunExecutionResult(SyncOutcome.RETRY, false)
            when (val result = acquireKeyed(cancelled)) {
                is KeyedJournal.Admission -> result
                KeyedJournal.Empty -> return SyncRunExecutionResult(SyncOutcome.FAILURE, false)
                is KeyedJournal.Removed -> return SyncRunExecutionResult(SyncOutcome.FAILURE, false)
                KeyedJournal.Unavailable -> return SyncRunExecutionResult(SyncOutcome.RETRY, false)
            }
        } else null
        val (credentials, allowsOwnerMaterial) = if (admission != null) {
            null to true
        } else stores.publisher.withMutationBoundary {
            setPhase("reading pairing state")
            val creds = recoverSyncCredentials(stores.publisher)
            val allows = creds !is SyncCredentials.Ready || confirmedFor(
                JournalConfirmationPolicy.consults,
                stores.journalConfirmationStore,
                creds.identity.clientCertFingerprint,
            )
            creds to allows
        }
        afterCredentialsFrozen?.invoke()
        if (credentials is SyncCredentials.NeedsRepair) {
            workerLog("w", "sync credentials need repair: ${credentials.reason}", null)
            return SyncRunExecutionResult(SyncOutcome.FAILURE, false)
        }
        if (snapshot is PairingGraphSnapshot.Committed) {
            if (credentials !is SyncCredentials.Ready || credentials.pairingSnapshot != snapshot) {
                return SyncRunExecutionResult(SyncOutcome.RETRY, false)
            }
            try {
                reservation = stores.publisher.reserveLegacy(snapshot.pairing)
            } catch (_: IOException) {
                return SyncRunExecutionResult(SyncOutcome.RETRY, false)
            }
        }
        val callResult = sync(
            stores = stores,
            credentials = credentials as? SyncCredentials.Ready,
            admission = admission,
            glowHost = glowHost,
            cancelled = cancelled,
            allowsOwnerMaterial = allowsOwnerMaterial,
            context = context,
            persistenceDb = db,
            customSpoolDir = spoolDir,
            openSealedFile = openSealedFile,
            deviceLabel = deviceLabel,
            drainStore = drainStore,
            customOpenClient = openClient,
            localDescriptionProvider = localDescriptionProvider,
            customImportStore = customImportStore,
            now = now,
            scheduleImportRetry = scheduleImportRetry,
            setPhase = setPhase,
            importTimeBudgetMs = importTimeBudgetMs,
            scheduleFollowUp = scheduleFollowUp,
        )
        val held = callResult.outcome == SyncOutcome.SUCCESS && !allowsOwnerMaterial
        return SyncRunExecutionResult(
            outcome = callResult.outcome,
            heldUnconfirmed = held,
            importRetryScheduled = callResult.importRetryScheduled,
        )
    } finally {
        try {
            reservation?.close()
        } finally {
            SyncDrainGate.release()
        }
    }
}

internal fun completeSyncRun(
    openStores: () -> SyncStores,
    context: Context? = null,
    db: SolstonePersistenceDatabase? = null,
    spoolDir: File? = null,
    deviceLabel: String = "android",
    drainStore: DrainStore? = null,
    openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    afterCredentialsFrozen: (() -> Unit)? = null,
    localDescriptionProvider: (() -> ClientReportedDescription)? = null,
    customImportStore: ImportCustodyStore? = null,
    now: () -> Long = System::currentTimeMillis,
    scheduleImportRetry: ((delayMs: Long, allowAppendIfRunning: Boolean) -> Boolean)? = null,
    setPhase: (String) -> Unit = {},
    importTimeBudgetMs: Long = WORKMANAGER_IMPORT_BUDGET_MS,
    scheduleFollowUp: (() -> Unit)? = null,
): SyncOutcome =
    completeSyncRunDetailed(
        openStores = openStores,
        context = context,
        db = db,
        spoolDir = spoolDir,
        deviceLabel = deviceLabel,
        drainStore = drainStore,
        openClient = openClient,
        afterCredentialsFrozen = afterCredentialsFrozen,
        localDescriptionProvider = localDescriptionProvider,
        customImportStore = customImportStore,
        now = now,
        scheduleImportRetry = scheduleImportRetry,
        setPhase = setPhase,
        importTimeBudgetMs = importTimeBudgetMs,
        scheduleFollowUp = scheduleFollowUp,
    ).outcome

internal fun completeSyncRunDetailed(
    openStores: () -> SyncStores,
    context: Context? = null,
    db: SolstonePersistenceDatabase? = null,
    spoolDir: File? = null,
    openSealedFile: (File, SegmentRow, BundleFile) -> InputStream = ::openPayloadFor,
    deviceLabel: String = "android",
    drainStore: DrainStore? = null,
    openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    afterCredentialsFrozen: (() -> Unit)? = null,
    localDescriptionProvider: (() -> ClientReportedDescription)? = null,
    customImportStore: ImportCustodyStore? = null,
    now: () -> Long = System::currentTimeMillis,
    scheduleImportRetry: ((delayMs: Long, allowAppendIfRunning: Boolean) -> Boolean)? = null,
    setPhase: (String) -> Unit = {},
    importTimeBudgetMs: Long = WORKMANAGER_IMPORT_BUDGET_MS,
    scheduleFollowUp: (() -> Unit)? = null,
    cancelled: () -> Boolean = { false },
): SyncRunExecutionResult {
    var result = SyncRunExecutionResult(SyncOutcome.FAILURE, heldUnconfirmed = false)
    try {
        val stores = openStores()
        result = executeSyncRun(
            cancelled = cancelled,
            stores = stores,
            context = context,
            db = db,
            spoolDir = spoolDir,
            openSealedFile = openSealedFile,
            deviceLabel = deviceLabel,
            drainStore = drainStore,
            openClient = openClient,
            afterCredentialsFrozen = afterCredentialsFrozen,
            localDescriptionProvider = localDescriptionProvider,
            customImportStore = customImportStore,
            now = now,
            scheduleImportRetry = scheduleImportRetry,
            setPhase = setPhase,
            importTimeBudgetMs = importTimeBudgetMs,
            scheduleFollowUp = scheduleFollowUp,
        )
    } catch (e: Throwable) {
        workerLog("e", "sync threw before its own outcome", e)
        result = SyncRunExecutionResult(SyncOutcome.FAILURE, heldUnconfirmed = false)
    } finally {
        val diagLine = if (result.heldUnconfirmed) {
            "kind=sync outcome=success held=unconfirmed"
        } else {
            "kind=sync outcome=${result.outcome.name.lowercase()}"
        }
        runCatching { SyncWorker.syncDiag?.invoke(diagLine) }
    }
    return result
}

class SyncWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    private var testOpenStores: (() -> SyncStores)? = null
    private var testOpenClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null
    private var testDrainStore: DrainStore? = null
    private var testSpoolDir: File? = null
    private var testAfterCredentialsFrozen: (() -> Unit)? = null
    private var testLocalDescriptionProvider: (() -> ClientReportedDescription)? = null
    private var testDeviceLabel: String? = null
    private var testImportStore: ImportCustodyStore? = null
    private var testNow: (() -> Long)? = null

    internal constructor(
        context: Context,
        params: WorkerParameters,
        openStores: (() -> SyncStores)? = null,
        openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
        drainStore: DrainStore? = null,
        spoolDir: File? = null,
        afterCredentialsFrozen: (() -> Unit)? = null,
        localDescriptionProvider: (() -> ClientReportedDescription)? = null,
        deviceLabel: String? = null,
        importStore: ImportCustodyStore? = null,
        now: (() -> Long)? = null,
    ) : this(context, params) {
        this.testOpenStores = openStores
        this.testOpenClient = openClient
        this.testDrainStore = drainStore
        this.testSpoolDir = spoolDir
        this.testAfterCredentialsFrozen = afterCredentialsFrozen
        this.testLocalDescriptionProvider = localDescriptionProvider
        this.testDeviceLabel = deviceLabel
        this.testImportStore = importStore
        this.testNow = now
    }

    override suspend fun doWork(): Result = coroutineScope {
        val phase = AtomicReference("opening sync stores")
        val payloads = WorkerPayloads()
        val slowRun = launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try {
                delay(LONG_SYNC_MS)
                workerLog("w", "sync still running after ${LONG_SYNC_MS}ms: ${phase.get()}", null)
                kotlinx.coroutines.awaitCancellation()
            } finally {
                payloads.close()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                val streamType = inputData.getString(SyncScheduler.STREAM_TYPE_KEY) ?: MAIN_STREAM
                completeSyncRunDetailed(
                    cancelled = { !isActive || isStopped || SyncDrainGate.closed() },
                    openStores = testOpenStores ?: { syncStores(applicationContext) },
                    context = if (testOpenStores != null) null else applicationContext,
                    spoolDir = testSpoolDir,
                    openSealedFile = payloads::open,
                    deviceLabel = testDeviceLabel ?: deviceLabel(),
                    drainStore = testDrainStore,
                    openClient = testOpenClient,
                    afterCredentialsFrozen = testAfterCredentialsFrozen,
                    localDescriptionProvider = testLocalDescriptionProvider,
                    customImportStore = testImportStore,
                    now = testNow ?: System::currentTimeMillis,
                    scheduleImportRetry = { delayMs, allowAppendIfRunning ->
                        SyncScheduler.enqueueImportRetry(applicationContext, streamType, delayMs, allowAppendIfRunning)
                    },
                    setPhase = phase::set,
                ).toWorkResult()
            }
        } finally {
            slowRun.cancel()
        }
    }

    private fun SyncRunExecutionResult.toWorkResult(): Result =
        when (outcome) {
            SyncOutcome.SUCCESS -> Result.success()
            SyncOutcome.RETRY -> if (importRetryScheduled) Result.success() else Result.retry()
            SyncOutcome.FAILURE -> Result.failure()
        }

    private fun deviceLabel(): String =
        listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .ifBlank { "android" }

    companion object {
        /**
         * Where a sync outcome goes so the owner can see one.
         *
         * The app process installs this; this module owns no diagnostics sink of its own, and a
         * worker with no app process behind it simply writes nowhere. Same shape as the
         * foreground service's lifecycle hook, for the same reason.
         */
        @Volatile
        @JvmStatic
        var syncDiag: ((String) -> Unit)? = null
    }
}

internal interface CloseablePlHttpClient : PlHttpClient, java.io.Closeable

internal class CloseablePlHttpClientAdapter(private val delegate: PlHttpClient) : CloseablePlHttpClient, PlHttpClient by delegate {
    override fun close() {
        if (delegate is java.io.Closeable) {
            delegate.close()
        }
    }
}

internal fun toCloseableClient(client: PlHttpClient): CloseablePlHttpClient =
    if (client is CloseablePlHttpClient) client else CloseablePlHttpClientAdapter(client)

private fun sync(
    stores: SyncStores,
    credentials: SyncCredentials.Ready?,
    admission: KeyedJournal.Admission?,
    glowHost: GlowWorkerHost?,
    cancelled: () -> Boolean,
    allowsOwnerMaterial: Boolean,
    context: Context? = null,
    persistenceDb: SolstonePersistenceDatabase? = null,
    customSpoolDir: File? = null,
    openSealedFile: (File, SegmentRow, BundleFile) -> InputStream = ::openPayloadFor,
    deviceLabel: String = "android",
    drainStore: DrainStore? = null,
    customOpenClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    localDescriptionProvider: (() -> ClientReportedDescription)? = null,
    customImportStore: ImportCustodyStore? = null,
    now: () -> Long = System::currentTimeMillis,
    scheduleImportRetry: ((delayMs: Long, allowAppendIfRunning: Boolean) -> Boolean)? = null,
    setPhase: (String) -> Unit,
    importTimeBudgetMs: Long = WORKMANAGER_IMPORT_BUDGET_MS,
    scheduleFollowUp: (() -> Unit)? = null,
): SyncCallResult {
    require((admission == null) != (credentials == null))
    val attemptPairing = admission?.pairing ?: checkNotNull(credentials).let {
        PairingGeneration(it.identity.instanceId, it.identity.clientCertFingerprint)
    }
    val instanceId = attemptPairing.instanceId
    val ca = admission?.caFingerprint ?: checkNotNull(credentials).identity.caChainFingerprint
    // Do not coalesce a status read across two admissions of the same device.
    val statusKey = if (admission == null) attemptPairing.clientCertFingerprint else ""
    val current = if (admission == null) {
        { stores.identityMutator.currentPairingGeneration() == attemptPairing }
    } else {
        { !cancelled() && admission.current() }
    }
    val alive: (() -> Boolean)? = admission?.let { { !cancelled() && it.isAlive() } }
    val runStartedAtMs = now()
    setPhase("opening delivery stores")
    val spoolDir = customSpoolDir ?: (context?.let { File(it.filesDir, "spool") } ?: File("spool"))
    var shouldCloseDb = false
    var dbToClose: SolstonePersistenceDatabase? = null
    var capabilityDb: SolstonePersistenceDatabase? = null
    val (store, finisher) = if (drainStore != null) {
        val f = ConfirmedCopyFinisher(
            spoolRoot = spoolDir.toPath(),
            dao = object : SegmentDaoWithoutIntake() {
                override fun insertReceipt(receipt: app.solstone.platform.persistence.room.WatchBundleReceiptRow) = Unit
                override fun receiptByBundleId(bundleId: String): app.solstone.platform.persistence.room.WatchBundleReceiptRow? = null
                override fun insertSegment(segment: SegmentRow) = Unit
                override fun insertFiles(files: List<SegmentFileRow>) = Unit
                override fun insertEvents(events: List<EventRow>) = Unit
                override fun segmentsByState(state: QueueState): List<SegmentRow> = emptyList()
                override fun segmentsForDrain(stream: String): List<SegmentRow> =
                    segmentsForStream(drainStore.segmentsForDrain(), stream)
                override fun segmentsByDay(day: String): List<SegmentRow> = emptyList()
                override fun segmentById(id: String): SegmentRow? = drainStore.segmentRow(id)
                override fun duplicateBySha256(sha256: String): List<SegmentFileRow> = emptyList()
                override fun filesBySegmentId(segmentId: String): List<SegmentFileRow> = drainStore.filesBySegmentId(segmentId)
                override fun recordAttempt(id: String, attempts: Int, at: Long, homeInstanceId: String?): Int =
                    drainStore.recordAttempt(id, attempts, at, homeInstanceId)
                override fun recordUploaded(id: String): Int = drainStore.recordUploaded(id)
                override fun recordFailure(id: String, code: Int?, error: String?): Int = drainStore.recordFailure(id, code, error)
                override fun upsertSyncState(row: SyncStateRow) = drainStore.upsertSyncState(row)
                override fun syncState(): SyncStateRow? = drainStore.syncState()
                override fun pendingCount(stream: String, homeInstanceId: String?): Int = drainStore.pendingCount(stream, homeInstanceId)
                override fun pendingSourceIds(stream: String, homeInstanceId: String?): List<String> =
                    drainablePendingSourceIds(
                        drainStore.segmentsForDrain(),
                        stream,
                        homeInstanceId,
                    ) { id -> drainStore.filesBySegmentId(id) }
                override fun segmentState(id: String): QueueState? = drainStore.segmentRow(id)?.state
                override fun updateState(id: String, state: QueueState): Int {
                    val event = when (state) {
                        QueueState.EVICTED -> app.solstone.core.queue.QueueEvent.FINISH
                        QueueState.UPLOADING -> app.solstone.core.queue.QueueEvent.START_UPLOAD
                        QueueState.UPLOADED -> app.solstone.core.queue.QueueEvent.MARK_UPLOADED
                        QueueState.FAILED -> app.solstone.core.queue.QueueEvent.MARK_FAILED
                        QueueState.SEALED -> app.solstone.core.queue.QueueEvent.SEAL
                        QueueState.RECORDING -> error("illegal")
                    }
                    drainStore.advanceState(id, event)
                    return 1
                }
                override fun deleteFilesBySegmentId(segmentId: String): Int = 0
                override fun deleteFilesBySegmentIds(segmentIds: List<String>): Int = 0
            },
            log = { message -> workerLog("w", message, null) },
        )
        drainStore to f
    } else {
        val db = persistenceDb ?: (context?.let { openSolstonePersistenceDatabase(it) } ?: throw IllegalStateException("Database or Context required for sync"))
        capabilityDb = db
        if (persistenceDb == null) {
            shouldCloseDb = true
            dbToClose = db
        }
        val f = ConfirmedCopyFinisher(
            spoolRoot = spoolDir.toPath(),
            dao = db.segmentDao(),
            log = { message -> workerLog("w", message, null) },
        )
        RoomDrainStore(db.segmentDao()) to f
    }
    val custody = customImportStore
        ?: if (drainStore == null && context != null) {
            ImportCustodyStore(importStoreRoot(context).toPath(), (persistenceDb ?: dbToClose)!!.importDao())
        } else {
            null
        }
    val importStore = if (alive == null) custody else custody?.forDelivery(alive)
    val importRun = ImportRun()
    val poster = defaultHttpsPoster()
    val guard = if (admission == null) stores.handshakeGuard else null
    if (guard != null && guard.stopped(attemptPairing)) {
        // The journal stopped accepting this credential: nothing dials it again until a re-pair.
        workerLog("w", "credential stopped; not dialling until a new pairing", null)
        if (shouldCloseDb) dbToClose?.close()
        return SyncCallResult(SyncOutcome.FAILURE)
    }
    // One attempt across every leg of this run: each saved address, then the relay.
    val attempt = guard?.begin(attemptPairing) ?: JournalAttempt.untracked(attemptPairing)
    val dial = DirectSyncDial(attempt, DialDiagnostics.events)
    var importOnlyRetry = false
    try {
        fun <T> deliver(
            transport: T,
            openClient: (T) -> CloseablePlHttpClient,
            onUsableConnection: (PlHttpClient) -> Unit,
            onRefused: () -> Unit = {},
            onAuthorized: () -> Unit = {},
        ): SyncOutcome =
            syncWithTransport(
                transport = transport,
                openClient = openClient,
                onUsableConnection = onUsableConnection,
                onRefused = onRefused,
                onAuthorized = onAuthorized,
                attempt = attempt,
                store = store,
                finisher = finisher,
                openPayload = { segment, file -> openSealedFile(spoolDir, segment, file) },
                spoolDir = spoolDir,
                host = deviceLabel,
                now = now,
                log = { message, throwable -> workerLog("w", message, throwable) },
                allowsOwnerMaterial = allowsOwnerMaterial,
                pairingCurrent = current,
                receiptCurrent = { alive == null || alive() },
                statusKey = statusKey,
                homeInstanceId = instanceId,
                importStage = importStore?.let { importCustody ->
                    { connected, pairingNow ->
                        when (
                            reconcileReadyToReviewImports(
                                http = connected,
                                store = importCustody,
                                instanceId = instanceId,
                                pairingCurrent = pairingNow,
                                log = { message, throwable -> workerLog("w", message, throwable) },
                            )
                        ) {
                            ImportReconcileOutcome.AUTH_STOP -> ImportStageResult.AUTH_STOP
                            ImportReconcileOutcome.PAIRING_LEFT -> ImportStageResult.PAIRING_LEFT
                            ImportReconcileOutcome.CLEAN, ImportReconcileOutcome.TRANSIENT -> {
                                val record = stores.journalVersionStore.load()
                                deliverImports(
                                    http = connected,
                                    store = importCustody,
                                    run = importRun,
                                    instanceId = instanceId,
                                    journalVersion = record?.version.orEmpty(),
                                    gate = importVersionGate(record, instanceId, ca),
                                    pairingCurrent = pairingNow,
                                    now = now,
                                    log = { message, throwable -> workerLog("w", message, throwable) },
                                    diag = { line ->
                                        SyncWorker.syncDiag?.invoke(line)
                                        workerLog("w", line, null)
                                    },
                                    clientCertFingerprint = statusKey,
                                    onObservedThreshold = context?.let { ctx ->
                                        { threshold ->
                                            ResumableThresholdHintStore(importStoreRoot(ctx))
                                                .record(instanceId, threshold)
                                        }
                                    },
                                    shouldYield = {
                                        importTimeBudgetMs > 0L && (now() - runStartedAtMs) >= importTimeBudgetMs
                                    },
                                )
                            }
                        }
                    }
                },
                obsidianCurrent = { app.solstone.platform.obsidian.ObsidianRuntimes.current?.allowsDelivery() == true },
                prepareObsidian = { connected, pairingNow ->
                    val source = app.solstone.platform.obsidian.ObsidianRuntimes.current
                        ?: (context?.applicationContext as? app.solstone.platform.obsidian.ObsidianWorkerHost)?.obsidianSessionForWork()
                    source?.prepareDelivery(connected, pairingNow, statusKey) == true
                },
                prepareScreenshots = { connected, pairingNow ->
                    val source = app.solstone.platform.screenshots.ScreenshotsRuntimes.current
                        ?: (context?.applicationContext as? app.solstone.platform.screenshots.ScreenshotsWorkerHost)?.screenshotsSessionForWork()
                    source?.prepareDelivery(connected, pairingNow, statusKey) == true
                },
                screenshotsCurrent = { segmentId ->
                    app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.allowsDelivery(segmentId) == true
                },
                glowStage = { connected, pairingNow ->
                    glowHost?.deliverGlow(
                        connected, attemptPairing.clientCertFingerprint, pairingNow,
                    ) ?: app.solstone.core.observer.GlowResult.CLEAN
                },
                foldersStage = { connected, pairingNow ->
                    val source = app.solstone.platform.folders.FoldersRuntimes.current
                        ?: (context?.applicationContext as? app.solstone.platform.folders.FoldersWorkerHost)?.foldersSessionForWork()
                    source?.deliverStage(connected, pairingNow, attemptPairing.clientCertFingerprint, statusKey)
                        ?: app.solstone.platform.folders.FolderStageResult.CLEAN
                },
                onCalendarCapability = capabilityDb?.let { calendarDb ->
                    { notes ->
                        calendarDb.calendarDao().recordCapability(
                            app.solstone.platform.persistence.room.CalendarCapabilityRow(
                                instanceId = instanceId,
                                caFingerprint = ca,
                                calendarNotes = if (notes) 1 else 0,
                                observedAt = now(),
                            ),
                        )
                    }
                },
                onImportOnlyRetry = { importOnlyRetry = true },
            )

        fun legacy(credentials: SyncCredentials.Ready): SyncOutcome {
            val syncTransport: (SyncTransport) -> SyncOutcome = transportAttempt@{ selectedTransport ->
                importOnlyRetry = false
                setPhase(if (selectedTransport is SyncTransport.Relay) "syncing over relay" else "syncing directly")
                val access = stores.identityMutator.accessSnapshot() ?: return@transportAttempt SyncOutcome.RETRY
                val pairingMatches = access.pairing == attemptPairing
                val relayMatches = if (selectedTransport is SyncTransport.Relay) {
                    relaySnapshot(credentials.identity, selectedTransport, stores.identityMutator) == access
                } else {
                    true
                }
                val accessStillCurrent = transportAccessStillCurrent(selectedTransport, credentials.identity, access, stores.identityMutator)
                if (!pairingMatches || !relayMatches || !accessStillCurrent) {
                    return@transportAttempt if (allowsOwnerMaterial) SyncOutcome.RETRY else SyncOutcome.SUCCESS
                }
                var connectedRoute = selectedTransport
                deliver(
                    transport = selectedTransport,
                    onRefused = { stores.pairingRefusalStore?.markRefused(attemptPairing) },
                    onAuthorized = { stores.pairingRefusalStore?.markAuthorized(attemptPairing) },
                    openClient = {
                        dial.openWorkerClient(
                            selectedTransport, credentials, stores.identityMutator,
                            customOpenClient, cancelled,
                        ) { connectedRoute = it }
                    },
                    onUsableConnection = { connectedClient ->
                        val route = connectedRoute
                        credentials.pairingSnapshot?.let { expected ->
                            app.solstone.core.pl.refreshDirectEndpoints(
                                connectedClient, stores.publisher, expected,
                                (route as? SyncTransport.Direct)?.endpoint,
                                log = { workerLog("w", it, null) },
                            )
                        }
                        if (route is SyncTransport.Direct) {
                            setPhase("updating direct pairing address")
                            stores.publisher.withMutationBoundary {
                                val current = stores.publisher.currentSnapshot() as? app.solstone.core.identity.PairingGraphSnapshot.Committed
                                val expected = credentials.pairingSnapshot
                                if (current != null && expected != null && current.pairing == expected.pairing && current.revisions.pairingRevision == expected.revisions.pairingRevision && !current.directAssociated) {
                                    stores.publisher.associateDirectIfProven(current.pairing, route.endpoint) { true }
                                }
                            }
                            setPhase("syncing directly")
                        }
                        val currentTransport = currentOptionalTransport(route, credentials.identity, stores.identityMutator)
                        if (currentTransport == null) {
                            if (allowsOwnerMaterial) {
                                throw IOException("missing identity")
                            }
                            return@deliver
                        }
                        scheduleOptionalJobsIfPairingCurrent(
                            snapshotIdentity = credentials.identity,
                            mutator = stores.identityMutator,
                            journalVersionCoordinator = stores.journalVersionCoordinator,
                            relayAccessCoordinator = stores.relayAccessCoordinator,
                            pushRegistration = stores.pushRegistration,
                            localDescriptionProvider = localDescriptionProvider
                                ?: { context?.let { currentPhoneDeviceDescription(it) } ?: throw IllegalStateException("localDescriptionProvider or Context required for sync") },
                            openClient = {
                                app.solstone.core.pl.openAddressRefreshingClient(
                                    stores.publisher,
                                    PairingGeneration(credentials.identity.instanceId, credentials.identity.clientCertFingerprint),
                                    (currentTransport as? SyncTransport.Direct)?.endpoint,
                                ) {
                                    if (customOpenClient != null) customOpenClient(currentTransport, credentials.credential)
                                    else openSyncClient(currentTransport, credentials.credential)
                                }
                            },
                            allowsOwnerMaterial = allowsOwnerMaterial,
                        )
                    },
                )
            }

            var outcome = when (val transport = credentials.transport) {
                is SyncTransport.Direct -> syncTransport(transport)
                is SyncTransport.Relay -> {
                    setPhase("checking relay access")
                    val maintained = maintainRelayToken(
                        identity = credentials.identity,
                        transport = transport,
                        poster = poster,
                        mutator = stores.identityMutator,
                    )
                    when (maintained) {
                        is RelayTokenResult.Ready -> dialWithReactiveRefresh(
                            identity = credentials.identity,
                            transport = maintained.transport,
                            poster = poster,
                            mutator = stores.identityMutator,
                            dial = RelayDial { relayTransport -> syncTransport(relayTransport) },
                            log = { message, throwable -> workerLog("w", message, throwable) },
                        )
                        RelayTokenResult.ReconnectNeeded -> {
                            importOnlyRetry = false
                            SyncOutcome.FAILURE
                        }
                        RelayTokenResult.Obsolete -> {
                            importOnlyRetry = false
                            SyncOutcome.RETRY
                        }
                    }
                }
            }

            // Every direct leg ended without a verdict (unreachable, or a peer that is not the paired
            // journal): the relay is still tried in this run.
            if (!cancelled() && outcome == SyncOutcome.RETRY && credentials.transport is SyncTransport.Direct && dial.canFallBack(credentials, stores.identityMutator)) {
                val relayTransport = relayFallbackTransport(
                    identity = credentials.identity,
                    relayLiveEligible = stores.identityMutator.accessSnapshot()?.let { it.pairing == PairingGeneration(credentials.identity.instanceId, credentials.identity.clientCertFingerprint) && it.relayLiveEligible } ?: false,
                )
                if (relayTransport != null) {
                    setPhase("checking relay access")
                    val maintained = maintainRelayToken(
                        identity = credentials.identity,
                        transport = relayTransport,
                        poster = poster,
                        mutator = stores.identityMutator,
                    )
                    if (maintained is RelayTokenResult.Ready) {
                        outcome = dialWithReactiveRefresh(
                            identity = credentials.identity,
                            transport = maintained.transport,
                            poster = poster,
                            mutator = stores.identityMutator,
                            dial = RelayDial { t -> syncTransport(t) },
                            log = { message, throwable -> workerLog("w", message, throwable) },
                        )
                    }
                }
            }

            return outcome
        }

        val finalOutcome = try {
            val outcome = if (admission == null) {
                legacy(checkNotNull(credentials))
            } else {
                if (!current() || importStore?.prepareForJournal(instanceId) == false || !current()) {
                    return SyncCallResult(SyncOutcome.RETRY)
                }
                setPhase("syncing with journal")
                deliver(
                    transport = admission,
                    openClient = { toCloseableClient(TransferTrackingPlHttpClient(it.upload(cancelled), SyncTransferActivity.tracker)) },
                    onUsableConnection = { client ->
                        val version = fetchJournalVersion(client)
                        if (!current()) throw IOException("admission changed")
                        if (version != null) {
                            stores.journalVersionCoordinator.recordObservedVersion(instanceId, ca, version)
                        }
                        if (!current()) throw IOException("admission changed")
                        stores.journalVersionCoordinator.onUsableConnection(
                            instanceId = instanceId,
                            caChainFingerprint = ca,
                            clientCertFingerprint = attemptPairing.clientCertFingerprint,
                            localDescriptionProvider = localDescriptionProvider
                                ?: context?.let { ctx -> { currentPhoneDeviceDescription(ctx) } },
                            // Coordinator jobs outlive SyncWorker.doWork(); bind to admission and gate lifetime.
                            pairingMatches = { !SyncDrainGate.closed() && admission.isAlive() },
                            openClient = { admission.upload { SyncDrainGate.closed() } },
                        )
                        if (!current()) throw IOException("admission changed")
                        stores.pushRegistration?.onUsableConnection(
                            generation = attemptPairing,
                            openClient = {
                                if (SyncDrainGate.closed()) throw IOException("gate closed")
                                admission.upload { SyncDrainGate.closed() }
                            },
                        )
                    },
                )
            }
            // A screenshot just delivered moves the source page's `{d} of {N}` now, not at the next folder read.
            app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.observeDelivery()
            outcome
        } catch (e: RelayDialWaitingException) {
            importOnlyRetry = false
            attempt.legFailed(e)
            workerLog("i", "home offline, waiting; will retry", e)
            SyncOutcome.RETRY
        } catch (e: RelayWebSocketClosedException) {
            importOnlyRetry = false
            workerLog("w", "relay ws closed; retry", e)
            SyncOutcome.RETRY
        } catch (e: IOException) {
            importOnlyRetry = false
            workerLog("w", "sync io; retry", e)
            SyncOutcome.RETRY
        } catch (e: Exception) {
            importOnlyRetry = false
            workerLog("e", "sync failed", e)
            SyncOutcome.FAILURE
        }

        if (admission != null && !current()) return SyncCallResult(SyncOutcome.RETRY)
        var importRetryScheduled = false
        if (importStore != null) {
            runCatching {
                val nowMs = now()
                recordImportRetries(importStore, importRun, instanceId, nowMs)
                val record = stores.journalVersionStore.load()
                val journalVersion = record?.version.orEmpty()
                val gate = importVersionGate(record, instanceId, ca)
                // A clean import stage that left eligible items (the cap, a time-budget yield on a
                // chunked resumable upload, or one shared after the stage read the queue) asks for
                // a run after this one. A run that retried, was refused, or never reached the stage
                // leaves that to its own retry.
                if (importRun.stageClean &&
                    hasDeliverableImports(importStore, instanceId, journalVersion, nowMs)
                ) {
                    val followUp = scheduleFollowUp
                        ?: context?.let { ctx -> { SyncScheduler.enqueueFollowUp(ctx, MAIN_STREAM) } }
                    followUp?.invoke()
                }
                if (allowsOwnerMaterial && finalOutcome != SyncOutcome.FAILURE) {
                    val retryDelayMs = nextImportRetryDelayMs(
                        store = importStore,
                        instanceId = instanceId,
                        journalVersion = journalVersion,
                        gate = gate,
                        now = nowMs,
                    )
                    if (retryDelayMs != null) {
                        val scheduler = scheduleImportRetry
                            ?: context?.let { ctx ->
                                { delayMs: Long, allowAppend: Boolean ->
                                    SyncScheduler.enqueueImportRetry(ctx, MAIN_STREAM, delayMs, allowAppend)
                                }
                            }
                        val allowAppend = finalOutcome == SyncOutcome.SUCCESS || importOnlyRetry
                        val scheduled = scheduler?.invoke(retryDelayMs, allowAppend) == true
                        if (scheduled && importOnlyRetry) {
                            importRetryScheduled = true
                        }
                    }
                }
            }.onFailure { workerLog("w", "import run bookkeeping failed", it) }
        }
        return SyncCallResult(outcome = finalOutcome, importRetryScheduled = importRetryScheduled)
    } finally {
        attempt.finish()
        if (shouldCloseDb) {
            dbToClose?.close()
        }
    }
}

/** Where owner-shared imports are kept on the device. */
fun importStoreRoot(context: Context): File = File(context.filesDir, "import")

/**
 * Reconcile any `ready_to_review` imports against the currently paired journal even when `waiting == 0`
 * (triggered on journal sheet dismiss or app foreground). Enforces all preconditions: paired,
 * mark-confirmed, not pairing-refused, and matching `instanceId`. Resets cross-instance review items
 * back to `pending` first. Never dials if no candidates await review on this instance.
 */
fun reconcileReviewImportsForPairing(
    stores: SyncStores,
    importStore: ImportCustodyStore,
    openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    acquireKeyed: ((() -> Boolean) -> KeyedJournal.Result)? = null,
): Boolean {
    val isDefaultAcquire = acquireKeyed == null
    val keyedAcquire = acquireKeyed ?: stores.defaultAcquireKeyed()
    if (keyedAcquire != null && stores.publisher.currentSnapshot() is PairingGraphSnapshot.Absent) {
        return reconcileReviewImportsForKeyed(stores, importStore, keyedAcquire, isDefaultAcquire)
    }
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
    if (credentials !is SyncCredentials.Ready || !allowsOwnerMaterial) return false
    val attemptPairing = PairingGeneration(credentials.identity.instanceId, credentials.identity.clientCertFingerprint)
    if (stores.pairingRefusalStore?.refusedFor(attemptPairing) == true) return false
    val guard = stores.handshakeGuard
    if (guard != null && guard.stopped(attemptPairing)) return false

    val resetCount = importStore.resetReviewItemsForInstanceChange(credentials.identity.instanceId)
    val hasReviews = importStore.reviewCandidates(credentials.identity.instanceId).isNotEmpty()
    val hasRecent = importStore.recentReceiptCandidates(credentials.identity.instanceId).isNotEmpty()
    if (!hasReviews && !hasRecent) {
        return resetCount > 0
    }

    val pairingCurrent = { stores.identityMutator.currentPairingGeneration() == attemptPairing }
    val poster = defaultHttpsPoster()
    val attempt = guard?.begin(attemptPairing) ?: JournalAttempt.untracked(attemptPairing)
    val dial = DirectSyncDial(attempt, null)
    var changed = resetCount > 0
    try {
        val tryTransport: (SyncTransport) -> ImportReconcileOutcome = transportAttempt@{ selectedTransport ->
            val access = stores.identityMutator.accessSnapshot() ?: return@transportAttempt ImportReconcileOutcome.TRANSIENT
            if (access.pairing != attemptPairing) return@transportAttempt ImportReconcileOutcome.PAIRING_LEFT
            if (!transportAccessStillCurrent(selectedTransport, credentials.identity, access, stores.identityMutator)) {
                return@transportAttempt ImportReconcileOutcome.PAIRING_LEFT
            }
            try {
                dial.openWorkerClient(
                    selectedTransport, credentials, stores.identityMutator, openClient,
                ).use { client ->
                    val beforeReviews = importStore.reviewCandidates(credentials.identity.instanceId)
                    val reviewOutcome = reconcileReadyToReviewImports(
                        http = client,
                        store = importStore,
                        instanceId = credentials.identity.instanceId,
                        pairingCurrent = pairingCurrent,
                        log = { message, throwable -> workerLog("w", message, throwable) },
                    )
                    if (importStore.reviewCandidates(credentials.identity.instanceId) != beforeReviews) {
                        changed = true
                    }
                    if (reviewOutcome == ImportReconcileOutcome.AUTH_STOP) {
                        stores.pairingRefusalStore?.markRefused(attemptPairing)
                        return@use ImportReconcileOutcome.AUTH_STOP
                    }
                    if (reviewOutcome == ImportReconcileOutcome.PAIRING_LEFT) {
                        return@use ImportReconcileOutcome.PAIRING_LEFT
                    }
                    val recentResult = reconcileRecentReceipts(
                        http = client,
                        store = importStore,
                        instanceId = credentials.identity.instanceId,
                        pairingCurrent = pairingCurrent,
                        log = { message, throwable -> workerLog("w", message, throwable) },
                    )
                    if (recentResult.changed) {
                        changed = true
                    }
                    if (recentResult.outcome == ImportReconcileOutcome.AUTH_STOP) {
                        stores.pairingRefusalStore?.markRefused(attemptPairing)
                        return@use ImportReconcileOutcome.AUTH_STOP
                    }
                    if (recentResult.outcome == ImportReconcileOutcome.PAIRING_LEFT) {
                        return@use ImportReconcileOutcome.PAIRING_LEFT
                    }
                    if (reviewOutcome == ImportReconcileOutcome.TRANSIENT ||
                        recentResult.outcome == ImportReconcileOutcome.TRANSIENT
                    ) {
                        ImportReconcileOutcome.TRANSIENT
                    } else {
                        ImportReconcileOutcome.CLEAN
                    }
                }
            } catch (e: RelayDialWaitingException) {
                attempt.legFailed(e)
                ImportReconcileOutcome.TRANSIENT
            } catch (_: RelayWebSocketClosedException) {
                ImportReconcileOutcome.TRANSIENT
            } catch (_: IOException) {
                ImportReconcileOutcome.TRANSIENT
            }
        }

        var outcome = when (val transport = credentials.transport) {
            is SyncTransport.Direct -> tryTransport(transport)
            is SyncTransport.Relay -> {
                val maintained = maintainRelayToken(
                    identity = credentials.identity,
                    transport = transport,
                    poster = poster,
                    mutator = stores.identityMutator,
                )
                if (maintained is RelayTokenResult.Ready) {
                    tryTransport(maintained.transport)
                } else {
                    ImportReconcileOutcome.TRANSIENT
                }
            }
        }

        if (outcome == ImportReconcileOutcome.TRANSIENT && credentials.transport is SyncTransport.Direct && dial.canFallBack(credentials, stores.identityMutator)) {
            val relayTransport = relayFallbackTransport(
                identity = credentials.identity,
                relayLiveEligible = stores.identityMutator.accessSnapshot()?.let {
                    it.pairing == attemptPairing && it.relayLiveEligible
                } ?: false,
            )
            if (relayTransport != null) {
                val maintained = maintainRelayToken(
                    identity = credentials.identity,
                    transport = relayTransport,
                    poster = poster,
                    mutator = stores.identityMutator,
                )
                if (maintained is RelayTokenResult.Ready) {
                    outcome = tryTransport(maintained.transport)
                }
            }
        }
        return changed
    } finally {
        attempt.finish()
    }
}

/**
 * Issue a best-effort `DELETE /app/import/api/uploads/{uploadId}` against the paired journal when
 * cancelling a paused resumable import. Enforces pairing, confirmation, non-refusal, and matching
 * [expectedInstanceId] so another journal is never sent an old upload id.
 */
fun abortRemoteUploadForPairing(
    itemId: String,
    size: Long,
    stores: SyncStores,
    uploadId: String,
    expectedInstanceId: String,
    openClient: ((SyncTransport, ClientCredential) -> PlHttpClient)? = null,
    acquireKeyed: ((() -> Boolean) -> KeyedJournal.Result)? = null,
): Boolean {
    if (uploadId.isBlank() || expectedInstanceId.isBlank()) return false
    val keyedAcquire = acquireKeyed ?: stores.defaultAcquireKeyed()
    if (keyedAcquire != null && stores.publisher.currentSnapshot() is PairingGraphSnapshot.Absent) {
        return abortRemoteUploadForKeyed(itemId, size, uploadId, expectedInstanceId, keyedAcquire)
    }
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
    if (credentials !is SyncCredentials.Ready || !allowsOwnerMaterial) return false
    if (credentials.identity.instanceId != expectedInstanceId) return false
    val attemptPairing = PairingGeneration(credentials.identity.instanceId, credentials.identity.clientCertFingerprint)
    if (stores.pairingRefusalStore?.refusedFor(attemptPairing) == true) return false
    val guard = stores.handshakeGuard
    if (guard != null && guard.stopped(attemptPairing)) return false

    val poster = defaultHttpsPoster()
    val attempt = guard?.begin(attemptPairing) ?: JournalAttempt.untracked(attemptPairing)
    val dial = DirectSyncDial(attempt, null)
    try {
        val tryTransport: (SyncTransport) -> ResumableAbortOutcome = transportAttempt@{ selectedTransport ->
            val access = stores.identityMutator.accessSnapshot() ?: return@transportAttempt ResumableAbortOutcome.Retry("no-access")
            if (access.pairing != attemptPairing) return@transportAttempt ResumableAbortOutcome.Retry("pairing-changed")
            if (!transportAccessStillCurrent(selectedTransport, credentials.identity, access, stores.identityMutator)) {
                return@transportAttempt ResumableAbortOutcome.Retry("access-stale")
            }
            try {
                dial.openWorkerClient(
                    selectedTransport, credentials, stores.identityMutator, openClient,
                ).use { client ->
                    val wire = MobileImportClient(client)
                    val outcome = when (wire.uploadStatus(uploadId, itemId, size, 0)) {
                        is ResumableStatusOutcome.Open -> if (stores.identityMutator.currentPairingGeneration() == attemptPairing) {
                            wire.abortUpload(uploadId)
                        } else ResumableAbortOutcome.Retry("pairing-left")
                        ResumableStatusOutcome.UploadNotFound -> ResumableAbortOutcome.Deleted
                        ResumableStatusOutcome.AuthStop -> ResumableAbortOutcome.AuthStop
                        is ResumableStatusOutcome.Retry -> ResumableAbortOutcome.Retry("unverified-upload")
                    }
                    if (outcome == ResumableAbortOutcome.AuthStop) {
                        stores.pairingRefusalStore?.markRefused(attemptPairing)
                    }
                    outcome
                }
            } catch (e: RelayDialWaitingException) {
                attempt.legFailed(e)
                ResumableAbortOutcome.Retry("relay-waiting")
            } catch (_: RelayWebSocketClosedException) {
                ResumableAbortOutcome.Retry("relay-closed")
            } catch (_: IOException) {
                ResumableAbortOutcome.Retry("io")
            }
        }

        var outcome = when (val transport = credentials.transport) {
            is SyncTransport.Direct -> tryTransport(transport)
            is SyncTransport.Relay -> {
                val maintained = maintainRelayToken(
                    identity = credentials.identity,
                    transport = transport,
                    poster = poster,
                    mutator = stores.identityMutator,
                )
                if (maintained is RelayTokenResult.Ready) {
                    tryTransport(maintained.transport)
                } else {
                    ResumableAbortOutcome.Retry("relay-token")
                }
            }
        }

        if (outcome is ResumableAbortOutcome.Retry && credentials.transport is SyncTransport.Direct && dial.canFallBack(credentials, stores.identityMutator)) {
            val relayTransport = relayFallbackTransport(
                identity = credentials.identity,
                relayLiveEligible = stores.identityMutator.accessSnapshot()?.let {
                    it.pairing == attemptPairing && it.relayLiveEligible
                } ?: false,
            )
            if (relayTransport != null) {
                val maintained = maintainRelayToken(
                    identity = credentials.identity,
                    transport = relayTransport,
                    poster = poster,
                    mutator = stores.identityMutator,
                )
                if (maintained is RelayTokenResult.Ready) {
                    outcome = tryTransport(maintained.transport)
                }
            }
        }
        return outcome == ResumableAbortOutcome.Deleted
    } finally {
        attempt.finish()
    }
}

private fun reconcileReviewImportsForKeyed(
    stores: SyncStores,
    importStore: ImportCustodyStore,
    acquireKeyed: (() -> Boolean) -> KeyedJournal.Result,
    isDefaultAcquire: Boolean,
): Boolean {
    if (SyncDrainGate.closed()) return false
    var changed = false
    var prePairing: PairingGeneration? = null
    if (isDefaultAcquire) {
        val keyed = stores.activeKeyedJournal() ?: return false
        prePairing = when (val live = keyed.observed.value) {
            is KeyedJournal.Admission -> if (live.isAlive()) live.pairing else return false
            KeyedJournal.Empty -> keyed.confirmedPairing()?.pairing ?: return false
            KeyedJournal.Unavailable, is KeyedJournal.Removed -> return false
        }
        val resetCount = importStore.resetReviewItemsForInstanceChange(prePairing.instanceId)
        changed = resetCount > 0
        val hasReviews = importStore.reviewCandidates(prePairing.instanceId).isNotEmpty()
        val hasRecent = importStore.recentReceiptCandidates(prePairing.instanceId).isNotEmpty()
        if (!hasReviews && !hasRecent) return changed
    }
    val admission = acquireKeyed { SyncDrainGate.closed() } as? KeyedJournal.Admission ?: return changed
    val alive = { !SyncDrainGate.closed() && admission.isAlive() }
    if (!alive()) return changed
    val instanceId = admission.pairing.instanceId
    if (prePairing == null || prePairing != admission.pairing) {
        val resetCount = importStore.resetReviewItemsForInstanceChange(instanceId)
        if (resetCount > 0) changed = true
        val hasReviews = importStore.reviewCandidates(instanceId).isNotEmpty()
        val hasRecent = importStore.recentReceiptCandidates(instanceId).isNotEmpty()
        if (!hasReviews && !hasRecent) return changed
    }
    val deliveryStore = importStore.forDelivery(alive)
    try {
        admission.upload { SyncDrainGate.closed() }.use { client ->
            val beforeReviews = deliveryStore.reviewCandidates(instanceId)
            val reviewOutcome = reconcileReadyToReviewImports(
                http = client,
                store = deliveryStore,
                instanceId = instanceId,
                pairingCurrent = alive,
                log = { message, throwable -> workerLog("w", message, throwable) },
            )
            if (deliveryStore.reviewCandidates(instanceId) != beforeReviews) changed = true
            if (reviewOutcome == ImportReconcileOutcome.AUTH_STOP) {
                admission.result()
                return changed
            }
            if (reviewOutcome == ImportReconcileOutcome.PAIRING_LEFT) return changed
            val recentResult = reconcileRecentReceipts(
                http = client,
                store = deliveryStore,
                instanceId = instanceId,
                pairingCurrent = alive,
                log = { message, throwable -> workerLog("w", message, throwable) },
            )
            if (recentResult.changed) changed = true
            if (recentResult.outcome == ImportReconcileOutcome.AUTH_STOP) admission.result()
        }
    } catch (_: IOException) {
        // Transient carrier drop; review reconciliation retries on next resume/sync.
    }
    return changed
}

private fun abortRemoteUploadForKeyed(
    itemId: String,
    size: Long,
    uploadId: String,
    expectedInstanceId: String,
    acquireKeyed: (() -> Boolean) -> KeyedJournal.Result,
): Boolean {
    if (SyncDrainGate.closed()) return false
    val admission = acquireKeyed { SyncDrainGate.closed() } as? KeyedJournal.Admission ?: return false
    if (admission.pairing.instanceId != expectedInstanceId || !admission.isAlive()) return false
    return try {
        admission.upload { SyncDrainGate.closed() }.use { client ->
            val wire = MobileImportClient(client)
            when (wire.uploadStatus(uploadId, itemId, size, 0)) {
                is ResumableStatusOutcome.Open ->
                    !SyncDrainGate.closed() && admission.isAlive() &&
                        wire.abortUpload(uploadId) == ResumableAbortOutcome.Deleted
                ResumableStatusOutcome.UploadNotFound -> true
                ResumableStatusOutcome.AuthStop -> {
                    admission.result()
                    false
                }
                is ResumableStatusOutcome.Retry -> false
            }
        }
    } catch (_: IOException) {
        false
    }
}

/** Process-wide monotonic transfer-activity tracker shared by all sync/upload transports. */
object SyncTransferActivity {
    val tracker: TransferActivityTracker = TransferActivityTracker(
        clockMs = ::monotonicElapsedMs,
    )

    private fun monotonicElapsedMs(): Long = try {
        SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
        System.nanoTime() / 1_000_000L
    }
}

internal fun openSyncClient(
    transport: SyncTransport,
    credential: ClientCredential,
    verdictListener: JournalVerdictListener? = null,
): TransferTrackingPlHttpClient {
    val client = when (transport) {
        is SyncTransport.Direct -> openAuthenticatedClient(transport.endpoint, credential, verdictListener = verdictListener)
        is SyncTransport.Relay -> openRelaySyncClient(
            transport.relayOrigin,
            transport.instanceId,
            transport.deviceToken,
            credential,
            verdictListener = verdictListener,
            readIdleTimeoutMillis = RELAY_READ_IDLE_MS,
        )
    }
    return TransferTrackingPlHttpClient(client, SyncTransferActivity.tracker)
}


// Resamples device descriptions from platform facts at trigger time.
// Note: Android provides no system hostname/device-name broadcast listener; no polling is used.
fun currentPhoneDeviceDescription(context: Context): ClientReportedDescription {
    val manufacturer = Build.MANUFACTURER.orEmpty().trim()
    val model = Build.MODEL.orEmpty().trim()
    val name = when {
        model.isEmpty() -> manufacturer
        manufacturer.isEmpty() -> model
        model.startsWith(manufacturer, ignoreCase = true) -> model
        else -> "$manufacturer $model"
    }.trim().ifBlank { null }

    val appVersion = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        clientAppVersion(info.versionName, versionCode)
    }.getOrNull()

    return ClientReportedDescription(
        name = name,
        platform = "android",
        deviceType = "phone",
        appId = context.packageName,
        appVersion = appVersion,
    )
}

/** A stopped worker releases its current file even while the mux is waiting for send credit. */
internal class WorkerPayloads : java.io.Closeable {
    private var stopped = false
    private var current: InputStream? = null

    @Synchronized
    fun open(root: File, segment: SegmentRow, file: BundleFile): InputStream {
        if (stopped) throw IOException("sync stopped")
        return openPayloadFor(root, segment, file).also { current = it }
    }

    @Synchronized
    override fun close() {
        stopped = true
        current?.close()
        current = null
    }
}

internal fun openPayloadFor(spoolDir: File, segment: SegmentRow, file: BundleFile): InputStream {
    val segmentDir = File(File(File(spoolDir, segment.day), segment.stream), segment.dirSegment)
    val payload = File(segmentDir, file.name)
    require(payload.canonicalFile.parentFile == segmentDir.canonicalFile) {
        "payload name must not contain path separators: ${file.name}"
    }
    return payload.inputStream()
}

internal data class StoredSegmentZone(
    val zoneId: String,
    val utcOffsetSeconds: Int,
    val screenshotCapturedAt: String? = null,
    val screenshotTakenFrom: String? = null,
)

internal fun readStoredZoneFor(spoolDir: File, segment: SegmentRow): StoredSegmentZone? {
    val segmentDir = File(File(File(spoolDir, segment.day), segment.stream), segment.dirSegment)
    val manifest = File(segmentDir, "manifest")
    return try {
        val parsed = parseManifest(manifest.readText())
        StoredSegmentZone(
            parsed.zoneId,
            parsed.utcOffsetSeconds,
            parsed.manifest.screenshotCapturedAt,
            parsed.manifest.screenshotTakenFrom,
        )
    } catch (_: Exception) {
        null
    }
}

