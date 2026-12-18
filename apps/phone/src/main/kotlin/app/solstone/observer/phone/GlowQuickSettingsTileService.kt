// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import app.solstone.core.i18n.phoneText

class GlowQuickSettingsTileService : TileService() {
    private var listening = false
    private val stateListener: () -> Unit = {
        if (listening) refreshTile()
    }

    override fun onStartListening() {
        super.onStartListening()
        listening = true
        (applicationContext as? PhoneApplication)?.addTileStateListener(stateListener)
        refreshTile()
    }

    override fun onStopListening() {
        stopObserving()
        super.onStopListening()
    }

    override fun onDestroy() {
        stopObserving()
        super.onDestroy()
    }

    private fun stopObserving() {
        listening = false
        (applicationContext as? PhoneApplication)?.removeTileStateListener(stateListener)
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        tile.label = phoneText("android.tile.glow.label")
        tile.state = if (BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30 && !AgeSignalGate.closed()) {
            Tile.STATE_INACTIVE
        } else {
            Tile.STATE_UNAVAILABLE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = null
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        if (!BuildConfig.GLOW || Build.VERSION.SDK_INT < 30 || AgeSignalGate.closed()) return
        val launch = Runnable { launchGlowRelay() }
        if (isLocked) unlockAndRun(launch) else launch.run()
    }

    private fun launchGlowRelay() {
        val intent = Intent(ACTION_SHORTCUT_OPEN_GLOW)
            .setClass(this, ShortcutDispatchActivity::class.java)
            .putExtra(EXTRA_SHORTCUT_START_TYPING, false)
            .putExtra(EXTRA_SHORTCUT_TRIGGER_SOURCE, TRIGGER_SOURCE_TILE)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
            )
        if (Build.VERSION.SDK_INT >= 34) {
            startPendingAndCollapse(intent)
        } else {
            startLegacyAndCollapse(intent)
        }
    }

    @RequiresApi(34)
    private fun startPendingAndCollapse(intent: Intent) {
        val pending = PendingIntent.getActivity(
            this,
            RELAY_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        startActivityAndCollapse(pending)
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun startLegacyAndCollapse(intent: Intent) {
        @Suppress("DEPRECATION")
        startActivityAndCollapse(intent)
    }

    companion object {
        private const val RELAY_REQUEST_CODE = 312
    }
}
