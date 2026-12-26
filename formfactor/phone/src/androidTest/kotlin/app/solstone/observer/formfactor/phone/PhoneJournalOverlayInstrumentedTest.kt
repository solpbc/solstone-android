// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneJournalOverlayInstrumentedTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val identifiedMark = JournalMarkPresentation.Identified(
        JournalMark(
            icon1 = JournalMarkIcon("piano", "<path d=\"M18.5 3H5.5\"/>", "blue", "#3b82f6", 45),
            icon2 = JournalMarkIcon("key", "<circle cx=\"7.5\" cy=\"15.5\" r=\"5.5\"/>", "purple", "#a855f7", 0),
            words = listOf("rumbling", "second"),
        ),
    )

    private var journalOpen by mutableStateOf(false)
    private var journalAsked by mutableStateOf(0L)
    private var reducedMotion by mutableStateOf(false)
    private var glowOpens by mutableIntStateOf(0)
    private var openAttempts by mutableIntStateOf(0)
    private var capturedOverlay: PhoneJournalOverlayController? = null
    private lateinit var inputMode: InputModeManager

    @Composable
    private fun Harness(
        size: DpSize = DpSize(360.dp, 700.dp),
        fontScale: Float = 1f,
        initial: PhoneRouteStack = PhoneRouteStack.Empty,
        acceptOpen: Boolean = true,
        insets: WindowInsetsCompat? = null,
    ) {
        val status = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        val loadState = LoadState.Loaded(
            SourcesReadModel(
                observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
                sources = listOf(
                    SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    SourceStatus("location", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("camera", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                    SourceStatus("calendar", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                ),
            ),
        )
        val glow = remember { PhoneGlowBinding(settings = {}, open = { glowOpens++ }, notice = null) }
        val baseOverride = DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.FontScale(fontScale)
        val fullOverride = if (insets != null) baseOverride then DeviceConfigurationOverride.WindowInsets(insets) else baseOverride
        DeviceConfigurationOverride(fullOverride) {
            CompositionLocalProvider(
                LocalPhoneReducedMotionOverride provides reducedMotion,
                LocalPhoneGlow provides glow,
            ) {
                inputMode = LocalInputModeManager.current
                PhoneObserverScreen(
                    loadState = loadState,
                    status = status,
                    defaultDetailStatus = PhoneDefaultDetailStatus.Paired(PhoneStatusSnapshot(status, emptyList())),
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    onConfirmMark = {},
                    onCopyAbout = { false },
                    journalPaired = true,
                    journalMarkPresentation = identifiedMark,
                    journalSheetOpen = journalOpen,
                    posture = Posture(),
                    initial = initial,
                    onOpenJournal = {
                        openAttempts++
                        if (acceptOpen) {
                            journalAsked++
                            journalOpen = true
                        }
                    },
                    onCloseJournal = { journalOpen = false },
                    journalAsked = journalAsked,
                    journal = { place ->
                        val overlay = LocalPhoneJournalOverlay.current
                        capturedOverlay = overlay
                        if (place == PhoneJournalPlace.OverHome) {
                            val closeLabel = if (overlay?.returnsToHome != false) {
                                phoneText("android.home.show")
                            } else {
                                phoneText("android.journal.close")
                            }
                            if (journalOpen) {
                                val closeFocus = remember { FocusRequester() }
                                LaunchedEffect(Unit) { runCatching { closeFocus.requestFocus() } }
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.background)
                                        .testTag("journalFullScreen"),
                                ) {
                                    PhoneJournalFullScreenTopBar(
                                        presentation = identifiedMark,
                                        closeLabel = closeLabel,
                                        closeFocus = closeFocus,
                                        onClose = { journalOpen = false },
                                        overlay = overlay,
                                    )
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .journalPullDown(enabled = true, controller = overlay) {
                                                journalOpen = false
                                            }
                                            .testTag("journalTestBody"),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Text("journal body")
                                    }
                                }
                            } else if (overlay?.isPeeking == true && !overlay.reducedMotion) {
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .background(MaterialTheme.colorScheme.background)
                                        .testTag("journalPeekSurface"),
                                ) {
                                    PhoneJournalFullScreenTopBar(
                                        presentation = identifiedMark,
                                        closeLabel = closeLabel,
                                        closeFocus = remember { FocusRequester() },
                                        onClose = {},
                                        overlay = overlay,
                                        interactive = false,
                                        modifier = Modifier.clearAndSetSemantics {},
                                    )
                                }
                            }
                        }
                    },
                )
            }
        }
    }

    private fun pillInHome(): androidx.compose.ui.geometry.Rect {
        val homeOrigin = composeRule.onNodeWithTag("phoneHomeSide").fetchSemanticsNode().boundsInRoot.topLeft
        val pill = composeRule.onNodeWithTag("journalMarkPill").fetchSemanticsNode().boundsInRoot
        return pill.translate(-homeOrigin.x, -homeOrigin.y)
    }

    private fun homeHeightPx(): Float =
        composeRule.onNodeWithTag("phoneHomeSide").fetchSemanticsNode().boundsInRoot.height

    @Test
    fun tapOpensFullScreenSetsFocusAndSpokenCloseLabelAndHidesHomeFromSemantics() {
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()
        composeRule.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }

        composeRule.onNodeWithTag("journalMarkPill").performClick()
        composeRule.waitForIdle()

        assertTrue(journalOpen)
        composeRule.onNodeWithTag("journalFullScreen").assertIsDisplayed()
        composeRule.onNodeWithTag("journalGrabHandle").assertIsDisplayed()

        // X is spoken "show home" over Home, meets 48dp target, and receives focus on open.
        val xNode = composeRule.onNodeWithContentDescription(phoneText("android.home.show"))
        xNode.assertIsDisplayed()
        xNode.assertIsFocused()
        val xBounds = xNode.getBoundsInRoot()
        assertTrue("X width >= 48dp", (xBounds.right - xBounds.left) >= 48.dp)
        assertTrue("X height >= 48dp", (xBounds.bottom - xBounds.top) >= 48.dp)

        // Home is suppressed from accessibility while journal covers it; single mark invariant holds
        // (Home's journalPill is gone and only the top bar's journalMarkPill remains).
        assertEquals(0, composeRule.onAllNodesWithTag("deck").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("journalPill").fetchSemanticsNodes().size)
        assertEquals(1, composeRule.onAllNodesWithTag("journalMarkPill").fetchSemanticsNodes().size)

        xNode.performClick()
        composeRule.waitForIdle()
        assertFalse(journalOpen)
        composeRule.onNodeWithTag("journalFullScreen").assertDoesNotExist()
        composeRule.onNodeWithTag("journalMarkPill").assertIsDisplayed()
        composeRule.onNodeWithTag("journalMarkPill").assertIsFocused()
    }

    @Test
    fun xOverNonHomeScreenIsSpokenClose() {
        journalOpen = true
        composeRule.setContent {
            Harness(initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.Import))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithContentDescription(phoneText("android.journal.close")).assertIsDisplayed()
        composeRule.onNodeWithTag("journalSheetClose").performClick()
        composeRule.waitForIdle()
        assertFalse(journalOpen)
    }

    @Test
    fun swipeUpFromPillAndHaloOpensAndShortDropReturnsHomeWithoutOpening() {
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()

        val pill = pillInHome()
        val rootHeightPx = homeHeightPx()
        val density = composeRule.density.density

        // Short slow drag (< 18%): peeks up, hides Home pill on frame 0, then drops back cleanly.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            down(pill.center)
            moveBy(Offset(0f, -(rootHeightPx * 0.10f)), delayMillis = 120L)
        }
        composeRule.waitForIdle()
        val overlay = requireNotNull(capturedOverlay)
        assertTrue("should be peeking during upward drag", overlay.isPeeking)
        assertTrue("Home pill must hide from first frame journal is visible", overlay.hidesHomePill)
        composeRule.onNodeWithTag("journalPeekSurface").assertIsDisplayed()

        // Pause > 90ms and release -> drops back without opening.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            advanceEventTime(140L)
            up()
        }
        composeRule.waitForIdle()
        assertFalse(journalOpen)
        assertEquals(PhoneJournalOverlayPhase.CLOSED, overlay.phase)
        composeRule.onNodeWithTag("journalMarkPill").assertIsDisplayed()

        // Negative twin: downward drag in the 8dp halo above the pill does NOT claim swipe-up.
        val haloY = pill.top - 8f * density
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            down(Offset(pill.center.x, haloY))
            moveBy(Offset(0f, 160f), delayMillis = 100L)
            up()
        }
        composeRule.waitForIdle()
        assertFalse(journalOpen)

        // Swipe up starting in the 8dp halo above the pill past 18% commits and opens.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            swipeUp(
                startY = haloY,
                endY = haloY - rootHeightPx * 0.30f,
                durationMillis = 180L,
            )
        }
        composeRule.waitForIdle()
        assertTrue(journalOpen)
        composeRule.onNodeWithTag("journalFullScreen").assertIsDisplayed()
    }

    @Test
    fun downOutsidePillPassingThroughDoesNotRaiseJournal() {
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()

        val pill = pillInHome()
        val rootHeightPx = homeHeightPx()
        val outsideStart = Offset(pill.center.x, (pill.top - 180f).coerceAtLeast(100f))

        // Finger comes down outside the pill zone, slides into the pill, then turns back up past 30%.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            down(outsideStart)
            moveTo(pill.center, delayMillis = 80L)
            moveTo(Offset(pill.center.x, (pill.center.y - rootHeightPx * 0.35f).coerceAtLeast(20f)), delayMillis = 120L)
            up()
        }
        composeRule.waitForIdle()
        val overlay = requireNotNull(capturedOverlay)
        assertFalse("finger that came down outside pill zone must never raise journal", journalOpen)
        assertEquals(PhoneJournalOverlayPhase.CLOSED, overlay.phase)
        assertEquals(0, openAttempts)
    }

    @Test
    fun canceledSwipeUpAndPullDownPastThresholdSettleBack() {
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()

        val pill = pillInHome()
        val rootHeightPx = homeHeightPx()
        val overlay = requireNotNull(capturedOverlay)

        // Swipe up past 30% (> 18% commit threshold), then cancel -> must settle back closed.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            down(pill.center)
            moveBy(Offset(0f, -(rootHeightPx * 0.30f)), delayMillis = 100L)
            cancel()
        }
        composeRule.waitForIdle()
        assertFalse("canceled swipe-up past 18% must not open journal", journalOpen)
        assertEquals(PhoneJournalOverlayPhase.CLOSED, overlay.phase)
        composeRule.onNodeWithTag("journalMarkPill").assertIsDisplayed()

        // Open journal, then pull down past 35% (> 22% commit threshold) and cancel -> must settle open.
        composeRule.onNodeWithTag("journalMarkPill").performClick()
        composeRule.waitForIdle()
        assertTrue(journalOpen)

        composeRule.onNodeWithTag("journalTestBody").performTouchInput {
            down(Offset(centerX, 100f))
            moveBy(Offset(0f, rootHeightPx * 0.35f), delayMillis = 100L)
            cancel()
        }
        composeRule.waitForIdle()
        assertTrue("canceled pull-down past 22% must not close journal", journalOpen)
        assertEquals(PhoneJournalOverlayPhase.OPEN, overlay.phase)
        assertEquals(0f, overlay.offsetPx, 0.5f)
    }

    @Test
    fun homePillReturnsAsSoonAsFallingSheetClearsItWithoutDoubleMark() {
        journalOpen = true
        val phoneInsets = WindowInsetsCompat.Builder()
            .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, 100, 0, 0))
            .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, 66))
            .setInsets(WindowInsetsCompat.Type.systemGestures(), Insets.of(0, 0, 0, 84))
            .build()
        composeRule.setContent { Harness(insets = phoneInsets) }
        composeRule.waitForIdle()

        val overlay = requireNotNull(capturedOverlay)
        assertTrue("homePillTopPx must be measured", overlay.homePillTopPx > 0f)
        assertTrue("homePillTopPx must sit above bottom gesture inset", overlay.homePillTopPx < overlay.containerHeightPx)
        assertTrue("sheetMarkTopPx must be measured", overlay.sheetMarkTopPx > 0f)

        composeRule.mainClock.autoAdvance = false
        composeRule.onNodeWithTag("journalSheetClose").performClick()
        composeRule.mainClock.advanceTimeByFrame()

        var sawStillHiddenAbovePill = false
        var sawReturnedWhileClosing = false
        repeat(25) {
            composeRule.mainClock.advanceTimeBy(16L)
            if (overlay.phase == PhoneJournalOverlayPhase.CLOSING) {
                if (overlay.offsetPx < overlay.homePillTopPx) {
                    assertTrue("pill must stay hidden above homePillTopPx", overlay.hidesHomePill)
                    sawStillHiddenAbovePill = true
                } else if (overlay.offsetPx + overlay.sheetMarkTopPx >= overlay.containerHeightPx) {
                    assertFalse("pill must return once falling sheet clears it", overlay.hidesHomePill)
                    sawReturnedWhileClosing = true
                }
            }
        }
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertTrue("observed falling sheet above pill", sawStillHiddenAbovePill)
        assertTrue("Home pill returned before CLOSING animation completed", sawReturnedWhileClosing)
        assertFalse(journalOpen)
        composeRule.onNodeWithTag("journalMarkPill").assertIsDisplayed()
    }

    @Test
    fun unopenedSwipeUpCommitDropsBackAndLeavesHomeResponsive() {
        composeRule.setContent { Harness(acceptOpen = false) }
        composeRule.waitForIdle()

        val pill = pillInHome()
        val rootHeightPx = homeHeightPx()
        val overlay = requireNotNull(capturedOverlay)

        // Swipe up past 30% when onOpenJournal opens nothing -> sheet drops back and scrim clears.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            swipeUp(
                startY = pill.center.y,
                endY = pill.center.y - rootHeightPx * 0.35f,
                durationMillis = 180L,
            )
        }
        composeRule.waitForIdle()

        assertEquals(1, openAttempts)
        assertFalse(journalOpen)
        assertEquals(PhoneJournalOverlayPhase.CLOSED, overlay.phase)
        assertFalse(overlay.commitAwaitingOpen)
        assertEquals(0, composeRule.onAllNodesWithTag("phoneJournalScrim").fetchSemanticsNodes().size)

        // Home still answers taps cleanly after the declined swipe-up.
        composeRule.onNodeWithTag("journalMarkPill").assertIsDisplayed()
        composeRule.onNodeWithTag("journalMarkPill").performClick()
        composeRule.waitForIdle()
        assertEquals(2, openAttempts)
    }

    @Test
    fun reducedMotionKeepsPillVisibleDuringUncommittedSwipeAndCutsInstantly() {
        reducedMotion = true
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()

        val pill = pillInHome()
        val rootHeightPx = homeHeightPx()

        // Dragging up < 18% under reduced motion mounts no peek surface and leaves pill visible.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            down(pill.center)
            moveBy(Offset(0f, -(rootHeightPx * 0.10f)), delayMillis = 120L)
        }
        composeRule.waitForIdle()
        val overlay = requireNotNull(capturedOverlay)
        assertFalse(overlay.isOverlayVisible)
        assertFalse(overlay.hidesHomePill)
        assertEquals(0, composeRule.onAllNodesWithTag("journalPeekSurface").fetchSemanticsNodes().size)
        composeRule.onNodeWithTag("journalMarkPill").assertIsDisplayed()

        // Pulling further past 18% and releasing opens immediately.
        composeRule.onNodeWithTag("phoneHomeSide").performTouchInput {
            moveBy(Offset(0f, -(rootHeightPx * 0.22f)), delayMillis = 80L)
            up()
        }
        composeRule.waitForIdle()
        assertTrue(journalOpen)
        assertEquals(0f, overlay.offsetPx, 0.01f)

        // Pulling down past 22% closes immediately with zero translation.
        composeRule.onNodeWithTag("journalTestBody").performTouchInput {
            swipeDown(startY = 100f, endY = 100f + rootHeightPx * 0.35f, durationMillis = 180L)
        }
        composeRule.waitForIdle()
        assertFalse(journalOpen)
    }

    @Test
    fun largeTextAt320dpKeepsX48dpUnclippedAndDropsGrabHandleWhenColliding() {
        journalOpen = true
        composeRule.setContent {
            Harness(size = DpSize(320.dp, 640.dp), fontScale = 2.0f)
        }
        composeRule.waitForIdle()

        val barBounds = composeRule.onNodeWithTag("phoneJournalFullBar").getBoundsInRoot()
        val xBounds = composeRule.onNodeWithTag("journalSheetClose").getBoundsInRoot()
        val markBounds = composeRule.onNodeWithTag("journalMarkPill").getBoundsInRoot()
        assertTrue("X width >= 48dp at 200% text", (xBounds.right - xBounds.left) >= 48.dp)
        assertTrue("X height >= 48dp at 200% text", (xBounds.bottom - xBounds.top) >= 48.dp)
        assertTrue("X stays inside bar left edge", xBounds.left >= barBounds.left)
        assertTrue("X stays inside bar right edge", xBounds.right <= barBounds.right)
        assertTrue("X stays inside bar top/bottom", xBounds.top >= barBounds.top && xBounds.bottom <= barBounds.bottom)
        assertTrue("mark does not overlap X", markBounds.left >= xBounds.right)
        assertTrue("mark stays inside bar right edge", markBounds.right <= barBounds.right)
        composeRule.onNodeWithTag("journalGrabHandle").assertIsNotDisplayed()
    }

    @Test
    fun glowQuietSuppressesSecondPullFor700msAndAllowsFreshPullAfter() {
        reducedMotion = true
        journalOpen = true
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()

        val overlay = requireNotNull(capturedOverlay)
        composeRule.mainClock.autoAdvance = false

        // Close journal -> starts 700ms glow-quiet window.
        composeRule.onNodeWithTag("journalSheetClose").performClick()
        composeRule.mainClock.advanceTimeBy(100L)
        assertFalse(journalOpen)
        assertTrue("glowQuiet must be active right after close", overlay.glowQuiet)

        // Pull down on Home's grid at 300ms (inside quiet window): must NOT open glow, even if held past 700ms.
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.onNodeWithTag("sourceGrid").performTouchInput {
            down(Offset(centerX, 80f))
            moveBy(Offset(0f, 400f), delayMillis = 500L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("pull started inside 700ms quiet window must not open glow", 0, glowOpens)

        // Advance well past 700ms so quiet window ends; fresh pull on Home's grid opens glow.
        composeRule.mainClock.advanceTimeBy(200L)
        composeRule.mainClock.advanceTimeByFrame()
        assertFalse("glowQuiet must clear after 700ms", overlay.glowQuiet)
        composeRule.onNodeWithTag("sourceGrid").performTouchInput {
            down(Offset(centerX, 80f))
            moveBy(Offset(0f, 400f), delayMillis = 150L)
            up()
        }
        composeRule.mainClock.advanceTimeBy(100L)
        composeRule.mainClock.advanceTimeByFrame()
        assertEquals("fresh pull after 700ms must open glow", 1, glowOpens)
        composeRule.mainClock.autoAdvance = true
    }

    @Test
    fun journalAskedDuringClosingReentersOpenWithoutCallingOnClose() {
        journalOpen = true
        composeRule.setContent { Harness() }
        composeRule.waitForIdle()

        val overlay = requireNotNull(capturedOverlay)
        assertNotNull(overlay)
        composeRule.mainClock.autoAdvance = false

        // Tap X to enter CLOSING animation (220ms).
        composeRule.onNodeWithTag("journalSheetClose").performClick()
        composeRule.mainClock.advanceTimeBy(60L)
        assertEquals(PhoneJournalOverlayPhase.CLOSING, overlay.phase)
        assertTrue(overlay.closingCommitted)

        // Incoming open request arrives mid-close: must abort close and stay open.
        composeRule.runOnUiThread { journalAsked++ }
        composeRule.mainClock.advanceTimeBy(350L)
        composeRule.mainClock.autoAdvance = true
        composeRule.waitForIdle()

        assertTrue("re-entry during closing must keep journal open", journalOpen)
        assertEquals(PhoneJournalOverlayPhase.OPEN, overlay.phase)
        assertFalse(overlay.closingCommitted)
    }
}
