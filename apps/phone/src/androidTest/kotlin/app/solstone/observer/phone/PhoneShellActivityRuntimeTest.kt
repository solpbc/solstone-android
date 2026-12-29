// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.PendingIntent
import android.content.Intent
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.encodePhoneRoute
import android.Manifest
import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneShellActivityRuntimeTest {
    @get:Rule
    val composeRule = createEmptyComposeRule()

    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
    }

    @Test
    fun launchesResumedAndRendersActiveHomeSourceTiles() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(sourceTileMatcher()).fetchSemanticsNodes().isNotEmpty()
            }
            // Interactive audio and permission-backfilled active location appear on Home;
            // unconfigured steady background feeders stay tucked inside add more until enabled.
            composeRule.onNodeWithTag("sourceTile-audio").assertIsDisplayed()
            composeRule.onNodeWithTag("sourceTile-location").assertIsDisplayed()
            composeRule.onNodeWithTag("sourceTile-calendar").assertDoesNotExist()
            composeRule.onNodeWithTag("sourceTile-obsidian").assertDoesNotExist()
            composeRule.onNodeWithTag("sourceTile-screenshots").assertDoesNotExist()
            composeRule.onNodeWithTag("sourceTile-folders").assertDoesNotExist()
            composeRule.onNodeWithTag("sourceTile-watch").assertDoesNotExist()
            assertEquals(2, composeRule.onAllNodes(sourceTileMatcher()).fetchSemanticsNodes().size)
        }
    }

    @Test
    fun sourceAttentionIntentReusesShellAndReopensDetailAfterBack() {
        val scenario = ActivityScenario.launch(PhoneShellActivity::class.java)
        var original: PhoneShellActivity? = null
        scenario.onActivity { original = it }
        val intent = Intent(context, PhoneShellActivity::class.java).apply {
            putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(PhoneRoute.SourceDetail("audio")))
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(context, 99120, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        try {
            repeat(2) {
                pending.send()
                // Delivering the intent pauses the shell, and a paused shell has no compose
                // root for the rule to read, so no root yet means the detail is not open yet.
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodes(androidx.compose.ui.test.hasTestTag("sourceDetailVerdict"))
                        .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
                }
                composeRule.onNodeWithTag("sourceDetailVerdict").assertIsDisplayed()
                composeRule.onNode(SemanticsMatcher("audio heading") { node ->
                    node.config.contains(SemanticsProperties.Heading) &&
                        node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == "audio" } == true
                }).assertIsDisplayed()
                scenario.onActivity { assertTrue(original === it) }
                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                composeRule.waitUntil(10_000) {
                    composeRule.onAllNodes(androidx.compose.ui.test.hasTestTag("sourceDetailVerdict"))
                        .fetchSemanticsNodes().isEmpty()
                }
            }
            scenario.onActivity {
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(it, Intent(context, PhoneShellActivity::class.java).apply {
                    putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(PhoneRoute.SourceDetail("audio")))
                    flags = Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
                })
            }
            composeRule.waitForIdle()
            composeRule.onNodeWithTag("sourceDetailVerdict").assertDoesNotExist()
        } finally {
            pending.cancel()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { original?.finish() }
            waitUntil("warm source shell destroyed") { original?.isDestroyed == true }
        }
    }

    @Test
    fun scopedPollingPausesOffHomeAndResumesOnConsumingRoutes() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))
        val scenario = ActivityScenario.launch(PhoneShellActivity::class.java)
        var launched: PhoneShellActivity? = null
        try {
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            scenario.onActivity { launched = it }
            val activity = requireNotNull(launched)

            composeRule.waitUntil(10_000) {
                composeRule.onAllNodes(sourceTileMatcher()).fetchSemanticsNodes().isNotEmpty() &&
                    activity.lastScreenVisibilityForTest.homeVisible &&
                    activity.importPollTicksForTest.get() >= 1 &&
                    activity.intakePollTicksForTest.get() >= 1 &&
                    activity.watchPollTicksForTest.get() >= 1
            }

            // Navigate to a non-consuming route (ThisDevice) and confirm all 3 loops stop ticking.
            scenario.onActivity {
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(
                    it,
                    Intent(context, PhoneShellActivity::class.java).putExtra(
                        EXTRA_PHONE_ROUTE,
                        encodePhoneRoute(PhoneRoute.ThisDevice),
                    ),
                )
            }
            composeRule.waitUntil(10_000) {
                activity.lastScreenVisibilityForTest.activeDetailRoute == PhoneRoute.ThisDevice &&
                    !activity.lastScreenVisibilityForTest.homeVisible
            }
            composeRule.waitForIdle()
            val importsAtPause = activity.importPollTicksForTest.get()
            val intakeAtPause = activity.intakePollTicksForTest.get()
            val watchAtPause = activity.watchPollTicksForTest.get()
            Thread.sleep(2_400L)
            composeRule.waitForIdle()
            assertEquals("imports must pause on ThisDevice", importsAtPause, activity.importPollTicksForTest.get())
            assertEquals("intake must pause on ThisDevice", intakeAtPause, activity.intakePollTicksForTest.get())
            assertEquals("watch must pause on ThisDevice", watchAtPause, activity.watchPollTicksForTest.get())

            // Navigate to AddMore: watch loop resumes immediately while imports and intake remain paused.
            scenario.onActivity {
                InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(
                    it,
                    Intent(context, PhoneShellActivity::class.java).putExtra(
                        EXTRA_PHONE_ROUTE,
                        encodePhoneRoute(PhoneRoute.AddMore),
                    ),
                )
            }
            composeRule.waitUntil(10_000) {
                activity.lastScreenVisibilityForTest.activeDetailRoute == PhoneRoute.AddMore &&
                    activity.watchPollTicksForTest.get() > watchAtPause
            }
            composeRule.waitForIdle()
            Thread.sleep(2_200L)
            composeRule.waitForIdle()
            assertEquals("imports must remain paused on AddMore", importsAtPause, activity.importPollTicksForTest.get())
            assertEquals("intake must remain paused on AddMore", intakeAtPause, activity.intakePollTicksForTest.get())

            // Tap Up to return to Home and verify imports and intake resume immediately.
            composeRule.onNodeWithTag("phoneUp").performClick()
            composeRule.waitUntil(10_000) {
                activity.lastScreenVisibilityForTest.homeVisible &&
                    activity.importPollTicksForTest.get() > importsAtPause &&
                    activity.intakePollTicksForTest.get() > intakeAtPause
            }
            assertFalse(activity.lastScreenVisibilityForTest.activeDetailRoute != null)
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { launched?.finish() }
            waitUntil("scoped polling shell destroyed") { launched?.isDestroyed == true }
        }
    }

    private fun sourceTileMatcher() = SemanticsMatcher("source tile") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("sourceTile-") == true
    }
}
