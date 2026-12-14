// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.pl.parseJson
import java.math.BigDecimal
import java.security.MessageDigest

const val NOTICE_NOTIFICATION_ID = 220
const val NOTICE_REQUEST_CODE = 220
const val NOTICE_STATE_NOT_READY = "notice-not-ready"
const val NOTICE_STATE_UNSUPPORTED = "notice-unsupported"
const val NOTICE_STATE_LOCKED = "notice-locked"
const val NOTICE_STATE_OFFLINE = "notice-offline"

private const val NOTICE_ACTION_PREFIX = "app.solstone.phone.notice."
private val HEX32 = Regex("[0-9a-f]{32}")
private val HEX64 = Regex("[0-9a-f]{64}")

fun isNoticeLaunchAction(action: String?): Boolean =
    action != null && action.startsWith(NOTICE_ACTION_PREFIX) &&
        HEX64.matches(action.removePrefix(NOTICE_ACTION_PREFIX))

fun noticeScope(instanceId: String?, fingerprint: String?): String {
    if (instanceId.isNullOrBlank() || fingerprint.isNullOrBlank()) return ""
    return instanceId + "\n" + fingerprint
}

data class NoticeLaunch(
    val action: String,
    val requestCode: Int,
    val notificationId: Int,
    val tag: String,
    val openPath: String?,
    val scope: String,
)

fun noticeLaunch(scope: String, rawOpen: String?): NoticeLaunch {
    val path = validJournalOpenPath(rawOpen)
    val tag = noticeTag(scope, path)
    return NoticeLaunch(
        action = NOTICE_ACTION_PREFIX + tag,
        requestCode = NOTICE_REQUEST_CODE,
        notificationId = NOTICE_NOTIFICATION_ID,
        tag = tag,
        openPath = path,
        scope = scope,
    )
}

