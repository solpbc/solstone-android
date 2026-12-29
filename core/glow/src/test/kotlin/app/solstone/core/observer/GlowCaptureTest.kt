// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.pl.parseJson
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.time.OffsetDateTime
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.math.pow
import kotlin.test.*

class GlowCaptureTest {
    @Test fun reopeningWithoutAnyLensesLeavesTheNextLaunchAlone() {
        var saved = "rear"
        glowReopenLens("front", emptySet())?.let { saved = it }
        assertEquals("rear", glowCameraLayout(saved, setOf("front", "rear"), false))
        assertEquals("rear", glowReopenLens("front", setOf("rear")))
        assertEquals("front", glowReopenLens("front", setOf("front", "rear")))
    }

    @Test fun aReturningCameraRespectsTheGuideWithoutChangingTheSavedChoice() {
        val missing = setOf("rear")
        val restored = setOf("front", "rear")
        for (preference in listOf(null, "front", "both")) {
            assertNull(glowCameraSelection(preference, missing, false))
            val disclosed = glowCameraLayout(preference, missing, false)
            assertEquals("off", glowCameraLayout(preference, restored, true, disclosed))
            // A subsequent launch without a guide uses the actual setting.
            assertEquals(preference ?: "front", glowCameraLayout(preference, restored, true))
        }
        assertEquals("off", glowCameraSelection("off", missing, false))
        assertEquals("off", glowCameraLayout("off", restored, true))
        assertEquals("off", glowCameraLayout("rear", restored, true, "front"))
        assertEquals("front", glowCameraLayout(null, restored, true, "front"))
    }

    @Test fun guideSettingsAndPreviewNeverSubstituteAnUndisclosedCamera() {
        val pair = setOf("front", "rear")
        assertEquals("front", glowCameraLayout(null, pair, true))
        assertEquals("front", glowCameraLayout(null, pair, false))
        assertEquals("off", glowCameraLayout(null, setOf("rear"), false))
        assertEquals("rear", glowCameraLayout("rear", setOf("rear"), false))
        assertEquals("off", glowCameraLayout("rear", setOf("front"), false))
        assertEquals("off", glowCameraLayout(null, emptySet(), false))
        assertEquals("off", glowCameraLayout("both", pair, false))
        assertEquals("off", glowCameraLayout("both", setOf("front"), true))
        assertEquals("both", glowCameraLayout("both", pair, true))
        assertEquals("off", glowCameraLayout("off", pair, true))
        assertEquals("off", glowCameraLayout("invalid", pair, true))
    }

    private val root = createTempDirectory("glow").toFile()
    private val at = OffsetDateTime.parse("2026-04-03T23:59:58.123-07:00")
    private fun open() = GlowCapture.open(root, at)
    private fun sealed(id: String) = root.resolve("sealed/$id/parts")
    @AfterTest fun cleanup() { root.deleteRecursively() }

    @Test fun meterHoldsASoftSyllableBetweenUpdatesWithoutClippingLoudVowels() {
        fun response(db: Int, gain: Float): Float {
            val meter = GlowMeter()
            meter.accept(10.0.pow(db / 20.0))
            meter.accept(0.0)
            meter.accept(Double.NaN)
            val level = meter.take(gain)
            assertEquals(0f, meter.take(gain))
            return level
        }
        assertEquals(0f, response(-75, 8f))
        assertEquals(.3564f, response(-52, 3f), .001f)
        assertTrue(response(-52, .5f) < response(-52, 3f))
        assertTrue(response(-25, 8f) < response(-12, 8f))
        assertTrue(response(0, 8f) <= 1f)
    }

    @Test fun longWritingKeepsItsID() {
        val draft = open()
        draft.typing(0)
        draft.edit("last", 325000)
        draft.finish(325000)
        draft.seal()
        assertEquals("25000", sealed(draft.id).resolve("finish").json()["duration_ms"].toString())
        assertFalse(sealed(draft.id).resolve("session").exists())
    }

