// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Coalesces bursts of background refresh triggers on a single-threaded [executor] so concurrent
 * callers collapse to at most one follow-up pass without dropping mutations that arrive while a
 * read is in flight. Tracks [lastPublished] exclusively on the executor thread and always publishes
 * the first non-null result so initial UI wiring (e.g. action bindings) is never skipped.
 */
internal class CoalescedRefreshChannel<T>(
    private val submit: (() -> Unit) -> Boolean,
    private val read: () -> T?,
    private val publish: (T) -> Unit,
) {
    private val inFlight = AtomicBoolean(false)
    private val pendingAgain = AtomicBoolean(false)
    private var hasPublished = false
    private var lastPublished: T? = null

    fun trigger() {
        // Dekker ordering: mark pending BEFORE attempting CAS so a concurrent worker exiting the
        // loop always observes pendingAgain == true or yields ownership cleanly without missed wakes.
        pendingAgain.set(true)
        if (!inFlight.compareAndSet(false, true)) return
        val accepted = submit {
            try {
                while (pendingAgain.getAndSet(false)) {
                    val next = runCatching { read() }.getOrNull()
                    if (next != null && (!hasPublished || next != lastPublished)) {
                        hasPublished = true
                        lastPublished = next
                        publish(next)
                    }
                }
            } finally {
                inFlight.set(false)
                if (pendingAgain.get()) {
                    trigger()
                }
            }
        }
        if (!accepted) {
            pendingAgain.set(false)
            inFlight.set(false)
        }
    }
}

internal fun submitOnExecutor(executor: ExecutorService, task: () -> Unit): Boolean =
    try {
        executor.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }
