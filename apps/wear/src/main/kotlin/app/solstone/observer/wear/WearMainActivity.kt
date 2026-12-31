// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.wear.ambient.AmbientLifecycleObserver
import app.solstone.core.watch.courier.*
import app.solstone.observer.wear.service.WatchCaptureStatusStore
import app.solstone.observer.wear.service.WearCaptureForegroundService
import app.solstone.observer.wear.service.captureFailure
import app.solstone.observer.wear.service.idleReason
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.observer.wear.worker.WatchTransferWorker
import app.solstone.observer.wear.worker.WatchPeerStatusStore
import java.io.File

class WearMainActivity : ComponentActivity() {
    private val copy get() = AndroidWatchCopy.from(this)
    private lateinit var curtain: GlowCurtain
    private lateinit var face: WatchFaceLayout
    private lateinit var statusStore: WatchCaptureStatusStore
    private val handler = Handler(Looper.getMainLooper())
    private var pendingStartUntil = 0L
    private var ambient = false
    private val spool by lazy { WatchSpoolStore(applicationContext) }
    private val peerStatusStore by lazy { WatchPeerStatusStore(this) }
    private val tick = object : Runnable {
        override fun run() {
            val nextDelayMs = render()
            if (!ambient) handler.postDelayed(this, nextDelayMs)
        }
    }
    private val stateRefresh = Runnable {
        if (!ambient && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            handler.removeCallbacks(tick)
            handler.post(tick)
        }
    }
    private val serviceStateListener: () -> Unit = {
        handler.removeCallbacks(stateRefresh)
        handler.post(stateRefresh)
    }
    private val ambientObserver by lazy {
        AmbientLifecycleObserver(this, object : AmbientLifecycleObserver.AmbientLifecycleCallback {
            override fun onEnterAmbient(ambientDetails: AmbientLifecycleObserver.AmbientDetails) {
                ambient = true
                curtain.ambient(true)
                handler.removeCallbacks(stateRefresh)
                handler.removeCallbacks(tick)
                face.setAmbient(true, ambientDetails.deviceHasLowBitAmbient, ambientDetails.burnInProtectionRequired)
            }
            override fun onUpdateAmbient() { face.updateAmbient() }
            override fun onExitAmbient() {
                ambient = false
                curtain.ambient(false)
                face.setAmbient(false)
                handler.removeCallbacks(stateRefresh)
                handler.removeCallbacks(tick)
                handler.post(tick)
            }
        })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        statusStore = WatchCaptureStatusStore(noBackupFilesDir)
        val prior = runCatching { statusStore.read() }.getOrNull()
        if (!WearCaptureForegroundService.isRunning && prior != null && prior.state != WatchSessionState.ENDED) {
            val reason = if (has(Manifest.permission.RECORD_AUDIO)) WatchSessionEndReason.PROCESS_LOSS else WatchSessionEndReason.PERMISSION_FAILURE
            runCatching { statusStore.write(WatchSessionState.ENDED, reason, prior.startedAt) }
        }
        face = WatchFaceLayout(this, onSettings = ::settings) { primaryAction() }
        curtain = GlowCurtain(this, face) {
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED) &&
                !ambient && pendingStartUntil <= SystemClock.elapsedRealtime()
        }
        setContentView(curtain)
        lifecycle.addObserver(ambientObserver)
        WatchTransferWorker.enqueueIfPendingAsync(applicationContext)
    }

    override fun onResume() {
        super.onResume()
        WearCaptureForegroundService.onStateChanged = serviceStateListener
        handler.removeCallbacks(stateRefresh)
        handler.removeCallbacks(tick)
        handler.post(tick)
        WatchTransferWorker.checkIn(applicationContext)
    }
    override fun onStop() {
        curtain.stop()
        super.onStop()
    }
    override fun onPause() {
        curtain.pause()
        if (WearCaptureForegroundService.onStateChanged === serviceStateListener) {
            WearCaptureForegroundService.onStateChanged = null
        }
        handler.removeCallbacks(stateRefresh)
        handler.removeCallbacks(tick)
        super.onPause()
    }

    private fun has(permission: String) = ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    private fun settings() {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
    }

    private fun primaryAction() {
        when {
            WearCaptureForegroundService.isRunning -> {
                startService(Intent(this, WearCaptureForegroundService::class.java).setAction(WearCaptureForegroundService.ACTION_STOP))
            }
            pendingStartUntil > SystemClock.elapsedRealtime() -> Unit
            currentReduction().endReason?.let { it != WatchSessionEndReason.OWNER_STOP } == true -> face.openDetails()
            else -> checkAndStart()
        }
    }

    private fun checkAndStart() {
        if (WearCaptureForegroundService.isRunning) return
        if (!has(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 101)
        } else requestOptionalLocation()
    }
    private fun requestOptionalLocation() {
        val asked = File(noBackupFilesDir, "location-permission-asked")
        if (!asked.exists() && !has(Manifest.permission.ACCESS_COARSE_LOCATION)) {
            runCatching { asked.createNewFile() }
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), 102)
        } else requestOptionalNotification()
    }
    private fun requestOptionalNotification() {
        val asked = File(noBackupFilesDir, "notification-permission-asked")
        if (Build.VERSION.SDK_INT >= 33 && !asked.exists() && !has(Manifest.permission.POST_NOTIFICATIONS)) {
            runCatching { asked.createNewFile() }
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 103)
        } else startCapture()
    }
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            GlowCurtain.PERMISSION -> curtain.permissionResult()
            101 -> if (has(Manifest.permission.RECORD_AUDIO)) requestOptionalLocation() else {
                runCatching { statusStore.write(WatchSessionState.ENDED, WatchSessionEndReason.PERMISSION_FAILURE, null) }
                render()
            }
            102 -> requestOptionalNotification()
            103 -> startCapture()
        }
    }
    private fun startCapture() {
        if (WearCaptureForegroundService.isRunning || !has(Manifest.permission.RECORD_AUDIO)) return
        pendingStartUntil = SystemClock.elapsedRealtime() + 5_000L
        try {
            startForegroundService(Intent(this, WearCaptureForegroundService::class.java).setAction(WearCaptureForegroundService.ACTION_START))
        } catch (_: SecurityException) {
            pendingStartUntil = 0L
            val reason = captureFailure(WatchSessionEndReason.PERMISSION_FAILURE, has(Manifest.permission.RECORD_AUDIO))
            runCatching { statusStore.write(WatchSessionState.ENDED, reason, null) }
        } catch (_: Exception) {
            pendingStartUntil = 0L
            runCatching { statusStore.write(WatchSessionState.ENDED, WatchSessionEndReason.SENSOR_FAILURE, null) }
        }
        if (!ambient) {
            handler.removeCallbacks(tick)
            handler.post(tick)
        } else {
            render()
        }
    }
    private fun currentReduction(): WatchSessionReduction {
        if (WearCaptureForegroundService.isRunning) {
            pendingStartUntil = 0L
            return WatchSessionReducer.reduce(WearCaptureForegroundService.recorderSnapshot,
                freeSpaceBytes = filesDir.usableSpace, nowElapsedMs = SystemClock.elapsedRealtime())
        }
        if (pendingStartUntil > SystemClock.elapsedRealtime()) return WatchSessionReduction(WatchSessionState.STARTING)
        val saved = runCatching { statusStore.read() }.getOrNull()
        val reason = saved?.reason ?: if (saved != null && saved.state != WatchSessionState.ENDED) WatchSessionEndReason.PROCESS_LOSS else null
        val current = idleReason(reason, has(Manifest.permission.RECORD_AUDIO))
        return WatchSessionReducer.reduce(WatchRecorderSnapshot(terminalReason = current))
    }

    private fun render(): Long {
        val nowElapsed = SystemClock.elapsedRealtime()
        val reduction = currentReduction()
        val starting = pendingStartUntil > nowElapsed
        val running = WearCaptureForegroundService.isRunning
        val engaged = running || starting
        val failure = reduction.endReason != null && reduction.endReason != WatchSessionEndReason.OWNER_STOP
        val started = WearCaptureForegroundService.recorderSnapshot.startedAtElapsedMs
        val elapsedMs = if (running && started != null) (nowElapsed - started).coerceAtLeast(0L) else null
        val held = runCatching { spool.heldSummary() }.getOrNull()
        val notificationsOff = !NotificationManagerCompat.from(this).areNotificationsEnabled()
        val peer = runCatching { peerStatusStore.read() }.getOrNull()
        val model = WatchFacePresenter.present(
            WatchFaceFacts(
                reduction = reduction,
                engaged = engaged,
                elapsedMs = elapsedMs,
                savedCount = held?.bundles,
                lostMarker = held?.lostMarker == true,
                notificationsOff = notificationsOff,
                notificationsAsked = File(noBackupFilesDir, "notification-permission-asked").exists(),
                locationOff = !has(Manifest.permission.ACCESS_COARSE_LOCATION),
                locationAsked = File(noBackupFilesDir, "location-permission-asked").exists(),
                peerVersion = peer?.version,
                peerContactAt = peer?.contactAt,
                nowMs = System.currentTimeMillis(),
            ),
            copy,
        ) { at ->
            watchDigits(
                resources,
                android.text.format.DateUtils.formatSameDayTime(at, System.currentTimeMillis(), java.text.DateFormat.SHORT, java.text.DateFormat.SHORT).toString(),
            )
        }
        val glow = noBackupFilesDir.resolve("glow")
        val pendingGlow = app.solstone.core.observer.WatchGlow.windows(glow).isNotEmpty() ||
            glow.resolve("active").listFiles().orEmpty().any { it.isDirectory }
        face.show(if (pendingGlow) model.copy(notes = listOf(copy.text(WatchMessage.GLOW_PENDING)) + model.notes) else model)
        when {
            model.microphoneSettings != null -> face.setDetailAction(null)
            reduction.endReason == WatchSessionEndReason.STORAGE_FULL && filesDir.usableSpace < WatchCourierProtocol.STORAGE_FLOOR_BYTES -> face.setDetailAction(copy.text(WatchMessage.OPEN_WATCH_SETTINGS)) {
                runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            }
            failure -> face.setDetailAction(copy.text(WatchMessage.START_AGAIN)) { checkAndStart() }
            notificationsOff && File(noBackupFilesDir, "notification-permission-asked").exists() -> face.setDetailAction(copy.text(WatchMessage.OPEN_SETTINGS)) { settings() }
            else -> face.setDetailAction(null)
        }
        return watchFaceTickIntervalMs(starting = starting, running = running, elapsedMs = elapsedMs)
    }
}

internal fun watchFaceTickIntervalMs(starting: Boolean, running: Boolean, elapsedMs: Long?): Long =
    if (starting || (running && (elapsedMs == null || elapsedMs < 60_000L))) 1_000L else 5_000L
