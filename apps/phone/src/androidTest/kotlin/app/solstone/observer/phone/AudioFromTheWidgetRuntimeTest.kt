// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.PhoneWidgetStartOutcome
import app.solstone.observer.formfactor.phone.decodePhoneRoute
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.SharedPreferencesDesiredObservingStore
import app.solstone.observer.harness.SourceWish
import app.solstone.platform.fgs.ObserverForegroundService
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The widget's audio switch while the microphone isn't allowed. ⚠ Later classes allow the microphone for the rest of
 * the run, so this one has to sort before them.
 */
@RunWith(AndroidJUnit4::class)
class AudioFromTheWidgetRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val test get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        assertFalse("another test in this run allowed the microphone", context.granted(Manifest.permission.RECORD_AUDIO))
        test.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.ACCESS_COARSE_LOCATION)
        resetObserverRuntime()
        resetPersistence(context)
        SharedPreferencesDesiredObservingStore(context).commitDesiredOff()
        NotificationPromptStore(context).recordAsked()
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
        resetPersistence(context)
    }

    @Test
    fun withoutTheMicrophoneATapOpensAudiosPageAndTheStopStands() {
        FileSourceWishStore(context.filesDir.resolve("source-wishes"))
            .saveAll(mapOf(PHONE_WIDGET_AUDIO_SOURCE_ID to SourceWish.Off, "location" to SourceWish.On))
        assertTrue(OwnerStoppedStore(context).recordStopped())
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            // Opening the app has its own work. Let it finish, so what follows is the tap's doing.
            assertTrue(container.awaitBackgroundIdle())
            test.waitForIdleSync()
            fun source(id: String) = container.sources.snapshot().sources.single { it.sourceId == id }
            assertEquals(SourceState.PAUSED, source("location").state)
            lateinit var launchedWith: Intent
            scenario.onActivity { launchedWith = it.intent }

            val answered = tapWidgetSwitch(scenario, context, (context.applicationContext as PhoneApplication).widgetModel())

            assertTrue("intake stays stopped", OwnerStoppedStore(context).ownerStopped())
            assertNotNull(answered)
            waitUntil("the app asked for audio's page") {
                var page: PhoneRoute? = null
                scenario.onActivity { page = it.intent.getStringExtra(EXTRA_PHONE_ROUTE)?.let(::decodePhoneRoute) }
                page == PhoneRoute.SourceDetail(PHONE_WIDGET_AUDIO_SOURCE_ID)
            }
            // The scenario only follows an activity that still has the intent it was launched with.
            scenario.onActivity { it.intent = launchedWith }
            assertTrue(container.awaitBackgroundIdle())
            assertNull(ObserverForegroundService.heldCaptureForegroundTypes)
            assertEquals(SourceWish.Off, source(PHONE_WIDGET_AUDIO_SOURCE_ID).wish)
            assertEquals(SourceState.PAUSED, source("location").state)
            assertEquals(ReasonCode.NONE, source("location").reason)
            assertEquals(PhoneWidgetStartOutcome.None, PhoneWidgetStartOutcomeStore(context).read())
        }
    }
}
