// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import app.solstone.core.watch.courier.GarminSlv3Protocol.FLAG_ACK_REQ
import app.solstone.core.watch.courier.GarminSlv3Protocol.FLAG_BG_ORIGIN
import app.solstone.core.watch.courier.GarminSlv3Protocol.FLAG_MORE_PENDING
import app.solstone.core.watch.courier.GarminSlv3Protocol.FLAG_SEG_END
import app.solstone.core.watch.courier.GarminSlv3Protocol.FLAG_SEG_START
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Where a phone starts when it has no memory of the watch, or an old one. Every slab meets a new spool,
 * as it does in the app, so each of these also holds across restarts.
 */
class GarminSpoolStartTest {
    private val root = Files.createTempDirectory("garmin-spool-start").toFile()
    private val dev = root.resolve("dev_7")
    private val sent = mutableListOf<DecodedBundle>()
    private var restOf: (ByteArray) -> GarminSlabSpool.Rest? = { GarminSlabSpool.Rest(120_700, 3_400, false, "rest:".toByteArray() + it) }

    @AfterTest
    fun clear() {
        root.deleteRecursively()
    }

    private fun slab(seq: Int, flags: Int = 0, clip: Int = 1, made: Int = GarminSlv3Protocol.MADE_WITH_OTHERS_WAITING, text: String = "<$seq>") =
        GarminSlv3Protocol.encodeSlv3(
            flags, clip, seq.toLong(), EPOCH + clip * 300L, -420, seq * 1_000L, text.toByteArray(), madeWith = made,
        )

    private fun old(seq: Int, flags: Int = 0, clip: Int = 1) = slab(seq, flags, clip, GarminSlv3Protocol.MADE_BEFORE_MARKS)

    private fun send(raw: ByteArray): GarminSlabSpool.SlabAction = GarminSlabSpool(root, { restOf(it) }) {
        sent += it
        GarminSlabSpool.CommitOutcome.Committed
    }.onSlab(7L, raw)

    private fun acks(vararg slabs: ByteArray) = slabs.map { send(it).ackSeq }
    private fun sounds() = sent.map { it.files.single().bytes.decodeToString() }
    private fun numbers(range: IntRange) = range.joinToString("") { "<$it>" }
    private fun held() = dev.walk().filter { it.name.startsWith("slab_") }.map { it.name.substring(5, 15).toInt() }.sorted().toList()

    @Test
    fun aPhoneWithNoMemoryStartsAtTheMark() {
        for (from in listOf(0, FLAG_BG_ORIGIN)) {
            clear()
            sent.clear()
            val first = send(slab(50, MARK or from))
            assertEquals(50, first.ackSeq)
            // In the open app only the slab that asks gets an answer. One from the background always does.
            assertEquals(from != 0, first.shouldAck)
            val last = send(slab(51, FLAG_SEG_END or FLAG_ACK_REQ or from))
            assertEquals(51, last.ackSeq)
            assertTrue(last.shouldAck)
            assertEquals(listOf(52L), acks(slab(52, WHOLE or MARK or from, clip = 2)))
            assertEquals(listOf("rest:<50><51>", "<52>"), sounds())
            // The rest begins 120.7 s into its clip and has a name of its own.
            assertEquals((EPOCH + 300 + 120) * 1_000, sent[0].header.startEpochMs)
            assertTrue(sent[0].header.segment.endsWith("_3"))
            assertEquals("garmin-7-${EPOCH + 420}-1", sent[0].header.bundleId)
            assertEquals((EPOCH + 600) * 1_000, sent[1].header.startEpochMs)
            assertEquals(emptyList(), held())
        }
    }

    @Test
    fun aWatchThatSaysIsNeverGuessedAt() {
        for (from in listOf(0, FLAG_BG_ORIGIN)) {
            clear()
            sent.clear()
            // 9, the end of clip 1, is missing. Clip 2 begins at 10, and the watch goes round and round.
            repeat(3) {
                val round = listOf(slab(10, FLAG_SEG_START or from, 2), slab(11, FLAG_SEG_END or from, 2), slab(12, WHOLE or FLAG_ACK_REQ or from, 3))
                for (raw in round) {
                    val answer = send(raw)
                    assertEquals(-1, answer.ackSeq)
                    assertFalse(answer.shouldAck)
                    assertNull(answer.rejectedReason)
                }
                assertTrue(send(round.last()).heldWithoutStart)
            }
            assertEquals(listOf(10, 11, 12), held())
            assertEquals(emptyList(), sounds())
            // It was only late.
            assertEquals(listOf(8L, 12L), acks(slab(8, FLAG_SEG_START or MARK or from), slab(9, FLAG_SEG_END or from)))
            assertEquals(listOf("<8><9>", "<10><11>", "<12>"), sounds())
        }
    }

