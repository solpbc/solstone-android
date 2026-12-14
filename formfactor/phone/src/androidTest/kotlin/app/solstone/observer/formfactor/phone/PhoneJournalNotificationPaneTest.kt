// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.solstone.core.i18n.phoneText
import app.solstone.core.push.NOTICE_STATE_LOCKED
import app.solstone.core.push.NOTICE_STATE_NOT_READY
import app.solstone.core.push.NOTICE_STATE_OFFLINE
import app.solstone.core.push.NOTICE_STATE_UNSUPPORTED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class PhoneJournalNotificationPaneTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Before
    fun resetNoticeDoor() {
        PhoneNoticeDoorState.current = PhoneNoticeDoor()
    }

    private fun show(
        paired: Boolean = true,
        tablet: Boolean = false,
        appNotificationsAllowed: Boolean = true,
        journalChannelBlocked: Boolean = false,
        unreadCount: Int? = null,
        testSent: Boolean = false,
        testFailed: Boolean = false,
        journalPushEnabled: Boolean = false,
        journalPushOn: Boolean = false,
        journalNotificationRow: PhoneJournalNotificationRow? = null,
        journalDeliveredBy: String? = null,
        onOpenSettings: () -> Unit = {},
        onSendTest: () -> Unit = {},
        onPair: () -> Unit = {},
        onConnectionDetails: () -> Unit = {},
        onGetNtfy: (String) -> Unit = {},
        onChooseJournalDeliveryApp: () -> Unit = {},
        onJournalPushChange: (Boolean) -> Unit = {},
    ) {
        composeTestRule.setContent {
            PhoneNotificationsPane(
                appNotificationsAllowed = appNotificationsAllowed,
                journalChannelBlocked = journalChannelBlocked,
                paired = paired,
                tablet = tablet,
                unreadCount = unreadCount,
                testSent = testSent,
                testFailed = testFailed,
                onOpenSettings = onOpenSettings,
                onSendTest = onSendTest,
                onPair = onPair,
                onConnectionDetails = onConnectionDetails,
                onGetNtfy = onGetNtfy,
                journalPushEnabled = journalPushEnabled,
                journalNotificationRow = journalNotificationRow,
                onChooseJournalDeliveryApp = onChooseJournalDeliveryApp,
                journalPushOn = journalPushOn,
                onJournalPushChange = onJournalPushChange,
                journalDeliveredBy = journalDeliveredBy,
            )
        }
    }

    @Test
    fun historyStaysOpenWhenAlertsAreOff() {
        show(journalPushEnabled = true, journalPushOn = false)
        composeTestRule.onNodeWithTag("notificationsHistory").assertIsDisplayed()
    }

    @Test
    fun unpairedIgnoresANotReadyDoor() {
        var pairedClicks = 0
        var opened = 0
        PhoneNoticeDoorState.current = PhoneNoticeDoor(
            stateId = NOTICE_STATE_NOT_READY,
            onEarlier = { opened++ },
        )
        show(paired = false, onPair = { pairedClicks++ })
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.unpaired")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.pair")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsHistory").assertDoesNotExist()
        composeTestRule.onNodeWithTag(NOTICE_STATE_NOT_READY).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsConnection").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsPair").performClick()
        assertEquals(1, pairedClicks)
        assertEquals(0, opened)
    }

    @Test
    fun unpairedIgnoresAnOfflineDoor() {
        PhoneNoticeDoorState.current = PhoneNoticeDoor(stateId = NOTICE_STATE_OFFLINE)
        show(paired = false)
        composeTestRule.onNodeWithTag(NOTICE_STATE_OFFLINE).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsConnection").assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.offline")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsPair").assertIsDisplayed()
    }

    @Test
    fun offlineKeepsRetryBesideConnectionDetails() {
        var details = 0
        var retried = 0
        PhoneNoticeDoorState.current = PhoneNoticeDoor(stateId = NOTICE_STATE_OFFLINE, onRetry = { retried++ })
        show(onConnectionDetails = { details++ }, unreadCount = 3)
        composeTestRule.onNodeWithTag(NOTICE_STATE_OFFLINE).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.offline")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsHistory").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsUnread").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsConnection").performClick()
        assertEquals(1, details)
        assertEquals(0, retried)
        composeTestRule.onNodeWithTag("notificationsNoticeRetry").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun lockedOpenRetriesTheHeldTap() {
        var retried = 0
        var earlier = 0
        PhoneNoticeDoorState.current = PhoneNoticeDoor(
            stateId = NOTICE_STATE_LOCKED,
            onRetry = { retried++ },
            onEarlier = { earlier++ },
        )
        show(unreadCount = 3)
        composeTestRule.onNodeWithTag(NOTICE_STATE_LOCKED).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsUnread").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(1, retried)
        assertEquals(0, earlier)
    }

    @Test
    fun unsupportedKeepsAnOpenRow() {
        var retried = 0
        PhoneNoticeDoorState.current = PhoneNoticeDoor(stateId = NOTICE_STATE_UNSUPPORTED, onRetry = { retried++ })
        show()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.older")).assertIsDisplayed()
        composeTestRule.onNodeWithTag(NOTICE_STATE_UNSUPPORTED).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun notReadyUsesTheItemSentenceWhenTheOpenIsAnItem() {
        var retried = 0
        var earlier = 0
        PhoneNoticeDoorState.current = PhoneNoticeDoor(
            stateId = NOTICE_STATE_NOT_READY,
            openIsItem = true,
            onRetry = { retried++ },
            onEarlier = { earlier++ },
        )
        show()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.item")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.failed")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.offline")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsNoticeRetry").performClick()
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(2, retried)
        assertEquals(0, earlier)
    }

    @Test
    fun notReadyUsesTheListSentenceOtherwise() {
        PhoneNoticeDoorState.current = PhoneNoticeDoor(stateId = NOTICE_STATE_NOT_READY, openIsItem = false)
        show()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.failed")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.item")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsHistory").assertIsDisplayed()
    }

    @Test
    fun aNullCountShowsTheOpenRowWithoutACountLine() {
        var earlier = 0
        PhoneNoticeDoorState.current = PhoneNoticeDoor(onEarlier = { earlier++ })
        show(unreadCount = null)
        composeTestRule.onNodeWithTag("notificationsHistory").assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsUnread").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsCaughtUp").assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notifications")).assertDoesNotExist()
        val history = composeTestRule.onNodeWithTag("notificationsHistorySection").fetchSemanticsNode().boundsInRoot.top
        val local = composeTestRule.onNodeWithTag("notificationsLocalSection").fetchSemanticsNode().boundsInRoot.top
        assertTrue(history < local)
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(1, earlier)
    }

    @Test
    fun zeroShowsCaughtUp() {
        show(unreadCount = 0)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.caughtup")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsUnread").assertDoesNotExist()
    }

    @Test
    fun aCountShowsTheUnreadLine() {
        show(unreadCount = 3)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.unread", "count" to "3")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.caughtup")).assertDoesNotExist()
    }

    @Test
    fun thePhoneNounFollowsThePhoneFlag() {
        PhoneNoticeDoorState.current = PhoneNoticeDoor(historySupported = true)
        show(
            tablet = false,
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.On,
            testSent = true,
        )
        val phone = phoneText("android.phone.notice.device.phone")
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.phone")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.on", "device" to phone)).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.toggle")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertIsDisplayed()
    }

    @Test
    fun unknownOrUnsupportedJournalOmitsSpeculativeToggleOnSubline() {
        show(
            tablet = false,
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.On,
        )
        val phone = phoneText("android.phone.notice.device.phone")
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.toggle")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.on", "device" to phone)).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertDoesNotExist()
    }

    @Test
    fun unknownOrUnsupportedJournalOmitsSpeculativeToggleOffSubline() {
        show(
            journalPushEnabled = true,
            journalPushOn = false,
            appNotificationsAllowed = true,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.toggle")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.shelf.off.until.turn.journal.encrypts")).assertDoesNotExist()
    }

    @Test
    fun unpairedOmitsToggleSublineEvenIfDoorFlagWasSet() {
        PhoneNoticeDoorState.current = PhoneNoticeDoor(historySupported = true)
        show(
            paired = false,
            journalPushEnabled = true,
            journalPushOn = false,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.toggle")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertDoesNotExist()
    }

    @Test
    fun theTabletNounFollowsTheTabletFlag() {
        show(
            tablet = true,
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.NeedsDeliveryApp,
        )
        val tablet = phoneText("android.phone.notice.device.tablet")
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.tablet")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.up.missing", "device" to tablet)).assertIsDisplayed()
    }

    @Test
    fun theOffSentenceReplacesTheOldSwitchCopy() {
        PhoneNoticeDoorState.current = PhoneNoticeDoor(historySupported = true)
        show(journalPushEnabled = true, journalPushOn = false, appNotificationsAllowed = true)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.off.until.turn.journal.encrypts")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
    }

    @Test
    fun appLevelOffWinsOverAMutedChannel() {
        show(appNotificationsAllowed = false, journalChannelBlocked = true)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.perm.denied")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.channel.blocked")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.perm.cta")).assertIsDisplayed()
        assertNotes()
    }

    @Test
    fun aMutedJournalChannelShowsTheBlockedLine() {
        show(appNotificationsAllowed = true, journalChannelBlocked = true)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.channel.blocked")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.perm.denied")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsOpenSettings").assertIsDisplayed()
        assertNotes()
    }

    @Test
    fun anOpenChannelShowsNoSettingsRow() {
        show(appNotificationsAllowed = true, journalChannelBlocked = false)
        composeTestRule.onNodeWithTag("notificationsOpenSettings").assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.perm.denied")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.channel.blocked")).assertDoesNotExist()
        assertNotes()
    }

    @Test
    fun switchOffHidesUnifiedPushAndTheTest() {
        show(
            journalPushEnabled = true,
            journalPushOn = false,
            journalNotificationRow = PhoneJournalNotificationRow.NeedsDeliveryApp,
            journalDeliveredBy = "ntfy",
            appNotificationsAllowed = true,
        )
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").assertIsOff()
        composeTestRule.onNodeWithTag("notificationsGetNtfy").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsDeliveredBy").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.shelf.not.reaching.phone")).assertDoesNotExist()
    }

    @Test
    fun readyNamesTheDeliveryApp() {
        var chose = 0
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.On,
            journalDeliveredBy = "ntfy",
            onChooseJournalDeliveryApp = { chose++ },
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.up.ready", "delivery_app" to "ntfy")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsDeliveredBy").performClick()
        assertEquals(1, chose)
        composeTestRule.onNodeWithTag("notificationsSendTest").assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").assertIsOn()
    }

    @Test
    fun readyWithoutANameStillSendsATest() {
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.On,
            journalDeliveredBy = null,
        )
        composeTestRule.onNodeWithTag("notificationsDeliveredBy").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertIsDisplayed()
    }

    @Test
    fun needsAnAppOpensTheNtfyPageAndDropsTheOldNote() {
        var url: String? = null
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.NeedsDeliveryApp,
            onGetNtfy = { url = it },
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.up.missing", "device" to phoneText("android.phone.notice.device.phone"))).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.get.ntfy")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.not.reaching.phone")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.shelf.notifications.from.journal.need.separate")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsGetNtfy").performClick()
        assertEquals(JOURNAL_NTFY_URL, url)
    }

    @Test
    fun chooseDropsTheOldRows() {
        var chose = 0
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.ChooseDeliveryApp,
            onChooseJournalDeliveryApp = { chose++ },
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.up.choose")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsChooseApp").performClick()
        assertEquals(1, chose)
    }

    @Test
    fun insecureDropsTheOldRows() {
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.InsecureAddress,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.up.insecure")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.not.reaching.phone")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.shelf.app.that.delivers.notifications.uses")).assertDoesNotExist()
    }

    @Test
    fun stoppedDropsTheOldRows() {
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.DeliveryAppStopped("Ntfy"),
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.up.stopped", "delivery_app" to "Ntfy")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.not.reaching.phone")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.shelf.app.installed.but.needs.be", "app" to "Ntfy")).assertDoesNotExist()
    }

    @Test
    fun flagOffStillOffersATestWhenAppAlertsAreAllowed() {
        show(journalPushEnabled = false, appNotificationsAllowed = true, journalNotificationRow = PhoneJournalNotificationRow.On)
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsDeliveredBy").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertIsDisplayed()
    }

    @Test
    fun aSentNoteShowsTheSentSentence() {
        val phone = phoneText("android.phone.notice.device.phone")
        show(testSent = true, testFailed = false, appNotificationsAllowed = true)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.couldn.t.send.test.notification")).assertDoesNotExist()
    }

    @Test
    fun aFailedNoteShowsTheFailureSentence() {
        val phone = phoneText("android.phone.notice.device.phone")
        show(testSent = false, testFailed = true)
        composeTestRule.onNodeWithText(phoneText("android.shelf.couldn.t.send.test.notification")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertDoesNotExist()
    }

    @Test
    fun noTestNoteHidesBothSentences() {
        val phone = phoneText("android.phone.notice.device.phone")
        show(testSent = false, testFailed = false)
        composeTestRule.onNodeWithText(phoneText("android.shelf.couldn.t.send.test.notification")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertDoesNotExist()
    }

    @Test
    fun aHandedFailureWinsOverASentNote() {
        val phone = phoneText("android.phone.notice.device.phone")
        show(testSent = true, testFailed = true)
        composeTestRule.onNodeWithText(phoneText("android.shelf.couldn.t.send.test.notification")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertDoesNotExist()
    }

    @Test
    fun journalModeFailureShowsPairedFailureSentenceWithoutSettingsCopy() {
        val phone = phoneText("android.phone.notice.device.phone")
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.On,
            testSent = false,
            testFailed = true,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.failed")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.couldn.t.send.test.notification")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertDoesNotExist()
    }

    @Test
    fun journalModeFailureWinsOverSentWithoutSettingsCopy() {
        val phone = phoneText("android.phone.notice.device.phone")
        show(
            journalPushEnabled = true,
            journalPushOn = true,
            journalNotificationRow = PhoneJournalNotificationRow.On,
            testSent = true,
            testFailed = true,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.failed")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.shelf.couldn.t.send.test.notification")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent", "device" to phone)).assertDoesNotExist()
    }

    @Test
    fun theSwitchReportsTheOwnersChoice() {
        val changes = mutableListOf<Boolean>()
        show(journalPushEnabled = true, onJournalPushChange = { changes += it })
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").performClick()
        assertEquals(listOf(true), changes)
    }

    private fun assertNotes() {
        composeTestRule.onNodeWithText(phoneText("android.shelf.when.there.s.something.worth")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.push.short.heads.up.never.content")).assertIsDisplayed()
    }
}
