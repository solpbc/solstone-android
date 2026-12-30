// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.segment.MAX_SEGMENT_LEN_SECONDS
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
const val GLOW_PART_LIMIT = 4 * 1024 * 1024
internal const val GLOW_ITEM_LIMIT = GLOW_PART_LIMIT / 2

/** Each directory is private to one foreground session until closed. Recovery
 * only examines abandoned captures at process startup, before new opens. */
class GlowCapture private constructor(
    private val dir: File,
    private val invalidate: (File) -> Unit,
) {
    val id: String get() = dir.name
    private var watch = false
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

    @Synchronized fun tap(note: WatchNote, ms: Long) {
        check(!closed && watch && typingStart != null)
        val id = UUID.randomUUID().toString()
        val tapped = OffsetDateTime.parse(dir.resolve("opened").readText()).plusNanos(ms * 1_000_000)
        val row = linkedMapOf<String, Any>(
            "v" to 1, "id" to id, "session_id" to dir.name, "at_ms" to ms,
            "tapped_at" to tapped.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME),
            "text" to note.text, "category" to note.parts.first(), "parts" to note.parts,
        )
        if (note.kind != null) row["word"] = mapOf("kind" to note.kind, "value" to checkNotNull(note.value))
        if (note.recent) row["via_recent"] = true
        dir.resolve("${serial++}-tap-$ms.json").commitJson(row)
        elapsed = maxOf(elapsed, ms)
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
        if (clip == null || restart || atMs != voiceEnd || (watch && committed + pcm.size > 1_920_000)) {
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
        if (watch) WatchGlow.seal(dir) else freeze(dir, failedEdit)
    }

    companion object {
        fun open(root: File, at: OffsetDateTime): GlowCapture = open(root, at) { previous ->
            java.io.RandomAccessFile(previous, "rw").use {
                it.write(0)
                it.fd.sync()
            }
        }

        fun watch(root: File, at: OffsetDateTime): GlowCapture {
            val initial = open(root, at)
            initial.dir.resolve("watch").commitBytes(byteArrayOf(1))
            initial.watch = true
            return initial
        }

        internal fun open(root: File, at: OffsetDateTime, invalidate: (File) -> Unit): GlowCapture {
            val dir = root.resolve("active").resolve(UUID.randomUUID().toString())
            check(dir.mkdirs())
            dir.resolve("opened").commitBytes(at.format(DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", java.util.Locale.ROOT)).toByteArray())
            dir.parentFile!!.forceDirectory()
            return GlowCapture(dir, invalidate)
        }

        fun recover(root: File, eligible: (File) -> Boolean = { true }): Boolean {
            var ok = true
            for (dir in root.resolve("active").listFiles().orEmpty()) {
                if (eligible(dir) && dir.isDirectory && dir.resolve("opened").isFile) {
                    if (runCatching { if (dir.resolve("watch").exists()) WatchGlow.seal(dir) else freeze(dir) }.isFailure) ok = false
                }
            }
            return ok
        }

        private fun wav(pcm: ByteArray, offset: Long, marked: Boolean): ByteArray =
            ByteBuffer.allocate((if (marked) 72 else 44) + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt((if (marked) 64 else 36) + pcm.size).put("WAVEfmt ".toByteArray())
                .putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(pcm.size).put(pcm)
                .apply { if (marked) put("LIST".toByteArray()).putInt(20).put("glw1samp".toByteArray()).putInt(8).putLong(offset) }
                .array()

        private fun freeze(dir: File, failedEdit: Boolean = false) {
            val root = dir.parentFile!!.parentFile!!
            val queue = root.resolve("sealed").apply { mkdirs() }
            root.forceDirectory()
            val packed = dir.resolve("packed")
            if (packed.exists()) return publish(dir, packed, queue)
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
            val raw = (record?.get("typing_ms") as? List<*>).orEmpty()
            val intervals = raw.mapIndexed { i, entry ->
                val pair = entry as List<*>
                val active = record?.get("active") == true && i == raw.lastIndex
                (pair[0] as Number).toLong() to if (active) duration else (pair[1] as Number).toLong()
            }
            val opened = OffsetDateTime.parse(dir.resolve("opened").readText())
            val format = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", java.util.Locale.ROOT)
            val window = MAX_SEGMENT_LEN_SECONDS * 1000
            val staging = dir.resolve("packing")
            if (staging.exists()) check(staging.deleteRecursively())
            check(staging.mkdir())
            data class Window(val start: Long, val end: Long, val times: List<List<Long>>, val text: String)
            val windows = mutableListOf<Window>()
            var from = 0L
            do {
                var until = minOf(duration, from + window)
                if (duration - until in 1..2999L) until -= 3000
                val last = until == duration
                var text = ""
                val times = intervals.mapIndexedNotNull { i, (a, b) ->
                    val lo = maxOf(a, from)
                    val hi = minOf(b, until)
                    if (lo > hi || lo == hi && (a != b || lo == until && !last)) return@mapIndexedNotNull null
                    if (i == intervals.lastIndex && hi == b) text = record?.get("text") as? String ?: ""
                    listOf(lo - from, hi - from)
                }
                if (text.isNotEmpty() || media.any { file ->
                        val fields = file.nameWithoutExtension.split('-')
                        val start = fields[2].toLong()
                        val bytes = clips[file]?.second ?: if (fields[1] == "voice") file.length() - 44 else 1L
                        start * 32 + bytes > from * 32 && (start < until || last)
                    }) windows.add(Window(from, until, times, text))
                from = until
            } while (from < duration)
            for ((from, until, times, text) in windows) {
                val last = until == duration
                val id = if (windows.size > 1) UUID.randomUUID().toString() else dir.name
                val folder = staging.resolve(id)
                val out = folder.resolve("parts")
                check(out.mkdirs())
                val exists = pack(out, id, opened.plusNanos(from * 1_000_000).format(format), from, until, last,
                    media, clips, times, text)
                if (exists) {
                    if (windows.size > 1) out.resolve("session").commitBytes(dir.name.toByteArray())
                    out.forceDirectory()
                    folder.forceDirectory()
                } else check(folder.deleteRecursively())
            }
            staging.forceDirectory()
            Files.move(staging.toPath(), packed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            dir.forceDirectory()
            publish(dir, packed, queue)
        }

        private fun containedChild(parent: File, id: String): File {
            require(id.isNotBlank() && id != "." && id != ".." && '/' !in id && '\\' !in id && '\u0000' !in id) {
                "invalid glow id: $id"
            }
            val parentPath = parent.toPath().normalize()
            val target = parent.resolve(id)
            val targetPath = target.toPath().normalize()
            require(targetPath.parent == parentPath && !Files.isSymbolicLink(targetPath)) {
                "glow path escapes container: $id"
            }
            return target
        }

        fun composeWatch(root: File, id: String) = composeWatch(containedChild(root.resolve("watch"), id))

        fun retireSealed(root: File, id: String) = retire(containedChild(root.resolve("sealed"), id))

        // A receipt may be lost even after the phone uploaded the entire glow.
        // Replays must produce identical window IDs, part bytes and finish receipts.
        internal fun composeWatch(dir: File) {
            val root = dir.parentFile!!.parentFile!!
            val queue = root.resolve("sealed").apply { mkdirs() }
            root.forceDirectory()
            val packed = dir.resolve("packed")
            if (packed.exists()) return publish(dir, packed, queue)
            val meta = dir.resolve("manifest").json()
            val duration = (meta["duration"] as Number).toLong()
            val opened = OffsetDateTime.parse(meta["opened"] as String)
            val format = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", java.util.Locale.ROOT)
            val members = WatchGlow.members(dir)
            val media = members.filter { it.extension == "pcm" }
            val clips = media.associateWith { it to it.length() }
            val notes = members.filter { it.extension == "json" }.map { it.json() }
            val staging = dir.resolve("packing")
            if (staging.exists()) check(staging.deleteRecursively())
            check(staging.mkdir())
            var from = 0L
            do {
                val start = opened.plusNanos(from * 1_000_000)
                val midnight = 86_400_000L - start.toLocalTime().toNanoOfDay() / 1_000_000
                var boundary = from + minOf(midnight, MAX_SEGMENT_LEN_SECONDS * 1000L)
                // A same-day final voice tail is part of the original thought.
                // Leave it a full three seconds. Never borrow across midnight.
                val dayEnd = minOf(duration, from + midnight)
                if (dayEnd - boundary in 1L..2999L &&
                    notes.none {
                        val at = (it["at_ms"] as Number).toLong()
                        at in boundary..dayEnd && at < from + midnight
                    }) {
                    boundary = dayEnd - 3000L
                }
                val until = minOf(duration, boundary)
                val last = until == duration
                val lines = notes.mapNotNull { row ->
                    val at = (row["at_ms"] as Number).toLong()
                    if (at < from || at >= boundary) return@mapNotNull null
                    val parts = row["parts"] as List<*>
                    val note = linkedMapOf<String, Any?>(
                        "id" to row["id"], "at_ms" to at - from, "text" to row["text"],
                        "category" to parts.first(), "parts" to parts,
                    )
                    row["word"]?.let { note["word"] = it }
                    if (row["via_recent"] == true) note["via_recent"] = true
                    toJson(note)
                }
                if (lines.isEmpty() && until - from < 3000L) {
                    from = boundary
                    continue
                }
                val split = from > 0 || duration >= boundary
                val id = if (!split) dir.name else {
                    val bytes = ByteBuffer.wrap((dir.name + "/" + from).toByteArray().glowHash())
                    UUID((bytes.long and -61441L) or 0x4000L, (bytes.long and Long.MAX_VALUE.ushr(1)) or Long.MIN_VALUE).toString()
                }
                val folder = staging.resolve(id)
                val out = folder.resolve("parts")
                check(out.mkdirs())
                if (pack(out, id, start.format(format), from, until, last, media, clips, emptyList(), "", lines)) {
                    if (split) out.resolve("session").commitBytes(dir.name.toByteArray())
                    out.forceDirectory()
                    folder.forceDirectory()
                } else check(folder.deleteRecursively())
                from = boundary
            } while (from <= duration)
            staging.forceDirectory()
            Files.move(staging.toPath(), packed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            dir.forceDirectory()
            publish(dir, packed, queue)
        }

        // Only drain complete sends. On recovery, a moved or acknowledged window stays gone.
        private fun publish(dir: File, packed: File, queue: File) {
            for (child in checkNotNull(packed.listFiles())) {
                val existing = queue.resolve(child.name)
                if (existing.exists()) {
                    check(child.resolve("parts/finish").readBytes().contentEquals(existing.resolve("parts/finish").readBytes()))
                    check(child.deleteRecursively())
                } else Files.move(child.toPath(), existing.toPath(), StandardCopyOption.ATOMIC_MOVE)
                queue.forceDirectory()
                packed.forceDirectory()
            }
            retire(dir)
        }

        private fun pack(out: File, id: String, opened: String, from: Long, until: Long, last: Boolean,
                         media: List<File>, clips: Map<File, Pair<File, Long>>, times: List<List<Long>>, text: String,
                         notes: List<String>? = null): Boolean {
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
            var previousEnd = -1L
            // Transport files are minute-sized relative to the start of capture,
            // but each new window resets the journal's sample clock. Reblock
            // unaligned tails before emitting the next marked WAV continuation.
            var runStart = 0L
            var continuousSamples = 0L
            var carry: ByteArray? = null
            var buffered = 0
            fun emitVoice() {
                if (buffered == 0) return
                val pcm = checkNotNull(carry).copyOf(buffered)
                add("voice", runStart + continuousSamples / 16, wav(pcm, continuousSamples, true))
                continuousSamples += buffered / 2
                buffered = 0
            }
            for (file in media) {
                val fields = file.nameWithoutExtension.split('-')
                val start = fields[2].toLong()
                val clip = clips[file]
                if (clip == null && fields[1] != "voice") {
                    if (start >= from && (start < until || last)) add(fields[1], start - from, file.readBytes())
                    continue
                }
                val header = if (clip == null) 44L else 0L
                val length = clip?.second ?: (file.length() - header)
                check(length > 0 && length % 2 == 0L)
                val begin = maxOf(0L, (from - start) * 32)
                val end = minOf(length, (until - start) * 32 + if (last) 30 else 0)
                if (begin >= end) continue
                val localStart = start + begin / 32 - from
                if (notes != null) {
                    if (localStart != previousEnd) {
                        emitVoice()
                        continuousSamples = 0
                        runStart = localStart
                    }
                    val block = carry ?: ByteArray(1_920_000).also { carry = it }
                    java.io.RandomAccessFile(file, "r").use { input ->
                        input.seek(begin)
                        var remaining = end - begin
                        while (remaining > 0) {
                            val n = minOf(remaining.toInt(), block.size - buffered)
                            input.readFully(block, buffered, n)
                            buffered += n
                            remaining -= n
                            if (buffered == block.size) emitVoice()
                        }
                    }
                    previousEnd = localStart + (end - begin) / 32
                    continue
                }
                java.io.RandomAccessFile(clip?.first ?: file, "r").use { input ->
                    input.seek(header + begin)
                    var offset = 0L
                    while (offset < end - begin) {
                        val pcm = ByteArray(minOf(1_920_000L, end - begin - offset).toInt())
                        input.readFully(pcm)
                        add("voice", start + (begin + offset) / 32 - from, wav(pcm, offset / 2, clip != null))
                        offset += pcm.size
                    }
                }
            }
            emitVoice()
            if (!notes.isNullOrEmpty()) {
                val bytes = notes.joinToString("\n", postfix = "\n").encodeToByteArray(throwOnInvalidSequence = true)
                require(bytes.size <= WatchGlow.LIMIT && notes.size <= 256)
                add("notes", null, bytes)
            }
            if (items.isEmpty() && index == 0 && text.isEmpty()) return false
            if (times.isNotEmpty()) {
                val data = toJson(mapOf("typing_ms" to times, "text" to text))
                    .encodeToByteArray(throwOnInvalidSequence = true)
                var offset = 0
                while (offset < data.size) {
                    val end = offset + minOf(GLOW_ITEM_LIMIT, data.size - offset)
                    add("writing", null, data.copyOfRange(offset, end))
                    offset = end
                }
            }
            flush()
            val watch = notes != null
            if (watch) out.resolve("watch").commitBytes(byteArrayOf(1))
            out.resolve("finish").commitJson(mapOf(
                "v" to 1, "source" to "glow", "id" to id, "owner" to true,
                "opened_at" to opened, "duration_ms" to until - from,
                "parts" to index, "parts_sha256" to hash.digest().hexDigest(),
            ) + if (watch) mapOf("device" to "watch") else emptyMap())
            return true
        }

        internal fun retire(dir: File) {
            val trash = dir.parentFile!!.parentFile!!.resolve("retired").apply { mkdirs() }
            val done = trash.resolve(dir.name)
            if (done.exists()) check(done.deleteRecursively())
            Files.move(dir.toPath(), done.toPath(), StandardCopyOption.ATOMIC_MOVE)
            trash.forceDirectory()
            dir.parentFile!!.forceDirectory()
            done.deleteRecursively()
        }
    }
}
