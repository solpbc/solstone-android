// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseJournalCapability
import app.solstone.core.pl.parseJournalVersionCurrent
import app.solstone.core.pl.readSystemStatus
import app.solstone.core.pl.toJson
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale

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

class GlowBundle private constructor(val stars: ByteArray, val garden: ByteArray, val words: List<String>) {
    companion object {
        const val LIMIT = 524288
        fun pinned(name: String, bytes: ByteArray): Boolean {
            if (bytes.size != when (name) { "stars" -> 57981; "garden" -> 77970; else -> return false }) return false
            return bytes.glowHash().hexDigest() == when (name) {
                "stars" -> "5ae48a7311bd0ed2b7ad4ed96a34d693f980d6043e11a24968618a3715883c0d"
                "garden" -> "702d5a5f7bd6a31a3c2da582d728149e05526330b12937d54718a04f40d6072b"
                else -> ""
            }
        }

        fun verified(body: ByteArray): GlowBundle {
            require(body.size <= LIMIT)
            val data = parseJson(body.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>
            require(data["v"].toString() == "1" && data["v"] is Number)
            fun scene(name: String): ByteArray {
                val encoded = data[name] as String
                val bytes = Base64.getDecoder().decode(encoded)
                require(pinned(name, bytes) && encoded == Base64.getEncoder().encodeToString(bytes))
                return bytes
            }
            val words = (data["words"] as List<*>).map {
                val word = it as String
                require(word.length in 1..48 && word.trim() == word && word.lowercase(Locale.ROOT) == word)
                require(word.none(Char::isISOControl))
                word.encodeToByteArray(throwOnInvalidSequence = true)
                word
            }
            require(words.size <= 256 && words.distinct().size == words.size)
            return GlowBundle(
                scene("stars"),
                scene("garden"),
                words,
            )
        }
    }
}

enum class GlowResult { CLEAN, RETRY, REFUSED, CHANGED }

/** A sealed glow whose own files are missing or aren't what was sealed. */
private class BrokenGlow : Exception()

/** A sealed glow whose files could not be read this time. */
private class UnreadGlow(cause: IOException) : Exception(cause)

private fun glowBytes(file: File): ByteArray {
    if (!file.isFile || file.length() !in 1..GLOW_PART_LIMIT.toLong()) throw BrokenGlow()
    return try { file.readBytes() } catch (failure: IOException) { throw UnreadGlow(failure) }
}

private fun glowPartCount(finish: ByteArray): Int = runCatching {
    ((parseJson(finish.decodeToString(throwOnInvalidSequence = true)) as Map<*, *>)["parts"] as Number).toInt()
}.getOrNull()?.takeIf { it >= 0 } ?: throw BrokenGlow()

private const val BASE = "/app/devices/ingest/glow"

/** Marks a refused glow with the version of the journal that couldn't read it. */
private const val UNREAD = "unread by "
private val headers = mapOf("X-Solstone-Protocol-Version" to "3", "Content-Type" to "application/json")

/** Cache lifetime follows a confirmed link. Held sends instead follow the device. */
class GlowDelivery(
    private val root: File,
    private val now: () -> Long = System::currentTimeMillis,
    /** Moves what a Garmin watch has finished to the glows waiting here. False when it should be tried again. */
    private val leave: () -> Boolean = { true },
    private val changed: () -> Unit = {},
) {
    private val cache = root.resolve("cache")
    private val owner = cache.resolve("owner")
    private val capable = cache.resolve("capable")
    private val bundle = cache.resolve("bundle")
    private val typed = cache.resolve("typed")
    private val typedAt = cache.resolve("typedAt")
    private val watchCapable = cache.resolve("glow_watch")
    private val opusCapable = cache.resolve("glow_opus")
    private val watchKey = cache.resolve("watchKey")

    fun watchSnapshot(): ByteArray? = synchronized(monitor) {
        if (!supported() || !watchCapable.exists()) return null
        if (!watchKey.exists()) watchKey.commitBytes(java.util.UUID.randomUUID().toString().toByteArray())
        watchKey.readBytes() + if (typed.isFile) typed.readBytes() else byteArrayOf()
    }

    fun takesWatch(): Boolean = synchronized(monitor) { supported() && watchCapable.isFile }

    fun takesOpus(): Boolean = synchronized(monitor) { takesWatch() && opusCapable.isFile }

    /** The owner's words with their revision, for a watch that can't keep the whole list as it comes. */
    fun typedWords(): Pair<String, List<WatchGlow.Word>>? = synchronized(monitor) {
        if (!takesWatch() || !typed.isFile) return null
        runCatching { (typed.json()["rev"] as String) to WatchGlow.decode(typed.readBytes()) }.getOrNull()
    }

    private fun refreshWords(client: PlHttpClient, advertised: Boolean, current: () -> Boolean) {
        synchronized(monitor) {
            if (!current()) return
            if (advertised && typedAt.isFile && now() - typedAt.readText().toLong() in 0 until 86_400_000L) return
        }
        val response = if (advertised) client.request("GET", "$BASE/words", headers, null, WatchGlow.LIMIT) else null
        val body = when (response?.status) {
            null, 404, 405 -> null
            200 -> response.body.also { WatchGlow.decode(it) }
            else -> return
        }
        synchronized(monitor) {
            if (!current()) return
            if (body == null) {
                typedAt.delete()
                if (typed.exists()) {
                    check(typed.delete())
                    changed()
                }
            } else {
                typed.commitBytes(body)
                typedAt.commitJson(now())
                changed()
            }
        }
    }

    private val attempt = cache.resolve("attempt")
    private val refreshed = cache.resolve("refreshed")
    private val monitor = Any()
    private var peer: String? = null
    private var withdrawn = false
    @Volatile private var epoch = 0L

    // Fence callbacks independently of disk cleanup and of the next peer's readiness.
    fun generation(): Long = epoch

    fun pair(key: String?) = synchronized(monitor) {
        if (key != null && key == peer && epoch > 0) return@synchronized
        epoch++
        peer = null
        changed()
        if (key == null || !owner.isFile || owner.readText() != key) {
            check(cache.deleteRecursively())
            if (key != null) owner.commitBytes(key.toByteArray())
        }
        peer = key
        withdrawn = false
        changed()
    }

    fun supported(): Boolean = synchronized(monitor) { !withdrawn && peer != null && capable.isFile }

    fun available(): Boolean = synchronized(monitor) {
        !withdrawn && peer != null && capable.isFile && bundle.isFile
    }

    fun load(): GlowBundle? = synchronized(monitor) {
        if (!available()) return null
        runCatching {
            require(bundle.length() <= GlowBundle.LIMIT)
            GlowBundle.verified(bundle.readBytes())
        }.onFailure {
            epoch++
            bundle.delete()
            refreshed.delete()
            changed()
        }.getOrNull()
    }

    private fun refused(): List<File> {
        if (peer == null) return emptyList()
        val sealed = root.resolve("sealed")
        return cache.resolve("conflicts").listFiles().orEmpty()
            .filter { it.isFile && sealed.resolve(it.name).isDirectory }
    }

    /** Glows this journal would not take. They stay here until the owner removes them. */
    fun conflicts(): Set<String> = synchronized(monitor) { refused().map { it.name }.toSet() }

    /** True while a glow this journal's version couldn't read waits for a later version. */
    fun holdsUnread(): Boolean = synchronized(monitor) {
        refused().any { it.readText().startsWith(UNREAD) }
    }

    /** True while a glow this journal refused waits for the owner to remove it. */
    fun hasRefusedConflicts(): Boolean = synchronized(monitor) {
        refused().any { !it.readText().startsWith(UNREAD) }
    }

    /**
     * Removes the refused glows the owner confirmed. One refused since then, or still waiting, stays.
     * A glow that can't be removed doesn't stop the others; the failures come back to the caller.
     */
    fun discardConflicts(confirmed: Set<String>): List<Throwable> = synchronized(monitor) {
        val failures = refused().filter { it.name in confirmed }.mapNotNull { marker ->
            runCatching {
                GlowCapture.retireSealed(root, marker.name)
                cache.resolve("progress").resolve(marker.name).delete()
                marker.delete()
            }.exceptionOrNull()
        }
        changed()
        failures
    }

    // `glow_watch` is written before `capable` in the same sync, so its absence here is an answer.
    private fun holdsWatchGlows() = supported() && !watchCapable.isFile

    /** A sealed glow of a kind the paired journal is too old to take. */
    private fun held(glow: File) = supported() && (
        glow.resolve("parts/watch").exists() && !watchCapable.isFile ||
            glow.resolve("parts/opus").exists() && !opusCapable.isFile
        )

    /** Watch glows the paired journal is too old to take. */
    fun heldForJournal(): Boolean = synchronized(monitor) {
        val conflicts = cache.resolve("conflicts")
        holdsWatchGlows() && root.resolve("watch").listFiles().orEmpty().any { it.isDirectory } ||
            root.resolve("sealed").listFiles().orEmpty().any { held(it) && !conflicts.resolve(it.name).isFile }
    }

    private fun withdraw() {
        if (!withdrawn && capable.exists()) epoch++
        withdrawn = true
        changed()
        if (capable.exists()) check(capable.delete())
        if (cache.exists()) cache.forceDirectory()
    }

    fun pending(): Int = synchronized(monitor) {
        val conflicts = cache.resolve("conflicts")
        val watch = if (holdsWatchGlows()) 0 else root.resolve("watch").listFiles().orEmpty().count { it.isDirectory }
        watch + root.resolve("sealed").listFiles().orEmpty().count { dir ->
            dir.isDirectory && !conflicts.resolve(dir.name).isFile && !held(dir)
        }
    }

    /** [onTakenIn] runs each time the journal has a whole glow, once it is done with here. */
    @Synchronized fun sync(
        client: PlHttpClient,
        key: String,
        onTakenIn: () -> Unit = {},
        current: () -> Boolean,
    ): GlowResult {
        val generation = synchronized(monitor) { epoch }
        fun valid() = current() && synchronized(monitor) { epoch == generation && key == peer }
        if (!valid()) return GlowResult.CHANGED
        return try {
            val status = readSystemStatus(client)
            if (!valid()) return GlowResult.CHANGED
            if (status.status in listOf(401, 403)) return GlowResult.REFUSED
            val supported = parseJournalCapability(status.status, status.body.decodeToString(throwOnInvalidSequence = true), "glow") ?: return GlowResult.RETRY
            val watch = supported && parseJournalCapability(status.status, status.body.decodeToString(), "glow_watch") == true
            val opus = watch && parseJournalCapability(status.status, status.body.decodeToString(), "glow_opus") == true
            val version = parseJournalVersionCurrent(status.body.decodeToString()).orEmpty()
            var outcome = GlowResult.CLEAN
            val fetch = synchronized(monitor) {
                if (!valid()) return GlowResult.CHANGED
                if (watch != watchCapable.isFile) {
                    if (watch) watchCapable.commitBytes(byteArrayOf(1)) else {
                        check(watchCapable.delete())
                        typed.delete()
                        typedAt.delete()
                    }
                    changed()
                }
                if (opus != opusCapable.isFile) {
                    if (opus) opusCapable.commitBytes(byteArrayOf(1)) else check(opusCapable.delete())
                    changed()
                }
                if (!supported) {
                    withdraw()
                    return GlowResult.CLEAN
                }
                if (withdrawn || !capable.isFile) {
                    withdrawn = false
                    capable.commitBytes(byteArrayOf(1))
                    changed()
                }
                val time = now()
                val due = !refreshed.isFile || time - refreshed.readText().toLong() >= 86_400_000L
                if (due && (!attempt.isFile || time - attempt.readText().toLong() >= 30_000L)) {
                    try {
                        attempt.commitJson(time)
                        true
                    } catch (_: IOException) {
                        outcome = GlowResult.RETRY
                        false
                    }
                } else {
                    if (due) outcome = GlowResult.RETRY
                    false
                }
            }
            if (fetch && valid()) {
                val response = try {
                    client.request("GET", "$BASE/bundle", headers, null, GlowBundle.LIMIT)
                } catch (_: Exception) {
                    // Bundle size and decoding limits are independent of ingestion.
                    null
                }
                if (!valid()) return GlowResult.CHANGED
                if (response == null) outcome = GlowResult.RETRY
                else if (response.status in listOf(401, 403)) return GlowResult.REFUSED
                else if (response.status in listOf(404, 405)) return refreshAfterMissing(client, ::valid)
                else if (response.status == 200 && runCatching { GlowBundle.verified(response.body) }.isSuccess) {
                    synchronized(monitor) {
                        if (!valid()) return GlowResult.CHANGED
                        try {
                            bundle.commitBytes(response.body)
                            refreshed.commitJson(now())
                            changed()
                        } catch (_: IOException) {
                            outcome = GlowResult.RETRY
                        }
                    }
                } else outcome = GlowResult.RETRY
            }
            // Older journals and an unavailable optional list never block a send.
            runCatching {
                refreshWords(client, watch && parseJournalCapability(status.status, status.body.decodeToString(), "glow_typed_words") == true, ::valid)
            }
            if (watch) for (raw in root.resolve("watch").listFiles().orEmpty().filter { it.isDirectory }) {
                if (!valid()) return GlowResult.CHANGED
                if (runCatching { GlowCapture.composeWatch(root, raw.name) }.isFailure) outcome = GlowResult.RETRY
            }
            // Whatever a Garmin watch left behind that is ready by now.
            if (!leave()) outcome = GlowResult.RETRY
            for (dir in root.resolve("sealed").listFiles().orEmpty().filter { it.isDirectory }) {
                if (!valid()) return GlowResult.CHANGED
                if (!watch && dir.resolve("parts/watch").exists()) continue
                if (!opus && dir.resolve("parts/opus").exists()) continue
                val result = try {
                    send(dir, client, version, onTakenIn, ::valid)
                } catch (_: BrokenGlow) {
                    // It stays here, still waiting. The others can go.
                    continue
                } catch (_: UnreadGlow) {
                    GlowResult.RETRY
                }
                when (result) {
                    GlowResult.CLEAN -> Unit
                    GlowResult.RETRY -> outcome = result
                    else -> return result
                }
            }
            outcome
        } catch (_: Exception) {
            if (valid()) GlowResult.RETRY else GlowResult.CHANGED
        }
    }

    private fun refreshAfterMissing(client: PlHttpClient, current: () -> Boolean): GlowResult {
        if (!current()) return GlowResult.CHANGED
        val status = readSystemStatus(client)
        synchronized(monitor) {
            if (!current()) return GlowResult.CHANGED
            if (status.status == 401 || status.status == 403) return GlowResult.REFUSED
            if (parseJournalCapability(status.status, status.body.decodeToString(throwOnInvalidSequence = true), "glow") == false) {
                withdraw()
            }
        }
        return GlowResult.CHANGED
    }

    private fun send(
        dir: File,
        client: PlHttpClient,
        version: String,
        onTakenIn: () -> Unit,
        current: () -> Boolean,
    ): GlowResult {
        val parts = dir.resolve("parts")
        val finish = parts.resolve("finish")
        val count = glowPartCount(glowBytes(finish))
        // Only immutable requests follow the device across confirmed links.
        val progress = cache.resolve("progress").resolve(dir.name)
        val conflict = cache.resolve("conflicts").resolve(dir.name)
        val saved = synchronized(monitor) {
            if (!current()) return GlowResult.CHANGED
            if (conflict.isFile) {
                // A clip this journal couldn't read may be fine by a later one.
                val by = conflict.readText()
                if (version.isEmpty() || !by.startsWith(UNREAD) || by == UNREAD + version) return GlowResult.CLEAN
                progress.delete()
                check(conflict.delete())
                changed()
            }
            // Progress that can't be right starts this glow over. The journal takes the same parts again.
            runCatching { progress.json() }.getOrNull()?.takeIf { (it["index"] as? Number)?.toInt() in 0..count }
        }
        if (((saved?.get("after") as? Number)?.toLong() ?: 0) > now()) return GlowResult.RETRY
        var index = (saved?.get("index") as? Number)?.toInt() ?: 0
        fun save(next: Int, after: Long = 0) = synchronized(monitor) {
            check(current())
            progress.commitJson(mapOf("index" to next, "after" to after))
            index = next
        }
        var replay = false
        while (current()) {
            val final = index == count
            val file = if (final) finish else parts.resolve(index.toString())
            val data = glowBytes(file)
            val session = parts.resolve("session").takeIf { final && it.exists() }?.let {
                try { it.readText() } catch (failure: IOException) { throw UnreadGlow(failure) }
            }
            val response = post(client, if (final) "finish" else "part", data, current, session)
            if (!current()) return GlowResult.CHANGED
            if (response.status == 401 || response.status == 403) return GlowResult.REFUSED
            if (response.status in listOf(404, 405)) return refreshAfterMissing(client, current)
            val receipt = runCatching { parseJson(response.body.decodeToString(throwOnInvalidSequence = true)) as? Map<*, *> }
                .getOrNull() ?: return GlowResult.RETRY
            if (response.status == 400 && receipt["reason_code"] == "glow_invalid" && parts.resolve("opus").exists()) {
                synchronized(monitor) {
                    if (!current()) return GlowResult.CHANGED
                    conflict.commitBytes((UNREAD + version).toByteArray())
                    changed()
                    return GlowResult.CLEAN
                }
            }
            if (response.status == 409) {
                if (receipt["reason_code"] == "glow_conflict") synchronized(monitor) {
                    if (!current()) return GlowResult.CHANGED
                    conflict.commitBytes(byteArrayOf(1))
                    changed()
                    return GlowResult.CLEAN
                }
                if (receipt["reason_code"] == "glow_ahead") save(index, now() + 3_600_000L)
                if (receipt["reason_code"] == "glow_incomplete" && !replay) {
                    replay = true
                    save(0)
                    continue
                }
                return GlowResult.RETRY
            }
            if (response.status !in 200..201 || receipt["id"] != dir.name ||
                receipt["sha256"] != data.glowHash().hexDigest() ||
                (!final && (receipt["index"] !is Number || receipt["index"].toString() != index.toString()))
            ) return GlowResult.RETRY
            synchronized(monitor) {
                if (!current()) return GlowResult.CHANGED
                if (final) {
                    GlowCapture.retireSealed(root, dir.name)
                    progress.delete()
                    changed()
                    onTakenIn()
                    return GlowResult.CLEAN
                }
                save(index + 1)
            }
        }
        return GlowResult.CHANGED
    }

    private fun post(client: PlHttpClient, path: String, bytes: ByteArray, current: () -> Boolean, session: String?): HttpResponse {
        val stream = bytes.inputStream()
        val body = object : StreamingBody {
            override val contentLength = bytes.size.toLong()
            override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                if (!current()) throw IOException("pairing changed")
                return stream.read(target, offset, length)
            }
            override fun close() = stream.close()
        }
        val fields = if (session == null) headers else headers + ("X-Solstone-Glow-Session" to session)
        return body.use { client.requestStreaming("POST", "$BASE/$path", fields, it, 65536) }
    }
}
