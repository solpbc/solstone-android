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

internal const val NOTICE_SETTLED_KEEP = 64

internal data class NoticeRef(
    val id: String,
    val revision: Long?,
    val settled: Boolean,
    val outstanding: Boolean,
    val tag: String,
    val order: Long,
)

internal data class NoticeMemory(
    val scope: String = "",
    val generation: String? = null,
    val since: Long = 0,
    val links: Boolean = false,
    val items: Map<String, NoticeRef> = emptyMap(),
)

class NoticeStore(private val file: File) {
    private val lock = ReentrantLock()
    private var cached: NoticeMemory? = null

    internal fun <T> edit(block: (NoticeMemory) -> Pair<NoticeMemory, T>): T = lock.withLock {
        val current = loadLocked()
        val (next, result) = block(current)
        if (next != current) saveLocked(next)
        result
    }

    internal fun read(): NoticeMemory = lock.withLock { loadLocked() }

    private fun loadLocked(): NoticeMemory {
        cached?.let { return it }
        val loaded = readFile()
        cached = loaded
        return loaded
    }

    private fun saveLocked(memory: NoticeMemory) {
        val kept = evictSettled(memory)
        cached = kept
        file.parentFile?.mkdirs()
        atomicWriteOwnerOnly(file, (toJson(memoryJson(kept)) + "\n").toByteArray(Charsets.UTF_8))
    }

    private fun readFile(): NoticeMemory {
        if (!file.exists()) return NoticeMemory()
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            file.delete()
            return NoticeMemory()
        }
        val parsed = try {
            parseMemory(text)
        } catch (_: Exception) {
            null
        }
        if (parsed == null) {
            file.delete()
            return NoticeMemory()
        }
        return parsed
    }
}

internal fun evictSettled(memory: NoticeMemory): NoticeMemory {
    val quiet = memory.items.values.filter { it.settled && !it.outstanding }.sortedBy { it.order }
    val extra = quiet.size - NOTICE_SETTLED_KEEP
    if (extra <= 0) return memory
    val drop = quiet.take(extra).map { it.id }.toSet()
    return memory.copy(items = memory.items.filterKeys { it !in drop })
}

private fun memoryJson(memory: NoticeMemory): Map<String, Any?> = mapOf(
    "scope" to memory.scope,
    "generation" to memory.generation,
    "since" to memory.since,
    "links" to memory.links,
    "items" to memory.items.values.sortedBy { it.order }.map { ref ->
        val row = linkedMapOf<String, Any?>(
            "id" to ref.id,
            "settled" to ref.settled,
            "outstanding" to ref.outstanding,
            "tag" to ref.tag,
            "order" to ref.order,
        )
        if (ref.revision != null) row["revision"] = ref.revision
        row
    },
)

private fun parseMemory(text: String): NoticeMemory? {
    val root = parseJson(text) as? Map<*, *> ?: return null
    val scope = root["scope"] as? String ?: return null
    val generation = root["generation"] as? String
    val since = exactJsonLong(root["since"]) ?: return null
    val links = root["links"] as? Boolean ?: return null
    val rows = root["items"] as? List<*> ?: return null
    val items = linkedMapOf<String, NoticeRef>()
    for (row in rows) {
        val map = row as? Map<*, *> ?: return null
        val id = map["id"] as? String ?: return null
        val ref = NoticeRef(
            id = id,
            revision = if (map.containsKey("revision")) {
                exactJsonLong(map["revision"]) ?: return null
            } else {
                null
            },
            settled = map["settled"] as? Boolean ?: return null,
            outstanding = map["outstanding"] as? Boolean ?: return null,
            tag = map["tag"] as? String ?: return null,
            order = exactJsonLong(map["order"]) ?: return null,
        )
        items[id] = ref
    }
    return NoticeMemory(scope, generation, since, links, items)
}

internal fun exactJsonLong(value: Any?): Long? {
    val number = value as? BigDecimal ?: return null
    if (number.signum() < 0) return null
    return try {
        number.longValueExact()
    } catch (_: ArithmeticException) {
        null
    }
}

internal fun jsonBooleanTrue(value: Any?): Boolean = value is Boolean && value
