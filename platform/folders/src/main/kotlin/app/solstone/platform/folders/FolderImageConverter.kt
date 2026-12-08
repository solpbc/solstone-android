// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.os.Build
import app.solstone.core.folders.DEFAULT_MAX_IMAGE_PIXELS
import app.solstone.core.folders.FileKind
import app.solstone.core.folders.PREVIEW_512_MAX_BYTES
import app.solstone.core.folders.PREVIEW_512_MAX_EDGE
import app.solstone.core.folders.inspectStillHeader
import app.solstone.core.folders.jpegHasMetadataSegments
import app.solstone.core.folders.stripJpegMetadata
import app.solstone.core.observer.HeicExif
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.roundToInt

/**
 * Converts device-only image formats (`heic`, `heif`, `tif`, `tiff`, `gif`, `bmp`) into
 * journal-accepted PNG (for screenshots) or JPEG with preserved EXIF (for legacy inline photos),
 * and produces metadata-stripped `<= 512 px` upright JPEG previews for the shared photo path.
 */
internal object FolderImageConverter {
    private val PREVIEW_QUALITY_LADDER = intArrayOf(85, 75, 60, 45)

    fun convert(
        sourceFile: File,
        extension: String,
        kind: FileKind,
        targetFile: File,
        maxPixels: Long = DEFAULT_MAX_IMAGE_PIXELS,
    ): Boolean = runCatching {
        val bitmap = decodeChecked(sourceFile, maxPixels) ?: return false
        val encoded = try {
            val out = ByteArrayOutputStream()
            val ok = when (kind) {
                FileKind.SCREENSHOT -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                else -> bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (!ok) return false
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }

        val finalBytes = if (kind != FileKind.SCREENSHOT && (extension == "heic" || extension == "heif")) {
            runCatching { HeicExif.carryToUprightJpeg(sourceFile.readBytes(), encoded) }.getOrDefault(encoded)
        } else {
            encoded
        }
        targetFile.writeBytes(finalBytes)
        true
    }.getOrDefault(false)

    /**
     * Decodes a still image into an upright preview with `max(width, height) <= maxEdge` (never
     * upscaling), strips all JPEG metadata segments (`APP1..APP15`, `COM`), enforces
     * `<= maxBytes`, and writes the result to [targetFile].
     *
     * On API 28+, uses [ImageDecoder.setTargetSize] directly so 50–200 MP Android camera photos
     * decode cleanly downsampled without OOM or hitting `decodeChecked`'s pixel cap.
     */
    fun preparePreview512(
        sourceFile: File,
        targetFile: File,
        maxEdge: Int = PREVIEW_512_MAX_EDGE,
        maxBytes: Long = PREVIEW_512_MAX_BYTES,
    ): Boolean {
        val clampedEdge = maxEdge.coerceIn(1, PREVIEW_512_MAX_EDGE)
        val bitmap = decodePreviewBitmap(sourceFile, clampedEdge) ?: return false
        return try {
            encodeStrippedPreviewJpeg(bitmap, targetFile, maxBytes)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Encodes an already-oriented preview [bitmap] through the quality ladder, stripping all
     * metadata segments and verifying `!jpegHasMetadataSegments(stripped)` and `<= maxBytes`.
     */
    internal fun encodeStrippedPreviewJpeg(
        bitmap: Bitmap,
        targetFile: File,
        maxBytes: Long = PREVIEW_512_MAX_BYTES,
    ): Boolean = runCatching {
        for (quality in PREVIEW_QUALITY_LADDER) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) return false
            val stripped = stripJpegMetadata(out.toByteArray()) ?: continue
            if (!jpegHasMetadataSegments(stripped) && stripped.size.toLong() <= maxBytes) {
                targetFile.writeBytes(stripped)
                return true
            }
        }
        false
    }.getOrDefault(false)

    private fun decodePreviewBitmap(sourceFile: File, maxEdge: Int): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching {
                val source = ImageDecoder.createSource(sourceFile)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
                    val srcW = info.size.width
                    val srcH = info.size.height
                    val longest = maxOf(srcW, srcH)
                    if (longest > maxEdge && srcW > 0 && srcH > 0) {
                        val scale = maxEdge.toDouble() / longest.toDouble()
                        val dstW = (srcW * scale).roundToInt().coerceIn(1, maxEdge)
                        val dstH = (srcH * scale).roundToInt().coerceIn(1, maxEdge)
                        decoder.setTargetSize(dstW, dstH)
                    }
                }
            }.getOrNull()
        }
        val orientation = readExifOrientationFromFile(sourceFile)
        return decodeAndOrientPreviewBitmapLegacy(sourceFile, orientation, maxEdge)
    }

    /**
     * API 26–27 fallback path exposed as `internal` so instrumented tests on API 35 can directly
     * exercise two-pass `BitmapFactory` downsampling and EXIF orientations `1..8` (including flips).
     */
    internal fun decodeAndOrientPreviewBitmapLegacy(
        sourceFile: File,
        orientation: Int?,
        maxEdge: Int,
    ): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        var sampleSize = 1
        val rawLongest = maxOf(rawW, rawH)
        while ((rawLongest / (sampleSize * 2)) >= maxEdge) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(sourceFile.absolutePath, decodeOpts) ?: return null
        val oriented = applyExifOrientation(decoded, orientation)
        if (oriented !== decoded) {
            decoded.recycle()
        }

        val longest = maxOf(oriented.width, oriented.height)
        if (longest <= maxEdge) {
            return oriented
        }
        val scale = maxEdge.toDouble() / longest.toDouble()
        val dstW = (oriented.width * scale).roundToInt().coerceIn(1, maxEdge)
        val dstH = (oriented.height * scale).roundToInt().coerceIn(1, maxEdge)
        val scaled = Bitmap.createScaledBitmap(oriented, dstW, dstH, true)
        if (scaled !== oriented) {
            oriented.recycle()
        }
        scaled
    }.getOrNull()

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int?): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            2 -> matrix.setScale(-1f, 1f)
            3 -> matrix.setRotate(180f)
            4 -> matrix.setScale(1f, -1f)
            5 -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            6 -> matrix.setRotate(90f)
            7 -> {
                matrix.setRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            8 -> matrix.setRotate(270f)
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun readExifOrientationFromFile(file: File): Int? = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val source = object : app.solstone.core.folders.SeekableByteSource {
                override val length: Long get() = raf.length()
                override fun readAt(offset: Long, dest: ByteArray, destOffset: Int, count: Int): Int {
                    raf.seek(offset)
                    return raf.read(dest, destOffset, count)
                }
            }
            inspectStillHeader(source)?.orientation
        }
    }.getOrNull()

    private fun decodeChecked(sourceFile: File, maxPixels: Long): Bitmap? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(sourceFile)
            var tooBig = false
            val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val pixels = info.size.width.toLong() * info.size.height.toLong()
                if (pixels <= 0L || pixels > maxPixels) {
                    tooBig = true
                }
            }
            if (tooBig) {
                bitmap.recycle()
                return null
            }
            return bitmap
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(sourceFile.absolutePath, bounds)
        val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
        if (pixels <= 0L || pixels > maxPixels) return null
        return BitmapFactory.decodeFile(sourceFile.absolutePath)
    }
}
