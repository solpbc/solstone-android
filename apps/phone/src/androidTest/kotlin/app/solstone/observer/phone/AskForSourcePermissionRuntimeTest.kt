// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.SourceWish
import app.solstone.platform.fgs.ObserverForegroundService
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** A source is turned on before its permission is there. A monitor says no in place of the system dialog. */
@RunWith(AndroidJUnit4::class)
class AskForSourcePermissionRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    /** Whether the owner's stop still stood, at each request for location. */
    private val stoppedWhenAsking = Collections.synchronizedList(mutableListOf<Boolean>())
    private val sayNo = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != "android.content.pm.action.REQUEST_PERMISSIONS") return null
            val names = intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES").orEmpty()
            if (Manifest.permission.ACCESS_COARSE_LOCATION in names) {
                stoppedWhenAsking.add(OwnerStoppedStore(context).ownerStopped())
            }
            return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        }
    }

    @Before
    fun setUp() {
        listOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA).forEach {
            assertFalse("another test in this run allowed $it", context.granted(it))
        }
        resetObserverRuntime()
        resetPersistence(context)
        SharedPreferencesDesiredObservingStore(context).commitDesiredOff()
        NotificationPromptStore(context).recordAsked()
        clearRequests()
        test.addMonitor(sayNo)
    }

    @After
    fun tearDown() {
        test.removeMonitor(sayNo)
        resetObserverRuntime()
        resetPersistence(context)
        clearRequests()
    }

    @Test
    fun aPauseOutlastsTurningOnASourceTheOwnerThenDenies() {
        FileSourceWishStore(context.filesDir.resolve("source-wishes")).saveAll(mapOf("audio" to SourceWish.On))
        assertTrue(OwnerStoppedStore(context).recordStopped())
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            scenario.onActivity { it.onSourceWish("location", SourceWish.On) }
            waitUntil("the request for location") { stoppedWhenAsking.isNotEmpty() }
            waitUntil("the answer") { CapturePermissionRequestStore(context).readAwaiting() == null }
            test.waitForIdleSync()

            assertEquals(listOf(true), stoppedWhenAsking.toList())
            assertTrue(OwnerStoppedStore(context).ownerStopped())
            assertFalse(container.controller.desiredOn)
            assertNull(ObserverForegroundService.heldCaptureForegroundTypes)
            assertFalse(container.sources.isWishExpressed("location"))
        }
    }

    @Test
    fun anAbandonedRequestStopsReadingAsSettingUpOnTheNextReturn() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.awaitBackgroundIdle())
            fun audio() = container.sources.snapshot().sources.single { it.sourceId == "audio" }.state
            container.sources.setWish("audio", SourceWish.On)
            CapturePermissionRequestStore(context).recordAwaiting("audio", PriorSourceWish.On)
            container.sources.setPermissionRequestInFlight("audio")
            assertEquals(SourceState.SETTING_UP, audio())

            scenario.moveToState(Lifecycle.State.STARTED)
            scenario.moveToState(Lifecycle.State.RESUMED)
            waitUntil("the request is over") { audio() != SourceState.SETTING_UP }
        }
    }

    private fun clearRequests() {
        context.getSharedPreferences("phone_capture_permission_requests", Context.MODE_PRIVATE).edit().clear().commit()
    }

    /** Android ends the app if the service leaves without entering the foreground, permission or not. */
    @Test
    fun aStartFromTheNotificationWithNothingAllowedIsRefusedAndStaysPaused() {
        FileSourceWishStore(context.filesDir.resolve("source-wishes")).saveAll(mapOf("audio" to SourceWish.On))
        assertTrue(OwnerStoppedStore(context).recordStopped())
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            // Opening the app has its own work, which settles the refusal flag. Let it finish first.
            assertTrue(container.awaitBackgroundIdle())
            test.waitForIdleSync()
            assertFalse(container.controller.lastStartRefused)

            context.startForegroundService(ObserverForegroundService.intakeStartIntent(context))
            waitUntil("the refusal") { container.controller.lastStartRefused }
            assertTrue(OwnerStoppedStore(context).ownerStopped())
            assertFalse(container.controller.desiredOn)
            assertNull(ObserverForegroundService.heldCaptureForegroundTypes)
        }
    }

    @Test
    fun aStartFromTheWidgetWithNothingAllowedIsRefusedAndTheReasonKept() {
        val outcomes = PhoneWidgetStartOutcomeStore(context)
        assertEquals(PhoneWidgetStartOutcome.None, outcomes.read())
        // Opening the app has its own work, which can stop the service. Paused, it leaves it alone; the rest finishes first.
        assertTrue(OwnerStoppedStore(context).recordStopped())
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.awaitBackgroundIdle())
            test.waitForIdleSync()
            context.startForegroundService(ObserverForegroundService.widgetStartIntent(context, PHONE_WIDGET_AUDIO_SOURCE_ID))
            waitUntil("the refusal") { outcomes.read() == PhoneWidgetStartOutcome.Refused(ReasonCode.PERMISSION_REVOKED) }
            assertNull(ObserverForegroundService.heldCaptureForegroundTypes)
        }
    }
}
