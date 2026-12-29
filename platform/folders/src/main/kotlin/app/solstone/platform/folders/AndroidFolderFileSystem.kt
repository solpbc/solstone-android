// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import app.solstone.core.screenshots.PrivateScreens
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.solstone.core.folders.FileExistence
import app.solstone.core.folders.FolderFileSystem
import app.solstone.core.folders.FolderScreenshotCache
import app.solstone.core.folders.ImmediateDirClass
import app.solstone.core.folders.MAX_HEADER_READ_BYTES
import app.solstone.core.folders.NativeSoftwarePackageClassifier
import app.solstone.core.folders.PlatformMetadata
import app.solstone.core.folders.PreOptInEntry
import app.solstone.core.folders.SUPPORTED_STILL_EXTENSIONS
import app.solstone.core.folders.SoftwarePackageClassifier
import app.solstone.core.folders.SoftwarePackageDetectorException
import app.solstone.core.folders.SoftwarePackages
import app.solstone.core.folders.WalkOutcome
import app.solstone.core.folders.WalkedFile
import app.solstone.core.folders.extensionLower
import app.solstone.core.folders.isExternalStorageTreeUri
import app.solstone.core.folders.isJunkEntry
import app.solstone.core.folders.isPartialDownload
import app.solstone.core.folders.isPhotoLibraryPackageDir
import app.solstone.core.folders.isStillPhotoExt
import app.solstone.core.folders.isValidRelativePath
import app.solstone.core.screenshots.SCREENSHOT_HEAD_BYTES
import app.solstone.core.screenshots.SCREENSHOT_MAX_BYTES
import app.solstone.core.screenshots.ShotRead
import app.solstone.core.screenshots.classifyScreenshot
import app.solstone.core.screenshots.headRulesOutScreenshot
import app.solstone.platform.foldersync.FolderDocument
import app.solstone.platform.foldersync.FolderFile
import app.solstone.platform.foldersync.FolderRead
import app.solstone.platform.foldersync.IncompleteFolderListing
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.foldersync.SafOpenResult
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest

data class TreeDescriptor(
    val treeUri: String,
    val displayName: String,
    val label: String,
    val canonicalPath: String?,
)

internal class ExcludedCompanion(val documentId: String) : Exception()

/** An upload carries something a choice made meanwhile has taken back, so it is prepared again. */
internal class StaleDelivery : Exception()

/**
 * SAF-backed [FolderFileSystem] built directly on `:platform:folder-sync`'s [SafFolder].
 * Honors complete-or-refused directory walks, skips virtual cloud placeholders,
 * checks screenshot proof on demand with `:core:screenshots` (backed by [FolderScreenshotCache]
 * so unchanged images are not re-read across checks or relaunches), and streams large files
 * without buffering 64 MiB into heap memory.
 */
