// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.camera.camera2

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class CameraOpenCoordinatorTest {
    @Test
    fun timedOutCoordinatorClosesLateOpenAndFreshCoordinatorCanOpen() {
        val closed = mutableListOf<FakeDevice>()
        val timedOut = CameraOpenCoordinator<FakeDevice> { closed += it }

        assertEquals(null, timedOut.awaitOpen(timeoutMs = 1L))
        val late = FakeDevice("late")
        timedOut.onOpened(late)

        assertEquals(listOf(late), closed)

        val fresh = CameraOpenCoordinator<FakeDevice> { closed += it }
        val next = FakeDevice("next")
        fresh.onOpened(next)

        assertSame(next, fresh.awaitOpen(timeoutMs = 1L))
        assertEquals(listOf(late), closed)
    }

    private data class FakeDevice(val id: String)

    @Test
    fun beingInterruptedClosesACameraThatOpensLater() {
        val closed = mutableListOf<FakeDevice>()
        val coordinator = CameraOpenCoordinator<FakeDevice> { closed += it }
        Thread.currentThread().interrupt()
        assertFailsWith<InterruptedException> { coordinator.awaitOpen(timeoutMs = 60_000L) }
        assertEquals(emptyList<FakeDevice>(), closed)
        val late = FakeDevice("late")
        coordinator.onOpened(late)
        assertEquals(listOf(late), closed)
    }

    @Test
    fun beingInterruptedClosesACameraThatHadJustOpened() {
        val closed = mutableListOf<FakeDevice>()
        val coordinator = CameraOpenCoordinator<FakeDevice> { closed += it }
        val opened = FakeDevice("opened")
        coordinator.onOpened(opened)
        Thread.currentThread().interrupt()
        assertFailsWith<InterruptedException> { coordinator.awaitOpen(timeoutMs = 60_000L) }
        assertEquals(listOf(opened), closed)
    }

    @Test
    fun theThreadThatHearsTheAnswerIsReleasedOnlyOnceItCame() {
        val order = mutableListOf<String>()
        fun coordinator() = CameraOpenCoordinator<FakeDevice> { order += "closed ${it.id}" }

        val late = coordinator()
        assertEquals(null, late.awaitOpen(timeoutMs = 1L))
        late.whenAnswered { order += "released" }
        assertEquals(emptyList<String>(), order)
        late.onOpened(FakeDevice("late"))
        assertEquals(listOf("closed late", "released"), order)

        order.clear()
        val refused = coordinator()
        assertEquals(null, refused.awaitOpen(timeoutMs = 1L))
        refused.whenAnswered { order += "released" }
        refused.onFailed()
        refused.onFailed()
        assertEquals(listOf("released"), order)

        order.clear()
        val ready = coordinator()
        ready.onOpened(FakeDevice("ready"))
        ready.whenAnswered { order += "released" }
        assertEquals(listOf("released"), order)
    }
}
