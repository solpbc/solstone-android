// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.material3.adaptive.Posture
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.espresso.Espresso
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.phoneText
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

/** Home on the left and the journal at rest on the right, through the real screen and Back. */
@RunWith(AndroidJUnit4::class)
class PhoneTwoSidesTest {
    @get:Rule
    val composeRule = createComposeRule()

    private var size by mutableStateOf(TABLET)
    /** A half-open fold's edges, in dp. */
    private var crease: Pair<Float, Float>? = null
    private lateinit var inputMode: InputModeManager
    private var paired by mutableStateOf(true)
    private var waiting by mutableStateOf(false)
    private var journalOpen by mutableStateOf(false)
    private var asked by mutableStateOf(0L)
    private var sent by mutableStateOf<Pair<Long, PhoneRoute>?>(null)
    private var sentClosesJournal = false
    private var place: PhoneJournalPlace? = null
    private var pagesMade = 0
    private var statusSeen = false
    private var leaves = 0
    private var rests = 0
    private var restOpensIt = true
    private var webTile by mutableStateOf<PhoneOpenTile?>(null)
    private var tileLeft = 0
    private var rightSide: IntRect? = null

    /** Holds typed words, as a journal page does, and counts how often it is made. */
    @Composable
    private fun StandInJournal(at: PhoneJournalPlace) {
        place = at
        if (!journalOpen) return
        var words by remember { mutableStateOf("") }
        DisposableEffect(Unit) {
            pagesMade++
            onDispose { }
        }
        if (at != PhoneJournalPlace.Away) BasicTextField(words, { words = it }, Modifier.fillMaxSize().testTag("words"))
    }

