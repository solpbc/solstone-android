// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal class ReconcileExecutor(
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-import-reconcile").apply { isDaemon = true }
    },
) {
    private val closed = AtomicBoolean(false)

    val isClosed: Boolean
        get() = closed.get()

    val isShutdown: Boolean
        get() = executor.isShutdown

    val isTerminated: Boolean
        get() = executor.isTerminated

    fun submit(task: () -> Unit): Boolean {
        if (closed.get()) return false
        return try {
            executor.execute {
                if (closed.get()) return@execute
                task()
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    fun close(
        graceTimeoutMs: Long = DEFAULT_GRACE_TIMEOUT_MS,
        forceTimeoutMs: Long = DEFAULT_FORCE_TIMEOUT_MS,
    ) {
        if (!closed.compareAndSet(false, true)) return
        executor.shutdown()
        var interrupted = false
        val terminated = try {
            executor.awaitTermination(graceTimeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            interrupted = true
            false
        }
        if (!terminated) {
            executor.shutdownNow()
            try {
                executor.awaitTermination(forceTimeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val DEFAULT_GRACE_TIMEOUT_MS = 2_000L
        const val DEFAULT_FORCE_TIMEOUT_MS = 500L
    }
}
