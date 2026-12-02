// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.observer.IntakeRefusal
import app.solstone.core.observer.intakeHeaderMime
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val RAW_PHOTO_LIMIT = 50L * 1024 * 1024
private val imageSuffixes = setOf("jpeg", "jpg", "heif", "heic", "tif", "tiff")

internal fun imageForNote(raw: File, name: String, scratch: File, reserve: (Long) -> Unit): File? {
    if (raw.length() > RAW_PHOTO_LIMIT || name.substringAfterLast('.').lowercase(Locale.ROOT) !in imageSuffixes) return null
    val header = ByteArray(64)
    val count = raw.inputStream().use { it.read(header) }
    if (count < 8) return null
    val heif = intakeHeaderMime(header.copyOf(count)) == "image/heif"
    if (!heif && !singlePageTiff(raw, header)) return null
    reserve(minOf(NOTE_LIMIT, raw.length() + 4L * 1024 * 1024))
    val output = File.createTempFile("picture-", ".jpg", scratch)
    return try {
        heicToJpeg(raw, output)
        if (output.length() !in 1..25L * 1024 * 1024) { output.delete(); null } else output
    } catch (_: Exception) { output.delete(); null }
}

private fun singlePageTiff(raw: File, header: ByteArray): Boolean {
    val order = when (String(header, 0, 2, Charsets.US_ASCII)) {
        "II" -> ByteOrder.LITTLE_ENDIAN
        "MM" -> ByteOrder.BIG_ENDIAN
        else -> return false
    }
    val view = ByteBuffer.wrap(header).order(order)
    if (view.getShort(2).toInt() != 42) return false
    val offset = view.getInt(4).toLong() and 0xffffffffL
    if (offset !in 8..raw.length() - 6) return false
    return RandomAccessFile(raw, "r").use { file ->
        file.seek(offset)
        val n = ByteBuffer.wrap(ByteArray(2).also(file::readFully)).order(order).short.toInt() and 65535
        val next = offset + 2 + 12L * n
        if (next > raw.length() - 4) false else { file.seek(next); file.readInt() == 0 }
    }
}

internal fun jpegName(name: String, used: MutableSet<String>): String {
    if (name.endsWith(".jpeg", true) || name.endsWith(".jpg", true)) return name
    val stem = name.substringBeforeLast('.')
    var n = 0
    var fresh: String
    do {
        fresh = if (n == 0) "$stem.jpg" else "${stem}_$n.jpg"
        n++
    } while (!used.add(fresh.lowercase(Locale.ROOT)))
    return fresh
}

/** Recognize Apple's HTML before transforming even a single ZIP member. */
internal fun normalizeAppleJournal(zipFile: File, reserve: (Long) -> Unit) {
    val zip = try { ZipFile(zipFile) } catch (_: java.util.zip.ZipException) { return }
    val scratch = FilesForExport(zipFile.parentFile!!)
    try {
        zip.use { archive ->
            if (archive.size() > 16_384) return
            val entries = archive.entries().asSequence().filterNot { it.isDirectory }.toList()
            fun relative(name: String) = name.removePrefix("AppleJournalEntries/")
            fun isPage(name: String) = name.startsWith("Entries/") && validNoteLeaf(name.removePrefix("Entries/")) && name.endsWith(".html", true)
            if (!entries.filter { isPage(relative(it.name)) }.take(4).any { e ->
                archive.getInputStream(e).bufferedReader().use {
                    val buf = CharArray(65536)
                    val n = it.read(buf)
                    if (n < 0) false else applePage(String(buf, 0, n))
                }
            }) return
            val names = entries.map { relative(it.name) }
            if (names.any { it != "index.html" && !isPage(it) && !(it.startsWith("Resources/") && validNoteLeaf(it.removePrefix("Resources/"))) } ||
                names.map { it.lowercase(Locale.ROOT) }.toSet().size != names.size) incomplete()
            val used = names.filter { it.startsWith("Resources/") }.map { it.substringAfter('/').lowercase(Locale.ROOT) }.toMutableSet()
            val edited = mutableMapOf<String, Pair<String, File>>()
            val renames = mutableMapOf<String, String>()
            for (e in entries) {
                val name = relative(e.name).removePrefix("Resources/")
                if (name == relative(e.name) || name.substringAfterLast('.').lowercase(Locale.ROOT) !in imageSuffixes) continue
                if (e.size !in 1..RAW_PHOTO_LIMIT) continue
                val isHeif = archive.getInputStream(e).use { stream ->
                    val head = ByteArray(64)
                    val count = stream.read(head)
                    count >= 12 && intakeHeaderMime(head.copyOf(count)) == "image/heif"
                }
                if (!isHeif) continue
                val raw = scratch.temp()
                IntakeItem.Stream(name, null, "content", e.size, open = { archive.getInputStream(e) }).copyBounded(raw, RAW_PHOTO_LIMIT, reserve)
                val jpeg = imageForNote(raw, name, scratch.dir, reserve) ?: throw IntakeFailure(IntakeRefusal.CANNOT_CONVERT)
                raw.delete()
                val newName = jpegName(name, used)
                if (name != newName) renames[name] = newName
                edited[e.name] = e.name.substringBeforeLast('/') + "/" + newName to jpeg
            }
            if (edited.isEmpty()) return
            val result = scratch.temp()
            var remaining = app.solstone.core.observer.INTAKE_MAX_BYTES
            ZipOutputStream(result.outputStream().buffered()).use { output ->
                for (e in entries) {
                    val replacement = edited[e.name]
                    val size = replacement?.second?.length() ?: e.size
                    if (size !in 0..remaining) throw IntakeFailure(IntakeRefusal.TOO_LARGE)
                    remaining -= size
                    output.putNextEntry(ZipEntry(replacement?.first ?: e.name))
                    val html = isPage(relative(e.name)) || relative(e.name) == "index.html"
                    val item = IntakeItem.Stream(null, null, "content", size, open = { replacement?.second?.inputStream() ?: archive.getInputStream(e) })
                    val raw = scratch.temp()
                    item.copyBounded(raw, if (html) minOf(16L * 1024 * 1024, size) else size, reserve)
                    reserve(raw.length())
                    if (html && renames.isNotEmpty()) {
                        var page = raw.readText()
                        renames.forEach { (before, after) ->
                            val path = "Resources/" + before
                            for (quote in listOf("\"", "'")) page = page.replace(path + quote, "Resources/" + after + quote)
                        }
                        output.write(page.toByteArray())
                    } else raw.inputStream().use { it.copyTo(output) }
                    raw.delete()
                    output.closeEntry()
                }
            }
            java.nio.file.Files.move(result.toPath(), zipFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
    } finally { scratch.dir.deleteRecursively() }
}

private class FilesForExport(parent: File) {
    val dir: File = java.nio.file.Files.createTempDirectory(parent.toPath(), "export-").toFile()
    fun temp(): File = File.createTempFile("entry-", ".tmp", dir)
}

internal fun applePage(sample: String) =
    (sample.contains("class=\"pageContainer\"") || sample.contains("class='pageContainer'")) &&
        listOf("pageHeader", "bodyText", "assetGrid", "reflectionPrompt").any(sample::contains)
