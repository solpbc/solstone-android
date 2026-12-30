// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.observer

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/** One message of the Garmin glow format, version 1: a header and one part of one item. */
class GarminGlowMessage private constructor(
    val flags: Int, val kind: Int, val session: String, val window: String, val item: String,
    val opened: Long, val zone: Int, val part: Int, val parts: Int, val at: Long, val length: Long,
    val payload: ByteArray, val whole: Boolean,
) {
    val replyWanted get() = flags and 4 != 0
    val background get() = flags and 16 != 0
    internal val continues get() = flags and 64 != 0

    companion object {
        const val HEADER = 82
        const val VOICE = 1
        const val NOTE = 2
        const val END = 3
        const val HELLO = 4
        const val WORDS = 5

        /** Null when it isn't ours to answer. A damaged payload still gets an answer. */
        fun parse(raw: ByteArray): GarminGlowMessage? {
            if (raw.size < HEADER || !raw.copyOf(4).contentEquals("SLG1".toByteArray()) || raw[4] != 1.toByte()) return null
            val header = ByteBuffer.wrap(raw)
            val flags = header.get(5).toInt() and 255
            val kind = header.get(6).toInt()
            if (kind !in VOICE..WORDS) return null
            val ids = listOf(8, 24, 40).map { UUID(header.getLong(it), header.getLong(it + 8)) }
            val asking = kind >= HELLO
            if (!asking && ids.any { it.version() != 4 || it.variant() != 2 }) return null
            fun short(at: Int) = header.getShort(at).toInt() and 65535
            fun int(at: Int) = header.getInt(at).toLong() and 0xffffffffL
            val opened = header.getLong(56)
            val zone = header.getShort(64).toInt()
            val parts = short(68)
            if (!asking && (opened !in 0..253_402_300_799_999L || zone !in -1080..1080 || short(66) >= parts)) return null
            val payload = raw.copyOfRange(HEADER, raw.size)
            return GarminGlowMessage(
                flags, kind, ids[0].toString(), ids[1].toString(), ids[2].toString(), opened, zone,
                short(66), parts, int(70), int(74), payload,
                payload.size == short(78) && tag(payload) == short(80),
            )
        }

        /** The watch's own check. It looks at 16 bytes at most. */
        fun tag(bytes: ByteArray): Int {
            var tag = bytes.size and 65535
            val samples = minOf(bytes.size, 16)
            for (k in 0 until samples) {
                val at = if (samples == 1) 0 else k * (bytes.size - 1) / (samples - 1)
                tag = (tag * 33 + (bytes[at].toInt() and 255) + k) and 65535
            }
            return tag
        }
    }
}

/**
 * Glow from a Garmin watch, until it is whole. The watch deletes its only copy of an item once
 * [standing] says it is done, so that is said only after the item is checked and on disk.
 */
object GarminGlow {
    private const val PARTS = 64
    private const val PART = 16_384
    private const val VOICE = 400_000
    private const val NOTE = 4_096
    private const val NOTES = 256
    private const val DAY = 86_400_000L

    /** Three packets that the clip check takes as they are, when it works. */
    val PROBE: ByteArray = Base64.getDecoder().decode(
        "T2dnUwACAAAAAAAAAAAHAAAAAAAAAMoJdv0BE09wdXNIZWFkAQE4AYA+AAAAAABPZ2dTAAAAAAAAAAAAAAcAAAABAAAA8S0osQEIT3B1c1RhZ3NP" +
            "Z2dTAACABwAAAAAAAAcAAAACAAAAeyZHGQIEBHgBAgN4AQIDT2dnUwAAQAsAAAAAAAAHAAAAAwAAAOzALM0BBHgBAgM=",
    )

    /** Called before every change on disk, so a test can stop there. */
    internal var step: () -> Unit = {}

    /** Told of every failure that leaves something waiting here or on the watch. */
    @Volatile var report: (String, Throwable) -> Unit = { _, _ -> }

    /** What a message brought: nothing new and whole, a safe item, or a glow ready to send as well. */
    enum class Took { NOTHING, ITEM, GLOW }

    private fun inbox(root: File) = root.resolve("garmin")
    private fun window(root: File, id: String) = inbox(root).resolve("windows").resolve(id)
    private fun received(root: File, window: String) = inbox(root).resolve("received").resolve(window)
    fun aside(root: File) = root.resolve("aside")

