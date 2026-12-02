// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.graphics.Bitmap
import android.graphics.Matrix
import app.solstone.core.observer.HeicExif
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Render a single, stripped, 8-bit grayscale or RGB TIFF. Other layouts keep their original bytes. */
internal fun tiffToJpeg(source: File, output: File): Boolean {
    if (source.length() !in 8..(128L * 1024 * 1024)) return false
    RandomAccessFile(source, "r").use { file ->
        fun bytes(offset: Long, n: Int): ByteArray {
            require(n >= 0 && offset in 0..file.length() - n)
            file.seek(offset)
            return ByteArray(n).also(file::readFully)
        }
        val header = ByteBuffer.wrap(bytes(0, 8))
        val order = when (header.short.toInt()) {
            0x4949 -> ByteOrder.LITTLE_ENDIAN
            0x4d4d -> ByteOrder.BIG_ENDIAN
            else -> return false
        }
        header.order(order)
        if (header.short.toInt() != 42) return false
        val first = header.int.toLong() and 0xffffffffL
        val count = ByteBuffer.wrap(bytes(first, 2)).order(order).short.toInt() and 65535
        if (count !in 1..1024) return false
        val ifd = ByteBuffer.wrap(bytes(first + 2, count * 12 + 4)).order(order)
        if (ifd.getInt(count * 12) != 0) return false
        val tags = (0 until count).associateBy { ifd.getShort(12 * it).toInt() and 65535 }
        fun integers(tag: Int): List<Int>? {
            val at = tags[tag]?.times(12) ?: return null
            val type = ifd.getShort(at + 2).toInt()
            require(type == 3 || type == 4)
            val length = ifd.getInt(at + 4)
            require(length in 1..65536)
            val size = length * (if (type == 3) 2 else 4)
            val data = if (size <= 4) ifd.duplicate().order(order).apply { position(at + 8) }
                else ByteBuffer.wrap(bytes(ifd.getInt(at + 8).toLong() and 0xffffffffL, size)).order(order)
            return List(length) { if (type == 3) data.short.toInt() and 65535 else data.int }
        }
        fun scalar(tag: Int, default: Int = 0) = integers(tag)?.single() ?: default
        val width = scalar(256)
        val height = scalar(257)
        val samples = scalar(277, 1)
        val photo = scalar(262, -1)
        val orientation = scalar(274, 1)
        if (width !in 1..16384 || height !in 1..16384 || width.toLong() * height > minOf(16_000_000L, Runtime.getRuntime().maxMemory() / 32) ||
            orientation !in 1..8 || scalar(259, 1) != 1 || scalar(284, 1) != 1 || scalar(317, 1) != 1 ||
            !((photo in 0..1 && samples == 1) || (photo == 2 && samples == 3)) ||
            integers(258) != List(samples) { 8 } || integers(339)?.any { it != 1 } == true ||
            tags.containsKey(330) || scalar(254, 0) != 0) return false
        val rowsPerStrip = scalar(278, height)
        if (rowsPerStrip <= 0) return false
        val offsets = integers(273) ?: return false
        val sizes = integers(279) ?: return false
        if (offsets.size != ((height - 1) / rowsPerStrip + 1) || sizes.size != offsets.size) return false
        val row = ByteArray(width * samples)
        val colors = IntArray(width)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            var y = 0
            for (i in offsets.indices) {
                val rows = minOf(rowsPerStrip, height - y)
                val length = rows.toLong() * row.size
                if (sizes[i].toLong() != length || offsets[i].toLong() !in 0..file.length() - length) return false
                file.seek(offsets[i].toLong())
                repeat(rows) {
                    file.readFully(row)
                    for (x in colors.indices) {
                        val start = x * samples
                        val firstSample = row[start].toInt() and 255
                        val r = if (photo == 0) 255 - firstSample else firstSample
                        val g = if (samples == 1) r else row[start + 1].toInt() and 255
                        val b = if (samples == 1) r else row[start + 2].toInt() and 255
                        colors[x] = -0x1000000 or (r shl 16) or (g shl 8) or b
                    }
                    bitmap.setPixels(colors, 0, width, 0, y++, width, 1)
                }
            }
            val matrix = Matrix().apply {
                when (orientation) {
                    2 -> setScale(-1f, 1f)
                    3 -> setRotate(180f)
                    4 -> setScale(1f, -1f)
                    5 -> { setRotate(90f); postScale(-1f, 1f) }
                    6 -> setRotate(90f)
                    7 -> { setRotate(270f); postScale(-1f, 1f) }
                    8 -> setRotate(270f)
                }
            }
            val upright = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, false)
            try {
                val tiff = HeicExif.rebuildUprightExifTiff(bytes(0, minOf(file.length(), 1024 * 1024L).toInt()))
                encodeUprightJpeg(upright, tiff, output)
            } finally { if (upright !== bitmap) upright.recycle() }
            return true
        } finally { bitmap.recycle() }
    }
}
