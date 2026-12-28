// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PhoneProblemReportStoreTest {
    @Test
    fun savesLocallyAndKeepsOnlyTenNewestReports() {
        val directory = Files.createTempDirectory("phone-problem-reports").toFile()
        val store = PhoneProblemReportStore(directory)

        repeat(12) { index ->
            store.save("report-$index", Instant.parse("2026-09-19T00:00:${index.toString().padStart(2, '0')}Z"))
        }

        val reports = store.list()
        assertEquals(10, reports.size)
        assertTrue(reports.first().savedAt.contains("11Z"))
        assertTrue(reports.none { it.savedAt.contains("00Z") || it.savedAt.contains("01Z") })
    }

    @Test
    fun truncatesMultiByteUtf8SafelyAndWritesOwnerOnlyPermissions() {
        val directory = Files.createTempDirectory("phone-problem-reports-utf8").toFile()
        val store = PhoneProblemReportStore(directory)
        val maxBytes = 256_000
        val baseTime = Instant.parse("2026-09-19T01:00:00Z")
        var step = 0L

        fun decodeStrictUtf8(bytes: ByteArray): String =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()

        for ((ch, byteLen) in listOf("\u00e9" to 2, "\u2600" to 3, "\ud83c\udf19" to 4)) {
            for (splitOffset in 1 until byteLen) {
                val prefix = "a".repeat(maxBytes - splitOffset)
                val reports = store.save("${prefix}${ch}tail", baseTime.plusSeconds(step++))
                val savedPath = directory.resolve(reports.first().id).toPath()
                val bytes = Files.readAllBytes(savedPath)

                assertTrue(bytes.size <= maxBytes)
                assertEquals(prefix, decodeStrictUtf8(bytes))
                assertEquals(
                    setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                    Files.getPosixFilePermissions(savedPath),
                )
            }

            val exactPrefix = "a".repeat(maxBytes - byteLen)
            val exactReports = store.save("${exactPrefix}${ch}tail", baseTime.plusSeconds(step++))
            val exactPath = directory.resolve(exactReports.first().id).toPath()
            val exactBytes = Files.readAllBytes(exactPath)

            assertEquals(maxBytes, exactBytes.size)
            assertEquals("$exactPrefix$ch", decodeStrictUtf8(exactBytes))
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                Files.getPosixFilePermissions(exactPath),
            )
        }
    }
}
