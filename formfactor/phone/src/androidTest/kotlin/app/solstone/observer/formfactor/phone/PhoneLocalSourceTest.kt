// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.i18n.phoneText
import app.solstone.core.screenshots.HistoryChoice
import app.solstone.core.screenshots.confirmLabel
import java.text.DateFormat
import java.util.Date
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneLocalSourceTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun importedFilesShowOnlyKnownLocalMetadataAndStillAllowRemoval() {
        val saved = 1_800_000_000_000L
        val known = PhoneImportRow("known", "notes.pdf", ImportRowKind.WAITING, savedAtMs = saved, bytesTotal = 12345L)
        val unknown = PhoneImportRow("unknown", "other.pdf", ImportRowKind.WAITING)
        var removed: String? = null
        compose.setContent {
            CompositionLocalProvider(LocalJournalConfirmed provides false) {
                PhoneImportPane(
                    state = PhoneImportPaneState(recent = ImportRecentState.UNPAIRED, rows = listOf(known, unknown)),
                    actions = PhoneImportActions(onRemove = { removed = it }),
                )
            }
        }
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val time = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(saved))
        compose.onNodeWithTag("importItem-known-metadata").performScrollTo().assertIsDisplayed()
            .assertTextContains(time, substring = true)
            .assertTextContains(android.text.format.Formatter.formatShortFileSize(context, 12345L), substring = true)
        compose.onNodeWithTag("importItem-unknown").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("importItem-unknown-metadata").assertDoesNotExist()
        compose.onNodeWithTag("importItem-unknown-remove")
            .performScrollTo()
            .assertTextContains(phoneText(IMPORT_REMOVE_ACTION_KEY), substring = false)
            .performClick()
        compose.onNodeWithText(phoneText(IMPORT_REMOVE_LOCAL_BODY_KEY)).assertIsDisplayed()
        compose.onNodeWithTag("importRemove-confirm")
            .assertTextContains(phoneText(IMPORT_REMOVE_ACTION_KEY), substring = false)
            .performClick()
        compose.runOnIdle { assertEquals("unknown", removed) }
    }

    @Test
    fun screenshotsThatCantBeReadOfferToTryAgainAndNoFolder() {
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides true,
                LocalPhoneScreenshots provides PhoneScreenshotsBinding(
                    state = PhoneScreenshotsState(isUnread = true),
                    onRetry = { calls += "retry" },
                ),
            ) { PhoneScreenshotsPane() }
        }
        compose.onNodeWithText(phoneText("android.screenshots.choosefolder")).assertDoesNotExist()
        compose.onNodeWithText(phoneText("android.screenshots.settings.unread")).assertExists()
        compose.onNodeWithText(phoneText("android.migration.try.again")).performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("retry"), calls) }
    }

    @Test
    fun returningScreenshotsNeedConfirmationForANewRangeButKeepRepairAndPause() {
        var confirmed by mutableStateOf(false)
        val returning = PhoneScreenshotsState(accessGranted = true, firstSetUp = false, reconfirm = true, previewCount = 3)
        var state by mutableStateOf(returning)
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides confirmed,
                LocalPhoneScreenshots provides PhoneScreenshotsBinding(
                    state = state,
                    onHistory = { calls += it.name },
                    onConfirm = { calls += "confirm" },
                    onChoose = { calls += "repair" },
                    onPause = { calls += "pause" },
                ),
            ) { PhoneScreenshotsPane() }
        }
        fun all() = compose.onNodeWithText(phoneText("android.screenshots.all"))
        fun confirm() = compose.onNodeWithText(confirmLabel(returning.history, 3))
        compose.onNodeWithTag("journalPrerequisite").assertExists()
        all().assertDoesNotExist()
        confirm().assertDoesNotExist()
        compose.runOnIdle { state = returning.copy(accessLost = true, accessGranted = false) }
        compose.onNodeWithText(phoneText("android.screenshots.choosefolder2")).performScrollTo().performClick()
        compose.runOnIdle { state = returning.copy(confirmed = true, enabled = true, reconfirm = false) }
        compose.onNodeWithText(phoneText("android.screenshots.pause")).performScrollTo().performClick()
        compose.runOnIdle {
            state = returning
            confirmed = true
        }
        all().performScrollTo().performClick()
        confirm().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("repair", "pause", HistoryChoice.ALL.name, "confirm"), calls) }
    }

    @Test
    fun localCalendarCanResumeWithoutChoosingANewSelectionOrHistory() {
        var confirmed by mutableStateOf(false)
        var state by mutableStateOf(PhoneCalendarPaneState())
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides confirmed,
                LocalPhoneCalendar provides PhoneCalendarBinding(
                    state = state,
                    onRequestPermission = { error("unexpected permission") },
                    onHistory = { calls += it },
                    onSelected = { id, _ -> calls += id.toString() },
                    onPrimary = { calls += "resume" },
                ),
            ) { PhoneCalendarPane() }
        }
        compose.onNodeWithTag("journalPrerequisite").assertExists()
        compose.runOnIdle {
            state = PhoneCalendarPaneState(
                permissionGranted = true, resume = true, confirmEnabled = true,
                rows = listOf(PhoneCalendarRow(11L, "Personal", selected = true, count = 1)),
            )
        }
        fun history() = compose.onNodeWithText(phoneText("android.calendar.all.phone"))
        history().assertDoesNotExist()
        compose.onNodeWithText("Personal").assertDoesNotExist()
        compose.onNodeWithText(phoneText("android.calendar.resume.calendar")).performScrollTo().performClick()
        compose.runOnIdle { confirmed = true }
        history().performScrollTo().performClick()
        compose.onNodeWithText("Personal").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(listOf("resume", "ALL", "11"), calls) }
    }

    @Test
    fun unpairedNeverEnabledScreenshotsShowsJournalSetupActionsAndHidesEmptyFacts() {
        var creates = 0
        var connects = 0
        compose.setContent {
            CompositionLocalProvider(LocalJournalConfirmed provides false) {
                PhoneTheme {
                    PhoneScreenshotsPane(
                        onCreateJournal = { creates++ },
                        onConnectJournal = { connects++ },
                    )
                }
            }
        }
        compose.onNodeWithTag("journalPrerequisite").assertIsDisplayed()
        compose.onNodeWithTag("journalPrerequisiteCreate").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("journalPrerequisiteConnect").performScrollTo().assertIsDisplayed().performClick()
        compose.onNodeWithTag("intakeSoFar-screenshots").assertDoesNotExist()
        compose.runOnIdle {
            assertEquals(1, creates)
            assertEquals(1, connects)
        }
    }

    @Test
    fun returningCalendarSetupOffersTurnOffOnlyWhileReturningOrEnabled() {
        var state by mutableStateOf(
            PhoneCalendarPaneState(
                permissionGranted = true,
                enabled = false,
                returningSetup = false,
                rows = listOf(PhoneCalendarRow(1L, "Work", selected = true, count = 2)),
            ),
        )
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides true,
                LocalPhoneCalendar provides PhoneCalendarBinding(
                    state = state,
                    onTurnOff = {
                        calls += "turnOff"
                        state = state.copy(enabled = false, returningSetup = false)
                    },
                ),
            ) { PhoneCalendarPane() }
        }
        fun turnOffButton() = compose.onNodeWithText(phoneText("android.calendar.turn.off"))

        // Brand-new first setup does not show Turn off.
        turnOffButton().assertDoesNotExist()

        // Returning setup shows Turn off and tapping it clears returningSetup.
        compose.runOnIdle { state = state.copy(returningSetup = true) }
        turnOffButton().performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("turnOff"), calls) }
        turnOffButton().assertDoesNotExist()
    }

    @Test
    fun returningScreenshotsSetupOffersTurnOffOnlyWhileHoldingBack() {
        var state by mutableStateOf(
            PhoneScreenshotsState(
                accessGranted = true,
                enabled = false,
                confirmed = false,
                firstSetUp = true,
                holdsBack = false,
                previewCount = 2,
            ),
        )
        val calls = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides true,
                LocalPhoneScreenshots provides PhoneScreenshotsBinding(
                    state = state,
                    onOff = {
                        calls += "off"
                        state = state.copy(firstSetUp = false, reconfirm = true, holdsBack = false)
                    },
                ),
            ) { PhoneScreenshotsPane() }
        }
        fun turnOffButton() = compose.onNodeWithText(phoneText("android.folders.turn.off"))

        // Brand-new first setup does not show Turn off.
        turnOffButton().assertDoesNotExist()

        // Returning setup (holdsBack == true while !enabled) shows Turn off and tapping it clears holdsBack.
        compose.runOnIdle { state = state.copy(holdsBack = true) }
        turnOffButton().performScrollTo().assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf("off"), calls) }
        // After turn-off (reconfirm == true, holdsBack == false), Turn off button is absent.
        turnOffButton().assertDoesNotExist()
    }
}
