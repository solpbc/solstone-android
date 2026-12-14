// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.pl.parseJson

/** Packed result of `solstone_notice_decide`. Effect is bits 0–2, accept is bit 3, remember is bit 4. */
enum class NoticeEffect {
    Ignore,
    Reset,
    Clear,
    Inline,
    Local,
    Sealed,
}

data class NoticeDecision(val effect: NoticeEffect, val accept: Boolean, val remember: Boolean)

data class NoticeFact(
    val scopeChanged: Int,
    val sameScope: Int,
    val revision: Int,
    val arrival: Int,
    val disposition: Int,
    val alert: Int,
    val read: Int,
    val explicitUnread: Int,
    val settled: Int,
    val outstanding: Int,
    val permission: Int,
    val preference: Int,
    val foreground: Int,
)

/** `null` means the export returned -1 or an unknown packing, and the caller posts nothing. */
fun decodeNoticeDecision(packed: Int): NoticeDecision? {
    if (packed < 0 || packed ushr 5 != 0) return null
    val effect = when (packed and 7) {
        0 -> NoticeEffect.Ignore
        1 -> NoticeEffect.Reset
        2 -> NoticeEffect.Clear
        3 -> NoticeEffect.Inline
        4 -> NoticeEffect.Local
        5 -> NoticeEffect.Sealed
        else -> return null
    }
    return NoticeDecision(effect, accept = packed and 8 != 0, remember = packed and 16 != 0)
}

internal const val NOTICE_REVISION_ABSENT = 0
internal const val NOTICE_REVISION_OLDER = 1
internal const val NOTICE_REVISION_SAME = 2
internal const val NOTICE_REVISION_NEWER = 3
internal const val NOTICE_ARRIVAL_LIVE = 0
internal const val NOTICE_ARRIVAL_CATCH_UP = 1
internal const val NOTICE_ARRIVAL_SEALED = 3
internal const val NOTICE_DISPOSITION_NONE = -1
internal const val NOTICE_DISPOSITION_EVENT = 0
internal const val NOTICE_DISPOSITION_ACTIVE = 1
internal const val NOTICE_DISPOSITION_RESOLVED = 2
internal const val NOTICE_DISPOSITION_WITHDRAWN = 3

internal fun noticeRevisionCode(stored: Long?, incoming: Long): Int = when {
    stored == null || incoming > stored -> NOTICE_REVISION_NEWER
    incoming == stored -> NOTICE_REVISION_SAME
    else -> NOTICE_REVISION_OLDER
}

/** Cancel only the journal alert. Capture, upload, and download use other ids. */
fun cancelJournalNotice(tag: String, cancel: (String, Int) -> Unit) {
    cancel(tag, NOTICE_NOTIFICATION_ID)
}

/** Bounded off-UI-thread timeout for sampling the page-owned visible notice id. */
const val NOTICE_VISIBLE_SAMPLE_TIMEOUT_MS = 250L

/**
 * One bounded off-UI-thread sample of the page-local visible id. The sheet registers
 * [reader] only while an uncovered journal page is showing. A URL is not a visible id.
 */
object NoticePageSample {
    @Volatile
    var reader: (() -> String?)? = null

    fun read(): String? = reader?.invoke()
}

/**
 * The id from one `evaluateJavascript` callback. The callback is a JSON literal:
 * a JS string arrives quoted, and a JS null arrives as the characters `null`.
 * Anything that is not 32 lowercase hex after that one decode is unknown.
 */
fun noticeVisibleId(raw: String?): String? {
    if (raw == null || raw == "null") return null
    val text = runCatching { parseJson(raw) }.getOrNull() as? String ?: return null
    if (text.length != 32 || text.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
    return text
}

object NoticeSignals {
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun listen(listener: () -> Unit) {
        listeners += listener
    }

    internal fun changed() {
        for (listener in listeners) {
            runCatching { listener() }
        }
    }
}
