// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.observer

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.test.*

private const val HOUR = 3_600_000L
private const val DAY = 24 * HOUR

class GarminGlowTest {
    // Thousands of synced writes: in memory where the machine has a folder for that.
    private val base = createTempDirectory(File("/dev/shm").takeIf(File::canWrite)?.toPath(), "garmin-glow").toFile()
    private var root = base.resolve("0")
    private var now = 1_780_000_000_000L
    private val session = UUID.randomUUID()
    private var checks = 0

    /** Stands in for the shared check: "known,ms,skipped|sound", or its other answers as N, L and U. */
    private var prepare: (ByteArray) -> ByteArray = { clip ->
        checks++
        val head = if (clip.contentEquals(GarminGlow.PROBE)) "3,60,0" else clip.decodeToString().substringBefore('|')
        when (head) {
            "N" -> byteArrayOf(1)
            "L" -> byteArrayOf(2)
            "U", "" -> byteArrayOf(3)
            else -> {
                val (known, ms, skipped) = head.split(',').map(String::toLong)
                ByteBuffer.allocate(18 + clip.size).put(0).put(known.toByte())
                    .putLong(ms * 48).putLong(skipped * 48).put(clip).array()
            }
        }
    }

    @AfterTest fun clean() {
        GarminGlow.step = {}
        GarminGlow.report = { _, _ -> }
        base.deleteRecursively()
    }

    private class Sent(
        val kind: Int, val at: Long, val length: Long, val parts: List<ByteArray>,
        val continues: Boolean = false, val id: UUID = UUID.randomUUID(),
    )

    /** The watch's side: it sends what the phone hasn't called safe, and keeps nothing else. */
    private inner class Window(val id: UUID = UUID.randomUUID()) {
        val items = mutableListOf<Sent>()
        val safe = mutableSetOf<UUID>()

        fun raw(item: Sent, part: Int, flags: Int = 0): ByteArray {
            val payload = item.parts[part]
            val out = ByteBuffer.allocate(82 + payload.size).put("SLG1".toByteArray()).put(1)
                .put((flags or if (item.continues) 64 else 0).toByte()).put(item.kind.toByte()).put(0)
            for (one in listOf(session, id, item.id)) out.putLong(one.mostSignificantBits).putLong(one.leastSignificantBits)
            return out.putLong(1_779_999_000_000L).putShort(-420).putShort(part.toShort()).putShort(item.parts.size.toShort())
                .putInt(item.at.toInt()).putInt(item.length.toInt())
                .putShort(payload.size.toShort()).putShort(GarminGlowMessage.tag(payload).toShort()).put(payload).array()
        }

        fun send(item: Sent, part: Int, change: (ByteArray) -> Unit = {}): List<Any> {
            val message = checkNotNull(GarminGlowMessage.parse(raw(item, part).also(change)))
            GarminGlow.receive(root, message, now, prepare)
            val standing = GarminGlow.standing(root, message)
            if (standing[2] == 1) safe.add(item.id)
            return standing
        }

        /** Sends every item that isn't safe, part by part as the phone asks, for a while. */
        fun push(only: List<Sent> = items) {
            for (item in only) {
                var part = 0
                for (attempt in 0 until item.parts.size * 2 + 2) {
                    if (item.id in safe) break
                    part = (send(item, part)[1] as Int).coerceAtMost(item.parts.lastIndex)
                }
            }
        }

        fun voice(at: Long, length: Long, name: String, known: Int = 3, sound: Long = length, skipped: Long = 0, continues: Boolean = false, pieces: Int = 2): Sent {
            val bytes = "$known,$sound,$skipped|$name".toByteArray()
            return add(Sent(1, at, length, bytes.toList().chunked((bytes.size + pieces - 1) / pieces).map { it.toByteArray() }, continues))
        }

        fun note(at: Long, text: String) = add(Sent(2, at, 0, listOf(
            """{"text":"$text","category":"mind","parts":["mind","thinking"],"word":{"kind":"person","value":"Zoe"}}""".toByteArray())))

        fun end(duration: Long) = add(Sent(3, duration, 0, listOf(
            toJson(mapOf("items" to items.map { it.id.toString() }, "duration" to duration)).toByteArray())))

        fun add(item: Sent) = item.also(items::add)
    }

