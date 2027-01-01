// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.sources.SOURCES_WITHOUT_OBSERVER
import app.solstone.observer.formfactor.phone.STATUS_UNAVAILABLE
import app.solstone.observer.formfactor.phone.resolveSourceDetailReason
import app.solstone.observer.formfactor.phone.sourceDetailRule
import app.solstone.observer.harness.FileSourceWishStore
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.scaffold.captureSourceIdentities
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverNotification
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneRuntimeRecoveryTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA,
        Manifest.permission.ACCESS_COARSE_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

    private val context: Context = ApplicationProvider.getApplicationContext()

    private var declaredTypes: Set<CaptureForegroundType>? = null

    @Before
    fun setUp() {
        resetObserverRuntime()
        waitUntil("prior service destruction") { ObserverForegroundService.heldCaptureForegroundTypes == null }
        resetPersistence(context)
        context.getSystemService(NotificationManager::class.java).cancelAll()
        declaredTypes = ObserverForegroundService.declaredCaptureForegroundTypes
    }

    @After
    fun tearDown() {
        ObserverForegroundService.declaredCaptureForegroundTypes = declaredTypes
        resetObserverRuntime()
        waitUntil("service destruction") { ObserverForegroundService.heldCaptureForegroundTypes == null }
    }

    @Test
    fun visibleTypeMissingRecoveryExercisesRestartAndPreservesWishes() {
        // Start a real microphone-only foreground entry, then make location eligible.
        ObserverForegroundService.declaredCaptureForegroundTypes = setOf(CaptureForegroundType.MICROPHONE)
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            container.sources.setWish("audio", SourceWish.On)
            container.sources.setWish("location", SourceWish.Off)
            container.controller.start()
            waitUntil("microphone foreground entry") {
                ObserverForegroundService.heldCaptureForegroundTypes == setOf(CaptureForegroundType.MICROPHONE)
            }
            ObserverForegroundService.declaredCaptureForegroundTypes = declaredTypes
            container.sources.setWish("location", SourceWish.On)
            assertEquals(ReasonCode.FOREGROUND_TYPE_NOT_HELD,
                container.sources.snapshot().sources.single { it.sourceId == "location" }.reason)
            container.controller.ensureObserving()
            waitUntil("fresh foreground entry with location") {
                ObserverForegroundService.heldCaptureForegroundTypes?.contains(CaptureForegroundType.LOCATION) == true &&
                    container.sources.snapshot().sources.single { it.sourceId == "location" }.state == SourceState.ON
            }
            val rows = container.sources.snapshot().sources
            assertEquals(SourceWish.On, rows.single { it.sourceId == "location" }.wish)
            assertEquals(SourceWish.On, rows.single { it.sourceId == "audio" }.wish)
        }
    }

    /** The first start after updating from a build where glow asked, with no choice saved for audio. */
    @Test
    fun aMicrophoneGrantGlowAskedForLeavesAudioOff() {
        val choices = FileSourceWishStore(context.filesDir.resolve("source-wishes"))
        fun savedAudio() = (choices.read() as? WishStoreState.Loaded)?.wishes?.get("audio")
        val glow = context.getSharedPreferences(GLOW_PREFERENCES, Context.MODE_PRIVATE)
        obtainObserverContainer()
        assertEquals("without glow asking, the grant means audio was on", SourceWish.On, savedAudio())

        resetObserverRuntime()
        resetPersistence(context)
        glow.edit().putBoolean(GLOW_PREF_REQUESTED_MIC, true).commit()
        try {
            obtainObserverContainer()
            assertEquals(SourceWish.Off, savedAudio())
        } finally {
            glow.edit().remove(GLOW_PREF_REQUESTED_MIC).commit()
        }
    }

    @Test
    fun everySourceThatRunsWithoutTheObserverIsInTheSharedSet() {
        val rows = obtainObserverContainer().sources.snapshot().sources.map { it.sourceId }.toSet()
        assertEquals(SOURCES_WITHOUT_OBSERVER, rows - captureSourceIdentities().map { it.sourceId }.toSet() - "screen")
    }

    @Test
    fun clearingTheOwnersStopResumesCalendarAndRecordingItDoesNot() {
        obtainObserverContainer()
        val calendar = requireNotNull(app.solstone.platform.calendar.CalendarRuntimes.current)
        val main = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        fun settle() { calendar.runCheckBlocking(); main.waitForIdleSync() }
        settle()
        val published = java.util.concurrent.atomic.AtomicInteger()
        calendar.setOnChanged { published.incrementAndGet() }
        val stop = OwnerStoppedStore(context)
        assertTrue(stop.recordStopped())
        main.waitForIdleSync()
        Thread.sleep(500)
        assertEquals(0, published.get())
        stop.clear()
        waitUntil("calendar looked again") { published.get() > 0 }
    }

    @Test
    fun blockedStartOnDetailAfterRealRefusal() {
        val container = obtainObserverContainer()
        assertTrue(waitForRecovery(container))

        container.sources.setWish("audio", SourceWish.On)

        // Without a visible owner, ensureObserving cannot start and records refusal
        container.controller.ensureObserving()

        assertTrue(container.controller.lastStartRefused)

        val snapshot = container.sources.snapshot()
        val audioRow = snapshot.sources.single { it.sourceId == "audio" }
        assertEquals(SourceState.NEEDS_ATTENTION, audioRow.state)
        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, audioRow.reason)

        val resolvedReason = resolveSourceDetailReason(audioRow, snapshot.observer)
        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, resolvedReason)
        val rule = sourceDetailRule(resolvedReason)
        assertTrue(rule.retryHonest)
    }

    @Test
    fun nonAudioAttentionUpdatesPosted101ContentWhileAudioOn() {
        ObserverForegroundService.declaredCaptureForegroundTypes = setOf(CaptureForegroundType.MICROPHONE)
        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            container.sources.setWish("audio", SourceWish.On)
            container.sources.setWish("location", SourceWish.Off)
            container.controller.start()
            waitUntil("posted on notification") { postedText() == ObserverNotification.TEXT_ON }
            scenario.moveToState(Lifecycle.State.CREATED)
            container.sources.setWish("location", SourceWish.On)
            waitUntil("automatically posted non-audio attention") {
                postedText() == ObserverNotification.TEXT_NEEDS_ATTENTION
            }
            assertEquals(SourceState.ON, container.sources.snapshot().sources.single { it.sourceId == "audio" }.state)
            assertTrue(container.controller.desiredOn)
        }
    }

    @Test
    fun failedSourceRefreshReplacesPreviouslyPostedOn() {
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            container.sources.setWish("audio", SourceWish.On)
            container.sources.setWish("location", SourceWish.Off)
            container.controller.start()
            waitUntil("posted on notification") { postedText() == ObserverNotification.TEXT_ON }
            val application = context as PhoneApplication
            // Hold the underlying read in failure across every background refresh.
            // A one-shot failure can legitimately recover before the queued notify executes.
            application.sourceReadOverride = { error("source read failed") }
            try {
                application.refreshWidgetModel(container)
                waitUntil("published unavailable state") { postedText() == STATUS_UNAVAILABLE }
            } finally {
                application.sourceReadOverride = null
            }
            application.refreshWidgetModel(container)
            waitUntil("published recovered state") { postedText() == ObserverNotification.TEXT_ON }
        }
    }

    private fun postedText(): String? = context.getSystemService(NotificationManager::class.java)
        .activeNotifications.singleOrNull { it.id == ObserverNotification.SERVICE_NOTIFICATION_ID }
        ?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()

    /** A guard: both ways back from asking, the system dialog's answer and a return from system settings. */
    @Test
    fun allowingASourceWhilePausedTurnsItOnAndEndsThePause() {
        val requests = CapturePermissionRequestStore(context)
        for (fromDialog in listOf(true, false)) {
            resetObserverRuntime()
            waitUntil("prior service destruction") { ObserverForegroundService.heldCaptureForegroundTypes == null }
            resetPersistence(context)
            FileSourceWishStore(context.filesDir.resolve("source-wishes"))
                .saveAll(mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off))
            assertTrue(OwnerStoppedStore(context).recordStopped())
            ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
                val container = obtainObserverContainer()
                assertTrue(waitForRecovery(container))
                assertTrue(OwnerStoppedStore(context).ownerStopped())
                // Opening the app looks for an answer too, and would take this one.
                assertTrue(container.awaitBackgroundIdle())
                if (fromDialog) {
                    requests.recordAwaiting("location", PriorSourceWish.Off)
                    scenario.onActivity {
                        it.onRequestPermissionsResult(PhoneShellActivity.PERMISSION_REQUEST,
                            arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION),
                            intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED))
                    }
                } else {
                    scenario.moveToState(Lifecycle.State.CREATED)
                    assertTrue(container.awaitBackgroundIdle())
                    requests.recordAwaiting("location", PriorSourceWish.Off)
                    scenario.moveToState(Lifecycle.State.RESUMED)
                }
                waitUntil("the pause to end, from the dialog=$fromDialog") { !OwnerStoppedStore(context).ownerStopped() }
                waitUntil("location wanted") { container.controller.desiredOn }
                assertEquals(SourceWish.On, container.sources.snapshot().sources.single { it.sourceId == "location" }.wish)
                waitUntil("the request to be settled") { requests.readAwaiting() == null }
            }
        }
    }

    @Test
    fun aScreenRecordingThatCannotStartDoesNotLeaveItsPermissionForLater() {
        val diag = ObserverForegroundService.lifecycleDiag
        val leftAtTheEnd = java.util.concurrent.atomic.AtomicReference<Boolean?>()
        ActivityScenario.launch(PhoneShellActivity::class.java).use {
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            container.sources.setWish("audio", SourceWish.On)
            container.sources.setWish("location", SourceWish.Off)
            container.controller.start()
            waitUntil("microphone foreground entry") {
                ObserverForegroundService.heldCaptureForegroundTypes == setOf(CaptureForegroundType.MICROPHONE)
            }
            try {
                ObserverForegroundService.lifecycleDiag = { line ->
                    if (line == "fgs phase=destroy") leftAtTheEnd.compareAndSet(null, ObserverForegroundService.isSessionPromotable())
                    diag?.invoke(line)
                }
                // Consent the system never gave, so it refuses to let the service hold the screen.
                ObserverForegroundService.offerScreenConsent(
                    app.solstone.platform.fgs.ScreenConsentToken(-1, android.content.Intent(), 77L))
                context.startService(android.content.Intent(context, ObserverForegroundService::class.java)
                    .putExtra(ObserverForegroundService.EXTRA_SCREEN_CONSENT, 77L))
                waitUntil("the refused service to end") { leftAtTheEnd.get() != null }
                assertEquals(false, leftAtTheEnd.get())
            } finally {
                ObserverForegroundService.lifecycleDiag = diag
            }
        }
    }

    @Test
    fun grantedPermissionsClearStaleCaptureRequestFlagsOnResumeAndDialogResult() {
        val requests = CapturePermissionRequestStore(context)
        requests.recordRequested("audio")
        requests.recordRequested("camera")
        assertTrue(requests.wasRequested("audio"))
        assertTrue(requests.wasRequested("camera"))

        ActivityScenario.launch(PhoneShellActivity::class.java).use { scenario ->
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            waitUntil("granted permissions clear stale request flags on resume") {
                !requests.wasRequested("audio") && !requests.wasRequested("camera")
            }

            requests.recordRequested("audio")
            requests.recordAwaiting("audio", PriorSourceWish.Off)
            scenario.onActivity { activity ->
                activity.onRequestPermissionsResult(
                    PhoneShellActivity.PERMISSION_REQUEST,
                    arrayOf(Manifest.permission.RECORD_AUDIO),
                    intArrayOf(android.content.pm.PackageManager.PERMISSION_GRANTED),
                )
            }
            waitUntil("dialog grant clears awaiting and requested flag") {
                requests.readAwaiting() == null && !requests.wasRequested("audio")
            }
        }
    }
}
