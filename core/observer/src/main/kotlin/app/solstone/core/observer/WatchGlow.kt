// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.observer

import app.solstone.core.pl.parseJson
import java.io.*
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

data class WatchNote(val text: String, val parts: List<String>, val kind: String? = null, val value: String? = null, val recent: Boolean = false)

/** Members stay on the watch until the phone has the complete manifest.
 * A dropped acknowledgement can only resend identical IDs and bytes. */
object WatchGlow {
    const val PATH = "/solstone/courier/glow"
    const val RECEIPT = "$PATH/receipt"
    const val REQUEST = "$PATH/request"
    const val WORDS = "$PATH/words"
    const val CLEAR = "$PATH/clear"
    const val REFRESH = "$PATH/refresh"
    const val ACK = "$PATH/ack"
    const val LIMIT = 262144
    const val TAP = "$PATH/tap"
    /** The scene picked on the phone, as its plain name. A watch that predates it ignores the path. */
    const val SCENE = "$PATH/scene"
    private const val BLOCK = 2 * 1024 * 1024

    fun root(base: File) = base.resolve("glow")
    fun windows(root: File) = root.resolve("sealed").listFiles().orEmpty().filter { it.isDirectory }
    private fun uuid(s: String) = s.also { require(UUID.fromString(it).let { id -> id.version() == 4 && id.variant() == 2 && id.toString() == it }) }
    private fun member(s: String) = s.also { require(it.matches(Regex("[0-9]+-(tap-[0-9]+[.]json|voice-[0-9]+[.]pcm)"))) }

    internal fun seal(dir: File) {
        val root = dir.parentFile!!.parentFile!!
        val manifest = dir.resolve("manifest")
        if (!manifest.exists()) {
            val files = checkNotNull(dir.listFiles()).filter { it.extension == "json" || it.extension == "clip" }
                .sortedBy { it.name.substringBefore('-').toInt() }
            var duration = dir.resolve("elapsed").takeIf(File::exists)?.readText()?.toLong() ?: 0L
            val taps = mutableListOf<String>()
            var previousEnd = -1L
            val entries = files.mapNotNull { file ->
                val at = file.nameWithoutExtension.substringAfterLast('-').toLong()
                val data = if (file.extension == "clip") {
                    val length = file.readText().toLong()
                    val pcm = dir.resolve(file.nameWithoutExtension + ".pcm")
                    require(length in 2..BLOCK.toLong() && pcm.length() >= length)
                    duration = maxOf(duration, at + length / 32)
                    require(length % 2L == 0L)
                    // A tail cut at the minute boundary continues the preceding stretch.
                    val tail = previousEnd == at
                    previousEnd = at + length / 32
                    if (!tail && length < 32_000) return@mapNotNull null
                    RandomAccessFile(pcm, "rw").use { it.setLength(length); it.fd.sync() }
                    pcm
                } else {
                    previousEnd = -1L
                    taps.add(uuid(file.json()["id"] as String))
                    duration = maxOf(duration, at)
                    file
                }
                listOf(data.name, data.readBytes().glowHash().hexDigest())
            }
            if (entries.isEmpty() || (taps.isEmpty() && duration < 3000)) return GlowCapture.retire(dir)
            manifest.commitJson(mapOf("v" to 1, "id" to dir.name, "opened" to dir.resolve("opened").readText(),
                "duration" to duration, "session_id" to dir.name, "expected_note_ids" to taps,
                "has_voice" to (entries.size > taps.size), "members" to entries))
        }
        val queue = root.resolve("sealed").apply { mkdirs() }
        root.forceDirectory()
        Files.move(dir.toPath(), queue.resolve(dir.name).toPath(), StandardCopyOption.ATOMIC_MOVE)
        queue.forceDirectory()
        dir.parentFile!!.forceDirectory()
    }

    fun members(window: File): List<File> {
        val manifest = window.resolve("manifest")
        return (manifest.json()["members"] as List<*>).map {
            window.resolve(member((it as List<*>)[0] as String))
        } + manifest
    }

    fun sendOrder(window: File) = members(window).sortedBy {
        when (it.extension) { "json" -> 0; "pcm" -> 1; else -> 2 }
    }

