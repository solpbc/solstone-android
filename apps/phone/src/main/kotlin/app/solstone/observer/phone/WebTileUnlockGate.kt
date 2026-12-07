// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

/**
 * One tile unlock at a time, completed exactly once on every exit. Main thread only. A newer unlock
 * refuses the older one; a stale completion (an older attempt's prompt finishing late) does nothing.
 */
internal class WebTileUnlockGate {
    private var pending: ((Boolean) -> Unit)? = null
    private var attempt = 0L

    val active: Boolean get() = pending != null

    /** Starts an unlock and returns its attempt. Any unlock still pending completes as refused first. */
    fun begin(done: (Boolean) -> Unit): Long {
        val older = pending
        pending = done
        attempt++
        older?.invoke(false)
        return attempt
    }

    /** The prompt for [attempt] finished. */
    fun complete(attempt: Long, ok: Boolean) {
        if (attempt != this.attempt) return
        val done = pending ?: return
        pending = null
        done(ok)
    }

    /** Invalidation, destruction or a bound: whatever is pending is refused. */
    fun cancel() {
        val done = pending ?: return
        pending = null
        done(false)
    }

    /** Whether [attempt] is the one still pending. */
    fun isPending(attempt: Long): Boolean = pending != null && attempt == this.attempt
}
