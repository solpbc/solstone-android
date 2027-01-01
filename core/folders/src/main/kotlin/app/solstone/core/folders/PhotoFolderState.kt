// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.TreeMap
import java.util.TreeSet
import java.util.concurrent.atomic.AtomicLong

private const val PHOTO_STATE_SCHEMA = 1

/** Default delayed-write settling window for Android camera / HDR / in-place photo writes. */
const val DEFAULT_PHOTO_SETTLE_MS: Long = 45_000L

/** Maximum future-clock skew still treated as freshly written rather than clock-corrupted. */
private const val PHOTO_SETTLE_FUTURE_SKEW_MS: Long = 60_000L

fun isPhotoSettling(nowMs: Long, modifiedMs: Long, photoSettleMs: Long): Boolean {
    if (photoSettleMs <= 0L) return false
    return (nowMs - modifiedMs) < photoSettleMs && modifiedMs <= (nowMs + PHOTO_SETTLE_FUTURE_SKEW_MS)
}

/** Thread-safe I/O counters tracking header reads, sidecar reads, full reads, original hashes, and copy preps. */
class PhotoIoCounters {
    val headerReads = AtomicLong(0L)
    val headerBytes = AtomicLong(0L)
    val sidecarReads = AtomicLong(0L)
    val sidecarBytes = AtomicLong(0L)
    val fullReads = AtomicLong(0L)
    val originalHashes = AtomicLong(0L)
    val remoteHydrations = AtomicLong(0L)
    val previewPreparations = AtomicLong(0L)
    val originalPreparations = AtomicLong(0L)

    fun recordHeaderRead(bytes: Long) {
        headerReads.incrementAndGet()
        headerBytes.addAndGet(bytes)
    }

    fun recordSidecarRead(bytes: Long) {
        sidecarReads.incrementAndGet()
        sidecarBytes.addAndGet(bytes)
    }

    fun recordFullRead() {
        fullReads.incrementAndGet()
    }

    fun recordOriginalHash() {
        originalHashes.incrementAndGet()
    }

    fun recordRemoteHydration() {
        remoteHydrations.incrementAndGet()
    }

    fun recordPreviewPreparation() {
        previewPreparations.incrementAndGet()
    }

    fun recordOriginalPreparation() {
        originalPreparations.incrementAndGet()
    }

    fun snapshot(): PhotoIoSnapshot = PhotoIoSnapshot(
        headerReads = headerReads.get(),
        headerBytes = headerBytes.get(),
        sidecarReads = sidecarReads.get(),
        sidecarBytes = sidecarBytes.get(),
        fullReads = fullReads.get(),
        originalHashes = originalHashes.get(),
        remoteHydrations = remoteHydrations.get(),
        previewPreparations = previewPreparations.get(),
        originalPreparations = originalPreparations.get(),
    )
}

data class PhotoIoSnapshot(
    val headerReads: Long = 0L,
    val headerBytes: Long = 0L,
    val sidecarReads: Long = 0L,
    val sidecarBytes: Long = 0L,
    val fullReads: Long = 0L,
    val originalHashes: Long = 0L,
    val remoteHydrations: Long = 0L,
    val previewPreparations: Long = 0L,
    val originalPreparations: Long = 0L,
)

/** Platform-neutral metadata-only stat result for a single photo or sidecar file. */
sealed class PhotoFileStat {
    data class Present(
        val documentId: String?,
        val inodeKey: String?,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val resident: Boolean,
        val isPlaceholder: Boolean,
    ) : PhotoFileStat()

    data object Missing : PhotoFileStat()
    data object PermissionLost : PhotoFileStat()
    data object Unavailable : PhotoFileStat()
}

/** Result of bounded header (+ optional unique sidecar) inspection by the platform edge. */
sealed class PhotoEdgeMetadataResult {
    data class Extracted(
        val metadata: ExtractedPhotoMetadata,
        val sourceOriginalTrustworthy: Boolean = !metadata.gpsIfdRedacted,
        val transformReason: String? = if (metadata.gpsIfdRedacted) "android_gps_redacted" else null,
        val mediaLocationAccessHeld: Boolean = sourceOriginalTrustworthy,
    ) : PhotoEdgeMetadataResult()

    data object Excluded : PhotoEdgeMetadataResult()
    data object CloudOnly : PhotoEdgeMetadataResult()
    data object NotSupportedStill : PhotoEdgeMetadataResult()
    data object Unavailable : PhotoEdgeMetadataResult()
}

/** Failure modes when preparing pixels for a leased wanted item. */
sealed class PhotoPrepareFailure {
    data object Missing : PhotoPrepareFailure()
    data object PermissionLost : PhotoPrepareFailure()
    data object CloudWaiting : PhotoPrepareFailure()
    data object RevisionChanged : PhotoPrepareFailure()
    data class DecodeFailed(val detail: String) : PhotoPrepareFailure()
    data object ExceedsMaxBytes : PhotoPrepareFailure()
    data class Unavailable(val detail: String) : PhotoPrepareFailure()
}

sealed class PhotoEdgeResult<out T> {
    data class Ok<T>(val value: T) : PhotoEdgeResult<T>()
    data class Err(val failure: PhotoPrepareFailure) : PhotoEdgeResult<Nothing>()
}

/** Outcome of hashing a selected original photo on the upload path. */
sealed class PhotoHashOutcome {
    data class Trusted(val sha256: String, val byteLength: Long) : PhotoHashOutcome()
    data class Transformed(val transformReason: String) : PhotoHashOutcome()
}

/** Streaming upload payload: small previews stay in memory; originals stream from a staged temp file. */
sealed class PreparedPhotoPayload : Closeable {
    abstract val byteLength: Long
    abstract fun openStream(): InputStream

    class InMemory(val bytes: ByteArray) : PreparedPhotoPayload() {
        override val byteLength: Long get() = bytes.size.toLong()
        override fun openStream(): InputStream = ByteArrayInputStream(bytes)
        override fun close() {}
    }

    class StagedFile(
        val file: File,
        override val byteLength: Long,
        private val deleteOnClose: Boolean = true,
    ) : PreparedPhotoPayload() {
        override fun openStream(): InputStream = FileInputStream(file)
        override fun close() {
            if (deleteOnClose) {
                runCatching { file.delete() }
            }
        }
    }
}

data class StagedOriginalResult(
    val payload: PreparedPhotoPayload,
    val originalSha256: String?,
    val transformReason: String? = null,
)

/** Platform photo edge abstraction: SAF + ImageDecoder on Android, fakes in pure-JVM tests. */
interface PhotoEdge {
    fun inspectMetadata(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sidecarDocId: String?,
        sidecarRelPath: String?,
        sidecarState: SidecarPairingState,
        allowRemote: Boolean,
    ): PhotoEdgeMetadataResult

    fun statPhoto(
        treeUri: String,
        documentId: String?,
        relPath: String,
    ): PhotoFileStat

