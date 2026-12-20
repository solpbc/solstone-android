// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
    fun cancelThenChooseAnotherActionAndRecoverFromMissingHandler() {
        val action = mutableStateOf<JournalInstallAction?>(JournalInstallAction.Open)
        val launched = mutableListOf<Intent>()
        var reject = false
        compose.setContent {
            PhoneTheme {
                action.value?.let {
                    JournalInstallPicker(it, dismiss = { action.value = null }) { intent ->
                        if (reject) throw ActivityNotFoundException()
                        launched += intent
                    }
                }
            }
        }
        compose.onNodeWithText(phoneText("android.phone.cancel")).performClick()
        compose.runOnIdle {
            assertEquals(null, action.value)
            assertEquals(0, launched.size)
            action.value = JournalInstallAction.Share
        }
        compose.onNodeWithTag("journalComputer.windows").performClick()
        compose.runOnIdle {
            val chooser = launched.single()
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            val send = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals("https://solstone.app/install#windows", send.getStringExtra(Intent.EXTRA_TEXT))
            reject = true
            action.value = JournalInstallAction.Open
        }
        compose.onNodeWithTag("journalComputer.linux").performClick()
        compose.onNodeWithText("https://solstone.app/install#linux").assertExists()
        compose.runOnIdle { reject = false }
        compose.onNodeWithTag("journalComputer.macos").performClick()
        compose.runOnIdle {
            assertEquals(2, launched.size)
            assertEquals(Intent.ACTION_VIEW, launched.last().action)
            assertEquals("https://solstone.app/install#macos", launched.last().dataString)
            assertEquals(null, action.value)
        }
    }
}
