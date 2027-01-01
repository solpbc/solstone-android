// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

internal const val GLOW_GUIDE_TITLE_KEY = "guide.mobile.title"
internal const val GLOW_GUIDE_CTA_KEY = "guide.mobile.cta"
internal const val GLOW_GUIDE_PAUSE_A11Y_KEY = "guide.motion.pause.a11y"
internal const val GLOW_GUIDE_PLAY_A11Y_KEY = "guide.motion.play.a11y"
internal const val GLOW_GUIDE_WIDE_BREAKPOINT_DP = 560
private const val GLOW_GUIDE_INITIAL_OFFSET_FRACTION = 0.12f
private const val GLOW_GUIDE_MAX_FRAME_DT_MS = 80f

internal enum class GlowGuideCamera {
    FRONT,
    REAR,
    BOTH,
    OFF,
}

internal fun glowGuideCamera(layout: String): GlowGuideCamera = when (layout) {
    "front" -> GlowGuideCamera.FRONT
    "rear" -> GlowGuideCamera.REAR
    "both" -> GlowGuideCamera.BOTH
    else -> GlowGuideCamera.OFF
}

internal enum class GlowGuideScene(val durationMs: Float) {
    OPEN_ANDROID(3400f),
    MODE_MOBILE(5000f),
    CAM_SWITCH_DUAL(4400f),
    CAM_SWITCH_SINGLE(3400f),
    CAM_OPEN_OFF(3400f),
    CAM_MOVE(3600f),
    CAM_PINCH(4500f),
    CLOSE_ANDROID(3400f),
}

internal data class GlowGuideTile(
    val scene: GlowGuideScene,
    val titleKey: String,
    val captionKey: String,
)

internal data class GlowGuideAccess(
    val microphoneDenied: Boolean = false,
    val cameraDenied: Boolean = false,
)

/**
 * On Android a permission counts as refused for the glow guide when it is not granted and either
 * glow has already asked (glow only asks once per permission) or an outside source asked and
 * Android will no longer show the runtime dialog (`!shouldShowRationale`).
 */
internal fun isGlowGuidePermissionDenied(
    granted: Boolean,
    askedByGlow: Boolean,
    askedOutsideGlow: Boolean,
    shouldShowRationale: Boolean,
): Boolean = !granted && (askedByGlow || (askedOutsideGlow && !shouldShowRationale))

internal fun readGlowGuideAccess(
    activity: Activity,
    glowPreferences: SharedPreferences,
    captureRequests: CapturePermissionRequestStore,
    permissionGranted: (String) -> Boolean = activity::granted,
): GlowGuideAccess = GlowGuideAccess(
    microphoneDenied = isGlowGuidePermissionDenied(
        granted = permissionGranted(Manifest.permission.RECORD_AUDIO),
        askedByGlow = glowAskedForMic(glowPreferences),
        askedOutsideGlow = captureRequests.wasRequested("audio"),
        shouldShowRationale = activity.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO),
    ),
    cameraDenied = isGlowGuidePermissionDenied(
        granted = permissionGranted(Manifest.permission.CAMERA),
        askedByGlow = glowAskedForCamera(glowPreferences),
        askedOutsideGlow = captureRequests.wasRequested("camera"),
        shouldShowRationale = activity.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA),
    ),
)

internal fun glowGuideEffectiveCamera(
    setting: GlowGuideCamera,
    cameraDenied: Boolean,
): GlowGuideCamera = if (cameraDenied) GlowGuideCamera.OFF else setting

internal fun glowGuideDisclosedCamera(
    layout: String,
    cameraDenied: Boolean,
): String = if (cameraDenied) "off" else layout

internal fun glowGuideLeadKey(camera: GlowGuideCamera): String = when (camera) {
    GlowGuideCamera.FRONT -> "guide.mobile.body.front"
    GlowGuideCamera.REAR -> "guide.mobile.body.rear"
    GlowGuideCamera.BOTH -> "guide.mobile.body.both"
    GlowGuideCamera.OFF -> "guide.mobile.body.cameras.off"
}

