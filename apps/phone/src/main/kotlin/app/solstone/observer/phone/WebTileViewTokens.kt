// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

/**
 * Which session the tile view shows. The view holds the newest token it received; a revoke or a
 * refused attach finishes it only when it names that token. The caller defers that decision past the
 * current lifecycle pass: a stopped `singleTask` activity gets `onStart` before `onNewIntent`, so a
 * check of the old token must not finish a view whose new token is about to arrive.
 */
internal class WebTileViewTokens {
    /** Read off the main thread by the view's open loop. */
    @Volatile var current: String? = null
        private set

    /** A token arrived by intent. True when it is new, so the view attaches to it. */
    fun receive(token: String): Boolean {
        if (token == current) return false
        current = token
        return true
    }

    /** The view switched to a notice: no session is shown. */
    fun clear() {
        current = null
    }

    // Overlapping activity workers can attach to the same token during recreation. Serialize
    // registration off the UI thread so an older Binder call cannot overtake the replacement.
    fun registerSink(token: String, install: () -> Unit): Boolean = synchronized(sinkLock) {
        if (token != current) return false
        install()
        true
    }

    /** Reload keeps the token and remote, but replaces the host. */
    fun rendererGone(failed: Any, mounted: Any?, end: () -> Unit) {
        if (current == null || mounted !== failed) return
        clear()
        end()
    }

    private companion object {
        val sinkLock = Any()
    }

    /** A deferred revoke or refusal for [token]: act only if it is still the newest. */
    fun shouldEnd(token: String): Boolean = token == current
}
