// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.pl.parseJson
import java.math.BigDecimal

const val NOTICE_TEST_PATH = "/api/notifications/test"
const val NOTICE_TEST_PAIRED_BODY = """{"delivery":"paired"}"""

/** Android's smallest width for a tablet. The activity supplies `smallestScreenWidthDp`. */
fun noticeDeviceIsTablet(smallestScreenWidthDp: Int): Boolean = smallestScreenWidthDp >= 600

/**
 * App-level notification permission. This is not the capture channel.
 * A missing notification manager, a missing permission, or `areNotificationsEnabled` false is off.
 */
fun appNotificationsAllowed(permitted: Boolean, managerPresent: Boolean, appEnabled: Boolean): Boolean =
    permitted && managerPresent && appEnabled

/** Android `NotificationManager.IMPORTANCE_NONE`. A missing channel is null, and null is not muted. */
const val NOTICE_IMPORTANCE_NONE = 0

fun journalChannelMuted(importance: Int?): Boolean = importance == NOTICE_IMPORTANCE_NONE

enum class NoticeSettingsLine {
    Denied,
    ChannelBlocked,
    Hidden,
}

/** App-level off wins over a muted journal channel. */
fun noticeSettingsLine(appNotificationsAllowed: Boolean, journalChannelMuted: Boolean): NoticeSettingsLine = when {
    !appNotificationsAllowed -> NoticeSettingsLine.Denied
    journalChannelMuted -> NoticeSettingsLine.ChannelBlocked
    else -> NoticeSettingsLine.Hidden
}

fun noticeTestControlVisible(
    journalPushEnabled: Boolean,
    journalPushOn: Boolean,
    appNotificationsAllowed: Boolean,
    journalChannelMuted: Boolean,
    rowIsOn: Boolean,
): Boolean = appNotificationsAllowed && (
    !journalPushEnabled || (journalPushOn && !journalChannelMuted && rowIsOn)
    )

data class NoticeTestNote(val sent: Boolean, val failed: Boolean)

fun noticeTestNoteAfterPost(posted: Boolean): NoticeTestNote =
    if (posted) NoticeTestNote(sent = true, failed = false) else NoticeTestNote(sent = false, failed = true)

/** Turning alerts off clears a sent note. A failure note stays. */
fun noticeTestNoteAfterSwitch(on: Boolean, note: NoticeTestNote): NoticeTestNote =
    if (on) note else note.copy(sent = false)

/** In journal mode, switching alerts off hides the test control and clears both notes. */
fun noticeTestNoteAfterPairedSwitch(on: Boolean, note: NoticeTestNote): NoticeTestNote =
    if (on) note else NoticeTestNote(sent = false, failed = false)

/** A pane that is handed both shows the failure. The post function never produces both. */
fun noticeTestNoteShown(sent: Boolean, failed: Boolean): NoticeTestNote =
    if (failed) NoticeTestNote(sent = false, failed = true) else NoticeTestNote(sent = sent, failed = false)

/**
 * Show the history/clearing sublines on the journal alerts switch only when paired with
 * a journal confirmed to support notification history (`NoticeProbe.PageReady`).
 */
fun noticeToggleShowsSupportCopy(paired: Boolean, historySupported: Boolean): Boolean =
    paired && historySupported

enum class PairedNoticeTestPlan {
    PairedPost,
    LegacyLocalTest,
    Fail,
}

/**
 * Explicit test-alert routing against a journal probe:
 * - `PageReady`: send authenticated `POST /api/notifications/test` (`{"delivery":"paired"}`).
 * - `Unsupported` / `ApiWithoutPage`: paired test availability is unproven; preserve local `ObserverNotification.postTest`.
 * - `Offline` / `Locked` / `Denied`: fail honestly with no local fallback.
 */
fun pairedNoticeTestPlan(probe: NoticeProbe): PairedNoticeTestPlan = when (probe) {
    NoticeProbe.PageReady -> PairedNoticeTestPlan.PairedPost
    NoticeProbe.Unsupported, NoticeProbe.ApiWithoutPage -> PairedNoticeTestPlan.LegacyLocalTest
    NoticeProbe.Offline, NoticeProbe.Locked, NoticeProbe.Denied -> PairedNoticeTestPlan.Fail
}

/**
 * Paired test alert response: HTTP 200 and a JSON object with integer `v` 1
 * (not `1.0` or `"1"`), boolean `requested` true, and 32-lowercase-hex `id`.
 */
fun parsePairedNoticeTestResponse(status: Int?, body: String?): Boolean {
    if (status != 200 || body == null) return false
    val parsed = runCatching { parseJson(body) }.getOrNull() as? Map<*, *> ?: return false
    val version = parsed["v"] as? BigDecimal ?: return false
    if (version != BigDecimal.ONE) return false
    if (!jsonBooleanTrue(parsed["requested"])) return false
    val id = parsed["id"] as? String ?: return false
    return isNoticeNonce(id)
}