    private class Made(dir: File) {
        val id: String = dir.name
        val finish = dir.resolve("parts/finish").json()
        val session = dir.resolve("parts/session").readText()
        val opus = dir.resolve("parts/opus").exists()
        val duration = finish["duration_ms"].toString().toLong()
        private val items = (0 until finish["parts"].toString().toInt()).map {
            val part = dir.resolve("parts/$it").json()
            check(part["id"] == id && part["index"].toString() == "$it")
            (part["items"] as List<*>).single() as Map<*, *>
        }
        val clips = items.filter { it["kind"] == "voice" }
        val voices = clips.map { Base64.getDecoder().decode(it["data"] as String).decodeToString().substringAfter('|') }
        val starts = clips.map { it["at_ms"].toString().toLong() }
        val continues = clips.map { it["continues"] == true }
        val notes = items.filter { it["kind"] == "notes" }.flatMap {
            Base64.getDecoder().decode(it["data"] as String).decodeToString().trimEnd('\n').lines()
        }.map { parseJson(it) as Map<*, *> }
        val words = voices + notes.map { it["text"] as String }
    }

    private fun made() = root.resolve("sealed").listFiles().orEmpty().map(::Made).sortedBy { it.words.first() }
    private fun aside() = GarminGlow.aside(root).listFiles().orEmpty().map { it.name }.toSet()
    private fun windows() = root.resolve("garmin/windows").listFiles().orEmpty().toList()

    @Test fun partsInAnyOrderAreSafeOnlyWhenWhole() {
        val watch = Window()
        val clip = watch.voice(0, 9000, "one", pieces = 4)
        val end = watch.end(9000)
        assertEquals(listOf(clip.id.toString(), 0, 0), watch.send(clip, 3))
        assertEquals(listOf(clip.id.toString(), 0, 0), watch.send(clip, 2))
        assertEquals(listOf(clip.id.toString(), 0, 0), watch.send(clip, 2))
        // A damaged part changes nothing, and the same one is wanted next.
        assertEquals(listOf(clip.id.toString(), 0, 0), watch.send(clip, 0) { it[it.lastIndex]++ })
        assertEquals(listOf(clip.id.toString(), 1, 0), watch.send(clip, 0))
        assertEquals(0, checks)
        assertEquals(listOf(clip.id.toString(), 4, 1), watch.send(clip, 1))
        assertTrue(made().isEmpty())
        watch.push(listOf(end))
        val glow = made().single()
        assertEquals(watch.id.toString(), glow.id)
        assertEquals(session.toString(), glow.session)
        assertEquals(listOf("one"), glow.voices)
        assertEquals(mapOf<Any?, Any?>("v" to "1", "source" to "glow", "id" to glow.id, "owner" to "true",
            "opened_at" to "2026-05-28T13:10:00.000-07:00", "duration_ms" to "9000", "parts" to "1", "device" to "watch"),
            (glow.finish - "parts_sha256").mapValues { "${it.value}" })
        assertTrue(glow.opus && windows().isEmpty())
        assertEquals(1, checks)
    }

    @Test fun onlyItsOwnMessagesAreRead() {
        val watch = Window()
        val good = watch.raw(watch.voice(0, 5000, "one"), 0, flags = 20)
        val message = checkNotNull(GarminGlowMessage.parse(good))
        assertTrue(message.replyWanted && message.background && message.whole)
        fun changed(at: Int, to: Int) = GarminGlowMessage.parse(good.copyOf().also { it[at] = to.toByte() })
        for ((at, to) in listOf(0 to 0, 4 to 2, 6 to 0, 6 to 6, 14 to 0x10, 30 to 0x10, 46 to 0x10, 56 to 0x7f, 64 to 0x7f, 67 to 9)) {
            assertNull(changed(at, to), "$at")
        }
        assertNull(GarminGlowMessage.parse(good.copyOf(81)))
        assertFalse(checkNotNull(GarminGlowMessage.parse(good.copyOf(good.size - 1))).whole)
        val hello = ByteArray(82).also { "SLG1".toByteArray().copyInto(it); it[4] = 1; it[5] = 4; it[6] = 5; it[67] = 3 }
        assertEquals(3, checkNotNull(GarminGlowMessage.parse(hello)).part)
        assertEquals(GarminGlow.Took.NOTHING, GarminGlow.receive(root, checkNotNull(GarminGlowMessage.parse(hello)), now, prepare))
        assertFalse(root.exists())
    }

