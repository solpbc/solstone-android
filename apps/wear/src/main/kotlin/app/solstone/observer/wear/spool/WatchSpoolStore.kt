// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear.spool

import android.content.Context
import app.solstone.core.segment.wireKeys
import app.solstone.core.watch.courier.CodecResult
import app.solstone.core.watch.courier.CourierBundleHeader
import app.solstone.core.watch.courier.CourierFileSource
import app.solstone.core.watch.courier.StagedWatchBundle
import app.solstone.core.watch.courier.TimestampedAudioFrame
import app.solstone.core.watch.courier.WatchBundleReceipt
import app.solstone.core.watch.courier.WatchBundleReceiptRule
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.platform.audio.AacAdtsRemuxer
import app.solstone.platform.audio.AndroidAacAdtsRemuxer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class AdtsScanResult(
    val validFrameCount: Int,
    val validByteCount: Long,
    val exactFileMatch: Boolean,
)

/**
 * Streams [file] through a fixed 16 KiB sliding buffer to count valid ADTS frames and, when
 * [output] is supplied, writes only the valid frames to [output].
 */
internal fun scanAdtsFrames(file: File, output: OutputStream? = null): AdtsScanResult {
    val fileLength = file.length()
    if (!file.isFile || fileLength < 7L) {
        return AdtsScanResult(validFrameCount = 0, validByteCount = 0L, exactFileMatch = false)
    }
    val buffer = ByteArray(16 * 1024)
    var pos = 0
    var len = 0
    var eof = false
    var validFrames = 0
    var validBytes = 0L
    var totalBytesRead = 0L
    var skippedAny = false

    FileInputStream(file).use { fis ->
        fun ensure(needed: Int): Boolean {
            if (len - pos >= needed) return true
            if (eof) return false
            val remaining = len - pos
            if (pos > 0) {
                if (remaining > 0) System.arraycopy(buffer, pos, buffer, 0, remaining)
                pos = 0
                len = remaining
            }
            while (len < needed) {
                val read = fis.read(buffer, len, buffer.size - len)
                if (read == -1) {
                    eof = true
                    break
                }
                len += read
                totalBytesRead += read
            }
            return (len - pos) >= needed
        }

        while (ensure(7)) {
            val b0 = buffer[pos].toInt() and 0xFF
            val b1 = buffer[pos + 1].toInt() and 0xFF
            if (b0 != 0xFF || (b1 and 0xF0) != 0xF0) {
                pos++
                skippedAny = true
                continue
            }
            val b3 = buffer[pos + 3].toInt() and 0xFF
            val b4 = buffer[pos + 4].toInt() and 0xFF
            val b5 = buffer[pos + 5].toInt() and 0xFF
            val frameLength = ((b3 and 0x03) shl 11) or (b4 shl 3) or ((b5 and 0xE0) ushr 5)
            if (frameLength < 7 || frameLength > 8192) {
                pos++
                skippedAny = true
                continue
            }
            if (!ensure(frameLength)) {
                // Truncated trailing bytes: stop and discard the incomplete frame.
                skippedAny = true
                break
            }
            output?.write(buffer, pos, frameLength)
            pos += frameLength
            validFrames++
            validBytes += frameLength
        }
        if (len - pos > 0 || (!eof && ensure(1))) {
            skippedAny = true
        }
    }
    return AdtsScanResult(
        validFrameCount = validFrames,
        validByteCount = validBytes,
        exactFileMatch = validFrames > 0 && !skippedAny && validBytes == totalBytesRead && validBytes == fileLength,
    )
}

