// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.phone.PhoneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JournalInstallPickerTest {
    @get:Rule val compose = createComposeRule()

    @Test
    @Suppress("DEPRECATION")
    fun twoStepPickerRevealsActionsPreservesDistinctErrorsAndClearsFailureOnSwitch() {
        val open = mutableStateOf(true)
        val launched = mutableListOf<Intent>()
        var reject = false
        compose.setContent {
            PhoneTheme {
                if (open.value) {
                    JournalInstallPicker(dismiss = { open.value = false }) { intent ->
                        if (reject) throw ActivityNotFoundException()
                        launched += intent
                    }
                }
            }
        }

        // Step 2 controls stay hidden until a computer is selected; cancel dismisses cleanly.
        compose.onNodeWithTag("journalInstallShare").assertDoesNotExist()
        compose.onNodeWithTag("journalInstallOpen").assertDoesNotExist()
        compose.onNodeWithText(phoneText("android.phone.cancel")).performClick()
        compose.runOnIdle {
            assertEquals(false, open.value)
            assertEquals(0, launched.size)
            open.value = true
        }

        // Selecting Windows reveals the URL + primary Share + secondary Open actions.
        compose.onNodeWithTag("journalComputer.windows").performClick()
        compose.onNodeWithText("https://solstone.app/install#windows").assertExists()
        compose.onNodeWithTag("journalInstallShare").performScrollTo().performClick()
        compose.runOnIdle {
            val chooser = launched.single()
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals("https://solstone.app/install#windows", send.getStringExtra(Intent.EXTRA_TEXT))
            assertEquals(false, open.value)
            reject = true
            open.value = true
        }

        // Distinct error copy for Share vs Open, cleared when switching OS cards.
        compose.onNodeWithTag("journalComputer.linux").performClick()
        compose.onNodeWithTag("journalInstallShare").performScrollTo().performClick()
        compose.onNodeWithText(phoneText("android.setup.computer.sharefailed")).assertIsDisplayed()
        compose.onNodeWithTag("journalInstallOpen").performScrollTo().performClick()
        compose.onNodeWithText(phoneText("android.setup.computer.openfailed")).assertIsDisplayed()

        // Switching to Mac clears prior error and lets Open succeed.
        compose.runOnIdle { reject = false }
        compose.onNodeWithTag("journalComputer.macos").performScrollTo().performClick()
        compose.onNodeWithTag("journalInstallError").assertDoesNotExist()
        compose.onNodeWithText("https://solstone.app/install#macos").assertExists()
        compose.onNodeWithTag("journalInstallOpen").performScrollTo().performClick()
        compose.runOnIdle {
            assertEquals(2, launched.size)
            assertEquals(Intent.ACTION_VIEW, launched.last().action)
            assertEquals("https://solstone.app/install#macos", launched.last().dataString)
            assertEquals(false, open.value)
        }
    }
}