    private class Killed : Error()

    /** Runs [story] once for every change on disk, stopped at that one, then lets it go on. */
    private fun stoppedEverywhere(failure: () -> Throwable, story: (Window) -> Unit, check: (Window, Int) -> Unit) {
        var at = 1
        while (true) {
            root = base.resolve(UUID.randomUUID().toString())
            now = 1_780_000_000_000L
            val watch = Window()
            var steps = 0
            var stopped = false
            GarminGlow.step = {
                if (++steps == at) {
                    stopped = true
                    throw failure()
                }
            }
            for (attempt in 0..1) {
                try { story(watch) } catch (_: Killed) {} catch (_: IOException) {}
                // Whatever the watch was told is safe is on the phone, or in a glow.
                val kept = windows().flatMap { it.list().orEmpty().toList() } +
                    root.resolve("garmin/received").listFiles().orEmpty().filter { it.extension != "tmp" }.map(File::readText)
                // The list of what came is dropped after a month, and the glow is still there.
                val glow = now > 1_780_000_000_000L + 30 * DAY && root.resolve("sealed/${watch.id}/parts/finish").isFile
                for (id in watch.safe) assertTrue(glow || kept.any { "$id" in it }, "$at $attempt")
            }
            GarminGlow.step = {}
            story(watch)
            check(watch, at)
            if (!stopped) break
            at++
        }
        assertTrue(at > 20, "$at")
    }

    private fun once(words: List<String>, at: Int) {
        assertEquals(words, made().flatMap { it.words }.sorted(), "$at")
        assertTrue(windows().isEmpty(), "$at")
        assertFalse(root.resolve("garmin/leaving").exists() || root.resolve("garmin/packing").exists())
        assertTrue(root.walk().none { it.extension == "tmp" }, "$at")
    }

    @Test fun nothingIsLostOrDoubledWhereverItStops() {
        for (failure in listOf({ Killed() }, { IOException("No space left on device") })) {
            stoppedEverywhere(failure, { watch ->
                if (watch.items.isEmpty()) {
                    watch.voice(0, 9000, "a", known = 7, pieces = 1)
                    watch.note(9500, "b")
                    watch.end(10_000)
                }
                watch.push()
                GarminGlow.leave(root, now)
            }) { watch, at ->
                once(listOf("a", "b"), at)
                assertEquals(watch.id.toString(), made().single().id)
            }
            // Without the end record, a day later, and then the rest of it.
            stoppedEverywhere(failure, { watch ->
                if (watch.items.isEmpty()) {
                    watch.voice(0, 9000, "a")
                    watch.note(9500, "b")
                    watch.end(10_000)
                }
                watch.push(watch.items.take(1))
                now = maxOf(now, 1_780_000_000_000L + 25 * HOUR)
                GarminGlow.leave(root, now)
                watch.push()
                GarminGlow.leave(root, now)
            }) { _, at ->
                once(listOf("a", "b"), at)
                assertEquals(made().size, made().map { it.id }.toSet().size)
            }
        }
    }

