// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneObserverScreenVisibilityTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val connectedStatus = PhoneStatusModel(
        paired = true,
        online = true,
        pendingCount = 0,
        hasContentPending = false,
        awaitingMarkConfirmation = false,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
    )

    private val loadedAudio = LoadState.Loaded(
        SourcesReadModel(
            observer = ObserverStatus(SourceState.ON, ReasonCode.NONE),
            sources = listOf(SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE)),
        ),
    )

    @Test
    fun compactRoutesWelcomeNegativeTwinsAndUnmountEmitAccurateVisibility() {
        var latest by mutableStateOf(PhoneScreenVisibility.Hidden)
        var showScreen by mutableStateOf(true)
        var showWelcome by mutableStateOf(true)
        var journalPaired by mutableStateOf(false)
        var incomingDetail by mutableStateOf<Pair<Long, PhoneRoute>?>(null)

        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(412.dp, 892.dp))) {
                if (showScreen) {
                    PhoneObserverScreen(
                        deck = PhoneObserverDeckState(
                            loadState = loadedAudio,
                            status = connectedStatus.copy(paired = journalPaired),
                            defaultDetailStatus = PhoneDefaultDetailStatus.Paired(
                                PhoneStatusSnapshot(connectedStatus, emptyList()),
                            ),
                            showWelcome = showWelcome,
                        ),
                        journalState = PhoneJournalShellState(paired = journalPaired),
                        navigation = PhoneNavigationInputs(
                            incomingDetail = incomingDetail,
                            onVisibilityChanged = { latest = it },
                        ),
                        posture = Posture(),
                    )
                }
            }
        }

        // Welcome screen reports Hidden.
        composeRule.waitForIdle()
        assertEquals(PhoneScreenVisibility.Hidden, latest)

        // Negative twin 1: showWelcome = true + incomingDetail != null bypasses Welcome and reports route.
        composeRule.runOnIdle { incomingDetail = 1L to PhoneRoute.ThisDevice }
        composeRule.waitForIdle()
        assertEquals(PhoneScreenVisibility(activeDetailRoute = PhoneRoute.ThisDevice), latest)
        assertFalse(latest.shouldPollImports() || latest.shouldPollIntake() || latest.shouldPollWatch())

        // Navigate via incomingDetail to AddMore and CalendarSetup.
        composeRule.runOnIdle { incomingDetail = 2L to PhoneRoute.AddMore }
        composeRule.waitForIdle()
        assertEquals(PhoneScreenVisibility(activeDetailRoute = PhoneRoute.AddMore), latest)
        assertTrue(latest.shouldPollWatch())
        assertFalse(latest.shouldPollImports() || latest.shouldPollIntake())

        composeRule.runOnIdle { incomingDetail = 3L to PhoneRoute.CalendarSetup }
        composeRule.waitForIdle()
        assertEquals(PhoneScreenVisibility(activeDetailRoute = PhoneRoute.CalendarSetup), latest)
        assertTrue(latest.shouldPollIntake())
        assertFalse(latest.shouldPollImports() || latest.shouldPollWatch())

        // Navigate back to Home via Up button, with showWelcome still true + journalPaired true (negative twin 2).
        composeRule.runOnIdle {
            journalPaired = true
            incomingDetail = null
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("phoneUp").performClick()
        composeRule.waitForIdle()
        assertTrue(latest.homeVisible)
        assertTrue(latest.shouldPollImports() && latest.shouldPollIntake() && latest.shouldPollWatch())

        // Tapping status pill opens compact Status popup over Home.
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.waitForIdle()
        assertTrue(latest.homeVisible && latest.statusVisible)

        // Unmounting resets visibility to Hidden via DisposableEffect.
        composeRule.runOnIdle { showScreen = false }
        composeRule.waitForIdle()
        assertEquals(PhoneScreenVisibility.Hidden, latest)
    }

    @Test
    fun twoPaneHideHomeDistinguishesRestingDefaultDetailRestingJournalAndDetailOverStatus() {
        var latest by mutableStateOf(PhoneScreenVisibility.Hidden)
        var journalRests by mutableStateOf(false)
        var technicalDetailsRequest by mutableStateOf(0L)

        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(960.dp, 840.dp))) {
                PhoneObserverScreen(
                    deck = PhoneObserverDeckState(
                        loadState = loadedAudio,
                        status = connectedStatus,
                        defaultDetailStatus = PhoneDefaultDetailStatus.Paired(
                            PhoneStatusSnapshot(connectedStatus, emptyList()),
                        ),
                    ),
                    journalState = PhoneJournalShellState(
                        paired = true,
                        sheetOpen = journalRests,
                        rests = journalRests,
                    ),
                    navigation = PhoneNavigationInputs(
                        technicalDetailsRequest = technicalDetailsRequest,
                        onVisibilityChanged = { latest = it },
                    ),
                    posture = Posture(),
                    journal = { Box(Modifier.fillMaxSize()) },
                )
            }
        }

        // Two-pane with Home visible and resting PhoneDefaultDetailPane (!journalRests).
        composeRule.waitForIdle()
        assertTrue(latest.homeVisible && latest.defaultDetailRestingVisible)

        // Hiding Home leaves resting PhoneDefaultDetailPane visible (imports + intake ON, watch OFF).
        composeRule.onNodeWithTag("phoneHideHome").performClick()
        composeRule.waitForIdle()
        assertFalse(latest.homeVisible)
        assertTrue(latest.defaultDetailRestingVisible)
        assertTrue(latest.shouldPollImports() && latest.shouldPollIntake())
        assertFalse(latest.shouldPollWatch())

        // Switching to resting journal with Home hidden pauses all polling.
        composeRule.runOnIdle { journalRests = true }
        composeRule.waitForIdle()
        assertEquals(PhoneScreenVisibility.Hidden, latest)

        // Opening Status on top from Home, then pushing TechnicalDetails over Status.
        composeRule.onNodeWithTag("phoneShowHome").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.waitForIdle()
        assertTrue(latest.homeVisible && latest.statusVisible)

        composeRule.runOnIdle { technicalDetailsRequest = 1L }
        composeRule.waitForIdle()
        assertFalse(latest.statusVisible)
        assertEquals(PhoneRoute.TechnicalDetails, latest.activeDetailRoute)
    }
}
