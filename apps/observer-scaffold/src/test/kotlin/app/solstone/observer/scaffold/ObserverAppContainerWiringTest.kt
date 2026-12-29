// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import app.solstone.core.identity.JournalConfirmation
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.spool.GapNoticeStore
import app.solstone.observer.harness.AsyncLoad
import app.solstone.observer.harness.BacklogStatusReader
import app.solstone.observer.harness.HarnessController
import app.solstone.observer.harness.SourceRegistry
import app.solstone.observer.harness.VisibleCaptureOwnerRegistry
import app.solstone.platform.camera.still.SingleHolderCameraLock
import java.nio.file.Files
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObserverAppContainerWiringTest {
    @Test
    fun journalCacheMaintenancePassRunsFinisherEvenWhenReconcileThrows() {
        var finishCalls = 0
        val errors = mutableListOf<String>()

        runJournalCacheMaintenancePass(
            reconcile = { throw IllegalStateException("database or disk is full") },
            finish = { finishCalls += 1 },
            onReconcileError = { errors += it.message.orEmpty() },
        )

        assertEquals(1, finishCalls)
        assertEquals(listOf("database or disk is full"), errors)
    }

    @Test
    fun attachPairingGapListenersStampsGapStoreOnLegacyAndKeyedChangesAndCancelsBothOnClose() {
        val gapDir = Files.createTempDirectory("gap-pairing-wiring")
        try {
            val gaps = GapNoticeStore(
                directory = gapDir,
                clock = { 10_000L },
                zone = { ZoneId.of("UTC") },
                listener = { _, _, _, _ -> },
            )
            assertTrue(gaps.recordLoss("audio", "seal failed", "seg-1.m4a", 1_000L))
            val confirmListeners = mutableListOf<() -> Unit>()
            var keyedObserver: (() -> Unit)? = null
            var keyedCancelled = false
            var activeJournalId: String? = null

            val confirmStore = object : JournalConfirmationStore {
                override fun inspect(): StoreInspectResult<JournalConfirmation> = StoreInspectResult.Missing
                override fun confirm(fingerprint: String) = Unit
                override fun settle() = Unit
                override fun addListener(listener: () -> Unit): () -> Unit {
                    confirmListeners += listener
                    return { confirmListeners -= listener }
                }
            }

            var applied = 0
            val cancelAll = attachPairingGapListeners(
                confirmation = confirmStore,
                observePairingChanges = { onChange ->
                    keyedObserver = onChange
                    SubscriptionHandle { keyedCancelled = true }
                },
                onChanged = {
                    applied += 1
                    gaps.journalId(activeJournalId)
                },
            )

            // Synchronous legacy confirmation stamps the first journal without marking prior gaps seen.
            assertEquals(1, confirmListeners.size)
            activeJournalId = "legacy-journal-1"
            confirmListeners.toList().forEach { it() }
            assertEquals(1, applied)
            assertEquals(false, gaps.snapshot(ZoneId.of("UTC"))!!.rows.single().seen)

            // Live keyed pairing switch stamps the new journal and marks prior-journal gaps seen.
            activeJournalId = "keyed-journal-2"
            keyedObserver!!.invoke()
            assertEquals(2, applied)
            assertEquals(true, gaps.snapshot(ZoneId.of("UTC"))!!.rows.single().seen)

            // Closing cancels both handles so no further callbacks fire.
            cancelAll()
            assertTrue(confirmListeners.isEmpty())
            assertTrue(keyedCancelled)
        } finally {
            gapDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun observerHostHooksNoOpAndCapabilitiesPreserveSafeDefaults() {
        val none = ObserverSourceCapabilities.None
        assertFalse(none.matchForegroundTypesToWishes)
        assertFalse(none.screen)
        assertFalse(none.calendar)
        assertFalse(none.obsidian)
        assertFalse(none.screenshots)
        assertFalse(none.folders)

        val hooks = ObserverHostHooks.NoOp
        assertTrue(hooks.managesServiceNotification)
        assertTrue(hooks.foldersHasAccess())
        assertFalse(hooks.isOwnerStopped())
        assertFalse(hooks.calendarNeedsAttention())
        assertFalse(hooks.obsidianNeedsAttention())
        assertFalse(hooks.obsidianHasAccess())
        assertFalse(hooks.obsidianPaused())
        assertNull(hooks.obsidianCapability())
        assertFalse(hooks.screenshotsHasAccess())
        assertFalse(hooks.screenshotsPaused())
        assertNull(hooks.screenshotsCapability())
        assertFalse(hooks.foldersNeedsAttention())
        assertFalse(hooks.foldersPaused())
        assertEquals(0, hooks.foldersPending())
        hooks.onScreenOwnerStart()

        val stubContainer = object : ObserverRuntimeContainer {
            override val controller: HarnessController get() = error("unused")
            override val cameraLock: SingleHolderCameraLock get() = error("unused")
            override val captureAuthority: VisibleCaptureOwnerRegistry get() = error("unused")
            override val asyncLoad: AsyncLoad get() = error("unused")
            override val flavor: SharedObserverFlavor get() = error("unused")
            override val sources: SourceRegistry get() = error("unused")
            override val backlogStatus: BacklogStatusReader get() = error("unused")
            override val recoveryCompleted: Boolean get() = error("unused")
            override fun setBackgroundStatusRefreshListener(listener: (() -> Unit)?) = error("unused")
            override fun rehydrateInBackground() = error("unused")
            override fun close() = error("unused")
        }
        var screenDefaultRan = false
        hooks.onScreenEnded(stubContainer) { screenDefaultRan = true }
        assertTrue(screenDefaultRan)

        var resumeDefaultRan = false
        hooks.onOwnerResumed(stubContainer) { resumeDefaultRan = true }
        assertTrue(resumeDefaultRan)
    }

    @Test
    fun reconcileExecutorAwaitsInFlightTaskRejectsLateSubmissionsAndIsIdempotentOnClose() {
        val executor = ReconcileExecutor()
        val started = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val closeReturned = CountDownLatch(1)
        val ran = AtomicInteger(0)
        val lateRan = AtomicBoolean(false)

        assertTrue(
            executor.submit {
                started.countDown()
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
                ran.incrementAndGet()
            },
        )
        assertTrue(started.await(5, TimeUnit.SECONDS))

        val closer = Thread {
            executor.close()
            closeReturned.countDown()
        }
        closer.start()

        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!executor.isClosed && System.nanoTime() < deadlineNs) {
            Thread.sleep(5)
        }
        assertTrue(executor.isClosed)
        assertEquals(1L, closeReturned.count, "close() must wait for the in-flight task to finish")
        assertFalse(executor.submit { lateRan.set(true) })

        allowFinish.countDown()
        assertTrue(closeReturned.await(5, TimeUnit.SECONDS))
        closer.join(5_000L)

        assertEquals(1, ran.get())
        assertFalse(lateRan.get())
        assertTrue(executor.isClosed)
        assertTrue(executor.isShutdown)
        assertTrue(executor.isTerminated)

        // Post-close submit returns false without throwing and double close is an idempotent no-op.
        assertFalse(executor.submit { lateRan.set(true) })
        executor.close()
        assertFalse(lateRan.get())
    }

    @Test
    fun reconcileExecutorCloseInterruptsHungTaskWithinBoundedTimeout() {
        val executor = ReconcileExecutor()
        val started = CountDownLatch(1)
        val taskExited = CountDownLatch(1)
        val interruptedInTask = AtomicBoolean(false)

        assertTrue(
            executor.submit {
                started.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (_: InterruptedException) {
                    interruptedInTask.set(true)
                } finally {
                    taskExited.countDown()
                }
            },
        )
        assertTrue(started.await(5, TimeUnit.SECONDS))

        val startedNs = System.nanoTime()
        executor.close(graceTimeoutMs = 50L, forceTimeoutMs = 100L)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNs)

        assertTrue(elapsedMs < 1_000L, "close() must return promptly on a hung task (took ${elapsedMs}ms)")
        assertTrue(taskExited.await(5, TimeUnit.SECONDS))
        assertTrue(interruptedInTask.get())
        assertTrue(executor.isClosed)
        assertTrue(executor.isShutdown)
    }

    @Test
    fun reconcileExecutorCloseOnInterruptedThreadShutsDownAndPreservesInterruptFlag() {
        val executor = ReconcileExecutor()
        val started = CountDownLatch(1)
        val taskInterrupted = CountDownLatch(1)

        assertTrue(
            executor.submit {
                started.countDown()
                try {
                    CountDownLatch(1).await()
                } catch (_: InterruptedException) {
                    taskInterrupted.countDown()
                }
            },
        )
        assertTrue(started.await(5, TimeUnit.SECONDS))

        try {
            Thread.currentThread().interrupt()
            executor.close(graceTimeoutMs = 500L, forceTimeoutMs = 500L)
            assertTrue(Thread.currentThread().isInterrupted, "close() must preserve caller interrupt flag")
            assertTrue(executor.isClosed)
            assertTrue(executor.isShutdown)
        } finally {
            Thread.interrupted()
        }
        assertTrue(taskInterrupted.await(5, TimeUnit.SECONDS))
    }
}
