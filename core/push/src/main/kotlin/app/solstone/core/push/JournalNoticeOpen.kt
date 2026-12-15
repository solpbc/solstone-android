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

fun noticeActionForTag(tag: String): String? =
    if (HEX64.matches(tag)) NOTICE_ACTION_PREFIX + tag else null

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
    val openRejected: Boolean,
    val scope: String,
)

/**
 * Computes notification identity, tag, and launch intent action for one push/notice.
 *
 * - Valid open path (`Notice`, `HistoryList`, `Legacy`): stable per-(scope, path) tag with [NOTICE_NOTIFICATION_ID].
 * - Pathless push (`rawOpen == null`, e.g. 2.0.109 or undecrypted fallback): distinct tag and notification ID per [fallbackId].
 * - Rejected open path (`rawOpen != null` rejected by Rust `parse_open_path`): separate rejected domain so extras never collide.
 */
fun noticeLaunch(scope: String, rawOpen: String?, fallbackId: Int? = null): NoticeLaunch {
    if (rawOpen == null) {
        val id = fallbackId ?: NOTICE_NOTIFICATION_ID
        val tag = noticeTag(scope, "pathless\n$id")
        return NoticeLaunch(
            action = NOTICE_ACTION_PREFIX + tag,
            requestCode = NOTICE_REQUEST_CODE,
            notificationId = id,
            tag = tag,
            openPath = null,
            openRejected = false,
            scope = scope,
        )
    }
    val canonicalPath = when (val parsed = NoticeRust.parseOpenPath(rawOpen)) {
        is NoticeOpenPath.Notice -> "/app/notifications/${parsed.id}"
        NoticeOpenPath.HistoryList -> "/app/notifications/"
        is NoticeOpenPath.Legacy -> parsed.path
        NoticeOpenPath.Rejected -> null
    }
    if (canonicalPath == null) {
        val id = fallbackId ?: NOTICE_NOTIFICATION_ID
        val tag = noticeTag(scope, "rejected\n$id")
        return NoticeLaunch(
            action = NOTICE_ACTION_PREFIX + tag,
            requestCode = NOTICE_REQUEST_CODE,
            notificationId = id,
            tag = tag,
            openPath = null,
            openRejected = true,
            scope = scope,
        )
    }
    val tag = noticeTag(scope, canonicalPath)
    return NoticeLaunch(
        action = NOTICE_ACTION_PREFIX + tag,
        requestCode = NOTICE_REQUEST_CODE,
        notificationId = NOTICE_NOTIFICATION_ID,
        tag = tag,
        openPath = canonicalPath,
        openRejected = false,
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

enum class NoticeProbe {
    Locked,
    Denied,
    Offline,
    Unsupported,
    ApiWithoutPage,
    PageReady,
}

fun probeNoticePair(
    fetchList: () -> NoticeFetch,
    fetchReady: () -> NoticeFetch,
): NoticeProbe {
    val listFetch = fetchList()
    return when (val list = NoticeRust.listProbe(listFetch.status, listFetch.body, listFetch.bodyTruncated)) {
        ListProbeOutcome.Older -> NoticeProbe.Unsupported
        ListProbeOutcome.Locked -> NoticeProbe.Locked
        ListProbeOutcome.Denied -> NoticeProbe.Denied
        ListProbeOutcome.Retry -> NoticeProbe.Offline
        is ListProbeOutcome.NeedsReady -> {
            val readyFetch = fetchReady()
            when (NoticeRust.readyProbe(list.meta, readyFetch.status, readyFetch.body, readyFetch.bodyTruncated)) {
                ReadyProbeOutcome.Ready -> NoticeProbe.PageReady
                ReadyProbeOutcome.ApiOnly -> NoticeProbe.ApiWithoutPage
                ReadyProbeOutcome.Locked -> NoticeProbe.Locked
                ReadyProbeOutcome.Denied -> NoticeProbe.Denied
                ReadyProbeOutcome.Retry -> NoticeProbe.Offline
            }
        }
    }
}

fun noticeItemPath(path: String?): Boolean =
    path != null && NoticeRust.parseOpenPath(path) is NoticeOpenPath.Notice

fun noticeListPath(path: String?): Boolean =
    path != null && NoticeRust.parseOpenPath(path) == NoticeOpenPath.HistoryList

fun isNoticeNonce(value: String?): Boolean = value != null && HEX32.matches(value)

data class NoticeDestination(val path: String?, val stateId: String?)

const val NOTICE_REJECTED_OPEN = "\u0000rejected"

fun resolveNoticeDestination(rawOpen: String?, probe: NoticeProbe): NoticeDestination {
    when (probe) {
        NoticeProbe.Locked -> return NoticeDestination(null, NOTICE_STATE_LOCKED)
        NoticeProbe.Denied -> return NoticeDestination(null, NOTICE_STATE_NOT_READY)
        NoticeProbe.Offline -> return NoticeDestination(null, NOTICE_STATE_OFFLINE)
        NoticeProbe.PageReady, NoticeProbe.Unsupported, NoticeProbe.ApiWithoutPage -> Unit
    }
    if (rawOpen == NOTICE_REJECTED_OPEN) return NoticeDestination(null, NOTICE_STATE_UNSUPPORTED)
    if (rawOpen == null) {
        return if (probe == NoticeProbe.PageReady) NoticeDestination("/app/notifications/", null) else NoticeDestination(null, null)
    }
    return when (val parsed = NoticeRust.parseOpenPath(rawOpen)) {
        is NoticeOpenPath.Legacy -> NoticeDestination(parsed.path, null)
        is NoticeOpenPath.Notice ->
            if (probe == NoticeProbe.PageReady) NoticeDestination("/app/notifications/${parsed.id}", null)
            else NoticeDestination(null, NOTICE_STATE_UNSUPPORTED)
        NoticeOpenPath.HistoryList ->
            if (probe == NoticeProbe.PageReady) NoticeDestination("/app/notifications/", null)
            else NoticeDestination(null, NOTICE_STATE_UNSUPPORTED)
        NoticeOpenPath.Rejected -> NoticeDestination(null, NOTICE_STATE_UNSUPPORTED)
    }
}

data class NoticePending(
    val nonce: String,
    val scope: String,
    val openPath: String?,
    val navigated: Boolean = false,
)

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

fun noticePendingForSave(changingConfigurations: Boolean, pending: NoticePending?): NoticePending? =
    if (changingConfigurations) pending else null

enum class NoticeTurn { Drop, Wait, Probe }

fun noticeTurn(pending: NoticePending?, activeScope: String, heldForRetry: Boolean = false): NoticeTurn = when {
    pending == null -> NoticeTurn.Wait
    activeScope.isEmpty() || pending.scope != activeScope -> NoticeTurn.Drop
    pending.navigated || heldForRetry -> NoticeTurn.Wait
    else -> NoticeTurn.Probe
}

fun noticeMayNavigate(pending: NoticePending?, activeScope: String, confirmed: Boolean, pairingClosed: Boolean): Boolean =
    activeScope.isNotEmpty() && pending != null && !pending.navigated && pending.scope == activeScope && confirmed && pairingClosed

data class NoticeApply(val pending: NoticePending?, val destination: NoticeDestination)

fun applyNoticeProbe(pending: NoticePending, probe: NoticeProbe): NoticeApply {
    val destination = resolveNoticeDestination(pending.openPath, probe)
    val next = when {
        destination.path != null -> pending.copy(openPath = destination.path, navigated = true)
        destination.stateId == null || destination.stateId == NOTICE_STATE_UNSUPPORTED -> null
        else -> pending.copy(navigated = false)
    }
    return NoticeApply(next, destination)
}

fun noticeItemId(path: String?): String? =
    (path?.let(NoticeRust::parseOpenPath) as? NoticeOpenPath.Notice)?.id

data class NoticeHostSnapshot(val visible: Boolean, val intent: String?, val id: String?)

/** Sheet foreground and cover decide `visible`. Only a pending item on that same path is the handshake. */
fun noticeHostSnapshot(
    sheetForeground: Boolean,
    covered: Boolean,
    pendingNonce: String?,
    pendingPath: String?,
    shownPath: String?,
): NoticeHostSnapshot {
    val id = if (pendingNonce != null && pendingPath == shownPath) noticeItemId(pendingPath) else null
    return NoticeHostSnapshot(
        visible = sheetForeground && !covered,
        intent = if (id != null) pendingNonce else null,
        id = id,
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
    return parseNoticeSelectionMap(parsed)
}

fun parseNoticeSelectionMap(parsed: Map<*, *>?): NoticeSelection? {
    if (parsed == null) return null
    val version = parsed["v"] as? BigDecimal ?: return null
    if (version.compareTo(BigDecimal.ONE) != 0 || version.scale() > 0) return null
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
    val expected = noticeItemId(pending.openPath)
    return selection.id == expected
}

/** Single watch timeout while waiting for a push-delivered selection from the page. */
const val NOTICE_SELECTION_TIMEOUT_MS = 30_000L

fun noticeHostUpdate(visible: Boolean, intent: String?, id: String?, seq: Long = 0L): String {
    require(intent == null || isNoticeNonce(intent)) { "notice intent" }
    require(id == null || isNoticeNonce(id)) { "notice id" }
    val intentJs = intent?.let { "\"$it\"" } ?: "null"
    val idJs = id?.let { "\"$it\"" } ?: "null"
    val visibleJs = if (visible) "true" else "false"
    return "if(typeof window.__solstoneNoticeApply===\"function\")window.__solstoneNoticeApply($visibleJs,$intentJs,$idJs,$seq);"
}

const val NOTICE_SYNC_VISIBLE_JS =
    "if(typeof window.__solstoneNoticeSyncVis===\"function\")window.__solstoneNoticeSyncVis();"

val NOTICE_HOST_BOOTSTRAP: String = """
(function(){
  if (window !== window.top) return;
  if (window.__solstoneNoticeApply) return;
  var _sel = window.__solstoneNoticeSelection !== undefined ? window.__solstoneNoticeSelection : null;
  var _visFn = typeof window.__solstoneVisibleNoticeId === "function" ? window.__solstoneVisibleNoticeId : null;
  function readVis() {
    try { return typeof _visFn === "function" ? _visFn() : null; } catch (e) { return null; }
  }
  function emit(kind, sel, seq) {
    try {
      if (window.solstoneNoticePort) {
        var msg = { v: 1, kind: kind, selection: sel, visibleId: readVis() };
        if (seq !== undefined) msg.seq = seq;
        window.solstoneNoticePort.postMessage(JSON.stringify(msg));
      }
    } catch (e) {}
  }
  Object.defineProperty(window, "__solstoneNoticeSelection", {
    configurable: true,
    enumerable: true,
    get: function() { return _sel; },
    set: function(v) { _sel = v; emit("selection", v); }
  });
  Object.defineProperty(window, "__solstoneVisibleNoticeId", {
    configurable: true,
    enumerable: true,
    get: function() { return _visFn; },
    set: function(v) { _visFn = v; emit("visible", _sel); }
  });
  window.__solstoneNoticeSyncVis = function() {
    emit("sync", _sel);
  };
  window.__solstoneNoticeHost = {v:1, visible:false, intent:null, id:null};
  window.dispatchEvent(new Event("solstone:notice-host"));
  window.__solstoneNoticeApply = function(visible, intent, id, seq) {
    if ((intent != null || id != null) && (typeof intent !== "string" || typeof id !== "string" || !/^[0-9a-f]{32}$/.test(id) || window.location.pathname !== "/app/notifications/" + id)) return;
    window.__solstoneNoticeHost = {v:1, visible:!!visible, intent:intent, id:id};
    _sel = null;
    emit("applied", null, seq);
    window.dispatchEvent(new Event("solstone:notice-host"));
    if (!visible) _sel = null;
  };
})();
""".trimIndent()
