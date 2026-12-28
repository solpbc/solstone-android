// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.diagnostics

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import java.nio.file.Files
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticEventSinkTest {
    @Test
    fun appendFlushesEachWriteForFreshReader() {
        val dir = Files.createTempDirectory("diag-flush")
        val sink = DiagnosticEventSink(dir, capBytes = 4_096, nowProvider = countingClock())

        sink.append("kind=test id=one")
        sink.append("kind=test id=two")

        val fresh = DiagnosticEventSink(dir, capBytes = 4_096, nowProvider = countingClock(10))
        assertEquals(
            listOf(
                "ts=1 kind=test id=one",
                "ts=2 kind=test id=two",
            ),
            fresh.readAll().trim().lines(),
        )
    }

    @Test
    fun appendNeverThrowsAndReportsDroppedGapOnNextSuccessfulWrite() {
        val dir = Files.createTempDirectory("diag-dropped")
        Files.createDirectory(dir.resolve("diag.log"))
        val sink = DiagnosticEventSink(dir, capBytes = 4_096, nowProvider = countingClock())

        sink.append("kind=test id=failed")
        Files.delete(dir.resolve("diag.log"))
        sink.append("kind=test id=recovered")

        val lines = sink.readAll().trim().lines()
        assertEquals("ts=2 kind=diag-dropped count=1", lines[0])
        assertEquals("ts=3 kind=test id=recovered", lines[1])
    }

    @Test
    fun appendIsThreadSafeAndKeepsLinesIntact() {
        val dir = Files.createTempDirectory("diag-threads")
        val sink = DiagnosticEventSink(dir, capBytes = 32_768, nowProvider = countingClock())
        val ids = (1..50).map { "id=$it" }

        val threads = ids.map { id ->
            thread {
                sink.append("kind=test $id")
            }
        }
        threads.forEach { it.join() }

        val payloads = sink.readAll().trim().lines().map { line ->
            line.substringAfter("kind=test ")
        }
        assertEquals(ids.toSet(), payloads.toSet())
        assertEquals(ids.size, payloads.size)
        assertTrue(payloads.all { it.startsWith("id=") })
    }

    @Test
    fun formatDiagEventsAreTightAndRedacted() {
        assertEquals("kind=fgs phase=create", formatDiagEvent(DiagEvent.FgsLifecycle(DiagEvent.FgsPhase.CREATE)))
        assertEquals(
            "kind=fgs phase=start startId=1 flags=0",
            formatDiagEvent(DiagEvent.FgsLifecycle(DiagEvent.FgsPhase.START, startId = 1, flags = 0)),
        )
        assertEquals(
            "kind=mem trim=15",
            formatDiagEvent(DiagEvent.MemoryPressure.Trim(level = 15)),
        )
        assertEquals("kind=mem low", formatDiagEvent(DiagEvent.MemoryPressure.Low))
        assertEquals(
            "kind=swipe key=24 action=EnsureObserving",
            formatDiagEvent(DiagEvent.Swipe(keyCode = 24, action = "EnsureObserving")),
        )
        assertEquals(
            "kind=state from=OFF to=ON reason=NONE",
            formatDiagEvent(
                DiagEvent.StateTransition(
                    from = SourceState.OFF,
                    to = SourceState.ON,
                    reason = ReasonCode.NONE,
                ),
            ),
        )
        assertEquals(
            "kind=caught site=poll type=IllegalStateException",
            formatDiagEvent(DiagEvent.CaughtException(site = "poll", type = "IllegalStateException")),
        )
        assertEquals(
            "kind=caught site=poll type=IllegalStateException code=7",
            formatDiagEvent(DiagEvent.CaughtException(site = "poll", type = "IllegalStateException", code = 7)),
        )
        assertEquals(
            "kind=capture-owner transition=resumed-acquired",
            formatDiagEvent(DiagEvent.CaptureOwner(DiagEvent.CaptureOwnerTransition.RESUMED_ACQUIRED)),
        )
        assertEquals(
            "kind=capture-owner transition=stopped-released",
            formatDiagEvent(DiagEvent.CaptureOwner(DiagEvent.CaptureOwnerTransition.STOPPED_RELEASED)),
        )
        assertEquals(
            "kind=capture-owner transition=screen-on-set",
            formatDiagEvent(DiagEvent.CaptureOwner(DiagEvent.CaptureOwnerTransition.SCREEN_ON_SET)),
        )
        assertEquals(
            "kind=capture-owner transition=screen-on-cleared",
            formatDiagEvent(DiagEvent.CaptureOwner(DiagEvent.CaptureOwnerTransition.SCREEN_ON_CLEARED)),
        )
        assertEquals(
            "kind=capture-owner transition=start-accepted",
            formatDiagEvent(DiagEvent.CaptureOwner(DiagEvent.CaptureOwnerTransition.START_ACCEPTED)),
        )
        assertEquals(
            "kind=capture-refused source=runtime-command reason=no-visible-owner",
            formatDiagEvent(
                DiagEvent.CaptureRefused(
                    DiagEvent.CaptureRefusalSource.RUNTIME_COMMAND,
                    DiagEvent.CaptureRefusalReason.NO_VISIBLE_OWNER,
                ),
            ),
        )
        assertEquals(
            "kind=capture-refused source=fgs-rehydrate reason=camera-permission-missing",
            formatDiagEvent(
                DiagEvent.CaptureRefused(
                    DiagEvent.CaptureRefusalSource.FGS_REHYDRATE,
                    DiagEvent.CaptureRefusalReason.CAMERA_PERMISSION_MISSING,
                ),
            ),
        )
        assertEquals(
            "kind=capture-refused source=poll reason=mic-permission-missing",
            formatDiagEvent(
                DiagEvent.CaptureRefused(
                    DiagEvent.CaptureRefusalSource.POLL,
                    DiagEvent.CaptureRefusalReason.MIC_PERMISSION_MISSING,
                ),
            ),
        )
        assertEquals(
            "kind=capture-refused source=swipe reason=no-visible-owner",
            formatDiagEvent(
                DiagEvent.CaptureRefused(
                    DiagEvent.CaptureRefusalSource.SWIPE,
                    DiagEvent.CaptureRefusalReason.NO_VISIBLE_OWNER,
                ),
            ),
        )
        assertEquals(
            "kind=capture-refused source=other reason=no-visible-owner",
            formatDiagEvent(
                DiagEvent.CaptureRefused(
                    DiagEvent.CaptureRefusalSource.OTHER,
                    DiagEvent.CaptureRefusalReason.NO_VISIBLE_OWNER,
                ),
            ),
        )
        assertEquals(
            "kind=journal-browser class=admission outcome=rejected",
            formatDiagEvent(DiagEvent.JournalBrowser(eventClass = "admission", outcome = "rejected")),
        )
        assertEquals(
            "kind=loss source=audio reason=uncommitted window material=rec-1",
            formatDiagEvent(DiagEvent.GapRow("loss", "audio", "uncommitted window", "rec-1")),
        )
        val withPath = formatDiagEvent(
            DiagEvent.GapRow("diagnostic", "spool", "delivered", "segment"),
        )
        assertEquals("kind=diagnostic source=spool reason=delivered material=segment", withPath)
        assertFalse(withPath.contains("/"))
        assertEquals(
            "kind=journal-browser class=proxy outcome=ok",
            formatDiagEvent(DiagEvent.JournalBrowser(eventClass = "proxy", outcome = "ok")),
        )

        val exception = RuntimeException("https://go.solstone.app/p#ticket-token-cert-----BEGIN PRIVATE KEY-----")
        val formatted = formatDiagEvent(
            DiagEvent.CaughtException(
                site = "poll",
                type = exception.javaClass.simpleName,
            ),
        )
        assertEquals("kind=caught site=poll type=RuntimeException", formatted)
        listOf("go.solstone.app/p#", "token", "ticket", "cert", "BEGIN", "PRIVATE KEY").forEach {
            assertFalse(formatted.contains(it), "formatter leaked $it in $formatted")
        }
    }

    @Test
    fun rotationKeepsTwoFilesNewestLinesAndTruncatesOversizeEvents() {
        val dir = Files.createTempDirectory("diag-rotation")
        val sink = DiagnosticEventSink(dir, capBytes = 90, nowProvider = countingClock())

        repeat(10) { index ->
            sink.append("kind=test id=$index padding=abcdefghijklmnop")
        }

        val files = Files.list(dir).use { stream -> stream.map { it.fileName.toString() }.toList() }
        assertTrue(files.all { it in setOf("diag.log", "diag.log.1") })
        val totalBytes = files.sumOf { Files.size(dir.resolve(it)) }
        assertTrue(totalBytes <= 180, "totalBytes=$totalBytes")
        assertTrue(Files.readString(dir.resolve("diag.log")).contains("id=9"))
        assertTrue(sink.readAll().lines().filter { it.isNotBlank() }.all { it.startsWith("ts=") })

        val smallDir = Files.createTempDirectory("diag-oversize")
        val small = DiagnosticEventSink(smallDir, capBytes = 64, nowProvider = { 1L })
        small.append("kind=test payload=${"x".repeat(200)}")
        assertTrue(Files.size(smallDir.resolve("diag.log")) <= 64)
        assertTrue(small.readAll().endsWith("\n"))
    }

    @Test
    fun readAllHandlesMovedPreviousWithoutActiveFile() {
        val dir = Files.createTempDirectory("diag-moved")
        Files.writeString(dir.resolve("diag.log.1"), "ts=1 kind=test id=previous\n")
        val sink = DiagnosticEventSink(dir, capBytes = 4_096, nowProvider = { 2L })

        assertEquals("ts=1 kind=test id=previous\n", sink.readAll())
    }

    @Test
    fun typedReadDistinguishesCompletePartialAndUnreadable() {
        val completeDir = Files.createTempDirectory("diag-complete")
        val complete = DiagnosticEventSink(completeDir, capBytes = 4_096, nowProvider = { 1L })
        complete.append("kind=test id=complete")
        assertTrue(complete.readResult() is DiagnosticLogRead.Complete)

        val partialDir = Files.createTempDirectory("diag-partial")
        val partial = DiagnosticEventSink(partialDir, capBytes = 4_096, nowProvider = { 2L })
        partial.append("kind=test id=partial")
        Files.createDirectory(partialDir.resolve("diag.log.1"))
        val partialRead = partial.readResult()
        assertTrue(partialRead is DiagnosticLogRead.Partial)
        assertTrue((partialRead as DiagnosticLogRead.Partial).content.contains("id=partial"))

        val unreadableDir = Files.createTempDirectory("diag-unreadable")
        Files.createDirectory(unreadableDir.resolve("diag.log"))
        Files.createDirectory(unreadableDir.resolve("diag.log.1"))
        val unreadable = DiagnosticEventSink(unreadableDir, capBytes = 4_096, nowProvider = { 3L })
        assertEquals(DiagnosticLogRead.Unreadable, unreadable.readResult())
    }

    @Test
    fun readsValidUtf8ExactlyAndTreatsMalformedBytesAsUnreadable() {
        val validDir = Files.createTempDirectory("diag-utf8-valid")
        val text = "ts=1 kind=test note=caf\u00e9 \u2600 \ud83c\udf19\n"
        Files.write(validDir.resolve("diag.log"), text.toByteArray(Charsets.UTF_8))
        val valid = DiagnosticEventSink(validDir, capBytes = 4_096, nowProvider = { 1L })
        assertEquals(DiagnosticLogRead.Complete(text), valid.readResult())

        // 0xC3 opens a two-byte sequence and 0x28 cannot continue it.
        val malformed = "ts=2 kind=test note=".toByteArray(Charsets.UTF_8) + byteArrayOf(0xC3.toByte(), 0x28) +
            "\n".toByteArray(Charsets.UTF_8)

        val malformedDir = Files.createTempDirectory("diag-utf8-malformed")
        Files.write(malformedDir.resolve("diag.log"), malformed)
        val unreadable = DiagnosticEventSink(malformedDir, capBytes = 4_096, nowProvider = { 2L })
        assertEquals(DiagnosticLogRead.Unreadable, unreadable.readResult())

        val partialDir = Files.createTempDirectory("diag-utf8-partial")
        Files.write(partialDir.resolve("diag.log.1"), text.toByteArray(Charsets.UTF_8))
        Files.write(partialDir.resolve("diag.log"), malformed)
        val partial = DiagnosticEventSink(partialDir, capBytes = 4_096, nowProvider = { 3L })
        assertEquals(DiagnosticLogRead.Partial(text), partial.readResult())
    }

    @Test
    fun truncatesMultiByteUtf8OnCharacterBoundarySoLogStaysReadable() {
        val linePrefix = "kind=test note="
        val fullPrefix = "ts=1 $linePrefix"
        val fullPrefixBytes = fullPrefix.toByteArray(Charsets.UTF_8).size

        for ((ch, byteLen) in listOf("\u00e9" to 2, "\u2600" to 3, "\ud83c\udf19" to 4)) {
            for (splitOffset in 1 until byteLen) {
                val capBytes = (fullPrefixBytes + splitOffset + 1).toLong()
                val dir = Files.createTempDirectory("diag-utf8-split-$byteLen-$splitOffset")
                val sink = DiagnosticEventSink(dir, capBytes = capBytes, nowProvider = { 1L })
                sink.append("$linePrefix${ch}tail")

                assertTrue(Files.size(dir.resolve("diag.log")) <= capBytes)
                assertEquals(DiagnosticLogRead.Complete("$fullPrefix\n"), sink.readResult())
            }

            val exactCap = (fullPrefixBytes + byteLen + 1).toLong()
            val exactDir = Files.createTempDirectory("diag-utf8-exact-$byteLen")
            val exactSink = DiagnosticEventSink(exactDir, capBytes = exactCap, nowProvider = { 1L })
            exactSink.append("$linePrefix${ch}tail")

            assertTrue(Files.size(exactDir.resolve("diag.log")) <= exactCap)
            assertEquals(DiagnosticLogRead.Complete("$fullPrefix$ch\n"), exactSink.readResult())
        }

        assertEquals(0, encodeUtf8Truncated("\ud83c\udf19", 2).size)
        assertEquals(0, encodeUtf8Truncated("abc", 0).size)
    }

    private fun countingClock(start: Long = 1): () -> Long {
        var current = start
        return { current++ }
    }
}
