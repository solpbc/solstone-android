// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import app.solstone.observer.harness.ObserverStartMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame

class RecoveryGatedStartTest {
    /**
     * AC7 red proof: before the recovery gate, a visible start during recovery could build/start the pipeline immediately.
     */
    @Test
    fun startRequestedDuringRecoveryIsDeferredUntilRecoveryCompletes() {
        var recoveryCompleted = false
        var deferredStartPending = false
        var foregroundStarts = 0
        var foregroundStops = 0
        var builds = 0
        var starts = 0
        var stops = 0
        var active: TestPipeline? = null
        val lifecycle = IdempotentPipelineLifecycle(
            startForeground = { foregroundStarts += 1 },
            stopForeground = { foregroundStops += 1 },
            buildPipeline = { TestPipeline(++builds) },
            startPipeline = { pipeline ->
                starts += 1
                pipeline.running = true
            },
            stopPipeline = { pipeline ->
                stops += 1
                pipeline.running = false
            },
            isRunning = { it.running },
            onActiveChanged = { active = it },
            canStart = { recoveryCompleted },
            onStartDeferred = { deferredStartPending = true },
            onStartCancelled = { deferredStartPending = false },
        )

        lifecycle.start()

        assertEquals(0, foregroundStarts)
        assertEquals(0, builds)
        assertEquals(0, starts)
        assertEquals(true, deferredStartPending)
        assertNull(active)

        recoveryCompleted = true
        if (deferredStartPending) {
            deferredStartPending = false
            lifecycle.start()
        }

        val started = active
        assertEquals(1, foregroundStarts)
        assertEquals(1, builds)
        assertEquals(1, starts)
        assertEquals(1, started?.id)
        assertEquals(true, started?.running)

        lifecycle.start()

        assertSame(started, active)
        assertEquals(1, builds)
        assertEquals(1, starts)

        lifecycle.stop()

        assertEquals(1, stops)
        assertEquals(1, foregroundStops)
        assertEquals(false, started?.running)
        assertNull(active)
    }

    @Test
    fun alreadyForegroundStartIsDeferredUntilRecoveryCompletesWithoutSecondForegroundStart() {
        var recoveryCompleted = false
        var deferredStartPending = false
        var foregroundStarts = 0
        var builds = 0
        var starts = 0
        var active: TestPipeline? = null
        val lifecycle = IdempotentPipelineLifecycle(
            startForeground = { foregroundStarts += 1 },
            stopForeground = {},
            buildPipeline = { TestPipeline(++builds) },
            startPipeline = { pipeline ->
                starts += 1
                pipeline.running = true
            },
            stopPipeline = { pipeline -> pipeline.running = false },
            isRunning = { it.running },
            onActiveChanged = { active = it },
            canStart = { recoveryCompleted },
            onStartDeferred = {},
            onAlreadyForegroundStartDeferred = { deferredStartPending = true },
            onStartCancelled = {},
        )

        lifecycle.startWhenAlreadyForeground()

        assertEquals(0, foregroundStarts)
        assertEquals(0, builds)
        assertEquals(0, starts)
        assertEquals(true, deferredStartPending)

        recoveryCompleted = true
        if (deferredStartPending) {
            deferredStartPending = false
            lifecycle.startWhenAlreadyForeground()
        }

        assertEquals(0, foregroundStarts)
        assertEquals(1, builds)
        assertEquals(1, starts)
        assertEquals(true, active?.running)
    }

    /** Recovery ends on its own thread, so it can end right after a start found it unfinished. */
    @Test
    fun aStartKeptJustAsRecoveryEndsStillHappensOnce() {
        for (endsFirst in listOf(false, true)) {
            var recovered = false
            val background = mutableListOf<Runnable>()
            val started = mutableListOf<ObserverStartMode>()
            val deferred = DeferredStart(ready = { recovered }, later = { background += it }, start = { started += it })
            fun recoveryEnds() {
                recovered = true
                deferred.run()
            }
            if (endsFirst) recoveryEnds()
            deferred.defer(ObserverStartMode.ForegroundServiceStart)
            if (!endsFirst) recoveryEnds()
            background.forEach { it.run() }
            assertEquals(listOf(ObserverStartMode.ForegroundServiceStart), started, "recovery ended first: $endsFirst")
        }
    }

    /** The stop lands after another thread has taken the kept start, so there is nothing left to cancel. */
    @Test
    fun aKeptStartTheOwnerStopsAsItIsTakenUpDoesNotHappen() {
        for (stopped in listOf(false, true)) {
            var recovered = false
            var wanted = true
            var foregroundStops = 0
            var active: TestPipeline? = null
            lateinit var lifecycle: IdempotentPipelineLifecycle<TestPipeline>
            val deferred = DeferredStart(ready = { recovered }, later = { it.run() }, start = {
                if (stopped) {
                    wanted = false
                    lifecycle.stop()
                }
                lifecycle.startWhenAlreadyForeground()
            })
            lifecycle = IdempotentPipelineLifecycle(
                startForeground = {},
                stopForeground = { foregroundStops += 1 },
                buildPipeline = { TestPipeline(1) },
                startPipeline = { it.running = true },
                stopPipeline = { it.running = false },
                isRunning = { it.running },
                onActiveChanged = { active = it },
                canStart = { recovered },
                onStartDeferred = { deferred.defer(ObserverStartMode.ForegroundServiceStart) },
                onStartCancelled = { deferred.cancel() },
                isDesiredOn = { wanted },
            )

            lifecycle.startWhenAlreadyForeground()
            recovered = true
            deferred.run()

            assertEquals(!stopped, active?.running == true)
            assertEquals(if (stopped) 1 else 0, foregroundStops)
        }
    }

    @Test
    fun aKeptStartTheOwnerStoppedDoesNotHappen() {
        val started = mutableListOf<ObserverStartMode>()
        val deferred = DeferredStart(ready = { false }, later = {}, start = { started += it })
        deferred.defer(ObserverStartMode.VisibleStart)
        deferred.cancel()
        deferred.run()
        assertEquals(emptyList(), started)
    }
}

private class TestPipeline(val id: Int) {
    var running: Boolean = false
}
