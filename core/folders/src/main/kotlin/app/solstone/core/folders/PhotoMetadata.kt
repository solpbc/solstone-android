// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.util.Locale

const val MAX_HEADER_READ_BYTES: Long = 256L * 1024L
const val MAX_SIDECAR_BYTES: Long = 256L * 1024L

private const val MAX_EXIF_ENTRIES = 1_000
private const val MAX_EXIF_DEPTH = 3
private const val MAX_IFD_VALUE_BYTES = 64 * 1024
private const val MAX_CHUNKS_OR_BOXES = 4_096

enum class StillFormat(val canonicalExtension: String) {
    JPEG("jpg"),
    PNG("png"),
    WEBP("webp"),
    TIFF("tiff"),
    HEIF("heic"),
    GIF("gif"),
    BMP("bmp"),
}

val SUPPORTED_STILL_EXTENSIONS: Set<String> = setOf(
    "jpg", "jpeg", "png", "webp", "tif", "tiff", "heic", "heif", "gif", "bmp",
)

val RAW_SIDECAR_COMPANION_EXTENSIONS: Set<String> = setOf(
    "dng", "cr2", "cr3", "nef", "arw", "raf", "orf", "rw2", "pef", "srw", "rwl", "iiq", "3fr",
)

private val PHOTO_LIBRARY_PACKAGE_SUFFIXES = listOf(
    ".photoslibrary",
    ".photolibrary",
    ".aplibrary",
    ".lrdata",
    ".lrcat-data",
)

private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
private val DCF_CAMERA_DIR_REGEX = Regex("^[0-9]{3}[a-z0-9_]{5}$")
private val ANDROID_SOFTWARE_SCREENSHOT_REGEX = Regex("^Android .+")

fun isPhotoLibraryPackageDir(name: String): Boolean {
    val lower = name.lowercase(Locale.ROOT)
    return PHOTO_LIBRARY_PACKAGE_SUFFIXES.any { lower.endsWith(it) }
}

fun isPhotoLibraryPackagePath(relPath: String): Boolean =
    relPath.split('/', '\\').any(::isPhotoLibraryPackageDir)

/** True strictly when [treeUri] is backed by Android's local ExternalStorageProvider. */
fun isExternalStorageTreeUri(treeUri: String): Boolean {
    val authority = runCatching { URI(treeUri).authority }.getOrNull()
        ?: treeUri.substringAfter("://", "").substringBefore('/').ifEmpty { null }
    return authority.equals(EXTERNAL_STORAGE_AUTHORITY, ignoreCase = true)
}

/**
 * Extracts normalized lowercase storage-relative path segments (after any volume prefix such as
 * `primary:` or `1A2B-3C4D:`) by combining [canonicalPath] and [relPath].
 */
internal fun effectiveStorageSegments(canonicalPath: String?, relPath: String): List<String> {
    val rootSegments = canonicalPath
        ?.trim()
        ?.let { raw ->
            val afterVolume = if (raw.contains(':')) raw.substringAfter(':') else raw
            afterVolume.split('/', '\\').map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
        }
        ?: emptyList()
    val relSegments = relPath
        .split('/', '\\')
        .map { it.trim().lowercase(Locale.ROOT) }
        .filter(String::isNotEmpty)
    return rootSegments + relSegments
}

/**
 * True when [relPath] (within a folder at [canonicalPath]) sits inside either of the two standard
 * Android screenshot subtrees (`DCIM/Screenshots` on Samsung/Xiaomi/OPPO/Realme or
 * `Pictures/Screenshots` on Pixel/AOSP), regardless of whether the owner picked `DCIM/`,
 * `Pictures/`, `Screenshots/` directly, or a parent directory containing either subtree.
 */
fun isAndroidScreenshotSubtree(canonicalPath: String?, relPath: String): Boolean {
    val segs = effectiveStorageSegments(canonicalPath, relPath)
    if (segs.size < 2) return false
    // Check directory components only (exclude the final file segment).
    val dirCount = (segs.size - 1).coerceAtLeast(0)
    for (i in 0 until dirCount - 1) {
        val parent = segs[i]
        val child = segs[i + 1]
        if ((parent == "dcim" || parent == "pictures") && child == "screenshots") {
            return true
        }
    }
    return false
}

/**
 * Strict allowlist for trusted Android camera-folder attribution.
 *
 * Requires an `ExternalStorageProvider` tree URI (`com.android.externalstorage.documents`),
 * rejects every screenshot subtree (`DCIM/Screenshots`, `Pictures/Screenshots`, or any nested
 * `screenshots` directory), and grants [FolderOriginSignal.TRUSTED_CAMERA_FOLDER] ONLY to
 * `DCIM/Camera` or DCF 8-character camera directories (`DCIM/100ANDRO`, `DCIM/100MEDIA`, etc.).
 * Unlisted third-party subdirectories under `DCIM/` (such as `DCIM/Instagram` or `DCIM/WhatsApp`)
 * remain [FolderOriginSignal.NONE].
 */
fun androidFolderOriginSignal(
    treeUri: String,
    canonicalPath: String?,
    relPath: String,
): FolderOriginSignal {
    if (!isExternalStorageTreeUri(treeUri)) return FolderOriginSignal.NONE
    val segs = effectiveStorageSegments(canonicalPath, relPath)
    if (segs.size < 3) return FolderOriginSignal.NONE
    val dirs = segs.subList(0, segs.size - 1)
    if (dirs.any { it == "screenshots" }) return FolderOriginSignal.NONE
    if (dirs.size >= 2 && dirs[0] == "dcim") {
        val sub = dirs[1]
        if (sub == "camera" || DCF_CAMERA_DIR_REGEX.matches(sub)) {
            return FolderOriginSignal.TRUSTED_CAMERA_FOLDER
        }
    }
    return FolderOriginSignal.NONE
}

/** Suggests [FolderInterpretation.PERSONAL_PHOTO_COLLECTION] only when picking `DCIM/Camera`. */
fun suggestFolderInterpretation(treeUri: String, canonicalPath: String?): FolderInterpretation {
    if (!isExternalStorageTreeUri(treeUri) || canonicalPath.isNullOrBlank()) {
        return FolderInterpretation.MIXED
    }
    val afterVolume = if (canonicalPath.contains(':')) canonicalPath.substringAfter(':') else canonicalPath
    val dirs = afterVolume.split('/', '\\').map { it.trim().lowercase(Locale.ROOT) }.filter(String::isNotEmpty)
    return if (dirs == listOf("dcim", "camera")) {
        FolderInterpretation.PERSONAL_PHOTO_COLLECTION
    } else {
        FolderInterpretation.MIXED
    }
}

sealed class SidecarMatch {
    abstract val state: SidecarPairingState
    open val uniquePath: String? get() = null

    data object None : SidecarMatch() {
        override val state: SidecarPairingState get() = SidecarPairingState.NONE
    }

    data class Unique(override val uniquePath: String) : SidecarMatch() {
        override val state: SidecarPairingState get() = SidecarPairingState.UNIQUE
    }

    data object Ambiguous : SidecarMatch() {
        override val state: SidecarPairingState get() = SidecarPairingState.AMBIGUOUS
    }
}

private fun splitDirAndName(relPath: String): Pair<String, String> {
    val idx = relPath.lastIndexOf('/')
    return if (idx >= 0) relPath.substring(0, idx) to relPath.substring(idx + 1) else "" to relPath
}

private fun splitStemAndExt(fileName: String): Pair<String, String>? {
    val dot = fileName.lastIndexOf('.')
    if (dot <= 0 || dot >= fileName.length - 1) return null
    return fileName.substring(0, dot) to fileName.substring(dot + 1).lowercase(Locale.ROOT)
}

private fun isStillOrRawExtension(ext: String): Boolean =
    ext in SUPPORTED_STILL_EXTENSIONS || ext in RAW_SIDECAR_COMPANION_EXTENSIONS

fun pairXmpSidecars(relPaths: List<String>): Map<String, SidecarMatch> {
    class DirBucket {
        val xmpByLowerName = LinkedHashMap<String, String>()
        val stemCounts = LinkedHashMap<String, Int>()
        val stills = ArrayList<Triple<String, String, String>>()
    }

    val dirs = LinkedHashMap<String, DirBucket>()
    for (rel in relPaths) {
        if (isPhotoLibraryPackagePath(rel)) continue
        val (dir, name) = splitDirAndName(rel)
        val (stem, ext) = splitStemAndExt(name) ?: continue
        val bucket = dirs.getOrPut(dir) { DirBucket() }
        if (ext == "xmp") {
            bucket.xmpByLowerName[name.lowercase(Locale.ROOT)] = rel
        } else if (isStillOrRawExtension(ext)) {
            val lowerStem = stem.lowercase(Locale.ROOT)
            bucket.stemCounts[lowerStem] = (bucket.stemCounts[lowerStem] ?: 0) + 1
            if (ext in SUPPORTED_STILL_EXTENSIONS) {
                bucket.stills.add(Triple(rel, name.lowercase(Locale.ROOT), lowerStem))
            }
        }
    }

    val out = LinkedHashMap<String, SidecarMatch>()
    for (bucket in dirs.values) {
        for ((rel, lowerName, lowerStem) in bucket.stills) {
            val exactXmp = "$lowerName.xmp"
            val stemXmp = "$lowerStem.xmp"
            val exactPath = bucket.xmpByLowerName[exactXmp]
            val stemPath = bucket.xmpByLowerName[stemXmp]
            val matched = when {
                exactPath != null -> SidecarMatch.Unique(exactPath)
                stemPath != null -> if ((bucket.stemCounts[lowerStem] ?: 0) == 1) {
                    SidecarMatch.Unique(stemPath)
                } else {
                    SidecarMatch.Ambiguous
                }
                else -> SidecarMatch.None
            }
            out[rel] = matched
        }
    }
    return out
}

