// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.UUID

internal fun File.forceDirectory() = FileChannel.open(toPath()).use { it.force(true) }

internal fun File.commitBytes(bytes: ByteArray) {
    val parent = checkNotNull(parentFile)
    parent.mkdirs()
    val temp = parent.resolve("$name.tmp")
    FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
    Files.move(temp.toPath(), toPath(), StandardCopyOption.ATOMIC_MOVE)
    parent.forceDirectory()
}

internal fun File.commitJson(value: Any?) = commitBytes(toJson(value).encodeToByteArray(throwOnInvalidSequence = true))
internal fun File.json() = parseJson(readText()) as Map<*, *>
internal fun ByteArray.glowHash() = MessageDigest.getInstance("SHA-256").digest(this)
internal fun ByteArray.hexDigest() = joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
internal const val GLOW_ITEM_LIMIT = 2 * 1024 * 1024
internal const val GLOW_PART_LIMIT = 2 * GLOW_ITEM_LIMIT

/** Each directory is private to one foreground session until closed. Recovery
 * only examines abandoned captures at process startup, before new opens. */
class GlowCapture private constructor(
    private val dir: File,
    private val invalidate: (File) -> Unit,
) {
    val id: String get() = dir.name
    private var elapsed = 0L
    private var voiceEnd = 0L
    private var typingStart: Long? = null
    private val typing = mutableListOf<List<Long>>()
    private val lastFrame = mutableMapOf<String, Long>()
    private var text = ""
    private var failedEdit = false
    private var closed = false
    private var serial = 0

    @Synchronized fun checkpoint(ms: Long) {
        check(!closed)
        elapsed = maxOf(ms, elapsed)
        dir.resolve("elapsed").commitJson(elapsed)
    }

    @Synchronized fun typing(ms: Long) {
        check(!closed && typingStart == null && ms >= voiceEnd)
        clip = null
        typingStart = ms
        writeText(text, ms, active = true)
    }

    @Synchronized fun edit(value: String, ms: Long) {
        check(!closed && typingStart != null)
        writeText(value, ms, active = true)
    }

    private fun writeText(value: String, ms: Long, active: Boolean) {
        val from = checkNotNull(typingStart)
        require(ms >= from)
        check(!failedEdit)
        val replaced = value != text
        val dirty = dir.resolve("editing")
        // Never invalidate acknowledged words for a mode or timing update.
        // A replacement/erasure must invalidate the superseded draft first.
        if (replaced) {
            failedEdit = true
            // Invalidate in place before allocating a replacement. ENOSPC or
            // a directory refusing creation and deletion cannot resurrect the
            // old draft. InputFilter accepts nothing before durable staging.
            val previous = dir.resolve("writing")
            val invalidated = !previous.isFile || runCatching { invalidate(previous) }.isSuccess
            try {
                dirty.commitBytes(byteArrayOf(1))
            } catch (error: Exception) {
                if (!invalidated) {
                    // Both allocation and in-place edits failed. Unlink before
                    // the caller can accept a replacement or publish anything.
                    check(previous.delete())
                    dir.forceDirectory()
                }
                throw error
            }
            if (!invalidated) throw java.io.IOException("draft invalidation failed")
        }
        dir.resolve("writing").commitJson(mapOf(
            "typing_ms" to typing + listOf(listOf(from, ms)), "text" to value, "active" to active,
        ))
        text = value
        if (replaced) {
            check(dirty.delete())
            failedEdit = false
            dir.forceDirectory()
        }
        elapsed = maxOf(elapsed, ms)
    }

    @Synchronized fun voice(ms: Long) {
        val from = typingStart ?: return
        writeText(text, ms, active = false)
        typing.add(listOf(from, ms))
        typingStart = null
        voiceEnd = ms
    }

    private var clip: File? = null
    private var committed = 0L

    @Synchronized fun samples(atMs: Long, pcm: ByteArray, restart: Boolean = false) {
        check(!closed && typingStart == null && atMs >= voiceEnd)
        require(pcm.size in 2..1_920_000 && pcm.size % 2 == 0)
        if (clip == null || restart || atMs != voiceEnd) {
            clip = dir.resolve("${serial++}-voice-$atMs.clip")
            committed = 0
        }
        val marker = checkNotNull(clip)
        val recording = dir.resolve(marker.nameWithoutExtension + ".pcm")
        check(recording.length() == committed)
        FileOutputStream(recording, true).use { it.write(pcm); it.fd.sync() }
        val length = committed + pcm.size
        marker.commitJson(length)
        committed = length
        voiceEnd = marker.nameWithoutExtension.substringAfterLast('-').toLong() + length / 32
        elapsed = maxOf(elapsed, voiceEnd)
    }

    @Synchronized fun frame(front: Boolean, ms: Long, jpeg: ByteArray): Boolean {
        check(!closed && ms >= 0)
        require(jpeg.size in 1..GLOW_ITEM_LIMIT)
        val kind = if (front) "front" else "rear"
        val bin = ms / 1000
        if (bin <= (lastFrame[kind] ?: -1L)) return false
        media(kind, ms, ms, jpeg)
        lastFrame[kind] = bin
        return true
    }

    private fun media(kind: String, at: Long, end: Long, bytes: ByteArray) {
        dir.resolve("${serial++}-$kind-$at-$end.media").commitBytes(bytes)
        elapsed = maxOf(elapsed, end)
    }

    @Synchronized fun finish(ms: Long) {
        check(!closed)
        checkpoint(ms)
        closed = true
    }

    @Synchronized fun seal() {
        check(closed)
        freeze(dir, failedEdit)
    }

    companion object {
        fun open(root: File, at: OffsetDateTime): GlowCapture = open(root, at) { previous ->
            java.io.RandomAccessFile(previous, "rw").use {
                it.write(0)
                it.fd.sync()
            }
        }

        internal fun open(root: File, at: OffsetDateTime, invalidate: (File) -> Unit): GlowCapture {
            val dir = root.resolve("active").resolve(UUID.randomUUID().toString())
            check(dir.mkdirs())
            dir.resolve("opened").commitBytes(at.format(DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", java.util.Locale.ROOT)).toByteArray())
            dir.parentFile!!.forceDirectory()
            return GlowCapture(dir, invalidate)
        }

        fun recover(root: File): Boolean {
            var ok = true
            for (dir in root.resolve("active").listFiles().orEmpty()) {
                if (dir.isDirectory && dir.resolve("opened").isFile) {
                    if (runCatching { freeze(dir) }.isFailure) ok = false
                }
            }
            return ok
        }

        private fun wav(pcm: ByteArray, offset: Long): ByteArray =
            ByteBuffer.allocate(72 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(64 + pcm.size).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size).put(pcm)
                .put("LIST".toByteArray()).putInt(20).put("glw1samp".toByteArray()).putInt(8)
                .putLong(offset).array()

        private fun freeze(dir: File, failedEdit: Boolean = false) {
            val root = dir.parentFile!!.parentFile!!
            val queue = root.resolve("sealed").apply { mkdirs() }
            val id = dir.name
            val sealed = queue.resolve(id)
            if (sealed.exists()) return
            val media = checkNotNull(dir.listFiles()).filter { it.extension == "media" || it.extension == "clip" }
                .sortedBy { it.name.substringBefore('-').toInt() }
            val clips = media.filter { it.extension == "clip" }.associateWith { marker ->
                val length = marker.readText().toLong()
                val file = dir.resolve(marker.nameWithoutExtension + ".pcm")
                check(length > 0 && length % 2 == 0L && file.length() >= length)
                file to length
            }
            val writing = dir.resolve("writing")
            val validText = !failedEdit && !dir.resolve("editing").exists() && writing.isFile &&
                writing.inputStream().use { it.read() == '{'.code }
            val record = if (validText) writing.json() else null
            val hasText = !(record?.get("text") as String?).isNullOrEmpty()
            val elapsed = dir.resolve("elapsed")
            val lastTyping = ((record?.get("typing_ms") as? List<*>)?.lastOrNull() as? List<*>)?.lastOrNull()
            val duration = maxOf(
                if (elapsed.exists()) elapsed.readText().toLong() else 0L,
                media.maxOfOrNull { it.nameWithoutExtension.substringAfterLast('-').toLong() + (clips[it]?.second ?: 0L) / 32 } ?: 0L,
                (lastTyping as? Number)?.toLong() ?: 0L,
            )
            if (!hasText && (duration < 3000 || media.isEmpty())) {
                retire(dir)
                return
            }
            // Build under the active directory. One rename publishes both the
            // frozen bytes and their source without a second recoverable copy.
            val out = dir.resolve("parts")
            if (out.exists()) check(out.deleteRecursively())
            val hash = MessageDigest.getInstance("SHA-256")
            var index = 0
            val items = ArrayList<String>()
            var used = 0
            fun flush() {
                if (items.isEmpty()) return
                val fields = toJson(mapOf("v" to 1, "source" to "glow", "id" to id, "index" to index))
                val body = (fields.dropLast(1) + ",\"items\":[" + items.joinToString(",") + "]}").toByteArray()
                check(body.size <= GLOW_PART_LIMIT)
                out.resolve(index.toString()).commitBytes(body)
                hash.update(body.glowHash())
                index++
                items.clear()
                used = 0
            }
            fun add(kind: String, at: Long?, bytes: ByteArray) {
                val item = linkedMapOf<String, Any>("kind" to kind)
                if (at != null) item["at_ms"] = at
                item["data"] = Base64.getEncoder().encodeToString(bytes)
                val encoded = toJson(item)
                if (items.size == 64 || used + encoded.length + 256 > GLOW_PART_LIMIT) flush()
                items.add(encoded)
                used += encoded.length + 1
            }
            for (file in media) {
                val fields = file.nameWithoutExtension.split('-')
                val start = fields[2].toLong()
                val clip = clips[file]
                if (clip == null) {
                    add(fields[1], start, file.readBytes())
                    continue
                }
                val (recording, length) = clip
                java.io.DataInputStream(recording.inputStream()).use { input ->
                    var offset = 0L
                    while (offset < length) {
                        val pcm = ByteArray(minOf(1_920_000L, length - offset).toInt())
                        input.readFully(pcm)
                        add("voice", start + offset / 32, wav(pcm, offset / 2))
                        offset += pcm.size
                    }
                }
            }
            if (record != null) {
                val intervals = record["typing_ms"] as List<*>
                val times = if (record["active"] == true) {
                    val last = intervals.last() as List<*>
                    intervals.dropLast(1) + listOf(listOf(last.first(), duration))
                } else intervals
                val data = toJson(mapOf("typing_ms" to times, "text" to record["text"]))
                    .encodeToByteArray(throwOnInvalidSequence = true)
                var offset = 0
                while (offset < data.size) {
                    val end = offset + minOf(GLOW_ITEM_LIMIT, data.size - offset)
                    add("writing", null, data.copyOfRange(offset, end))
                    offset = end
                }
            }
            flush()
            out.resolve("finish").commitJson(mapOf(
                "v" to 1, "source" to "glow", "id" to id, "owner" to true,
                "opened_at" to dir.resolve("opened").readText(), "duration_ms" to duration,
                "parts" to index, "parts_sha256" to hash.digest().hexDigest(),
            ))
            dir.forceDirectory()
            Files.move(dir.toPath(), sealed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            queue.forceDirectory()
            dir.parentFile!!.forceDirectory()
            sealed.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        }

        internal fun retire(dir: File) {
            val trash = dir.parentFile!!.parentFile!!.resolve("retired").apply { mkdirs() }
            val done = trash.resolve(dir.name)
            Files.move(dir.toPath(), done.toPath(), StandardCopyOption.ATOMIC_MOVE)
            trash.forceDirectory()
            dir.parentFile!!.forceDirectory()
            done.deleteRecursively()
        }
    }
}
