// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.screenshots

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class KnownFilesTest {
    private val photo = KnownFile("primary:DCIM/Camera/a b.jpg", 1_219_663L, 1_700L, KnownVerdict.NotScreenshot)
    private val shot = KnownFile("primary:Pictures/Screenshots/s.png", 158_258L, 1_800L, KnownVerdict.InJournal)

    @Test
    fun aKnownFileRoundTrips() {
        assertEquals(mapOf(photo.documentId to photo, shot.documentId to shot), decodeKnown(encodeKnown(listOf(photo, shot))))
    }

    @Test
    fun aVerdictThatNamedAJournalIsReadAgain() {
        val legacy = "primary%3APictures%2FScreenshots%2Fs.png\t158258\t1800\tin\tjournal%20one\n" +
            "primary%3ADCIM%2FCamera%2Fa%20b.jpg\t1219663\t1700\tnot\n"
        assertEquals(mapOf(photo.documentId to photo), decodeKnown(legacy))
    }

    @Test
    fun aVerdictHoldsOnlyWhileTheSizeAndChangeTimeDoNotMove() {
        assertEquals(KnownVerdict.NotScreenshot, knownVerdict(photo, 1_219_663L, 1_700L))
        assertNull(knownVerdict(photo, 1_219_664L, 1_700L), "rewritten: read it again")
        assertNull(knownVerdict(photo, 1_219_663L, 1_701L), "touched: read it again")
        assertNull(knownVerdict(photo, null, 1_700L), "a provider that reports no size is always read")
        assertNull(knownVerdict(null, 1L, 1L))
    }

    @Test
    fun headerVerdictRoundTripsAndCorruptLinesFailClosedWithoutDroppingValidEntries() {
        val hdrValid = KnownFile(
            "primary:Pictures/Screenshots/a.png",
            12_345L,
            1_900L,
            KnownVerdict.Header(ShotKind.PNG, "2026:11:03 14:32:07", "-07:00", null),
        )
        val hdrRefused = KnownFile(
            "primary:Pictures/Screenshots/big.webp",
            70_000_000L,
            2_000L,
            KnownVerdict.Header(ShotKind.WEBP, null, null, ShotEnd.REFUSED_SIZE),
        )
        val hdrUnread = KnownFile(
            "primary:Pictures/Screenshots/bad.jpg",
            5_000L,
            2_100L,
            KnownVerdict.Header(ShotKind.JPEG, "2026:11:03 15:00:00", "+05:30", ShotEnd.UNREADABLE),
        )
        val all = listOf(photo, shot, hdrValid, hdrRefused, hdrUnread)
        assertEquals(all.associateBy { it.documentId }, decodeKnown(encodeKnown(all)))

        // Mix literal pre-change lines, valid hdr lines, and malformed/corrupt lines
        val mixed = buildString {
            // Literal pre-change formats: not, in, legacy 5-col in
            appendLine("primary%3ADCIM%2FCamera%2Fa%20b.jpg\t1219663\t1700\tnot")
            appendLine("primary%3APictures%2FScreenshots%2Fs.png\t158258\t1800\tin")
            appendLine("primary%3APictures%2FScreenshots%2Flegacy.png\t100\t1800\tin\told-journal")
            // Valid hdr
            appendLine("primary%3APictures%2FScreenshots%2Fa.png\t12345\t1900\thdr\tPNG\t2026%3A11%3A03%2014%3A32%3A07\t-07%3A00\t")
            // Corrupt: bad % escape in id
            appendLine("bad%ZZid\t100\t200\tnot")
            // Corrupt: bad % escape in localDateTime
            appendLine("primary%3Abad-ldt.png\t100\t200\thdr\tPNG\t2026%ZZ01\t\t")
            // Corrupt: unknown ShotKind
            appendLine("primary%3Abad-kind.png\t100\t200\thdr\tHEIC\t\t\t")
            // Corrupt: 7-col hdr (truncated)
            appendLine("primary%3Ashort.png\t100\t200\thdr\tPNG\t\t")
            // Corrupt: 9-col hdr (extra tab)
            appendLine("primary%3Along.png\t100\t200\thdr\tPNG\t\t\t\textra")
            // Corrupt: non-empty invalid ShotEnd must NEVER decode as null/sendable!
            appendLine("primary%3Abad-end.png\t100\t200\thdr\tPNG\t2026%3A11%3A03%2014%3A32%3A07\t\tFUTURE_REFUSAL")
        }
        val decoded = decodeKnown(mixed)
        assertEquals(
            mapOf(
                photo.documentId to photo,
                shot.documentId to shot,
                hdrValid.documentId to hdrValid,
            ),
            decoded,
        )
    }
}
