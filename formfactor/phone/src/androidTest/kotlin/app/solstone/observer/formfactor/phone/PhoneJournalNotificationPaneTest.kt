// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.push.JournalNotificationRow
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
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
import org.junit.Rule
import org.junit.Test

class PhoneJournalNotificationPaneTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun anAdmissionWithoutPushOffersOnlyLocalSettings() {
        var settings = 0
        show(
            door = PhoneNoticeDoor(controlsAvailable = false, onOpened = { error("legacy probe") }),
            journalPushOn = true, onOpenSettings = { settings++ },
            onSendTest = { error("legacy test") },
            onChooseJournalDeliveryApp = { error("legacy picker") },
            onJournalPushChange = { error("legacy switch") },
        )
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsHistory").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsPair").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsOpenSettings").performClick()
        composeTestRule.runOnIdle { assertEquals(1, settings) }
    }

    @Test
    fun currentAdmissionOverridesOnlyTheLoadedUnpairedReading() {
        val saved = PhoneStatusModel(false, false, 0, false, false, true, false)
        fun detail(active: Boolean) = phoneDefaultDetailStatusOf(
            app.solstone.observer.harness.LoadState.Loaded(
                PhoneStatusSnapshot(saved.withAdmission(active), emptyList()),
            ),
        )
        for (active in listOf(true, false, true)) {
            val status = detail(active)
            if (active) {
                val shown = (status as PhoneDefaultDetailStatus.Paired).snapshot.status
                assertTrue(shown.paired && shown.online)
            } else assertTrue(status is PhoneDefaultDetailStatus.Unpaired)
        }
    }

    @Test fun forgetNeverRetargetsAnOpenDialog() = checkRemovalDialog(false)

    @Test fun unpairNeverRetargetsAnOpenDialog() = checkRemovalDialog(true)

    private fun checkRemovalDialog(device: Boolean) {
        val first = Any()
        val removal = androidx.compose.runtime.mutableStateOf(PhoneRemoval(first, enabled = false))
        val title = phoneText(if (device) "android.shelf.unpair.device" else "android.shelf.forget.journal.n2")
        val label = phoneText(if (device) "android.shelf.unpair" else "android.shelf.forget")
        val row = if (device) composeTestRule.onNodeWithText(label) else composeTestRule.onNodeWithTag("yourJournalForget")
        composeTestRule.setContent {
            CompositionLocalProvider(LocalPhoneRemoval provides removal.value) {
                if (device) {
                    PhoneThisDevicePane(
                        version = "1", hapticsEnabled = false, onHapticsChanged = {},
                        onOpenTechnicalDetails = {}, onOpenEventLog = {}, onOpenProblemReports = {},
                        paired = true, onUnpair = { error("unexpected unpair") },
                    )
                } else PhoneYourJournalPane(
                    paired = true, onConnectJournal = {}, onForgetJournal = { error("unexpected forget") },
                )
            }
        }
        row.performClick()
        composeTestRule.onNodeWithText(title).assertExists()
        composeTestRule.onNodeWithTag("phoneRemovalConfirm").assertIsNotEnabled()
        composeTestRule.runOnIdle { removal.value = PhoneRemoval(Any(), enabled = true) }
        composeTestRule.onNodeWithText(title).assertDoesNotExist()
        composeTestRule.onNodeWithTag("phoneRemovalConfirm").assertDoesNotExist()
    }

    private fun show(
        door: PhoneNoticeDoor = PhoneNoticeDoor(),
        paired: Boolean = true,
        tablet: Boolean = false,
        appNotificationsAllowed: Boolean = true,
        journalChannelBlocked: Boolean = false,
        testSent: Boolean = false,
        testFailed: Boolean = false,
        journalPushOn: Boolean = false,
        journalNotificationRow: JournalNotificationRow? = null,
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
            CompositionLocalProvider(LocalPhoneNoticeDoor provides door) {
                PhoneNotificationsPane(
                    appNotificationsAllowed = appNotificationsAllowed,
                    journalChannelBlocked = journalChannelBlocked,
                    paired = paired,
                    tablet = tablet,
                    testSent = testSent,
                    testFailed = testFailed,
                    onOpenSettings = onOpenSettings,
                    onSendTest = onSendTest,
                    onPair = onPair,
                    onConnectionDetails = onConnectionDetails,
                    onGetNtfy = onGetNtfy,
                    journalNotificationRow = journalNotificationRow,
                    onChooseJournalDeliveryApp = onChooseJournalDeliveryApp,
                    journalPushOn = journalPushOn,
                    onJournalPushChange = onJournalPushChange,
                    journalDeliveredBy = journalDeliveredBy,
                )
            }
        }
    }

    @Test
    fun pairedEntryInvokesOnOpenedAndUnpairedIgnoresDoorStates() {
        var opened = 0
        var pairedClicks = 0
        var earlier = 0
        show(
            door = PhoneNoticeDoor(
                stateId = NOTICE_STATE_NOT_READY,
                probeKey = "scope-1|true",
                onEarlier = { earlier++ },
                onOpened = { opened++ },
            ),
            paired = false,
            onPair = { pairedClicks++ },
        )
        assertEquals(0, opened)
        composeTestRule.onNodeWithTag("notificationsHistory").assertDoesNotExist()
        composeTestRule.onNodeWithTag(NOTICE_STATE_NOT_READY).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsPair").performClick()
        assertEquals(1, pairedClicks)
        assertEquals(0, earlier)
    }

    @Test
    fun pairedEntryTriggersSupportProbeCallback() {
        var opened = 0
        show(
            door = PhoneNoticeDoor(probeKey = "scope-1|true", onOpened = { opened++ }),
            paired = true,
            journalPushOn = false,
        )
        composeTestRule.waitForIdle()
        assertEquals(1, opened)
        composeTestRule.onNodeWithTag("notificationsHistory").assertIsDisplayed()
    }

    @Test
    fun offlineDoorKeepsRetryBesideConnectionDetails() {
        var details = 0
        var retried = 0
        show(
            door = PhoneNoticeDoor(stateId = NOTICE_STATE_OFFLINE, onRetry = { retried++ }),
            onConnectionDetails = { details++ },
        )
        composeTestRule.onNodeWithTag(NOTICE_STATE_OFFLINE).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsHistory").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsConnection").performClick()
        composeTestRule.onNodeWithTag("notificationsNoticeRetry").performClick()
        assertEquals(1, details)
        assertEquals(1, retried)
    }

    @Test
    fun lockedDoorRetriesHeldTap() {
        var retried = 0
        var earlier = 0
        show(
            door = PhoneNoticeDoor(stateId = NOTICE_STATE_LOCKED, onRetry = { retried++ }, onEarlier = { earlier++ }),
        )
        composeTestRule.onNodeWithTag(NOTICE_STATE_LOCKED).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(1, retried)
        assertEquals(0, earlier)
    }

    @Test
    fun unsupportedDoorKeepsOpenRow() {
        var retried = 0
        show(
            door = PhoneNoticeDoor(stateId = NOTICE_STATE_UNSUPPORTED, onRetry = { retried++ }),
        )
        composeTestRule.onNodeWithTag(NOTICE_STATE_UNSUPPORTED).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun notReadyItemDoorShowsItemSentence() {
        var retried = 0
        show(
            door = PhoneNoticeDoor(stateId = NOTICE_STATE_NOT_READY, openIsItem = true, onRetry = { retried++ }),
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.item")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.failed")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsNoticeRetry").performClick()
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(2, retried)
    }

    @Test
    fun notReadyListDoorShowsListSentence() {
        show(
            door = PhoneNoticeDoor(stateId = NOTICE_STATE_NOT_READY, openIsItem = false),
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.failed")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.history.item")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsHistory").assertIsDisplayed()
    }

    @Test
    fun historyPrecedesLocalAlertsAndFiresOnEarlier() {
        var earlier = 0
        show(door = PhoneNoticeDoor(onEarlier = { earlier++ }))
        val history = composeTestRule.onNodeWithTag("notificationsHistorySection").fetchSemanticsNode().boundsInRoot.top
        val local = composeTestRule.onNodeWithTag("notificationsLocalSection").fetchSemanticsNode().boundsInRoot.top
        assertTrue(history < local)
        composeTestRule.onNodeWithTag("notificationsHistory").performClick()
        assertEquals(1, earlier)
    }

    @Test
    fun toggleSublinesFollowHistorySupportAndDeviceNoun() {
        show(
            door = PhoneNoticeDoor(historySupported = true),
            tablet = false,
            journalPushOn = true,
            journalNotificationRow = JournalNotificationRow.On,
            testSent = true,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.on.phone")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.sent.phone")).assertIsDisplayed()
    }

    @Test
    fun unsupportedJournalOmitsSpeculativeToggleSubline() {
        show(
            door = PhoneNoticeDoor(historySupported = false),
            tablet = false,
            journalPushOn = true,
            journalNotificationRow = JournalNotificationRow.On,
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.on.phone")).assertDoesNotExist()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertDoesNotExist()
    }

    @Test
    fun switchOffShowsOffSublineWhenSupportedAndHidesDeliveryAndTest() {
        show(
            door = PhoneNoticeDoor(historySupported = true),
            journalPushOn = false,
            journalNotificationRow = JournalNotificationRow.NeedsDeliveryApp,
            journalDeliveredBy = "ntfy",
        )
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").assertIsOff()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.local.off")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsGetNtfy").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsDeliveredBy").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
    }

    @Test
    fun permissionDeniedWinsOverMutedChannel() {
        show(appNotificationsAllowed = false, journalChannelBlocked = true)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.perm.denied")).assertIsDisplayed()
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.channel.blocked")).assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsOpenSettings").assertIsDisplayed()
    }

    @Test
    fun mutedJournalChannelShowsChannelBlockedLine() {
        show(appNotificationsAllowed = true, journalChannelBlocked = true)
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.channel.blocked")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsOpenSettings").assertIsDisplayed()
    }

    @Test
    fun readyNamesDeliveryAppAndOffersSendTest() {
        var chose = 0
        show(
            journalPushOn = true,
            journalNotificationRow = JournalNotificationRow.On,
            journalDeliveredBy = "ntfy",
            onChooseJournalDeliveryApp = { chose++ },
        )
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").assertIsOn()
        composeTestRule.onNodeWithTag("notificationsDeliveredBy").performClick()
        assertEquals(1, chose)
        composeTestRule.onNodeWithTag("notificationsSendTest").assertIsDisplayed()
    }

    @Test
    fun needsDeliveryAppOpensNtfyLinkAndHidesSendTest() {
        var url: String? = null
        show(
            tablet = true,
            journalPushOn = true,
            journalNotificationRow = JournalNotificationRow.NeedsDeliveryApp,
            onGetNtfy = { url = it },
        )
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
        composeTestRule.onNodeWithTag("notificationsGetNtfy").performClick()
        assertEquals(JOURNAL_NTFY_URL, url)
    }

    @Test
    fun choosingDeliveryOpensTheChooserInsteadOfOfferingATest() {
        var chose = 0
        show(
            journalPushOn = true,
            journalNotificationRow = JournalNotificationRow.ChooseDeliveryApp,
            onChooseJournalDeliveryApp = { chose++ },
        )
        composeTestRule.onNodeWithTag("notificationsChooseApp").performClick()
        assertEquals(1, chose)
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
    }

    @Test
    fun insecureDeliveryDoesNotOfferATest() {
        show(journalPushOn = true, journalNotificationRow = JournalNotificationRow.InsecureAddress)
        composeTestRule.onNodeWithTag("notice-up-insecure").assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
    }

    @Test
    fun stoppedDeliveryNamesTheAppInsteadOfOfferingATest() {
        show(journalPushOn = true, journalNotificationRow = JournalNotificationRow.DeliveryAppStopped("Test Courier"))
        composeTestRule.onNodeWithText("Test Courier", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsSendTest").assertDoesNotExist()
    }

    @Test
    fun failureNoteWinsOverSentNoteAndSwitchReportsChange() {
        val changes = mutableListOf<Boolean>()
        show(
            journalPushOn = true,
            journalNotificationRow = JournalNotificationRow.On,
            testSent = true,
            testFailed = true,
            onJournalPushChange = { changes += it },
        )
        composeTestRule.onNodeWithText(phoneText("android.phone.notice.test.failed")).assertIsDisplayed()
        composeTestRule.onNodeWithTag("notificationsJournalSwitch").performClick()
        assertEquals(listOf(false), changes)
    }
}
