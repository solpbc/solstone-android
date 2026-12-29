// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.UUID

internal const val IMPORT_CAPTION_FILE = "caption.txt"
internal const val IMPORT_CAPTURED_AT_FILE = "captured_at.txt"

private val ITEM_SIDECAR_FILES = listOf(
    IMPORT_CAPTION_FILE,
    IMPORT_CAPTURED_AT_FILE,
    IMPORT_AREA_FILE,
    IMPORT_CONTEXT_FILE,
)

private const val EXPIRED_UPLOAD_RESETS_FILE = "expired-upload-resets.v1"
private const val RECENT_RECEIPT_OUTCOMES_FILE = "recent-receipt-outcomes.v1"
private const val MAX_ROOT_SIDECAR_BYTES = 64 * 1024L
private const val MAX_CAPTION_BYTES = 1024 * 1024L

internal data class PersistedReceiptOutcome(
    val importId: String,
    val outcome: ImportRecentReceiptOutcome,
)

internal fun fsyncItemSidecars(stagingDir: Path, fsync: (Path) -> Unit) {
    for (sidecar in ITEM_SIDECAR_FILES) {
        val sidecarPath = stagingDir.resolve(sidecar)
        if (Files.isRegularFile(sidecarPath, NOFOLLOW_LINKS)) {
            fsync(sidecarPath)
        }
    }
}

internal fun hasCaptionSidecar(root: Path, id: String): Boolean =
    hasCaptionSidecarInDir(root.resolve(id))

internal fun hasCaptionSidecarInDir(itemDir: Path): Boolean =
    Files.exists(itemDir.resolve(IMPORT_CAPTION_FILE), NOFOLLOW_LINKS)

internal fun readTextSidecar(itemDir: Path, name: String, maxBytes: Int): String? {
    val path = itemDir.resolve(name)
    return try {
        if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= maxBytes) {
            String(Files.readAllBytes(path), Charsets.UTF_8).takeIf { it.isNotEmpty() }
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }
}

internal fun readCaptionSidecar(itemDir: Path): String? {
    val captionPath = itemDir.resolve(IMPORT_CAPTION_FILE)
    return try {
        if (Files.isRegularFile(captionPath, NOFOLLOW_LINKS) && Files.size(captionPath) <= MAX_CAPTION_BYTES) {
            String(Files.readAllBytes(captionPath), Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
    } catch (_: Exception) {
        null
    }
}

internal fun readExpiredUploadResetSidecar(root: Path): Map<String, Int> {
    val raw = readRootSidecarText(root, EXPIRED_UPLOAD_RESETS_FILE) ?: return emptyMap()
    val result = LinkedHashMap<String, Int>()
    for (line in raw.lineSequence()) {
        if (line.isBlank()) continue
        val parts = line.split('\t')
        if (parts.size != 2) continue
        val itemId = parts[0]
        val count = parts[1].toIntOrNull() ?: continue
        if (itemId.isNotEmpty() && count > 0) result[itemId] = count
    }
    return result
}

internal fun writeExpiredUploadResetSidecar(root: Path, counts: Map<String, Int>): Boolean {
    if (counts.isEmpty()) {
        return writeAtomicSidecarText(root, EXPIRED_UPLOAD_RESETS_FILE, "")
    }
    val payload = buildString {
        for ((itemId, count) in counts) {
            if (count <= 0 || itemId.any { it == '\t' || it == '\n' || it == '\r' }) continue
            append(itemId).append('\t').append(count).append('\n')
        }
    }
    return writeAtomicSidecarText(root, EXPIRED_UPLOAD_RESETS_FILE, payload)
}

internal fun readRecentOutcomeSidecar(root: Path): Map<Pair<String, String>, PersistedReceiptOutcome> {
    val raw = readRootSidecarText(root, RECENT_RECEIPT_OUTCOMES_FILE) ?: return emptyMap()
    val parsed = linkedMapOf<Pair<String, String>, PersistedReceiptOutcome>()
    for (line in raw.lineSequence()) {
        if (line.isBlank()) continue
        val parts = line.split('\t')
        if (parts.size != 4) return emptyMap()
        val (inst, receiptId, importId, outcomeName) = parts
        if (inst.isEmpty() || receiptId.isEmpty() || !isValidAsciiImportId(importId)) return emptyMap()
        val outcome = when (outcomeName) {
            "COMPLETED" -> ImportRecentReceiptOutcome.COMPLETED
            "FAILED" -> ImportRecentReceiptOutcome.FAILED
            else -> return emptyMap()
        }
        parsed[inst to receiptId] = PersistedReceiptOutcome(importId = importId, outcome = outcome)
    }
    return parsed
}

internal fun writeRecentOutcomeSidecar(
    root: Path,
    entries: Map<Pair<String, String>, PersistedReceiptOutcome>,
) {
    if (entries.isEmpty()) {
        writeAtomicSidecarText(root, RECENT_RECEIPT_OUTCOMES_FILE, "")
        return
    }
    val payload = buildString {
        for ((key, entry) in entries) {
            val (inst, receiptId) = key
            if (inst.any { it == '\t' || it == '\n' || it == '\r' } ||
                receiptId.any { it == '\t' || it == '\n' || it == '\r' } ||
                !isValidAsciiImportId(entry.importId) ||
                entry.outcome == ImportRecentReceiptOutcome.ARRIVED
            ) {
                continue
            }
            append(inst).append('\t')
                .append(receiptId).append('\t')
                .append(entry.importId).append('\t')
                .append(entry.outcome.name).append('\n')
        }
    }
    writeAtomicSidecarText(root, RECENT_RECEIPT_OUTCOMES_FILE, payload)
}

private fun readRootSidecarText(root: Path, filename: String): String? {
    val path = root.resolve(filename)
    return try {
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > MAX_ROOT_SIDECAR_BYTES) {
            null
        } else {
            String(Files.readAllBytes(path), Charsets.UTF_8)
        }
    } catch (_: Exception) {
        null
    }
}

private fun writeAtomicSidecarText(root: Path, filename: String, payload: String): Boolean {
    val path = root.resolve(filename)
    if (payload.isEmpty()) {
        return runCatching { Files.deleteIfExists(path); true }.getOrDefault(false)
    }
    val tmp = root.resolve("$filename.tmp.${UUID.randomUUID()}")
    return try {
        Files.createDirectories(root)
        Files.write(
            tmp,
            payload.toByteArray(Charsets.UTF_8),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
        try {
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: Exception) {
        runCatching { Files.deleteIfExists(tmp) }
        false
    }
}
