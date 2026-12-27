// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.solstone.core.i18n.phoneText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class GlowDiscardTest {
    @get:Rule val ui = createComposeRule()

    @Test fun discardResultOutlivesListRefreshUntilAnotherConfirmationSucceeds() {
        val refused = mutableStateOf(setOf("first", "second"))
        var complete: ((String?) -> Unit)? = null
        var confirmed = emptySet<String>()
        ui.setContent {
            Column {
                GlowConflicts(refused.value) { asked, done ->
                    confirmed = asked
                    complete = done
                }
            }
        }
        val delete = glowDeleteActionText()
        val error = glowText("remove.failed")
        val confirm = hasText(delete) and hasAnyAncestor(isDialog())
        ui.onNodeWithText(delete).performClick()
        ui.runOnIdle { refused.value += "later" }
        ui.onNode(confirm).performClick()
        ui.runOnIdle {
            assertEquals(setOf("first", "second"), confirmed)
            refused.value = emptySet()
        }
        ui.runOnIdle { checkNotNull(complete)("disk full") }
        ui.onNodeWithText(error).assertIsDisplayed()
        ui.onNodeWithText("disk full").assertDoesNotExist()
        ui.onNodeWithText(phoneText("android.migration.technical.details")).performClick()
        ui.onNodeWithText("disk full").assertIsDisplayed()
        ui.runOnIdle { refused.value = setOf("second", "later") }
        ui.onNodeWithText(error).assertIsDisplayed()
        ui.onNodeWithText(delete).performClick()
        ui.onNode(confirm).performClick()
        ui.runOnIdle {
            assertEquals(setOf("second", "later"), confirmed)
            checkNotNull(complete)(null)
        }
        ui.onNodeWithText(error).assertDoesNotExist()
        ui.onNodeWithText("disk full").assertDoesNotExist()
    }
}
