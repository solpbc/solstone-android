// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import app.solstone.core.i18n.phoneText
import org.json.JSONObject

/** Only the preference survives destruction of the activity. All callbacks run on the main thread. */
internal class DashboardDeviceLock(private val activity: ComponentActivity) {
    private val prefs = activity.getSharedPreferences("dashboard-lock", Context.MODE_PRIVATE)
    private val keyguard = activity.getSystemService(KeyguardManager::class.java)
    var enabled by mutableStateOf(prefs.getBoolean("enabled", false))
        private set
    var available by mutableStateOf(keyguard.isDeviceSecure)
        private set
    private val view = DashboardViewAdmission()
    var settingsOpen by mutableStateOf(false)
    var failed by mutableStateOf(false)
        private set
    private var sheetOpen = false
    private var documentStarted = false
    private var pendingScreenLock = false
    var resumed by mutableStateOf(false)
        private set
    private var activePrompt: Long? = null
    var activePort: DashboardDocumentPort? = null
    private var cancellation: CancellationSignal? = null
    private var credentialResult: ((Boolean) -> Unit)? = null
    private var send: ((String) -> Unit)? = null
    private val credentials = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val callback = credentialResult
        credentialResult = null
        callback?.invoke(it.resultCode == Activity.RESULT_OK)
    }
    val covered: Boolean get() = view.isCovered(enabled, available)
    val settingsUiMode: DashboardSettingsUiMode get() = view.settingsUiMode(enabled, available)

    fun shouldApplySecureFlag(sdkInt: Int): Boolean =
        view.shouldProtectRecents(sheetOpen = true, enabled = enabled, available = available) && sdkInt < 33

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) screenLocked()
        }
    }

    init {
        ContextCompat.registerReceiver(activity, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun setSheet(open: Boolean) {
        sheetOpen = open
        activePort = null
        send = null
        view.endView()
        documentStarted = false
        invalidatePrompt()
        failed = false
        protectRecents()
    }

    private fun protectRecents() {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.setRecentsScreenshotEnabled(!view.shouldProtectRecents(sheetOpen, enabled, available))
        }
    }

    fun releaseView(webView: android.webkit.WebView) {
        if (activePort?.webView === webView) {
            activePort = null
            newDocument()
        }
    }

    fun newDocument() {
        if (documentStarted) invalidatePrompt()
        documentStarted = true
        send = null
        view.newDocument()
    }

    fun policy(pin: Boolean, seconds: Int, reply: (String) -> Unit) {
        if (!sheetOpen || !view.setPolicy(pin, seconds)) return
        send = reply
        if (pendingScreenLock || (enabled && !available && pin && view.pinHandoffPending)) reply("screenLocked")
        state()
    }

    fun pageCoveredForPin() {
        pendingScreenLock = false
        view.pinHandoffPending = false
    }

    private fun state() {
        send?.invoke(JSONObject().put("version", 1).put("supported", true)
            .put("enabled", enabled && available).put("unlocked", enabled && available && view.admitted).toString())
    }

    fun onPause() {
        resumed = false
        if (sheetOpen && view.leave(SystemClock.elapsedRealtime())) expireAdmission()
    }

    fun onResume() {
        resumed = true
        val secure = keyguard.isDeviceSecure
        if (available != secure) {
            val lostLock = available && !secure
            available = secure
            if (lostLock && enabled) {
                val needsPinHandoff = view.hasPin
                view.pinHandoffPending = needsPinHandoff
                if (needsPinHandoff) {
                    screenLocked()
                } else {
                    invalidatePrompt()
                    failed = false
                    view.setAdmission(false)
                    state()
                }
            } else {
                view.pinHandoffPending = false
                lock()
            }
            protectRecents()
        }
        if (sheetOpen && view.resume(SystemClock.elapsedRealtime())) expireAdmission()
    }

    fun disableWhenUnavailable() {
        val liveSecure = keyguard.isDeviceSecure
        when (view.evaluateDisableWhenUnavailable(enabled, liveSecure)) {
            DisableUnavailableOutcome.REFUSED_LOCK_PRESENT -> {
                available = true
                view.pinHandoffPending = false
                failed = false
                protectRecents()
                state()
            }
            DisableUnavailableOutcome.DISABLED -> {
                prefs.edit().putBoolean("enabled", false).apply()
                enabled = false
                available = false
                view.pinHandoffPending = false
                view.setAdmission(false)
                failed = false
                protectRecents()
                state()
                dismissSettings()
            }
            DisableUnavailableOutcome.NO_OP -> {
                available = liveSecure
            }
        }
    }

    private fun screenLocked() {
        lock()
        pendingScreenLock = true
        send?.invoke("screenLocked")
    }

    private fun expireAdmission() {
        // Confirming the setting can launch a separate system activity. Time away
        // expires the old admission, while its new challenge can still complete.
        view.setAdmission(false)
        state()
    }

    fun lock() {
        invalidatePrompt()
        failed = false
        expireAdmission()
    }

    private fun invalidatePrompt() {
        view.invalidateChallenge()
        activePrompt = null
        cancellation?.cancel()
        cancellation = null
    }

    fun dismissSettings() {
        invalidatePrompt()
        failed = false
        settingsOpen = false
    }

    fun openSystemSettings() {
        activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
    }

    fun toggle() {
        val requested = !enabled
        challenge {
            prefs.edit().putBoolean("enabled", requested).apply()
            enabled = requested
            view.setAdmission(requested && sheetOpen)
            settingsOpen = false
            protectRecents()
            state()
        }
    }

    fun unlock() {
        if (!enabled || !sheetOpen) return
        challenge {
            view.setAdmission(true)
            state()
        }
    }

    @Suppress("DEPRECATION")
    private fun challenge(success: () -> Unit) {
        if (!resumed || activePrompt != null || credentialResult != null || !keyguard.isDeviceSecure) return
        val attempt = view.beginChallenge()
        activePrompt = attempt
        failed = false
        val finish: (Boolean) -> Unit = { ok ->
            if (activePrompt == attempt) {
                activePrompt = null
                cancellation = null
                if (view.completeChallenge(attempt, ok && keyguard.isDeviceSecure && !keyguard.isDeviceLocked && !activity.isDestroyed)) {
                    success()
                } else failed = true
            }
        }
        val title = phoneText("android.dashboard.confirm")
        fun screenCredential() {
            if (activePrompt != attempt) return
            try {
                val intent = keyguard.createConfirmDeviceCredentialIntent(title, null)
                if (intent == null) finish(false) else {
                    credentialResult = finish
                    credentials.launch(intent)
                }
            } catch (_: RuntimeException) {
                credentialResult = null
                finish(false)
            }
        }
        try {
            if (Build.VERSION.SDK_INT < 28) {
                screenCredential()
                return
            }
            val builder = BiometricPrompt.Builder(activity).setTitle(title)
            if (Build.VERSION.SDK_INT >= 30) {
                builder.setAllowedAuthenticators(Authenticators.BIOMETRIC_WEAK or Authenticators.DEVICE_CREDENTIAL)
            } else if (Build.VERSION.SDK_INT >= 29) builder.setDeviceCredentialAllowed(true)
            else builder.setNegativeButton(phoneText("android.dashboard.credential"), activity.mainExecutor) { _, _ ->
                screenCredential()
            }
            val cancel = CancellationSignal()
            cancellation = cancel
            builder.build().authenticate(cancel, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finish(true)
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    if (Build.VERSION.SDK_INT == 28 && code in setOf(BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE,
                            BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT, BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS,
                            BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT, BiometricPrompt.BIOMETRIC_ERROR_LOCKOUT_PERMANENT)) {
                        screenCredential()
                    } else finish(false)
                }
            })
        } catch (_: RuntimeException) {
            credentialResult = null
            finish(false)
        }
    }

    fun close() {
        invalidatePrompt()
        credentialResult = null
        send = null
        activity.unregisterReceiver(screenReceiver)
    }
}
