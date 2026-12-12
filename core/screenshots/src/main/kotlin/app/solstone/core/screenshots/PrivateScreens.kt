// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.screenshots

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.ZoneId

/** Separate from the selected folder and pairing. No words, filenames or pixels. */
class PrivateScreens(private val dir: File) {
    private data class Span(val start: Long, val end: Long, val pid: Int, val zone: ZoneId)
    private val spans = linkedMapOf<String, Span>()
    @Volatile private var unreadable = false

    @Synchronized fun recover(end: (Int, Long) -> Long) {
        unreadable = true
        spans.clear()
        if (dir.exists()) {
            for (file in checkNotNull(dir.listFiles()).filter { it.extension == "span" }) {
                val fields = file.readText().split('\n')
                val span = Span(fields[0].toLong(), fields[1].toLong(), fields[2].toInt(), ZoneId.of(fields[3]))
                spans[file.nameWithoutExtension] = span
                if (span.end == Long.MAX_VALUE) close(file.nameWithoutExtension, end(span.pid, span.start))
            }
        }
        unreadable = false
    }

    @Synchronized fun begin(id: String, at: Long, pid: Int, zone: ZoneId) {
        check(!unreadable && id !in spans)
        save(id, Span(at, Long.MAX_VALUE, pid, zone))
    }

    @Synchronized fun close(id: String, at: Long) {
        val span = spans.getValue(id)
        save(id, span.copy(end = maxOf(at, span.start)))
    }

    private fun save(id: String, span: Span) {
        dir.mkdirs()
        val tmp = dir.resolve("$id.new")
        FileOutputStream(tmp).use {
            it.write(listOf(span.start, span.end, span.pid, span.zone.id).joinToString("\n").toByteArray())
            it.fd.sync()
        }
        Files.move(tmp.toPath(), dir.resolve("$id.span").toPath(), StandardCopyOption.ATOMIC_MOVE)
        spans[id] = span
        FileChannel.open(dir.toPath()).use { it.force(true) }
    }

    @Synchronized fun hasHistory() = unreadable || spans.isNotEmpty()

    @Synchronized fun excludes(local: String?, offset: String?, modified: Long?): Boolean {
        if (unreadable) return true
        val times = mutableMapOf<ZoneId, Long?>()
        return spans.values.any { span ->
            val epoch = times.getOrPut(span.zone) { screenshotWhen(local, modified, span.zone, offset)?.epochMs }
            epoch != null && epoch / 1000 in (span.start / 1000)..(span.end / 1000)
        }
    }

    fun excludes(bytes: ByteArray, modified: Long?): Boolean {
        val shot = classifyScreenshot(bytes) as? ShotRead.Shot ?: return false
        return excludes(shot.localDateTime, shot.offset, modified)
    }

    fun excludes(file: File, modified: Long?): Boolean {
        if (!hasHistory() || file.length() > SCREENSHOT_MAX_BYTES) return false
        val head = file.inputStream().use { stream ->
            val bytes = ByteArray(64)
            val read = stream.read(bytes)
            if (read <= 0) return false
            bytes.copyOf(read)
        }
        return !headRulesOutScreenshot(head) && excludes(file.readBytes(), modified)
    }

    companion object {
        @Volatile var current: PrivateScreens? = null
    }
}