class AndroidFolderFileSystem(
    private val saf: SafFolder,
    private val screenshotCache: FolderScreenshotCache = FolderScreenshotCache(null),
    private val hasMediaLocationAccess: () -> Boolean = { false },
    private val requiresMediaStoreOriginalRoute: Boolean = false,
    private val openMediaStoreOriginalDescriptor: ((Uri, String, CancellationSignal?) -> MediaStoreOpenResult)? = null,
    private val classifier: SoftwarePackageClassifier = NativeSoftwarePackageClassifier,
    private val currentSignal: () -> CancellationSignal? = { null },
) : FolderFileSystem {

    override fun walk(treeUri: String): WalkOutcome = walk(treeUri, { false }, false)

    override fun walk(treeUri: String, shouldStop: () -> Boolean): WalkOutcome =
        walk(treeUri, shouldStop, false)

    override fun walk(
        treeUri: String,
        shouldStop: () -> Boolean,
        includeSoftwarePackages: Boolean,
    ): WalkOutcome {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return WalkOutcome.Missing
        if (!saf.hasReadGrant(uri)) return WalkOutcome.PermissionLost
        val signal = currentSignal() ?: CancellationSignal()
        try {
            saf.root(uri, signal) ?: return WalkOutcome.Missing
        } catch (e: OperationCanceledException) {
            throw e
        } catch (_: SecurityException) {
            return WalkOutcome.PermissionLost
        } catch (_: IncompleteFolderListing) {
            return WalkOutcome.Unreadable
        } catch (_: Exception) {
            return WalkOutcome.Unreadable
        }
        val rootId = DocumentsContract.getTreeDocumentId(uri)
        return walkDocumentTree(
            treeUri = treeUri,
            rootId = rootId,
            isLocalExternal = isExternalStorageTreeUri(treeUri),
            includeSoftwarePackages = includeSoftwarePackages,
            classifier = classifier,
            screenshotCache = screenshotCache,
            shouldStop = shouldStop,
            checkCanceled = { signal.throwIfCanceled() },
            listChildren = { docId -> saf.children(uri, docId, signal) },
            detectScreenshot = { file, relPath -> detectScreenshot(uri, file, relPath, signal) },
            readScreenshotBytes = { file, relPath ->
                readBytes(treeUri, file.documentId, relPath, SCREENSHOT_MAX_BYTES)
            },
            logError = { msg, err -> android.util.Log.e(LOG_TAG, msg, err) },
        )
    }

    override fun isScreenshot(
        treeUri: String,
        documentId: String?,
        relPath: String,
        sizeBytes: Long,
        modifiedMs: Long,
    ): Boolean? {
        val docId = documentId ?: return false
        screenshotCache.lookup(treeUri, docId, sizeBytes, modifiedMs)?.let { return it }
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return null
        val signal = currentSignal() ?: CancellationSignal()
        val verdict = detectScreenshot(uri, FolderFile(docId, sizeBytes, modifiedMs), relPath, signal) ?: return null
        screenshotCache.put(treeUri, docId, sizeBytes, modifiedMs, verdict)
        return verdict
    }

    override fun flushScreenshotCache() {
        screenshotCache.flush()
    }

    fun forgetTree(treeUri: String) {
        if (screenshotCache.forgetTree(treeUri)) {
            screenshotCache.flush()
        }
    }

    /**
     * Probes image bytes to decide screenshot provenance. Returns `null` when the read did not
     * complete (unstable file, transient provider error), so callers never cache an unknown answer.
     */
    private fun detectScreenshot(
        tree: Uri,
        file: FolderFile,
        relPath: String,
        signal: CancellationSignal,
    ): Boolean? {
        val size = file.size ?: return null
        if (size < 3L) return false
        // On local ExternalStorageProvider, large PNGs can inspect trailing metadata chunks via
        // seekable FileChannel (<= 256 KB, skipping IDAT) in a single open. Non-PNG images skip
        // this path so large camera JPEGs/HEICs are never double-opened.
        if (extensionLower(relPath) == "png" &&
            isExternalStorageTreeUri(tree.toString()) &&
            size > SCREENSHOT_HEAD_BYTES
        ) {
            val seekVerdict = trySeekablePngScreenshotCheck(tree, file, size, signal)
            if (seekVerdict != null) return seekVerdict
        }
        val headRead = try {
            saf.read(tree, file, signal, cap = SCREENSHOT_HEAD_BYTES, head = SCREENSHOT_HEAD_BYTES)
        } catch (e: OperationCanceledException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return when (headRead) {
            is FolderRead.Stable -> classifyScreenshot(headRead.bytes) is ShotRead.Shot
            is FolderRead.TooLarge -> {
                if (headRulesOutScreenshot(headRead.head)) return false
                if (classifyScreenshot(headRead.head) is ShotRead.Shot) return true
                if (size > SCREENSHOT_MAX_BYTES) return false
                // PNG tEXt/eXIf metadata can sit past the first 256 KB; read full file only when head did not rule it out.
                val full = try {
                    saf.read(tree, file, signal, cap = SCREENSHOT_MAX_BYTES.toInt())
                } catch (e: OperationCanceledException) {
                    throw e
                } catch (_: Exception) {
                    return null
                }
                when (full) {
                    is FolderRead.Stable -> classifyScreenshot(full.bytes) is ShotRead.Shot
                    is FolderRead.TooLarge -> false
                    FolderRead.Unavailable -> null
                }
            }
            FolderRead.Unavailable -> null
        }
    }

    /**
     * Seeks across PNG chunks on a regular `ExternalStorageProvider` descriptor, copying only
     * `IHDR`, `eXIf`, `tEXt`, and `iTXt` chunks (skipping `IDAT` pixel payloads, total read
     * `<= 256 KB`) and delegating classification to `:core:screenshots`'s [classifyScreenshot].
     * Returns `null` if the file is not a regular seekable PNG (caller falls back to normal path).
     */
    private fun trySeekablePngScreenshotCheck(
        tree: Uri,
        file: FolderFile,
        declaredSize: Long,
        signal: CancellationSignal,
    ): Boolean? {
        if (declaredSize > SCREENSHOT_MAX_BYTES) return false
        val opened = saf.openReadableDescriptor(tree, file.documentId, signal) { pfd, doc, isRegular, _ ->
            if (!isRegular || doc.file != file) return@openReadableDescriptor null
            val channel = FileInputStream(pfd.fileDescriptor).channel
            val fileLen = runCatching { channel.size() }.getOrNull() ?: return@openReadableDescriptor null
            if (fileLen != declaredSize || fileLen < 24L) return@openReadableDescriptor null

            val sig = ByteArray(8)
            if (readFullyAt(channel, 0L, sig, 8) != 8) return@openReadableDescriptor null
            if (!sig.contentEquals(PNG_SIG)) return@openReadableDescriptor null

            val synthetic = ByteArrayOutputStream()
            synthetic.write(PNG_SIG)
            var pos = 8L
            var totalRead = 8L
            val hdr = ByteArray(8)
            for (iter in 0 until 4096) {
                signal.throwIfCanceled()
                if (pos + 12L > fileLen) break
                if (totalRead + 8L > MAX_HEADER_READ_BYTES) return@openReadableDescriptor null
                if (readFullyAt(channel, pos, hdr, 8) != 8) return@openReadableDescriptor null
                totalRead += 8L
                val chunkLen = ((hdr[0].toLong() and 0xFF) shl 24) or
                    ((hdr[1].toLong() and 0xFF) shl 16) or
                    ((hdr[2].toLong() and 0xFF) shl 8) or
                    (hdr[3].toLong() and 0xFF)
                val type = String(hdr, 4, 4, Charsets.US_ASCII)
                val nextPos = pos + 12L + chunkLen
                if (chunkLen < 0L || nextPos > fileLen || nextPos <= pos) return@openReadableDescriptor null

                if (type == "IHDR" || type == "eXIf" || type == "tEXt" || type == "iTXt") {
                    if (chunkLen <= 128L * 1024L && totalRead + chunkLen + 4L <= MAX_HEADER_READ_BYTES) {
                        val payloadAndCrc = ByteArray(chunkLen.toInt() + 4)
                        val got = readFullyAt(channel, pos + 8L, payloadAndCrc, payloadAndCrc.size)
                        if (got != payloadAndCrc.size) return@openReadableDescriptor null
                        totalRead += got.toLong()
                        synthetic.write(hdr)
                        synthetic.write(payloadAndCrc)
                    }
                } else if (type == "IEND") {
                    synthetic.write(hdr)
                    synthetic.write(ByteArray(4))
                    break
                }
                pos = nextPos
            }
            classifyScreenshot(synthetic.toByteArray()) is ShotRead.Shot
        }
        return when (opened) {
            is SafOpenResult.Ok -> opened.value
            else -> null
        }
    }

    private fun readFullyAt(
        channel: java.nio.channels.FileChannel,
        offset: Long,
        dest: ByteArray,
        count: Int,
    ): Int {
        val buf = ByteBuffer.wrap(dest, 0, count)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n < 0) break
            pos += n.toLong()
        }
        return buf.position()
    }

    override fun readBytes(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): ByteArray? {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return null
        val docId = documentId ?: return null
        val signal = currentSignal() ?: CancellationSignal()
        val meta = runCatching { saf.documentMetadata(uri, docId, signal) }.getOrNull() ?: return null
        val cap = maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return when (val r = saf.read(uri, meta.file, signal, cap = cap)) {
            is FolderRead.Stable -> r.bytes
            else -> null
        }
    }

    override fun sha256Hex(treeUri: String, documentId: String?, relPath: String, maxBytes: Long): String? {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return null
        val docId = documentId ?: return null
        val signal = currentSignal()
        val digest = MessageDigest.getInstance("SHA-256")
        val ok = streamDocumentBounded(uri, treeUri, docId, relPath, signal, maxBytes) { buf, len ->
            digest.update(buf, 0, len)
        }
        if (!ok) return null
        return digest.digest().toHex()
    }

    override fun isReadRefused(treeUri: String, documentId: String?, relPath: String): Boolean {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return false
        return saf.isReadRefused(uri, documentId ?: return false, currentSignal())
    }

    /** Copies one SAF document into [targetFile] with fstat stability verification and returns its SHA-256. */
    fun copyToFileAndHash(
        treeUri: String,
        documentId: String?,
        relPath: String,
        targetFile: File,
        maxBytes: Long,
    ): String? {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return null
        val docId = documentId ?: return null
        val signal = currentSignal()
        val digest = MessageDigest.getInstance("SHA-256")
        val ok = try {
            FileOutputStream(targetFile).use { out ->
                streamDocumentBounded(uri, treeUri, docId, relPath, signal, maxBytes) { buf, len ->
                    out.write(buf, 0, len)
                    digest.update(buf, 0, len)
                }
            }
        } catch (e: OperationCanceledException) {
            runCatching { targetFile.delete() }
            throw e
        } catch (_: Exception) {
            false
        }
        if (!ok) {
            runCatching { targetFile.delete() }
            return null
        }
        if (PrivateScreens.current?.let {
                it.hasHistory() && it.excludes(targetFile, stat(treeUri, docId, relPath)?.modifiedMs)
            } == true) {
            targetFile.delete()
            throw ExcludedCompanion(docId)
        }
        return digest.digest().toHex()
    }

    private fun streamDocumentBounded(
        tree: Uri,
        treeUri: String,
        documentId: String,
        relPath: String,
        signal: CancellationSignal?,
        maxBytes: Long,
        sink: (ByteArray, Int) -> Unit,
    ): Boolean {
        val useMediaStore = requiresMediaStoreOriginalRoute &&
            isExternalStorageTreeUri(treeUri) &&
            isStillPhotoExt(extensionLower(relPath)) &&
            openMediaStoreOriginalDescriptor != null &&
            hasMediaLocationAccess()
        if (useMediaStore) {
            val before = try {
                signal?.throwIfCanceled()
                saf.documentMetadata(tree, documentId, signal)
            } catch (e: OperationCanceledException) {
                throw e
            } catch (_: SecurityException) {
                return false
            } catch (_: IncompleteFolderListing) {
                return false
            } catch (_: IOException) {
                return false
            } ?: return false
            if (before.directory || before.flags and (Document.FLAG_VIRTUAL_DOCUMENT or Document.FLAG_PARTIAL) != 0) {
                return false
            }
            val beforeSize = before.file.size
            if (beforeSize != null && beforeSize > maxBytes) {
                return false
            }
            when (val opened = openMediaStoreOriginalDescriptor!!.invoke(tree, documentId, signal)) {
                is MediaStoreOpenResult.Opened -> {
                    return try {
                        ParcelFileDescriptor.AutoCloseInputStream(opened.descriptor).use { input ->
                            val first = Os.fstat(opened.descriptor.fileDescriptor)
                                .takeIf { OsConstants.S_ISREG(it.st_mode) }
                            if (first != null && first.st_size > maxBytes) return false
                            val buffer = ByteArray(32 * 1024)
                            var total = 0L
                            while (true) {
                                signal?.throwIfCanceled()
                                val count = input.read(buffer)
                                if (count < 0) break
                                total += count.toLong()
                                if (total > maxBytes) return false
                                if (count > 0) sink(buffer, count)
                            }
                            val last = first?.let { Os.fstat(opened.descriptor.fileDescriptor) }
                            val after = saf.documentMetadata(tree, documentId, signal)
                            if (before != after ||
                                first?.st_size != last?.st_size ||
                                first?.st_mtime != last?.st_mtime ||
                                first?.st_ino != last?.st_ino ||
                                first?.st_dev != last?.st_dev ||
                                (before.file.size != null && before.file.size != total) ||
                                (first != null && first.st_size != total) ||
                                !hasMediaLocationAccess()
                            ) {
                                return false
                            }
                            true
                        }
                    } catch (e: OperationCanceledException) {
                        throw e
                    } catch (_: SecurityException) {
                        false
                    } catch (_: IncompleteFolderListing) {
                        false
                    } catch (_: IOException) {
                        false
                    } catch (_: ErrnoException) {
                        false
                    }
                }
                MediaStoreOpenResult.TransientUnavailable -> return false
                MediaStoreOpenResult.NotIndexedOrRefused -> Unit // Fall through to SAF below.
            }
        }
        return saf.streamBounded(tree, documentId, signal, maxBytes, sink)
    }

    override fun stat(treeUri: String, documentId: String?, relPath: String): PlatformMetadata? {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return null
        val docId = documentId ?: return null
        val doc = runCatching { saf.documentMetadata(uri, docId, currentSignal()) }.getOrNull() ?: return null
        val size = doc.file.size ?: return null
        val modified = doc.file.modifiedMs ?: return null
        return PlatformMetadata(
            sizeBytes = size,
            modifiedMs = modified,
            extension = extensionLower(doc.name),
            mimeType = doc.mimeType,
        )
    }

    override fun checkExists(treeUri: String, documentId: String?, relPath: String): FileExistence {
        val uri = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return FileExistence.Unknown
        val docId = documentId ?: return FileExistence.Unknown
        if (!saf.hasReadGrant(uri)) return FileExistence.Unknown
        val signal = currentSignal()
        val rootOk = runCatching { saf.root(uri, signal) != null }.getOrDefault(false)
        if (!rootOk) return FileExistence.Unknown
        return try {
            val doc = saf.documentMetadata(uri, docId, signal)
            when {
                doc == null || doc.directory -> FileExistence.Missing
                doc.flags and (Document.FLAG_VIRTUAL_DOCUMENT or Document.FLAG_PARTIAL) != 0 -> FileExistence.Unknown
                PrivateScreens.current?.hasHistory() == true &&
                    (doc.file.size ?: 0) <= SCREENSHOT_MAX_BYTES -> {
                    when (detectScreenshot(uri, doc.file, relPath, signal ?: CancellationSignal())) {
                        null -> FileExistence.Unknown
                        false -> FileExistence.Present
                        true -> {
                            val bytes = readBytes(treeUri, docId, relPath, SCREENSHOT_MAX_BYTES)
                                ?: return FileExistence.Unknown
                            if (PrivateScreens.current?.excludes(bytes, doc.file.modifiedMs) == true)
                                FileExistence.Excluded else FileExistence.Present
                        }
                    }
                }
                else -> FileExistence.Present
            }
        } catch (_: Exception) {
            FileExistence.Unknown
        }
    }

    fun describeTree(treeUri: Uri): TreeDescriptor? {
        val signal = currentSignal()
        val rootDoc = runCatching { saf.root(treeUri, signal) }.getOrNull() ?: return null
        val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        val canonicalPath = canonicalPathFor(treeUri, treeDocId)
        val displayName = rootDoc.name.trim().ifBlank {
            treeDocId?.substringAfterLast(':')?.substringAfterLast('/')?.ifBlank { "folder" } ?: "folder"
        }
        val label = friendlyLabelFor(treeUri, treeDocId, displayName)
        return TreeDescriptor(
            treeUri = treeUri.toString(),
            displayName = displayName,
            label = label,
            canonicalPath = canonicalPath,
        )
    }

    companion object {
        private const val LOG_TAG = "AndroidFolderFileSystem"
        private val PNG_SIG = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        fun canonicalPathFor(treeUri: Uri, treeDocId: String? = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()): String? {
            if (treeDocId.isNullOrBlank()) return null
            val authority = treeUri.authority.orEmpty()
            return if (authority == "com.android.externalstorage.documents") {
                treeDocId.trimEnd('/')
            } else {
                "$authority/$treeDocId".trimEnd('/')
            }
        }

        fun friendlyLabelFor(treeUri: Uri, treeDocId: String?, fallbackName: String): String {
            if (treeUri.authority == "com.android.externalstorage.documents" && !treeDocId.isNullOrBlank()) {
                val rel = treeDocId.substringAfter(':', "").trim('/')
                if (rel.isNotEmpty()) {
                    return rel.split('/').filter(String::isNotBlank).joinToString(" › ")
                }
            }
            return fallbackName
        }

        private fun ByteArray.toHex(): String {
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

private class WalkListingStopped : Exception()

private class WalkDirWork(
    val docId: String,
    val prefix: String,
    val name: String,
    val siblingDirs: List<String>,
    val siblingFiles: List<String>,
)

private class WalkRawFile(
    val doc: FolderDocument,
    val relPath: String,
    val ext: String?,
    val isVirtualOrPartial: Boolean,
)

/**
 * Pure Stage 1-3 SAF tree walker shared by [AndroidFolderFileSystem.walk] and direct JVM tests.
 * Performs Phase A immediate directory classification and Phase B tree detection BEFORE any
 * PrivateScreens / screenshot-header file reads.
 */
internal fun walkDocumentTree(
    treeUri: String,
    rootId: String,
    isLocalExternal: Boolean,
    includeSoftwarePackages: Boolean,
    classifier: SoftwarePackageClassifier,
    screenshotCache: FolderScreenshotCache,
    shouldStop: () -> Boolean,
    checkCanceled: () -> Unit,
    listChildren: (String) -> List<FolderDocument>,
    detectScreenshot: (FolderFile, String) -> Boolean?,
    readScreenshotBytes: (FolderFile, String) -> ByteArray?,
    logError: (String, Throwable) -> Unit,
    privateScreensOverride: PrivateScreens? = PrivateScreens.current,
): WalkOutcome {
    var deferredPartials = 0L
    val unreadTimes = LinkedHashMap<String, Long?>()
    val unreadPhotos = ArrayList<PreOptInEntry>()
    val photoPlaceholders = ArrayList<WalkedFile>()
    val skippedPaths = HashSet<String>()
    val unreachablePrefixes = HashSet<String>()
    val phaseAShown = ArrayList<String>()
    val phaseASilent = ArrayList<String>()
    val emptyDirs = ArrayList<String>()
    val rawFiles = ArrayList<WalkRawFile>()
    var excludedPackages: List<String> = emptyList()
    var silentExcludedPackages: List<String> = emptyList()
    var retirePackages: List<String> = emptyList()

    val files = try {
        // Stage 1: iterative SAF walk with Phase A immediate directory classification.
        val seen = HashSet<String>().apply { add(rootId) }
        val stack = ArrayDeque<WalkDirWork>().apply {
            addLast(WalkDirWork(rootId, "", "", emptyList(), emptyList()))
        }

        while (stack.isNotEmpty()) {
            val work = stack.removeLast()
            checkCanceled()
            if (shouldStop()) throw WalkListingStopped()
            val entries = listChildren(work.docId)
            val isRoot = work.prefix.isEmpty()

            val childDirs = ArrayList<String>()
            val childFiles = ArrayList<String>()
            val pendingSubdirs = ArrayList<Triple<String, String, String>>()
            val pendingFiles = ArrayList<WalkRawFile>()
            val dirSkipped = ArrayList<String>()
            val dirUnreachable = ArrayList<String>()
            val dirSilentCacheSubdirs = ArrayList<String>()
            var dirDeferredPartials = 0L

            for (doc in entries) {
                if (isJunkEntry(doc.name)) continue
                val isVirtualOrPartial = doc.flags and (Document.FLAG_VIRTUAL_DOCUMENT or Document.FLAG_PARTIAL) != 0
                val relPath = if (isRoot) doc.name else "${work.prefix}/${doc.name}"
                if (doc.directory) {
                    if (!isValidRelativePath(relPath)) continue
                    if (isPhotoLibraryPackageDir(doc.name)) {
                        dirSkipped.add(relPath)
                        continue
                    }
                    childDirs.add(doc.name)
                    if (!includeSoftwarePackages && SoftwarePackages.isSilentCacheDirName(doc.name)) {
                        dirSilentCacheSubdirs.add(relPath)
                        continue
                    }
                    if (isVirtualOrPartial) {
                        dirSkipped.add(relPath)
                        dirUnreachable.add(relPath)
                        continue
                    }
                    pendingSubdirs.add(Triple(doc.file.documentId, relPath, doc.name))
                } else {
                    val ext = extensionLower(doc.name)
                    if (isVirtualOrPartial) {
                        if (ext in SUPPORTED_STILL_EXTENSIONS) {
                            childFiles.add(doc.name)
                            if (isValidRelativePath(relPath)) {
                                pendingFiles.add(WalkRawFile(doc, relPath, ext, true))
                            }
                        } else if (isValidRelativePath(relPath)) {
                            dirSkipped.add(relPath)
                        }
                        continue
                    }
                    if (isPartialDownload(doc.name)) {
                        dirDeferredPartials++
                        if (isValidRelativePath(relPath)) dirSkipped.add(relPath)
                        continue
                    }
                    childFiles.add(doc.name)
                    if (isValidRelativePath(relPath)) {
                        pendingFiles.add(WalkRawFile(doc, relPath, ext, false))
                    }
                }
            }

            if (!isRoot && !includeSoftwarePackages) {
                when (
                    classifier.classifyImmediateDir(
                        dirName = work.name,
                        childDirs = childDirs,
                        childFiles = childFiles,
                        siblingDirs = work.siblingDirs,
                        siblingFiles = work.siblingFiles,
                    )
                ) {
                    ImmediateDirClass.SILENT_CACHE,
                    ImmediateDirClass.EXCLUDE_EMPTY_PACKAGE,
                    -> {
                        phaseASilent.add(work.prefix)
                        continue
                    }
                    ImmediateDirClass.EXCLUDE_PACKAGE -> {
                        phaseAShown.add(work.prefix)
                        continue
                    }
                    ImmediateDirClass.KEEP -> Unit
                }
            }

            deferredPartials += dirDeferredPartials
            skippedPaths.addAll(dirSkipped)
            unreachablePrefixes.addAll(dirUnreachable)
            phaseASilent.addAll(dirSilentCacheSubdirs)
            if (!isRoot && childDirs.isEmpty() && childFiles.isEmpty()) {
                emptyDirs.add(work.prefix)
            }
            rawFiles.addAll(pendingFiles)
            for (i in pendingSubdirs.lastIndex downTo 0) {
                val (docId, relPath, name) = pendingSubdirs[i]
                if (!seen.add(docId)) throw IncompleteFolderListing()
                val needsSiblings = !includeSoftwarePackages &&
                    SoftwarePackages.needsSiblingsForImmediateDir(name)
                stack.addLast(
                    WalkDirWork(
                        docId,
                        relPath,
                        name,
                        if (needsSiblings) childDirs else emptyList(),
                        if (needsSiblings) childFiles else emptyList(),
                    ),
                )
            }
        }

        // Stage 2: Phase B tree detection & filtering BEFORE any PrivateScreens / detectScreenshot reads.
        if (!includeSoftwarePackages) {
            val hits = classifier.detectTreePackages(rawFiles.map { it.relPath }, emptyDirs)
            val shown = ArrayList<String>(phaseAShown)
            val silent = ArrayList<String>(phaseASilent)
            for (hit in hits) {
                if (SoftwarePackages.prefixOverlapsBlockedCi(hit.relPath, unreachablePrefixes)) {
                    continue
                }
                if (hit.silent || hit.empty) {
                    silent.add(hit.relPath)
                } else {
                    shown.add(hit.relPath)
                }
            }
            excludedPackages = SoftwarePackages.mergePrefixesCi(shown)
            val filteredSilent = silent.filterNot { SoftwarePackages.pathUnderPrefixesCi(it, excludedPackages) }
            silentExcludedPackages = SoftwarePackages.mergePrefixesCi(filteredSilent)
            retirePackages = SoftwarePackages.mergePrefixesCi(excludedPackages + silentExcludedPackages)
            if (retirePackages.isNotEmpty()) {
                rawFiles.removeAll { SoftwarePackages.pathUnderPrefixesCi(it.relPath, retirePackages) }
                skippedPaths.removeAll { SoftwarePackages.pathUnderPrefixesCi(it, retirePackages) }
            }
        }

        // Stage 3: Post-filter metadata, placeholders, PrivateScreens & screenshot probes ONLY on surviving files.
        val kept = ArrayList<WalkedFile>(rawFiles.size)
        for (raw in rawFiles) {
            checkCanceled()
            val doc = raw.doc
            val relPath = raw.relPath
            val ext = raw.ext
            val size = doc.file.size
            val modified = doc.file.modifiedMs
            fun noteUnread() {
                unreadTimes[relPath] = modified
                if (isStillPhotoExt(ext)) {
                    unreadPhotos.add(
                        PreOptInEntry(
                            relPath,
                            doc.file.documentId,
                            size?.coerceAtLeast(0L) ?: 0L,
                            modified ?: 0L,
                        ),
                    )
                }
            }
            if (raw.isVirtualOrPartial) {
                photoPlaceholders.add(
                    WalkedFile(
                        relPath = relPath,
                        documentId = doc.file.documentId,
                        sizeBytes = (size ?: 0L).coerceAtLeast(0L),
                        modifiedMs = modified ?: 0L,
                        metadata = PlatformMetadata(
                            sizeBytes = (size ?: 0L).coerceAtLeast(0L),
                            modifiedMs = modified ?: 0L,
                            extension = ext,
                            mimeType = doc.mimeType,
                        ),
                        resident = false,
                    ),
                )
                continue
            }
            if (size == null || size < 0L || modified == null) {
                noteUnread()
                continue
            }
            // Filter before rename matching, cached classification and photo planning.
            if (privateScreensOverride?.hasHistory() == true &&
                size <= SCREENSHOT_MAX_BYTES
            ) {
                val cached = screenshotCache.lookup(treeUri, doc.file.documentId, size, modified)
                if (cached != false && shouldStop()) throw WalkListingStopped()
                val verdict = cached ?: detectScreenshot(doc.file, relPath)
                when (verdict) {
                    null -> {
                        noteUnread()
                        continue
                    }
                    true -> {
                        val bytes = readScreenshotBytes(doc.file, relPath)
                        if (bytes == null) {
                            noteUnread()
                            continue
                        }
                        if (privateScreensOverride.excludes(bytes, modified)) continue
                        if (cached == null) {
                            screenshotCache.put(treeUri, doc.file.documentId, size, modified, true)
                        }
                    }
                    false -> {
                        if (cached == null) {
                            screenshotCache.put(treeUri, doc.file.documentId, size, modified, false)
                        }
                    }
                }
            }
            kept.add(
                WalkedFile(
                    relPath = relPath,
                    documentId = doc.file.documentId,
                    sizeBytes = size,
                    modifiedMs = modified,
                    metadata = PlatformMetadata(
                        sizeBytes = size,
                        modifiedMs = modified,
                        extension = ext,
                        mimeType = doc.mimeType,
                    ),
                    resident = isLocalExternal,
                ),
            )
        }
        kept
    } catch (e: OperationCanceledException) {
        throw e
    } catch (_: WalkListingStopped) {
        return WalkOutcome.Stopped
    } catch (e: SoftwarePackageDetectorException) {
        logError("software package detector failed", e)
        return WalkOutcome.DetectorError
    } catch (_: SecurityException) {
        return WalkOutcome.PermissionLost
    } catch (_: IncompleteFolderListing) {
        return WalkOutcome.Unreadable
    } catch (_: Exception) {
        return WalkOutcome.Unreadable
    } finally {
        screenshotCache.flush()
    }

    val complete = unreadTimes.isEmpty() && unreachablePrefixes.isEmpty()
    if (complete) {
        val liveIds = files.mapNotNullTo(HashSet(files.size)) { it.documentId }
        if (screenshotCache.retainForTree(treeUri, liveIds)) {
            screenshotCache.flush()
        }
    }

    return WalkOutcome.Ok(
        files = files,
        unreadable = unreadTimes.size.toLong(),
        deferredPartials = deferredPartials,
        complete = complete,
        photoPlaceholders = photoPlaceholders,
        unreadTimes = unreadTimes,
        listedUnreadPhotos = unreadPhotos,
        skippedPaths = skippedPaths,
        unreachablePrefixes = unreachablePrefixes,
        excludedPackages = excludedPackages,
        silentExcludedPackages = silentExcludedPackages,
        retirePackages = retirePackages,
    )
}