fun noticeTag(scope: String, openPath: String?): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(scope.toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update((openPath ?: "").toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private val versionOne: BigDecimal = run {
    val body = parseJson("""{"protocol_version":1}""") as Map<*, *>
    body["protocol_version"] as BigDecimal
}

fun noticeProtocolVersionOne(body: String?): Boolean {
    val parsed = runCatching { body?.let(::parseJson) }.getOrNull() as? Map<*, *> ?: return false
    val version = parsed["protocol_version"] as? BigDecimal ?: return false
    return version == versionOne
}

enum class NoticeResponse {
    Locked,
    Denied,
    Unsupported,
    Offline,
    Absent,
    Present,
    NotThis,
}

fun classifyNoticeResponse(status: Int?, body: String?): NoticeResponse {
    val parsed = runCatching { body?.let(::parseJson) }.getOrNull() as? Map<*, *>
    val reason = parsed?.get("reason_code") as? String
    if (reason == "locked" || status == 423) return NoticeResponse.Locked
    if (status == 401 || status == 403) return NoticeResponse.Denied
    if (status == 501) return NoticeResponse.Unsupported
    if (status == null || (status != 200 && status != 404)) return NoticeResponse.Offline
    if (status == 404) return NoticeResponse.Absent
    if (noticeProtocolVersionOne(body)) return NoticeResponse.Present
    return NoticeResponse.NotThis
}

enum class NoticeProbe {
    Locked,
    Denied,
    Offline,
    Unsupported,
    ApiWithoutPage,
    PageReady,
}

fun classifyNoticeProbe(list: NoticeResponse, ready: NoticeResponse?): NoticeProbe = when (list) {
    NoticeResponse.Locked -> NoticeProbe.Locked
    NoticeResponse.Denied -> NoticeProbe.Denied
    NoticeResponse.Offline -> NoticeProbe.Offline
    NoticeResponse.Present -> when (ready) {
        NoticeResponse.Locked -> NoticeProbe.Locked
        NoticeResponse.Denied -> NoticeProbe.Denied
        NoticeResponse.Offline, null -> NoticeProbe.Offline
        NoticeResponse.Present -> NoticeProbe.PageReady
        else -> NoticeProbe.ApiWithoutPage
    }
    else -> NoticeProbe.Unsupported
}

private val itemPath = Regex("^/app/notifications/[0-9a-f]{32}$")

fun noticeListPath(path: String?): Boolean = path == "/app/notifications" || path == "/app/notifications/"

fun noticeItemPath(path: String?): Boolean = path != null && itemPath.matches(path)

data class NoticeDestination(
    val path: String?,
    val stateId: String?,
    val keep: Boolean,
)

fun chooseNoticeDestination(probe: NoticeProbe, rawOpen: String?): NoticeDestination {
    val path = validJournalOpenPath(rawOpen)
    val rejected = rawOpen != null && path == null
    return when (probe) {
        NoticeProbe.Locked -> NoticeDestination(
            path = null,
            stateId = NOTICE_STATE_LOCKED,
            keep = true,
        )
        NoticeProbe.Offline -> NoticeDestination(
            path = null,
            stateId = NOTICE_STATE_OFFLINE,
            keep = true,
        )
        NoticeProbe.Denied -> NoticeDestination(
            path = null,
            stateId = NOTICE_STATE_NOT_READY,
            keep = true,
        )
        NoticeProbe.Unsupported, NoticeProbe.ApiWithoutPage -> legacyDestination(path, rejected)
        NoticeProbe.PageReady -> if (rejected) {
            NoticeDestination(path = null, stateId = NOTICE_STATE_UNSUPPORTED, keep = false)
        } else {
            pageReadyDestination(path)
        }
    }
}

private fun legacyDestination(path: String?, rejected: Boolean): NoticeDestination {
    if (path == null && !rejected) {
        return NoticeDestination(path = null, stateId = null, keep = false)
    }
    if (path != null && !noticeListPath(path) && !noticeItemPath(path)) {
        return NoticeDestination(path = path, stateId = null, keep = false)
    }
    return NoticeDestination(path = null, stateId = NOTICE_STATE_UNSUPPORTED, keep = false)
}

private fun pageReadyDestination(path: String?): NoticeDestination {
    val chosen = when {
        noticeItemPath(path) -> path
        path == null || noticeListPath(path) -> "/app/notifications/"
        else -> path
    }
    return NoticeDestination(path = chosen, stateId = null, keep = false)
}

data class NoticePending(
    val nonce: String,
    val scope: String,
    val openPath: String?,
    val navigated: Boolean,
)

fun isNoticeNonce(nonce: String): Boolean = HEX32.matches(nonce)

/** Stand-in for an open the path check rejects. It is not a loadable path and it is not a missing open. */
internal const val NOTICE_REJECTED_OPEN = "rejected"

fun rememberNoticeTap(
    current: NoticePending?,
    fromHistory: Boolean,
    nonce: String,
    scope: String,
    openPath: String?,
    openRejected: Boolean = false,
): NoticePending? {
    if (fromHistory || !isNoticeNonce(nonce)) return current
    val stored = if (openRejected) NOTICE_REJECTED_OPEN else validJournalOpenPath(openPath)
    return NoticePending(nonce = nonce, scope = scope, openPath = stored, navigated = false)
}

fun noticeMayNavigate(pending: NoticePending, currentScope: String, markConfirmed: Boolean, pairingClosed: Boolean): Boolean =
    !pending.navigated && noticeScopeStillCurrent(pending, currentScope) && markConfirmed && pairingClosed

fun noticeScopeStillCurrent(pending: NoticePending, currentScope: String): Boolean =
    currentScope.isNotEmpty() && pending.scope == currentScope

enum class NoticeTurn { Drop, Wait, Probe }

/** A pairing that no longer matches drops the tap, including one already opened. A matching opened tap is not loaded again. */
fun noticeTurn(pending: NoticePending, currentScope: String, holdForRetry: Boolean): NoticeTurn =
    when {
        !noticeScopeStillCurrent(pending, currentScope) -> NoticeTurn.Drop
        pending.navigated || holdForRetry -> NoticeTurn.Wait
        else -> NoticeTurn.Probe
    }

fun noticePendingForSave(changingConfigurations: Boolean, pending: NoticePending?): NoticePending? =
    if (changingConfigurations) pending else null

data class AppliedNotice(val pending: NoticePending?, val destination: NoticeDestination)

fun applyNoticeProbe(pending: NoticePending, probe: NoticeProbe): AppliedNotice {
    val destination = chooseNoticeDestination(probe, pending.openPath)
    val next = when {
        destination.keep -> pending
        destination.path != null -> pending.copy(navigated = true, openPath = destination.path)
        else -> null
    }
    return AppliedNotice(next, destination)
}

fun noticeItemId(path: String?): String? =
    if (noticeItemPath(path)) path!!.substringAfterLast('/') else null

data class NoticeHostSnapshot(val visible: Boolean, val intent: String?, val id: String?)

/** Sheet foreground and cover decide `visible`. Only a pending item on that same path is the handshake. */
fun noticeHostSnapshot(
    sheetForeground: Boolean,
    covered: Boolean,
    pendingNonce: String?,
    pendingPath: String?,
    shownPath: String?,
): NoticeHostSnapshot {
    val item = pendingNonce != null && noticeItemPath(pendingPath) && pendingPath == shownPath
    return NoticeHostSnapshot(
        visible = sheetForeground && !covered,
        intent = if (item) pendingNonce else null,
        id = if (item) noticeItemId(pendingPath) else null,
    )
}

/** A list or any other non-item open is finished when its page is the one showing. An item waits. */
fun noticePendingAfterNavigation(pending: NoticePending, shownPath: String): NoticePending? =
    if (!noticeItemPath(pending.openPath) && pending.openPath == shownPath) null else pending

fun parseNoticeSelection(raw: String?): NoticeSelection? {
    if (raw.isNullOrBlank() || raw == "null") return null
    val text = if (raw.length >= 2 && raw.first() == '"' && raw.last() == '"') {
        runCatching { parseJson(raw) }.getOrNull() as? String ?: return null
    } else {
        raw
    }
    val parsed = runCatching { parseJson(text) }.getOrNull() as? Map<*, *> ?: return null
    val version = parsed["v"] as? BigDecimal ?: return null
    if (version != BigDecimal.ONE) return null
    val intent = parsed["intent"] as? String ?: return null
    if (!isNoticeNonce(intent)) return null
    val id = parsed["id"] as? String
    if (id != null && !isNoticeNonce(id)) return null
    return NoticeSelection(v = 1, intent = intent, id = id)
}

data class NoticeReadGate(val covered: Boolean, val clearedSinceCover: Boolean)

fun noticeCovered(): NoticeReadGate = NoticeReadGate(covered = true, clearedSinceCover = false)

fun noticeRead(gate: NoticeReadGate, sheetVisible: Boolean, selectionPresent: Boolean): NoticeReadGate = when {
    !sheetVisible -> NoticeReadGate(covered = true, clearedSinceCover = false)
    gate.covered && !selectionPresent -> NoticeReadGate(covered = false, clearedSinceCover = true)
    gate.covered -> gate
    else -> NoticeReadGate(covered = false, clearedSinceCover = true)
}

data class NoticeSelection(val v: Int, val intent: String, val id: String?)

fun noticeSelectionConsumes(
    gate: NoticeReadGate,
    sheetVisible: Boolean,
    pending: NoticePending?,
    selection: NoticeSelection?,
): Boolean {
    if (gate.covered || !gate.clearedSinceCover || !sheetVisible || pending == null) return false
    if (selection == null || selection.v != 1 || selection.intent != pending.nonce) return false
    val expected = if (noticeItemPath(pending.openPath)) pending.openPath!!.substringAfterLast('/') else null
    return selection.id == expected
}

/** One prompt read, then this many reads [NOTICE_SELECTION_DELAY_MS] apart. Thirty seconds. */
const val NOTICE_SELECTION_DELAY_MS = 1_000L
const val NOTICE_SELECTION_ATTEMPTS = 30

/** Delay before the next read, or null when this budget is spent. */
fun noticeWatchDelayMs(attemptsLeft: Int, delayMs: Long = NOTICE_SELECTION_DELAY_MS): Long? =
    if (attemptsLeft <= 0) null else delayMs

data class NoticeWatchPass(
    val consumedAtMs: Long?,
    val timedOut: Boolean,
    val readAtMs: List<Long>,
)

/**
 * The sheet watch. A prompt read, then one read per delay while a visible item tap is waiting.
 * A match or a departure stops it. A departure at the same instant as a read wins, so Back is not a match.
 */
fun noticeWatchPass(
    visibleAtMs: Long,
    cancelAtMs: Long,
    delayMs: Long = NOTICE_SELECTION_DELAY_MS,
    attempts: Int = NOTICE_SELECTION_ATTEMPTS,
): NoticeWatchPass {
    val reads = mutableListOf<Long>()
    fun read(now: Long): Boolean {
        if (now >= cancelAtMs) return false
        reads += now
        return now >= visibleAtMs
    }
    if (read(0L)) return NoticeWatchPass(0L, timedOut = false, reads)
    var left = attempts
    var now = 0L
    while (true) {
        val wait = noticeWatchDelayMs(left, delayMs)
        if (wait == null) return NoticeWatchPass(null, timedOut = now < cancelAtMs, reads)
        val at = now + wait
        if (at >= cancelAtMs) return NoticeWatchPass(null, timedOut = false, reads)
        now = at
        left -= 1
        if (read(now)) return NoticeWatchPass(now, timedOut = false, reads)
    }
}

fun noticeHostUpdate(visible: Boolean, intent: String?, id: String?): String {
    require(intent == null || isNoticeNonce(intent)) { "notice intent" }
    require(id == null || isNoticeNonce(id)) { "notice id" }
    val intentJs = intent?.let { "\"$it\"" } ?: "null"
    val idJs = id?.let { "\"$it\"" } ?: "null"
    val visibleJs = if (visible) "true" else "false"
    return "if(typeof window.__solstoneNoticeApply===\"function\")window.__solstoneNoticeApply($visibleJs,$intentJs,$idJs);"
}

val NOTICE_HOST_BOOTSTRAP: String = """
(function(){
  if (window.__solstoneNoticeApply) return;
  window.__solstoneNoticeHost = {v:1, visible:false, intent:null, id:null};
  window.dispatchEvent(new Event("solstone:notice-host"));
  window.__solstoneNoticeApply = function(visible, intent, id) {
    if ((intent != null || id != null) && (typeof intent !== "string" || typeof id !== "string" || !/^[0-9a-f]{32}$/.test(id) || window.location.pathname !== "/app/notifications/" + id)) return;
    window.__solstoneNoticeHost = {v:1, visible:!!visible, intent:intent, id:id};
    window.__solstoneNoticeSelection = null;
    window.dispatchEvent(new Event("solstone:notice-host"));
    if (!visible) window.__solstoneNoticeSelection = null;
  };
})();
""".trimIndent()