internal fun glowGuideLeadKeys(
    setting: GlowGuideCamera,
    access: GlowGuideAccess = GlowGuideAccess(),
): List<String> = when {
    access.microphoneDenied && access.cameraDenied -> listOf("guide.mobile.body.typingonly")
    access.microphoneDenied && setting == GlowGuideCamera.OFF -> listOf("guide.mobile.body.micdeniedcamerasoff")
    access.microphoneDenied -> listOf("guide.mobile.body.micdenied")
    access.cameraDenied -> listOf("guide.mobile.body.cameras.off", "settings.cameras.denied")
    else -> listOf(glowGuideLeadKey(setting))
}

internal fun glowGuideTiles(camera: GlowGuideCamera, dual: Boolean): List<GlowGuideTile> {
    val open = GlowGuideTile(
        scene = GlowGuideScene.OPEN_ANDROID,
        titleKey = "guide.tile.open.title",
        captionKey = "guide.tile.open.caption.android",
    )
    val mode = GlowGuideTile(
        scene = GlowGuideScene.MODE_MOBILE,
        titleKey = "guide.tile.mode.title",
        captionKey = "guide.tile.mode.caption.android",
    )
    val finish = GlowGuideTile(
        scene = GlowGuideScene.CLOSE_ANDROID,
        titleKey = "guide.tile.finish.title",
        captionKey = "guide.tile.finish.caption.android",
    )
    if (camera == GlowGuideCamera.OFF) {
        return listOf(
            open,
            mode,
            GlowGuideTile(
                scene = GlowGuideScene.CAM_OPEN_OFF,
                titleKey = "guide.tile.camera.on.title",
                captionKey = "guide.tile.camera.on.caption",
            ),
            finish,
        )
    }
    val switchTile = if (dual) {
        GlowGuideTile(
            scene = GlowGuideScene.CAM_SWITCH_DUAL,
            titleKey = "guide.tile.camera.switch.title",
            captionKey = "guide.tile.camera.switch.caption.dual",
        )
    } else {
        GlowGuideTile(
            scene = GlowGuideScene.CAM_SWITCH_SINGLE,
            titleKey = "guide.tile.camera.switch.title",
            captionKey = "guide.tile.camera.switch.caption.single",
        )
    }
    return listOf(
        open,
        mode,
        switchTile,
        GlowGuideTile(
            scene = GlowGuideScene.CAM_MOVE,
            titleKey = "guide.tile.camera.move.title",
            captionKey = "guide.tile.camera.move.caption",
        ),
        GlowGuideTile(
            scene = GlowGuideScene.CAM_PINCH,
            titleKey = "guide.tile.camera.resize.title",
            captionKey = "guide.tile.camera.resize.caption",
        ),
        finish,
    )
}

internal fun glowGuideFooterKeys(
    camera: GlowGuideCamera,
    cameraDenied: Boolean,
): List<String> = buildList {
    add("guide.footer.shortcuts.android")
    if (camera == GlowGuideCamera.OFF && !cameraDenied) {
        add("guide.footer.cameras.off")
    }
    add("guide.footer.android")
}

/** One column fewer under large text, where a tile is narrower than the longest words in it. */
internal fun glowGuideColumns(widthDp: Int, tileCount: Int, fontScale: Float = 1f): Int {
    val columns = if (widthDp > GLOW_GUIDE_WIDE_BREAKPOINT_DP && tileCount >= 5) 3 else 2
    return if (fontScale >= 1.5f) columns - 1 else columns
}

internal fun glowGuideUseBottomSheet(mode: GlowGuide, widthDp: Int): Boolean =
    mode == GlowGuide.Preview && widthDp <= GLOW_GUIDE_WIDE_BREAKPOINT_DP

