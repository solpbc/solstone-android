// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.observer

import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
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

    @Test fun cutoffUsesLastDurableElapsedEvenWithoutRecentMedia() {
        val early = open().apply { samples(0, ByteArray(32)); typing(1); checkpoint(2999) }
        val later = open().apply { samples(0, ByteArray(32)); typing(1); checkpoint(3000) }
        val empty = open().apply { typing(0); edit("draft", 200); edit("", 500); checkpoint(8000) }
        assertTrue(GlowCapture.recover(root))
        assertFalse(sealed(early.id).exists())
        assertFalse(sealed(empty.id).exists())
        val receipt = sealed(later.id).resolve("finish").json()
        assertEquals("3000", receipt["duration_ms"].toString())
        assertEquals(at.toString(), receipt["opened_at"])
        assertEquals(true, receipt["owner"])
        assertTrue(GlowCapture.recover(root))
        assertEquals(1, GlowDelivery(root).pending())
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

    @Test fun windowsSurviveRecoveryAndSendWithSession() {
        val capture = open()
        capture.samples(299000, ByteArray(64000) { (it / 32000).toByte() })
        capture.frame(true, 299999, byteArrayOf(1))
        capture.frame(true, 300000, byteArrayOf(2))
        capture.typing(500000)
        capture.edit("kept", 598000)
        capture.finish(601000)
        assertTrue(GlowCapture.recover(root))
        val windows = root.resolve("sealed").listFiles()!!.map { it.resolve("parts") }
            .sortedBy { OffsetDateTime.parse(it.resolve("finish").json()["opened_at"].toString()) }
        assertEquals(listOf("300000", "297000", "4000"), windows.map { it.resolve("finish").json()["duration_ms"].toString() })
        assertEquals("2026-04-04T00:04:58.123-07:00", windows[1].resolve("finish").json()["opened_at"])
        val groups = windows.map { w -> (w.resolve("0").json()["items"] as List<*>).map { it as Map<*, *> } }
        assertEquals(listOf("299000", "299999"), groups[0].map { it["at_ms"].toString() })
        assertEquals(listOf("0", "0"), groups[1].take(2).map { it["at_ms"].toString() })
        repeat(2) { i ->
            val wave = Base64.getDecoder().decode(groups[i][0]["data"] as String)
            assertContentEquals(ByteArray(32000) { i.toByte() }, wave.copyOfRange(44, wave.size - 28))
            assertContentEquals(ByteArray(8), wave.takeLast(8).toByteArray())
        }
        assertEquals(listOf("", "kept"), groups.flatten().filter { it["kind"] == "writing" }.map {
            (parseJson(Base64.getDecoder().decode(it["data"] as String).decodeToString()) as Map<*, *>)["text"] as String
        })
        val queue = GlowDelivery(root).apply { pair("a") }
        val journal = Journal()
        val packed = root.resolve("active").resolve(capture.id).resolve("packed")
        assertTrue(packed.mkdirs())
        packed.parentFile!!.resolve("opened").writeText(at.toString())
        val last = windows.last().parentFile!!
        val bytes = last.resolve("parts/finish").readBytes()
        assertTrue(last.renameTo(packed.resolve(last.name)))
        queue.sync(journal, "a") { true }
        assertEquals(2, journal.sessions.size)
        assertTrue(GlowCapture.recover(root))
        assertEquals(1, queue.pending())
        assertContentEquals(bytes, last.resolve("parts/finish").readBytes())
        queue.sync(journal, "a") { true }
        assertEquals(listOf(capture.id, capture.id, capture.id), journal.sessions.toList())
        assertTrue(GlowCapture.recover(root))
        assertEquals(0, queue.pending())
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

    private inner class Journal : PlHttpClient {
        var reply: (String, MutableMap<String, Any>) -> Int = { _, _ -> 201 }
        var status = """{"capabilities":["glow"]}"""
        var statusBytes: ByteArray? = null
        val sessions = mutableListOf<String?>()
        val sent = mutableListOf<Pair<String, ByteArray>>()
        var bundles = 0
        var rejectBundle = false
        var bundle = bundle(emptyList())
        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
            if (path.endsWith("/finish")) sessions.add(headers["X-Solstone-Glow-Session"])
            fun answer(code: Int, bytes: ByteArray) = HttpResponse(code, emptyMap(), bytes)
            if (path == "/api/system/status") return answer(200, statusBytes ?: status.toByteArray())
            if (path.endsWith("/bundle")) { bundles++; check(!rejectBundle); return answer(200, bundle) }
            if (path.endsWith("/words")) return answer(200,
                """{"v":1,"rev":"${"a".repeat(64)}","words":[{"word":"maya","display":"Maya","kind":"person"}]}""".toByteArray())
            assertEquals("POST", method)
            assertEquals("3", headers["X-Solstone-Protocol-Version"])
            val request = parseJson(checkNotNull(body).decodeToString()) as Map<*, *>
            sent.add(path.substringAfterLast('/') to body)
            val fields = mutableMapOf("id" to request["id"]!!, "sha256" to body.glowHash().hexDigest())
            request["index"]?.let { fields["index"] = it }
            return answer(reply(path, fields), toJson(fields).toByteArray())
        }
    }

    @Test fun watchWaitsForUpgradeAndReplaysIdenticallyAcrossMidnight() {
        val watch = root.resolve("wrist")
        val capture = GlowCapture.watch(watch, at)
        val note = WatchNote("i'm with Maya", listOf("moment", "with"), "person", "Maya")
        capture.samples(0, ByteArray(32_000))
        capture.typing(1000)
        capture.tap(note, 1800)
        capture.tap(note.copy(recent = true), 1877)
        capture.finish(1900)
        capture.seal()
        val window = WatchGlow.windows(watch).single()
        fun transfer() {
            for (file in WatchGlow.members(window)) {
                val out = java.io.ByteArrayOutputStream()
                val ack = WatchGlow.write(file, out)
                assertContentEquals(ack, WatchGlow.receive(root, out.toByteArray().inputStream(), file.extension == "json") { true })
            }
        }
        transfer()
        val queue = GlowDelivery(root).apply { pair("a") }
        val journal = Journal()
        // Before the journal has answered, nothing is known to be held.
        assertEquals(1, queue.pending())
        assertFalse(queue.heldForJournal())
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(0, queue.pending())
        assertTrue(queue.heldForJournal())
        assertNull(queue.watchSnapshot())
        assertTrue(journal.sent.isEmpty())
        journal.status = """{"capabilities":["glow","glow_watch","glow_typed_words"]}"""
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        val cached = checkNotNull(queue.watchSnapshot())
        assertEquals("Maya", WatchGlow.decode(cached.copyOfRange(36, cached.size)).single().display)
        val cold = GlowDelivery(root)
        cold.pair("a")
        assertContentEquals(cached, cold.watchSnapshot())
        assertEquals(0, queue.pending())
        assertFalse(queue.heldForJournal())
        assertEquals(listOf(window.name, window.name), journal.sessions)
        val parts = journal.sent.map { parseJson(it.second.decodeToString()) as Map<*, *> }
        val ends = parts.filter { it["parts"] != null }
        assertEquals(2, ends.size)
        assertTrue(ends.all { it["device"] == "watch" })
        assertEquals(setOf("1877", "23"), ends.map { it["duration_ms"].toString() }.toSet())
        val items = parts.flatMap { (it["items"] as? List<*>).orEmpty() }.map { it as Map<*, *> }
        assertEquals(1, items.count { it["kind"] == "voice" })
        val taps = items.filter { it["kind"] == "notes" }.map {
            parseJson(Base64.getDecoder().decode(it["data"] as String).decodeToString().trim()) as Map<*, *>
        }
        assertEquals(2, taps.map { it["id"] }.distinct().size)
        assertEquals("0", taps.single { it["via_recent"] == true }["at_ms"].toString())
        assertTrue(taps.all { it["category"] == "moment" && (it["word"] as Map<*, *>)["value"] == "Maya" })
        val sent = journal.sent.map { it.second.decodeToString() }.sorted()
        journal.sent.clear()
        transfer()
        queue.pair("b")
        assertNull(queue.watchSnapshot())
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "b") { true })
        assertEquals(sent, journal.sent.map { it.second.decodeToString() }.sorted())
    }

    private fun thought() = open().apply { typing(0); edit("final", 1); finish(1); seal() }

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

    @Test fun failedRefreshPersistenceDoesNotBlockSealedWork() {
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        assertTrue(root.resolve("cache/bundle.tmp").mkdir())
        thought()
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertEquals(listOf("part", "finish"), journal.sent.map { it.first })
        assertEquals(0, queue.pending())
    }

    @Test fun throwingRefreshCannotStarveIngest() {
        var time = 10L
        val journal = Journal().apply { rejectBundle = true }
        val queue = GlowDelivery(root, now = { time }).apply { pair("a") }
        repeat(2) {
            thought()
            assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
            assertEquals(0, queue.pending())
            time += 31_000
        }
        assertEquals(2, journal.bundles)
    }

    @Test fun anAdmissionRetiringDuringFinishKeepsTheSealedThoughtUntilAProvenRetry() {
        thought()
        val journal = Journal()
        var active = true
        val queue = GlowDelivery(root).apply { pair("a") }
        journal.reply = { path, _ ->
            if (path.endsWith("finish")) active = false
            201
        }
        assertEquals(GlowResult.CHANGED, queue.sync(journal, "a") { active })
        assertEquals(1, queue.pending())
        queue.pair("a")
        journal.reply = { _, _ -> 403 }
        assertEquals(GlowResult.REFUSED, queue.sync(journal, "a") { true })
        assertEquals(1, queue.pending())
        journal.status = """{"capabilities":[]}"""
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertTrue(root.resolve("sealed").listFiles().orEmpty().isNotEmpty())
        journal.status = """{"capabilities":["glow"]}"""
        journal.reply = { _, _ -> 201 }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(0, queue.pending())
    }

    @Test fun lostFinishReceiptAndNewWorker() {
        thought()
        val journal = Journal()
        journal.reply = { path, _ -> if (path.endsWith("finish")) error("lost"); 201 }
        val queue = GlowDelivery(root).apply { pair("a") }
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertEquals(1, queue.pending())
        journal.reply = { _, _ -> 200 }
        val resumed = GlowDelivery(root).apply { pair("a") }
        assertEquals(GlowResult.CLEAN, resumed.sync(journal, "a") { true })
        assertEquals(0, resumed.pending())
        assertEquals(listOf("part","finish","finish"), journal.sent.map { it.first })
        assertContentEquals(journal.sent[1].second, journal.sent[2].second)
        assertEquals(1, journal.bundles)
    }

    @Test fun conflictDoesNotStrandOtherWorkOrRetryOnThisPairing() {
        val bad = thought()
        thought()
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        journal.reply = { _, fields -> if (fields["id"] == bad.id) { fields["reason_code"] = "glow_conflict"; 409 } else 201 }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(setOf(bad.id), queue.conflicts())
        assertEquals(0, queue.pending())
        val resumed = GlowDelivery(root).apply { pair("a") }
        journal.sent.clear()
        assertEquals(GlowResult.CLEAN, resumed.sync(journal, "a") { true })
        assertTrue(journal.sent.isEmpty())
        resumed.pair(null)
        resumed.pair("a")
        assertTrue(resumed.conflicts().isEmpty())
        assertEquals(1, resumed.pending())
        journal.reply = { _, _ -> 201 }
        assertEquals(GlowResult.CLEAN, resumed.sync(journal, "a") { true })
        assertEquals(0, resumed.pending())
    }

    @Test fun discardRemovesOnlyRefusedGlowsForGood() {
        val bad = thought()
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        journal.reply = { _, fields -> fields["reason_code"] = "glow_conflict"; 409 }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        val confirmed = queue.conflicts()
        assertEquals(setOf(bad.id), confirmed)
        // Another is refused while the owner reads the question. It was not part of what they confirmed.
        val later = thought()
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        val waiting = thought()
        assertEquals(setOf(bad.id, later.id), queue.conflicts())
        assertTrue(queue.discardConflicts(confirmed).isEmpty())
        assertEquals(setOf(later.id), queue.conflicts())
        assertTrue(root.resolve("sealed").resolve(later.id).isDirectory)
        // An id that is only waiting is never removed, even if it is named.
        assertTrue(queue.discardConflicts(setOf(waiting.id)).isEmpty())
        assertEquals(1, queue.pending())
        assertFalse(root.resolve("sealed").resolve(bad.id).exists())
        assertTrue(root.resolve("sealed").resolve(waiting.id).isDirectory)
        // A new pairing clears the cache, and the removed glow must not come back with it.
        queue.pair("b")
        journal.sent.clear()
        journal.reply = { _, _ -> 201 }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "b") { true })
        assertEquals(0, queue.pending())
        assertTrue(journal.sent.none { bad.id in it.second.decodeToString() })
    }

    @Test fun aheadDefersOnlyThisEntry() {
        var time = 100L
        val queue = GlowDelivery(root, now = { time }).apply { pair("a") }
        val journal = Journal()
        thought()
        journal.reply = { _, fields -> fields["reason_code"] = "glow_ahead"; 409 }
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        journal.reply = { _, _ -> 201 }
        thought()
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertEquals(1, queue.pending())
        time += 3_600_000
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(0, queue.pending())
    }

    @Test fun wrongReceiptsCannotRetire() {
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        thought()
        for (key in listOf("index", "sha256", "id")) {
            journal.reply = { _, fields -> fields[key] = "wrong"; 200 }
            assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        }
        journal.reply = { path, fields -> if (path.endsWith("finish")) fields.remove("sha256"); 201 }
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        queue.pair(null)
        queue.pair("b")
        journal.reply = { _, _ -> 201 }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "b") { true })
        assertEquals(listOf("part", "finish"), journal.sent.takeLast(2).map { it.first })
        assertEquals(0, queue.pending())
    }
    private fun resource(name: String) = checkNotNull(javaClass.getResourceAsStream("/glow/$name")).use { it.readBytes() }

    @Test fun publishedIngestBodiesMatchFrozenReplay() {
        val cases = (parseJson(resource("ingest.json").decodeToString()) as Map<*, *>)["cases"] as List<*>
        for (entry in cases) {
            val fixture = entry as Map<*, *>
            val finish = fixture["finish"] as Map<*, *>
            val id = (parseJson(finish["body"] as String) as Map<*, *>)["id"] as String
            val files = sealed(id).apply { mkdirs() }
            val parts = fixture["parts"] as List<*>
            parts.forEachIndexed { index, part ->
                files.resolve(index.toString()).writeText((part as Map<*, *>)["body"] as String)
            }
            files.resolve("finish").writeText(finish["body"] as String)
            val queue = GlowDelivery(root).apply { pair("a") }
            val journal = Journal()
            journal.reply = { _, fields ->
                val index = (fields["index"] as? Number)?.toInt()
                val expected = if (index == null) finish else parts[index] as Map<*, *>
                assertEquals(expected["body"], journal.sent.last().second.decodeToString())
                assertEquals(parseJson(expected["receipt"] as String), fields)
                200
            }
            assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
            assertEquals(0, queue.pending())
        }
    }

    private fun bundle(words: List<String>): ByteArray = toJson(mapOf(
        "v" to 1, "stars" to Base64.getEncoder().encodeToString(resource("stars.glow")),
        "garden" to Base64.getEncoder().encodeToString(resource("garden.glow")),
        "words" to words,
    )).toByteArray()

    @Test fun freshCacheAfterFailureWithdrawalAndReplacement() {
        val journal = Journal().apply { bundle = byteArrayOf() }
        var time = 50000L
        fun worker() = GlowDelivery(root, now = { time }).apply { pair("a") }
        val queue = worker()
        queue.sync(journal, "a") { true }
        assertNull(queue.load())
        journal.bundle = bundle(listOf("cedar"))
        time += 31000
        worker().sync(journal, "a") { true }
        assertEquals(listOf("cedar"), queue.load()?.words)
        journal.bundle = bundle(emptyList())
        time += 86399999
        worker().sync(journal, "a") { true }
        assertEquals(2, journal.bundles)
        time++
        journal.bundle = bundle(listOf("🌌".repeat(25)))
        worker().sync(journal, "a") { true }
        assertEquals(listOf("cedar"), queue.load()?.words)
        time += 31000
        journal.bundle = bundle(emptyList())
        worker().sync(journal, "a") { true }
        assertTrue(queue.load()!!.words.isEmpty())
        journal.status = "bad"
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertNotNull(queue.load())
        journal.status = """{"capabilities":[]}"""
        queue.sync(journal, "a") { true }
        assertNull(worker().load())
        queue.pair(null)
        assertFalse(root.resolve("cache").exists())
    }

    @Test fun aLoadedSceneLosesItsGenerationOnUnlinkEvenForTheSamePeer() {
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        val original = queue.generation()
        assertNotNull(queue.load())
        queue.pair(null)
        queue.pair("a")
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertTrue(queue.available())
        assertNotEquals(original, queue.generation())
        val second = queue.generation()
        thought()
        journal.statusBytes = """{"capabilities":["glow"],"bad":"x"}""".toByteArray().apply { this[size - 3] = -1 }
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertTrue(journal.sent.isEmpty())
        assertNotNull(queue.load())
        journal.statusBytes = null
        journal.status = """{"capabilities":[]}"""
        queue.sync(journal, "a") { true }
        assertFalse(queue.available())
        assertNotEquals(second, queue.generation())
    }

    @Test fun corruptAndSwappedPackagesAreRefused() {
        val ok = bundle(listOf("🌌".repeat(24)))
        val data = GlowBundle.verified(ok)
        assertFalse(GlowBundle.pinned("stars", data.garden))
        data.stars[17] = data.stars[17].inc()
        assertFalse(GlowBundle.pinned("stars", data.stars))
        for (words in listOf(listOf(""), listOf("A"), listOf(" x"), listOf("a","a"), listOf("a\nb"))) {
            assertFails { GlowBundle.verified(bundle(words)) }
        }
    }
    @Test fun lostStagingReplaysAndRevocationFencesTheFinalReply() {
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        thought()
        var incomplete = true
        journal.reply = { path, fields ->
            if (path.endsWith("finish") && incomplete) {
                incomplete = false
                fields["reason_code"] = "glow_incomplete"
                409
            } else {
                if (path.endsWith("finish")) { queue.pair(null); queue.pair("b") }
                200
            }
        }
        assertEquals(GlowResult.CHANGED, queue.sync(journal, "a") { true })
        assertEquals(listOf("part", "finish", "part", "finish"), journal.sent.map { it.first })
        assertContentEquals(journal.sent[0].second, journal.sent[2].second)
        assertEquals(1, queue.pending())
        journal.reply = { _, _ -> 200 }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "b") { true })
        assertContentEquals(journal.sent[0].second, journal.sent[4].second)
    }

    @Test fun absentOrUnreadableCapabilityNeverSends() {
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        thought()
        for (status in listOf("{}", "invalid", """{"capabilities":["glows"]}""", """{"capabilities":[1]}""")) {
            journal.status = status
            queue.sync(journal, "a") { true }
            assertTrue(journal.sent.isEmpty())
            assertEquals(0, journal.bundles)
            assertEquals(1, queue.pending())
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

    private fun Journal.ids() = sent.map { (parseJson(it.second.decodeToString()) as Map<*, *>)["id"] }.toSet()

    @Test fun aGlowThatIsDamagedWaitsWhileTheOthersAreSent() {
        val damaged = listOf<(File) -> Unit>(
            { check(it.resolve("finish").delete()) },
            { it.resolve("finish").writeText("not a receipt") },
            { it.resolve("finish").writeText("{}") },
            { check(it.resolve("0").delete()) },
            { it.resolve("0").writeBytes(ByteArray(0)) },
        ).map { harm -> thought().id.also { harm(sealed(it)) } }
        val good = List(4) { thought().id }
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(good.toSet(), journal.ids())
        assertEquals(damaged.size, queue.pending())
        assertTrue(damaged.all { root.resolve("sealed/$it").isDirectory })
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(good.size * 2, journal.sent.size)
    }

    @Test fun aGlowThatCannotBeReadNowIsTriedAgainAndHoldsNothingBack() {
        val stuck = thought().id
        val good = List(3) { thought().id }
        val session = sealed(stuck).resolve("session")
        check(session.mkdir())
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertEquals(1, queue.pending())
        assertTrue(journal.ids().containsAll(good))
        check(session.delete())
        assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true })
        assertEquals(0, queue.pending())
    }

    @Test fun aLostConnectionOrAChangedPairingEndsTheRunAtOnce() {
        repeat(3) { thought() }
        val journal = Journal()
        val queue = GlowDelivery(root).apply { pair("a") }
        journal.reply = { _, _ -> error("lost") }
        assertEquals(GlowResult.RETRY, queue.sync(journal, "a") { true })
        assertEquals(1, journal.sent.size)
        var active = true
        journal.reply = { _, _ -> active = false; 201 }
        assertEquals(GlowResult.CHANGED, queue.sync(journal, "a") { active })
        assertEquals(2, journal.sent.size)
        assertEquals(3, queue.pending())
    }

    @Test fun progressThatCannotBeRightStartsTheGlowOver() {
        for (saved in listOf("not json", "{}", """{"index":"1","after":0}""", """{"index":2,"after":0}""", """{"index":-1,"after":0}""")) {
            val glow = thought().id
            val journal = Journal()
            val queue = GlowDelivery(root).apply { pair("a") }
            root.resolve("cache/progress/$glow").apply { parentFile!!.mkdirs(); writeText(saved) }
            assertEquals(GlowResult.CLEAN, queue.sync(journal, "a") { true }, saved)
            assertEquals(listOf("part", "finish"), journal.sent.map { it.first }, saved)
            assertEquals(0, queue.pending(), saved)
        }
    }
}
