// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.phone.PairingDashboard
import app.solstone.observer.formfactor.shared.AndroidPhoneText
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The drawing of where to pair ends with the network row and the whole pair button in view. */
@RunWith(AndroidJUnit4::class)
class PairingDrawingInEveryLanguageTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val savedReader = PhoneText.reader
    private val savedLocale = PhoneText.locale
    private val savedPattern = PhoneText.monthDayPattern

    private data class Shown(val language: String, val width: Int, val fontScale: Float)

    private var shown by mutableStateOf<Shown?>(null)

    @After
    fun restoreLanguage() {
        PhoneText.reader = savedReader
        PhoneText.locale = savedLocale
        PhoneText.monthDayPattern = savedPattern
    }

    @Test
    fun thePairButtonIsWholeAtTheEnd() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            shown?.let { now ->
                key(now) {
                    DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(now.fontScale)) {
                        Box(Modifier.width(now.width.dp)) { PairingDashboard() }
                    }
                }
            }
        }
        val wrong = mutableListOf<String>()
        var tallest = 0
        for (language in shippedLanguages(app)) {
            composeRule.runOnUiThread {
                AndroidPhoneText(
                    app.createConfigurationContext(
                        Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) },
                    ),
                ).install()
            }
            for (width in WIDTHS) for (fontScale in FONT_SCALES) {
                val now = Shown(language, width, fontScale)
                composeRule.runOnUiThread { shown = now }
                composeRule.waitForIdle()
                // Past the last step of the demonstration.
                composeRule.mainClock.advanceTimeBy(5_000)
                val root = composeRule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
                val frame = root.children.single().boundsInRoot
                val drawn = texts(root)
                for (id in LABELS) {
                    val words = phoneText(id)
                    val node = drawn[words]
                    if (node == null) {
                        wrong += "$now: no $words"
                        continue
                    }
                    val seen = node.boundsInRoot
                    if (seen.width < node.size.width - 1 || seen.height < node.size.height - 1) {
                        wrong += "$now: ${seen.width} by ${seen.height} of ${node.size} shows of $words"
                    }
                    if (id == PAIR) {
                        tallest = maxOf(tallest, node.size.height)
                        val under = with(composeRule.density) { (frame.bottom - node.positionInRoot.y - node.size.height).toDp() }
                        if (under < 12.dp) wrong += "$now: only $under under $words"
                    }
                }
            }
        }
        assertEquals(wrong.joinToString("\n"), 0, wrong.size)
        assertTrue("no button took two lines", tallest > with(composeRule.density) { 30.dp.toPx() })
    }

    private fun texts(node: SemanticsNode): Map<String, SemanticsNode> = buildMap {
        fun add(at: SemanticsNode) {
            at.config.getOrNull(SemanticsProperties.Text)?.forEach { put(it.text, at) }
            at.children.forEach(::add)
        }
        add(node)
    }

    private companion object {
        const val PAIR = "android.setup.local.demopair"
        val LABELS = listOf("android.setup.local.demonetwork", "android.setup.local.demodevices", PAIR)

        /** On the page and in the scanner's dialog on a common phone, then on the page of a narrow one. */
        val WIDTHS = listOf(280, 264, 240)

        /** Everyday text, and the largest that still shows the drawing. */
        val FONT_SCALES = listOf(1f, 1.15f)
    }
}