class WatchSpoolStore internal constructor(
    private val spoolDir: File,
    private val remuxer: AacAdtsRemuxer? = null,
    val processGeneration: String = PROCESS_GENERATION,
    private val openFrameStream: (File) -> FileOutputStream = { FileOutputStream(it, true) },
    private val syncOpenFrameStream: (FileOutputStream) -> Unit = { it.fd.sync() },
    private val openBundleStream: (File) -> InputStream = ::defaultOpenBundleStream,
    decodeStagedBundle: ((File) -> StagedWatchBundle?)? = null,
    private val openFrameSyncIntervalMs: Long = OPEN_FRAME_SYNC_INTERVAL_MS,
    private val elapsedClock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    constructor(
        spoolDir: File,
        remuxer: AacAdtsRemuxer? = null,
        processGeneration: String = PROCESS_GENERATION,
    ) : this(
        spoolDir = spoolDir,
        remuxer = remuxer,
        processGeneration = processGeneration,
        openFrameStream = { FileOutputStream(it, true) },
        syncOpenFrameStream = { it.fd.sync() },
        openBundleStream = ::defaultOpenBundleStream,
        decodeStagedBundle = null,
        openFrameSyncIntervalMs = OPEN_FRAME_SYNC_INTERVAL_MS,
        elapsedClock = { System.nanoTime() / 1_000_000L },
    )

    private val decodeStagedBundleFn: (File) -> StagedWatchBundle? =
        decodeStagedBundle ?: { file -> (readSavedBundle(file) as? SavedBundle.Ready)?.staged }

    companion object {
        val PROCESS_GENERATION: String = UUID.randomUUID().toString()
        internal const val OPEN_FRAME_SYNC_INTERVAL_MS = 1_000L
        private const val STREAM_BUFFER_SIZE = 8192
        private val BUNDLE_ID_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        private val META_SESSION_ID = Regex(""""sessionId":\s*"([^"]+)"""")
        private val META_OWNER_GEN = Regex(""""ownerGeneration":\s*"([^"]+)"""")
        private val META_UNCLEAN = Regex(""""unclean":\s*(true|false)""")
        private val META_FIRST_EPOCH = Regex(""""firstFrameEpochMs":\s*(\d+)""")
        private val META_ZONE_ID = Regex(""""zoneId":\s*"([^"]+)"""")
        private val META_UTC_OFFSET = Regex(""""utcOffsetSeconds":\s*(-?\d+)""")

        private fun defaultOpenBundleStream(file: File): InputStream =
            BufferedInputStream(FileInputStream(file), STREAM_BUFFER_SIZE)

        private data class BundleFileStamp(
            val size: Long,
            val lastModifiedTime: FileTime,
            val fileKey: Any,
        )

        private data class CachedStagedBundle(
            val stamp: BundleFileStamp,
            val staged: StagedWatchBundle,
        )

        private class SharedState {
            val lock = Any()
            val recovering = mutableSetOf<String>()

            // The live session as this process last published, closed or read it; null until known.
            var liveSession: LiveSession? = null

            // The session whose recording clock is already durable in its metadata.
            var clockWrittenFor: String? = null

            // Active append stream for the live session's raw_frames.adts (kept open across frames).
            var openStreamSessionId: String? = null
            var openStream: FileOutputStream? = null
            var openStreamSyncedOnce: Boolean = false
            var openStreamDirty: Boolean = false
            var unsyncedAudioMs: Long = 0L
            var lastOpenStreamSyncElapsedMs: Long = 0L

            // Stat-validated metadata cache keyed by canonical bundle path.
            val stagedBundleCache = HashMap<String, CachedStagedBundle>()
        }
        private class LiveSession(val id: String?)
        private val states = ConcurrentHashMap<String, SharedState>()

        internal fun decodeStagedBundleFromDisk(bundleFile: File): StagedWatchBundle? {
            if (!bundleFile.exists()) return null
            return (readSavedBundle(bundleFile, ::defaultOpenBundleStream) as? SavedBundle.Ready)?.staged
        }

        private fun readSavedBundle(
            bundleFile: File,
            openStream: (File) -> InputStream,
        ): SavedBundle = try {
            openStream(bundleFile).use { stream ->
                when (val verified = WatchCourierCodec.verifyBundle(stream)) {
                    is CodecResult.Success -> {
                        val header = verified.value.header
                        SavedBundle.Ready(
                            StagedWatchBundle(
                                bundleId = header.bundleId,
                                sha256 = verified.value.bundleSha256,
                                sealGeneration = header.sealGeneration,
                            ),
                        )
                    }
                    is CodecResult.VersionMismatch -> SavedBundle.OtherVersion
                    is CodecResult.Malformed -> SavedBundle.Damaged
                }
            }
        } catch (_: IOException) {
            SavedBundle.Unread
        } catch (_: SecurityException) {
            SavedBundle.Unread
        } catch (_: OutOfMemoryError) {
            SavedBundle.Unread
        }
    }

    private sealed interface SavedBundle {
        data class Ready(val staged: StagedWatchBundle) : SavedBundle
        data object Damaged : SavedBundle
        data object OtherVersion : SavedBundle
        data object Unread : SavedBundle
    }

    internal sealed interface SealFromRawResult {
        data class Sealed(val bundleFile: File) : SealFromRawResult
        data object NoValidAudio : SealFromRawResult
        data object RemuxFailed : SealFromRawResult
    }

    /** A sealed bundle that did not read back. The session's raw audio is still on the watch. */
    class UnreadableSealException : IOException("Sealed watch bundle does not read back")

    constructor(context: Context) : this(
        File(context.filesDir, "wear_spool"),
        AndroidAacAdtsRemuxer(),
        PROCESS_GENERATION,
    )

    private val shared = states.computeIfAbsent(spoolDir.canonicalPath) { SharedState() }

    private val sessionsDir = File(spoolDir, "sessions")
    private val liveSessionFile = File(spoolDir, "live_session")

    var processLossDetected: Boolean = false
        private set

    init {
        spoolDir.mkdirs()
    }

    private fun readSavedBundle(bundleFile: File): SavedBundle =
        Companion.readSavedBundle(bundleFile, openBundleStream)

    data class SessionMeta(
        val sessionId: String,
        val ownerGeneration: String,
        val unclean: Boolean,
        val firstFrameEpochMs: Long?,
        val zoneId: String,
        val utcOffsetSeconds: Int?,
    )

    internal fun rawFramesFile(sessionId: String): File =
        File(File(sessionsDir, sessionId), "raw_frames.adts")

    fun readLiveSessionId(): String? {
        return synchronized(shared.lock) {
            shared.liveSession?.let { return it.id }
            val id = if (!liveSessionFile.exists()) {
                null
            } else {
                try {
                    liveSessionFile.readText(Charsets.UTF_8).trim().ifEmpty { null }
                } catch (_: Exception) {
                    return null
                }
            }
            shared.liveSession = LiveSession(id)
            id
        }
    }

    internal fun hasOpenOrUnrecoveredSessions(): Boolean = synchronized(shared.lock) {
        if (liveSessionFile.exists()) return@synchronized true
        sessionsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.isNotEmpty() == true
    }

    internal fun hasAbandonedSessions(): Boolean = synchronized(shared.lock) {
        val dirs = sessionsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") } ?: return@synchronized false
        dirs.any { dir ->
            dir.name.startsWith("recovering_") || readSessionMeta(dir)?.ownerGeneration != processGeneration
        }
    }

    private fun resetOpenStreamStateLocked() {
        shared.openStream = null
        shared.openStreamSessionId = null
        shared.openStreamSyncedOnce = false
        shared.openStreamDirty = false
        shared.unsyncedAudioMs = 0L
        shared.lastOpenStreamSyncElapsedMs = 0L
    }

    private fun closeOpenStreamLocked(
        syncIfDirty: Boolean,
        propagateSyncError: Boolean,
    ) {
        val prev = shared.openStream
        val wasDirty = shared.openStreamDirty
        resetOpenStreamStateLocked()
        if (prev == null) return
        var syncError: IOException? = null
        try {
            if (syncIfDirty && wasDirty) {
                try {
                    syncOpenFrameStream(prev)
                } catch (e: IOException) {
                    if (propagateSyncError) {
                        syncError = e
                    }
                }
            }
        } finally {
            runCatching { prev.close() }
        }
        if (syncError != null) throw syncError
    }

    fun closeLiveSession() {
        return synchronized(shared.lock) {
            closeOpenStreamLocked(syncIfDirty = true, propagateSyncError = false)
            if (liveSessionFile.exists()) {
                shared.liveSession = null
                liveSessionFile.delete()
                syncDirectory(spoolDir)
            }
            if (!liveSessionFile.exists()) shared.liveSession = LiveSession(null)
        }
    }

    internal fun publishLiveSession(sessionId: String) {
        synchronized(shared.lock) {
            shared.liveSession = null
            atomicWrite(liveSessionFile, sessionId.toByteArray(Charsets.UTF_8))
            shared.liveSession = LiveSession(sessionId)
        }
    }

    fun startOpenSession(zoneId: ZoneId = ZoneId.systemDefault()): String {
        return synchronized(shared.lock) {
            closeOpenStreamLocked(syncIfDirty = true, propagateSyncError = true)
            sessionsDir.mkdirs()
            val sessionId = UUID.randomUUID().toString()
            val sessionDir = File(sessionsDir, ".creating_$sessionId")
            sessionDir.mkdirs()
            val uncleanMarker = File(sessionDir, "unclean")
            FileOutputStream(uncleanMarker).use { fos ->
                fos.write("unclean\n".toByteArray(Charsets.UTF_8))
                fos.fd.sync()
            }
            val offset = zoneId.rules.getOffset(Instant.now()).totalSeconds
            val meta = SessionMeta(
                sessionId = sessionId,
                ownerGeneration = processGeneration,
                unclean = true,
                firstFrameEpochMs = null,
                zoneId = zoneId.id,
                utcOffsetSeconds = offset,
            )
            writeSessionMeta(sessionDir, meta)
            if (!sessionDir.renameTo(File(sessionsDir, sessionId))) throw IOException("Session publication failed")
            syncDirectory(sessionsDir)
            publishLiveSession(sessionId)
            return sessionId
        }
    }

    fun rotateOpenSession(zoneId: ZoneId = ZoneId.systemDefault()): String {
        return synchronized(shared.lock) {
            val previousId = readLiveSessionId() ?: throw IOException("Missing active session")
            closeOpenStreamLocked(syncIfDirty = true, propagateSyncError = true)
            startOpenSession(zoneId)
            return previousId
        }
    }

    fun retireSession(sessionId: String): Boolean {
        return synchronized(shared.lock) {
            val currentLive = readLiveSessionId()
            if (sessionId == currentLive) {
                return false
            }
            if (shared.openStreamSessionId == sessionId) {
                closeOpenStreamLocked(syncIfDirty = false, propagateSyncError = false)
            }
            val dirs = listOf(File(sessionsDir, sessionId), File(sessionsDir, "recovering_$sessionId"))
            val existed = dirs.any { it.exists() }
            val removed = dirs.all { !it.exists() || it.deleteRecursively() }
            if (existed && sessionsDir.exists()) syncDirectory(sessionsDir)
            return removed
        }
    }

    fun appendOpenFrame(frame: TimestampedAudioFrame, zoneId: ZoneId = ZoneId.systemDefault()) {
        return synchronized(shared.lock) {
            val liveId = readLiveSessionId() ?: startOpenSession(zoneId)
            val sessionDir = File(sessionsDir, liveId)
            val framesFile = File(sessionDir, "raw_frames.adts")
            var fos = shared.openStream
            val switchingSession = shared.openStreamSessionId != null && shared.openStreamSessionId != liveId
            if (switchingSession || fos == null || !framesFile.exists()) {
                closeOpenStreamLocked(syncIfDirty = switchingSession, propagateSyncError = false)
                if (!sessionDir.exists()) {
                    sessionDir.mkdirs()
                }
                if (!File(sessionDir, "session_meta.json").exists() && shared.clockWrittenFor == liveId) {
                    shared.clockWrittenFor = null
                }
                fos = openFrameStream(framesFile)
                shared.openStream = fos
                shared.openStreamSessionId = liveId
            }
            try {
                fos.write(frame.data)
                shared.openStreamDirty = true
                shared.unsyncedAudioMs += frame.durationMs.coerceAtLeast(0L)
                val nowElapsed = elapsedClock()
                val elapsedSinceSync = nowElapsed - shared.lastOpenStreamSyncElapsedMs
                val syncDue = !shared.openStreamSyncedOnce ||
                    shared.unsyncedAudioMs >= openFrameSyncIntervalMs ||
                    elapsedSinceSync !in 0L until openFrameSyncIntervalMs
                if (syncDue) {
                    syncOpenFrameStream(fos)
                    shared.openStreamSyncedOnce = true
                    shared.openStreamDirty = false
                    shared.unsyncedAudioMs = 0L
                    shared.lastOpenStreamSyncElapsedMs = nowElapsed
                }
            } catch (e: IOException) {
                resetOpenStreamStateLocked()
                runCatching { fos.close() }
                throw e
            }

            // Recovery reads only the recording clock from the metadata (first frame time, zone,
            // offset, owner) and measures the length from the frames file itself, so once the
            // first frame's clock is durable, later frames have nothing to add to it.
            if (shared.clockWrittenFor == liveId) return

            val currentMeta = readSessionMeta(sessionDir) ?: SessionMeta(
                sessionId = liveId,
                ownerGeneration = processGeneration,
                unclean = true,
                firstFrameEpochMs = null,
                zoneId = zoneId.id,
                utcOffsetSeconds = zoneId.rules.getOffset(Instant.ofEpochMilli(frame.timestampEpochMs)).totalSeconds,
            )

            val firstEpoch = currentMeta.firstFrameEpochMs ?: frame.timestampEpochMs
            val offset = currentMeta.utcOffsetSeconds
                ?: zoneId.rules.getOffset(Instant.ofEpochMilli(firstEpoch)).totalSeconds

            writeSessionMeta(
                sessionDir,
                currentMeta.copy(
                    firstFrameEpochMs = firstEpoch,
                    zoneId = if (currentMeta.firstFrameEpochMs == null) zoneId.id else currentMeta.zoneId,
                    utcOffsetSeconds = if (currentMeta.firstFrameEpochMs == null) {
                        zoneId.rules.getOffset(Instant.ofEpochMilli(firstEpoch)).totalSeconds
                    } else offset,
                ),
            )
            shared.clockWrittenFor = liveId
        }
    }

    /**
     * Remuxes a closed session's [rawFramesFile] directly (or via a streamed trimmed copy if
     * trailing/corrupt bytes exist) and streams the resulting `SOLW` v1 bundle into durable spool
     * storage without buffering the full recording in memory.
     */
    internal fun remuxAndSealSession(
        sessionId: String,
        rawFramesFile: File,
        header: CourierBundleHeader,
        remuxer: AacAdtsRemuxer,
        stagingDir: File,
        extraFiles: List<CourierFileSource> = emptyList(),
        precomputedScan: AdtsScanResult? = null,
    ): SealFromRawResult {
        val scan = precomputedScan ?: scanAdtsFrames(rawFramesFile)
        if (scan.validFrameCount == 0) {
            return SealFromRawResult.NoValidAudio
        }

        val workDir = File(stagingDir, "${sessionId}_${UUID.randomUUID()}")
        if (!workDir.mkdirs() && !workDir.isDirectory) {
            throw IOException("Could not create staging directory: $workDir")
        }
        try {
            val adtsInput = if (scan.exactFileMatch) {
                rawFramesFile
            } else {
                val trimmed = File(workDir, "trimmed.adts")
                FileOutputStream(trimmed).use { fos ->
                    val bos = BufferedOutputStream(fos, STREAM_BUFFER_SIZE)
                    val copied = scanAdtsFrames(rawFramesFile, bos)
                    bos.flush()
                    fos.fd.sync()
                    if (copied.validFrameCount == 0) {
                        return SealFromRawResult.NoValidAudio
                    }
                }
                trimmed
            }

            val tempM4a = File(workDir, "remux.m4a")
            val remuxSuccess = try {
                remuxer.remux(adtsInput, tempM4a)
                tempM4a.isFile && tempM4a.length() > 0L
            } catch (_: Exception) {
                false
            }
            if (!remuxSuccess) {
                return SealFromRawResult.RemuxFailed
            }

            val audioDigest = WatchCourierCodec.sha256File(tempM4a)
            val sources = buildList {
                add(
                    CourierFileSource(
                        name = WatchCourierProtocol.FILE_NAME_AUDIO,
                        mediaType = WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                        sha256 = audioDigest.sha256,
                        byteSize = audioDigest.byteSize,
                        openInput = { BufferedInputStream(FileInputStream(tempM4a), STREAM_BUFFER_SIZE) },
                    ),
                )
                addAll(extraFiles)
            }

            val sealed = sealSessionBundle(sessionId) { output ->
                WatchCourierCodec.encodeBundleStreaming(header, sources, output)
            }
            return SealFromRawResult.Sealed(sealed)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun sweepOrphanedRecoveryStaging() {
        val recoveryStaging = File(spoolDir, "recovery_staging")
        if (!recoveryStaging.isDirectory) return
        val orphans = synchronized(shared.lock) {
            recoveryStaging.listFiles().orEmpty().filter { entry ->
                entry.name.substringBeforeLast('_', missingDelimiterValue = "") !in shared.recovering
            }
        }
        for (orphan in orphans) {
            orphan.deleteRecursively()
        }
    }

    fun recoverAbandonedSessions() {
        sweepOrphanedRecoveryStaging()
        if (!sessionsDir.exists()) return

        val candidateDirs = synchronized(shared.lock) {
            val creatingOrphans = sessionsDir.listFiles { f -> f.isDirectory && f.name.startsWith(".creating_") }.orEmpty()
            var sweptCreating = false
            for (orphan in creatingOrphans) {
                if (orphan.deleteRecursively()) sweptCreating = true
            }
            if (sweptCreating && sessionsDir.exists()) runCatching { syncDirectory(sessionsDir) }
            sessionsDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
        } ?: return
        for (dir in candidateDirs) {
            val dirName = dir.name
            val isAlreadyClaimed = dirName.startsWith("recovering_")
            val sessionId = if (isAlreadyClaimed) dirName.removePrefix("recovering_") else dirName

            val recoveringDir = synchronized(shared.lock) {
                if (sessionId in shared.recovering) return@synchronized null
                val meta = readSessionMeta(dir)
                if (!isAlreadyClaimed && meta?.ownerGeneration == processGeneration) return@synchronized null
                if (shared.openStreamSessionId == sessionId) {
                    closeOpenStreamLocked(syncIfDirty = true, propagateSyncError = false)
                }
                val claimed = if (isAlreadyClaimed) dir else File(sessionsDir, "recovering_$sessionId").also {
                    if (!dir.renameTo(it)) return@synchronized null
                    syncDirectory(sessionsDir)
                }
                if (readLiveSessionId() == sessionId) closeLiveSession()
                shared.recovering.add(sessionId)
                claimed
            } ?: continue

            try {
                val existingBundle = File(spoolDir, "bundle_$sessionId.bin")
                if (existingBundle.isFile && getStagedBundle(existingBundle)?.bundleId == sessionId) {
                    retireSession(sessionId)
                    continue
                }

                val meta = readSessionMeta(recoveringDir)
                val framesFile = File(recoveringDir, "raw_frames.adts")
                val scan = scanAdtsFrames(framesFile)

                processLossDetected = true
                if (scan.validFrameCount == 0) {
                    recordFailure(sessionId, "process_loss")
                    retireSession(sessionId)
                    continue
                }
                val firstEpoch = meta?.firstFrameEpochMs ?: throw IOException("Missing recording clock")
                val offset = meta.utcOffsetSeconds ?: throw IOException("Missing recording offset")
                val originalZone = meta.zoneId
                ZoneId.of(originalZone)
                val endEpoch = firstEpoch + scan.validFrameCount * 64L
                val keys = wireKeys(firstEpoch, endEpoch, ZoneOffset.ofTotalSeconds(offset))

                val header = CourierBundleHeader(
                    protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
                    bundleId = sessionId,
                    day = keys.day,
                    segment = keys.segment,
                    startEpochMs = firstEpoch,
                    endEpochMs = endEpoch,
                    zoneId = originalZone,
                    utcOffsetSeconds = offset,
                    sealGeneration = 1L,
                )

                val activeRemuxer = remuxer
                if (activeRemuxer == null) {
                    recordFailure(sessionId, "remux_failed")
                    continue
                }

                when (
                    remuxAndSealSession(
                        sessionId = sessionId,
                        rawFramesFile = framesFile,
                        header = header,
                        remuxer = activeRemuxer,
                        stagingDir = File(spoolDir, "recovery_staging"),
                        precomputedScan = scan,
                    )
                ) {
                    is SealFromRawResult.Sealed -> Unit
                    SealFromRawResult.NoValidAudio -> {
                        recordFailure(sessionId, "process_loss")
                        retireSession(sessionId)
                    }
                    SealFromRawResult.RemuxFailed -> recordFailure(sessionId, "remux_failed")
                }
            } catch (_: Exception) {
                processLossDetected = true
                runCatching { recordFailure(sessionId, "recovery_failed") }
            } finally {
                synchronized(shared.lock) { shared.recovering.remove(sessionId) }
            }
        }
    }

    private fun stageTempFile(target: File, write: (OutputStream) -> Unit): File {
        target.parentFile?.mkdirs()
        val temp = File(target.parentFile, ".${target.name}.${UUID.randomUUID()}.tmp")
        var staged = false
        try {
            FileOutputStream(temp).use { fos ->
                val bos = BufferedOutputStream(fos, STREAM_BUFFER_SIZE)
                write(bos)
                bos.flush()
                fos.fd.sync()
            }
            staged = true
            return temp
        } finally {
            if (!staged) temp.delete()
        }
    }

    private fun commitStagedFileLocked(temp: File, target: File) {
        if (!temp.renameTo(target)) throw IOException("Atomic publication failed")
        syncDirectory(target.parentFile!!)
    }

    private fun atomicWrite(target: File, bytes: ByteArray) {
        val temp = stageTempFile(target) { it.write(bytes) }
        try {
            commitStagedFileLocked(temp, target)
        } finally {
            temp.delete()
        }
    }

    private fun syncDirectory(directory: File) {
        FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }

    private fun writeSessionMeta(dir: File, meta: SessionMeta) {
        val metaFile = File(dir, "session_meta.json")
        val json = """{"sessionId":"${meta.sessionId}","ownerGeneration":"${meta.ownerGeneration}","unclean":${meta.unclean},"firstFrameEpochMs":${meta.firstFrameEpochMs},"zoneId":"${meta.zoneId}","utcOffsetSeconds":${meta.utcOffsetSeconds}}"""
        atomicWrite(metaFile, json.toByteArray(Charsets.UTF_8))
    }

    private fun readSessionMeta(dir: File): SessionMeta? {
        val metaFile = File(dir, "session_meta.json")
        if (!metaFile.exists()) return null
        return try {
            val text = metaFile.readText(Charsets.UTF_8)
            val sessionId = META_SESSION_ID.find(text)?.groupValues?.get(1) ?: dir.name
            val ownerGeneration = META_OWNER_GEN.find(text)?.groupValues?.get(1).orEmpty()
            val unclean = META_UNCLEAN.find(text)?.groupValues?.get(1)?.toBoolean() ?: true
            val firstEpoch = META_FIRST_EPOCH.find(text)?.groupValues?.get(1)?.toLongOrNull()
            val zoneId = META_ZONE_ID.find(text)?.groupValues?.get(1) ?: ZoneId.systemDefault().id
            val utcOffset = META_UTC_OFFSET.find(text)?.groupValues?.get(1)?.toIntOrNull()
            SessionMeta(
                sessionId = sessionId,
                ownerGeneration = ownerGeneration,
                unclean = unclean,
                firstFrameEpochMs = firstEpoch,
                zoneId = zoneId,
                utcOffsetSeconds = utcOffset,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun listLostMarkers(): List<File> =
        spoolDir.listFiles { f -> f.isFile && f.name.startsWith("loss_") && f.name.endsWith(".marker") }
            ?.sortedBy { it.lastModified() }
            .orEmpty()

    fun hasLostMarker(): Boolean = listLostMarkers().isNotEmpty()

    /**
     * What the watch face shows about held material: how many sealed bundles wait and whether a
     * loss is recorded. Read from one directory listing, without opening a bundle or waiting on a
     * frame being written, because the face asks every second.
     */
    fun heldSummary(): HeldSummary {
        val files = spoolDir.listFiles { f ->
            (f.name.startsWith("bundle_") && f.name.endsWith(".bin") || f.name.startsWith("loss_") && f.name.endsWith(".marker")) && f.isFile
        }.orEmpty()
        return HeldSummary(
            bundles = files.count { it.name.startsWith("bundle_") },
            lostMarker = files.any { it.name.startsWith("loss_") },
        )
    }

    data class HeldSummary(val bundles: Int, val lostMarker: Boolean)

    fun storeBundle(bundleId: String, write: (OutputStream) -> Unit): File {
        require(bundleId.matches(BUNDLE_ID_PATTERN))
        val target = File(spoolDir, "bundle_$bundleId.bin")
        val temp = stageTempFile(target, write)
        return try {
            synchronized(shared.lock) {
                commitStagedFileLocked(temp, target)
                shared.stagedBundleCache.remove(canonicalCacheKey(target))
                target
            }
        } finally {
            temp.delete()
        }
    }

    fun storeBundle(bundleId: String, bundleBytes: ByteArray): File =
        storeBundle(bundleId) { it.write(bundleBytes) }

    /** Reads the bundle back before letting go of the raw audio it was made from. */
    fun sealSessionBundle(sessionId: String, write: (OutputStream) -> Unit): File {
        require(sessionId.matches(BUNDLE_ID_PATTERN))
        val target = File(spoolDir, "bundle_$sessionId.bin")
        val temp = stageTempFile(target, write)
        return try {
            synchronized(shared.lock) {
                commitStagedFileLocked(temp, target)
                shared.stagedBundleCache.remove(canonicalCacheKey(target))
                if (getStagedBundle(target)?.bundleId != sessionId) {
                    target.delete()
                    shared.stagedBundleCache.remove(canonicalCacheKey(target))
                    syncDirectory(spoolDir)
                    throw UnreadableSealException()
                }
                if (!retireSession(sessionId)) throw IOException("Captured session is still active")
                target
            }
        } finally {
            temp.delete()
        }
    }

    fun sealSessionBundle(sessionId: String, bundleBytes: ByteArray): File =
        sealSessionBundle(sessionId) { it.write(bundleBytes) }

    fun recordFailure(sessionId: String, reason: String) = synchronized(shared.lock) {
        atomicWrite(File(spoolDir, "loss_$sessionId.marker"), (reason + "\n").toByteArray())
        for (dir in listOf(File(sessionsDir, sessionId), File(sessionsDir, "recovering_$sessionId"))) {
            val meta = readSessionMeta(dir) ?: continue
            if (readLiveSessionId() != sessionId) writeSessionMeta(dir, meta.copy(ownerGeneration = ""))
        }
    }

    fun listPendingFiles(): List<File> = synchronized(shared.lock) {
        spoolDir.listFiles { f -> f.isFile && f.name.startsWith("bundle_") && f.name.endsWith(".bin") }
            ?.map { file -> file to recordingStart(file) }
            ?.sortedWith(compareBy<Pair<File, Long>>({ it.second }, { it.first.name }))
            ?.map { it.first }
            .orEmpty()
    }

    private fun recordingStart(file: File): Long = runCatching {
        file.inputStream().buffered(512).use { input ->
            when (val header = WatchCourierCodec.inspectHeader(input)) {
                is CodecResult.Success -> header.value.startEpochMs
                else -> Long.MIN_VALUE
            }
        }
    }.getOrDefault(Long.MIN_VALUE)

    private fun canonicalCacheKey(file: File): String =
        runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    private fun readBundleStamp(file: File): BundleFileStamp? = try {
        val attrs = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        if (!attrs.isRegularFile) {
            null
        } else {
            val key = attrs.fileKey()
            if (key == null) null else BundleFileStamp(attrs.size(), attrs.lastModifiedTime(), key)
        }
    } catch (_: Exception) {
        null
    }

    fun getStagedBundle(bundleFile: File): StagedWatchBundle? {
        val cacheKey = canonicalCacheKey(bundleFile)
        if (!bundleFile.exists()) {
            synchronized(shared.lock) { shared.stagedBundleCache.remove(cacheKey) }
            return null
        }
        val stampBefore = readBundleStamp(bundleFile)
        if (stampBefore != null) {
            synchronized(shared.lock) {
                val cached = shared.stagedBundleCache[cacheKey]
                if (cached != null && cached.stamp == stampBefore) {
                    return cached.staged
                }
            }
        }
        val decoded = decodeStagedBundleFn(bundleFile)
        if (decoded == null) {
            synchronized(shared.lock) { shared.stagedBundleCache.remove(cacheKey) }
            return null
        }
        if (stampBefore != null) {
            synchronized(shared.lock) {
                val stampAfter = readBundleStamp(bundleFile)
                if (stampAfter == stampBefore) {
                    shared.stagedBundleCache[cacheKey] = CachedStagedBundle(stampAfter, decoded)
                }
            }
        }
        return decoded
    }

    fun listStagedBundles(): List<Pair<File, StagedWatchBundle>> =
        listPendingFiles().map { file ->
            val staged = getStagedBundle(file) ?: throw IOException("Saved watch bundle is unreadable")
            file to staged
        }

    /** [retry] says something here could be ready on a later run; a bundle from another version can't. */
    data class Outgoing(val ready: List<Pair<File, StagedWatchBundle>>, val retry: Boolean)

    /** What can be sent now. Each bundle is read on its own, so one that can't be sent holds back nothing else. */
    fun outgoing(): Outgoing {
        var retry = false
        val ready = listPendingFiles().mapNotNull { file ->
            getStagedBundle(file)?.let { return@mapNotNull file to it }
            when (readSavedBundle(file)) {
                SavedBundle.OtherVersion -> Unit
                SavedBundle.Damaged -> if (!setAside(file)) retry = true
                SavedBundle.Unread, is SavedBundle.Ready -> retry = true
            }
            null
        }
        return Outgoing(ready, retry)
    }

    /** Takes a damaged bundle out of sending. Its loss goes on record first, and its bytes stay on the watch. */
    private fun setAside(file: File): Boolean = synchronized(shared.lock) {
        if (readSavedBundle(file) != SavedBundle.Damaged) return false
        val id = file.name.removePrefix("bundle_").removeSuffix(".bin")
        try {
            atomicWrite(File(spoolDir, "loss_$id.marker"), "damaged_bundle\n".toByteArray())
            Files.move(file.toPath(), File(spoolDir, "damaged_$id.bin").toPath())
            shared.stagedBundleCache.remove(canonicalCacheKey(file))
            syncDirectory(spoolDir)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun deleteBundle(bundleFile: File, receipt: WatchBundleReceipt): Boolean {
        val cacheKey = canonicalCacheKey(bundleFile)
        for (attempt in 0 until 2) {
            val stampBefore = readBundleStamp(bundleFile)
            val staged = getStagedBundle(bundleFile) ?: return false
            val outcome = synchronized(shared.lock) {
                if (!bundleFile.exists()) {
                    shared.stagedBundleCache.remove(cacheKey)
                    return@synchronized -1
                }
                val verified = if (stampBefore != null) {
                    val stampNow = readBundleStamp(bundleFile)
                    if (stampNow != stampBefore) {
                        shared.stagedBundleCache.remove(cacheKey)
                        return@synchronized 0
                    }
                    staged
                } else {
                    decodeStagedBundleFn(bundleFile) ?: return@synchronized -1
                }
                if (verified.bundleId in shared.recovering) return@synchronized -1
                if (WatchBundleReceiptRule.mayDelete(verified, receipt) && retireSession(verified.bundleId)) {
                    val deleted = bundleFile.delete()
                    shared.stagedBundleCache.remove(cacheKey)
                    if (deleted) {
                        File(spoolDir, "loss_${verified.bundleId}.marker").delete()
                        syncDirectory(spoolDir)
                    }
                    if (deleted) 1 else -1
                } else {
                    -1
                }
            }
            if (outcome == 1) return true
            if (outcome == -1) return false
        }
        return false
    }
}
