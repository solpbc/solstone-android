// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.AsyncLoad
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceToggleResult
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesChangeListener
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.SourcesReader
import app.solstone.observer.harness.SourcesSubscription
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

private val LocalReentryTick = staticCompositionLocalOf { 0 }

@Composable
private fun StatusClockReader(onCompose: () -> Unit) {
    onCompose()
    Text("t=${LocalPhoneStatusNow.current.nowEpochMs()}")
}

@Composable
private fun UnrelatedStaticSibling(onCompose: () -> Unit) {
    onCompose()
    Text("static")
}

@RunWith(AndroidJUnit4::class)
class PhoneUiTickRecompositionTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private fun testStatusViewModel(): PhoneStatusViewModel {
        val snapshot = SourcesReadModel(
            observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
            sources = emptyList(),
        )
        val reader = object : SourcesReader {
            override fun snapshot(): SourcesReadModel = snapshot
            override fun setWish(sourceId: String, wish: SourceWish): SourceToggleResult = SourceToggleResult.Applied
            override fun subscribe(listener: SourcesChangeListener): SourcesSubscription = SourcesSubscription {}
        }
        return PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.NotPaired, 0, emptyList()) },
            sources = reader,
            asyncLoad = AsyncLoad(background = { it() }, main = { it() }),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            clock = { 1_762_000_020_000L },
        )
    }

    @Test
    fun rememberedStatusNowHolderRecomposesOnlyReadersAndNotSiblings() {
        val vm = testStatusViewModel()
        var readerRecompositions = 0
        var siblingRecompositions = 0

        composeRule.setContent {
            val holder = remember(vm) { PhoneStatusNow { vm.nowEpochMs } }
            CompositionLocalProvider(LocalPhoneStatusNow provides holder) {
                StatusClockReader { readerRecompositions++ }
                UnrelatedStaticSibling { siblingRecompositions++ }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, readerRecompositions)
        assertEquals(1, siblingRecompositions)

        composeRule.runOnUiThread { vm.onNow(1_762_000_080_000L) }
        composeRule.waitForIdle()
        assertEquals(2, readerRecompositions)
        assertEquals(1, siblingRecompositions)
    }

    @Test
    fun rootScopeNowEpochMsReadRecomposesUnrelatedSiblings() {
        val vm = testStatusViewModel()
        var readerRecompositions = 0
        var siblingRecompositions = 0

        composeRule.setContent {
            val capturedNow = vm.nowEpochMs
            CompositionLocalProvider(LocalPhoneStatusNow provides PhoneStatusNow { capturedNow }) {
                StatusClockReader { readerRecompositions++ }
                UnrelatedStaticSibling { siblingRecompositions++ }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, readerRecompositions)
        assertEquals(1, siblingRecompositions)

        composeRule.runOnUiThread { vm.onNow(1_762_000_080_000L) }
        composeRule.waitForIdle()
        assertEquals(2, readerRecompositions)
        assertEquals(2, siblingRecompositions)
    }

    @Test
    fun applySystemBarPolaritySkipsUnchangedVariantReentryAndUpdatesOnVariantSwitch() {
        var variant by mutableStateOf(ThemeVariant.LIGHT_STANDARD)
        var reentryTick by mutableIntStateOf(0)
        var themeScopeReentries = 0

        composeRule.setContent {
            CompositionLocalProvider(LocalReentryTick provides reentryTick) {
                PhoneTheme(variant) {
                    themeScopeReentries++
                    Text("tick=${LocalReentryTick.current}")
                }
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, themeScopeReentries)

        val expectedLightBg = SolstoneColorSchemes.scheme(ThemeVariant.LIGHT_STANDARD).background.toArgb()
        val expectedDarkBg = SolstoneColorSchemes.scheme(ThemeVariant.DARK_STANDARD).background.toArgb()
        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            assertEquals(expectedLightBg, (decor.background as ColorDrawable).color)
            val insets = WindowCompat.getInsetsController(composeRule.activity.window, decor)
            assertTrue(insets.isAppearanceLightStatusBars)
            // Plant sentinel background & inverted insets polarity to detect redundant writes.
            composeRule.activity.window.setBackgroundDrawable(ColorDrawable(Color.MAGENTA))
            insets.isAppearanceLightStatusBars = false
        }

        // Force re-entry past Kotlin strong skipping via enclosing staticCompositionLocalOf change.
        composeRule.runOnUiThread { reentryTick++ }
        composeRule.waitForIdle()
        assertEquals(2, themeScopeReentries)

        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            assertEquals(
                "Unchanged ThemeVariant must not rewrite window background on recomposition",
                Color.MAGENTA,
                (decor.background as ColorDrawable).color,
            )
            val insets = WindowCompat.getInsetsController(composeRule.activity.window, decor)
            assertFalse(
                "Unchanged ThemeVariant must not rewrite insets polarity on recomposition",
                insets.isAppearanceLightStatusBars,
            )
        }

        // Switching LIGHT_STANDARD -> DARK_STANDARD updates both background and insets polarity.
        composeRule.runOnUiThread { variant = ThemeVariant.DARK_STANDARD }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            assertEquals(expectedDarkBg, (decor.background as ColorDrawable).color)
            val insets = WindowCompat.getInsetsController(composeRule.activity.window, decor)
            assertFalse(insets.isAppearanceLightStatusBars)
        }

        // Switching DARK_STANDARD -> LIGHT_STANDARD restores light bars and light ground.
        composeRule.runOnUiThread { variant = ThemeVariant.LIGHT_STANDARD }
        composeRule.waitForIdle()
        composeRule.runOnUiThread {
            val decor = composeRule.activity.window.decorView
            assertEquals(expectedLightBg, (decor.background as ColorDrawable).color)
            val insets = WindowCompat.getInsetsController(composeRule.activity.window, decor)
            assertTrue(insets.isAppearanceLightStatusBars)
        }
    }
}
