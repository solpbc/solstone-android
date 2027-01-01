// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone
import androidx.compose.ui.text.style.TextAlign
import app.solstone.platform.audio.glowDeviceKey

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
import android.widget.Toast
import kotlinx.coroutines.delay
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import app.solstone.observer.formfactor.phone.SUPPORT_SITE_URL
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.webkit.WebViewCompat
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.core.i18n.numberLocale
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.phone.PhoneGlowBinding
import app.solstone.platform.work.SyncScheduler
import java.text.NumberFormat

internal fun glowText(key: String) = phoneText("android.glow.$key")
internal fun Context.granted(permission: String) = checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
/** Every way from glow to the app's system settings goes through here. [leave] runs just before it opens. */
internal fun Activity.openGlowPermissionSettings(leave: () -> Unit = {}) {
    if (!(application as PhoneApplication).glowMayAskFor(GLOW_PERMISSIONS)) {
        Toast.makeText(this, phoneText("android.journal.couldn.t.save.that.try"), Toast.LENGTH_SHORT).show()
        return
    }
    leave()
    runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
}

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
    onJournalMissing: () -> Unit = {},
    onConsumePendingGlow: (Long) -> Unit = {},
    onDismissJournalForGlow: () -> Unit = {},
    afterTile: (() -> Unit) -> Unit = { it() },
    platformAdmits: (Int, String?) -> Boolean = SolstoneTileHost::platformAdmits,
    cameraLenses: (Context) -> Pair<Set<String>, Boolean> = { ctx ->
        GlowLenses(ctx).let { it.ids.keys to it.dual }
    },
    permissionGranted: (String) -> Boolean = activity::granted,
): PhoneGlowBinding? {
    val glow = (activity.application as PhoneApplication).glow
    val supported by glow.supported.collectAsState()
    val settled by glow.settled.collectAsState()
    val ready by glow.ready.collectAsState()
    val peer = glow.peer.collectAsState().value
    val failed by glow.failed.collectAsState()
    val unavailable by glow.openFailed.collectAsState()
    val conflicts by glow.conflicts.collectAsState()
    var settings by remember(peer) { mutableStateOf(false) }
    var guide by remember(peer) { mutableStateOf<GlowGuide?>(null) }
    var pendingGuideTyping by remember(peer) { mutableStateOf(false) }
    var started by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    var resumeGeneration by remember { mutableIntStateOf(0) }
    val lifecycleOwner = LocalLifecycleOwner.current
    var provider by remember(activity) {
        mutableStateOf(runCatching { WebViewCompat.getCurrentWebViewPackage(activity) }.getOrNull())
    }
    DisposableEffect(lifecycleOwner, activity) {
        started = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        val observer = LifecycleEventObserver { _, event ->
            started = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
            resumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            if (event == Lifecycle.Event.ON_RESUME) {
                provider = runCatching { WebViewCompat.getCurrentWebViewPackage(activity) }.getOrNull()
                resumeGeneration++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val modern = platformAdmits(Build.VERSION.SDK_INT, provider?.versionName)
    val canOpen = supported && modern && ready && peer != null
    val canShowSettings = peer != null && (supported || !modern)
    val canShowPreview = canShowSettings && supported && modern
    LaunchedEffect(canShowSettings) {
        if (!canShowSettings && settings) settings = false
    }
    LaunchedEffect(guide, canOpen, canShowPreview) {
        if (shouldClearGlowGuide(guide, canOpen, canShowPreview)) {
            guide = null
            pendingGuideTyping = false
        }
    }
    fun start(disclosed: String? = null, typing: Boolean = false) {
        if (canOpen && Build.VERSION.SDK_INT >= 30) afterTile {
            activity.startActivity(Intent(activity, GlowActivity::class.java).apply {
                if (disclosed != null) putExtra("disclosedCamera", disclosed)
                if (typing) putExtra(GLOW_EXTRA_START_TYPING, true)
            })
        }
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
            PendingGlowAction.OpenJournalSetup -> {
                onConsumePendingGlow(request.id)
                onJournalMissing()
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
                        key(peer) { GlowConflicts(conflicts, glow::discardConflicts) }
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
                                        .onFailure { runCatching { activity.startActivity(Intent(Settings.ACTION_SETTINGS)) } }
                                }) { Text(glowText("state.android.webview.floor.cta")) }
                            }
                            !ready -> {
                                Text(glowText("state.not.ready"))
                                TextButton(onClick = { SyncScheduler.enqueueFollowUp(activity, phoneSpec.stream) }) {
                                    Text(glowText("state.not.ready.retry"))
                                }
                                if (canShowPreview) {
                                    TextButton(onClick = { guide = GlowGuide.Preview }) {
                                        Text(glowText("settings.guide.button"))
                                    }
                                }
                            }
                            else -> GlowChoices(
                                activity = activity,
                                glow = glow,
                                resumeGeneration = resumeGeneration,
                                cameraLenses = cameraLenses,
                                permissionGranted = permissionGranted,
                            ) { guide = GlowGuide.Preview }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { settings = false }) { Text(glowText("guide.mobile.cta")) } },
            )
        }
        val shown = guide
        if (shown != null && canShowGlowGuide(shown, canOpen, canShowPreview)) {
            val prefs = glow.preferences
            val (lensKeys, dual) = remember(shown, peer) { cameraLenses(activity) }
            val layout = remember(shown, peer) { glowCameraLayout(prefs.getString("camera", null), lensKeys, dual) }
            val access = remember(shown, peer, resumeGeneration) {
                readGlowGuideAccess(
                    activity = activity,
                    glowPreferences = prefs,
                    captureRequests = CapturePermissionRequestStore(activity),
                    permissionGranted = permissionGranted,
                )
            }
            GlowGuideHost(
                mode = shown,
                layout = layout,
                dual = dual,
                access = access,
                hostStarted = started,
                hostResumed = resumed,
                onDismiss = {
                    guide = null
                    pendingGuideTyping = false
                },
                onAccept = {
                    val openTyping = pendingGuideTyping
                    guide = null
                    pendingGuideTyping = false
                    val disclosed = glowGuideDisclosedCamera(layout, access.cameraDenied)
                    shown.accept({ glow.acknowledge(peer) }) { start(disclosed, typing = openTyping) }
                },
            )
        }
    }
    if (!supported || !canShowSettings) return null
    return PhoneGlowBinding(
        settings = { settings = true },
        open = if (canOpen) ({
            glow.openFailed.value = false
            pendingGuideTyping = false
            if (glow.guided(peer)) start() else afterTile { guide = GlowGuide.FirstUse }
        }) else null,
        notice = when {
            failed -> glowText("state.save.failed.generic")
            unavailable -> glowText("state.open.failed")
            conflicts.isNotEmpty() -> glowRefusedText(conflicts.size)
            else -> null
        },
    )
}