fun detectRecognizedExport(relPaths: List<String>): RecognizedExportHint? {
    var hasArchiveBrowser = false
    var hasTakeoutGooglePhotos = false
    var hasGooglePhotosDir = false
    var hasTakeoutJsonMarker = false
    var hasPhotoUnderGooglePhotos = false

    for (rel in relPaths) {
        val lower = rel.lowercase(Locale.ROOT)
        if (lower == "archive_browser.html" || lower.endsWith("/archive_browser.html")) {
            hasArchiveBrowser = true
        }
        val inTakeoutGp = lower.startsWith("takeout/google photos/") || lower.contains("/takeout/google photos/")
        val inGp = inTakeoutGp || lower.startsWith("google photos/") || lower.contains("/google photos/")
        if (inTakeoutGp) hasTakeoutGooglePhotos = true
        if (inGp) {
            hasGooglePhotosDir = true
            if (lower.endsWith("/metadata.json") ||
                lower.endsWith(".supplemental-metadata.json") ||
                lower.endsWith(".supplemental-metadat.json") ||
                lower.endsWith(".suppl.json")
            ) {
                hasTakeoutJsonMarker = true
            }
            val (_, fileName) = splitDirAndName(lower)
            val ext = splitStemAndExt(fileName)?.second
            if (ext != null && ext in SUPPORTED_STILL_EXTENSIONS) {
                hasPhotoUnderGooglePhotos = true
            }
        }
    }

    if (hasArchiveBrowser && hasTakeoutGooglePhotos) {
        return RecognizedExportHint(
            kind = "google_takeout",
            marker = "Takeout/archive_browser.html + Takeout/Google Photos/",
            note = "This folder contains a Google Takeout Photos export; folder sync keeps ordinary file activity and image metadata without Google JSON sidecar enrichment.",
        )
    }
    if (hasGooglePhotosDir && hasTakeoutJsonMarker && hasPhotoUnderGooglePhotos) {
        return RecognizedExportHint(
            kind = "google_takeout",
            marker = "Google Photos/ with Takeout metadata JSON",
            note = "This folder contains a Google Takeout Photos export; folder sync keeps ordinary file activity and image metadata without Google JSON sidecar enrichment.",
        )
    }
    return null
}

data class ExtractedPhotoMetadata(
    val format: StillFormat? = null,
    val width: Int? = null,
    val height: Int? = null,
    val orientation: Int? = null,
    val captureTime: CaptureTimeEvidence = CaptureTimeEvidence.Missing,
    val location: CandidateLocation? = null,
    val cameraMake: String? = null,
    val cameraModel: String? = null,
    val rating: RatedValue? = null,
    val caption: TextFieldWithProvenance? = null,
    val keywords: List<TextFieldWithProvenance> = emptyList(),
    val label: TextFieldWithProvenance? = null,
    val hasScreenshotMark: Boolean = false,
    val gpsIfdRedacted: Boolean = false,
    val headerBytesRead: Long = 0L,
)

data class ParsedXmp(
    val rating: Double? = null,
    val label: String? = null,
    val caption: String? = null,
    val keywords: List<String> = emptyList(),
    val captureTime: CaptureTimeEvidence = CaptureTimeEvidence.Missing,
    val userCommentScreenshot: Boolean = false,
)

/** Random-access byte source backed by a FileChannel, RandomAccessFile, or in-memory ByteArray. */
interface SeekableByteSource {
    val length: Long
    @Throws(IOException::class)
    fun readAt(offset: Long, dest: ByteArray, destOffset: Int, count: Int): Int
}

class ByteArraySeekableSource(private val data: ByteArray) : SeekableByteSource {
    override val length: Long get() = data.size.toLong()
    override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, count: Int): Int {
        if (offset < 0L || offset >= data.size.toLong() || count <= 0) return -1
        val avail = minOf(count.toLong(), data.size.toLong() - offset).toInt()
        System.arraycopy(data, offset.toInt(), dest, destOffset, avail)
        return avail
    }
}

private class BoundedReader(
    private val source: SeekableByteSource,
    private val limit: Long,
) {
    val fileLength: Long = source.length
    var position: Long = 0L
        private set
    var bytesRead: Long = 0L
        private set

    fun seek(offset: Long) {
        position = offset
    }

    fun readExact(dest: ByteArray): Boolean {
        val need = dest.size.toLong()
        if (bytesRead + need > limit || position < 0L || position + need > fileLength) return false
        var filled = 0
        while (filled < dest.size) {
            val n = source.readAt(position, dest, filled, dest.size - filled)
            if (n <= 0) return false
            filled += n
            position += n.toLong()
            bytesRead += n.toLong()
        }
        return true
    }

    fun readBytes(len: Int): ByteArray? {
        if (len < 0) return null
        if (len == 0) return ByteArray(0)
        if (bytesRead + len.toLong() > limit || position < 0L || position + len.toLong() > fileLength) return null
        val buf = ByteArray(len)
        return if (readExact(buf)) buf else null
    }

    fun readAt(offset: Long, len: Int): ByteArray? {
        if (len < 0 || offset < 0L || offset + len.toLong() > fileLength) return null
        if (bytesRead + len.toLong() > limit) return null
        position = offset
        return readBytes(len)
    }
}

private data class MutableMeta(
    var format: StillFormat? = null,
    var width: Int? = null,
    var height: Int? = null,
    var orientation: Int? = null,
    var captureTime: CaptureTimeEvidence = CaptureTimeEvidence.Missing,
    var location: CandidateLocation? = null,
    var cameraMake: String? = null,
    var cameraModel: String? = null,
    var software: String? = null,
    var rating: RatedValue? = null,
    var caption: TextFieldWithProvenance? = null,
    var keywords: List<TextFieldWithProvenance> = emptyList(),
    var label: TextFieldWithProvenance? = null,
    var hasScreenshotMark: Boolean = false,
    var gpsIfdRedacted: Boolean = false,
) {
    fun build(headerBytesRead: Long): ExtractedPhotoMetadata {
        val androidShot = software?.trim()?.let { sw ->
            ANDROID_SOFTWARE_SCREENSHOT_REGEX.matches(sw) && cameraMake.isNullOrBlank()
        } == true
        return ExtractedPhotoMetadata(
            format = format,
            width = width,
            height = height,
            orientation = orientation,
            captureTime = captureTime,
            location = location,
            cameraMake = cameraMake,
            cameraModel = cameraModel,
            rating = rating,
            caption = caption,
            keywords = keywords,
            label = label,
            hasScreenshotMark = hasScreenshotMark || androidShot,
            gpsIfdRedacted = gpsIfdRedacted,
            headerBytesRead = headerBytesRead,
        )
    }
}

fun inspectStillHeader(bytes: ByteArray): ExtractedPhotoMetadata? =
    inspectStillHeader(ByteArraySeekableSource(bytes))

@Throws(IOException::class)
fun inspectStillHeader(source: SeekableByteSource): ExtractedPhotoMetadata? {
    val r = BoundedReader(source, MAX_HEADER_READ_BYTES)
    if (r.fileLength < 12L) return null
    val magic = r.readBytes(12) ?: return null
    r.seek(0L)

    val parsed = when {
        magic[0] == 0xFF.toByte() && magic[1] == 0xD8.toByte() -> parseJpeg(r)
        startsWith(magic, PNG_SIG) -> parsePng(r)
        matchesAscii(magic, 0, "RIFF") && matchesAscii(magic, 8, "WEBP") -> parseWebp(r)
        matchesAscii(magic, 0, "II*\u0000") || matchesAscii(magic, 0, "MM\u0000*") -> parseTiffStream(r)
        matchesAscii(magic, 4, "ftyp") -> parseHeif(r)
        matchesAscii(magic, 0, "GIF87a") || matchesAscii(magic, 0, "GIF89a") -> parseGif(r)
        magic[0] == 'B'.code.toByte() && magic[1] == 'M'.code.toByte() -> parseBmp(r)
        else -> null
    } ?: return null

    return parsed.build(r.bytesRead)
}

fun mergeSidecarXmp(
    meta: ExtractedPhotoMetadata,
    sidecarState: SidecarPairingState,
    sidecarBytes: ByteArray?,
): ExtractedPhotoMetadata {
    if (sidecarState != SidecarPairingState.UNIQUE || sidecarBytes == null) return meta
    val parsed = parseXmpBytes(sidecarBytes, CaptureTimeProvenance.SIDECAR)
    var out = meta
    parsed.rating?.takeIf(Double::isFinite)?.let { r ->
        out = out.copy(rating = RatedValue(r, MetadataProvenance.SIDECAR_XMP))
    }
    parsed.label?.let { l ->
        out = out.copy(label = TextFieldWithProvenance(l, MetadataProvenance.SIDECAR_XMP))
    }
    parsed.caption?.let { c ->
        out = out.copy(caption = TextFieldWithProvenance(c, MetadataProvenance.SIDECAR_XMP))
    }
    if (parsed.keywords.isNotEmpty()) {
        out = out.copy(keywords = parsed.keywords.map { TextFieldWithProvenance(it, MetadataProvenance.SIDECAR_XMP) })
    }
    if (out.captureTime is CaptureTimeEvidence.Missing && parsed.captureTime !is CaptureTimeEvidence.Missing) {
        out = out.copy(captureTime = parsed.captureTime)
    }
    return out
}

private fun applyEmbeddedXmp(meta: MutableMeta, xmpBytes: ByteArray) {
    if (xmpBytes.isNotEmpty() && (xmpBytes.all { it == 0.toByte() } || xmpBytes.containsZeroRedactionRun())) {
        meta.gpsIfdRedacted = true
    }
    val parsed = parseXmpBytes(xmpBytes, CaptureTimeProvenance.EMBEDDED_XMP)
    parsed.rating?.takeIf(Double::isFinite)?.let { r ->
        meta.rating = RatedValue(r, MetadataProvenance.EMBEDDED_XMP)
    }
    parsed.label?.let { l ->
        meta.label = TextFieldWithProvenance(l, MetadataProvenance.EMBEDDED_XMP)
    }
    parsed.caption?.let { c ->
        meta.caption = TextFieldWithProvenance(c, MetadataProvenance.EMBEDDED_XMP)
    }
    if (parsed.keywords.isNotEmpty()) {
        meta.keywords = parsed.keywords.map { TextFieldWithProvenance(it, MetadataProvenance.EMBEDDED_XMP) }
    }
    if (meta.captureTime is CaptureTimeEvidence.Missing && parsed.captureTime !is CaptureTimeEvidence.Missing) {
        meta.captureTime = parsed.captureTime
    }
    if (parsed.userCommentScreenshot && meta.cameraMake == null && meta.cameraModel == null) {
        meta.hasScreenshotMark = true
    }
}

