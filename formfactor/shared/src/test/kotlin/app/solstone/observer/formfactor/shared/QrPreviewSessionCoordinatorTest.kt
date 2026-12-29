// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.shared

import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QrPreviewSessionCoordinatorTest {
    private class FakeWorker(val id: Int) {
        var acceptPosts = true
        var acceptDelayedPosts = true
        var quitCalls = 0
        var onThread = false
        val posted = ArrayDeque<Runnable>()
        val delayed = ArrayDeque<Pair<Long, Runnable>>()

        fun drainPosted() {
            while (posted.isNotEmpty()) {
                val next = posted.removeFirst()
                val prev = onThread
                onThread = true
                try {
                    next.run()
                } finally {
                    onThread = prev
                }
            }
        }

        fun fireNextDelayed() {
            val (_, task) = delayed.removeFirst()
            val prev = onThread
            onThread = true
            try {
                task.run()
            } finally {
                onThread = prev
            }
        }
    }

    private class FakeResources(val id: Int) {
        val releaseCalls = AtomicInteger(0)
        var onRelease: () -> Unit = {}

        fun release() {
            releaseCalls.incrementAndGet()
            onRelease()
        }
    }

    private class FakeTokenAuthority {
        private var next = 0L
        var active: Long? = null
        val endedTokens = CopyOnWriteArrayList<Long>()

        @Synchronized
        fun begin(replacingToken: Long?): Long? {
            if (active != null) {
                if (replacingToken == null || replacingToken != active) return null
            }
            val token = ++next
            active = token
            return token
        }

        @Synchronized
        fun end(token: Long) {
            endedTokens += token
            if (active == token) {
                active = null
            }
        }
    }

    private fun newCoordinator(
        tokens: FakeTokenAuthority = FakeTokenAuthority(),
        priorReleaseTimeoutMs: Long = 2_000L,
        openWatchdogTimeoutMs: Long = 2_000L,
    ): QrPreviewSessionCoordinator<FakeWorker, FakeResources> = QrPreviewSessionCoordinator(
        beginScanToken = tokens::begin,
        endScanToken = tokens::end,
        isOnWorkerThread = { it.onThread },
        postToWorker = { worker, runnable ->
            if (!worker.acceptPosts) {
                false
            } else {
                worker.posted.addLast(runnable)
                true
            }
        },
        postDelayedToWorker = { worker, delayMs, runnable ->
            if (!worker.acceptDelayedPosts) {
                false
            } else {
                worker.delayed.addLast(delayMs to runnable)
                true
            }
        },
        releaseResources = { it.release() },
        quitWorker = { it.quitCalls += 1 },
        priorReleaseTimeoutMs = priorReleaseTimeoutMs,
        openWatchdogTimeoutMs = openWatchdogTimeoutMs,
    )

    @Test
    fun staleReleaseAfterReattachCannotCloseOrReleaseReplacementSession() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens)

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        val session2 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(2) }, { FakeResources(2) }))

        assertNotEquals(session1.generation, session2.generation)
        assertTrue(session1.isClosed())
        assertFalse(session2.isClosed())
        assertSame(session2, coordinator.currentOrNull())
        assertEquals(session2.scanToken, tokens.active)

        // Execute session 1's queued release runnable AFTER session 2 is already active.
        session1.worker.drainPosted()

        assertEquals(1, session1.resources.releaseCalls.get())
        assertEquals(1, session1.worker.quitCalls)
        // Token stays held by the coordinator while session 2 is still unreleased.
        assertTrue(tokens.endedTokens.isEmpty())

        // Session 2 and its token/resources/worker are untouched.
        assertFalse(session2.isClosed())
        assertSame(session2, coordinator.currentOrNull())
        assertEquals(0, session2.resources.releaseCalls.get())
        assertEquals(0, session2.worker.quitCalls)
        assertEquals(session2.scanToken, tokens.active)

        coordinator.closeCurrentSession()
        session2.worker.drainPosted()
        assertNull(tokens.active)
        assertEquals(listOf(session2.scanToken), tokens.endedTokens)
        assertEquals(1, session2.resources.releaseCalls.get())
        assertEquals(1, session2.worker.quitCalls)
    }

    @Test
    fun awaitPriorReleaseSerializesHardwareOpenAbortsOnCloseAndFailsClosedOnTimeout() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens)
        val events = CopyOnWriteArrayList<String>()

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        session1.resources.onRelease = { events += "s1-release" }
        val session2 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(2) }, { FakeResources(2) }))

        val thread2Started = CountDownLatch(1)
        val thread2Done = CountDownLatch(1)
        val proceeded = AtomicBoolean(false)
        val opener = Thread {
            thread2Started.countDown()
            proceeded.set(
                coordinator.awaitPriorReleaseAndRun(session2) {
                    events += "s2-open"
                },
            )
            thread2Done.countDown()
        }
        opener.start()
        assertTrue(thread2Started.await(5, TimeUnit.SECONDS))
        // Session 2 cannot open while session 1's hardware release has not completed.
        assertFalse(thread2Done.await(50, TimeUnit.MILLISECONDS))
        assertTrue(events.isEmpty())

        session1.worker.drainPosted()
        assertTrue(thread2Done.await(5, TimeUnit.SECONDS))
        opener.join(5_000L)
        assertTrue(proceeded.get())
        assertEquals(listOf("s1-release", "s2-open"), events)

        // Part B: closing session 3 while waiting aborts without opening.
        val session3 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(3) }, { FakeResources(3) }))
        val opened3 = AtomicBoolean(false)
        val done3 = CountDownLatch(1)
        val result3 = AtomicBoolean(true)
        val opener3 = Thread {
            result3.set(coordinator.awaitPriorReleaseAndRun(session3) { opened3.set(true) })
            done3.countDown()
        }
        opener3.start()
        assertFalse(done3.await(40, TimeUnit.MILLISECONDS))
        coordinator.closeSession(session3)
        session2.worker.drainPosted()
        assertTrue(done3.await(5, TimeUnit.SECONDS))
        opener3.join(5_000L)
        assertFalse(result3.get())
        assertFalse(opened3.get())
        session3.worker.drainPosted()

        // Part C: timeout fails closed without invoking openAction.
        val session4 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(4) }, { FakeResources(4) }))
        val session5 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(5) }, { FakeResources(5) }))
        val opened5 = AtomicBoolean(false)
        val result5 = coordinator.awaitPriorReleaseAndRun(session5, timeoutMs = 40L) {
            opened5.set(true)
        }
        assertFalse(result5)
        assertFalse(opened5.get())

        session4.worker.drainPosted()
        coordinator.closeSession(session5)
        session5.worker.drainPosted()
    }

    @Test
    fun openInFlightCloseHoldsWorkerAndTokenUntilCompleteOpenThenReleasesOnce() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens, openWatchdogTimeoutMs = 1_500L)
        val events = CopyOnWriteArrayList<String>()

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        coordinator.beginOpen(session1)
        val session2 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(2) }, { FakeResources(2) }))

        // Run session 1's initial release while openCamera is still in flight.
        session1.worker.drainPosted()
        assertEquals(0, session1.worker.quitCalls, "worker must stay alive while async open is in flight")
        assertTrue(tokens.endedTokens.isEmpty(), "scan token must stay held until async open settles")
        assertEquals(1, session1.worker.delayed.size)
        assertEquals(1_500L, session1.worker.delayed.first().first)

        val session2Done = CountDownLatch(1)
        val session2Proceeded = AtomicBoolean(false)
        val thread2 = Thread {
            session2Proceeded.set(
                coordinator.awaitPriorReleaseAndRun(session2) {
                    events += "s2-open"
                },
            )
            session2Done.countDown()
        }
        thread2.start()
        assertFalse(session2Done.await(50, TimeUnit.MILLISECONDS))

        // Late onOpened arrives on worker 1: guardOpenedResource closes the late handle, completeOpen finishes teardown.
        var lateClosed = false
        var lateAttached = false
        session1.worker.onThread = true
        try {
            val attached = coordinator.guardOpenedResource(
                session = session1,
                resource = "late-camera-device",
                closeResource = { lateClosed = true; events += "s1-late-close" },
                attachResource = { lateAttached = true },
            )
            assertFalse(attached)
            assertTrue(lateClosed)
            assertFalse(lateAttached)
            coordinator.completeOpen(session1)
        } finally {
            session1.worker.onThread = false
        }

        assertEquals(1, session1.worker.quitCalls)
        assertTrue(tokens.endedTokens.isEmpty(), "token stays held while session 2 is active")
        assertTrue(session2Done.await(5, TimeUnit.SECONDS))
        thread2.join(5_000L)
        assertTrue(session2Proceeded.get())
        assertEquals(listOf("s1-late-close", "s2-open"), events)

        // Firing the stale armed watchdog afterward is a no-op.
        session1.worker.fireNextDelayed()
        assertEquals(1, session1.worker.quitCalls)
        assertTrue(tokens.endedTokens.isEmpty())

        coordinator.closeSession(session2)
        session2.worker.drainPosted()
        assertEquals(listOf(session2.scanToken), tokens.endedTokens)
        assertNull(tokens.active)
    }

    @Test
    fun replacementSessionClosingWhilePriorIsOpenInFlightKeepsTokenHeldAndBlocksThirdSession() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens, openWatchdogTimeoutMs = 1_500L)
        val events = CopyOnWriteArrayList<String>()

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        coordinator.beginOpen(session1)
        val session2 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(2) }, { FakeResources(2) }))

        // Session 1's release defers because openCamera is still in flight.
        session1.worker.drainPosted()
        assertEquals(0, session1.worker.quitCalls)

        // Session 2 closes and finishes releasing BEFORE session 1 settles.
        coordinator.closeSession(session2)
        session2.worker.drainPosted()
        assertEquals(1, session2.worker.quitCalls)
        assertEquals(session2.scanToken, tokens.active, "cameraLock token must stay held while session 1 is unreleased")
        assertTrue(tokens.endedTokens.isEmpty())

        // Session 3 re-attaches and MUST still await session 1 before opening hardware.
        val session3 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(3) }, { FakeResources(3) }))
        val session3Done = CountDownLatch(1)
        val session3Proceeded = AtomicBoolean(false)
        val thread3 = Thread {
            session3Proceeded.set(
                coordinator.awaitPriorReleaseAndRun(session3) {
                    events += "s3-open"
                },
            )
            session3Done.countDown()
        }
        thread3.start()
        assertFalse(session3Done.await(50, TimeUnit.MILLISECONDS))
        assertTrue(events.isEmpty())

        // Session 1 finally settles -> unblocks session 3 without releasing cameraLock early.
        session1.worker.onThread = true
        try {
            events += "s1-settled"
            coordinator.completeOpen(session1)
        } finally {
            session1.worker.onThread = false
        }
        assertTrue(session3Done.await(5, TimeUnit.SECONDS))
        thread3.join(5_000L)
        assertTrue(session3Proceeded.get())
        assertEquals(listOf("s1-settled", "s3-open"), events)
        assertEquals(session3.scanToken, tokens.active)
        assertTrue(tokens.endedTokens.isEmpty())

        coordinator.closeSession(session3)
        session3.worker.drainPosted()
        assertNull(tokens.active)
        assertEquals(listOf(session3.scanToken), tokens.endedTokens)
    }

    @Test
    fun replacementCreationFailureWhilePriorIsReleasingKeepsTokenHeldUntilPriorFinishes() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens)

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        val worker2 = AtomicReference<FakeWorker?>()
        assertFailsWith<IllegalStateException> {
            coordinator.openSurfaceSession(
                createWorker = { FakeWorker(2).also { worker2.set(it) } },
                createResources = { error("resource setup failed") },
            )
        }
        assertNull(coordinator.currentOrNull())
        assertEquals(1, worker2.get()?.quitCalls)
        // Session 1 has not finished releasing yet, so cameraLock token MUST remain held.
        assertNotNull(tokens.active)
        assertTrue(tokens.endedTokens.isEmpty())

        // Once session 1 finishes releasing, the active token is released strictly once.
        val expectedToken = tokens.active
        session1.worker.drainPosted()
        assertNull(tokens.active)
        assertEquals(listOf(expectedToken), tokens.endedTokens)
    }

    @Test
    fun priorReleasingConcurrentlyDuringReplacementOpenPreservesTokenOnSuccessAndReleasesOnThrow() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens)

        // Case A: session 1 finishes releasing while session 2 is inside createWorker(), and session 2 succeeds.
        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        val session2 = assertNotNull(
            coordinator.openSurfaceSession(
                createWorker = {
                    session1.worker.drainPosted()
                    assertNotNull(tokens.active, "token must stay held while replacement open is in progress")
                    assertTrue(tokens.endedTokens.isEmpty())
                    FakeWorker(2)
                },
                createResources = { FakeResources(2) },
            ),
        )
        assertEquals(session2.scanToken, tokens.active)
        assertTrue(tokens.endedTokens.isEmpty())
        coordinator.closeCurrentSession()
        session2.worker.drainPosted()
        assertNull(tokens.active)
        assertEquals(listOf(session2.scanToken), tokens.endedTokens)

        // Case B: session 3 finishes releasing while session 4 is inside createWorker(), and session 4 throws.
        val session3 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(3) }, { FakeResources(3) }))
        assertFailsWith<IllegalStateException> {
            coordinator.openSurfaceSession(
                createWorker = {
                    session3.worker.drainPosted()
                    assertNotNull(tokens.active)
                    error("worker start failed after prior drained")
                },
                createResources = { FakeResources(4) },
            )
        }
        assertNull(tokens.active)
        assertEquals(2, tokens.endedTokens.size)
    }

    @Test
    fun openInFlightWatchdogFinishesTeardownWhenCallbackNeverArrives() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens, openWatchdogTimeoutMs = 500L)

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        coordinator.beginOpen(session1)
        coordinator.closeCurrentSession()

        session1.worker.drainPosted()
        assertEquals(0, session1.worker.quitCalls)
        assertTrue(tokens.endedTokens.isEmpty())
        assertEquals(1, session1.worker.delayed.size)

        // Watchdog fires after open never settled.
        session1.worker.fireNextDelayed()
        assertEquals(1, session1.worker.quitCalls)
        assertEquals(listOf(session1.scanToken), tokens.endedTokens)
        assertNull(tokens.active)
    }

    @Test
    fun openSurfaceSessionRollsBackTokenAndWorkerWhenCreationThrows() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens)

        assertFailsWith<IllegalStateException> {
            coordinator.openSurfaceSession(
                createWorker = { error("worker start failed") },
                createResources = { FakeResources(1) },
            )
        }
        assertNull(coordinator.currentOrNull())
        assertNull(tokens.active)
        assertEquals(1, tokens.endedTokens.size)

        val createdWorker = AtomicReference<FakeWorker?>()
        assertFailsWith<IllegalStateException> {
            coordinator.openSurfaceSession(
                createWorker = { FakeWorker(2).also { createdWorker.set(it) } },
                createResources = { error("resource setup failed") },
            )
        }
        assertNull(coordinator.currentOrNull())
        assertNull(tokens.active)
        assertEquals(1, createdWorker.get()?.quitCalls)
        assertEquals(2, tokens.endedTokens.size)
    }

    @Test
    fun duplicateClosesBeforeAndAfterReleaseRunStrictlyOnceAndDeadWorkerFallsBackInline() {
        val tokens = FakeTokenAuthority()
        val coordinator = newCoordinator(tokens)

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        coordinator.closeCurrentSession()
        coordinator.closeSession(session1)
        coordinator.closeSession(session1)
        session1.worker.drainPosted()

        assertEquals(1, session1.resources.releaseCalls.get())
        assertEquals(1, session1.worker.quitCalls)
        assertEquals(listOf(session1.scanToken), tokens.endedTokens)

        // Post-release duplicate closeSession must be a pure no-op without re-posting or pinning session1.
        coordinator.closeSession(session1)
        assertTrue(session1.worker.posted.isEmpty())
        assertEquals(1, session1.resources.releaseCalls.get())
        assertEquals(1, session1.worker.quitCalls)
        assertEquals(listOf(session1.scanToken), tokens.endedTokens)

        // Dead worker (postToWorker returns false) must clean up inline and unblock the next session.
        val session2 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(2) }, { FakeResources(2) }))
        assertTrue(session2.priorReleases.isEmpty(), "already-released session1 must not be re-pinned")
        session2.worker.acceptPosts = false
        coordinator.closeCurrentSession()

        assertEquals(1, session2.resources.releaseCalls.get())
        assertEquals(1, session2.worker.quitCalls)
        assertEquals(listOf(session1.scanToken, session2.scanToken), tokens.endedTokens)
        assertNull(tokens.active)

        val session3 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(3) }, { FakeResources(3) }))
        var opened3 = false
        assertTrue(coordinator.awaitPriorReleaseAndRun(session3) { opened3 = true })
        assertTrue(opened3)
        coordinator.closeCurrentSession()
        session3.worker.drainPosted()
    }

    @Test
    fun tryDispatchDecodeResetsFlagOnRejectedPostAndLegacyFrameGuardRejectsInvalidFrames() {
        val coordinator = newCoordinator()
        val session = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))

        assertTrue(coordinator.canDispatchLegacyFrame(session, cameraMatches = true, bufferWidth = 640, bufferHeight = 480))
        assertFalse(coordinator.canDispatchLegacyFrame(session, cameraMatches = false, bufferWidth = 640, bufferHeight = 480))
        assertFalse(coordinator.canDispatchLegacyFrame(session, cameraMatches = true, bufferWidth = 0, bufferHeight = 480))
        assertFalse(coordinator.canDispatchLegacyFrame(session, cameraMatches = true, bufferWidth = 640, bufferHeight = 0))

        // Failed post must immediately reset decoding so frames never wedge permanently.
        session.worker.acceptPosts = false
        assertFalse(coordinator.tryDispatchDecode(session) { error("must not run") })
        assertFalse(session.decoding.get())

        // Accepted post holds decoding until task finishes.
        session.worker.acceptPosts = true
        var decodeRuns = 0
        assertTrue(coordinator.tryDispatchDecode(session) { decodeRuns += 1 })
        assertTrue(session.decoding.get())
        assertFalse(coordinator.tryDispatchDecode(session) { decodeRuns += 1 })
        session.worker.drainPosted()
        assertEquals(1, decodeRuns)
        assertFalse(session.decoding.get())

        // Closed session rejects decode dispatch and legacy frames.
        coordinator.closeCurrentSession()
        assertFalse(coordinator.canDispatchLegacyFrame(session, cameraMatches = true, bufferWidth = 640, bufferHeight = 480))
        assertFalse(coordinator.tryDispatchDecode(session) { decodeRuns += 1 })
        assertFalse(session.decoding.get())
        session.worker.drainPosted()
    }

    @Test
    fun shouldDeliverStatusAlwaysDeliversTestSessionAndFiltersStaleLookingOrSupersededMessages() {
        val coordinator = newCoordinator()

        assertTrue(coordinator.shouldDeliverStatus(session = null, isLookingMessage = false))

        val session1 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(1) }, { FakeResources(1) }))
        // Dedicated test-decode path (session == null) delivers even while a live surface session exists.
        assertTrue(coordinator.shouldDeliverStatus(session = null, isLookingMessage = false))
        assertTrue(coordinator.shouldDeliverStatus(session1, isLookingMessage = true))
        assertTrue(coordinator.shouldDeliverStatus(session1, isLookingMessage = false))

        // After closing session 1 with no replacement, stale LOOKING is suppressed but terminal status still delivers.
        coordinator.closeCurrentSession()
        assertFalse(coordinator.shouldDeliverStatus(session1, isLookingMessage = true))
        assertTrue(coordinator.shouldDeliverStatus(session1, isLookingMessage = false))
        session1.worker.drainPosted()

        // Once superseded by session 2, session 1's messages are suppressed while session 2 and test messages deliver.
        val session2 = assertNotNull(coordinator.openSurfaceSession({ FakeWorker(2) }, { FakeResources(2) }))
        assertFalse(coordinator.shouldDeliverStatus(session1, isLookingMessage = true))
        assertFalse(coordinator.shouldDeliverStatus(session1, isLookingMessage = false))
        assertTrue(coordinator.shouldDeliverStatus(session2, isLookingMessage = true))
        assertTrue(coordinator.shouldDeliverStatus(session2, isLookingMessage = false))
        assertTrue(coordinator.shouldDeliverStatus(session = null, isLookingMessage = false))

        coordinator.closeCurrentSession()
        session2.worker.drainPosted()
    }
}
