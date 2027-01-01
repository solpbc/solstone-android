// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.observer.harness.SourceWish
import java.util.Collections
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Verifies denial-only outside-glow permission history tracking on [PhoneShellActivity] without
 * granting runtime microphone or camera permissions.
 */
@RunWith(AndroidJUnit4::class)
class CapturePermissionTrackingRuntimeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    @Before
    fun setUp() {
        GLOW_PERMISSIONS.forEach { assertFalse("another test in this run allowed $it", context.granted(it)) }
        resetObserverRuntime()
        resetPersistence(context)
        NotificationPromptStore(context).recordAsked()
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
        resetPersistence(context)
    }

    @Test
    fun cameraScanPermissionResultRecordsDenialClearsGrantAndIgnoresCancel() {
        val requests = CapturePermissionRequestStore(context)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertTrue(container.awaitBackgroundIdle())

            // Canceled dialog (empty grantResults) must not mark camera as refused.
            scenario.onActivity { activity ->
                activity.onRequestPermissionsResult(
                    PhoneShellActivity.CAMERA_FOR_SCAN_REQUEST,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(),
                )
            }
            assertFalse(requests.wasRequested("camera"))

            // Non-empty denial marks camera as refused outside glow.
            scenario.onActivity { activity ->
                activity.onRequestPermissionsResult(
                    PhoneShellActivity.CAMERA_FOR_SCAN_REQUEST,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(PackageManager.PERMISSION_DENIED),
                )
            }
            assertTrue(requests.wasRequested("camera"))

            // Subsequent canceled dialog preserves existing refusal history.
            scenario.onActivity { activity ->
                activity.onRequestPermissionsResult(
                    PhoneShellActivity.CAMERA_FOR_SCAN_REQUEST,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(),
                )
            }
            assertTrue(requests.wasRequested("camera"))

            // Grant clears prior refusal history so a later lapse does not read as permanent denial.
            scenario.onActivity { activity ->
                activity.onRequestPermissionsResult(
                    PhoneShellActivity.CAMERA_FOR_SCAN_REQUEST,
                    arrayOf(Manifest.permission.CAMERA),
                    intArrayOf(PackageManager.PERMISSION_GRANTED),
                )
            }
            assertFalse(requests.wasRequested("camera"))
        }
    }

    @Test
    fun sourcePermissionResultRecordsDenialIgnoresCancelAndResumePreservesDenialWhenUngranted() {
        val requests = CapturePermissionRequestStore(context)
        val askedAudio = Collections.synchronizedList(mutableListOf<Boolean>())
        val cancelPrompt = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != "android.content.pm.action.REQUEST_PERMISSIONS") return null
                val names = intent.getStringArrayExtra("android.content.pm.extra.REQUEST_PERMISSIONS_NAMES").orEmpty()
                if (Manifest.permission.RECORD_AUDIO in names) {
                    askedAudio.add(true)
                }
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(cancelPrompt)
        try {
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                val container = obtainObserverContainer()
                assertTrue(waitForRecovery(container))
                assertTrue(container.awaitBackgroundIdle())

                // Drive the real routePermissionRequest -> requestPermissions -> RESULT_CANCELED path:
                // canceling the runtime prompt must not mark audio as refused.
                scenario.onActivity { activity ->
                    activity.onSourceWish("audio", SourceWish.On)
                }
                waitUntil("audio runtime permission prompt") { askedAudio.isNotEmpty() }
                waitUntil("canceled request clears awaiting") { requests.readAwaiting() == null }
                instrumentation.waitForIdleSync()
                assertEquals(1, askedAudio.size)
                assertFalse(requests.wasRequested("audio"))

                // Non-empty denial records audio as refused.
                requests.recordAwaiting("audio", PriorSourceWish.Off)
                scenario.onActivity { activity ->
                    activity.onRequestPermissionsResult(
                        PhoneShellActivity.PERMISSION_REQUEST,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(PackageManager.PERMISSION_DENIED),
                    )
                }
                waitUntil("denied request clears awaiting") { requests.readAwaiting() == null }
                assertTrue(requests.wasRequested("audio"))

                // Empty cancel preserves existing refusal.
                requests.recordAwaiting("audio", PriorSourceWish.Off)
                scenario.onActivity { activity ->
                    activity.onRequestPermissionsResult(
                        PhoneShellActivity.PERMISSION_REQUEST,
                        arrayOf(Manifest.permission.RECORD_AUDIO),
                        intArrayOf(),
                    )
                }
                waitUntil("second cancel clears awaiting") { requests.readAwaiting() == null }
                assertTrue(requests.wasRequested("audio"))

                // Resume with ungranted permission preserves refusal history.
                scenario.moveToState(Lifecycle.State.STARTED)
                assertTrue(container.awaitBackgroundIdle())
                scenario.moveToState(Lifecycle.State.RESUMED)
                assertTrue(container.awaitBackgroundIdle())
                assertTrue(requests.wasRequested("audio"))
            }
        } finally {
            instrumentation.removeMonitor(cancelPrompt)
        }
    }
}
