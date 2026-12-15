// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.observer.formfactor.phone.PhoneImportPaneState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoalescedRefreshWorkerTest {
    @Test
    fun firstPublishAlwaysFiresEvenForDefaultEmptyStateThenSuppressesEqualStates() {
        val current = AtomicReference(PhoneImportPaneState())
        val published = mutableListOf<PhoneImportPaneState>()
        val channel = CoalescedRefreshChannel(
            submit = { task -> task(); true },
            read = { current.get() },
            publish = { published.add(it) },
        )

        // First trigger returns default empty state: MUST publish so initial UI action bindings attach.
        channel.trigger()
        assertEquals(1, published.size)

        // Repeated identical read suppresses redundant UI post.
        channel.trigger()
        channel.trigger()
        assertEquals(1, published.size)

        // Changed state publishes once.
        val updated = PhoneImportPaneState(journalOpenable = true)
        current.set(updated)
        channel.trigger()
        assertEquals(2, published.size)
        assertEquals(updated, published.last())

        // Equal updated state suppresses again.
        channel.trigger()
        assertEquals(2, published.size)
    }

    @Test
    fun concurrentTriggersWhileReadInFlightCollapseToOneFollowUpWithoutDroppingMutation() {
        val executor = Executors.newSingleThreadExecutor()
        try {
            val reads = AtomicInteger(0)
            val state = AtomicReference("v1")
            val published = mutableListOf<String>()
            val firstReadEntered = CountDownLatch(1)
            val allowFirstReadFinish = CountDownLatch(1)
            val secondPublishDone = CountDownLatch(1)

            val channel = CoalescedRefreshChannel(
                submit = { task -> submitOnExecutor(executor, task) },
                read = {
                    val n = reads.incrementAndGet()
                    val snapshot = state.get()
                    if (n == 1) {
                        firstReadEntered.countDown()
                        assertTrue(allowFirstReadFinish.await(5, TimeUnit.SECONDS))
                    }
                    snapshot
                },
                publish = { value ->
                    synchronized(published) { published.add(value) }
                    if (value == "v2") secondPublishDone.countDown()
                },
            )

            channel.trigger()
            assertTrue(firstReadEntered.await(5, TimeUnit.SECONDS))

            // Burst of triggers while read #1 is in flight + state mutation.
            state.set("v2")
            repeat(8) { channel.trigger() }
            allowFirstReadFinish.countDown()

            assertTrue(secondPublishDone.await(5, TimeUnit.SECONDS))
            // Drain executor to ensure no extra passes queued.
            val drained = CountDownLatch(1)
            executor.execute { drained.countDown() }
            assertTrue(drained.await(5, TimeUnit.SECONDS))

            assertEquals(2, reads.get())
            assertEquals(listOf("v1", "v2"), synchronized(published) { published.toList() })
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun submitOnExecutorAfterShutdownReturnsFalseWithoutThrowing() {
        val executor = Executors.newSingleThreadExecutor()
        executor.shutdown()
        assertTrue(executor.isShutdown)
        var ran = false
        assertFalse(submitOnExecutor(executor) { ran = true })
        assertFalse(ran)

        val channel = CoalescedRefreshChannel(
            submit = { task -> submitOnExecutor(executor, task) },
            read = { "never" },
            publish = { error("must not publish") },
        )
        channel.trigger()
    }
}
