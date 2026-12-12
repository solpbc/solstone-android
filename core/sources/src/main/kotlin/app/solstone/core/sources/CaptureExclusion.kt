// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.sources

import java.io.Closeable
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One process owns both the continuous sensors and foreground phone inputs.
 * Admit a private session only after all previous sensor calls have returned.
 * A retiring worker keeps its lease even if the service's bounded join expired.
 */
class CaptureExclusion {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var active = 0
    @Volatile var held = false
        private set

    private fun once(release: () -> Unit): Closeable {
        val closed = AtomicBoolean()
        return Closeable { if (closed.compareAndSet(false, true)) lock.withLock { release(); changed.signalAll() } }
    }

    fun ordinary(): Closeable? = lock.withLock {
        if (held) return null
        active++
        once { active-- }
    }

    fun reserve(timeoutMs: Long): Closeable? = lock.withLock {
        if (held) return null
        held = true
        val lease = once { held = false }
        var admitted = false
        try {
            var remaining = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (active != 0 && remaining > 0) remaining = changed.awaitNanos(remaining)
            admitted = active == 0
            if (admitted) lease else null
        } finally {
            if (!admitted) lease.close()
        }
    }

    companion object {
        val phone = CaptureExclusion()
    }
}
