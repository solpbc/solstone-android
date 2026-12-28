// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.diagnostics.encodeUtf8Truncated
import app.solstone.core.identity.atomicWriteOwnerOnly
import java.io.File
import java.nio.file.Files
import java.time.Instant

internal data class PhoneProblemReport(
    val id: String,
    val savedAt: String,
)

/** Local, bounded reports the owner explicitly saves from the device pane. */
internal class PhoneProblemReportStore(private val directory: File) {
    fun list(): List<PhoneProblemReport> =
        allReports()
            .take(MAX_REPORTS)

    private fun allReports(): List<PhoneProblemReport> =
        directory.listFiles { file -> file.isFile && file.name.endsWith(".txt") }
            .orEmpty()
            .sortedByDescending(File::getName)
            .map { file ->
                PhoneProblemReport(
                    id = file.name,
                    savedAt = file.name.removePrefix("report-").removeSuffix(".txt").replace('_', ':'),
                )
            }

    fun save(body: String, now: Instant = Instant.now()): List<PhoneProblemReport> {
        val stamp = now.toString().replace(':', '_')
        val target = directory.resolve("report-$stamp.txt")
        atomicWriteOwnerOnly(target, encodeUtf8Truncated(body, MAX_REPORT_BYTES))
        allReports().drop(MAX_REPORTS).forEach { report ->
            runCatching { Files.deleteIfExists(directory.resolve(report.id).toPath()) }
        }
        return list()
    }

    private companion object {
        const val MAX_REPORTS = 10
        const val MAX_REPORT_BYTES = 256_000
    }
}
