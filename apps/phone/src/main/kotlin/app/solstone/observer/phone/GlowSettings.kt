// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import app.solstone.core.observer.glowCameraLayout
import app.solstone.core.observer.glowCameraSelection
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.phone.PhoneGlowBinding
import app.solstone.platform.work.SyncScheduler

internal fun glowText(key: String) = phoneText("android.glow.$key")
internal fun Context.granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
internal fun Context.appPermissions() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

internal class GlowLenses(context: Context) {
    val manager = context.getSystemService(CameraManager::class.java)
    val ids = runCatching {
        manager.cameraIdList.mapNotNull { id ->
            when (manager.getCameraCharacteristics(id)[CameraCharacteristics.LENS_FACING]) {
                CameraCharacteristics.LENS_FACING_FRONT -> "front" to id
                CameraCharacteristics.LENS_FACING_BACK -> "rear" to id
                else -> null
            }
        }.distinctBy { it.first }.toMap()
    }.getOrDefault(emptyMap())
    val dual = Build.VERSION.SDK_INT >= 30 && ids.size == 2 && runCatching {
        manager.concurrentCameraIds.any { it.containsAll(ids.values) }
    }.getOrDefault(false)
}

internal enum class GlowGuide {
    Preview, FirstUse;

    fun accept(acknowledge: () -> Boolean, start: () -> Unit) {
        if (this == FirstUse && acknowledge()) start()
    }
}