    fun write(file: File, output: OutputStream): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val stream = DataOutputStream(DigestOutputStream(output, hash))
        stream.writeInt(1)
        stream.writeUTF(file.parentFile!!.name)
        stream.writeUTF(file.name)
        stream.writeInt(Math.toIntExact(file.length()))
        file.inputStream().use { it.copyTo(stream) }
        val receipt = hash.digest()
        output.write(receipt)
        output.flush()
        return receipt
    }

    private fun validate(dir: File, manifest: Map<*, *>) {
        require(manifest["v"].toString() == "1" && manifest["id"] == dir.name && manifest["session_id"] == dir.name)
        val opened = java.time.OffsetDateTime.parse(manifest["opened"] as String)
        val duration = manifest["duration"].toString().toLong()
        require(duration >= 0)
        val entries = manifest["members"] as List<*>
        require(entries.isNotEmpty())
        val names = mutableSetOf<String>()
        val ids = linkedSetOf<String>()
        var previous = -1
        var end = 0L
        var voice = false
        for (row in entries) {
            val name = member((row as List<*>)[0] as String)
            val file = dir.resolve(name)
            val serial = name.substringBefore('-').toInt()
            val at = file.nameWithoutExtension.substringAfterLast('-').toLong()
            require(names.add(name) && serial > previous && at in end..duration)
            previous = serial
            require(file.readBytes().glowHash().hexDigest() == row[1])
            if (file.extension == "json") {
                val fields = file.json()
                require(ids.add(uuid(fields["id"] as String)))
                require(fields["at_ms"].toString().toLong() == at && fields["session_id"] == dir.name)
                require(java.time.OffsetDateTime.parse(fields["tapped_at"] as String) == opened.plusNanos(at * 1_000_000))
                val parts = fields["parts"] as List<*>
                require(parts.size in 1..8 && parts.first() == fields["category"])
                require(parts.first() in setOf("feel", "body", "moment", "mind"))
                fun valid(s: Any?, limit: Int) = s is String && s.trim() == s && s.length in 1..limit && s.none(Char::isISOControl)
                require(valid(fields["text"], 256) && parts.all { valid(it, 96) })
                fields["word"]?.let {
                    it as Map<*, *>
                    require(it["kind"] in setOf("person", "place", "project", "thing") && valid(it["value"], 64))
                }
                end = at
            } else {
                voice = true
                require(file.length() % 2 == 0L && file.length() / 32 <= duration - at)
                end = at + file.length() / 32
            }
        }
        require(ids.toList() == manifest["expected_note_ids"] && voice == manifest["has_voice"])
        require(names == checkNotNull(dir.list()).filterNot { it == "manifest" || it.endsWith(".tmp") }.toSet())
    }

    @Synchronized fun receive(root: File, input: InputStream, tap: Boolean, allowed: () -> Boolean): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val stream = DataInputStream(DigestInputStream(input, hash))
        require(stream.readInt() == 1)
        val id = uuid(stream.readUTF())
        val name = stream.readUTF()
        val final = name == "manifest"
        if (!final) member(name)
        require(tap == name.endsWith(".json"))
        val size = stream.readInt()
        require(size in 1..(if (tap) 8192 else BLOCK))
        val bytes = ByteArray(size).also { stream.readFully(it) }
        val receipt = hash.digest()
        require(receipt.contentEquals(ByteArray(32).also { stream.readFully(it) }))
        check(allowed())
        val incoming = root.resolve("incoming")
        val dir = incoming.resolve(id).apply { mkdirs() }
        root.forceDirectory()
        incoming.forceDirectory()
        if (tap) {
            val fields = parseJson(bytes.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>
            require(fields["session_id"] == id && fields["text"] is String && fields["parts"] is List<*>)
            uuid(fields["id"] as String)
        }
        val target = dir.resolve(name)
        if (final) validate(dir, parseJson(bytes.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>)
        if (target.exists()) require(target.readBytes().contentEquals(bytes)) else target.commitBytes(bytes)
        if (final) {
            check(allowed())
            val ready = root.resolve("watch").apply { mkdirs() }
            root.forceDirectory()
            val dest = ready.resolve(id)
            if (dest.exists()) {
                require(dest.resolve(name).readBytes().contentEquals(bytes))
                dir.deleteRecursively()
            } else Files.move(dir.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE)
            ready.forceDirectory()
            incoming.forceDirectory()
        }
        return receipt
    }

    fun accept(window: File, peer: String, expected: ByteArray, from: String, receipt: ByteArray): Boolean {
        if (peer != from || expected.size != 32 || !expected.contentEquals(receipt)) return false
        GlowCapture.retire(window)
        return true
    }

    data class Word(val word: String, val kind: String, val display: String, val photo: ByteArray?)

    fun decode(bytes: ByteArray): List<Word> {
        require(bytes.size <= LIMIT)
        val body = parseJson(bytes.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>
        require(body["v"] is Number && body["v"].toString() == "1" && (body["rev"] as String).matches(Regex("[0-9a-f]{64}")))
        val rows = body["words"] as List<*>
        require(rows.size <= 256)
        val seen = mutableSetOf<String>()
        var photos = 0
        fun clean(s: String) = s.also { require(it.trim() == it && it.length in 1..48 && it.none(Char::isISOControl)) }
        return rows.map { row ->
            row as Map<*, *>
            val word = clean(row["word"] as String)
            val display = clean(row["display"] as String? ?: word)
            require(display.lowercase() == word && seen.add(word))
            val kind = row["kind"] as String
            require(kind in setOf("place", "person", "project", "thing"))
            val photo = (row["photo"] as String?)?.let {
                require(kind == "person" && ++photos <= 24)
                Base64.getDecoder().decode(it).also { b -> require(b.size in 1..8192) }
            }
            Word(word, kind, display, photo)
        }
    }
}