    @Test fun bothCopiesAndASecondGlowAreSafeWhereverItStops() {
        for (failure in listOf({ Killed() }, { IOException("No space left on device") })) {
            // Two damaged copies that differ, and the first has more sound.
            stoppedEverywhere(failure, { watch ->
                if (watch.items.isEmpty()) {
                    watch.voice(0, 9000, "a", known = 4, pieces = 1)
                    watch.end(10_000)
                }
                val clip = watch.items[0]
                val worse = Sent(1, 0, 9000, listOf("4,2000,0|b".toByteArray()), id = clip.id)
                if (clip.id !in watch.safe) watch.send(clip, 0)
                if (clip.id !in watch.safe) watch.send(worse, 0)
                watch.push()
                GarminGlow.leave(root, now)
            }) { watch, at ->
                assertEquals(1, made().size, "$at")
                assertTrue(windows().isEmpty(), "$at")
                val kept = GarminGlow.aside(root).resolve("${watch.items[0].id}")
                // Stopped before the first was moved, it is the second that is asked for twice, and both are the same.
                assertTrue(kept.resolve("0").exists(), "$at")
                if (kept.resolve("first-0").exists()) assertEquals("a", made().single().voices.single(), "$at")
            }
            // The same window again a month later, with another item in it, while its first glow still waits here.
            val again = mutableMapOf<UUID, Window>()
            stoppedEverywhere(failure, { watch ->
                if (watch.items.isEmpty()) {
                    watch.note(9500, "a")
                    watch.end(10_000)
                }
                watch.push()
                GarminGlow.leave(root, now)
                now = 1_780_000_000_000L + 40 * DAY
                GarminGlow.leave(root, now)
                again.getOrPut(watch.id) { Window(watch.id).apply { note(9600, "b"); end(10_000) } }.push()
                GarminGlow.leave(root, now)
            }) { watch, at ->
                assertEquals(listOf("a"), made().single().words, "$at")
                assertEquals(watch.id.toString(), made().single().id)
                assertEquals(again.getValue(watch.id).items.map { it.id }.toSet(), again.getValue(watch.id).safe, "$at")
                val second = GarminGlow.aside(root).resolve("${watch.id}").walk().filter { it.name == "0" }
                    .map { ((it.json()["items"] as List<*>).single() as Map<*, *>)["data"] as String }.toList()
                assertTrue("\"text\":\"b\"" in Base64.getDecoder().decode(second.single()).decodeToString(), "$at")
                assertTrue(windows().isEmpty(), "$at")
            }
        }
    }

    @Test fun oneDamagedFileHoldsNothingUp() {
        val watch = Window()
        watch.note(9500, "a")
        watch.end(10_000)
        root.resolve("garmin/received").mkdirs()
        root.resolve("garmin/received/${UUID.randomUUID()}").writeText("{")
        root.resolve("garmin/received/${watch.id}").writeText("[]")
        // A glow with this id that lost its end.
        root.resolve("sealed/${watch.id}/parts").mkdirs()
        val other = Window()
        other.note(9500, "b")
        other.end(10_000)
        watch.push()
        other.push()
        assertEquals(watch.items.map { it.id }.toSet(), watch.safe)
        assertEquals(setOf("${watch.id}"), aside())
        assertTrue(root.resolve("sealed/${other.id}/parts/finish").isFile)
        assertFalse(root.resolve("garmin/leaving").exists())
        assertEquals(setOf("${watch.id}", "${other.id}"), root.resolve("garmin/received").list()!!.toSet())
    }

    @Test fun aLateReplyIsGivenAgainWithoutASecondGlow() {
        val watch = Window()
        watch.voice(0, 9000, "a")
        watch.note(9500, "b")
        watch.end(10_000)
        repeat(2) { watch.push() }
        assertEquals(1, made().size)
        root.resolve("sealed").deleteRecursively()
        now += 20 * 24 * HOUR
        GarminGlow.leave(root, now)
        for (item in watch.items) assertEquals(listOf(item.id.toString(), item.parts.size, 1), watch.send(item, 0))
        assertTrue(made().isEmpty() && windows().isEmpty())
        now += 31 * 24 * HOUR
        GarminGlow.leave(root, now)
        assertTrue(root.resolve("garmin/received").list()!!.isEmpty())
    }

