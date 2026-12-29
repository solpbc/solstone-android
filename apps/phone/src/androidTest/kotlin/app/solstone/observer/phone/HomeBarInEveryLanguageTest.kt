// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Rect
import android.icu.text.BreakIterator
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.PhoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.formfactor.phone.PhoneJournalShellState
import app.solstone.observer.formfactor.phone.PhoneNavigationInputs
import app.solstone.observer.formfactor.phone.PhoneObserverDeckState
import app.solstone.observer.formfactor.phone.PhoneObserverScreen
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.PhoneRouteStack
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.statusPillText
import app.solstone.observer.formfactor.shared.AndroidPhoneText
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourcesReadModel
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/** Home's bar always shows the menu and the whole status, and beside the journal the button that hides Home. */
@RunWith(AndroidJUnit4::class)
class HomeBarInEveryLanguageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val savedReader = PhoneText.reader
    private val savedLocale = PhoneText.locale
    private val savedPattern = PhoneText.monthDayPattern

    private data class Window(val width: Int, val fontScale: Float)
    private data class Shown(val language: String, val window: Window, val status: PhoneStatusModel, val page: PhoneRoute? = null)

    /** A status under the greeting, and how far it is from the greeting and the tiles. */
    private data class Free(val at: String, val lines: Int, val height: Dp, val above: Dp, val below: Dp)

    private var shown by mutableStateOf<Shown?>(null)

    /** What is wrong anywhere, so that one run says all of it. */
    private val wrong = mutableListOf<String>()

    private fun expect(what: String, ok: Boolean) {
        if (!ok) wrong += what
    }

    @After
    fun restoreLanguage() {
        PhoneText.reader = savedReader
        PhoneText.locale = savedLocale
        PhoneText.monthDayPattern = savedPattern
    }

    @Test
    fun aLongStatusNeverCostsAButtonItsPlace() {
        val languages = shippedLanguages()
        assertEquals("a language the app now ships is checked here too", LANGUAGES, languages.toSet())
        composeRule.setContent {
            shown?.let { now ->
                // The status alone changes on a screen that stays, as it does when a sync starts.
                key(now.language, now.window) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.ForcedSize(DpSize(now.window.width.dp, 900.dp)) then
                            DeviceConfigurationOverride.FontScale(now.window.fontScale),
                    ) { Screen(now.status) }
                }
            }
        }
        var twoLines = 0
        var underGreeting = 0
        val free = mutableListOf<Free>()
        for (language in languages) {
            val locale = Locale.forLanguageTag(language)
            composeRule.runOnUiThread {
                AndroidPhoneText(
                    app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) }),
                ).install()
            }
            for (window in WINDOWS) for (together in statuses()) {
                val places = mutableSetOf<Boolean>()
                val tiles = mutableSetOf<Float>()
                for (status in together) {
                    shown = Shown(language, window, status)
                    val screen = look()
                    val words = statusPillText(status)
                    val at = "$language, $window, $words"
                    val home = screen.drawn("phoneHomeSide")
                    val menu = screen.tapped("phoneShelfOpener")
                    val hide = screen.tapped("phoneHideHome")
                    val pill = screen.drawn("statusPill")
                    for ((tag, button) in listOf("phoneShelfOpener" to menu, "phoneHideHome" to hide)) {
                        val drawn = screen.drawn(tag)
                        expect("$at: $tag is squeezed to ${drawn.width} by ${drawn.height}", drawn.width >= 39.5.dp && drawn.height >= 39.5.dp)
                        expect("$at: $tag has ${button.width} by ${button.height} to tap", button.width >= 47.5.dp && button.height >= 47.5.dp)
                        expect("$at: $tag is outside Home", button.left >= home.left - 0.5.dp && button.right <= home.right + 0.5.dp)
                    }
                    expect("$at: the status is outside Home", pill.left >= home.left && pill.right <= home.right)
                    val greeting = screen.drawn("greetingSlot")
                    val under = pill.top >= greeting.bottom
                    places += under
                    tiles += screen.drawn("sourceGrid").top.value
                    if (under) {
                        underGreeting++
                        val height = screen.tapped("statusPill").height
                        expect("$at: $height to tap", height >= 47.5.dp)
                    } else {
                        expect("$at: the status is over the menu", pill.left >= menu.right - 0.5.dp)
                        expect("$at: the status is over the button", pill.right <= hide.left + 0.5.dp)
                        expect("$at: the status is over the greeting", pill.top >= home.top && pill.bottom <= greeting.top)
                        expect("$at: the status fills the bar, ${pill.height} high", pill.height <= 56.5.dp)
                    }
                    val lines = wholeOnLines(at, screen.words(), words, locale)
                    if (lines > 1) twoLines++
                    if (under) free += Free(at, lines, pill.height, pill.top - greeting.bottom, screen.drawn("sourceGrid").top - pill.bottom)
                    expect("$at: $lines lines in the bar", under || lines == 1)
                    lettersKeepToTheirPlace(at, screen, locale)
                }
                val said = together.map { statusPillText(it) }
                expect("$language, $window: the status moves between $said", places.size == 1)
                expect("$language, $window: the tiles move, $tiles, between $said", tiles.size == 1)
            }
        }
        // Two lines stand as free of the greeting and the tiles as the smallest status on one line.
        // Forced sizes are drawn smaller, and a rounded pixel is close to a whole dp there.
        val one = free.filter { it.lines == 1 }.minWith(compareBy({ it.height }, { it.above }))
        for (two in free.filter { it.lines > 1 }) {
            expect(
                "${two.at}: ${two.above} above and ${two.below} below, but ${one.above} and ${one.below} at ${one.at}",
                two.above >= one.above - 1.dp && two.below >= one.below - 1.dp,
            )
        }
        assertEquals(wrong.take(30).joinToString("\n"), 0, wrong.size)
        assertTrue("none took two lines", twoLines > 0)
        assertTrue("none went under the greeting", underGreeting > 0)
    }

    @Test
    fun onAPhoneALongStatusIsWholeAndLeavesTheButtonInReach() {
        composeRule.setContent {
            shown?.let { now ->
                key(now.language, now.window, now.page) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.ForcedSize(DpSize(now.window.width.dp, 800.dp)) then
                            DeviceConfigurationOverride.FontScale(now.window.fontScale),
                    ) { Screen(now.status, besideJournal = false, page = now.page) }
                }
            }
        }
        var smaller = 0
        for (language in shippedLanguages()) {
            val locale = Locale.forLanguageTag(language)
            composeRule.runOnUiThread {
                AndroidPhoneText(
                    app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) }),
                ).install()
            }
            // Home's bar has the menu. A page's bar has the way back, and less room.
            for ((window, page) in PHONES.flatMap { listOf(it to null, it to PAGE) }) {
                val sizes = mutableSetOf<Float>()
                for (status in statuses().flatten().distinct()) {
                    shown = Shown(language, window, status, page)
                    val screen = look()
                    val words = statusPillText(status)
                    val at = "$language, $window, ${page ?: "Home"}, $words"
                    val bar = screen.drawn("phoneAppBar")
                    val button = screen.tapped(if (page == null) "phoneShelfOpener" else "phoneUp")
                    val pill = screen.drawn("statusPill")
                    expect("$at: the status is over the button", pill.left >= button.right - 0.5.dp)
                    expect("$at: the status is outside the bar", pill.right <= bar.right + 0.5.dp && pill.top >= bar.top - 0.5.dp && pill.bottom <= bar.bottom + 0.5.dp)
                    wholeOnLines(at, screen.words(), words, locale)
                    sizes += screen.words().layoutInput.style.fontSize.value
                }
                if (sizes.size > 1) smaller++
            }
        }
        assertEquals(wrong.take(30).joinToString("\n"), 0, wrong.size)
        assertTrue("none was too long for the bar", smaller > 0)
    }

    /** The app's own list, as Android's language settings show it. */
    private fun shippedLanguages(): List<String> = buildList {
        app.resources.getXml(app.resources.getIdentifier("phone_locales_config", "xml", app.packageName)).use { list ->
            while (list.next() != XmlPullParser.END_DOCUMENT) {
                if (list.eventType == XmlPullParser.START_TAG && list.name == "locale") {
                    add(list.getAttributeValue("http://schemas.android.com/apk/res/android", "name"))
                }
            }
        }
    }

    /** Nothing is cut and no word is broken. Returns how many lines it took. */
    private fun wholeOnLines(at: String, layout: TextLayoutResult, words: String, locale: Locale): Int {
        val set = layout.layoutInput.text.text
        expect("$at: it says $set", words.filterNot(Char::isWhitespace) == set.filterNot(Char::isWhitespace))
        // The result's own overflow is about the room the words had, not the room they took.
        val inside = (0 until layout.lineCount).all { line ->
            !layout.isLineEllipsized(line) && layout.getLineRight(line) - layout.getLineLeft(line) <= layout.size.width + 1
        }
        expect("$at: cut off", inside && !layout.multiParagraph.didExceedMaxLines && layout.getLineBottom(layout.lineCount - 1) <= layout.size.height + 1)
        val breaks = BreakIterator.getLineInstance(locale).apply { setText(set) }
        for (line in 0 until layout.lineCount - 1) {
            expect("$at: a word is broken", breaks.isBoundary(layout.getLineEnd(line)))
        }
        return layout.lineCount
    }

    /** Some scripts reach well past their line. Two lines don't touch, and the pill holds all that is drawn. */
    private fun lettersKeepToTheirPlace(at: String, screen: Map<String, SemanticsNode>, locale: Locale) {
        val layout = screen.words()
        val ink = Paint().apply {
            textSize = with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() }
            textLocale = locale
        }
        val letters = (0 until layout.lineCount).map { line ->
            val words = layout.layoutInput.text.text.substring(layout.getLineStart(line), layout.getLineEnd(line)).trim()
            val reach = Rect().also { ink.getTextBounds(words, 0, words.length, it) }
            layout.getLineBaseline(line) + reach.top..layout.getLineBaseline(line) + reach.bottom
        }
        val gap = letters.zipWithNext { upper, lower -> lower.start - upper.endInclusive }.minOrNull() ?: 0f
        expect("$at: two lines touch, $gap px", gap > -1f)

        // The words are drawn alone, with room around, and looked at.
        val around = layout.size.height
        val image = ImageBitmap(layout.size.width.coerceAtLeast(1), layout.size.height + 2 * around)
        val canvas = Canvas(image)
        canvas.translate(0f, around.toFloat())
        layout.multiParagraph.paint(canvas, Color.Black)
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        val inked = { pixel: Int -> pixel ushr 24 > 127 }
        val text = screen.getValue("statusState").positionInRoot.y - around
        val top = text + pixels.indexOfFirst(inked) / image.width
        val bottom = text + pixels.indexOfLast(inked) / image.width + 1
        val pill = screen.getValue("statusPill").let { it.positionInRoot.y..it.positionInRoot.y + it.size.height }
        expect("$at: letters from $top to $bottom in a pill from ${pill.start} to ${pill.endInclusive}", top > pill.start && bottom < pill.endInclusive)
    }

    /** All that is on screen by its tag, from one look: each look waits for the screen to settle. */
    private fun look(): Map<String, SemanticsNode> = buildMap {
        fun add(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.TestTag)?.let { put(it, node) }
            node.children.forEach(::add)
        }
        add(composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode())
    }

    private fun Map<String, SemanticsNode>.words(): TextLayoutResult = mutableListOf<TextLayoutResult>()
        .also { getValue("statusState").config[SemanticsActions.GetTextLayoutResult].action!!.invoke(it) }.single()

    private fun Map<String, SemanticsNode>.drawn(tag: String): DpRect = getValue(tag).let { node ->
        val at = node.positionInRoot
        with(node.layoutInfo.density) { DpRect(at.x.toDp(), at.y.toDp(), (at.x + node.size.width).toDp(), (at.y + node.size.height).toDp()) }
    }

    /** Where a tap reaches it, which is more than what is drawn. */
    private fun Map<String, SemanticsNode>.tapped(tag: String): DpRect = getValue(tag).let { node ->
        val area = node.touchBoundsInRoot
        with(node.layoutInfo.density) { DpRect(area.left.toDp(), area.top.toDp(), area.right.toDp(), area.bottom.toDp()) }
    }

    private val DpRect.width get() = right - left
    private val DpRect.height get() = bottom - top

    @androidx.compose.runtime.Composable
    private fun Screen(status: PhoneStatusModel, besideJournal: Boolean = true, page: PhoneRoute? = null) = PhoneObserverScreen(
        deck = PhoneObserverDeckState(
            loadState = LoadState.Loaded(SourcesReadModel(ObserverStatus(SourceState.OFF, ReasonCode.NONE), emptyList())),
            status = status,
        ),
        journalState = PhoneJournalShellState(
            paired = true,
            sheetOpen = besideJournal,
            rests = besideJournal,
        ),
        navigation = PhoneNavigationInputs(initial = page?.let { PhoneRouteStack.Empty.showInDetail(it) } ?: PhoneRouteStack.Empty),
        journal = { Box(Modifier.fillMaxSize()) },
    )

    private companion object {
        val LANGUAGES = setOf("de", "en-US", "es-419", "fr", "hi", "id", "it", "ja", "ko", "mr", "my", "pt-BR", "te", "th", "zh-Hans")

        /** Where two sides start, and the largest text that keeps them, on a small tablet and a large one. */
        val WINDOWS = listOf(Window(660, 1f), Window(756, 1.3f), Window(1280, 1.3f))

        /** A common phone, at everyday text and at Android's largest. */
        val PHONES = listOf(Window(360, 1f), Window(360, 2f))
        val PAGE = PhoneRoute.SourceDetail("audio")

        val CONNECTED = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )

        /**
         * Each thing the status can say, with a count that takes room where it has one. Those in one list
         * follow each other as a sync starts and ends, and keep one place.
         */
        fun statuses(): List<List<PhoneStatusModel>> {
            val offline = CONNECTED.copy(online = false)
            val everyday = listOf(
                CONNECTED,
                CONNECTED.copy(syncingLingers = true),
                CONNECTED.copy(pendingCount = 888, activelyTransferring = true),
                CONNECTED.copy(pendingCount = 888),
                CONNECTED.copy(audioAwaitingCustody = true),
                offline.copy(connecting = true),
                offline.copy(pendingCount = 888),
                offline.copy(pendingCountKnown = false),
            )
            val behindASync = listOf(
                CONNECTED.copy(importReviewCount = 12),
            ).map { listOf(it, it.copy(pendingCount = 888, activelyTransferring = true), it.copy(syncingLingers = true)) }
            val rarer = listOf(
                CONNECTED.copy(pendingCount = 1_234, activelyTransferring = true),
                offline.copy(pendingCount = 1_234),
                CONNECTED.copy(pendingCountKnown = false),
                CONNECTED.copy(awaitingMarkConfirmation = true),
                CONNECTED.copy(awaitingMarkConfirmation = true, pendingCount = 1_234),
                offline.copy(pairingUnfinished = true),
                CONNECTED.copy(refused = true),
                CONNECTED.copy(refused = true, pendingCount = 1_234),
                CONNECTED.copy(paired = false),
                CONNECTED.copy(
                    unreadableSwitches = app.solstone.observer.harness.WishStoreState.Unreadable(
                        app.solstone.observer.harness.WishStoreReadFailureKind.IO_ERROR,
                        "IOException",
                    ),
                ),
            ).map { listOf(it) }
            return listOf(everyday) + behindASync + rarer
        }
    }
}
