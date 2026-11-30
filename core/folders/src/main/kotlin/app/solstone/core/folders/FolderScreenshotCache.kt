// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import java.io.File
import java.io.FileOutputStream
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * Cached screenshot verdict for one SAF document at a specific size and modification time.
 * Holds pure file facts only — zero journal identity or pairing state.
 */
data class ScreenshotCacheEntry(
    val documentId: String,
    val sizeBytes: Long,
    val modifiedMs: Long,
    val isScreenshot: Boolean,
)

/**
 * Durable per-tree cache of screenshot-detection verdicts keyed by `(treeUri, documentId)` and
 * validated against `(sizeBytes, modifiedMs)`.
 *
 * A skipped or unreadable image is never stored here: absence means unknown, never "no".
 * Writes atomically to disk only when entries change, and checkpoints periodically during large
 * initial scans so partial progress survives cancellation.
 */
class FolderScreenshotCache(
    private val file: File? = null,
    private val flushBatchSize: Int = DEFAULT_FLUSH_BATCH_SIZE,
) {
    private val byTree: MutableMap<String, MutableMap<String, ScreenshotCacheEntry>> = LinkedHashMap()
    private var dirty: Boolean = false
    private var unsavedUpdates: Int = 0

    init {
        val initial = file
        if (initial != null && initial.isFile) {
            val text = runCatching { initial.readText(Charsets.UTF_8) }.getOrNull()
            if (text != null) {
                parseInto(text, byTree)
            }
        }
    }

    @Synchronized
    fun lookup(treeUri: String, documentId: String, sizeBytes: Long, modifiedMs: Long): Boolean? {
        val entry = byTree[treeUri]?.get(documentId) ?: return null
        return if (entry.sizeBytes == sizeBytes && entry.modifiedMs == modifiedMs) entry.isScreenshot else null
    }

    @Synchronized
    fun put(
        treeUri: String,
        documentId: String,
        sizeBytes: Long,
        modifiedMs: Long,
        isScreenshot: Boolean,
    ) {
        val treeMap = byTree.getOrPut(treeUri) { LinkedHashMap() }
        val next = ScreenshotCacheEntry(documentId, sizeBytes, modifiedMs, isScreenshot)
        if (treeMap[documentId] == next) return
        treeMap[documentId] = next
        dirty = true
        unsavedUpdates++
        if (flushBatchSize > 0 && unsavedUpdates >= flushBatchSize) {
            flush()
        }
    }

    /**
     * Prunes entries for [treeUri] whose document ID is no longer present in [liveDocumentIds].
     * Call only after a complete directory walk. Returns `true` if any entry was removed.
     */
    @Synchronized
    fun retainForTree(treeUri: String, liveDocumentIds: Set<String>): Boolean {
        val treeMap = byTree[treeUri] ?: return false
        val before = treeMap.size
        treeMap.keys.retainAll(liveDocumentIds)
        if (treeMap.isEmpty()) {
            byTree.remove(treeUri)
        }
        val removed = treeMap.size != before
        if (removed) dirty = true
        return removed
    }

    /** Drops all cached verdicts for a removed folder tree. Returns `true` if any existed. */
    @Synchronized
    fun forgetTree(treeUri: String): Boolean {
        val removed = byTree.remove(treeUri) != null
        if (removed) dirty = true
        return removed
    }

    /** Atomically persists pending changes; no-ops with zero disk I/O when nothing changed. */
    @Synchronized
    fun flush(): Boolean {
        if (!dirty) return true
        val target = file ?: run {
            dirty = false
            unsavedUpdates = 0
            return true
        }
        unsavedUpdates = 0
        val ok = writeAtomically(target, encode(byTree))
        if (ok) {
            dirty = false
        }
        return ok
    }

    @Synchronized
    fun size(): Int = byTree.values.sumOf { it.size }

    companion object {
        private const val FORMAT_VERSION = "v1"
        private const val DEFAULT_FLUSH_BATCH_SIZE = 256

        internal fun encode(byTree: Map<String, Map<String, ScreenshotCacheEntry>>): String = buildString {
            appendLine(FORMAT_VERSION)
            for ((treeUri, entries) in byTree) {
                val encTree = enc(treeUri)
                for (entry in entries.values) {
                    val verdict = if (entry.isScreenshot) "1" else "0"
                    appendLine("$encTree\t${enc(entry.documentId)}\t${entry.sizeBytes}\t${entry.modifiedMs}\t$verdict")
                }
            }
        }

        internal fun parseInto(
            text: String,
            dest: MutableMap<String, MutableMap<String, ScreenshotCacheEntry>>,
        ) {
            val lines = text.lineSequence().iterator()
            if (!lines.hasNext()) return
            if (lines.next().trim() != FORMAT_VERSION) return
            while (lines.hasNext()) {
                val line = lines.next()
                if (line.isEmpty()) continue
                val parts = line.split('\t')
                if (parts.size != 5) continue
                val treeUri = runCatching { dec(parts[0]) }.getOrNull() ?: continue
                val docId = runCatching { dec(parts[1]) }.getOrNull() ?: continue
                val size = parts[2].toLongOrNull()?.takeIf { it >= 0L } ?: continue
                val modifiedMs = parts[3].toLongOrNull() ?: continue
                val isShot = when (parts[4]) {
                    "1" -> true
                    "0" -> false
                    else -> continue
                }
                dest.getOrPut(treeUri) { LinkedHashMap() }[docId] =
                    ScreenshotCacheEntry(docId, size, modifiedMs, isShot)
            }
        }

        private fun writeAtomically(file: File, text: String): Boolean = runCatching {
            val parent = file.parentFile
            if (parent != null && !parent.exists()) {
                parent.mkdirs()
            }
            val tmp = File(parent, "${file.name}.tmp")
            val bytes = text.toByteArray(Charsets.UTF_8)
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.fd.sync()
                }
                tmp.setReadable(false, false)
                tmp.setReadable(true, true)
                tmp.setWritable(false, false)
                tmp.setWritable(true, true)
                if (!tmp.renameTo(file)) {
                    if (file.exists()) file.delete()
                    if (!tmp.renameTo(file)) {
                        error("failed to atomically replace ${file.name}")
                    }
                }
            } catch (t: Throwable) {
                tmp.delete()
                throw t
            }
            true
        }.getOrDefault(false)

        private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

        private fun dec(value: String): String = URLDecoder.decode(value, "UTF-8")
    }
}
