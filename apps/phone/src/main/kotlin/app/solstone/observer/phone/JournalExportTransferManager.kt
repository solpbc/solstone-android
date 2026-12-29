// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import android.system.OsConstants
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.rust.ExportDownload
import app.solstone.core.rust.ExportDownload.Decision
import app.solstone.core.identity.PairingGeneration
import app.solstone.platform.work.SyncDrainGate
import app.solstone.platform.work.holdsPairing
import app.solstone.platform.work.openPairedBrowser
import app.solstone.platform.work.syncStores
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigDecimal
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.security.Security
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Destination document owned by an active export download (SAF `Uri` in production, file/memory in tests). */
internal interface ExportDestination {
    val uriString: String
    val displayName: String
    val supportsRandomWrite: Boolean
    fun currentSizeBytes(): Long?
    fun availableSpaceBytesOrNull(): Long? = null
    fun openWriterAt(offset: Long, truncate: Boolean): OutputStream

    /** Opens the stored document for reading, or null when the provider refuses. */
    fun openReader(): InputStream?

    /** Null when the provider's descriptor carries no real size and write time. */
    fun stampOrNull(): DocumentStamp?
    fun deleteCreatedDocument()
}

/** Opened streaming upstream paired with its observed transport (`"local"` or `"relay"`). */
internal data class OpenedExportUpstream(
    val upstream: JournalBrowserUpstream,
    val transport: String,
)

/** Opens a streaming connection to [journal] and no other, independent of `JournalSheet`, until [stop] says so. */
internal fun interface ExportUpstreamOpener {
    fun open(journal: PairingGeneration, stop: () -> Boolean): OpenedExportUpstream
}

/**
 * Abstraction for scheduling the active export loop:
 * - On API 34+ (`Build.VERSION.SDK_INT >= 34`), schedules [ExportDownloadJobService] (UIDT, zero `dataSync` FGS).
 * - On API 26–33 (or when UIDT is unavailable), runs on the app's background daemon executor with an
 *   ordinary progress notification (zero `dataSync` FGS) and persisted resume state.
 */
internal interface ExportExecutionScheduler {
    fun scheduleRun(estimatedRemainingBytes: Long)
    fun onProgressUpdated(snapshot: JournalExportStatusSnapshot, filename: String)
    fun onEnded(snapshot: JournalExportStatusSnapshot)
}

/** Persisted resumable export metadata so pauses or process death on API 26–33 or 34+ resume cleanly. */
internal data class PersistedExportState(
    val exportId: String,
    val downloadPath: String,
    val filename: String,
    val sizeBytes: Long,
    val sha256: String,
    val etag: String,
    val mode: String?,
    val uriString: String,
    val displayName: String,
    val bytesWritten: Long,
    val initialTransport: String?,
    val pauseReason: String,
    val ownsCreatedDocument: Boolean = false,
    /** What the app had put in the document, or null from a version that didn't record it. */
    val written: WrittenPrefix? = null,
    /** The pairing the export was started on, or null from a version that didn't record it. */
    val journal: PairingGeneration? = null,
)

private val SHA256_HEX = Regex("[0-9a-f]{64}")

internal class ExportStateStore(private val file: File) {
    fun save(state: PersistedExportState) {
        runCatching {
            file.parentFile?.mkdirs()
            val payload = toJson(
                linkedMapOf<String, Any?>(
                    "export_id" to state.exportId,
                    "download_path" to state.downloadPath,
                    "filename" to state.filename,
                    "size_bytes" to state.sizeBytes,
                    "sha256" to state.sha256,
                    "etag" to state.etag,
                    "mode" to state.mode,
                    "uri" to state.uriString,
                    "display_name" to state.displayName,
                    "bytes_written" to state.bytesWritten,
                    "initial_transport" to state.initialTransport,
                    "pause_reason" to state.pauseReason,
                    "owns_created_document" to state.ownsCreatedDocument,
                    "written_bytes" to state.written?.bytes,
                    "written_sha256" to state.written?.sha256,
                    "journal_instance" to state.journal?.instanceId,
                    "journal_certificate" to state.journal?.clientCertFingerprint,
                ),
            )
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    fun load(): PersistedExportState? = runCatching {
        if (!file.isFile) return null
        val map = parseJson(file.readText(Charsets.UTF_8)) as? Map<*, *> ?: return null
        val exportId = map["export_id"] as? String ?: return null
        val downloadPath = map["download_path"] as? String ?: return null
        val filename = map["filename"] as? String ?: return null
        val sizeBytes = (map["size_bytes"] as? BigDecimal)?.longValueExact() ?: return null
        val sha256 = map["sha256"] as? String ?: return null
        val etag = map["etag"] as? String ?: return null
        val uriString = map["uri"] as? String ?: return null
        val displayName = map["display_name"] as? String ?: filename
        val bytesWritten = (map["bytes_written"] as? BigDecimal)?.longValueExact() ?: 0L
        val mode = map["mode"] as? String
        val initialTransport = map["initial_transport"] as? String
        val pauseReason = (map["pause_reason"] as? String) ?: "paused"
        val ownsCreatedDocument = (map["owns_created_document"] as? Boolean) ?: false
        val writtenBytes = runCatching { (map["written_bytes"] as? BigDecimal)?.longValueExact() }.getOrNull()
        val writtenSha256 = map["written_sha256"] as? String
        val written = if (writtenBytes != null && writtenSha256 != null &&
            writtenBytes in 0L..sizeBytes && SHA256_HEX.matches(writtenSha256)
        ) {
            WrittenPrefix(writtenBytes, writtenSha256)
        } else {
            null
        }
        val instance = (map["journal_instance"] as? String)?.takeIf(String::isNotEmpty)
        val certificate = (map["journal_certificate"] as? String)?.takeIf(String::isNotEmpty)
        PersistedExportState(
            exportId = exportId,
            downloadPath = downloadPath,
            filename = filename,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            etag = etag,
            mode = mode,
            uriString = uriString,
            displayName = displayName,
            bytesWritten = bytesWritten.coerceIn(0L, sizeBytes),
            initialTransport = initialTransport,
            pauseReason = pauseReason,
            ownsCreatedDocument = ownsCreatedDocument,
            written = written,
            journal = if (instance != null && certificate != null) PairingGeneration(instance, certificate) else null,
        )
    }.getOrNull()

    fun clear() {
        runCatching { file.delete() }
    }
}

/** Android SAF [ExportDestination] streaming directly into a document created via `ACTION_CREATE_DOCUMENT`. */
internal class SafExportDestination(
    private val context: Context,
    private val uri: Uri,
    override val displayName: String,
) : ExportDestination {
    override val uriString: String = uri.toString()

    @Volatile
    private var randomWriteSupported: Boolean = true

    override val supportsRandomWrite: Boolean
        get() = randomWriteSupported

    override fun currentSizeBytes(): Long? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            pfd.statSize.takeIf { it >= 0L }
        }
    }.getOrNull()