    @Test fun continuousVoiceCheckpointsAndRestart() {
        val capture = open()
        repeat(240) { i ->
            capture.samples(i * 500L, ByteArray(16_000) { i.toByte() })
            if (i == 70) capture.frame(true, 35000, byteArrayOf(1, 2, 3))
        }
        capture.samples(120_000, byteArrayOf(-2, -1))
        capture.samples(120_000, byteArrayOf(1, 2), restart = true)
        capture.typing(120_001)
        capture.voice(120_003)
        capture.samples(120_003, byteArrayOf(3, 4))
        capture.samples(120_100, byteArrayOf(5, 6))
        val dir = root.resolve("active/${capture.id}")
        val recordings = dir.listFiles()!!.filter { it.extension == "pcm" }
        assertEquals(4, recordings.size)
        recordings.forEach { it.appendBytes(byteArrayOf(77)) }
        assertTrue(GlowCapture.recover(root))
        val items = (0..1).flatMap { sealed(capture.id).resolve(it.toString()).json()["items"] as List<*> }
            .map { it as Map<*, *> }.filter { it["kind"] == "voice" }
        assertEquals(listOf("0", "60000", "120000", "120000", "120003", "120100"), items.map { it["at_ms"].toString() })
        val waves = items.map { Base64.getDecoder().decode(it["data"] as String) }
        repeat(2) { minute ->
            val bytes = waves[minute]
            assertEquals(1_920_072, bytes.size)
            val expected = ByteArray(1_920_000) { (it / 16_000 + minute * 120).toByte() }
            assertContentEquals(expected, bytes.copyOfRange(44, 44 + expected.size))
        }
        val marker = Base64.getDecoder().decode("UklGRkIAAABXQVZFZm10IBAAAAABAAEAgD4AAAB9AAACABAAZGF0YQIAAAD+/0xJU1QUAAAAZ2x3MXNhbXAIAAAAAKYOAAAAAAA=")
        assertContentEquals(marker.takeLast(28).toByteArray(), waves[1].takeLast(28).toByteArray())
        assertEquals(listOf(0L,960000L,1920000L,0L,0L,0L), waves.map {
            java.nio.ByteBuffer.wrap(it).order(java.nio.ByteOrder.LITTLE_ENDIAN).getLong(it.size - 8)
        })
        assertContentEquals(byteArrayOf(-2,-1), waves[2].copyOfRange(44,46))
    }

    @Test fun recoveryCountsOnlyCommittedPcmAndKeepsOlderWavs() {
        val early = open().apply { samples(0, ByteArray(95998)) }
        val late = open().apply { samples(0, ByteArray(96000)) }
        val old = open()
        val wav = Base64.getDecoder().decode("UklGRkIAAABXQVZFZm10IBAAAAABAAEAgD4AAAB9AAACABAAZGF0YQIAAAD+/0xJU1QUAAAAZ2x3MXNhbXAIAAAAAKYOAAAAAAA=").copyOf(46)
        wav[4] = 38
        root.resolve("active/${old.id}/0-voice-3000-3000.media").writeBytes(wav)
        assertTrue(GlowCapture.recover(root))
        assertFalse(sealed(early.id).exists())
        assertEquals("3000", sealed(late.id).resolve("finish").json()["duration_ms"].toString())
        val items = sealed(old.id).resolve("0").json()["items"] as List<*>
        assertEquals(Base64.getEncoder().encodeToString(wav), (items.single() as Map<*, *>)["data"])
    }

    @Test fun truncatedCommittedVoiceDoesNotSeal() {
        val capture = open()
        capture.samples(0, ByteArray(96000))
        val dir = root.resolve("active/${capture.id}")
        dir.listFiles()!!.single { it.extension == "pcm" }.writeBytes(byteArrayOf(1))
        assertFalse(GlowCapture.recover(root))
        assertTrue(dir.isDirectory)
        assertFalse(sealed(capture.id).exists())
    }

