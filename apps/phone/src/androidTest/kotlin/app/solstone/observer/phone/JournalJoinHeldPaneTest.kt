// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.observer.formfactor.phone.PhoneTheme
import app.solstone.observer.formfactor.phone.ThemeVariant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JournalJoinHeldPaneTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun needsUpdateStateSetsPrimarySecondaryQuietRolesTouchTargetsAndCallbacks() {
        var tryAgainClicks = 0
        var openJournalClicks = 0
        var discardClicks = 0

        composeRule.setContent {
            PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                JournalJoinHeldPane(
                    reason = JoinHeldReason.NeedsUpdate,
                    rechecking = false,
                    statusLine = null,
                    onTryAgain = { tryAgainClicks++ },
                    onOpenJournal = { openJournalClicks++ },
                    onDiscardInvite = { discardClicks++ },
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("journalJoinHeldPane").assertIsDisplayed()
        composeRule.onNodeWithTag("journalJoinHeldCard").assertIsDisplayed()
        val titleNode = composeRule.onNodeWithTag("journalJoinHeldTitle").fetchSemanticsNode()
        assertTrue(titleNode.config.contains(SemanticsProperties.Heading))
        composeRule.onNodeWithTag("journalJoinHeldBody").assertIsDisplayed()
        composeRule.onNodeWithTag("journalJoinHeldStatus").assertDoesNotExist()

        assertEquals(
            JoinHeldButtonRole.Primary,
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
        )
        assertEquals(
            JoinHeldButtonRole.Secondary,
            composeRule.onNodeWithTag("journalJoinHeldOpenJournal").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
        )
        assertEquals(
            JoinHeldButtonRole.Quiet,
            composeRule.onNodeWithTag("journalJoinHeldDiscard").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
        )

        composeRule.onNodeWithTag("journalJoinHeldTryAgain")
            .assertIsEnabled()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithTag("journalJoinHeldOpenJournal")
            .assertIsEnabled()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeRule.onNodeWithTag("journalJoinHeldDiscard")
            .assertIsEnabled()
            .assertHeightIsAtLeast(48.dp)
            .performClick()

        assertEquals(1, tryAgainClicks)
        assertEquals(1, openJournalClicks)
        assertEquals(1, discardClicks)
    }

    @Test
    fun notReadyStatePromotesOpenJournalToPrimaryAndTryAgainToSecondary() {
        var tryAgainClicks = 0
        var openJournalClicks = 0
        var discardClicks = 0

        composeRule.setContent {
            PhoneTheme(ThemeVariant.DARK_STANDARD) {
                JournalJoinHeldPane(
                    reason = JoinHeldReason.NotReady,
                    rechecking = false,
                    statusLine = null,
                    onTryAgain = { tryAgainClicks++ },
                    onOpenJournal = { openJournalClicks++ },
                    onDiscardInvite = { discardClicks++ },
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals(
            JoinHeldButtonRole.Primary,
            composeRule.onNodeWithTag("journalJoinHeldOpenJournal").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
        )
        assertEquals(
            JoinHeldButtonRole.Secondary,
            composeRule.onNodeWithTag("journalJoinHeldTryAgain").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
        )
        assertEquals(
            JoinHeldButtonRole.Quiet,
            composeRule.onNodeWithTag("journalJoinHeldDiscard").fetchSemanticsNode().config.getOrNull(JoinHeldButtonRoleKey),
        )

        composeRule.onNodeWithTag("journalJoinHeldOpenJournal").performClick()
        composeRule.onNodeWithTag("journalJoinHeldTryAgain").performClick()
        composeRule.onNodeWithTag("journalJoinHeldDiscard").performClick()

        assertEquals(1, openJournalClicks)
        assertEquals(1, tryAgainClicks)
        assertEquals(1, discardClicks)
    }

    @Test
    fun recheckingDisablesTryAgainAndEveryStatusLineIsPoliteLiveRegion() {
        var rechecking by mutableStateOf(true)
        var statusLine by mutableStateOf<JoinHeldStatusLine?>(JoinHeldStatusLine.Checking)

        composeRule.setContent {
            PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                JournalJoinHeldPane(
                    reason = JoinHeldReason.NeedsUpdate,
                    rechecking = rechecking,
                    statusLine = statusLine,
                    onTryAgain = {},
                    onOpenJournal = {},
                    onDiscardInvite = {},
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("journalJoinHeldTryAgain").assertIsNotEnabled()
        val checkingNode = composeRule.onNodeWithTag("journalJoinHeldStatus").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, checkingNode.config.getOrNull(SemanticsProperties.LiveRegion))

        rechecking = false
        JoinHeldStatusLine.entries.forEach { line ->
            statusLine = line
            composeRule.waitForIdle()
            val node = composeRule.onNodeWithTag("journalJoinHeldStatus").fetchSemanticsNode()
            assertEquals(LiveRegionMode.Polite, node.config.getOrNull(SemanticsProperties.LiveRegion))
            composeRule.onNodeWithTag("journalJoinHeldStatus").assertIsDisplayed()
        }
        composeRule.onNodeWithTag("journalJoinHeldTryAgain").assertIsEnabled()
    }

    @Test
    fun doubleFontScaleScrollsAllActionsIntoView() {
        composeRule.setContent {
            val base = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale = 2f)) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    Box(Modifier.size(320.dp, 360.dp)) {
                        JournalJoinHeldPane(
                            reason = JoinHeldReason.NeedsUpdate,
                            rechecking = false,
                            statusLine = JoinHeldStatusLine.Unreachable,
                            onTryAgain = {},
                            onOpenJournal = {},
                            onDiscardInvite = {},
                        )
                    }
                }
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("journalJoinHeldTryAgain").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("journalJoinHeldOpenJournal").performScrollTo().assertIsDisplayed()
        composeRule.onNodeWithTag("journalJoinHeldDiscard").performScrollTo().assertIsDisplayed()
    }
}
