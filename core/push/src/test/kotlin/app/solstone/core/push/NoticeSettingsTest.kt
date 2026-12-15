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
    fun appAllowanceAndChannelPosture() {
        assertTrue(appNotificationsAllowed(permitted = true, managerPresent = true, appEnabled = true))
        assertFalse(appNotificationsAllowed(permitted = false, managerPresent = true, appEnabled = true))
        assertFalse(appNotificationsAllowed(permitted = true, managerPresent = false, appEnabled = true))
        assertFalse(appNotificationsAllowed(permitted = true, managerPresent = true, appEnabled = false))
        assertFalse(journalChannelMuted(null))
        assertTrue(journalChannelMuted(NOTICE_IMPORTANCE_NONE))
        assertFalse(journalChannelMuted(3))
        assertEquals(NoticeSettingsLine.Denied, noticeSettingsLine(appNotificationsAllowed = false, journalChannelMuted = true))
        assertEquals(NoticeSettingsLine.ChannelBlocked, noticeSettingsLine(appNotificationsAllowed = true, journalChannelMuted = true))
        assertEquals(NoticeSettingsLine.Hidden, noticeSettingsLine(appNotificationsAllowed = true, journalChannelMuted = false))
    }

    @Test
    fun testControlRequiresOnOpenChannelAndReadyRow() {
        assertTrue(noticeTestControlVisible(journalPushOn = true, appNotificationsAllowed = true, journalChannelMuted = false, rowIsOn = true))
        assertFalse(noticeTestControlVisible(journalPushOn = false, appNotificationsAllowed = true, journalChannelMuted = false, rowIsOn = true))
        assertFalse(noticeTestControlVisible(journalPushOn = true, appNotificationsAllowed = true, journalChannelMuted = true, rowIsOn = true))
        assertFalse(noticeTestControlVisible(journalPushOn = true, appNotificationsAllowed = true, journalChannelMuted = false, rowIsOn = false))
        assertFalse(noticeTestControlVisible(journalPushOn = true, appNotificationsAllowed = false, journalChannelMuted = false, rowIsOn = true))
    }

    @Test
    fun testNotesAndSwitchTransitions() {
        val sent = noticeTestNoteAfterPost(true)
        val failed = noticeTestNoteAfterPost(false)
        assertTrue(sent.sent && !sent.failed)
        assertTrue(!failed.sent && failed.failed)
        assertEquals(NoticeTestNote(sent = false, failed = true), noticeTestNoteShown(sent = true, failed = true))
        assertEquals(NoticeTestNote(sent = false, failed = false), noticeTestNoteAfterPairedSwitch(false, sent))
        assertEquals(NoticeTestNote(sent = false, failed = false), noticeTestNoteAfterPairedSwitch(false, failed))
        assertEquals(failed, noticeTestNoteAfterPairedSwitch(true, failed))
    }

    @Test
    fun pairedNoticeTestResponseRequiresExactVersionOneRequestedTrueAndHexId() {
        val id = "0123456789abcdef0123456789abcdef"
        assertTrue(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id","requested":true}"""))
        assertTrue(parsePairedNoticeTestResponse(200, """{"v":1,"id":"$id","requested":true,"extra":"ok"}"""))
        for (bad in listOf(
            """{"v":1.0,"id":"$id","requested":true}""",
            """{"v":"1","id":"$id","requested":true}""",
            """{"v":2,"id":"$id","requested":true}""",
            """{"v":1,"id":"${id.dropLast(1)}","requested":true}""",
            """{"v":1,"id":"${id.uppercase()}","requested":true}""",
            """{"v":1,"id":"$id","requested":false}""",
            """{"v":1,"id":"$id","requested":"true"}""",
            "",
            null,
        )) {
            assertFalse(parsePairedNoticeTestResponse(200, bad), "body=$bad")
        }
        for (status in listOf(null, 204, 400, 403, 404, 409, 500, 503)) {
            assertFalse(parsePairedNoticeTestResponse(status, """{"v":1,"id":"$id","requested":true}"""))
        }
    }

    @Test
    fun toggleSupportCopyAndTestRouting() {
        assertFalse(noticeToggleShowsSupportCopy(paired = false, historySupported = true))
        assertFalse(noticeToggleShowsSupportCopy(paired = true, historySupported = false))
        assertTrue(noticeToggleShowsSupportCopy(paired = true, historySupported = true))

        assertEquals(PairedNoticeTestPlan.PairedPost, pairedNoticeTestPlan(NoticeProbe.PageReady))
        assertEquals(PairedNoticeTestPlan.LegacyLocalTest, pairedNoticeTestPlan(NoticeProbe.ApiWithoutPage))
        assertEquals(PairedNoticeTestPlan.LegacyLocalTest, pairedNoticeTestPlan(NoticeProbe.Unsupported))
        assertEquals(PairedNoticeTestPlan.Fail, pairedNoticeTestPlan(NoticeProbe.Offline))
        assertEquals(PairedNoticeTestPlan.Fail, pairedNoticeTestPlan(NoticeProbe.Locked))
        assertEquals(PairedNoticeTestPlan.Fail, pairedNoticeTestPlan(NoticeProbe.Denied))
    }
}
