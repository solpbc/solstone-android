// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.util.Log
import androidx.work.WorkerParameters
import app.solstone.core.folders.ActivityVerb
import app.solstone.core.folders.BeginSetupResult
import app.solstone.core.folders.CalledAway
import app.solstone.core.folders.CollectionWantedItem
import app.solstone.core.folders.ConfirmResult
import app.solstone.core.folders.DEFAULT_CHANGES_CHUNK_ITEMS
import app.solstone.core.folders.DEFAULT_PHOTO_SETTLE_MS
import app.solstone.core.folders.DeliveryOutcome
import app.solstone.core.folders.EstimateFetchResult
import app.solstone.core.folders.EstimateItem
import app.solstone.core.folders.FacetOption
import app.solstone.core.folders.FacetsAvailability
import app.solstone.core.folders.FacetsFetchResult
import app.solstone.core.folders.FileExistence
import app.solstone.core.folders.FileKind
import app.solstone.core.folders.FolderAttention
import app.solstone.core.folders.FolderClock
import app.solstone.core.folders.FolderEngine
import app.solstone.core.folders.FolderIdentity
import app.solstone.core.folders.FolderInterpretation
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderPhotoConfigureRequest
import app.solstone.core.folders.FolderRecord
import app.solstone.core.folders.FolderScreenshotCache
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.FolderSummary
import app.solstone.core.folders.FolderUploadReply
import app.solstone.core.folders.FolderWaitingSnapshot
import app.solstone.core.folders.PhotoActorStep
import app.solstone.core.folders.PhotoAuthStatus
import app.solstone.core.folders.PhotoConfigurePlan
import app.solstone.core.folders.PhotoEdge
import app.solstone.core.folders.PhotoFullScanPlan
import app.solstone.core.folders.PhotoFullScanPlanOutcome
import app.solstone.core.folders.PhotoIoCounters
import app.solstone.core.folders.PhotoIoSnapshot
import app.solstone.core.folders.PhotoMetadataProbeResult
import app.solstone.core.folders.PhotoRouteOutcome
import app.solstone.core.folders.PhotoUploadOutcome
import app.solstone.core.folders.PreviewSummary
import app.solstone.core.folders.RangeSpec
import app.solstone.core.folders.SegmentDelivery
import app.solstone.core.folders.StagedPartPayload
import app.solstone.core.folders.SupportedFetchResult
import app.solstone.core.folders.SystemFolderClock
import app.solstone.core.folders.WantedNonCopyStatus
import app.solstone.core.folders.WantedPreparationOutcome
import app.solstone.core.folders.extensionLower
import app.solstone.core.folders.isExternalStorageTreeUri
import app.solstone.core.folders.fetchFolderCapabilities
import app.solstone.core.folders.fetchFolderEstimate
import app.solstone.core.folders.fetchFolderFacets
import app.solstone.core.folders.fetchFolderSupported
import app.solstone.core.folders.mediaTypeForPartName
import app.solstone.core.folders.photoConfigure
import app.solstone.core.folders.photoNonCopy
import app.solstone.core.folders.photoScanBatch
import app.solstone.core.folders.photoScanChanges
import app.solstone.core.folders.photoScanFinish
import app.solstone.core.folders.photoScanStart
import app.solstone.core.folders.photoStatus
import app.solstone.core.folders.photoStatusProbe
import app.solstone.core.folders.photoWanted
import app.solstone.core.folders.prepareFolderUpload
import app.solstone.core.folders.resolvePhotoAuthStatus
import app.solstone.core.folders.sha256Hex
import app.solstone.core.folders.uploadCollectionPhoto
import app.solstone.core.folders.uploadPreparedFolderSegment
import app.solstone.core.pl.PlHttpClient
import app.solstone.platform.foldersync.FolderCheckWorker
import app.solstone.platform.foldersync.FolderChecks
import app.solstone.platform.foldersync.FolderRuntime
import app.solstone.platform.foldersync.SafFolder
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private const val TAG = "FoldersSession"
const val FOLDERS_WORK_NAME = "solstone-folders-check"
private const val FOREGROUND_CHECK_INTERVAL_MS = 30_000L
private const val MIN_FOREGROUND_CHECK_DELAY_MS = 1_000L
private const val MAX_SEGMENTS_PER_SYNC = 24
private const val MAX_PHOTO_UPLOADS_PER_SYNC = 20
private const val PHOTO_PROBE_CHUNK_SIZE = 64

object FoldersRuntimes : FolderRuntime<FoldersSession>()

fun folderLedgerFile(context: Context) = File(context.filesDir, "folders/ledger.json")

interface FoldersWorkerHost {
    fun foldersSessionForWork(): FoldersSession?
}

class FoldersCheckWorker(context: Context, params: WorkerParameters) : FolderCheckWorker(context, params) {
    override fun runCheck(stopped: () -> Boolean): Boolean =
        (FoldersRuntimes.current ?: (applicationContext as? FoldersWorkerHost)?.foldersSessionForWork())
            ?.runCheckBlocking(stopped) == true
}

enum class FolderStageResult {
    CLEAN,
    RETRY,
    AUTH_STOP,
    PAIRING_LEFT,
}

sealed class FolderPickerNotice {
    data object None : FolderPickerNotice()
    data class AlreadyAdded(val folderId: String, val folderName: String) : FolderPickerNotice()
    data class ProviderRefused(val folderName: String?) : FolderPickerNotice()
}

data class FoldersRegistryStatus(
    val anyConfigured: Boolean = false,
    val anyActiveOrPaused: Boolean = false,
    val anyOn: Boolean = false,
    val allPaused: Boolean = false,
    val anyNeedsAttention: Boolean = false,
    val allAccessOk: Boolean = true,
)

data class FoldersUi(
    val folders: List<FolderSummary> = emptyList(),
    val facets: List<FacetOption> = emptyList(),
    val facetsState: FacetsAvailability = FacetsAvailability.LOADING,
    val capability: Boolean? = null,
    val folderPhotosCapability: Boolean? = null,
    val pickerNotice: FolderPickerNotice = FolderPickerNotice.None,
    val checking: Boolean = false,
    val pendingCount: Int = 0,
    val newlyAddedFolderId: String? = null,
    val lastBackgroundCheckMs: Long? = null,
    /** The owner made a choice that isn't saved yet; the app keeps retrying. */
    val isChoiceUnsaved: Boolean = false,
    /** Adding a folder failed while the saved folder list could not be used; the owner must add it again. */
    val isAddRefused: Boolean = false,
)

/**
 * Owns watched-folder state, SAF scanning (via `:platform:folder-sync`'s [SafFolder] and
 * [FolderChecks]), background `WorkManager` periodic checks, interactive journal discovery
 * (`/facets`, `/supported`, `/estimate`), shared folder-photo metadata probing and selection sync,
 * and Protocol v3 delivery inside `SyncWithTransport`.
 */
