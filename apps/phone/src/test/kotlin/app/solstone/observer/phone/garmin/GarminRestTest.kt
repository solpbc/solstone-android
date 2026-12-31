// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.watch.courier.DecodedBundle
import app.solstone.core.watch.courier.GarminSlabSpool
import app.solstone.core.watch.courier.GarminSlv3Protocol
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The end of a clip whose start went to another phone, from slabs to what the journal gets. */
class GarminRestTest {
    private val root = createTempDirectory("garmin-rest").toFile()
    private val sent = mutableListOf<DecodedBundle>()

    /** Four seconds of made-up sound. */
    private val clip = File("../../core/observer/src/test/resources/glow/garmin/clip-0.opus").readBytes()
    private val pages = (0..clip.size - 4).filter { clip.decodeToString(it, it + 4) == "OggS" }

    @AfterTest fun clean() { root.deleteRecursively() }

    /** Sends [sound] as the end of a clip, numbered from 50 without a gap. */
    private fun send(sound: ByteArray) {
        val parts = sound.toList().chunked(700)
        parts.forEachIndexed { n, part ->
            val flags = when (n) {
                0 -> GarminSlv3Protocol.FLAG_MORE_PENDING
                parts.lastIndex -> GarminSlv3Protocol.FLAG_SEG_END or GarminSlv3Protocol.FLAG_ACK_REQ
                else -> 0
            }
            val raw = GarminSlv3Protocol.encodeSlv3(flags, 1, 50L + n, EPOCH, 0, 4_000L, part.toByteArray(), madeWith = 1)
            val action = GarminSlabSpool(root, ::playableGarminRest) { sent += it; GarminSlabSpool.CommitOutcome.Committed }.onSlab(7L, raw)
            assertEquals(50L + n, action.ackSeq)
        }
    }

    private fun aside() = root.walk().filter { it.isDirectory && it.name.startsWith("aside_") }.toList()

    @Test fun theEndOfAClipReachesTheJournalWithoutItsStart() {
        val cut = pages[pages.size / 2] + 40
        send(clip.copyOfRange(cut, clip.size))
        val rest = assertNotNull(playableGarminRest(clip.copyOfRange(cut, clip.size)))
        assertTrue(rest.skippedMs in 1_000..3_100, "skipped ${rest.skippedMs}")
        assertTrue(rest.skippedMs + rest.lengthMs in 3_900..4_100, "ends at ${rest.skippedMs + rest.lengthMs}")
        val file = sent.single().files.single()
        assertEquals("OggS", file.bytes.copyOf(4).decodeToString())
        assertContentEquals(rest.audio, file.bytes)
        assertEquals((EPOCH + rest.skippedMs / 1_000) * 1_000, sent.single().header.startEpochMs)
        assertEquals(emptyList(), aside())
    }

    @Test fun soundThatIsLeftOutIsKept() {
        // The watch dropped a page here, between two whole ones, and numbered its slabs without a gap.
        val hole = pages.size - 2
        val received = clip.copyOfRange(pages[2] + 40, pages[hole]) + clip.copyOfRange(pages[hole + 1], clip.size)
        send(received)
        assertEquals(1, sent.size)
        val kept = aside().single().listFiles().orEmpty().sortedBy { it.name }
        assertContentEquals(received, kept.map { assertNotNull(GarminSlv3Protocol.parseSlv3(it.readBytes())).payload }.reduce(ByteArray::plus))
    }

    @Test fun whatIsNoSoundIsNoClip() {
        assertNull(playableGarminRest("no sound in here".toByteArray()))
        assertNull(playableGarminRest(ByteArray(0)))
    }

    private companion object {
        const val EPOCH = 1_797_200_000L
    }
}