internal fun canShowGlowGuide(
    mode: GlowGuide?,
    canOpen: Boolean,
    canShowPreview: Boolean,
): Boolean = when (mode) {
    null -> false
    GlowGuide.FirstUse -> canOpen
    GlowGuide.Preview -> canShowPreview
}

internal fun shouldClearGlowGuide(
    mode: GlowGuide?,
    canOpen: Boolean,
    canShowPreview: Boolean,
): Boolean = mode != null && !canShowGlowGuide(mode, canOpen, canShowPreview)

internal fun isGlowAnimatorScaleReduced(scale: Float): Boolean = scale == 0f

internal fun advanceGlowGuideElapsed(
    elapsedMs: Float,
    deltaMs: Float,
    durationMs: Float,
): Float {
    if (durationMs <= 0f || !deltaMs.isFinite()) return elapsedMs
    val dt = deltaMs.coerceIn(0f, GLOW_GUIDE_MAX_FRAME_DT_MS)
    val base = if (elapsedMs.isFinite() && elapsedMs >= 0f) elapsedMs else 0f
    return (base + dt) % durationMs
}

internal fun normalizeGlowGuideT(
    elapsedMs: Float,
    isStatic: Boolean,
    durationMs: Float,
): Float {
    if (isStatic || durationMs <= 0f) return 0f
    return (elapsedMs / durationMs).coerceIn(0f, 1f)
}

internal data class GlowGuidePlayback(
    val activeIndex: Int,
    val userPaused: Boolean,
    val elapsedMs: Float,
    val reducedMotion: Boolean,
    val restartToken: Int = 0,
) {
    val shouldTick: Boolean
        get() = !reducedMotion && !userPaused

    fun isTileActive(index: Int): Boolean = !reducedMotion && index == activeIndex

    fun isTileStatic(index: Int): Boolean = reducedMotion || index != activeIndex

    fun normalizedT(index: Int, durationMs: Float): Float =
        normalizeGlowGuideT(elapsedMs, isTileStatic(index), durationMs)

    fun toggleA11yKey(): String = if (userPaused) GLOW_GUIDE_PLAY_A11Y_KEY else GLOW_GUIDE_PAUSE_A11Y_KEY

    fun select(index: Int, tileCount: Int): GlowGuidePlayback {
        if (tileCount <= 0 || index !in 0 until tileCount) return this
        if (reducedMotion) return this
        return copy(
            activeIndex = index,
            userPaused = false,
            elapsedMs = 0f,
            restartToken = restartToken + 1,
        )
    }

    fun togglePause(): GlowGuidePlayback {
        if (reducedMotion) return this
        return copy(userPaused = !userPaused)
    }

    fun withReducedMotion(enabled: Boolean): GlowGuidePlayback =
        if (enabled == reducedMotion) this else copy(reducedMotion = enabled)

    fun advance(deltaMs: Float, durationMs: Float): GlowGuidePlayback {
        if (!shouldTick) return this
        val next = advanceGlowGuideElapsed(elapsedMs, deltaMs, durationMs)
        return if (next == elapsedMs) this else copy(elapsedMs = next)
    }

    companion object {
        fun initial(
            mode: GlowGuide,
            tiles: List<GlowGuideTile>,
            reducedMotion: Boolean,
        ): GlowGuidePlayback {
            val preferred = if (mode == GlowGuide.FirstUse) 1 else 0
            val index = if (preferred < tiles.size) preferred else 0
            val initialElapsed = if (reducedMotion || tiles.isEmpty()) {
                0f
            } else {
                tiles[index].scene.durationMs * GLOW_GUIDE_INITIAL_OFFSET_FRACTION
            }
            return GlowGuidePlayback(
                activeIndex = index,
                userPaused = false,
                elapsedMs = initialElapsed,
                reducedMotion = reducedMotion,
            )
        }
    }
}