private fun orientDimensions(width: Int, height: Int, orientation: Int?): Pair<Int, Int> =
    if (orientation != null && orientation in 5..8) height to width else width to height

// ── JPEG ─────────────────────────────────────────────────────────────────────

private fun parseJpeg(r: BoundedReader): MutableMeta? {
    r.seek(2L)
    var pos = 2L
    val meta = MutableMeta(format = StillFormat.JPEG)
    var rawDims: Pair<Int, Int>? = null
    var exifBytes: ByteArray? = null
    var xmpBytes: ByteArray? = null

    for (iter in 0 until MAX_CHUNKS_OR_BOXES) {
        if (pos + 2L > r.fileLength) break
        val pair = r.readBytes(2) ?: break
        pos += 2L
        if (pair[0] != 0xFF.toByte()) return null
        var marker = pair[1].toInt() and 0xFF
        while (marker == 0xFF) {
            if (pos >= r.fileLength) break
            val b = r.readBytes(1) ?: break
            pos += 1L
            marker = b[0].toInt() and 0xFF
        }
        if (marker == 0xDA || marker == 0xD9) break
        if (marker in 0xD0..0xD7 || marker == 0x01 || marker == 0x00) continue
        val lenBuf = r.readBytes(2) ?: break
        pos += 2L
        val segLen = u16be(lenBuf, 0).toLong()
        if (segLen < 2L || pos + (segLen - 2L) > r.fileLength) return null
        val payloadLen = (segLen - 2L).toInt()
        val nextPos = pos + (segLen - 2L)

        if (marker in SOF_MARKERS && payloadLen >= 5 && rawDims == null) {
            val sof = r.readBytes(5)
            if (sof != null) {
                val h = u16be(sof, 1)
                val w = u16be(sof, 3)
                if (w > 0 && h > 0) rawDims = w to h
            }
        } else if (marker == 0xE1 && payloadLen in 6..(128 * 1024)) {
            val prefixLen = minOf(payloadLen, 29)
            val prefix = r.readBytes(prefixLen)
            if (prefix != null) {
                if (startsWith(prefix, EXIF_PREFIX) && exifBytes == null) {
                    val rest = r.readBytes(payloadLen - prefixLen)
                    if (rest != null) {
                        val full = ByteArray(payloadLen - 6)
                        System.arraycopy(prefix, 6, full, 0, prefixLen - 6)
                        System.arraycopy(rest, 0, full, prefixLen - 6, rest.size)
                        exifBytes = full
                    }
                } else if (startsWith(prefix, XMP_APP1_PREFIX) && xmpBytes == null) {
                    val rest = r.readBytes(payloadLen - prefixLen)
                    if (rest != null) xmpBytes = rest
                } else if (prefix.all { it == 0.toByte() }) {
                    // Android MediaProvider / OEM FUSE redaction can zero-fill an entire APP1 XMP segment in-place.
                    val rest = r.readBytes(payloadLen - prefixLen)
                    if (rest != null && rest.all { it == 0.toByte() }) {
                        meta.gpsIfdRedacted = true
                    }
                }
            }
        }

        pos = nextPos
        r.seek(pos)
    }

    val (rawW, rawH) = rawDims ?: return null
    exifBytes?.let { applyTiffExifBlob(meta, it) }
    xmpBytes?.let { applyEmbeddedXmp(meta, it) }
    val (w, h) = orientDimensions(rawW, rawH, meta.orientation)
    meta.width = w
    meta.height = h
    return meta
}

// ── PNG ──────────────────────────────────────────────────────────────────────

private fun parsePng(r: BoundedReader): MutableMeta? {
    r.seek(8L)
    var pos = 8L
    val meta = MutableMeta(format = StillFormat.PNG)
    var sawIhdr = false
    var rawDims: Pair<Int, Int>? = null
    var exifBytes: ByteArray? = null
    var xmpBytes: ByteArray? = null

    for (iter in 0 until MAX_CHUNKS_OR_BOXES) {
        if (pos + 12L > r.fileLength) break
        val hdr = r.readBytes(8) ?: break
        val chunkLen = u32be(hdr, 0)
        val kind = String(hdr, 4, 4, Charsets.US_ASCII)
        val nextPos = pos + 8L + chunkLen + 4L
        if (nextPos < pos || nextPos > r.fileLength) return null

        if (!sawIhdr) {
            if (kind != "IHDR" || chunkLen != 13L) return null
            val ihdr = r.readBytes(13) ?: return null
            val w = u32be(ihdr, 0).toInt()
            val h = u32be(ihdr, 4).toInt()
            if (w <= 0 || h <= 0) return null
            rawDims = w to h
            sawIhdr = true
        } else if (kind == "IEND") {
            break
        } else if (kind == "eXIf" && chunkLen <= 128L * 1024L && exifBytes == null) {
            exifBytes = r.readBytes(chunkLen.toInt())
        } else if (kind == "iTXt" && chunkLen <= 128L * 1024L) {
            val chunk = r.readBytes(chunkLen.toInt())
            if (chunk != null) {
                if (xmpBytes == null) {
                    extractPngItxtXmp(chunk)?.let { xmpBytes = it }
                }
                if (meta.software == null) {
                    extractPngItxtSoftware(chunk)?.let { meta.software = it }
                }
            }
        } else if (kind == "tEXt" && chunkLen <= 4096L) {
            val chunk = r.readBytes(chunkLen.toInt())
            if (chunk != null) {
                if (chunk.contentEquals(GNOME_SCREENSHOT_TEXT)) {
                    meta.hasScreenshotMark = true
                } else if (meta.software == null) {
                    extractPngTextSoftware(chunk)?.let { meta.software = it }
                }
            }
        }
        pos = nextPos
        r.seek(pos)
    }

    val (rawW, rawH) = rawDims ?: return null
    exifBytes?.let { applyTiffExifBlob(meta, it) }
    xmpBytes?.let { applyEmbeddedXmp(meta, it) }
    val (w, h) = orientDimensions(rawW, rawH, meta.orientation)
    meta.width = w
    meta.height = h
    return meta
}

private fun extractPngItxtXmp(chunk: ByteArray): ByteArray? {
    val prefix = "XML:com.adobe.xmp\u0000".toByteArray(Charsets.US_ASCII)
    if (!startsWith(chunk, prefix)) return null
    val off = prefix.size
    if (off + 4 > chunk.size || chunk[off] != 0.toByte()) return null
    var at = off + 2
    var zeros = 0
    while (at < chunk.size && zeros < 2) {
        if (chunk[at] == 0.toByte()) zeros++
        at++
    }
    if (zeros < 2 || at > chunk.size) return null
    return chunk.copyOfRange(at, chunk.size)
}

private fun extractPngTextSoftware(chunk: ByteArray): String? {
    val split = chunk.indexOf(0.toByte())
    if (split <= 0) return null
    val key = String(chunk, 0, split, Charsets.US_ASCII)
    if (key != "Software") return null
    return String(chunk, split + 1, chunk.size - split - 1, Charsets.UTF_8).trim().ifEmpty { null }
}

private fun extractPngItxtSoftware(chunk: ByteArray): String? {
    val keyEnd = chunk.indexOf(0.toByte())
    if (keyEnd <= 0 || keyEnd + 1 >= chunk.size) return null
    if (String(chunk, 0, keyEnd, Charsets.US_ASCII) != "Software") return null
    if (chunk[keyEnd + 1] != 0.toByte()) return null
    var at = keyEnd + 3
    var zeros = 0
    while (at < chunk.size && zeros < 2) {
        if (chunk[at] == 0.toByte()) zeros++
        at++
    }
    if (zeros < 2 || at > chunk.size) return null
    return String(chunk, at, chunk.size - at, Charsets.UTF_8).trim().ifEmpty { null }
}

// ── WebP ─────────────────────────────────────────────────────────────────────

private fun parseWebp(r: BoundedReader): MutableMeta? {
    r.seek(12L)
    var pos = 12L
    val meta = MutableMeta(format = StillFormat.WEBP)
    var rawDims: Pair<Int, Int>? = null
    var exifBytes: ByteArray? = null
    var xmpBytes: ByteArray? = null

    for (iter in 0 until MAX_CHUNKS_OR_BOXES) {
        if (pos + 8L > r.fileLength) break
        val hdr = r.readBytes(8) ?: break
        val fourcc = String(hdr, 0, 4, Charsets.US_ASCII)
        val chunkLen = u32le(hdr, 4)
        val padded = chunkLen + (chunkLen and 1L)
        val nextPos = pos + 8L + padded
        if (pos + 8L + chunkLen > r.fileLength || nextPos < pos) return null

        when {
            fourcc == "VP8X" && chunkLen >= 10L && rawDims == null -> {
                val b = r.readBytes(10)
                if (b != null) {
                    val w = 1 + ((b[4].toInt() and 0xFF) or ((b[5].toInt() and 0xFF) shl 8) or ((b[6].toInt() and 0xFF) shl 16))
                    val h = 1 + ((b[7].toInt() and 0xFF) or ((b[8].toInt() and 0xFF) shl 8) or ((b[9].toInt() and 0xFF) shl 16))
                    if (w > 0 && h > 0) rawDims = w to h
                }
            }
            fourcc == "VP8 " && chunkLen >= 10L && rawDims == null -> {
                val b = r.readBytes(10)
                if (b != null && b[3] == 0x9D.toByte() && b[4] == 0x01.toByte() && b[5] == 0x2A.toByte()) {
                    val w = u16le(b, 6) and 0x3FFF
                    val h = u16le(b, 8) and 0x3FFF
                    if (w > 0 && h > 0) rawDims = w to h
                }
            }
            fourcc == "VP8L" && chunkLen >= 5L && rawDims == null -> {
                val b = r.readBytes(5)
                if (b != null && b[0] == 0x2F.toByte()) {
                    val bits = u32le(b, 1)
                    val w = ((bits and 0x3FFFL) + 1L).toInt()
                    val h = (((bits ushr 14) and 0x3FFFL) + 1L).toInt()
                    if (w > 0 && h > 0) rawDims = w to h
                }
            }
            fourcc == "EXIF" && chunkLen <= 128L * 1024L && exifBytes == null -> {
                val b = r.readBytes(chunkLen.toInt())
                if (b != null) {
                    exifBytes = if (startsWith(b, EXIF_PREFIX)) b.copyOfRange(6, b.size) else b
                }
            }
            fourcc == "XMP " && chunkLen <= 128L * 1024L && xmpBytes == null -> {
                xmpBytes = r.readBytes(chunkLen.toInt())
            }
        }

        pos = nextPos
        r.seek(pos)
    }

    val (rawW, rawH) = rawDims ?: return null
    exifBytes?.let { applyTiffExifBlob(meta, it) }
    xmpBytes?.let { applyEmbeddedXmp(meta, it) }
    val (w, h) = orientDimensions(rawW, rawH, meta.orientation)
    meta.width = w
    meta.height = h
    return meta
}

// ── TIFF (stream-based, never reads pixel strips) ────────────────────────────

private fun parseTiffStream(r: BoundedReader): MutableMeta? {
    val hdr = r.readBytes(8) ?: return null
    val little = when {
        matchesAscii(hdr, 0, "II*\u0000") -> true
        matchesAscii(hdr, 0, "MM\u0000*") -> false
        else -> return null
    }
    val ifd0Off = u32(hdr, 4, little)
    if (ifd0Off < 8L || ifd0Off >= r.fileLength) return null

    val meta = MutableMeta(format = StillFormat.TIFF)
    val visited = HashSet<Long>()
    val ifd0 = readStreamIfd(r, ifd0Off, little, visited) ?: return null

    var rawW: Int? = null
    var rawH: Int? = null
    var exifIfdOff: Long? = null
    var gpsIfdOff: Long? = null
    var xmpBlob: ByteArray? = null

    for (entry in ifd0) {
        when (entry.tag) {
            256 -> rawW = entry.asU32(little)?.toInt()
            257 -> rawH = entry.asU32(little)?.toInt()
            271 -> meta.cameraMake = entry.asTrimmedString()
            272 -> meta.cameraModel = entry.asTrimmedString()
            274 -> meta.orientation = entry.asU16(little)
            305 -> meta.software = entry.asTrimmedString()
            700 -> xmpBlob = entry.value
            34_665 -> exifIfdOff = entry.asU32(little)
            34_853 -> gpsIfdOff = entry.asU32(little)
        }
    }

    exifIfdOff?.let { off ->
        readStreamIfd(r, off, little, visited)?.let { applyExifIfdEntries(meta, it) }
    }
    gpsIfdOff?.let { off ->
        readStreamIfd(r, off, little, visited)?.let { applyGpsIfdEntries(meta, it, little) }
    }
    xmpBlob?.let { applyEmbeddedXmp(meta, it) }

    val w = rawW ?: return null
    val h = rawH ?: return null
    if (w <= 0 || h <= 0) return null
    val (ow, oh) = orientDimensions(w, h, meta.orientation)
    meta.width = ow
    meta.height = oh
    return meta
}

private fun readStreamIfd(
    r: BoundedReader,
    offset: Long,
    little: Boolean,
    visited: MutableSet<Long>,
): List<TiffEntry>? {
    if (offset < 0L || offset >= r.fileLength || !visited.add(offset)) return null
    val countBytes = r.readAt(offset, 2) ?: return null
    val count = u16(countBytes, 0, little)
    if (count == 0) return emptyList()
    if (count > MAX_EXIF_ENTRIES) return null
    val tableLen = count * 12
    if (offset + 2L + tableLen.toLong() > r.fileLength) return null
    val table = r.readAt(offset + 2L, tableLen) ?: return null

    val entries = ArrayList<TiffEntry>(count)
    for (idx in 0 until count) {
        val base = idx * 12
        val tag = u16(table, base, little)
        val kind = u16(table, base + 2, little)
        val cnt = u32(table, base + 4, little)
        val unit = tiffTypeSize(kind) ?: continue
        val byteLenLong = cnt * unit.toLong()
        val maxLen = if (tag == 700) MAX_SIDECAR_BYTES else MAX_IFD_VALUE_BYTES.toLong()
        if (byteLenLong < 0L || byteLenLong > maxLen) continue
        val byteLen = byteLenLong.toInt()
        val value = if (byteLen <= 4) {
            table.copyOfRange(base + 8, base + 8 + byteLen)
        } else if (isNeededTiffTag(tag)) {
            val valOff = u32(table, base + 8, little)
            r.readAt(valOff, byteLen) ?: continue
        } else {
            continue
        }
        entries.add(TiffEntry(tag, kind, cnt, value))
    }
    return entries
}

private fun isNeededTiffTag(tag: Int): Boolean = tag in NEEDED_TIFF_TAGS

private val NEEDED_TIFF_TAGS = setOf(
    1, 2, 3, 4, 5, 6, 7, 13, 15, 17, 20, 22, 24, 26, 29, 31,
    256, 257, 271, 272, 274, 305, 700, 34_665, 34_853,
    36_867, 36_868, 36_881, 36_882, 37_510,
)

// ── HEIF / HEIC (ISO-BMFF, seeks over mdat so trailing meta works) ──────────

private fun parseHeif(r: BoundedReader): MutableMeta? {
    var pos = 0L
    var validBrand = false
    var metaRange: Pair<Long, Long>? = null
    var boxRedactedGps = false

    for (iter in 0 until MAX_CHUNKS_OR_BOXES) {
        if (pos + 8L > r.fileLength) break
        val hdr = readBmffBoxHeader(r, pos, r.fileLength) ?: if (validBrand && metaRange != null) break else return null
        when (hdr.type) {
            "ftyp" -> {
                val brandLen = minOf(hdr.end - hdr.payloadStart, 256L).toInt()
                val ftyp = r.readAt(hdr.payloadStart, brandLen)
                validBrand = ftyp != null && hasHeifBrand(ftyp)
                if (!validBrand) return null
            }
            "meta" -> if (metaRange == null) metaRange = hdr.payloadStart to hdr.end
            "loci", "\u00a9xyz", "GPS ", "GPS0" -> {
                if (isZeroFilledIsoLocationBox(r, hdr.payloadStart, hdr.end)) {
                    boxRedactedGps = true
                }
            }
            "udta", "moov" -> {
                if (scanContainerForRedactedLocationBoxes(r, hdr.payloadStart, hdr.end, depth = 0)) {
                    boxRedactedGps = true
                }
            }
        }
        pos = hdr.end
        if (validBrand && metaRange != null && boxRedactedGps) break
    }

    if (!validBrand) return null
    val meta = MutableMeta(format = StillFormat.HEIF, gpsIfdRedacted = boxRedactedGps)
    metaRange?.let { (metaStart, metaEnd) ->
        val childrenStart = metaStart + 4L
        if (childrenStart <= metaEnd) {
            parseHeifMetaChildren(r, childrenStart, metaEnd, meta)
        }
    }
    if (meta.width == null || meta.height == null) return null
    return meta
}

private fun isZeroFilledIsoLocationBox(r: BoundedReader, payloadStart: Long, boxEnd: Long): Boolean {
    val len = boxEnd - payloadStart
    if (len < 8L || len > 4096L) return false
    val bytes = r.readAt(payloadStart, len.toInt()) ?: return false
    return bytes.all { it == 0.toByte() }
}

private fun scanContainerForRedactedLocationBoxes(
    r: BoundedReader,
    start: Long,
    end: Long,
    depth: Int,
): Boolean {
    if (depth >= 3) return false
    var pos = start
    repeat(128) {
        if (pos + 8L > end) return false
        val hdr = readBmffBoxHeader(r, pos, end) ?: return false
        when (hdr.type) {
            "loci", "\u00a9xyz", "GPS ", "GPS0" -> {
                if (isZeroFilledIsoLocationBox(r, hdr.payloadStart, hdr.end)) return true
            }
            "udta", "meta" -> {
                val innerStart = if (hdr.type == "meta") hdr.payloadStart + 4L else hdr.payloadStart
                if (innerStart <= hdr.end && scanContainerForRedactedLocationBoxes(r, innerStart, hdr.end, depth + 1)) {
                    return true
                }
            }
        }
        pos = hdr.end
    }
    return false
}

private fun hasHeifBrand(ftyp: ByteArray): Boolean {
    if (ftyp.size < 8) return false
    if (String(ftyp, 0, 4, Charsets.US_ASCII) in HEIF_BRANDS) return true
    var at = 8
    while (at + 4 <= ftyp.size) {
        if (String(ftyp, at, 4, Charsets.US_ASCII) in HEIF_BRANDS) return true
        at += 4
    }
    return false
}

private val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "heim", "heis", "avif")

private data class BmffBox(val type: String, val payloadStart: Long, val end: Long)

private fun readBmffBoxHeader(r: BoundedReader, pos: Long, containerEnd: Long): BmffBox? {
    if (pos + 8L > containerEnd) return null
    val hdr = r.readAt(pos, 8) ?: return null
    val size32 = u32be(hdr, 0)
    val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
    val (headerLen, totalSize) = when {
        size32 == 1L -> {
            if (pos + 16L > containerEnd) return null
            val ext = r.readAt(pos + 8L, 8) ?: return null
            val size64 = u64be(ext, 0)
            if (size64 < 16L) return null
            16L to size64
        }
        size32 == 0L -> {
            val rem = containerEnd - pos
            if (rem < 8L) return null
            8L to rem
        }
        size32 < 8L -> return null
        else -> 8L to size32
    }
    val end = pos + totalSize
    if (end > containerEnd || end <= pos) return null
    return BmffBox(type, pos + headerLen, end)
}

private data class IlocExtent(val constructionMethod: Int, val offset: Long, val length: Long)

private fun parseHeifMetaChildren(r: BoundedReader, start: Long, end: Long, meta: MutableMeta) {
    var exifItemId: Long? = null
    var xmpItemId: Long? = null
    var ilocBytes: ByteArray? = null
    var idatRange: Pair<Long, Long>? = null
    var rawDims: Pair<Int, Int>? = null
    var irotAngle: Int? = null

    var pos = start
    for (iter in 0 until MAX_CHUNKS_OR_BOXES) {
        if (pos + 8L > end) break
        val hdr = readBmffBoxHeader(r, pos, end) ?: break
        val payloadLenLong = hdr.end - hdr.payloadStart
        when (hdr.type) {
            "iinf" -> if (payloadLenLong in 0L..(64L * 1024L)) {
                r.readAt(hdr.payloadStart, payloadLenLong.toInt())?.let { buf ->
                    val (exif, xmp) = parseHeifIinf(buf)
                    if (exifItemId == null) exifItemId = exif
                    if (xmpItemId == null) xmpItemId = xmp
                }
            }
            "iloc" -> if (payloadLenLong in 0L..(64L * 1024L)) {
                ilocBytes = r.readAt(hdr.payloadStart, payloadLenLong.toInt())
            }
            "idat" -> idatRange = hdr.payloadStart to hdr.end
            "iprp" -> {
                val (dims, rot) = parseHeifIprp(r, hdr.payloadStart, hdr.end, rawDims, irotAngle)
                rawDims = dims
                irotAngle = rot
            }
            "loci", "\u00a9xyz", "GPS ", "GPS0" -> {
                if (isZeroFilledIsoLocationBox(r, hdr.payloadStart, hdr.end)) {
                    meta.gpsIfdRedacted = true
                }
            }
            "udta" -> {
                if (scanContainerForRedactedLocationBoxes(r, hdr.payloadStart, hdr.end, depth = 1)) {
                    meta.gpsIfdRedacted = true
                }
            }
        }
        pos = hdr.end
    }

    ilocBytes?.let { iloc ->
        val items = parseHeifIloc(iloc)
        exifItemId?.let { id ->
            items[id]?.let { ext ->
                readHeifItem(r, ext, idatRange, 128 * 1024)?.let { rawExif ->
                    if (rawExif.size >= 10) {
                        val skip = u32be(rawExif, 0).toInt()
                        val bodyStart = 4 + skip
                        if (skip >= 0 && bodyStart in 4 until rawExif.size) {
                            val slice = rawExif.copyOfRange(bodyStart, rawExif.size)
                            val tiff = if (startsWith(slice, EXIF_PREFIX)) slice.copyOfRange(6, slice.size) else slice
                            applyTiffExifBlob(meta, tiff)
                        }
                    }
                }
            }
        }
        xmpItemId?.let { id ->
            items[id]?.let { ext ->
                readHeifItem(r, ext, idatRange, MAX_SIDECAR_BYTES.toInt())?.let { rawXmp ->
                    applyEmbeddedXmp(meta, rawXmp)
                }
            }
        }
    }

    rawDims?.let { (w, h) ->
        val (ow, oh) = if (irotAngle == 1 || irotAngle == 3) h to w else orientDimensions(w, h, meta.orientation)
        meta.width = ow
        meta.height = oh
    }
}

private fun parseHeifIprp(
    r: BoundedReader,
    start: Long,
    end: Long,
    initialDims: Pair<Int, Int>?,
    initialRot: Int?,
): Pair<Pair<Int, Int>?, Int?> {
    var rawDims = initialDims
    var irotAngle = initialRot
    var pos = start
    repeat(64) {
        if (pos + 8L > end) return rawDims to irotAngle
        val hdr = readBmffBoxHeader(r, pos, end) ?: return rawDims to irotAngle
        if (hdr.type == "ipco") {
            var sub = hdr.payloadStart
            for (subIter in 0 until 256) {
                if (sub + 8L > hdr.end) break
                val prop = readBmffBoxHeader(r, sub, hdr.end) ?: break
                val propLenLong = prop.end - prop.payloadStart
                if (prop.type == "ispe" && propLenLong >= 12L) {
                    r.readAt(prop.payloadStart, 12)?.let { b ->
                        val w = u32be(b, 4).toInt()
                        val h = u32be(b, 8).toInt()
                        if (w > 0 && h > 0) {
                            val prev = rawDims
                            if (prev == null || w.toLong() * h.toLong() > prev.first.toLong() * prev.second.toLong()) {
                                rawDims = w to h
                            }
                        }
                    }
                } else if (prop.type == "irot" && propLenLong >= 1L) {
                    r.readAt(prop.payloadStart, 1)?.let { b ->
                        irotAngle = b[0].toInt() and 0x03
                    }
                }
                sub = prop.end
            }
        }
        pos = hdr.end
    }
    return rawDims to irotAngle
}

private fun parseHeifIinf(bytes: ByteArray): Pair<Long?, Long?> {
    if (bytes.size < 6) return null to null
    val version = bytes[0].toInt() and 0xFF
    var pos = if (version == 0) 6 else 8
    if (pos > bytes.size) return null to null
    var exifId: Long? = null
    var xmpId: Long? = null
    for (iter in 0 until 1024) {
        if (pos + 8 > bytes.size) return exifId to xmpId
        val sizeLong = u32be(bytes, pos)
        if (sizeLong < 8L || pos.toLong() + sizeLong > bytes.size.toLong()) return exifId to xmpId
        val size = sizeLong.toInt()
        if (matchesAscii(bytes, pos + 4, "infe") && size >= 20) {
            val bodyStart = pos + 8
            val bodyEnd = pos + size
            val bodyLen = bodyEnd - bodyStart
            val infeVer = bytes[bodyStart].toInt() and 0xFF
            val id: Long
            val typeAt: Int
            val restAt: Int
            when {
                infeVer == 2 && bodyLen >= 12 -> {
                    id = u16be(bytes, bodyStart + 4).toLong()
                    typeAt = bodyStart + 8
                    restAt = bodyStart + 12
                }
                infeVer >= 3 && bodyLen >= 14 -> {
                    id = u32be(bytes, bodyStart + 4)
                    typeAt = bodyStart + 10
                    restAt = bodyStart + 14
                }
                else -> {
                    pos += size
                    continue
                }
            }
            if (matchesAscii(bytes, typeAt, "Exif") && exifId == null) {
                exifId = id
            } else if (matchesAscii(bytes, typeAt, "mime") && xmpId == null &&
                containsAscii(bytes, restAt, bodyEnd, "rdf+xml")
            ) {
                xmpId = id
            }
        }
        pos += size
    }
    return exifId to xmpId
}

private fun parseHeifIloc(bytes: ByteArray): Map<Long, IlocExtent> {
    val out = LinkedHashMap<Long, IlocExtent>()
    if (bytes.size < 8) return out
    val version = bytes[0].toInt() and 0xFF
    val offsetSize = (bytes[4].toInt() and 0xFF) ushr 4
    val lengthSize = bytes[4].toInt() and 0x0F
    val baseOffsetSize = (bytes[5].toInt() and 0xFF) ushr 4
    val indexSize = if (version == 1 || version == 2) bytes[5].toInt() and 0x0F else 0
    val validWidths = setOf(0, 4, 8)
    if (offsetSize !in validWidths || lengthSize !in validWidths ||
        baseOffsetSize !in validWidths || indexSize !in validWidths
    ) return out

    val itemCount: Long
    var pos: Int
    if (version < 2) {
        itemCount = u16be(bytes, 6).toLong()
        pos = 8
    } else if (bytes.size >= 10) {
        itemCount = u32be(bytes, 6)
        pos = 10
    } else {
        return out
    }

    val limit = minOf(itemCount, 1024L).toInt()
    for (i in 0 until limit) {
        val itemId = if (version < 2) {
            if (pos + 2 > bytes.size) break
            val v = u16be(bytes, pos).toLong()
            pos += 2
            v
        } else {
            if (pos + 4 > bytes.size) break
            val v = u32be(bytes, pos)
            pos += 4
            v
        }
        val method = if (version == 1 || version == 2) {
            if (pos + 2 > bytes.size) break
            val cm = bytes[pos + 1].toInt() and 0x0F
            pos += 2
            cm
        } else {
            0
        }
        if (pos + 2 > bytes.size) break
        pos += 2
        val baseOffset = readBeVar(bytes, pos, baseOffsetSize) ?: break
        pos += baseOffsetSize
        if (pos + 2 > bytes.size) break
        val extentCount = u16be(bytes, pos)
        pos += 2
        if (extentCount > 64) break
        for (extIdx in 0 until extentCount) {
            if (indexSize > 0) {
                if (pos + indexSize > bytes.size) return out
                pos += indexSize
            }
            val extOff = readBeVar(bytes, pos, offsetSize) ?: return out
            pos += offsetSize
            val extLen = readBeVar(bytes, pos, lengthSize) ?: return out
            pos += lengthSize
            if (extIdx == 0 && extLen > 0L) {
                val totalOff = baseOffset + extOff
                if (totalOff >= 0L) {
                    out[itemId] = IlocExtent(method, totalOff, extLen)
                }
            }
        }
    }
    return out
}

private fun readBeVar(bytes: ByteArray, pos: Int, width: Int): Long? {
    if (width == 0) return 0L
    if (pos + width > bytes.size) return null
    var v = 0L
    for (i in 0 until width) {
        v = (v shl 8) or (bytes[pos + i].toLong() and 0xFFL)
    }
    return v
}

private fun readHeifItem(
    r: BoundedReader,
    ext: IlocExtent,
    idatRange: Pair<Long, Long>?,
    maxLen: Int,
): ByteArray? {
    if (ext.length <= 0L || ext.length > maxLen.toLong()) return null
    val absOffset = when (ext.constructionMethod) {
        0 -> ext.offset
        1 -> {
            val (idatStart, idatEnd) = idatRange ?: return null
            val off = idatStart + ext.offset
            if (off < idatStart || off + ext.length > idatEnd) return null
            off
        }
        else -> return null
    }
    if (absOffset < 0L || absOffset + ext.length > r.fileLength) return null
    return r.readAt(absOffset, ext.length.toInt())
}

// ── GIF & BMP ────────────────────────────────────────────────────────────────

private fun parseGif(r: BoundedReader): MutableMeta? {
    val hdr = r.readAt(0L, 10) ?: return null
    val w = u16le(hdr, 6)
    val h = u16le(hdr, 8)
    if (w <= 0 || h <= 0) return null
    return MutableMeta(format = StillFormat.GIF, width = w, height = h)
}

