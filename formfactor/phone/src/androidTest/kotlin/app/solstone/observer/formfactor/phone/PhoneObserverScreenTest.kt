// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.LiveRegionMode
import app.solstone.core.i18n.phoneText
import app.solstone.core.push.noticeDeviceIsTablet
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.then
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneObserverScreenTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun greetingSlotRendersGoodMorningAtHourFive() {
        composeRule.setContent {
            PhoneDeck(
                loadState = loaded(audioOn()),
                contentPadding = PaddingValues(0.dp),
                gridState = rememberLazyGridState(),
                widthClass = WidthClass.COMPACT,
                paneOpen = false,
                onOpenSource = {},
                onToggle = { _, _ -> },
                onOpenImport = {},
                onOpenAddMore = {},
                hour = 5,
            )
        }
        assertEquals(1, composeRule.onAllNodesWithTag("greetingSlot").fetchSemanticsNodes().size)
        composeRule.onNodeWithText("good morning").assertIsDisplayed()
    }

    @Test
    fun deckPaneTitleMatchesTheGreetingItRendersInEveryBand() {
        var hour by mutableStateOf(5)
        composeRule.setContent {
            PhoneDeck(
                loadState = loaded(audioOn()),
                contentPadding = PaddingValues(0.dp),
                gridState = rememberLazyGridState(),
                widthClass = WidthClass.COMPACT,
                paneOpen = false,
                onOpenSource = {},
                onToggle = { _, _ -> },
                onOpenImport = {},
                onOpenAddMore = {},
                hour = hour,
            )
        }

        listOf(5, 12, 17).forEach { expectedHour ->
            composeRule.runOnIdle { hour = expectedHour }
            val greeting = greetingFor(expectedHour)
            composeRule.onNodeWithText(greeting).assertIsDisplayed()
            composeRule.onNode(paneTitleMatcher(greeting)).assertIsDisplayed()
        }
    }

    @Test
    fun audioAndCameraHaveSwitches() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn(), cameraOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("sourceSwitch-audio", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("sourceSwitch-camera", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun syntheticWatchIdHasNoSwitch() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(status("watch", SourceState.ON, SourceWish.On)),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("sourceSwitch-watch", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("sourceTile-watch").assertIsDisplayed()
    }

    @Test
    fun bodyTapDoesNotToggleSwitch() {
        var toggles = 0
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> toggles += 1 },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("sourceTile-audio").performTouchInput { click(center) }
        composeRule.onNode(paneTitleMatcher("audio")).assertIsDisplayed()
        assertEquals(0, toggles)
    }

    @Test
    fun pillConnectedCopy() {
        composeRule.setContent { PhoneStatusPill(model = connected(), onClick = {}) }
        composeRule.onNodeWithText("connected").assertIsDisplayed()
    }

    @Test
    fun pillSyncingCopy() {
        composeRule.setContent {
            PhoneStatusPill(
                model = PhoneStatusModel(
                    true,
                    true,
                    4,
                    true,
                    false,
                    recoveryCompleted = true,
                    audioAwaitingCustody = false,
                    activelyTransferring = true,
                ),
                onClick = {},
            )
        }
        composeRule.onNodeWithText("4 syncing").assertIsDisplayed()
    }

    @Test
    fun pillOfflineCopy() {
        composeRule.setContent {
            PhoneStatusPill(model = PhoneStatusModel(true, false, 2, true, false, recoveryCompleted = true, audioAwaitingCustody = false), onClick = {})
        }
        composeRule.onNodeWithText("offline · 2 waiting").assertIsDisplayed()
    }

    @Test
    fun pillNotPairedCopy() {
        composeRule.setContent {
            PhoneStatusPill(model = PhoneStatusModel(false, true, 0, false, false, recoveryCompleted = true, audioAwaitingCustody = false), onClick = {})
        }
        composeRule.onNodeWithText("on this device").assertIsDisplayed()
    }

    @Test
    fun statusPaneOpensAndBackReachesLadder() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = PhoneStatusModel(true, true, 1, true, false, recoveryCompleted = true, audioAwaitingCustody = false),
                waiting = listOf(audioOn()),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("statusPane").assertIsDisplayed()
        composeRule.onNodeWithTag("statusPaneHeading").assertIsDisplayed()
        composeRule.onNodeWithTag("statusPaneHeading").assertTextEquals("status")
        Espresso.pressBack()
        composeRule.onNodeWithTag("statusPane").assertDoesNotExist()
    }

    @Test
    fun confirmingMarkDismissesStatusBeforeOpeningPairing() {
        var confirmations = 0
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected().copy(awaitingMarkConfirmation = true),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = { confirmations += 1 },
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("statusPane").assertIsDisplayed()
        composeRule.onNodeWithTag("statusConfirmMark").performClick()
        composeRule.onNodeWithTag("statusPane").assertDoesNotExist()
        assertEquals(1, confirmations)
    }

    @Test
    fun externalPairingCannotLeaveStatusPopupAbovePairing() {
        var pairingOpen by mutableStateOf(false)
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected().copy(awaitingMarkConfirmation = true),
                pairingOpen = pairingOpen,
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("statusPane").assertIsDisplayed()
        composeRule.runOnIdle { pairingOpen = true }
        composeRule.onNodeWithTag("statusPane").assertDoesNotExist()
    }

    @Test
    fun deckSemanticsHiddenWhilePaneOpen() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("statusPane").assertIsDisplayed()
        // The status pane can name audio in its intake rows. The deck's tile must
        // disappear from the merged accessibility tree while that pane is open.
        composeRule.onNodeWithTag("sourceTile-audio").assertDoesNotExist()
    }

    @Test
    fun statusPaneKeepsShellControlsReachable() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                journalPaired = true,
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("statusPane").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneAppBar").assertIsDisplayed()
        composeRule.onNodeWithTag("journalPill").assertIsDisplayed()
    }

    @Test
    fun shelfMakesOnlyShellControlsAndDeckInert() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                journalPaired = true,
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
                version = "version-sentinel",
            )
        }
        composeRule.onNodeWithTag("phoneAppBar").assertIsDisplayed()
        composeRule.onNodeWithTag("sourceTile-audio").assertIsDisplayed()
        composeRule.onNodeWithTag("journalPill").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        composeRule.onNodeWithTag("shelfPrivacy").assertTextEquals("privacy")
        // `terms` is deliberately absent: the app owes no terms-of-service document
        // (CLO 2026-09-03), so the footer no longer names one. `licenses` took the
        // slot and, unlike either word before it, is a real control.
        composeRule.onNodeWithTag("shelfLicenses").assertTextEquals("licenses")
        composeRule.onNodeWithTag("shelfVersion").assertTextEquals("version-sentinel")
        composeRule.onNodeWithTag("phoneAppBar").assertDoesNotExist()
        composeRule.onNodeWithTag("sourceTile-audio").assertDoesNotExist()
        composeRule.onNodeWithTag("journalPill").assertDoesNotExist()
    }

    @Test
    fun drawerDismissActionClosesAndShelfReopens() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        waitForFocus("shelfRow-yourJournal")
        composeRule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
            .performSemanticsAction(SemanticsActions.Dismiss)
        composeRule.onNodeWithTag("phoneShelfOpener").assertIsDisplayed()
        // Input focus does not return to the opener when ModalNavigationDrawer
        // closes; both Back and dismiss leave it reset after a five-second wait.
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
    }

    @Test
    fun drawerBackClosesAndShelfReopens() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNodeWithTag("phoneShelfOpener").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
    }

    @Test
    fun drawerBackClosesAndShelfReopensWithFocusReturnLimitation() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        waitForFocus("shelfRow-yourJournal")
        Espresso.pressBack()
        composeRule.onNodeWithTag("phoneShelfOpener").assertIsDisplayed()
        // Input focus does not return to the opener when ModalNavigationDrawer
        // closes; both Back and dismiss leave it reset after a five-second wait.
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
    }

    @Test
    fun drawerSwipeClosesAndShelfReopens() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("phoneShelfSheet").performTouchInput { swipeLeft() }
        composeRule.onNodeWithTag("phoneShelfOpener").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
    }

    @Test
    fun drawerScrimClosesAndShelfReopens() {
        composeRule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(
                    DpSize(500.dp, 800.dp),
                ),
            ) {
                PhoneObserverScreen(
                    loadState = loaded(audioOn()),
                    status = connected(),
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                )
            }
        }
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        val root = composeRule.onRoot().fetchSemanticsNode().boundsInRoot
        val sheet = composeRule.onNodeWithTag("phoneShelfSheet").fetchSemanticsNode().boundsInRoot
        composeRule.onRoot().performTouchInput {
            click(Offset((sheet.right + root.right) / 2f, root.center.y))
        }
        composeRule.onNodeWithTag("phoneShelfOpener").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
    }

    @Test
    fun shelfCanOpenOverTwoDetailRoutesAndReturnToDetailBack() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
                // initialShelfOpen starts this fixture open; production reaches
                // the same state by dragging the gestures-enabled drawer over
                // this detail stack.
                initial = PhoneRouteStack.Empty
                    .showInDetail(PhoneRoute.ThisDevice)
                    .pushInDetail(PhoneRoute.Help),
                initialShelfOpen = true,
            )
        }
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNodeWithTag("phoneShelfSheet").assertIsNotDisplayed()
        composeRule.onNode(paneTitleMatcher(spokenPaneTitle(PhoneRoute.Help))).assertIsDisplayed()
        composeRule.onNodeWithTag("phoneUp").assertIsDisplayed()
        Espresso.pressBack()
        composeRule.onNode(paneTitleMatcher(spokenPaneTitle(PhoneRoute.ThisDevice))).assertIsDisplayed()
    }

    @Test
    fun restoredOpenShelfKeepsTheShellInert() {
        val tester = StateRestorationTester(composeRule)
        tester.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("phoneShelfOpener").performClick()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        tester.emulateSavedInstanceStateRestore()
        composeRule.onNodeWithTag("shelfRow-yourJournal").assertIsDisplayed()
        composeRule.onNodeWithTag("phoneAppBar").assertDoesNotExist()
        Espresso.pressBack()
        composeRule.onNodeWithTag("phoneShelfSheet").assertIsNotDisplayed()
    }

    @Test
    fun shelfRowsCloseAndReachTheirPanes() {
        val rows = listOf(
            "shelfRow-yourJournal" to PhoneRoute.YourJournal,
            "shelfRow-thisDevice" to PhoneRoute.ThisDevice,
            "shelfRow-notifications" to PhoneRoute.Notifications,
            "shelfRow-help" to PhoneRoute.Help,
            "shelfRow-aboutSolstone" to PhoneRoute.AboutSolstone,
        )
        var screenGeneration by mutableStateOf(0)
        composeRule.setContent {
            key(screenGeneration) {
                PhoneObserverScreen(
                    loadState = loaded(audioOn()),
                    status = connected(),
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                )
            }
        }
        rows.forEachIndexed { index, (rowTag, route) ->
            composeRule.onNodeWithTag("phoneShelfOpener").performClick()
            composeRule.onNodeWithTag(rowTag).assertIsDisplayed().performClick()
            composeRule.onNodeWithTag("phoneShelfSheet").assertIsNotDisplayed()
            if (route == PhoneRoute.AboutSolstone) {
                composeRule.onNodeWithTag("licencesRow").assertIsDisplayed()
            } else {
                composeRule.onNode(paneTitleMatcher(spokenPaneTitle(route))).assertIsDisplayed()
            }
            if (index != rows.lastIndex) {
                composeRule.runOnIdle { screenGeneration += 1 }
            }
        }
    }

    @Test
    fun shelfRoutesRenderHeadingsAndPaneTitles() {
        val routes = listOf(
            PhoneRoute.YourJournal to "your journal",
            PhoneRoute.ThisDevice to "this device",
            PhoneRoute.Notifications to "notifications",
            PhoneRoute.Help to "help",
        )
        var routeIndex by mutableStateOf(0)
        composeRule.setContent {
            val route = routes[routeIndex].first
            key(route) {
                PhoneObserverScreen(
                    loadState = loaded(audioOn()),
                    status = connected(),
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                    initial = PhoneRouteStack.Empty.showInDetail(route),
                )
            }
        }
        routes.forEachIndexed { index, (route, heading) ->
            // The notifications pane also has a fact row labelled "notifications"; this asserts
            // the route's heading specifically.
            composeRule.onNode(hasText(heading) and isHeading()).assertIsDisplayed()
            composeRule.onNode(paneTitleMatcher(spokenPaneTitle(route))).assertIsDisplayed()
            if (index != routes.lastIndex) {
                composeRule.runOnIdle { routeIndex += 1 }
            }
        }
    }

    @Test
    fun licensesActionIsVisibleAccessibleAndOpensItsPane() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
                initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.AboutSolstone),
            )
        }

        composeRule.onNodeWithText("licenses").assertIsDisplayed()
        val action = composeRule.onNodeWithTag("licencesRow").fetchSemanticsNode()
        assertEquals(
            listOf("licenses"),
            action.config.getOrNull(SemanticsProperties.Text)?.map { it.text },
        )
        assertTrue(action.config.getOrNull(SemanticsActions.OnClick) != null)
        val minPx = with(composeRule.density) { MINIMUM_TOUCH_TARGET_DP.dp.toPx() }
        assertTrue(action.size.width >= minPx - 1f)
        assertTrue(action.size.height >= minPx - 1f)

        composeRule.onNodeWithTag("licencesRow").performClick()
        composeRule.onNode(paneTitleMatcher("licenses")).assertIsDisplayed()
    }

    @Test
    fun shelfRowsDoNotExposeTabRoles() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
                initialShelfOpen = true,
            )
        }
        listOf(
            "shelfRow-yourJournal",
            "shelfRow-thisDevice",
            "shelfRow-notifications",
            "shelfRow-help",
            "shelfRow-aboutSolstone",
        ).forEach { rowTag ->
            val role = composeRule.onNodeWithTag(rowTag).fetchSemanticsNode()
                .config
                .getOrNull(SemanticsProperties.Role)
            assertNotEquals(Role.Tab, role)
        }
    }

    @Test
    fun waitingRowCarriesSourceIdentity() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = PhoneStatusModel(true, false, 1, true, false, recoveryCompleted = true, audioAwaitingCustody = false),
                waiting = listOf(audioOn()),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithTag("waitingRow-audio").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("statusPane").assertDoesNotExist()
    }

    @Test
    fun liveRegionAndStateDescriptionEqualTheVisibleSentence() {
        val now = System.currentTimeMillis()
        val notice = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            gapLosses = listOf(PhoneGapLoss("loss", now, now, false)),
            gateOpen = true,
        )
        var model by mutableStateOf(notice)
        composeRule.setContent { PhoneStatusPill(model = model, onClick = {}) }
        composeRule.waitForIdle()
        assertLiveSentence("there's a gap in your journal")
        composeRule.onNodeWithTag("statusDot", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("statusPulse").assertDoesNotExist()

        composeRule.runOnIdle { model = connected() }
        composeRule.waitForIdle()
        assertLiveSentence("connected")
        composeRule.onNodeWithTag("statusPulse").assertDoesNotExist()

        composeRule.runOnIdle {
            model = PhoneStatusModel(true, false, 2, true, false, recoveryCompleted = true, audioAwaitingCustody = false)
        }
        composeRule.waitForIdle()
        assertLiveSentence("offline · 2 waiting")
    }

    @Test
    fun deckScrollsBelowFixedAppBar() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(*(0 until 40).map { status("s-$it", SourceState.ON, SourceWish.On) }.toTypedArray()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.waitForIdle()
        val appBarBottom = composeRule.onNodeWithTag("phoneAppBar").fetchSemanticsNode().boundsInRoot.bottom
        val firstTop = composeRule.onNodeWithTag("sourceTile-s-0", useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
            .top
        assertTrue(
            "at rest first tile top $firstTop should be at or below app bar $appBarBottom",
            firstTop >= appBarBottom,
        )
        val atRestOffset = composeRule.onNodeWithTag("sourceGrid")
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertEquals("source grid should start at rest", 0f, atRestOffset, 0f)
        composeRule.onNodeWithTag("sourceGrid").performTouchInput { swipeUp() }
        composeRule.waitForIdle()
        val scrolledOffset = composeRule.onNodeWithTag("sourceGrid")
            .fetchSemanticsNode()
            .config[SemanticsProperties.VerticalScrollAxisRange]
            .value()
        assertTrue("source grid did not scroll: $scrolledOffset", scrolledOffset > 0f)
        val appBarBottomAfterScroll = composeRule.onNodeWithTag("phoneAppBar")
            .fetchSemanticsNode()
            .boundsInRoot
            .bottom
        assertEquals("app bar moved after deck scroll", appBarBottom, appBarBottomAfterScroll, 0f)
        val sourceTiles = composeRule.onAllNodes(sourceTileMatcher(), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .filterNot { it.boundsInRoot.isEmpty }
        assertTrue("expected rendered source tiles after scroll", sourceTiles.isNotEmpty())
        val minTop = sourceTiles.minOf { it.boundsInRoot.top }
        assertTrue(
            "deck tile top $minTop should remain below app bar $appBarBottomAfterScroll",
            minTop >= appBarBottomAfterScroll,
        )
    }

    @Test
    fun failedLoadIsNonTextAndHasNoOwnerProse() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = LoadState.Failed(IllegalStateException("boom")),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("sourcesFailed").assertIsDisplayed()
        composeRule.onNodeWithText("boom").assertDoesNotExist()
    }

    @Test
    fun switchMeetsMinimumTouchTarget() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        val node = composeRule.onNodeWithTag("sourceSwitch-audio", useUnmergedTree = true).fetchSemanticsNode()
        val density = composeRule.density
        val minPx = with(density) { MINIMUM_TOUCH_TARGET_DP.dp.toPx() }
        assertTrue(node.size.width >= minPx - 1f)
        assertTrue(node.size.height >= minPx - 1f)
    }

    @Test
    fun locationLabelStaysBelowItsSwitchAtCompactFontScales() {
        var toggles = 0
        var fontScale by mutableStateOf(1.3f)
        var screenGeneration by mutableStateOf(0)
        composeRule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 800.dp)) then
                    DeviceConfigurationOverride.FontScale(fontScale),
            ) {
                key(screenGeneration) {
                    PhoneObserverScreen(
                        loadState = loaded(status("location", SourceState.ON, SourceWish.On)),
                        status = connected(),
                        onToggle = { sourceId, _ ->
                            if (sourceId == "location") toggles += 1
                        },
                        onStartObserving = {},
                        onConfirmMark = {},
                    )
                }
            }
        }

        listOf(1.3f, 2f).forEachIndexed { index, scale ->
            composeRule.runOnIdle { fontScale = scale }
            val label = composeRule.onNodeWithTag("sourceLabel-location", useUnmergedTree = true)
                .fetchSemanticsNode()
            val toggle = composeRule.onNodeWithTag("sourceSwitch-location", useUnmergedTree = true)
                .fetchSemanticsNode()
            val tile = composeRule.onNodeWithTag("sourceTile-location", useUnmergedTree = true)
                .fetchSemanticsNode()
            val density = composeRule.density
            val minPx = with(density) { MINIMUM_TOUCH_TARGET_DP.dp.toPx() }

            assertTrue("$scale label must follow its switch", toggle.boundsInRoot.bottom <= label.boundsInRoot.top)
            assertTrue(
                "$scale switch must remain inside the tile",
                tile.boundsInRoot.left <= toggle.boundsInRoot.left &&
                    tile.boundsInRoot.top <= toggle.boundsInRoot.top &&
                    tile.boundsInRoot.right >= toggle.boundsInRoot.right &&
                    tile.boundsInRoot.bottom >= toggle.boundsInRoot.bottom,
            )
            assertTrue(
                "$scale label must remain inside the tile",
                tile.boundsInRoot.left <= label.boundsInRoot.left &&
                    tile.boundsInRoot.top <= label.boundsInRoot.top &&
                    tile.boundsInRoot.right >= label.boundsInRoot.right &&
                    tile.boundsInRoot.bottom >= label.boundsInRoot.bottom,
            )
            assertTrue("$scale switch width", toggle.size.width >= minPx - 1f)
            assertTrue("$scale switch height", toggle.size.height >= minPx - 1f)

            composeRule.onNodeWithTag("sourceTile-location").performTouchInput { click(center) }
            composeRule.onNode(paneTitleMatcher("location")).assertIsDisplayed()
            composeRule.runOnIdle { screenGeneration += 1 }
            composeRule.onNodeWithTag("sourceSwitch-location", useUnmergedTree = true).performClick()
            assertEquals("$scale switch action", index + 1, toggles)
        }
    }

    @Test
    fun tileNotPresentedAsRunningForAwaitingSetup() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(status("audio", SourceState.SETTING_UP, SourceWish.On)),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithText("SETTING_UP", useUnmergedTree = true).assertDoesNotExist()
        assertEquals("setting up", tileStateDescription("audio"))
        assertEquals("audio", tileAccessibleName("audio"))
    }

    @Test
    fun pausedSourceRendersNoInventedCopy() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(status("audio", SourceState.PAUSED, SourceWish.On)),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithText("paused", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText("PAUSED", useUnmergedTree = true).assertDoesNotExist()
        assertEquals("paused", tileStateDescription("audio"))
        assertEquals("audio", tileAccessibleName("audio"))
    }

    @Test
    fun microphoneSilencedPausedAudioTileSpeaksReason() {
        val status = SourceStatus("audio", SourceWish.On, SourceState.PAUSED, ReasonCode.MICROPHONE_SILENCED)
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(status),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        assertEquals(sourceStateDescription(status, paired = true), tileStateDescription("audio"))
        assertEquals("audio", tileAccessibleName("audio"))
    }

    @Test
    fun capturingSourceRendersOn() {
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("sourceLabel-audio", useUnmergedTree = true)
            .assertTextEquals("audio")
        composeRule.onNodeWithText("on", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("on", tileStateDescription("audio"))
        assertEquals("audio", tileAccessibleName("audio"))
    }

    @Test
    fun needsAttentionAudioTileRendersHonestUnknownDiagnosis() {
        val audioStatus = status("audio", SourceState.NEEDS_ATTENTION, SourceWish.On)
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioStatus),
                status = connected(),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("sourceLabel-audio", useUnmergedTree = true)
            .assertTextEquals("audio")
        composeRule.onNodeWithText("needs attention", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithText(
            "the reason isn't clear.",
            useUnmergedTree = true,
        ).assertIsDisplayed()
        assertEquals(sourceStateDescription(audioStatus, paired = true), tileStateDescription("audio"))
        assertEquals("audio", tileAccessibleName("audio"))
        composeRule.onNodeWithText("tap to fix", useUnmergedTree = true).assertDoesNotExist()
    }

    /**
     * The tile's accessible NAME. Section 5.5 splits it from the value: the name is the
     * source's own label, and the value is the state word (continuing with the drawn reason
     * when the source needs attention or is paused for a reason the owner did not choose).
     * Both were previously merged into the value, which left the tile with no name at all.
     */
    private fun tileAccessibleName(sourceId: String): String? =
        composeRule.onNodeWithTag("sourceTile-$sourceId", useUnmergedTree = true)
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.ContentDescription)
            ?.firstOrNull()

    private fun tileStateDescription(sourceId: String): String? =
        composeRule.onNodeWithTag("sourceTile-$sourceId")
            .fetchSemanticsNode()
            .config
            .getOrNull(SemanticsProperties.StateDescription)

    private fun assertLiveSentence(expected: String) {
        composeRule.onNodeWithTag("statusLiveRegion").assertDoesNotExist()
        val nodes = composeRule.onAllNodesWithTag("statusState", useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(1, nodes.size)
        val node = nodes.single()
        val visible = node.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(separator = "") { it.text }
        assertEquals(expected, visible)
        assertEquals(expected, node.config.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
    }

    private fun sourceTileMatcher() = SemanticsMatcher("source tile") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("sourceTile-") == true
    }

    private fun waitForFocus(tag: String) {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            composeRule.onAllNodesWithTag(tag).fetchSemanticsNodes().singleOrNull()
                ?.config
                ?.getOrNull(SemanticsProperties.Focused) == true
        }
        composeRule.onNodeWithTag(tag).assertIsFocused()
    }

    @Test
    fun unpairedCompactHomeHidesFloatingPillAndUsesInlineFooterDirectly() {
        var createCalls = 0
        var connectCalls = 0
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = PhoneStatusModel(paired = false, online = false, pendingCount = 0, hasContentPending = false, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onSetOneUp = { createCalls += 1 },
                onAlreadyHaveOne = { connectCalls += 1 },
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("journalMarkPill").assertDoesNotExist()
        composeRule.onNodeWithTag("journalPill").assertDoesNotExist()
        composeRule.onNodeWithTag("homeCreate").performScrollTo().assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("homeAlreadyHave").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, createCalls)
        assertEquals(1, connectCalls)
    }

    @Test
    fun welcomeStartOpensDeckWithoutConnectingOrChangingSources() {
        var first by mutableStateOf(true)
        val toggles = mutableListOf<Pair<String, SourceWish>>()
        val fresh = SourcesReadModel(
            observer = ObserverStatus(SourceState.OFF, ReasonCode.UNPAIRED, paired = false),
            sources = listOf("audio", "camera", "screen", "location").map {
                SourceStatus(it, SourceWish.Off, SourceState.READY_TO_SET_UP, ReasonCode.NONE, wishExpressed = false)
            },
        )
        composeRule.setContent {
            CompositionLocalProvider(LocalJournalConfirmed provides false) {
                PhoneObserverScreen(
                    loadState = LoadState.Loaded(fresh),
                    showWelcome = first,
                    status = connected().copy(paired = false, online = false),
                    onStartLocal = { first = false },
                    onToggle = { id, wish -> toggles += id to wish },
                    onGrantPermissions = { error("implicit grant") },
                    onStartObserving = { error("implicit start") },
                    onConnectJournal = { error("implicit connect") },
                    onConfirmMark = {},
                )
            }
        }
        composeRule.onNodeWithTag("deck").assertDoesNotExist()
        val pixels = composeRule.onNodeWithTag("welcomeStart").captureToImage().toPixelMap()
        assertEquals(SolstoneColors.solOrange, pixels[pixels.width / 8, pixels.height / 2])
        composeRule.onNodeWithTag("welcomeStart").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("deck").assertIsDisplayed()
        composeRule.onNodeWithTag("sourceTile-audio").assertIsDisplayed()
        composeRule.onNodeWithTag("sourceTile-location").assertIsDisplayed()
        composeRule.onNodeWithTag("sourceTile-camera").assertDoesNotExist()
        composeRule.onNodeWithTag("addMoreTile").performScrollTo().performClick()
        composeRule.onNodeWithTag("addMoreRow-camera").performScrollTo().performClick()
        composeRule.runOnIdle { assertTrue(toggles.isEmpty()) }
        composeRule.onNodeWithTag("sourceDetailSwitch").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(listOf("camera" to SourceWish.On), toggles) }
    }

    @Test
    fun glowDetailFollowsConfirmationAndAvailabilityWithoutReopeningThePane() {
        var confirmed by mutableStateOf(false)
        var settings = 0
        val glow = PhoneGlowBinding(settings = { settings++ }, open = null, notice = null)
        var binding by mutableStateOf<PhoneGlowBinding?>(glow)
        composeRule.setContent {
            CompositionLocalProvider(LocalJournalConfirmed provides confirmed, LocalPhoneGlow provides binding) {
                PhoneObserverScreen(
                    loadState = loaded(),
                    status = connected().copy(paired = confirmed, online = false),
                    journalPaired = confirmed,
                    initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.SourceDetail("glow")),
                    onToggle = { _, _ -> error("glow is not a source switch") },
                    onStartObserving = {},
                    onConfirmMark = {},
                )
            }
        }
        composeRule.onNodeWithTag("journalPrerequisite").assertIsDisplayed()
        composeRule.onNodeWithTag("glowSettings").assertDoesNotExist()
        composeRule.runOnIdle {
            binding = null
            confirmed = true
        }
        composeRule.onNodeWithTag("journalPrerequisite").assertDoesNotExist()
        composeRule.onNodeWithTag("glowUnavailable").assertIsDisplayed()
        composeRule.runOnIdle { binding = glow }
        composeRule.onNodeWithTag("glowSettings").assertIsDisplayed().performClick()
        composeRule.runOnIdle { assertEquals(1, settings) }
    }

    @Test
    fun welcomeCardConnectJournalIncrementsCount() {
        var connectCalls = 0
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = PhoneStatusModel(paired = false, online = false, pendingCount = 0, hasContentPending = false, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false),
                showWelcome = true,
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConnectJournal = { connectCalls += 1 },
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("journalSetupAlreadyHave").assertIsDisplayed().performClick()
        assertEquals(1, connectCalls)
    }

    @Test
    fun howYourPhoneConnectsRowLabelPresentInStatusPaneAndAbsentInTechnicalDetails() {
        val facts = PhoneJournalFacts(
            location = "straight to your journal",
            connection = "connected",
            fingerprint = "ca-1",
        )
        var expectedConnectionLabel = ""
        composeRule.setContent {
            expectedConnectionLabel = phoneText(
                statusConnectionLabelKey(noticeDeviceIsTablet(LocalConfiguration.current.smallestScreenWidthDp)),
            )
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                journalFacts = facts,
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithTag("statusPill").performClick()
        composeRule.onNodeWithText(expectedConnectionLabel).performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithText("how it connects").assertDoesNotExist()

        composeRule.onNodeWithTag("statusTechnicalDetails").performScrollTo().performClick()
        composeRule.onNodeWithText(expectedConnectionLabel).assertDoesNotExist()
    }

    @Test
    fun connectionFactsAbsentOnYourJournalPaneAndLabelValueAbsent() {
        val facts = PhoneJournalFacts(
            location = "straight to your journal",
            connection = "connected",
            fingerprint = "ca-1",
        )
        composeRule.setContent {
            PhoneObserverScreen(
                loadState = loaded(audioOn()),
                status = connected(),
                journalPaired = true,
                journalFacts = facts,
                initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.YourJournal),
                onToggle = { _, _ -> },
                onStartObserving = {},
                onConfirmMark = {},
            )
        }
        composeRule.onNodeWithText("studio").assertDoesNotExist()
        composeRule.onNodeWithText(phoneText("android.status.how.phone.connects")).assertDoesNotExist()
        composeRule.onNodeWithText(phoneText("android.status.how.tablet.connects")).assertDoesNotExist()
        composeRule.onNodeWithText("connection").assertDoesNotExist()
        composeRule.onNodeWithText("check connection").assertDoesNotExist()
        composeRule.onNodeWithText("how it connects").assertDoesNotExist()
    }

    private fun paneTitleMatcher(title: String) = SemanticsMatcher("pane $title") { node ->
        node.config.getOrNull(SemanticsProperties.PaneTitle) == title
    }
}

private fun audioOn() = status("audio", SourceState.ON, SourceWish.On)

private fun cameraOn() = status("camera", SourceState.ON, SourceWish.On)

private fun status(id: String, state: SourceState, wish: SourceWish) =
    SourceStatus(id, wish, state, ReasonCode.NONE)

private fun loaded(vararg sources: SourceStatus) = LoadState.Loaded(
    SourcesReadModel(
        observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
        sources = sources.toList(),
    ),
)

private fun connected() = PhoneStatusModel(
    paired = true,
    online = true,
    pendingCount = 0,
    hasContentPending = false,
    awaitingMarkConfirmation = false,
    recoveryCompleted = true,
    audioAwaitingCustody = false,
)
