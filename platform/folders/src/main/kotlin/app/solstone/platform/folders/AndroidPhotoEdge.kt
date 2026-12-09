// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.provider.DocumentsContract.Document
import android.system.Os
import app.solstone.core.folders.ExtractedPhotoMetadata
import app.solstone.core.folders.MAX_HEADER_READ_BYTES
import app.solstone.core.folders.MAX_SIDECAR_BYTES
import app.solstone.core.folders.ORIGINAL_MAX_BYTES
import app.solstone.core.folders.PhotoEdge
import app.solstone.core.folders.PhotoEdgeMetadataResult
import app.solstone.core.folders.PhotoEdgeResult
import app.solstone.core.folders.PhotoFileStat
import app.solstone.core.folders.PhotoHashOutcome
import app.solstone.core.folders.PhotoIoCounters
import app.solstone.core.folders.PhotoPrepareFailure
import app.solstone.core.folders.PreparedPhotoPayload
import app.solstone.core.folders.SeekableByteSource
import app.solstone.core.folders.SidecarPairingState
import app.solstone.core.folders.StagedOriginalResult
import app.solstone.core.folders.extensionLower
import app.solstone.core.folders.finalizeEdgeMetadata
import app.solstone.core.folders.inspectStillHeader
import app.solstone.core.folders.isExternalStorageTreeUri
import app.solstone.platform.foldersync.IncompleteFolderListing
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.foldersync.SafOpenResult
import app.solstone.platform.foldersync.SafStreamResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest

/**
 * Android SAF implementation of [PhotoEdge].
 *
 * - Bounded seekable header reads (`<= 256 KB`) over `FileChannel` without reading pixel payloads.
 * - Zero file opens for non-`ExternalStorageProvider` or `FLAG_VIRTUAL_DOCUMENT|FLAG_PARTIAL`
 *   placeholders while `allowRemote == false`.
 * - Fail-closed original-byte provenance: Android's `ExternalStorageProvider` / `MediaProvider`
 *   FUSE layer transparently redacts EXIF GPS, GPS ASCII/undefined tags, XMP segments, or
 *   container boxes while preserving `S_ISREG` and file size whenever `ACCESS_MEDIA_LOCATION` is
 *   not granted and allowed. Provenance is evaluated live before opening and after reading; a
 *   negative redaction detector or null/unknown header NEVER proves unmodified original bytes, and
 *   unproven SAF bytes always omit `sender_original_sha256` and label the rendition
 *   `provider_transformed` (including under `keep_originals`).
 * - Streams `Original` uploads into a staged temp file (zero 64 MiB heap buffering).
 */