class FoldersSession(
    private val context: Context,
    private val wishOn: () -> Boolean,
    private val setEnabled: (Boolean) -> Boolean,
    private val clearWish: () -> Unit = {},
    private val ownerStopped: () -> Boolean,
    private val switchesUnreadable: () -> Boolean = { false },
    private val onQueued: () -> Unit,
    private val onChanged: () -> Unit,
    private val openLiveClient: (() -> PlHttpClient?)? = null,
    private val obsidianIdentity: () -> FolderIdentity? = { null },
    private val screenshotsIdentity: () -> FolderIdentity? = { null },
    private val mayReleaseTree: (String) -> Boolean = { false },
    private val clock: FolderClock = SystemFolderClock,
    ledgerFile: File = folderLedgerFile(context),
    safFolder: SafFolder = SafFolder(context.contentResolver),
    screenshotCacheFile: File = File(ledgerFile.parentFile ?: context.filesDir, "screenshot-cache.tsv"),
    photoSettleMs: Long = DEFAULT_PHOTO_SETTLE_MS,
    photoChangesChunkLimit: Int = DEFAULT_CHANGES_CHUNK_ITEMS,
    private val photoCounters: PhotoIoCounters = PhotoIoCounters(),
    photoEdgeOverride: PhotoEdge? = null,
    private val hasMediaLocationAccess: () -> Boolean = { hasAndroidMediaLocationAccess(context) },
    requiresMediaStoreOriginalRoute: Boolean = usesMediaStoreOriginalRoute(Build.VERSION.SDK_INT),
    openMediaStoreOriginalDescriptor: ((Uri, String, CancellationSignal?) -> MediaStoreOpenResult)? =
        if (requiresMediaStoreOriginalRoute && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            { treeUri, docId, signal ->
                openAndroidMediaStoreOriginalDescriptor(context, treeUri, docId, signal)
            }
        } else {
            null
        },
) {
    private val saf = safFolder
    private val activeSignal = AtomicReference<CancellationSignal?>(null)
    private val screenshotCache = FolderScreenshotCache(screenshotCacheFile)
    private val fs = AndroidFolderFileSystem(
        saf = saf,
        screenshotCache = screenshotCache,
        hasMediaLocationAccess = hasMediaLocationAccess,
        requiresMediaStoreOriginalRoute = requiresMediaStoreOriginalRoute,
        openMediaStoreOriginalDescriptor = openMediaStoreOriginalDescriptor,
    ) { activeSignal.get() }
    private val photoEdge: PhotoEdge = photoEdgeOverride
        ?: AndroidPhotoEdge(
            saf = saf,
            cacheDir = context.cacheDir,
            counters = photoCounters,
            safOriginalBytesProvenProvider = hasMediaLocationAccess,
            requiresMediaStoreOriginalRoute = requiresMediaStoreOriginalRoute,
            openMediaStoreOriginalDescriptor = openMediaStoreOriginalDescriptor,
        )
    private val engine = FolderEngine(
        ledgerFile,
        fs,
        clock,
        photoSettleMs = photoSettleMs,
        photoChangesChunkLimit = photoChangesChunkLimit,
    )
    private val networkExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "solstone-folders-net").apply { isDaemon = true }
    }
    private val photoProbeExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "solstone-folders-photo-probe").apply { isDaemon = true }
    }
    private val photoProbeInFlight = AtomicBoolean(false)
    private val photoProbeLock = Any()
    private val workerCheckRunning = AtomicBoolean(false)

    @Volatile var ui: FoldersUi = FoldersUi()
        private set
    @Volatile private var waitingSnapshot: FolderWaitingSnapshot = FolderWaitingSnapshot()

    @Volatile private var listener: (() -> Unit)? = null
    @Volatile private var capability: Boolean? = null
    @Volatile private var folderPhotosCapability: Boolean? = null
    @Volatile private var capabilityFingerprint: String? = null
    @Volatile private var facets: List<FacetOption> = emptyList()
    @Volatile private var facetsState: FacetsAvailability = FacetsAvailability.LOADING
    @Volatile private var pickerNotice: FolderPickerNotice = FolderPickerNotice.None
    @Volatile private var checking: Boolean = false
    @Volatile private var newlyAddedFolderId: String? = null
    @Volatile private var lastBackgroundCheckMs: Long? = null
    @Volatile private var supportedRefreshAtMs = 0L
    @Volatile private var supportedLoadedForPairing: String? = null

    /** Trees whose access goes once the removal of their folder is saved. Until then a restart needs it. */
    private val removedTrees = LinkedHashSet<String>()

    /** The last folder chosen couldn't be added to the saved list. */
    private var isAddRefused = false
    private var owedLook = false

    private val checks = FolderChecks(
        context = context,
        workName = FOLDERS_WORK_NAME,
        worker = FoldersCheckWorker::class.java,
        threadName = "solstone-folders",
        check = { signal -> runCheck(signal, fromBackground = false) },
        onFailure = { error -> Log.w(TAG, "folder check failed", error) },
        backgroundWanted = ::wantsLooks,
        foregroundDelayMs = {
            if (wantsLooks()) {
                val settle = engine.nextPhotoSettleDelayMs()
                if (settle != null) {
                    minOf(FOREGROUND_CHECK_INTERVAL_MS, settle).coerceAtLeast(MIN_FOREGROUND_CHECK_DELAY_MS)
                } else {
                    FOREGROUND_CHECK_INTERVAL_MS
                }
            } else {
                null
            }
        },
        workerTimeoutMs = 90_000L,
    )

    init {
        engine.calledAway = { CalledAway(choice = checks.hasWaitingChoice, stopping = checks.mustMakeWay) }
    }

    fun photoIoSnapshot(): PhotoIoSnapshot = photoCounters.snapshot()

    fun setListener(next: () -> Unit) {
        listener = next
    }

    fun onProcessStart() {
        FoldersRuntimes.register(this)
        checks.submit {
            publishLocked()
            checks.scheduleBackground()
        }
    }

    fun onForeground(inForeground: Boolean) {
        checks.onForeground(inForeground)
        if (inForeground) {
            refreshFacetsAsync()
        } else {
            checks.submit {
                if (engine.owesLook) {
                    engine.settleWhatIsOwed()
                    publishLocked()
                }
            }
        }
    }

    fun onOwnerStopRequested() {
        checks.submit { publishLocked() }
    }

    fun onPauseChanged() {
        checks.submit {
            publishLocked()
            if (!switchesUnreadable() && !ownerStopped() && hasPendingWorkToQueueLocked()) {
                onQueued()
            }
        }
    }

    /** Reconciles scheduling and delivery queues after `source-wishes` recovers from unreadable. */
    fun onSwitchesReadable() {
        checks.submit {
            publishLocked()
            checks.reschedule()
            if (!switchesUnreadable() && !ownerStopped() && hasPendingWorkToQueueLocked()) {
                onQueued()
            }
        }
    }

    /** Turns off every active or paused folder synchronously inside the actor on owner reset. */
    fun turnOffAllForReset() {
        checks.cancelCheck()
        checks.blocking(10) {
            var changed = false
            for (record in engine.folderRecords()) {
                if (record.mode == FolderMode.ON || record.mode == FolderMode.PAUSED) {
                    if (engine.turnOffFolder(record.id)) changed = true
                }
            }
            if (changed) {
                syncRegistryWishLocked()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
            }
            publishLocked()
            checks.reschedule()
        }
    }

    fun close() {
        FoldersRuntimes.unregister(this)
        listener = null
        activeSignal.get()?.cancel()
        checks.close()
        networkExecutor.shutdownNow()
        photoProbeExecutor.shutdownNow()
    }

    fun runCheckBlocking(stopped: () -> Boolean): Boolean {
        if (switchesUnreadable()) return true
        workerCheckRunning.set(true)
        val ok = try {
            checks.runFromWorker(stopped)
        } finally {
            workerCheckRunning.set(false)
        }
        if (ok) {
            if (!stopped()) {
                val probeSignal = CancellationSignal()
                drainPendingPhotoProbesBlocking(
                    signal = probeSignal,
                    pairingCurrent = {
                        val stop = stopped()
                        if (stop) probeSignal.cancel()
                        !stop
                    },
                    queueWhenDone = true,
                )
            }
            lastBackgroundCheckMs = clock.nowMs()
            checks.submit { publishLocked() }
        }
        return ok
    }

    fun checkNow(folderId: String? = null) {
        checks.submit {
            if (switchesUnreadable()) {
                publishLocked()
                return@submit
            }
            checking = true
            publishLocked()
            try {
                activeSignal.set(CancellationSignal())
                engine.scanAll(onlyFolderId = folderId, manual = true)
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
            } finally {
                activeSignal.set(null)
                checking = false
                publishLocked()
            }
            schedulePendingPhotoProbesAsync()
        }
    }

    /**
     * Re-scans active local photo folders once after media-location access becomes granted so
     * previously unverified items pick up photo locations without touching already-verified items.
     */
    fun onMediaLocationAccessChanged() {
        checks.submit {
            if (switchesUnreadable()) return@submit
            if (!hasMediaLocationAccess()) return@submit
            if (!engine.hasActiveLocalPhotosNeedingMediaLocationRefresh()) return@submit
            try {
                activeSignal.set(CancellationSignal())
                engine.scanAll()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
            } finally {
                activeSignal.set(null)
                publishLocked()
            }
            if (!workerCheckRunning.get()) {
                schedulePendingPhotoProbesAsync()
            }
        }
    }

    fun clearPickerNotice() {
        checks.submit {
            if (pickerNotice != FolderPickerNotice.None) {
                pickerNotice = FolderPickerNotice.None
                publishLocked()
            }
        }
    }

    fun consumeNewlyAddedFolderId() {
        checks.submit {
            if (newlyAddedFolderId != null) {
                newlyAddedFolderId = null
                publishLocked()
            }
        }
    }

    fun addFolder(treeUri: Uri) {
        checks.submitChoice(treeUri) {
            pickerNotice = FolderPickerNotice.None
            isAddRefused = false
            val persisted = runCatching { saf.persist(treeUri); true }.getOrDefault(false)
            if (!persisted && !saf.hasReadGrant(treeUri)) {
                pickerNotice = FolderPickerNotice.ProviderRefused(null)
                publishLocked()
                return@submitChoice
            }
            val descriptor = fs.describeTree(treeUri)
            if (descriptor == null) {
                pickerNotice = FolderPickerNotice.ProviderRefused(null)
                publishLocked()
                return@submitChoice
            }
            beginSetupLocked(treeUri, descriptor)
        }
    }

    private fun beginSetupLocked(treeUri: Uri, descriptor: TreeDescriptor) {
        // Lightweight 1-level readability check so large camera trees are not walked twice before preview.
        val rootDoc = runCatching { saf.root(treeUri, activeSignal.get()) }.getOrNull()
        val readable = rootDoc != null && runCatching {
            saf.children(treeUri, rootDoc.file.documentId, activeSignal.get())
            true
        }.getOrDefault(false)
        if (!readable) {
            pickerNotice = FolderPickerNotice.ProviderRefused(descriptor.displayName)
            publishLocked()
            return
        }
        when (
            val res = engine.beginSetup(
                treeUri = descriptor.treeUri,
                displayName = descriptor.displayName,
                label = descriptor.label,
                canonicalPath = descriptor.canonicalPath,
                obsidian = obsidianIdentity(),
                screenshots = screenshotsIdentity(),
            )
        ) {
            is BeginSetupResult.AlreadyAdded -> {
                pickerNotice = FolderPickerNotice.AlreadyAdded(res.existingId, res.existingName)
                publishLocked()
            }
            BeginSetupResult.NotSaved -> {
                isAddRefused = true
                publishLocked()
            }
            is BeginSetupResult.Started -> {
                newlyAddedFolderId = res.folderId
                val pair = previewLocked(res.folderId, FolderSpan.LAST_30_DAYS)
                publishLocked()
                checks.scheduleBackground()
                refreshFacetsAsync()
                if (pair != null) {
                    requestJournalEstimateAsync(res.folderId, FolderSpan.LAST_30_DAYS, FolderMode.SETTING_UP)
                }
            }
        }
    }

    fun regrantFolder(folderId: String, treeUri: Uri) {
        checks.submitChoice(treeUri) {
            pickerNotice = FolderPickerNotice.None
            isAddRefused = false
            val persisted = runCatching { saf.persist(treeUri); true }.getOrDefault(false)
            if (!persisted && !saf.hasReadGrant(treeUri)) {
                pickerNotice = FolderPickerNotice.ProviderRefused(null)
                publishLocked()
                return@submitChoice
            }
            val descriptor = fs.describeTree(treeUri)
            if (descriptor == null) {
                pickerNotice = FolderPickerNotice.ProviderRefused(null)
                publishLocked()
                return@submitChoice
            }
            val previousUri = engine.folderById(folderId)?.treeUri ?: return@submitChoice
            val isSameFolder = engine.regrantAccess(
                folderId,
                descriptor.treeUri,
                descriptor.displayName,
                descriptor.label,
                descriptor.canonicalPath,
            )
            if (!isSameFolder) {
                beginSetupLocked(treeUri, descriptor)
            } else {
                if (previousUri != descriptor.treeUri &&
                    engine.folderRecords().none { it.treeUri == previousUri }
                ) {
                    fs.forgetTree(previousUri)
                }
                engine.scanAll(onlyFolderId = folderId, manual = true)
                if (hasPendingWorkToQueueLocked()) onQueued()
                publishLocked()
                schedulePendingPhotoProbesAsync()
            }
        }
    }

    fun selectSpan(folderId: String, span: FolderSpan) {
        checks.submitChoice {
            engine.setSelectedSpan(folderId, span)
            val mode = engine.folderById(folderId)?.mode
            val pair = previewLocked(folderId, span)
            publishLocked()
            if (pair != null && mode != null) {
                requestJournalEstimateAsync(folderId, span, mode)
            }
        }
    }

    fun refreshPreview(folderId: String, span: FolderSpan? = null) {
        checks.submit {
            val rec = engine.folderById(folderId)
            val targetSpan = span ?: rec?.selectedSpan ?: FolderSpan.LAST_30_DAYS
            val pair = previewLocked(folderId, targetSpan)
            publishLocked()
            refreshFacetsAsync()
            if (pair != null && rec != null) {
                requestJournalEstimateAsync(folderId, targetSpan, rec.mode)
            }
        }
    }

    fun setKinds(folderId: String, kinds: FolderKinds) {
        checks.submitChoice {
            if (!engine.setKinds(folderId, kinds)) return@submitChoice
            val rec = engine.folderById(folderId)
            val pair = if (rec != null && rec.mode == FolderMode.SETTING_UP) {
                previewLocked(folderId, rec.selectedSpan)
            } else {
                null
            }
            if (rec != null && rec.mode != FolderMode.SETTING_UP && rec.kinds.photos && rec.photoPathOptedIn == true) {
                engine.scanAll(onlyFolderId = folderId)
            }
            checks.scheduleBackground()
            if (hasPendingWorkToQueueLocked()) {
                onQueued()
            }
            publishLocked()
            schedulePendingPhotoProbesAsync()
            if (rec != null && pair != null) {
                requestJournalEstimateAsync(folderId, rec.selectedSpan, rec.mode)
            }
        }
    }

    fun setIncludeSoftwarePackages(folderId: String, enabled: Boolean) {
        checks.submitChoice {
            val hadPreview = engine.folderById(folderId)?.preview != null
            if (!engine.setIncludeSoftwarePackages(folderId, enabled)) return@submitChoice
            publishLocked()
            val rec = engine.folderById(folderId)
            val pair = if (rec != null && rec.mode == FolderMode.SETTING_UP) {
                previewLocked(folderId, rec.selectedSpan)
            } else {
                if (rec != null) {
                    engine.scanAll(onlyFolderId = folderId, manual = true)
                }
                val afterScan = engine.folderById(folderId)
                if (afterScan != null && hadPreview) {
                    previewLocked(folderId, afterScan.selectedSpan)
                } else {
                    null
                }
            }
            checks.scheduleBackground()
            if (hasPendingWorkToQueueLocked()) {
                onQueued()
            }
            publishLocked()
            schedulePendingPhotoProbesAsync()
            val finalRec = engine.folderById(folderId)
            if (finalRec != null && pair != null) {
                requestJournalEstimateAsync(folderId, finalRec.selectedSpan, finalRec.mode)
            }
        }
    }

    fun setFacet(folderId: String, facet: FacetOption?) {
        checks.submitChoice {
            if (engine.setFacet(folderId, facet)) {
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
            }
        }
    }

    /** Prospective/future-only opt-in to the shared folder-photo path for an existing folder. */
    fun optInFolderPhotos(folderId: String) {
        checks.submitChoice {
            if (engine.optInFolderPhotos(folderId)) {
                checks.scheduleBackground()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
            }
        }
    }

    /** Enables or disables the shared folder-photo path in both setup and steady states. */
    fun setPhotoPathOptedIn(folderId: String, optedIn: Boolean) {
        checks.submitChoice {
            if (!engine.setPhotoPathOptedIn(folderId, optedIn)) return@submitChoice
            val updated = engine.folderById(folderId)
            val pair = if (updated != null && updated.mode == FolderMode.SETTING_UP) {
                previewLocked(folderId, updated.selectedSpan)
            } else {
                null
            }
            checks.scheduleBackground()
            if (hasPendingWorkToQueueLocked()) {
                onQueued()
            }
            publishLocked()
            if (updated != null && pair != null) {
                requestJournalEstimateAsync(folderId, updated.selectedSpan, updated.mode)
            }
        }
    }

    fun setPhotoInterpretation(folderId: String, interpretation: FolderInterpretation) {
        checks.submitChoice {
            if (engine.setPhotoInterpretation(folderId, interpretation)) {
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
            }
        }
    }

    fun setPhotoKeepOriginals(folderId: String, enabled: Boolean) {
        checks.submitChoice {
            if (engine.setPhotoKeepOriginals(folderId, enabled)) {
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
            }
        }
    }

    /** Releases held-out pre-opt-in photos for a metadata-only scan keeping `range = none`. */
    fun scanOlderPhotos(folderId: String) {
        checks.submitChoice {
            if (!engine.scanOlderPhotos(folderId)) return@submitChoice
            engine.scanAll(onlyFolderId = folderId)
            checks.scheduleBackground()
            publishLocked()
            schedulePendingPhotoProbesAsync()
        }
    }

    /** Explicitly unlocks historical photo selection for [range] and probes unlocked photos out-of-lock. */
    fun unlockPhotoHistory(folderId: String, range: RangeSpec) {
        checks.submitChoice {
            if (!engine.unlockPhotoHistory(folderId, range)) return@submitChoice
            engine.scanAll(onlyFolderId = folderId)
            checks.scheduleBackground()
            publishLocked()
            schedulePendingPhotoProbesAsync()
        }
    }

    fun confirm(folderId: String, span: FolderSpan? = null) {
        checks.submitChoice {
            confirmLocked(folderId, span ?: engine.folderById(folderId)?.selectedSpan ?: FolderSpan.LAST_30_DAYS)
        }
    }

    private fun confirmLocked(folderId: String, span: FolderSpan) {
        val before = engine.folderById(folderId)?.setupChoices()
        when (engine.confirmFolder(folderId, span)) {
            ConfirmResult.Ok -> {
                syncRegistryWishLocked()
                checks.scheduleBackground()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
            }
            // It made way for a later choice. If the app isn't ended after all, it goes on after that one,
            // unless that one changed what this folder was set up with or was a new pairing.
            ConfirmResult.Stopped -> checks.submit {
                if (engine.folderById(folderId)?.setupChoices() == before) confirmLocked(folderId, span)
            }
            else -> Unit
        }
        publishLocked()
        schedulePendingPhotoProbesAsync()
    }

    private fun FolderRecord.setupChoices(): List<Any?> =
        listOf(mode == FolderMode.SETTING_UP, kinds, selectedSpan, engine.photoAuthEpoch(id))

    /** A preview that made way for a waiting choice is made after it. */
    private fun previewLocked(folderId: String, span: FolderSpan): Pair<PreviewSummary, List<EstimateItem>>? {
        val preview = engine.previewFolderWithItems(folderId, span)
        if (preview == null && engine.folderById(folderId) != null) refreshPreview(folderId, span)
        return preview
    }

    fun pause(folderId: String) {
        checks.submitChoice {
            if (engine.pauseFolder(folderId)) {
                syncRegistryWishLocked()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
            }
        }
    }

    fun resume(folderId: String) {
        checks.submitChoice {
            if (engine.resumeFolder(folderId)) {
                syncRegistryWishLocked()
                engine.scanAll(onlyFolderId = folderId, manual = true)
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
                schedulePendingPhotoProbesAsync()
            }
        }
    }

    fun turnOff(folderId: String) {
        checks.submitChoice {
            if (engine.turnOffFolder(folderId)) {
                syncRegistryWishLocked()
                checks.scheduleBackground()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
                publishLocked()
            }
        }
    }

    fun turnOn(folderId: String) {
        checks.submitChoice {
            if (engine.turnOnFolder(folderId)) {
                val span = engine.folderById(folderId)?.selectedSpan ?: FolderSpan.LAST_30_DAYS
                val pair = previewLocked(folderId, span)
                syncRegistryWishLocked()
                publishLocked()
                refreshFacetsAsync()
                if (pair != null) {
                    requestJournalEstimateAsync(folderId, span, FolderMode.SETTING_UP)
                }
            }
        }
    }

    fun remove(folderId: String) {
        checks.submitChoice {
            removedTrees.add(engine.removeFolder(folderId) ?: return@submitChoice)
            syncRegistryWishLocked()
            checks.scheduleBackground()
            if (hasPendingWorkToQueueLocked()) {
                onQueued()
            }
            publishLocked()
        }
    }

    /**
     * Pairing Principle 9: new pairing returns folders to setup without losing grants/kinds/facet.
     * Returns `false` until that is saved.
     */
    fun restartFirstSetup(): Boolean {
        capability = null
        folderPhotosCapability = null
        capabilityFingerprint = null
        supportedLoadedForPairing = null
        facets = emptyList()
        facetsState = FacetsAvailability.LOADING
        return checks.restartFirstSetup {
            engine.setJournalSupportsFolderPhotos(null)
            val isSaved = engine.restartSetup()
            clearWish()
            publishLocked()
            checks.scheduleBackground()
            isSaved
        }
    }

    fun pendingCount(): Int = ui.pendingCount

    fun sealedPendingCount(nowMs: Long = clock.nowMs()): Int =
        waitingSnapshot.sealedPendingCount(
            nowMs = nowMs,
            includeFolderSegments = capability != false,
            includeFolderPhotos = capability != false && folderPhotosCapability != false,
        )

    /** True when a folder keeps something ready for the journal that [sealedPendingCount] leaves out. */
    fun holdsBack(nowMs: Long = clock.nowMs()): Boolean =
        waitingSnapshot.holdsBack(
            nowMs = nowMs,
            includeFolderSegments = capability != false,
            includeFolderPhotos = capability != false && folderPhotosCapability != false,
        )

    fun registryStatus(): FoldersRegistryStatus {
        val list = ui.folders
        if (list.isEmpty()) return FoldersRegistryStatus()
        val activeOrPaused = list.filter { it.mode == FolderMode.ON || it.mode == FolderMode.PAUSED }
        val photoCap = ui.folderPhotosCapability
        val anyAttention = list.any { it.attention != null || it.hasActivePhotoAttention(photoCap) }
        val anyLostGrant = list.any { it.attention == FolderAttention.PERMISSION_LOST }
        val anyOn = list.any {
            it.mode == FolderMode.ON && it.attention == null && !it.hasActivePhotoAttention(photoCap) && !it.pausedByApp
        }
        val allPaused = activeOrPaused.isNotEmpty() && activeOrPaused.all { it.mode == FolderMode.PAUSED || it.pausedByApp }
        return FoldersRegistryStatus(
            anyConfigured = true,
            anyActiveOrPaused = activeOrPaused.isNotEmpty(),
            anyOn = anyOn,
            allPaused = allPaused,
            anyNeedsAttention = anyAttention,
            allAccessOk = !anyLostGrant,
        )
    }

    /**
     * Runs inside `SyncWithTransport` on the live authenticated `PlHttpClient` (after mark
     * confirmation). Checks `"folder"` and `"folder_photos"` capabilities in one status read,
     * refreshes `/supported` and `/facets`, scans, probes photo headers out-of-lock, delivers
     * closed 5-minute folder segments, and synchronizes shared photo collections. [onTakenIn] runs
     * each time the journal has taken something in and this side has saved that.
     */
    fun deliverStage(
        client: PlHttpClient,
        pairingCurrent: () -> Boolean,
        clientCertFingerprint: String,
        statusKey: String = clientCertFingerprint,
        onTakenIn: () -> Unit = {},
    ): FolderStageResult {
        if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
        if (switchesUnreadable()) return FolderStageResult.CLEAN

        // 1. Check capabilities `"folder"` and `"folder_photos"` in a single status read.
        val caps = try {
            fetchFolderCapabilities(client, statusKey)
        } catch (e: IOException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
        // A keyed status read is private to this admission. No capability
        // from a previous home may authorize delivery on a failed probe.
        if (statusKey.isEmpty() && (caps?.folder == null || caps.folderPhotos == null)) {
            return FolderStageResult.RETRY
        }
        if (caps != null) {
            if (caps.folder != null) {
                capability = caps.folder
                capabilityFingerprint = clientCertFingerprint
            }
            val synced = checks.blocking(10) {
                if (caps.folderPhotos != null) {
                    engine.setJournalSupportsFolderPhotos(caps.folderPhotos)
                    folderPhotosCapability = caps.folderPhotos
                }
                publishLocked()
                true
            }
            if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
            if (synced != true) return FolderStageResult.RETRY
        }
        if (caps?.folder == false) {
            return FolderStageResult.CLEAN
        }
        if (caps?.folder == null && capability != true) {
            return FolderStageResult.RETRY
        }

        // 2. Refresh `/supported` and `/facets` once per pairing (or every 5 min)
        if (supportedLoadedForPairing != clientCertFingerprint || android.os.SystemClock.elapsedRealtime() >= supportedRefreshAtMs) {
            when (val sup = runCatching { fetchFolderSupported(client) }.getOrNull()) {
                SupportedFetchResult.AuthStop -> return FolderStageResult.AUTH_STOP
                is SupportedFetchResult.Loaded -> {
                    val updated = checks.blocking(10) {
                        engine.updateSupported(sup.supported)
                        true
                    }
                    if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
                    if (updated == true) {
                        supportedRefreshAtMs = android.os.SystemClock.elapsedRealtime() + 5L * 60_000L
                        supportedLoadedForPairing = clientCertFingerprint
                    } else if (supportedLoadedForPairing != clientCertFingerprint) {
                        return FolderStageResult.RETRY
                    }
                }
                else -> if (supportedLoadedForPairing != clientCertFingerprint) return FolderStageResult.RETRY else Unit
            }
            when (val fac = runCatching { fetchFolderFacets(client) }.getOrNull()) {
                FacetsFetchResult.AuthStop -> return FolderStageResult.AUTH_STOP
                is FacetsFetchResult.Loaded -> {
                    facets = fac.facets
                    facetsState = if (fac.facets.isEmpty()) FacetsAvailability.EMPTY else FacetsAvailability.LOADED
                    checks.submit { publishLocked() }
                }
                else -> Unit
            }
        }

        if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT

        // 3. Fresh walk inside actor + bounded out-of-lock photo metadata probing.
        val scanRan = checks.blocking(30) {
            activeSignal.set(CancellationSignal())
            try {
                engine.scanAll()
            } finally {
                activeSignal.set(null)
            }
            publishLocked()
            true
        }
        if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
        if (scanRan != true) {
            return FolderStageResult.RETRY
        }
        val probesOk = drainPendingPhotoProbesBlocking(
            signal = null,
            pairingCurrent = pairingCurrent,
            queueWhenDone = false,
        )
        if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
        if (!probesOk) return FolderStageResult.RETRY

        var hadRetryable = false
        var sentCount = 0

        // 4. Deliver closed five-minute ordinary folder segments.
        while (sentCount < MAX_SEGMENTS_PER_SYNC) {
            if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
            val delivery = checks.blocking(15) { engine.nextDelivery(ownerStopped()) } ?: break
            val stageDir = File(
                context.cacheDir,
                "folder-stage/${delivery.folderId}-${delivery.window.day}-${delivery.window.segment}-${System.nanoTime()}",
            )
            val stagedSourceHashes = HashMap<String, String>()
            val reply = try {
                stageDir.mkdirs()
                val parts = stageCompanionParts(delivery, stageDir, stagedSourceHashes)
                if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
                val prepared = prepareFolderUpload(delivery, parts)
                val current = checks.blocking(10) { engine.folderById(delivery.folderId) }
                if (current == null || current.kinds != delivery.kinds || current.mode == FolderMode.OFF ||
                    current.mode == FolderMode.PAUSED || current.pauseDuringSetup || ownerStopped()
                ) return FolderStageResult.RETRY
                for (event in delivery.events) {
                    if (event.verb == ActivityVerb.REMOVED) continue
                    when (fs.checkExists(delivery.treeUri, event.documentId, event.relPath)) {
                        FileExistence.Present -> Unit
                        FileExistence.Excluded -> throw ExcludedCompanion(checkNotNull(event.documentId))
                        else -> return FolderStageResult.RETRY
                    }
                }
                requireStillWaiting(delivery)
                uploadPreparedFolderSegment(client, prepared)
            } catch (_: StaleDelivery) {
                continue
            } catch (excluded: ExcludedCompanion) {
                if (checks.blocking(15) {
                        engine.excludePending(delivery.folderId, excluded.documentId)
                        publishLocked()
                        true
                    } != true
                ) return FolderStageResult.RETRY
                continue
            } catch (e: IOException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "folder segment upload failed", e)
                FolderUploadReply.Outcome(DeliveryOutcome.Hold)
            } finally {
                stageDir.deleteRecursively()
            }

            if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT

            when (reply) {
                FolderUploadReply.AuthStop -> return FolderStageResult.AUTH_STOP
                is FolderUploadReply.Outcome -> {
                    val recorded = checks.blocking(15) {
                        reply.metadataAck?.let { ack ->
                            engine.applyPhotoMetadataAck(delivery.folderId, ack)
                        }
                        engine.recordOutcome(delivery, reply.outcome, stagedSourceHashes)
                        publishLocked()
                    }
                    if (recorded != null && reply.tookIn) onTakenIn()
                    when (reply.outcome) {
                        DeliveryOutcome.Hold -> {
                            hadRetryable = true
                            break
                        }
                        DeliveryOutcome.Delivered,
                        is DeliveryOutcome.DeliveredWithRefusedContent,
                        is DeliveryOutcome.AllFilesRefused,
                        DeliveryOutcome.InvalidPermanent,
                        -> sentCount++
                    }
                }
            }
        }

        // 5. Synchronize shared folder-photo collections when journal supports `folder_photos`.
        var morePhotosWanted = false
        if (folderPhotosCapability == true) {
            val photoOutcome = syncFolderPhotos(client, pairingCurrent, onTakenIn)
            morePhotosWanted = photoOutcome.moreWanted
            when (photoOutcome.result) {
                FolderStageResult.AUTH_STOP -> return FolderStageResult.AUTH_STOP
                FolderStageResult.PAIRING_LEFT -> return FolderStageResult.PAIRING_LEFT
                FolderStageResult.RETRY -> hadRetryable = true
                FolderStageResult.CLEAN -> Unit
            }
        }

        val moreReadyCheck = checks.blocking(10) { hasPendingWorkToQueueLocked() }
        if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
        if (moreReadyCheck == null) {
            hadRetryable = true
        } else if ((moreReadyCheck || morePhotosWanted) && !hadRetryable) {
            onQueued()
        }
        return if (hadRetryable) FolderStageResult.RETRY else FolderStageResult.CLEAN
    }

    private data class PhotoSyncStageOutcome(
        val result: FolderStageResult,
        val moreWanted: Boolean = false,
    )

    private sealed class PhotoStatusStepOutcome {
        data object Continue : PhotoStatusStepOutcome()
        data object Revoked : PhotoStatusStepOutcome()
        data object RetryFolder : PhotoStatusStepOutcome()
        data class Stop(val outcome: PhotoSyncStageOutcome) : PhotoStatusStepOutcome()
    }

    private enum class PhotoLeaseCommitOutcome {
        APPLIED,
        UNMATCHED,
        REVOKED,
        TIMED_OUT,
        PAIRING_LEFT,
    }

    private fun syncFolderPhotos(
        client: PlHttpClient,
        pairingCurrent: () -> Boolean,
        onTakenIn: () -> Unit,
    ): PhotoSyncStageOutcome {
        if (switchesUnreadable()) return PhotoSyncStageOutcome(FolderStageResult.CLEAN, moreWanted = false)
        var hadRetryable = false
        var moreWantedOnServer = false
        val deviceName = localDeviceName()

        fun handleDisabled(): FolderStageResult {
            val synced = checks.blocking(10) {
                folderPhotosCapability = false
                engine.setJournalSupportsFolderPhotos(false)
                publishLocked()
                true
            }
            if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
            if (synced != true) {
                folderPhotosCapability = false
                return FolderStageResult.RETRY
            }
            return FolderStageResult.CLEAN
        }

        fun checkPhotoPassAuthorized(
            folderId: String,
            expectedEpoch: Long,
            requirePixelDelivery: Boolean = false,
            requireScanMetadata: Boolean = false,
            wantedItem: CollectionWantedItem? = null,
        ): PhotoAuthStatus {
            val pairingBefore = pairingCurrent()
            val enabled = folderPhotosCapability == true
            val actorResult = if (pairingBefore && enabled) {
                checks.blocking(10) {
                    engine.isPhotoPassAuthorized(
                        folderId = folderId,
                        expectedEpoch = expectedEpoch,
                        appPaused = ownerStopped(),
                        requirePixelDelivery = requirePixelDelivery,
                        requireScanMetadata = requireScanMetadata,
                        wantedItem = wantedItem,
                    )
                }
            } else {
                null
            }
            return resolvePhotoAuthStatus(
                pairingBefore = pairingBefore,
                folderPhotosEnabled = enabled,
                actorResult = actorResult,
                pairingAfter = pairingCurrent(),
            )
        }

        fun commitBackoffOrRestart(
            folderId: String,
            passEpoch: Long,
            restart: Boolean,
        ): PhotoAuthStatus {
            if (!pairingCurrent()) return PhotoAuthStatus.PAIRING_LEFT
            val ok = checks.blocking(10) {
                if (restart) {
                    engine.markPhotoScanRestart(folderId, expectedEpoch = passEpoch)
                } else {
                    engine.markPhotoRetryBackoff(folderId, expectedEpoch = passEpoch)
                }
            }
            return when {
                !pairingCurrent() -> PhotoAuthStatus.PAIRING_LEFT
                ok == null -> PhotoAuthStatus.TIMED_OUT
                ok -> PhotoAuthStatus.AUTHORIZED
                else -> PhotoAuthStatus.REVOKED
            }
        }

        fun clearPendingTurnOff(folderId: String, turnOffEpoch: Long): FolderStageResult? {
            if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
            val cleared = checks.blocking(10) {
                if (engine.markPhotoTurnOffCompleted(folderId, expectedEpoch = turnOffEpoch)) {
                    publishLocked()
                }
                true
            }
            if (!pairingCurrent()) return FolderStageResult.PAIRING_LEFT
            if (cleared != true) hadRetryable = true
            return null
        }

        fun commitAuthorizedLeaseOutcome(
            folderId: String,
            expectedEpoch: Long,
            timeoutSec: Long,
            apply: () -> Boolean,
        ): PhotoLeaseCommitOutcome {
            if (!pairingCurrent()) return PhotoLeaseCommitOutcome.PAIRING_LEFT
            val step = checks.blocking(timeoutSec) {
                if (!engine.isPhotoPassAuthorized(
                        folderId = folderId,
                        expectedEpoch = expectedEpoch,
                        appPaused = false,
                        requirePixelDelivery = false,
                    )
                ) {
                    PhotoActorStep.Revoked
                } else {
                    val applied = apply()
                    if (applied) {
                        publishLocked()
                    }
                    PhotoActorStep.Value(applied)
                }
            }
            if (!pairingCurrent()) return PhotoLeaseCommitOutcome.PAIRING_LEFT
            return when (step) {
                null -> PhotoLeaseCommitOutcome.TIMED_OUT
                PhotoActorStep.Revoked, PhotoActorStep.NoWork -> PhotoLeaseCommitOutcome.REVOKED
                is PhotoActorStep.Value -> if (step.value) {
                    PhotoLeaseCommitOutcome.APPLIED
                } else {
                    PhotoLeaseCommitOutcome.UNMATCHED
                }
            }
        }

        fun reportPhotoStatus(
            folderId: String,
            passEpoch: Long,
            isPostUpload: Boolean,
        ): PhotoStatusStepOutcome {
            if (!pairingCurrent()) return PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
            if (folderPhotosCapability != true) return PhotoStatusStepOutcome.Revoked
            val reqStep = checks.blocking(10) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else {
                    val req = engine.nextPhotoStatusReport(folderId, deviceName, pausedNow)
                    if (req != null) PhotoActorStep.Value(req) else PhotoActorStep.NoWork
                }
            } ?: return if (!pairingCurrent()) {
                PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
            } else {
                PhotoStatusStepOutcome.RetryFolder
            }
            val statusReq = when (reqStep) {
                PhotoActorStep.Revoked -> return PhotoStatusStepOutcome.Revoked
                PhotoActorStep.NoWork -> return PhotoStatusStepOutcome.Continue
                is PhotoActorStep.Value -> reqStep.value
            }
            if (!pairingCurrent()) return PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
            return when (val outcome = runCatching { photoStatus(client, statusReq) }.getOrElse { PhotoRouteOutcome.Transient }) {
                is PhotoRouteOutcome.Ok -> {
                    if (!pairingCurrent()) return PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
                    val commitStep = checks.blocking(10) {
                        val applied = engine.markPhotoStatusReported(
                            folderId,
                            statusReq.accessState,
                            statusReq.attentionCode,
                            outcome.value.status,
                            expectedEpoch = passEpoch,
                        )
                        if (applied) {
                            publishLocked()
                            PhotoActorStep.Value(Unit)
                        } else {
                            PhotoActorStep.Revoked
                        }
                    } ?: return if (!pairingCurrent()) {
                        PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
                    } else {
                        PhotoStatusStepOutcome.RetryFolder
                    }
                    when (commitStep) {
                        is PhotoActorStep.Value -> PhotoStatusStepOutcome.Continue
                        PhotoActorStep.Revoked, PhotoActorStep.NoWork -> PhotoStatusStepOutcome.Revoked
                    }
                }
                PhotoRouteOutcome.Disabled ->
                    PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(handleDisabled()))
                PhotoRouteOutcome.AuthStop ->
                    PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP))
                PhotoRouteOutcome.ScanRestart -> {
                    when (commitBackoffOrRestart(folderId, passEpoch, restart = true)) {
                        PhotoAuthStatus.PAIRING_LEFT ->
                            PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
                        PhotoAuthStatus.REVOKED -> PhotoStatusStepOutcome.Revoked
                        PhotoAuthStatus.TIMED_OUT -> PhotoStatusStepOutcome.RetryFolder
                        PhotoAuthStatus.AUTHORIZED ->
                            if (isPostUpload) PhotoStatusStepOutcome.RetryFolder else PhotoStatusStepOutcome.Continue
                    }
                }
                PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient -> {
                    if (!isPostUpload) {
                        when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                            PhotoAuthStatus.PAIRING_LEFT ->
                                PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
                            PhotoAuthStatus.REVOKED -> PhotoStatusStepOutcome.Revoked
                            PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> PhotoStatusStepOutcome.RetryFolder
                        }
                    } else {
                        when (checkPhotoPassAuthorized(folderId, passEpoch, requirePixelDelivery = false)) {
                            PhotoAuthStatus.PAIRING_LEFT ->
                                PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
                            PhotoAuthStatus.REVOKED -> PhotoStatusStepOutcome.Revoked
                            PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> PhotoStatusStepOutcome.RetryFolder
                        }
                    }
                }
                is PhotoRouteOutcome.Rejected -> when (checkPhotoPassAuthorized(folderId, passEpoch, requirePixelDelivery = false)) {
                    PhotoAuthStatus.PAIRING_LEFT ->
                        PhotoStatusStepOutcome.Stop(PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT))
                    PhotoAuthStatus.REVOKED -> PhotoStatusStepOutcome.Revoked
                    PhotoAuthStatus.TIMED_OUT -> PhotoStatusStepOutcome.RetryFolder
                    PhotoAuthStatus.AUTHORIZED -> PhotoStatusStepOutcome.Continue
                }
            }
        }

        // Step 1: Flush pending turn-offs strictly scoped to turned-off / removed folders.
        val turnOffs = checks.blocking(10) {
            engine.pendingPhotoTurnOffs().map { it to engine.photoAuthEpoch(it) }
        }
        if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
        if (turnOffs == null) {
            hadRetryable = true
        } else {
            for ((folderId, turnOffEpoch) in turnOffs) {
                if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                if (folderPhotosCapability != true) break
                val stillPending = checks.blocking(10) {
                    folderId in engine.pendingPhotoTurnOffs() && engine.photoAuthEpoch(folderId) == turnOffEpoch
                }
                if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                if (stillPending == null) {
                    hadRetryable = true
                    continue
                }
                if (!stillPending) continue
                val req = FolderPhotoConfigureRequest(folderId = folderId, turnOff = true)
                when (val outcome = runCatching { photoConfigure(client, req) }.getOrElse { PhotoRouteOutcome.Transient }) {
                    is PhotoRouteOutcome.Ok -> clearPendingTurnOff(folderId, turnOffEpoch)?.let {
                        return PhotoSyncStageOutcome(it)
                    }
                    is PhotoRouteOutcome.Rejected -> if (outcome.status == 400 || outcome.status == 404) {
                        clearPendingTurnOff(folderId, turnOffEpoch)?.let {
                            return PhotoSyncStageOutcome(it)
                        }
                    } else {
                        hadRetryable = true
                    }
                    PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                    PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                    PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.ScanRestart, PhotoRouteOutcome.Transient -> {
                        hadRetryable = true
                    }
                }
            }
        }

        val folderEntries = checks.blocking(10) {
            engine.photoSyncFolderIds().map { it to engine.photoAuthEpoch(it) }
        }
        if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
        if (folderEntries == null) {
            return PhotoSyncStageOutcome(FolderStageResult.RETRY)
        }
        var uploadedThisSync = 0

        for ((folderId, passEpoch) in folderEntries) {
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (folderPhotosCapability != true) break
            var folderRevoked = false
            var folderMoreWanted = false
            var folderDeliveryStopped = false

            // Step 2: Status report (attention, recovery, or post-restart device_cid hydration).
            when (val preStatus = reportPhotoStatus(folderId, passEpoch, isPostUpload = false)) {
                PhotoStatusStepOutcome.Continue -> Unit
                PhotoStatusStepOutcome.Revoked -> continue
                PhotoStatusStepOutcome.RetryFolder -> {
                    hadRetryable = true
                    continue
                }
                is PhotoStatusStepOutcome.Stop -> return preStatus.outcome
            }

            // Step 3a: On an ambiguous retry of an initial setup scan/start that carried nondefault
            // setup choices, probe read-only status once to distinguish a missing first request
            // (`ready_to_set_up`/`never_set_up` -> recover seed) from saved or turned-off state
            // (anything else -> clear seed, never replay initial choices over existing journal state).
            val reconcileStep = checks.blocking(10) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else {
                    val probeReq = engine.nextPhotoInitialSeedReconcileProbe(folderId, appPaused = pausedNow)
                    if (probeReq != null) PhotoActorStep.Value(probeReq) else PhotoActorStep.NoWork
                }
            }
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (reconcileStep == null) {
                hadRetryable = true
                continue
            }
            var reconcileOk = true
            when (reconcileStep) {
                PhotoActorStep.Revoked -> continue
                PhotoActorStep.NoWork -> Unit
                is PhotoActorStep.Value -> {
                    when (val outcome = runCatching { photoStatusProbe(client, reconcileStep.value) }.getOrElse { PhotoRouteOutcome.Transient }) {
                        is PhotoRouteOutcome.Ok -> {
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            val applied = checks.blocking(10) {
                                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, ownerStopped(), requirePixelDelivery = false)) {
                                    PhotoActorStep.Revoked
                                } else {
                                    val ok = engine.reconcilePhotoInitialSeed(
                                        folderId = folderId,
                                        status = outcome.value.status,
                                        expectedEpoch = passEpoch,
                                    )
                                    if (ok) {
                                        publishLocked()
                                    }
                                    PhotoActorStep.Value(ok)
                                }
                            }
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            when (applied) {
                                null -> {
                                    hadRetryable = true
                                    reconcileOk = false
                                }
                                PhotoActorStep.Revoked -> {
                                    folderRevoked = true
                                    reconcileOk = false
                                }
                                PhotoActorStep.NoWork -> {
                                    hadRetryable = true
                                    reconcileOk = false
                                }
                                is PhotoActorStep.Value -> if (!applied.value) {
                                    hadRetryable = true
                                    reconcileOk = false
                                }
                            }
                        }
                        PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                        PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                        PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, PhotoRouteOutcome.ScanRestart, is PhotoRouteOutcome.Rejected -> {
                            when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> folderRevoked = true
                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                            }
                            reconcileOk = false
                        }
                    }
                }
            }
            if (folderRevoked || !reconcileOk) continue

            // Step 3b: Initial, 0-item bootstrap, or restart full scan.
            val fullScanStep = checks.blocking(15) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else {
                    when (val planOutcome = engine.nextPhotoFullScanPlanOutcome(folderId, deviceName, consumeActivation = true, appPaused = pausedNow)) {
                        PhotoFullScanPlanOutcome.NoWork -> PhotoActorStep.NoWork
                        PhotoFullScanPlanOutcome.PersistenceFailed,
                        is PhotoFullScanPlanOutcome.Ready,
                        -> PhotoActorStep.Value(planOutcome)
                    }
                }
            }
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (fullScanStep == null) {
                hadRetryable = true
                continue
            }
            when (fullScanStep) {
                PhotoActorStep.Revoked -> continue
                PhotoActorStep.NoWork -> Unit
                is PhotoActorStep.Value -> {
                    val plan = when (val planOutcome = fullScanStep.value) {
                        PhotoFullScanPlanOutcome.NoWork -> continue
                        PhotoFullScanPlanOutcome.PersistenceFailed -> {
                            hadRetryable = true
                            continue
                        }
                        is PhotoFullScanPlanOutcome.Ready -> planOutcome.plan
                    }
                    var scanOk = true
                    when (val outcome = runCatching { photoScanStart(client, plan.start) }.getOrElse { PhotoRouteOutcome.Transient }) {
                        is PhotoRouteOutcome.Ok -> {
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            val hydrated = checks.blocking(10) {
                                if (engine.hydratePhotoCollection(
                                        folderId,
                                        outcome.value.collection,
                                        expectedEpoch = passEpoch,
                                        plan = plan,
                                    )
                                ) {
                                    publishLocked()
                                    PhotoActorStep.Value(Unit)
                                } else {
                                    PhotoActorStep.Revoked
                                }
                            }
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            when (hydrated) {
                                null -> {
                                    hadRetryable = true
                                    scanOk = false
                                }
                                PhotoActorStep.Revoked, PhotoActorStep.NoWork -> {
                                    folderRevoked = true
                                    scanOk = false
                                }
                                is PhotoActorStep.Value -> Unit
                            }
                        }
                        PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                        PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                        PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, PhotoRouteOutcome.ScanRestart, is PhotoRouteOutcome.Rejected -> {
                            when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> folderRevoked = true
                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                            }
                            scanOk = false
                        }
                    }
                    if (scanOk) {
                        for (batch in plan.batches) {
                            when (checkPhotoPassAuthorized(folderId, passEpoch, requirePixelDelivery = false, requireScanMetadata = true)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> {
                                    folderRevoked = true
                                    scanOk = false
                                    break
                                }
                                PhotoAuthStatus.TIMED_OUT -> {
                                    hadRetryable = true
                                    scanOk = false
                                    break
                                }
                                PhotoAuthStatus.AUTHORIZED -> Unit
                            }
                            when (runCatching { photoScanBatch(client, batch) }.getOrElse { PhotoRouteOutcome.Transient }) {
                                is PhotoRouteOutcome.Ok -> Unit
                                PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                                PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                                PhotoRouteOutcome.ScanRestart -> {
                                    when (commitBackoffOrRestart(folderId, passEpoch, restart = true)) {
                                        PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                        PhotoAuthStatus.REVOKED -> folderRevoked = true
                                        PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                    }
                                    scanOk = false
                                    break
                                }
                                PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, is PhotoRouteOutcome.Rejected -> {
                                    when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                                        PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                        PhotoAuthStatus.REVOKED -> folderRevoked = true
                                        PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                    }
                                    scanOk = false
                                    break
                                }
                            }
                        }
                    }
                    if (scanOk) {
                        when (checkPhotoPassAuthorized(folderId, passEpoch, requirePixelDelivery = false, requireScanMetadata = true)) {
                            PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            PhotoAuthStatus.REVOKED -> {
                                folderRevoked = true
                                scanOk = false
                            }
                            PhotoAuthStatus.TIMED_OUT -> {
                                hadRetryable = true
                                scanOk = false
                            }
                            PhotoAuthStatus.AUTHORIZED -> Unit
                        }
                    }
                    if (scanOk) {
                        when (val outcome = runCatching { photoScanFinish(client, plan.finish) }.getOrElse { PhotoRouteOutcome.Transient }) {
                            is PhotoRouteOutcome.Ok -> {
                                if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                val completed = checks.blocking(15) {
                                    if (engine.markPhotoFullScanCompleted(
                                            folderId,
                                            outcome.value.status,
                                            expectedEpoch = passEpoch,
                                            plan = plan,
                                        )
                                    ) {
                                        publishLocked()
                                        PhotoActorStep.Value(Unit)
                                    } else {
                                        PhotoActorStep.Revoked
                                    }
                                }
                                if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                when (completed) {
                                    null -> {
                                        hadRetryable = true
                                        continue
                                    }
                                    PhotoActorStep.Revoked, PhotoActorStep.NoWork -> continue
                                    is PhotoActorStep.Value -> Unit
                                }
                            }
                            PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                            PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                            PhotoRouteOutcome.ScanRestart -> {
                                when (commitBackoffOrRestart(folderId, passEpoch, restart = true)) {
                                    PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                    PhotoAuthStatus.REVOKED -> Unit
                                    PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                }
                                continue
                            }
                            PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, is PhotoRouteOutcome.Rejected -> {
                                when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                                    PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                    PhotoAuthStatus.REVOKED -> Unit
                                    PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                }
                                continue
                            }
                        }
                    } else {
                        continue
                    }
                }
            }

            // Step 4: Flush owner configuration (interpretation, keep_originals, range, widen_range, paused, facet).
            val cfgStep = checks.blocking(10) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else {
                    val plan = engine.nextPhotoConfigurePlan(folderId, pausedNow)
                    if (plan != null) PhotoActorStep.Value(plan) else PhotoActorStep.NoWork
                }
            }
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (cfgStep == null) {
                hadRetryable = true
                continue
            }
            when (cfgStep) {
                PhotoActorStep.Revoked -> continue
                PhotoActorStep.NoWork -> Unit
                is PhotoActorStep.Value -> {
                    val cfgPlan = cfgStep.value
                    when (val outcome = runCatching { photoConfigure(client, cfgPlan.request) }.getOrElse { PhotoRouteOutcome.Transient }) {
                        is PhotoRouteOutcome.Ok -> {
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            val applied = checks.blocking(10) {
                                if (engine.markPhotoConfigureApplied(
                                        folderId,
                                        outcome.value,
                                        expectedEpoch = passEpoch,
                                        plan = cfgPlan,
                                    )
                                ) {
                                    publishLocked()
                                    PhotoActorStep.Value(Unit)
                                } else {
                                    PhotoActorStep.Revoked
                                }
                            }
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            when (applied) {
                                null -> {
                                    hadRetryable = true
                                    continue
                                }
                                PhotoActorStep.Revoked, PhotoActorStep.NoWork -> continue
                                is PhotoActorStep.Value -> Unit
                            }
                        }
                        PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                        PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                        PhotoRouteOutcome.ScanRestart -> {
                            when (commitBackoffOrRestart(folderId, passEpoch, restart = true)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> Unit
                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                            }
                            continue
                        }
                        PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, is PhotoRouteOutcome.Rejected -> {
                            when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> Unit
                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                            }
                            continue
                        }
                    }
                }
            }

            // Step 5: Push chunked incremental changes.
            val changesStep = checks.blocking(15) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else {
                    PhotoActorStep.Value(engine.nextPhotoChanges(folderId, appPaused = pausedNow))
                }
            }
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (changesStep == null) {
                hadRetryable = true
                continue
            }
            val changes = when (changesStep) {
                PhotoActorStep.Revoked -> continue
                PhotoActorStep.NoWork -> emptyList()
                is PhotoActorStep.Value -> changesStep.value
            }
            var changesOk = true
            for (chg in changes) {
                when (checkPhotoPassAuthorized(folderId, passEpoch, requirePixelDelivery = false, requireScanMetadata = true)) {
                    PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                    PhotoAuthStatus.REVOKED -> {
                        folderRevoked = true
                        changesOk = false
                        break
                    }
                    PhotoAuthStatus.TIMED_OUT -> {
                        hadRetryable = true
                        changesOk = false
                        break
                    }
                    PhotoAuthStatus.AUTHORIZED -> Unit
                }
                when (val outcome = runCatching { photoScanChanges(client, chg) }.getOrElse { PhotoRouteOutcome.Transient }) {
                    is PhotoRouteOutcome.Ok -> {
                        if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                        val applied = checks.blocking(15) {
                            if (engine.markPhotoChangesApplied(folderId, chg, outcome.value.status, expectedEpoch = passEpoch)) {
                                publishLocked()
                                PhotoActorStep.Value(Unit)
                            } else {
                                PhotoActorStep.Revoked
                            }
                        }
                        if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                        when (applied) {
                            null -> {
                                hadRetryable = true
                                changesOk = false
                                break
                            }
                            PhotoActorStep.Revoked, PhotoActorStep.NoWork -> {
                                folderRevoked = true
                                changesOk = false
                                break
                            }
                            is PhotoActorStep.Value -> Unit
                        }
                    }
                    PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                    PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                    PhotoRouteOutcome.ScanRestart -> {
                        when (commitBackoffOrRestart(folderId, passEpoch, restart = true)) {
                            PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            PhotoAuthStatus.REVOKED -> folderRevoked = true
                            PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                        }
                        changesOk = false
                        break
                    }
                    PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, is PhotoRouteOutcome.Rejected -> {
                        when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                            PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            PhotoAuthStatus.REVOKED -> folderRevoked = true
                            PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                        }
                        changesOk = false
                        break
                    }
                }
            }
            if (!changesOk) continue

            // Step 6: Poll leased wanted items when active and unpaused.
            val pollStep = checks.blocking(10) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else if (engine.canPollPhotoWanted(folderId, pausedNow)) {
                    PhotoActorStep.Value(true)
                } else {
                    PhotoActorStep.NoWork
                }
            }
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (pollStep == null) {
                hadRetryable = true
                continue
            }
            when (pollStep) {
                PhotoActorStep.Revoked -> continue
                PhotoActorStep.NoWork -> Unit
                is PhotoActorStep.Value -> {
                    when (val outcome = runCatching { photoWanted(client, folderId, limit = MAX_PHOTO_UPLOADS_PER_SYNC) }.getOrElse { PhotoRouteOutcome.Transient }) {
                        is PhotoRouteOutcome.Ok -> {
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            val recorded = checks.blocking(10) {
                                val pausedNow = ownerStopped()
                                if (engine.recordPhotoWanted(
                                        folderId,
                                        outcome.value.collection,
                                        outcome.value.wanted,
                                        expectedEpoch = passEpoch,
                                        appPaused = pausedNow,
                                        paused = outcome.value.paused,
                                        backpressured = outcome.value.backpressured,
                                    )
                                ) {
                                    publishLocked()
                                    PhotoActorStep.Value(Unit)
                                } else if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                                    PhotoActorStep.Revoked
                                } else {
                                    PhotoActorStep.NoWork
                                }
                            }
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            when (recorded) {
                                null -> {
                                    hadRetryable = true
                                    continue
                                }
                                PhotoActorStep.Revoked -> continue
                                PhotoActorStep.NoWork -> Unit
                                is PhotoActorStep.Value -> {
                                    if (outcome.value.remaining > 0L && !outcome.value.backpressured && !outcome.value.paused) {
                                        folderMoreWanted = true
                                    }
                                }
                            }
                        }
                        PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                        PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                        PhotoRouteOutcome.ScanRestart -> {
                            when (commitBackoffOrRestart(folderId, passEpoch, restart = true)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> Unit
                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                            }
                            continue
                        }
                        PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, is PhotoRouteOutcome.Rejected -> {
                            when (commitBackoffOrRestart(folderId, passEpoch, restart = false)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.REVOKED -> Unit
                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                            }
                            continue
                        }
                    }
                }
            }

            // Step 7: Prepare and upload leased wanted items outside checks actor lock.
            val prepStep = checks.blocking(15) {
                val pausedNow = ownerStopped()
                if (!engine.isPhotoPassAuthorized(folderId, passEpoch, pausedNow, requirePixelDelivery = false)) {
                    PhotoActorStep.Revoked
                } else {
                    val ctx = engine.photoWantedPrepContext(folderId, pausedNow)
                    if (ctx != null && ctx.authEpoch == passEpoch) {
                        PhotoActorStep.Value(ctx)
                    } else if (ctx != null) {
                        PhotoActorStep.Revoked
                    } else {
                        PhotoActorStep.NoWork
                    }
                }
            }
            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
            if (prepStep == null) {
                hadRetryable = true
                continue
            }
            when (prepStep) {
                PhotoActorStep.Revoked -> continue
                PhotoActorStep.NoWork -> Unit
                is PhotoActorStep.Value -> {
                    val prepCtx = prepStep.value
                    val photoStageDir = File(context.cacheDir, "photo-upload-stage/$folderId").apply { mkdirs() }
                    var settledHoldCount = 0
                    var loopAborted = false
                    try {
                        for (item in prepCtx.items) {
                            if (uploadedThisSync >= MAX_PHOTO_UPLOADS_PER_SYNC) {
                                loopAborted = true
                                break
                            }
                            when (checkPhotoPassAuthorized(folderId, prepCtx.authEpoch, requirePixelDelivery = true, wantedItem = item)) {
                                PhotoAuthStatus.PAIRING_LEFT -> return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                PhotoAuthStatus.TIMED_OUT -> {
                                    hadRetryable = true
                                    folderDeliveryStopped = true
                                    loopAborted = true
                                    break
                                }
                                PhotoAuthStatus.REVOKED -> {
                                    folderDeliveryStopped = true
                                    loopAborted = true
                                    break
                                }
                                PhotoAuthStatus.AUTHORIZED -> Unit
                            }

                            val prepared = prepCtx.photoState.prepareWantedUpload(
                                edge = photoEdge,
                                treeUri = prepCtx.treeUri,
                                item = item,
                                stageDir = photoStageDir,
                                allowRemote = prepCtx.allowRemote,
                                folderHealthy = prepCtx.folderHealthy,
                                nowMs = clock.nowMs(),
                                photoSettleMs = prepCtx.photoSettleMs,
                            )
                            fun disposePrepared() {
                                if (prepared is WantedPreparationOutcome.Upload) {
                                    runCatching { prepared.payload.close() }
                                }
                            }

                            when (checkPhotoPassAuthorized(folderId, prepCtx.authEpoch, requirePixelDelivery = true, wantedItem = item)) {
                                PhotoAuthStatus.PAIRING_LEFT -> {
                                    disposePrepared()
                                    return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                }
                                PhotoAuthStatus.TIMED_OUT -> {
                                    disposePrepared()
                                    hadRetryable = true
                                    folderDeliveryStopped = true
                                    loopAborted = true
                                    break
                                }
                                PhotoAuthStatus.REVOKED -> {
                                    disposePrepared()
                                    folderDeliveryStopped = true
                                    loopAborted = true
                                    break
                                }
                                PhotoAuthStatus.AUTHORIZED -> Unit
                            }

                            when (prepared) {
                                WantedPreparationOutcome.NeedsCollectionHydration,
                                WantedPreparationOutcome.HoldOffline,
                                -> {
                                    folderDeliveryStopped = true
                                    loopAborted = true
                                    break
                                }
                                is WantedPreparationOutcome.HoldSettling -> {
                                    val noted = checks.blocking(10) {
                                        if (engine.notePhotoSettleHold(
                                                folderId = folderId,
                                                settleAtMs = prepared.settleAtMs,
                                                expectedEpoch = prepCtx.authEpoch,
                                                appPaused = ownerStopped(),
                                                wantedItem = item,
                                            )
                                        ) {
                                            PhotoActorStep.Value(Unit)
                                        } else {
                                            PhotoActorStep.Revoked
                                        }
                                    }
                                    if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                    when (noted) {
                                        null -> {
                                            hadRetryable = true
                                            folderDeliveryStopped = true
                                            loopAborted = true
                                            break
                                        }
                                        PhotoActorStep.Revoked, PhotoActorStep.NoWork -> {
                                            folderDeliveryStopped = true
                                            loopAborted = true
                                            break
                                        }
                                        is PhotoActorStep.Value -> {
                                            settledHoldCount++
                                            // Never block other already-settled wanted items in the same batch!
                                            continue
                                        }
                                    }
                                }
                                is WantedPreparationOutcome.Upload -> {
                                    val uploadOutcome = try {
                                        prepared.payload.use { payload ->
                                            uploadCollectionPhoto(
                                                client = client,
                                                submittedFilename = prepared.filename,
                                                payload = payload,
                                                metaPhoto = prepared.metaPhoto,
                                                capturedAt = prepared.capturedAt,
                                                nowMs = clock.nowMs(),
                                            )
                                        }
                                    } catch (e: IOException) {
                                        throw e
                                    } catch (e: Exception) {
                                        Log.w(TAG, "photo upload failed", e)
                                        PhotoUploadOutcome.Hold(null, null)
                                    }
                                    if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                    when (uploadOutcome) {
                                        is PhotoUploadOutcome.Receipt, is PhotoUploadOutcome.NotWanted -> {
                                            val isReceipt = uploadOutcome is PhotoUploadOutcome.Receipt
                                            val commitOutcome = commitAuthorizedLeaseOutcome(
                                                folderId = folderId,
                                                expectedEpoch = prepCtx.authEpoch,
                                                timeoutSec = if (isReceipt) 15 else 10,
                                            ) {
                                                if (uploadOutcome is PhotoUploadOutcome.Receipt) {
                                                    engine.applyPhotoReceiptAck(
                                                        folderId = folderId,
                                                        ack = uploadOutcome.ack,
                                                        expectedEpoch = prepCtx.authEpoch,
                                                        expectedCollection = prepared.metaPhoto.collection,
                                                        expectedCandidateId = item.candidateId,
                                                        expectedWantedRevision = item.wantedRevision,
                                                    )
                                                } else {
                                                    engine.releasePhotoWantedNotWanted(
                                                        folderId = folderId,
                                                        candidateId = item.candidateId,
                                                        wantedRevision = item.wantedRevision,
                                                        expectedEpoch = prepCtx.authEpoch,
                                                    )
                                                }
                                            }
                                            when (commitOutcome) {
                                                PhotoLeaseCommitOutcome.PAIRING_LEFT ->
                                                    return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                                PhotoLeaseCommitOutcome.APPLIED -> if (uploadOutcome is PhotoUploadOutcome.Receipt) {
                                                    uploadedThisSync++
                                                    if (uploadOutcome.tookIn) onTakenIn()
                                                }
                                                PhotoLeaseCommitOutcome.UNMATCHED, PhotoLeaseCommitOutcome.TIMED_OUT -> {
                                                    hadRetryable = true
                                                    folderDeliveryStopped = true
                                                    loopAborted = true
                                                    break
                                                }
                                                PhotoLeaseCommitOutcome.REVOKED -> {
                                                    folderRevoked = true
                                                    folderDeliveryStopped = true
                                                    loopAborted = true
                                                    break
                                                }
                                            }
                                        }
                                        is PhotoUploadOutcome.Hold -> {
                                            when (checkPhotoPassAuthorized(folderId, prepCtx.authEpoch, requirePixelDelivery = false)) {
                                                PhotoAuthStatus.PAIRING_LEFT ->
                                                    return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                                PhotoAuthStatus.REVOKED -> folderRevoked = true
                                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                            }
                                            folderDeliveryStopped = true
                                            loopAborted = true
                                            break
                                        }
                                        is PhotoUploadOutcome.Attention -> {
                                            val backoffAuth = checks.blocking(10) {
                                                val marked = engine.recordPhotoWantedAttention(
                                                    folderId = folderId,
                                                    candidateId = item.candidateId,
                                                    wantedRevision = item.wantedRevision,
                                                    expectedEpoch = prepCtx.authEpoch,
                                                )
                                                val backedOff = engine.markPhotoRetryBackoff(
                                                    folderId = folderId,
                                                    expectedEpoch = prepCtx.authEpoch,
                                                )
                                                if (marked || backedOff) publishLocked()
                                                backedOff
                                            }
                                            when {
                                                !pairingCurrent() ->
                                                    return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                                backoffAuth == null -> hadRetryable = true
                                                backoffAuth -> hadRetryable = true
                                                else -> folderRevoked = true
                                            }
                                            folderDeliveryStopped = true
                                            loopAborted = true
                                            break
                                        }
                                        PhotoUploadOutcome.AuthStop ->
                                            return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                                    }
                                }
                                is WantedPreparationOutcome.NonCopy -> {
                                    val report = prepared.report
                                    if (report.status == WantedNonCopyStatus.REVISION_CHANGED) {
                                        val revStep = checks.blocking(10) {
                                            if (engine.markPhotoRevisionChanged(
                                                    folderId = folderId,
                                                    candidateId = report.candidateId,
                                                    currentRevision = report.currentRevision,
                                                    expectedEpoch = prepCtx.authEpoch,
                                                    appPaused = ownerStopped(),
                                                    wantedItem = item,
                                                )
                                            ) {
                                                PhotoActorStep.Value(Unit)
                                            } else {
                                                PhotoActorStep.Revoked
                                            }
                                        }
                                        if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                        when (revStep) {
                                            null -> {
                                                hadRetryable = true
                                                folderDeliveryStopped = true
                                                loopAborted = true
                                                break
                                            }
                                            PhotoActorStep.Revoked, PhotoActorStep.NoWork -> {
                                                folderDeliveryStopped = true
                                                loopAborted = true
                                                break
                                            }
                                            is PhotoActorStep.Value -> Unit
                                        }
                                    }
                                    when (runCatching { photoNonCopy(client, report) }.getOrElse { PhotoRouteOutcome.Transient }) {
                                        is PhotoRouteOutcome.Ok -> {
                                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                            val releaseStep = checks.blocking(10) {
                                                if (engine.releasePhotoWantedAfterNonCopy(
                                                        folderId,
                                                        report.candidateId,
                                                        report.wantedRevision,
                                                        report.status,
                                                        expectedEpoch = prepCtx.authEpoch,
                                                    )
                                                ) {
                                                    publishLocked()
                                                    PhotoActorStep.Value(Unit)
                                                } else {
                                                    PhotoActorStep.Revoked
                                                }
                                            }
                                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                            when (releaseStep) {
                                                null -> {
                                                    hadRetryable = true
                                                    folderDeliveryStopped = true
                                                    loopAborted = true
                                                    break
                                                }
                                                PhotoActorStep.Revoked, PhotoActorStep.NoWork -> {
                                                    folderRevoked = true
                                                    folderDeliveryStopped = true
                                                    loopAborted = true
                                                    break
                                                }
                                                is PhotoActorStep.Value -> Unit
                                            }
                                        }
                                        PhotoRouteOutcome.Disabled -> return PhotoSyncStageOutcome(handleDisabled())
                                        PhotoRouteOutcome.AuthStop -> return PhotoSyncStageOutcome(FolderStageResult.AUTH_STOP)
                                        PhotoRouteOutcome.ScanRestart -> {
                                            when (commitBackoffOrRestart(folderId, prepCtx.authEpoch, restart = true)) {
                                                PhotoAuthStatus.PAIRING_LEFT ->
                                                    return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                                PhotoAuthStatus.REVOKED -> folderRevoked = true
                                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                            }
                                            folderDeliveryStopped = true
                                            loopAborted = true
                                            break
                                        }
                                        PhotoRouteOutcome.ScanBusy, PhotoRouteOutcome.Transient, is PhotoRouteOutcome.Rejected -> {
                                            when (commitBackoffOrRestart(folderId, prepCtx.authEpoch, restart = false)) {
                                                PhotoAuthStatus.PAIRING_LEFT ->
                                                    return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                                                PhotoAuthStatus.REVOKED -> folderRevoked = true
                                                PhotoAuthStatus.AUTHORIZED, PhotoAuthStatus.TIMED_OUT -> hadRetryable = true
                                            }
                                            folderDeliveryStopped = true
                                            loopAborted = true
                                            break
                                        }
                                    }
                                }
                            }
                        }
                        if (!loopAborted && settledHoldCount == 0) {
                            val cleared = checks.blocking(10) {
                                if (engine.clearPhotoSettleHold(folderId, expectedEpoch = prepCtx.authEpoch)) {
                                    PhotoActorStep.Value(Unit)
                                } else {
                                    PhotoActorStep.Revoked
                                }
                            }
                            if (!pairingCurrent()) return PhotoSyncStageOutcome(FolderStageResult.PAIRING_LEFT)
                            when (cleared) {
                                null -> hadRetryable = true
                                PhotoActorStep.Revoked, PhotoActorStep.NoWork -> folderRevoked = true
                                is PhotoActorStep.Value -> Unit
                            }
                        }
                    } finally {
                        photoStageDir.deleteRecursively()
                    }
                }
            }

            // Step 8: Immediately refresh collection status after pixel receipts / releases so
            // UI counts (received, waiting on this device) reconcile without waiting for a restart.
            if (!folderRevoked && pairingCurrent()) {
                when (val postStatus = reportPhotoStatus(folderId, passEpoch, isPostUpload = true)) {
                    PhotoStatusStepOutcome.Continue -> Unit
                    PhotoStatusStepOutcome.Revoked -> {
                        folderRevoked = true
                    }
                    PhotoStatusStepOutcome.RetryFolder -> {
                        hadRetryable = true
                    }
                    is PhotoStatusStepOutcome.Stop -> return postStatus.outcome
                }
            }
            if (folderMoreWanted && !folderRevoked && !folderDeliveryStopped) {
                moreWantedOnServer = true
            }
        }

        return PhotoSyncStageOutcome(
            result = if (hadRetryable) FolderStageResult.RETRY else FolderStageResult.CLEAN,
            moreWanted = moreWantedOnServer && uploadedThisSync > 0,
        )
    }

    private fun schedulePendingPhotoProbesAsync() {
        if (switchesUnreadable()) return
        if (!photoProbeInFlight.compareAndSet(false, true)) return
        try {
            photoProbeExecutor.execute {
                var completedCleanly = false
                try {
                    while (true) {
                        val remaining = checks.blocking(10) { engine.pendingPhotoWalkFolderIds() } ?: break
                        if (remaining.isEmpty()) {
                            completedCleanly = true
                            break
                        }
                        val drained = drainPendingPhotoProbesBlocking(
                            signal = null,
                            pairingCurrent = { true },
                            queueWhenDone = true,
                        )
                        if (!drained) break
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "background photo probe failed", e)
                } finally {
                    photoProbeInFlight.set(false)
                    if (completedCleanly) {
                        val stillMore = runCatching {
                            checks.blocking(5) { engine.pendingPhotoWalkFolderIds().isNotEmpty() } == true
                        }.getOrDefault(false)
                        if (stillMore) {
                            schedulePendingPhotoProbesAsync()
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            photoProbeInFlight.set(false)
        }
    }

    private fun drainPendingPhotoProbesBlocking(
        signal: CancellationSignal?,
        pairingCurrent: () -> Boolean,
        queueWhenDone: Boolean,
    ): Boolean = synchronized(photoProbeLock) {
        if (switchesUnreadable()) return false
        val folderIds = checks.blocking(15) { engine.pendingPhotoWalkFolderIds() } ?: return false
        for (folderId in folderIds) {
            if (switchesUnreadable() || !pairingCurrent() || signal?.isCanceled == true) return false
            val plannedStep = checks.blocking(15) {
                val p = engine.planPendingPhotoProbes(
                    folderId = folderId,
                    mediaLocationAccessNow = hasMediaLocationAccess(),
                )
                if (p != null) PhotoActorStep.Value(p) else PhotoActorStep.NoWork
            } ?: return false
            val planned = when (plannedStep) {
                is PhotoActorStep.Value -> plannedStep.value
                PhotoActorStep.NoWork, PhotoActorStep.Revoked -> continue
            }
            val (walk, requests) = planned
            if (requests.isEmpty()) {
                val appliedStep = checks.blocking(15) {
                    if (!engine.hasPendingPhotoWalk(folderId, walk.walkId, expectedEpoch = walk.authEpoch)) {
                        PhotoActorStep.Revoked
                    } else {
                        engine.applyPendingPhotoProbesChunk(
                            folderId,
                            emptyList(),
                            finalChunk = true,
                            walkId = walk.walkId,
                            expectedEpoch = walk.authEpoch,
                        )
                        publishLocked()
                        PhotoActorStep.Value(Unit)
                    }
                } ?: return false
                when (appliedStep) {
                    is PhotoActorStep.Value, PhotoActorStep.Revoked, PhotoActorStep.NoWork -> continue
                }
            }
            var offset = 0
            while (offset < requests.size) {
                if (!pairingCurrent() || signal?.isCanceled == true) return false
                val activeBefore = checks.blocking(15) {
                    engine.hasPendingPhotoWalk(folderId, walk.walkId, expectedEpoch = walk.authEpoch)
                } ?: return false
                if (!activeBefore) break
                val end = minOf(offset + PHOTO_PROBE_CHUNK_SIZE, requests.size)
                val slice = requests.subList(offset, end)
                val chunkResults = ArrayList<PhotoMetadataProbeResult>(slice.size)
                var canceled = false
                val androidEdge = photoEdge as? AndroidPhotoEdge
                val probeBody: () -> Unit = {
                    for (req in slice) {
                        if (!pairingCurrent() || signal?.isCanceled == true) {
                            canceled = true
                            break
                        }
                        val outcome = try {
                            photoEdge.inspectMetadata(
                                treeUri = walk.treeUri,
                                documentId = req.documentId,
                                relPath = req.relPath,
                                sidecarDocId = req.sidecarDocId,
                                sidecarRelPath = req.sidecarPath,
                                sidecarState = req.sidecarState,
                                allowRemote = walk.allowRemote,
                            )
                        } catch (_: OperationCanceledException) {
                            canceled = true
                            break
                        } catch (_: Exception) {
                            app.solstone.core.folders.PhotoEdgeMetadataResult.Unavailable
                        }
                        chunkResults.add(PhotoMetadataProbeResult(req, outcome))
                    }
                }
                if (androidEdge != null) {
                    androidEdge.withCancellationSignal(signal, probeBody)
                } else {
                    probeBody()
                }
                val isFinal = !canceled && end >= requests.size
                val appliedStep = checks.blocking(15) {
                    if (!engine.hasPendingPhotoWalk(folderId, walk.walkId, expectedEpoch = walk.authEpoch)) {
                        PhotoActorStep.Revoked
                    } else {
                        engine.applyPendingPhotoProbesChunk(
                            folderId,
                            chunkResults,
                            finalChunk = isFinal,
                            walkId = walk.walkId,
                            expectedEpoch = walk.authEpoch,
                        )
                        publishLocked()
                        PhotoActorStep.Value(Unit)
                    }
                } ?: return false
                if (canceled) return false
                if (appliedStep === PhotoActorStep.Revoked) break
                offset = end
            }
        }
        if (queueWhenDone) {
            val shouldQueue = checks.blocking(10) { hasPendingWorkToQueueLocked() } ?: return false
            if (shouldQueue) {
                onQueued()
            }
        }
        return true
    }

    private fun photoStatMatchesQueuedEvent(
        delivery: SegmentDelivery,
        eventId: String,
        documentId: String?,
        relPath: String,
    ): Boolean {
        val queued = delivery.events.firstOrNull { it.id == eventId } ?: return false
        val live = fs.stat(delivery.treeUri, documentId, relPath) ?: return false
        return live.sizeBytes == queued.metadata.sizeBytes &&
            live.modifiedMs == queued.metadata.modifiedMs
    }

    /** Checked right before a file is read and right before an upload leaves. */
    private fun requireStillWaiting(delivery: SegmentDelivery) {
        if (checks.blocking(10) { engine.isStillWaiting(delivery) } != true) throw StaleDelivery()
    }

    private fun stageCompanionParts(
        delivery: SegmentDelivery,
        stageDir: File,
        stagedSourceHashes: MutableMap<String, String>,
    ): List<StagedPartPayload> {
        val out = ArrayList<StagedPartPayload>(delivery.contentFiles.size)
        var nextIndex = 1
        val maxContentBytes = engine.supported.maxContentBytes
        val maxImagePixels = engine.supported.maxImagePixels
        val isLocalExternal = isExternalStorageTreeUri(delivery.treeUri)

        for (item in delivery.contentFiles) {
            val origExt = extensionLower(item.relPath)
            val notePayload = item.notePayload
            if (notePayload != null) {
                val ext = origExt ?: "md"
                val partName = String.format(Locale.ROOT, "c_%02d.%s", nextIndex, ext)
                val bytes = notePayload.toByteArray(Charsets.UTF_8)
                val hash = sha256Hex(bytes)
                out.add(
                    StagedPartPayload(
                        eventId = item.eventId,
                        partName = partName,
                        contentHash = hash,
                        mediaType = mediaTypeForPartName(partName),
                        byteLength = bytes.size.toLong(),
                        openStream = { ByteArrayInputStream(bytes) },
                    ),
                )
                nextIndex++
            } else if (item.needsImageConvert) {
                requireStillWaiting(delivery)
                val rawFile = File(stageDir, "raw_$nextIndex.${origExt ?: "img"}")
                val copiedHash = fs.copyToFileAndHash(
                    delivery.treeUri,
                    item.documentId,
                    item.relPath,
                    rawFile,
                    maxContentBytes,
                )
                if (copiedHash == null ||
                    (item.contentHash != null &&
                        item.contentHash != copiedHash &&
                        !(item.kind == FileKind.PHOTO &&
                            isLocalExternal &&
                            photoStatMatchesQueuedEvent(delivery, item.eventId, item.documentId, item.relPath)))
                ) {
                    throw IOException("folder item changed before staging")
                }
                stagedSourceHashes[item.eventId] = copiedHash
                run {
                    val outExt = if (item.kind == FileKind.SCREENSHOT) "png" else "jpg"
                    val partName = String.format(Locale.ROOT, "c_%02d.%s", nextIndex, outExt)
                    val converted = File(stageDir, partName)
                    val ok = FolderImageConverter.convert(
                        sourceFile = rawFile,
                        extension = origExt.orEmpty(),
                        kind = item.kind,
                        targetFile = converted,
                        maxPixels = maxImagePixels,
                    )
                    rawFile.delete()
                    if (ok && converted.isFile && converted.length() > 0L) {
                        val hash = sha256Hex(converted.readBytes())
                        out.add(
                            StagedPartPayload(
                                eventId = item.eventId,
                                partName = partName,
                                contentHash = hash,
                                mediaType = mediaTypeForPartName(partName),
                                byteLength = converted.length(),
                                openStream = { FileInputStream(converted) },
                            ),
                        )
                        nextIndex++
                    } else {
                        converted.delete()
                    }
                }
            } else {
                requireStillWaiting(delivery)
                val ext = origExt ?: "bin"
                val partName = String.format(Locale.ROOT, "c_%02d.%s", nextIndex, ext)
                val staged = File(stageDir, partName)
                val hash = fs.copyToFileAndHash(
                    delivery.treeUri,
                    item.documentId,
                    item.relPath,
                    staged,
                    maxContentBytes,
                )
                if (hash == null ||
                    (item.contentHash != null &&
                        item.contentHash != hash &&
                        !(item.kind == FileKind.PHOTO &&
                            isLocalExternal &&
                            photoStatMatchesQueuedEvent(delivery, item.eventId, item.documentId, item.relPath)))
                ) {
                    throw IOException("folder item changed before staging")
                }
                stagedSourceHashes[item.eventId] = hash
                run {
                    out.add(
                        StagedPartPayload(
                            eventId = item.eventId,
                            partName = partName,
                            contentHash = hash,
                            mediaType = mediaTypeForPartName(partName),
                            byteLength = staged.length(),
                            openStream = { FileInputStream(staged) },
                        ),
                    )
                    nextIndex++
                }
            }
        }
        return out
    }

    private fun refreshFacetsAsync() {
        if (switchesUnreadable()) return
        val opener = openLiveClient ?: return
        try {
            networkExecutor.execute {
                val client = runCatching { opener() }.getOrNull() ?: return@execute
                try {
                    val caps = runCatching { fetchFolderCapabilities(client) }.getOrNull()
                    if (caps?.folder != null) capability = caps.folder
                    if (caps?.folderPhotos != null) {
                        folderPhotosCapability = caps.folderPhotos
                        checks.submit {
                            engine.setJournalSupportsFolderPhotos(caps.folderPhotos)
                            publishLocked()
                        }
                    }
                    if (caps?.folder == false) {
                        facetsState = FacetsAvailability.UNAVAILABLE
                        checks.submit { publishLocked() }
                        return@execute
                    }
                    when (val sup = runCatching { fetchFolderSupported(client) }.getOrNull()) {
                        is SupportedFetchResult.Loaded -> checks.submit { engine.updateSupported(sup.supported) }
                        else -> Unit
                    }
                    when (val res = runCatching { fetchFolderFacets(client) }.getOrNull()) {
                        is FacetsFetchResult.Loaded -> {
                            facets = res.facets
                            facetsState = if (res.facets.isEmpty()) FacetsAvailability.EMPTY else FacetsAvailability.LOADED
                        }
                        else -> {
                            if (facets.isEmpty()) facetsState = FacetsAvailability.UNAVAILABLE
                        }
                    }
                    checks.submit { publishLocked() }
                } finally {
                    (client as? Closeable)?.let { runCatching { it.close() } }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Session was closed.
        }
    }

    private fun requestJournalEstimateAsync(
        folderId: String,
        span: FolderSpan,
        expectedMode: FolderMode,
    ) {
        if (switchesUnreadable()) return
        val opener = openLiveClient ?: return
        try {
            networkExecutor.execute {
                val client = runCatching { opener() }.getOrNull() ?: return@execute
                try {
                    val caps = runCatching { fetchFolderCapabilities(client) }.getOrNull()
                    if (caps?.folder != null) capability = caps.folder
                    if (caps?.folderPhotos != null) folderPhotosCapability = caps.folderPhotos
                    if (caps?.folder == false) {
                        checks.submit {
                            if (caps.folderPhotos != null) {
                                engine.setJournalSupportsFolderPhotos(caps.folderPhotos)
                            }
                            publishLocked()
                        }
                        return@execute
                    }
                    // Always derive estimate items from live engine state + current capability right
                    // before sending, so an intervening refreshFacetsAsync capability flip can never
                    // submit stale items, and vanished/superseded setup is skipped cleanly.
                    val effectiveItems = checks.blocking(10) {
                        if (caps?.folderPhotos != null) {
                            engine.setJournalSupportsFolderPhotos(caps.folderPhotos)
                        }
                        val current = engine.folderById(folderId)
                        if (current == null ||
                            current.selectedSpan != span ||
                            (expectedMode == FolderMode.SETTING_UP && current.mode != FolderMode.SETTING_UP)
                        ) {
                            publishLocked()
                            return@blocking null
                        }
                        val refreshed = previewLocked(folderId, span)
                        publishLocked()
                        refreshed?.second
                    } ?: return@execute
                    when (val res = runCatching { fetchFolderEstimate(client, folderId, effectiveItems) }.getOrNull()) {
                        is EstimateFetchResult.Loaded -> {
                            checks.submit {
                                engine.setJournalEstimate(folderId, span, res.estimate)
                                publishLocked()
                            }
                        }
                        else -> Unit
                    }
                } finally {
                    (client as? Closeable)?.let { runCatching { it.close() } }
                }
            }
        } catch (_: RejectedExecutionException) {
            // Session was closed.
        }
    }

    private fun runCheck(signal: CancellationSignal, fromBackground: Boolean) {
        if (switchesUnreadable()) {
            publishLocked()
            return
        }
        activeSignal.set(signal)
        try {
            if (wantsLooks()) {
                engine.scanAll()
                if (hasPendingWorkToQueueLocked()) {
                    onQueued()
                }
            }
            if (fromBackground) {
                lastBackgroundCheckMs = clock.nowMs()
            }
            publishLocked()
            if (!workerCheckRunning.get()) {
                schedulePendingPhotoProbesAsync()
            }
        } finally {
            activeSignal.set(null)
        }
    }

    private fun hasPendingWorkToQueueLocked(): Boolean =
        engine.hasReadyDelivery(ownerStopped()) || engine.hasPendingPhotoSyncWork(ownerStopped())

    private fun hasTrackedFolders(): Boolean =
        engine.hasPendingPhotoTurnOffs() || engine.folderRecords().any {
            it.mode == FolderMode.ON || it.mode == FolderMode.PAUSED ||
                (it.mode == FolderMode.SETTING_UP && (it.pending.isNotEmpty() || it.files.values.any { file -> file.pendingRevisionSaveMs != null }))
        }

    /** What couldn't be saved is tried again at a look, also when the only folder is off by now. */
    private fun wantsLooks(): Boolean = !switchesUnreadable() && (hasTrackedFolders() || engine.owesLook)

    private fun releaseRemovedLocked() {
        if (engine.isListUnsaved) return
        for (tree in removedTrees) {
            if (engine.folderRecords().none { it.treeUri == tree }) {
                checks.releaseIfUnused(Uri.parse(tree), saf, mayReleaseTree)
                fs.forgetTree(tree)
            }
        }
        removedTrees.clear()
    }

    private fun syncRegistryWishLocked() {
        if (switchesUnreadable()) return
        val records = engine.folderRecords()
        when {
            records.isEmpty() -> clearWish()
            records.any { it.mode == FolderMode.ON || it.mode == FolderMode.PAUSED } -> {
                if (!wishOn()) setEnabled(true)
            }
            records.all { it.mode == FolderMode.OFF } -> {
                if (wishOn()) setEnabled(false)
            }
            else -> Unit
        }
    }

    private fun localDeviceName(): String =
        Build.MODEL?.trim()?.takeIf { it.isNotEmpty() }?.take(64) ?: "Android"

    private fun publishLocked() {
        releaseRemovedLocked()
        // What a look left for a waiting choice comes after that one.
        if (engine.takeCutShortLook()) checks.submit { checks.checkNow() }
        val owesLook = engine.owesLook
        if (owesLook != owedLook) {
            owedLook = owesLook
            checks.reschedule()
        }
        val appPaused = ownerStopped()
        val summaries = engine.summaries(appPaused)
        val pending = engine.pendingCount() + engine.pendingPhotoWantedCount()
        waitingSnapshot = engine.waitingSnapshot()
        ui = FoldersUi(
            folders = summaries,
            facets = facets,
            facetsState = facetsState,
            capability = capability,
            folderPhotosCapability = folderPhotosCapability,
            pickerNotice = pickerNotice,
            checking = checking,
            pendingCount = pending,
            newlyAddedFolderId = newlyAddedFolderId,
            lastBackgroundCheckMs = lastBackgroundCheckMs,
            isChoiceUnsaved = engine.hasUnsavedChoice,
            isAddRefused = isAddRefused && !engine.isListUsable,
        )
        listener?.invoke()
        onChanged()
    }
}