private data class GlowGuideColors(
    val bg: Color,
    val stage: Color,
    val ink: Color,
    val soft: Color,
    val faint: Color,
    val line: Color,
    val line2: Color,
    val accent: Color,
    val accentPressed: Color,
    val accentLine: Color,
    val ctaInk: Color,
)

private fun glowGuideColors(dark: Boolean): GlowGuideColors = if (dark) {
    GlowGuideColors(
        bg = Color(0xFF2B231C),
        stage = Color(0xFF221C19),
        ink = Color(0xFFFCF3E4),
        soft = Color(0xFFD0C6B8),
        faint = Color(0xFFB0A699),
        line = Color(0xFF403830),
        line2 = Color(0xFF514840),
        accent = Color(0xFFE8913A),
        accentPressed = Color(0xFFDB8330),
        accentLine = Color(0xFFF2A451),
        ctaInk = Color(0xFF1A1A1A),
    )
} else {
    GlowGuideColors(
        bg = Color(0xFFFEFCF8),
        stage = Color(0xFFF4EBD9),
        ink = Color(0xFF1A1A1A),
        soft = Color(0xFF5B5246),
        faint = Color(0xFF6E6453),
        line = Color(0xFFECE3D0),
        line2 = Color(0xFFDFD2B8),
        accent = Color(0xFFE8913A),
        accentPressed = Color(0xFFDB8330),
        accentLine = Color(0xFFB06A1A),
        ctaInk = Color(0xFF1A1A1A),
    )
}