@Composable
internal fun glowBinding(
    activity: Activity,
    pendingGlow: PendingShortcutGlow? = null,
    keyedAdmissionPending: Boolean = false,
    blockedByPairingOrMark: Boolean = false,
    onConsumePendingGlow: (Long) -> Unit = {},
    onDismissJournalForGlow: () -> Unit = {},
): PhoneGlowBinding? {
    val glow = (activity.application as PhoneApplication).glow
    val supported by glow.supported.collectAsState()
    val settled by glow.settled.collectAsState()
    val ready by glow.ready.collectAsState()
    val peer = glow.peer.collectAsState().value
    val failed by glow.failed.collectAsState()
    val unavailable by glow.openFailed.collectAsState()
    var settings by remember(peer) { mutableStateOf(false) }
    var guide by remember(peer) { mutableStateOf<GlowGuide?>(null) }
    var pendingGuideTyping by remember(peer) { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var provider by remember(activity) {
        mutableStateOf(runCatching { WebViewCompat.getCurrentWebViewPackage(activity) }.getOrNull())
    }
    DisposableEffect(lifecycleOwner, activity) {
        resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val observer = LifecycleEventObserver { _, event ->
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (event == Lifecycle.Event.ON_RESUME) {
                provider = runCatching { WebViewCompat.getCurrentWebViewPackage(activity) }.getOrNull()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val modern = SolstoneTileHost.platformAdmits(Build.VERSION.SDK_INT, provider?.versionName)
    val canOpen = supported && modern && ready && peer != null
    val canShowSettings = peer != null && (supported || !modern)
    LaunchedEffect(canShowSettings) {
        if (!canShowSettings && settings) settings = false
    }
    fun start(disclosed: String? = null, typing: Boolean = false) {
        if (canOpen && Build.VERSION.SDK_INT >= 30) activity.startActivity(Intent(activity, GlowActivity::class.java).apply {
            if (disclosed != null) putExtra("disclosedCamera", disclosed)
            if (typing) putExtra(GLOW_EXTRA_START_TYPING, true)
        })
    }
    var keyedWaitTimedOut by remember(pendingGlow?.id) { mutableStateOf(false) }
    LaunchedEffect(pendingGlow?.id, keyedAdmissionPending) {
        if (pendingGlow != null && keyedAdmissionPending && !keyedWaitTimedOut) {
            delay(KEYED_ADMISSION_WAIT_MS)
            keyedWaitTimedOut = true
        }
    }
    LaunchedEffect(
        pendingGlow?.id,
        pendingGlow?.armedAtElapsedMs,
        resumed,
        settled,
        supported,
        ready,
        peer,
        modern,
        blockedByPairingOrMark,
        keyedAdmissionPending,
        keyedWaitTimedOut,
    ) {
        val request = pendingGlow ?: return@LaunchedEffect
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - request.armedAtElapsedMs
        val expired = elapsed >= PENDING_SHORTCUT_GLOW_TIMEOUT_MS
        val waitingForKeyed = keyedAdmissionPending && !keyedWaitTimedOut
        val action = decideGlowPendingResolution(
            settled = settled && !waitingForKeyed,
            ageClosed = AgeSignalGate.closed(),
            platformAdmits = modern,
            supported = supported,
            ready = ready,
            paired = peer != null,
            guided = glow.guided(peer),
            typing = request.typing,
            blockedByPairingOrMark = blockedByPairingOrMark || !resumed,
            expired = expired,
        )
        when (action) {
            PendingGlowAction.Clear -> onConsumePendingGlow(request.id)
            PendingGlowAction.Wait -> {
                val remaining = (PENDING_SHORTCUT_GLOW_TIMEOUT_MS - elapsed).coerceAtLeast(1L)
                delay(remaining)
                onConsumePendingGlow(request.id)
            }
            PendingGlowAction.OpenGlowSettings -> {
                onDismissJournalForGlow()
                onConsumePendingGlow(request.id)
                settings = true
            }
            is PendingGlowAction.ShowFirstUseGuide -> {
                onDismissJournalForGlow()
                onConsumePendingGlow(request.id)
                pendingGuideTyping = action.typing
                guide = GlowGuide.FirstUse
            }
            is PendingGlowAction.LaunchGlow -> {
                onDismissJournalForGlow()
                onConsumePendingGlow(request.id)
                glow.openFailed.value = false
                start(typing = action.typing)
            }
        }
    }
    val showSettings = settings && canShowSettings
    if (showSettings || guide != null) app.solstone.observer.formfactor.phone.PhoneTheme {
        if (showSettings) {
            AlertDialog(
                onDismissRequest = { settings = false },
                title = { Text(glowText("settings.title")) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        when {
                            Build.VERSION.SDK_INT < 30 -> {
                                Text(glowText("state.android.os.floor"))
                                Text(glowText("state.android.os.floor.sub"))
                            }
                            !modern -> {
                                Text(glowText("state.android.webview.floor"))
                                TextButton(onClick = {
                                    val id = provider?.packageName ?: "com.google.android.webview"
                                    runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$id"))) }
                                        .onFailure { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                                }) { Text(glowText("state.android.webview.floor.cta")) }
                            }
                            !ready -> {
                                Text(glowText("state.not.ready"))
                                TextButton(onClick = { SyncScheduler.enqueueFollowUp(activity, phoneSpec.stream) }) {
                                    Text(glowText("state.not.ready.retry"))
                                }
                            }
                            else -> GlowChoices(activity, glow) { guide = GlowGuide.Preview }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { settings = false }) { Text(glowText("guide.mobile.cta")) } },
            )
        }
        val shown = guide
        if (shown != null && canOpen) {
            val prefs = glow.preferences
            val lenses = remember { GlowLenses(activity) }
            val dual = lenses.dual
            val layout = remember { glowCameraLayout(prefs.getString("camera", null), lenses.ids.keys, dual) }
            val lead = if (layout == "off") "cameras.off" else layout
            val night = androidx.compose.foundation.isSystemInDarkTheme()
            AlertDialog(
                modifier = Modifier.border(1.dp, Color(if (night) 0xff514840 else 0xffe2d7bf), AlertDialogDefaults.shape),
                containerColor = Color(if (night) 0xff2b231c else 0xfffefcf8),
                titleContentColor = Color(if (night) 0xfffcf3e4 else 0xff1a1a1a),
                textContentColor = Color(if (night) 0xffd0c6b8 else 0xff5b5246),
                onDismissRequest = {
                    guide = null
                    pendingGuideTyping = false
                },
                title = { Text(glowText("guide.mobile.title")) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(glowText("guide.mobile.body.$lead"))
                        val action = if (lead == "cameras.off") "step2.cameras.off" else "step2"
                        val lens = if (dual && lead != "cameras.off") "dual" else "single"
                        for (line in listOf("step1", "$action.$lens", "step3.android")) {
                            Text(glowText("guide.mobile.gestures.$line"), Modifier.padding(top = 12.dp))
                        }
                    }
                },
                confirmButton = {
                    Button(colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xffe8913a), contentColor = Color(0xff1a1a1a),
                    ), onClick = {
                        val openTyping = pendingGuideTyping
                        guide = null
                        pendingGuideTyping = false
                        shown.accept({ glow.acknowledge(peer) }) { start(layout, typing = openTyping) }
                    }) { Text(glowText("guide.mobile.cta")) }
                },
            )
        }
    }
    if (!supported) return null
    return PhoneGlowBinding(
        settings = { settings = true },
        open = if (canOpen) ({
            glow.openFailed.value = false
            pendingGuideTyping = false
            if (glow.guided(peer)) start() else guide = GlowGuide.FirstUse
        }) else null,
        notice = when {
            failed -> glowText("state.save.failed.generic")
            unavailable -> glowText("state.open.failed")
            else -> null
        },
    )
}

@Composable
private fun GlowChoices(activity: Activity, glow: PhoneGlow, guide: () -> Unit) {
    val prefs = glow.preferences
    @Composable fun choices(key: String, initial: String?, options: List<Pair<String, String>>) {
        var selected by remember(key) { mutableStateOf(initial) }
        if (key == "camera" && selected == null) Text(glowText("state.camera.unavailable"))
        for ((value, title) in options) {
            TextButton(onClick = {
                selected = value
                prefs.edit().putString(key, value).apply()
            }, modifier = Modifier.fillMaxWidth()) {
                RadioButton(selected == value, onClick = null)
                Text(title, Modifier.padding(start = 12.dp).weight(1f))
            }
        }
    }
    @Composable fun heading(key: String) {
        Text(glowText("settings.$key"), Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    }
    @Composable fun permission(key: String) {
        Text(glowText("settings.$key.denied"))
        TextButton(onClick = { activity.appPermissions() }) { Text(glowText("settings.open.os.settings")) }
    }
    heading("scene.heading")
    choices("scene", prefs.getString("scene", "stars"), listOf("stars", "garden").map { it to glowText("settings.scene.$it") })
    heading("sensitivity.heading")
    var sensitivity by remember { mutableFloatStateOf(prefs.getFloat("gain", 3f)) }
    Text(glowText("settings.sensitivity.help"))
    Row {
        Slider(value = sensitivity, onValueChange = {
            sensitivity = it
            prefs.edit().putFloat("gain", it).apply()
        }, valueRange = 0.5f..8f, steps = 14, modifier = Modifier.weight(1f))
        Text("${sensitivity}×")
    }
    if (sensitivity != 3f) TextButton(onClick = {
        sensitivity = 3f
        prefs.edit().putFloat("gain", 3f).apply()
    }) { Text(glowText("settings.sensitivity.reset")) }
    heading("inputs.heading")
    heading("mic.label")
    val inputs = activity.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { it.type in listOf(
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
        ) }
    choices("mic", prefs.getString("mic", ""), listOf("" to glowText("settings.mic.auto")) + inputs.map { it.glowDeviceKey() to it.productName.toString() })
    if (!activity.granted(Manifest.permission.RECORD_AUDIO)) permission("mic")
    heading("cameras.label")
    val cameras = remember { GlowLenses(activity) }
    val layouts = listOf("rear", "front").filter { it in cameras.ids } + (if (cameras.dual) listOf("both") else emptyList()) + "off"
    val selected = glowCameraSelection(prefs.getString("camera", null), cameras.ids.keys, cameras.dual)
    choices("camera", selected, layouts.map { it to glowText("settings.cameras.$it") })
    if (!activity.granted(Manifest.permission.CAMERA)) permission("cameras")
    TextButton(onClick = guide) { Text(glowText("settings.guide.button")) }
}
