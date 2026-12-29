// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.observer

import java.io.ByteArrayOutputStream
import java.io.File
import java.time.OffsetDateTime
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class WatchGlowTest {
    private val base = createTempDirectory("watch-glow").toFile()
    private val watch = base.resolve("watch")
    private val phone = base.resolve("phone").apply { mkdirs() }
    private fun open() = GlowCapture.watch(watch, OffsetDateTime.parse("2026-01-02T11:00:00.000-07:00"))
    private val note = WatchNote("thinking of Zoe", listOf("mind", "thinking"), "person", "Zoe")
    @AfterTest fun clean() { base.deleteRecursively() }

    private fun transfer(file: File): ByteArray {
        val bytes = ByteArrayOutputStream()
        val ack = WatchGlow.write(file, bytes)
        val body = bytes.toByteArray()
        fun receive() = WatchGlow.receive(phone, body.inputStream(), file.extension == "json") { true }
        body[body.lastIndex]++
        assertFails { receive() }
        body[body.lastIndex]--
        assertContentEquals(ack, receive())
        return ack
    }

    @Test fun crashAfterTapWithoutSamplesSurvivesLostReceipt() {
        val session = open()
        session.typing(20)
        session.tap(note, 30)
        session.tap(note, 30)
        assertTrue(GlowCapture.recover(watch))
        val dir = WatchGlow.windows(watch).single()
        val files = WatchGlow.members(dir)
        assertEquals(3, files.size)
        assertNotEquals(files.first().json()["id"], files[1].json()["id"])
        assertEquals(note.parts, files.first().json()["parts"])
        assertFails { transfer(files.last()) }
        for (file in files) transfer(file)
        val ack = files.map(::transfer).last()
        assertFalse(WatchGlow.accept(dir, "phone", ack, "other", ack))
        assertFalse(WatchGlow.accept(dir, "phone", ack, "phone", byteArrayOf(0)))
        assertTrue(dir.exists())
        assertTrue(WatchGlow.accept(dir, "phone", ack, "phone", ack))
        assertFalse(dir.exists())
        assertEquals(3, WatchGlow.members(phone.resolve("watch").listFiles()!!.single()).size)
    }

    @Test fun quietSamplesAndNightStaySeparateAcrossFiveMinutes() {
        val session = open()
        repeat(5) { session.samples(it * 60000L, ByteArray(1_920_000)) }
        session.typing(300000)
        session.tap(note, 300000)
        session.voice(302000)
        session.samples(302000, ByteArray(32000))
        session.finish(303000)
        session.seal()
        val files = WatchGlow.members(WatchGlow.windows(watch).single())
        assertEquals(6, files.count { it.extension == "pcm" })
        assertEquals(9_632_000L, files.filter { it.extension == "pcm" }.sumOf { it.length() })
        files.forEach { transfer(it) }
        assertTrue(files.single { it.extension == "json" }.name.endsWith("-300000.json"))
        GlowCapture.composeWatch(phone.resolve("watch").listFiles()!!.single())
        val windows = phone.resolve("sealed").listFiles()!!.map { it.resolve("parts") }
        assertEquals(2, windows.size)
        assertEquals(setOf("300000", "3000"), windows.map { it.resolve("finish").json()["duration_ms"].toString() }.toSet())
        val voice = windows.single { it.resolve("finish").json()["duration_ms"].toString() == "300000" }
        val second = (voice.resolve("1").json()["items"] as List<*>).first() as Map<*, *>
        val wav = java.util.Base64.getDecoder().decode(second["data"] as String)
        assertEquals(960000L, java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(wav.size - 8))
        val mixed = windows.single { it.resolve("finish").json()["duration_ms"].toString() == "3000" }
        val items = mixed.resolve("0").json()["items"] as List<*>
        assertEquals(listOf("voice", "notes"), items.map { (it as Map<*, *>)["kind"] })
    }

    @Test fun accidentalAndEmptySessionsLeaveNothing() {
        open().apply { samples(0, ByteArray(31998)); typing(1000); finish(9000); seal() }
        open().apply { samples(0, ByteArray(32000)); finish(2999); seal() }
        open().apply { typing(0); finish(8000); seal() }
        assertTrue(WatchGlow.windows(watch).isEmpty())
    }

    @Test fun receiptRequiresCompleteConsistentSealEvenWithCorrectTransportHash() {
        open().apply {
            samples(0, ByteArray(32000))
            typing(1000)
            tap(note, 1010)
            finish(1100)
            seal()
        }
        val dir = WatchGlow.windows(watch).single()
        val order = WatchGlow.sendOrder(dir)
        assertEquals(listOf("json", "pcm", ""), order.map { it.extension })
        order.dropLast(1).forEach { transfer(it) }
        val seal = order.last()
        val good = seal.json().mapKeys { it.key.toString() }
        val entries = good["members"] as List<*>
        for (change in listOf(
            "session_id" to "bad", "expected_note_ids" to emptyList<String>(), "duration" to 1005,
            "has_voice" to false, "members" to entries.drop(1), "members" to entries + entries,
        )) {
            seal.commitJson(good + change)
            assertFails { transfer(seal) }
            assertFalse(phone.resolve("watch").exists())
        }
        seal.commitJson(good)
        transfer(seal)
    }

    @Test fun shortVoiceOnlyWindowsDoNotClaimTimeOnTheOtherDay() {
        for ((start, tapAt) in listOf(0L to 1700L, 1500L to 50L)) {
            val capture = GlowCapture.watch(watch, OffsetDateTime.parse("2026-01-02T23:59:58.500-07:00"))
            if (start > 0) {
                capture.typing(0)
                capture.tap(note, tapAt)
                capture.voice(start)
            }
            capture.samples(start, ByteArray(48000))
            if (start == 0L) {
                capture.typing(1500)
                capture.tap(note, tapAt)
            }
            capture.finish(3000)
            capture.seal()
            val dir = WatchGlow.windows(watch).single()
            WatchGlow.sendOrder(dir).forEach { transfer(it) }
            GlowCapture.composeWatch(phone.resolve("watch").listFiles()!!.single())
            val parts = phone.resolve("sealed").listFiles()!!.single().resolve("parts")
            assertEquals("1500", parts.resolve("finish").json()["duration_ms"].toString())
            val items = parts.resolve("0").json()["items"] as List<*>
            assertEquals("notes", (items.single() as Map<*, *>)["kind"])
            GlowCapture.retire(dir)
            GlowCapture.retire(parts.parentFile!!)
        }
    }

    @Test fun wholeThoughtSurvivesAShortFinalVoiceOnlyWindow() {
        for (seconds in listOf(301, 302, 303)) {
            val crossesMidnight = seconds == 303
            val session = if (crossesMidnight) GlowCapture.watch(watch, OffsetDateTime.parse("2026-01-02T23:54:58-07:00"))
                else open()
            repeat(5) { session.samples(it * 60000L, ByteArray(1920000) { 3 }) }
            session.samples(300000, ByteArray((if (crossesMidnight) 1 else seconds - 300) * 32000) { 5 })
            if (crossesMidnight) {
                session.typing(301000)
                session.tap(note, 302000)
            }
            session.finish(seconds * 1000L)
            session.seal()
            val sealed = WatchGlow.windows(watch).single()
            WatchGlow.sendOrder(sealed).forEach { transfer(it) }
            GlowCapture.composeWatch(phone.resolve("watch").listFiles()!!.single())
            val windows = phone.resolve("sealed").listFiles()!!.sortedBy { it.resolve("parts/finish").json()["opened_at"].toString() }
            assertEquals(if (crossesMidnight) 3 else 2, windows.size)
            val last = windows[1].resolve("parts")
            assertEquals("3000", last.resolve("finish").json()["duration_ms"].toString())
            val actual = java.security.MessageDigest.getInstance("SHA-256")
            for (window in windows) {
                val parts = window.resolve("parts")
                repeat(parts.resolve("finish").json()["parts"].toString().toInt()) { index ->
                    for (item in parts.resolve(index.toString()).json()["items"] as List<*>) {
                        item as Map<*, *>
                        if (item["kind"] == "notes") {
                            assertEquals(windows[2], window)
                            continue
                        }
                        val bytes = java.util.Base64.getDecoder().decode(item["data"] as String)
                        actual.update(bytes, 44, bytes.size - 72)
                    }
                }
            }
            val expected = java.security.MessageDigest.getInstance("SHA-256")
            WatchGlow.members(sealed).filter { it.extension == "pcm" }.forEach { expected.update(it.readBytes()) }
            assertContentEquals(expected.digest(), actual.digest())
            windows.forEach { GlowCapture.retire(it) }
            GlowCapture.retire(sealed)
        }
    }

    @Test fun unalignedRolloverRestartsAtWholeMinuteOffsets() {
        for (midnight in listOf(true, false)) {
            val start = if (midnight) "2026-01-02T23:59:00.000-07:00" else "2026-01-02T12:00:00.000-07:00"
            val count = if (midnight) 2 else 6
            val session = GlowCapture.watch(watch, OffsetDateTime.parse(start))
            repeat(count) { i -> session.samples(1000L + i * 60000L, ByteArray(1920000) { i.toByte() }) }
            session.finish(1000L + count * 60000L)
            session.seal()
            val sealed = WatchGlow.windows(watch).single()
            WatchGlow.sendOrder(sealed).forEach { transfer(it) }
            GlowCapture.composeWatch(phone.resolve("watch").listFiles()!!.single())
            val windows = phone.resolve("sealed").listFiles()!!
            val out = windows.single { it.resolve("parts/finish").json()["duration_ms"].toString() == "61000" }.resolve("parts")
            val items = (out.resolve("0").json()["items"] as List<*>).map { it as Map<*, *> }
            val waves = items.map { java.util.Base64.getDecoder().decode(it["data"] as String) }
            assertEquals(listOf("0", "60000"), items.map { it["at_ms"].toString() })
            assertEquals(listOf(1920072, 32072), waves.map { it.size })
            assertEquals((count - 2).toByte(), waves.first()[44])
            assertEquals((count - 1).toByte(), waves.first()[44 + 32000])
            assertEquals(listOf(0L, 960000L), waves.map {
                java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(it.size - 8)
            })
            windows.forEach { GlowCapture.retire(it) }
            GlowCapture.retire(sealed)
        }
    }

    @Test fun recoveryAfterTransientFailureExcludesLiveCapture() {
        val saved = open().apply { typing(0); tap(note, 10); finish(20) }
        val live = open()
        watch.resolve("sealed").writeText("busy")
        assertFails { saved.seal() }
        watch.resolve("sealed").delete()
        assertTrue(GlowCapture.recover(watch) { it.name != live.id })
        assertEquals(saved.id, WatchGlow.windows(watch).single().name)
        live.samples(0, ByteArray(32000))
    }

    @Test fun typedWordsDoNotAssociateAPortraitWithAPlace() {
        val words = """{"v":1,"rev":"${"0".repeat(64)}","words":[{"word":"park","kind":"place"}]}"""
        assertEquals("place", WatchGlow.decode(words.toByteArray()).single().kind)
        assertFails { WatchGlow.decode(words.replace("\"park\"", "\"park\",\"photo\":\"AA==\"").toByteArray()) }
    }
}
