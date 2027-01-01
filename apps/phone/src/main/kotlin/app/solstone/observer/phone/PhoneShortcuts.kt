// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import androidx.webkit.WebViewCompat
import app.solstone.core.i18n.phoneText
import app.solstone.platform.fgs.captureForegroundTypeForSourceId
import app.solstone.platform.fgs.capturePermission
import app.solstone.platform.tilehost.SolstoneTileHost

internal const val ACTION_SHORTCUT_TOGGLE_AUDIO = "app.solstone.observer.phone.action.SHORTCUT_TOGGLE_AUDIO"
internal const val ACTION_SHORTCUT_OPEN_GLOW = "app.solstone.observer.phone.action.SHORTCUT_OPEN_GLOW"
internal const val ACTION_SHORTCUT_OPEN_JOURNAL = "app.solstone.observer.phone.action.SHORTCUT_OPEN_JOURNAL"

/**
 * The home-screen widget's switch, asking for audio on. ⚠ Not the toggle: the widget can be drawn behind what is
 * running, and a tap on a switch that reads off must never turn audio off.
 */
internal const val ACTION_WIDGET_START_AUDIO = "app.solstone.observer.phone.action.WIDGET_START_AUDIO"
internal const val EXTRA_SHORTCUT_TRIGGER_SOURCE = "app.solstone.observer.phone.extra.TRIGGER_SOURCE"
internal const val EXTRA_SHORTCUT_START_TYPING = "app.solstone.observer.phone.extra.START_TYPING"

internal const val TRIGGER_SOURCE_SHORTCUT = "shortcut"
internal const val TRIGGER_SOURCE_TILE = "tile"
internal const val TRIGGER_SOURCE_WIDGET = "widget"

internal const val SHORTCUT_ID_OPEN_GLOW = "open_glow"
internal const val SHORTCUT_ID_TYPE_GLOW = "type_glow"

internal const val PENDING_SHORTCUT_GLOW_TIMEOUT_MS = 10_000L
internal const val KEYED_ADMISSION_WAIT_MS = 5_000L
internal const val EXTERNAL_AUDIO_SOURCE_TTL_MS = 5_000L
internal const val AWAITING_PERMISSION_FOCUS_TIMEOUT_MS = 1_500L

internal const val GLOW_EXTRA_START_TYPING = "startTyping"
internal const val GLOW_PREFERENCES = "glow"
internal const val GLOW_PREF_LEGACY_REQUESTED = "requested"
internal const val GLOW_PREF_REQUESTED_MIC = "requestedMic"
internal const val GLOW_PREF_REQUESTED_CAMERA = "requestedCamera"

internal data class PendingShortcutGlow(
    val id: Long,
    val typing: Boolean,
    val armedAtElapsedMs: Long,
)

internal fun clearPendingGlow(
    current: PendingShortcutGlow?,
    matchingId: Long?,
): PendingShortcutGlow? = when {
    current == null -> null
    matchingId == null || current.id == matchingId -> null
    else -> current
}

internal sealed interface ShortcutDispatch {
    data object Ignore : ShortcutDispatch
    data class ToggleAudio(val source: String?) : ShortcutDispatch
    data object StartAudioFromWidget : ShortcutDispatch
    data class OpenGlow(val startTyping: Boolean, val source: String?) : ShortcutDispatch
    data class OpenJournal(val source: String?) : ShortcutDispatch
}