    @Composable
    private fun Screen() = DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
        val status = connected().copy(paired = paired, online = paired)
        inputMode = LocalInputModeManager.current
        val density = LocalDensity.current
        val posture = Posture(
            isTabletop = false,
            hingeList = listOfNotNull(crease).map { (start, end) ->
                HingeInfo(
                    bounds = with(density) { Rect(start.dp.toPx(), 0f, end.dp.toPx(), size.height.toPx()) },
                    isFlat = false,
                    isVertical = true,
                    isSeparating = true,
                    isOccluding = false,
                )
            },
        )
        val tiles = PhoneTilesBinding(
            open = webTile,
            onLeave = {
                if (webTile != null) tileLeft++
                webTile = null
            },
            onRightSide = { rightSide = it },
        )
        CompositionLocalProvider(LocalPhoneTiles provides tiles) { PhoneObserverScreen(
            loadState = loaded(audioOn()),
            status = status,
            defaultDetailStatus = if (paired) {
                PhoneDefaultDetailStatus.Paired(PhoneStatusSnapshot(status, emptyList()))
            } else {
                val sources = if (waiting) listOf(audioOn()) else emptyList()
                PhoneDefaultDetailStatus.Unpaired(PhoneStatusSnapshot(status, sources))
            },
            onToggle = { _, _ -> },
            onStartObserving = {},
            onConfirmMark = {},
            onCopyAbout = { false },
            journalPaired = paired,
            journalSheetOpen = journalOpen,
            posture = posture,
            onStatusContentVisible = { statusSeen = it },
            onOpenJournal = { asked++ },
            journalRests = paired,
            journalAsked = asked,
            incomingDetail = sent,
            incomingClosesJournal = sentClosesJournal,
            onJournalRest = {
                rests++
                if (restOpensIt) journalOpen = true
            },
            onJournalLeave = {
                leaves++
                journalOpen = false
            },
            journal = { StandInJournal(it) },
        ) }
    }

    private fun openTile(number: Long = 1, drawn: Boolean = false) {
        composeRule.runOnIdle { webTile = PhoneOpenTile(number, "garden", drawn = drawn) }
        composeRule.waitForIdle()
    }

    private fun tag(name: String) = composeRule.onNodeWithTag(name)

    private fun left(matcher: SemanticsMatcher) =
        composeRule.onNode(matcher, useUnmergedTree = true).getBoundsInRoot().left.value

    private fun start() {
        composeRule.setContent { Screen() }
        composeRule.waitForIdle()
    }

    /** Buttons take focus only for an owner with a keyboard. */
    private fun useAKeyboard() = composeRule.runOnIdle { inputMode.requestInputMode(InputMode.Keyboard) }

    private fun resize(to: DpSize) {
        size = to
        composeRule.waitForIdle()
    }

    private fun density(): Float = tag("phoneRightSide").fetchSemanticsNode().layoutInfo.density.density

    private fun widthDp(name: String): Float =
        tag(name).fetchSemanticsNode().let { it.boundsInRoot.width / it.layoutInfo.density.density }

    /** A tablet lies there all night. With the screen off nothing recomposes, which doesn't stop a wait. */
    @Test
    fun theJournalIsAskedForOnlyWhileTheAppIsOnScreen() {
        restOpensIt = false
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        composeRule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        composeRule.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) { Screen() } }
        composeRule.waitUntil(10_000) { rests >= 3 }
        composeRule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        val before = rests
        // A wait can run on the test's clock or on the real one, so both go by.
        composeRule.mainClock.advanceTimeBy(90_000)
        Thread.sleep(5_000)
        assertEquals(before, rests)
        composeRule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        composeRule.waitUntil(10_000) { rests > before }
    }

    @Test
    fun theJournalOpensByItselfBesideHome() {
        start()
        tag("phoneTwoSides").assertIsDisplayed()
        tag("deck").assertIsDisplayed()
        tag("words").assertIsDisplayed()
        tag("phoneOnTop").assertDoesNotExist()
        assertEquals(364f, widthDp("phoneHomeSide"), 1f)
        assertEquals(436f, widthDp("phoneRightSide"), 1f)
        assertFalse("nothing on screen shows a gap in the record", statusSeen)
        assertTrue(place is PhoneJournalPlace.Resting)
    }

    @Test
    fun belowTheRuleThereIsOneSideAndNothingOpensByItself() {
        size = DpSize(659.dp, 900.dp)
        start()
        tag("phoneTwoSides").assertDoesNotExist()
        tag("deck").assertIsDisplayed()
        assertFalse(journalOpen)
        resize(DpSize(900.dp, 479.dp))
        tag("phoneTwoSides").assertDoesNotExist()
    }

    @Test
    fun backClosesOneThingAtATimeOverTheJournal() {
        start()
        tag("phoneShelfOpener").performClick()
        tag("shelfRow-aboutSolstone").performClick()
        tag("licencesRow").performScrollTo().performClick()
        tag("licencesRow").assertDoesNotExist()
        Espresso.pressBack()
        tag("licencesRow").assertExists()
        Espresso.pressBack()
        tag("shelfRow-aboutSolstone").assertIsDisplayed()
        Espresso.pressBack()
        tag("phoneOnTop").assertDoesNotExist()
        tag("words").assertIsDisplayed()

        tag("phoneHideHome").performClick()
        tag("phoneJournalBar").assertIsDisplayed()
        Espresso.pressBack()
        tag("phoneHideHome").assertIsDisplayed()
        assertEquals("the journal page was never made again", 1, pagesMade)
    }

    @Test
    fun aPickOnHomeReplacesWhatIsOnTopAndTheXClosesAllOfIt() {
        start()
        useAKeyboard()
        tag("importTile").performClick()
        tag("phoneOnTop").assertIsDisplayed()
        tag("phoneCloseTop").assertIsFocused()
        tag("addMoreTile").performClick()
        tag("addMoreRow-audio").performScrollTo().performClick()
        tag("phoneUp").assertIsDisplayed()
        tag("phoneCloseTop").performClick()
        tag("phoneOnTop").assertDoesNotExist()
        assertEquals(1, pagesMade)
    }

    @Test
    fun statusOnTopHasOneLeftEdgeAndHeadsNoEmptyColumns() {
        start()
        tag("statusPill").performClick()
        val edge = left(hasText(checkNotNull(headingText(PhonePane.STATUS))) and hasAnyAncestor(hasTestTag("phoneOnTop")))
        assertEquals(edge, left(hasTestTag("intakeRow-audio")), 1f)
        assertEquals(edge, left(hasText(phoneText("android.status.journal.version"))), 1f)
        assertEquals(edge, left(hasText(phoneText("android.migration.technical.details"))), 1f)
        tag("intakeHeading-soFar").assertDoesNotExist()
    }

    @Test
    fun withHomeTuckedAwayTheXIsWhereItsMenuWas() {
        start()
        val menu = tag("phoneShelfOpener").getBoundsInRoot()
        tag("phoneHideHome").performClick()
        val x = tag("phoneShowHome").getBoundsInRoot()
        assertEquals(menu.left.value, x.left.value, 1f)
        assertEquals(menu.top.value, x.top.value, 1f)
    }

    @Test
    fun tilesInARowAreEquallyTallWithOrWithoutASwitch() {
        start()
        val audio = tag("sourceTile-audio").getBoundsInRoot()
        val import = tag("importTile").getBoundsInRoot()
        assertEquals("one row", audio.top.value, import.top.value, 1f)
        assertEquals("one height", audio.bottom.value, import.bottom.value, 1f)
        // A tile with no switch leaves a switch's height above its name, so the names share a line.
        val name = composeRule.onNode(hasText(phoneText("android.setup.import")) and hasAnyAncestor(hasTestTag("importTile")), useUnmergedTree = true)
        assertTrue(name.getBoundsInRoot().top - import.top >= 48.dp)
    }

    @Test
    fun homeStaysInReachOfAScreenReaderWhileSomethingIsOnTopAndTheJournalDoesNot() {
        start()
        listOf("phoneShelfOpener", "statusPill").forEach { opener ->
            tag(opener).performClick()
            tag("phoneOnTop").assertIsDisplayed()
            tag("importTile").assertHasClickAction()
            tag("phoneShelfOpener").assertHasClickAction()
            tag("words").assertDoesNotExist()
            tag("phoneCloseTop").performClick()
            tag("words").assertExists()
        }
    }

    @Test
    fun aGapInTheRecordCountsAsSeenOnlyWhileStatusIsShowing() {
        start()
        assertFalse(statusSeen)
        tag("statusPill").performClick()
        composeRule.waitForIdle()
        assertTrue(statusSeen)
        tag("importTile").performClick()
        composeRule.waitForIdle()
        assertFalse(statusSeen)
    }

    @Test
    fun foldingWithNothingTouchedShowsHomeAndPutsTheJournalAway() {
        start()
        resize(PHONE)
        tag("deck").assertIsDisplayed()
        assertEquals(1, leaves)
        assertFalse(journalOpen)
        resize(TABLET)
        assertTrue(journalOpen)
    }

    @Test
    fun foldingAfterTheJournalWasTouchedKeepsItAndItsWords() {
        start()
        tag("words").performTouchInput { click() }
        tag("words").performTextInput("half a thought")
        resize(PHONE)
        assertEquals(PhoneJournalPlace.OverHome, place)
        assertEquals(0, leaves)
        resize(TABLET)
        tag("words").assertTextEquals("half a thought")
        assertEquals(1, pagesMade)
    }

    @Test
    fun focusTheOwnerDidNotMoveIsNotATouch() {
        start()
        tag("importTile").performClick()
        tag("phoneCloseTop").performClick()
        tag("deck").performTouchInput { click(bottomRight) }
        // What the journal's own PIN field does.
        tag("words").performTextInput("x")
        resize(PHONE)
        assertEquals(1, leaves)
    }

    @Test
    fun aPageOnTopComesThroughAFoldEitherWay() {
        start()
        tag("importTile").performClick()
        resize(PHONE)
        tag("phoneUp").assertIsDisplayed()
        tag("deck").assertDoesNotExist()
        resize(TABLET)
        tag("phoneOnTop").assertIsDisplayed()

        // Home touched last: Home shows, and the page is back on top once there is room.
        tag("deck").performTouchInput { click(bottomRight) }
        resize(PHONE)
        tag("deck").assertIsDisplayed()
        tag("phoneUp").assertDoesNotExist()
        resize(TABLET)
        tag("phoneOnTop").assertIsDisplayed()
    }

    @Test
    fun homeStaysTuckedAwayThroughAFoldAndARestart() {
        val restart = StateRestorationTester(composeRule)
        restart.setContent { Screen() }
        useAKeyboard()
        tag("phoneHideHome").performClick()
        tag("phoneShowHome").assertIsFocused()
        tag("deck").assertIsNotDisplayed()
        resize(PHONE)
        assertEquals(PhoneJournalPlace.OverHome, place)
        resize(TABLET)
        tag("phoneShowHome").assertIsDisplayed()
        restart.emulateSavedInstanceStateRestore()
        tag("phoneShowHome").performClick()
        tag("phoneHideHome").assertIsFocused()
        tag("deck").assertIsDisplayed()
    }

    @Test
    fun goingForTheJournalClosesWhatIsOnTop() {
        start()
        tag("importTile").performClick()
        composeRule.runOnIdle { asked++ }
        tag("phoneOnTop").assertDoesNotExist()
        tag("words").assertIsDisplayed()
    }

    @Test
    fun goingForTheJournalMovesFocusThere() {
        start()
        useAKeyboard()
        tag("importTile").performClick()
        tag("phoneCloseTop").assertIsFocused()
        composeRule.runOnIdle { asked++ }
        composeRule.waitForIdle()
        tag("words").assertIsFocused()
        tag("phoneShelfOpener").requestFocus()
        composeRule.runOnIdle { asked++ }
        composeRule.waitForIdle()
        tag("words").assertIsFocused()
    }

    /** Two effects moved focus when a page on top closed for the journal, and the last one won. */
    @Test
    fun goingForTheJournalNeverSendsFocusBackToHome() {
        start()
        useAKeyboard()
        fun hasFocus(name: String) = tag(name).fetchSemanticsNode().config[SemanticsProperties.Focused]
        val wentHome = mutableListOf<String>()
        repeat(10) { round ->
            tag("importTile").requestFocus()
            tag("importTile").performClick()
            tag("phoneCloseTop").assertIsFocused()
            composeRule.mainClock.autoAdvance = false
            composeRule.runOnUiThread { asked++ }
            repeat(8) { frame ->
                composeRule.mainClock.advanceTimeByFrame()
                if (hasFocus("importTile")) wentHome += "$round.$frame"
            }
            composeRule.mainClock.autoAdvance = true
            tag("words").assertIsFocused()
        }
        assertEquals(emptyList<String>(), wentHome)
    }

    @Test
    fun closingAPagePutsFocusWhereItWasOpenedFrom() {
        start()
        useAKeyboard()
        for (opener in listOf("importTile", "sourceTile-audio")) {
            tag(opener).requestFocus()
            tag(opener).assertIsFocused()
            tag(opener).performClick()
            tag("phoneCloseTop").assertIsFocused()
            Espresso.pressBack()
            composeRule.waitForIdle()
            tag(opener).assertIsFocused()
            tag(opener).performClick()
            tag("phoneCloseTop").performClick()
            composeRule.waitForIdle()
            tag(opener).assertIsFocused()
        }
    }

    /** A press gives no focus on its own, and Back closes the page all the same. */
    @Test
    fun closingAPagePutsFocusOnWhatWasPressed() {
        start()
        useAKeyboard()
        tag("sourceTile-audio").requestFocus()
        tag("importTile").performTouchInput { click() }
        tag("phoneCloseTop").assertIsFocused()
        Espresso.pressBack()
        composeRule.waitForIdle()
        tag("importTile").assertIsFocused()
    }

    @Test
    fun aPageSentJustAsTheWindowNarrowsIsNotBehindTheJournal() {
        start()
        tag("words").performClick()
        sentClosesJournal = true
        composeRule.runOnIdle {
            sent = 1L to PhoneRoute.Import
            size = PHONE
        }
        composeRule.waitForIdle()
        assertFalse(journalOpen)
        composeRule.onNodeWithTag("phoneUp").assertIsDisplayed()
    }

    @Test
    fun aPageTheAppOpensByItselfLeavesTheJournalOverHome() {
        size = PHONE
        journalOpen = true
        start()
        composeRule.runOnIdle { sent = 1L to PhoneRoute.Notifications }
        composeRule.waitForIdle()
        assertTrue(journalOpen)
        assertEquals(PhoneJournalPlace.OverHome, place)
    }

    @Test
    fun withNothingPairedTheRightSideIsStatus() {
        paired = false
        start()
        tag("phoneDefaultDetail").assertIsDisplayed()
        assertFalse(journalOpen)
        tag("phoneHideHome").performClick()
        tag("phoneShowHome").assertIsDisplayed()
        tag("phoneDefaultDetail").assertIsDisplayed()
    }

    /** Without a journal but with memories waiting, status is what the right side rests on. */
    @Test
    fun statusAtRestStandsWhereStatusOnTopDoes() {
        waiting = true
        start()
        // Not the narrowest two sides to the dp: a small screen rounds that down to one.
        for (width in listOf(664, 1280)) {
            resize(DpSize(width.dp, 800.dp))
            tag("statusPill").performClick()
            val onTop = tag("intakeRow-audio").getBoundsInRoot()
            tag("phoneCloseTop").performClick()
            paired = false
            composeRule.waitForIdle()
            tag("phoneOnTop").assertDoesNotExist()
            val heading = tag("phoneDefaultStatusHeading").getBoundsInRoot()
            assertEquals("left at $width", onTop.left.value, heading.left.value, 1f)
            val row = tag("waitingRow-audio").getBoundsInRoot()
            assertEquals("right at $width", onTop.right.value, row.right.value, 1f)
            val create = tag("statusPaneCreate").getBoundsInRoot()
            assertEquals("button at $width", onTop.left.value, create.left.value, 1f)
            assertEquals(minOf(372f, (onTop.right - onTop.left).value), (create.right - create.left).value, 1f)
            val connect = tag("statusPaneConnect").getBoundsInRoot()
            assertEquals(create.left.value, connect.left.value, 1f)
            assertEquals(create.right.value, connect.right.value, 1f)
            paired = true
            composeRule.waitForIdle()
        }
    }

    @Test
    fun thePageAboutHavingNoJournalKeepsTheWholeRightSide() {
        size = DpSize(1280.dp, 800.dp)
        paired = false
        start()
        val side = tag("phoneRightSide").getBoundsInRoot()
        val page = tag("phoneDefaultDetail").getBoundsInRoot()
        assertEquals(page.left.value - side.left.value, side.right.value - page.right.value, 1f)
    }

    @Test
    fun aWebTileIsOneMoreThingOnTop() {
        start()
        useAKeyboard()
        tag("importTile").performClick()
        openTile()
        composeRule.onNodeWithText("garden").assertIsDisplayed()
        tag("phoneCloseTop").assertIsFocused()
        assertEquals("the tile closed itself", 0, tileLeft)

        // Whatever Home opens next takes its place, and what the tile replaced doesn't come back.
        tag("phoneShelfOpener").performClick()
        composeRule.waitForIdle()
        assertEquals(1, tileLeft)
        tag("shelfRow-aboutSolstone").assertIsDisplayed()
        tag("phoneCloseTop").performClick()
        tag("phoneOnTop").assertDoesNotExist()
        tag("words").assertIsDisplayed()

        openTile(2)
        tag("phoneCloseTop").performClick()
        assertEquals(2, tileLeft)
        openTile(3)
        Espresso.pressBack()
        composeRule.waitForIdle()
        assertEquals(3, tileLeft)
        openTile(4)
        composeRule.runOnIdle { asked++ }
        composeRule.waitForIdle()
        assertEquals("going for the journal closes it", 4, tileLeft)
        openTile(5)
        tag("phoneHideHome").performClick()
        composeRule.waitForIdle()
        assertEquals(5, tileLeft)
        tag("phoneOnTop").assertDoesNotExist()
        assertEquals("the journal page was never made again", 1, pagesMade)
    }

    @Test
    fun underAWebTilesOwnWindowNothingOnTheRightCanBeReached() {
        start()
        openTile(drawn = true)
        listOf("words", "phoneCloseTop", "phoneOnTop").forEach { tag(it).assertDoesNotExist() }
        tag("importTile").assertHasClickAction()
        tag("phoneShelfOpener").assertHasClickAction()
        composeRule.runOnIdle { webTile = null }
        composeRule.waitForIdle()
        tag("words").assertIsDisplayed()
    }

    @Test
    fun aWebTileThatTakesAMomentShowsThatItIsLoading() {
        start()
        composeRule.mainClock.autoAdvance = false
        composeRule.runOnUiThread { webTile = PhoneOpenTile(1, "garden") }
        composeRule.mainClock.advanceTimeBy(TILE_LOADING_MS - 200)
        composeRule.onNodeWithText("garden").assertIsDisplayed()
        tag("phoneTileLoading").assertDoesNotExist()
        composeRule.mainClock.advanceTimeBy(400)
        tag("phoneTileLoading").assertIsDisplayed()
        composeRule.runOnUiThread { webTile = webTile?.copy(up = true) }
        composeRule.mainClock.advanceTimeBy(100)
        tag("phoneTileLoading").assertDoesNotExist()
        composeRule.mainClock.autoAdvance = true
        composeRule.runOnUiThread { webTile = null }
    }

    /** The tile's own window follows these places, and on one side it has the whole of it. */
    @Test
    fun aFoldKeepsTheWebTileAndSaysWhereItGoes() {
        start()
        val wide = checkNotNull(rightSide)
        assertEquals(widthDp("phoneRightSide"), wide.width / density(), 1f)
        assertTrue(wide.left > 0)
        tag("words").performTouchInput { click() }
        openTile(drawn = true)
        resize(PHONE)
        assertEquals(null, rightSide)
        assertEquals(0, tileLeft)
        assertEquals("the journal is not what stands behind it", 1, leaves)
        resize(TABLET)
        assertEquals(wide, rightSide)
        assertEquals(0, tileLeft)
        tag("phoneCloseTop").assertDoesNotExist()
        composeRule.runOnIdle { webTile = null }
        composeRule.waitForIdle()
        tag("words").assertIsDisplayed()
    }

    @Test
    fun theSidesMeetOnAnOpenFold() {
        size = FOLD
        crease = 336f to 337f
        composeRule.setContent { Screen() }
        composeRule.waitForIdle()
        assertEquals(widthDp("phoneHomeSide"), widthDp("phoneRightSide"), 1f)
        val home = tag("phoneHomeSide").fetchSemanticsNode().boundsInRoot
        val right = tag("phoneRightSide").fetchSemanticsNode().boundsInRoot
        val density = tag("phoneHomeSide").fetchSemanticsNode().layoutInfo.density.density
        assertEquals("the gap over a half-open fold", 28f, (right.left - home.right) / density, 1f)
    }

    private companion object {
        val TABLET = DpSize(800.dp, 900.dp)
        val FOLD = DpSize(673.dp, 841.dp)
        val PHONE = DpSize(412.dp, 900.dp)
    }
}

private fun audioOn() = SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE)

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