    @Test fun modesAndBins() {
        val capture = open()
        capture.samples(0, ByteArray(33 * 2))
        assertFails { capture.typing(1) }
        capture.typing(2)
        assertFails { capture.samples(2, ByteArray(16)) }
        capture.edit("gone", 4)
        capture.edit("final", 5)
        assertTrue(capture.frame(true, 6, byteArrayOf(1)))
        assertTrue(capture.frame(false, 7, byteArrayOf(2)))
        assertFalse(capture.frame(true, 8, byteArrayOf(3)))
        capture.finish(10)
        capture.seal()
        assertFails { capture.frame(false, 1000, byteArrayOf(4)) }
        val items = sealed(capture.id).resolve("0").json()["items"] as List<*>
        assertEquals(listOf("voice", "front", "rear", "writing"), items.map { (it as Map<*, *>)["kind"] })
        val body = Base64.getDecoder().decode((items.last() as Map<*, *>)["data"] as String)
        assertEquals("""{"typing_ms":[[2,10]],"text":"final"}""", body.decodeToString())
    }

    @Test fun interruptedErasureCannotResurrectText() {
        val capture = open().apply { samples(0, ByteArray(32)); typing(1); edit("gone", 10); checkpoint(3010) }
        root.resolve("active/${capture.id}/editing").commitBytes(byteArrayOf(1))
        assertTrue(GlowCapture.recover(root))
        val items = sealed(capture.id).resolve("0").json()["items"] as List<*>
        assertEquals("voice", (items.single() as Map<*, *>)["kind"])
    }

    @Test fun writingSplitsAcrossUtf8AndWavSlashesStayLiteral() {
        val prefix = """{"typing_ms":[[60000,60000]],"text":""" + '"'
        val text = "a".repeat(GLOW_ITEM_LIMIT - prefix.length - 1) + "🌌"
        val capture = open().apply {
            samples(0, ByteArray(1920000) { -1 })
            typing(60000)
            edit(text, 60000)
            finish(60000)
            seal()
        }
        val files = sealed(capture.id)
        val data = files.listFiles()!!.filter { it.name != "finish" }.sortedBy { it.name.toInt() }
        assertTrue(data.all { it.length() <= GLOW_PART_LIMIT })
        val chunks = data.flatMap { it.json()["items"] as List<*> }.map { it as Map<*, *> }
            .filter { it["kind"] == "writing" }.map { Base64.getDecoder().decode(it["data"] as String) }
        assertEquals(2, chunks.size)
        assertEquals(0xf0.toByte(), chunks[0].last())
        assertEquals(text, (parseJson((chunks[0] + chunks[1]).decodeToString()) as Map<*, *>)["text"])
        val hashes = data.fold(ByteArray(0)) { b, file -> b + file.readBytes().glowHash() }
        assertEquals(hashes.glowHash().hexDigest(), files.resolve("finish").json()["parts_sha256"])
    }

    @Test fun firstInvalidationFailureLeavesADurableMarkerAcrossRestart() {
        for (crash in listOf(true, false)) {
            var fail = false
            val capture = GlowCapture.open(root, at) { if (fail) throw java.io.IOException("read only") }
            capture.samples(0, ByteArray(32))
            capture.typing(1)
            capture.edit("erased", 2)
            capture.checkpoint(3500)
            fail = true
            assertFails { capture.edit("", 3501) }
            assertTrue(root.resolve("active/${capture.id}/writing").readText().contains("erased"))
            if (crash) assertTrue(GlowCapture.recover(root))
            else { capture.finish(3502); capture.seal() }
            val items = sealed(capture.id).resolve("0").json()["items"] as List<*>
            assertEquals("voice", (items.single() as Map<*, *>)["kind"])
        }
    }

    @Test fun modeAndCloseFailuresRetainWordsAndOnlyExtendAnOpenTypingInterval() {
        for (phase in listOf("typing", "voice", "enter", "return", "finish")) {
            val capture = open().apply { typing(100); edit("saved", 200) }
            if (phase == "voice" || phase == "enter") capture.voice(250)
            capture.checkpoint(8000)
            val file = if (phase == "finish") "elapsed" else "writing"
            val obstruction = root.resolve("active/${capture.id}/$file.tmp")
            assertTrue(obstruction.mkdir())
            when (phase) {
                "enter" -> assertFails { capture.typing(8100) }
                "return" -> assertFails { capture.voice(8100) }
                "finish" -> assertFails { capture.finish(8100) }
            }
            assertTrue(obstruction.delete())
            assertTrue(GlowCapture.recover(root))
            val items = sealed(capture.id).resolve("0").json()["items"] as List<*>
            val data = Base64.getDecoder().decode((items.single() as Map<*, *>)["data"] as String)
            val end = if (phase == "voice" || phase == "enter") 250 else 8000
            assertEquals("""{"typing_ms":[[100,$end]],"text":"saved"}""", data.decodeToString())
        }
    }

