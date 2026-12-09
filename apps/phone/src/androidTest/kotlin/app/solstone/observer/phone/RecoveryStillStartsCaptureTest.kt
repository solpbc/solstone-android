// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import app.solstone.observer.scaffold.ObserverAppContainer
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.work.SyncDrainGate
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.SyncWorker
import app.solstone.testing.validDirectPairLink
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecoveryStillStartsCaptureTest {
    @After
    fun reset() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        resetObserverRuntime()
        context.filesDir.resolve("gap").deleteRecursively()
        context.filesDir.resolve("audio-source").deleteRecursively()
        context.filesDir.resolve(".audio-recovery-step").delete()
        resetPersistence(context)
    }

    @Test
    fun aThrowingRecoveryStepAndAFailingGapStoreStillLetCaptureStart() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION",
        ).forEach { permission ->
            runCatching { automation.grantRuntimePermission(pkg, permission) }
        }
        resetObserverRuntime()
        resetPersistence(context)
        val gap = context.filesDir.resolve("gap")
        gap.deleteRecursively()
        assertTrue(gap.createNewFile())
        val draft = context.filesDir.resolve("spool/.draft/2026-10-25/main/leaf")
        assertTrue(draft.mkdirs())
        val heard = AtomicInteger()
        val container = ObserverAppContainer(
            context,
            phoneSpec,
            gapListener = { _, _, reason, _ ->
                if (reason == "missing manifest") {
                    heard.incrementAndGet()
                    throw IllegalStateException("listener")
                }
            },
        )
        try {
            assertTrue(waitForRecovery(container))
            assertFalse(container.noticesMayShow)
            assertTrue(heard.get() > 0)
            container.captureAuthority.acquire()
            assertTrue(container.controller.start())
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && !container.controller.globalFactInputs().engineRunning) {
                Thread.sleep(50)
            }
            assertTrue(container.controller.globalFactInputs().engineRunning)
            // Wait for startForegroundService() -> onStartCommand() -> startForeground() before closing.
            waitForForegroundServiceEntered()
        } finally {
            container.close()
            waitForForegroundServiceStopped()
        }
    }

    @Test
    fun aThrowingAudioRecoveryStepAndAFailingGapStoreStillLetCaptureStart() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION",
        ).forEach { permission ->
            runCatching { automation.grantRuntimePermission(pkg, permission) }
        }
        resetObserverRuntime()
        resetPersistence(context)
        val gap = context.filesDir.resolve("gap")
        gap.deleteRecursively()
        assertTrue(gap.createNewFile())
        val audio = context.filesDir.resolve("audio-source")
        audio.deleteRecursively()
        assertTrue(audio.createNewFile())
        val marker = context.filesDir.resolve(".audio-recovery-step")
        marker.delete()
        val container = ObserverAppContainer(
            context,
            phoneSpec,
            gapListener = { _, _, _, _ -> },
        )
        try {
            assertTrue(waitForRecovery(container))
            assertTrue(marker.isFile)
            assertFalse(container.noticesMayShow)
            container.captureAuthority.acquire()
            assertTrue(container.controller.start())
            val deadline = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadline && !container.controller.globalFactInputs().engineRunning) {
                Thread.sleep(50)
            }
            assertTrue(container.controller.globalFactInputs().engineRunning)
            // Wait for startForegroundService() -> onStartCommand() -> startForeground() before closing.
            waitForForegroundServiceEntered()
        } finally {
            container.close()
            waitForForegroundServiceStopped()
            audio.delete()
            marker.delete()
        }
    }

    @Test
    fun resetQuiescesEnqueuedWorkAndInFlightSyncDrainGate() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        resetObserverRuntime()
        resetPersistence(context)

        // 1. Enqueue real WorkManager sync work (with a long initial delay so it stays ENQUEUED
        //    until cancelled) AND hold SyncDrainGate from a background thread that releases after
        //    250 ms — simulating a SyncWorker finishing its Dispatchers.IO call after cancellation.
        val wm = WorkManager.getInstance(context)
        val delayed = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(1, TimeUnit.HOURS)
            .build()
        wm.enqueueUniqueWork(SyncScheduler.NOW_WORK_NAME, ExistingWorkPolicy.REPLACE, delayed)
            .result.get(5, TimeUnit.SECONDS)

        assertTrue(SyncDrainGate.tryAcquire())
        val released = AtomicBoolean(false)
        val releaser = Thread {
            try {
                Thread.sleep(250L)
            } finally {
                released.set(true)
                SyncDrainGate.release()
            }
        }
        releaser.start()
        try {
            resetObserverRuntime()
            assertTrue("resetObserverRuntime must wait until SyncDrainGate releases", released.get())
            assertFalse("SyncDrainGate must be free after resetObserverRuntime", SyncDrainGate.inUse())
            val running = wm.getWorkInfos(WorkQuery.fromStates(listOf(WorkInfo.State.RUNNING)))
                .get(5, TimeUnit.SECONDS)
            assertTrue("No WorkManager jobs may remain RUNNING after reset: $running", running.isEmpty())
            val nowInfos = wm.getWorkInfosForUniqueWork(SyncScheduler.NOW_WORK_NAME).get(5, TimeUnit.SECONDS)
            assertTrue(
                "Cancelled work row must remain (no pruneWork) and not be ENQUEUED/RUNNING: $nowInfos",
                nowInfos.isNotEmpty() && nowInfos.all { it.state == WorkInfo.State.CANCELLED },
            )
            // Immediate pair lock must succeed right after quiescence.
            val container = obtainObserverContainer()
            assertTrue(waitForRecovery(container))
            assertNotNull(container.controller.onScannedPairLink(validDirectPairLink()))
        } finally {
            releaser.join(2_000L)
            if (SyncDrainGate.inUse()) SyncDrainGate.release()
        }
    }

    @Test
    fun quiesceWorkAndSyncDrainGateFailsLoudlyWhenGateStaysHeld() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        resetObserverRuntime()
        assertTrue(SyncDrainGate.tryAcquire())
        try {
            var thrown: IllegalStateException? = null
            try {
                quiesceWorkAndSyncDrainGate(context, timeoutMs = 150L)
            } catch (e: IllegalStateException) {
                thrown = e
            }
            assertNotNull("Expected timeout failure when SyncDrainGate remains held", thrown)
            assertTrue(
                "Error should name syncDrainGateInUse=true; got: ${thrown?.message}",
                thrown?.message?.contains("syncDrainGateInUse=true") == true,
            )
        } finally {
            SyncDrainGate.release()
        }
    }

    @Test
    fun startForegroundServiceWithEmptyWishesStopsCleanlyWithoutCrash() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val pkg = InstrumentationRegistry.getInstrumentation().targetContext.packageName
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        listOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
            "android.permission.ACCESS_COARSE_LOCATION",
        ).forEach { permission ->
            runCatching { automation.grantRuntimePermission(pkg, permission) }
        }
        resetObserverRuntime()
        resetPersistence(context)
        val prevWishSupplier = ObserverForegroundService.captureWishTypes
        try {
            ObserverForegroundService.captureWishTypes = { emptySet() }
            ObserverForegroundService.startFromVisibleContext(context)
            // Give onStartCommand() ample time to run brief startForeground + stopSelf.
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            Thread.sleep(300L)
            InstrumentationRegistry.getInstrumentation().waitForIdleSync()
            assertNull(
                "Empty capture plan must not hold foreground capture types",
                ObserverForegroundService.heldCaptureForegroundTypes,
            )
        } finally {
            ObserverForegroundService.captureWishTypes = prevWishSupplier
            ObserverForegroundService.stop(context)
            waitForForegroundServiceStopped()
        }
    }
}