    @Test fun aWindowThatNeverGetsItsEndLeavesAfterADay() {
        // A new install: the old one already took the first clip.
        val watch = Window()
        val gone = watch.voice(0, 9000, "a")
        watch.voice(9000, 9000, "b", continues = true)
        watch.note(18_500, "c")
        watch.end(19_000)
        watch.push(watch.items - gone)
        now += 23 * HOUR
        assertFalse(GarminGlow.leave(root, now))
        now += 2 * HOUR
        assertTrue(GarminGlow.leave(root, now))
        assertFalse(GarminGlow.leave(root, now))
        val glow = made().single()
        assertEquals(listOf("b", "c"), glow.words)
        assertNotEquals(watch.id.toString(), glow.id)
        assertEquals(listOf(false), glow.continues)
        // A clock that was years ahead and is put right doesn't hold it.
        val other = Window()
        now += 400 * 24 * HOUR
        other.note(0, "d")
        other.push()
        now -= 400 * 24 * HOUR
        assertTrue(GarminGlow.leave(root, now))
    }

    @Test fun lateGroupsAreGlowsOfTheirOwn() {
        val watch = Window()
        val first = watch.voice(0, 9000, "a")
        watch.push()
        // Six minutes of nothing in between is still one glow.
        now += HOUR / 10
        GarminGlow.leave(root, now)
        val second = watch.note(200_000, "b")
        watch.push()
        now += 25 * HOUR
        GarminGlow.leave(root, now)
        val third = watch.note(210_000, "c")
        watch.push()
        now += 25 * HOUR
        GarminGlow.leave(root, now)
        assertEquals(listOf(listOf("a", "b"), listOf("c")), made().map { it.words })
        assertEquals(2, made().map { it.id }.toSet().size)
        assertEquals(setOf(session.toString()), made().map { it.session }.toSet())
        // The end record comes after everything it lists has left.
        val end = watch.end(220_000)
        watch.push()
        assertTrue(watch.safe.containsAll(listOf(first, second, third, end).map { it.id }))
        assertEquals(2, made().size)
        assertTrue(windows().isEmpty())
    }

    @Test fun shortVoiceWaitsForTheRest() {
        val watch = Window()
        watch.voice(0, 2000, "a")
        watch.push()
        now += 48 * HOUR
        assertFalse(GarminGlow.leave(root, now))
        watch.voice(2000, 9000, "b", continues = true)
        watch.end(11_000)
        watch.push()
        assertEquals(listOf(listOf("a", "b")), made().map { it.words })
        // Alone with its end record, it is an accident.
        val slip = Window()
        slip.voice(0, 2000, "c")
        slip.end(2900)
        slip.push()
        assertEquals(slip.items.map { it.id }.toSet(), slip.safe)
        val nothing = Window()
        nothing.end(9000)
        nothing.push()
        assertEquals(1, made().size)
        assertTrue(windows().isEmpty() && aside().isEmpty())
    }

    @Test fun whatTheJournalWouldRefuseIsSetAside() {
        val watch = Window()
        for (n in 0..256) watch.note(1000L + n, "note $n")
        watch.push()
        val extra = watch.items.last()
        fun other(at: Long, vararg parts: String) = watch.add(Sent(2, at, 0, parts.map(String::toByteArray)))
        val bad = listOf(
            extra, other(1, ""), other(2, "{"), other(3, """{"text":" x","category":"mind","parts":["mind"]}"""),
            other(4, """{"text":"x","category":"body","parts":["mind"]}"""),
            other(5, """{"text":"${"x".repeat(4096)}","category":"mind","parts":["mind"]}"""),
            watch.add(Sent(1, 6, 100, listOf("L|".toByteArray()))),
            watch.add(Sent(1, 7, 100, listOf("U|".toByteArray()))),
            watch.add(Sent(1, 8, 100, List(65) { "3,1,0|".toByteArray() })),
            watch.add(Sent(1, 9, 100, listOf(ByteArray(16_385) { 'N'.code.toByte() }))),
            watch.add(Sent(1, 10, 100, List(25) { ByteArray(16_384) { 'N'.code.toByte() } })),
            watch.add(Sent(1, 11, 100, listOf("N|".toByteArray(), ByteArray(0)))),
        )
        val quiet = watch.add(Sent(1, 12, 100, listOf("N|".toByteArray())))
        watch.end(60_000)
        watch.push()
        assertEquals(bad.map { it.id.toString() }.toSet(), aside())
        assertTrue(quiet.id in watch.safe)
        assertContentEquals(ByteArray(16_385) { 'N'.code.toByte() }, GarminGlow.aside(root).resolve("${bad[9].id}/0").readBytes())
        val glow = made().single()
        assertEquals((0..255).map { "note $it" }, glow.words)
        assertEquals(mapOf("kind" to "person", "value" to "Zoe"), glow.notes[0]["word"])
        assertFalse(glow.opus)
        assertEquals(60_000, glow.duration)
    }

