// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/** The owner process's tile sessions, wired to Android. Created on first use in the app process only. */
internal fun phoneWebTiles(app: PhoneApplication): WebTileSessions {
    val main = Handler(Looper.getMainLooper())
    val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-web-tiles").apply { isDaemon = true }
    }
    val verifyWorker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-web-tiles-verify").apply { isDaemon = true }
    }
    fun start(intent: Intent) {
        app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    val effects = object : WebTileEffects {
        override fun startView(token: String) = startView(token, fromDashboard = false)

        override fun startView(token: String, fromDashboard: Boolean) =
            start(
                Intent(app, WebTileActivity::class.java)
                    .putExtra(WebTileActivity.EXTRA_TOKEN, token)
                    .putExtra(WebTileActivity.EXTRA_FROM_DASHBOARD, fromDashboard),
            )

        override fun showNotice(notice: WebTileNotice) =
            start(Intent(app, WebTileActivity::class.java).putExtra(WebTileActivity.EXTRA_NOTICE, notice.wire))

        override fun startShellHandoff() =
            start(Intent(app, PhoneShellActivity::class.java).setAction(PhoneShellActivity.ACTION_TILE_HANDOFF))

        override fun unpin(tileId: String, done: (TileUnpinResult) -> Unit) = app.tilePins.unpin(tileId, done)

        override fun setTileVisible(visible: Boolean) = app.tilePins.setTileOpen(visible)

        override fun refreshStatus() = app.tilePins.refresh()

        override fun schedule(delayMs: Long, task: () -> Unit): () -> Unit {
            val runnable = Runnable(task)
            main.postDelayed(runnable, delayMs)
            return { main.removeCallbacks(runnable) }
        }
    }
    val sessions = WebTileSessions(
        connect = phoneTilesConnect(app),
        cacheDir = app.cacheDir.resolve("web-tiles"),
        effects = effects,
        worker = worker,
        verifyWorker = verifyWorker,
        // Monotonic, so setting the clock back can't stretch the idle close.
        clock = android.os.SystemClock::elapsedRealtime,
        log = { PhoneDiagLog.appendRaw("tiles: $it") },
    )
    app.tilePins.freshListener = sessions::onFresh
    // The app's own screen-off signal, for the process's lifetime: a destroyed shell can't take it away.
    ContextCompat.registerReceiver(
        app,
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == Intent.ACTION_SCREEN_OFF) sessions.onLock()
            }
        },
        IntentFilter(Intent.ACTION_SCREEN_OFF),
        ContextCompat.RECEIVER_NOT_EXPORTED,
    )
    return sessions
}