private fun isGlowReducedMotion(context: Context): Boolean =
    !ValueAnimator.areAnimatorsEnabled() || runCatching {
        isGlowAnimatorScaleReduced(
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f),
        )
    }.getOrDefault(false)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GlowGuideHost(
    mode: GlowGuide,
    layout: String,
    dual: Boolean,
    access: GlowGuideAccess,
    hostStarted: Boolean,
    hostResumed: Boolean,
    onDismiss: () -> Unit,
    onAccept: () -> Unit,
) {
    val dark = isSystemInDarkTheme()
    val colors = remember(dark) { glowGuideColors(dark) }
    val scenePalette = remember(dark) { glowGuideScenePalette(dark) }
    val context = LocalContext.current
    val density = LocalDensity.current
    val windowWidthDp = with(density) { LocalWindowInfo.current.containerSize.width.toDp().value.toInt() }
    val wide = windowWidthDp > GLOW_GUIDE_WIDE_BREAKPOINT_DP
    val useSheet = glowGuideUseBottomSheet(mode, windowWidthDp)

    val settingCamera = remember(layout) { glowGuideCamera(layout) }
    val camera = remember(settingCamera, access.cameraDenied) { glowGuideEffectiveCamera(settingCamera, access.cameraDenied) }
    val leadKeys = remember(settingCamera, access) { glowGuideLeadKeys(settingCamera, access) }
    val tiles = remember(camera, dual) { glowGuideTiles(camera, dual) }
    val footerKeys = remember(camera, access.cameraDenied) { glowGuideFooterKeys(camera, access.cameraDenied) }
    val columns = glowGuideColumns(windowWidthDp, tiles.size, density.fontScale)

    var reducedMotion by remember(context) { mutableStateOf(isGlowReducedMotion(context)) }
    LaunchedEffect(hostResumed, context) {
        if (hostResumed) {
            reducedMotion = isGlowReducedMotion(context)
        }
    }

    var playback by remember(mode, tiles) {
        mutableStateOf(GlowGuidePlayback.initial(mode, tiles, reducedMotion))
    }
    // Keep the per-frame clock in a separate state read only inside the active Canvas draw block
    // so ticking does not recompose the guide or re-resolve localized strings every frame.
    val elapsedState = remember(mode, tiles) { mutableFloatStateOf(playback.elapsedMs) }
    LaunchedEffect(reducedMotion) {
        playback = playback.withReducedMotion(reducedMotion)
    }

    LaunchedEffect(playback.shouldTick, playback.activeIndex, playback.restartToken, hostStarted, tiles) {
        if (!playback.shouldTick || !hostStarted) return@LaunchedEffect
        val durationMs = tiles.getOrNull(playback.activeIndex)?.scene?.durationMs ?: return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            withFrameNanos { frameNanos ->
                if (lastNanos != 0L) {
                    val deltaMs = (frameNanos - lastNanos) / 1_000_000f
                    elapsedState.floatValue = advanceGlowGuideElapsed(
                        elapsedMs = elapsedState.floatValue,
                        deltaMs = deltaMs,
                        durationMs = durationMs,
                    )
                }
                lastNanos = frameNanos
            }
        }
    }

    val elapsedMsProvider: () -> Float = { elapsedState.floatValue }
    val onTogglePause: () -> Unit = { playback = playback.togglePause() }
    val onSelectTile: (Int) -> Unit = { index ->
        val next = playback.select(index, tiles.size)
        if (next !== playback) {
            elapsedState.floatValue = next.elapsedMs
            playback = next
        }
    }

    val stageHeight = if (wide) 118.dp else 98.dp

    if (useSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        val sheetRadius = 24.dp
        ModalBottomSheet(
            onDismissRequest = onDismiss,
            modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top)),
            sheetState = sheetState,
            sheetMaxWidth = Dp.Unspecified,
            shape = RoundedCornerShape(topStart = sheetRadius, topEnd = sheetRadius),
            containerColor = colors.bg,
            contentColor = colors.ink,
            tonalElevation = 0.dp,
            dragHandle = null,
            contentWindowInsets = { WindowInsets(0, 0, 0, 0) },
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .topRoundedHairline(radius = sheetRadius, color = colors.line2, strokeWidth = 1.dp)
                    .navigationBarsPadding()
                    .padding(start = 20.dp, top = 10.dp, end = 20.dp, bottom = 24.dp),
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(bottom = 10.dp)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(colors.line2),
                )
                GlowGuideContent(
                    camera = camera,
                    access = access,
                    leadKeys = leadKeys,
                    tiles = tiles,
                    footerKeys = footerKeys,
                    columns = columns,
                    stageHeight = stageHeight,
                    playback = playback,
                    elapsedMsProvider = elapsedMsProvider,
                    colors = colors,
                    scenePalette = scenePalette,
                    onTogglePause = onTogglePause,
                    onSelectTile = onSelectTile,
                    onAccept = onAccept,
                )
            }
        }
    } else {
        Dialog(
            onDismissRequest = onDismiss,
            properties = DialogProperties(
                usePlatformDefaultWidth = false,
                decorFitsSystemWindows = false,
            ),
        ) {
            val horizontalMargin = if (wide) 24.dp else 16.dp
            val maxCardWidth = if (wide) 680.dp else 356.dp
            val cornerRadius = if (wide) 18.dp else 24.dp
            val padTop = if (wide) 22.dp else 20.dp
            val padHorizontal = if (wide) 24.dp else 18.dp
            val padBottom = if (wide) 20.dp else 18.dp
            Surface(
                modifier = Modifier
                    .safeDrawingPadding()
                    .padding(horizontal = horizontalMargin, vertical = 16.dp)
                    .widthIn(max = maxCardWidth)
                    .fillMaxWidth(),
                shape = RoundedCornerShape(cornerRadius),
                color = colors.bg,
                contentColor = colors.ink,
                tonalElevation = 0.dp,
                shadowElevation = 0.dp,
                border = BorderStroke(1.dp, colors.line2),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(
                            start = padHorizontal,
                            top = padTop,
                            end = padHorizontal,
                            bottom = padBottom,
                        ),
                ) {
                    GlowGuideContent(
                        camera = camera,
                        access = access,
                        leadKeys = leadKeys,
                        tiles = tiles,
                        footerKeys = footerKeys,
                        columns = columns,
                        stageHeight = stageHeight,
                        playback = playback,
                        elapsedMsProvider = elapsedMsProvider,
                        colors = colors,
                        scenePalette = scenePalette,
                        onTogglePause = onTogglePause,
                        onSelectTile = onSelectTile,
                        onAccept = onAccept,
                    )
                }
            }
        }
    }
}

