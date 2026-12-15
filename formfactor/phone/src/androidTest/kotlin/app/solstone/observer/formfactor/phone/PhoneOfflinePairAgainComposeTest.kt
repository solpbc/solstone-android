// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneOfflinePairAgainComposeTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun saveShot(tag: String, fileName: String) {
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?.let(::File)
            ?: return
        dir.mkdirs()
        composeRule.waitForIdle()
        val image = composeRule.onNodeWithTag(tag, useUnmergedTree = true).captureToImage()
        FileOutputStream(File(dir, fileName)).use { out ->
            image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, out)
        }
    }

    private fun offlineModel(
        pendingCount: Int = 0,
        networkPresent: Boolean = true,
        journalAnswered: Boolean = false,
        connecting: Boolean = false,
        awaitingMarkConfirmation: Boolean = false,
    ): PhoneStatusModel = PhoneStatusModel(
        paired = true,
        online = false,
        pendingCount = pendingCount,
        hasContentPending = pendingCount > 0,
        awaitingMarkConfirmation = awaitingMarkConfirmation,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
        connecting = connecting,
        networkPresent = networkPresent,
        journalAnswered = journalAnswered,
    )

    @Test
    fun offlineWithNetworkOffersPairAgainForEmptyAndPendingAndGatesOtherStates() {
        var pairAgainClicks = 0
        var model by mutableStateOf(offlineModel(pendingCount = 0, networkPresent = true))
        var variant by mutableStateOf(ThemeVariant.LIGHT_STANDARD)

        composeRule.setContent {
            PhoneTheme(variant) {
                Column(
                    Modifier
                        .testTag("offlineStatusShot")
                        .width(360.dp)
                        .heightIn(max = 640.dp)
                        .verticalScroll(rememberScrollState())
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
                ) {
                    PhoneStatusPill(model = model, onClick = {})
                    PhonePairedStatusContent(
                        model = model,
                        waiting = emptyList(),
                        onOpenSource = {},
                        onConfirmMark = {},
                        onPairAgain = { pairAgainClicks++ },
                    )
                }
            }
        }

        // Offline with network, 0 pending: plain-words lead, explanation, Pair again; no bare 0.
        composeRule.onNodeWithText(STATUS_CANT_REACH_JOURNAL).assertIsDisplayed()
        composeRule.onNodeWithText(OFFLINE_PAIR_AGAIN_DETAIL).assertIsDisplayed()
        composeRule.onNodeWithText("0").assertDoesNotExist()
        composeRule.onNodeWithTag("statusPairAgain").assertIsDisplayed().performClick()
        assertEquals(1, pairAgainClicks)
        saveShot("offlineStatusShot", "offline_pair_again_zero_light.png")

        // Same state in dark theme.
        variant = ThemeVariant.DARK_STANDARD
        composeRule.waitForIdle()
        saveShot("offlineStatusShot", "offline_pair_again_zero_dark.png")

        // Offline with network, 2 waiting: keeps count + on-this-device, explains, offers Pair again.
        variant = ThemeVariant.LIGHT_STANDARD
        model = offlineModel(pendingCount = 2, networkPresent = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("2").assertIsDisplayed()
        composeRule.onNodeWithText(STATUS_ON_THIS_DEVICE).assertIsDisplayed()
        composeRule.onNodeWithText(STATUS_CANT_REACH_JOURNAL).assertIsDisplayed()
        composeRule.onNodeWithText(OFFLINE_PAIR_AGAIN_DETAIL).assertIsDisplayed()
        composeRule.onNodeWithTag("statusPairAgain").assertIsDisplayed().performClick()
        assertEquals(2, pairAgainClicks)
        saveShot("offlineStatusShot", "offline_pair_again_pending_light.png")

        // Airplane mode / no network: no Pair again, no address-drift detail; still no bare 0.
        model = offlineModel(pendingCount = 0, networkPresent = false)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(STATUS_CANT_REACH_JOURNAL).assertIsDisplayed()
        composeRule.onNodeWithText("0").assertDoesNotExist()
        composeRule.onNodeWithText(OFFLINE_PAIR_AGAIN_DETAIL).assertDoesNotExist()
        assertEquals(0, composeRule.onAllNodesWithTag("statusPairAgain").fetchSemanticsNodes().size)

        // Paired journal itself answered (e.g. TLS alert): not silent address drift.
        model = offlineModel(pendingCount = 0, networkPresent = true, journalAnswered = true)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(OFFLINE_PAIR_AGAIN_DETAIL).assertDoesNotExist()
        assertEquals(0, composeRule.onAllNodesWithTag("statusPairAgain").fetchSemanticsNodes().size)

        // Connecting grace window: does not flash Pair again.
        model = offlineModel(pendingCount = 0, networkPresent = true, connecting = true)
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithTag("statusPairAgain").fetchSemanticsNodes().size)

        // Awaiting mark confirmation: keeps mark flow rather than offering Pair again.
        model = offlineModel(pendingCount = 0, networkPresent = true, awaitingMarkConfirmation = true)
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithTag("statusPairAgain").fetchSemanticsNodes().size)
    }

    @Test
    fun offlinePairAgainStaysReachableAtDoubleFontScale() {
        var pairAgainClicks = 0
        val model = offlineModel(pendingCount = 2, networkPresent = true)

        composeRule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.FontScale(2.0f)) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    Column(
                        Modifier
                            .testTag("offlineStatusLargeTextShot")
                            .width(360.dp)
                            .heightIn(max = 640.dp)
                            .verticalScroll(rememberScrollState())
                            .background(MaterialTheme.colorScheme.background)
                            .padding(16.dp),
                    ) {
                        PhonePairedStatusContent(
                            model = model,
                            waiting = emptyList(),
                            onOpenSource = {},
                            onConfirmMark = {},
                            onPairAgain = { pairAgainClicks++ },
                        )
                    }
                }
            }
        }

        composeRule.onNodeWithTag("statusPairAgain").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, pairAgainClicks)
        saveShot("offlineStatusLargeTextShot", "offline_pair_again_200pct_light.png")
    }
}