    /** A new folder can be lost with all it holds until the one above it is on disk too. */
    private fun File.folder() {
        if (isDirectory) return
        val above = checkNotNull(parentFile)
        above.folder()
        if (!mkdir() && !isDirectory) throw IOException("no folder $name")
        above.forceDirectory()
    }
    private fun File.put(bytes: ByteArray) { step(); parentFile!!.folder(); commitBytes(bytes) }
    private fun File.put(value: Any?) = put(toJson(value).encodeToByteArray(throwOnInvalidSequence = true))
    private fun File.drop() { if (exists()) { step(); check(deleteRecursively()) } }
    private fun File.to(target: File) {
        step()
        target.parentFile!!.folder()
        Files.move(toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
        target.parentFile!!.forceDirectory()
        parentFile!!.forceDirectory()
    }

    private fun taken(root: File, window: String): Set<String> =
        (listed(received(root, window))?.get("items") as List<*>?).orEmpty().map { it as String }.toSet()

    /** A list of what a window brought. A damaged one says nothing, and must not hold up what comes after it. */
    private fun listed(file: File): Map<*, *>? {
        if (!file.isFile) return null
        val text = file.readText()
        return try {
            (parseJson(text) as Map<*, *>).also { fields ->
                require((fields["items"] as List<*>).all { it is String } && fields["at"] is Number)
            }
        } catch (error: Exception) {
            report("received", error)
            null
        }
    }

    /** An item that is safe: what the watch said of it, and what the check found. */
    private class Item(val id: String, private val fields: Map<*, *>) {
        val kind = number("kind").toInt()
        val at = number("at")
        val length = number("length")
        val got = number("got")
        val session = fields["session"] as String
        val opened = number("opened")
        val zone = number("zone").toInt()
        /** False for an item that was empty or set aside. */
        val kept = fields["kept"] == true
        val continues = fields["continues"] == true
        val fromStart = fields["from_start"] == true
        val toEnd = fields["to_end"] == true
        val start get() = at + minOf(number("skipped") / 48, length)
        val samples get() = number("samples")
        private fun number(name: String) = (fields[name] as Number?)?.toLong() ?: 0L
    }

    private fun items(window: File) = window.listFiles().orEmpty().filter { it.extension == "item" }
        .map { Item(it.nameWithoutExtension, it.json()) }

    /** What to tell the watch about [message]'s item: the next part wanted, and whether it is safe. */
    @Synchronized fun standing(root: File, message: GarminGlowMessage): List<Any> {
        val dir = window(root, message.window)
        if (dir.resolve("${message.item}.item").isFile || message.item in taken(root, message.window)) {
            return listOf(message.item, message.parts, 1)
        }
        val parts = dir.resolve(message.item)
        val next = (0 until message.parts).firstOrNull { !parts.resolve("$it").isFile }
        // Every part is here and yet it isn't safe. Naming this one again has the watch wait and retry.
        return listOf(message.item, next ?: message.part, 0)
    }

    /**
     * Keeps one part, and the item once it is whole.
     * [prepare] is the shared clip check. When it throws, it couldn't run and the clip stays as it is.
     */
    @Synchronized fun receive(root: File, message: GarminGlowMessage, now: Long, prepare: (ByteArray) -> ByteArray): Took {
        if (message.kind > GarminGlowMessage.END || !message.whole) return Took.NOTHING
        val dir = window(root, message.window)
        try {
            if (dir.resolve("${message.item}.item").isFile || message.item in taken(root, message.window)) return Took.NOTHING
            val parts = dir.resolve(message.item)
            val part = parts.resolve("${message.part}")
            if (!part.isFile) part.put(message.payload)
            if ((0 until message.parts).any { !parts.resolve("$it").isFile }) return Took.NOTHING
            if (!keep(root, message, now, prepare)) return Took.NOTHING
        } catch (error: IOException) {
            // No room, most likely. The watch still has it.
            report("receive", error)
            return Took.NOTHING
        }
        // The item is safe whatever happens from here, and leaving is tried again before every sync.
        return try {
            if (leave(root, now)) Took.GLOW else Took.ITEM
        } catch (error: Exception) {
            report("leave", error)
            Took.ITEM
        }
    }

    private fun keep(root: File, message: GarminGlowMessage, now: Long, prepare: (ByteArray) -> ByteArray): Boolean {
        val dir = window(root, message.window)
        val parts = dir.resolve(message.item)
        val files = (0 until message.parts).map { parts.resolve("$it") }
        val sizes = files.map(File::length)
        val limit = when (message.kind) {
            GarminGlowMessage.VOICE -> VOICE
            GarminGlowMessage.NOTE -> NOTE
            else -> PART
        }
        val fields = linkedMapOf<String, Any?>(
            "kind" to message.kind, "session" to message.session, "opened" to message.opened, "zone" to message.zone,
            "at" to message.at, "length" to message.length, "continues" to message.continues, "got" to now,
        )
        fun done(kept: Boolean) {
            dir.resolve("${message.item}.item").put(fields + ("kept" to kept))
            tidy(dir, message.item)
        }
        fun aside(files: List<File>, name: String = "") {
            for (file in files) aside(root).resolve(message.item).resolve(name + file.name).put(file.readBytes())
        }
        if (message.parts > PARTS || sizes.any { it > PART } || sizes.sum() > limit) {
            aside(files)
            done(false)
            return true
        }
        if (message.kind != GarminGlowMessage.VOICE) {
            val bytes = files.fold(ByteArray(0)) { all, file -> all + file.readBytes() }
            // Encoded here, so that text no file can hold is set aside like any other bad note.
            val value = runCatching {
                toJson(if (message.kind == GarminGlowMessage.NOTE) note(message, bytes) else end(bytes)).encodeToByteArray(throwOnInvalidSequence = true)
            }.getOrNull()
            val room = message.kind == GarminGlowMessage.END || value != null && items(dir)
                .filter { it.kind == GarminGlowMessage.NOTE && it.kept }.let { notes ->
                    notes.size < NOTES && notes.sumOf { dir.resolve("${it.id}.json").length() + 1 } +
                        value.size < WatchGlow.LIMIT
                }
            if (value == null || !room) aside(files) else dir.resolve("${message.item}.json").put(value)
            done(value != null && room)
            return true
        }
        val again = dir.resolve("${message.item}.again")
        val copy: Copy
        val first: Copy?
        try {
            copy = Copy(files, prepare)
            if ((copy.answer.sound == 3 || copy.damaged) && !copy.hole && !again.exists()) {
                // The watch's own check can miss a bad copy, so ask once more from the start.
                parts.to(again)
                return false
            }
            // Mostly the second copy is the same again.
            first = again.listFiles()?.sortedBy { it.name.toInt() }?.takeIf { before ->
                !copy.clean && !(before.size == files.size && before.indices.all { before[it].readBytes().contentEquals(files[it].readBytes()) })
            }?.let { Copy(it, prepare) }
        } catch (error: IOException) {
            throw error
        } catch (error: Throwable) {
            report("check", error)
            return false
        }
        // The second copy can be the worse one.
        val best = if (first != null && first.answer.samples > copy.answer.samples) first else copy
        if (!copy.clean && (copy.answer.sound != 1 || copy.hole || first != null)) {
            aside(files)
            first?.let { aside(it.files, "first-") }
        }
        if (best.answer.sound == 0) {
            fields["samples"] = best.answer.samples
            fields["skipped"] = best.answer.skipped
            fields["from_start"] = best.answer.known and 1 != 0
            fields["to_end"] = best.answer.known and 2 != 0 && !best.hole
            dir.resolve("${message.item}.ogg").put(best.answer.clip)
        }
        done(best.answer.sound == 0)
        return true
    }

    /** One copy of a clip, and what the check says of it. */
    private class Copy(val files: List<File>, prepare: (ByteArray) -> ByteArray) {
        /** An unreadable slot on the watch comes as an empty part. A clip cut there can look whole. */
        val hole = files.any { it.length() == 0L }
        val answer = files.fold(ByteArray(0)) { all, file -> all + file.readBytes() }.let { clip ->
            try {
                Answer(prepare(clip))
            } catch (error: Exception) {
                // A check that still takes a good clip works, and it is this one it can't take.
                // It must not hold up everything the watch has after it.
                val probe = runCatching { Answer(prepare(PROBE)) }.getOrNull()
                if (probe?.sound != 0 || !probe.clip.contentEquals(PROBE)) throw error
                report("clip", error)
                Answer(byteArrayOf(3))
            }
        }
        val damaged = answer.known and 4 != 0
        val clean = answer.sound == 0 && !damaged && !hole
    }

    /** The shared check's answer, as Rust/src/clip.rs lays it out. */
    private class Answer(bytes: ByteArray) {
        private val data = ByteBuffer.wrap(bytes)
        val sound = data.get().toInt().also { require(it in 0..3) }
        val known = if (sound == 0) data.get().toInt() else 0
        val samples = if (sound == 0) data.getLong() else 0
        val skipped = if (sound == 0) data.getLong() else 0
        val clip = ByteArray(data.remaining()).also { data.get(it) }
    }

    private fun tidy(dir: File, item: String) {
        dir.resolve(item).drop()
        dir.resolve("$item.again").drop()
    }

    private fun text(value: Any?, limit: Int) = (value as String).also {
        require(it.trim() == it && it.length in 1..limit && it.none(Char::isISOControl))
    }

    private fun note(message: GarminGlowMessage, bytes: ByteArray): Map<String, Any?> {
        val fields = parseJson(bytes.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>
        val parts = (fields["parts"] as List<*>).map { text(it, 96) }
        require(parts.size in 1..8 && parts.first() == fields["category"])
        require(parts.first() in setOf("feel", "body", "moment", "mind"))
        val note = linkedMapOf<String, Any?>(
            "id" to message.item, "at_ms" to message.at, "text" to text(fields["text"], 256),
            "category" to parts.first(), "parts" to parts,
        )
        (fields["word"] as Map<*, *>?)?.let {
            require(it["kind"] in setOf("person", "place", "project", "thing"))
            note["word"] = mapOf("kind" to it["kind"], "value" to text(it["value"], 64))
        }
        if (fields["via_recent"] == true) note["via_recent"] = true
        return note
    }

    private fun end(bytes: ByteArray): Map<String, Any?> {
        val fields = parseJson(bytes.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>
        val duration = (fields["duration"] as Number).toLong()
        require(duration in 0..DAY)
        return mapOf("items" to (fields["items"] as List<*>).map { UUID.fromString(it as String).toString() }, "duration" to duration)
    }

    /** Finishes what a kill left half done. True when that made a glow ready to send. */
    @Synchronized fun recover(root: File, now: Long): Boolean {
        val inbox = inbox(root)
        if (!inbox.isDirectory) return false
        val made = inbox.resolve("leaving").isFile && finish(root, now)
        inbox.resolve("packing").drop()
        each(root) { dir ->
            val gone = taken(root, dir.name)
            for (file in dir.listFiles().orEmpty()) {
                if (file.nameWithoutExtension in gone) file.drop()
            }
            for (item in items(dir)) tidy(dir, item.id)
            // The watch never finished these, and has long since let go of them.
            val last = dir.walk().maxOf { it.lastModified() }
            if (items(dir).isEmpty() && now - last > 30 * DAY) dir.drop()
        }
        for (list in inbox.resolve("received").listFiles().orEmpty()) {
            val at = if (list.name.endsWith(".tmp")) null else listed(list)?.get("at") as Number?
            if (at == null || now - at.toLong() > 30 * DAY) list.drop()
        }
        return made
    }

    /** One window that can't be read or packed must not hold the others. */
    private fun each(root: File, work: (File) -> Unit) {
        for (dir in inbox(root).resolve("windows").listFiles().orEmpty()) {
            try {
                work(dir)
            } catch (error: Exception) {
                // Half way out, this one goes first next time.
                if (inbox(root).resolve("leaving").isFile) throw error
                report("window", error)
            }
        }
    }

    /** Moves every window that is ready to the glows waiting to be sent. True when there is one. */
    @Synchronized fun leave(root: File, now: Long): Boolean {
        var made = recover(root, now)
        each(root) { dir ->
            val items = items(dir)
            if (items.isEmpty()) return@each
            val end = items.firstOrNull { it.kind == GarminGlowMessage.END && it.kept }
            val record = end?.let { dir.resolve("${it.id}.json").json() }
            val listed = (record?.get("items") as List<*>?).orEmpty()
            val here = items.map { it.id }.toSet()
            val whole = end != null && (here + taken(root, dir.name)).containsAll(listed)
            // Either way: a clock that was wrong and is put right must not hold it for years.
            val waited = abs(now - items.maxOf { it.got })
            if (!whole && waited < DAY) return@each

            val media = items.filter { it.kept && it.kind != GarminGlowMessage.END }.sortedWith(compareBy({ it.start }, { it.at }, { it.id }))
            val notes = media.filter { it.kind == GarminGlowMessage.NOTE }
            val voice = place(media.filter { it.kind == GarminGlowMessage.VOICE })
            val duration = maxOf((record?.get("duration") as Number?)?.toLong() ?: 0L,
                notes.maxOfOrNull { it.at } ?: 0L, voice.maxOfOrNull { it.until } ?: 0L)
            val short = notes.isEmpty() && duration < 3000
            // Without its end record, more of a short one may still come.
            if (short && media.isNotEmpty() && end == null && waited < 30 * DAY) return@each
            var id: String? = null
            if (!short && media.isNotEmpty()) {
                id = if (whole && here.containsAll(listed)) dir.name else later(dir.name, media.first().id)
                inbox(root).resolve("packing").drop()
                pack(inbox(root).resolve("packing").resolve(id).resolve("parts"), dir, id, media.first(), voice, notes, duration)
            }
            // From here on this glow is on its way, whatever happens.
            inbox(root).resolve("leaving").put(mapOf("window" to dir.name, "id" to id, "items" to here.toList(), "whole" to whole))
            if (finish(root, now)) made = true
        }
        return made
    }

    private fun finish(root: File, now: Long): Boolean {
        val leaving = inbox(root).resolve("leaving")
        val fields = leaving.json()
        val name = fields["window"] as String
        val items = (fields["items"] as List<*>).map { it as String }
        received(root, name).put(mapOf("at" to now, "items" to (taken(root, name) + items).toList()))
        var made = false
        (fields["id"] as String?)?.let { id ->
            val packed = inbox(root).resolve("packing").resolve(id)
            val sealed = root.resolve("sealed").resolve(id)
            // Read first: a sync may be taking that one away.
            val before = sealed.resolve("parts/finish").takeIf(File::isFile)?.readBytes()
            if (packed.exists() && !sealed.exists()) {
                packed.to(sealed)
                made = true
            } else if (packed.exists()) {
                // Sent again after a month or more, while the first is still waiting here.
                val finish = packed.resolve("parts/finish").readBytes()
                if (!finish.contentEquals(before)) {
                    val other = aside(root).resolve(id).resolve(finish.glowHash().hexDigest().take(8))
                    if (!other.exists()) packed.to(other)
                }
                packed.drop()
            }
        }
        val dir = window(root, name)
        for (item in items) {
            for (kind in listOf("ogg", "json", "item")) dir.resolve("$item.$kind").drop()
            tidy(dir, item)
        }
        if (fields["whole"] == true || dir.listFiles().isNullOrEmpty()) dir.drop()
        leaving.drop()
        return made
    }

    /** A glow that isn't its whole window: an id that is the same however often it is made. */
    private fun later(window: String, first: String): String {
        val bytes = ByteBuffer.wrap("$window/$first".toByteArray().glowHash())
        return UUID((bytes.long and -61441L) or 0x4000L, (bytes.long and Long.MAX_VALUE.ushr(1)) or Long.MIN_VALUE).toString()
    }

    private class Placed(val item: Item, val at: Long, val continues: Boolean) {
        val until get() = at + (item.samples + 47) / 48
    }

    private fun place(clips: List<Item>): List<Placed> {
        val placed = mutableListOf<Placed>()
        for (clip in clips) {
            val before = placed.lastOrNull()
            placed.add(Placed(
                clip, maxOf(clip.start, before?.until ?: 0L),
                clip.continues && clip.fromStart && before != null && before.item.toEnd &&
                    before.item.at + before.item.length == clip.at,
            ))
        }
        return placed
    }

    private fun pack(out: File, dir: File, id: String, first: Item, voice: List<Placed>, notes: List<Item>, duration: Long) {
        val hash = MessageDigest.getInstance("SHA-256")
        var index = 0
        fun part(item: Map<String, Any>) {
            val body = toJson(mapOf("v" to 1, "source" to "glow", "id" to id, "index" to index, "items" to listOf(item))).toByteArray()
            check(body.size <= GLOW_PART_LIMIT)
            out.resolve("$index").put(body)
            hash.update(body.glowHash())
            index++
        }
        val base64 = Base64.getEncoder()
        for (clip in voice) {
            val item = linkedMapOf<String, Any>("kind" to "voice", "at_ms" to clip.at, "codec" to "opus")
            if (clip.continues) item["continues"] = true
            part(item + ("data" to base64.encodeToString(dir.resolve("${clip.item.id}.ogg").readBytes())))
        }
        if (notes.isNotEmpty()) {
            val lines = notes.joinToString("\n", postfix = "\n") { dir.resolve("${it.id}.json").readText() }
            part(mapOf("kind" to "notes", "data" to base64.encodeToString(lines.toByteArray())))
        }
        out.resolve("session").put(first.session.toByteArray())
        out.resolve("watch").put(byteArrayOf(1))
        if (voice.isNotEmpty()) out.resolve("opus").put(byteArrayOf(1))
        val opened = Instant.ofEpochMilli(first.opened).atOffset(ZoneOffset.ofTotalSeconds(first.zone * 60))
            .format(DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSxxx", Locale.ROOT))
        out.resolve("finish").put(mapOf(
            "v" to 1, "source" to "glow", "id" to id, "owner" to true, "opened_at" to opened, "duration_ms" to duration,
            "parts" to index, "parts_sha256" to hash.digest().hexDigest(), "device" to "watch",
        ))
    }
}
