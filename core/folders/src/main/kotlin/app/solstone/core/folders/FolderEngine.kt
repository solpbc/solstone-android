// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TreeSet

private const val SETTLE_MS = 2_000L

/**
 * The size kept for a file that is held out before it could be read. The time kept with it is where the
 * chosen days start, which says whether it is older once it can be.
 */
private const val UNREAD_SIZE = -1L
private const val PHOTO_RETRY_BACKOFF_MS = 15_000L
private val RETRY_MS = longArrayOf(30_000L, 120_000L, 300_000L, 900_000L, 1_800_000L)
internal const val BACKGROUND_UNREADABLE_THRESHOLD = 2

/** Android stops a sync after ten minutes, so an upload's receipt can't come later than that. */
private const val MAX_SEND_MS = 600_000L

private const val LEFT_NAMES_KEPT = 10_000

/** Why the saved list of folders isn't in use. While it isn't, nothing is taken in, sent, deleted or saved. */
private enum class ListFault {
    /** It can't be read just now, and is read again at the next look. */
    UNREADABLE,

    /**
     * It is damaged or from a newer version. Only a folder the owner adds or a new journal starts a new
     * list, and this one is kept beside it.
     */
    UNUSABLE,
}

private enum class ScanOneOutcome {
    UNCHANGED,
    HEARTBEAT_ONLY,
    STRUCTURAL,
}

sealed class BeginSetupResult {
    data class Started(val folderId: String, val overlap: OverlapTarget?) : BeginSetupResult()
    data class AlreadyAdded(val existingId: String, val existingName: String) : BeginSetupResult()

    /** The saved list can't be added to just now. */
    data object NotSaved : BeginSetupResult()
}

sealed class ConfirmResult {
    data object Ok : ConfirmResult()
    data object NotFound : ConfirmResult()
    data object NoKindsSelected : ConfirmResult()
    data object Unreadable : ConfirmResult()

    /** It made way for a later choice. The folder is as it was before. */
    data object Stopped : ConfirmResult()
}

/** What has come up while the engine reads files. */
data class CalledAway(
    /** Another choice the owner has made is waiting. */
    val choice: Boolean = false,
    /** That choice can't wait for a setup: the app may be ended soon, or it is a new pairing. */
    val stopping: Boolean = false,
)

/** Walk snapshot retained outside the engine lock so bounded photo probes run without starving checks. */
data class PendingPhotoWalk(
    val walkId: Long,
    val folderId: String,
    val treeUri: String,
    val canonicalPath: String?,
    val allWalked: List<WalkedPhotoFile>,
    val photoWalked: List<WalkedPhotoFile>,
    val completeListing: Boolean,
    val allowRemote: Boolean,
    val authEpoch: Long = 0L,
    /** Photos that are there and couldn't be read. */
    val unreadPhotos: List<String> = emptyList(),
    val blockedPrefixes: Set<String> = emptySet(),
    val plannedProbePaths: MutableSet<String> = HashSet(),
    val completedProbePaths: MutableSet<String> = HashSet(),
    val existingCandidateIdsBefore: MutableSet<String> = HashSet(),
)

/** Snapshot handed to out-of-lock photo wanted preparation. */
data class PhotoWantedPrepContext(
    val folderId: String,
    val treeUri: String,
    val allowRemote: Boolean,
    val folderHealthy: Boolean,
    val photoState: PhotoFolderState,
    val items: List<CollectionWantedItem>,
    val photoSettleMs: Long,
    val authEpoch: Long = 0L,
)

/** Outgoing full-scan payload paired with the exact candidate/removal snapshot and scan version it was built from. */
data class PhotoFullScanPlan(
    val start: FolderPhotoScanStartRequest,
    val batches: List<FolderPhotoScanBatchRequest>,
    val finish: FolderPhotoScanFinishRequest,
    val sentCandidates: List<FolderPhotoCandidate>,
    val wasBootstrap: Boolean,
    val removedIdsSnapshot: Set<String>,
    val scanVersion: Long,
)

/** Result of preparing a full scan, distinguishing durable one-shot activation-spend failure from idle state. */
sealed class PhotoFullScanPlanOutcome {
    data object NoWork : PhotoFullScanPlanOutcome()
    data object PersistenceFailed : PhotoFullScanPlanOutcome()
    data class Ready(val plan: PhotoFullScanPlan) : PhotoFullScanPlanOutcome()
}

/** Outgoing configure payload paired with the per-field edit versions it was built from. */
data class PhotoConfigurePlan(
    val request: FolderPhotoConfigureRequest,
    val interpretationVersion: Long = 0L,
    val keepOriginalsVersion: Long = 0L,
    val pauseVersion: Long = 0L,
    val facetVersion: Long = 0L,
)

/** Non-null wrapper for actor-serialized photo steps so an actor timeout (`null`) never collapses to no-work or revocation. */
sealed class PhotoActorStep<out T> {
    data class Value<T>(val value: T) : PhotoActorStep<T>()
    data object NoWork : PhotoActorStep<Nothing>()
    data object Revoked : PhotoActorStep<Nothing>()
}

/** Live authorization status across pairing, capability, actor liveness, and folder policy. */
enum class PhotoAuthStatus {
    AUTHORIZED,
    REVOKED,
    PAIRING_LEFT,
    TIMED_OUT,
}

fun resolvePhotoAuthStatus(
    pairingBefore: Boolean,
    folderPhotosEnabled: Boolean,
    actorResult: Boolean?,
    pairingAfter: Boolean,
): PhotoAuthStatus = when {
    !pairingBefore || !pairingAfter -> PhotoAuthStatus.PAIRING_LEFT
    !folderPhotosEnabled -> PhotoAuthStatus.REVOKED
    actorResult == null -> PhotoAuthStatus.TIMED_OUT
    actorResult -> PhotoAuthStatus.AUTHORIZED
    else -> PhotoAuthStatus.REVOKED
}

fun isStillPhotoExt(ext: String?): Boolean =
    ext != null && ext.lowercase(Locale.ROOT) in SUPPORTED_STILL_EXTENSIONS

private fun FolderRecord.applyKindChoices(sharedPhotoPath: Boolean) {
    val entries = pending.listIterator()
    while (entries.hasNext()) {
        val event = entries.next()
        if (sharedPhotoPath && event.kind == FileKind.PHOTO && event.delivery == DeliveryMode.CONTENT) {
            entries.set(event.copy(delivery = DeliveryMode.METADATA_ONLY, contentHash = null, notePayload = null))
            continue
        }
        if (kinds.enabledFor(event.kind)) continue
        if (kinds.other) entries.set(event.copy(delivery = DeliveryMode.METADATA_ONLY, contentHash = null, notePayload = null))
        else entries.remove()
    }
    if (!kinds.other) files.replaceAll { _, file ->
        if (kinds.enabledFor(file.kind)) file else file.copy(pendingRevisionSaveMs = null, pendingRevisionHash = null)
    }
}

/** Once nothing from the import is waiting, its progress is over. */
private fun FolderRecord.endImportIfDone(): FolderRecord =
    if (pending.none { it.backfill }) copy(backfillDone = 0L, backfillTotal = 0L) else this

/**
 * Earlier versions kept changes that wait for bytes their file no longer has. One could never go, and
 * held everything else in its window.
 */
private fun FolderRecord.withoutStaleContent(): FolderRecord {
    files.replaceAll { _, file ->
        val text = file.lastNoteText
        val isNote = file.kind == FileKind.NOTE
        // Only a document that is taken in whole has a wait.
        val waits = !isNote && file.delivery == DeliveryMode.CONTENT
        file.copy(
            // Once the journal has had the file as a document, it no longer holds this text.
            lastNoteText = text?.takeIf { isNote || file.lastSentHash == sha256Hex(it.toByteArray()) },
            pendingRevisionSaveMs = file.pendingRevisionSaveMs.takeIf { waits },
            pendingRevisionHash = file.pendingRevisionHash.takeIf { waits },
        )
    }
    val dropped = pending.removeAll { ev ->
        val file = files[ev.relPath]
        if (!ev.needsItsFile() || ev.contentHash == null || file == null) return@removeAll false
        // Some were marked as notes, but a note's change carries its text.
        if (file.kind == FileKind.NOTE) return@removeAll file.contentHash != ev.contentHash
        if (ev.isRevision || file.contentHash != ev.contentHash || file.sizeBytes != ev.metadata.sizeBytes ||
            file.modifiedMs != ev.metadata.modifiedMs
        ) {
            // The file may have other bytes now, so the next look reads it. An earlier version could give
            // a new version's change the old one's hash, so those are always read.
            files[ev.relPath] = file.copy(contentHash = ev.contentHash, modifiedMs = 0L)
        }
        false
    }
    return if (dropped) endImportIfDone() else this
}

private fun FileKind.isTextKind(): Boolean =
    this == FileKind.NOTE || this == FileKind.DOCUMENT || this == FileKind.TRANSCRIPT

/** The paths a change names: the file's own, and the one it was renamed from. */
private fun PendingEvent.paths(): List<String> = listOfNotNull(relPath, previousPath)

/** The name a removal or a rename leaves. */
private fun PendingEvent.leftPath(): String? = if (verb == ActivityVerb.REMOVED) relPath else previousPath

/** Whether a change has to go in order with others at its name. Any file's removal or rename does. */
private fun PendingEvent.isOrdered(): Boolean =
    kind == FileKind.NOTE || verb == ActivityVerb.REMOVED || verb == ActivityVerb.RENAMED

/** Whether a change reads its file when it goes, so the file has to have the same bytes still. */
private fun PendingEvent.needsItsFile(): Boolean = delivery == DeliveryMode.CONTENT && notePayload == null

/** Whether a change brings a note's text. */
private fun PendingEvent.hasNoteText(): Boolean = kind == FileKind.NOTE && delivery == DeliveryMode.CONTENT

/**
 * Whether a change goes after any note text still waiting at its name. The journal lets go of a
 * note's text when a document arrives there.
 */
private fun PendingEvent.followsNote(): Boolean =
    kind.isTextKind() && !isOrdered() && delivery == DeliveryMode.CONTENT

/** Whether the journal may have a waiting change: it was tried, or its window closed so it could go. */
private fun PendingEvent.maybeSent(nowMs: Long): Boolean = tries > 0 || windowEndMs <= nowMs

/** Keep when the journal saw a name a note can have left, until something is there again. */
private fun MutableMap<String, Long>.recordLeft(ev: PendingEvent, noteExtensions: Set<String>) {
    if (ev.verb != ActivityVerb.REMOVED) remove(ev.relPath)
    val path = ev.leftPath() ?: return
    if (extensionLower(path) !in noteExtensions) return
    put(path, ev.eventMs)
    if (size > LEFT_NAMES_KEPT) entries.minByOrNull { it.value }?.let { remove(it.key) }
}

/**
 * Whether a newer change to [path] in [window] takes this one's place. A rename or a removal says
 * something else, so it stays.
 */
private fun PendingEvent.isReplacedAt(path: String, window: FolderWindow): Boolean =
    relPath == path && this.window == window && verb != ActivityVerb.RENAMED && verb != ActivityVerb.REMOVED

/**
 * When a change happened: the file's own time, or now when that isn't later than the note's [last]
 * change. The journal would ignore an older copy put back.
 */
private fun changeMs(fileMs: Long, last: Long?, nowMs: Long): Long {
    val ms = minOf(fileMs, nowMs)
    return if (last != null && ms <= last) nowMs else ms
}

/**
 * Multi-folder state machine and durable ledger.
 *
 * Pure JVM, zero Android imports. Handles:
 * - setup preview (zero uploads before explicit confirm)
 * - 5-minute window grouping (`HHMMSS_300`), newest-first delivery, with one note's changes oldest first
 * - note edit coalescing with exact-text undo in the same window
 * - 1-hour document/transcript revision cool-down
 * - rename detection (document ID or size+SHA-256, skipping full photo hashes on shared photo path)
 * - delete-before-send (drops unsent items cleanly; emits `removed` only after delivery)
 * - incomplete-listing protection (never deletes on an incomplete walk)
 * - 63-part chunking per segment upload
 * - `refused_files` fallback to details-only (`part: null`)
 * - pause without skipping (changes queue while paused and deliver on resume)
 * - shared photo-collection state, photos that wait until the journal says how they go, and
 *   delayed-write settling
 * - A new pairing keeps the granted folder and its waiting changes, and restarts setup.
 */