    override fun availableSpaceBytesOrNull(): Long? = runCatching {
        // Opening for write just to query capacity may truncate the document.
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val st = Os.fstatvfs(pfd.fileDescriptor)
            when {
                st.f_blocks <= 0L || st.f_frsize <= 0L || st.f_bavail < 0L -> null
                st.f_bavail > Long.MAX_VALUE / st.f_frsize -> Long.MAX_VALUE
                else -> st.f_bavail * st.f_frsize
            }
        }
    }.getOrNull()

    override fun openWriterAt(offset: Long, truncate: Boolean): OutputStream {
        val resolver = context.contentResolver
        if (offset > 0L && !truncate) {
            val rwPfd = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
            if (rwPfd != null) {
                return try {
                    val fos = ParcelFileDescriptor.AutoCloseOutputStream(rwPfd)
                    requireExportSize(fos.channel.size(), offset)
                    fos.channel.position(offset)
                    fos
                } catch (e: Throwable) {
                    runCatching { rwPfd.close() }
                    if (e is ExportDocumentChanged) throw e
                    randomWriteSupported = false
                    throw IOException("SAF provider does not support seekable write", e)
                }
            }
            randomWriteSupported = false
            throw IOException("SAF provider rejected rw mode for resume")
        }
        val mode = if (truncate) "wt" else "w"
        val pfd = runCatching { resolver.openFileDescriptor(uri, mode) }.getOrNull()
            ?: resolver.openFileDescriptor(uri, "w")
            ?: throw IOException("Could not open SAF document for writing")
        return ParcelFileDescriptor.AutoCloseOutputStream(pfd)
    }

    override fun openReader(): InputStream? = context.contentResolver.openInputStream(uri)

    /**
     * Read from the descriptor, not the provider's modified-time column: some providers set that
     * column a while after a writer closes, so it can move with no change to the document.
     */
    override fun stampOrNull(): DocumentStamp? = runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val stat = Os.fstat(pfd.fileDescriptor)
            if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_mtime <= 0L) return@use null
            val nanos = if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else 0L
            DocumentStamp(stat.st_size, "${stat.st_mtime}.$nanos")
        }
    }.getOrNull()

    override fun deleteCreatedDocument() {
        runCatching {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        }
    }

    companion object {
        fun queryDisplayName(context: Context, uri: Uri, fallback: String): String {
            return runCatching {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        cursor.getString(0)?.takeIf { it.isNotBlank() }
                    } else {
                        null
                    }
                }
            }.getOrNull() ?: fallback
        }
    }
}

/**
 * App-scoped manager owning native Android journal export downloads.
 *
 * - Runs completely independent of `JournalSheet` lifecycle.
 * - Streams directly into the owner's chosen SAF document (`ACTION_CREATE_DOCUMENT`) with zero app-sandbox double copy.
 * - Resumes interrupted transfers over `Range` + `If-Range` when the SAF descriptor supports `"rw"` seeking.
 * - Verifies saved files on disk. A matching stream alone permits only an unverified handoff.
 * - Uses API 34+ UIDT [ExportDownloadJobService] on Android 14+ and an ordinary in-process background executor
 *   with persisted resume state on API 26–33 (zero `dataSync` foreground service anywhere).
 */