    fun hashAccessibleOriginal(
        treeUri: String,
        documentId: String?,
        relPath: String,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<PhotoHashOutcome>

    fun preparePreview512(
        treeUri: String,
        documentId: String?,
        relPath: String,
        maxEdge: Int,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<ByteArray>

    fun stageOriginalForUpload(
        treeUri: String,
        documentId: String?,
        relPath: String,
        targetFile: File,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<StagedOriginalResult>

    /**
     * Live check of whether SAF reads under [treeUri] are currently proven unredacted.
     * Defaults fail-closed (`false`); implementations with verified original-byte access override it.
     */
    fun safOriginalProvenNow(treeUri: String): Boolean = false
}

data class WalkedPhotoFile(
    val relPath: String,
    val documentId: String?,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val resident: Boolean,
    val isPlaceholder: Boolean,
    val isScreenshot: Boolean,
    val extension: String?,
    val settling: Boolean = false,
)

data class PhotoMetadataProbeRequest(
    val relPath: String,
    val documentId: String?,
    val sidecarDocId: String?,
    val sidecarPath: String?,
    val sidecarState: SidecarPairingState,
    val sidecarSig: Pair<Long, Long>?,
    val sizeBytes: Long,
    val mtimeMs: Long,
    val resident: Boolean,
)

data class PhotoMetadataProbeResult(
    val request: PhotoMetadataProbeRequest,
    val outcome: PhotoEdgeMetadataResult,
)

/**
 * The id a file keeps when it is renamed. Many providers, the usual one for phone storage among them,
 * use its path instead, which says nothing about where it went.
 */
private fun lastingIdOf(documentId: String?, relPath: String): String? =
    documentId?.takeUnless { it == relPath || it.endsWith("/$relPath") || it.endsWith(":$relPath") }

private val WalkedPhotoFile.lastingId: String? get() = lastingIdOf(documentId, relPath)

/** A photo that was in the folder when photo choices were turned on, so it stays out of them. */
data class PreOptInEntry(
    val relPath: String,
    val documentId: String? = null,
    /** 0 for one that couldn't be read yet. */
    val sizeBytes: Long = 0L,
    val modifiedMs: Long = 0L,
    /** It isn't in the folder now. Its name is free, but it stays out if it comes back as it was. */
    val isGone: Boolean = false,
) {
    val lastingId: String? get() = lastingIdOf(documentId, relPath)

    fun isAsWas(file: WalkedPhotoFile): Boolean =
        sizeBytes <= 0L || (sizeBytes == file.sizeBytes && modifiedMs == file.mtimeMs)

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "rel_path" to relPath,
        "size_bytes" to sizeBytes,
        "modified_ms" to modifiedMs,
    ).apply {
        documentId?.let { put("document_id", it) }
        if (isGone) put("gone", true)
    }

    companion object {
        fun of(file: WalkedPhotoFile): PreOptInEntry =
            PreOptInEntry(file.relPath, file.documentId, file.sizeBytes, file.mtimeMs)

        fun fromJson(raw: Any?): PreOptInEntry? {
            val map = asJsonMap(raw) ?: return null
            val rel = asJsonString(map["rel_path"]) ?: return null
            return PreOptInEntry(
                relPath = rel,
                documentId = asJsonString(map["document_id"]),
                sizeBytes = asJsonLong(map["size_bytes"]) ?: 0L,
                modifiedMs = asJsonLong(map["modified_ms"]) ?: 0L,
                isGone = asJsonBoolean(map["gone"]) ?: false,
            )
        }
    }
}

data class TrackedPhotoItem(
    val candidateId: String,
    var relPath: String,
    var documentId: String? = null,
    var sizeBytes: Long,
    var mtimeMs: Long,
    var sidecarPath: String? = null,
    var sidecarDocId: String? = null,
    var sidecarSig: Pair<Long, Long>? = null,
    var revision: String,
    var edited: Boolean = false,
    var candidate: FolderPhotoCandidate,
    var syncedRevision: String? = null,
    var syncedRelPath: String? = null,
    var syncedAvailability: CloudAvailability? = null,
    var deferredPostOptIn: Boolean = false,
    var reprobeRequired: Boolean = false,
    var transformReason: String? = null,
    var probedWithoutMediaLocation: Boolean = false,
    var metadataDirty: Boolean = false,
) {
    fun deepCopy(): TrackedPhotoItem = copy()

    fun toJsonMap(): Map<String, Any?> = linkedMapOf<String, Any?>(
        "candidate_id" to candidateId,
        "rel_path" to relPath,
        "size_bytes" to sizeBytes,
        "mtime_ms" to mtimeMs,
        "revision" to revision,
        "edited" to edited,
        "candidate" to candidate.toJsonMap(),
        "deferred_post_opt_in" to deferredPostOptIn,
        "probed_without_media_location" to probedWithoutMediaLocation,
    ).apply {
        documentId?.let { put("document_id", it) }
        sidecarPath?.let { put("sidecar_path", it) }
        sidecarDocId?.let { put("sidecar_doc_id", it) }
        sidecarSig?.let { (sz, mt) -> put("sidecar_sig", listOf(sz, mt)) }
        syncedRevision?.let { put("synced_revision", it) }
        syncedRelPath?.let { put("synced_rel_path", it) }
        syncedAvailability?.let { put("synced_availability", it.wire) }
        if (reprobeRequired) put("reprobe_required", true)
        transformReason?.let { put("transform_reason", it) }
        if (metadataDirty) put("metadata_dirty", true)
    }

    companion object {
        fun fromJson(raw: Any?): TrackedPhotoItem? {
            val map = asJsonMap(raw) ?: return null
            val cid = asJsonString(map["candidate_id"]) ?: return null
            val rel = asJsonString(map["rel_path"]) ?: return null
            val size = asJsonLong(map["size_bytes"]) ?: return null
            val mtime = asJsonLong(map["mtime_ms"]) ?: return null
            val rev = asJsonString(map["revision"]) ?: return null
            val cand = FolderPhotoCandidate.fromJson(map["candidate"]) ?: return null
            val sigList = asJsonList(map["sidecar_sig"])
            val sidecarSig = if (sigList != null && sigList.size == 2) {
                val s0 = asJsonLong(sigList[0])
                val s1 = asJsonLong(sigList[1])
                if (s0 != null && s1 != null) s0 to s1 else null
            } else {
                null
            }
            val transformReason = asJsonString(map["transform_reason"])
            val probedWithoutMediaLocation = asJsonBoolean(map["probed_without_media_location"])
                ?: (transformReason == "android_saf_unverified_original" || transformReason == "android_gps_redacted")
            return TrackedPhotoItem(
                candidateId = cid,
                relPath = rel,
                documentId = asJsonString(map["document_id"]),
                sizeBytes = size,
                mtimeMs = mtime,
                sidecarPath = asJsonString(map["sidecar_path"]),
                sidecarDocId = asJsonString(map["sidecar_doc_id"]),
                sidecarSig = sidecarSig,
                revision = rev,
                edited = asJsonBoolean(map["edited"]) ?: false,
                candidate = cand,
                syncedRevision = asJsonString(map["synced_revision"]),
                syncedRelPath = asJsonString(map["synced_rel_path"]),
                syncedAvailability = map["synced_availability"]?.let { CloudAvailability.fromWire(asJsonString(it)) },
                deferredPostOptIn = asJsonBoolean(map["deferred_post_opt_in"]) ?: false,
                reprobeRequired = asJsonBoolean(map["reprobe_required"]) ?: false,
                transformReason = transformReason,
                probedWithoutMediaLocation = probedWithoutMediaLocation,
                metadataDirty = asJsonBoolean(map["metadata_dirty"]) ?: false,
            )
        }
    }
}

/**
 * Persisted pending wanted lease bound to the exact acknowledged local file revision
 * (`syncedRevision`) in effect when the lease was recorded.
 */
data class PendingWantedLease(
    val item: CollectionWantedItem,
    var boundRevision: String? = null,
) {
    fun deepCopy(): PendingWantedLease = copy()

    fun toJsonMap(): Map<String, Any?> = LinkedHashMap<String, Any?>(item.toJsonMap()).apply {
        boundRevision?.let { put("bound_revision", it) }
    }

    companion object {
        fun fromJson(raw: Any?): PendingWantedLease? {
            val map = asJsonMap(raw) ?: return null
            val item = CollectionWantedItem.fromJson(map) ?: return null
            return PendingWantedLease(
                item = item,
                boundRevision = asJsonString(map["bound_revision"]),
            )
        }
    }
}

fun buildPhotoRevision(sizeBytes: Long, mtimeMs: Long, sidecarSig: Pair<Long, Long>?): String =
    if (sidecarSig != null) {
        "sz:$sizeBytes:mt:$mtimeMs:xmp:${sidecarSig.first}:${sidecarSig.second}"
    } else {
        "sz:$sizeBytes:mt:$mtimeMs"
    }

private fun revisionMatchesImageFile(rev: String, sizeBytes: Long, mtimeMs: Long): Boolean {
    val prefix = "sz:$sizeBytes:mt:$mtimeMs"
    return rev == prefix || (rev.startsWith(prefix) && rev.substring(prefix.length).startsWith(":xmp:"))
}

/** Result of preparing one leased [CollectionWantedItem] for upload or non-copy report. */
sealed class WantedPreparationOutcome {
    data object NeedsCollectionHydration : WantedPreparationOutcome()
    data object HoldOffline : WantedPreparationOutcome()
    data class HoldSettling(val settleAtMs: Long) : WantedPreparationOutcome()
    data class Upload(
        val filename: String,
        val payload: PreparedPhotoPayload,
        val metaPhoto: MetaPhotoUpload,
        val capturedAt: String?,
    ) : WantedPreparationOutcome()

    data class NonCopy(val report: WantedNonCopyReport) : WantedPreparationOutcome()
}

/**
 * Lifecycle of initial pre-confirm setup choices (`keep_originals`, `facet`) that travel
 * only on initial `scan/start` — never on automatic `configure` or steady-state rescans.
 */
enum class InitialSetupSeedState(val wire: String) {
    /** No pending initial setup seed (legacy migrated folders, completed initial setup, steady state). */
    NONE("none"),

    /** Fresh setup choices have not yet been attempted on `scan/start`. */
    PENDING("pending"),

    /**
     * An initial `scan/start` carrying nondefault setup choices was durably marked in-flight
     * before wire send and has not yet recorded a 200 OK reply. Before retrying `scan/start`,
     * probe read-only `POST /status(source_enabled = false)` once: `ready_to_set_up`/`never_set_up`
     * recovers [PENDING]; any saved or turned-off state clears to [NONE] without replaying setup.
     */
    RECONCILE("reconcile");

    companion object {
        fun fromWire(raw: String?): InitialSetupSeedState = when (raw) {
            PENDING.wire -> PENDING
            RECONCILE.wire -> RECONCILE
            else -> NONE
        }
    }
}

/**
 * Durable per-folder photo synchronization state persisted under `folders/photos/<folder_id>.json`.
 * Holds ZERO journal identity: `runtimeCollection`, `lastStatus`, `retryAfterMs`, and
 * `lastReportedAccess` are strictly transient and never written to disk.
 */
class PhotoFolderState(
    var schema: Int = PHOTO_STATE_SCHEMA,
    var nextSeq: Long = 1L,
    val items: TreeMap<String, TrackedPhotoItem> = TreeMap(),
    val rejectedHeaders: TreeMap<String, Pair<Long, Long>> = TreeMap(),
    val preOptInExcluded: MutableList<PreOptInEntry> = ArrayList(),
    /** What the folder already held isn't fully known yet, so every photo seen is held out. */
    var inventoryOwed: Boolean = false,
    var scanCompleted: Boolean = false,
    var needsFullScan: Boolean = true,
    var walkPending: Boolean = false,
    var bootstrapZeroScanPending: Boolean = false,
    var activateNextScan: Boolean = false,
    var initialSeedState: InitialSetupSeedState = InitialSetupSeedState.NONE,
    var interpretationDirty: Boolean = false,
    var keepOriginalsDirty: Boolean = false,
    var pauseDirty: Boolean = false,
    var facetDirty: Boolean = false,
    var pendingInitialRange: RangeSpec? = null,
    var pendingRange: RangeSpec? = null,
    var pendingWidenRange: RangeSpec? = null,
    val pendingRemovedIds: TreeSet<String> = TreeSet(),
    val pendingWanted: TreeMap<String, PendingWantedLease> = TreeMap(),
    val attentionWantedRevisions: TreeMap<String, String> = TreeMap(),
    var recognizedExport: RecognizedExportHint? = null,
    var historyOptedIn: Boolean = false,
    var awaitingInitialRange: Boolean = false,
    val uncoveredSoftwarePrefixes: TreeSet<String> = TreeSet(),
    // Strictly transient runtime-only state (never written to disk):
    var runtimeCollection: PhotoCollectionRef? = null,
    var lastStatus: PhotoCollectionStatus? = null,
    var journalPaused: Boolean = false,
    var retryAfterMs: Long? = null,
    var settleHoldUntilMs: Long? = null,
    var lastReportedAccess: Pair<String, String?>? = null,
    var statusRefreshPending: Boolean = false,
    var scanVersion: Long = 0L,
    var interpretationVersion: Long = 0L,
    var keepOriginalsVersion: Long = 0L,
    var pauseVersion: Long = 0L,
    var facetVersion: Long = 0L,
) {
    fun hasPendingConfigure(): Boolean =
        pendingInitialRange == RangeSpec.none() ||
            pendingRange != null ||
            pendingWidenRange != null ||
            interpretationDirty ||
            keepOriginalsDirty ||
            pauseDirty ||
            facetDirty

    val configDirty: Boolean
        get() = hasPendingConfigure()

    fun deepCopy(): PhotoFolderState = PhotoFolderState(
        schema = schema,
        nextSeq = nextSeq,
        items = TreeMap<String, TrackedPhotoItem>().apply {
            items.forEach { (k, v) -> put(k, v.deepCopy()) }
        },
        rejectedHeaders = TreeMap(rejectedHeaders),
        preOptInExcluded = ArrayList(preOptInExcluded),
        inventoryOwed = inventoryOwed,
        scanCompleted = scanCompleted,
        needsFullScan = needsFullScan,
        walkPending = walkPending,
        bootstrapZeroScanPending = bootstrapZeroScanPending,
        activateNextScan = activateNextScan,
        initialSeedState = initialSeedState,
        interpretationDirty = interpretationDirty,
        keepOriginalsDirty = keepOriginalsDirty,
        pauseDirty = pauseDirty,
        facetDirty = facetDirty,
        pendingInitialRange = pendingInitialRange,
        pendingRange = pendingRange,
        pendingWidenRange = pendingWidenRange,
        pendingRemovedIds = TreeSet(pendingRemovedIds),
        pendingWanted = TreeMap<String, PendingWantedLease>().apply {
            pendingWanted.forEach { (k, v) -> put(k, v.deepCopy()) }
        },
        attentionWantedRevisions = TreeMap(attentionWantedRevisions),
        recognizedExport = recognizedExport,
        historyOptedIn = historyOptedIn,
        awaitingInitialRange = awaitingInitialRange,
        uncoveredSoftwarePrefixes = TreeSet(uncoveredSoftwarePrefixes),
        runtimeCollection = runtimeCollection,
        lastStatus = lastStatus,
        journalPaused = journalPaused,
        retryAfterMs = retryAfterMs,
        settleHoldUntilMs = settleHoldUntilMs,
        lastReportedAccess = lastReportedAccess,
        statusRefreshPending = statusRefreshPending,
        scanVersion = scanVersion,
        interpretationVersion = interpretationVersion,
        keepOriginalsVersion = keepOriginalsVersion,
        pauseVersion = pauseVersion,
        facetVersion = facetVersion,
    )

    fun toJsonText(): String {
        val root = linkedMapOf<String, Any?>(
            "schema" to schema,
            "next_seq" to nextSeq,
            "items" to items.mapValues { it.value.toJsonMap() },
            "scan_completed" to scanCompleted,
            "needs_full_scan" to needsFullScan,
            "walk_pending" to walkPending,
            "bootstrap_zero_scan_pending" to bootstrapZeroScanPending,
            "config_dirty" to hasPendingConfigure(),
        )
        if (activateNextScan) root["activate_next_scan"] = true
        if (initialSeedState != InitialSetupSeedState.NONE) {
            root["initial_seed_state"] = initialSeedState.wire
        }
        if (interpretationDirty) root["interpretation_dirty"] = true
        if (keepOriginalsDirty) root["keep_originals_dirty"] = true
        if (pauseDirty) root["pause_dirty"] = true
        if (facetDirty) root["facet_dirty"] = true
        if (rejectedHeaders.isNotEmpty()) {
            root["rejected_headers"] = rejectedHeaders.mapValues { listOf(it.value.first, it.value.second) }
        }
        if (preOptInExcluded.isNotEmpty()) {
            root["pre_opt_in_excluded"] = preOptInExcluded.map { it.toJsonMap() }
        }
        if (inventoryOwed) root["inventory_owed"] = true
        pendingInitialRange?.let { root["pending_initial_range"] = it.toJsonValue() }
        pendingRange?.let {
            root["pending_range"] = it.toJsonValue()
            root["pending_range_explicit"] = true
        }
        pendingWidenRange?.let { root["pending_widen_range"] = it.toJsonValue() }
        if (pendingRemovedIds.isNotEmpty()) {
            root["pending_removed_ids"] = pendingRemovedIds.toList()
        }
        if (pendingWanted.isNotEmpty()) {
            root["pending_wanted"] = pendingWanted.mapValues { it.value.toJsonMap() }
        }
        if (attentionWantedRevisions.isNotEmpty()) {
            root["refused_wanted_revisions"] = LinkedHashMap(attentionWantedRevisions)
        }
        recognizedExport?.let { root["recognized_export"] = it.toJsonMap() }
        if (historyOptedIn) root["history_opted_in"] = true
        if (awaitingInitialRange) root["awaiting_initial_range"] = true
        if (uncoveredSoftwarePrefixes.isNotEmpty()) {
            root["uncovered_software_prefixes"] = uncoveredSoftwarePrefixes.toList()
        }
        return toJson(root)
    }

    fun saveToFile(file: File, onWrite: ((File, Boolean) -> Unit)? = null): Boolean =
        replaceFile(file, fsync = true, onWrite = onWrite) { toJsonText() }

    private fun allocCandidateId(): String {
        val id = "fp-$nextSeq"
        nextSeq += 1L
        return id
    }

    /**
     * Configure an existing folder opting into the shared photo path prospectively without
     * bringing in pre-existing files. Unless [complete] says that [existing] is all of them, every
     * photo seen is held out until one look has seen the whole folder.
     */
    fun optInExistingFolder(
        existing: Iterable<PreOptInEntry>,
        complete: Boolean = true,
        paused: Boolean = false,
    ) {
        inventoryOwed = !complete
        val known = existing.distinctBy { it.relPath }
        preOptInExcluded.clear()
        preOptInExcluded.addAll(known)
        items.clear()
        pendingRemovedIds.clear()
        pendingWanted.clear()
        attentionWantedRevisions.clear()
        scanCompleted = false
        needsFullScan = true
        walkPending = false
        bootstrapZeroScanPending = true
        activateNextScan = true
        initialSeedState = InitialSetupSeedState.PENDING
        interpretationDirty = false
        keepOriginalsDirty = false
        pauseDirty = paused
        facetDirty = false
        pendingInitialRange = RangeSpec.none()
        pendingRange = null
        pendingWidenRange = null
        historyOptedIn = false
        awaitingInitialRange = false
        uncoveredSoftwarePrefixes.clear()
        runtimeCollection = null
        lastStatus = null
        journalPaused = false
        retryAfterMs = null
        settleHoldUntilMs = null
        lastReportedAccess = null
        statusRefreshPending = false
        scanVersion += 1L
        interpretationVersion += 1L
        keepOriginalsVersion += 1L
        pauseVersion += 1L
        facetVersion += 1L
    }

    /**
     * Releases pre-opt-in exclusions for a metadata-only full scan while keeping the photo
     * range at automatic `initial_range = none` if uninitialized, so the journal populates
     * `history_estimates` without selecting or copying older photos (preserving
     * `prospective_arrival_ids` for post-opt-in arrivals).
     */
    fun scanOlderPhotos() {
        preOptInExcluded.clear()
        inventoryOwed = false
        bootstrapZeroScanPending = false
        awaitingInitialRange = false
        uncoveredSoftwarePrefixes.clear()
        items.values.forEach { it.deferredPostOptIn = false }
        needsFullScan = true
        walkPending = true
        if (!scanCompleted && pendingRange == null) {
            pendingInitialRange = RangeSpec.none()
        }
        pendingWidenRange = null
        scanVersion += 1L
    }

    fun unlockHistory(range: RangeSpec) {
        preOptInExcluded.clear()
        inventoryOwed = false
        bootstrapZeroScanPending = false
        awaitingInitialRange = false
        uncoveredSoftwarePrefixes.clear()
        items.values.forEach { it.deferredPostOptIn = false }
        needsFullScan = true
        walkPending = true
        pendingInitialRange = null
        val journalHasChosenRange = scanCompleted && (lastStatus == null || lastStatus!!.hasChosenRange())
        if (journalHasChosenRange) {
            pendingRange = null
            pendingWidenRange = range
        } else {
            pendingRange = range
            pendingWidenRange = null
        }
        scanVersion += 1L
    }

    fun setInitialRange(range: RangeSpec) {
        bootstrapZeroScanPending = false
        awaitingInitialRange = false
        uncoveredSoftwarePrefixes.clear()
        needsFullScan = true
        walkPending = true
        pendingInitialRange = null
        pendingRange = range
        pendingWidenRange = null
        scanVersion += 1L
    }

    fun restartSetup() {
        scanCompleted = false
        needsFullScan = true
        walkPending = true
        bootstrapZeroScanPending = false
        activateNextScan = false
        initialSeedState = InitialSetupSeedState.NONE
        interpretationDirty = false
        keepOriginalsDirty = false
        pauseDirty = false
        facetDirty = false
        pendingInitialRange = RangeSpec.none()
        pendingRange = null
        pendingWidenRange = null
        pendingRemovedIds.clear()
        pendingWanted.clear()
        attentionWantedRevisions.clear()
        historyOptedIn = false
        awaitingInitialRange = false
        uncoveredSoftwarePrefixes.clear()
        runtimeCollection = null
        lastStatus = null
        journalPaused = false
        retryAfterMs = null
        settleHoldUntilMs = null
        lastReportedAccess = null
        statusRefreshPending = false
        scanVersion += 1L
        interpretationVersion += 1L
        keepOriginalsVersion += 1L
        pauseVersion += 1L
        facetVersion += 1L
        for (item in items.values) {
            item.syncedRevision = null
            item.syncedRelPath = null
            item.syncedAvailability = null
            item.reprobeRequired = false
            item.metadataDirty = false
        }
    }

    fun resetForTurnOffCompleted() {
        scanCompleted = false
        needsFullScan = true
        walkPending = true
        bootstrapZeroScanPending = false
        activateNextScan = false
        initialSeedState = InitialSetupSeedState.NONE
        interpretationDirty = false
        keepOriginalsDirty = false
        pauseDirty = false
        facetDirty = false
        pendingInitialRange = null
        pendingRange = null
        pendingWidenRange = null
        pendingRemovedIds.clear()
        pendingWanted.clear()
        attentionWantedRevisions.clear()
        historyOptedIn = false
        awaitingInitialRange = false
        uncoveredSoftwarePrefixes.clear()
        runtimeCollection = null
        lastStatus = null
        journalPaused = false
        retryAfterMs = null
        settleHoldUntilMs = null
        lastReportedAccess = null
        statusRefreshPending = false
        scanVersion += 1L
        interpretationVersion += 1L
        keepOriginalsVersion += 1L
        pauseVersion += 1L
        facetVersion += 1L
        for (item in items.values) {
            item.syncedRevision = null
            item.syncedRelPath = null
            item.syncedAvailability = null
            item.reprobeRequired = false
            item.metadataDirty = false
        }
    }

    fun hydrateCollection(collection: PhotoCollectionRef) {
        if (runCatching { collection.validate() }.isSuccess) {
            runtimeCollection = collection
        }
    }

    fun hydrateStatus(status: PhotoCollectionStatus) {
        hydrateCollection(status.collection)
        lastStatus = status
        historyOptedIn = status.isPhotoHistoryOptedIn()
        awaitingInitialRange = status.substate == "choose" || status.substate == "awaiting_range"
        statusRefreshPending = false
        when (status.state) {
            PhotoCollectionState.PAUSED -> journalPaused = true
            PhotoCollectionState.ON,
            PhotoCollectionState.OFF,
            PhotoCollectionState.READY_TO_SET_UP -> journalPaused = false
            PhotoCollectionState.SETTING_UP,
            PhotoCollectionState.NEEDS_ATTENTION,
            PhotoCollectionState.UNAVAILABLE -> Unit
        }
        if (status.state == PhotoCollectionState.OFF) {
            pendingWanted.clear()
            attentionWantedRevisions.clear()
        }
    }

    fun isPreOptInExcluded(relPath: String): Boolean =
        preOptInExcluded.any { it.relPath == relPath && !it.isGone }

    private fun heldOutPaths(): Set<String> =
        preOptInExcluded.filterNot { it.isGone }.mapTo(HashSet()) { it.relPath }

    /** The paths of the photos in the collection or held out of it. */
    fun knownPaths(): Set<String> = heldOutPaths() + items.values.map { it.relPath }

    fun hasHeldOutPhotoHistory(): Boolean = inventoryOwed || preOptInExcluded.any { !it.isGone }

    fun hasPhotoHistoryOptedIn(): Boolean =
        historyOptedIn || lastStatus?.isPhotoHistoryOptedIn() == true

    fun isAwaitingInitialRange(): Boolean =
        awaitingInitialRange || lastStatus?.substate == "choose" || lastStatus?.substate == "awaiting_range"

    /**
     * Unconditionally retire tracked photo candidates and wanted leases under excluded software
     * package prefixes regardless of whether the surrounding walk is complete.
     */
    fun retireSoftwarePhotos(prefixes: Collection<String>): Boolean {
        if (prefixes.isEmpty()) return false
        var changed = false
        val toRemove = items.entries
            .filter { (_, item) -> SoftwarePackages.pathUnderPrefixes(item.relPath, prefixes) }
            .map { it.key }
        for (cid in toRemove) {
            val removed = items.remove(cid) ?: continue
            pendingWanted.remove(cid)
            attentionWantedRevisions.remove(cid)
            if (removed.syncedRevision != null || removed.syncedRelPath != null) {
                pendingRemovedIds.add(cid)
            }
            changed = true
        }
        return changed
    }

    /**
     * When range is `"none"` (`!hasPhotoHistoryOptedIn`), hold newly uncovered software-package
     * photos (including unread photo paths) out BEFORE `planMetadataProbes` so 0 EXIF/header
     * probes and 0 `scan/changes` fire.
     */
    fun holdOutUncoveredSoftwarePhotos(
        photoFiles: List<WalkedPhotoFile>,
        unreadPhotos: List<String>,
        blockedPrefixes: Set<String>,
    ): Boolean {
        if (uncoveredSoftwarePrefixes.isEmpty()) return false
        var changed = false
        val existingItemPaths = items.values.mapTo(HashSet()) { it.relPath }
        val existingHeld = heldOutPaths().toMutableSet()
        for (file in photoFiles) {
            if (!SoftwarePackages.pathUnderPrefixes(file.relPath, uncoveredSoftwarePrefixes)) continue
            if (file.relPath in existingItemPaths || file.relPath in existingHeld) continue
            preOptInExcluded.add(PreOptInEntry.of(file))
            existingHeld.add(file.relPath)
            changed = true
        }
        for (relPath in unreadPhotos) {
            if (!SoftwarePackages.pathUnderPrefixes(relPath, uncoveredSoftwarePrefixes)) continue
            if (relPath in existingItemPaths || relPath in existingHeld) continue
            preOptInExcluded.add(PreOptInEntry(relPath))
            existingHeld.add(relPath)
            changed = true
        }
        val toRemove = uncoveredSoftwarePrefixes.filter { prefix ->
            blockedPrefixes.none { SoftwarePackages.prefixesOverlap(prefix, it) }
        }
        if (toRemove.isNotEmpty()) {
            uncoveredSoftwarePrefixes.removeAll(toRemove.toSet())
            changed = true
        }
        return changed
    }

    /**
     * When history is opted in (`hasPhotoHistoryOptedIn`), clear each completely listed and fully
     * probed prefix from `uncoveredSoftwarePrefixes` and arm `needsFullScan` atomically whenever
     * any uncovered package photo entered `items`.
     */
    fun completeUncoveredSoftwarePrefixes(
        blockedPrefixes: Set<String>,
        unprobedPaths: Set<String>,
        existingCandidateIdsBefore: Set<String>,
    ): Boolean {
        if (uncoveredSoftwarePrefixes.isEmpty()) return false
        var changed = false
        var uncoveredAny = false
        val toRemove = ArrayList<String>()
        for (prefix in uncoveredSoftwarePrefixes) {
            val blocked = blockedPrefixes.any { SoftwarePackages.prefixesOverlap(prefix, it) }
            val hasUnprobed = unprobedPaths.any { SoftwarePackages.pathInPrefix(it, prefix) }
            if (blocked || hasUnprobed) continue
            toRemove.add(prefix)
            val addedUnderPrefix = items.values.any { item ->
                SoftwarePackages.pathInPrefix(item.relPath, prefix) &&
                    (item.candidateId !in existingCandidateIdsBefore || item.syncedRevision == null)
            }
            if (addedUnderPrefix) {
                uncoveredAny = true
            }
        }
        if (toRemove.isNotEmpty()) {
            uncoveredSoftwarePrefixes.removeAll(toRemove.toSet())
            changed = true
        }
        if (uncoveredAny && !needsFullScan) {
            needsFullScan = true
            scanVersion += 1L
            changed = true
        }
        return changed
    }

    /** A previous partial scan may have saved only the path. Keep the identity now available
     * before admitting new photos, even when another older photo used this same name. */
    fun settleUnreadInventory(photos: List<PreOptInEntry>) {
        val tracked = items.values.mapTo(HashSet()) { it.relPath }
        val listed = photos.filterNot { it.relPath in tracked }.associateBy { it.relPath }
        val history = preOptInExcluded.mapNotNull { old ->
            val current = listed[old.relPath]
            when {
                current == null || old.isGone -> old
                current == old || (old.lastingId == null && old.sizeBytes == 0L) -> null
                else -> old.copy(isGone = true)
            }
        }
        preOptInExcluded.clear()
        preOptInExcluded.addAll(listed.values)
        preOptInExcluded.addAll(history)
        inventoryOwed = false
    }

    /** Holds out photos that are there and couldn't be read. Returns `true` if persisted state changed. */
    fun holdOutUnread(photos: List<PreOptInEntry>): Boolean {
        val known = knownPaths()
        return preOptInExcluded.addAll(photos.filter { it.relPath !in known })
    }

    fun hasItemsProbedWithoutMediaLocation(): Boolean =
        items.values.any { it.probedWithoutMediaLocation }

    /**
     * Plan bounded metadata probes for a walk WITHOUT performing any file opens.
     * Held-out photos follow their renames first, so none leaks into discovery.
     */
    fun planMetadataProbes(
        allWalkedFiles: List<WalkedPhotoFile>,
        photoFiles: List<WalkedPhotoFile>,
        allowRemote: Boolean,
        completeListing: Boolean = true,
        mediaLocationAccessNow: Boolean = false,
    ): List<PhotoMetadataProbeRequest> =
        planMetadataProbesWithChange(
            allWalkedFiles = allWalkedFiles,
            photoFiles = photoFiles,
            allowRemote = allowRemote,
            completeListing = completeListing,
            mediaLocationAccessNow = mediaLocationAccessNow,
        ).first

    internal fun planMetadataProbesWithChange(
        allWalkedFiles: List<WalkedPhotoFile>,
        photoFiles: List<WalkedPhotoFile>,
        allowRemote: Boolean,
        completeListing: Boolean = true,
        mediaLocationAccessNow: Boolean = false,
    ): Pair<List<PhotoMetadataProbeRequest>, Boolean> {
        val heldOutChanged = followHeldOut(allWalkedFiles, completeListing)

        val allPaths = allWalkedFiles.map { it.relPath }
        val sidecarMap = pairXmpSidecars(allPaths)
        val sidecarMeta = HashMap<String, Pair<String?, Pair<Long, Long>>>()
        for (f in allWalkedFiles) {
            if (f.extension == "xmp") {
                sidecarMeta[f.relPath] = f.documentId to (f.sizeBytes to f.mtimeMs)
            }
        }

        val byPath = HashMap<String, TrackedPhotoItem>(items.size)
        val byDocId = HashMap<String, TrackedPhotoItem>(items.size)
        for (item in items.values) {
            byPath[item.relPath] = item
            item.documentId?.let { byDocId[it] = item }
        }
        val renameBySig = buildUniqueTrackedRenameMap(photoFiles, completeListing)
        val preOptInPaths = heldOutPaths()

        val probes = ArrayList<PhotoMetadataProbeRequest>()
        for (file in photoFiles) {
            if (file.isScreenshot || isPhotoLibraryPackagePath(file.relPath)) continue
            if (file.settling) continue
            if (file.relPath in preOptInPaths) continue
            val rejected = rejectedHeaders[file.relPath]
            if (rejected != null && rejected.first == file.sizeBytes && rejected.second == file.mtimeMs) {
                continue
            }

            val sidecarMatch = sidecarMap[file.relPath] ?: SidecarMatch.None
            val sidecarState = sidecarMatch.state
            val sidecarPath = sidecarMatch.uniquePath
            val sidecarInfo = sidecarPath?.let { sidecarMeta[it] }
            val sidecarDocId = sidecarInfo?.first
            val sidecarSig = sidecarInfo?.second

            val readableNow = (file.resident && !file.isPlaceholder) || allowRemote
            if (!readableNow) continue

            val existing = byPath[file.relPath]
                ?: file.documentId?.let { byDocId[it] }
                ?: renameBySig[file.relPath]

            if (existing != null) {
                val rev = buildPhotoRevision(file.sizeBytes, file.mtimeMs, sidecarSig)
                val availUnchanged = existing.candidate.availability == CloudAvailability.LOCAL_AVAILABLE
                val sidecarStateUnchanged = existing.candidate.sidecar == sidecarState
                val needsMediaLocationRefresh = mediaLocationAccessNow && existing.probedWithoutMediaLocation
                if (existing.revision == rev &&
                    availUnchanged &&
                    sidecarStateUnchanged &&
                    !existing.reprobeRequired &&
                    !needsMediaLocationRefresh
                ) {
                    continue
                }
            }

            probes.add(
                PhotoMetadataProbeRequest(
                    relPath = file.relPath,
                    documentId = file.documentId,
                    sidecarDocId = sidecarDocId,
                    sidecarPath = sidecarPath,
                    sidecarState = sidecarState,
                    sidecarSig = sidecarSig,
                    sizeBytes = file.sizeBytes,
                    mtimeMs = file.mtimeMs,
                    resident = file.resident,
                ),
            )
        }
        return probes to heldOutChanged
    }

    /**
     * Reconcile walked files and completed bounded metadata probes into [PhotoFolderState].
     * Returns `true` if persisted state changed.
     */
    fun applyWalkAndProbes(
        treeUri: String,
        canonicalPath: String?,
        allWalkedFiles: List<WalkedPhotoFile>,
        photoFiles: List<WalkedPhotoFile>,
        probes: List<PhotoMetadataProbeResult>,
        completeListing: Boolean,
        allowRemote: Boolean,
    ): Boolean {
        var changed = followHeldOut(allWalkedFiles, completeListing)

        val allPaths = allWalkedFiles.map { it.relPath }
        val exportHint = detectRecognizedExport(allPaths)
        if (recognizedExport != exportHint) {
            recognizedExport = exportHint
            changed = true
        }

        val sidecarMap = pairXmpSidecars(allPaths)
        val sidecarMeta = HashMap<String, Pair<String?, Pair<Long, Long>>>()
        for (f in allWalkedFiles) {
            if (f.extension == "xmp") {
                sidecarMeta[f.relPath] = f.documentId to (f.sizeBytes to f.mtimeMs)
            }
        }
        val probeByPath = HashMap<String, PhotoMetadataProbeResult>(probes.size)
        for (p in probes) {
            probeByPath[p.request.relPath] = p
        }

        val renameBySig = buildUniqueTrackedRenameMap(photoFiles, completeListing)
        val preOptInPaths = heldOutPaths()
        val byPath = HashMap<String, String>(items.size)
        val byDocId = HashMap<String, String>(items.size)
        for (item in items.values) {
            byPath.putIfAbsent(item.relPath, item.candidateId)
            item.documentId?.let { byDocId.putIfAbsent(it, item.candidateId) }
        }
        fun indexNewItem(item: TrackedPhotoItem) {
            byPath[item.relPath] = item.candidateId
            item.documentId?.let { byDocId[it] = item.candidateId }
        }
        fun removeItemFromIndex(item: TrackedPhotoItem) {
            if (byPath[item.relPath] == item.candidateId) byPath.remove(item.relPath)
            item.documentId?.let { docId ->
                if (byDocId[docId] == item.candidateId) byDocId.remove(docId)
            }
        }
        val seenCandidateIds = HashSet<String>()

        for (file in photoFiles) {
            if (file.isScreenshot || isPhotoLibraryPackagePath(file.relPath)) continue
            if (file.relPath in preOptInPaths) continue

            val existingId = byPath[file.relPath]
                ?: file.documentId?.let { byDocId[it] }
                ?: renameBySig[file.relPath]?.candidateId

            // Settling files (delayed write / HDR finalization): keep already-tracked candidates
            // in seenCandidateIds so complete listings never emit false deletions, while deferring
            // any new probes or candidate creation until settled.
            if (file.settling) {
                if (existingId != null) {
                    seenCandidateIds.add(existingId)
                }
                continue
            }

            val sidecarMatch = sidecarMap[file.relPath] ?: SidecarMatch.None
            val sidecarState = sidecarMatch.state
            val sidecarPath = sidecarMatch.uniquePath
            val sidecarInfo = sidecarPath?.let { sidecarMeta[it] }
            val sidecarDocId = sidecarInfo?.first
            val sidecarSig = sidecarInfo?.second
            val revision = buildPhotoRevision(file.sizeBytes, file.mtimeMs, sidecarSig)
            val readableNow = (file.resident && !file.isPlaceholder) || allowRemote
            val originSignal = androidFolderOriginSignal(treeUri, canonicalPath, file.relPath)

            if (existingId != null) {
                seenCandidateIds.add(existingId)
                val tracked = items[existingId] ?: continue
                if (tracked.relPath != file.relPath) {
                    if (byPath[tracked.relPath] == existingId) byPath.remove(tracked.relPath)
                    tracked.relPath = file.relPath
                    byPath[file.relPath] = existingId
                    tracked.candidate = tracked.candidate.copy(relativePath = file.relPath)
                    changed = true
                }
                if (tracked.documentId != file.documentId) {
                    tracked.documentId?.let { oldDocId ->
                        if (byDocId[oldDocId] == existingId) byDocId.remove(oldDocId)
                    }
                    tracked.documentId = file.documentId
                    file.documentId?.let { byDocId[it] = existingId }
                    changed = true
                }
                if (tracked.candidate.originSignal != originSignal) {
                    tracked.candidate = tracked.candidate.copy(originSignal = originSignal)
                    changed = true
                }

                if (!readableNow) {
                    if (tracked.candidate.availability != CloudAvailability.CLOUD_ONLY ||
                        tracked.revision != revision ||
                        tracked.reprobeRequired
                    ) {
                        tracked.sizeBytes = file.sizeBytes
                        tracked.mtimeMs = file.mtimeMs
                        tracked.sidecarPath = sidecarPath
                        tracked.sidecarDocId = sidecarDocId
                        tracked.sidecarSig = sidecarSig
                        tracked.revision = revision
                        tracked.candidate = tracked.candidate.copy(
                            availability = CloudAvailability.CLOUD_ONLY,
                            fileBytes = file.sizeBytes,
                            fileModifiedAt = formatEpochMsRfc3339(file.mtimeMs),
                            revision = revision,
                            sidecar = sidecarState,
                        )
                        tracked.reprobeRequired = false
                        changed = true
                    }
                    continue
                }

                val probe = probeByPath[file.relPath]
                if (probe != null) {
                    when (val outcome = probe.outcome) {
                        is PhotoEdgeMetadataResult.Extracted -> {
                            val fileChanged = tracked.sizeBytes != file.sizeBytes || tracked.mtimeMs != file.mtimeMs
                            if (fileChanged &&
                                tracked.syncedRevision != null &&
                                tracked.candidate.availability == CloudAvailability.LOCAL_AVAILABLE
                            ) {
                                tracked.edited = true
                            }
                            val prevCandidate = tracked.candidate
                            val updatedCandidate = applyExtractedToCandidate(
                                base = tracked.candidate.copy(revision = revision, originSignal = originSignal),
                                extracted = outcome.metadata,
                                sidecarState = sidecarState,
                                sizeBytes = file.sizeBytes,
                                mtimeMs = file.mtimeMs,
                                availability = CloudAvailability.LOCAL_AVAILABLE,
                            )
                            tracked.sizeBytes = file.sizeBytes
                            tracked.mtimeMs = file.mtimeMs
                            tracked.sidecarPath = sidecarPath
                            tracked.sidecarDocId = sidecarDocId
                            tracked.sidecarSig = sidecarSig
                            tracked.revision = revision
                            tracked.reprobeRequired = false
                            tracked.transformReason = resolveTransformReason(outcome)
                            tracked.probedWithoutMediaLocation = !outcome.mediaLocationAccessHeld
                            if (!fileChanged && tracked.syncedRevision != null && updatedCandidate != prevCandidate) {
                                tracked.metadataDirty = true
                            }
                            tracked.candidate = updatedCandidate
                            rejectedHeaders.remove(file.relPath)
                            changed = true
                        }
                        PhotoEdgeMetadataResult.CloudOnly -> {
                            if (tracked.candidate.availability != CloudAvailability.CLOUD_ONLY) {
                                tracked.candidate = tracked.candidate.copy(availability = CloudAvailability.CLOUD_ONLY)
                                changed = true
                            }
                            if (tracked.revision == revision && tracked.reprobeRequired) {
                                tracked.reprobeRequired = false
                                changed = true
                            }
                        }
                        PhotoEdgeMetadataResult.Excluded -> {
                            items.remove(existingId)?.let(::removeItemFromIndex)
                            pendingWanted.remove(existingId)
                            attentionWantedRevisions.remove(existingId)
                            changed = true
                        }
                        PhotoEdgeMetadataResult.NotSupportedStill -> {
                            rejectedHeaders[file.relPath] = file.sizeBytes to file.mtimeMs
                            val removed = items.remove(existingId)
                            if (removed != null) {
                                removeItemFromIndex(removed)
                                pendingWanted.remove(existingId)
                                attentionWantedRevisions.remove(existingId)
                                if (removed.syncedRevision != null || removed.syncedRelPath != null) {
                                    pendingRemovedIds.add(existingId)
                                }
                            }
                            changed = true
                        }
                        PhotoEdgeMetadataResult.Unavailable -> {
                            if (tracked.candidate.availability != CloudAvailability.UNAVAILABLE) {
                                tracked.candidate = tracked.candidate.copy(availability = CloudAvailability.UNAVAILABLE)
                                changed = true
                            }
                            if (tracked.revision == revision && tracked.reprobeRequired) {
                                tracked.reprobeRequired = false
                                changed = true
                            }
                        }
                    }
                }
                continue
            }

            // Brand-new photo candidate.
            if (!readableNow) {
                val cid = allocCandidateId()
                val cand = FolderPhotoCandidate(
                    candidateId = cid,
                    itemId = cid,
                    relativePath = file.relPath,
                    mediaType = "photo",
                    originSignal = originSignal,
                    sidecar = sidecarState,
                    availability = CloudAvailability.CLOUD_ONLY,
                    fileBytes = file.sizeBytes,
                    fileModifiedAt = formatEpochMsRfc3339(file.mtimeMs),
                    revision = revision,
                )
                val created = TrackedPhotoItem(
                    candidateId = cid,
                    relPath = file.relPath,
                    documentId = file.documentId,
                    sizeBytes = file.sizeBytes,
                    mtimeMs = file.mtimeMs,
                    sidecarPath = sidecarPath,
                    sidecarDocId = sidecarDocId,
                    sidecarSig = sidecarSig,
                    revision = revision,
                    edited = false,
                    candidate = cand,
                    deferredPostOptIn = bootstrapZeroScanPending,
                    reprobeRequired = false,
                )
                items[cid] = created
                indexNewItem(created)
                seenCandidateIds.add(cid)
                changed = true
                continue
            }

            val probe = probeByPath[file.relPath] ?: continue
            when (val outcome = probe.outcome) {
                is PhotoEdgeMetadataResult.Extracted -> {
                    val cid = allocCandidateId()
                    val base = FolderPhotoCandidate(
                        candidateId = cid,
                        itemId = cid,
                        relativePath = file.relPath,
                        mediaType = "photo",
                        originSignal = originSignal,
                        revision = revision,
                    )
                    val cand = applyExtractedToCandidate(
                        base = base,
                        extracted = outcome.metadata,
                        sidecarState = sidecarState,
                        sizeBytes = file.sizeBytes,
                        mtimeMs = file.mtimeMs,
                        availability = CloudAvailability.LOCAL_AVAILABLE,
                    )
                    val created = TrackedPhotoItem(
                        candidateId = cid,
                        relPath = file.relPath,
                        documentId = file.documentId,
                        sizeBytes = file.sizeBytes,
                        mtimeMs = file.mtimeMs,
                        sidecarPath = sidecarPath,
                        sidecarDocId = sidecarDocId,
                        sidecarSig = sidecarSig,
                        revision = revision,
                        edited = false,
                        candidate = cand,
                        deferredPostOptIn = bootstrapZeroScanPending,
                        reprobeRequired = false,
                        transformReason = resolveTransformReason(outcome),
                        probedWithoutMediaLocation = !outcome.mediaLocationAccessHeld,
                        metadataDirty = false,
                    )
                    items[cid] = created
                    indexNewItem(created)
                    seenCandidateIds.add(cid)
                    rejectedHeaders.remove(file.relPath)
                    changed = true
                }
                PhotoEdgeMetadataResult.CloudOnly -> {
                    val cid = allocCandidateId()
                    val cand = FolderPhotoCandidate(
                        candidateId = cid,
                        itemId = cid,
                        relativePath = file.relPath,
                        mediaType = "photo",
                        originSignal = originSignal,
                        sidecar = sidecarState,
                        availability = CloudAvailability.CLOUD_ONLY,
                        fileBytes = file.sizeBytes,
                        fileModifiedAt = formatEpochMsRfc3339(file.mtimeMs),
                        revision = revision,
                    )
                    val created = TrackedPhotoItem(
                        candidateId = cid,
                        relPath = file.relPath,
                        documentId = file.documentId,
                        sizeBytes = file.sizeBytes,
                        mtimeMs = file.mtimeMs,
                        sidecarPath = sidecarPath,
                        sidecarDocId = sidecarDocId,
                        sidecarSig = sidecarSig,
                        revision = revision,
                        edited = false,
                        candidate = cand,
                        deferredPostOptIn = bootstrapZeroScanPending,
                        reprobeRequired = false,
                    )
                    items[cid] = created
                    indexNewItem(created)
                    seenCandidateIds.add(cid)
                    changed = true
                }
                PhotoEdgeMetadataResult.NotSupportedStill -> {
                    rejectedHeaders[file.relPath] = file.sizeBytes to file.mtimeMs
                    changed = true
                }
                PhotoEdgeMetadataResult.Excluded, PhotoEdgeMetadataResult.Unavailable -> Unit
            }
        }

        if (completeListing) {
            val disappeared = items.values
                .filter { it.candidateId !in seenCandidateIds }
                .map { it.candidateId }
            for (cid in disappeared) {
                val removed = items.remove(cid)
                if (removed != null) {
                    pendingWanted.remove(cid)
                    attentionWantedRevisions.remove(cid)
                    if (removed.syncedRevision != null || removed.syncedRelPath != null) {
                        pendingRemovedIds.add(cid)
                    }
                    changed = true
                }
            }
            val livePaths = allWalkedFiles.mapTo(HashSet()) { it.relPath }
            val beforeRej = rejectedHeaders.size
            rejectedHeaders.keys.retainAll(livePaths)
            if (rejectedHeaders.size != beforeRej) {
                changed = true
            }
        }

        return changed
    }

    /**
     * Follow the held-out photos through a listing, before anything new is looked for in it. Returns
     * `true` if persisted state changed.
     *
     * One keeps its place through renames, and a new file under its old name is free only when the
     * listing shows the old one as another photo. A [completeListing] missed nothing, so one that is
     * gone from it frees its name for any file but itself.
     */
    fun followHeldOut(walked: List<WalkedPhotoFile>, completeListing: Boolean): Boolean {
        if (!inventoryOwed && preOptInExcluded.isEmpty()) return false
        val tracked = items.values.mapTo(HashSet()) { it.relPath }
        val at = walked.associateBy { it.relPath }
        val byId = HashMap<String, MutableList<WalkedPhotoFile>>()
        for (file in walked) file.lastingId?.let { byId.getOrPut(it) { ArrayList(1) }.add(file) }

        val held = LinkedHashMap<Pair<String, String?>, PreOptInEntry>()
        fun hold(file: WalkedPhotoFile) {
            held[file.relPath to file.lastingId] = PreOptInEntry.of(file)
        }
        // The sizes of those that went missing, and whether one could be back with another id.
        val lost = HashMap<Long, Boolean>()
        // Their sizes and times. Not every provider keeps an id through a rename.
        val lostAsWas = HashSet<Pair<Long, Long>>()
        val gone = ArrayList<PreOptInEntry>()
        for (entry in preOptInExcluded) {
            val id = entry.lastingId
            val here = at[entry.relPath]
            // More than one name can be the same file. Any of them may be the old one.
            val found = id?.let { byId[it] }.orEmpty()
            found.forEach(::hold)
            if (entry.isGone) {
                when {
                    found.isNotEmpty() -> Unit
                    here != null && entry.isAsWas(here) -> hold(here)
                    else -> {
                        gone.add(entry)
                        if (entry.sizeBytes > 0L) lostAsWas.add(entry.sizeBytes to entry.modifiedMs)
                    }
                }
                continue
            }
            // An original kept beside an edited photo, under a name that isn't a photo's, leaves the
            // name to the edit of the same photo.
            val isElsewhere = found.none { it.relPath == entry.relPath } &&
                found.any { isStillPhotoExt(it.extension) }
            // Its name may be there with another file under it.
            if (found.isEmpty() && entry.sizeBytes > 0L &&
                (here == null || here.lastingId != null || !entry.isAsWas(here))
            ) {
                lost[entry.sizeBytes] = lost[entry.sizeBytes] == true || id == null
                lostAsWas.add(entry.sizeBytes to entry.modifiedMs)
            }
            when {
                isElsewhere && (here == null || here.lastingId != null) -> Unit
                // Saved in place as a new file: follow that one from here.
                here != null && (completeListing || id == null || here.lastingId == id) -> {
                    hold(here)
                    if (found.isEmpty() && !entry.isAsWas(here)) gone.add(entry.copy(isGone = true))
                }
                here == null && found.isEmpty() && completeListing -> gone.add(entry.copy(isGone = true))
                // The old one may be somewhere this listing missed. Follow both.
                else -> {
                    here?.let(::hold)
                    held.putIfAbsent(entry.relPath to id, entry)
                }
            }
        }
        val back = HashSet<Pair<Long, Long>>()
        for (file in walked) {
            if (file.relPath in tracked || file.isScreenshot || !isStillPhotoExt(file.extension)) continue
            val asWas = file.sizeBytes to file.mtimeMs
            val hadNoId = lost[file.sizeBytes]
            val isBack = asWas in lostAsWas
            if (isBack && (file.relPath to file.lastingId) !in held) back.add(asWas)
            if (inventoryOwed || isBack || (hadNoId != null && (hadNoId || file.lastingId == null))) hold(file)
        }
        gone.removeAll { (it.sizeBytes to it.modifiedMs) in back }

        val settled = inventoryOwed && completeListing
        // Another photo can have the name of one that is gone, so both are kept.
        val next = held.values + gone
        if (!settled && next == preOptInExcluded) return false
        preOptInExcluded.clear()
        preOptInExcluded.addAll(next)
        if (settled) inventoryOwed = false
        return true
    }

    /**
     * Correlates renamed tracked photo items on complete listings when the SAF provider changes
     * `documentId` alongside `relPath` (AOSP `ExternalStorageProvider`), strictly requiring a
     * unique `(sizeBytes, mtimeMs)` match with `sizeBytes > 0` and zero full-file hashing.
     */
    private fun buildUniqueTrackedRenameMap(
        photoFiles: List<WalkedPhotoFile>,
        completeListing: Boolean,
    ): Map<String, TrackedPhotoItem> {
        if (!completeListing || items.isEmpty() || photoFiles.isEmpty()) return emptyMap()
        val livePaths = photoFiles.mapTo(HashSet()) { it.relPath }
        val liveDocIds = photoFiles.mapNotNullTo(HashSet()) { it.documentId }
        val trackedPaths = items.values.mapTo(HashSet()) { it.relPath }
        val trackedDocIds = items.values.mapNotNullTo(HashSet()) { it.documentId }

        val missingTracked = items.values.filter { item ->
            item.sizeBytes > 0L &&
                item.relPath !in livePaths &&
                (item.documentId == null || item.documentId !in liveDocIds)
        }
        if (missingTracked.isEmpty()) return emptyMap()

        val preOptInPaths = heldOutPaths()
        val unmatchedNew = photoFiles.filter { file ->
            !file.isScreenshot &&
                !isPhotoLibraryPackagePath(file.relPath) &&
                file.relPath !in preOptInPaths &&
                file.sizeBytes > 0L &&
                file.relPath !in trackedPaths &&
                (file.documentId == null || file.documentId !in trackedDocIds)
        }
        if (unmatchedNew.isEmpty()) return emptyMap()

        val missingBySig = missingTracked.groupBy { it.sizeBytes to it.mtimeMs }
        val newBySig = unmatchedNew.groupBy { it.sizeBytes to it.mtimeMs }
        val out = HashMap<String, TrackedPhotoItem>()
        for ((sig, trackedList) in missingBySig) {
            if (trackedList.size != 1) continue
            val newList = newBySig[sig] ?: continue
            if (newList.size != 1) continue
            out[newList[0].relPath] = trackedList[0]
        }
        return out
    }

    fun buildFullScan(
        folderId: String,
        scanId: String,
        displayName: String,
        deviceName: String,
        deviceKind: String,
        interpretation: FolderInterpretation,
        keepOriginals: Boolean? = null,
        facet: String? = null,
        activate: Boolean = activateNextScan,
    ): Triple<FolderPhotoScanStartRequest, List<FolderPhotoScanBatchRequest>, FolderPhotoScanFinishRequest> {
        val candidates = if (bootstrapZeroScanPending) {
            emptyList()
        } else {
            items.values
                .filter { !it.deferredPostOptIn && !it.reprobeRequired }
                .map { it.candidate }
        }
        val total = candidates.size.toLong()
        val start = FolderPhotoScanStartRequest(
            folderId = folderId,
            scanId = scanId,
            activate = activate,
            displayName = displayName,
            deviceName = deviceName,
            deviceKind = deviceKind,
            accessState = "authorized",
            totalItems = total,
            interpretation = interpretation,
            keepOriginals = keepOriginals,
            facet = facet,
            recognizedExport = recognizedExport,
        )
        val batches = ArrayList<FolderPhotoScanBatchRequest>()
        var checked = 0L
        var batchIndex = 0
        var offset = 0
        while (offset < candidates.size) {
            val end = minOf(offset + MAX_SCAN_BATCH_ITEMS, candidates.size)
            val chunk = candidates.subList(offset, end)
            checked += chunk.size.toLong()
            batches.add(
                FolderPhotoScanBatchRequest(
                    folderId = folderId,
                    scanId = scanId,
                    batchIndex = batchIndex,
                    candidates = chunk,
                    itemsChecked = checked,
                ),
            )
            batchIndex++
            offset = end
        }
        val finish = FolderPhotoScanFinishRequest(
            folderId = folderId,
            scanId = scanId,
            itemsChecked = total,
            earliestItemAt = null,
            accessState = "authorized",
            waitingCount = waitingCount(),
            recognizedExport = recognizedExport,
        )
        return Triple(start, batches, finish)
    }

    fun markFullScanCompleted(
        status: PhotoCollectionStatus,
        sentCandidates: List<FolderPhotoCandidate>? = null,
        sentWasBootstrap: Boolean? = null,
        sentRemovedIds: Set<String>? = null,
        preserveNeedsFullScan: Boolean = false,
    ) {
        val wasBootstrap = sentWasBootstrap ?: bootstrapZeroScanPending
        hydrateStatus(status)
        scanCompleted = true
        if (!preserveNeedsFullScan) {
            needsFullScan = false
            bootstrapZeroScanPending = false
            activateNextScan = false
            initialSeedState = InitialSetupSeedState.NONE
        }
        if (sentRemovedIds != null) {
            pendingRemovedIds.removeAll(sentRemovedIds)
        } else {
            pendingRemovedIds.clear()
        }
        if (!wasBootstrap) {
            if (sentCandidates != null) {
                for (cand in sentCandidates) {
                    val item = items[cand.candidateId]
                    if (item == null) {
                        // Deleted or rejected while the full scan was in flight: queue removal so no ghost lingers.
                        pendingRemovedIds.add(cand.candidateId)
                        continue
                    }
                    if (!item.reprobeRequired &&
                        item.revision == (cand.revision ?: "") &&
                        item.relPath == cand.relativePath &&
                        item.candidate.availability == cand.availability
                    ) {
                        item.syncedRevision = item.revision
                        item.syncedRelPath = item.relPath
                        item.syncedAvailability = cand.availability
                        if (item.candidate == cand) {
                            item.metadataDirty = false
                        }
                    }
                }
            } else {
                for (item in items.values) {
                    if (!item.deferredPostOptIn && !item.reprobeRequired) {
                        item.syncedRevision = item.revision
                        item.syncedRelPath = item.relPath
                        item.syncedAvailability = item.candidate.availability
                        item.metadataDirty = false
                    }
                }
            }
        }
    }

    fun buildPendingChanges(
        folderId: String,
        completeListing: Boolean,
        chunkLimit: Int = DEFAULT_CHANGES_CHUNK_ITEMS,
    ): List<FolderPhotoScanChangesRequest> {
        if (!scanCompleted || needsFullScan || pendingInitialRange != null) return emptyList()
        val dirtyCandidates = items.values
            .filter { item ->
                !item.reprobeRequired &&
                    (uncoveredSoftwarePrefixes.isEmpty() ||
                        !SoftwarePackages.pathUnderPrefixes(item.relPath, uncoveredSoftwarePrefixes)) &&
                    (item.syncedRevision != item.revision ||
                        item.syncedRelPath != item.relPath ||
                        item.syncedAvailability != item.candidate.availability ||
                        item.metadataDirty)
            }
            .map { it.candidate }
        val removed = if (completeListing) pendingRemovedIds.toList() else emptyList()
        if (dirtyCandidates.isEmpty() && removed.isEmpty()) return emptyList()

        if (dirtyCandidates.isEmpty()) {
            return listOf(
                FolderPhotoScanChangesRequest(
                    folderId = folderId,
                    addedOrUpdated = emptyList(),
                    removedIds = removed,
                    completeListing = completeListing,
                    accessState = "authorized",
                    waitingCount = waitingCount(),
                    recognizedExport = recognizedExport,
                ),
            )
        }

        val chunks = dirtyCandidates.chunked(chunkLimit.coerceAtLeast(1))
        val lastIdx = chunks.lastIndex
        return chunks.mapIndexed { idx, chunk ->
            FolderPhotoScanChangesRequest(
                folderId = folderId,
                addedOrUpdated = chunk,
                removedIds = if (idx == lastIdx) removed else emptyList(),
                completeListing = if (idx == lastIdx && removed.isNotEmpty()) true else completeListing,
                accessState = "authorized",
                waitingCount = waitingCount(),
                recognizedExport = recognizedExport,
            )
        }
    }

    fun markChangesApplied(
        req: FolderPhotoScanChangesRequest,
        status: PhotoCollectionStatus,
    ) {
        hydrateStatus(status)
        for (cand in req.addedOrUpdated) {
            val item = items[cand.candidateId]
            if (item == null) {
                // Deleted or rejected while scan/changes was in flight: queue removal so no ghost lingers.
                pendingRemovedIds.add(cand.candidateId)
                continue
            }
            item.deferredPostOptIn = false
            if (!item.reprobeRequired &&
                item.revision == (cand.revision ?: "") &&
                item.relPath == cand.relativePath &&
                item.candidate.availability == cand.availability
            ) {
                item.syncedRevision = item.revision
                item.syncedRelPath = item.relPath
                item.syncedAvailability = cand.availability
                if (item.candidate == cand) {
                    item.metadataDirty = false
                }
            }
        }
        for (removedId in req.removedIds) {
            pendingRemovedIds.remove(removedId)
        }
    }

    fun recordWantedBatch(
        collection: PhotoCollectionRef,
        wanted: List<CollectionWantedItem>,
        paused: Boolean = false,
        backpressured: Boolean = false,
    ) {
        hydrateCollection(collection)
        val wasJournalPaused = journalPaused
        journalPaused = paused
        for (item in wanted) {
            if (runCatching { item.validate() }.isFailure) continue
            val existing = pendingWanted[item.candidateId]
            val boundRevision = if (existing != null && existing.item.wantedRevision == item.wantedRevision) {
                existing.boundRevision
            } else {
                items[item.candidateId]
                    ?.takeIf { !it.reprobeRequired }
                    ?.syncedRevision
            }
            pendingWanted[item.candidateId] = PendingWantedLease(
                item = item,
                boundRevision = boundRevision,
            )
            if (attentionWantedRevisions[item.candidateId]?.let { it != item.wantedRevision } == true) {
                if (existing?.boundRevision != null && existing.boundRevision == boundRevision &&
                    existing.item.deliveryMode == item.deliveryMode
                ) {
                    attentionWantedRevisions[item.candidateId] = item.wantedRevision
                    if (lastStatus?.selectionRevision?.let { it != item.selectionRevision } == true) {
                        statusRefreshPending = true
                    }
                } else {
                    attentionWantedRevisions.remove(item.candidateId)
                }
            }
        }
        val cachedWaiting = lastStatus?.counts?.let { waitingWithoutRefusals(it.waitingOnPhone ?: it.waitingOnDevice) } ?: 0L
        if (paused) {
            if (!wasJournalPaused && (lastStatus == null || lastStatus?.state == PhotoCollectionState.ON)) {
                statusRefreshPending = true
            }
        } else {
            if (wasJournalPaused && lastStatus?.state == PhotoCollectionState.PAUSED) {
                statusRefreshPending = true
            } else if (!backpressured && wanted.isEmpty() && eligiblePendingWantedCount() == 0 && cachedWaiting > 0L) {
                statusRefreshPending = true
            }
        }
    }

    /**
     * Validates a metadata-only folder segment acknowledgment.
     * Strictly verifies `releases_pending_pixels == false` and NEVER clears any entry from [pendingWanted].
     */
    fun applyMetadataAck(ack: MetadataAck): Result<Unit> = runCatching {
        ack.validate()
        if (ack.releasesPendingPixels) {
            throw PhotoContractException("metadata ack attempted to release pending pixels")
        }
    }

    /**
     * Applies a pixel receipt acknowledgment. Removes `pendingWanted[ack.candidateId]` ONLY when
     * `ack.validate()` passes, `ack.releasesPendingPixels()` (`DELIVERED` or `NOT_WANTED`),
     * `ack.collection` matches `runtimeCollection` (when hydrated) and any submitted
     * [expectedCollection], `ack.candidateId` matches any submitted [expectedCandidateId], AND
     * `ack.wantedRevision` matches both any submitted [expectedWantedRevision] and the live lease.
     *
     * Canonical `ack.rendition` is validated as journal evidence without requiring it to match the
     * submitted rendition so cross-source duplicates that retain another source's rendition succeed.
     */
    fun applyPixelReceiptAck(
        ack: PixelReceiptAck,
        expectedCollection: PhotoCollectionRef? = null,
        expectedCandidateId: String? = null,
        expectedWantedRevision: String? = null,
    ): Boolean {
        if (runCatching { ack.validate() }.isFailure || !ack.releasesPendingPixels()) return false
        val expected = runtimeCollection
        if (expected != null && ack.collection != expected) return false
        if (expectedCollection != null && ack.collection != expectedCollection) return false
        if (expectedCandidateId != null && ack.candidateId != expectedCandidateId) return false
        if (expectedWantedRevision != null && ack.wantedRevision != expectedWantedRevision) return false
        val lease = pendingWanted[ack.candidateId] ?: return false
        if (lease.item.wantedRevision != ack.wantedRevision) return false
        pendingWanted.remove(ack.candidateId)
        attentionWantedRevisions.remove(ack.candidateId)
        statusRefreshPending = true
        return true
    }

    fun releaseWantedNotWanted(candidateId: String, wantedRevision: String): Boolean {
        val lease = pendingWanted[candidateId] ?: return false
        if (lease.item.wantedRevision != wantedRevision) return false
        pendingWanted.remove(candidateId)
        attentionWantedRevisions.remove(candidateId)
        statusRefreshPending = true
        return true
    }

    fun releaseWantedAfterNonCopy(
        candidateId: String,
        wantedRevision: String,
        @Suppress("UNUSED_PARAMETER") status: WantedNonCopyStatus,
    ) {
        val lease = pendingWanted[candidateId] ?: return
        if (lease.item.wantedRevision == wantedRevision) {
            pendingWanted.remove(candidateId)
            attentionWantedRevisions.remove(candidateId)
            statusRefreshPending = true
        }
    }

    fun markWantedAttention(candidateId: String, wantedRevision: String): Boolean {
        if (attentionWantedRevisions[candidateId] == wantedRevision) return false
        attentionWantedRevisions[candidateId] = wantedRevision
        return true
    }

    fun isEligible(lease: PendingWantedLease): Boolean =
        attentionWantedRevisions[lease.item.candidateId] != lease.item.wantedRevision

    fun eligiblePendingWantedCount(): Int = pendingWanted.values.count(::isEligible)

    fun waitingWithoutRefusals(count: Long): Long =
        (count - pendingWanted.values.count {
            !isEligible(it) && (lastStatus?.selectionRevision == null ||
                lastStatus?.selectionRevision == it.item.selectionRevision)
        }).coerceAtLeast(0L)

    /**
     * Records a local revision mismatch or mid-read TOCTOU change without clobbering an already-
     * acknowledged newer revision (`syncedRevision == currentRevision`).
     */
    fun noteRevisionChanged(
        candidateId: String,
        currentRevision: String?,
    ): Boolean {
        val tracked = items[candidateId] ?: return false
        if (currentRevision != null &&
            tracked.revision == currentRevision &&
            tracked.syncedRevision == currentRevision &&
            !tracked.reprobeRequired
        ) {
            return false
        }
        val wasSynced = tracked.syncedRevision != null
        val wasLocal = tracked.candidate.availability == CloudAvailability.LOCAL_AVAILABLE
        tracked.syncedRevision = null
        pendingWanted[candidateId]?.boundRevision = null
        attentionWantedRevisions.remove(candidateId)
        val diskDiffers = currentRevision == null || tracked.revision != currentRevision
        if (diskDiffers) {
            tracked.reprobeRequired = true
        }
        val imageFileChanged = currentRevision == null ||
            !revisionMatchesImageFile(currentRevision, tracked.sizeBytes, tracked.mtimeMs)
        if (imageFileChanged && wasSynced && wasLocal) {
            tracked.edited = true
        }
        return true
    }

    fun waitingCount(): Long {
        val cloud = items.values.count { it.candidate.availability == CloudAvailability.CLOUD_ONLY }.toLong()
        return cloud + eligiblePendingWantedCount()
    }

    /**
     * Prepares one leased [CollectionWantedItem] for upload or non-copy report.
     *
     * - Refuses with [WantedPreparationOutcome.NeedsCollectionHydration] when `runtimeCollection == null`.
     * - Holds offline without reporting `gone` when folder access is unhealthy or lost.
     * - Holds settling without failing unrelated items when `nowMs - mtime < photoSettleMs`.
     * - Checks lease binding (`syncedRevision == currentRev && boundRevision == currentRev`) BEFORE any pixel read/hash.
     * - Streams `Original` uploads into a staged temp file in [stageDir] (zero 64 MiB heap buffering).
     * - Never claims `sender_original_sha256` on provider-transformed, non-regular, or GPS-redacted inputs.
     */
    fun prepareWantedUpload(
        edge: PhotoEdge,
        treeUri: String,
        item: CollectionWantedItem,
        stageDir: File,
        allowRemote: Boolean,
        folderHealthy: Boolean,
        nowMs: Long,
        photoSettleMs: Long = DEFAULT_PHOTO_SETTLE_MS,
    ): WantedPreparationOutcome {
        val collection = runtimeCollection ?: return WantedPreparationOutcome.NeedsCollectionHydration
        if (!folderHealthy) return WantedPreparationOutcome.HoldOffline

        fun makeNonCopy(
            status: WantedNonCopyStatus,
            currentRevision: String?,
            detail: String,
        ): WantedPreparationOutcome.NonCopy = WantedPreparationOutcome.NonCopy(
            WantedNonCopyReport(
                collection = collection,
                candidateId = item.candidateId,
                submitterLocalId = item.submitterLocalId,
                wantedRevision = item.wantedRevision,
                status = status,
                currentRevision = currentRevision,
                detail = detail,
            ),
        )

        val trackedSnapshot = items[item.candidateId]?.deepCopy()
            ?: return makeNonCopy(
                if (item.canReportGone) WantedNonCopyStatus.GONE else WantedNonCopyStatus.NOT_PRESENT,
                null,
                "Candidate no longer tracked in folder",
            )

        val boundRevision = pendingWanted[item.candidateId]
            ?.takeIf { it.item.wantedRevision == item.wantedRevision }
            ?.boundRevision

        val beforeStat = edge.statPhoto(treeUri, trackedSnapshot.documentId, trackedSnapshot.relPath)
        val present = when (beforeStat) {
            is PhotoFileStat.Present -> beforeStat
            PhotoFileStat.PermissionLost -> return WantedPreparationOutcome.HoldOffline
            PhotoFileStat.Missing -> return makeNonCopy(
                if (item.canReportGone) WantedNonCopyStatus.GONE else WantedNonCopyStatus.NOT_PRESENT,
                null,
                "Photo file is no longer present",
            )
            PhotoFileStat.Unavailable -> return makeNonCopy(
                WantedNonCopyStatus.UNAVAILABLE,
                null,
                "Photo file could not be inspected",
            )
        }

        if ((!present.resident || present.isPlaceholder) && !allowRemote) {
            return makeNonCopy(
                WantedNonCopyStatus.CLOUD_WAITING,
                null,
                "Photo is cloud-only or non-resident while remote reading is off",
            )
        }

        if (isPhotoSettling(nowMs, present.mtimeMs, photoSettleMs)) {
            return WantedPreparationOutcome.HoldSettling(settleAtMs = present.mtimeMs + photoSettleMs)
        }

        val currentSidecarSig = trackedSnapshot.sidecarPath?.let { sp ->
            when (val scStat = edge.statPhoto(treeUri, trackedSnapshot.sidecarDocId, sp)) {
                is PhotoFileStat.Present -> scStat.sizeBytes to scStat.mtimeMs
                PhotoFileStat.Missing -> null
                PhotoFileStat.PermissionLost -> return WantedPreparationOutcome.HoldOffline
                PhotoFileStat.Unavailable -> return makeNonCopy(
                    WantedNonCopyStatus.UNAVAILABLE,
                    null,
                    "Photo sidecar could not be inspected",
                )
            }
        }
        val currentRev = buildPhotoRevision(present.sizeBytes, present.mtimeMs, currentSidecarSig)
        if (trackedSnapshot.syncedRevision != currentRev || boundRevision != currentRev) {
            noteRevisionChanged(item.candidateId, currentRev)
            val detail = if (trackedSnapshot.syncedRevision == null || boundRevision == null) {
                "Pending photo lease is not bound to an acknowledged file revision"
            } else {
                "Photo file changed locally before upload"
            }
            return makeNonCopy(WantedNonCopyStatus.REVISION_CHANGED, currentRev, detail)
        }

        val docId = present.documentId ?: trackedSnapshot.documentId
        val scanTransformReason = trackedSnapshot.transformReason
            ?: if (!isExternalStorageTreeUri(treeUri)) "non_external_storage_provider" else null

        return when (item.deliveryMode) {
            PhotoDeliveryMode.ORIGINAL -> {
                val ext = extensionLower(trackedSnapshot.relPath).orEmpty()
                val filename = originalSubmittedFilename(ext)
                    ?: return makeNonCopy(
                        WantedNonCopyStatus.UNSUPPORTED_ORIGINAL,
                        currentRev,
                        "Original format is not directly supported by journal original retention",
                    )
                val maxBytes = minOf(item.maxBytes, ORIGINAL_MAX_BYTES)
                if (present.sizeBytes > maxBytes) {
                    return makeNonCopy(
                        WantedNonCopyStatus.UNSUPPORTED_ORIGINAL,
                        currentRev,
                        "Original photo exceeds maximum part size limit",
                    )
                }
                if (!stageDir.exists()) {
                    stageDir.mkdirs()
                }
                val stageName = "orig_${sha256Hex("${item.candidateId}:${item.wantedRevision}:$nowMs".toByteArray(Charsets.UTF_8)).substring(0, 24)}.bin"
                val stageFile = File(stageDir, stageName)
                when (val stagedRes = edge.stageOriginalForUpload(treeUri, docId, trackedSnapshot.relPath, stageFile, maxBytes, allowRemote)) {
                    is PhotoEdgeResult.Ok -> {
                        val staged = stagedRes.value
                        val afterStat = edge.statPhoto(treeUri, docId, trackedSnapshot.relPath)
                        val intact = afterStat is PhotoFileStat.Present &&
                            afterStat.inodeKey == present.inodeKey &&
                            afterStat.sizeBytes == present.sizeBytes &&
                            afterStat.mtimeMs == present.mtimeMs &&
                            staged.payload.byteLength == present.sizeBytes
                        if (!intact) {
                            staged.payload.close()
                            return when (afterStat) {
                                PhotoFileStat.PermissionLost -> WantedPreparationOutcome.HoldOffline
                                PhotoFileStat.Missing -> makeNonCopy(
                                    if (item.canReportGone) WantedNonCopyStatus.GONE else WantedNonCopyStatus.NOT_PRESENT,
                                    null,
                                    "Photo vanished during original read",
                                )
                                PhotoFileStat.Unavailable -> makeNonCopy(
                                    WantedNonCopyStatus.UNAVAILABLE,
                                    null,
                                    "Photo could not be re-verified after original read",
                                )
                                is PhotoFileStat.Present -> {
                                    noteRevisionChanged(item.candidateId, null)
                                    makeNonCopy(
                                        WantedNonCopyStatus.REVISION_CHANGED,
                                        null,
                                        "Photo changed during original read",
                                    )
                                }
                            }
                        }

                        val effectiveTransform = staged.transformReason
                            ?: scanTransformReason
                            ?: if (staged.originalSha256 == null) "unverified_original" else null
                        val renditionKind: RenditionKind
                        val originalSha: String?
                        val transformReason: String?
                        if (effectiveTransform != null) {
                            renditionKind = RenditionKind.PROVIDER_TRANSFORMED
                            originalSha = null
                            transformReason = effectiveTransform
                        } else {
                            renditionKind = if (trackedSnapshot.edited) RenditionKind.EDITED else RenditionKind.ORIGINAL
                            originalSha = staged.originalSha256
                            transformReason = null
                        }
                        val metaPhoto = MetaPhotoUpload(
                            v = META_PHOTO_VERSION,
                            assetId = item.candidateId,
                            cloudId = item.cloudId,
                            collection = collection,
                            wantedRevision = item.wantedRevision,
                            deliveryMode = PhotoDeliveryMode.ORIGINAL,
                            renditionKind = renditionKind,
                            senderOriginalSha256 = originalSha,
                            submitterLocalId = trackedSnapshot.candidate.itemId,
                            rendition = RenditionIdentity(
                                renditionKind = renditionKind,
                                revision = currentRev,
                                transformReason = transformReason,
                            ),
                        )
                        WantedPreparationOutcome.Upload(
                            filename = filename,
                            payload = staged.payload,
                            metaPhoto = metaPhoto,
                            capturedAt = item.capturedAt,
                        )
                    }
                    is PhotoEdgeResult.Err -> {
                        runCatching { stageFile.delete() }
                        mapPrepareFailure(stagedRes.failure, item, currentRev, ::makeNonCopy)
                    }
                }
            }
            PhotoDeliveryMode.PREVIEW_512 -> {
                val maxEdge = (item.maxEdge ?: PREVIEW_512_MAX_EDGE).coerceIn(1, PREVIEW_512_MAX_EDGE)
                val maxBytes = minOf(item.maxBytes, PREVIEW_512_MAX_BYTES)

                var uploadTransformReason: String? = scanTransformReason
                var senderOriginalSha256: String? = null
                if (uploadTransformReason == null && present.sizeBytes <= ORIGINAL_MAX_BYTES) {
                    when (val hashRes = edge.hashAccessibleOriginal(treeUri, docId, trackedSnapshot.relPath, ORIGINAL_MAX_BYTES, allowRemote)) {
                        is PhotoEdgeResult.Ok -> when (val h = hashRes.value) {
                            is PhotoHashOutcome.Trusted -> senderOriginalSha256 = h.sha256
                            is PhotoHashOutcome.Transformed -> {
                                uploadTransformReason = h.transformReason
                                senderOriginalSha256 = null
                            }
                        }
                        is PhotoEdgeResult.Err -> when (hashRes.failure) {
                            PhotoPrepareFailure.PermissionLost -> return WantedPreparationOutcome.HoldOffline
                            PhotoPrepareFailure.Missing -> return makeNonCopy(
                                if (item.canReportGone) WantedNonCopyStatus.GONE else WantedNonCopyStatus.NOT_PRESENT,
                                null,
                                "Photo vanished before preview preparation",
                            )
                            PhotoPrepareFailure.CloudWaiting -> return makeNonCopy(
                                WantedNonCopyStatus.CLOUD_WAITING,
                                null,
                                "Photo is cloud-only",
                            )
                            PhotoPrepareFailure.RevisionChanged -> {
                                noteRevisionChanged(item.candidateId, null)
                                return makeNonCopy(
                                    WantedNonCopyStatus.REVISION_CHANGED,
                                    null,
                                    "Photo changed during original hash",
                                )
                            }
                            else -> senderOriginalSha256 = null
                        }
                    }
                }

                val previewBytes = when (val prevRes = edge.preparePreview512(treeUri, docId, trackedSnapshot.relPath, maxEdge, maxBytes, allowRemote)) {
                    is PhotoEdgeResult.Ok -> prevRes.value
                    is PhotoEdgeResult.Err -> return mapPrepareFailure(prevRes.failure, item, currentRev, ::makeNonCopy)
                }

                val afterStat = edge.statPhoto(treeUri, docId, trackedSnapshot.relPath)
                val intact = afterStat is PhotoFileStat.Present &&
                    afterStat.inodeKey == present.inodeKey &&
                    afterStat.sizeBytes == present.sizeBytes &&
                    afterStat.mtimeMs == present.mtimeMs
                if (!intact) {
                    return when (afterStat) {
                        PhotoFileStat.PermissionLost -> WantedPreparationOutcome.HoldOffline
                        PhotoFileStat.Missing -> makeNonCopy(
                            if (item.canReportGone) WantedNonCopyStatus.GONE else WantedNonCopyStatus.NOT_PRESENT,
                            null,
                            "Photo vanished after preview preparation",
                        )
                        PhotoFileStat.Unavailable -> makeNonCopy(
                            WantedNonCopyStatus.UNAVAILABLE,
                            null,
                            "Photo could not be re-verified after preview preparation",
                        )
                        is PhotoFileStat.Present -> {
                            noteRevisionChanged(item.candidateId, null)
                            makeNonCopy(
                                WantedNonCopyStatus.REVISION_CHANGED,
                                null,
                                "Photo changed between hash and preview preparation",
                            )
                        }
                    }
                }

                if (previewBytes.size.toLong() > maxBytes || jpegHasMetadataSegments(previewBytes)) {
                    return makeNonCopy(
                        WantedNonCopyStatus.UNAVAILABLE,
                        null,
                        "Prepared preview violated size or metadata-strip invariant",
                    )
                }

                if (uploadTransformReason == null && senderOriginalSha256 == null && !edge.safOriginalProvenNow(treeUri)) {
                    uploadTransformReason = "android_saf_unverified_original"
                }

                val effectiveTransform = uploadTransformReason
                val renditionKind: RenditionKind
                val finalOriginalSha: String?
                if (effectiveTransform != null) {
                    renditionKind = RenditionKind.PROVIDER_TRANSFORMED
                    finalOriginalSha = null
                } else {
                    renditionKind = RenditionKind.PREVIEW
                    finalOriginalSha = senderOriginalSha256
                }

                val metaPhoto = MetaPhotoUpload(
                    v = META_PHOTO_VERSION,
                    assetId = item.candidateId,
                    cloudId = item.cloudId,
                    collection = collection,
                    wantedRevision = item.wantedRevision,
                    deliveryMode = PhotoDeliveryMode.PREVIEW_512,
                    renditionKind = renditionKind,
                    senderOriginalSha256 = finalOriginalSha,
                    submitterLocalId = trackedSnapshot.candidate.itemId,
                    rendition = RenditionIdentity(
                        renditionKind = renditionKind,
                        revision = currentRev,
                        transformReason = effectiveTransform,
                    ),
                )
                WantedPreparationOutcome.Upload(
                    filename = PREVIEW_SUBMITTED_FILENAME,
                    payload = PreparedPhotoPayload.InMemory(previewBytes),
                    metaPhoto = metaPhoto,
                    capturedAt = item.capturedAt,
                )
            }
        }
    }

    private fun mapPrepareFailure(
        failure: PhotoPrepareFailure,
        item: CollectionWantedItem,
        currentRev: String,
        makeNonCopy: (WantedNonCopyStatus, String?, String) -> WantedPreparationOutcome.NonCopy,
    ): WantedPreparationOutcome = when (failure) {
        PhotoPrepareFailure.PermissionLost -> WantedPreparationOutcome.HoldOffline
        PhotoPrepareFailure.Missing -> makeNonCopy(
            if (item.canReportGone) WantedNonCopyStatus.GONE else WantedNonCopyStatus.NOT_PRESENT,
            null,
            "Photo vanished during preparation",
        )
        PhotoPrepareFailure.CloudWaiting -> makeNonCopy(
            WantedNonCopyStatus.CLOUD_WAITING,
            null,
            "Photo is cloud-only",
        )
        PhotoPrepareFailure.RevisionChanged -> {
            noteRevisionChanged(item.candidateId, null)
            makeNonCopy(
                WantedNonCopyStatus.REVISION_CHANGED,
                null,
                "Photo changed during preparation",
            )
        }
        PhotoPrepareFailure.ExceedsMaxBytes -> makeNonCopy(
            if (item.deliveryMode == PhotoDeliveryMode.ORIGINAL) {
                WantedNonCopyStatus.UNSUPPORTED_ORIGINAL
            } else {
                WantedNonCopyStatus.UNAVAILABLE
            },
            if (item.deliveryMode == PhotoDeliveryMode.ORIGINAL) currentRev else null,
            "Photo exceeded maximum size limit",
        )
        is PhotoPrepareFailure.DecodeFailed -> makeNonCopy(WantedNonCopyStatus.UNAVAILABLE, null, failure.detail)
        is PhotoPrepareFailure.Unavailable -> makeNonCopy(WantedNonCopyStatus.UNAVAILABLE, null, failure.detail)
    }

    companion object {
        fun loadFromFile(file: File): PhotoFolderState {
            if (!file.isFile) return PhotoFolderState()
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return PhotoFolderState()
            return fromJsonText(text)
        }

        fun fromJsonText(text: String): PhotoFolderState = parse(text) ?: PhotoFolderState()

        /** The state for an opted-in folder whose own is gone, so all its photos may be older ones. */
        fun lost(firstId: Long): PhotoFolderState = PhotoFolderState(nextSeq = firstId).apply {
            optInExistingFolder(emptyList(), complete = false)
            activateNextScan = false
            initialSeedState = InitialSetupSeedState.RECONCILE
        }

        /** The state saved in [text], or `null` when it makes no sense. */
        fun parse(text: String): PhotoFolderState? {
            val root = runCatching { parseJson(text) as? Map<*, *> }.getOrNull() ?: return null
            val schema = asJsonInt(root["schema"]) ?: return null
            if (schema != PHOTO_STATE_SCHEMA) return null

            val items = TreeMap<String, TrackedPhotoItem>()
            asJsonMap(root["items"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return@forEach
                val parsed = TrackedPhotoItem.fromJson(v) ?: return@forEach
                items[ks] = parsed
            }

            val rejected = TreeMap<String, Pair<Long, Long>>()
            asJsonMap(root["rejected_headers"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return@forEach
                val pair = asJsonList(v) ?: return@forEach
                if (pair.size == 2) {
                    val s0 = asJsonLong(pair[0])
                    val s1 = asJsonLong(pair[1])
                    if (s0 != null && s1 != null) rejected[ks] = s0 to s1
                }
            }

            val preOptIn = ArrayList<PreOptInEntry>()
            asJsonList(root["pre_opt_in_excluded"])?.forEach { entry ->
                PreOptInEntry.fromJson(entry)?.let { preOptIn.add(it) }
            }

            val removedIds = TreeSet<String>()
            asJsonList(root["pending_removed_ids"])?.forEach { entry ->
                asJsonString(entry)?.let { removedIds.add(it) }
            }

            val wanted = TreeMap<String, PendingWantedLease>()
            asJsonMap(root["pending_wanted"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return@forEach
                val lease = PendingWantedLease.fromJson(v) ?: return@forEach
                wanted[ks] = lease
            }

            // Older attention_wanted_revisions included interrupted transfers. Retry those once.
            val attentionRevisions = TreeMap<String, String>()
            asJsonMap(root["refused_wanted_revisions"])?.forEach { (k, v) ->
                val ks = asJsonString(k) ?: return@forEach
                val vs = asJsonString(v) ?: return@forEach
                if (wanted[ks]?.item?.wantedRevision == vs) {
                    attentionRevisions[ks] = vs
                }
            }

            val rawInitial = root["pending_initial_range"]
                ?.let { RangeSpec.fromJson(it) }
                ?.takeIf { it == RangeSpec.none() }
            val rawRange = root["pending_range"]?.let { RangeSpec.fromJson(it) }
            val rangeExplicit = asJsonBoolean(root["pending_range_explicit"]) == true
            val rawWiden = root["pending_widen_range"]?.let { RangeSpec.fromJson(it) }
            val pendingWiden: RangeSpec?
            val pendingRange: RangeSpec?
            val pendingInitial: RangeSpec?
            when {
                rawWiden != null -> {
                    pendingWiden = rawWiden
                    pendingRange = null
                    pendingInitial = null
                }
                rawRange != null && (rangeExplicit || rawRange != RangeSpec.none()) -> {
                    pendingWiden = null
                    pendingRange = rawRange
                    pendingInitial = null
                }
                rawInitial != null || (rawRange == RangeSpec.none() && !rangeExplicit) -> {
                    pendingWiden = null
                    pendingRange = null
                    pendingInitial = RangeSpec.none()
                }
                else -> {
                    pendingWiden = null
                    pendingRange = null
                    pendingInitial = null
                }
            }

            val scanCompleted = asJsonBoolean(root["scan_completed"]) ?: false
            val state = PhotoFolderState(
                schema = schema,
                nextSeq = asJsonLong(root["next_seq"]) ?: 1L,
                items = items,
                rejectedHeaders = rejected,
                preOptInExcluded = preOptIn,
                inventoryOwed = asJsonBoolean(root["inventory_owed"]) ?: false,
                scanCompleted = scanCompleted,
                needsFullScan = asJsonBoolean(root["needs_full_scan"]) ?: true,
                walkPending = asJsonBoolean(root["walk_pending"]) ?: false,
                bootstrapZeroScanPending = asJsonBoolean(root["bootstrap_zero_scan_pending"]) ?: false,
                activateNextScan = asJsonBoolean(root["activate_next_scan"]) ?: false,
                initialSeedState = InitialSetupSeedState.fromWire(asJsonString(root["initial_seed_state"])),
                interpretationDirty = asJsonBoolean(root["interpretation_dirty"]) ?: false,
                keepOriginalsDirty = asJsonBoolean(root["keep_originals_dirty"]) ?: false,
                pauseDirty = asJsonBoolean(root["pause_dirty"]) ?: false,
                facetDirty = asJsonBoolean(root["facet_dirty"]) ?: false,
                pendingInitialRange = pendingInitial,
                pendingRange = pendingRange,
                pendingWidenRange = pendingWiden,
                pendingRemovedIds = removedIds,
                pendingWanted = wanted,
                attentionWantedRevisions = attentionRevisions,
                recognizedExport = root["recognized_export"]?.let { RecognizedExportHint.fromJson(it) },
                historyOptedIn = asJsonBoolean(root["history_opted_in"]) ?: false,
                awaitingInitialRange = asJsonBoolean(root["awaiting_initial_range"]) ?: false,
                uncoveredSoftwarePrefixes = TreeSet<String>().apply {
                    asJsonList(root["uncovered_software_prefixes"])?.forEach { entry ->
                        asJsonString(entry)?.let { add(it) }
                    }
                },
            )
            for ((cid, lease) in state.pendingWanted) {
                val tracked = state.items[cid]
                val hasValidSync = tracked != null && tracked.syncedRevision != null && !tracked.reprobeRequired
                if (!hasValidSync) {
                    lease.boundRevision = null
                }
            }
            return state
        }
    }
}

private fun resolveTransformReason(outcome: PhotoEdgeMetadataResult.Extracted): String? = when {
    outcome.transformReason != null -> outcome.transformReason
    outcome.metadata.gpsIfdRedacted -> "android_gps_redacted"
    !outcome.sourceOriginalTrustworthy -> "provider_transformed"
    else -> null
}

private fun applyExtractedToCandidate(
    base: FolderPhotoCandidate,
    extracted: ExtractedPhotoMetadata,
    sidecarState: SidecarPairingState,
    sizeBytes: Long,
    mtimeMs: Long,
    availability: CloudAvailability,
): FolderPhotoCandidate = base.copy(
    // Do not synthesize an "edited" owner mark from filesystem byte-size changes.
    edited = false,
    screenshot = base.screenshot || extracted.hasScreenshotMark,
    captureTime = extracted.captureTime,
    fileModifiedAt = formatEpochMsRfc3339(mtimeMs),
    location = extracted.location,
    rating = extracted.rating,
    caption = extracted.caption,
    keywords = extracted.keywords,
    label = extracted.label,
    cameraMake = extracted.cameraMake,
    cameraModel = extracted.cameraModel,
    sidecar = sidecarState,
    availability = availability,
    fileBytes = sizeBytes,
    width = extracted.width,
    height = extracted.height,
    // Never populate album_ids from subdirectories or compute original SHA-256 during scan.
    albumIds = emptyList(),
    senderOriginalSha256 = null,
)

/** Convenience helper for platform edges implementing [PhotoEdge.inspectMetadata]. */
fun finalizeEdgeMetadata(
    extracted: ExtractedPhotoMetadata,
    sidecarState: SidecarPairingState,
    sidecarBytes: ByteArray?,
    counters: PhotoIoCounters,
): ExtractedPhotoMetadata {
    counters.recordHeaderRead(extracted.headerBytesRead)
    if (sidecarBytes != null) {
        counters.recordSidecarRead(sidecarBytes.size.toLong())
    }
    return mergeSidecarXmp(extracted, sidecarState, sidecarBytes)
}