    @Test fun failedEditCannotBeRewrittenAtCloseOrRecoveredAfterDeath() {
        for (failure in listOf("editing.tmp", "writing.tmp")) for (normal in listOf(true, false)) {
            val capture = open().apply { samples(0, ByteArray(32)); typing(1); edit("obsolete", 2); checkpoint(4000) }
            val obstruction = root.resolve("active/${capture.id}/$failure")
            assertTrue(obstruction.mkdir())
            assertFails { capture.edit("", 4001) }
            // No deletion succeeded or was needed, even if the temporary
            // marker could not be created. The stale file still exists.
            assertEquals(0, root.resolve("active/${capture.id}/writing").inputStream().use { it.read() })
            assertTrue(obstruction.delete())
            if (normal) { capture.finish(4100); capture.seal() }
            else assertTrue(GlowCapture.recover(root))
            val items = sealed(capture.id).resolve("0").json()["items"] as List<*>
            assertEquals("voice", (items.single() as Map<*, *>)["kind"])
        }
    }

    @Test fun retireSealedRemovesOnlyTargetAndRejectsTraversalAndSymlinks() {
        val target = open().apply { typing(0); edit("remove", 1); finish(1); seal() }
        val sibling = open().apply { typing(0); edit("keep", 1); finish(1); seal() }
        val outside = root.resolve("outside").apply { mkdirs() }
        outside.resolve("keep.txt").writeText("intact")
        val link = root.resolve("sealed/escape-link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        for (bad in listOf("", " ", ".", "..", "../outside", "a/b", "a\\b", "escape-link")) {
            assertFailsWith<IllegalArgumentException>(bad) { GlowCapture.retireSealed(root, bad) }
        }
        assertTrue(outside.resolve("keep.txt").isFile)
        assertTrue(sealed(sibling.id).isDirectory)

        GlowCapture.retireSealed(root, target.id)
        assertFalse(root.resolve("sealed/${target.id}").exists())
        assertTrue(sealed(sibling.id).isDirectory)
        assertTrue(outside.resolve("keep.txt").isFile)
    }

    @Test fun composeWatchPublishesOnlyTargetAndRejectsTraversalAndSymlinks() {
        val watch = root.resolve("wrist")
        val note = WatchNote("thinking of Cedar", listOf("mind", "thinking"))
        fun stageWatch(): String {
            val capture = GlowCapture.watch(watch, at)
            capture.typing(10)
            capture.tap(note, 20)
            capture.finish(30)
            capture.seal()
            val window = WatchGlow.windows(watch).single { it.name == capture.id }
            for (file in WatchGlow.members(window)) {
                val out = ByteArrayOutputStream()
                WatchGlow.write(file, out)
                WatchGlow.receive(root, out.toByteArray().inputStream(), file.extension == "json") { true }
            }
            return capture.id
        }
        val targetId = stageWatch()
        val siblingId = stageWatch()
        val outside = root.resolve("outside-watch").apply { mkdirs() }
        outside.resolve("keep.txt").writeText("intact")
        val link = root.resolve("watch/escape-link")
        Files.createSymbolicLink(link.toPath(), outside.toPath())

        for (bad in listOf("", " ", ".", "..", "../outside-watch", "a/b", "a\\b", "escape-link")) {
            assertFailsWith<IllegalArgumentException>(bad) { GlowCapture.composeWatch(root, bad) }
        }
        assertTrue(outside.resolve("keep.txt").isFile)
        assertTrue(root.resolve("watch/$siblingId").isDirectory)

        GlowCapture.composeWatch(root, targetId)
        assertFalse(root.resolve("watch/$targetId").exists())
        assertTrue(root.resolve("sealed/$targetId/parts/finish").isFile)
        assertTrue(root.resolve("watch/$siblingId").isDirectory)
        assertTrue(outside.resolve("keep.txt").isFile)
    }
}