private fun parseBmp(r: BoundedReader): MutableMeta? {
    val hdr = r.readAt(0L, 26) ?: return null
    val dibSize = u32le(hdr, 14)
    val (w, h) = when {
        dibSize == 12L -> u16le(hdr, 18) to u16le(hdr, 20)
        dibSize >= 40L -> {
            val rawW = i32le(hdr, 18)
            val rawH = i32le(hdr, 22)
            if (rawW <= 0 || rawH == 0 || rawH == Int.MIN_VALUE) return null
            rawW to kotlin.math.abs(rawH)
        }
        else -> return null
    }
    if (w <= 0 || h <= 0) return null
    return MutableMeta(format = StillFormat.BMP, width = w, height = h)
}

// ── In-memory TIFF / EXIF IFD parser + GPS redaction detection ───────────────

private data class TiffEntry(
    val tag: Int,
    val kind: Int,
    val count: Long,
    val value: ByteArray,
) {
    fun asU16(little: Boolean): Int? =
        if (value.size >= 2) u16(value, 0, little) else null

    fun asU32(little: Boolean): Long? = when (kind) {
        3 -> asU16(little)?.toLong()
        4 -> if (value.size >= 4) u32(value, 0, little) else null
        else -> null
    }

    fun asTrimmedString(): String? {
        val nul = value.indexOf(0.toByte())
        val len = if (nul >= 0) nul else value.size
        val s = String(value, 0, len, Charsets.UTF_8).trim()
        return s.ifEmpty { null }
    }

    fun asRationals(little: Boolean): List<Double> {
        val out = ArrayList<Double>()
        val n = minOf(count.toInt(), value.size / 8)
        for (i in 0 until n) {
            val base = i * 8
            if (kind == 5) {
                val num = u32(value, base, little).toDouble()
                val den = u32(value, base + 4, little).toDouble()
                if (den != 0.0) out.add(num / den)
            } else if (kind == 10) {
                val num = i32(value, base, little).toDouble()
                val den = i32(value, base + 4, little).toDouble()
                if (den != 0.0) out.add(num / den)
            }
        }
        return out
    }

    fun hasZeroFilledRationals(): Boolean {
        if ((kind != 5 && kind != 10) || count <= 0L || value.size < 8) return false
        val n = minOf(count.toInt(), value.size / 8)
        if (n <= 0) return false
        return (0 until n * 8).all { value[it] == 0.toByte() }
    }

    fun asUserCommentText(): String? {
        val asciiPrefix = "ASCII\u0000\u0000\u0000".toByteArray(Charsets.US_ASCII)
        if (value.size >= 8 && startsWith(value, asciiPrefix)) {
            val s = String(value, 8, value.size - 8, Charsets.UTF_8).trim('\u0000').trim()
            return s.ifEmpty { null }
        }
        return asTrimmedString()
    }
}

private fun tiffTypeSize(kind: Int): Int? = when (kind) {
    1, 2, 6, 7 -> 1
    3, 8 -> 2
    4, 9, 11, 13 -> 4
    5, 10, 12 -> 8
    else -> null
}

private fun parseBlobIfd(
    blob: ByteArray,
    offset: Int,
    little: Boolean,
    depth: Int,
    visited: MutableSet<Int>,
): List<TiffEntry>? {
    if (depth >= MAX_EXIF_DEPTH || offset < 0 || offset + 2 > blob.size || !visited.add(offset)) return null
    val count = u16(blob, offset, little)
    if (count == 0) return emptyList()
    if (count > MAX_EXIF_ENTRIES) return null
    val end = offset + 2 + count * 12
    if (end > blob.size) return null

    val entries = ArrayList<TiffEntry>(count)
    for (idx in 0 until count) {
        val base = offset + 2 + idx * 12
        val tag = u16(blob, base, little)
        val kind = u16(blob, base + 2, little)
        val cnt = u32(blob, base + 4, little)
        val unit = tiffTypeSize(kind) ?: continue
        val byteLenLong = cnt * unit.toLong()
        if (byteLenLong < 0L || byteLenLong > MAX_IFD_VALUE_BYTES.toLong()) continue
        val byteLen = byteLenLong.toInt()
        val value = if (byteLen <= 4) {
            blob.copyOfRange(base + 8, base + 8 + byteLen)
        } else {
            val valOff = u32(blob, base + 8, little)
            if (valOff < 0L || valOff + byteLen.toLong() > blob.size.toLong()) continue
            blob.copyOfRange(valOff.toInt(), valOff.toInt() + byteLen)
        }
        entries.add(TiffEntry(tag, kind, cnt, value))
    }
    return entries
}

private fun applyTiffExifBlob(meta: MutableMeta, blob: ByteArray) {
    if (blob.size < 8) return
    val little = when {
        matchesAscii(blob, 0, "II*\u0000") -> true
        matchesAscii(blob, 0, "MM\u0000*") -> false
        else -> return
    }
    val ifd0Off = u32(blob, 4, little).toInt()
    val visited = HashSet<Int>()
    val ifd0 = parseBlobIfd(blob, ifd0Off, little, 0, visited) ?: return
    var exifIfdOff: Int? = null
    var gpsIfdOff: Int? = null
    for (entry in ifd0) {
        when (entry.tag) {
            271 -> meta.cameraMake = entry.asTrimmedString()
            272 -> meta.cameraModel = entry.asTrimmedString()
            274 -> meta.orientation = entry.asU16(little)
            305 -> meta.software = entry.asTrimmedString()
            34_665 -> exifIfdOff = entry.asU32(little)?.toInt()
            34_853 -> gpsIfdOff = entry.asU32(little)?.toInt()
        }
    }
    exifIfdOff?.let { off ->
        parseBlobIfd(blob, off, little, 1, visited)?.let { applyExifIfdEntries(meta, it) }
    }
    gpsIfdOff?.let { off ->
        parseBlobIfd(blob, off, little, 1, visited)?.let { applyGpsIfdEntries(meta, it, little) }
    }
}

private fun applyExifIfdEntries(meta: MutableMeta, entries: List<TiffEntry>) {
    var dtOriginal: String? = null
    var dtDigitized: String? = null
    var offOriginal: String? = null
    var offDigitized: String? = null
    var userComment: String? = null

    for (entry in entries) {
        when (entry.tag) {
            36_867 -> dtOriginal = entry.asTrimmedString()
            36_868 -> dtDigitized = entry.asTrimmedString()
            36_881 -> offOriginal = entry.asTrimmedString()
            36_882 -> offDigitized = entry.asTrimmedString()
            37_510 -> userComment = entry.asUserCommentText()
        }
    }

    val chosen = dtOriginal
        ?.let { parseExifCaptureTime(it, offOriginal) }
        ?.takeIf { it !is CaptureTimeEvidence.Missing }
        ?: dtDigitized
            ?.let { parseExifCaptureTime(it, offDigitized) }
            ?.takeIf { it !is CaptureTimeEvidence.Missing }
    if (chosen != null) {
        meta.captureTime = chosen
    }
    if (userComment == "Screenshot" && meta.cameraMake == null && meta.cameraModel == null) {
        meta.hasScreenshotMark = true
    }
}

private val GPS_RATIONAL_REDACTION_TAGS = setOf(2, 4, 6, 7, 13, 15, 17, 20, 22, 24, 26, 31)
private val GPS_TEXT_OR_OPAQUE_REDACTION_TAGS = setOf(1, 3, 8, 9, 10, 12, 14, 16, 18, 19, 21, 23, 25, 27, 28, 29)

private fun ByteArray.containsZeroRedactionRun(): Boolean {
    // Ignore legitimate trailing NUL padding after </x:xmpmeta> or <?xpacket end.
    var end = size
    while (end > 0 && this[end - 1] == 0.toByte()) end--
    var zeros = 0
    for (i in 0 until end) {
        if (this[i] == 0.toByte()) {
            zeros++
            if (zeros >= 4) return true
        } else {
            zeros = 0
        }
    }
    return false
}

private fun applyGpsIfdEntries(meta: MutableMeta, entries: List<TiffEntry>, little: Boolean) {
    // An empty GPS IFD (count == 0) is commonly written by cameras without a GPS fix and is NOT redaction.
    if (entries.isEmpty()) return

    var latRef: String? = null
    var latDms: List<Double>? = null
    var lonRef: String? = null
    var lonDms: List<Double>? = null
    var altRef: Int? = null
    var altVal: Double? = null
    var hAcc: Double? = null

    var latLonZeroFilled = false
    var auxZeroFilled = false
    var asciiOrOpaqueZeroFilled = false
    for (entry in entries) {
        if (entry.tag in GPS_RATIONAL_REDACTION_TAGS && entry.hasZeroFilledRationals()) {
            if (entry.tag == 2 || entry.tag == 4) {
                latLonZeroFilled = true
            } else {
                auxZeroFilled = true
            }
        } else if (entry.tag in GPS_TEXT_OR_OPAQUE_REDACTION_TAGS &&
            entry.count > 0 &&
            entry.value.isNotEmpty() &&
            entry.value.all { it == 0.toByte() }
        ) {
            asciiOrOpaqueZeroFilled = true
        }
        when (entry.tag) {
            1 -> latRef = entry.asTrimmedString()
            2 -> latDms = entry.asRationals(little)
            3 -> lonRef = entry.asTrimmedString()
            4 -> lonDms = entry.asRationals(little)
            5 -> altRef = entry.value.firstOrNull()?.let { it.toInt() and 0xFF }
            6 -> altVal = entry.asRationals(little).firstOrNull()
            31 -> hAcc = entry.asRationals(little).firstOrNull()
        }
    }

    val latParts = latDms
    val lonParts = lonDms
    if (latParts != null && lonParts != null && latParts.size >= 3 && lonParts.size >= 3) {
        var lat = latParts[0] + latParts[1] / 60.0 + latParts[2] / 3600.0
        var lon = lonParts[0] + lonParts[1] / 60.0 + lonParts[2] / 3600.0
        if (latRef.equals("S", ignoreCase = true)) lat = -lat
        if (lonRef.equals("W", ignoreCase = true)) lon = -lon
        if (lat.isFinite() && lon.isFinite() && lat in -90.0..90.0 && lon in -180.0..180.0) {
            val altitude = altVal?.takeIf(Double::isFinite)?.let { a -> if (altRef == 1) -kotlin.math.abs(a) else a }
            val horizontalAccuracyM = hAcc?.takeIf { it.isFinite() && it >= 0.0 }
            meta.location = CandidateLocation(
                latitude = lat,
                longitude = lon,
                altitude = altitude,
                horizontalAccuracyM = horizontalAccuracyM,
            )
        }
    }
    // Flag AOSP GPS redaction when lat/lon rationals are 0/0-filled, OR GPS ASCII/undefined tags
    // are all-NUL-filled (e.g., GPSLatitudeRef / GPSMapDatum / GPSDateStamp), OR auxiliary GPS
    // rationals are 0/0-filled while no valid coordinates survived.
    if (latLonZeroFilled || asciiOrOpaqueZeroFilled || (auxZeroFilled && meta.location == null)) {
        meta.gpsIfdRedacted = true
    }
}

