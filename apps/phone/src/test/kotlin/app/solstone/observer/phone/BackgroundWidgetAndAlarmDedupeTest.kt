// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.model.ReasonCode
import app.solstone.observer.formfactor.phone.GapWindowScheduler
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetColorRole
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetModel
import kotlinx.coroutines.Dispatchers
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class BackgroundWidgetAndAlarmDedupeTest {
    @Test
    fun deduplicatingGapWindowSchedulerSuppressesRepeatsRetriesFailuresAndResets() {
        val calls = mutableListOf<Long?>()
        var shouldThrow = false
        val scheduler = DeduplicatingGapWindowScheduler(
            GapWindowScheduler { target ->
                if (shouldThrow) throw IllegalStateException("transient alarm error")
                calls.add(target)
            },
        )

        // First null always delegates once to clear any stale process alarm; repeats suppress.
        scheduler.schedule(null)
        scheduler.schedule(null)
        scheduler.schedule(null)
        assertEquals(listOf<Long?>(null), calls)

        // New timestamp delegates once; repeats suppress.
        scheduler.schedule(1_000_000L)
        scheduler.schedule(1_000_000L)
        assertEquals(listOf<Long?>(null, 1_000_000L), calls)

        // Transient failure must NOT cache the failed target.
        shouldThrow = true
        assertFailsWith<IllegalStateException> { scheduler.schedule(2_000_000L) }
        shouldThrow = false
        scheduler.schedule(2_000_000L)
        scheduler.schedule(2_000_000L)
        assertEquals(listOf<Long?>(null, 1_000_000L, 2_000_000L), calls)

        // Switching back to null delegates once.
        scheduler.schedule(null)
        scheduler.schedule(null)
        assertEquals(listOf<Long?>(null, 1_000_000L, 2_000_000L, null), calls)

        // Reset forces next identical target to delegate again.
        scheduler.reset()
        scheduler.schedule(null)
        assertEquals(listOf<Long?>(null, 1_000_000L, 2_000_000L, null, null), calls)
    }

    @Test
    fun widgetCoordinatorDeduplicatesIdenticalModelsAndRetriesTransientFailures() {
        val updates = AtomicInteger(0)
        val failNext = AtomicBoolean(false)
        val reportedFailures = mutableListOf<Throwable>()
        val coordinator = PhoneWidgetCoordinator(
            updater = {
                if (failNext.compareAndSet(true, false)) {
                    throw IllegalStateException("glance ipc failure")
                }
                updates.incrementAndGet()
            },
            dispatcher = Dispatchers.Unconfined,
            onUpdateFailure = { reportedFailures.add(it) },
        )

        val modelA = PhoneObserverWidgetModel(
            audioChecked = false,
            audioWishOn = false,
            stateWord = "off",
            needsAttention = false,
            reason = ReasonCode.NONE,
            awaitingMarkConfirmation = false,
            pendingCount = 0,
            syncText = null,
            colors = setOf(PhoneObserverWidgetColorRole.SURFACE),
        )
        val modelB = modelA.copy(audioChecked = true, audioWishOn = true, stateWord = "on")

        // First push runs; repeated identical model skips.
        coordinator.refreshAndUpdateIfChanged { modelA }
        coordinator.refreshAndUpdateIfChanged { modelA }
        coordinator.refreshAndUpdateIfChanged { modelA }
        assertEquals(1, updates.get())

        // Unconditional refreshAndUpdateAll(B) updates cached baseline so returning to A pushes again.
        coordinator.refreshAndUpdateAll { modelB }
        assertEquals(2, updates.get())
        coordinator.refreshAndUpdateIfChanged { modelB }
        assertEquals(2, updates.get())
        coordinator.refreshAndUpdateIfChanged { modelA }
        assertEquals(3, updates.get())

        // Transient failure on modelB must be caught/reported without escaping and must NOT cache modelB.
        failNext.set(true)
        coordinator.refreshAndUpdateIfChanged { modelB }
        assertEquals(3, updates.get())
        assertEquals(1, reportedFailures.size)
        assertEquals("glance ipc failure", reportedFailures.single().message)
        coordinator.refreshAndUpdateIfChanged { modelB }
        assertEquals(4, updates.get())
        coordinator.refreshAndUpdateIfChanged { modelB }
        assertEquals(4, updates.get())

        // Unconditional updateAll() invalidates cache so next identical model pushes again.
        coordinator.updateAll()
        assertEquals(5, updates.get())
        coordinator.refreshAndUpdateIfChanged { modelB }
        assertEquals(6, updates.get())

        // Reset dedupe forces next identical model to update.
        coordinator.resetDedupe()
        coordinator.refreshAndUpdateIfChanged { modelB }
        assertEquals(7, updates.get())
    }
}
