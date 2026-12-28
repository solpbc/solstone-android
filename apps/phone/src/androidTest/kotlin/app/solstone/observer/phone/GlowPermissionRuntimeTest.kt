// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleCallback
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.WishStoreState
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Glow asks for the microphone and camera for itself. Opens it only as far as the system dialog would
 * appear: a monitor answers in its place and the scene never loads. Audio stands for both sources,
 * because this flavor has no camera source.
 */
@RunWith(AndroidJUnit4::class)
class GlowPermissionRuntimeTest {
    private val app get() = ApplicationProvider.getApplicationContext<PhoneApplication>()
    private val choices get() = app.filesDir.resolve("source-wishes")
    private val preferences get() = app.getSharedPreferences(GLOW_PREFERENCES, Context.MODE_PRIVATE)

    @Before
    fun setUp() {
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30)
        GLOW_PERMISSIONS.forEach { assertFalse("another test in this run allowed $it", app.granted(it)) }
        reset()
        assertNull(audioChoice())
        listOf(GLOW_PREF_LEGACY_REQUESTED, GLOW_PREF_REQUESTED_MIC, GLOW_PREF_REQUESTED_CAMERA).forEach {
            assertFalse(it, preferences.getBoolean(it, false))
        }
    }

    @After
    fun reset() {
        resetObserverRuntime()
        resetPersistence(app)
    }

    @Test
    fun openingGlowSavesAudioOffBeforeAskingForTheMicrophone() {
        val opened = openGlow()
        assertEquals("the choice was already saved when it asked", listOf(SourceWish.Off), opened.choicesWhenAsking)
        assertTrue(preferences.getBoolean(GLOW_PREF_REQUESTED_MIC, false))
    }

    @Test
    fun openingGlowKeepsAudioOn() {
        FileSourceWishStore(choices).saveAll(mapOf("audio" to SourceWish.On))
        assertEquals(listOf(SourceWish.On), openGlow().choicesWhenAsking)
        assertEquals(SourceWish.On, audioChoice())
    }

    @Test
    fun glowOpensWithoutAskingWhenTheChoicesCannotBeRead() {
        assertTrue(choices.mkdir())
        val opened = openGlow { it.openGlowPermissionSettings() }
        assertEquals(emptyList<SourceWish?>(), opened.choicesWhenAsking)
        assertEquals(emptyList<SourceWish?>(), opened.choicesWhenLeaving)
        assertTrue("it goes on without the permission", opened.permissionStepDone)
        assertFalse(preferences.getBoolean(GLOW_PREF_REQUESTED_MIC, false))
        assertFalse(preferences.getBoolean(GLOW_PREF_REQUESTED_CAMERA, false))
        assertTrue(choices.isDirectory)
    }

    @Test
    fun theSettingsLinkSavesAudioOffBeforeItOpens() {
        preferences.edit().putBoolean(GLOW_PREF_LEGACY_REQUESTED, true).commit()
        var beforeLink: SourceWish? = null
        val opened = openGlow {
            beforeLink = audioChoice()
            it.openGlowPermissionSettings()
        }
        assertEquals("it asked before, so it doesn't ask again", emptyList<SourceWish?>(), opened.choicesWhenAsking)
        assertNull(beforeLink)
        assertEquals(listOf(SourceWish.Off), opened.choicesWhenLeaving)
    }

    private fun audioChoice() = (FileSourceWishStore(choices).read() as? WishStoreState.Loaded)?.wishes?.get("audio")

    /** Audio's saved choice at each permission request, and at each trip to system settings. */
    private class Opened(
        val choicesWhenAsking: List<SourceWish?>,
        val choicesWhenLeaving: List<SourceWish?>,
        val permissionStepDone: Boolean,
    )

    private fun openGlow(whenCreated: (GlowActivity) -> Unit = {}): Opened {
        val test = InstrumentationRegistry.getInstrumentation()
        val answer = Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
        val asking = Collections.synchronizedList(mutableListOf<SourceWish?>())
        val leaving = Collections.synchronizedList(mutableListOf<SourceWish?>())
        // Not a filter: one on an action also matches the launch below, which names none.
        val system = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                when (intent.action) {
                    "android.content.pm.action.REQUEST_PERMISSIONS" -> asking.add(audioChoice())
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS -> leaving.add(audioChoice())
                    else -> return null
                }
                return answer
            }
        }
        test.addMonitor(system)
        val gone = CountDownLatch(1)
        var permissionStepDone = false
        var failure: Throwable? = null
        val lifecycle = ActivityLifecycleCallback { activity, stage ->
            if (activity !is GlowActivity) return@ActivityLifecycleCallback
            when (stage) {
                Stage.PRE_ON_CREATE -> app.glow.ready.value = true
                Stage.CREATED -> {
                    permissionStepDone = activity.permissionStepDoneForTest
                    failure = runCatching { whenCreated(activity) }.exceptionOrNull()
                    activity.finish()
                }
                Stage.DESTROYED -> gone.countDown()
                else -> Unit
            }
        }
        val monitor = ActivityLifecycleMonitorRegistry.getInstance()
        test.runOnMainSync { monitor.addLifecycleCallback(lifecycle) }
        try {
            app.startActivity(Intent(app, GlowActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            assertTrue("glow did not open and close", gone.await(30, TimeUnit.SECONDS))
            test.waitForIdleSync()
            failure?.let { throw it }
            return Opened(asking.toList(), leaving.toList(), permissionStepDone)
        } finally {
            test.runOnMainSync {
                monitor.removeLifecycleCallback(lifecycle)
                app.glow.ready.value = false
            }
            test.removeMonitor(system)
        }
    }
}