// ── Pure-Kotlin bounded XMP parser ───────────────────────────────────────────

fun parseXmpBytes(bytes: ByteArray, timeProvenance: CaptureTimeProvenance): ParsedXmp {
    val boundedLen = minOf(bytes.size, MAX_SIDECAR_BYTES.toInt())
    val text = String(bytes, 0, boundedLen, Charsets.UTF_8)

    val rating = (xmpAttr(text, "xmp:Rating") ?: xmpSimpleElem(text, "xmp:Rating"))
        ?.trim()?.toDoubleOrNull()?.takeIf(Double::isFinite)

    val label = (xmpAttr(text, "xmp:Label") ?: xmpSimpleElem(text, "xmp:Label"))
        ?.let { xmlUnescape(it.trim()) }?.ifEmpty { null }

    val caption = (xmpListItems(text, "dc:description").firstOrNull()
        ?: xmpAttr(text, "dc:description")
        ?: xmpSimpleElem(text, "dc:description"))
        ?.let { xmlUnescape(it.trim()) }?.ifEmpty { null }

    val seenKw = LinkedHashSet<String>()
    val keywords = ArrayList<String>()
    for (item in xmpListItems(text, "dc:subject")) {
        val unescaped = xmlUnescape(item.trim())
        if (unescaped.isNotEmpty() && seenKw.add(unescaped)) {
            keywords.add(unescaped)
        }
    }

    var captureTime: CaptureTimeEvidence = CaptureTimeEvidence.Missing
    for (tag in listOf("exif:DateTimeOriginal", "photoshop:DateCreated", "xmp:CreateDate")) {
        val rawDt = xmpAttr(text, tag) ?: xmpSimpleElem(text, tag) ?: continue
        val parsed = parseXmpCaptureTime(xmlUnescape(rawDt.trim()), timeProvenance)
        if (parsed !is CaptureTimeEvidence.Missing) {
            captureTime = parsed
            break
        }
    }

    val userComment = xmpListItems(text, "exif:UserComment").firstOrNull()
        ?: xmpAttr(text, "exif:UserComment")
        ?: xmpSimpleElem(text, "exif:UserComment")
    val userCommentScreenshot = userComment != null && xmlUnescape(userComment.trim()) == "Screenshot"

    return ParsedXmp(
        rating = rating,
        label = label,
        caption = caption,
        keywords = keywords,
        captureTime = captureTime,
        userCommentScreenshot = userCommentScreenshot,
    )
}

private fun xmpAttr(xml: String, name: String): String? {
    var search = 0
    while (true) {
        val pos = xml.indexOf(name, search)
        if (pos < 0) return null
        search = pos + name.length
        if (pos > 0 && !xml[pos - 1].isWhitespace()) continue
        var idx = search
        while (idx < xml.length && xml[idx].isWhitespace()) idx++
        if (idx >= xml.length || xml[idx] != '=') continue
        idx++
        while (idx < xml.length && xml[idx].isWhitespace()) idx++
        if (idx >= xml.length) return null
        val quote = xml[idx]
        if (quote != '"' && quote != '\'') continue
        val start = idx + 1
        val end = xml.indexOf(quote, start)
        if (end < 0) return null
        return xml.substring(start, end)
    }
}

private fun xmpSimpleElem(xml: String, tag: String): String? {
    val open = "<$tag"
    val close = "</$tag>"
    val start = xml.indexOf(open)
    if (start < 0) return null
    val gt = xml.indexOf('>', start + open.length)
    if (gt < 0 || (gt > start + open.length && xml[gt - 1] == '/')) return null
    val innerStart = gt + 1
    val end = xml.indexOf(close, innerStart)
    if (end < 0) return null
    val body = xml.substring(innerStart, end)
    return if ('<' in body) null else body
}

private fun xmpListItems(xml: String, containerTag: String): List<String> {
    val open = "<$containerTag"
    val close = "</$containerTag>"
    val start = xml.indexOf(open)
    if (start < 0) return emptyList()
    val gt = xml.indexOf('>', start + open.length)
    if (gt < 0 || (gt > start + open.length && xml[gt - 1] == '/')) return emptyList()
    val bodyStart = gt + 1
    val end = xml.indexOf(close, bodyStart)
    if (end < 0) return emptyList()
    val section = xml.substring(bodyStart, end)
    val items = ArrayList<String>()
    var cursor = 0
    while (items.size < 256) {
        val liIdx = section.indexOf("<rdf:li", cursor)
        if (liIdx < 0) break
        val liGt = section.indexOf('>', liIdx + "<rdf:li".length)
        if (liGt < 0) break
        val contentStart = liGt + 1
        val liEnd = section.indexOf("</rdf:li>", contentStart)
        if (liEnd < 0) break
        val text = section.substring(contentStart, liEnd)
        if ('<' !in text) items.add(text)
        cursor = liEnd + "</rdf:li>".length
    }
    return items
}

private fun xmlUnescape(input: String): String {
    if ('&' !in input) return input
    val out = StringBuilder(input.length)
    var pos = 0
    while (pos < input.length) {
        val amp = input.indexOf('&', pos)
        if (amp < 0) {
            out.append(input, pos, input.length)
            break
        }
        out.append(input, pos, amp)
        val semi = input.indexOf(';', amp + 1)
        if (semi < 0) {
            out.append(input, amp, input.length)
            break
        }
        val entity = input.substring(amp + 1, semi)
        when {
            entity == "amp" -> out.append('&')
            entity == "lt" -> out.append('<')
            entity == "gt" -> out.append('>')
            entity == "quot" -> out.append('"')
            entity == "apos" -> out.append('\'')
            entity.startsWith("#x") || entity.startsWith("#X") -> {
                entity.substring(2).toIntOrNull(16)?.takeIf { Character.isValidCodePoint(it) }?.let {
                    out.appendCodePoint(it)
                }
            }
            entity.startsWith("#") -> {
                entity.substring(1).toIntOrNull()?.takeIf { Character.isValidCodePoint(it) }?.let {
                    out.appendCodePoint(it)
                }
            }
            else -> {
                out.append('&').append(entity).append(';')
            }
        }
        pos = semi + 1
    }
    return out.toString()
}

// ── Strict Gregorian capture-time parsing (no host TZ guessing, no mtime) ───

private fun isLeapYear(year: Int): Boolean =
    (year % 4 == 0 && year % 100 != 0) || (year % 400 == 0)

private fun daysInMonth(year: Int, month: Int): Int = when (month) {
    1, 3, 5, 7, 8, 10, 12 -> 31
    4, 6, 9, 11 -> 30
    2 -> if (isLeapYear(year)) 29 else 28
    else -> 0
}

private fun validYmd(year: Int, month: Int, day: Int): Boolean =
    year in 1..9999 && month in 1..12 && day in 1..daysInMonth(year, month)

private fun daysFromCivil(year: Int, month: Int, day: Int): Long {
    val y = year.toLong() - if (month <= 2) 1L else 0L
    val era = (if (y >= 0L) y else y - 399L) / 400L
    val yoe = y - era * 400L
    val doy = (153L * (if (month > 2) month - 3 else month + 9) + 2L) / 5L + day.toLong() - 1L
    val doe = yoe * 365L + yoe / 4L - yoe / 100L + doy
    return era * 146_097L + doe - 719_468L
}

private fun civilFromDays(zIn: Long): Triple<Int, Int, Int> {
    val z = zIn + 719_468L
    val era = (if (z >= 0L) z else z - 146_096L) / 146_097L
    val doe = z - era * 146_097L
    val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146_096L) / 365L
    val y = yoe + era * 400L
    val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
    val mp = (5L * doy + 2L) / 153L
    val d = (doy - (153L * mp + 2L) / 5L + 1L).toInt()
    val m = (if (mp < 10L) mp + 3L else mp - 9L).toInt()
    val year = (y + if (m <= 2) 1L else 0L).toInt()
    return Triple(year, m, d)
}

private fun formatUtcRfc3339(
    year: Int,
    month: Int,
    day: Int,
    hour: Int,
    min: Int,
    sec: Int,
    offsetSeconds: Int,
): String? {
    val days = daysFromCivil(year, month, day)
    val localSecs = days * 86_400L + (hour * 3600 + min * 60 + sec).toLong()
    val utcSecs = localSecs - offsetSeconds.toLong()
    val utcDays = Math.floorDiv(utcSecs, 86_400L)
    val rem = Math.floorMod(utcSecs, 86_400L).toInt()
    val (uy, um, ud) = civilFromDays(utcDays)
    if (uy !in 1..9999) return null
    val uh = rem / 3600
    val umin = (rem % 3600) / 60
    val usec = rem % 60
    return String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02dZ", uy, um, ud, uh, umin, usec)
}

fun formatEpochMsRfc3339(epochMs: Long): String {
    val secs = Math.floorDiv(epochMs, 1_000L)
    val days = Math.floorDiv(secs, 86_400L)
    val rem = Math.floorMod(secs, 86_400L).toInt()
    val (y, m, d) = civilFromDays(days)
    val h = rem / 3600
    val min = (rem % 3600) / 60
    val s = rem % 60
    return String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02dZ", y, m, d, h, min, s)
}

