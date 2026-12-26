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
        set(value) {
            field = value
            prompting = value != null
        }
    /** A challenge is on screen. A covered sheet with its prompt up still holds an open tile (the hand-off). */
    var prompting by mutableStateOf(false)
        private set
    /**
     * The sheet's page is covered by its own lock, or hidden, as its host script reports it. True until the
     * current document says otherwise, so a page that never reports never admits a tile.
     */
    var pageCovered by mutableStateOf(true)
        private set
    var activePort by mutableStateOf<DashboardDocumentPort?>(null)
    // Some WebViews lack the document port. Pause must still cover them before the next frame.
    var activeView: android.webkit.WebView? = null
    private var cancellation: CancellationSignal? = null
    private var credentialResult: ((Boolean) -> Unit)? = null
    private var send: ((String) -> Unit)? = null
    private val credentials = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val callback = credentialResult
        credentialResult = null
        callback?.invoke(it.resultCode == Activity.RESULT_OK)
    }
    val covered: Boolean get() = view.isCovered(enabled, available)
    val canRevealTile: Boolean get() = resumed && !covered && !pageCovered && activePort?.continuity?.fenced != true
    val settingsUiMode: DashboardSettingsUiMode get() = view.settingsUiMode(enabled, available)

    /**
     * The owner went for the journal, so its lock may ask once. Beside Home nothing else makes it ask:
     * an unlock that ends there leaves the unlock button.
     */
    var unlockWanted by mutableStateOf(false)
    /** The last policy any page here confirmed. Unknown counts as a PIN. It outlives the page. */
    private var pagePinPossible = true
    private var shownPairing: Any? = null

    /** What the last journal said about its PIN says nothing about another one. */
    fun showing(pairing: Any) {
        if (shownPairing != null && shownPairing != pairing) pagePinPossible = true
        shownPairing = pairing
    }

    /** No lock of either kind stands between the owner and a page, so a new page may open where the last was. */
    val placeIsOpen: Boolean get() = !enabled && !pagePinPossible
    internal var resting = false
        private set

    /** Beside Home the journal is in the app's own window, so below Android 13 that window is what's marked. */
    fun setResting(value: Boolean) {
        resting = value
        protectRecents()
    }

    fun shouldApplySecureFlag(sdkInt: Int): Boolean =
        view.shouldProtectRecents(sheetOpen = true, enabled = enabled, available = available) && sdkInt < 33

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF) {
                onScreenOff(activity.getSystemService(android.os.PowerManager::class.java).isInteractive)
            }
        }
    }

    init {
        ContextCompat.registerReceiver(activity, screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF),
            ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun setSheet(open: Boolean) {
        sheetOpen = open
        pageCovered = true
        if (!open) {
            activePort?.continuity?.hide()
            send?.invoke("screenLocked")
        }
        if (activePort == null) view.endView() else view.setAdmission(false)
        state()
        documentStarted = false
        invalidatePrompt()
        failed = false
        protectRecents()
    }

    private fun protectRecents() {
        if (Build.VERSION.SDK_INT >= 33) {
            activity.setRecentsScreenshotEnabled(
                !offlinePictureBlocked && !view.shouldProtectRecents(sheetOpen, enabled, available),
            )
        } else if (offlinePictureBlocked || sheetOpen && shouldApplySecureFlag(Build.VERSION.SDK_INT)) {
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            activity.window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    fun releaseView(webView: android.webkit.WebView) {
        if (pageUnderTile === webView) pageUnderTile = null
        if (activeView === webView) {
            activeView = null
            // Still set means a new page took its place. Leaving has cleared it, and the block outlasts that.
            if (dropOfflinePage != null) {
                dropOfflinePage = null
                unblockOfflinePicture()
            }
        }
        if (activePort?.webView === webView) {
            activePort?.continuity?.retire()
            activePort = null
            newDocument()
        }
    }

    fun newDocument() {
        if (documentStarted) invalidatePrompt()
        documentStarted = true
        send = null
        pageCovered = true
        view.newDocument()
    }

    /** The current document's cover, from its host script. */
    fun pageCover(covered: Boolean) {
        if (sheetOpen) pageCovered = covered
    }

    /** The page really locked (`sol-dashboard-lock-engaged`): an open tile closes, as with the app's own lock. */
    fun pageLockEngaged() {
        if (sheetOpen) onLock?.invoke()
    }

    /** The owner's activity in the uncovered page, counted as the page counts it. */
    fun pageActivity() {
        if (sheetOpen && !pageCovered && !covered) onPageInput?.invoke()
    }

    fun policy(pin: Boolean, seconds: Int, reply: (String) -> Unit) {
        if (!view.setPolicy(pin, seconds)) return
        pagePinPossible = pin
        onPolicy?.invoke(seconds)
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

    /**
     * Takes down a page that is up with no connection. Its lock can't be checked, so nothing that
     * would cover it may leave it to be shown again.
     */
    var dropOfflinePage: (() -> Unit)? = null
        set(value) {
            field = value
            // Android keeps a picture of the app as it was left. It's blocked while the page is up, because
            // leaving is too late, and until the app is back, because that is when it's shown.
            if (value != null && pagePinPossible) offlinePictureBlocked = true
            protectRecents()
        }
    private var offlinePictureBlocked = false

    private fun hidePage() {
        dropOfflinePage?.let { drop ->
            dropOfflinePage = null
            drop()
        }
        activePort?.continuity?.hide() ?: activeView?.let { shieldDashboard(it, true) }
    }

    internal fun onScreenOff(interactive: Boolean) {
        screenLocked()
        // A queued broadcast can reach us after the next resume. Recheck both locks
        // for a new showing instead of waiting for a resume that already happened.
        if (interactive && resumed) {
            resumeGeneration++
            unblockOfflinePicture()
        } else {
            resumed = false
        }
    }

    /** A tile is open beside Home, over the journal's side. The journal is covered, but the owner hasn't left. */
    var tileBeside by mutableStateOf(false)
        private set
    /** The app is in front again, so that tile is gone. */
    var onTileGone: (() -> Unit)? = null
    private var pageUnderTile: android.webkit.WebView? = null

    fun openTileBeside() {
        tileBeside = true
        view.tileOpened(SystemClock.elapsedRealtime())
    }

    fun onTileInput() = view.tileTouched(SystemClock.elapsedRealtime())

    /** When the owner last touched the tile beside Home. */
    val tileTouchedAt: Long? get() = view.tileTouchedAt

    fun onPause() {
        hidePage()
        resumed = false
        if (tileBeside) {
            // The app stays in sight, so the page would take itself for shown and count its own idle time.
            pageUnderTile = activeView?.also { it.onPause() }
        } else {
            leave()
        }
    }

    /** With a tile beside Home it is the tile's window that is left. This app under it may never hear of it. */
    fun onTileLeft() {
        if (!resumed) endAdmissionIf(DashboardViewAdmission::tileLeft)
    }

    fun onTileBack() {
        if (!resumed) endAdmissionIf(DashboardViewAdmission::tileBack)
    }

    fun onStop() {
        view.stopped = true
        endAdmissionIf(DashboardViewAdmission::tileLeft)
    }

    fun onStart() {
        view.stopped = false
        endAdmissionIf(DashboardViewAdmission::tileBack)
    }

    private fun leave() = endAdmissionIf(DashboardViewAdmission::leave)

    private fun endAdmissionIf(over: DashboardViewAdmission.(Long) -> Boolean) {
        if (sheetOpen && view.over(SystemClock.elapsedRealtime())) expireAdmission()
    }

    // Android can pause and resume between two Compose frames.
    var resumeGeneration by mutableStateOf(0L)
        private set

    private fun unblockOfflinePicture() {
        if (!offlinePictureBlocked) return
        offlinePictureBlocked = false
        protectRecents()
    }

    fun onResume() {
        resumeGeneration++
        resumed = true
        pageUnderTile?.onResume()
        pageUnderTile = null
        if (tileBeside) {
            // Coming back to a tile that is still up can resume and pause the app under it in one go.
            activity.window.decorView.post {
                if (resumed) {
                    tileBeside = false
                    view.tileGone()
                    onTileGone?.invoke()
                }
            }
        }
        if (dropOfflinePage == null) unblockOfflinePicture()
        tileUnlockAwaitingResume?.let { attempt ->
            activity.window.decorView.post {
                if (tileUnlockAwaitingResume == attempt) promptForTile(attempt)
            }
        }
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
        endAdmissionIf(DashboardViewAdmission::resume)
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
        hidePage()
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
        onLock?.invoke()
        invalidatePrompt()
        failed = false
        expireAdmission()
    }

    private fun invalidatePrompt() {
        tileUnlock.cancel()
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
            // A tile opened before the lock was on is outside it: turning it on closes the tile.
            if (requested) onLock?.invoke()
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

    /** The tile's unlock: completes exactly once on every exit, refused unless it succeeds. */
    private val tileUnlock = WebTileUnlockGate()
    /** Forwards the app's own lock to the open tile. Not the admission expiry. */
    var onLock: (() -> Unit)? = null
    /** Forwards each accepted `dashboardLock.policy` interval, so an open tile follows the same idle lock. */
    var onPolicy: ((Int) -> Unit)? = null
    /** Forwards the owner's activity in the sheet's page, so a tile the sheet holds doesn't idle out. */
    var onPageInput: (() -> Unit)? = null
    private var tileUnlockAwaitingResume: Long? = null
    private val tileUnlockBound = android.os.Handler(android.os.Looper.getMainLooper())

    fun confirmRemoval(valid: () -> Boolean, remove: () -> Unit) {
        confirmPhoneRemoval(enabled, valid, { check, accepted ->
            challenge(mayPrompt = check, success = accepted)
        }, remove)
    }

    /**
     * Ask for the device lock before a tile opens. On a cold link launch the shell isn't resumed yet: the
     * prompt waits for [onResume], at most [TILE_UNLOCK_WAIT_MS]. A prompt already showing, a pending
     * credential result or a device no longer secure refuses at once.
     */
    fun confirmForTile(valid: () -> Boolean, done: (Boolean) -> Unit) {
        val attempt = tileUnlock.begin(done, valid)
        if (!tileUnlock.isPending(attempt)) return
        if (activePrompt != null || credentialResult != null || !keyguard.isDeviceSecure) {
            tileUnlock.complete(attempt, false)
            return
        }
        if (resumed) {
            promptForTile(attempt)
        } else {
            tileUnlockAwaitingResume = attempt
            tileUnlockBound.postDelayed({ tileUnlock.complete(attempt, false) }, TILE_UNLOCK_WAIT_MS)
        }
    }

    private fun promptForTile(attempt: Long) {
        tileUnlockAwaitingResume = null
        tileUnlockBound.removeCallbacksAndMessages(null)
        if (!tileUnlock.mayPrompt(attempt)) return
        challenge(
            mayPrompt = { tileUnlock.mayPrompt(attempt) },
            success = { tileUnlock.complete(attempt, true) },
            failure = { tileUnlock.complete(attempt, false) },
        )
    }

    @Suppress("DEPRECATION")
    private fun challenge(mayPrompt: () -> Boolean = { true }, failure: () -> Unit = {}, success: () -> Unit) {
        if (!resumed || activePrompt != null || credentialResult != null || !keyguard.isDeviceSecure) {
            failure()
            return
        }
        val attempt = view.beginChallenge()
        activePrompt = attempt
        failed = false
        val finish: (Boolean) -> Unit = { ok ->
            if (activePrompt == attempt) {
                activePrompt = null
                cancellation = null
                if (view.completeChallenge(attempt, ok && keyguard.isDeviceSecure && !keyguard.isDeviceLocked && !activity.isDestroyed,
                        SystemClock.elapsedRealtime())) {
                    success()
                } else {
                    failed = true
                    failure()
                }
            }
        }
        val title = phoneText("android.dashboard.confirm")
        fun screenCredential() {
            if (activePrompt != attempt) return
            try {
                val intent = keyguard.createConfirmDeviceCredentialIntent(title, null)
                if (intent == null || !mayPrompt()) finish(false) else {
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
            val prompt = builder.build()
            if (!mayPrompt()) return finish(false)
            prompt.authenticate(cancel, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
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
        tileUnlockBound.removeCallbacksAndMessages(null)
        invalidatePrompt()
        credentialResult = null
        send = null
        activity.unregisterReceiver(screenReceiver)
    }

    companion object {
        const val TILE_UNLOCK_WAIT_MS = 30_000L
    }
}

// Forget is a separate decision outside the journal sheet. This challenge
// authorizes only its captured confirmation and never unlocks the sheet.
internal fun confirmPhoneRemoval(
    enabled: Boolean,
    valid: () -> Boolean,
    challenge: (() -> Boolean, () -> Unit) -> Unit,
    remove: () -> Unit,
) {
    if (!valid()) return
    if (!enabled) remove() else challenge(valid) { if (valid()) remove() }
}