private fun glowRefusedText(count: Int) = if (count == 1) glowText("state.send.conflict")
    else phoneText("android.glow.state.send.conflict.count", "count" to count)

internal const val GLOW_DELETE_ACTION_KEY = "android.glow.delete"

internal fun glowDeleteActionText(): String = phoneText(GLOW_DELETE_ACTION_KEY)

internal fun glowDeleteConfirmTitle(count: Int): String =
    if (count == 1) glowText("remove.title") else phoneText("android.glow.remove.title.count", "count" to count)

internal fun glowDeleteConfirmBody(count: Int): String =
    glowText(if (count == 1) "remove.body" else "remove.body.many")

/** No retry: the journal has already answered, and sending the same glow again gets the same answer. */
@Composable
internal fun GlowConflicts(refused: Set<String>, discard: (Set<String>, (String?) -> Unit) -> Unit) {
    var failure by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf(false) }
    failure?.let { detail ->
        val context = LocalContext.current
        var expanded by remember(detail) { mutableStateOf(false) }
        Text(glowText("remove.failed"), color = MaterialTheme.colorScheme.error)
        TextButton(onClick = { expanded = !expanded }) { Text(phoneText("android.migration.technical.details")) }
        if (expanded) Text(detail)
        TextButton(onClick = { context.openUrl(SUPPORT_SITE_URL) }) { Text(phoneText("android.shelf.get.help")) }
    }
    if (refused.isEmpty()) return
    // The glows the question was asked about. One refused while it is open is not part of the answer.
    var confirming by remember { mutableStateOf<Set<String>?>(null) }
    Text(glowRefusedText(refused.size))
    TextButton(enabled = !removing, onClick = { confirming = refused }) { Text(glowDeleteActionText()) }
    confirming?.let { asked -> AlertDialog(
        onDismissRequest = { confirming = null },
        title = { Text(glowDeleteConfirmTitle(asked.size)) },
        text = { Text(glowDeleteConfirmBody(asked.size), Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(onClick = {
                confirming = null
                removing = true
                failure = null
                discard(asked) { detail ->
                    removing = false
                    failure = detail
                }
            }) { Text(glowDeleteActionText(), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(onClick = { confirming = null }) { Text(phoneText("android.phone.cancel")) }
        },
    ) }
}

@Composable
private fun GlowChoices(
    activity: Activity,
    glow: PhoneGlow,
    resumeGeneration: Int,
    cameraLenses: (Context) -> Pair<Set<String>, Boolean>,
    permissionGranted: (String) -> Boolean,
    guide: () -> Unit,
) {
    val prefs = glow.preferences
    val micGranted = remember(resumeGeneration) { permissionGranted(Manifest.permission.RECORD_AUDIO) }
    val cameraGranted = remember(resumeGeneration) { permissionGranted(Manifest.permission.CAMERA) }
    @Composable fun choices(key: String, initial: String?, options: List<Pair<String, String>>) {
        var selected by remember(key) { mutableStateOf(initial) }
        if (key == "camera" && selected == null) Text(glowText("state.camera.unavailable"))
        for ((value, title) in options) {
            TextButton(onClick = {
                selected = value
                prefs.edit().putString(key, value).apply()
                if (key == "scene") glow.sceneChanged()
            }, modifier = Modifier.fillMaxWidth()) {
                RadioButton(selected == value, onClick = null)
                Text(title, Modifier.padding(start = 12.dp).weight(1f), textAlign = TextAlign.Start)
            }
        }
    }
    @Composable fun heading(key: String) {
        Text(glowText("settings.$key"), Modifier.padding(top = 14.dp), style = MaterialTheme.typography.titleMedium)
    }
    @Composable fun permission(key: String) {
        Text(glowText("settings.$key.denied"))
        TextButton(onClick = { activity.openGlowPermissionSettings() }) { Text(glowText("settings.open.os.settings")) }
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
        val formattedSensitivity = NumberFormat.getNumberInstance(numberLocale()).apply {
            minimumFractionDigits = 1
            maximumFractionDigits = 1
        }.format(sensitivity)
        Text("${formattedSensitivity}×")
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
    if (!micGranted) permission("mic")
    heading("cameras.label")
    val (lensKeys, dual) = remember(activity) { cameraLenses(activity) }
    val layouts = listOf("rear", "front").filter { it in lensKeys } + (if (dual) listOf("both") else emptyList()) + "off"
    val selected = glowCameraSelection(prefs.getString("camera", null), lensKeys, dual)
    choices("camera", selected, layouts.map { it to glowText("settings.cameras.$it") })
    if (!cameraGranted) permission("cameras")
    TextButton(onClick = guide) { Text(glowText("settings.guide.button")) }
}
