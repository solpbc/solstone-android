// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2027 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Paint
import android.graphics.Rect
import android.icu.text.BreakIterator
import android.os.LocaleList
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.PRIVACY_POLICY_BASE_URL
import app.solstone.core.i18n.PRIVACY_POLICY_LOCALES
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.phoneText
import app.solstone.core.i18n.privacyPolicyUrl
import app.solstone.core.i18n.shouldShowEnglishPrivacyNotice
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.formfactor.phone.LocalPhoneCalendar
import app.solstone.observer.formfactor.phone.PhoneAboutPane
import app.solstone.observer.formfactor.phone.PhoneCalendarBinding
import app.solstone.observer.formfactor.phone.PhoneCalendarPaneState
import app.solstone.observer.formfactor.phone.PhoneJournalShellState
import app.solstone.observer.formfactor.phone.PhoneNavigationInputs
import app.solstone.observer.formfactor.phone.PhoneObserverDeckState
import app.solstone.observer.formfactor.phone.PhoneObserverScreen
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.PhoneRouteStack
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.formfactor.phone.PhoneTheme
import app.solstone.observer.formfactor.phone.PhoneThisDevicePane
import app.solstone.observer.formfactor.shared.AndroidPhoneText
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourcesReadModel
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhonePrivacyPolicyTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val savedReader = PhoneText.reader
    private val savedLocale = PhoneText.locale
    private val savedPattern = PhoneText.monthDayPattern

    private class RecordingUiContext(
        base: Context,
        private val onStartActivity: (Intent) -> Unit,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = object : ContextWrapper(super.getApplicationContext()) {
            override fun startActivity(intent: Intent) = onStartActivity(intent)
        }

        override fun startActivity(intent: Intent) = onStartActivity(intent)
    }

    private data class LocaleCase(
        val label: String,
        val languageTags: String,
        val expectedUrl: String,
        val expectNotice: Boolean,
    )

    @After
    fun restoreLanguage() {
        PhoneText.reader = savedReader
        PhoneText.locale = savedLocale
        PhoneText.monthDayPattern = savedPattern
    }

    private fun installLocaleTags(languageTags: String): Context {
        val localized = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply {
                setLocales(LocaleList.forLanguageTags(languageTags))
            },
        )
        AndroidPhoneText(localized).install()
        return localized
    }

    private fun privacyCases(): List<LocaleCase> {
        val shipped = shippedLanguages(app)
        val unpublished = shipped.filter { it != "en-US" && it !in PRIVACY_POLICY_LOCALES }
        val cases = mutableListOf(
            LocaleCase("en-US", "en-US", PRIVACY_POLICY_BASE_URL, expectNotice = false),
            LocaleCase("zh-TW fallback", "zh-TW,zh,en-US", PRIVACY_POLICY_BASE_URL, expectNotice = false),
            LocaleCase("te", "te", "https://solpbc.org/te/privacy", expectNotice = false),
            LocaleCase("pt-BR", "pt-BR", "https://solpbc.org/pt-br/privacy", expectNotice = false),
            LocaleCase("id-ID", "id-ID", "https://solpbc.org/id/privacy", expectNotice = false),
            LocaleCase("zh-CN", "zh-CN,zh,en-US", "https://solpbc.org/zh-hans/privacy", expectNotice = false),
        )
        for (tag in unpublished) {
            cases += LocaleCase(tag, tag, PRIVACY_POLICY_BASE_URL, expectNotice = true)
        }
        return cases
    }

    @Test
    fun aboutPaneOpensLocalizedPolicyAndGatesNoticeByRealLocale() {
        var activeCase by mutableStateOf<LocaleCase?>(null)
        var lastIntent: Intent? = null
        composeRule.setContent {
            val uiContext = LocalContext.current
            val recorder = remember(uiContext) { RecordingUiContext(uiContext) { lastIntent = it } }
            activeCase?.let { case ->
                key(case.label) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 900.dp)),
                    ) {
                        CompositionLocalProvider(LocalContext provides recorder) {
                            PhoneTheme {
                                PhoneAboutPane(
                                    onOpenLicences = {},
                                    reading = null,
                                )
                            }
                        }
                    }
                }
            }
        }

        for (case in privacyCases()) {
            composeRule.runOnUiThread {
                lastIntent = null
                installLocaleTags(case.languageTags)
                assertEquals(case.label, case.expectedUrl, privacyPolicyUrl(phoneLocale()))
                assertEquals(case.label, case.expectNotice, shouldShowEnglishPrivacyNotice(phoneLocale()))
                activeCase = case
            }
            composeRule.waitForIdle()
            if (case.expectNotice) {
                composeRule.onNodeWithTag("aboutPrivacyEnglishNotice").assertExists()
            } else {
                composeRule.onNodeWithTag("aboutPrivacyEnglishNotice").assertDoesNotExist()
            }
            composeRule.onNodeWithTag("aboutPrivacyRow").performClick()
            composeRule.runOnIdle {
                assertEquals(case.label, Intent.ACTION_VIEW, lastIntent?.action)
                assertEquals(case.label, case.expectedUrl, lastIntent?.dataString)
            }
        }
    }

    @Test
    fun shelfOpensLocalizedPolicyAndGatesNoticeThroughObserverScreen() {
        var activeCase by mutableStateOf<LocaleCase?>(null)
        var lastIntent: Intent? = null
        composeRule.setContent {
            val uiContext = LocalContext.current
            val recorder = remember(uiContext) { RecordingUiContext(uiContext) { lastIntent = it } }
            activeCase?.let { case ->
                key(case.label) {
                    DeviceConfigurationOverride(
                        DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 900.dp)),
                    ) {
                        CompositionLocalProvider(LocalContext provides recorder) {
                            PhoneObserverScreen(
                                deck = PhoneObserverDeckState(
                                    loadState = LoadState.Loaded(
                                        SourcesReadModel(ObserverStatus(SourceState.OFF, ReasonCode.NONE), emptyList()),
                                    ),
                                    status = CONNECTED,
                                ),
                                journalState = PhoneJournalShellState(paired = true),
                                navigation = PhoneNavigationInputs(),
                                journal = { Box(Modifier.fillMaxSize()) },
                            )
                        }
                    }
                }
            }
        }

        for (case in privacyCases()) {
            composeRule.runOnUiThread {
                lastIntent = null
                installLocaleTags(case.languageTags)
                activeCase = case
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("phoneShelfOpener").performClick()
            composeRule.waitForIdle()
            if (case.expectNotice) {
                composeRule.onNodeWithTag("shelfPrivacyEnglishNotice").assertExists()
            } else {
                composeRule.onNodeWithTag("shelfPrivacyEnglishNotice").assertDoesNotExist()
            }
            composeRule.onNodeWithTag("shelfPrivacy").performClick()
            composeRule.runOnIdle {
                assertEquals(case.label, Intent.ACTION_VIEW, lastIntent?.action)
                assertEquals(case.label, case.expectedUrl, lastIntent?.dataString)
            }
        }
    }

    @Test
    fun teluguHapticsSwitchLabelFitsAtNormalAndLargeText() {
        val teLocale = Locale.forLanguageTag("te")
        var fontScale by mutableStateOf(1f)
        var hapticsEnabled by mutableStateOf(true)

        composeRule.runOnUiThread {
            installLocaleTags("te")
        }
        assertEquals("te", phoneLocale().toLanguageTag())
        val expectedLabel = phoneText("android.shelf.haptics")
        assertTrue(
            "compiled Telugu haptics label must contain Telugu script, got '$expectedLabel'",
            expectedLabel.any { it in '\u0C00'..'\u0C7F' },
        )

        composeRule.setContent {
            key(fontScale) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 900.dp)) then
                        DeviceConfigurationOverride.FontScale(fontScale),
                ) {
                    PhoneTheme {
                        PhoneThisDevicePane(
                            version = "2.1.88",
                            hapticsEnabled = hapticsEnabled,
                            onHapticsChanged = { hapticsEnabled = it },
                            onOpenTechnicalDetails = {},
                            onOpenEventLog = {},
                            onOpenProblemReports = {},
                            paired = false,
                            onUnpair = {},
                        )
                    }
                }
            }
        }

        for (scale in listOf(1f, 2f)) {
            fontScale = scale
            composeRule.waitForIdle()
            val rowNode = composeRule.onNodeWithTag("thisDeviceHaptics", useUnmergedTree = true).fetchSemanticsNode()
            val labelNode = findTextNode(rowNode, expectedLabel)
                ?: error("haptics label node not found at scale=$scale")
            val layouts = mutableListOf<TextLayoutResult>()
            labelNode.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()

            assertFalse("scale=$scale exceeded maxLines", layout.multiParagraph.didExceedMaxLines)
            for (line in 0 until layout.lineCount) {
                assertFalse("scale=$scale line $line ellipsized", layout.isLineEllipsized(line))
                val lineWidth = layout.getLineRight(line) - layout.getLineLeft(line)
                assertTrue(
                    "scale=$scale line $line width $lineWidth exceeds ${layout.size.width}",
                    lineWidth <= layout.size.width + 1f,
                )
            }
            assertTrue(
                "scale=$scale bottom ${layout.getLineBottom(layout.lineCount - 1)} exceeds ${layout.size.height}",
                layout.getLineBottom(layout.lineCount - 1) <= layout.size.height + 1f,
            )

            val rendered = layout.layoutInput.text.text
            val breaks = BreakIterator.getLineInstance(teLocale).apply { setText(rendered) }
            for (line in 0 until layout.lineCount - 1) {
                assertTrue(
                    "scale=$scale broke inside a word at line $line of '$rendered'",
                    breaks.isBoundary(layout.getLineEnd(line)),
                )
            }

            val rowBounds = rowNode.boundsInRoot
            val labelBounds = labelNode.boundsInRoot
            assertTrue("scale=$scale label width > 0", labelBounds.width > 0f)
            assertTrue("scale=$scale label height > 0", labelBounds.height > 0f)
            assertTrue("scale=$scale label stays within row left/right", labelBounds.left >= rowBounds.left - 1f && labelBounds.right <= rowBounds.right + 1f)
            assertTrue("scale=$scale label stays within row top/bottom", labelBounds.top >= rowBounds.top - 1f && labelBounds.bottom <= rowBounds.bottom + 1f)

            val ink = Paint().apply {
                textSize = with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() }
                textLocale = teLocale
            }
            val lineInkRanges = (0 until layout.lineCount).map { line ->
                val slice = rendered.substring(layout.getLineStart(line), layout.getLineEnd(line)).trim()
                val reach = Rect().also { ink.getTextBounds(slice, 0, slice.length, it) }
                layout.getLineBaseline(line) + reach.top..layout.getLineBaseline(line) + reach.bottom
            }
            val gap = lineInkRanges.zipWithNext { upper, lower -> lower.start - upper.endInclusive }.minOrNull() ?: 0f
            assertTrue("scale=$scale wrapped Telugu lines touch ($gap px)", gap > -1f)

            val around = layout.size.height
            val image = ImageBitmap(layout.size.width.coerceAtLeast(1), layout.size.height + 2 * around)
            val canvas = Canvas(image)
            canvas.translate(0f, around.toFloat())
            layout.multiParagraph.paint(canvas, Color.Black)
            val pixels = IntArray(image.width * image.height)
            image.readPixels(pixels)
            val inked = { pixel: Int -> pixel ushr 24 > 127 }
            val firstInked = pixels.indexOfFirst(inked)
            val lastInked = pixels.indexOfLast(inked)
            assertTrue("scale=$scale rendered Telugu ink pixels", firstInked >= 0 && lastInked >= firstInked)
            val textOriginY = labelNode.positionInRoot.y - around
            val inkTop = textOriginY + firstInked / image.width
            val inkBottom = textOriginY + lastInked / image.width + 1
            assertTrue(
                "scale=$scale Telugu glyph ink [$inkTop..$inkBottom] escapes row [${rowBounds.top}..${rowBounds.bottom}]",
                inkTop >= rowBounds.top && inkBottom <= rowBounds.bottom,
            )
        }

        composeRule.onNodeWithTag("thisDeviceHaptics").performClick()
        composeRule.runOnIdle { assertFalse(hapticsEnabled) }
    }

    @Test
    fun teluguCalendarAllowButtonFitsAtNormalAndLargeText() {
        val teLocale = Locale.forLanguageTag("te")
        var fontScale by mutableStateOf(1f)
        var requestPermissionClicks = 0

        composeRule.runOnUiThread {
            installLocaleTags("te")
        }
        assertEquals("te", phoneLocale().toLanguageTag())
        val expectedLabel = phoneText("android.calendar.allow.calendar")
        assertTrue(
            "compiled Telugu calendar allow label must contain Telugu script, got '$expectedLabel'",
            expectedLabel.any { it in '\u0C00'..'\u0C7F' },
        )

        composeRule.setContent {
            key(fontScale) {
                DeviceConfigurationOverride(
                    DeviceConfigurationOverride.ForcedSize(DpSize(360.dp, 900.dp)) then
                        DeviceConfigurationOverride.FontScale(fontScale),
                ) {
                    CompositionLocalProvider(
                        LocalPhoneCalendar provides PhoneCalendarBinding(
                            state = PhoneCalendarPaneState(permissionGranted = false),
                            onRequestPermission = { requestPermissionClicks++ },
                        ),
                    ) {
                        PhoneObserverScreen(
                            deck = PhoneObserverDeckState(
                                loadState = LoadState.Loaded(
                                    SourcesReadModel(ObserverStatus(SourceState.OFF, ReasonCode.NONE), emptyList()),
                                ),
                                status = CONNECTED,
                            ),
                            journalState = PhoneJournalShellState(paired = true),
                            navigation = PhoneNavigationInputs(
                                initial = PhoneRouteStack.Empty.showInDetail(PhoneRoute.CalendarSetup),
                            ),
                            journal = { Box(Modifier.fillMaxSize()) },
                        )
                    }
                }
            }
        }

        for (scale in listOf(1f, 2f)) {
            fontScale = scale
            composeRule.waitForIdle()
            composeRule.onNodeWithText(expectedLabel).performScrollTo()
            composeRule.waitForIdle()

            val buttonNode = composeRule.onNodeWithText(expectedLabel).fetchSemanticsNode()
            val labelNode = composeRule.onNodeWithText(expectedLabel, useUnmergedTree = true).fetchSemanticsNode()
            val layouts = mutableListOf<TextLayoutResult>()
            labelNode.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            val layout = layouts.single()

            assertFalse("scale=$scale exceeded maxLines", layout.multiParagraph.didExceedMaxLines)
            for (line in 0 until layout.lineCount) {
                assertFalse("scale=$scale line $line ellipsized", layout.isLineEllipsized(line))
                val lineWidth = layout.getLineRight(line) - layout.getLineLeft(line)
                assertTrue(
                    "scale=$scale line $line width $lineWidth exceeds ${layout.size.width}",
                    lineWidth <= layout.size.width + 1f,
                )
            }
            assertTrue(
                "scale=$scale bottom ${layout.getLineBottom(layout.lineCount - 1)} exceeds ${layout.size.height}",
                layout.getLineBottom(layout.lineCount - 1) <= layout.size.height + 1f,
            )

            val rendered = layout.layoutInput.text.text
            val breaks = BreakIterator.getLineInstance(teLocale).apply { setText(rendered) }
            for (line in 0 until layout.lineCount - 1) {
                assertTrue(
                    "scale=$scale broke inside a word at line $line of '$rendered'",
                    breaks.isBoundary(layout.getLineEnd(line)),
                )
            }

            val buttonBounds = buttonNode.boundsInRoot
            val labelBounds = labelNode.boundsInRoot
            assertTrue("scale=$scale label width > 0", labelBounds.width > 0f)
            assertTrue("scale=$scale label height > 0", labelBounds.height > 0f)
            assertTrue("scale=$scale label stays within button left/right", labelBounds.left >= buttonBounds.left - 1f && labelBounds.right <= buttonBounds.right + 1f)
            assertTrue("scale=$scale label stays within button top/bottom", labelBounds.top >= buttonBounds.top - 1f && labelBounds.bottom <= buttonBounds.bottom + 1f)
            val screenWidthPx = with(buttonNode.layoutInfo.density) { 360.dp.toPx() }
            assertTrue("scale=$scale button stays within 360dp viewport", buttonBounds.left >= -1f && buttonBounds.right <= screenWidthPx + 1f)
            val minTouchPx = with(buttonNode.layoutInfo.density) { 47.5.dp.toPx() }
            assertTrue("scale=$scale touch target height ${buttonNode.touchBoundsInRoot.height} < $minTouchPx", buttonNode.touchBoundsInRoot.height >= minTouchPx)

            val ink = Paint().apply {
                textSize = with(layout.layoutInput.density) { layout.layoutInput.style.fontSize.toPx() }
                textLocale = teLocale
            }
            val lineInkRanges = (0 until layout.lineCount).map { line ->
                val slice = rendered.substring(layout.getLineStart(line), layout.getLineEnd(line)).trim()
                val reach = Rect().also { ink.getTextBounds(slice, 0, slice.length, it) }
                layout.getLineBaseline(line) + reach.top..layout.getLineBaseline(line) + reach.bottom
            }
            val gap = lineInkRanges.zipWithNext { upper, lower -> lower.start - upper.endInclusive }.minOrNull() ?: 0f
            assertTrue("scale=$scale wrapped Telugu lines touch ($gap px)", gap > -1f)

            val around = layout.size.height
            val image = ImageBitmap(layout.size.width.coerceAtLeast(1), layout.size.height + 2 * around)
            val canvas = Canvas(image)
            canvas.translate(0f, around.toFloat())
            layout.multiParagraph.paint(canvas, Color.Black)
            val pixels = IntArray(image.width * image.height)
            image.readPixels(pixels)
            val inked = { pixel: Int -> pixel ushr 24 > 127 }
            val firstInked = pixels.indexOfFirst(inked)
            val lastInked = pixels.indexOfLast(inked)
            assertTrue("scale=$scale rendered Telugu ink pixels", firstInked >= 0 && lastInked >= firstInked)
            val textOriginY = labelNode.positionInRoot.y - around
            val inkTop = textOriginY + firstInked / image.width
            val inkBottom = textOriginY + lastInked / image.width + 1
            assertTrue(
                "scale=$scale Telugu glyph ink [$inkTop..$inkBottom] escapes button [${buttonBounds.top}..${buttonBounds.bottom}]",
                inkTop >= buttonBounds.top && inkBottom <= buttonBounds.bottom,
            )

            val beforeClicks = requestPermissionClicks
            composeRule.onNodeWithText(expectedLabel).performClick()
            composeRule.runOnIdle { assertEquals(beforeClicks + 1, requestPermissionClicks) }
        }
    }

    private fun findTextNode(root: SemanticsNode, expectedText: String): SemanticsNode? {
        val texts = root.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        if (expectedText in texts && SemanticsActions.GetTextLayoutResult in root.config) {
            return root
        }
        for (child in root.children) {
            findTextNode(child, expectedText)?.let { return it }
        }
        return null
    }

    private companion object {
        val CONNECTED = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
    }
}