    @Test
    fun anOlderWatchHasToComeRound() {
        // Joins at 3 of 0..7. 3 again is only one failed send.
        assertEquals(List(6) { -1L }, acks(old(3), old(3), old(4), old(5), old(6), old(7, FLAG_SEG_END or FLAG_ACK_REQ)))
        assertEquals(listOf(0L, 1L, 7L), acks(old(0, FLAG_SEG_START), old(1), old(2)))
        assertEquals(listOf(numbers(0..7)), sounds())
        clear()
        sent.clear()
        // Joins at 14 of 10..17, and the watch goes back to 10.
        val burst = (10..17).map { old(it, if (it == 10) FLAG_SEG_START else if (it == 17) WHOLE_END else 0) }
        assertEquals(List(12) { -1L }, acks(*(burst.drop(4) + burst).toTypedArray()))
        assertEquals(listOf(17L), acks(burst[0]))
        assertEquals(listOf(numbers(10..17)), sounds())
    }

    @Test
    fun aShortRecordingOnItsOwnIsAnswered() {
        val alone = WHOLE or FLAG_ACK_REQ
        // It was made with nothing waiting.
        assertEquals(listOf(40L), acks(slab(40, alone, made = GarminSlv3Protocol.MADE_WITH_NOTHING_WAITING)))
        assertEquals(listOf("<40>"), sounds())
        // For a phone that was away, too.
        assertEquals(listOf(60L), acks(slab(60, alone, 2, GarminSlv3Protocol.MADE_WITH_NOTHING_WAITING)))
        // One that was made behind another says nothing about that other one.
        assertEquals(listOf(60L), acks(slab(80, alone, 3)))
        clear()
        assertEquals(listOf(-1L, -1L), acks(slab(80, alone, 3), slab(80, alone, 3)))
        clear()
        sent.clear()
        assertEquals(listOf(-1L, 80L), acks(old(80, alone, 3), old(80, alone, 3)))
        assertEquals(listOf("<80>"), sounds())
        clear()
        assertEquals(listOf(-1L, 80L), acks(old(80, FLAG_SEG_START or FLAG_BG_ORIGIN), old(80, FLAG_SEG_START or FLAG_BG_ORIGIN)))
    }

    @Test
    fun aPhoneThatWasAwayMovesOnAndKeepsWhatItHas() {
        val before = (0..10).map { slab(it, if (it == 0) FLAG_SEG_START else 0) }.toTypedArray()
        assertEquals(10, acks(*before).last())
        assertEquals(listOf(10L, 10L), acks(slab(12), slab(13)))
        // The same clip goes on, with a hole in it.
        assertEquals(listOf(51L, 52L), acks(slab(51, MARK), slab(52, FLAG_SEG_END or FLAG_ACK_REQ)))
        assertEquals(listOf(numbers(0..10) + "<12><13><51><52>"), sounds())
        clear()
        sent.clear()
        acks(*before)
        acks(slab(12), slab(13))
        assertEquals(listOf(1_000L, 1_001L), acks(slab(1_000, FLAG_SEG_START or MARK, 9), slab(1_001, FLAG_SEG_END or FLAG_ACK_REQ, 9)))
        assertEquals(listOf(numbers(0..10) + "<12><13>", "<1000><1001>"), sounds())
        assertEquals(emptyList(), held())
    }

    @Test
    fun aMarkNeverTakesANumberBack() {
        val first = (0..5).map { slab(it, if (it == 0) FLAG_SEG_START else 0) }
        acks(*first.toTypedArray())
        assertEquals(listOf(5L, 6L), acks(slab(3, MARK), slab(6, MARK)))
        // The watch lost its place and sends everything again. A mark doesn't cut that short.
        assertEquals(listOf(0L, 0L, 1L, 2L, 4L, 5L, 6L), acks(first[0], slab(4, MARK), first[1], first[2], first[3], first[5], slab(6)))
        assertEquals(emptyList(), sounds())
    }

