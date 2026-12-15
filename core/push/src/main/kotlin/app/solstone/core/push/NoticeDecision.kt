// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.rust.PhoneRust
import java.math.BigDecimal

enum class NoticeEffect { Ignore, Reset, Clear, Inline, Local, Sealed }

data class NoticeDecision(val effect: NoticeEffect, val accept: Boolean, val remember: Boolean)

sealed interface NoticeOpenPath {
    data class Notice(val id: String) : NoticeOpenPath
    data object HistoryList : NoticeOpenPath
    data class Legacy(val path: String) : NoticeOpenPath
    data object Rejected : NoticeOpenPath
}

sealed interface ListProbeOutcome {
    data class NeedsReady(val meta: Map<String, Any?>, val generation: String) : ListProbeOutcome
    data object Older : ListProbeOutcome
    data object Locked : ListProbeOutcome
    data object Denied : ListProbeOutcome
    data object Retry : ListProbeOutcome
}

enum class ReadyProbeOutcome { Ready, ApiOnly, Locked, Denied, Retry }

internal data class ParsedCollection(val raw: Map<*, *>, val generation: String, val revision: BigDecimal, val cursor: String?)
internal data class ParsedChanges(val raw: Map<*, *>, val generation: String, val sealedNoticeLinks: Boolean)
internal data class ParsedDetail(val raw: Map<*, *>, val id: String, val generation: String, val title: String, val body: String)
internal data class BookStepOutcome(val book: Map<*, *>, val effect: Map<*, *>, val dirty: Boolean)

internal object NoticeRust {
    fun dispatchRaw(requestBytes: ByteArray): Map<*, *>? {
        val responseBytes = PhoneRust.noticeDispatch(requestBytes)
        return runCatching { parseJson(responseBytes.toString(Charsets.UTF_8)) }.getOrNull() as? Map<*, *>
    }

    private fun call(request: Map<String, Any?>): Map<*, *>? {
        val env = dispatchRaw(toJson(request).toByteArray(Charsets.UTF_8)) ?: return null
        return if (env["ok"] == true) env["result"] as? Map<*, *> else null
    }

    fun decide(fact: Map<String, Any?>): NoticeDecision? {
        val r = call(mapOf("op" to "decide", "fact" to fact)) ?: return null
        val effect = when (r["effect"]) {
            "ignore" -> NoticeEffect.Ignore
            "reset" -> NoticeEffect.Reset
            "clear" -> NoticeEffect.Clear
            "inline" -> NoticeEffect.Inline
            "local" -> NoticeEffect.Local
            "sealed" -> NoticeEffect.Sealed
            else -> return null
        }
        return NoticeDecision(effect, accept = r["accept"] == true, remember = r["remember"] == true)
    }

    fun listProbe(status: Int?, body: String?, bodyTruncated: Boolean = false): ListProbeOutcome {
        val r = call(mapOf("op" to "list_probe", "status" to status, "body" to body, "body_truncated" to bodyTruncated))
            ?: return ListProbeOutcome.Retry
        return when (r["kind"]) {
            "needs_ready" -> {
                val generation = r["generation"] as? String ?: return ListProbeOutcome.Retry
                val revision = r["revision"] as? BigDecimal ?: return ListProbeOutcome.Retry
                val meta = mapOf("generation" to generation, "revision" to revision, "unread_total" to (r["unread_total"] ?: BigDecimal.ZERO))
                ListProbeOutcome.NeedsReady(meta, generation)
            }
            "older" -> ListProbeOutcome.Older
            "locked" -> ListProbeOutcome.Locked
            "denied" -> ListProbeOutcome.Denied
            else -> ListProbeOutcome.Retry
        }
    }

    fun readyProbe(listMeta: Map<String, Any?>, status: Int?, body: String?, bodyTruncated: Boolean = false): ReadyProbeOutcome {
        val r = call(mapOf("op" to "ready_probe", "list_meta" to listMeta, "status" to status, "body" to body, "body_truncated" to bodyTruncated))
            ?: return ReadyProbeOutcome.Retry
        return when (r["kind"]) {
            "ready" -> ReadyProbeOutcome.Ready
            "api_only" -> ReadyProbeOutcome.ApiOnly
            "locked" -> ReadyProbeOutcome.Locked
            "denied" -> ReadyProbeOutcome.Denied
            else -> ReadyProbeOutcome.Retry
        }
    }

