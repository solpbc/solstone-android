// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
class PhoneDefaultDetailPaneTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun pairedOfflineShowsWaitingSourceAndOpeningItReplacesDefaultDetail() {
        val audio = source("audio")
        val snapshot = snapshot(paired = true, online = false, pendingCount = 2, waiting = listOf(audio))

        setWideContent(
            status = snapshot.status,
            detailStatus = PhoneDefaultDetailStatus.Paired(snapshot),
            sources = listOf(audio),
        )

        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultStatusHeading").assertIsDisplayed()
        composeRule.onNodeWithText("on this device").assertIsDisplayed()
        composeRule.onNodeWithTag("waitingRow-audio").performClick()

        composeRule.onNodeWithTag(VERDICT_TEST_TAG).assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultDetail").assertDoesNotExist()
    }

    @Test
    fun pairedCaughtUpUsesTheSameDefaultCarrier() {
        val snapshot = snapshot(paired = true, online = true, pendingCount = 0)

        setWideContent(
            status = snapshot.status,
            detailStatus = PhoneDefaultDetailStatus.Paired(snapshot),
        )

        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
        composeRule.onNodeWithText("all caught up").assertIsDisplayed()
        composeRule.onNodeWithText("everything is in your journal").assertIsDisplayed()
    }

    @Test
    fun anUnseenGapReplacesAllCaughtUpAndStillSaysConnected() {
        val now = System.currentTimeMillis()
        val snapshot = snapshot(
            paired = true,
            online = true,
            pendingCount = 0,
            gapLosses = listOf(PhoneGapLoss("loss", now, now, false)),
            gateOpen = true,
        )
        setWideContent(status = snapshot.status, detailStatus = PhoneDefaultDetailStatus.Paired(snapshot))
        assertTextShown("there's a gap in your journal")
        assertTextShown("some of what you shared today didn't reach it.")
        composeRule.onNodeWithText("all caught up").assertDoesNotExist()
        assertTextShown("connected")
    }

    @Test
    fun unseenUnknownNeverDrawsAllCaughtUp() {
        val snapshot = snapshot(
            paired = true,
            online = true,
            pendingCount = 0,
            unknownPresent = true,
            gateOpen = true,
        )
        setWideContent(status = snapshot.status, detailStatus = PhoneDefaultDetailStatus.Paired(snapshot))
        assertTextShown("an unfinished item couldn't be checked")
        assertTextShown("on this device")
        composeRule.onNodeWithText("all caught up").assertDoesNotExist()
        assertTextShown("connected")
    }

    @Test
    fun calendarHeldShowsTheGapBesideTheJournalUpdate() {
        val now = System.currentTimeMillis()
        val snapshot = snapshot(
            paired = true,
            online = true,
            pendingCount = 0,
            gapLosses = listOf(PhoneGapLoss("loss", now, now, false)),
            gateOpen = true,
            calendarHeldForJournal = true,
        )
        setWideContent(status = snapshot.status, detailStatus = PhoneDefaultDetailStatus.Paired(snapshot))
        assertTextShown("connected")
        assertTextShown("journal needs an update")
        assertTextShown("there's a gap in your journal")
        composeRule.onNodeWithText("all caught up").assertDoesNotExist()
    }

    @Test
    fun aPendingCountStillShowsTheGap() {
        val now = System.currentTimeMillis()
        val snapshot = snapshot(
            paired = true,
            online = true,
            pendingCount = 3,
            gapLosses = listOf(PhoneGapLoss("loss", now, now, false)),
            gateOpen = true,
        )
        setWideContent(status = snapshot.status, detailStatus = PhoneDefaultDetailStatus.Paired(snapshot))
        assertTextShown("3")
        assertTextShown("there's a gap in your journal")
        composeRule.onNodeWithText("all caught up").assertDoesNotExist()
    }

    @Test
    fun unpairedShowsTheJournalSetupBesideTheDeckAndConnectsOnce() {
        var connections = 0

        setWideContent(
            status = PhoneStatusModel(false, false, 0, false, false, recoveryCompleted = true, audioAwaitingCustody = false),
            detailStatus = PhoneDefaultDetailStatus.Unpaired(),
            onConnectJournal = { connections += 1 },
        )

        composeRule.onNodeWithTag("deck").assertIsDisplayed()
        composeRule.onNodeWithTag("journalMarkPill").assertDoesNotExist()
        composeRule.onNodeWithTag("journalSetupAlreadyHave").assertIsDisplayed().performClick()
        assertEquals(1, connections)
    }

    @Test
    fun unpairedWideDetailSwitchesToInlineStatusWhenWaitingAndHidesEmptyIntakeRows() {
        val waitingAudio = source("audio")
        val unpairedZero = PhoneStatusModel(false, false, 0, false, false, recoveryCompleted = true, audioAwaitingCustody = false)
        val unpairedWaiting = PhoneStatusSnapshot(
            status = unpairedZero.copy(pendingCount = 2, hasContentPending = true),
            waiting = listOf(waitingAudio),
        )
        var detailStatus by mutableStateOf<PhoneDefaultDetailStatus>(
            PhoneDefaultDetailStatus.Unpaired(PhoneStatusSnapshot(unpairedZero, emptyList())),
        )
        var connectCalls = 0
        var createCalls = 0

        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(WIDE_SIZE)) {
                PhoneObserverScreen(
                    loadState = loadedSources(listOf(waitingAudio)),
                    status = unpairedZero,
                    defaultDetailStatus = detailStatus,
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onSetOneUp = { createCalls += 1 },
                    onAlreadyHaveOne = { connectCalls += 1 },
                    onConfirmMark = {},
                )
            }
        }

        composeRule.onNodeWithTag("journalSetupAlreadyHave").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultStatusHeading").assertDoesNotExist()

        composeRule.runOnIdle {
            detailStatus = PhoneDefaultDetailStatus.Unpaired(unpairedWaiting)
        }
        composeRule.onNodeWithTag("phoneDefaultStatusHeading").assertIsDisplayed()
        composeRule.onNodeWithTag("statusPane").assertDoesNotExist()
        composeRule.onNodeWithTag("waitingRow-audio").assertIsDisplayed()
        composeRule.onNodeWithTag("intakeHeading-soFar").assertDoesNotExist()
        composeRule.onNodeWithTag("statusPaneCreate").performClick()
        composeRule.onNodeWithTag("statusPaneConnect").performClick()
        assertEquals(1, createCalls)
        assertEquals(1, connectCalls)
    }

    @Test
    fun awaitingMarkConfirmationInWideDefaultDetailOffersConfirmButtonAndCallsBack() {
        var confirms = 0
        val snapshot = snapshot(paired = true, online = true, pendingCount = 0, awaitingMarkConfirmation = true)
        setWideContent(
            status = snapshot.status,
            detailStatus = PhoneDefaultDetailStatus.Paired(snapshot),
            onConfirmMark = { confirms += 1 },
        )

        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
        composeRule.onNodeWithTag("statusConfirmMark").assertIsDisplayed().performClick()
        assertEquals(1, confirms)
    }

    @Test
    fun aPairingThatStoppedPartwayOffersToFinishIt() {
        var finishes = 0
        val unpaired = snapshot(paired = false, online = false, pendingCount = 0, awaitingMarkConfirmation = false)
        val stopped = unpaired.copy(status = unpaired.status.withPairingToFinish(waitingForMark = false))
        setWideContent(
            status = stopped.status,
            detailStatus = PhoneDefaultDetailStatus.Paired(stopped),
            onConfirmMark = { finishes += 1 },
        )

        composeRule.onNodeWithTag("statusPairAgain").assertDoesNotExist()
        composeRule.onNodeWithTag("statusFinishPairing").assertIsDisplayed().performClick()
        assertEquals(1, finishes)
    }

    @Test
    fun loadingAndFailureAreGapHonestAndFailureCanRetryAgain() {
        var detailStatus by mutableStateOf<PhoneDefaultDetailStatus>(PhoneDefaultDetailStatus.Loading)
        var retries = 0
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(WIDE_SIZE)) {
                PhoneObserverScreen(
                    loadState = loadedSources(),
                    status = null,
                    defaultDetailStatus = detailStatus,
                    onRefreshStatus = {
                        retries += 1
                        detailStatus = PhoneDefaultDetailStatus.Loading
                    },
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                )
            }
        }

        composeRule.onNodeWithTag("phoneDefaultDetailLoading").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultStatusHeading").assertIsDisplayed()
        composeRule.onNodeWithText("connected").assertDoesNotExist()
        composeRule.onNodeWithText("on this device").assertDoesNotExist()
        composeRule.onNodeWithText("not paired").assertDoesNotExist()

        composeRule.runOnIdle { detailStatus = PhoneDefaultDetailStatus.Failed }
        composeRule.onNodeWithTag("phoneDefaultDetailFailed").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultStatusHeading").assertIsDisplayed()
        composeRule.onNodeWithText("status unavailable").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultDetailFailedRetry").performClick()
        assertEquals(1, retries)
        composeRule.onNodeWithTag("phoneDefaultDetailLoading").assertIsDisplayed()

        composeRule.runOnIdle { detailStatus = PhoneDefaultDetailStatus.Failed }
        composeRule.onNodeWithTag("phoneDefaultDetailFailedRetry").assertIsDisplayed()
    }

    @Test
    fun rootSelectionsReplaceDetailAndBackReturnsToLiveDefault() {
        var detailStatus by mutableStateOf<PhoneDefaultDetailStatus>(
            PhoneDefaultDetailStatus.Paired(snapshot(paired = true, online = true, pendingCount = 0)),
        )
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(WIDE_SIZE)) {
                PhoneObserverScreen(
                    loadState = loadedSources(),
                    status = PhoneStatusModel(true, true, 0, false, false, recoveryCompleted = true, audioAwaitingCustody = false),
                    defaultDetailStatus = detailStatus,
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                )
            }
        }

        composeRule.onNodeWithTag("importTile").performClick()
        composeRule.onNodeWithTag("addMoreTile").performClick()
        composeRule.runOnIdle { detailStatus = PhoneDefaultDetailStatus.Unpaired() }

        Espresso.pressBack()

        composeRule.onNodeWithTag("journalSetupAlreadyHave").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
    }

    @Test
    fun defaultDetailIsAbsentAt659DpAndPresentAt660Dp() {
        var widthDp by mutableStateOf(659)
        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(WIDE_SIZE)) {
                PhoneObserverScreen(
                    loadState = loadedSources(),
                    status = null,
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                    onCopyAbout = { false },
                    captureWidthDp = widthDp,
                )
            }
        }
        composeRule.onNodeWithTag("phoneDefaultDetail").assertDoesNotExist()

        composeRule.runOnIdle {
            widthDp = 660
        }
        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
    }

    private fun assertTextShown(text: String) {
        composeRule.onAllNodesWithText(text)[0].assertIsDisplayed()
    }

    @Test
    fun pairedDefaultDetailShowsJournalFactsAndOpensTechnicalDetails() {
        val snapshot = snapshot(paired = true, online = true, pendingCount = 0)
        setWideContent(status = snapshot.status, detailStatus = PhoneDefaultDetailStatus.Paired(snapshot),
            journalFacts = PhoneJournalFacts(version = "2.0.73", location = "straight to your journal"))
        // The source rows sit above the journal facts, so an 800dp pane clips
        // the lower lines until the test scrolls them into view.
        composeRule.onNodeWithText("2.0.73").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("straight to your journal").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("statusTechnicalDetails").performScrollTo().performClick()
        composeRule.onNodeWithTag("phoneDefaultDetail").assertDoesNotExist()
        Espresso.pressBack()
        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
    }

    @Test
    fun pairedDefaultDetailImportOpensImportPane() {
        val snapshot = snapshot(paired = true, online = false, pendingCount = 1)
        setWideContent(status = snapshot.status, detailStatus = PhoneDefaultDetailStatus.Paired(snapshot),
            imports = PhoneImportPaneState(rows = listOf(PhoneImportRow("one", "fixture.txt", ImportRowKind.WAITING))))
        composeRule.onNodeWithTag("waitingRow-import").performClick()
        composeRule.onNodeWithTag("phoneDefaultDetail").assertDoesNotExist()
        composeRule.onNodeWithTag("importRow-files").assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNodeWithTag("phoneDefaultDetail").assertIsDisplayed()
    }

    private fun setWideContent(
        journalFacts: PhoneJournalFacts = PhoneJournalFacts(),
        status: PhoneStatusModel,
        detailStatus: PhoneDefaultDetailStatus,
        sources: List<SourceStatus> = emptyList(),
        onConnectJournal: () -> Unit = {},
        onConfirmMark: () -> Unit = {},
        imports: PhoneImportPaneState = PhoneImportPaneState(),
    ) {
        composeRule.setContent {
            CompositionLocalProvider(LocalPhoneImport provides PhoneImportBinding(state = imports)) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(WIDE_SIZE)) {
                    PhoneObserverScreen(
                        loadState = loadedSources(sources),
                        status = status,
                        defaultDetailStatus = detailStatus,
                        journalFacts = journalFacts,
                        onToggle = { _, _ -> },
                        onStartObserving = {},
                        onConnectJournal = onConnectJournal,
                        onConfirmMark = onConfirmMark,
                    )
                }
            }
        }
    }

    private companion object {
        val WIDE_SIZE = DpSize(800.dp, 800.dp)
    }
}