    @Test fun aDamagedClipIsAskedForOnceMore() {
        val watch = Window()
        val clip = watch.voice(0, 9000, "bad", known = 5)
        watch.send(clip, 0)
        assertEquals(listOf(clip.id.toString(), 0, 0), watch.send(clip, 1))
        assertTrue(clip.id !in watch.safe && aside().isEmpty())
        // This time it comes through whole.
        val good = "3,9000,0|good".toByteArray()
        val better = Sent(1, 0, 9000, listOf(good.copyOf(6), good.copyOfRange(6, good.size)), id = clip.id)
        watch.send(better, 0)
        assertEquals(listOf(clip.id.toString(), 2, 1), watch.send(better, 1))
        assertTrue(aside().isEmpty())
        // The same damage twice is how it is: keep what can be kept, and the original beside it.
        val worse = watch.voice(9000, 9000, "part", known = 5)
        watch.push()
        watch.end(18_000)
        watch.push()
        assertEquals(setOf(worse.id.toString()), aside())
        assertEquals(listOf("good", "part"), made().single().voices)
        assertEquals(1 + 1 + 2, checks)
    }

    @Test fun theBetterOfTwoDamagedCopiesIsKept() {
        fun twice(first: String, second: String, empty: Boolean = false): Pair<Sent, Made> {
            root = base.resolve(UUID.randomUUID().toString())
            val watch = Window()
            val id = UUID.randomUUID()
            val copies = listOf(first, second).map { copy ->
                val parts = copy.toByteArray().toList().chunked(5).map { it.toByteArray() }
                Sent(1, 0, 9000, List(12) { parts.getOrElse(it) { byteArrayOf(9) } }, id = id)
            }
            watch.items.add(copies[0])
            for (part in 0 until 12) watch.send(copies[0], part)
            assertFalse(id in watch.safe)
            for (part in 0 until 12) watch.send(if (empty && part == 0) Sent(1, 0, 9000, copies[1].parts.mapIndexed { n, it -> if (n == 0) byteArrayOf() else it }, id = id) else copies[1], part)
            assertTrue(id in watch.safe)
            watch.note(100, "and")
            watch.end(9000)
            watch.push()
            return copies[0] to made().single()
        }
        for ((first, second) in listOf("6,7000,0|good" to "6,2000,0|bad", "6,7000,0|good" to "U|bad", "6,7000,0|good" to "N|bad", "6,7000,0|good" to "L|bad")) {
            val (sent, glow) = twice(first, second)
            assertTrue(glow.voices.single().startsWith("good"), second)
            // Both are there for the owner, whole.
            val kept = GarminGlow.aside(root).resolve("${sent.id}").listFiles().orEmpty().map { it.name }
            assertEquals(24, kept.size)
            assertEquals(12, kept.count { it.startsWith("first-") })
        }
        val (_, hole) = twice("6,7000,0|good", "3,9000,0|bad", empty = true)
        assertTrue(hole.voices.single().startsWith("good"))
        val (_, better) = twice("6,2000,0|bad", "6,7000,0|good")
        assertTrue(better.voices.single().startsWith("good"))
        val (_, clean) = twice("6,7000,0|bad", "3,9000,0|good")
        assertTrue(clean.voices.single().startsWith("good"))
        assertTrue(aside().isEmpty())
    }

