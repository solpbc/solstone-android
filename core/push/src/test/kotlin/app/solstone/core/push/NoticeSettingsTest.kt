// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NoticeSettingsTest {
    @Test
    fun tabletStartsAtSixHundred() {
        assertFalse(noticeDeviceIsTablet(599))
        assertTrue(noticeDeviceIsTablet(600))
        assertFalse(noticeDeviceIsTablet(0))
    }

    @Test
    fun appAllowanceNeedsPermissionManagerAndTheAppSwitch() {
        assertTrue(appNotificationsAllowed(permitted = true, managerPresent = true, appEnabled = true))
        assertFalse(appNotificationsAllowed(permitted = false, managerPresent = true, appEnabled = true))
        assertFalse(appNotificationsAllowed(permitted = true, managerPresent = false, appEnabled = true))
        assertFalse(appNotificationsAllowed(permitted = true, managerPresent = true, appEnabled = false))
    }

    @Test
    fun aMissingChannelIsNotMuted() {
        assertFalse(journalChannelMuted(null))
        assertTrue(journalChannelMuted(NOTICE_IMPORTANCE_NONE))
        assertFalse(journalChannelMuted(3))
    }

    @Test
    fun appOffWinsOverAMutedJournalChannel() {
        assertEquals(NoticeSettingsLine.Denied, noticeSettingsLine(appNotificationsAllowed = false, journalChannelMuted = true))
        assertEquals(NoticeSettingsLine.Denied, noticeSettingsLine(appNotificationsAllowed = false, journalChannelMuted = false))
        assertEquals(NoticeSettingsLine.ChannelBlocked, noticeSettingsLine(appNotificationsAllowed = true, journalChannelMuted = true))
        assertEquals(NoticeSettingsLine.Hidden, noticeSettingsLine(appNotificationsAllowed = true, journalChannelMuted = false))
    }

    @Test
    fun theTestRowStaysWhenTheFlagIsOffAndAppAlertsAreAllowed() {
        assertTrue(
            noticeTestControlVisible(
                journalPushEnabled = false,
                journalPushOn = false,
                appNotificationsAllowed = true,
                journalChannelMuted = true,
                rowIsOn = false,
            ),
        )
        assertFalse(
            noticeTestControlVisible(
                journalPushEnabled = false,
                journalPushOn = false,
                appNotificationsAllowed = false,
                journalChannelMuted = false,
                rowIsOn = false,
            ),
        )
    }

    @Test
    fun theTestRowNeedsAnOpenJournalChannelWhenTheFlagIsOn() {
        assertTrue(
            noticeTestControlVisible(
                journalPushEnabled = true,
                journalPushOn = true,
                appNotificationsAllowed = true,
                journalChannelMuted = false,
                rowIsOn = true,
            ),
        )
        assertFalse(
            noticeTestControlVisible(
                journalPushEnabled = true,
                journalPushOn = false,
                appNotificationsAllowed = true,
                journalChannelMuted = false,
                rowIsOn = true,
            ),
        )
        assertFalse(
            noticeTestControlVisible(
                journalPushEnabled = true,
                journalPushOn = true,
                appNotificationsAllowed = true,
                journalChannelMuted = true,
                rowIsOn = true,
            ),
        )
        assertFalse(
            noticeTestControlVisible(
                journalPushEnabled = true,
                journalPushOn = true,
                appNotificationsAllowed = true,
                journalChannelMuted = false,
                rowIsOn = false,
            ),
        )
        assertFalse(
            noticeTestControlVisible(
                journalPushEnabled = true,
                journalPushOn = true,
                appNotificationsAllowed = false,
                journalChannelMuted = false,
                rowIsOn = true,
            ),
        )
    }

    @Test
    fun aPostSetsOneNoteAndSwitchingOffClearsSent() {
        val sent = noticeTestNoteAfterPost(true)
        assertTrue(sent.sent)
        assertFalse(sent.failed)
        val failed = noticeTestNoteAfterPost(false)
        assertFalse(failed.sent)
        assertTrue(failed.failed)
        val cleared = noticeTestNoteAfterSwitch(false, sent)
        assertFalse(cleared.sent)
        assertFalse(cleared.failed)
        assertEquals(sent, noticeTestNoteAfterSwitch(true, sent))
        val failureStays = noticeTestNoteAfterSwitch(false, failed)
        assertFalse(failureStays.sent)
        assertTrue(failureStays.failed)
        val both = noticeTestNoteShown(sent = true, failed = true)
        assertFalse(both.sent)
        assertTrue(both.failed)

        val pairedClearedSent = noticeTestNoteAfterPairedSwitch(false, sent)
        assertFalse(pairedClearedSent.sent)
        assertFalse(pairedClearedSent.failed)
        val pairedClearedFailed = noticeTestNoteAfterPairedSwitch(false, failed)
        assertFalse(pairedClearedFailed.sent)
        assertFalse(pairedClearedFailed.failed)
        assertEquals(failed, noticeTestNoteAfterPairedSwitch(true, failed))
    }

    @Test
    fun pairedNoticeTestResponseRequiresExactVersionOneRequestedTrueAndHexId() {
        val id = "0123456789abcdef0123456789abcdef"
        assertTrue(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id","requested":true}"""))
        assertTrue(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id","requested":true,"extra":"ok","n":2}"""))

        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1.0,"id":"$id","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":"1","id":"$id","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":2,"id":"$id","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"id":"$id","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"${id.dropLast(1)}","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"${id}a","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"${id.uppercase()}","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"${"g".repeat(32)}","requested":true}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id","requested":false}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id","requested":"true"}"""))
        assertFalse(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id"}"""))
        assertFalse(parsePairedNoticeTestResponse(200, "[]"))
        assertFalse(parsePairedNoticeTestResponse(200, ""))
        assertFalse(parsePairedNoticeTestResponse(200, null))
        for (status in listOf(null, 204, 400, 403, 404, 409, 500, 503)) {
            assertFalse(parsePairedNoticeTestResponse(status, """{"v":1,"id":"$id","requested":true}"""), "status=$status")
        }
    }

    @Test
    fun toggleSupportCopyRequiresPairedAndKnownPageReady() {
        assertFalse(noticeToggleShowsSupportCopy(paired = false, historySupported = false))
        assertFalse(noticeToggleShowsSupportCopy(paired = false, historySupported = true))
        assertFalse(noticeToggleShowsSupportCopy(paired = true, historySupported = false))
        assertTrue(noticeToggleShowsSupportCopy(paired = true, historySupported = true))
    }

    @Test
    fun explicitTestRoutesUnprovenJournalsToLocalAndNeverFallsBackOnTransientOrDeniedProbes() {
        assertEquals(PairedNoticeTestPlan.PairedPost, pairedNoticeTestPlan(NoticeProbe.PageReady))
        assertEquals(PairedNoticeTestPlan.LegacyLocalTest, pairedNoticeTestPlan(NoticeProbe.ApiWithoutPage))
        assertEquals(PairedNoticeTestPlan.LegacyLocalTest, pairedNoticeTestPlan(NoticeProbe.Unsupported))
        assertEquals(PairedNoticeTestPlan.Fail, pairedNoticeTestPlan(NoticeProbe.Offline))
        assertEquals(PairedNoticeTestPlan.Fail, pairedNoticeTestPlan(NoticeProbe.Locked))
        assertEquals(PairedNoticeTestPlan.Fail, pairedNoticeTestPlan(NoticeProbe.Denied))
    }
}
