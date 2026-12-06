// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
//
// Non-exported Activity that runs in the dedicated `:tile` process.

package app.solstone.platform.tilehost

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout

/**
 * Reusable non-exported Activity intended to run in `android:process=":tile"`
 * with `<deny-permission android:name="android.permission.INTERNET"/>`.
 * Production callers pass a same-UID `OwnerTileSessionBinder` via Bundle extra
 * `EXTRA_SESSION_BINDER` and verified package payload via their chosen IPC path.
 */
open class SolstoneTileActivity : Activity() {
    protected var host: SolstoneTileHost? = null
    protected lateinit var rootContainer: FrameLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rootContainer = FrameLayout(this)
        setContentView(rootContainer)
    }

    protected fun mountHost(newHost: SolstoneTileHost) {
        host?.close()
        host = newHost
        rootContainer.removeAllViews()
        rootContainer.addView(
            newHost.webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    override fun onDestroy() {
        host?.close()
        host = null
        super.onDestroy()
    }

    companion object {
        const val EXTRA_SESSION_BINDER = "app.solstone.platform.tilehost.SESSION_BINDER"
    }
}