internal fun parseShortcutDispatch(
    action: String?,
    flags: Int,
    rawTriggerSource: String?,
    startTyping: Boolean,
): ShortcutDispatch {
    if ((flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) {
        return ShortcutDispatch.Ignore
    }
    val source = rawTriggerSource.takeIf { it == TRIGGER_SOURCE_SHORTCUT || it == TRIGGER_SOURCE_TILE }
    return when (action) {
        ACTION_SHORTCUT_TOGGLE_AUDIO -> ShortcutDispatch.ToggleAudio(source)
        ACTION_WIDGET_START_AUDIO -> ShortcutDispatch.StartAudioFromWidget
        ACTION_SHORTCUT_OPEN_GLOW -> ShortcutDispatch.OpenGlow(startTyping = startTyping, source = source)
        ACTION_SHORTCUT_OPEN_JOURNAL -> ShortcutDispatch.OpenJournal(source)
        else -> ShortcutDispatch.Ignore
    }
}

internal enum class AudioToggleAction {
    OPEN_SHELL,
    STOP,
    NO_OP,
    OPEN_AUDIO_SOURCE,
    START,
}

internal data class ExternalAudioState(
    val fgsLive: Boolean,
    val micHeld: Boolean,
    val audioWishOn: Boolean,
    val switchesUnreadable: Boolean = false,
)

internal fun decideAudioToggle(
    ageClosed: Boolean,
    fgsLive: Boolean,
    micHeld: Boolean,
    audioWishOn: Boolean,
    micGranted: Boolean,
    isKeyguardLocked: Boolean,
    switchesUnreadable: Boolean = false,
): AudioToggleAction = when {
    ageClosed -> AudioToggleAction.OPEN_SHELL
    fgsLive && (micHeld || audioWishOn) -> AudioToggleAction.STOP
    isKeyguardLocked -> AudioToggleAction.NO_OP
    switchesUnreadable -> AudioToggleAction.OPEN_AUDIO_SOURCE
    !micGranted -> AudioToggleAction.OPEN_AUDIO_SOURCE
    else -> AudioToggleAction.START
}

internal enum class AudioTileVisualState {
    UNAVAILABLE,
    ACTIVE,
    INACTIVE,
}

internal data class AudioTilePresentation(
    val state: AudioTileVisualState,
    val subtitle: String?,
)

internal fun decideAudioTilePresentation(
    ageClosed: Boolean,
    fgsLive: Boolean,
    audioChecked: Boolean,
    needsAttention: Boolean,
    stateWord: String,
    needsAttentionWord: String,
): AudioTilePresentation = when {
    ageClosed -> AudioTilePresentation(AudioTileVisualState.UNAVAILABLE, null)
    needsAttention -> AudioTilePresentation(AudioTileVisualState.INACTIVE, needsAttentionWord)
    fgsLive && audioChecked -> AudioTilePresentation(AudioTileVisualState.ACTIVE, stateWord)
    else -> AudioTilePresentation(AudioTileVisualState.INACTIVE, stateWord)
}

internal sealed interface GlowShortcutState {
    data object Enabled : GlowShortcutState
    data class Disabled(val messageKey: String) : GlowShortcutState
}

internal fun decideGlowShortcutSet(
    buildEnabled: Boolean,
    sdkInt: Int,
    platformAdmits: Boolean,
    ageClosed: Boolean,
): GlowShortcutState = when {
    !buildEnabled || ageClosed -> GlowShortcutState.Disabled("android.shortcut.glow.unavailable")
    sdkInt < 30 -> GlowShortcutState.Disabled("android.glow.state.android.os.floor")
    !platformAdmits -> GlowShortcutState.Disabled("android.glow.state.android.webview.floor")
    else -> GlowShortcutState.Enabled
}

internal sealed interface PendingGlowAction {
    data object Clear : PendingGlowAction
    data object Wait : PendingGlowAction
    data object OpenJournalSetup : PendingGlowAction
    data object OpenGlowSettings : PendingGlowAction
    data class ShowFirstUseGuide(val typing: Boolean) : PendingGlowAction
    data class LaunchGlow(val typing: Boolean) : PendingGlowAction
}

internal fun decideGlowPendingResolution(
    settled: Boolean,
    ageClosed: Boolean,
    platformAdmits: Boolean,
    supported: Boolean,
    ready: Boolean,
    paired: Boolean,
    guided: Boolean,
    typing: Boolean,
    blockedByPairingOrMark: Boolean,
    expired: Boolean,
): PendingGlowAction = when {
    ageClosed || expired -> PendingGlowAction.Clear
    !settled || blockedByPairingOrMark -> PendingGlowAction.Wait
    !paired && platformAdmits -> PendingGlowAction.OpenJournalSetup
    !paired -> PendingGlowAction.Clear
    !platformAdmits -> PendingGlowAction.OpenGlowSettings
    !supported -> PendingGlowAction.Clear
    !ready -> PendingGlowAction.OpenGlowSettings
    !guided -> PendingGlowAction.ShowFirstUseGuide(typing)
    else -> PendingGlowAction.LaunchGlow(typing)
}

internal fun decideInitialGlowPermissions(
    initialTyping: Boolean,
    micGranted: Boolean,
    micRequested: Boolean,
    cameraGranted: Boolean,
    cameraRequested: Boolean,
): List<String> = buildList {
    if (!initialTyping && !micGranted && !micRequested) add(Manifest.permission.RECORD_AUDIO)
    if (!cameraGranted && !cameraRequested) add(Manifest.permission.CAMERA)
}

/** The capture permissions glow uses. */
internal val GLOW_PERMISSIONS = listOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)

