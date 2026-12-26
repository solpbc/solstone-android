// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import java.io.File
import java.io.FileOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneSyncStatusUnificationComposeTest {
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

    @Test
    fun waitingPillDoesNotPulseWhileSyncingPillAndPaneDo() {
        val waitingModel = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 2,
            hasContentPending = true,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            activelyTransferring = false,
        )
        composeRule.setContent {
            PhoneTheme {
                Column(
                    Modifier
                        .testTag("syncUnifyShot")
                        .width(360.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
                ) {
                    PhoneStatusPill(model = waitingModel, onClick = {})
                    PhonePairedStatusContent(
                        model = waitingModel,
                        waiting = listOf(
                            SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                        ),
                        onOpenSource = {},
                        onConfirmMark = {},
                        onDismiss = {},
                    )
                }
            }
        }
        composeRule.onNodeWithTag("statusDot", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("statusPulse", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("statusPaneSyncPulse", useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithTag("waitingRow-audio").assertIsDisplayed()
        saveShot("syncUnifyShot", "sync_unify_waiting_pill_and_pane.png")
    }

    @Test
    fun glowWaitingRowDismissesStatusPopupAndOpensGlowSettingsWithoutOpeningSource() {
        var dismissed = 0
        var glowSettingsOpened = 0
        val openedSources = mutableListOf<String>()
        val model = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 1,
            hasContentPending = true,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            activelyTransferring = true,
        )
        composeRule.setContent {
            PhoneTheme {
                CompositionLocalProvider(
                    LocalPhoneGlow provides PhoneGlowBinding(
                        settings = { glowSettingsOpened += 1 },
                        open = null,
                        notice = null,
                    ),
                ) {
                    Column(
                        Modifier
                            .testTag("syncUnifyShot")
                            .width(360.dp)
                            .background(MaterialTheme.colorScheme.background)
                            .padding(16.dp),
                    ) {
                        PhoneStatusPill(model = model, onClick = {})
                        PhonePairedStatusContent(
                            model = model,
                            waiting = listOf(
                                SourceStatus("glow", SourceWish.Off, SourceState.OFF, ReasonCode.NONE),
                            ),
                            onOpenSource = { openedSources += it },
                            onConfirmMark = {},
                            onDismiss = { dismissed += 1 },
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag("statusPaneSyncPulse", useUnmergedTree = true).assertIsDisplayed()
        saveShot("syncUnifyShot", "sync_unify_syncing_pill_and_pane_glow.png")
        composeRule.onNodeWithTag("waitingRow-glow").performClick()
        assertEquals(1, dismissed)
        assertEquals(1, glowSettingsOpened)
        assertTrue(openedSources.isEmpty())
    }

    @Test
    fun technicalDetailsShowsHeldSegmentsWithConfirmationGatedRemovalReadOnlyUnprovenAndInlineError() {
        val removedIds = mutableListOf<String>()
        composeRule.setContent {
            PhoneTheme {
                Column(
                    Modifier
                        .testTag("syncUnifyShot")
                        .width(360.dp)
                        .background(MaterialTheme.colorScheme.background)
                        .padding(16.dp),
                ) {
                    PhoneTechnicalDetailsPane(
                        facts = PhoneJournalFacts(),
                        onCheckConnection = {},
                        onOpenEventLog = {},
                        heldSegments = listOf(
                            HeldFailedSegmentUi(
                                segmentId = "seg-removable",
                                primarySourceId = "audio",
                                capturedEpochMs = 1_765_630_000_000L,
                                reasonCode = "hard failure",
                                attemptCount = 2,
                                removable = true,
                            ),
                            HeldFailedSegmentUi(
                                segmentId = "seg-unproven",
                                primarySourceId = "screen",
                                capturedEpochMs = 1_765_630_300_000L,
                                reasonCode = "local copy unproven: symlink",
                                attemptCount = 1,
                                removable = false,
                            ),
                        ),
                        onRemoveHeldSegment = { id, onDone ->
                            removedIds += id
                            onDone(false)
                        },
                    )
                }
            }
        }
        composeRule.onNodeWithTag("technicalHeldSegmentsCard").assertIsDisplayed()
        composeRule.onNodeWithTag("technicalHeldRow-seg-removable").assertIsDisplayed()
        composeRule.onNodeWithTag("technicalHeldRow-seg-unproven").assertIsDisplayed()
        composeRule.onNodeWithTag("technicalHeldUnproven-seg-unproven").assertIsDisplayed()
        composeRule.onNodeWithTag("technicalHeldRemove-seg-unproven").assertDoesNotExist()
        saveShot("syncUnifyShot", "sync_unify_technical_held.png")

        // Tapping delete opens confirmation with dedicated deletion copy; callback is not fired until confirmed.
        composeRule.onNodeWithTag("technicalHeldRemove-seg-removable")
            .assertTextEquals(phoneText(HELD_DELETE_ACTION_KEY))
            .performClick()
        assertTrue(removedIds.isEmpty())
        composeRule.onNodeWithText(phoneText(HELD_DELETE_TITLE_KEY)).assertIsDisplayed()
        composeRule.onNodeWithText(phoneText(HELD_DELETE_BODY_KEY)).assertIsDisplayed()
        composeRule.onNodeWithTag("technicalHeldConfirmRemove")
            .assertTextEquals(phoneText(HELD_DELETE_ACTION_KEY))
            .performClick()
        assertEquals(listOf("seg-removable"), removedIds)
        composeRule.onNodeWithTag("technicalHeldRemoveError")
            .assertIsDisplayed()
            .assertTextEquals(phoneText(HELD_DELETE_FAILED_KEY))
    }
}
