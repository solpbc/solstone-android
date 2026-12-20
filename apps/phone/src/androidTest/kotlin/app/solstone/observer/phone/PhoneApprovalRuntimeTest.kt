// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.observer.formfactor.phone.PhonePairingSession
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.phone.PhoneApproval.Action
import app.solstone.platform.identity.file.KeyedSetup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class PhoneApprovalRuntimeTest {
    @get:Rule val compose = createComposeRule()

    private val status = PhoneStatusModel(
        paired = false, online = false, pendingCount = 0, hasContentPending = false,
        awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false,
    )

    @Test fun missingImportReadIsUnknownUnlessSomethingIsKnownToBeWaiting() {
        val partial = status.copy(pendingCountKnown = false)
        assertEquals(null, partial.waitingCount)
        assertEquals(null, partial.waitingForApproval())
        assertEquals(true, partial.copy(pendingCount = 1).waitingForApproval())
        assertEquals(false, status.waitingForApproval())
    }

    @Test fun lockedRemovalRequiresAChallengeForTheStillCurrentAnswer() {
        var valid = true
        var removals = 0
        var accept: (() -> Unit)? = null
        fun ask() = confirmPhoneRemoval(true, { valid }, { _, success -> accept = success }) { removals++ }
        ask()
        accept = null // cancelled
        assertEquals(0, removals)
        ask()
        valid = false
        checkNotNull(accept).invoke()
        assertEquals(0, removals)
        valid = true
        ask()
        checkNotNull(accept).invoke()
        assertEquals(1, removals)
    }

    @Test fun aCompletedBusyAttemptOffersRetry() {
        val panel = PhoneApproval.Panel(approvalResult(KeyedSetup.Busy))
        val answers = mutableListOf<Action>()
        compose.setContent { PhoneApprovalSheet(panel, null, {}, { answers.add(it) }) }
        compose.onNodeWithTag("approval-retry").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Retry), answers) }
    }

    @Test fun onlyTheStillHeldMarkBlocksTheNextLinkAfterMismatch() {
        val held = PhonePairingSession.Held("fixture", 1, false)
        assertTrue(held.blocksIncomingLink())
        assertTrue(!held.copy(disconnected = true).blocksIncomingLink())
    }

    @Test fun compareKeepsSpokenOrderAndExposesThePicturesAndAnglesSeparately() {
        val mark = JournalMark(
            JournalMarkIcon("circle", "<circle cx=\"12\" cy=\"12\" r=\"5\"/>", "blue", "#1111ff", 45),
            JournalMarkIcon("box", "<rect x=\"2\" y=\"2\" width=\"20\" height=\"20\"/>", "red", "#ff0000", 0),
            listOf("one", "two"),
        )
        val answers = mutableListOf<Action>()
        compose.setContent { Column { ApprovalQuestion(mark) { answers.add(it) } } }
        compose.onNodeWithTag("journalMarkCard").assertContentDescriptionEquals("blue, red, one, two")
        val details = compose.onNodeWithTag("approval-details")
        for (field in listOf("circle", "45°", "box", "0°", "one", "two")) {
            details.assertTextContains(field, substring = true)
        }
        assertTrue(answers.isEmpty())
        compose.onNodeWithTag("approval-no").performClick()
        compose.onNodeWithTag("approval-yes").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.No, Action.Yes), answers) }
    }

    @Test fun abandonmentRequiresASecondChoiceAndKnownQueueState() {
        val answers = mutableListOf<Action>()
        val warning = mutableStateOf(false)
        val waiting = mutableStateOf(status.copy(recoveryCompleted = false).waitingForApproval())
        compose.setContent {
            Column { PendingApproval(warning.value, waiting.value, { warning.value = it }) { answers.add(it) } }
        }
        compose.onNodeWithTag("approval-retry").performClick()
        compose.onNodeWithTag("approval-restart").performClick()
        compose.onNodeWithTag("approval-restart").assertIsNotEnabled()
        compose.runOnIdle { waiting.value = status.copy(audioAwaitingCustody = true).waitingForApproval() }
        compose.onNodeWithTag("approval-queue").assertExists()
        compose.onNodeWithTag("approval-keep").performClick()
        compose.runOnIdle {
            assertEquals(listOf(Action.Retry), answers)
            waiting.value = status.waitingForApproval()
        }
        compose.onNodeWithTag("approval-restart").performClick()
        compose.onNodeWithTag("approval-queue").assertDoesNotExist()
        compose.onNodeWithTag("approval-restart").performClick()
        compose.runOnIdle { assertEquals(listOf(Action.Retry, Action.Abandon), answers) }
    }

    @Test fun removalShowsQueueOnlyWhenContentWaitsAndDismissDoesNotPair() {
        val waiting = mutableStateOf(status.waitingForApproval())
        val panel = PhoneApproval.Panel(KeyedSetup.Revoked)
        var dismissed = false
        compose.setContent {
            PhoneApprovalSheet(panel, waiting.value, { dismissed = true }) { error("unexpected action") }
        }
        compose.onNodeWithTag("approval-ended").assertExists()
        compose.onNodeWithTag("approval-queue").assertDoesNotExist()
        compose.runOnIdle { waiting.value = status.copy(audioAwaitingCustody = true).waitingForApproval() }
        compose.onNodeWithTag("approval-queue").assertExists()
        compose.onNodeWithTag("approval-close").performClick()
        compose.runOnIdle { assertTrue(dismissed) }
    }
}