internal class JournalExportTransferManager(
    private val upstreamOpener: ExportUpstreamOpener,
    /** Whether the phone still holds a pairing, or null when it can't tell yet. Never asked under [lock]. */
    private val holds: (PairingGeneration) -> Boolean?,
    private val spaceProbe: () -> Long?,
    private val destinationReopener: (uriString: String, displayName: String) -> ExportDestination?,
    private val stateStore: ExportStateStore,
    private val drainClosed: () -> Boolean = { SyncDrainGate.closed() },
    private val scheduleCleanup: (Runnable) -> Unit = { AndroidExportExecutionScheduler.executeCleanup(it) },
    private val schedulerFactory: (JournalExportTransferManager) -> ExportExecutionScheduler,
) {
    private class ActiveTransfer(
        val request: JournalExportStartRequest,
        val journal: PairingGeneration,
        val destination: ExportDestination,
        var initialTransport: String?,
        var bytesWritten: Long,
        val ownsCreatedDocument: Boolean,
        /** What this app is known to have put in the document. Read and set under the lock. */
        var written: WrittenPrefix = WrittenPrefix.NONE,
        var freshSelection: Boolean = false,
        var userPaused: Boolean = false,
        var userCancelled: Boolean = false,
        var activeUpstream: JournalBrowserUpstream? = null,
    ) {
        val hash by lazy(LazyThreadSafetyMode.NONE) { RunningHash() }
    }

    /** SHA-256 over the start of the document, as far as this app has written it. Attempt thread only. */
    internal class RunningHash {
        private val sha = snapshotDigest()
        var bytes = 0L
            private set

        fun update(chunk: ByteArray, offset: Int, length: Int) {
            sha.update(chunk, offset, length)
            bytes += length.toLong()
        }

        fun reset() {
            sha.reset()
            bytes = 0L
        }

        // Finishing the live digest would reset it at every progress reading.
        fun written() = WrittenPrefix(bytes, (sha.clone() as MessageDigest).hex())

        private fun snapshotDigest(): MessageDigest {
            val preferred = sha256()
            if (preferred.canCopy()) return preferred

            // Another installed provider may support copying a running digest.
            for (provider in Security.getProviders()) {
                if (provider == preferred.provider) continue
                val digest = try {
                    MessageDigest.getInstance(preferred.algorithm, provider)
                } catch (_: NoSuchAlgorithmException) {
                    continue
                }
                if (digest.canCopy()) return digest
            }
            throw CloneNotSupportedException()
        }

        private fun MessageDigest.canCopy() = try {
            clone()
            true
        } catch (_: CloneNotSupportedException) {
            false
        }
    }

    private val lock = ReentrantLock()
    private val listeners = CopyOnWriteArrayList<(JournalExportStatusSnapshot) -> Unit>()
    private val loopRunning = AtomicBoolean(false)
    private var active: ActiveTransfer? = null

    /**
     * A paused export saved before exports recorded their journal. It is not shown, resumed or sent
     * until [claimOlderExport] finds the journal that made it.
     */
    private var unclaimed: PersistedExportState? = null

    /** The pairing [snapshot] is about. It outlives [active], because a finished export's status does. */
    private var shownJournal: PairingGeneration? = null
    private val pendingCleanup = mutableMapOf<String, ActiveTransfer>()
    private val deleting = mutableSetOf<String>()
    private var snapshot: JournalExportStatusSnapshot = JournalExportStatusSnapshot.IDLE
    private val scheduler: ExportExecutionScheduler = schedulerFactory(this)

    init {
        restorePersistedPausedIfAny()
    }

    fun addStatusListener(listener: (JournalExportStatusSnapshot) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun currentSnapshot(): JournalExportStatusSnapshot = lock.withLock { snapshot }

    internal fun isLoopRunning(): Boolean = loopRunning.get()

    internal fun rescheduleIfTransferring() {
        val remaining = lock.withLock {
            val cur = active
            if (cur != null && !cur.userCancelled && !cur.userPaused && snapshot.phase == "transferring") {
                (cur.request.sizeBytes - cur.bytesWritten).coerceAtLeast(1L)
            } else {
                0L
            }
        }
        if (remaining > 0L) {
            scheduler.scheduleRun(remaining)
        }
    }

    fun activeFilename(): String? = lock.withLock { active?.request?.filename }

    fun deviceSpaceSnapshot(): Map<String, Any?> = buildMap {
        put("platform", "android")
        spaceProbe()?.let { put("free_bytes", it) }
    }

    fun start(
        request: JournalExportStartRequest,
        journal: PairingGeneration,
        pickDestination: (suggestedFilename: String, onPicked: (ExportDestination?) -> Unit) -> Unit,
        onStarted: (JournalExportStatusSnapshot) -> Unit,
    ) {
        lock.withLock {
            val cur = active
            if (cur != null && cur.request.exportId == request.exportId && cur.journal == journal &&
                (snapshot.phase == "transferring" || snapshot.phase == "verifying")
            ) {
                onStarted(snapshot)
                return
            }
            if (cur != null) {
                cancelActiveLocked(cur)
                active = null
            }
            unclaimed = null
            stateStore.clear()
            shownJournal = journal
            publishLocked(
                JournalExportStatusSnapshot(
                    exportId = request.exportId,
                    phase = "picking",
                    bytesWritten = 0L,
                    totalBytes = request.sizeBytes,
                    mode = request.mode,
                ),
            )
        }

        pickDestination(request.filename) { destination ->
            if (lock.withLock { shownJournal != journal }) {
                // The phone went to another journal while the picker was open.
                if (destination != null && destination.currentSizeBytes() == 0L) destination.deleteCreatedDocument()
                onStarted(JournalExportStatusSnapshot.IDLE)
                return@pickDestination
            }
            if (destination == null) {
                val idle = lock.withLock {
                    publishLocked(JournalExportStatusSnapshot.IDLE)
                    snapshot
                }
                onStarted(idle)
                return@pickDestination
            }

            // The picker wins while cleanup is queued. Once a provider has begun
            // deleting this URI, refuse it until that call has actually returned.
            val blocked = lock.withLock {
                pendingCleanup.remove(destination.uriString)
                if (destination.uriString in deleting) {
                    publishLocked(snapshot.copy(phase = "error", errorCode = "dest_write_failed"))
                    snapshot
                } else {
                    null
                }
            }
            if (blocked != null) {
                onStarted(blocked)
                return@pickDestination
            }
            val pickedSize = destination.currentSizeBytes()
            val ownsCreatedDocument = pickedSize == 0L
            val required = requiredDeviceBytes(request.sizeBytes)
            // Check the picked destination volume's capacity when the provider reports it.
            // Never reject an external SD/USB or cloud provider using internal app-sandbox free space.
            val free = destination.availableSpaceBytesOrNull()
            if (free != null && free < required) {
                if (ownsCreatedDocument) {
                    destination.deleteCreatedDocument()
                }
                val failed = lock.withLock {
                    publishLocked(
                        JournalExportStatusSnapshot(
                            exportId = request.exportId,
                            phase = "error",
                            bytesWritten = 0L,
                            totalBytes = request.sizeBytes,
                            destinationDisplay = destination.displayName,
                            errorCode = "insufficient_device_space",
                            requiredBytes = required,
                            availableBytes = free,
                            mode = request.mode,
                        ),
                    )
                    snapshot
                }
                onStarted(failed)
                return@pickDestination
            }

            val next = lock.withLock {
                val transfer = ActiveTransfer(
                    request = request,
                    journal = journal,
                    destination = destination,
                    initialTransport = null,
                    bytesWritten = 0L,
                    ownsCreatedDocument = ownsCreatedDocument,
                    freshSelection = pickedSize == null,
                )
                active = transfer
                shownJournal = journal
                val transferring = JournalExportStatusSnapshot(
                    exportId = request.exportId,
                    phase = "transferring",
                    bytesWritten = 0L,
                    totalBytes = request.sizeBytes,
                    destinationDisplay = destination.displayName,
                    mode = request.mode,
                )
                publishLocked(transferring)
                persistPausedStateLocked(transfer, "paused")
                transferring
            }
            scheduler.scheduleRun(request.sizeBytes)
            onStarted(next)
        }
    }

    fun pause(exportId: String?, reason: String = "paused"): JournalExportStatusSnapshot =
        pauseCurrent(exportId, reason, null)

    private fun pauseCurrent(exportId: String?, reason: String, expected: ActiveTransfer?): JournalExportStatusSnapshot {
        val paused = lock.withLock {
            val cur = active ?: return snapshot
            if (expected != null && cur !== expected) return snapshot
            if (!exportId.isNullOrEmpty() && cur.request.exportId != exportId) return snapshot
            if (snapshot.phase != "transferring") return snapshot
            cur.userPaused = true
            runCatching { cur.activeUpstream?.close() }
            cur.activeUpstream = null
            persistPausedStateLocked(cur, reason)
            publishLocked(
                JournalExportStatusSnapshot(
                    exportId = cur.request.exportId,
                    phase = "paused",
                    bytesWritten = cur.bytesWritten,
                    totalBytes = cur.request.sizeBytes,
                    transport = snapshot.transport,
                    destinationDisplay = cur.destination.displayName,
                    pauseReason = reason,
                    mode = cur.request.mode,
                ),
            )
            snapshot
        }
        scheduler.onProgressUpdated(paused, activeFilename() ?: "")
        return paused
    }

    fun pauseForOsStop(): JournalExportStatusSnapshot = pause(exportId = null, reason = "paused")

    fun resume(exportId: String?): JournalExportStatusSnapshot {
        val remaining: Long
        val resumed = lock.withLock {
            val cur = active ?: return snapshot
            if (!exportId.isNullOrEmpty() && cur.request.exportId != exportId) return snapshot
            if (snapshot.phase != "paused") return snapshot
            cur.userPaused = false
            cur.userCancelled = false
            // Allow relay continuation once the owner explicitly taps Resume after `relay_switched`.
            if (snapshot.pauseReason == "relay_switched") {
                cur.initialTransport = "relay"
            }
            remaining = (cur.request.sizeBytes - cur.bytesWritten).coerceAtLeast(1L)
            publishLocked(
                JournalExportStatusSnapshot(
                    exportId = cur.request.exportId,
                    phase = "transferring",
                    bytesWritten = cur.bytesWritten,
                    totalBytes = cur.request.sizeBytes,
                    transport = snapshot.transport,
                    destinationDisplay = cur.destination.displayName,
                    mode = cur.request.mode,
                ),
            )
            snapshot
        }
        scheduler.scheduleRun(remaining)
        return resumed
    }

    fun cancel(exportId: String?): JournalExportStatusSnapshot {
        val next = lock.withLock {
            val cur = active
            if (cur != null) {
                if (!exportId.isNullOrEmpty() && cur.request.exportId != exportId) return snapshot
                cancelActiveLocked(cur)
                active = null
            }
            unclaimed?.let {
                if (!exportId.isNullOrEmpty() && it.exportId != exportId) return snapshot
                unclaimed = null
            }
            stateStore.clear()
            publishLocked(JournalExportStatusSnapshot.IDLE)
            snapshot
        }
        scheduler.onEnded(next)
        return next
    }

    /**
     * Ends the export, and forgets how it ended, once the phone no longer holds its pairing. After the
     * owner has [forgotten] one, which can fail to reach storage, not being able to tell means it's gone.
     */
    fun followPairing(forgotten: Boolean = false) {
        val (transfer, journal) = lock.withLock { active to shownJournal }
        if (journal != null && (holds(journal) ?: !forgotten) == false) leaveJournal(transfer, journal)
    }

    /** Ends [transfer], or clears its status when it had already ended, unless another took its place. */
    private fun leaveJournal(transfer: ActiveTransfer?, journal: PairingGeneration) {
        val idle = lock.withLock {
            if (active !== transfer || (transfer == null && shownJournal != journal)) return
            transfer?.let(::cancelActiveLocked)
            active = null
            shownJournal = null
            stateStore.clear()
            publishLocked(JournalExportStatusSnapshot.IDLE)
            snapshot
        }
        scheduler.onEnded(idle)
    }

    /** The status for a page of [journal]. An export of any other journal, or of none known, is not its to see. */
    fun snapshotFor(journal: PairingGeneration?): JournalExportStatusSnapshot = lock.withLock {
        if (journal != null && journal == shownJournal) snapshot else JournalExportStatusSnapshot.IDLE
    }

    /**
     * Asks [page]'s journal, once per call, whether it made the paused export an earlier version saved.
     * If it did, the export is that journal's and shows as paused. If it clearly didn't, the record is
     * dropped and the file stays. Anything less clear changes nothing.
     */
    fun claimOlderExport(page: PageJournal) {
        if (lock.withLock { unclaimed } == null) return
        scheduleCleanup(Runnable {
            val record = lock.withLock { unclaimed } ?: return@Runnable
            val made = runCatching { page.madeExport(record) }.getOrNull() ?: return@Runnable
            lock.withLock {
                if (unclaimed !== record) return@withLock
                unclaimed = null
                if (!made) {
                    stateStore.clear()
                } else if (restoreLocked(record, page.pairing)) {
                    active?.let { persistPausedStateLocked(it, record.pauseReason) }
                    publishLocked(snapshot)
                }
            }
        })
    }

    /**
     * Runs one streaming transfer attempt synchronously on the calling worker thread (either
     * [ExportDownloadJobService] on API 34+ or the in-process daemon executor on API 26–33).
     * Returns `true` only if the system should reschedule later (transient disconnect while not
     * explicitly paused/cancelled); returns `false` on save, user pause, or terminal error.
     */
    fun runTransferAttemptBlocking(): Boolean {
        if (!loopRunning.compareAndSet(false, true)) return false
        try {
            val transfer = lock.withLock {
                val cur = active ?: return false
                if (cur.userPaused || cur.userCancelled) return false
                if (snapshot.phase != "transferring") return false
                cur
            }
            return runAttempt(transfer)
        } finally {
            loopRunning.set(false)
            rescheduleIfTransferring()
        }
    }

    private fun runAttempt(transfer: ActiveTransfer): Boolean {
        try {
            if (drainClosed()) {
                pauseCurrent(null, "paused", transfer)
                return false
            }
            if (holds(transfer.journal) == false) {
                leaveJournal(transfer, transfer.journal)
                return false
            }

            // Measure existing disk bytes on this worker thread (never during init) and ALWAYS
            // consult the live journal before confirming a recovered/resumed full document.
            val measured = transfer.destination.currentSizeBytes()
            // A new write-only selection can accept one full pass. A restored URI
            // of unknown length may already contain a complete document.
            val diskOffset = measured ?: if (transfer.freshSelection) 0L else {
                markDisconnectedPause(transfer, transfer.bytesWritten)
                return false
            }
            // A partial document is only continued from bytes shown to be ours. Anything past
            // them is compared with the journal's own bytes before the first write.
            val isPartial = diskOffset in 1L until transfer.request.sizeBytes
            var proven = WrittenPrefix.NONE
            var provenAt: DocumentStamp? = null
            if (diskOffset == 0L) transfer.hash.reset()
            if (isPartial) {
                val recorded = lock.withLock { transfer.written }
                if (recorded.bytes <= diskOffset) proven = recorded
                val refill = transfer.hash.bytes != proven.bytes
                if (refill) transfer.hash.reset()
                val holds = try {
                    provenAt = transfer.destination.stampOrNull()
                    transfer.destination.holdsPrefix(proven) { buffer, length ->
                        val halted = lock.withLock {
                            active !== transfer || transfer.userPaused || transfer.userCancelled
                        }
                        if (halted || drainClosed()) throw ExportInterruptedException()
                        if (refill) transfer.hash.update(buffer, 0, length)
                    }
                } catch (_: ExportInterruptedException) {
                    if (drainClosed()) pauseCurrent(null, "paused", transfer)
                    return false
                }
                if (holds == null) {
                    markDisconnectedPause(transfer, transfer.bytesWritten)
                    return false
                }
                if (!holds) {
                    finishFailure(transfer, "dest_write_failed", deleteDocument = false)
                    return false
                }
            }
            val download = ExportDownload(
                transfer.request.sizeBytes,
                if (isPartial) proven.bytes else diskOffset,
                transfer.destination.supportsRandomWrite,
                transfer.request.etag,
            )
            val plan = download.decision()
            var resumeOffset = when (plan) {
                Decision.PROBE -> diskOffset - 1
                Decision.RESUME -> proven.bytes
                Decision.FRESH -> 0L
                else -> {
                    markDisconnectedPause(transfer, transfer.bytesWritten)
                    return false
                }
            }
            val isFullDocumentRecovery = plan == Decision.PROBE
            val preserveExistingDocumentOnFailure = isFullDocumentRecovery || !transfer.ownsCreatedDocument

            val opened = try {
                upstreamOpener.open(transfer.journal) {
                    lock.withLock { active !== transfer || transfer.userPaused || transfer.userCancelled }
                }
            } catch (failure: Throwable) {
                val held = holds(transfer.journal)
                if (held == false) {
                    leaveJournal(transfer, transfer.journal)
                } else if (held == true && failure is JournalBrowserIdentityException) {
                    finishFailure(
                        transfer,
                        "export_requester_revoked",
                        deleteDocument = !preserveExistingDocumentOnFailure,
                    )
                } else {
                    markDisconnectedPause(transfer, transfer.bytesWritten)
                }
                return false
            }

            val upstream = opened.upstream
            val transport = opened.transport

            // The pairing can change while a connection opens. Another journal is told nothing.
            val held = holds(transfer.journal)
            if (held != true) {
                runCatching { upstream.close() }
                if (held == false) {
                    leaveJournal(transfer, transfer.journal)
                } else {
                    markDisconnectedPause(transfer, transfer.bytesWritten)
                }
                return false
            }

            var abortedBeforeStream = false
            var shouldPauseForRelay = false
            lock.withLock {
                val cur = active
                if (cur !== transfer || cur.userPaused || cur.userCancelled) {
                    runCatching { upstream.close() }
                    abortedBeforeStream = true
                } else if (cur.initialTransport == null) {
                    cur.initialTransport = transport
                } else if (cur.initialTransport == "local" && transport == "relay") {
                    runCatching { upstream.close() }
                    shouldPauseForRelay = true
                }
            }
            if (abortedBeforeStream) {
                return false
            }
            if (shouldPauseForRelay) {
                pauseCurrent(null, "relay_switched", transfer)
                return false
            }

            lock.withLock {
                val cur = active
                if (cur !== transfer || cur.userPaused || cur.userCancelled) {
                    runCatching { upstream.close() }
                    return false
                }
                cur.activeUpstream = upstream
                cur.bytesWritten = if (isFullDocumentRecovery) diskOffset else resumeOffset
                publishLocked(
                    JournalExportStatusSnapshot(
                        exportId = cur.request.exportId,
                        phase = "transferring",
                        bytesWritten = cur.bytesWritten,
                        totalBytes = cur.request.sizeBytes,
                        transport = transport,
                        destinationDisplay = cur.destination.displayName,
                        mode = cur.request.mode,
                    ),
                )
            }

            val headers = mutableListOf<Pair<String, String>>()
            if (isFullDocumentRecovery) {
                val lastByte = resumeOffset
                headers.add("Range" to "bytes=$lastByte-$lastByte")
                headers.add("If-Range" to transfer.request.etag)
            } else if (resumeOffset > 0L) {
                headers.add("Range" to "bytes=$resumeOffset-")
                headers.add("If-Range" to transfer.request.etag)
            }

            // Until the document's unproven tail has matched, the journal's bytes are compared, not written.
            var comparing: InputStream? = null
            var writer: OutputStream? = null
            var responseStatus = 0
            var bytesWritten = if (isFullDocumentRecovery) diskOffset else resumeOffset
            var errorBody: ByteArrayOutputStream? = null
            var sinkFailureCode: String? = null
            var streamCompleted = false
            val fullPartialProbeMode = isFullDocumentRecovery
            var fullPartialProbeConfirmed = false
            var fullPartialProbeBytes = 0
            val startNs = System.nanoTime()
            var sessionBytes = 0L
            var lastEmitMs = 0L
            var lastPersistBytes = bytesWritten

            // Pause, cancel and replacement all take the connection away, and a resume does not give it
            // back, so an attempt that lost its connection never speaks for the transfer again.
            fun stoppedLocked(): Boolean = active !== transfer || transfer.userPaused ||
                transfer.userCancelled || transfer.activeUpstream !== upstream

            fun requireRunning() {
                if (lock.withLock { stoppedLocked() }) throw ExportInterruptedException()
            }

            /** Records where this attempt got to and lets go of its connection. True when it had been stopped. */
            fun letGo(): Boolean = lock.withLock {
                val stopped = stoppedLocked()
                if (active !== transfer) return@withLock true
                transfer.bytesWritten = bytesWritten
                if (!fullPartialProbeMode) transfer.written = transfer.hash.written()
                if (stopped) {
                    if (!transfer.userCancelled) {
                        persistPausedStateLocked(transfer, snapshot.pauseReason ?: "paused")
                    }
                } else {
                    transfer.activeUpstream = null
                }
                stopped
            }

            fun openForWriting(offset: Long, truncate: Boolean): OutputStream = try {
                transfer.destination.openWriterAt(offset, truncate)
            } catch (e: ExportDocumentChanged) {
                throw e
            } catch (e: Throwable) {
                // A provider may reveal that it cannot seek only on first open.
                if (!truncate && !transfer.destination.supportsRandomWrite) {
                    throw IOException("Cannot resume this document in place", e)
                }
                throw DestinationWriteException(e)
            }

            try {
                upstream.requestStreaming(
                    method = "GET",
                    path = transfer.request.downloadPath,
                    headers = headers,
                    bodySource = null,
                    responseSink = object : BrowserResponseSink {
                        override fun onStatusAndHeaders(
                            status: Int,
                            reason: String,
                            headers: List<Pair<String, String>>,
                        ) {
                            requireRunning()
                            responseStatus = status
                            when (status) {
                                200, 206, 416 -> {
                                    val decision = download.decision(status, headers)
                                    when (decision) {
                                        Decision.VERIFY -> throw FullPartialProbeConfirmedException()
                                        Decision.READ_ONE -> return
                                        Decision.UNCONFIRMED -> throw ExportProtocolFailureException("export_copy_unconfirmed")
                                        Decision.BAD_RANGE, Decision.BAD_VALIDATOR, Decision.UNSATISFIED ->
                                            throw ExportProtocolFailureException("save_failed")
                                        Decision.RESTART, Decision.APPEND -> {
                                            val restart = decision == Decision.RESTART
                                            lock.withLock {
                                                if (stoppedLocked()) throw ExportInterruptedException()
                                                transfer.freshSelection = false
                                            }
                                            val unproven = proven.bytes < diskOffset
                                            if (!unproven && measured != null) {
                                                transfer.destination.requireUnchanged(provenAt, proven)
                                                // Before the hash starts over, so a pause keeps its record.
                                                requireRunning()
                                            }
                                            if (restart) {
                                                resumeOffset = 0L
                                                transfer.hash.reset()
                                            }
                                            bytesWritten = resumeOffset
                                            if (unproven) {
                                                val stored = transfer.destination.openReader()
                                                    ?: throw IOException("Could not read the document back")
                                                comparing = stored
                                                stored.skipFully(resumeOffset)
                                                return
                                            }
                                            writer = openForWriting(resumeOffset, truncate = restart)
                                            if (restart && isPartial) {
                                                // The old record describes bytes that are gone now.
                                                lock.withLock {
                                                    if (!stoppedLocked()) {
                                                        transfer.bytesWritten = 0L
                                                        transfer.written = WrittenPrefix.NONE
                                                        persistPausedStateLocked(transfer, "paused")
                                                    }
                                                }
                                            }
                                        }
                                        else -> throw IOException("Invalid download metadata")
                                    }
                                }
                                401, 403 -> {
                                    sinkFailureCode = "export_requester_revoked"
                                }
                                404 -> {
                                    sinkFailureCode = "export_expired"
                                }
                                410 -> {
                                    errorBody = ByteArrayOutputStream()
                                }
                                else -> {
                                    sinkFailureCode = "save_failed"
                                }
                            }
                        }

                        override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                            if (length <= 0) return
                            if (lock.withLock { stoppedLocked() } || drainClosed()) {
                                throw ExportInterruptedException()
                            }
                            errorBody?.let { buf ->
                                if (buf.size() < 4096) {
                                    buf.write(chunk, offset, minOf(length, 4096 - buf.size()))
                                }
                                return
                            }
                            if (sinkFailureCode != null) return
                            if (fullPartialProbeMode && responseStatus == 206) {
                                if (length > 1 - fullPartialProbeBytes) {
                                    throw ExportProtocolFailureException("export_copy_unconfirmed")
                                }
                                fullPartialProbeBytes += length
                                return
                            }
                            if (writer == null && comparing == null) return
                            if (length.toLong() > transfer.request.sizeBytes - bytesWritten) {
                                throw ExportProtocolFailureException("checksum_mismatch")
                            }
                            var at = offset
                            var left = length
                            comparing?.let { stored ->
                                val known = minOf(left.toLong(), diskOffset - bytesWritten).toInt()
                                if (!stored.holdsNext(chunk, at, known)) throw ExportDocumentChanged()
                                transfer.hash.update(chunk, at, known)
                                bytesWritten += known.toLong()
                                at += known
                                left -= known
                                if (bytesWritten == diskOffset) {
                                    comparing = null
                                    stored.close()
                                    if (!transfer.destination.supportsRandomWrite) {
                                        throw IOException("Cannot resume this document in place")
                                    }
                                    transfer.destination.requireUnchanged(provenAt, transfer.hash.written())
                                    requireRunning()
                                    writer = openForWriting(diskOffset, truncate = false)
                                }
                            }
                            if (left > 0) {
                                try {
                                    writer?.write(chunk, at, left)
                                } catch (e: Throwable) {
                                    throw DestinationWriteException(e, chunk.copyOfRange(at, at + left))
                                }
                                transfer.hash.update(chunk, at, left)
                                bytesWritten += left.toLong()
                            }
                            sessionBytes += length.toLong()
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= 200L || bytesWritten >= transfer.request.sizeBytes) {
                                lastEmitMs = nowMs
                                val elapsedSec = ((System.nanoTime() - startNs).coerceAtLeast(1L)) / 1_000_000_000.0
                                val rate = if (elapsedSec > 0.05) sessionBytes.toDouble() / elapsedSec else null
                                val snap = lock.withLock {
                                    if (active !== transfer) return@withLock null
                                    transfer.bytesWritten = bytesWritten
                                    transfer.written = transfer.hash.written()
                                    // A pause during the write keeps its own state and status.
                                    if (stoppedLocked()) return@withLock null
                                    if (bytesWritten - lastPersistBytes >= 4L * 1024L * 1024L) {
                                        lastPersistBytes = bytesWritten
                                        persistPausedStateLocked(transfer, "paused")
                                    }
                                    publishLocked(
                                        JournalExportStatusSnapshot(
                                            exportId = transfer.request.exportId,
                                            phase = "transferring",
                                            bytesWritten = bytesWritten,
                                            totalBytes = transfer.request.sizeBytes,
                                            rateBytesPerSec = rate,
                                            transport = transport,
                                            destinationDisplay = transfer.destination.displayName,
                                            mode = transfer.request.mode,
                                        ),
                                    )
                                    snapshot
                                }
                                if (snap != null) {
                                    scheduler.onProgressUpdated(snap, transfer.request.filename)
                                }
                            }
                        }

                        override fun onComplete() {
                            if (fullPartialProbeMode && responseStatus == 206) {
                                if (fullPartialProbeBytes == 1) {
                                    fullPartialProbeConfirmed = true
                                    bytesWritten = transfer.request.sizeBytes
                                    streamCompleted = true
                                }
                            } else {
                                streamCompleted = true
                            }
                        }
                    },
                )

                // Flush, sync, and ALWAYS close the destination writer INSIDE the try block so
                // any provider flush/sync/close error fails the transfer AND no descriptor leaks.
                val activeWriter = writer
                writer = null
                try {
                    activeWriter?.finishWriting()
                } catch (e: Throwable) {
                    throw DestinationWriteException(e)
                }
            } catch (_: ExportDocumentChanged) {
                // The provider now contains different bytes. Retire this attempt without
                // deleting the document or offering a destructive retry from zero.
                if (letGo()) return false
                finishFailure(transfer, "dest_write_failed", deleteDocument = false)
                return false
            } catch (_: FullPartialProbeConfirmedException) {
                fullPartialProbeConfirmed = true
                bytesWritten = transfer.request.sizeBytes
                streamCompleted = true
            } catch (_: ExportInterruptedException) {
                runCatching { writer?.flush() }
                runCatching { writer?.close() }
                writer = null
                letGo()
                if (drainClosed() && !transfer.userCancelled) {
                    pauseCurrent(null, "paused", transfer)
                }
                return false
            } catch (e: ExportProtocolFailureException) {
                runCatching { writer?.close() }
                writer = null
                if (letGo()) return false
                finishFailure(
                    transfer,
                    e.code,
                    deleteDocument = !preserveExistingDocumentOnFailure,
                )
                return false
            } catch (e: DestinationWriteException) {
                runCatching { writer?.close() }
                writer = null
                if (letGo()) return false
                val code = if (isDiskSpaceError(e)) "insufficient_device_space" else "dest_write_failed"
                finishFailure(
                    transfer,
                    code,
                    deleteDocument = !preserveExistingDocumentOnFailure,
                    unfinished = e.unfinished,
                )
                return false
            } catch (e: Throwable) {
                runCatching { writer?.flush() }
                runCatching { writer?.close() }
                writer = null
                if (letGo()) return false
                if (e is JournalBrowserIdentityException) {
                    finishFailure(
                        transfer,
                        "export_requester_revoked",
                        deleteDocument = !preserveExistingDocumentOnFailure,
                    )
                    return false
                }
                if (isDiskSpaceError(e)) {
                    finishFailure(
                        transfer,
                        "insufficient_device_space",
                        deleteDocument = !preserveExistingDocumentOnFailure,
                    )
                    return false
                }
                markDisconnectedPause(transfer, bytesWritten)
                return false
            } finally {
                runCatching { comparing?.close() }
                runCatching { writer?.close() }
                runCatching { upstream.close() }
            }

            if (letGo()) return false

            if (responseStatus == 410) {
                val parsed = errorBody?.toByteArray()?.let(::extractErrorCode)
                finishFailure(
                    transfer,
                    parsed ?: "export_invalidated_by_erasure",
                    deleteDocument = !preserveExistingDocumentOnFailure,
                )
                return false
            }
            if (sinkFailureCode != null) {
                finishFailure(
                    transfer,
                    sinkFailureCode!!,
                    deleteDocument = !preserveExistingDocumentOnFailure,
                )
                return false
            }
            if (!streamCompleted || bytesWritten != transfer.request.sizeBytes) {
                markDisconnectedPause(transfer, bytesWritten)
                return false
            }

            // Transition to verifying phase and check SHA-256 against the expected digest.
            val verifyingSnap = lock.withLock {
                if (active !== transfer || transfer.userPaused || transfer.userCancelled) return false
                publishLocked(
                    JournalExportStatusSnapshot(
                        exportId = transfer.request.exportId,
                        phase = "verifying",
                        bytesWritten = bytesWritten,
                        totalBytes = transfer.request.sizeBytes,
                        transport = transport,
                        destinationDisplay = transfer.destination.displayName,
                        mode = transfer.request.mode,
                    ),
                )
                snapshot
            }
            scheduler.onProgressUpdated(verifyingSnap, transfer.request.filename)

            val readBack = transfer.destination.sha256AndSizeOrNull()
            if (readBack != null) {
                val (actualSha, actualSize) = readBack
                if (actualSize != transfer.request.sizeBytes ||
                    !actualSha.equals(transfer.request.sha256, ignoreCase = true)
                ) {
                    finishFailure(
                        transfer,
                        "checksum_mismatch",
                        deleteDocument = !preserveExistingDocumentOnFailure,
                    )
                    return false
                }

                val savedSnap = lock.withLock {
                    if (active !== transfer || transfer.userCancelled) return false
                    active = null
                    stateStore.clear()
                    publishLocked(
                        JournalExportStatusSnapshot(
                            exportId = transfer.request.exportId,
                            phase = "saved",
                            bytesWritten = bytesWritten,
                            totalBytes = transfer.request.sizeBytes,
                            transport = transport,
                            destinationDisplay = transfer.destination.displayName,
                            canReveal = false,
                            verified = true,
                            mode = transfer.request.mode,
                        ),
                    )
                    snapshot
                }
                scheduler.onEnded(savedSnap)
                return false
            }

            // Write-only provider refused read-back: never claim verified=true without reading the
            // stored document back. Report an honest unverified handoff only when a complete
            // single-pass write+flush+close succeeded in this attempt with a matching incoming SHA-256.
            val streamSha = if (!fullPartialProbeConfirmed && resumeOffset == 0L) {
                transfer.hash.written().sha256
            } else {
                null
            }
            if (streamSha == null || !streamSha.equals(transfer.request.sha256, ignoreCase = true)) {
                finishFailure(
                    transfer,
                    "checksum_mismatch",
                    deleteDocument = !preserveExistingDocumentOnFailure,
                )
                return false
            }

            val handedOffSnap = lock.withLock {
                if (active !== transfer || transfer.userCancelled) return false
                active = null
                stateStore.clear()
                publishLocked(
                    JournalExportStatusSnapshot(
                        exportId = transfer.request.exportId,
                        phase = "handed_off",
                        bytesWritten = bytesWritten,
                        totalBytes = transfer.request.sizeBytes,
                        transport = transport,
                        destinationDisplay = transfer.destination.displayName,
                        canReveal = false,
                        verified = false,
                        mode = transfer.request.mode,
                    ),
                )
                snapshot
            }
            scheduler.onEnded(handedOffSnap)
            return false
        } catch (_: CloneNotSupportedException) {
            finishFailure(transfer, "save_failed", deleteDocument = false)
            return false
        }
    }

    private fun markDisconnectedPause(transfer: ActiveTransfer, bytesWritten: Long) {
        val snap = lock.withLock {
            val cur = active ?: return
            if (cur !== transfer || cur.userCancelled || cur.userPaused) return
            cur.bytesWritten = bytesWritten
            persistPausedStateLocked(cur, "disconnected")
            publishLocked(
                JournalExportStatusSnapshot(
                    exportId = transfer.request.exportId,
                    phase = "paused",
                    bytesWritten = bytesWritten,
                    totalBytes = cur.request.sizeBytes,
                    transport = snapshot.transport,
                    destinationDisplay = cur.destination.displayName,
                    pauseReason = "disconnected",
                    mode = cur.request.mode,
                ),
            )
            snapshot
        }
        scheduler.onProgressUpdated(snap, activeFilename() ?: "")
    }

    private fun finishFailure(
        transfer: ActiveTransfer,
        errorCode: String,
        deleteDocument: Boolean = true,
        unfinished: ByteArray = ByteArray(0),
    ) {
        // Reading the document back can take a while, so it happens before the lock.
        val owned = if (deleteDocument && transfer.ownsCreatedDocument) {
            transfer.destination.proveOwned(lock.withLock { transfer.written }, unfinished)
        } else {
            null
        }
        val snap = lock.withLock {
            val cur = active ?: return
            if (cur !== transfer || cur.userPaused || cur.userCancelled) return
            owned?.let(cur.destination::deleteIfUnchanged)
            active = null
            stateStore.clear()
            publishLocked(
                JournalExportStatusSnapshot(
                    exportId = transfer.request.exportId,
                    phase = "error",
                    bytesWritten = 0L,
                    totalBytes = cur.request.sizeBytes,
                    transport = snapshot.transport,
                    destinationDisplay = cur.destination.displayName,
                    errorCode = errorCode,
                    mode = cur.request.mode,
                ),
            )
            snapshot
        }
        scheduler.onEnded(snap)
    }

    private fun cancelActiveLocked(transfer: ActiveTransfer) {
        transfer.userCancelled = true
        runCatching { transfer.activeUpstream?.close() }
        transfer.activeUpstream = null
        val written = transfer.written
        if (!transfer.ownsCreatedDocument || transfer.bytesWritten >= transfer.request.sizeBytes) return
        val destination = transfer.destination
        val uri = destination.uriString
        pendingCleanup[uri] = transfer
        scheduleCleanup(Runnable {
            // Provider I/O must not block the manager lock or notification receiver.
            val owned = destination.proveOwned(written)?.takeIf { it.size == written.bytes }
            val current = lock.withLock {
                if (pendingCleanup[uri] !== transfer) return@withLock false
                pendingCleanup.remove(uri)
                owned != null && deleting.add(uri)
            }
            if (current && owned != null) {
                try {
                    destination.deleteIfUnchanged(owned)
                } finally {
                    lock.withLock { deleting.remove(uri) }
                }
            }
        })
    }

    private fun persistPausedStateLocked(transfer: ActiveTransfer, pauseReason: String) {
        stateStore.save(
            PersistedExportState(
                exportId = transfer.request.exportId,
                downloadPath = transfer.request.downloadPath,
                filename = transfer.request.filename,
                sizeBytes = transfer.request.sizeBytes,
                sha256 = transfer.request.sha256,
                etag = transfer.request.etag,
                mode = transfer.request.mode,
                uriString = transfer.destination.uriString,
                displayName = transfer.destination.displayName,
                bytesWritten = transfer.bytesWritten,
                initialTransport = transfer.initialTransport,
                pauseReason = pauseReason,
                ownsCreatedDocument = transfer.ownsCreatedDocument,
                written = transfer.written,
                journal = transfer.journal,
            ),
        )
    }

    private fun restorePersistedPausedIfAny() {
        val persisted = stateStore.load() ?: return
        lock.withLock {
            if (persisted.journal == null) unclaimed = persisted else restoreLocked(persisted, persisted.journal)
        }
    }

    /** Takes a saved export up again, paused. False, and forgotten, when its document can't be reached. */
    private fun restoreLocked(persisted: PersistedExportState, journal: PairingGeneration): Boolean {
        val dest = destinationReopener(persisted.uriString, persisted.displayName)
        if (dest == null) {
            stateStore.clear()
            return false
        }
        // Keep initialization non-blocking: do not read or hash the SAF destination on the
        // caller/UI/JobService thread. runTransferAttemptBlocking() checks the live disk size
        // and verifies or resumes on its background worker thread.
        val restoredBytes = persisted.bytesWritten.coerceIn(0L, persisted.sizeBytes)
        val transfer = ActiveTransfer(
            request = JournalExportStartRequest(
                exportId = persisted.exportId,
                downloadPath = persisted.downloadPath,
                filename = persisted.filename,
                sizeBytes = persisted.sizeBytes,
                sha256 = persisted.sha256,
                etag = persisted.etag,
                mode = persisted.mode,
            ),
            journal = journal,
            destination = dest,
            initialTransport = persisted.initialTransport,
            bytesWritten = restoredBytes,
            ownsCreatedDocument = persisted.ownsCreatedDocument,
            written = persisted.written ?: WrittenPrefix.NONE,
            userPaused = true,
        )
        active = transfer
        shownJournal = journal
        snapshot = JournalExportStatusSnapshot(
            exportId = persisted.exportId,
            phase = "paused",
            bytesWritten = restoredBytes,
            totalBytes = persisted.sizeBytes,
            destinationDisplay = persisted.displayName,
            pauseReason = persisted.pauseReason,
            mode = persisted.mode,
        )
        return true
    }

    private fun publishLocked(next: JournalExportStatusSnapshot) {
        snapshot = next
        for (listener in listeners) {
            runCatching { listener(next) }
        }
    }

    private class ExportInterruptedException : RuntimeException()

    /** [unfinished] holds the bytes of a failed write, some of which the provider may have kept. */
    private class DestinationWriteException(
        cause: Throwable,
        val unfinished: ByteArray = ByteArray(0),
    ) : IOException(cause.message, cause)
    private class ExportProtocolFailureException(val code: String) : IOException(code)
    private class FullPartialProbeConfirmedException : IOException("full_partial_probe_confirmed")

    companion object {
        private val singleton = AtomicReference<JournalExportTransferManager?>(null)

        internal fun setSingletonForTests(
            override: JournalExportTransferManager?,
        ): JournalExportTransferManager? = singleton.getAndSet(override)

        fun get(context: Context): JournalExportTransferManager {
            val existing = singleton.get()
            if (existing != null) return existing
            val app = context.applicationContext
            val created = JournalExportTransferManager(
                upstreamOpener = { journal, stop ->
                    val opened = syncStores(app).openPairedBrowser(journal, { AgeSignalGate.closed() || stop() })
                    OpenedExportUpstream(opened.upstream, if (opened.isRelay) "relay" else "local")
                },
                holds = { journal -> syncStores(app).holdsPairing(journal) },
                spaceProbe = {
                    runCatching { StatFs(app.filesDir.path).availableBytes }.getOrNull()
                },
                destinationReopener = { uriString, displayName ->
                    runCatching {
                        val uri = Uri.parse(uriString)
                        SafExportDestination(app, uri, displayName)
                    }.getOrNull()
                },
                stateStore = ExportStateStore(File(app.filesDir, "export-download/active.json")),
                schedulerFactory = { manager ->
                    AndroidExportExecutionScheduler(app, manager)
                },
            )
            if (singleton.compareAndSet(null, created)) {
                runCatching {
                    val stores = syncStores(app)
                    // Both deliver what is current first, so an export left by another pairing ends here. Asking
                    // reads storage, so it leaves the caller's thread.
                    val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                    stores.publisher.subscribe { worker.launch { created.followPairing() } }
                    if (stores.keyedEnabled) {
                        val keyed = stores.keyedJournal()
                        var clears = keyed.cleared.value
                        worker.launch {
                            keyed.observed.combine(keyed.cleared) { _, cleared -> cleared }.collect { cleared ->
                                created.followPairing(forgotten = cleared != clears)
                                clears = cleared
                            }
                        }
                    }
                }
                return created
            }
            return singleton.get()!!
        }

        internal fun requiredDeviceBytes(exportSizeBytes: Long): Long {
            val headroom = minOf(64L * 1024L * 1024L, maxOf(1L * 1024L * 1024L, exportSizeBytes / 100L))
            return if (exportSizeBytes > Long.MAX_VALUE - headroom) Long.MAX_VALUE else exportSizeBytes + headroom
        }

        private fun extractErrorCode(bytes: ByteArray): String? = runCatching {
            val obj = parseJson(bytes.toString(Charsets.UTF_8)) as? Map<*, *>
            obj?.get("code") as? String
        }.getOrNull()
    }
}