/** Whether glow has asked for a permission, accounting for the legacy shared flag. */
internal fun glowAskedForPermission(
    bothRequested: Boolean,
    permissionRequested: Boolean,
): Boolean = bothRequested || permissionRequested

internal fun glowAskedForMic(preferences: SharedPreferences): Boolean =
    glowAskedForPermission(
        bothRequested = preferences.getBoolean(GLOW_PREF_LEGACY_REQUESTED, false),
        permissionRequested = preferences.getBoolean(GLOW_PREF_REQUESTED_MIC, false),
    )

internal fun glowAskedForCamera(preferences: SharedPreferences): Boolean =
    glowAskedForPermission(
        bothRequested = preferences.getBoolean(GLOW_PREF_LEGACY_REQUESTED, false),
        permissionRequested = preferences.getBoolean(GLOW_PREF_REQUESTED_CAMERA, false),
    )

/** Whether glow has asked for the permission [sourceId] captures with. The oldest flag covered both. */
internal fun glowAskedForSource(
    sourceId: String,
    bothRequested: Boolean,
    micRequested: Boolean,
    cameraRequested: Boolean,
): Boolean = when (captureForegroundTypeForSourceId(sourceId)?.let(::capturePermission)) {
    Manifest.permission.RECORD_AUDIO -> glowAskedForPermission(bothRequested, micRequested)
    Manifest.permission.CAMERA -> glowAskedForPermission(bothRequested, cameraRequested)
    else -> false
}

internal fun glowAskedForSource(context: Context, sourceId: String): Boolean {
    val prefs = context.getSharedPreferences(GLOW_PREFERENCES, Context.MODE_PRIVATE)
    return glowAskedForSource(
        sourceId = sourceId,
        bothRequested = prefs.getBoolean(GLOW_PREF_LEGACY_REQUESTED, false),
        micRequested = prefs.getBoolean(GLOW_PREF_REQUESTED_MIC, false),
        cameraRequested = prefs.getBoolean(GLOW_PREF_REQUESTED_CAMERA, false),
    )
}

internal data class GlowPermissionFlagUpdates(
    val writeMicRequested: Boolean,
    val writeCameraRequested: Boolean,
)

internal fun glowPermissionFlagsToWrite(requested: Collection<String>): GlowPermissionFlagUpdates =
    GlowPermissionFlagUpdates(
        writeMicRequested = Manifest.permission.RECORD_AUDIO in requested,
        writeCameraRequested = Manifest.permission.CAMERA in requested,
    )

internal fun shouldTickKeepGlowAlive(
    visible: Boolean,
    hasCapture: Boolean,
    ended: Boolean,
    top: Boolean,
    authorized: Boolean,
    keyguardLocked: Boolean,
    interrupted: Boolean,
    permissionDialogInFlight: Boolean,
): Boolean = visible && hasCapture && !ended && authorized && !keyguardLocked && !interrupted &&
    (top || permissionDialogInFlight)

internal fun shouldClearAbandonedPermissionRequest(
    requesting: Boolean,
    pausedWhileRequesting: Boolean,
): Boolean = requesting && pausedWhileRequesting

internal fun isPermissionFocusWaitActive(
    awaitingUntilElapsedMs: Long,
    nowElapsedMs: Long,
): Boolean = awaitingUntilElapsedMs > 0L && nowElapsedMs < awaitingUntilElapsedMs

internal fun resolveExternalAudioTriggerSource(
    pendingSource: String?,
    pendingAtElapsedMs: Long,
    nowElapsedMs: Long,
): String = if (
    pendingSource != null &&
    nowElapsedMs - pendingAtElapsedMs in 0..EXTERNAL_AUDIO_SOURCE_TTL_MS
) {
    pendingSource
} else {
    TRIGGER_SOURCE_WIDGET
}