private fun source(id: String): SourceStatus = SourceStatus(
    sourceId = id,
    wish = SourceWish.On,
    state = SourceState.ON,
    reason = ReasonCode.NONE,
)

private fun snapshot(
    paired: Boolean,
    online: Boolean,
    pendingCount: Int,
    waiting: List<SourceStatus> = emptyList(),
    awaitingMarkConfirmation: Boolean = false,
    gapLosses: List<PhoneGapLoss> = emptyList(),
    unknownPresent: Boolean = false,
    gateOpen: Boolean = false,
    calendarHeldForJournal: Boolean = false,
): PhoneStatusSnapshot = PhoneStatusSnapshot(
    status = PhoneStatusModel(
        paired = paired,
        online = online,
        pendingCount = pendingCount,
        hasContentPending = waiting.isNotEmpty(),
        awaitingMarkConfirmation = awaitingMarkConfirmation,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
        gapLosses = gapLosses,
        unknownPresent = unknownPresent,
        unknownUnseen = unknownPresent,
        gateOpen = gateOpen,
        calendarHeldForJournal = calendarHeldForJournal,
    ),
    waiting = waiting,
)

private fun loadedSources(sources: List<SourceStatus> = emptyList()): LoadState<SourcesReadModel> = LoadState.Loaded(
    SourcesReadModel(
        observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
        sources = sources,
    ),
)
