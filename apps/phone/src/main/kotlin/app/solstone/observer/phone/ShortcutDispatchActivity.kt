// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import app.solstone.observer.formfactor.phone.EXTRA_PHONE_ROUTE
import app.solstone.observer.formfactor.phone.PhoneRoute
import app.solstone.observer.formfactor.phone.encodePhoneRoute
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.widgetRefusalReasonForStartException
import app.solstone.platform.tilehost.TileProcessSupport

/**
 * Unexported, translucent relay invoked only by system-brokered launcher shortcuts, Quick
 * Settings tiles and the home-screen widget's audio switch. Keeps audio and glow triggers
 * closed to arbitrary third-party apps while briefly holding TOP state so Android 14+ allows
 * while-in-use microphone FGS entry without flashing a starting window or pulling
 * [PhoneShellActivity] forward.
 */
class ShortcutDispatchActivity : Activity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }
    }

    override fun onResume() {
        super.onResume()
        if (handled) return
        handled = true
        try {
            dispatchCurrentIntent()
        } finally {
            finishWithoutAnimation()
        }
    }

    private fun dispatchCurrentIntent() {
        val current = intent ?: return
        val app = application as? PhoneApplication ?: return
        if (TileProcessSupport.isTileProcess(this)) return
        val dispatch = parseShortcutDispatch(
            action = current.action,
            flags = current.flags,
            rawTriggerSource = current.getStringExtra(EXTRA_SHORTCUT_TRIGGER_SOURCE),
            startTyping = current.getBooleanExtra(EXTRA_SHORTCUT_START_TYPING, false),
        )
        when (dispatch) {
            ShortcutDispatch.Ignore -> Unit
            is ShortcutDispatch.ToggleAudio ->
                answerAudioTap(app, dispatch.source ?: TRIGGER_SOURCE_SHORTCUT, app::audioStateForExternal)
            ShortcutDispatch.StartAudioFromWidget -> handleWidgetAudioStart(app)
            is ShortcutDispatch.OpenGlow -> handleOpenGlow(app, dispatch.startTyping, dispatch.source)
            is ShortcutDispatch.OpenJournal -> handleOpenJournal(dispatch.source)
        }
    }

    private fun handleWidgetAudioStart(app: PhoneApplication) {
        // Told that nothing is running, the decision has no reason to turn audio off, while still
        // consulting unreadable-switches state so a broken switch file opens diagnosis instead of
        // attempting to start capture.
        val nothingRunning = ExternalAudioState(
            fgsLive = false,
            micHeld = false,
            audioWishOn = false,
            switchesUnreadable = app.isWishStoreUnreadable(),
        )
        val answer = answerAudioTap(app, TRIGGER_SOURCE_WIDGET) { nothingRunning }
        // The switch flips itself on the tap. A start redraws the widget; without one, it would go on reading on.
        if (answer != AudioToggleAction.START) app.redrawWidget()
    }

    private fun answerAudioTap(
        app: PhoneApplication,
        triggerSource: String,
        readState: () -> ExternalAudioState,
    ): AudioToggleAction {
        if (AgeSignalGate.closed()) {
            openShell()
            return AudioToggleAction.OPEN_SHELL
        }
        val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val state = readState()
        val answer = decideAudioToggle(
            ageClosed = false,
            fgsLive = state.fgsLive,
            micHeld = state.micHeld,
            audioWishOn = state.audioWishOn,
            micGranted = granted(Manifest.permission.RECORD_AUDIO),
            isKeyguardLocked = locked,
            switchesUnreadable = state.switchesUnreadable,
        )
        when (answer) {
            AudioToggleAction.OPEN_SHELL -> openShell()
            AudioToggleAction.STOP -> app.turnAudioOffFromExternal(triggerSource)
            AudioToggleAction.NO_OP -> Unit
            AudioToggleAction.OPEN_AUDIO_SOURCE -> openShell(PhoneRoute.SourceDetail(PHONE_WIDGET_AUDIO_SOURCE_ID))
            AudioToggleAction.START -> {
                app.noteExternalAudioStart(triggerSource)
                try {
                    startForegroundService(ObserverForegroundService.widgetStartIntent(this, PHONE_WIDGET_AUDIO_SOURCE_ID))
                } catch (e: RuntimeException) {
                    val errorName = e.javaClass.simpleName
                    app.recordExternalAudioStartRefusal(
                        reason = widgetRefusalReasonForStartException(errorName),
                        error = errorName,
                        source = triggerSource,
                    )
                    openShell(PhoneRoute.SourceDetail(PHONE_WIDGET_AUDIO_SOURCE_ID))
                }
            }
        }
        return answer
    }

    private fun handleOpenGlow(app: PhoneApplication, startTyping: Boolean, source: String?) {
        if (!BuildConfig.GLOW) return
        if (getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true) return
        if (AgeSignalGate.closed()) {
            app.clearPendingShortcutGlow()
            openShell()
            return
        }
        if (source != null) {
            PhoneDiagLog.appendRaw("kind=glow action=open typing=$startTyping from=$source")
        }
        if (Build.VERSION.SDK_INT >= 30 && AgeSignalGate.canBypassLaunchHold() && app.canLaunchGlowDirectly()) {
            app.clearPendingShortcutGlow()
            // Omit FLAG_ACTIVITY_NEW_TASK so Glow stays inside this affinityless task and
            // closing it returns to the caller without pulling PhoneShellActivity forward.
            val glowIntent = Intent(this, GlowActivity::class.java)
                .putExtra(GLOW_EXTRA_START_TYPING, startTyping)
            val launched = runCatching { startActivity(glowIntent) }
                .onFailure { e ->
                    PhoneDiagLog.appendRaw("kind=glow action=direct_launch_failed error=${e.javaClass.simpleName}")
                }
                .isSuccess
            if (launched) return
        }
        val armed = app.armPendingShortcutGlow(typing = startTyping)
        if (!openShell()) {
            app.clearPendingShortcutGlow(armed.id)
        }
    }

    private fun handleOpenJournal(source: String?) {
        if (source != null) {
            PhoneDiagLog.appendRaw("kind=journal action=open from=$source")
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("solstone://journal"))
            .setClass(this, PhoneShellActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        runCatching { startActivity(intent) }.onFailure { e ->
            PhoneDiagLog.appendRaw("kind=journal action=open_failed error=${e.javaClass.simpleName}")
        }
    }

    private fun openShell(route: PhoneRoute? = null): Boolean {
        val intent = Intent(this, PhoneShellActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (route != null) {
            intent.putExtra(EXTRA_PHONE_ROUTE, encodePhoneRoute(route))
        }
        return runCatching { startActivity(intent) }
            .onFailure { e ->
                PhoneDiagLog.appendRaw("kind=shortcuts action=open_shell_failed error=${e.javaClass.simpleName}")
            }
            .isSuccess
    }

    @SuppressLint("OverridePendingTransition")
    private fun finishWithoutAnimation() {
        finish()
        if (Build.VERSION.SDK_INT < 34) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }
}
