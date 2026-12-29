// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.identity.atomicWriteOwnerOnly
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
import java.math.BigDecimal
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

private val STORE_ENVELOPE_VERSION = BigDecimal.valueOf(2L)

internal data class NoticeStoreState(
    val book: Map<*, *>? = null,
    val links: Boolean = false,
) {
    val scope: String get() = book?.get("pairing_scope") as? String ?: ""
    val generation: String get() = book?.get("generation") as? String ?: ""
    val feedRevision: BigDecimal get() = book?.get("feed_revision") as? BigDecimal ?: BigDecimal.ZERO
}

internal data class NoticeStoreUpdate<T>(
    val state: NoticeStoreState,
    val persist: Boolean,
    val result: T,
)

class NoticeStore(
    private val file: File,
    /** Hears the first failure of each stretch of failing saves. */
    private val onSaveFailed: (Exception) -> Unit = {},
) {
    private val lock = ReentrantLock()
    private var cached: NoticeStoreState? = null
    private var unsaved = false

    /**
     * Always returns the block's result, even when the file can't be written: the caller has banners
     * to clear either way. Memory keeps the new state and the next call tries the save again.
     */
    internal fun <T> withLock(block: (NoticeStoreState) -> NoticeStoreUpdate<T>): T = lock.withLock {
        val current = loadLocked()
        val update = block(current)
        cached = update.state
        if ((update.persist || unsaved) && update.state.book != null) {
            unsaved = try {
                saveLocked(update.state)
                false
            } catch (e: Exception) {
                if (!unsaved) onSaveFailed(e)
                true
            }
        }
        update.result
    }

    internal fun read(): NoticeStoreState = lock.withLock { loadLocked() }

    private fun loadLocked(): NoticeStoreState {
        cached?.let { return it }
        val loaded = readFile()
        cached = loaded
        return loaded
    }

    private fun saveLocked(state: NoticeStoreState) {
        file.parentFile?.mkdirs()
        val envelope = linkedMapOf<String, Any?>(
            "v" to STORE_ENVELOPE_VERSION,
            "links" to state.links,
            "book" to state.book,
        )
        atomicWriteOwnerOnly(file, (toJson(envelope) + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun readFile(): NoticeStoreState {
        if (!file.exists()) return NoticeStoreState()
        val parsed = try {
            parseEnvelope(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
        if (parsed == null) {
            runCatching { file.delete() }
            return NoticeStoreState()
        }
        return parsed
    }
}

private fun parseEnvelope(text: String): NoticeStoreState? {
    val root = parseJson(text) as? Map<*, *> ?: return null
    val version = root["v"] as? BigDecimal ?: return null
    if (version.compareTo(STORE_ENVELOPE_VERSION) != 0 || version.scale() > 0) return null
    val links = root["links"] as? Boolean ?: return null
    val book = root["book"] as? Map<*, *> ?: return null
    return NoticeStoreState(book = book, links = links)
}

internal fun jsonBooleanTrue(value: Any?): Boolean = value is Boolean && value
