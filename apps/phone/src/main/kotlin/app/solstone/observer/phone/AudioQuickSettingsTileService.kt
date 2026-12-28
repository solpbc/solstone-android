// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.SourceState
import app.solstone.observer.formfactor.phone.sourceStateCopy
import app.solstone.platform.fgs.ObserverForegroundService

class AudioQuickSettingsTileService : TileService() {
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

    override fun onClick() {
        super.onClick()
        if (AgeSignalGate.closed()) {
            refreshTile()
            return
        }
        val app = applicationContext as? PhoneApplication ?: return
        val state = app.audioStateForExternal()
        when (
            decideAudioToggle(
                ageClosed = false,
                fgsLive = state.fgsLive,
                micHeld = state.micHeld,
                audioWishOn = state.audioWishOn,
                micGranted = granted(Manifest.permission.RECORD_AUDIO),
                isKeyguardLocked = false,
                switchesUnreadable = state.switchesUnreadable,
            )
        ) {
            AudioToggleAction.OPEN_SHELL, AudioToggleAction.NO_OP -> refreshTile()
            AudioToggleAction.STOP -> {
                app.turnAudioOffFromExternal(TRIGGER_SOURCE_TILE)
                // stopService() clears heldCaptureForegroundTypes asynchronously in onDestroy();
                // update the tile directly from the committed off-notice/unreadable result so it does not linger active.
                val nextState = if (app.hasAudioOffNotice() || app.isWishStoreUnreadable()) {
                    SourceState.NEEDS_ATTENTION
                } else {
                    SourceState.OFF
                }
                applyPresentation(
                    AudioTilePresentation(
                        state = AudioTileVisualState.INACTIVE,
                        subtitle = sourceStateCopy(nextState),
                    ),
                )
            }
            AudioToggleAction.START, AudioToggleAction.OPEN_AUDIO_SOURCE -> {
                val launch = Runnable { launchToggleRelay() }
                if (isLocked) unlockAndRun(launch) else launch.run()
            }
        }
    }

    private fun refreshTile() {
        if (AgeSignalGate.closed()) {
            applyPresentation(AudioTilePresentation(AudioTileVisualState.UNAVAILABLE, null))
            return
        }
        val app = applicationContext as? PhoneApplication ?: return
        val model = app.widgetModel()
        val needsAttention = model.needsAttention || app.hasStoredWidgetStartRefusal()
        val presentation = decideAudioTilePresentation(
            ageClosed = false,
            fgsLive = ObserverForegroundService.heldCaptureForegroundTypes != null,
            audioChecked = model.audioChecked,
            needsAttention = needsAttention,
            stateWord = model.stateWord,
            needsAttentionWord = sourceStateCopy(SourceState.NEEDS_ATTENTION),
        )
        applyPresentation(presentation)
    }

    private fun applyPresentation(presentation: AudioTilePresentation) {
        val tile = qsTile ?: return
        tile.label = phoneText("android.tile.audio.label")
        tile.state = when (presentation.state) {
            AudioTileVisualState.UNAVAILABLE -> Tile.STATE_UNAVAILABLE
            AudioTileVisualState.ACTIVE -> Tile.STATE_ACTIVE
            AudioTileVisualState.INACTIVE -> Tile.STATE_INACTIVE
        }
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = presentation.subtitle
        }
        tile.updateTile()
    }

    private fun launchToggleRelay() {
        val intent = Intent(ACTION_SHORTCUT_TOGGLE_AUDIO)
            .setClass(this, ShortcutDispatchActivity::class.java)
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
        private const val RELAY_REQUEST_CODE = 311
    }
}