    @Test fun aGlowSentAgainWhileTheFirstStillWaitsHoldsNothingUp() {
        val watch = Window()
        watch.voice(0, 9000, "one")
        watch.end(9000)
        watch.push()
        assertEquals(1, made().size)
        // The watch never heard. By now the phone has forgotten the items.
        now += 40 * 24 * HOUR
        GarminGlow.recover(root, now)
        assertTrue(root.resolve("garmin/received").list()!!.isEmpty())
        watch.safe.clear()
        watch.push()
        assertEquals(listOf(listOf("one")), made().map { it.words })
        val next = Window()
        next.note(0, "two")
        next.end(100)
        next.push()
        assertEquals(listOf(listOf("one"), listOf("two")), made().map { it.words })
        assertTrue(windows().isEmpty())
        assertTrue(aside().isEmpty())
        // The same window with something else in it is kept too, apart.
        now += 40 * 24 * HOUR
        GarminGlow.recover(root, now)
        watch.items.clear()
        watch.voice(0, 9000, "changed")
        watch.end(9000)
        watch.push()
        assertEquals(2, made().size)
        assertEquals(setOf(watch.id.toString()), aside())
        assertFalse(root.resolve("garmin/leaving").exists())
    }

    @Test fun oneBrokenWindowHoldsNothingUp() {
        val reports = mutableListOf<String>()
        GarminGlow.report = { action, _ -> reports.add(action) }
        val broken = Window()
        broken.note(0, "lost for now")
        broken.push()
        val file = windows().single().listFiles()!!.single { it.extension == "item" }
        val fine = file.readBytes()
        file.writeText("{")
        repeat(3) { n ->
            val next = Window()
            next.note(0, "n$n")
            next.end(100)
            next.push()
        }
        assertEquals(listOf("n0", "n1", "n2"), made().map { it.words.single() })
        assertTrue("window" in reports)
        file.writeBytes(fine)
        broken.end(100)
        broken.push()
        assertEquals(4, made().size)
    }

    @Test fun aNoteThatNoFileCanHoldIsSetAside() {
        val watch = Window()
        watch.note(0, "half \\ud83d a pair")
        watch.note(100, "fine")
        watch.end(200)
        watch.push()
        assertEquals(watch.items.map { it.id }.toSet(), watch.safe)
        assertEquals(listOf("fine"), made().single().words)
        assertEquals(setOf(watch.items[0].id.toString()), aside())
    }

    @Test fun recoveryStartsASyncToo() {
        val watch = Window()
        watch.note(0, "one")
        val end = watch.end(100)
        watch.push(watch.items.take(1))
        var left = 0
        GarminGlow.step = { if (root.resolve("garmin/leaving").exists() && left++ == 1) throw IOException("stopped") }
        watch.push(listOf(end))
        GarminGlow.step = {}
        assertTrue(made().isEmpty())
        assertTrue(GarminGlow.leave(root, now))
        assertEquals(1, made().size)
        assertFalse(GarminGlow.leave(root, now))
    }

    @Test fun aCheckThatCannotRunLeavesTheClipAlone() {
        val watch = Window()
        val clip = watch.voice(0, 9000, "a")
        watch.end(9000)
        val real = prepare
        for (broken in listOf<(ByteArray) -> ByteArray>({ throw UnsatisfiedLinkError() }, { error("failed") }, { ByteArray(0) }, { byteArrayOf(0, 3) }, { byteArrayOf(9) },
            // It answers for what isn't a clip, and for no clip. Or it says sound and gives back something else.
            { if (it.decodeToString().contains('|') || it.contentEquals(GarminGlow.PROBE)) error("failed") else byteArrayOf(3) },
            { if (it.contentEquals(GarminGlow.PROBE)) real(it).copyOf(30) else error("failed") })) {
            prepare = broken
            watch.push()
            // The last part is wanted again, which is no progress to the watch.
            assertEquals(listOf(clip.id.toString(), 1, 0), watch.send(clip, 1))
            assertTrue(clip.id !in watch.safe && aside().isEmpty())
        }
        prepare = real
        assertEquals(listOf(clip.id.toString(), 2, 1), watch.send(clip, 1))
        assertEquals(listOf("a"), made().single().voices)
    }

