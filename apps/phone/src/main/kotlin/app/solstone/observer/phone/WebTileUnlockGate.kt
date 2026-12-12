// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

/**
 * One tile unlock at a time, completed exactly once on every exit. Main thread only. A newer unlock
 * refuses the older one; a stale completion (an older attempt's prompt finishing late) does nothing.
 */
internal class WebTileUnlockGate {
    private class Pending(val valid: () -> Boolean, val done: (Boolean) -> Unit)
    private var pending: Pending? = null
    private var attempt = 0L

    val active: Boolean get() = pending != null

    /** Starts an unlock and returns its attempt. Any unlock still pending completes as refused first. */
    fun begin(done: (Boolean) -> Unit, valid: () -> Boolean = { true }): Long {
        val older = pending
        pending = Pending(valid, done)
        val mine = ++attempt
        older?.done?.invoke(false)
        return mine
    }

    /** Recheck before showing a prompt, including after a deferred resume or credential fallback. */
    fun mayPrompt(attempt: Long): Boolean {
        val live = pending ?: return false
        if (attempt != this.attempt) return false
        if (live.valid()) return true
        complete(attempt, false)
        return false
    }

    /** The prompt for [attempt] finished. */
    fun complete(attempt: Long, ok: Boolean) {
        if (attempt != this.attempt) return
        val done = pending?.done ?: return
        pending = null
        done(ok)
    }

    /** Invalidation, destruction or a bound: whatever is pending is refused. */
    fun cancel() {
        val done = pending?.done ?: return
        pending = null
        done(false)
    }

    /** Whether [attempt] is the one still pending. */
    fun isPending(attempt: Long): Boolean = pending != null && attempt == this.attempt
}
