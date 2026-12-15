// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.phoneText
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class PhoneEventLogPaneTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val idleLoadState = LoadState.Loaded(
        SourcesReadModel(
            observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
            sources = emptyList(),
        ),
    )

    @Test
    fun phoneObserverScreenDoesNotInvokeEventLogLoaderWhenEventLogRouteNotOpen() {
        val loads = AtomicInteger(0)
        composeRule.setContent {
            PhoneTheme {
                PhoneObserverScreen(
                    loadState = idleLoadState,
                    status = null,
                    onToggle = { _, _ -> },
                    onStartObserving = {},
                    loadEventLog = {
                        loads.incrementAndGet()
                        "kind=test"
                    },
                    onConfirmMark = {},
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(0, loads.get())
    }

    @Test
    fun eventLogPaneLoadsAsynchronouslyWithoutFlashingEmptyCopyWhileSuspended() {
        val gate = CompletableDeferred<String>()
        val loads = AtomicInteger(0)
        composeRule.setContent {
            PhoneTheme {
                PhoneEventLogPane(
                    loadEventLog = {
                        loads.incrementAndGet()
                        gate.await()
                    },
                )
            }
        }
        composeRule.waitForIdle()
        assertEquals(1, loads.get())
        composeRule.onNodeWithText(EVENT_LOG_EMPTY).assertDoesNotExist()

        gate.complete("kind=check-connection result=reached")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("kind=check-connection result=reached").assertIsDisplayed()
    }

    @Test
    fun eventLogPaneRendersEmptyAndUnreadableFallbacks() {
        composeRule.setContent {
            PhoneTheme {
                PhoneEventLogPane(loadEventLog = { "" })
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(EVENT_LOG_EMPTY).assertIsDisplayed()
    }

    @Test
    fun eventLogPaneRendersUnreadableFallbackWhenLoaderThrows() {
        composeRule.setContent {
            PhoneTheme {
                PhoneEventLogPane(loadEventLog = { throw IllegalStateException("disk error") })
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText(phoneText("android.phone.event.log.couldn.t.be")).assertIsDisplayed()
    }
}
