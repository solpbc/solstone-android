// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import app.solstone.core.watch.courier.WatchSessionState
import app.solstone.observer.wear.service.captureServiceTickIntervalMs
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WearUiAndGlowSessionIoTest {
    @Test
    fun watchFaceTickIntervalUsesOneSecondOnlyWhileStartingOrUnderOneMinute() {
        assertEquals(1_000L, watchFaceTickIntervalMs(starting = true, running = false, elapsedMs = null))
        assertEquals(1_000L, watchFaceTickIntervalMs(starting = true, running = true, elapsedMs = 120_000L))
        assertEquals(1_000L, watchFaceTickIntervalMs(starting = false, running = true, elapsedMs = null))
        assertEquals(1_000L, watchFaceTickIntervalMs(starting = false, running = true, elapsedMs = 0L))
        assertEquals(1_000L, watchFaceTickIntervalMs(starting = false, running = true, elapsedMs = 59_999L))
        assertEquals(5_000L, watchFaceTickIntervalMs(starting = false, running = true, elapsedMs = 60_000L))
        assertEquals(5_000L, watchFaceTickIntervalMs(starting = false, running = true, elapsedMs = 300_000L))
        assertEquals(5_000L, watchFaceTickIntervalMs(starting = false, running = false, elapsedMs = null))
        assertEquals(5_000L, watchFaceTickIntervalMs(starting = false, running = false, elapsedMs = 15_000L))
    }

    @Test
    fun captureServiceTickIntervalRelaxesToFiveSecondsInSteadyStatesAndTightensWhileStartingOrInterrupted() {
        assertEquals(1_000L, captureServiceTickIntervalMs(null))
        assertEquals(1_000L, captureServiceTickIntervalMs(WatchSessionState.STARTING))
        assertEquals(1_000L, captureServiceTickIntervalMs(WatchSessionState.INTERRUPTED))
        assertEquals(5_000L, captureServiceTickIntervalMs(WatchSessionState.ACTIVE))
        assertEquals(5_000L, captureServiceTickIntervalMs(WatchSessionState.ATTENTION))
        assertEquals(0L, captureServiceTickIntervalMs(WatchSessionState.ENDED))
    }

    @Test
    fun watchSessionsRecoverSweepsOpenedLessOrphanWhilePreservingLiveAndFailedOpenedSessions() {
        val root = Files.createTempDirectory("watch-sessions-recover-sweep").toFile()
        val live = WatchSessions.open(root)
        try {
            val liveDir = root.resolve("active/${live.id}")
            assertTrue(liveDir.isDirectory)

            // Orphan left behind before GlowCapture wrote opened.
            val orphanDir = root.resolve("active/orphan-without-opened").apply { mkdirs() }
            orphanDir.resolve("partial").writeText("stray")

            // Live-only Glow + opened-less orphan: recovery-active is true, deliverable/recoverable is false.
            assertTrue(WatchSessions.hasActiveOrPending(root))
            assertFalse(WatchSessions.hasRecoverableOrSealed(root))

            // Unsealed session with opened that fails recovery (corrupt tap payload) must be kept intact.
            val failedOpenedDir = root.resolve("active/00000000-0000-4000-8000-000000000001").apply { mkdirs() }
            failedOpenedDir.resolve("watch").writeText("1")
            failedOpenedDir.resolve("opened").writeText("2026-12-29T12:00:00Z")
            failedOpenedDir.resolve("0-tap-10.json").writeText("{not-json")
            assertTrue(WatchSessions.hasRecoverableOrSealed(root))

            val recoveredOk = WatchSessions.recover(root)

            assertFalse(recoveredOk, "Corrupt opened session must report recovery failure")
            assertFalse(orphanDir.exists(), "Opened-less orphan active/ directory must be swept")
            assertTrue(liveDir.isDirectory, "Live Glow session must be preserved")
            assertTrue(failedOpenedDir.isDirectory, "Failed opened session must be preserved for retry")
            assertTrue(failedOpenedDir.resolve("opened").isFile)
        } finally {
            WatchSessions.release(live)
            root.deleteRecursively()
        }
    }

    @Test
    fun checkpointRunsOffCallerThreadCoalescesInFlightAndSkipsClosedSessions() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val callerThread = Thread.currentThread().id
            val inFlight = AtomicBoolean(false)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val done = CountDownLatch(1)
            val runCount = AtomicInteger(0)
            val workerThread = AtomicReference<Long>()

            val firstAccepted = WatchGlowSessionIo.submitCheckpoint(
                executor = executor,
                inFlight = inFlight,
                isActive = { true },
                checkpoint = {
                    workerThread.set(Thread.currentThread().id)
                    runCount.incrementAndGet()
                    entered.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    done.countDown()
                },
                postToMain = { it() },
                onFailure = { error("unexpected checkpoint failure") },
            )
            assertTrue(firstAccepted)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertNotEquals(callerThread, workerThread.get())

            // While the first checkpoint is in flight, a second submission is coalesced away.
            val secondAccepted = WatchGlowSessionIo.submitCheckpoint(
                executor = executor,
                inFlight = inFlight,
                isActive = { true },
                checkpoint = { runCount.incrementAndGet() },
                postToMain = { it() },
                onFailure = { error("unexpected checkpoint failure") },
            )
            assertFalse(secondAccepted)

            release.countDown()
            assertTrue(done.await(5, TimeUnit.SECONDS))

            // Drain executor so inFlight is guaranteed cleared, then queue a checkpoint behind a
            // blocker and flip active=false before it executes.
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertFalse(inFlight.get())

            val block = CountDownLatch(1)
            val active = AtomicBoolean(true)
            executor.execute { block.await(5, TimeUnit.SECONDS) }
            val thirdAccepted = WatchGlowSessionIo.submitCheckpoint(
                executor = executor,
                inFlight = inFlight,
                isActive = { active.get() },
                checkpoint = { runCount.incrementAndGet() },
                postToMain = { it() },
                onFailure = { error("unexpected checkpoint failure") },
            )
            assertTrue(thirdAccepted)
            active.set(false)
            block.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)

            assertEquals(1, runCount.get())
            assertFalse(inFlight.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun finishAndSealRunSeriallyAndFinishFailureSkipsSealWhileReleasingAndEnqueuing() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val callerThread = Thread.currentThread().id
            val events = mutableListOf<String>()
            val finishDone = CountDownLatch(1)

            // 1. Success path: finish -> seal -> release(true) -> enqueue, all off caller thread.
            WatchGlowSessionIo.submitFinishAndSeal(
                executor = executor,
                finish = {
                    assertNotEquals(callerThread, Thread.currentThread().id)
                    events += "finish"
                },
                seal = { events += "seal" },
                onError = { events += "error" },
                onRelease = { ok -> events += "release:$ok" },
                onEnqueue = {
                    events += "enqueue"
                    finishDone.countDown()
                },
            )
            assertTrue(finishDone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("finish", "seal", "release:true", "enqueue"), events)

            // 2. finish() failure skips seal(), reports error once, releases(false), and enqueues.
            events.clear()
            val failDone = CountDownLatch(1)
            WatchGlowSessionIo.submitFinishAndSeal(
                executor = executor,
                finish = {
                    events += "finish_throw"
                    throw IllegalStateException("disk full")
                },
                seal = { events += "seal_should_not_run" },
                onError = { events += "error" },
                onRelease = { ok -> events += "release:$ok" },
                onEnqueue = {
                    events += "enqueue"
                    failDone.countDown()
                },
            )
            assertTrue(failDone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("finish_throw", "error", "release:false", "enqueue"), events)

            // 3. finish() success + seal() failure reports error once, releases(false), and enqueues.
            events.clear()
            val sealFailDone = CountDownLatch(1)
            WatchGlowSessionIo.submitFinishAndSeal(
                executor = executor,
                finish = { events += "finish" },
                seal = {
                    events += "seal_throw"
                    throw IllegalStateException("seal io")
                },
                onError = { events += "error" },
                onRelease = { ok -> events += "release:$ok" },
                onEnqueue = {
                    events += "enqueue"
                    sealFailDone.countDown()
                },
            )
            assertTrue(sealFailDone.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("finish", "seal_throw", "error", "release:false", "enqueue"), events)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun delayedCheckpointFailureFromSessionOneDoesNotCloseSessionTwo() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val session1 = Any()
            val session2 = Any()
            val activeSession = AtomicReference<Any?>(session1)
            val failureCalls = AtomicInteger(0)
            val mainQueue = CopyOnWriteArrayList<() -> Unit>()

            // Case 1: active session switches to session2 before session1's checkpoint throws.
            // Neither postToMain nor the unguarded onFailure may run.
            val started1 = CountDownLatch(1)
            val throwNow1 = CountDownLatch(1)
            WatchGlowSessionIo.submitCheckpoint(
                executor = executor,
                inFlight = AtomicBoolean(false),
                isActive = { activeSession.get() === session1 },
                checkpoint = {
                    started1.countDown()
                    assertTrue(throwNow1.await(5, TimeUnit.SECONDS))
                    throw IllegalStateException("late io failure before post")
                },
                postToMain = { block -> mainQueue += block },
                onFailure = { failureCalls.incrementAndGet() },
            )
            assertTrue(started1.await(5, TimeUnit.SECONDS))
            activeSession.set(session2)
            throwNow1.countDown()
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(0, mainQueue.size, "stale failure before postToMain must not enqueue")
            assertEquals(0, failureCalls.get(), "stale failure must not invoke unguarded onFailure")

            // Case 2: active session is still session1 when checkpoint throws (so postToMain enqueues),
            // then switches to session2 before the main thread drains the queued callback.
            activeSession.set(session1)
            val posted2 = CountDownLatch(1)
            WatchGlowSessionIo.submitCheckpoint(
                executor = executor,
                inFlight = AtomicBoolean(false),
                isActive = { activeSession.get() === session1 },
                checkpoint = { throw IllegalStateException("late io failure after post") },
                postToMain = { block ->
                    mainQueue += block
                    posted2.countDown()
                },
                onFailure = { failureCalls.incrementAndGet() },
            )
            assertTrue(posted2.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, mainQueue.size)
            activeSession.set(session2)
            mainQueue.removeAt(0).invoke()
            assertEquals(0, failureCalls.get(), "stale queued callback must not invoke unguarded onFailure")

            // Case 3 (positive control): active session stays session2 through throw and main drain ->
            // unguarded onFailure fires exactly once.
            val posted3 = CountDownLatch(1)
            WatchGlowSessionIo.submitCheckpoint(
                executor = executor,
                inFlight = AtomicBoolean(false),
                isActive = { activeSession.get() === session2 },
                checkpoint = { throw IllegalStateException("live session io failure") },
                postToMain = { block ->
                    mainQueue += block
                    posted3.countDown()
                },
                onFailure = { failureCalls.incrementAndGet() },
            )
            assertTrue(posted3.await(5, TimeUnit.SECONDS))
            executor.submit {}.get(5, TimeUnit.SECONDS)
            assertEquals(1, mainQueue.size)
            mainQueue.removeAt(0).invoke()
            assertEquals(1, failureCalls.get())
        } finally {
            executor.shutdownNow()
        }
    }
}
