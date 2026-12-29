// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

/*
 * A picked document belongs to the owner, who can change it at any time. These checks decide
 * whether it still holds only what this app wrote, before anything is added, truncated or deleted.
 */

private const val READ_BUFFER_BYTES = 1024 * 1024
private val NO_BYTES = ByteArray(0)

/** The document no longer holds what this app put there, so it is left alone. */
internal class ExportDocumentChanged : IOException("Export document changed")

internal fun requireExportSize(actual: Long?, expected: Long) {
    if (actual != expected) throw ExportDocumentChanged()
}

/** Size and last write time from the stored document's own descriptor. */
internal data class DocumentStamp(val size: Long, val modified: String)

/** How many bytes this app put at the start of a document, and their SHA-256. */
internal data class WrittenPrefix(val bytes: Long, val sha256: String) {
    companion object {
        val NONE = WrittenPrefix(0L, sha256().hex())
    }
}

/** A document found to hold nothing but this app's bytes. An empty one needs no [stamp]. */
internal class OwnedDocument(val size: Long, val stamp: DocumentStamp?)

/**
 * Reads the document back and compares its start with [written]. Null means it could not be read.
 * [onProven] sees each buffer as it is read, and may throw to stop.
 */
internal fun ExportDestination.holdsPrefix(
    written: WrittenPrefix,
    onProven: (ByteArray, Int) -> Unit = { _, _ -> },
): Boolean? {
    if (written.bytes == 0L) return true
    val input = runCatching { openReader() }.getOrNull() ?: return null
    try {
        val digest = sha256()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var left = written.bytes
        while (left > 0L) {
            val read = runCatching { input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()) }
                .getOrElse { return null }
            if (read < 0) return false
            digest.update(buffer, 0, read)
            onProven(buffer, read)
            left -= read
        }
        return digest.hex() == written.sha256
    } finally {
        runCatching { input.close() }
    }
}

/**
 * Checks, right before a write, that the document still holds exactly [expected]. An unmoved stamp
 * stands for the read that proved it. A moved or missing one means reading again, which takes a
 * while on a large document, so its size and stamp are checked again afterwards.
 */
internal fun ExportDestination.requireUnchanged(since: DocumentStamp?, expected: WrittenPrefix) {
    val before = stampOrNull()
    if (since != null && since.size == expected.bytes && before == since) return
    requireExportSize(currentSizeBytes(), expected.bytes)
    if (expected.bytes == 0L) return
    // A provider can give every descriptor a new write time, which then says nothing about a change.
    val dated = stampOrNull() == before
    when (holdsPrefix(expected)) {
        true -> Unit
        false -> throw ExportDocumentChanged()
        null -> throw IOException("Could not read the document back")
    }
    requireExportSize(currentSizeBytes(), expected.bytes)
    if (dated && stampOrNull() != before) throw IOException("The document changed while it was read back")
}

/**
 * Shows that the document is empty, or holds exactly [written] and at most a leading part of
 * [unfinished], the bytes whose write failed. Anything unreadable or undated is not ours to delete.
 */
internal fun ExportDestination.proveOwned(
    written: WrittenPrefix,
    unfinished: ByteArray = NO_BYTES,
): OwnedDocument? = runCatching {
    if (currentSizeBytes() == 0L) return OwnedDocument(0L, null)
    val stamp = stampOrNull() ?: return null
    val extra = stamp.size - written.bytes
    if (extra !in 0L..unfinished.size.toLong() || holdsPrefix(written) != true) return null
    val tail = openReader()?.use { input ->
        input.skipFully(written.bytes)
        input.holdsNext(unfinished, 0, extra.toInt()) && input.read() < 0
    }
    if (tail == true) OwnedDocument(stamp.size, stamp) else null
}.getOrNull()

/** Deletes the document unless it moved on since [owned] was established. */
internal fun ExportDestination.deleteIfUnchanged(owned: OwnedDocument) {
    val unchanged = if (owned.stamp == null) currentSizeBytes() == 0L else stampOrNull() == owned.stamp
    if (unchanged) deleteCreatedDocument()
}

/** SHA-256 and size of the whole stored document, or null when it can't be read back. */
internal fun ExportDestination.sha256AndSizeOrNull(): Pair<String, Long>? = runCatching {
    openReader()?.use { input ->
        val digest = sha256()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
            total += read
        }
        digest.hex() to total
    }
}.getOrNull()

internal fun InputStream.skipFully(bytes: Long) {
    var left = bytes
    while (left > 0L) {
        val skipped = skip(left)
        if (skipped > 0L) {
            left -= skipped
        } else {
            if (read() < 0) throw ExportDocumentChanged()
            left -= 1L
        }
    }
}

/** Whether the next [length] bytes of this stream equal [expected] from [offset]. */
internal fun InputStream.holdsNext(expected: ByteArray, offset: Int, length: Int): Boolean {
    val stored = ByteArray(length)
    var at = 0
    while (at < length) {
        val read = read(stored, at, length - at)
        if (read < 0) return false
        at += read
    }
    for (i in 0 until length) if (stored[i] != expected[offset + i]) return false
    return true
}

/**
 * Flushes, syncs and always closes a document writer, and throws what any of those failed with: a
 * provider can accept every byte and still fail to keep them.
 */
internal fun OutputStream.finishWriting() {
    var primaryError: Throwable? = null
    try {
        flush()
        if (this is FileOutputStream) {
            try {
                fd.sync()
            } catch (syncErr: Throwable) {
                val msg = syncErr.message?.lowercase(Locale.US) ?: ""
                if (isDiskSpaceError(syncErr) || "eio" in msg || "i/o error" in msg) throw syncErr
            }
        }
    } catch (e: Throwable) {
        primaryError = e
    } finally {
        try {
            close()
        } catch (closeErr: Throwable) {
            if (primaryError == null) primaryError = closeErr else primaryError.addSuppressed(closeErr)
        }
    }
    primaryError?.let { throw it }
}

internal fun isDiskSpaceError(t: Throwable): Boolean {
    var cur: Throwable? = t
    while (cur != null) {
        val msg = cur.message?.lowercase(Locale.US) ?: ""
        if ("enospc" in msg || "no space left" in msg || "edquot" in msg) return true
        cur = cur.cause
    }
    return false
}

internal fun sha256(): MessageDigest = MessageDigest.getInstance("SHA-256")

internal fun MessageDigest.hex(): String = digest().joinToString("") { "%02x".format(Locale.US, it) }