internal fun platformAdmitsGlow(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < 30) return false
    val version = runCatching { WebViewCompat.getCurrentWebViewPackage(context)?.versionName }.getOrNull()
    return SolstoneTileHost.platformAdmits(Build.VERSION.SDK_INT, version)
}

internal object PhoneShortcuts {
    private val glowShortcutIds = listOf(SHORTCUT_ID_OPEN_GLOW, SHORTCUT_ID_TYPE_GLOW)

    fun refresh(context: Context) {
        val appContext = context.applicationContext
        val manager = appContext.getSystemService(ShortcutManager::class.java) ?: return
        val state = decideGlowShortcutSet(
            buildEnabled = BuildConfig.GLOW,
            sdkInt = Build.VERSION.SDK_INT,
            platformAdmits = platformAdmitsGlow(appContext),
            ageClosed = AgeSignalGate.closed(),
        )
        runCatching {
            when (state) {
                GlowShortcutState.Enabled -> {
                    val openLabel = phoneText("android.shortcut.glow.open")
                    val typeLabel = phoneText("android.shortcut.glow.type")
                    val desired = listOf(
                        Triple(SHORTCUT_ID_OPEN_GLOW, openLabel, 0),
                        Triple(SHORTCUT_ID_TYPE_GLOW, typeLabel, 1),
                    )
                    val current = manager.dynamicShortcuts
                        .sortedBy { it.rank }
                        .map { Triple(it.id, it.shortLabel?.toString(), it.rank) }
                    val anyPinnedDisabled = manager.pinnedShortcuts.any { it.id in glowShortcutIds && !it.isEnabled }
                    if (current != desired) {
                        val shortcuts = listOf(
                            buildGlowShortcut(
                                context = appContext,
                                id = SHORTCUT_ID_OPEN_GLOW,
                                label = openLabel,
                                iconRes = R.drawable.shortcut_glow,
                                startTyping = false,
                                rank = 0,
                            ),
                            buildGlowShortcut(
                                context = appContext,
                                id = SHORTCUT_ID_TYPE_GLOW,
                                label = typeLabel,
                                iconRes = R.drawable.shortcut_glow_type,
                                startTyping = true,
                                rank = 1,
                            ),
                        )
                        if (!manager.setDynamicShortcuts(shortcuts)) {
                            PhoneDiagLog.appendRaw("kind=shortcuts action=set_dynamic_rate_limited count=${shortcuts.size}")
                        }
                    }
                    if (current != desired || anyPinnedDisabled) {
                        manager.enableShortcuts(glowShortcutIds)
                    }
                }
                is GlowShortcutState.Disabled -> {
                    val message = phoneText(state.messageKey)
                    val hadDynamic = manager.dynamicShortcuts.isNotEmpty()
                    val needsDisable = hadDynamic || manager.pinnedShortcuts.any {
                        it.id in glowShortcutIds && (it.isEnabled || it.disabledMessage?.toString() != message)
                    }
                    if (hadDynamic && !manager.setDynamicShortcuts(emptyList())) {
                        PhoneDiagLog.appendRaw("kind=shortcuts action=set_dynamic_rate_limited count=0")
                    }
                    if (needsDisable) {
                        manager.disableShortcuts(glowShortcutIds, message)
                    }
                }
            }
        }.onFailure { e ->
            PhoneDiagLog.appendRaw("kind=shortcuts action=refresh_failed error=${e.javaClass.simpleName}")
        }
    }

    private fun buildGlowShortcut(
        context: Context,
        id: String,
        label: String,
        iconRes: Int,
        startTyping: Boolean,
        rank: Int,
    ): ShortcutInfo {
        val intent = Intent(ACTION_SHORTCUT_OPEN_GLOW)
            .setClassName(context.packageName, ShortcutDispatchActivity::class.java.name)
            .putExtra(EXTRA_SHORTCUT_START_TYPING, startTyping)
            .putExtra(EXTRA_SHORTCUT_TRIGGER_SOURCE, TRIGGER_SOURCE_SHORTCUT)
        return ShortcutInfo.Builder(context, id)
            .setActivity(ComponentName(context.packageName, PhoneShellActivity::class.java.name))
            .setShortLabel(label)
            .setLongLabel(label)
            .setIcon(Icon.createWithResource(context, iconRes))
            .setIntent(intent)
            .setRank(rank)
            .build()
    }
}