    @Test
    fun slabsFromBeforeTheWatchAppWasInstalledAgainAreNotTakenForNewOnes() {
        for (mark in listOf(0, 21, 40)) {
            clear()
            sent.clear()
            acks(*(1..40).map { slab(it, if (it == 1) FLAG_SEG_START else 0, clip = 5) }.toTypedArray())
            assertEquals(40, held().size)
            val new = send(slab(mark, FLAG_SEG_START or MARK or FLAG_BG_ORIGIN, clip = 6, text = "new"))
            assertEquals(mark.toLong(), new.ackSeq)
            assertEquals(listOf(numbers(1..40)), sounds())
            assertEquals(listOf(mark), held())
        }
        // Nor do they show that an older watch app went back to its first slab.
        clear()
        sent.clear()
        acks(*(40..47).map { old(it, clip = 5) }.toTypedArray())
        val new = old(3, FLAG_SEG_START, clip = 6)
        assertEquals(listOf(-1L, -1L, -1L, 4L), acks(new, new, old(4, clip = 6), new))
        assertEquals(listOf("rest:" + numbers(40..47)), sounds())
        assertEquals(listOf(3, 4), held())
    }

    @Test
    fun aSlabThatCannotBeKeptMovesNothing() {
        acks(slab(0, FLAG_SEG_START))
        val state = dev.resolve("state.properties").readBytes()
        val inTheWay = File(dev, "seg_%010d_%05d/slab_%010d.bin.tmp".format(EPOCH + 600, 2, 50))
        assertTrue(inTheWay.mkdirs())
        val refused = send(slab(50, MARK or FLAG_BG_ORIGIN, clip = 2))
        assertEquals("slab_write_failed", refused.rejectedReason)
        assertFalse(refused.shouldAck)
        assertEquals(0, refused.ackSeq)
        assertContentEquals(state, dev.resolve("state.properties").readBytes())
        assertTrue(inTheWay.delete())
        assertEquals(listOf(50L), acks(slab(50, MARK or FLAG_BG_ORIGIN, clip = 2)))
    }

    @Test
    fun whatCannotBePlayedIsKept() {
        restOf = { null }
        val name = "aside_seg_%010d_%05d".format(EPOCH + 300, 1)
        assertTrue(dev.resolve(name).mkdirs())
        val rest = listOf(slab(50, MARK), slab(51, FLAG_SEG_END or FLAG_ACK_REQ))
        assertEquals(listOf(50L, 51L, 52L), acks(rest[0], rest[1], slab(52, WHOLE or FLAG_ACK_REQ, clip = 2)))
        assertEquals(listOf("<52>"), sounds())
        val kept = dev.resolve("${name}_2").listFiles().orEmpty().sortedBy { it.name }
        assertEquals(2, kept.size)
        rest.zip(kept).forEach { (raw, file) -> assertContentEquals(raw, file.readBytes()) }
        // Only the longest part of a rest with a hole in it is sent, so all of it is kept as well.
        clear()
        sent.clear()
        restOf = { GarminSlabSpool.Rest(1_000, 1_000, false, it) }
        acks(slab(50, MARK), slab(80, MARK), slab(81, FLAG_SEG_END or FLAG_ACK_REQ))
        assertEquals(1, sent.size)
        assertEquals(3, dev.resolve(name).listFiles().orEmpty().size)
        // The app was killed before it could set the folder aside.
        assertTrue(dev.resolve(name).renameTo(dev.resolve(name.removePrefix("aside_"))))
        acks(slab(82, WHOLE or FLAG_ACK_REQ, clip = 2))
        assertEquals(3, dev.resolve(name).listFiles().orEmpty().size)
        // The numbers can have no hole when the sound does.
        for (leftOut in listOf(true, false)) {
            clear()
            restOf = { GarminSlabSpool.Rest(1_000, 1_000, leftOut, it) }
            acks(slab(50, MARK), slab(51, FLAG_SEG_END or FLAG_ACK_REQ))
            assertEquals(if (leftOut) listOf(50, 51) else emptyList(), held())
        }
    }

    private companion object {
        const val EPOCH = 1_797_200_000L
        const val MARK = FLAG_MORE_PENDING
        const val WHOLE = FLAG_SEG_START or FLAG_SEG_END
        const val WHOLE_END = FLAG_SEG_END or FLAG_ACK_REQ or FLAG_MORE_PENDING
    }
}
