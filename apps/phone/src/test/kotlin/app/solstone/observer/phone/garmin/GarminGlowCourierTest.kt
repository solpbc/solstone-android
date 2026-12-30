// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.observer.GarminGlowMessage
import app.solstone.core.observer.WatchGlow
import app.solstone.core.watch.courier.GarminSlv3Protocol
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminGlowCourierTest {
    private val root = createTempDirectory("garmin-courier").toFile()
    private val session = UUID.randomUUID()
    private val window = UUID.randomUUID()
    private var words = (1..45).map { WatchGlow.Word("w$it", "person", "W$it", null) }
    private var offer: GarminGlowOffer? = GarminGlowOffer(true, true, "garden", "a".repeat(16), "b".repeat(16), words)
    private val sent = mutableListOf<Pair<String, Map<String, Any>>>()
    private val waiting = mutableListOf<Pair<Long, () -> Unit>>()
    private var ready = true
    private var made = 0
    private var took = 0
    private var finished = 0
    private val courier = GarminGlowCourier<String>(
        root = root,
        prepare = { byteArrayOf(1) },
        offer = { offer },
        took = { ready -> took++; if (ready) made++ },
        after = { delay, run -> (delay to run).let { waiting.add(it); { waiting.remove(it) } } },
        send = { watch, body, done -> ready.also { if (it) { sent.add(watch to body); done() } } },
        now = { 1_780_000_000_000L },
    )

    @AfterTest fun clean() { root.deleteRecursively() }

    private fun message(kind: Int, flags: Int, item: UUID = UUID.randomUUID(), part: Int = 0, payload: String = "", window: UUID = this.window): GarminGlowMessage {
        val bytes = payload.toByteArray()
        val raw = ByteBuffer.allocate(82 + bytes.size).put("SLG1".toByteArray()).put(1).put(flags.toByte()).put(kind.toByte()).put(0)
        if (kind < 4) for (one in listOf(session, window, item)) raw.putLong(one.mostSignificantBits).putLong(one.leastSignificantBits)
        raw.position(56)
        raw.putLong(if (kind < 4) 1_779_999_000_000L else 0L).putShort(0).putShort(part.toShort()).putShort(if (kind < 4) 1 else 0)
            .putInt(100).putInt(0).putShort(bytes.size.toShort()).putShort(GarminGlowMessage.tag(bytes).toShort()).put(bytes)
        return checkNotNull(GarminGlowMessage.parse(raw.array()))
    }
    private fun note(item: UUID, flags: Int) =
        message(2, flags, item, payload = """{"text":"tired","category":"body","parts":["body","tired"]}""")
    private fun hear(message: GarminGlowMessage, id: Long = 7L) = courier.receive(id, "watch $id", message) { finished++ }

    @Test fun itsTagIsTheRecordersOwn() {
        for (size in listOf(0, 1, 2, 15, 16, 17, 82, 8192)) {
            val bytes = ByteArray(size) { (it * 37).toByte() }
            assertEquals(GarminSlv3Protocol.fastTag16(bytes, 0, size), GarminGlowMessage.tag(bytes))
        }
    }

    @Test fun oneAnswerCoversWhatWasHeard() {
        val items = List(3) { UUID.randomUUID() }
        assertFalse(hear(note(items[0], 0)))
        assertFalse(hear(note(items[1], 0)))
        assertTrue(sent.isEmpty())
        assertTrue(hear(note(items[2], 4)))
        val (watch, body) = sent.single()
        assertEquals("watch 7", watch)
        assertEquals(mapOf("v" to 1, "g" to items.map { listOf("$it", 1, 1) }, "c" to listOf(1, 1, "garden", "a".repeat(16), "b".repeat(16))), body)
        assertEquals(1, finished)
        // It doesn't touch the recorder's own count.
        assertFalse("a" in body)
        // What was answered isn't answered again. The end record makes the glow, and a sync.
        val end = UUID.randomUUID()
        assertEquals(0, made)
        hear(message(3, 4, end, payload = """{"items":[${items.joinToString { "\"$it\"" }}],"duration":500}"""))
        assertEquals(listOf(listOf("$end", 1, 1)), sent.last().second["g"])
        assertEquals(1, made)
        assertEquals(4, took)
        assertEquals(1, root.resolve("sealed").list()!!.size)
    }

    @Test fun onlyTheLastEightAreAnswered() {
        val items = List(10) { UUID.randomUUID() }
        items.forEachIndexed { n, item -> hear(note(item, if (n == 9) 4 else 0)) }
        assertEquals(items.takeLast(8).map { "$it" }, (sent.single().second["g"] as List<*>).map { (it as List<*>)[0] })
    }

    @Test fun anAnswerToTheBackgroundWaits() {
        val items = List(3) { UUID.randomUUID() }
        hear(note(items[0], 20))
        hear(note(items[1], 20))
        assertTrue(sent.isEmpty())
        assertEquals(GarminSlv3Protocol.BG_DOORBELL_DELAY_MS, waiting.single().first)
        waiting.single().second()
        assertEquals(2, (sent.single().second["g"] as List<*>).size)
        assertEquals(2, finished)
        assertTrue(waiting.isEmpty())
        // The owner opens the app meanwhile: one answer, now.
        hear(note(items[2], 20))
        hear(message(4, 4))
        assertEquals(2, sent.size)
        assertEquals(setOf("v", "g", "c"), sent.last().second.keys)
        assertTrue(waiting.isEmpty())
    }

    @Test fun whatThePhoneDoesNotKnowIsLeftOut() {
        offer = null
        hear(message(4, 4))
        repeat(3) {
            assertTrue(sent.isEmpty())
            assertEquals(1000L, waiting.single().first)
            waiting.single().second()
        }
        assertEquals(mapOf<String, Any>("v" to 1), sent.single().second)
        assertTrue(waiting.isEmpty())
        // An item's answer doesn't wait for it.
        hear(note(UUID.randomUUID(), 4))
        assertEquals(setOf("v", "g"), sent.last().second.keys)
        // Known in the meantime.
        hear(message(4, 4))
        offer = GarminGlowOffer(true, true, "stars", "c", "", emptyList())
        waiting.single().second()
        assertEquals(listOf(1, 1, "stars", "c", ""), sent.last().second["c"])
        offer = GarminGlowOffer(false, false, "stars", "", "", emptyList())
        hear(message(4, 4))
        assertEquals(listOf(0, 0, "stars", "", ""), sent.last().second["c"])
    }

    @Test fun onlyAPhoneWithNoJournalSaysSo() {
        val typed = "r".repeat(20) to words
        fun offer(known: Boolean, key: String?, paired: Boolean) =
            app.solstone.observer.phone.garminOffer(known, key, { paired }, true, true, "garden", typed)
        assertNull(offer(known = false, key = null, paired = false))
        // Turned away by its journal, or not readable just now: the watch keeps the owner's words.
        assertNull(offer(known = true, key = null, paired = true))
        val none = checkNotNull(offer(known = true, key = null, paired = false))
        assertEquals(listOf(false, false, "", ""), listOf(none.glow, none.voice, none.mark, none.revision))
        assertTrue(none.words.isEmpty())
        val one = checkNotNull(offer(known = true, key = "journal", paired = true))
        assertEquals(16, one.mark.length)
        assertEquals("r".repeat(16), one.revision)
        assertEquals(one.mark, offer(known = true, key = "journal", paired = false)?.mark)
        assertFalse(one.mark == offer(known = true, key = "another", paired = true)?.mark)
    }

    @Test fun wordsComeInPieces() {
        fun piece(n: Int): List<Any?> {
            hear(message(5, 4, part = n))
            assertNull(sent.last().second["c"])
            return (sent.last().second["w"] as List<*>)
        }
        assertEquals(listOf("b".repeat(16), 0, 3), piece(0).take(3))
        val all = (0..2).flatMap { piece(it)[3] as List<*> }
        assertEquals(words.map { listOf(it.display, "person") }, all)
        assertEquals(emptyList<Any>(), piece(3)[3])
        offer = null
        hear(message(5, 4))
        repeat(3) { waiting.single().second() }
        // Saying there are none would have the watch drop the ones it has.
        assertEquals(mapOf<String, Any>("v" to 1), sent.last().second)
    }

    @Test fun aPhoneJustWokenAnswersOnceItCan() {
        ready = false
        val items = List(2) { UUID.randomUUID() }
        assertTrue(hear(note(items[0], 4)))
        assertFalse(hear(note(items[1], 0), id = 8L))
        assertEquals(0, finished)
        ready = true
        courier.flush()
        assertEquals(listOf("watch 7"), sent.map { it.first })
        assertEquals(1, finished)
        courier.flush()
        assertEquals(1, sent.size)
        ready = false
        hear(note(items[1], 4))
        hear(note(items[0], 20), id = 9L)
        courier.release()
        assertEquals(3, finished)
        assertTrue(waiting.isEmpty())
        ready = true
        courier.flush()
        assertEquals(1, sent.size)
    }
}