    @Test fun oneClipTheCheckFailsOnHoldsNothingUp() {
        val watch = Window()
        val real = prepare
        prepare = { if (it.decodeToString().endsWith("|bad")) error("failed") else real(it) }
        val said = mutableListOf<String>()
        GarminGlow.report = { action, _ -> said.add(action) }
        val bad = watch.voice(0, 9000, "bad")
        watch.voice(9000, 9000, "good")
        watch.end(18_000)
        watch.push()
        assertEquals(setOf("clip"), said.toSet())
        assertEquals(watch.items.map { it.id }.toSet(), watch.safe)
        assertEquals(listOf("good"), made().single().voices)
        val kept = GarminGlow.aside(root).resolve("${bad.id}")
        assertEquals(setOf("0", "1"), kept.list()!!.toSet())
        assertContentEquals(bad.parts[1], kept.resolve("1").readBytes())
    }

    @Test fun continuesOnlyWhereNothingIsMissing() {
        fun glow(build: Window.() -> Unit): Made {
            root = base.resolve(UUID.randomUUID().toString())
            val watch = Window()
            watch.build()
            watch.end(1000)
            watch.push()
            return made().single()
        }
        // A slow mic: less sound than time. A fast one: the next starts where the sound ends.
        glow {
            voice(0, 9000, "a", sound = 8000)
            voice(9000, 9000, "b", continues = true, sound = 9100)
            voice(18_000, 9000, "c", continues = true)
            voice(28_000, 9000, "d")
        }.run {
            assertEquals(listOf(false, true, true, false), continues)
            assertEquals(listOf(0L, 9000L, 18_100L, 28_000L), starts)
            assertEquals(37_000, duration)
        }
        // Cut short at the end, a missing start, a clip that isn't there, and one with an unreadable slot.
        glow { voice(0, 9000, "a", known = 1, sound = 5000); voice(9000, 9000, "b", continues = true) }
            .run { assertEquals(listOf(false, false), continues) }
        glow { voice(0, 9000, "a"); voice(9000, 9000, "b", known = 6, sound = 4000, skipped = 5000, continues = true) }
            .run { assertEquals(listOf(false, false) to listOf(0L, 14_000L), continues to starts) }
        glow { voice(0, 9000, "a"); add(Sent(1, 9000, 9000, listOf("U|".toByteArray()), true)); voice(18_000, 9000, "c", continues = true) }
            .run { assertEquals(listOf(false, false) to listOf(0L, 18_000L), continues to starts) }
        glow { add(Sent(1, 0, 9000, listOf("3,9000,0|a".toByteArray(), ByteArray(0)))); voice(9000, 9000, "b", continues = true) }
            .run { assertEquals(listOf(false, false), continues) }
        // What was skipped can't put a clip past the next one.
        glow { voice(0, 9000, "a", known = 6, sound = 1000, skipped = 50_000); voice(9000, 9000, "b") }
            .run { assertEquals(listOf("a", "b") to listOf(9000L, 10_000L), voices to starts) }
        glow { voice(290_000, 10_020, "a"); note(300_500, "b") }
            .run { assertEquals(listOf("a", "b") to 300_500L, words to duration) }
    }

    @Test fun aPartArrivingWhileTheInboxEmptiesIsKept() {
        val windows = List(12) { n -> Window().apply { voice(0, 9000, "a$n", pieces = 4); note(9500, "b$n"); end(10_000) } }
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val sync = thread { while (running.get()) GarminGlow.leave(root, now + 48 * HOUR) }
        try { windows.map { thread { it.push() } }.forEach(Thread::join) } finally { running.set(false); sync.join() }
        GarminGlow.leave(root, now + 48 * HOUR)
        assertEquals(windows.indices.flatMap { listOf("a$it", "b$it") }.sorted(), made().flatMap { it.words }.sorted())
    }

    @Test fun whatNeverBecameWholeGoesAfterAMonth() {
        val watch = Window()
        watch.send(watch.voice(0, 9000, "a"), 0)
        now = System.currentTimeMillis()
        GarminGlow.leave(root, now + 29 * 24 * HOUR)
        assertEquals(1, windows().size)
        GarminGlow.leave(root, now + 31 * 24 * HOUR)
        assertTrue(windows().isEmpty())
    }
}