class AndroidPhotoEdge(
    private val saf: SafFolder,
    private val cacheDir: File,
    val counters: PhotoIoCounters = PhotoIoCounters(),
    private val currentSignal: () -> CancellationSignal? = { null },
    /**
     * Live predicate returning `true` only when the current process holds verified unredacted SAF
     * read access for local `ExternalStorageProvider` files (for example, `ACCESS_MEDIA_LOCATION`
     * granted and allowed on Android 14+). Defaults to `{ false }` (fail-closed).
     */
    private val safOriginalBytesProvenProvider: () -> Boolean = { false },
) : PhotoEdge {
    constructor(
        saf: SafFolder,
        cacheDir: File,
        counters: PhotoIoCounters = PhotoIoCounters(),
        currentSignal: () -> CancellationSignal? = { null },
        safOriginalBytesProven: Boolean,
    ) : this(
        saf = saf,
        cacheDir = cacheDir,
        counters = counters,
        currentSignal = currentSignal,
        safOriginalBytesProvenProvider = { safOriginalBytesProven },
    )

    private val threadSignal = ThreadLocal<CancellationSignal?>()

    /** Scopes a per-thread [CancellationSignal] for SAF photo I/O without sharing `checks`'s signal. */
    fun <T> withCancellationSignal(signal: CancellationSignal?, block: () -> T): T {
        val prev = threadSignal.get()
        threadSignal.set(signal)
        return try {
            block()
        } finally {
            if (prev == null) threadSignal.remove() else threadSignal.set(prev)
        }
    }

    private fun activeSignal(): CancellationSignal? = threadSignal.get() ?: currentSignal()

    override fun safOriginalProvenNow(treeUri: String): Boolean =
        isExternalStorageTreeUri(treeUri) && safOriginalBytesProvenProvider()

    private fun classifySafOriginalTrust(
        isExternal: Boolean,
        isRegular: Boolean,
        header: ExtractedPhotoMetadata?,
        provenAtRead: Boolean,
    ): String? = when {
        !isExternal -> "non_external_storage_provider"
        !isRegular -> "non_regular_file"
        header == null -> "android_saf_unverified_header"
        header.gpsIfdRedacted -> "android_gps_redacted"
        !provenAtRead -> "android_saf_unverified_original"
        else -> null
    }

    override fun inspectMetadata(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sidecarDocId: String?,
        sidecarRelPath: String?,
        sidecarState: SidecarPairingState,
        allowRemote: Boolean,
    ): PhotoEdgeMetadataResult {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return PhotoEdgeMetadataResult.Unavailable
        val isExternal = isExternalStorageTreeUri(treeUri)
        if (!isExternal && !allowRemote) {
            return PhotoEdgeMetadataResult.CloudOnly
        }
        val docId = documentId ?: return PhotoEdgeMetadataResult.Unavailable
        val signal = activeSignal() ?: CancellationSignal()
        val provenBefore = safOriginalBytesProvenProvider()

        var isRegular = false
        val extracted = when (
            val opened = saf.openReadableDescriptor(uri, docId, signal, allowPlaceholder = allowRemote) { pfd, doc, regular, _ ->
                isRegular = regular
                if (!isExternal) counters.recordRemoteHydration()
                if (regular) {
                    val channel = FileInputStream(pfd.fileDescriptor).channel
                    val fileLen = runCatching { channel.size() }.getOrNull() ?: doc.file.size ?: 0L
                    inspectStillHeader(FileChannelSeekableSource(channel, fileLen))
                } else {
                    val buf = readCappedSequential(FileInputStream(pfd.fileDescriptor), MAX_HEADER_READ_BYTES.toInt(), signal)
                    inspectStillHeader(buf)
                }
            }
        ) {
            is SafOpenResult.Ok -> opened.value
            SafOpenResult.Placeholder -> return PhotoEdgeMetadataResult.CloudOnly
            SafOpenResult.Missing, SafOpenResult.PermissionLost, SafOpenResult.Unavailable ->
                return PhotoEdgeMetadataResult.Unavailable
        } ?: return PhotoEdgeMetadataResult.NotSupportedStill

        val provenAfter = safOriginalBytesProvenProvider()
        val provenAtRead = provenBefore && provenAfter
        val sidecarBytes = if (sidecarState == SidecarPairingState.UNIQUE && sidecarDocId != null) {
            readBoundedSidecar(uri, sidecarDocId, signal, allowRemote)
        } else {
            null
        }
        val finalized = finalizeEdgeMetadata(extracted, sidecarState, sidecarBytes, counters)
        val transformReason = classifySafOriginalTrust(
            isExternal = isExternal,
            isRegular = isRegular,
            header = finalized,
            provenAtRead = provenAtRead,
        )
        return PhotoEdgeMetadataResult.Extracted(
            metadata = finalized,
            sourceOriginalTrustworthy = transformReason == null,
            transformReason = transformReason,
            mediaLocationAccessHeld = isExternal && provenAtRead,
        )
    }

    override fun statPhoto(
        treeUri: String,
        documentId: String?,
        relPath: String,
    ): PhotoFileStat {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return PhotoFileStat.Unavailable
        if (!saf.hasReadGrant(uri)) return PhotoFileStat.PermissionLost
        val docId = documentId ?: return PhotoFileStat.Missing
        val signal = activeSignal()
        val doc = try {
            saf.documentMetadata(uri, docId, signal)
        } catch (e: OperationCanceledException) {
            throw e
        } catch (_: SecurityException) {
            return PhotoFileStat.PermissionLost
        } catch (_: IncompleteFolderListing) {
            return PhotoFileStat.Unavailable
        } catch (_: Exception) {
            return PhotoFileStat.Unavailable
        } ?: return PhotoFileStat.Missing

        if (doc.directory) return PhotoFileStat.Missing
        val isPlaceholder = (doc.flags and (Document.FLAG_VIRTUAL_DOCUMENT or Document.FLAG_PARTIAL)) != 0
        val resident = isExternalStorageTreeUri(treeUri) && !isPlaceholder
        val size = doc.file.size ?: if (isPlaceholder) 0L else return PhotoFileStat.Unavailable
        val mtime = doc.file.modifiedMs ?: if (isPlaceholder) 0L else return PhotoFileStat.Unavailable
        return PhotoFileStat.Present(
            documentId = doc.file.documentId,
            inodeKey = doc.file.documentId,
            sizeBytes = size,
            mtimeMs = mtime,
            resident = resident,
            isPlaceholder = isPlaceholder,
        )
    }

    override fun hashAccessibleOriginal(
        treeUri: String,
        documentId: String?,
        relPath: String,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<PhotoHashOutcome> {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull()
            ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("Invalid folder URI"))
        val isExternal = isExternalStorageTreeUri(treeUri)
        if (!isExternal) {
            return if (!allowRemote) {
                PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
            } else {
                PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed("non_external_storage_provider"))
            }
        }
        val docId = documentId ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
        val signal = activeSignal() ?: CancellationSignal()
        val provenBefore = safOriginalBytesProvenProvider()

        val result = saf.openReadableDescriptor(uri, docId, signal, allowPlaceholder = allowRemote) { pfd, before, isRegular, _ ->
            if (!isRegular) {
                return@openReadableDescriptor PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed("non_regular_file"))
            }
            val firstStat = runCatching { Os.fstat(pfd.fileDescriptor) }.getOrNull()
                ?: return@openReadableDescriptor PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("fstat failed"))
            if (firstStat.st_size > maxBytes) {
                return@openReadableDescriptor PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
            }
            val channel = FileInputStream(pfd.fileDescriptor).channel
            val header = runCatching {
                inspectStillHeader(FileChannelSeekableSource(channel, firstStat.st_size))
            }.getOrNull()
            // Short-circuit before the full-file SHA-256 loop so ungranted/redacted files perform zero full reads.
            val preHashTransform = classifySafOriginalTrust(
                isExternal = true,
                isRegular = true,
                header = header,
                provenAtRead = provenBefore,
            )
            if (preHashTransform != null) {
                return@openReadableDescriptor PhotoEdgeResult.Ok(PhotoHashOutcome.Transformed(preHashTransform))
            }

            // Rewind to offset 0 and hash in 32 KB chunks without heap buffering.
            channel.position(0L)
            val digest = MessageDigest.getInstance("SHA-256")
            val byteBuf = ByteBuffer.allocate(32 * 1024)
            var total = 0L
            while (true) {
                signal.throwIfCanceled()
                byteBuf.clear()
                val n = channel.read(byteBuf)
                if (n < 0) break
                total += n.toLong()
                if (total > maxBytes) {
                    return@openReadableDescriptor PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
                }
                if (n > 0) {
                    digest.update(byteBuf.array(), 0, n)
                }
            }
            val lastStat = runCatching { Os.fstat(pfd.fileDescriptor) }.getOrNull()
            val after = runCatching { saf.documentMetadata(uri, docId, signal) }.getOrNull()
            if (before != after || lastStat == null ||
                firstStat.st_size != lastStat.st_size ||
                firstStat.st_mtime != lastStat.st_mtime ||
                firstStat.st_ino != lastStat.st_ino ||
                firstStat.st_dev != lastStat.st_dev ||
                firstStat.st_size != total
            ) {
                return@openReadableDescriptor PhotoEdgeResult.Err(PhotoPrepareFailure.RevisionChanged)
            }
            val provenAfter = safOriginalBytesProvenProvider()
            if (!provenAfter) {
                return@openReadableDescriptor PhotoEdgeResult.Ok(
                    PhotoHashOutcome.Transformed("android_saf_unverified_original"),
                )
            }
            counters.recordFullRead()
            counters.recordOriginalHash()
            PhotoEdgeResult.Ok(PhotoHashOutcome.Trusted(digest.digest().toHexString(), total))
        }
        return when (result) {
            is SafOpenResult.Ok -> result.value
            SafOpenResult.Missing -> PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
            SafOpenResult.PermissionLost -> PhotoEdgeResult.Err(PhotoPrepareFailure.PermissionLost)
            SafOpenResult.Placeholder -> PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
            SafOpenResult.Unavailable -> PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("Could not open photo for hashing"))
        }
    }

    override fun preparePreview512(
        treeUri: String,
        documentId: String?,
        relPath: String,
        maxEdge: Int,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<ByteArray> {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull()
            ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("Invalid folder URI"))
        val isExternal = isExternalStorageTreeUri(treeUri)
        if (!isExternal && !allowRemote) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
        }
        val docId = documentId ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
        val signal = activeSignal()
        val previewDir = File(cacheDir, "photo-preview").apply { mkdirs() }
        val ext = extensionLower(relPath) ?: "img"
        val nonce = System.nanoTime()
        val tempSrc = File(previewDir, "src_$nonce.$ext")
        val tempOut = File(previewDir, "prev_$nonce.jpg")

        try {
            val streamRes = FileOutputStream(tempSrc).use { out ->
                saf.streamToSink(uri, docId, signal, ORIGINAL_MAX_BYTES, allowPlaceholder = allowRemote) { buf, len ->
                    out.write(buf, 0, len)
                }
            }
            when (streamRes) {
                is SafStreamResult.Ok -> {
                    if (!isExternal) counters.recordRemoteHydration()
                    counters.recordFullRead()
                }
                SafStreamResult.Missing -> return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
                SafStreamResult.PermissionLost -> return PhotoEdgeResult.Err(PhotoPrepareFailure.PermissionLost)
                SafStreamResult.Placeholder -> return PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
                SafStreamResult.ExceedsMaxBytes -> return PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
                SafStreamResult.ChangedDuringRead -> return PhotoEdgeResult.Err(PhotoPrepareFailure.RevisionChanged)
                SafStreamResult.Unavailable -> return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("Could not read photo for preview"))
            }

            val ok = FolderImageConverter.preparePreview512(
                sourceFile = tempSrc,
                targetFile = tempOut,
                maxEdge = maxEdge,
                maxBytes = maxBytes,
            )
            if (!ok || !tempOut.isFile || tempOut.length() <= 0L) {
                return PhotoEdgeResult.Err(PhotoPrepareFailure.DecodeFailed("Preview conversion failed"))
            }
            val bytes = tempOut.readBytes()
            if (bytes.size.toLong() > maxBytes) {
                return PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
            }
            counters.recordPreviewPreparation()
            return PhotoEdgeResult.Ok(bytes)
        } catch (e: OperationCanceledException) {
            throw e
        } catch (e: Exception) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable(e.message ?: "Preview preparation error"))
        } finally {
            runCatching { tempSrc.delete() }
            runCatching { tempOut.delete() }
        }
    }

    override fun stageOriginalForUpload(
        treeUri: String,
        documentId: String?,
        relPath: String,
        targetFile: File,
        maxBytes: Long,
        allowRemote: Boolean,
    ): PhotoEdgeResult<StagedOriginalResult> {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull()
            ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("Invalid folder URI"))
        val isExternal = isExternalStorageTreeUri(treeUri)
        if (!isExternal && !allowRemote) {
            return PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
        }
        val docId = documentId ?: return PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
        val signal = activeSignal()
        val provenBefore = safOriginalBytesProvenProvider()
        targetFile.parentFile?.mkdirs()

        val digest = MessageDigest.getInstance("SHA-256")
        val streamRes = try {
            FileOutputStream(targetFile).use { out ->
                saf.streamToSink(uri, docId, signal, maxBytes, allowPlaceholder = allowRemote) { buf, len ->
                    out.write(buf, 0, len)
                    digest.update(buf, 0, len)
                }
            }
        } catch (e: OperationCanceledException) {
            runCatching { targetFile.delete() }
            throw e
        } catch (e: Exception) {
            runCatching { targetFile.delete() }
            return PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable(e.message ?: "Original staging failed"))
        }

        val provenAfter = safOriginalBytesProvenProvider()
        return when (streamRes) {
            is SafStreamResult.Ok -> {
                if (!isExternal) counters.recordRemoteHydration()
                counters.recordFullRead()
                counters.recordOriginalPreparation()
                val stagedHeader = inspectHeaderFromLocalFile(targetFile)
                val transformReason = classifySafOriginalTrust(
                    isExternal = isExternal,
                    isRegular = streamRes.isRegularFile,
                    header = stagedHeader,
                    provenAtRead = provenBefore && provenAfter,
                )
                val originalSha = if (transformReason == null) {
                    counters.recordOriginalHash()
                    digest.digest().toHexString()
                } else {
                    null
                }
                PhotoEdgeResult.Ok(
                    StagedOriginalResult(
                        payload = PreparedPhotoPayload.StagedFile(targetFile, streamRes.bytesWritten),
                        originalSha256 = originalSha,
                        transformReason = transformReason,
                    ),
                )
            }
            SafStreamResult.Missing -> {
                runCatching { targetFile.delete() }
                PhotoEdgeResult.Err(PhotoPrepareFailure.Missing)
            }
            SafStreamResult.PermissionLost -> {
                runCatching { targetFile.delete() }
                PhotoEdgeResult.Err(PhotoPrepareFailure.PermissionLost)
            }
            SafStreamResult.Placeholder -> {
                runCatching { targetFile.delete() }
                PhotoEdgeResult.Err(PhotoPrepareFailure.CloudWaiting)
            }
            SafStreamResult.ExceedsMaxBytes -> {
                runCatching { targetFile.delete() }
                PhotoEdgeResult.Err(PhotoPrepareFailure.ExceedsMaxBytes)
            }
            SafStreamResult.ChangedDuringRead -> {
                runCatching { targetFile.delete() }
                PhotoEdgeResult.Err(PhotoPrepareFailure.RevisionChanged)
            }
            SafStreamResult.Unavailable -> {
                runCatching { targetFile.delete() }
                PhotoEdgeResult.Err(PhotoPrepareFailure.Unavailable("Could not read original photo"))
            }
        }
    }

    private fun readBoundedSidecar(
        tree: Uri,
        sidecarDocId: String,
        signal: CancellationSignal?,
        allowRemote: Boolean,
    ): ByteArray? {
        val baos = ByteArrayOutputStream()
        val res = saf.streamToSink(tree, sidecarDocId, signal, MAX_SIDECAR_BYTES, allowPlaceholder = allowRemote) { buf, len ->
            baos.write(buf, 0, len)
        }
        return if (res is SafStreamResult.Ok) baos.toByteArray() else null
    }

    private fun readCappedSequential(
        input: FileInputStream,
        cap: Int,
        signal: CancellationSignal?,
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < cap) {
            signal?.throwIfCanceled()
            val want = minOf(buf.size, cap - out.size())
            val n = input.read(buf, 0, want)
            if (n < 0) break
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun inspectHeaderFromLocalFile(file: File) = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            inspectStillHeader(
                object : SeekableByteSource {
                    override val length: Long get() = raf.length()
                    override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, count: Int): Int {
                        raf.seek(offset)
                        return raf.read(dest, destOffset, count)
                    }
                },
            )
        }
    }.getOrNull()

    private class FileChannelSeekableSource(
        private val channel: FileChannel,
        override val length: Long,
    ) : SeekableByteSource {
        override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, count: Int): Int {
            if (offset < 0L || offset >= length) return -1
            val toRead = minOf(count.toLong(), length - offset).toInt()
            val buf = ByteBuffer.wrap(dest, destOffset, toRead)
            var pos = offset
            var total = 0
            while (buf.hasRemaining()) {
                val n = channel.read(buf, pos)
                if (n < 0) break
                total += n
                pos += n.toLong()
            }
            return if (total == 0) -1 else total
        }
    }

    companion object {
        private fun ByteArray.toHexString(): String {
            val digits = "0123456789abcdef"
            val out = CharArray(size * 2)
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                out[i * 2] = digits[v ushr 4]
                out[i * 2 + 1] = digits[v and 0x0F]
            }
            return String(out)
        }
    }
}