private fun Modifier.topRoundedHairline(
    radius: Dp,
    color: Color,
    strokeWidth: Dp,
): Modifier = drawWithContent {
    drawContent()
    val strokePx = strokeWidth.toPx()
    val half = strokePx * 0.5f
    val r = (radius.toPx() - half).coerceAtLeast(0f)
    val d = r * 2f
    val path = Path().apply {
        moveTo(half, r + half)
        if (r > 0f) {
            arcTo(Rect(half, half, half + d, half + d), 180f, 90f, false)
        }
        lineTo(size.width - half - r, half)
        if (r > 0f) {
            arcTo(Rect(size.width - half - d, half, size.width - half, half + d), 270f, 90f, false)
        }
    }
    drawPath(path = path, color = color, style = Stroke(width = strokePx))
}

@Composable
private fun GlowGuideContent(
    camera: GlowGuideCamera,
    access: GlowGuideAccess,
    leadKeys: List<String>,
    tiles: List<GlowGuideTile>,
    footerKeys: List<String>,
    columns: Int,
    stageHeight: Dp,
    playback: GlowGuidePlayback,
    elapsedMsProvider: () -> Float,
    colors: GlowGuideColors,
    scenePalette: GlowGuideScenePalette,
    onTogglePause: () -> Unit,
    onSelectTile: (Int) -> Unit,
    onAccept: () -> Unit,
) {
    val rows = remember(tiles, columns) { tiles.chunked(columns) }
    val scrollState = rememberScrollState()

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = glowText(GLOW_GUIDE_TITLE_KEY),
                modifier = Modifier
                    .weight(1f)
                    .semantics { heading() },
                color = colors.ink,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                lineHeight = 24.sp,
                letterSpacing = (-0.01).em,
            )
            if (!playback.reducedMotion) {
                val label = glowText(playback.toggleA11yKey())
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(
                            role = Role.Button,
                            onClickLabel = label,
                            onClick = onTogglePause,
                        )
                        .semantics { contentDescription = label },
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(colors.stage)
                            .border(1.dp, colors.line2, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(
                            modifier = Modifier
                                .size(12.dp)
                                .clearAndSetSemantics {},
                        ) {
                            if (playback.userPaused) {
                                val tri = Path().apply {
                                    moveTo(size.width * 0.28f, size.height * 0.16f)
                                    lineTo(size.width * 0.86f, size.height * 0.50f)
                                    lineTo(size.width * 0.28f, size.height * 0.84f)
                                    close()
                                }
                                drawPath(tri, color = colors.soft)
                            } else {
                                val barW = size.width * 0.24f
                                val barH = size.height * 0.68f
                                val top = (size.height - barH) * 0.5f
                                val cr = CornerRadius(barW * 0.4f, barW * 0.4f)
                                drawRoundRect(
                                    color = colors.soft,
                                    topLeft = Offset(size.width * 0.20f, top),
                                    size = Size(barW, barH),
                                    cornerRadius = cr,
                                )
                                drawRoundRect(
                                    color = colors.soft,
                                    topLeft = Offset(size.width - size.width * 0.20f - barW, top),
                                    size = Size(barW, barH),
                                    cornerRadius = cr,
                                )
                            }
                        }
                    }
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f, fill = false)
                .verticalScroll(scrollState),
        ) {
            Text(
                text = leadKeys.joinToString("\n") { glowText(it) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 11.dp),
                color = colors.soft,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Normal,
                lineHeight = 19.17.sp,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                rows.forEachIndexed { rowIndex, rowTiles ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(IntrinsicSize.Max),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowTiles.forEachIndexed { colIndex, tile ->
                            val tileIndex = rowIndex * columns + colIndex
                            val active = playback.isTileActive(tileIndex)
                            val isStatic = playback.isTileStatic(tileIndex)
                            val tProvider: () -> Float = if (isStatic) {
                                { 0f }
                            } else {
                                { normalizeGlowGuideT(elapsedMsProvider(), isStatic = false, durationMs = tile.scene.durationMs) }
                            }
                            GlowGuideTileButton(
                                tile = tile,
                                camera = camera,
                                access = access,
                                tProvider = tProvider,
                                isStatic = isStatic,
                                active = active,
                                stageHeight = stageHeight,
                                colors = colors,
                                scenePalette = scenePalette,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight(),
                                onClick = { onSelectTile(tileIndex) },
                            )
                        }
                        repeat(columns - rowTiles.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 10.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                for (footerKey in footerKeys) {
                    Text(
                        text = glowText(footerKey),
                        modifier = Modifier.fillMaxWidth(),
                        color = colors.faint,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        lineHeight = 16.56.sp,
                        textAlign = TextAlign.Start,
                    )
                }
            }
        }

        val ctaInteraction = remember { MutableInteractionSource() }
        val ctaPressed by ctaInteraction.collectIsPressedAsState()
        Button(
            onClick = onAccept,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp)
                .heightIn(min = 48.dp),
            shape = CircleShape,
            interactionSource = ctaInteraction,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (ctaPressed) colors.accentPressed else colors.accent,
                contentColor = colors.ctaInk,
            ),
            elevation = ButtonDefaults.buttonElevation(
                defaultElevation = 0.dp,
                pressedElevation = 0.dp,
                focusedElevation = 0.dp,
                hoveredElevation = 0.dp,
                disabledElevation = 0.dp,
            ),
        ) {
            Text(
                text = glowText(GLOW_GUIDE_CTA_KEY),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun GlowGuideTileButton(
    tile: GlowGuideTile,
    camera: GlowGuideCamera,
    access: GlowGuideAccess,
    tProvider: () -> Float,
    isStatic: Boolean,
    active: Boolean,
    stageHeight: Dp,
    colors: GlowGuideColors,
    scenePalette: GlowGuideScenePalette,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val borderColor = if (active) colors.accentLine else colors.line

    Column(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .drawBehind {
                if (focused) {
                    val strokePx = 2.dp.toPx()
                    val offsetPx = 2.dp.toPx() + strokePx * 0.5f
                    val radiusPx = 14.dp.toPx() + offsetPx
                    drawRoundRect(
                        color = colors.accentLine,
                        topLeft = Offset(-offsetPx, -offsetPx),
                        size = Size(size.width + offsetPx * 2f, size.height + offsetPx * 2f),
                        cornerRadius = CornerRadius(radiusPx, radiusPx),
                        style = Stroke(width = strokePx, cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
            }
            .clip(shape)
            .background(colors.stage)
            .border(1.5.dp, borderColor, shape)
            .clickable(
                interactionSource = interactionSource,
                indication = ripple(),
                role = Role.Button,
                onClick = onClick,
            )
            .semantics(mergeDescendants = true) {
                selected = active
            }
            .padding(start = 8.dp, top = 6.dp, end = 8.dp, bottom = 9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(stageHeight)
                .clearAndSetSemantics {},
        ) {
            drawGlowGuideScene(
                scene = tile.scene,
                t = tProvider(),
                isStatic = isStatic,
                camera = camera,
                palette = scenePalette,
                access = access,
            )
        }
        Text(
            text = glowText(tile.titleKey),
            color = colors.ink,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            lineHeight = 15.6.sp,
            textAlign = TextAlign.Center,
        )
        Text(
            text = glowText(tile.captionKey),
            color = colors.soft,
            fontSize = 12.sp,
            fontWeight = FontWeight.Normal,
            lineHeight = 15.36.sp,
            textAlign = TextAlign.Center,
        )
    }
}
