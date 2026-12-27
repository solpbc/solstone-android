// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets as LayoutInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.tappableElement
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.WindowInsets
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.core.graphics.Insets
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.identity.JournalMarkPresentation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RestingJournalInsetTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun onlyOlderPagesNeedNativeGestureClearanceBesideHome() {
        data class Case(val version: String?, val nav: Int, val buttons: Int, val ime: Int, val bottom: Int)
        val cases = listOf(
            Case("143", 72, 0, 0, 72),
            Case("143", 72, 0, 600, 600),
            Case("143", 72, 0, 0, 72),
            Case("143", 144, 144, 0, 144),
            Case("144", 72, 0, 0, 0),
            Case("144", 72, 0, 600, 600),
            Case("144", 72, 0, 0, 0),
            Case("144", 144, 144, 0, 144),
            Case(null, 72, 0, 0, 72),
        )
        var current by mutableStateOf(cases.first())
        compose.setContent {
            val c = current
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, c.nav))
                .setInsets(WindowInsetsCompat.Type.tappableElement(), Insets.of(0, 0, 0, c.buttons))
                .setInsets(WindowInsetsCompat.Type.ime(), Insets.of(0, 0, 0, c.ime))
                .setVisible(WindowInsetsCompat.Type.ime(), c.ime > 0)
                .build()
            key(c) {
                DeviceConfigurationOverride(DeviceConfigurationOverride.WindowInsets(insets)) {
                    Box(Modifier.fillMaxSize().testTag("window")) {
                        // PhoneRightSide consumes these before the journal gets the remaining space.
                        Box(Modifier.windowInsetsPadding(LayoutInsets.tappableElement.union(LayoutInsets.ime))) {
                            RestingJournal(JournalMarkPresentation.Generic, journalWebInsetPolicy(c.version)) {
                                Box(Modifier.fillMaxSize().testTag("page"))
                            }
                        }
                    }
                }
            }
        }
        for (c in cases) {
            compose.runOnIdle { current = c }
            val window = compose.onNodeWithTag("window").fetchSemanticsNode().boundsInRoot
            val page = compose.onNodeWithTag("page").fetchSemanticsNode().boundsInRoot
            assertEquals(c.toString(), window.top, page.top, 0f)
            assertEquals(c.toString(), window.bottom - c.bottom, page.bottom, 0f)
        }
    }
}