    fun parseCollection(body: String): ParsedCollection? {
        val r = call(mapOf("op" to "parse_collection", "body" to body)) ?: return null
        val generation = r["generation"] as? String ?: return null
        val revision = r["revision"] as? BigDecimal ?: return null
        return ParsedCollection(r, generation, revision, r["cursor"] as? String)
    }

    fun parseChanges(body: String): ParsedChanges? {
        val r = call(mapOf("op" to "parse_changes", "body" to body)) ?: return null
        val generation = r["generation"] as? String ?: return null
        return ParsedChanges(r, generation, r["sealed_notice_links"] == true)
    }

    fun parseDetail(body: String, expectedId: String): ParsedDetail? {
        val r = call(mapOf("op" to "parse_detail", "body" to body, "expected_id" to expectedId)) ?: return null
        val id = r["id"] as? String ?: return null
        val generation = r["generation"] as? String ?: return null
        val title = r["title"] as? String ?: return null
        val text = r["body"] as? String ?: return null
        return ParsedDetail(r, id, generation, title, text)
    }

    fun parseOpenPath(path: String): NoticeOpenPath {
        val r = call(mapOf("op" to "parse_open_path", "path" to path)) ?: return NoticeOpenPath.Rejected
        return when (r["kind"]) {
            "notice" -> (r["id"] as? String)?.let(NoticeOpenPath::Notice) ?: NoticeOpenPath.Rejected
            "history_list" -> NoticeOpenPath.HistoryList
            "legacy" -> (r["path"] as? String)?.let(NoticeOpenPath::Legacy) ?: NoticeOpenPath.Rejected
            else -> NoticeOpenPath.Rejected
        }
    }

    fun backoffMs(consecutiveErrors: Int, minMs: Long, maxMs: Long, seed: Long? = null, jitterPct: Int? = null): Long {
        val req = linkedMapOf<String, Any?>(
            "op" to "backoff",
            "consecutive_errors" to consecutiveErrors.coerceAtLeast(0),
            "min_ms" to minMs.coerceAtLeast(0L),
            "max_ms" to maxMs.coerceAtLeast(0L),
        )
        if (seed != null) req["seed"] = seed and Long.MAX_VALUE
        if (jitterPct != null) req["jitter_pct"] = jitterPct.coerceIn(0, 100)
        val r = call(req) ?: return minMs.coerceAtLeast(0L)
        return (r["delay_ms"] as? BigDecimal)?.let { runCatching { it.longValueExact() }.getOrNull() } ?: minMs.coerceAtLeast(0L)
    }

    fun bookStep(book: Map<*, *>?, command: Map<String, Any?>): BookStepOutcome? {
        val r = call(mapOf("op" to "book_step", "book" to book, "command" to command)) ?: return null
        val nextBook = r["book"] as? Map<*, *> ?: return null
        val effect = r["effect"] as? Map<*, *> ?: return null
        return BookStepOutcome(nextBook, effect, r["dirty"] == true)
    }
}

/** Cancel only the journal alert. Capture, upload, and download use other ids. */
fun cancelJournalNotice(tag: String, cancel: (String, Int) -> Unit) = cancel(tag, NOTICE_NOTIFICATION_ID)

/** Non-blocking read of the currently visible notice id reported by an uncovered journal sheet. */
object NoticePageSample {
    @Volatile var reader: (() -> String?)? = null
    @Volatile var refresher: (() -> Unit)? = null
    fun read(): String? = reader?.invoke()
    fun requestRefresh() { refresher?.invoke() }
}

/** Validates one visible notice id from either a raw 32-hex string or a JSON string literal. */
fun noticeVisibleId(raw: String?): String? {
    if (raw.isNullOrBlank() || raw == "null") return null
    val text = if (raw.length == 32) raw else runCatching { parseJson(raw) }.getOrNull() as? String ?: return null
    return text.takeIf(::isNoticeNonce)
}

object NoticeSignals {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    fun listen(listener: () -> Unit) { listeners += listener }
    internal fun changed() { for (listener in listeners) runCatching { listener() } }
}