class FolderEngine(
    private val ledgerFile: File,
    private val fs: FolderFileSystem,
    private val clock: FolderClock = SystemFolderClock,
    private val photoSettleMs: Long = DEFAULT_PHOTO_SETTLE_MS,
    private val photoChangesChunkLimit: Int = DEFAULT_CHANGES_CHUNK_ITEMS,
) {
    internal var onReplaceFileForTest: ((File, Boolean) -> Unit)? = null
    private val photosStateDir: File = File(ledgerFile.parentFile ?: File("."), "photos")
    private val folders: MutableList<FolderRecord> = ArrayList()
    private val pendingPhotoTurnOffs: MutableSet<String> = TreeSet()
    private var unreadFolders: List<Any?> = emptyList()
    private var listFault: ListFault? = null
    private val photoStates: MutableMap<String, PhotoFolderState> = LinkedHashMap()

    /** The list has changes that couldn't be saved yet. */
    var isListUnsaved: Boolean = false
        private set

    /** Folders whose photo state couldn't be saved yet. */
    private val unsavedPhotos: MutableSet<String> = HashSet()

    /** Folders with a choice the owner made that isn't saved yet. */
    private val unsavedChoices: MutableSet<String> = HashSet()

    /** Folders whose photo state goes once the choice that lets go of it is saved. */
    private val letGo: MutableSet<String> = HashSet()

    /** A journal was paired, and the folders haven't gone back to setup for it yet. */
    private var isSetupOwed: Boolean = false

    /**
     * Says after a restart that a journal was paired and what is saved doesn't have it, so nothing found
     * in between goes to that journal. It goes once the folders are saved.
     */
    private val setupOwedFile: File = File(ledgerFile.path + ".setup-owed")
    private var hasSetupMark: Boolean = setupOwedFile.exists()

    /** Folders whose photo state can't be read just now. Their photos wait until it can. */
    private val unreadPhotos: MutableSet<String> = HashSet()
    private val pendingPhotoWalks: MutableMap<String, PendingPhotoWalk> = LinkedHashMap()
    private val photoSettlingDeadlinesMs: MutableMap<String, Long> = LinkedHashMap()
    private val softwarePackagesRechecking: MutableSet<String> = HashSet()
    private var nextPhotoWalkId: Long = 1L
    private var nextPhotoAuthEpoch: Long = 1L

    /** The upload handed out last, until its receipt. A look can run while it is on its way. */
    private var sending: SegmentDelivery? = null
    private var sendingUntilMs: Long = 0L
    private val photoAuthEpochs: MutableMap<String, Long> = HashMap()

    fun photoAuthEpoch(folderId: String): Long = photoAuthEpochs[folderId] ?: 0L

    private fun bumpPhotoAuthEpoch(folderId: String) {
        photoAuthEpochs[folderId] = nextPhotoAuthEpoch++
        pendingPhotoWalks.remove(folderId)
    }

    /**
     * Single narrow live authorization check for in-flight folder-photo sync and wanted delivery.
     *
     * Verifies the folder still exists at [expectedEpoch], shared folder-photo network sync is
     * enabled, the folder mode allows photo sync, and live [PhotoFolderState] exists without ever
     * recreating deleted state. When [requirePixelDelivery] is `true`, also enforces active
     * unpaused healthy delivery state (`ON`, `!appPaused`, `attention == null`, clean scan/config)
     * and — when [wantedItem] is supplied — that the exact `(candidateId, wantedRevision)` lease is
     * still pending.
     */
    fun isPhotoPassAuthorized(
        folderId: String,
        expectedEpoch: Long,
        appPaused: Boolean,
        requirePixelDelivery: Boolean = false,
        requireScanMetadata: Boolean = false,
        wantedItem: CollectionWantedItem? = null,
    ): Boolean {
        if (photoAuthEpoch(folderId) != expectedEpoch) return false
        val folder = folderById(folderId) ?: return false
        if (!folder.sharedPhotoPathActive()) return false
        if (folder.mode != FolderMode.ON && folder.mode != FolderMode.PAUSED) return false
        val ps = photoStates[folderId] ?: return false
        if ((requirePixelDelivery || requireScanMetadata) && folderId in softwarePackagesRechecking) {
            return false
        }
        if (requireScanMetadata && !requirePixelDelivery) {
            return folder.mode == FolderMode.ON && !appPaused && folder.attention == null
        }
        if (!requirePixelDelivery) return true

        if (folder.mode != FolderMode.ON || appPaused || folder.attention != null) return false
        if (!ps.scanCompleted || ps.needsFullScan || ps.hasPendingConfigure()) return false
        if (wantedItem != null) {
            if (ps.journalPaused || ps.lastStatus?.state == PhotoCollectionState.OFF) return false
            val lease = ps.pendingWanted[wantedItem.candidateId] ?: return false
            if (lease.item.wantedRevision != wantedItem.wantedRevision) return false
        }
        return true
    }

    var supported: SupportedList = SupportedList()
        private set

    var journalSupportsFolderPhotos: Boolean? = null
        private set

    init {
        openList()
    }

    /** `true` while there is something to read or save at the next look, even with no folder on. */
    val owesLook: Boolean
        get() = listFault == ListFault.UNREADABLE || isListUnsaved || unsavedPhotos.isNotEmpty()

    /** `false` while the saved list can't be read, or is damaged or from a newer version. */
    val isListUsable: Boolean get() = listFault == null

    val hasUnsavedChoice: Boolean get() = unsavedChoices.isNotEmpty()

    /** Asked before each file is read. */
    var calledAway: () -> CalledAway = { CalledAway() }

    private var isLookCutShort = false

    /** Whether a look has stopped part-way since this was last asked, so another one is due. */
    fun takeCutShortLook(): Boolean = isLookCutShort.also { isLookCutShort = false }

    /** A waiting choice, such as Off, goes before the files a look still has to read. */
    private fun stopsForAChoice(): Boolean = calledAway().choice.also { if (it) isLookCutShort = true }

    /** Work the owner asked for goes on past a later choice, unless that one can't wait for it. */
    private fun stopsBeforeTheEnd(): Boolean = calledAway().let { it.choice && it.stopping }

    private fun openList() {
        val checked: Map<String, CheckedHeartbeat>
        val ledger = when (val read = FolderLedgerStore.read(ledgerFile)) {
            LedgerRead.FirstRun -> {
                checked = emptyMap()
                LoadedLedger(ArrayList())
            }
            is LedgerRead.Loaded -> {
                checked = FolderLedgerStore.readChecked(ledgerFile)
                read.ledger
            }
            LedgerRead.Unreadable -> {
                listFault = ListFault.UNREADABLE
                return
            }
            LedgerRead.Unusable -> {
                listFault = ListFault.UNUSABLE
                return
            }
        }
        listFault = null
        ledger.folders.mapTo(folders) { raw ->
            val merged = if ((raw.mode == FolderMode.ON || raw.mode == FolderMode.PAUSED) && raw.lastCheckedMs != null) {
                val hb = checked[raw.id]
                if (hb != null) {
                    val nextChecked = hb.lastCheckedMs?.let { maxOf(raw.lastCheckedMs, it) } ?: raw.lastCheckedMs
                    val nextThrough = if (raw.inventory.through != null && hb.through != null) {
                        maxOf(raw.inventory.through, hb.through)
                    } else {
                        raw.inventory.through
                    }
                    raw.copy(
                        lastCheckedMs = nextChecked,
                        inventory = if (nextThrough != raw.inventory.through) {
                            raw.inventory.copy(through = nextThrough)
                        } else {
                            raw.inventory
                        },
                    )
                } else {
                    raw
                }
            } else {
                raw
            }
            merged.copy(name = boundedFolderName(merged.name)).also { record ->
                record.applyKindChoices(sharedPhotoPath = false)
                dateAfterRemovals(record)
            }.withoutStaleContent()
        }
        pendingPhotoTurnOffs.addAll(ledger.pendingPhotoTurnOffs)
        unreadFolders = ledger.unreadFolders
        loadPhotoStates()
        // Folders that couldn't be read still own what is here.
        if (unreadFolders.isEmpty() && !setAsideListFile(1).exists()) sweepOrphanPhotoStates()
        if (isSetupOwed || hasSetupMark) returnToSetup()
    }

    /** Read a list again that couldn't be read before, with what the journal has said meanwhile. */
    private fun readListAgain() {
        if (listFault != ListFault.UNREADABLE) return
        openList()
        if (listFault != null) return
        val photosSupported = journalSupportsFolderPhotos
        journalSupportsFolderPhotos = null
        setJournalSupportsFolderPhotos(photosSupported)
        val list = supported
        supported = SupportedList()
        updateSupported(list)
    }

    /** Where a list this version can't use is kept, the [n]th time. */
    private fun setAsideListFile(n: Int): File =
        File(ledgerFile.path + ".unread" + if (n == 1) "" else "-$n")

    /** Make way for a new list. The one it replaces is kept. Returns `false` when it can't be. */
    private fun startNewList(): Boolean {
        val aside = generateSequence(1) { it + 1 }.map(::setAsideListFile).first { !it.exists() }
        val isMoved = runCatching { Files.move(ledgerFile.toPath(), aside.toPath()) }.isSuccess
        if (isMoved) {
            FolderLedgerStore.deleteChecked(ledgerFile)
            listFault = null
        }
        return isMoved
    }

    private fun photoStateFile(folderId: String): File? {
        if (folderId.isEmpty() || '/' in folderId || '\\' in folderId || ".." in folderId || folderId == ".") {
            return null
        }
        return File(photosStateDir, "$folderId.json")
    }

    /** Photo state that makes no sense is kept beside the one that replaces it. */
    private fun unreadPhotoStateFile(file: File): File = File(file.parentFile, "${file.name}.unread")

    private fun loadPhotoStates() {
        for (folder in folders) {
            try {
                loadPhotoState(folder)?.let { photoStates[folder.id] = it }
            } catch (_: IOException) {
                unreadPhotos.add(folder.id)
            }
        }
    }

    /** What is saved about a folder's photos. Throws when it can't be read just now. */
    private fun loadPhotoState(folder: FolderRecord): PhotoFolderState? {
        val file = photoStateFile(folder.id) ?: return null
        val isOptedIn = folder.photoPathOptedIn == true
        val bytes = try {
            Files.readAllBytes(file.toPath())
        } catch (_: NoSuchFileException) {
            // Nothing is kept for a folder until its setup is confirmed with photos on.
            val isLost = isOptedIn && folder.mode != FolderMode.SETTING_UP && folder.kinds.photos
            return if (isLost) lostPhotoState() else null
        } catch (e: IOException) {
            if (isOptedIn) throw e
            return null
        }
        val state = PhotoFolderState.parse(bytes.toString(Charsets.UTF_8))
        if (state != null || !isOptedIn) return state
        setAsidePhotoState(file)
        return lostPhotoState()
    }

    private fun setAsidePhotoState(file: File) {
        runCatching {
            Files.move(file.toPath(), unreadPhotoStateFile(file).toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun lostPhotoState(): PhotoFolderState = PhotoFolderState.lost(firstId = clock.nowMs())

    /**
     * Read a folder's photo state again if it couldn't be read before. A new choice about the folder
     * doesn't wait for it: what still can't be read is set aside.
     */
    private fun readPhotosAgain(folderId: String, isChoice: Boolean) {
        if (folderId !in unreadPhotos) return
        val folder = folderById(folderId) ?: return
        val state = try {
            loadPhotoState(folder)
        } catch (_: IOException) {
            if (!isChoice) return
            photoStateFile(folderId)?.let(::setAsidePhotoState)
            lostPhotoState()
        }
        unreadPhotos.remove(folderId)
        if (state != null) photoStates[folderId] = state
        // What waited meanwhile was queued without knowing how photos go.
        if (folder.sharedPhotoPathActive()) {
            folder.applyKindChoices(sharedPhotoPath = true)
            save()
        }
    }

    private fun sweepOrphanPhotoStates() {
        val entries = photosStateDir.listFiles() ?: return
        val live = folders.mapTo(HashSet()) { it.id }
        for (entry in entries) {
            if (!entry.isFile) continue
            val name = entry.name
            val state = name.removeSuffix(".unread")
            val id = if (state.endsWith(".json")) state.removeSuffix(".json") else null
            if (id == null || id !in live) {
                runCatching { entry.delete() }
            }
        }
    }

    private fun savePhotoState(folderId: String): Boolean {
        val state = photoStates[folderId] ?: return false
        val file = photoStateFile(folderId) ?: return false
        val isSaved = state.saveToFile(file, onWrite = onReplaceFileForTest)
        if (isSaved) unsavedPhotos.remove(folderId) else unsavedPhotos.add(folderId)
        noteSaved()
        return isSaved
    }

    private fun deletePhotoStateFile(folderId: String) {
        val file = photoStateFile(folderId) ?: return
        runCatching { file.delete() }
        runCatching { unreadPhotoStateFile(file).delete() }
    }

    private fun FolderRecord.sharedPhotoPathLocal(): Boolean =
        usesSharedPhotoPathLocally(journalSupportsFolderPhotos)

    private fun FolderRecord.sharedPhotoPathActive(): Boolean =
        id !in unreadPhotos && usesSharedPhotoPathOnNetwork(journalSupportsFolderPhotos)

    /**
     * An opted-in folder's photos wait here unread until the journal says whether it takes folder
     * photos, because that decides how they may go. They wait too while what is saved about them can't
     * be read.
     */
    private fun FolderRecord.holdsPhotos(): Boolean =
        photoPathOptedIn == true && (journalSupportsFolderPhotos == null || id in unreadPhotos)

    private fun PendingEvent.isPhotoContent(): Boolean =
        kind == FileKind.PHOTO && delivery == DeliveryMode.CONTENT

    private fun FolderRecord.effectiveDelivery(kind: FileKind, rawDelivery: DeliveryMode): DeliveryMode =
        if (sharedPhotoPathActive() && kind == FileKind.PHOTO && rawDelivery == DeliveryMode.CONTENT) {
            DeliveryMode.METADATA_ONLY
        } else {
            rawDelivery
        }

    /**
     * How a change goes, with the hash of the bytes it would send. A photo that waits for the journal
     * isn't read. `null` for a file that can't be read just now, so the next look tries again. One the app
     * isn't allowed to read goes as details only.
     */
    private fun readForSending(
        folder: FolderRecord,
        file: WalkedFile,
        kind: FileKind,
        delivery: DeliveryMode,
        noteBytes: ByteArray?,
    ): Pair<DeliveryMode, String?>? {
        if (delivery != DeliveryMode.CONTENT || (kind == FileKind.PHOTO && folder.holdsPhotos())) return delivery to null
        val hash = when {
            noteBytes != null -> sha256Hex(noteBytes)
            // A note goes as its text.
            kind == FileKind.NOTE -> null
            else -> fs.sha256Hex(folder.treeUri, file.documentId, file.relPath, supported.maxContentBytes)
        }
        return when {
            hash != null -> delivery to hash
            fs.isReadRefused(folder.treeUri, file.documentId, file.relPath) -> DeliveryMode.METADATA_ONLY to null
            else -> null
        }
    }

    private fun FolderRecord.usesDelayedPhotoSettle(): Boolean =
        sharedPhotoPathLocal() ||
            suggestFolderInterpretation(treeUri, canonicalPath) == FolderInterpretation.PERSONAL_PHOTO_COLLECTION

    private fun isDelayedPhotoWrite(
        folder: FolderRecord,
        file: WalkedFile,
        nowMs: Long,
        knownScreenshot: Boolean,
    ): Boolean {
        if (!folder.usesDelayedPhotoSettle()) return false
        if (knownScreenshot) return false
        if (!isStillPhotoExt(file.metadata.extension)) return false
        if (isAndroidScreenshotSubtree(folder.canonicalPath, file.relPath)) return false
        return isPhotoSettling(nowMs, file.metadata.modifiedMs, photoSettleMs)
    }

    private fun recordSettleDeadline(folderId: String, modifiedMs: Long) {
        val deadline = modifiedMs + photoSettleMs
        val current = photoSettlingDeadlinesMs[folderId]
        if (current == null || deadline < current) {
            photoSettlingDeadlinesMs[folderId] = deadline
        }
    }

    private fun PendingEvent.hasLiveContentAt(path: String): Boolean =
        relPath == path && needsItsFile()

    private fun readClassification(tree: String, id: String?, path: String, ext: String?, size: Long): ByteArray? {
        val limit = classificationLimit(ext, supported) ?: return null
        return if (size <= limit) fs.readBytes(tree, id, path, limit) else null
    }

    private fun resolveScreenshot(
        treeUri: String,
        file: WalkedFile,
        kinds: FolderKinds,
    ): Boolean? {
        if (!needsScreenshotCheck(file.metadata.extension, kinds, supported)) return false
        return fs.isScreenshot(treeUri, file.documentId, file.relPath, file.sizeBytes, file.modifiedMs)
    }

    fun setJournalSupportsFolderPhotos(supported: Boolean?) {
        val prev = journalSupportsFolderPhotos
        journalSupportsFolderPhotos = supported
        if (prev != supported && !(prev == null && supported == true)) {
            val affected = LinkedHashSet<String>()
            folders.forEach { affected.add(it.id) }
            affected.addAll(pendingPhotoWalks.keys)
            affected.addAll(pendingPhotoTurnOffs)
            for (id in affected) {
                bumpPhotoAuthEpoch(id)
            }
        }
        var changed = false
        if (supported == true) {
            for (i in folders.indices) {
                val f = folders[i]
                if (f.mode == FolderMode.SETTING_UP && !f.returning && f.photoPathOptedIn == null) {
                    val updated = f.copy(
                        photoPathOptedIn = true,
                        photoInterpretation = f.photoInterpretation
                            ?: suggestFolderInterpretation(f.treeUri, f.canonicalPath),
                    )
                    updated.applyKindChoices(updated.sharedPhotoPathActive())
                    folders[i] = updated
                    changed = true
                } else if (f.usesSharedPhotoPathOnNetwork(true)) {
                    val before = f.pending.count { it.kind == FileKind.PHOTO && it.delivery == DeliveryMode.CONTENT }
                    f.applyKindChoices(true)
                    val after = f.pending.count { it.kind == FileKind.PHOTO && it.delivery == DeliveryMode.CONTENT }
                    if (before != after) changed = true
                }
            }
        }
        if (changed) save()
    }

    internal var recognizeTranscript: (String, ByteArray?) -> Layout = ::transcriptLayout
    private val awaitingClassification = mutableSetOf<String>()

    fun updateSupported(list: SupportedList) {
        applySupported(list)
    }

    private fun applySupported(list: SupportedList): Boolean {
        if (supported == list && awaitingClassification.isEmpty()) return false
        val retryOnly = supported == list
        val previouslyBlocked = awaitingClassification.toSet()
        awaitingClassification.clear()
        supported = list
        var changed = false
        for (folder in folders) {
            val entries = folder.pending.listIterator()
            while (entries.hasNext()) {
                val event = entries.next()
                if (retryOnly && event.id !in previouslyBlocked) continue
                if (event.verb == ActivityVerb.REMOVED) continue
                if (event.verb == ActivityVerb.RENAMED && event.delivery != DeliveryMode.CONTENT) continue
                // A refused attachment has already fallen back to details. Only unrecognized
                // files can acquire content when a new extension becomes supported.
                if (event.delivery != DeliveryMode.CONTENT && event.kind != FileKind.OTHER) continue
                val ext = event.metadata.extension ?: continue
                val overlap = list.needsTranscriptProbe(ext, event.metadata.sizeBytes)
                val document = event.kind == FileKind.DOCUMENT && ext in list.transcriptExtensions
                val retry = event.id in previouslyBlocked
                if (event.kind != FileKind.OTHER && event.kind != FileKind.NOTE && !document &&
                    !(retry && event.kind == FileKind.TRANSCRIPT && overlap)) continue
                if (ext !in list.documentExtensions && ext !in list.transcriptExtensions) continue
                if (stopsForAChoice()) {
                    awaitingClassification.add(event.id)
                    continue
                }
                // An existence check later in the pass cannot replace a failed classification.
                if (overlap || retry) awaitingClassification.add(event.id)
                val snapshot = event.notePayload?.toByteArray()
                val meta = if (snapshot != null) event.metadata else {
                    val live = fs.stat(folder.treeUri, event.documentId, event.relPath) ?: continue
                    if (live.sizeBytes != event.metadata.sizeBytes || live.modifiedMs != event.metadata.modifiedMs) {
                        // Wait until a settled walk has reconciled this exact version.
                        val tracked = folder.files[event.relPath] ?: continue
                        if (tracked.sizeBytes != live.sizeBytes || tracked.modifiedMs != live.modifiedMs ||
                            tracked.documentId != event.documentId) continue
                    }
                    live
                }
                val bytes = snapshot ?: readClassification(folder.treeUri, event.documentId, event.relPath, ext, meta.sizeBytes)
                if (retry && bytes == null && classificationLimit(ext, list)?.let { meta.sizeBytes <= it } == true) continue
                val (kind, rawDelivery) = classifyFile(ext, meta.sizeBytes, false, bytes, folder.kinds, list, recognizeTranscript)
                    ?: run {
                        awaitingClassification.add(event.id)
                        continue
                    }
                val delivery = folder.effectiveDelivery(kind, rawDelivery)
                val refreshLiveHash = overlap && snapshot == null
                if ((kind == event.kind && !refreshLiveHash) ||
                    (kind != FileKind.DOCUMENT && kind != FileKind.TRANSCRIPT && kind != FileKind.OTHER)) {
                    awaitingClassification.remove(event.id)
                    continue
                }
                val hash = if (delivery == DeliveryMode.CONTENT) {
                    bytes?.let(::sha256Hex)
                        ?: fs.sha256Hex(folder.treeUri, event.documentId, event.relPath, list.maxContentBytes)
                        ?: continue
                } else null
                awaitingClassification.remove(event.id)
                if (kind == event.kind && delivery == event.delivery && meta == event.metadata && hash == event.contentHash) continue
                if (delivery == DeliveryMode.IGNORE) entries.remove()
                else entries.set(event.copy(
                    kind = kind, delivery = delivery, contentHash = hash, metadata = meta,
                    notePayload = event.notePayload.takeIf { delivery == DeliveryMode.CONTENT },
                ))
                if (snapshot == null) folder.files[event.relPath]?.let {
                    folder.files[event.relPath] = it.copy(kind = kind, delivery = delivery, contentHash = hash)
                }
                changed = true
            }
        }
        return if (changed) save() else false
    }

    fun folderRecords(): List<FolderRecord> = folders.toList()

    fun folderById(folderId: String): FolderRecord? = folders.firstOrNull { it.id == folderId }

    fun photoState(folderId: String): PhotoFolderState? = photoStates[folderId]

    /** Save the list. What couldn't be saved is tried again at every look. */
    fun save(): Boolean {
        if (listFault != null) return false
        isListUnsaved = !FolderLedgerStore.save(
            ledgerFile,
            folders,
            pendingPhotoTurnOffs,
            unreadFolders,
            onWrite = onReplaceFileForTest,
        )
        if (!isListUnsaved) deleteWhatWasLetGo()
        noteSaved()
        return !isListUnsaved
    }

    /**
     * Save a choice the owner made about a folder. It counts from now on either way, and the owner is
     * told while it isn't saved.
     */
    private fun saveChoice(folderId: String) {
        if (!save() || folderId in unsavedPhotos) unsavedChoices.add(folderId)
    }

    private fun noteSaved() {
        if (isListUnsaved || listFault != null) return
        unsavedChoices.retainAll(unsavedPhotos)
        if (hasSetupMark && !isSetupOwed && unsavedPhotos.isEmpty()) {
            setupOwedFile.delete()
            hasSetupMark = setupOwedFile.exists()
        }
    }

    /** Until a choice is saved, a restart goes back to the one before it, which needs these files. */
    private fun deleteWhatWasLetGo() {
        for (id in letGo) {
            if (id !in photoStates) deletePhotoStateFile(id)
        }
        letGo.clear()
    }

    /** Try again to read or save what couldn't be before. */
    fun settleWhatIsOwed() {
        readListAgain()
        for (id in unsavedPhotos.toList()) {
            if (id in photoStates) savePhotoState(id) else unsavedPhotos.remove(id)
        }
        if (isListUnsaved) save()
        noteSaved()
    }

    fun beginSetup(
        treeUri: String,
        displayName: String,
        label: String,
        canonicalPath: String?,
        obsidian: FolderIdentity? = null,
        screenshots: FolderIdentity? = null,
    ): BeginSetupResult {
        readListAgain()
        if (listFault == ListFault.UNREADABLE) return BeginSetupResult.NotSaved
        val existingIds = folders.map {
            FolderIdentity(it.id, it.treeUri, it.canonicalPath, it.name)
        }
        val overlapOutcome = detectOverlap(
            candidateTreeUri = treeUri,
            candidatePath = canonicalPath,
            obsidian = obsidian,
            screenshots = screenshots,
            existingFolders = existingIds,
        )
        if (overlapOutcome is OverlapOutcome.AlreadyAdded) {
            return BeginSetupResult.AlreadyAdded(overlapOutcome.id, overlapOutcome.name)
        }
        val overlap = (overlapOutcome as? OverlapOutcome.Overlap)?.target
        val normalizedPath = normalizePathForOverlap(canonicalPath)
        val stableKey = normalizedPath ?: treeUri
        var candidateId = makeFolderId(displayName, stableKey)
        if (folders.any { it.id == candidateId }) {
            candidateId = makeFolderId(displayName, "$stableKey#${folders.size + 1}")
        }
        val suggestedInterpretation = suggestFolderInterpretation(treeUri, normalizedPath)
        val record = FolderRecord(
            id = candidateId,
            treeUri = treeUri,
            name = boundedFolderName(displayName),
            label = label.trim().ifBlank { displayName },
            canonicalPath = normalizedPath,
            mode = FolderMode.SETTING_UP,
            returning = false,
            kinds = FolderKinds(),
            facet = null,
            overlap = overlap,
            selectedSpan = FolderSpan.LAST_30_DAYS,
            photoPathOptedIn = if (journalSupportsFolderPhotos == true) true else null,
            photoInterpretation = suggestedInterpretation,
        )
        if (listFault != null && !startNewList()) return BeginSetupResult.NotSaved
        folders.add(record)
        bumpPhotoAuthEpoch(record.id)
        saveChoice(record.id)
        return BeginSetupResult.Started(record.id, overlap)
    }

    fun setKinds(folderId: String, kinds: FolderKinds): Boolean {
        if (!kinds.anySelected()) return false
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val prev = folders[idx]
        val wasPhotos = prev.kinds.photos
        val photoOptedIn = prev.photoPathOptedIn == true
        val keptRefused = prev.refusedFiles.filterTo(LinkedHashSet()) { rel ->
            val tracked = prev.files[rel]
            tracked == null || kinds.enabledFor(tracked.kind)
        }
        val updated = prev.copy(kinds = kinds, preview = null, refusedFiles = keptRefused)
        updated.applyKindChoices(updated.sharedPhotoPathActive())
        folders[idx] = updated
        if (wasPhotos != kinds.photos) {
            bumpPhotoAuthEpoch(folderId)
        }
        if (photoOptedIn) {
            if (wasPhotos && !kinds.photos) {
                pendingPhotoTurnOffs.add(folderId)
                pendingPhotoWalks.remove(folderId)
                photoSettlingDeadlinesMs.remove(folderId)
                photoStates[folderId]?.let { ps ->
                    ps.pendingWanted.clear()
                    ps.attentionWantedRevisions.clear()
                    ps.uncoveredSoftwarePrefixes.clear()
                    ps.runtimeCollection = null
                    ps.journalPaused = false
                    ps.settleHoldUntilMs = null
                    ps.needsFullScan = true
                    ps.walkPending = true
                    ps.scanVersion += 1L
                    savePhotoState(folderId)
                }
            } else if (!wasPhotos && kinds.photos) {
                pendingPhotoTurnOffs.remove(folderId)
                val ps = photoStates.getOrPut(folderId) { newPhotoState() }
                ps.uncoveredSoftwarePrefixes.clear()
                ps.needsFullScan = true
                ps.walkPending = true
                ps.activateNextScan = true
                ps.retryAfterMs = null
                if (ps.pendingRange == null && ps.pendingWidenRange == null) {
                    ps.pendingInitialRange = RangeSpec.none()
                }
                if (!ps.scanCompleted) {
                    ps.initialSeedState = InitialSetupSeedState.PENDING
                    ps.interpretationDirty = false
                    ps.keepOriginalsDirty = false
                    ps.facetDirty = false
                    ps.pauseDirty = updated.mode == FolderMode.PAUSED
                    ps.interpretationVersion += 1L
                    ps.keepOriginalsVersion += 1L
                    ps.facetVersion += 1L
                    ps.pauseVersion += 1L
                }
                ps.scanVersion += 1L
                savePhotoState(folderId)
            }
        }
        saveChoice(folderId)
        return true
    }

    /**
     * Prospective/future-only opt-in to the shared folder-photo path.
     * For an existing configured folder (`mode != SETTING_UP`), holds out every photo that is already
     * there until explicit [scanOlderPhotos] or [unlockPhotoHistory].
     */
    fun optInFolderPhotos(folderId: String): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        if (current.mode != FolderMode.SETTING_UP) {
            val listing = runCatching {
                fs.walk(current.treeUri, { false }, current.includesSoftwarePackages())
            }.getOrNull() as? WalkOutcome.Ok
            val photos = listing?.let { it.files + it.photoPlaceholders }.orEmpty().filter {
                isStillPhotoExt(it.metadata.extension) && current.files[it.relPath]?.kind != FileKind.SCREENSHOT
            }
            val ps = photoStates.getOrPut(folderId) { newPhotoState() }
            ps.optInExistingFolder(
                existing = photos.map { PreOptInEntry(it.relPath, it.documentId, it.sizeBytes, it.modifiedMs) } +
                    listing?.listedUnreadPhotos.orEmpty(),
                complete = listing?.knowsPhotoInventory() == true,
                paused = current.mode == FolderMode.PAUSED,
            )
            savePhotoState(folderId)
        }
        pendingPhotoTurnOffs.remove(folderId)
        bumpPhotoAuthEpoch(folderId)
        val updated = current.copy(
            photoPathOptedIn = true,
            photoInterpretation = current.photoInterpretation
                ?: suggestFolderInterpretation(current.treeUri, current.canonicalPath),
            preview = null,
        )
        if (updated.sharedPhotoPathActive()) updated.applyKindChoices(sharedPhotoPath = true)
        folders[idx] = updated
        saveChoice(folderId)
        return true
    }

    /** The journal may know ids from an earlier state for this folder, so these start from the clock. */
    private fun newPhotoState(): PhotoFolderState = PhotoFolderState(nextSeq = clock.nowMs())

    /**
     * Enables or disables the shared folder-photo path in both setup and steady states.
     * Turning on in steady state is prospective.
     */
    fun setPhotoPathOptedIn(folderId: String, optedIn: Boolean): Boolean {
        if (optedIn) return optInFolderPhotos(folderId)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        val hadPhotoState = photoStates.remove(folderId) != null
        unreadPhotos.remove(folderId)
        unsavedPhotos.remove(folderId)
        letGo.add(folderId)
        if (hadPhotoState || (current.photoPathOptedIn == true && current.mode != FolderMode.SETTING_UP)) {
            pendingPhotoTurnOffs.add(folderId)
        }
        pendingPhotoWalks.remove(folderId)
        photoSettlingDeadlinesMs.remove(folderId)
        bumpPhotoAuthEpoch(folderId)
        folders[idx] = current.copy(
            photoPathOptedIn = false,
            photoHistoryOptedIn = null,
            preview = null,
        )
        saveChoice(folderId)
        return true
    }

    fun setPhotoInterpretation(folderId: String, interpretation: FolderInterpretation): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        folders[idx] = folders[idx].copy(photoInterpretation = interpretation)
        photoStates[folderId]?.let { ps ->
            if (folders[idx].mode != FolderMode.SETTING_UP) {
                ps.interpretationDirty = true
                ps.interpretationVersion += 1L
                savePhotoState(folderId)
            }
        }
        saveChoice(folderId)
        return true
    }

    fun setPhotoKeepOriginals(folderId: String, enabled: Boolean): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        folders[idx] = folders[idx].copy(keepOriginals = if (enabled) true else null)
        photoStates[folderId]?.let { ps ->
            if (folders[idx].mode != FolderMode.SETTING_UP) {
                ps.keepOriginalsDirty = true
                ps.keepOriginalsVersion += 1L
                savePhotoState(folderId)
            }
        }
        saveChoice(folderId)
        return true
    }

    /**
     * Releases held-out pre-opt-in photos for a metadata-only scan while keeping `range = none`,
     * populating journal `history_estimates` without selecting or copying older pixels.
     */
    fun scanOlderPhotos(folderId: String): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        if (current.photoPathOptedIn != true) return false
        val ps = photoStates.getOrPut(folderId) { newPhotoState() }
        // A look already under way left out what was held out until now.
        pendingPhotoWalks.remove(folderId)
        ps.scanOlderPhotos()
        savePhotoState(folderId)
        saveChoice(folderId)
        return true
    }

    /** Explicitly unlock historical photo selection for a chosen [range]. */
    fun unlockPhotoHistory(folderId: String, range: RangeSpec): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        if (current.photoPathOptedIn != true) return false
        folders[idx] = current.copy(photoHistoryOptedIn = true)
        val ps = photoStates.getOrPut(folderId) { newPhotoState() }
        pendingPhotoWalks.remove(folderId)
        ps.unlockHistory(range)
        savePhotoState(folderId)
        saveChoice(folderId)
        return true
    }

    fun setReadRemoteContents(folderId: String, enabled: Boolean): Boolean {
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        val changed = current.readsRemoteContents() != enabled
        folders[idx] = current.copy(readRemoteContents = if (enabled) true else null)
        if (changed) {
            bumpPhotoAuthEpoch(folderId)
        }
        saveChoice(folderId)
        return true
    }

    fun setIncludeSoftwarePackages(folderId: String, enabled: Boolean): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        if (current.includesSoftwarePackages() == enabled) return false

        bumpPhotoAuthEpoch(folderId)
        if (enabled) {
            softwarePackagesRechecking.remove(folderId)
            var nextSpanPrefixes = current.softwareSpanPrefixes
            var nextInventory = current.inventory
            if (current.mode == FolderMode.ON || current.mode == FolderMode.PAUSED) {
                val uncovered = SoftwarePackages.mergePackagePrefixes(
                    current.excludedPackages + current.silentExcludedPackages,
                )
                if (uncovered.isNotEmpty()) {
                    nextSpanPrefixes = SoftwarePackages.mergePackagePrefixes(
                        current.softwareSpanPrefixes + uncovered,
                    ).toSet()
                    nextInventory = current.inventory.copy(
                        skipped = current.inventory.skipped + uncovered,
                    )
                    if (current.photoPathOptedIn == true && current.kinds.photos) {
                        photoStates[folderId]?.let { ps ->
                            ps.uncoveredSoftwarePrefixes.addAll(uncovered)
                            savePhotoState(folderId)
                        }
                    }
                }
            }
            folders[idx] = current.copy(
                includeSoftwarePackages = true,
                excludedPackages = emptyList(),
                silentExcludedPackages = emptyList(),
                softwareSpanPrefixes = nextSpanPrefixes,
                inventory = nextInventory,
                preview = null,
            )
        } else {
            softwarePackagesRechecking.add(folderId)
            val pendingPhotoUncovered = photoStates[folderId]?.uncoveredSoftwarePrefixes?.toList().orEmpty()
            val carriedSilent = SoftwarePackages.mergePackagePrefixes(
                current.silentExcludedPackages + current.softwareSpanPrefixes + pendingPhotoUncovered,
            )
            photoStates[folderId]?.let { ps ->
                var photoChanged = ps.retireSoftwarePhotos(carriedSilent)
                if (ps.uncoveredSoftwarePrefixes.isNotEmpty()) {
                    ps.uncoveredSoftwarePrefixes.clear()
                    photoChanged = true
                }
                if (photoChanged) {
                    savePhotoState(folderId)
                }
            }
            folders[idx] = current.copy(
                includeSoftwarePackages = null,
                silentExcludedPackages = carriedSilent,
                softwareSpanPrefixes = emptySet(),
                preview = null,
            )
        }
        saveChoice(folderId)
        return true
    }

    fun setFacet(folderId: String, facet: FacetOption?): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val previousFacet = folders[idx].facet
        folders[idx] = folders[idx].copy(facet = facet)
        photoStates[folderId]?.let { ps ->
            if (folders[idx].mode != FolderMode.SETTING_UP && (facet != null || previousFacet != null)) {
                ps.facetDirty = true
                ps.facetVersion += 1L
                savePhotoState(folderId)
            }
        }
        saveChoice(folderId)
        return true
    }

    fun setSelectedSpan(folderId: String, span: FolderSpan): Boolean {
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        folders[idx] = folders[idx].copy(selectedSpan = span)
        saveChoice(folderId)
        return true
    }

    /**
     * Goes on with a folder whose access was granted again, at its old place or a new one. Returns
     * `false`, with nothing changed, when the one chosen can't be shown to be the same folder: the
     * journal knows files by folder and path, so another folder needs an id and a setup of its own.
     */
    fun regrantAccess(
        folderId: String,
        newTreeUri: String,
        newName: String? = null,
        newLabel: String? = null,
        newPath: String? = null,
    ): Boolean {
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        val path = normalizePathForOverlap(newPath)
        if (newTreeUri != current.treeUri && (path == null || path != current.canonicalPath)) {
            val isTaken = folders.any { it.treeUri == newTreeUri || (path != null && it.canonicalPath == path) }
            if (isTaken || !hasMovedTo(current, newTreeUri)) return false
        }
        val treeChanged = newTreeUri != current.treeUri
        folders[idx] = current.copy(
            treeUri = newTreeUri,
            inventory = if (!treeChanged || (path != null && path == current.canonicalPath)) {
                current.inventory
            } else FolderInventory(),
            canonicalPath = path ?: current.canonicalPath,
            name = newName?.trim()?.takeIf(String::isNotBlank)?.take(128) ?: current.name,
            label = newLabel?.trim()?.takeIf(String::isNotBlank) ?: current.label,
            attention = null,
            unreadableStreak = 0,
            excludedPackages = if (treeChanged) emptyList() else current.excludedPackages,
            silentExcludedPackages = if (treeChanged) emptyList() else current.silentExcludedPackages,
        )
        if (treeChanged) {
            softwarePackagesRechecking.remove(folderId)
            bumpPhotoAuthEpoch(folderId)
        }
        photoStates[folderId]?.let { ps ->
            ps.retryAfterMs = null
        }
        saveChoice(folderId)
        return true
    }

    /**
     * Whether more than half of the files a folder last had are in another one, unchanged and at the
     * same paths. The same name alone says nothing, because many folders have a `todo.md`. They also have
     * to be more than half of what it would take in there, because one may be a template many folders have.
     * One there that can't be compared yet, such as a photo that is only in the cloud, counts as another
     * file unless the folder knows its path.
     */
    private fun hasMovedTo(folder: FolderRecord, treeUri: String): Boolean {
        val walk = fs.walk(treeUri, { false }, folder.includesSoftwarePackages()) as? WalkOutcome.Ok ?: return false
        val there = walk.files.associateBy { it.relPath }
        val known = folder.files.values.filter {
            it.sizeBytes > 0L && (folder.includesSoftwarePackages() || !it.excludedSoftwarePackage)
        }
        val sameSize = known.mapNotNull { file ->
            there[file.relPath]?.takeIf { it.sizeBytes == file.sizeBytes }?.let { file to it }
        }
        val (sameTime, otherTime) = sameSize.partition { (file, found) -> file.modifiedMs == found.modifiedMs }
        val alike = sameSize.mapTo(HashSet()) { (file, _) -> file.relPath }
        var unchanged = sameTime.size
        for ((file, found) in otherTime) {
            if (unchanged * 2 > known.size) break
            // A copy can have a new time. Two photos hardly ever have the same name and exact size.
            val hash = file.contentHash ?: file.lastSentHash
            val isSame = if (hash != null) {
                hash == fs.sha256Hex(treeUri, found.documentId, found.relPath, supported.maxContentBytes)
            } else {
                isStillPhotoExt(found.metadata.extension)
            }
            if (isSame) unchanged++ else if (hash != null) alike.remove(file.relPath)
        }
        if (unchanged * 2 <= known.size) return false
        // Older files left out at setup are known too, so they count on both sides.
        val takenIn = walk.files.filter { it.sizeBytes > 0L && couldTakeIn(it.metadata.extension, folder.kinds, supported) }
        val knownPaths = folder.files.keys + photoStates[folder.id]?.knownPaths().orEmpty()
        val notCompared = (walk.unreadTimes.keys + walk.photoPlaceholders.map { it.relPath })
            .count { it !in knownPaths && couldTakeIn(extensionLower(it), folder.kinds, supported) }
        val total = takenIn.size + notCompared
        return total == 0 || takenIn.count { it.relPath in alike } * 2 > total
    }

    /**
     * Scans a folder to compute a preview summary + capped `EstimateItem` list without
     * queueing any uploads or performing full reads on unselected photos. `null` for a folder that is
     * gone, and when it made way for a waiting choice.
     */
    fun previewFolderWithItems(
        folderId: String,
        span: FolderSpan,
    ): Pair<PreviewSummary, List<EstimateItem>>? {
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return null
        val folder = folders[idx]
        val sharedPhotoLocal = folder.sharedPhotoPathLocal()
        val alreadyDelivered = folder.files.values
            .filter { it.deliveredToJournal }
            .map { it.relPath }
            .toHashSet()

        val nowStamp = clock.now()
        val fromMs = spanStartMs(span, nowStamp.epochMs, clock.zoneAt(nowStamp.epochMs))
        val includeSoftware = folder.includesSoftwarePackages()
        val isSettingUp = folder.mode == FolderMode.SETTING_UP
        val walk = fs.walk(folder.treeUri, ::stopsBeforeTheEnd, includeSoftware)
        if (walk == WalkOutcome.Stopped) return null
        if (walk !is WalkOutcome.Ok) {
            if (isSettingUp) softwarePackagesRechecking.remove(folderId)
            val failed = PreviewSummary(span = span, failed = true)
            folders[idx] = folder.copy(selectedSpan = span, preview = failed)
            return failed to emptyList()
        }
        val previewExcluded: List<String>
        val previewSilent: List<String>
        val effectiveWalk: WalkOutcome.Ok
        if (!includeSoftware) {
            val (mergedExcluded, mergedSilent, retire) = reconcileExcludedPackages(folder, walk)
            previewExcluded = mergedExcluded
            previewSilent = mergedSilent
            effectiveWalk = filterWalkByRetirePrefixes(walk, retire)
        } else {
            previewExcluded = emptyList()
            previewSilent = emptyList()
            effectiveWalk = walk
        }

        var totalItems = 0L
        var notes = 0L
        var documents = 0L
        var transcripts = 0L
        var screenshots = 0L
        var photos = 0L
        var other = 0L
        var contentItems = 0L
        var metadataOnlyItems = 0L
        var contentBytes = 0L
        var unreadable = walk.unreadable
        var oldestMs: Long? = null
        var newestMs: Long? = null
        val windows = TreeSet<FolderWindow>()
        val days = LinkedHashSet<String>()
        var contentThoughts = 0L
        val estimateItems = ArrayList<EstimateItem>()

        try {
            for (file in effectiveWalk.files) {
                if (stopsBeforeTheEnd()) return null
                if (file.metadata.modifiedMs < fromMs) continue
                if (file.relPath in alreadyDelivered) continue

                val isShot = resolveScreenshot(folder.treeUri, file, folder.kinds) ?: run {
                    unreadable++
                    continue
                }
                val noteBytes = readClassification(folder.treeUri, file.documentId, file.relPath, file.metadata.extension, file.sizeBytes)
                val (kind, rawDelivery) = classifyFile(
                    extension = file.metadata.extension,
                    sizeBytes = file.sizeBytes,
                    isScreenshot = isShot,
                    noteBytes = noteBytes,
                    kinds = folder.kinds,
                    supported = supported,
                    recognize = recognizeTranscript,
                ) ?: run {
                    unreadable++
                    continue
                }
                val delivery = if (sharedPhotoLocal && kind == FileKind.PHOTO && rawDelivery == DeliveryMode.CONTENT) {
                    DeliveryMode.METADATA_ONLY
                } else {
                    rawDelivery
                }
                if (delivery == DeliveryMode.IGNORE) continue

                totalItems++
                when (delivery) {
                    DeliveryMode.CONTENT -> {
                        contentItems++
                        contentBytes += file.sizeBytes
                        contentThoughts++
                        when (kind) {
                            FileKind.NOTE -> notes++
                            FileKind.DOCUMENT -> documents++
                            FileKind.TRANSCRIPT -> transcripts++
                            FileKind.SCREENSHOT -> screenshots++
                            FileKind.PHOTO -> photos++
                            FileKind.OTHER -> other++
                        }
                    }
                    DeliveryMode.METADATA_ONLY -> {
                        metadataOnlyItems++
                        if (sharedPhotoLocal && kind == FileKind.PHOTO && folder.kinds.photos) {
                            photos++
                        } else {
                            other++
                        }
                    }
                    DeliveryMode.IGNORE -> Unit
                }

                val clampedMs = minOf(file.metadata.modifiedMs, nowStamp.epochMs)
                oldestMs = if (oldestMs == null) clampedMs else minOf(oldestMs, clampedMs)
                newestMs = if (newestMs == null) clampedMs else maxOf(newestMs, clampedMs)
                val evStamp = clock.stampAt(clampedMs)
                val w = evStamp.window()
                days.add(w.day)
                windows.add(w)

                if (estimateItems.size < MAX_ESTIMATE_ITEMS) {
                    val hasContent = delivery == DeliveryMode.CONTENT
                    val contentHash = if (hasContent) {
                        noteBytes?.let(::sha256Hex)
                    } else {
                        null
                    }
                    estimateItems.add(
                        EstimateItem(
                            path = file.relPath,
                            at = evStamp.rfc3339(),
                            fileType = file.metadata.extension?.takeIf {
                                it.isNotEmpty() && it.length <= 64 && it.none { c -> c.code < 0x20 || c.code == 0x7F }
                            },
                            kindHint = if (hasContent) kind.kindHint else null,
                            contentHash = contentHash,
                            hasContent = hasContent,
                        ),
                    )
                }
            }
        } finally {
            fs.flushScreenshotCache()
        }

        val summary = PreviewSummary(
            span = span,
            totalItems = totalItems,
            notes = notes,
            documents = documents,
            transcripts = transcripts,
            screenshots = screenshots,
            photos = photos,
            other = other,
            contentItems = contentItems,
            metadataOnlyItems = metadataOnlyItems,
            contentBytes = contentBytes,
            unreadable = unreadable,
            oldestMs = oldestMs,
            newestMs = newestMs,
            estimate = BackfillEstimate(
                segments = windows.size.toLong(),
                days = days.size.toLong(),
                thoughts = contentThoughts,
                alreadyInJournal = 0L,
                fromJournal = false,
            ),
            failed = false,
            excludedPackages = previewExcluded,
        )
        val nextExcluded = if (isSettingUp) {
            if (includeSoftware) emptyList() else previewExcluded
        } else {
            folder.excludedPackages
        }
        val nextSilent = if (isSettingUp) {
            if (includeSoftware) emptyList() else previewSilent
        } else {
            folder.silentExcludedPackages
        }
        val excludedChanged = isSettingUp &&
            (folder.excludedPackages != nextExcluded || folder.silentExcludedPackages != nextSilent)
        if (isSettingUp) softwarePackagesRechecking.remove(folderId)
        folders[idx] = folder.copy(
            selectedSpan = span,
            preview = summary,
            excludedPackages = nextExcluded,
            silentExcludedPackages = nextSilent,
        )
        if (excludedChanged) save()
        return summary to estimateItems
    }

    fun setJournalEstimate(folderId: String, span: FolderSpan, estimate: BackfillEstimate) {
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return
        val preview = folders[idx].preview ?: return
        if (preview.span != span) return
        folders[idx] = folders[idx].copy(preview = preview.copy(estimate = estimate))
    }

    /**
     * Confirms setup or `bring in older files` for one folder. Transitions to [FolderMode.ON]
     * and queues eligible activity within [span] without duplicating delivered items. A paused folder
     * stays paused, with what was queued waiting. One that has been turned off since stays off.
     *
     * Choosing an activity [span] alone NEVER unlocks historical photo selection or clears
     * `preOptInExcluded`: historical photo selection requires explicit [unlockPhotoHistory].
     *
     * Reading everything can take longer than the app has left. A later choice doesn't wait for it then.
     */
    fun confirmFolder(folderId: String, span: FolderSpan): ConfirmResult {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return ConfirmResult.NotFound
        val folder = folders[idx]
        if (folder.mode == FolderMode.OFF) return ConfirmResult.NotFound
        if (!folder.kinds.anySelected()) return ConfirmResult.NoKindsSelected

        val nowStamp = clock.now()
        val nowMs = nowStamp.epochMs
        val fromMs = spanStartMs(span, nowMs, clock.zoneAt(nowMs))
        val includeSoftware = folder.includesSoftwarePackages()
        val walk = fs.walk(folder.treeUri, ::stopsBeforeTheEnd, includeSoftware)
        if (walk == WalkOutcome.Stopped) return ConfirmResult.Stopped
        if (walk !is WalkOutcome.Ok) {
            softwarePackagesRechecking.remove(folderId)
            val att = when (walk) {
                WalkOutcome.PermissionLost -> FolderAttention.PERMISSION_LOST
                WalkOutcome.Missing -> FolderAttention.MISSING
                else -> FolderAttention.UNREADABLE
            }
            folders[idx] = folder.copy(attention = att, lastCheckedMs = nowMs, lastWalkComplete = false)
            save()
            return ConfirmResult.Unreadable
        }

        val effectiveRetire: List<String>
        val nextExcluded: List<String>
        val nextSilent: List<String>
        val filteredWalk: WalkOutcome.Ok
        if (!includeSoftware) {
            val (mergedExcluded, mergedSilent, retire) = reconcileExcludedPackages(folder, walk)
            nextExcluded = mergedExcluded
            nextSilent = mergedSilent
            effectiveRetire = retire
            filteredWalk = filterWalkByRetirePrefixes(walk, retire)
        } else {
            nextExcluded = emptyList()
            nextSilent = emptyList()
            effectiveRetire = emptyList()
            filteredWalk = walk
        }

        val updated = folder.copy(
            mode = if (folder.pauseDuringSetup || folder.mode == FolderMode.PAUSED) FolderMode.PAUSED else FolderMode.ON,
            pauseDuringSetup = false,
            returning = true,
            attention = null,
            selectedSpan = span,
            lastCheckedMs = nowMs,
            cantRead = walk.unreadable,
            spanFromMs = folder.spanFromMs?.let { minOf(it, fromMs) } ?: fromMs,
            lastWalkComplete = walk.complete,
            excludedPackages = nextExcluded,
            silentExcludedPackages = nextSilent,
            // Its own copies, so the folder is as it was if this stops part-way.
            files = LinkedHashMap(folder.files),
            pending = ArrayList(folder.pending),
        )
        var retiredBackfill = 0L
        if (!includeSoftware) {
            retiredBackfill = retireSoftwarePackages(updated, effectiveRetire).second
        }

        val wasSettingUp = folder.mode == FolderMode.SETTING_UP
        for (unread in updated.files.values.filter { it.sizeBytes == UNREAD_SIZE }) {
            if (wasSettingUp) {
                updated.files.remove(unread.relPath)
            } else if (fromMs < unread.modifiedMs) {
                updated.files[unread.relPath] = unread.copy(modifiedMs = fromMs)
            }
        }
        val firstSights = HashMap<String, FolderSight>()
        val settlingBefore = photoSettlingDeadlinesMs.remove(updated.id)
        // A plain rename doesn't bring the file itself.
        val waitingPaths = updated.pending
            .filter { it.verb != ActivityVerb.RENAMED || it.delivery == DeliveryMode.CONTENT }
            .mapTo(HashSet()) { it.relPath }
        val screenshotVerdicts = HashMap<String, Boolean>()
        val settlingPaths = HashSet<String>()
        val deferredSpanPaths = HashSet<String>()
        var unreadable = walk.unreadable
        var queuedNow = 0L
        // The next look takes it in as a new one.
        fun leaveUnread(file: WalkedFile) {
            unreadable++
            deferredSpanPaths.add(file.relPath)
            updated.files.remove(file.relPath)
        }
        val queuedByPath = LinkedHashMap<String, PendingEvent>()
        try {
            for (file in filteredWalk.files) {
                if (stopsBeforeTheEnd()) {
                    photoSettlingDeadlinesMs.remove(updated.id)
                    settlingBefore?.let { photoSettlingDeadlinesMs[updated.id] = it }
                    return ConfirmResult.Stopped
                }
                val existing = updated.files[file.relPath]
                val knownShot = existing?.kind == FileKind.SCREENSHOT
                if (isDelayedPhotoWrite(updated, file, nowMs, knownShot)) {
                    if (existing == null) firstSights[file.relPath] = folder.inventory.sight(file, nowMs, wasSettingUp)
                    settlingPaths.add(file.relPath)
                    recordSettleDeadline(updated.id, file.metadata.modifiedMs)
                    continue
                }
                if (file.relPath in waitingPaths) continue
                if (existing?.deliveredToJournal == true || (existing?.pendingRevisionSaveMs != null && existing.sizeBytes == file.sizeBytes && existing.modifiedMs == file.modifiedMs)) {
                    if (includeSoftware && existing.excludedSoftwarePackage) {
                        updated.files[file.relPath] = existing.copy(excludedSoftwarePackage = false)
                    }
                    continue
                }

                val sight = folder.inventory.sight(file, nowMs, wasSettingUp || existing != null)
                if (file.metadata.modifiedMs < fromMs) {
                    // Hold out pre-span files on setup, or newly uncovered pre-span package files on
                    // active-folder widening before `softwareSpanPrefixes` is cleared below.
                    if (existing == null &&
                        (wasSettingUp || (includeSoftware && SoftwarePackages.pathUnderPrefixes(file.relPath, updated.softwareSpanPrefixes)))
                    ) {
                        updated.holdOutOlder(file.relPath, file.documentId, file.sizeBytes, file.modifiedMs)
                    }
                    continue
                }

                val isShot = resolveScreenshot(updated.treeUri, file, updated.kinds) ?: run {
                    leaveUnread(file)
                    continue
                }
                screenshotVerdicts[file.relPath] = isShot
                val noteBytes = readClassification(updated.treeUri, file.documentId, file.relPath, file.metadata.extension, file.sizeBytes)
                val (kind, rawDelivery) = classifyFile(
                    extension = file.metadata.extension,
                    sizeBytes = file.sizeBytes,
                    isScreenshot = isShot,
                    noteBytes = noteBytes,
                    kinds = updated.kinds,
                    supported = supported,
                    recognize = recognizeTranscript,
                ) ?: run {
                    leaveUnread(file)
                    continue
                }
                val wanted = updated.effectiveDelivery(kind, rawDelivery)
                if (wanted == DeliveryMode.IGNORE) continue

                val (delivery, contentHash) = readForSending(updated, file, kind, wanted, noteBytes) ?: run {
                    leaveUnread(file)
                    continue
                }
                val noteText = if (kind == FileKind.NOTE && delivery == DeliveryMode.CONTENT) {
                    noteBytes?.let(::decodeStrictUtf8)
                } else {
                    null
                }

                val left = if (kind == FileKind.NOTE) updated.leftNames[file.relPath] else null
                val evMs = changeMs(sight.atMs, left, nowMs)
                val evStamp = clock.stampAt(evMs)
                val window = evStamp.window()
                val windowEndMs = evStamp.windowEndMs()
                val isBackfill = windowEndMs <= nowMs
                val eventId = eventIdFor(updated.id, file.relPath, ActivityVerb.ADDED, evMs)

                // Re-insert so a duplicate relPath moves to the end, matching removeAll + add order.
                queuedByPath.remove(file.relPath)
                queuedByPath[file.relPath] = PendingEvent(
                    id = eventId,
                    relPath = file.relPath,
                    documentId = file.documentId,
                    verb = ActivityVerb.ADDED,
                    alreadyThere = sight.alreadyThere,
                    kind = kind,
                    delivery = delivery,
                    eventMs = evMs,
                    observedMs = nowMs,
                    offsetSeconds = evStamp.offsetSeconds,
                    window = window,
                    windowEndMs = windowEndMs,
                    metadata = file.metadata,
                    contentHash = contentHash,
                    notePayload = noteText,
                    isRevision = false,
                    backfill = isBackfill,
                )
                updated.files[file.relPath] = TrackedFile(
                    relPath = file.relPath,
                    documentId = file.documentId,
                    sizeBytes = file.sizeBytes,
                    modifiedMs = file.modifiedMs,
                    contentHash = contentHash,
                    kind = kind,
                    delivery = delivery,
                    deliveredToJournal = false,
                    excludedBeforeSpan = false,
                )
                queuedNow++
            }
        } finally {
            fs.flushScreenshotCache()
        }
        if (queuedByPath.isNotEmpty()) {
            updated.pending.removeAll { it.relPath in queuedByPath }
            updated.pending.addAll(queuedByPath.values)
        }
        if (wasSettingUp) {
            val unread = filteredWalk.unreadTimes + filteredWalk.photoPlaceholders.associate { it.relPath to it.modifiedMs }
            for ((relPath, modifiedMs) in unread) {
                if (relPath !in updated.files && (modifiedMs ?: Long.MIN_VALUE) < fromMs) {
                    updated.holdOutOlder(relPath, documentId = null, sizeBytes = UNREAD_SIZE, modifiedMs = fromMs)
                }
            }
        }

        val walkedPaths = filteredWalk.files.mapTo(HashSet()) { it.relPath }
        val confirmClearableSpan = ArrayList<String>()
        val confirmExtraSkipped: Set<String>
        if (!includeSoftware) {
            confirmExtraSkipped = effectiveRetire.toSet()
        } else {
            val kept = HashSet<String>()
            for (prefix in updated.softwareSpanPrefixes) {
                val blocked = filteredWalk.unreachablePrefixes.any { SoftwarePackages.prefixesOverlap(prefix, it) } ||
                    filteredWalk.unreadTimes.keys.any { SoftwarePackages.pathInPrefix(it, prefix) } ||
                    filteredWalk.photoPlaceholders.any { SoftwarePackages.pathInPrefix(it.relPath, prefix) } ||
                    settlingPaths.any { SoftwarePackages.pathInPrefix(it, prefix) } ||
                    deferredSpanPaths.any { SoftwarePackages.pathInPrefix(it, prefix) }
                if (blocked) kept.add(prefix) else confirmClearableSpan.add(prefix)
            }
            confirmExtraSkipped = kept
        }
        var nextConfirmInventory = folder.inventory.recording(
            filteredWalk, updated, nowMs, firstSights, extraSkipped = confirmExtraSkipped,
        )
        var nextConfirmSpan = updated.softwareSpanPrefixes
        val confirmPlaceholders = filteredWalk.photoPlaceholders.mapTo(HashSet()) { it.relPath }
        if (includeSoftware && confirmClearableSpan.isNotEmpty()) {
            val dropKeys = updated.files.entries
                .filter { (rel, tracked) ->
                    tracked.excludedSoftwarePackage &&
                        rel !in walkedPaths &&
                        rel !in filteredWalk.skippedPaths &&
                        rel !in confirmPlaceholders &&
                        rel !in filteredWalk.unreadTimes &&
                        SoftwarePackages.pathUnderPrefixes(rel, confirmClearableSpan)
                }
                .map { it.key }
            dropKeys.forEach { updated.files.remove(it) }
            nextConfirmSpan = updated.softwareSpanPrefixes - confirmClearableSpan.toSet()
            for (prefix in confirmClearableSpan) {
                nextConfirmInventory = nextConfirmInventory.coverPrefix(prefix)
            }
        }
        if (includeSoftware && filteredWalk.complete) {
            val staleRetired = updated.files.entries
                .filter { (rel, tracked) ->
                    tracked.excludedSoftwarePackage &&
                        rel !in walkedPaths &&
                        rel !in filteredWalk.skippedPaths &&
                        rel !in confirmPlaceholders &&
                        rel !in filteredWalk.unreadTimes &&
                        !SoftwarePackages.pathUnderPrefixes(rel, nextConfirmSpan) &&
                        filteredWalk.unreachablePrefixes.none { SoftwarePackages.pathInPrefix(rel, it) }
                }
                .map { it.key }
            staleRetired.forEach { updated.files.remove(it) }
        }
        val adjustedBackfillTotal = (updated.backfillTotal - retiredBackfill).coerceAtLeast(updated.backfillDone)
        var finalRecord = updated.copy(
            inventory = nextConfirmInventory,
            softwareSpanPrefixes = nextConfirmSpan,
            cantRead = unreadable,
            backfillTotal = if (queuedNow > 0L) updated.backfillDone + queuedNow else adjustedBackfillTotal,
        )
        if (!includeSoftware || retiredBackfill > 0L) {
            finalRecord = finalRecord.endImportIfDone()
        }
        val isBrandNewSetup = wasSettingUp && !folder.returning
        softwarePackagesRechecking.remove(folderId)
        folders[idx] = finalRecord
        if (!includeSoftware && effectiveRetire.isNotEmpty()) {
            photoStates[finalRecord.id]?.let { existingPs ->
                if (existingPs.retireSoftwarePhotos(effectiveRetire)) {
                    bumpPhotoAuthEpoch(finalRecord.id)
                    savePhotoState(finalRecord.id)
                }
            }
        }
        if (finalRecord.photoPathOptedIn == true && finalRecord.kinds.photos) {
            // Made even while the journal can't be asked, so one that is missing later was lost.
            val ps = photoStates.getOrPut(finalRecord.id) {
                PhotoFolderState(
                    nextSeq = if (folder.returning) clock.nowMs() else 1L,
                    pendingInitialRange = RangeSpec.none(),
                    activateNextScan = isBrandNewSetup,
                    initialSeedState = InitialSetupSeedState.PENDING,
                )
            }
            if (wasSettingUp && !ps.scanCompleted) {
                // Nothing goes to the journal before a look has gone through the photos.
                ps.walkPending = true
                if (ps.pendingInitialRange == null &&
                    ps.pendingRange == null &&
                    ps.pendingWidenRange == null
                ) {
                    ps.pendingInitialRange = RangeSpec.none()
                }
                if (isBrandNewSetup) {
                    ps.activateNextScan = true
                }
                ps.initialSeedState = InitialSetupSeedState.PENDING
                ps.retryAfterMs = null
                ps.interpretationDirty = false
                ps.keepOriginalsDirty = false
                ps.facetDirty = false
                ps.pauseDirty = finalRecord.mode == FolderMode.PAUSED
                ps.interpretationVersion += 1L
                ps.keepOriginalsVersion += 1L
                ps.facetVersion += 1L
                ps.pauseVersion += 1L
            } else if (wasSettingUp) {
                ps.retryAfterMs = null
            }
            savePhotoState(finalRecord.id)
            recordPhotoWalk(finalRecord, filteredWalk, screenshotVerdicts, settlingPaths, nowMs)
        }
        saveChoice(folderId)
        return ConfirmResult.Ok
    }

    private fun FolderRecord.holdOutOlder(relPath: String, documentId: String?, sizeBytes: Long, modifiedMs: Long) {
        files[relPath] = TrackedFile(
            relPath = relPath,
            documentId = documentId,
            sizeBytes = sizeBytes,
            modifiedMs = modifiedMs,
            contentHash = null,
            kind = FileKind.OTHER,
            delivery = DeliveryMode.IGNORE,
            deliveredToJournal = false,
            excludedBeforeSpan = true,
        )
    }

    /** Pause sync without skipping changes (changes still scan and wait for resume). */
    fun pauseFolder(folderId: String): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0 || folders[idx].mode != FolderMode.ON) return false
        folders[idx] = folders[idx].copy(mode = FolderMode.PAUSED)
        photoStates[folderId]?.let { ps ->
            ps.pauseDirty = true
            ps.pauseVersion += 1L
            savePhotoState(folderId)
        }
        saveChoice(folderId)
        return true
    }

    fun resumeFolder(folderId: String): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0 || folders[idx].mode != FolderMode.PAUSED) return false
        folders[idx] = folders[idx].copy(mode = FolderMode.ON)
        photoStates[folderId]?.let { ps ->
            ps.pauseDirty = true
            ps.pauseVersion += 1L
            savePhotoState(folderId)
        }
        saveChoice(folderId)
        return true
    }

    /** Stops watching and drops unsent queue entries; keeps delivered markers so re-enabling won't duplicate. */
    fun turnOffFolder(folderId: String): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        val current = folders[idx]
        val hadPhotoPath = current.photoPathOptedIn == true || photoStates.containsKey(folderId)
        current.pending.clear()
        current.files.replaceAll { _, file -> file.copy(pendingRevisionSaveMs = null, pendingRevisionHash = null) }
        folders[idx] = current.copy(
            mode = FolderMode.OFF,
            inventory = FolderInventory(),
            pauseDuringSetup = false,
            backfillTotal = 0L,
            backfillDone = 0L,
            attention = null,
            unreadableStreak = 0,
            lastWalkComplete = false,
            softwareSpanPrefixes = emptySet(),
            refusedFiles = emptySet(),
            unreadPending = emptyList(),
        )
        softwarePackagesRechecking.remove(folderId)
        pendingPhotoWalks.remove(folderId)
        photoSettlingDeadlinesMs.remove(folderId)
        photoStates[folderId]?.uncoveredSoftwarePrefixes?.clear()
        bumpPhotoAuthEpoch(folderId)
        if (hadPhotoPath) {
            pendingPhotoTurnOffs.add(folderId)
            photoStates[folderId]?.let { ps ->
                ps.pendingWanted.clear()
                ps.attentionWantedRevisions.clear()
                ps.runtimeCollection = null
                ps.journalPaused = false
                ps.settleHoldUntilMs = null
                ps.needsFullScan = true
                ps.walkPending = true
                if (current.mode == FolderMode.PAUSED) {
                    ps.pauseDirty = true
                    ps.pauseVersion += 1L
                }
                ps.scanVersion += 1L
                savePhotoState(folderId)
            }
        }
        saveChoice(folderId)
        return true
    }

    fun turnOnFolder(folderId: String): Boolean {
        readPhotosAgain(folderId, isChoice = true)
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return false
        pendingPhotoTurnOffs.remove(folderId)
        bumpPhotoAuthEpoch(folderId)
        folders[idx] = folders[idx].copy(mode = FolderMode.SETTING_UP, returning = true)
        photoStates[folderId]?.let { ps ->
            ps.needsFullScan = true
            ps.walkPending = true
            ps.activateNextScan = true
            ps.retryAfterMs = null
            if (ps.pendingRange == null && ps.pendingWidenRange == null) {
                ps.pendingInitialRange = RangeSpec.none()
            }
            ps.scanVersion += 1L
            savePhotoState(folderId)
        }
        saveChoice(folderId)
        return true
    }

    /** Removes the folder from the app and returns its removed tree URI (if any). */
    fun removeFolder(folderId: String): String? {
        val idx = folders.indexOfFirst { it.id == folderId }
        if (idx < 0) return null
        val removed = folders.removeAt(idx)
        val hadPhotoPath = removed.photoPathOptedIn == true || photoStates.containsKey(folderId)
        softwarePackagesRechecking.remove(folderId)
        pendingPhotoWalks.remove(folderId)
        photoSettlingDeadlinesMs.remove(folderId)
        bumpPhotoAuthEpoch(folderId)
        photoStates.remove(folderId)
        unreadPhotos.remove(folderId)
        unsavedPhotos.remove(folderId)
        letGo.add(folderId)
        if (hadPhotoPath) {
            pendingPhotoTurnOffs.add(folderId)
        }
        saveChoice(folderId)
        return removed.treeUri
    }

    /**
     * Pairing Principle 9: a new journal pairing returns active/paused folders to setup while
     * preserving granted folders, switches, opt-in boundaries, and already queued changes. Pairing is
     * the owner's act, so a list that can't be used makes way for a new one. Returns `false` until this
     * is saved, and has to run again then.
     */
    fun restartSetup(): Boolean {
        isSetupOwed = true
        hasSetupMark = true
        if (!setupOwedFile.exists()) replaceFile(setupOwedFile) { "" }
        readListAgain()
        if (listFault == ListFault.UNUSABLE) startNewList()
        if (listFault != null) return false
        // Reading the list again has done this already.
        if (isSetupOwed) returnToSetup()
        return !isListUnsaved && unsavedPhotos.isEmpty()
    }

    private fun returnToSetup() {
        isSetupOwed = true
        unreadPhotos.toList().forEach { readPhotosAgain(it, isChoice = true) }
        val affected = LinkedHashSet<String>()
        folders.forEach { affected.add(it.id) }
        affected.addAll(pendingPhotoTurnOffs)
        affected.addAll(pendingPhotoWalks.keys)
        affected.addAll(photoAuthEpochs.keys)
        pendingPhotoTurnOffs.clear()
        pendingPhotoWalks.clear()
        photoSettlingDeadlinesMs.clear()
        softwarePackagesRechecking.clear()
        for (id in affected) {
            bumpPhotoAuthEpoch(id)
        }
        for (i in folders.indices) {
            val f = folders[i]
            val nextMode = if (f.mode == FolderMode.ON || f.mode == FolderMode.PAUSED) {
                FolderMode.SETTING_UP
            } else {
                f.mode
            }
            val resetFiles = LinkedHashMap<String, TrackedFile>(f.files.size)
            for ((path, tracked) in f.files) {
                resetFiles[path] = tracked.copy(
                    deliveredToJournal = false,
                    lastSentHash = null,
                    lastNoteText = null,
                    lastNoteMs = null,
                    excludedSoftwarePackage = false,
                )
            }
            folders[i] = f.copy(
                mode = nextMode,
                pauseDuringSetup = f.mode == FolderMode.PAUSED || f.pauseDuringSetup,
                returning = if (f.mode == FolderMode.ON || f.mode == FolderMode.PAUSED) true else f.returning,
                backfillDone = 0L,
                backfillTotal = 0L,
                spanFromMs = null,
                inventory = FolderInventory(),
                preview = null,
                itemsTakenIn = 0L,
                lastTakenInMs = null,
                fallbackToDetails = 0L,
                unreadableStreak = 0,
                lastWalkComplete = false,
                softwareSpanPrefixes = emptySet(),
                refusedFiles = emptySet(),
                files = resetFiles,
                leftNames = LinkedHashMap(),
            )
        }
        for ((id, ps) in photoStates) {
            ps.restartSetup()
            savePhotoState(id)
        }
        isSetupOwed = false
        save()
    }

    /**
     * Scans every `ON` and `PAUSED` folder. Notice `PAUSED` folders still scan so changes
     * made while paused are tracked and delivered once resumed (never skipped).
     *
     * Does NOT perform blocking photo header probes inside the engine lock; stores each
     * opted-in folder's walk snapshot in [pendingPhotoWalks] for out-of-lock chunked probing.
     */
    fun scanAll(onlyFolderId: String? = null, manual: Boolean = false): Boolean {
        settleWhatIsOwed()
        val nowMs = clock.nowMs()
        var dirty = false
        var heartbeatUpdated = false
        for (idx in folders.indices) {
            val f = folders[idx]
            if (onlyFolderId != null && f.id != onlyFolderId) continue
            if (f.mode == FolderMode.SETTING_UP) {
                if (releaseDueRevisions(f, nowMs)) dirty = true
                continue
            }
            if (f.mode != FolderMode.ON && f.mode != FolderMode.PAUSED) continue
            if (stopsForAChoice()) break
            when (scanOne(idx, nowMs, manual)) {
                ScanOneOutcome.STRUCTURAL -> dirty = true
                ScanOneOutcome.HEARTBEAT_ONLY -> heartbeatUpdated = true
                ScanOneOutcome.UNCHANGED -> Unit
            }
        }
        // Also covers a renamed pending item or a revision released during this walk.
        val savedBySupported = if (awaitingClassification.isNotEmpty()) applySupported(supported) else false
        if (dirty) {
            save()
        } else if (heartbeatUpdated && !savedBySupported && !isListUnsaved && listFault == null) {
            FolderLedgerStore.saveChecked(ledgerFile, folders, onWrite = onReplaceFileForTest)
        }
        return dirty
    }

    private fun filterWalkByRetirePrefixes(
        walk: WalkOutcome.Ok,
        retirePrefixes: List<String>,
    ): WalkOutcome.Ok {
        if (retirePrefixes.isEmpty()) return walk
        return walk.copy(
            files = walk.files.filterNot { SoftwarePackages.pathUnderPrefixesCi(it.relPath, retirePrefixes) },
            photoPlaceholders = walk.photoPlaceholders.filterNot {
                SoftwarePackages.pathUnderPrefixesCi(it.relPath, retirePrefixes)
            },
            unreadTimes = walk.unreadTimes.filterKeys {
                !SoftwarePackages.pathUnderPrefixesCi(it, retirePrefixes)
            },
            listedUnreadPhotos = walk.listedUnreadPhotos?.filterNot {
                SoftwarePackages.pathUnderPrefixesCi(it.relPath, retirePrefixes)
            },
        )
    }

    private fun reconcileExcludedPackages(
        folder: FolderRecord,
        walk: WalkOutcome.Ok,
    ): Triple<List<String>, List<String>, List<String>> {
        val blocked = walk.unreachablePrefixes
        val keptExcluded = folder.excludedPackages.filter { prefix ->
            blocked.any { SoftwarePackages.prefixesOverlap(prefix, it) }
        }
        val keptSilent = folder.silentExcludedPackages.filter { prefix ->
            blocked.any { SoftwarePackages.prefixesOverlap(prefix, it) }
        }
        val mergedExcluded = SoftwarePackages.mergePackagePrefixes(walk.excludedPackages + keptExcluded)
        val mergedSilent = SoftwarePackages.mergePackagePrefixes(walk.silentExcludedPackages + keptSilent)
            .filter { !SoftwarePackages.pathUnderPrefixes(it, mergedExcluded) }
        val retire = SoftwarePackages.mergePackagePrefixes(mergedExcluded + mergedSilent)
        return Triple(mergedExcluded, mergedSilent, retire)
    }

    private fun retireSoftwarePackages(folder: FolderRecord, retirePrefixes: List<String>): Pair<Boolean, Long> {
        if (retirePrefixes.isEmpty()) return false to 0L
        var changed = false
        val removedBackfill = folder.pending.count { ev ->
            ev.backfill && SoftwarePackages.pathUnderPrefixes(ev.relPath, retirePrefixes)
        }.toLong()
        if (folder.pending.removeAll { SoftwarePackages.pathUnderPrefixes(it.relPath, retirePrefixes) }) {
            changed = true
        }
        val keys = folder.files.keys.toList()
        for (rel in keys) {
            if (!SoftwarePackages.pathUnderPrefixes(rel, retirePrefixes)) continue
            val tracked = folder.files[rel] ?: continue
            if (!tracked.deliveredToJournal) {
                folder.files.remove(rel)
                changed = true
            } else if (!tracked.excludedSoftwarePackage ||
                tracked.pendingRevisionSaveMs != null ||
                tracked.pendingRevisionHash != null
            ) {
                folder.files[rel] = tracked.copy(
                    excludedSoftwarePackage = true,
                    pendingRevisionSaveMs = null,
                    pendingRevisionHash = null,
                )
                changed = true
            }
        }
        return changed to removedBackfill
    }

    private fun scanOne(idx: Int, nowMs: Long, manual: Boolean = false): ScanOneOutcome {
        readPhotosAgain(folders[idx].id, isChoice = false)
        val folder = folders[idx]
        val includeSoftware = folder.includesSoftwarePackages()
        var changed = false
        var heartbeatUpdated = false
        val walk = when (val result = fs.walk(folder.treeUri, ::stopsForAChoice, includeSoftware)) {
            WalkOutcome.Stopped -> return ScanOneOutcome.UNCHANGED
            is WalkOutcome.Ok -> {
                softwarePackagesRechecking.remove(folder.id)
                if (folder.attention != null ||
                    folder.unreadableStreak != 0 ||
                    folder.cantRead != result.unreadable ||
                    folder.lastCheckedMs == null
                ) {
                    changed = true
                }
                if (folder.lastCheckedMs != nowMs) heartbeatUpdated = true
                folders[idx] = folder.copy(
                    attention = null,
                    unreadableStreak = 0,
                    lastCheckedMs = nowMs,
                    cantRead = result.unreadable,
                    lastWalkComplete = result.complete,
                )
                result
            }
            WalkOutcome.PermissionLost -> {
                softwarePackagesRechecking.remove(folder.id)
                val structural = folder.attention != FolderAttention.PERMISSION_LOST ||
                    folder.unreadableStreak != 0 ||
                    folder.lastCheckedMs == null
                val hb = folder.lastCheckedMs != nowMs
                folders[idx] = folder.copy(
                    attention = FolderAttention.PERMISSION_LOST,
                    unreadableStreak = 0,
                    lastCheckedMs = nowMs,
                    lastWalkComplete = false,
                )
                return when {
                    structural -> ScanOneOutcome.STRUCTURAL
                    hb -> ScanOneOutcome.HEARTBEAT_ONLY
                    else -> ScanOneOutcome.UNCHANGED
                }
            }
            WalkOutcome.Missing -> {
                softwarePackagesRechecking.remove(folder.id)
                val structural = folder.attention != FolderAttention.MISSING ||
                    folder.unreadableStreak != 0 ||
                    folder.lastCheckedMs == null
                val hb = folder.lastCheckedMs != nowMs
                folders[idx] = folder.copy(
                    attention = FolderAttention.MISSING,
                    unreadableStreak = 0,
                    lastCheckedMs = nowMs,
                    lastWalkComplete = false,
                )
                return when {
                    structural -> ScanOneOutcome.STRUCTURAL
                    hb -> ScanOneOutcome.HEARTBEAT_ONLY
                    else -> ScanOneOutcome.UNCHANGED
                }
            }
            WalkOutcome.DetectorError -> {
                softwarePackagesRechecking.remove(folder.id)
                val nextStreak = maxOf(folder.unreadableStreak, BACKGROUND_UNREADABLE_THRESHOLD)
                val structural = folder.attention != FolderAttention.UNREADABLE ||
                    folder.unreadableStreak != nextStreak ||
                    folder.lastCheckedMs == null
                val hb = folder.lastCheckedMs != nowMs
                folders[idx] = folder.copy(
                    attention = FolderAttention.UNREADABLE,
                    unreadableStreak = nextStreak,
                    lastCheckedMs = nowMs,
                    lastWalkComplete = false,
                )
                return when {
                    structural -> ScanOneOutcome.STRUCTURAL
                    hb -> ScanOneOutcome.HEARTBEAT_ONLY
                    else -> ScanOneOutcome.UNCHANGED
                }
            }
            WalkOutcome.Unreadable -> {
                val wasRechecking = softwarePackagesRechecking.remove(folder.id)
                val immediateAttention = manual || wasRechecking
                val nextStreak = if (folder.unreadableStreak >= BACKGROUND_UNREADABLE_THRESHOLD) {
                    folder.unreadableStreak
                } else if (immediateAttention) {
                    BACKGROUND_UNREADABLE_THRESHOLD
                } else {
                    folder.unreadableStreak + 1
                }
                val nextAttention = if (immediateAttention || nextStreak >= BACKGROUND_UNREADABLE_THRESHOLD) {
                    FolderAttention.UNREADABLE
                } else {
                    folder.attention
                }
                val structural = folder.attention != nextAttention ||
                    folder.unreadableStreak != nextStreak ||
                    folder.lastCheckedMs == null
                val hb = folder.lastCheckedMs != nowMs
                folders[idx] = folder.copy(
                    attention = nextAttention,
                    unreadableStreak = nextStreak,
                    lastCheckedMs = nowMs,
                    lastWalkComplete = false,
                )
                return when {
                    structural -> ScanOneOutcome.STRUCTURAL
                    hb -> ScanOneOutcome.HEARTBEAT_ONLY
                    else -> ScanOneOutcome.UNCHANGED
                }
            }
        }

        val effectiveRetire: List<String>
        val filteredWalk: WalkOutcome.Ok
        var retiredBackfill = 0L
        if (!includeSoftware) {
            val (mergedExcluded, mergedSilent, retire) = reconcileExcludedPackages(folders[idx], walk)
            effectiveRetire = retire
            filteredWalk = filterWalkByRetirePrefixes(walk, retire)
            if (folders[idx].excludedPackages != mergedExcluded ||
                folders[idx].silentExcludedPackages != mergedSilent
            ) {
                folders[idx] = folders[idx].copy(
                    excludedPackages = mergedExcluded,
                    silentExcludedPackages = mergedSilent,
                )
                changed = true
            }
            val (retiredChanged, retiredCount) = retireSoftwarePackages(folders[idx], effectiveRetire)
            if (retiredChanged) changed = true
            retiredBackfill = retiredCount
            if (effectiveRetire.isNotEmpty()) {
                var retiredPhotos = false
                photoStates[folder.id]?.let { ps ->
                    if (ps.retireSoftwarePhotos(effectiveRetire)) {
                        retiredPhotos = true
                        savePhotoState(folder.id)
                    }
                }
                val stalePendingWalk = pendingPhotoWalks[folder.id]?.let { pw ->
                    pw.photoWalked.any { SoftwarePackages.pathUnderPrefixes(it.relPath, effectiveRetire) } ||
                        pw.allWalked.any { SoftwarePackages.pathUnderPrefixes(it.relPath, effectiveRetire) } ||
                        pw.unreadPhotos.any { SoftwarePackages.pathUnderPrefixes(it, effectiveRetire) }
                } == true
                if (retiredPhotos || stalePendingWalk) {
                    bumpPhotoAuthEpoch(folder.id)
                }
            }
        } else {
            effectiveRetire = emptyList()
            filteredWalk = walk
            if (folders[idx].excludedPackages.isNotEmpty() || folders[idx].silentExcludedPackages.isNotEmpty()) {
                folders[idx] = folders[idx].copy(
                    excludedPackages = emptyList(),
                    silentExcludedPackages = emptyList(),
                )
                changed = true
            }
        }

        val current = folders[idx]
        val nextRefused = current.refusedFiles.toMutableSet()
        if (!includeSoftware && effectiveRetire.isNotEmpty() &&
            nextRefused.removeAll { SoftwarePackages.pathUnderPrefixes(it, effectiveRetire) }
        ) {
            changed = true
        }
        val spanPrefixes = if (includeSoftware) current.softwareSpanPrefixes else emptySet()
        val leavesPhotos = current.sharedPhotoPathActive() || current.holdsPhotos()
        photoSettlingDeadlinesMs.remove(current.id)
        if (followNewIds(current, filteredWalk.files)) changed = true
        if (dropLeftBehind(current)) changed = true
        val seenPaths = HashSet<String>(filteredWalk.files.size)
        val newCandidates = ArrayList<WalkedFile>()
        val modifiedCandidates = ArrayList<WalkedFile>()
        val settlingPaths = HashSet<String>()
        val unsettledPaths = HashSet<String>()
        val deferredSpanPaths = HashSet<String>()
        var queuedBackfill = 0L
        val unsettledNewIds = HashSet<String>()
        val firstSights = HashMap<String, FolderSight>()
        val screenshotVerdicts = HashMap<String, Boolean>()

        for (file in filteredWalk.files) {
            seenPaths.add(file.relPath)
            var tracked = current.files[file.relPath]
            // One that couldn't be read at setup has its time now.
            if (tracked != null && tracked.sizeBytes == UNREAD_SIZE) {
                if (file.metadata.modifiedMs < tracked.modifiedMs) {
                    current.holdOutOlder(file.relPath, file.documentId, file.sizeBytes, file.modifiedMs)
                    changed = true
                    continue
                }
                current.files.remove(file.relPath)
                changed = true
                tracked = null
            }
            val knownShot = tracked?.kind == FileKind.SCREENSHOT
            if (isDelayedPhotoWrite(current, file, nowMs, knownShot)) {
                if (tracked == null) firstSights[file.relPath] = current.inventory.sight(file, nowMs)
                settlingPaths.add(file.relPath)
                unsettledPaths.add(file.relPath)
                recordSettleDeadline(current.id, file.metadata.modifiedMs)
                continue
            }
            if (nowMs - file.metadata.modifiedMs < SETTLE_MS) {
                if (tracked == null) firstSights[file.relPath] = current.inventory.sight(file, nowMs)
                unsettledPaths.add(file.relPath)
                if (tracked == null && file.documentId != null) unsettledNewIds.add(file.documentId)
                continue
            }
            if (tracked != null && includeSoftware && tracked.excludedSoftwarePackage) {
                tracked = tracked.copy(excludedSoftwarePackage = false)
                current.files[file.relPath] = tracked
                changed = true
            }
            if (tracked == null) {
                newCandidates.add(file)
            } else if (tracked.sizeBytes != file.sizeBytes || tracked.modifiedMs != file.modifiedMs) {
                modifiedCandidates.add(file)
            }
        }

        // A file that is gone while it is being sent waits for the look after its receipt, and so does
        // a new one that may be the same file under another name.
        val sendingPaths = sending
            ?.takeIf { it.folderId == current.id && nowMs < sendingUntilMs }
            ?.events?.mapTo(HashSet()) { it.relPath }.orEmpty()
        val disappearedPaths = if (walk.complete) {
            val placeholders = walk.photoPlaceholders.mapTo(HashSet()) { it.relPath }
            val reclaim = current.files.entries
                .filter { (rel, tracked) ->
                    tracked.excludedSoftwarePackage &&
                        rel !in seenPaths &&
                        !SoftwarePackages.pathUnderPrefixes(rel, effectiveRetire) &&
                        !SoftwarePackages.pathUnderPrefixes(rel, current.softwareSpanPrefixes) &&
                        rel !in placeholders &&
                        rel !in walk.unreadTimes &&
                        rel !in walk.skippedPaths &&
                        walk.unreachablePrefixes.none { SoftwarePackages.pathInPrefix(rel, it) }
                }
                .map { it.key }
            if (reclaim.isNotEmpty()) {
                reclaim.forEach { current.files.remove(it) }
                changed = true
            }
            val (goneWhileSending, gone) = current.files.values
                .filter {
                    it.relPath !in seenPaths &&
                        !it.excludedSoftwarePackage &&
                        !SoftwarePackages.pathUnderPrefixes(it.relPath, effectiveRetire) &&
                        walk.unreachablePrefixes.none { p -> SoftwarePackages.pathInPrefix(it.relPath, p) } &&
                        !(it.sizeBytes == UNREAD_SIZE && it.relPath in placeholders)
                }
                .partition { it.relPath in sendingPaths }
            newCandidates.removeAll { file ->
                goneWhileSending.any {
                    it.sizeBytes == file.sizeBytes || (it.documentId != null && it.documentId == file.documentId)
                }
            }
            // One that is still being written under a new name isn't gone.
            gone.filter { it.documentId == null || it.documentId !in unsettledNewIds }.map { it.relPath }
        } else {
            emptyList()
        }

        val matchedDisappeared = HashSet<String>()
        // A file that is gone and a new one of its size wait for the next look while nothing says whether
        // they are the same.
        val undecidedSizes = HashSet<Long>()
        var extraUnreadable = 0L
        var isCutShort = false
        val remainingNew = ArrayList<WalkedFile>()
        val disappearedSizes = disappearedPaths.mapNotNull { current.files[it]?.sizeBytes }.toHashSet()

        for (cand in newCandidates) {
            var matchedOld: String? = null
            // 1. Document ID match (when provider keeps documentId stable across renames)
            if (cand.documentId != null) {
                for (oldRel in disappearedPaths) {
                    if (oldRel in matchedDisappeared) continue
                    val old = current.files[oldRel]
                    if (old?.documentId != null && old.documentId == cand.documentId) {
                        matchedOld = oldRel
                        break
                    }
                }
            }
            // 2. Same size + content SHA-256 match (skipping full photo hashes on shared photo path and
            //    for photos that wait for the journal; fall back to unique `(sizeBytes, modifiedMs)` for
            //    photos on ExternalStorageProvider).
            val skipPhotoHash = leavesPhotos &&
                isStillPhotoExt(cand.metadata.extension) &&
                !isAndroidScreenshotSubtree(current.canonicalPath, cand.relPath)
            if (matchedOld == null && cand.sizeBytes in disappearedSizes) {
                if (skipPhotoHash) {
                    if (cand.sizeBytes > 0L) {
                        val matches = disappearedPaths.filter { oldRel ->
                            if (oldRel in matchedDisappeared) return@filter false
                            val old = current.files[oldRel] ?: return@filter false
                            old.kind == FileKind.PHOTO &&
                                old.sizeBytes == cand.sizeBytes &&
                                old.modifiedMs == cand.modifiedMs
                        }
                        if (matches.size == 1) {
                            matchedOld = matches[0]
                        }
                    }
                } else {
                    isCutShort = isCutShort || stopsForAChoice()
                    val candHash = if (isCutShort) {
                        null
                    } else {
                        fs.sha256Hex(current.treeUri, cand.documentId, cand.relPath, supported.maxContentBytes)
                    }
                    if (candHash == null && cand.sizeBytes <= supported.maxContentBytes &&
                        (isCutShort || !fs.isReadRefused(current.treeUri, cand.documentId, cand.relPath))
                    ) {
                        if (!isCutShort) extraUnreadable++
                        deferredSpanPaths.add(cand.relPath)
                        undecidedSizes.add(cand.sizeBytes)
                        continue
                    }
                    if (candHash != null) {
                        for (oldRel in disappearedPaths) {
                            if (oldRel in matchedDisappeared) continue
                            val old = current.files[oldRel]
                            if (old != null && old.sizeBytes == cand.sizeBytes && old.contentHash == candHash) {
                                matchedOld = oldRel
                                break
                            }
                        }
                    }
                }
            }

            if (matchedOld != null) {
                matchedDisappeared.add(matchedOld)
                val oldTracked = current.files.remove(matchedOld)
                if (oldTracked != null) {
                    // The same document with other bytes is an edit under its new name.
                    val edited = cand.documentId != null && oldTracked.documentId == cand.documentId &&
                        (oldTracked.sizeBytes != cand.sizeBytes || oldTracked.modifiedMs != cand.modifiedMs)
                    current.files[cand.relPath] = oldTracked.copy(
                        relPath = cand.relPath,
                        documentId = cand.documentId,
                        sizeBytes = if (edited) oldTracked.sizeBytes else cand.sizeBytes,
                        modifiedMs = if (edited) oldTracked.modifiedMs else cand.modifiedMs,
                    )
                    if (nextRefused.remove(matchedOld)) {
                        nextRefused.add(cand.relPath)
                        changed = true
                    }
                    // Waiting changes follow the file. A note's newest text is queued again, after
                    // the rename and whatever last freed the new name.
                    var rename: PendingEvent? = null
                    var text: PendingEvent? = null
                    var tried = false
                    var backfill = false
                    val waiting = current.pending.listIterator()
                    while (waiting.hasNext()) {
                        val pending = waiting.next()
                        if (pending.relPath != matchedOld || pending.verb == ActivityVerb.REMOVED) continue
                        val recheck = pending.notePayload == null && pending.delivery == DeliveryMode.CONTENT &&
                            supported.needsTranscriptProbe(cand.metadata.extension, cand.sizeBytes)
                        val isRename = pending.verb == ActivityVerb.RENAMED
                        val isText = pending.kind == FileKind.NOTE && pending.delivery == DeliveryMode.CONTENT && !recheck
                        if (isRename) rename = pending
                        if (isText) {
                            tried = tried || pending.maybeSent(nowMs)
                            backfill = backfill || pending.backfill
                            if (text == null || text.eventMs <= pending.eventMs) text = pending
                        }
                        if (isRename || isText) {
                            waiting.remove()
                            continue
                        }
                        if (recheck) awaitingClassification.add(pending.id)
                        waiting.set(
                            pending.copy(
                                relPath = cand.relPath,
                                documentId = cand.documentId,
                                metadata = if (recheck) cand.metadata else pending.metadata,
                            ),
                        )
                    }
                    // A rename still waiting keeps its time, because something new may be at the
                    // old name since. Back at the name the journal knows, there is no rename.
                    val previousPath = rename?.previousPath ?: matchedOld
                    if (oldTracked.deliveredToJournal && previousPath != cand.relPath) {
                        val evStamp = clock.stampAt(rename?.eventMs ?: nowMs)
                        current.pending.add(
                            PendingEvent(
                                id = eventIdFor(current.id, cand.relPath, ActivityVerb.RENAMED, evStamp.epochMs),
                                relPath = cand.relPath,
                                documentId = cand.documentId,
                                previousPath = previousPath,
                                verb = ActivityVerb.RENAMED,
                                kind = oldTracked.kind,
                                delivery = DeliveryMode.METADATA_ONLY,
                                eventMs = evStamp.epochMs,
                                observedMs = nowMs,
                                offsetSeconds = evStamp.offsetSeconds,
                                window = evStamp.window(),
                                windowEndMs = evStamp.windowEndMs(),
                                metadata = cand.metadata,
                                contentHash = oldTracked.contentHash,
                            ),
                        )
                    }
                    text?.let {
                        queueNoteChange(current, cand, it.notePayload, it.contentHash, nowMs, backfill, tried, it)
                    }
                    if (edited) modifiedCandidates.add(cand)
                    changed = true
                }
            } else {
                remainingNew.add(cand)
            }
        }

        // Delete-before-send & removed events ONLY on complete listing.
        if (walk.complete && disappearedPaths.isNotEmpty()) {
            val nonRemovedByPath = HashMap<String, MutableList<PendingEvent>>()
            val pendingCountByPath = HashMap<String, Int>()
            for (ev in current.pending) {
                pendingCountByPath[ev.relPath] = (pendingCountByPath[ev.relPath] ?: 0) + 1
                if (ev.verb != ActivityVerb.REMOVED) {
                    nonRemovedByPath.getOrPut(ev.relPath) { ArrayList(2) }.add(ev)
                }
            }
            val droppedEvents = Collections.newSetFromMap(IdentityHashMap<PendingEvent, Boolean>())
            val addedRemoved = ArrayList<PendingEvent>()
            for (oldRel in disappearedPaths) {
                if (oldRel in matchedDisappeared) continue
                val old = current.files[oldRel]?.takeIf { it.sizeBytes !in undecidedSizes } ?: continue
                current.files.remove(oldRel)
                nextRefused.remove(oldRel)
                changed = true
                // Before a waiting rename has gone, the journal knows the file by its earlier name.
                val dropped = nonRemovedByPath.remove(oldRel).orEmpty()
                val rename = dropped.firstOrNull { it.previousPath != null }
                val knownAs = rename?.previousPath ?: oldRel
                // The journal may still hold its text as a note after it became a document.
                val isNote = old.kind == FileKind.NOTE || old.lastNoteText != null
                if (dropped.isNotEmpty()) {
                    droppedEvents.addAll(dropped)
                    val nextCount = (pendingCountByPath[oldRel] ?: 0) - dropped.size
                    if (nextCount <= 0) pendingCountByPath.remove(oldRel) else pendingCountByPath[oldRel] = nextCount
                }
                // Another file may have the name now. A note's removal still goes first, unless the
                // new one was already sent ahead of it, as earlier versions could.
                val hasOther = if (isNote) {
                    current.files[knownAs]?.deliveredToJournal == true && (pendingCountByPath[knownAs] ?: 0) == 0
                } else {
                    knownAs in seenPaths
                }
                if (old.deliveredToJournal && !old.excludedBeforeSpan && !hasOther) {
                    // A note's goes at the time it left that name, before anything new there.
                    val evStamp = clock.stampAt(rename?.eventMs?.takeIf { isNote } ?: nowMs)
                    val removedEv = PendingEvent(
                        id = eventIdFor(current.id, knownAs, ActivityVerb.REMOVED, evStamp.epochMs),
                        relPath = knownAs,
                        documentId = null,
                        verb = ActivityVerb.REMOVED,
                        kind = old.kind,
                        delivery = DeliveryMode.METADATA_ONLY,
                        eventMs = evStamp.epochMs,
                        observedMs = nowMs,
                        offsetSeconds = evStamp.offsetSeconds,
                        window = evStamp.window(),
                        windowEndMs = evStamp.windowEndMs(),
                        metadata = PlatformMetadata(
                            sizeBytes = old.sizeBytes,
                            modifiedMs = nowMs,
                            extension = extensionLower(knownAs),
                        ),
                    )
                    addedRemoved.add(removedEv)
                    pendingCountByPath[knownAs] = (pendingCountByPath[knownAs] ?: 0) + 1
                }
            }
            if (droppedEvents.isNotEmpty()) current.pending.removeAll { it in droppedEvents }
            if (addedRemoved.isNotEmpty()) current.pending.addAll(addedRemoved)
        }

        // The last change at each path a note has had, or another file left.
        val lastNoteMs = HashMap<String, Long>(current.leftNames)
        for (ev in current.pending) {
            val paths = if (ev.kind == FileKind.NOTE) ev.paths() else listOfNotNull(ev.leftPath())
            for (path in paths) lastNoteMs[path] = maxOf(ev.eventMs, lastNoteMs[path] ?: ev.eventMs)
        }

        var importItemDropped = false
        try {
            // Newly appeared files
            for (file in remainingNew) {
                if (stopsForAChoice()) {
                    isCutShort = true
                    break
                }
                val inSpanPrefix = spanPrefixes.isNotEmpty() &&
                    SoftwarePackages.pathUnderPrefixes(file.relPath, spanPrefixes)
                if (inSpanPrefix && current.spanFromMs != null && file.metadata.modifiedMs < current.spanFromMs) {
                    current.holdOutOlder(file.relPath, file.documentId, file.sizeBytes, file.metadata.modifiedMs)
                    changed = true
                    continue
                }
                val isShot = resolveScreenshot(current.treeUri, file, current.kinds) ?: run {
                    extraUnreadable++
                    deferredSpanPaths.add(file.relPath)
                    continue
                }
                screenshotVerdicts[file.relPath] = isShot
                val noteBytes = readClassification(current.treeUri, file.documentId, file.relPath, file.metadata.extension, file.sizeBytes)
                val (kind, rawDelivery) = classifyFile(
                    extension = file.metadata.extension,
                    sizeBytes = file.sizeBytes,
                    isScreenshot = isShot,
                    noteBytes = noteBytes,
                    kinds = current.kinds,
                    supported = supported,
                    recognize = recognizeTranscript,
                ) ?: run {
                    extraUnreadable++
                    deferredSpanPaths.add(file.relPath)
                    continue
                }
                val wanted = current.effectiveDelivery(kind, rawDelivery)
                if (wanted == DeliveryMode.IGNORE) continue

                val (delivery, contentHash) = readForSending(current, file, kind, wanted, noteBytes) ?: run {
                    extraUnreadable++
                    deferredSpanPaths.add(file.relPath)
                    continue
                }
                val noteText = if (kind == FileKind.NOTE && delivery == DeliveryMode.CONTENT) {
                    noteBytes?.let(::decodeStrictUtf8)
                } else {
                    null
                }
                val last = if (kind == FileKind.NOTE) lastNoteMs[file.relPath] else null
                val sight = current.inventory.sight(file, nowMs)
                val evMs = changeMs(sight.atMs, last, nowMs)
                val evStamp = clock.stampAt(evMs)
                val isBackfill = inSpanPrefix && evStamp.windowEndMs() <= nowMs
                if (isBackfill) queuedBackfill++
                current.pending.add(
                    PendingEvent(
                        id = eventIdFor(current.id, file.relPath, ActivityVerb.ADDED, evMs),
                        relPath = file.relPath,
                        documentId = file.documentId,
                        verb = ActivityVerb.ADDED,
                        alreadyThere = sight.alreadyThere,
                        kind = kind,
                        delivery = delivery,
                        eventMs = evMs,
                        observedMs = nowMs,
                        offsetSeconds = evStamp.offsetSeconds,
                        window = evStamp.window(),
                        windowEndMs = evStamp.windowEndMs(),
                        metadata = file.metadata,
                        contentHash = contentHash,
                        notePayload = noteText,
                        backfill = isBackfill,
                    ),
                )
                current.files[file.relPath] = TrackedFile(
                    relPath = file.relPath,
                    documentId = file.documentId,
                    sizeBytes = file.sizeBytes,
                    modifiedMs = file.modifiedMs,
                    contentHash = contentHash,
                    kind = kind,
                    delivery = delivery,
                    deliveredToJournal = false,
                    excludedBeforeSpan = false,
                )
                nextRefused.remove(file.relPath)
                changed = true
            }

            // Modified files
            for (file in modifiedCandidates) {
                if (stopsForAChoice()) {
                    isCutShort = true
                    break
                }
                val isShot = resolveScreenshot(current.treeUri, file, current.kinds) ?: run {
                    extraUnreadable++
                    continue
                }
                screenshotVerdicts[file.relPath] = isShot
                val noteBytes = readClassification(current.treeUri, file.documentId, file.relPath, file.metadata.extension, file.sizeBytes)
                val (kind, rawDelivery) = classifyFile(
                    extension = file.metadata.extension,
                    sizeBytes = file.sizeBytes,
                    isScreenshot = isShot,
                    noteBytes = noteBytes,
                    kinds = current.kinds,
                    supported = supported,
                    recognize = recognizeTranscript,
                ) ?: run {
                    extraUnreadable++
                    if (supported.needsTranscriptProbe(file.metadata.extension, file.sizeBytes)) {
                        current.pending.filter { it.hasLiveContentAt(file.relPath) }.forEach { awaitingClassification.add(it.id) }
                    }
                    continue
                }
                val sent = current.files[file.relPath]?.takeIf { it.deliveredToJournal }
                // Only a new photo waits. One that went as details only is edited as details only.
                val wanted = if (kind == FileKind.PHOTO && current.holdsPhotos() &&
                    sent?.delivery == DeliveryMode.METADATA_ONLY
                ) {
                    DeliveryMode.METADATA_ONLY
                } else {
                    current.effectiveDelivery(kind, rawDelivery)
                }
                val (delivery, newHash) = readForSending(current, file, kind, wanted, noteBytes) ?: run {
                    extraUnreadable++
                    continue
                }
                // Without content, nothing that waits to read the file can go any more.
                val stranded = current.pending.filter {
                    delivery != DeliveryMode.CONTENT && it.hasLiveContentAt(file.relPath)
                }
                if (stranded.isNotEmpty()) {
                    current.pending.removeAll(stranded)
                    changed = true
                }
                val needsProbe = supported.needsTranscriptProbe(file.metadata.extension, file.sizeBytes)
                if (stranded.isNotEmpty() || (delivery != DeliveryMode.CONTENT && needsProbe)) {
                    current.files[file.relPath]?.let { existingTracked ->
                        // The superseded hash no longer has a queued copy, so those bytes are still to
                        // go if the file gets them back, even with its old time. Keep lastSentHash
                        // so reverting to an acknowledged version still cancels a revision.
                        val reset = existingTracked.copy(
                            contentHash = null, modifiedMs = 0L,
                            pendingRevisionSaveMs = null, pendingRevisionHash = null,
                        )
                        if (reset != existingTracked) {
                            current.files[file.relPath] = reset
                            changed = true
                        }
                    }
                }
                if (delivery == DeliveryMode.IGNORE) {
                    if (nextRefused.remove(file.relPath)) changed = true
                    importItemDropped = importItemDropped || stranded.any { it.backfill }
                    continue
                }

                val oldTracked = current.files[file.relPath] ?: continue
                var updatedTracked = oldTracked.copy(
                    documentId = file.documentId,
                    sizeBytes = file.sizeBytes,
                    modifiedMs = file.modifiedMs,
                    kind = kind,
                    delivery = delivery,
                    excludedBeforeSpan = false,
                )
                if (newHash != null && newHash == oldTracked.contentHash) {
                    if (updatedTracked != oldTracked) {
                        current.files[file.relPath] = updatedTracked
                        changed = true
                    }
                    continue
                }
                if (nextRefused.remove(file.relPath)) changed = true
                // Any wait is for an earlier version. A document starts its own again below.
                updatedTracked = updatedTracked.copy(
                    contentHash = newHash,
                    pendingRevisionSaveMs = null,
                    pendingRevisionHash = null,
                )

                val original = current.pending.lastOrNull { it.relPath == file.relPath && it.verb == ActivityVerb.ADDED }
                val evMs = if (delivery == DeliveryMode.CONTENT && kind != FileKind.NOTE &&
                    !oldTracked.deliveredToJournal && original?.alreadyThere == false
                ) original.eventMs else minOf(file.metadata.modifiedMs, nowMs)
                val evStamp = clock.stampAt(evMs)
                val evWindow = evStamp.window()
                val evWindowEnd = evStamp.windowEndMs()

                when {
                    kind == FileKind.NOTE && delivery == DeliveryMode.CONTENT -> {
                        current.files[file.relPath] = updatedTracked
                        queueNoteChange(current, file, noteBytes?.let(::decodeStrictUtf8), newHash, nowMs)
                        changed = true
                    }
                    (kind == FileKind.DOCUMENT || kind == FileKind.TRANSCRIPT) &&
                        delivery == DeliveryMode.CONTENT && oldTracked.deliveredToJournal -> {
                        updatedTracked = updatedTracked.copy(
                            pendingRevisionSaveMs = evMs.takeIf { newHash != null && newHash != oldTracked.lastSentHash },
                            pendingRevisionHash = newHash.takeIf { it != oldTracked.lastSentHash },
                        )
                        current.pending.removeAll {
                            (it.relPath == file.relPath && it.isRevision) || it.hasLiveContentAt(file.relPath)
                        }
                        current.files[file.relPath] = updatedTracked
                        changed = true
                    }
                    // Not sent yet, so it goes as it is now. A picture that was sent isn't sent again.
                    delivery == DeliveryMode.CONTENT &&
                        (kind.isTextKind() || current.pending.any { it.hasLiveContentAt(file.relPath) }) -> {
                        val replaced = current.pending.filter {
                            it.relPath == file.relPath && it.verb != ActivityVerb.REMOVED
                        }
                        current.pending.removeAll(replaced)
                        current.pending.add(
                            PendingEvent(
                                // The arrival time stays put. A receipt for the old bytes must not retire the new ones.
                                id = eventIdFor(current.id, file.relPath, ActivityVerb.ADDED, evMs, newHash),
                                relPath = file.relPath,
                                documentId = file.documentId,
                                verb = ActivityVerb.ADDED,
                                alreadyThere = if (original == null) true else original.alreadyThere,
                                kind = kind,
                                delivery = DeliveryMode.CONTENT,
                                eventMs = evMs,
                                observedMs = nowMs,
                                offsetSeconds = evStamp.offsetSeconds,
                                window = evWindow,
                                windowEndMs = evWindowEnd,
                                metadata = file.metadata,
                                contentHash = newHash,
                                backfill = replaced.any { it.backfill },
                            ),
                        )
                        current.files[file.relPath] = updatedTracked
                        changed = true
                    }
                    delivery == DeliveryMode.METADATA_ONLY -> {
                        val replaced = current.pending.filter { it.isReplacedAt(file.relPath, evWindow) }
                        current.pending.removeAll(replaced)
                        current.pending.add(
                            PendingEvent(
                                id = eventIdFor(current.id, file.relPath, ActivityVerb.EDITED, evMs),
                                relPath = file.relPath,
                                documentId = file.documentId,
                                verb = ActivityVerb.EDITED,
                                kind = kind,
                                delivery = DeliveryMode.METADATA_ONLY,
                                eventMs = evMs,
                                observedMs = nowMs,
                                offsetSeconds = evStamp.offsetSeconds,
                                window = evWindow,
                                windowEndMs = evWindowEnd,
                                metadata = file.metadata,
                                backfill = (stranded + replaced).any { it.backfill },
                            ),
                        )
                        current.files[file.relPath] = updatedTracked
                        changed = true
                    }
                    else -> {
                        if (updatedTracked != oldTracked) {
                            current.files[file.relPath] = updatedTracked
                            changed = true
                        }
                    }
                }
            }
        } finally {
            fs.flushScreenshotCache()
        }

        val clearableSpan = ArrayList<String>()
        val scanExtraSkipped: Set<String>
        if (!includeSoftware) {
            scanExtraSkipped = effectiveRetire.toSet()
        } else if (spanPrefixes.isNotEmpty()) {
            val kept = HashSet<String>()
            for (prefix in spanPrefixes) {
                val blocked = isCutShort ||
                    filteredWalk.unreachablePrefixes.any { SoftwarePackages.prefixesOverlap(prefix, it) } ||
                    unsettledPaths.any { SoftwarePackages.pathInPrefix(it, prefix) } ||
                    deferredSpanPaths.any { SoftwarePackages.pathInPrefix(it, prefix) } ||
                    filteredWalk.unreadTimes.keys.any { SoftwarePackages.pathInPrefix(it, prefix) } ||
                    filteredWalk.photoPlaceholders.any { SoftwarePackages.pathInPrefix(it.relPath, prefix) }
                if (blocked) kept.add(prefix) else clearableSpan.add(prefix)
            }
            scanExtraSkipped = kept
        } else {
            scanExtraSkipped = emptySet()
        }

        var nextInventory = current.inventory.recording(
            filteredWalk, current, nowMs, firstSights, isCutShort, extraSkipped = scanExtraSkipped,
        )
        var nextSpanPrefixes = current.softwareSpanPrefixes
        if (!isCutShort && includeSoftware && clearableSpan.isNotEmpty()) {
            val walkPlaceholders = filteredWalk.photoPlaceholders.mapTo(HashSet()) { it.relPath }
            val dropKeys = current.files.entries
                .filter { (rel, tracked) ->
                    tracked.excludedSoftwarePackage &&
                        rel !in seenPaths &&
                        rel !in filteredWalk.skippedPaths &&
                        rel !in walkPlaceholders &&
                        rel !in filteredWalk.unreadTimes &&
                        SoftwarePackages.pathUnderPrefixes(rel, clearableSpan)
                }
                .map { it.key }
            if (dropKeys.isNotEmpty()) {
                dropKeys.forEach { current.files.remove(it) }
                changed = true
            }
            nextSpanPrefixes = current.softwareSpanPrefixes - clearableSpan.toSet()
            for (prefix in clearableSpan) {
                nextInventory = nextInventory.coverPrefix(prefix)
            }
            changed = true
        }

        if (nextInventory.skipped != current.inventory.skipped ||
            nextInventory.settling != current.inventory.settling ||
            (current.inventory.through == null && nextInventory.through != null)
        ) {
            changed = true
        }
        if (nextInventory.through != current.inventory.through) {
            heartbeatUpdated = true
        }

        if (walk.complete && !isCutShort && nextRefused.isNotEmpty()) {
            val placeholders = filteredWalk.photoPlaceholders.mapTo(HashSet()) { it.relPath }
            if (nextRefused.removeAll { rel ->
                    rel !in seenPaths &&
                        rel !in current.files &&
                        rel !in sendingPaths &&
                        rel !in placeholders &&
                        rel !in filteredWalk.skippedPaths &&
                        rel !in filteredWalk.unreadTimes &&
                        filteredWalk.unreachablePrefixes.none { SoftwarePackages.pathInPrefix(rel, it) }
                }
            ) {
                changed = true
            }
        }
        if (nextRefused != current.refusedFiles) changed = true

        val adjustedBackfillTotal = (current.backfillTotal - retiredBackfill).coerceAtLeast(current.backfillDone) + queuedBackfill
        if (adjustedBackfillTotal != current.backfillTotal) changed = true
        var latest = current.copy(
            inventory = nextInventory,
            softwareSpanPrefixes = nextSpanPrefixes,
            refusedFiles = nextRefused.toSet(),
            backfillTotal = adjustedBackfillTotal,
        )
        if (extraUnreadable > 0L) {
            latest = latest.copy(cantRead = latest.cantRead + extraUnreadable)
            changed = true
        }
        if (importItemDropped || !includeSoftware || retiredBackfill > 0L) {
            val afterEnd = latest.endImportIfDone()
            if (afterEnd != latest) {
                latest = afterEnd
                changed = true
            }
        }
        folders[idx] = latest
        // Until every file has been seen, a screenshot could be taken for a photo.
        if (latest.photoPathOptedIn == true && latest.kinds.photos && !isCutShort) {
            recordPhotoWalk(latest, filteredWalk, screenshotVerdicts, settlingPaths, nowMs)
        }
        if (releaseDueRevisions(latest, nowMs)) changed = true
        return when {
            changed -> ScanOneOutcome.STRUCTURAL
            heartbeatUpdated -> ScanOneOutcome.HEARTBEAT_ONLY
            else -> ScanOneOutcome.UNCHANGED
        }
    }

    /**
     * Earlier versions gave a note put back with its old time that time, even with its removal still
     * waiting. It goes after the removal, so it gets a later time, and so does any text after it.
     */
    private fun dateAfterRemovals(folder: FolderRecord) {
        val lastMs = HashMap<String, Long>()
        folder.pending.replaceAll { ev ->
            val last = lastMs[ev.relPath]
            when {
                ev.verb == ActivityVerb.REMOVED -> {
                    lastMs[ev.relPath] = ev.eventMs
                    ev
                }
                last == null || ev.notePayload == null || ev.verb == ActivityVerb.RENAMED -> ev
                ev.eventMs > last -> {
                    lastMs[ev.relPath] = ev.eventMs
                    ev
                }
                else -> {
                    val stamp = clock.stampAt(last + 1L)
                    lastMs[ev.relPath] = stamp.epochMs
                    ev.copy(
                        id = eventIdFor(folder.id, ev.relPath, ev.verb, stamp.epochMs),
                        eventMs = stamp.epochMs,
                        offsetSeconds = stamp.offsetSeconds,
                        window = stamp.window(),
                        windowEndMs = stamp.windowEndMs(),
                    )
                }
            }
        }
    }

    /**
     * A file replaced by another app can have a new document id. Its waiting changes need that id to
     * be found, and later ones wait behind them.
     */
    private fun followNewIds(folder: FolderRecord, walked: List<WalkedFile>): Boolean {
        var mutated = false
        val ids = HashMap<String, String>()
        for (file in walked) {
            val tracked = folder.files[file.relPath] ?: continue
            val id = file.documentId ?: continue
            ids[file.relPath] = id
            if (tracked.documentId != id) {
                folder.files[file.relPath] = tracked.copy(documentId = id)
                mutated = true
            }
        }
        folder.pending.replaceAll { ev ->
            val id = ids[ev.relPath]
            if (id == null || id == ev.documentId || ev.verb == ActivityVerb.REMOVED) {
                ev
            } else {
                mutated = true
                ev.copy(documentId = id)
            }
        }
        return mutated
    }

    /**
     * Earlier versions left waiting changes at a name their file no longer has. They can never go, and
     * a rename would hold every later change there. Text among them may not have gone under the file's
     * new name, so this look reads that file again.
     */
    private fun dropLeftBehind(folder: FolderRecord): Boolean {
        val left = folder.pending.filter { it.verb != ActivityVerb.REMOVED && it.relPath !in folder.files }
        if (left.isEmpty()) return false
        folder.pending.removeAll(left)
        val hashes = left.filter { it.delivery == DeliveryMode.CONTENT }.mapNotNull { it.contentHash }
        folder.files.replaceAll { _, file ->
            if (file.kind.isTextKind() && file.contentHash in hashes) {
                file.copy(contentHash = null, modifiedMs = 0L)
            } else {
                file
            }
        }
        return true
    }

    /**
     * Queue a note's current text, once per five-minute window. Text the journal already has goes
     * again only when an earlier text is waiting or may be on its way.
     */
    private fun queueNoteChange(
        folder: FolderRecord,
        file: WalkedFile,
        text: String?,
        contentHash: String?,
        nowMs: Long,
        backfill: Boolean = false,
        tried: Boolean = false,
        moved: PendingEvent? = null,
    ) {
        val path = file.relPath
        val tracked = folder.files[path]
        val original = moved ?: folder.pending.lastOrNull { it.relPath == path && it.verb == ActivityVerb.ADDED }
        val waitingMs = folder.pending.filter { path in it.paths() }.maxOfOrNull { it.eventMs }
        val last = listOfNotNull(waitingMs, tracked?.lastNoteMs, folder.leftNames[path]).maxOrNull()
        val stamp = clock.stampAt(changeMs(moved?.eventMs ?: file.metadata.modifiedMs, last, nowMs))
        val window = stamp.window()
        // Once a window has closed, what waits in it may be on its way.
        val closed = stamp.windowEndMs() <= nowMs
        val baseline = tracked?.lastNoteText
        val undone = text != null && text == baseline
        val carriesText = !undone || tried || folder.pending.any {
            it.relPath == path && it.delivery == DeliveryMode.CONTENT &&
                (it.window != window || it.maybeSent(nowMs))
        }
        val replaced = folder.pending.filter {
            // A document's bytes, or text that couldn't be read when it was queued, may never match
            // the file again. But if the file is a document by now, its own change stays.
            val stays = it.followsNote() && tracked?.kind != FileKind.NOTE
            !stays && (it.hasLiveContentAt(path) || it.isReplacedAt(path, window))
        }
        folder.pending.removeAll(replaced)
        val isBackfill = backfill || replaced.any { it.backfill }
        // Undoing this one later has to say so.
        val tries = if (tried || replaced.any { it.maybeSent(nowMs) }) 1 else 0

        // A rename waiting in this window takes the text with it, in one line, unless another note
        // has had the name since.
        val at = folder.pending.indexOfFirst {
            it.verb == ActivityVerb.RENAMED && it.relPath == path && it.window == window
        }
        if (at >= 0 && text != null && !closed) {
            val rename = folder.pending[at]
            if (folder.pending.none { it !== rename && it.eventMs >= rename.eventMs && path in it.paths() }) {
                folder.pending[at] = rename.copy(
                    documentId = file.documentId,
                    kind = FileKind.NOTE,
                    delivery = if (carriesText) DeliveryMode.CONTENT else DeliveryMode.METADATA_ONLY,
                    observedMs = nowMs,
                    metadata = file.metadata,
                    contentHash = contentHash,
                    notePayload = text.takeIf { carriesText },
                    backfill = rename.backfill || isBackfill,
                    tries = maxOf(rename.tries, tries),
                )
                return
            }
        }
        if (!carriesText) return
        val verb = if (baseline != null) ActivityVerb.EDITED else ActivityVerb.ADDED
        folder.pending.add(
            PendingEvent(
                id = eventIdFor(folder.id, path, verb, stamp.epochMs),
                relPath = path,
                documentId = file.documentId,
                verb = verb,
                alreadyThere = if (baseline != null) null else if (original == null) true else original.alreadyThere,
                kind = FileKind.NOTE,
                delivery = DeliveryMode.CONTENT,
                eventMs = stamp.epochMs,
                observedMs = nowMs,
                offsetSeconds = stamp.offsetSeconds,
                window = window,
                windowEndMs = stamp.windowEndMs(),
                metadata = file.metadata,
                contentHash = contentHash,
                notePayload = text,
                backfill = isBackfill,
                tries = tries,
            ),
        )
    }

    /**
     * Keeps what a look saw of an opted-in folder's photos, for [planPendingPhotoProbes]. While they don't
     * go by the shared path none is read, but the held-out ones are still followed.
     */
    private fun recordPhotoWalk(
        folder: FolderRecord,
        walk: WalkOutcome.Ok,
        screenshotVerdicts: Map<String, Boolean>,
        settlingPaths: Set<String>,
        nowMs: Long,
    ) {
        val allWalked = ArrayList<WalkedPhotoFile>(walk.files.size + walk.photoPlaceholders.size)
        val photoWalked = ArrayList<WalkedPhotoFile>()
        for (file in walk.files) {
            val isShot = screenshotVerdicts[file.relPath] == true ||
                folder.files[file.relPath]?.kind == FileKind.SCREENSHOT ||
                isAndroidScreenshotSubtree(folder.canonicalPath, file.relPath)
            val ext = file.metadata.extension
            val isStill = !isShot && isStillPhotoExt(ext)
            val settling = isStill && (
                file.relPath in settlingPaths ||
                    (folder.usesDelayedPhotoSettle() && isPhotoSettling(nowMs, file.metadata.modifiedMs, photoSettleMs))
                )
            val wf = WalkedPhotoFile(
                relPath = file.relPath,
                documentId = file.documentId,
                sizeBytes = file.sizeBytes,
                mtimeMs = file.metadata.modifiedMs,
                resident = file.resident,
                isPlaceholder = false,
                isScreenshot = isShot,
                extension = ext,
                settling = settling,
            )
            allWalked.add(wf)
            if (isStill) {
                photoWalked.add(wf)
            }
        }
        for (placeholder in walk.photoPlaceholders) {
            val isShot = isAndroidScreenshotSubtree(folder.canonicalPath, placeholder.relPath)
            val ext = placeholder.metadata.extension
            val wf = WalkedPhotoFile(
                relPath = placeholder.relPath,
                documentId = placeholder.documentId,
                sizeBytes = placeholder.sizeBytes,
                mtimeMs = placeholder.metadata.modifiedMs,
                resident = false,
                isPlaceholder = true,
                isScreenshot = isShot,
                extension = ext,
                settling = false,
            )
            allWalked.add(wf)
            if (!isShot && isStillPhotoExt(ext)) {
                photoWalked.add(wf)
            }
        }
        val state = photoStates[folder.id]
        if (state != null && !folder.includesSoftwarePackages()) {
            val photoRetire = SoftwarePackages.mergePackagePrefixes(
                walk.retirePackages + folder.excludedPackages + folder.silentExcludedPackages,
            )
            if (state.retireSoftwarePhotos(photoRetire)) {
                savePhotoState(folder.id)
            }
        }
        if (state?.inventoryOwed == true && !walk.complete && walk.knowsPhotoInventory()) {
            // The first full inventory still belongs to the older photos.
            state.followHeldOut(allWalked, completeListing = false)
            state.settleUnreadInventory(walk.listedUnreadPhotos.orEmpty())
            savePhotoState(folder.id)
        }
        if (!folder.sharedPhotoPathActive()) {
            if (photoStates[folder.id]?.followHeldOut(allWalked, walk.complete) == true) savePhotoState(folder.id)
            return
        }
        val walkId = nextPhotoWalkId++
        pendingPhotoWalks[folder.id] = PendingPhotoWalk(
            walkId = walkId,
            folderId = folder.id,
            treeUri = folder.treeUri,
            canonicalPath = folder.canonicalPath,
            allWalked = allWalked,
            photoWalked = photoWalked,
            completeListing = walk.complete,
            allowRemote = folder.readsRemoteContents(),
            authEpoch = photoAuthEpoch(folder.id),
            unreadPhotos = walk.unreadTimes.keys.filter {
                isStillPhotoExt(extensionLower(it)) && !isAndroidScreenshotSubtree(folder.canonicalPath, it)
            },
            blockedPrefixes = walk.unreachablePrefixes,
        )
    }

    private fun releaseDueRevisions(current: FolderRecord, nowMs: Long): Boolean {
        var changed = false
        val revWaitMs = supported.documentRevisionCooldownMs
        val dueRevisions = current.files.values.filter { t ->
            val saveMs = t.pendingRevisionSaveMs
            saveMs != null && (nowMs - saveMs) >= revWaitMs
        }
        for (tracked in dueRevisions) {
            val saveMs = tracked.pendingRevisionSaveMs ?: continue
            val metadata = fs.stat(current.treeUri, tracked.documentId, tracked.relPath) ?: continue
            if (metadata.sizeBytes != tracked.sizeBytes || metadata.modifiedMs != tracked.modifiedMs) continue
            val evStamp = clock.stampAt(saveMs)
            current.pending.add(
                PendingEvent(
                    id = eventIdFor(current.id, tracked.relPath, ActivityVerb.REVISED, saveMs),
                    relPath = tracked.relPath,
                    documentId = tracked.documentId,
                    verb = ActivityVerb.REVISED,
                    kind = tracked.kind,
                    delivery = DeliveryMode.CONTENT,
                    eventMs = saveMs,
                    observedMs = nowMs,
                    offsetSeconds = evStamp.offsetSeconds,
                    window = evStamp.window(),
                    windowEndMs = evStamp.windowEndMs(),
                    metadata = metadata,
                    contentHash = tracked.pendingRevisionHash,
                    isRevision = true,
                ),
            )
            if (supported.needsTranscriptProbe(metadata.extension, metadata.sizeBytes)) {
                awaitingClassification.add(current.pending.last().id)
            }
            current.files[tracked.relPath] = tracked.copy(
                pendingRevisionSaveMs = null,
                pendingRevisionHash = null,
            )
            changed = true
        }

        if (changed) current.applyKindChoices(current.sharedPhotoPathActive())
        return changed
    }

    /**
     * A folder's changes that can go now, oldest first. The journal ignores a note change older than
     * the one it holds, so a change waits until the one before it on each of its paths can go in the
     * same upload. A removal has no such check, and takes away whatever note is there, so any file's has
     * its place too, and so does the rename that says which name to remove. A document's content goes
     * after any note text waiting at its name.
     */
    private fun readyChanges(folder: FolderRecord, nowMs: Long): List<PendingEvent> {
        if (!folder.canDeliverPending() || folder.attention != null || folder.id in softwarePackagesRechecking) return emptyList()
        val changes = folder.pending.sortedWith(compareBy<PendingEvent>({ it.eventMs }, { it.relPath }))
        val lastTextMs = changes.filter { it.hasNoteText() }.associate { it.relPath to it.eventMs }
        // The window the latest change on each path goes in, or null while it waits.
        val latest = HashMap<String, FolderWindow?>()
        val holdsPhotos = folder.holdsPhotos()
        return changes.filter { ev ->
            val due = ev.id !in awaitingClassification && ev.windowEndMs <= nowMs &&
                !(holdsPhotos && ev.isPhotoContent()) &&
                (ev.retryAtMs == null || ev.retryAtMs <= nowMs)
            val textMs = if (ev.followsNote()) lastTextMs[ev.relPath] else null
            if (textMs != null) return@filter due && textMs <= ev.eventMs && latest[ev.relPath] == ev.window
            if (!ev.isOrdered()) return@filter due
            val ready = due && ev.paths().all { it !in latest || latest[it] == ev.window }
            for (path in ev.paths()) latest[path] = ev.window.takeIf { ready }
            ready
        }
    }

    /**
     * One bad file holds its whole window. Once notes in [changes] have used up their retry steps and
     * newer changes wait behind them, they go one at a time, oldest first.
     */
    private fun stuckNote(folder: FolderRecord, changes: List<PendingEvent>): PendingEvent? {
        fun PendingEvent.isStuck() = isOrdered() && tries >= RETRY_MS.size
        if (changes.none { it.isStuck() }) return null
        val newestEndMs = HashMap<String, Long>()
        for (ev in folder.pending) {
            if (!ev.isOrdered() && !ev.followsNote()) continue
            for (path in ev.paths()) newestEndMs[path] = maxOf(ev.windowEndMs, newestEndMs[path] ?: ev.windowEndMs)
        }
        val holdsNewer = changes.any { ev ->
            ev.isStuck() && ev.paths().any { newestEndMs.getValue(it) > ev.windowEndMs }
        }
        if (!holdsNewer) return null
        val older = HashSet<String>()
        for (ev in changes) {
            if (!ev.isOrdered()) continue
            if (ev.isStuck() && ev.paths().none { it in older }) return ev
            older.addAll(ev.paths())
        }
        return null
    }

    /**
     * Picks the next ready closed five-minute segment across all `ON` folders (newest window
     * first, but one note's changes oldest first). Enforces the 63 companion-part cap and pre-send
     * delete-before-send check. Photos on the shared path go as details only.
     */
    fun nextDelivery(appPaused: Boolean): SegmentDelivery? {
        sending = null
        if (appPaused) return null
        val nowMs = clock.nowMs()
        var bestIdx = -1
        var bestWindow: FolderWindow? = null
        var ready: List<PendingEvent> = emptyList()

        for (idx in folders.indices) {
            if (folders[idx].id in softwarePackagesRechecking) continue
            val changes = readyChanges(folders[idx], nowMs)
            val newest = changes.maxOfOrNull { it.window } ?: continue
            if (bestWindow == null || newest > bestWindow) {
                bestIdx = idx
                bestWindow = newest
                ready = changes
            }
        }
        if (bestIdx < 0 || bestWindow == null) return null

        val folder = folders[bestIdx]
        val sharedPhotoPath = folder.sharedPhotoPathActive()
        val inWindow = ready.filter { it.window == bestWindow }
        val candidates = stuckNote(folder, inWindow)?.let { listOf(it) } ?: inWindow

        // Paths with an ordered change left out here: their newer ones wait too.
        val leftOut = HashSet<String>()
        val droppedIds = HashSet<String>()
        val missingPaths = LinkedHashSet<String>()
        val selectedEvents = ArrayList<PendingEvent>(minOf(candidates.size, MAX_ACTIVITY_LINES))
        val stagedFiles = ArrayList<StagedContentFile>()
        var dirty = false

        for (rawEv in candidates) {
            if (selectedEvents.size >= MAX_ACTIVITY_LINES) break
            if ((rawEv.isOrdered() || rawEv.followsNote()) && rawEv.paths().any { it in leftOut }) {
                leftOut.addAll(rawEv.paths())
                continue
            }
            val ev = if (sharedPhotoPath && rawEv.isPhotoContent()) {
                val downgraded = rawEv.copy(
                    delivery = DeliveryMode.METADATA_ONLY,
                    contentHash = null,
                    notePayload = null,
                )
                val pIdx = folder.pending.indexOfFirst { it.id == rawEv.id }
                if (pIdx >= 0) {
                    folder.pending[pIdx] = downgraded
                    dirty = true
                }
                downgraded
            } else {
                rawEv
            }
            if (ev.verb != ActivityVerb.REMOVED) {
                val existence = fs.checkExists(folder.treeUri, ev.documentId, ev.relPath)
                val delivered = folder.files[ev.relPath]?.deliveredToJournal == true
                // Gone since the last look. For a delivered file the next look says whether it was
                // renamed or removed, unless part of the folder can't be read.
                val nextLookSays = existence == FileExistence.Missing && delivered && folder.lastWalkComplete
                if (existence == FileExistence.Unknown || nextLookSays) {
                    val index = folder.pending.indexOfFirst { it.id == ev.id }
                    if (index >= 0) {
                        folder.pending[index] = ev.copy(retryAtMs = nowMs + RETRY_MS.first())
                        dirty = true
                    }
                    if (ev.isOrdered()) leftOut.addAll(ev.paths())
                    continue
                }
                if (existence != FileExistence.Present) {
                    droppedIds.add(ev.id)
                    if (existence == FileExistence.Missing) missingPaths.add(ev.relPath)
                    continue
                }
            }
            if (ev.delivery != DeliveryMode.CONTENT) {
                selectedEvents.add(ev)
                continue
            }
            if (stagedFiles.size >= MAX_UPLOAD_CONTENT_PARTS) {
                if (ev.kind == FileKind.NOTE) leftOut.addAll(ev.paths())
                continue
            }

            val ext = ev.metadata.extension.orEmpty()
            val needsImageConvert = (ev.kind == FileKind.SCREENSHOT || ev.kind == FileKind.PHOTO) &&
                ext in supported.convertibleImageExtensions
            stagedFiles.add(
                StagedContentFile(
                    eventId = ev.id,
                    relPath = ev.relPath,
                    documentId = ev.documentId,
                    kind = ev.kind,
                    contentHash = ev.contentHash,
                    notePayload = ev.notePayload,
                    isRevision = ev.isRevision,
                    needsImageConvert = needsImageConvert,
                ),
            )
            selectedEvents.add(ev)
        }

        for (path in missingPaths) {
            val dropped = folder.pending.filter { it.relPath == path && it.verb != ActivityVerb.REMOVED }
            dropped.mapTo(droppedIds) { it.id }
            val knownAs = dropped.firstNotNullOfOrNull { it.previousPath } ?: path
            // An unsent file is new to the next look, and so is one whose old name is another's now.
            // Any other goes back to the name and content sent last, so that look sees what changed.
            val tracked = folder.files.remove(path) ?: continue
            if (!tracked.deliveredToJournal || knownAs in folder.files) continue
            folder.files[knownAs] = if (tracked.delivery == DeliveryMode.CONTENT) {
                tracked.copy(relPath = knownAs, contentHash = tracked.lastSentHash, modifiedMs = 0L)
            } else {
                tracked.copy(relPath = knownAs)
            }
        }
        if (droppedIds.isNotEmpty()) {
            folder.pending.removeAll { it.id in droppedIds }
            val nextRefused = if (missingPaths.isEmpty()) folder.refusedFiles else folder.refusedFiles - missingPaths
            if (folder.pending.none { it.backfill }) {
                folders[bestIdx] = folder.copy(backfillDone = 0L, backfillTotal = 0L, refusedFiles = nextRefused)
            } else if (nextRefused != folder.refusedFiles) {
                folders[bestIdx] = folder.copy(refusedFiles = nextRefused)
            }
            dirty = true
        }
        if (dirty) save()
        if (selectedEvents.isEmpty()) return null

        return SegmentDelivery(
            folderId = folder.id,
            treeUri = folder.treeUri,
            folderName = folder.name,
            facet = folder.facet?.name,
            kinds = folder.kinds,
            window = bestWindow,
            events = selectedEvents,
            contentFiles = stagedFiles,
        ).also {
            sending = it
            sendingUntilMs = nowMs + MAX_SEND_MS
        }
    }

    /**
     * Whether every change in an upload still waits just as it was picked. A choice made while it was
     * being prepared can leave one with details only under the same id.
     */
    fun isStillWaiting(delivery: SegmentDelivery): Boolean {
        if (delivery.folderId in softwarePackagesRechecking) return false
        val folder = folderById(delivery.folderId) ?: return false
        if (!folder.canDeliverPending() || folder.kinds != delivery.kinds || folder.treeUri != delivery.treeUri) {
            return false
        }
        val leavesPhotos = folder.sharedPhotoPathActive() || folder.holdsPhotos()
        fun PendingEvent.asPicked(): List<Any?> = listOf(id, kind, this.delivery, contentHash)
        val waiting = folder.pending.mapTo(HashSet()) { it.asPicked() }
        return delivery.events.all { it.asPicked() in waiting && !(leavesPhotos && it.isPhotoContent()) }
    }

    /** A stable document may have been replaced between selection and copying.
     * Drop that event, never downgrade it to metadata or count it as delivered. */
    fun excludePending(folderId: String, documentId: String) {
        val folder = folders.firstOrNull { it.id == folderId } ?: return
        if (folder.pending.removeAll { it.documentId == documentId }) save()
    }

    fun recordOutcome(
        delivery: SegmentDelivery,
        outcome: DeliveryOutcome,
        deliveredContentHashes: Map<String, String> = emptyMap(),
    ) {
        sending = null
        val nowMs = clock.nowMs()
        val idx = folders.indexOfFirst { it.id == delivery.folderId }
        if (idx < 0) return
        val folder = folders[idx]
        val ids = delivery.events.map { it.id }.toHashSet()

        when (outcome) {
            DeliveryOutcome.Delivered, is DeliveryOutcome.DeliveredWithRefusedContent -> {
                val refusedSet = (outcome as? DeliveryOutcome.DeliveredWithRefusedContent)
                    ?.refusedPaths?.toHashSet().orEmpty()
                val nextRefused = folder.refusedFiles.toMutableSet()
                val fallbackCount = folder.fallbackToDetails + refusedSet.size.toLong()
                var completedBackfill = 0L
                var itemsTaken = folder.itemsTakenIn
                var lastTaken = folder.lastTakenInMs
                val fallbackEvents = ArrayList<PendingEvent>()

                for (ev in delivery.events) {
                    if (ev.relPath in refusedSet && ev.delivery == DeliveryMode.CONTENT) {
                        // A newer change may have taken its place meanwhile.
                        if (folder.pending.none { it.id == ev.id }) continue
                        nextRefused.add(ev.relPath)
                        fallbackEvents.add(
                            ev.copy(
                                delivery = DeliveryMode.METADATA_ONLY,
                                contentHash = null,
                                notePayload = null,
                                retryAtMs = null,
                            ),
                        )
                        continue
                    }
                    if (ev.delivery == DeliveryMode.CONTENT && ev.verb != ActivityVerb.REMOVED) {
                        nextRefused.remove(ev.relPath)
                    }
                    folder.leftNames.recordLeft(ev, supported.noteExtensions)
                    if (ev.backfill) completedBackfill++
                    itemsTaken++
                    lastTaken = nowMs
                    val tracked = folder.files[ev.relPath]
                    // A file at the name of a removed one is new, and still to be sent. A plain
                    // rename doesn't give the journal the file either.
                    if (tracked != null && ev.verb != ActivityVerb.REMOVED) {
                        val sentContent = ev.delivery == DeliveryMode.CONTENT
                        val sentHash = (deliveredContentHashes[ev.id] ?: ev.contentHash).takeIf { sentContent }
                        val isNote = ev.kind == FileKind.NOTE
                        folder.files[ev.relPath] = tracked.copy(
                            deliveredToJournal = tracked.deliveredToJournal || sentContent ||
                                ev.verb != ActivityVerb.RENAMED,
                            // A look may have seen a newer version while this one was on its way.
                            contentHash = if (tracked.contentHash == ev.contentHash) {
                                sentHash ?: tracked.contentHash
                            } else {
                                tracked.contentHash
                            },
                            lastSentHash = sentHash ?: tracked.lastSentHash,
                            // The journal lets go of a note's text once it has the file as a document.
                            lastNoteText = if (sentContent) ev.notePayload.takeIf { isNote } else tracked.lastNoteText,
                            lastNoteMs = if (isNote) ev.eventMs else tracked.lastNoteMs,
                        )
                    }
                }
                folder.pending.removeAll { it.id in ids }
                folder.pending.addAll(fallbackEvents)

                var backfillDone = folder.backfillDone + completedBackfill
                var backfillTotal = folder.backfillTotal
                if (completedBackfill > 0L && folder.pending.none { it.backfill }) {
                    backfillDone = 0L
                    backfillTotal = 0L
                }
                folders[idx] = folder.copy(
                    itemsTakenIn = itemsTaken,
                    lastTakenInMs = lastTaken,
                    fallbackToDetails = fallbackCount,
                    backfillDone = backfillDone,
                    backfillTotal = backfillTotal,
                    refusedFiles = nextRefused.toSet(),
                )
            }
            is DeliveryOutcome.AllFilesRefused -> {
                val refusedSet = outcome.refusedPaths.toHashSet()
                val newlyRefused = LinkedHashSet<String>()
                var converted = 0L
                for (i in folder.pending.indices) {
                    val ev = folder.pending[i]
                    if (ev.id !in ids) continue
                    if (ev.delivery == DeliveryMode.CONTENT &&
                        (refusedSet.isEmpty() || ev.relPath in refusedSet)
                    ) {
                        folder.pending[i] = ev.copy(
                            delivery = DeliveryMode.METADATA_ONLY,
                            contentHash = null,
                            notePayload = null,
                            retryAtMs = null,
                        )
                        newlyRefused.add(ev.relPath)
                        converted++
                    }
                }
                if (converted == 0L) {
                    for (ev in delivery.events) {
                        if (ev.verb != ActivityVerb.REMOVED &&
                            (refusedSet.isEmpty() || ev.relPath in refusedSet)
                        ) {
                            newlyRefused.add(ev.relPath)
                        }
                    }
                    folder.pending.removeAll { it.id in ids }
                }
                folders[idx] = folder.copy(
                    fallbackToDetails = folder.fallbackToDetails + converted,
                    refusedFiles = folder.refusedFiles + newlyRefused,
                )
            }
            DeliveryOutcome.InvalidPermanent -> {
                val newlyRefused = delivery.events
                    .filter { it.verb != ActivityVerb.REMOVED }
                    .mapTo(LinkedHashSet()) { it.relPath }
                folder.pending.removeAll { it.id in ids }
                if (newlyRefused.isNotEmpty()) {
                    folders[idx] = folder.copy(refusedFiles = folder.refusedFiles + newlyRefused)
                }
            }
            DeliveryOutcome.Hold -> {
                for (i in folder.pending.indices) {
                    val ev = folder.pending[i]
                    if (ev.id !in ids) continue
                    val step = ev.tries.coerceAtMost(RETRY_MS.lastIndex)
                    folder.pending[i] = ev.copy(
                        tries = ev.tries + 1,
                        retryAtMs = nowMs + RETRY_MS[step],
                    )
                }
            }
        }
        save()
    }

    // ── Out-of-lock photo metadata probe coordination ───────────────────────

    fun pendingPhotoWalkFolderIds(): List<String> = pendingPhotoWalks.keys.toList()

    fun hasPendingPhotoWalk(folderId: String, walkId: Long, expectedEpoch: Long? = null): Boolean {
        val walk = pendingPhotoWalks[folderId] ?: return false
        if (walk.walkId != walkId) return false
        val currentEpoch = photoAuthEpoch(folderId)
        if (walk.authEpoch != currentEpoch) return false
        if (expectedEpoch != null && expectedEpoch != currentEpoch) return false
        val folder = folderById(folderId) ?: return false
        return folder.sharedPhotoPathActive()
    }

    fun hasActiveLocalPhotosNeedingMediaLocationRefresh(): Boolean = folders.any { folder ->
        (folder.mode == FolderMode.ON || folder.mode == FolderMode.PAUSED) &&
            folder.sharedPhotoPathActive() &&
            isExternalStorageTreeUri(folder.treeUri) &&
            (photoStates[folder.id]?.hasItemsProbedWithoutMediaLocation() == true)
    }

    private fun photoHistoryIncludesUncovered(folder: FolderRecord, ps: PhotoFolderState): Boolean {
        val pendingHistoricalRange =
            (ps.pendingRange != null && ps.pendingRange != RangeSpec.none()) ||
                (ps.pendingWidenRange != null && ps.pendingWidenRange != RangeSpec.none())
        val awaitingFullHistoryScan =
            ps.needsFullScan && !ps.bootstrapZeroScanPending && !ps.hasHeldOutPhotoHistory()
        return folder.hasPhotoHistory() ||
            ps.hasPhotoHistoryOptedIn() ||
            ps.isAwaitingInitialRange() ||
            pendingHistoricalRange ||
            awaitingFullHistoryScan
    }

    fun planPendingPhotoProbes(
        folderId: String,
        mediaLocationAccessNow: Boolean = false,
    ): Pair<PendingPhotoWalk, List<PhotoMetadataProbeRequest>>? {
        val walk = pendingPhotoWalks[folderId] ?: return null
        val folder = folderById(folderId) ?: run {
            pendingPhotoWalks.remove(folderId)
            return null
        }
        if (walk.authEpoch != photoAuthEpoch(folderId) || !folder.sharedPhotoPathActive()) {
            pendingPhotoWalks.remove(folderId)
            return null
        }
        var stateChanged = false
        val ps = photoStates[folderId] ?: newPhotoState().apply {
            pendingInitialRange = RangeSpec.none()
        }.also {
            photoStates[folderId] = it
            stateChanged = true
        }
        val hasHistory = photoHistoryIncludesUncovered(folder, ps)
        if (ps.uncoveredSoftwarePrefixes.isNotEmpty() && !hasHistory) {
            if (ps.holdOutUncoveredSoftwarePhotos(walk.photoWalked, walk.unreadPhotos, walk.blockedPrefixes)) {
                stateChanged = true
            }
        }
        walk.existingCandidateIdsBefore.clear()
        walk.existingCandidateIdsBefore.addAll(ps.items.keys)
        val (probes, heldOutChanged) = ps.planMetadataProbesWithChange(
            allWalkedFiles = walk.allWalked,
            photoFiles = walk.photoWalked,
            allowRemote = walk.allowRemote,
            completeListing = walk.completeListing,
            mediaLocationAccessNow = isExternalStorageTreeUri(folder.treeUri) && mediaLocationAccessNow,
        )
        if (heldOutChanged) stateChanged = true
        walk.plannedProbePaths.clear()
        probes.mapTo(walk.plannedProbePaths) { it.relPath }
        walk.completedProbePaths.clear()
        if (stateChanged || folderId in unsavedPhotos) {
            savePhotoState(folderId)
        }
        return walk to probes
    }

    /**
     * Applies one chunk of out-of-lock photo probes incrementally. Only when [finalChunk] is `true`
     * is `completeListing` forwarded for deletion reconciliation and the walk snapshot cleared.
     */
    fun applyPendingPhotoProbesChunk(
        folderId: String,
        probes: List<PhotoMetadataProbeResult>,
        finalChunk: Boolean,
        walkId: Long? = null,
        expectedEpoch: Long? = null,
    ): Boolean {
        val walk = pendingPhotoWalks[folderId] ?: return false
        if (walkId != null && walk.walkId != walkId) return false
        val currentEpoch = photoAuthEpoch(folderId)
        if (walk.authEpoch != currentEpoch) {
            pendingPhotoWalks.remove(folderId)
            return false
        }
        if (expectedEpoch != null && expectedEpoch != currentEpoch) return false
        val folder = folderById(folderId) ?: run {
            pendingPhotoWalks.remove(folderId)
            return false
        }
        if (!folder.sharedPhotoPathActive()) {
            pendingPhotoWalks.remove(folderId)
            return false
        }
        val ps = photoStates.getOrPut(folderId) {
            newPhotoState().apply { pendingInitialRange = RangeSpec.none() }
        }
        val changed = ps.applyWalkAndProbes(
            treeUri = walk.treeUri,
            canonicalPath = walk.canonicalPath,
            allWalkedFiles = walk.allWalked,
            photoFiles = walk.photoWalked,
            probes = probes,
            completeListing = if (finalChunk) walk.completeListing else false,
            allowRemote = walk.allowRemote,
        )
        for (probe in probes) {
            if (probe.outcome !is PhotoEdgeMetadataResult.Unavailable) {
                walk.completedProbePaths.add(probe.request.relPath)
            }
        }
        var stateChanged = changed
        // The journal is about to be told what is there. What couldn't be read isn't new afterwards.
        // Exception: uncovered software-package photos whose history IS opted in must stay
        // retryable under uncoveredSoftwarePrefixes instead of being permanently held out.
        val hasHistory = photoHistoryIncludesUncovered(folder, ps)
        if (ps.walkPending || !ps.scanCompleted) {
            val unopened = probes
                .filter { it.outcome == PhotoEdgeMetadataResult.Unavailable }
                .map { it.request }
                .filterNot {
                    hasHistory &&
                        SoftwarePackages.pathUnderPrefixesCi(it.relPath, ps.uncoveredSoftwarePrefixes)
                }
            if (ps.holdOutUnread(
                    unopened.map { PreOptInEntry(it.relPath, it.documentId, it.sizeBytes, it.mtimeMs) },
                )
            ) {
                stateChanged = true
            }
            if (finalChunk) {
                val unreadToHold = walk.unreadPhotos.filterNot {
                    hasHistory &&
                        SoftwarePackages.pathUnderPrefixesCi(it, ps.uncoveredSoftwarePrefixes)
                }
                if (ps.holdOutUnread(unreadToHold.map { PreOptInEntry(it) })) stateChanged = true
            }
        }
        if (finalChunk) {
            if (ps.uncoveredSoftwarePrefixes.isNotEmpty() && hasHistory) {
                val settlingPhotoPaths = walk.photoWalked.filter { it.settling }.mapTo(HashSet()) { it.relPath }
                val unprobed = (walk.plannedProbePaths - walk.completedProbePaths) + settlingPhotoPaths + walk.unreadPhotos
                if (ps.completeUncoveredSoftwarePrefixes(
                        blockedPrefixes = walk.blockedPrefixes,
                        unprobedPaths = unprobed,
                        existingCandidateIdsBefore = walk.existingCandidateIdsBefore,
                    )
                ) {
                    stateChanged = true
                }
            }
            pendingPhotoWalks.remove(folderId)
            // It waits for a look, not a complete one: part of a folder may never be readable.
            if (ps.walkPending) {
                ps.walkPending = false
                stateChanged = true
            }
        }
        if (stateChanged) {
            savePhotoState(folderId)
        }
        return stateChanged
    }

    fun notePhotoSettleHold(
        folderId: String,
        settleAtMs: Long,
        expectedEpoch: Long? = null,
        appPaused: Boolean = false,
        wantedItem: CollectionWantedItem? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused, requirePixelDelivery = true, wantedItem = wantedItem)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        val prev = ps.settleHoldUntilMs
        if (prev == null || settleAtMs > prev) {
            ps.settleHoldUntilMs = settleAtMs
        }
        return true
    }

    fun clearPhotoSettleHold(folderId: String, expectedEpoch: Long? = null): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.settleHoldUntilMs = null
        return true
    }

    fun nextPhotoSettleDelayMs(): Long? {
        val nowMs = clock.nowMs()
        var best: Long? = null
        val it = photoSettlingDeadlinesMs.entries.iterator()
        while (it.hasNext()) {
            val (folderId, deadline) = it.next()
            val f = folderById(folderId)
            if (f == null || (f.mode != FolderMode.ON && f.mode != FolderMode.PAUSED)) {
                it.remove()
                continue
            }
            val rem = (deadline - nowMs).coerceAtLeast(1L)
            if (best == null || rem < best) best = rem
        }
        for (f in folders) {
            if (f.mode != FolderMode.ON && f.mode != FolderMode.PAUSED) continue
            val ps = photoStates[f.id] ?: continue
            val holdUntil = ps.settleHoldUntilMs ?: continue
            if (ps.pendingWanted.values.none(ps::isEligible) || nowMs >= holdUntil) {
                ps.settleHoldUntilMs = null
                continue
            }
            val rem = (holdUntil - nowMs).coerceAtLeast(1L)
            if (best == null || rem < best) best = rem
        }
        return best
    }

    // ── Shared folder-photo network sync hooks ──────────────────────────────

    fun pendingPhotoTurnOffs(): List<String> = pendingPhotoTurnOffs.toList()

    fun hasPendingPhotoTurnOffs(): Boolean = pendingPhotoTurnOffs.isNotEmpty()

    fun markPhotoTurnOffCompleted(folderId: String, expectedEpoch: Long? = null): Boolean {
        if (expectedEpoch != null && photoAuthEpoch(folderId) != expectedEpoch) return false
        if (pendingPhotoTurnOffs.remove(folderId)) {
            photoStates[folderId]?.let { ps ->
                ps.resetForTurnOffCompleted()
                savePhotoState(folderId)
            }
            save()
            return true
        }
        return false
    }

    fun photoSyncFolderIds(): List<String> = folders
        .filter { f ->
            f.sharedPhotoPathActive() && (f.mode == FolderMode.ON || f.mode == FolderMode.PAUSED)
        }
        .map { it.id }

    fun hasPendingPhotoSyncWork(appPaused: Boolean): Boolean {
        if (journalSupportsFolderPhotos == false) return false
        if (pendingPhotoTurnOffs.isNotEmpty()) return true
        val nowMs = clock.nowMs()
        for (f in folders) {
            if (!f.sharedPhotoPathLocal() || f.id in unreadPhotos) continue
            if (f.mode != FolderMode.ON && f.mode != FolderMode.PAUSED) continue
            if (f.id in softwarePackagesRechecking) continue
            val activeUnpaused = f.mode == FolderMode.ON && !appPaused
            val ps = photoStates[f.id]
            if (ps == null) {
                if (activeUnpaused) return true
                continue
            }
            if (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs) continue
            val (accessState, attentionCode, _) = accessTripleFor(f.attention)
            val desired = accessState to attentionCode
            val accessChanged = when (val prev = ps.lastReportedAccess) {
                null -> attentionCode != null
                else -> prev != desired
            }
            if (accessChanged) return true
            if (f.attention != null) continue
            if (ps.scanCompleted && ps.runtimeCollection == null) return true
            if (ps.scanCompleted && !ps.needsFullScan && ps.hasPendingConfigure()) return true
            if (!activeUnpaused) continue
            // Its photos wait for the journal to be asked how they go.
            if (f.holdsPhotos()) return true
            if (f.id in pendingPhotoWalks) return true
            if (ps.needsFullScan && ps.uncoveredSoftwarePrefixes.isEmpty() &&
                (ps.bootstrapZeroScanPending || !ps.walkPending)
            ) return true
            if (ps.buildPendingChanges(f.id, f.lastWalkComplete, photoChangesChunkLimit).isNotEmpty()) return true
            if (!ps.journalPaused &&
                ps.lastStatus?.state != PhotoCollectionState.OFF &&
                ps.pendingWanted.values.any(ps::isEligible)
            ) {
                val holdUntil = ps.settleHoldUntilMs
                if (holdUntil == null || nowMs >= holdUntil) return true
            }
        }
        return false
    }

    private fun accessTripleFor(attention: FolderAttention?): Triple<String, String?, String?> = when (attention) {
        FolderAttention.PERMISSION_LOST -> Triple(
            "revoked",
            "grant_lost",
            "Folder access permission was revoked",
        )
        FolderAttention.MISSING -> Triple(
            "unavailable",
            "folder_missing",
            "Watched folder is missing",
        )
        FolderAttention.UNREADABLE -> Triple(
            "unavailable",
            "folder_unreadable",
            "Watched folder could not be read",
        )
        null -> Triple("authorized", null, null)
    }

    fun nextPhotoStatusReport(
        folderId: String,
        deviceName: String,
        appPaused: Boolean,
    ): FolderPhotoStatusRequest? {
        val folder = folderById(folderId) ?: return null
        if (!folder.sharedPhotoPathActive()) return null
        val ps = photoStates[folderId] ?: return null
        val nowMs = clock.nowMs()
        if (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs) return null

        val (accessState, attentionCode, attentionDetail) = accessTripleFor(folder.attention)
        val desired = accessState to attentionCode
        val accessChanged = when (val prev = ps.lastReportedAccess) {
            null -> attentionCode != null
            else -> prev != desired
        }
        val needsHydration = ps.scanCompleted && ps.runtimeCollection == null
        val needsStatusRefresh = ps.statusRefreshPending
        if (!accessChanged && !needsHydration && !needsStatusRefresh) return null

        return FolderPhotoStatusRequest(
            folderId = folder.id,
            displayName = folder.name,
            deviceName = deviceName,
            deviceKind = ANDROID_DEVICE_KIND,
            accessState = accessState,
            attentionCode = attentionCode,
            attentionDetail = attentionDetail,
            waitingCount = ps.waitingCount(),
            scanPaused = folder.mode == FolderMode.PAUSED || appPaused,
            sourceEnabled = true,
            recognizedExport = ps.recognizedExport,
        )
    }

    fun markPhotoStatusReported(
        folderId: String,
        accessState: String,
        attentionCode: String?,
        status: PhotoCollectionStatus,
        expectedEpoch: Long? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.lastReportedAccess = accessState to attentionCode
        ps.retryAfterMs = null
        val prevHistory = ps.historyOptedIn
        val prevAwaiting = ps.awaitingInitialRange
        ps.hydrateStatus(status)
        if (ps.historyOptedIn != prevHistory || ps.awaitingInitialRange != prevAwaiting) {
            savePhotoState(folderId)
        }
        return true
    }

    fun nextPhotoInitialSeedReconcileProbe(
        folderId: String,
        appPaused: Boolean = false,
    ): FolderPhotoStatusProbeRequest? {
        val folder = folderById(folderId) ?: return null
        if (!folder.sharedPhotoPathActive() || folder.mode != FolderMode.ON || appPaused || folder.attention != null) return null
        val ps = photoStates[folderId] ?: return null
        if (!ps.bootstrapZeroScanPending &&
            (folderId in pendingPhotoWalks || ps.walkPending)
        ) {
            return null
        }
        val nowMs = clock.nowMs()
        if (!ps.needsFullScan || (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs)) return null
        if (ps.initialSeedState != InitialSetupSeedState.RECONCILE) return null
        return FolderPhotoStatusProbeRequest(folderId = folder.id)
    }

    fun reconcilePhotoInitialSeed(
        folderId: String,
        status: PhotoCollectionStatus,
        expectedEpoch: Long? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        if (ps.initialSeedState != InitialSetupSeedState.RECONCILE) return true
        val neverSetUp = status.state == PhotoCollectionState.READY_TO_SET_UP &&
            status.substate == "never_set_up"
        val prevSeedState = ps.initialSeedState
        ps.initialSeedState = if (neverSetUp) {
            InitialSetupSeedState.PENDING
        } else {
            InitialSetupSeedState.NONE
        }
        if (!savePhotoState(folderId)) {
            ps.initialSeedState = prevSeedState
            return false
        }
        if (!neverSetUp) {
            ps.hydrateStatus(status)
        }
        ps.retryAfterMs = null
        return true
    }

    fun nextPhotoFullScanPlanOutcome(
        folderId: String,
        deviceName: String,
        consumeActivation: Boolean = false,
        appPaused: Boolean = false,
    ): PhotoFullScanPlanOutcome {
        val folder = folderById(folderId) ?: return PhotoFullScanPlanOutcome.NoWork
        if (!folder.sharedPhotoPathActive() || folder.mode != FolderMode.ON || appPaused || folder.attention != null) {
            return PhotoFullScanPlanOutcome.NoWork
        }
        if (folderId in softwarePackagesRechecking) {
            return PhotoFullScanPlanOutcome.NoWork
        }
        val ps = photoStates[folderId] ?: return PhotoFullScanPlanOutcome.NoWork
        if (ps.uncoveredSoftwarePrefixes.isNotEmpty()) {
            return PhotoFullScanPlanOutcome.NoWork
        }
        if (!ps.bootstrapZeroScanPending &&
            (folderId in pendingPhotoWalks || ps.walkPending)
        ) {
            return PhotoFullScanPlanOutcome.NoWork
        }
        val nowMs = clock.nowMs()
        if (!ps.needsFullScan || (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs)) {
            return PhotoFullScanPlanOutcome.NoWork
        }
        val scanId = "scan-${folder.id}-$nowMs"
        val wasBootstrap = ps.bootstrapZeroScanPending
        val removedSnapshot = ps.pendingRemovedIds.toHashSet()
        val scanVersion = ps.scanVersion
        val activateThisScan = ps.activateNextScan
        val hasInitialSeedFields = folder.keepsOriginals() || folder.facet != null
        val seedInitialThisScan = ps.initialSeedState == InitialSetupSeedState.PENDING && hasInitialSeedFields
        val nextSeedState = when {
            ps.initialSeedState == InitialSetupSeedState.PENDING && hasInitialSeedFields -> InitialSetupSeedState.RECONCILE
            ps.initialSeedState == InitialSetupSeedState.PENDING -> InitialSetupSeedState.NONE
            else -> ps.initialSeedState
        }
        val seedTransition = nextSeedState != ps.initialSeedState
        if (consumeActivation && (activateThisScan || seedTransition)) {
            // One-shot activation and initial-seed transitions MUST be durably persisted BEFORE
            // scan/start hits the wire so a lost reply after journal acceptance can never replay
            // activate=true over a later Sources turn-off or replay initial keep_originals/facet
            // over later Sources edits (even on 15.9.0 journals). If persisting fails, restore
            // in-memory state, suppress the scan/start request, and let the caller retry later.
            val prevActivate = ps.activateNextScan
            val prevSeedState = ps.initialSeedState
            ps.activateNextScan = false
            ps.initialSeedState = nextSeedState
            if (!savePhotoState(folderId)) {
                ps.activateNextScan = prevActivate
                ps.initialSeedState = prevSeedState
                return PhotoFullScanPlanOutcome.PersistenceFailed
            }
        }
        val (start, batches, finish) = ps.buildFullScan(
            folderId = folder.id,
            scanId = scanId,
            displayName = folder.name,
            deviceName = deviceName,
            deviceKind = ANDROID_DEVICE_KIND,
            interpretation = folder.effectivePhotoInterpretation(),
            keepOriginals = if (seedInitialThisScan && folder.keepsOriginals()) true else null,
            facet = if (seedInitialThisScan) folder.facet?.name else null,
            activate = activateThisScan,
        )
        val sentCandidates = batches.flatMap { it.candidates }
        return PhotoFullScanPlanOutcome.Ready(
            PhotoFullScanPlan(
                start = start,
                batches = batches,
                finish = finish,
                sentCandidates = sentCandidates,
                wasBootstrap = wasBootstrap,
                removedIdsSnapshot = removedSnapshot,
                scanVersion = scanVersion,
            ),
        )
    }

    fun nextPhotoFullScanPlan(
        folderId: String,
        deviceName: String,
        consumeActivation: Boolean = false,
        appPaused: Boolean = false,
    ): PhotoFullScanPlan? =
        (nextPhotoFullScanPlanOutcome(folderId, deviceName, consumeActivation, appPaused) as? PhotoFullScanPlanOutcome.Ready)?.plan

    fun nextPhotoFullScan(
        folderId: String,
        deviceName: String,
        appPaused: Boolean = false,
    ): Triple<FolderPhotoScanStartRequest, List<FolderPhotoScanBatchRequest>, FolderPhotoScanFinishRequest>? {
        val plan = nextPhotoFullScanPlan(folderId, deviceName, appPaused = appPaused) ?: return null
        return Triple(plan.start, plan.batches, plan.finish)
    }

    fun hydratePhotoCollection(
        folderId: String,
        collection: PhotoCollectionRef,
        expectedEpoch: Long? = null,
        plan: PhotoFullScanPlan? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.hydrateCollection(collection)
        var stateChanged = false
        if (plan != null && ps.scanVersion == plan.scanVersion) {
            if (plan.start.activate && ps.activateNextScan) {
                ps.activateNextScan = false
                stateChanged = true
            }
            if (ps.initialSeedState != InitialSetupSeedState.NONE) {
                ps.initialSeedState = InitialSetupSeedState.NONE
                stateChanged = true
            }
        }
        if (stateChanged) {
            savePhotoState(folderId)
        }
        return true
    }

    fun markPhotoFullScanCompleted(
        folderId: String,
        status: PhotoCollectionStatus,
        expectedEpoch: Long? = null,
        plan: PhotoFullScanPlan? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        val preserveNeedsFullScan = plan != null && ps.scanVersion != plan.scanVersion
        ps.markFullScanCompleted(
            status = status,
            sentCandidates = plan?.sentCandidates,
            sentWasBootstrap = plan?.wasBootstrap,
            sentRemovedIds = plan?.removedIdsSnapshot,
            preserveNeedsFullScan = preserveNeedsFullScan,
        )
        ps.retryAfterMs = null
        ps.lastReportedAccess = "authorized" to null
        savePhotoState(folderId)
        return true
    }

    fun markPhotoScanRestart(folderId: String, expectedEpoch: Long? = null): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.needsFullScan = true
        ps.retryAfterMs = null
        ps.scanVersion += 1L
        savePhotoState(folderId)
        return true
    }

    fun markPhotoRetryBackoff(folderId: String, expectedEpoch: Long? = null): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.retryAfterMs = clock.nowMs() + PHOTO_RETRY_BACKOFF_MS
        return true
    }

    fun nextPhotoConfigurePlan(
        folderId: String,
        @Suppress("UNUSED_PARAMETER") appPaused: Boolean,
    ): PhotoConfigurePlan? {
        val folder = folderById(folderId) ?: return null
        if (!folder.sharedPhotoPathActive() || folder.attention != null) return null
        val ps = photoStates[folderId] ?: return null
        val nowMs = clock.nowMs()
        if (!ps.scanCompleted || ps.needsFullScan || !ps.hasPendingConfigure() ||
            (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs)
        ) {
            return null
        }
        val wireWiden = ps.pendingWidenRange
        val wireRange = if (wireWiden == null) ps.pendingRange else null
        val wireInitial = if (wireWiden == null && wireRange == null) {
            ps.pendingInitialRange?.takeIf { it == RangeSpec.none() }
        } else {
            null
        }
        val wireInterpretation = if (ps.interpretationDirty) folder.effectivePhotoInterpretation() else null
        val wireKeepOriginals = if (ps.keepOriginalsDirty) folder.keepsOriginals() else null
        val wirePaused = if (ps.pauseDirty) (folder.mode == FolderMode.PAUSED) else null
        val wireFacet = if (ps.facetDirty) folder.facet?.name else null
        val wireClearFacet = ps.facetDirty && folder.facet == null
        if (wireWiden == null &&
            wireRange == null &&
            wireInitial == null &&
            wireInterpretation == null &&
            wireKeepOriginals == null &&
            wirePaused == null &&
            wireFacet == null &&
            !wireClearFacet
        ) {
            return null
        }
        val request = FolderPhotoConfigureRequest(
            folderId = folder.id,
            displayName = null,
            interpretation = wireInterpretation,
            keepOriginals = wireKeepOriginals,
            initialRange = wireInitial,
            range = wireRange,
            widenRange = wireWiden,
            paused = wirePaused,
            turnOff = false,
            facet = wireFacet,
            clearFacet = wireClearFacet,
        )
        return PhotoConfigurePlan(
            request = request,
            interpretationVersion = ps.interpretationVersion,
            keepOriginalsVersion = ps.keepOriginalsVersion,
            pauseVersion = ps.pauseVersion,
            facetVersion = ps.facetVersion,
        )
    }

    fun nextPhotoConfigure(folderId: String, appPaused: Boolean): FolderPhotoConfigureRequest? =
        nextPhotoConfigurePlan(folderId, appPaused)?.request

    fun markPhotoConfigureApplied(
        folderId: String,
        status: PhotoCollectionStatus,
        expectedEpoch: Long? = null,
        plan: PhotoConfigurePlan? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        if (plan != null) {
            if (ps.pendingInitialRange == plan.request.initialRange) {
                ps.pendingInitialRange = null
            }
            if (ps.pendingRange == plan.request.range) {
                ps.pendingRange = null
            }
            if (ps.pendingWidenRange == plan.request.widenRange) {
                ps.pendingWidenRange = null
            }
            if (plan.request.interpretation != null && ps.interpretationVersion == plan.interpretationVersion) {
                ps.interpretationDirty = false
            }
            if (plan.request.keepOriginals != null && ps.keepOriginalsVersion == plan.keepOriginalsVersion) {
                ps.keepOriginalsDirty = false
            }
            if (plan.request.paused != null && ps.pauseVersion == plan.pauseVersion) {
                ps.pauseDirty = false
            }
            if ((plan.request.facet != null || plan.request.clearFacet) && ps.facetVersion == plan.facetVersion) {
                ps.facetDirty = false
            }
        } else {
            ps.pendingInitialRange = null
            ps.pendingRange = null
            ps.pendingWidenRange = null
            ps.interpretationDirty = false
            ps.keepOriginalsDirty = false
            ps.pauseDirty = false
            ps.facetDirty = false
        }
        ps.retryAfterMs = null
        ps.hydrateStatus(status)
        savePhotoState(folderId)
        return true
    }

    fun nextPhotoChanges(
        folderId: String,
        appPaused: Boolean = false,
    ): List<FolderPhotoScanChangesRequest> {
        val folder = folderById(folderId) ?: return emptyList()
        if (!folder.sharedPhotoPathActive() || folder.mode != FolderMode.ON || appPaused || folder.attention != null) {
            return emptyList()
        }
        if (folderId in softwarePackagesRechecking) {
            return emptyList()
        }
        val ps = photoStates[folderId] ?: return emptyList()
        val nowMs = clock.nowMs()
        if (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs) return emptyList()
        return ps.buildPendingChanges(folderId, folder.lastWalkComplete, photoChangesChunkLimit)
    }

    fun markPhotoChangesApplied(
        folderId: String,
        req: FolderPhotoScanChangesRequest,
        status: PhotoCollectionStatus,
        expectedEpoch: Long? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.markChangesApplied(req, status)
        ps.retryAfterMs = null
        savePhotoState(folderId)
        return true
    }

    fun canPollPhotoWanted(folderId: String, appPaused: Boolean): Boolean {
        val epoch = photoAuthEpoch(folderId)
        if (!isPhotoPassAuthorized(folderId, epoch, appPaused, requirePixelDelivery = true)) return false
        val ps = photoStates[folderId] ?: return false
        val nowMs = clock.nowMs()
        return ps.retryAfterMs == null || ps.retryAfterMs!! <= nowMs
    }

    fun recordPhotoWanted(
        folderId: String,
        collection: PhotoCollectionRef,
        wanted: List<CollectionWantedItem>,
        expectedEpoch: Long? = null,
        appPaused: Boolean = false,
        paused: Boolean = false,
        backpressured: Boolean = false,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused, requirePixelDelivery = true)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.recordWantedBatch(collection, wanted, paused = paused, backpressured = backpressured)
        savePhotoState(folderId)
        return true
    }

    fun photoWantedPrepContext(folderId: String, appPaused: Boolean): PhotoWantedPrepContext? {
        val epoch = photoAuthEpoch(folderId)
        if (!isPhotoPassAuthorized(folderId, epoch, appPaused, requirePixelDelivery = false)) return null
        val folder = folderById(folderId) ?: return null
        if (folder.mode != FolderMode.ON || appPaused || folderId in softwarePackagesRechecking) return null
        val ps = photoStates[folderId] ?: return null
        val nowMs = clock.nowMs()
        if (ps.pendingWanted.values.none(ps::isEligible) ||
            !ps.scanCompleted ||
            ps.needsFullScan ||
            ps.hasPendingConfigure() ||
            ps.journalPaused ||
            ps.lastStatus?.state == PhotoCollectionState.OFF ||
            (ps.retryAfterMs != null && ps.retryAfterMs!! > nowMs)
        ) {
            return null
        }
        return PhotoWantedPrepContext(
            folderId = folder.id,
            treeUri = folder.treeUri,
            allowRemote = folder.readsRemoteContents(),
            folderHealthy = folder.attention == null,
            photoState = ps.deepCopy(),
            items = ps.pendingWanted.values.filter(ps::isEligible).map { it.item },
            photoSettleMs = photoSettleMs,
            authEpoch = epoch,
        )
    }

    fun markPhotoRevisionChanged(
        folderId: String,
        candidateId: String,
        currentRevision: String?,
        expectedEpoch: Long? = null,
        appPaused: Boolean = false,
        wantedItem: CollectionWantedItem? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused, requirePixelDelivery = true, wantedItem = wantedItem)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        if (ps.noteRevisionChanged(candidateId, currentRevision)) {
            savePhotoState(folderId)
        }
        return true
    }

    /** Validates a `source="folder"` `metadata_ack`. NEVER releases any entry from `pendingWanted`. */
    fun applyPhotoMetadataAck(folderId: String, ack: MetadataAck): Result<Unit> {
        val ps = photoStates[folderId] ?: return runCatching { ack.validate() }
        return ps.applyMetadataAck(ack)
    }

    /** Applies a verified `PixelReceiptAck` from `POST /app/devices/ingest` (`source = "photos"`). */
    fun applyPhotoReceiptAck(
        folderId: String,
        ack: PixelReceiptAck,
        expectedEpoch: Long? = null,
        expectedCollection: PhotoCollectionRef? = null,
        expectedCandidateId: String? = null,
        expectedWantedRevision: String? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        val released = ps.applyPixelReceiptAck(
            ack = ack,
            expectedCollection = expectedCollection,
            expectedCandidateId = expectedCandidateId,
            expectedWantedRevision = expectedWantedRevision,
        )
        if (released) {
            savePhotoState(folderId)
            val nowMs = clock.nowMs()
            val idx = folders.indexOfFirst { it.id == folderId }
            if (idx >= 0) {
                val f = folders[idx]
                folders[idx] = f.copy(
                    itemsTakenIn = f.itemsTakenIn + 1L,
                    lastTakenInMs = nowMs,
                )
                save()
            }
        }
        return released
    }

    fun releasePhotoWantedNotWanted(
        folderId: String,
        candidateId: String,
        wantedRevision: String,
        expectedEpoch: Long? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        val released = ps.releaseWantedNotWanted(candidateId, wantedRevision)
        if (released) savePhotoState(folderId)
        return released
    }

    fun releasePhotoWantedAfterNonCopy(
        folderId: String,
        candidateId: String,
        wantedRevision: String,
        status: WantedNonCopyStatus,
        expectedEpoch: Long? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        ps.releaseWantedAfterNonCopy(candidateId, wantedRevision, status)
        savePhotoState(folderId)
        return true
    }

    fun recordPhotoWantedAttention(
        folderId: String,
        candidateId: String,
        wantedRevision: String,
        expectedEpoch: Long? = null,
    ): Boolean {
        if (expectedEpoch != null && !isPhotoPassAuthorized(folderId, expectedEpoch, appPaused = false, requirePixelDelivery = false)) {
            return false
        }
        val ps = photoStates[folderId] ?: return false
        if (ps.pendingWanted[candidateId]?.item?.wantedRevision != wantedRevision) return false
        if (ps.markWantedAttention(candidateId, wantedRevision) && !savePhotoState(folderId)) {
            ps.attentionWantedRevisions.remove(candidateId)
            return false
        }
        return true
    }

    private fun FolderRecord.canDeliverPending(): Boolean =
        mode == FolderMode.ON || (mode == FolderMode.SETTING_UP && !pauseDuringSetup)

    fun waitingSnapshot(): FolderWaitingSnapshot {
        val windowEnds = ArrayList<Long>()
        val heldWindowEnds = ArrayList<Long>()
        var eligiblePhotos = 0
        var heldPhotos = 0
        var hasRefusal = false
        var awaitingSetup = false
        for (f in folders) {
            if (f.mode == FolderMode.OFF) continue
            if (f.mode == FolderMode.SETTING_UP && f.returning) awaitingSetup = true
            if (f.refusedFiles.isNotEmpty()) hasRefusal = true
            val canDeliver = f.canDeliverPending() && f.attention == null
            for (ev in f.pending) {
                if (canDeliver && ev.id !in awaitingClassification) {
                    windowEnds.add(ev.windowEndMs)
                } else {
                    heldWindowEnds.add(ev.windowEndMs)
                }
            }
            val ps = photoStates[f.id]
            if (ps != null && f.sharedPhotoPathLocal() && ps.lastStatus?.state != PhotoCollectionState.OFF) {
                val eligible = ps.eligiblePendingWantedCount()
                if (eligible < ps.pendingWanted.size) hasRefusal = true
                if (f.mode == FolderMode.ON && f.attention == null && !ps.journalPaused) {
                    eligiblePhotos += eligible
                } else {
                    // The journal can have chosen more than it has asked for yet. Its count also keeps photos this
                    // phone said it can't copy, so it is only used while the folder is stopped.
                    heldPhotos += ps.waitingWithoutRefusals(ps.lastStatus?.counts?.waitingOnDevice ?: 0L)
                        .coerceIn(eligible.toLong(), Int.MAX_VALUE.toLong()).toInt()
                }
            }
        }
        return FolderWaitingSnapshot(
            pendingWindowEndMs = windowEnds,
            eligiblePhotoWantedCount = eligiblePhotos,
            heldWindowEndMs = heldWindowEnds,
            heldPhotoWantedCount = heldPhotos,
            hasRefusedItem = hasRefusal,
            awaitingSetup = awaitingSetup,
        )
    }

    fun pendingCount(): Int = folders.sumOf { f ->
        f.pending.size
    }

    fun pendingPhotoWantedCount(): Int = folders.sumOf { f ->
        if (f.sharedPhotoPathLocal() && (f.mode == FolderMode.ON || f.mode == FolderMode.PAUSED)) {
            photoStates[f.id]?.eligiblePendingWantedCount() ?: 0
        } else {
            0
        }
    }

    fun hasReadyDelivery(appPaused: Boolean): Boolean {
        if (appPaused) return false
        val nowMs = clock.nowMs()
        return folders.any { readyChanges(it, nowMs).isNotEmpty() }
    }

    private fun computePhotoUpgradeState(f: FolderRecord, ps: PhotoFolderState?): FolderPhotoUpgradeState {
        if (!f.kinds.photos) return FolderPhotoUpgradeState.NOT_APPLICABLE
        return when (journalSupportsFolderPhotos) {
            false -> FolderPhotoUpgradeState.LEGACY_INLINE_ONLY
            null -> if (f.photoPathOptedIn == true) {
                FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE
            } else {
                FolderPhotoUpgradeState.NOT_APPLICABLE
            }
            true -> when {
                f.photoPathOptedIn == true ->
                    ps?.lastStatus?.upgradeState?.takeUnless { it == FolderPhotoUpgradeState.NOT_APPLICABLE }
                        ?: FolderPhotoUpgradeState.SHARED_PHOTO_PATH_ACTIVE
                f.returning || f.mode != FolderMode.SETTING_UP ->
                    FolderPhotoUpgradeState.PENDING_CHOICE
                else -> FolderPhotoUpgradeState.NOT_APPLICABLE
            }
        }
    }

    fun summaries(appPaused: Boolean): List<FolderSummary> = folders.map { f ->
        val ps = photoStates[f.id]
        val suggested = suggestFolderInterpretation(f.treeUri, f.canonicalPath)
        val activePhotoLocal = f.sharedPhotoPathLocal() && (f.mode == FolderMode.ON || f.mode == FolderMode.PAUSED)
        val deviceCid = ((ps?.runtimeCollection ?: ps?.lastStatus?.collection) as? PhotoCollectionRef.Folder)?.deviceCid
        val scannedCount = maxOf(
            ps?.items?.size?.toLong() ?: 0L,
            ps?.lastStatus?.counts?.scannedTotal ?: 0L,
        )
        val scanning = f.sharedPhotoPathActive() && f.mode == FolderMode.ON && !appPaused && (
            ps == null || !ps.scanCompleted || ps.needsFullScan ||
                f.id in pendingPhotoWalks || ps.walkPending
            )
        val hydratedStatus = ps?.takeIf { it.scanCompleted }
            ?.lastStatus
            ?.takeIf {
                it.state != PhotoCollectionState.OFF &&
                    it.state != PhotoCollectionState.READY_TO_SET_UP
            }
        val effectiveInterpretation = if (ps != null && ps.interpretationDirty) {
            f.effectivePhotoInterpretation()
        } else {
            hydratedStatus?.interpretation ?: f.effectivePhotoInterpretation()
        }
        val effectiveKeepOriginals = if (ps != null && ps.keepOriginalsDirty) {
            f.keepsOriginals()
        } else {
            hydratedStatus?.keepOriginals ?: f.keepsOriginals()
        }
        FolderSummary(
            id = f.id,
            treeUri = f.treeUri,
            name = f.name,
            label = f.label,
            mode = f.mode,
            returning = f.returning,
            kinds = f.kinds,
            facet = f.facet,
            overlap = f.overlap,
            attention = f.attention,
            selectedSpan = f.selectedSpan,
            preview = f.preview,
            backfillDone = f.backfillDone,
            backfillTotal = f.backfillTotal,
            waiting = f.pending.size,
            itemsTakenIn = f.itemsTakenIn,
            lastTakenInMs = f.lastTakenInMs,
            lastCheckedMs = f.lastCheckedMs,
            cantRead = f.cantRead,
            fallbackToDetails = f.fallbackToDetails,
            pausedByApp = appPaused && f.mode == FolderMode.ON,
            photoPathOptedIn = f.photoPathOptedIn == true,
            photoInterpretation = effectiveInterpretation,
            suggestedPhotoInterpretation = suggested,
            keepOriginals = effectiveKeepOriginals,
            photoHistoryOptedIn = f.hasPhotoHistory(),
            photoUpgradeState = computePhotoUpgradeState(f, ps),
            photoStatus = ps?.let { state ->
                state.lastStatus?.let { status ->
                    status.copy(counts = status.counts.copy(
                        waitingOnDevice = state.waitingWithoutRefusals(status.counts.waitingOnDevice),
                    ))
                }
            },
            photoScannedCount = scannedCount,
            photoScanning = scanning,
            photoPendingWantedCount = if (activePhotoLocal) ps?.eligiblePendingWantedCount() ?: 0 else 0,
            photoRecognizedExport = ps?.recognizedExport ?: ps?.lastStatus?.recognizedExport,
            collectionDeviceCid = deviceCid,
            hasHeldOutPhotoHistory = activePhotoLocal && ps?.hasHeldOutPhotoHistory() == true,
            isChoiceUnsaved = f.id in unsavedChoices,
            includeSoftwarePackages = f.includesSoftwarePackages(),
            excludedPackages = f.excludedPackages,
            softwarePackagesRechecking = f.id in softwarePackagesRechecking,
        )
    }

    private fun eventIdFor(
        folderId: String,
        relPath: String,
        verb: ActivityVerb,
        eventMs: Long,
        replacementHash: String? = null,
    ): String {
        val key = "$folderId:$relPath:${verb.wire}:$eventMs"
        return sha256Hex((replacementHash?.let { "$key:$it" } ?: key).toByteArray(Charsets.UTF_8))
    }
}