/**
 * Platform execution scheduler separating Android 14+ (API 34+) UIDT [ExportDownloadJobService]
 * on validated networks from direct in-process execution on API 26–33 or unvalidated local
 * Wi-Fi / LAN networks (where JobScheduler's `NETWORK_TYPE_ANY` constraint requires
 * `INTERNET + VALIDATED` and would otherwise stall direct journal transfers). Zero `dataSync` FGS.
 */
internal class AndroidExportExecutionScheduler(
    private val manager: JournalExportTransferManager,
    private val sdkIntProvider: () -> Int = { Build.VERSION.SDK_INT },
    private val hasValidatedNetwork: () -> Boolean = { true },
    private val scheduleUidt: (Long) -> Boolean,
    private val cancelUidt: () -> Unit,
    private val postFallbackNotification: (JournalExportStatusSnapshot, String) -> Unit,
    private val cancelFallbackNotification: () -> Unit,
    private val runFallback: (Runnable) -> Unit = { fallbackExecutor.execute(it) },
) : ExportExecutionScheduler {
    private val notificationLock = Any()

    constructor(app: Context, manager: JournalExportTransferManager) : this(
        manager = manager,
        sdkIntProvider = { Build.VERSION.SDK_INT },
        hasValidatedNetwork = { ExportDownloadScheduler.hasValidatedNetwork(app) },
        scheduleUidt = { bytes -> ExportDownloadScheduler.scheduleUidtJob(app, bytes) },
        cancelUidt = { ExportDownloadScheduler.cancelJob(app) },
        postFallbackNotification = { snap, name -> ExportDownloadNotification.postStandalone(app, snap, name) },
        cancelFallbackNotification = { ExportDownloadNotification.cancelStandalone(app) },
    )

    override fun scheduleRun(estimatedRemainingBytes: Long) {
        if (sdkIntProvider() >= 34 && hasValidatedNetwork() && scheduleUidt(estimatedRemainingBytes)) {
            synchronized(notificationLock) {
                cancelFallbackNotification()
            }
            return
        }
        // API 26–33, unvalidated local Wi-Fi/LAN, or UIDT unavailable: clear any queued
        // unsatisfied UIDT job (never killing an already-running JobService) and stream on the
        // app's background daemon executor with an ordinary progress notification (never a
        // dataSync FGS) and persisted resume state. If no direct journal is reachable either,
        // runTransferAttemptBlocking() transitions honestly to phase="paused", pauseReason="disconnected".
        if (ExportDownloadJobService.isActive() || manager.isLoopRunning()) {
            return
        }
        cancelUidt()
        runFallback(
            Runnable {
                synchronized(notificationLock) {
                    val snap = manager.currentSnapshot()
                    if (snap.phase == "transferring" || snap.phase == "verifying" || snap.phase == "paused") {
                        postFallbackNotification(snap, manager.activeFilename() ?: "")
                    }
                }
                manager.runTransferAttemptBlocking()
            },
        )
    }

    override fun onProgressUpdated(snapshot: JournalExportStatusSnapshot, filename: String) {
        synchronized(notificationLock) {
            // The status can move on before this gets here. A late one would cover the notification of what
            // replaced it, like a paused export's with its way to resume.
            if (snapshot != manager.currentSnapshot()) return
            if (sdkIntProvider() >= 34 && ExportDownloadJobService.isActive()) {
                ExportDownloadJobService.updateNotificationIfActive(snapshot, filename)
            } else if (snapshot.phase == "transferring" || snapshot.phase == "verifying" || snapshot.phase == "paused") {
                postFallbackNotification(snapshot, filename)
            }
        }
    }

    override fun onEnded(snapshot: JournalExportStatusSnapshot) {
        cancelUidt()
        synchronized(notificationLock) {
            cancelFallbackNotification()
        }
    }

    companion object {
        internal fun executeCleanup(task: Runnable) = fallbackExecutor.execute(task)

        private val fallbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "export-download-bg").apply { isDaemon = true }
        }
    }
}