private fun parseOffsetSeconds(raw: String): Int? {
    val s = raw.trim()
    if (s.isEmpty() || s.any { it.code > 0x7F }) return null
    if (s.equals("z", ignoreCase = true)) return 0
    val sign = when (s[0]) {
        '+' -> 1
        '-' -> -1
        else -> return null
    }
    val rest = s.substring(1)
    val (hhS, mmS) = when {
        ':' in rest -> {
            val parts = rest.split(':')
            if (parts.size != 2) return null
            parts[0] to parts[1]
        }
        rest.length == 4 -> rest.substring(0, 2) to rest.substring(2, 4)
        else -> return null
    }
    if (hhS.length != 2 || mmS.length != 2) return null
    val hh = hhS.toIntOrNull() ?: return null
    val mm = mmS.toIntOrNull() ?: return null
    if (hh !in 0..18 || mm !in 0..59 || (hh == 18 && mm > 0)) return null
    return sign * (hh * 3600 + mm * 60)
}

fun parseExifCaptureTime(raw: String, offset: String?): CaptureTimeEvidence {
    val s = raw.trim()
    if (s.length < 19 || s.any { it.code > 0x7F }) return CaptureTimeEvidence.Missing
    if ((s[4] != ':' && s[4] != '-') || (s[7] != ':' && s[7] != '-') ||
        (s[10] != ' ' && s[10] != 'T') || s[13] != ':' || s[16] != ':'
    ) return CaptureTimeEvidence.Missing
    val year = s.substring(0, 4).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val month = s.substring(5, 7).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val day = s.substring(8, 10).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val hour = s.substring(11, 13).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val min = s.substring(14, 16).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val sec = s.substring(17, 19).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    if (!validYmd(year, month, day) || hour !in 0..23 || min !in 0..59 || sec !in 0..59) {
        return CaptureTimeEvidence.Missing
    }
    if (offset != null) {
        val offS = parseOffsetSeconds(offset)
        val instant = offS?.let { formatUtcRfc3339(year, month, day, hour, min, sec, it) }
        if (offS != null && instant != null) {
            return CaptureTimeEvidence.ExactInstant(
                instant = instant,
                recordedOffsetSeconds = offS,
                precision = CaptureTimePrecision.SECOND,
                provenance = CaptureTimeProvenance.EMBEDDED_EXIF,
            )
        }
    }
    return CaptureTimeEvidence.LocalWallTime(
        local = String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d", year, month, day, hour, min, sec),
        precision = CaptureTimePrecision.SECOND,
        provenance = CaptureTimeProvenance.EMBEDDED_EXIF,
    )
}

fun parseXmpCaptureTime(raw: String, provenance: CaptureTimeProvenance): CaptureTimeEvidence {
    val s = raw.trim()
    if (s.length < 10 || s.any { it.code > 0x7F }) return CaptureTimeEvidence.Missing
    if ((s[4] != '-' && s[4] != ':') || (s[7] != '-' && s[7] != ':')) return CaptureTimeEvidence.Missing
    val year = s.substring(0, 4).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val month = s.substring(5, 7).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val day = s.substring(8, 10).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    if (!validYmd(year, month, day)) return CaptureTimeEvidence.Missing
    if (s.length == 10) {
        return CaptureTimeEvidence.LocalWallTime(
            local = String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day),
            precision = CaptureTimePrecision.DAY,
            provenance = provenance,
        )
    }
    if ((s[10] != 'T' && s[10] != 't' && s[10] != ' ') || s.length < 16 || s[13] != ':') {
        return CaptureTimeEvidence.Missing
    }
    val hour = s.substring(11, 13).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    val min = s.substring(14, 16).toIntOrNull() ?: return CaptureTimeEvidence.Missing
    if (hour !in 0..23 || min !in 0..59) return CaptureTimeEvidence.Missing
    var rest = s.substring(16)
    val sec: Int
    val precision: CaptureTimePrecision
    if (rest.startsWith(":")) {
        val afterColon = rest.substring(1)
        if (afterColon.length < 2) return CaptureTimeEvidence.Missing
        sec = afterColon.substring(0, 2).toIntOrNull() ?: return CaptureTimeEvidence.Missing
        if (sec !in 0..59) return CaptureTimeEvidence.Missing
        rest = afterColon.substring(2)
        if (rest.startsWith(".")) {
            val afterDot = rest.substring(1)
            val digits = afterDot.takeWhile { it in '0'..'9' }.length
            if (digits == 0) return CaptureTimeEvidence.Missing
            rest = afterDot.substring(digits)
        }
        precision = CaptureTimePrecision.SECOND
    } else {
        sec = 0
        precision = CaptureTimePrecision.MINUTE
    }

    if (rest.isEmpty()) {
        val local = if (precision == CaptureTimePrecision.MINUTE) {
            String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d", year, month, day, hour, min)
        } else {
            String.format(Locale.ROOT, "%04d-%02d-%02dT%02d:%02d:%02d", year, month, day, hour, min, sec)
        }
        return CaptureTimeEvidence.LocalWallTime(local, precision, provenance)
    }
    val offS = parseOffsetSeconds(rest) ?: return CaptureTimeEvidence.Missing
    val instant = formatUtcRfc3339(year, month, day, hour, min, sec, offS) ?: return CaptureTimeEvidence.Missing
    return CaptureTimeEvidence.ExactInstant(
        instant = instant,
        recordedOffsetSeconds = offS,
        precision = precision,
        provenance = provenance,
    )
}

// ── JPEG metadata-stripping utility ──────────────────────────────────────────

/** True if [jpeg] carries any APP1..APP15 (EXIF/XMP/ICC/IPTC) or COM segment before SOS. */
fun jpegHasMetadataSegments(jpeg: ByteArray): Boolean {
    if (jpeg.size < 2 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return false
    var at = 2
    while (at + 1 < jpeg.size) {
        if (jpeg[at] != 0xFF.toByte()) return false
        while (at < jpeg.size && jpeg[at] == 0xFF.toByte()) at++
        if (at >= jpeg.size) return false
        val marker = jpeg[at].toInt() and 0xFF
        at++
        if (marker == 0xDA || marker == 0xD9) return false
        if (marker in 0xD0..0xD7 || marker == 0x01) continue
        if (at + 2 > jpeg.size) return false
        val segLen = u16be(jpeg, at)
        if (segLen < 2 || at + segLen > jpeg.size) return false
        if (marker in 0xE1..0xEF || marker == 0xFE) return true
        at += segLen
    }
    return false
}

/** Strips all APP1..APP15 and COM segments before SOS while preserving APP0 and compressed image data. */
fun stripJpegMetadata(jpeg: ByteArray): ByteArray? {
    if (jpeg.size < 2 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) return null
    val out = ByteArrayOutputStream(jpeg.size)
    out.write(0xFF)
    out.write(0xD8)
    var at = 2
    while (at + 1 < jpeg.size) {
        if (jpeg[at] != 0xFF.toByte()) return null
        while (at < jpeg.size && jpeg[at] == 0xFF.toByte()) at++
        if (at >= jpeg.size) return null
        val marker = jpeg[at].toInt() and 0xFF
        at++
        if (marker == 0xDA) {
            out.write(0xFF)
            out.write(marker)
            out.write(jpeg, at, jpeg.size - at)
            return out.toByteArray()
        }
        if (marker == 0xD9) {
            out.write(0xFF)
            out.write(0xD9)
            return out.toByteArray()
        }
        if (marker in 0xD0..0xD7 || marker == 0x01) {
            out.write(0xFF)
            out.write(marker)
            continue
        }
        if (at + 2 > jpeg.size) return null
        val segLen = u16be(jpeg, at)
        if (segLen < 2 || at + segLen > jpeg.size) return null
        if (marker !in 0xE1..0xEF && marker != 0xFE) {
            out.write(0xFF)
            out.write(marker)
            out.write(jpeg, at, segLen)
        }
        at += segLen
    }
    return null
}

// ── Byte helpers ─────────────────────────────────────────────────────────────

private val PNG_SIG = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
private val EXIF_PREFIX = "Exif\u0000\u0000".toByteArray(Charsets.US_ASCII)
private val XMP_APP1_PREFIX = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.US_ASCII)
private val GNOME_SCREENSHOT_TEXT = "Software\u0000gnome-screenshot".toByteArray(Charsets.US_ASCII)
private val SOF_MARKERS = setOf(0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7, 0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF)

private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
    if (bytes.size < prefix.size) return false
    for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
    return true
}

private fun matchesAscii(bytes: ByteArray, offset: Int, text: String): Boolean {
    if (offset < 0 || offset + text.length > bytes.size) return false
    for (i in text.indices) {
        if (bytes[offset + i] != text[i].code.toByte()) return false
    }
    return true
}

private fun containsAscii(bytes: ByteArray, start: Int, end: Int, needle: String): Boolean {
    if (needle.isEmpty() || end - start < needle.length) return false
    outer@ for (i in start..(end - needle.length)) {
        for (j in needle.indices) {
            if (bytes[i + j] != needle[j].code.toByte()) continue@outer
        }
        return true
    }
    return false
}

private fun u16be(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

private fun u16le(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

private fun u16(b: ByteArray, off: Int, little: Boolean): Int =
    if (little) u16le(b, off) else u16be(b, off)

private fun u32be(b: ByteArray, off: Int): Long =
    ((b[off].toLong() and 0xFFL) shl 24) or
        ((b[off + 1].toLong() and 0xFFL) shl 16) or
        ((b[off + 2].toLong() and 0xFFL) shl 8) or
        (b[off + 3].toLong() and 0xFFL)

private fun u32le(b: ByteArray, off: Int): Long =
    (b[off].toLong() and 0xFFL) or
        ((b[off + 1].toLong() and 0xFFL) shl 8) or
        ((b[off + 2].toLong() and 0xFFL) shl 16) or
        ((b[off + 3].toLong() and 0xFFL) shl 24)

private fun u32(b: ByteArray, off: Int, little: Boolean): Long =
    if (little) u32le(b, off) else u32be(b, off)

private fun i32le(b: ByteArray, off: Int): Int = u32le(b, off).toInt()
private fun i32(b: ByteArray, off: Int, little: Boolean): Int = u32(b, off, little).toInt()

private fun u64be(b: ByteArray, off: Int): Long {
    var acc = 0L
    for (i in 0 until 8) {
        acc = (acc shl 8) or (b[off + i].toLong() and 0xFFL)
    }
    return acc
}
