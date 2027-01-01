// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.rust.GarminGlowInbox
import java.io.File
import java.nio.ByteBuffer
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.*

/** A Garmin watch's own messages, through the shared inbox and the sender. */
class GarminGlowDeliveryTest {
    private val root = createTempDirectory("garmin-delivery").toFile()
    private val now = 1_780_000_000_000L
    private val problems = mutableListOf<String>()
    private val inbox = GarminGlowInbox(root) { at, _ -> problems.add(at) }
    private val queue = GlowDelivery(root, now = { now }, leave = { inbox.leave(now) }).apply { pair("a") }
    @AfterTest fun cleanup() { root.deleteRecursively() }

    private fun clip(n: Int) = checkNotNull(javaClass.getResourceAsStream("/glow/garmin/clip-$n.opus")).use { it.readBytes() }
    private fun id(n: Int) = UUID.fromString("00000000-0000-4000-8000-%012d".format(n))

    /** The watch's own check of a part. */
    private fun tag(part: ByteArray): Int {
        val samples = minOf(part.size, 16)
        return (0 until samples).fold(part.size) { tag, k ->
            (tag * 33 + (part[if (samples == 1) 0 else k * (part.size - 1) / (samples - 1)].toInt() and 255) + k) and 65535
        }
    }

    private fun send(kind: Int, window: Int, item: Int, at: Int, length: Int, bytes: ByteArray, continues: Boolean = false) {
        val parts = if (bytes.isEmpty()) listOf(bytes) else bytes.toList().chunked(8192).map { it.toByteArray() }
        for ((n, part) in parts.withIndex()) {
            val raw = ByteBuffer.allocate(82 + part.size).put("SLG1".toByteArray()).put(1).put(if (continues) 64 else 0).put(kind.toByte()).put(0)
            for (one in listOf(id(1), id(window), id(item))) raw.putLong(one.mostSignificantBits).putLong(one.leastSignificantBits)
            raw.putLong(1_779_999_000_000L).putShort(-420).putShort(n.toShort()).putShort(parts.size.toShort()).putInt(at).putInt(length)
                .putShort(part.size.toShort()).putShort(tag(part).toShort()).put(part)
            assertNotNull(inbox.receive(raw.array(), now))
            assertEquals(n == parts.lastIndex, inbox.standing(raw.array())?.done)
        }
    }

    private fun note(window: Int, item: Int, at: Int) = send(2, window, item, at, 0,
        """{"text":"thinking of Zoe","category":"mind","parts":["mind","thinking"],"word":{"kind":"person","value":"Zoe"}}""".toByteArray())
    private fun end(window: Int, item: Int, duration: Int, vararg items: Int) = send(3, window, item, duration, 0,
        toJson(mapOf("items" to items.map { id(it).toString() }, "duration" to duration)).toByteArray())
    private fun voiceOnly(window: Int, item: Int) {
        send(1, window, item, 0, 4000, clip(0))
        end(window, item + 1, 4000, item)
    }

    private inner class Journal : PlHttpClient {
        var capabilities = listOf("glow", "glow_watch", "glow_opus")
        var version = "2.0.126"
        val sent = mutableListOf<Pair<String, ByteArray>>()
        val sessions = mutableListOf<String?>()
        var reply: (String) -> Pair<Int, String?> = { 201 to null }
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
            fun answer(code: Int, value: Any) = HttpResponse(code, emptyMap(), toJson(value).toByteArray())
            if (path == "/api/system/status") return answer(200, mapOf("capabilities" to capabilities, "version" to mapOf("current" to version)))
            if (method == "GET") return answer(503, emptyMap<String, Any>())
            val fields = parseJson(checkNotNull(body).decodeToString()) as Map<*, *>
            if (path.endsWith("/finish")) sessions.add(headers["X-Solstone-Glow-Session"])
            sent.add(fields["id"] as String to body)
            val (code, reason) = reply(fields["id"] as String)
            return answer(code, mapOf("id" to fields["id"], "sha256" to body.glowHash().hexDigest()) +
                (fields["index"]?.let { mapOf("index" to it) } ?: emptyMap()) + (reason?.let { mapOf("reason_code" to it) } ?: emptyMap()))
        }
        fun ids() = sent.map { it.first }.toSet()
        fun sync(key: String = "a") = queue.sync(this, key) { true }
    }

    @Test fun aWindowReachesTheJournalAsTheSavedRequests() {
        send(1, 2, 10, 0, 4000, clip(0))
        note(2, 11, 5500)
        send(1, 2, 12, 7000, 4000, clip(1))
        send(1, 2, 13, 11_000, 4000, clip(2), continues = true)
        end(2, 14, 15_250, 10, 11, 12, 13)
        val journal = Journal()
        journal.sync()
        assertEquals(listOf<String?>(id(1).toString()), journal.sessions)
        assertEquals(0, queue.pending())
        val names = listOf("part-0", "part-1", "part-2", "part-3", "finish").map { "$it.json" }
        assertEquals(names.size, journal.sent.size)
        System.getenv("SAVE_GLOW_REQUESTS")?.let { out ->
            for ((name, request) in names.zip(journal.sent)) File(out, name).writeBytes(request.second)
        }
        for ((name, request) in names.zip(journal.sent)) {
            val saved = checkNotNull(javaClass.getResourceAsStream("/glow/garmin/$name")) { name }.use { it.readBytes() }
            assertEquals(saved.decodeToString(), request.second.decodeToString(), name)
        }
        // The journal's own tests post these same files, and hold them to the same hash.
        assertEquals("baeb0f44ced23332fbb5aee1a101f08c3fe39ccb2c60dbad60b98a026639443f",
            journal.sent.fold(ByteArray(0)) { all, request -> all + request.second }.glowHash().hexDigest())
        val items = journal.sent.dropLast(1).map { ((parseJson(it.second.decodeToString()) as Map<*, *>)["items"] as List<*>).single() as Map<*, *> }
        assertEquals(listOf("0", "7000", "11000", "null"), items.map { it["at_ms"].toString() })
        assertEquals(listOf(null, null, true, null), items.map { it["continues"] })
        for (n in 0..2) assertContentEquals(clip(n), Base64.getDecoder().decode(items[n]["data"] as String))
    }

    @Test fun whatTheWatchAppSendsBecomesOneGlow() {
        val messages = checkNotNull(javaClass.getResourceAsStream("/glow/garmin/watch-window.txt")).bufferedReader().readLines()
            .map { Base64.getDecoder().decode(it) }
        // The watch app's own tests print these, and hold them to the same hash.
        assertEquals("6065e5865007c1fa6461d3d36a6a4ac20234fb098ad2d654a0ddf93c9838d737",
            messages.fold(ByteArray(0)) { all, one -> all + one }.glowHash().hexDigest())
        for (message in messages) assertNotNull(inbox.receive(message, now))
        for (message in messages) assertEquals(true, inbox.standing(message)?.done)
        fun id(at: Int) = ByteBuffer.wrap(messages[0]).let { UUID(it.getLong(at), it.getLong(at + 8)).toString() }
        val journal = Journal()
        journal.sync()
        assertEquals(setOf(id(24)), journal.ids())
        assertEquals(listOf<String?>(id(8)), journal.sessions)
        assertTrue(queue.conflicts().isEmpty())
        val items = journal.sent.dropLast(1).map { ((parseJson(it.second.decodeToString()) as Map<*, *>)["items"] as List<*>).single() as Map<*, *> }
        assertEquals(listOf("voice", "voice", "notes"), items.map { it["kind"] })
        assertEquals(listOf(null, true), items.take(2).map { it["continues"] })
        for (n in 0..1) {
            val clip = messages.subList(2 * n, 2 * n + 2).fold(ByteArray(0)) { all, one -> all + one.copyOfRange(GarminGlowInbox.HEADER, one.size) }
            assertContentEquals(clip, Base64.getDecoder().decode(items[n]["data"] as String))
        }
        assertTrue("thinking of Zoe" in Base64.getDecoder().decode(items[2]["data"] as String).decodeToString())
        val finish = parseJson(journal.sent.last().second.decodeToString()) as Map<*, *>
        assertEquals("2000", finish["duration_ms"].toString())
        assertEquals("2026-11-25T17:00:00.123-07:00", finish["opened_at"])
    }

    @Test fun aDamagedClipKeepsWhatItCan() {
        val pages = clip(0)
        // Its first second of sound is broken, both times it is sent.
        pages[400]++
        for (attempt in 0..1) runCatching { send(1, 2, 10, 1000, 4000, pages) }
        note(2, 11, 6000)
        end(2, 12, 6000, 10, 11)
        val journal = Journal()
        journal.sync()
        val item = ((parseJson(journal.sent[0].second.decodeToString()) as Map<*, *>)["items"] as List<*>).single() as Map<*, *>
        assertEquals("2000", item["at_ms"].toString())
        assertTrue(Base64.getDecoder().decode(item["data"] as String).size in 12_000 until pages.size)
        // The original stays until the owner deletes it. No journal refused it, so it isn't among those.
        val kept = inbox.aside().single()
        assertEquals(id(10).toString(), kept.name)
        assertContentEquals(pages, (0..2).fold(ByteArray(0)) { all, n -> all + kept.resolve("$n").readBytes() })
        assertTrue(queue.conflicts().isEmpty())
        assertEquals(0, queue.pending())
        assertTrue(inbox.discard(id(99).toString()))
        assertEquals(1, inbox.aside().size)
        assertTrue(inbox.discard(kept.name))
        assertTrue(inbox.aside().isEmpty())
    }

    @Test fun aGlowStuckOnItsWayIsTriedAgain() {
        val journal = Journal()
        root.resolve("cache/refreshed").writeText("$now")
        assertEquals(GlowResult.CLEAN, journal.sync())
        // Something else is among the lists of what has left.
        val wrong = root.resolve("garmin/received/${id(9)}").apply { mkdirs() }
        note(2, 10, 100)
        end(2, 11, 200, 10)
        assertEquals(GlowResult.RETRY, journal.sync())
        assertEquals(setOf("leave"), problems.toSet())
        assertTrue(journal.sent.isEmpty())
        assertTrue(wrong.delete())
        assertEquals(GlowResult.CLEAN, journal.sync())
        assertEquals(setOf(id(2).toString()), journal.ids())
    }

    @Test fun whatIsNotAGlowMessageGetsNoAnswer() {
        val hello = ByteBuffer.allocate(82).put("SLG1".toByteArray()).put(1).put(4).put(4).array()
        assertEquals(GarminGlowInbox.Kind.HELLO, inbox.receive(hello, now)?.kind)
        assertTrue(GarminGlowInbox.isGlow(hello))
        assertFalse(GarminGlowInbox.isGlow(hello.copyOf(81)))
        assertFalse(GarminGlowInbox.isGlow(hello.copyOf().also { it[2] = 'V'.code.toByte() }))
        assertNull(inbox.receive(hello.copyOf().also { it[4] = 2 }, now))
        assertTrue(problems.isEmpty())
    }

    @Test fun nothingIsAnsweredWhileTheSharedCodeCannotRun() {
        note(2, 10, 100)
        val hello = ByteBuffer.allocate(82).put("SLG1".toByteArray()).put(1).put(4).put(4).array()
        for (failure in listOf(UnsatisfiedLinkError(), IllegalStateException())) {
            problems.clear()
            val broken = GarminGlowInbox(root, { throw failure }) { at, _ -> problems.add(at) }
            assertNull(broken.receive(hello, now))
            assertNull(broken.standing(hello))
            assertFalse(broken.leave(now))
            assertEquals(listOf("call", "call", "call"), problems)
        }
    }

    @Test fun voiceWaitsForAJournalThatCanTakeIt() {
        voiceOnly(2, 10)
        note(3, 20, 100)
        end(3, 21, 200, 20)
        val typed = GlowCapture.open(root, OffsetDateTime.parse("2026-04-03T12:00:00.000-07:00")).apply { typing(0); edit("x", 1); finish(1); seal() }
        val journal = Journal().apply { capabilities = listOf("glow", "glow_watch") }
        assertEquals(3, queue.pending())
        journal.sync()
        assertEquals(setOf(id(3).toString(), typed.id), journal.ids())
        assertEquals(0, queue.pending())
        assertTrue(queue.heldForJournal())
        // It goes to whichever journal is paired by then.
        queue.pair("b")
        journal.capabilities = listOf("glow", "glow_watch", "glow_opus")
        journal.sync("b")
        assertTrue(id(2).toString() in journal.ids())
        assertFalse(queue.heldForJournal())
        assertEquals(0, root.resolve("sealed").list()!!.size)
    }

    @Test fun aClipTheJournalCannotReadIsTriedAgainByALaterOne() {
        voiceOnly(2, 10)
        voiceOnly(3, 20)
        val bad = id(2).toString()
        val journal = Journal()
        for (passing in listOf(413 to null, 503 to "glow_unavailable", 400 to "something_else")) {
            journal.reply = { if (it == bad) passing else 201 to null }
            assertEquals(GlowResult.RETRY, journal.sync())
            assertTrue(queue.conflicts().isEmpty())
            assertFalse(queue.holdsUnread())
        }
        assertEquals(1, queue.pending())
        journal.reply = { 400 to "glow_invalid" }
        assertEquals(setOf(bad), run { journal.sync(); queue.conflicts() })
        assertEquals(0, queue.pending())
        assertTrue(queue.holdsUnread())
        assertFalse(queue.hasRefusedConflicts())
        voiceOnly(4, 30)
        journal.reply = { if (it == bad) 400 to "glow_invalid" else 201 to null }
        journal.sent.clear()
        journal.sync()
        assertEquals(setOf(id(4).toString()), journal.ids())
        journal.version = "2.0.127"
        journal.reply = { 201 to null }
        journal.sent.clear()
        journal.sync()
        assertEquals(setOf(bad), journal.ids())
        assertTrue(queue.conflicts().isEmpty())
        assertFalse(queue.holdsUnread())
        assertEquals(0, root.resolve("sealed").list()!!.size)
    }

    @Test fun otherGlowsMeetA400AsTheyAlwaysHave() {
        note(3, 20, 100)
        end(3, 21, 200, 20)
        val journal = Journal().apply { reply = { 400 to "glow_invalid" } }
        assertEquals(GlowResult.RETRY, journal.sync())
        assertTrue(queue.conflicts().isEmpty())
        assertEquals(1, queue.pending())
    }
}
