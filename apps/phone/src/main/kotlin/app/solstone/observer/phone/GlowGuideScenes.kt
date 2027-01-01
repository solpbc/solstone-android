// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.withSaveLayer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

private const val VIEWBOX_W = 220f
private const val VIEWBOX_H = 176f
private const val PILL_W = 28f
private const val PILL_H = 41.4f
private const val PILL_CLOSED_W = 16f
private const val PILL_CLOSED_H = 23.6f

internal data class GlowGuideScenePalette(
    val bezel: Color,
    val bezelStroke: Color,
    val homeBg: Color,
    val homeTile: Color,
    val homeTile2: Color,
    val dayBg: Color,
    val dayBgClear: Color,
    val dayWashA: Color,
    val dayWashB: Color,
    val dayStar: Color,
    val dayRipple: Color,
    val nightBg: Color,
    val nightStar: Color,
    val nightText: Color,
    val nightRipple: Color,
    val edgeGlow: Color,
    val kbBg: Color,
    val kbKey: Color,
    val frontBg: Color,
    val frontFg: Color,
    val rearBg: Color,
    val rearFg: Color,
    val rearSun: Color,
    val closedBg: Color,
    val closedFg: Color,
    val pillRim: Color,
    val touchFillDay: Color,
    val touchStrokeDay: Color,
    val touchFillNight: Color,
    val touchStrokeNight: Color,
    val touchTrail: Color,
    val pipBg: Color,
    val pipStroke: Color,
    val pipOnBg: Color,
    val pipOnStroke: Color,
    val pipOnInk: Color,
    val pipOffInk: Color,
    val ghost: Color,
)

internal fun glowGuideScenePalette(dark: Boolean): GlowGuideScenePalette = if (dark) {
    GlowGuideScenePalette(
        bezel = Color(0xFF17120F),
        bezelStroke = Color(0xFF6E6453),
        homeBg = Color(0xFF2B231C),
        homeTile = Color(0xFF3D3229),
        homeTile2 = Color(0xFF352B23),
        dayBg = Color(0xFFFEFCF7),
        dayBgClear = Color(0x00FEFCF7),
        dayWashA = Color(0x57FFCC33),
        dayWashB = Color(0x24E8913A),
        dayStar = Color(0xFFD47616),
        dayRipple = Color(0xFFE8913A),
        nightBg = Color(0xFF02060E),
        nightStar = Color(0xFFFCF3E4),
        nightText = Color(0xFFFCF3E4),
        nightRipple = Color(0x52FCF3E4),
        edgeGlow = Color(0x5CE8913A),
        kbBg = Color(0xFF1F1B18),
        kbKey = Color(0xFF3A332D),
        frontBg = Color(0xFFD8B792),
        frontFg = Color(0xFF4B3A2C),
        rearBg = Color(0xFF6F8273),
        rearFg = Color(0xFF28352C),
        rearSun = Color(0xFFFFDF7D),
        closedBg = Color(0xFF0D0D0D),
        closedFg = Color(0xFF9A9288),
        pillRim = Color(0xE0FFFFFF),
        touchFillDay = Color(0x57E8913A),
        touchStrokeDay = Color(0xFFA15F17),
        touchFillNight = Color(0x47FFCC33),
        touchStrokeNight = Color(0xFFFCF3E4),
        touchTrail = Color(0xFFB06A1A),
        pipBg = Color(0xFF2B231C),
        pipStroke = Color(0xFF514840),
        pipOnBg = Color(0xFF493524),
        pipOnStroke = Color(0xFFF2A451),
        pipOnInk = Color(0xFFF2A451),
        pipOffInk = Color(0xFFB0A699),
        ghost = Color(0x6BFCF3E4),
    )
} else {
    GlowGuideScenePalette(
        bezel = Color(0xFFFEFCF8),
        bezelStroke = Color(0xFF4A4239),
        homeBg = Color(0xFFF4EBD9),
        homeTile = Color(0xFFE5D8BF),
        homeTile2 = Color(0xFFECDFC8),
        dayBg = Color(0xFFFEFCF7),
        dayBgClear = Color(0x00FEFCF7),
        dayWashA = Color(0x57FFCC33),
        dayWashB = Color(0x24E8913A),
        dayStar = Color(0xFFD47616),
        dayRipple = Color(0xFFE8913A),
        nightBg = Color(0xFF02060E),
        nightStar = Color(0xFFFCF3E4),
        nightText = Color(0xFFFCF3E4),
        nightRipple = Color(0x52FCF3E4),
        edgeGlow = Color(0x5CE8913A),
        kbBg = Color(0xFF201D1A),
        kbKey = Color(0xFF3D3731),
        frontBg = Color(0xFFDFC19E),
        frontFg = Color(0xFF4B3A2C),
        rearBg = Color(0xFF7A8E7E),
        rearFg = Color(0xFF28352C),
        rearSun = Color(0xFFFFE285),
        closedBg = Color(0xFF0D0D0D),
        closedFg = Color(0xFF9A9288),
        pillRim = Color(0xE6FFFFFF),
        touchFillDay = Color(0x57E8913A),
        touchStrokeDay = Color(0xFFA15F17),
        touchFillNight = Color(0x47FFCC33),
        touchStrokeNight = Color(0xFFFCF3E4),
        touchTrail = Color(0xFFA15F17),
        pipBg = Color(0xFFFEFCF8),
        pipStroke = Color(0xFFDFD2B8),
        pipOnBg = Color(0xFFFBEFDD),
        pipOnStroke = Color(0xFFB06A1A),
        pipOnInk = Color(0xFFA15F17),
        pipOffInk = Color(0xFF6E6453),
        ghost = Color(0x614A4239),
    )
}

private val SHADOW_LIFT = Color(0x381A1A1A)
private val BOTTOM_FLASH = Color(0x47FFFFFF)
private val NIGHT_BAR_COLOR = Color(0xFFFCF3E4)
private val NIGHT_TRAIL = Color(0xFFF2A451)
private val NIGHT_GHOST = Color(0x6BFCF3E4)
private val SPLIT_NIGHT_TRAIL = Color(0xFFB06A1A)
private val NOTICE_BG = Color(0xEB1E1916)
private val NOTICE_BORDER = Color(0xFF514840)
private val NOTICE_TEXT = Color(0xFFFCF3E4)
private val NOTICE_ACTION = Color(0xFFF2A451)
private val VIEWBOX_RECT = Rect(0f, 0f, VIEWBOX_W, VIEWBOX_H)
private val PILL_LAYER_RECT = Rect(-20f, -26f, 20f, 28f)

internal enum class GlowGuideSceneSky {
    DAY,
    NIGHT,
}

internal enum class GlowGuideMicPipState {
    ACTIVE,
    MUTED,
}

internal data class GlowGuideModeSceneState(
    val sky: GlowGuideSceneSky,
    val micPip: GlowGuideMicPipState,
    val showsAccessNotice: Boolean,
)

internal data class GlowGuideCamOffSceneState(
    val sky: GlowGuideSceneSky,
    val pillMode: GlowGuideCamera,
    val showsOpenGhost: Boolean,
    val showsAccessNotice: Boolean,
)

internal fun glowGuideModeSceneState(
    t: Float,
    isStatic: Boolean,
    microphoneDenied: Boolean,
): GlowGuideModeSceneState {
    val u = clamp01(t)
    if (microphoneDenied) {
        return GlowGuideModeSceneState(
            sky = GlowGuideSceneSky.NIGHT,
            micPip = GlowGuideMicPipState.MUTED,
            showsAccessNotice = isStatic || (u >= 0.60f && u < 0.94f),
        )
    }
    val isNight = !isStatic && u >= 0.23f && u < 0.64f
    return GlowGuideModeSceneState(
        sky = if (isNight) GlowGuideSceneSky.NIGHT else GlowGuideSceneSky.DAY,
        micPip = if (isNight) GlowGuideMicPipState.MUTED else GlowGuideMicPipState.ACTIVE,
        showsAccessNotice = false,
    )
}

internal fun glowGuideCamOffSceneState(
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
): GlowGuideCamOffSceneState {
    val u = clamp01(t)
    val sky = if (access.microphoneDenied) GlowGuideSceneSky.NIGHT else GlowGuideSceneSky.DAY
    if (access.cameraDenied) {
        return GlowGuideCamOffSceneState(
            sky = sky,
            pillMode = GlowGuideCamera.OFF,
            showsOpenGhost = false,
            showsAccessNotice = isStatic || (u >= 0.28f && u < 0.88f),
        )
    }
    val reset = easeInOut(inv(u, 0.80f, 0.88f))
    val isOpen = !isStatic && u >= 0.25f && reset < 0.5f
    return GlowGuideCamOffSceneState(
        sky = sky,
        pillMode = if (isOpen) GlowGuideCamera.FRONT else GlowGuideCamera.OFF,
        showsOpenGhost = isStatic,
        showsAccessNotice = false,
    )
}

internal fun glowGuideSceneSky(
    scene: GlowGuideScene,
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
): GlowGuideSceneSky = when (scene) {
    GlowGuideScene.MODE_MOBILE -> glowGuideModeSceneState(t, isStatic, access.microphoneDenied).sky
    GlowGuideScene.CAM_OPEN_OFF -> glowGuideCamOffSceneState(t, isStatic, access).sky
    GlowGuideScene.OPEN_ANDROID,
    GlowGuideScene.CAM_SWITCH_DUAL,
    GlowGuideScene.CAM_SWITCH_SINGLE,
    GlowGuideScene.CAM_MOVE,
    GlowGuideScene.CAM_PINCH,
    GlowGuideScene.CLOSE_ANDROID,
    -> if (access.microphoneDenied) GlowGuideSceneSky.NIGHT else GlowGuideSceneSky.DAY
}

private val DASH_2_2 = PathEffect.dashPathEffect(floatArrayOf(2f, 2f), 0f)
private val DASH_2_5 = PathEffect.dashPathEffect(floatArrayOf(2.5f, 2.5f), 0f)
private val DASH_3_2_5 = PathEffect.dashPathEffect(floatArrayOf(3f, 2.5f), 0f)
private val DASH_3_3 = PathEffect.dashPathEffect(floatArrayOf(3f, 3f), 0f)
private val DASH_3_3_5 = PathEffect.dashPathEffect(floatArrayOf(3f, 3.5f), 0f)

private fun clamp01(v: Float): Float = v.coerceIn(0f, 1f)
private fun lerp(a: Float, b: Float, t: Float): Float = a + (b - a) * t
private fun inv(t: Float, a: Float, b: Float): Float = clamp01((t - a) / (b - a))
private fun easeOut(x: Float): Float {
    val u = 1f - clamp01(x)
    return 1f - u * u * u
}

private fun easeIn(x: Float): Float = clamp01(x).toDouble().pow(2.4).toFloat()

private fun easeInOut(x: Float): Float {
    val t = clamp01(x)
    return if (t < 0.5f) {
        4f * t * t * t
    } else {
        val u = -2f * t + 2f
        1f - (u * u * u) / 2f
    }
}

private fun springOut(x: Float): Float {
    val t = clamp01(x)
    if (t == 0f || t == 1f) return t
    val c4 = (2.0 * PI) / 3.1
    return (1.0 - 2.0.pow(-9.5 * t) * cos(t * c4 * 1.15)).toFloat()
}

private fun sinPi(x: Float): Float = sin(x * PI).toFloat()

private data class PhoneShell(
    val x: Float,
    val y: Float,
    val w: Float,
    val h: Float,
    val cx: Float,
    val radius: Float = 14f,
)

private inline fun DrawScope.withLayerAlpha(
    alpha: Float,
    bounds: Rect,
    block: DrawScope.() -> Unit,
) {
    val a = clamp01(alpha)
    if (a <= 0.001f) return
    if (a >= 0.999f) {
        block()
        return
    }
    val paint = Paint().apply { this.alpha = a }
    drawContext.canvas.withSaveLayer(bounds, paint) { block() }
}

private inline fun DrawScope.drawPhoneShell(
    cx: Float,
    cy: Float,
    w: Float,
    h: Float,
    p: GlowGuideScenePalette,
    barColor: Color = p.bezelStroke,
    screenContent: DrawScope.(PhoneShell) -> Unit,
) {
    val shell = PhoneShell(x = cx - w / 2f, y = cy - h / 2f, w = w, h = h, cx = cx)
    val bezelRadius = CornerRadius(shell.radius + 2f, shell.radius + 2f)
    drawRoundRect(
        color = p.bezel,
        topLeft = Offset(shell.x - 2.5f, shell.y - 2.5f),
        size = Size(w + 5f, h + 5f),
        cornerRadius = bezelRadius,
    )
    drawRoundRect(
        color = p.bezelStroke,
        topLeft = Offset(shell.x - 2.5f, shell.y - 2.5f),
        size = Size(w + 5f, h + 5f),
        cornerRadius = bezelRadius,
        style = Stroke(width = 2f),
    )
    val clip = Path().apply {
        addRoundRect(
            RoundRect(
                left = shell.x,
                top = shell.y,
                right = shell.x + w,
                bottom = shell.y + h,
                cornerRadius = CornerRadius(shell.radius, shell.radius),
            ),
        )
    }
    clipPath(clip) {
        screenContent(shell)
    }
    // Generic Android center punch-hole dot and bottom gesture bar.
    drawCircle(
        color = p.bezelStroke,
        radius = 2f,
        center = Offset(cx, shell.y + 7f),
        alpha = 0.65f,
    )
    drawRoundRect(
        color = barColor,
        topLeft = Offset(cx - 13f, shell.y + h - 5.5f),
        size = Size(26f, 2.4f),
        cornerRadius = CornerRadius(1.2f, 1.2f),
        alpha = 0.55f,
    )
}

private val DAY_STARS = arrayOf(
    floatArrayOf(0.22f, 0.28f, 1.6f),
    floatArrayOf(0.74f, 0.24f, 1.3f),
    floatArrayOf(0.32f, 0.68f, 1.4f),
    floatArrayOf(0.78f, 0.72f, 1.7f),
    floatArrayOf(0.18f, 0.56f, 1.1f),
    floatArrayOf(0.62f, 0.34f, 1.1f),
    floatArrayOf(0.54f, 0.78f, 1.2f),
)

private val NIGHT_STARS = arrayOf(
    floatArrayOf(0.16f, 0.20f, 1.10f, 0.55f),
    floatArrayOf(0.34f, 0.14f, 0.90f, 0.40f),
    floatArrayOf(0.68f, 0.18f, 1.20f, 0.60f),
    floatArrayOf(0.84f, 0.28f, 0.95f, 0.45f),
    floatArrayOf(0.20f, 0.44f, 1.00f, 0.38f),
    floatArrayOf(0.82f, 0.52f, 1.10f, 0.50f),
    floatArrayOf(0.28f, 0.72f, 0.90f, 0.40f),
    floatArrayOf(0.72f, 0.76f, 1.00f, 0.45f),
)

private fun DrawScope.drawGlowDaySky(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    p: GlowGuideScenePalette,
    ripplePhase: Float = 0f,
    rippleMaxR: Float = 0f,
) {
    drawRect(color = p.dayBg, topLeft = Offset(x, y), size = Size(w, h))
    withTransform({
        translate(left = x + w * 0.5f, top = y + h * 0.46f)
        scale(scaleX = w * 0.62f, scaleY = h * 0.62f, pivot = Offset.Zero)
    }) {
        drawCircle(
            brush = Brush.radialGradient(
                0f to p.dayWashA,
                0.56f to p.dayWashB,
                1f to p.dayBgClear,
                center = Offset.Zero,
                radius = 1f,
            ),
            radius = 1f,
            center = Offset.Zero,
        )
    }
    for (s in DAY_STARS) {
        drawCircle(
            color = p.dayStar,
            radius = s[2],
            center = Offset(x + w * s[0], y + h * s[1]),
            alpha = 0.42f,
        )
    }
    if (rippleMaxR > 0f) {
        val center = Offset(x + w * 0.5f, y + h * 0.5f)
        drawDayRipple(center, ripplePhase, rippleMaxR, 1.5f, p.dayRipple)
        drawDayRipple(center, ripplePhase - 0.34f, rippleMaxR, 1.2f, p.dayRipple)
    }
}

private fun DrawScope.drawDayRipple(
    center: Offset,
    phase: Float,
    maxR: Float,
    strokeWidth: Float,
    color: Color,
) {
    if (phase <= 0f || phase >= 1f) return
    val r = 6f + easeOut(phase) * (maxR - 6f)
    val a = sinPi(phase) * 0.62f
    drawCircle(
        color = color,
        radius = r,
        center = center,
        alpha = a,
        style = Stroke(width = strokeWidth),
    )
}

private fun DrawScope.drawGlowNightSky(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    p: GlowGuideScenePalette,
) {
    drawRect(color = p.nightBg, topLeft = Offset(x, y), size = Size(w, h))
    for (s in NIGHT_STARS) {
        drawCircle(
            color = p.nightStar,
            radius = s[2],
            center = Offset(x + w * s[0], y + h * s[1]),
            alpha = s[3],
        )
    }
}

private fun DrawScope.drawHomeMock(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    p: GlowGuideScenePalette,
) {
    drawRect(color = p.homeBg, topLeft = Offset(x, y), size = Size(w, h))
    val pad = 9f
    val topOff = 14f
    drawRoundRect(p.homeTile, Offset(x + pad, y + topOff), Size(w * 0.36f, 5.5f), CornerRadius(2.75f, 2.75f))
    drawRoundRect(p.homeTile, Offset(x + w - pad - 18f, y + topOff), Size(18f, 5.5f), CornerRadius(2.75f, 2.75f))
    val gw = (w - pad * 2f - 6f) / 2f
    val cr = CornerRadius(6f, 6f)
    drawRoundRect(p.homeTile, Offset(x + pad, y + topOff + 13f), Size(gw, 28f), cr)
    drawRoundRect(p.homeTile2, Offset(x + pad + gw + 6f, y + topOff + 13f), Size(gw, 28f), cr)
    drawRoundRect(p.homeTile2, Offset(x + pad, y + topOff + 47f), Size(gw, 28f), cr)
    drawRoundRect(p.homeTile, Offset(x + pad + gw + 6f, y + topOff + 47f), Size(gw, 28f), cr)
    drawRoundRect(p.homeTile, Offset(x + pad, y + topOff + 81f), Size(w - pad * 2f, 22f), cr)
}

private fun DrawScope.drawCameraPill(
    cx: Float,
    cy: Float,
    scaleX: Float,
    scaleY: Float = scaleX,
    mode: GlowGuideCamera,
    p: GlowGuideScenePalette,
    alpha: Float = 1f,
    shadowAlpha: Float = 0f,
    frontOnTop: Boolean = false,
    bottomFlashAlpha: Float = 0f,
) {
    val a = clamp01(alpha)
    if (a <= 0.001f) return
    withTransform({
        translate(left = cx, top = cy)
        scale(scaleX = scaleX, scaleY = scaleY, pivot = Offset.Zero)
    }) {
        withLayerAlpha(a, PILL_LAYER_RECT) {
            val halfW = PILL_W / 2f
            val halfH = PILL_H / 2f
            if (shadowAlpha > 0.001f) {
                drawRoundRect(
                    color = SHADOW_LIFT,
                    topLeft = Offset(-halfW, -halfH + 3f),
                    size = Size(PILL_W, PILL_H),
                    cornerRadius = CornerRadius(halfW, halfW),
                    alpha = clamp01(shadowAlpha),
                )
            }
            if (mode == GlowGuideCamera.OFF) {
                val cw = PILL_CLOSED_W
                val ch = PILL_CLOSED_H
                drawRoundRect(
                    color = p.closedBg,
                    topLeft = Offset(-cw / 2f, -ch / 2f),
                    size = Size(cw, ch),
                    cornerRadius = CornerRadius(cw / 2f, cw / 2f),
                )
                drawRoundRect(
                    color = p.closedFg,
                    topLeft = Offset(-4.4f, -2.4f),
                    size = Size(6.2f, 4.8f),
                    cornerRadius = CornerRadius(1f, 1f),
                )
                val lens = Path().apply {
                    moveTo(2.2f, -1.2f)
                    lineTo(4.8f, -2.6f)
                    lineTo(4.8f, 2.6f)
                    lineTo(2.2f, 1.2f)
                    close()
                }
                drawPath(lens, color = p.closedFg)
                drawLine(p.closedBg, Offset(-5f, 4.4f), Offset(5f, -4.4f), strokeWidth = 2.2f, cap = StrokeCap.Round)
                drawLine(p.closedFg, Offset(-4.6f, 4f), Offset(4.6f, -4f), strokeWidth = 1.1f, cap = StrokeCap.Round)
            } else {
                val clip = Path().apply {
                    addRoundRect(
                        RoundRect(-halfW, -halfH, halfW, halfH, CornerRadius(halfW, halfW)),
                    )
                }
                clipPath(clip) {
                    when (mode) {
                        GlowGuideCamera.FRONT -> {
                            drawRect(p.frontBg, Offset(-halfW, -halfH), Size(PILL_W, PILL_H))
                            drawCircle(p.frontFg, radius = 5.2f, center = Offset(0f, -5f))
                            val body = Path().apply {
                                moveTo(-10.5f, 14f)
                                cubicTo(-10.5f, 6.2f, -5.8f, 3.2f, 0f, 3.2f)
                                cubicTo(5.8f, 3.2f, 10.5f, 6.2f, 10.5f, 14f)
                                close()
                            }
                            drawPath(body, color = p.frontFg)
                        }
                        GlowGuideCamera.REAR -> {
                            drawRect(p.rearBg, Offset(-halfW, -halfH), Size(PILL_W, PILL_H))
                            drawCircle(p.rearSun, radius = 2.8f, center = Offset(5.5f, -9f))
                            val hills = Path().apply {
                                moveTo(-15f, 10f)
                                lineTo(-4f, -3f)
                                lineTo(4f, 6f)
                                lineTo(9f, 1f)
                                lineTo(15f, 10f)
                                lineTo(15f, 22f)
                                lineTo(-15f, 22f)
                                close()
                            }
                            drawPath(hills, color = p.rearFg)
                        }
                        GlowGuideCamera.BOTH -> {
                            val shift = if (frontOnTop) halfH else 0f
                            translate(top = shift) {
                                drawRect(p.rearBg, Offset(-halfW, -halfH), Size(PILL_W, halfH))
                                drawCircle(p.rearSun, radius = 2f, center = Offset(5f, -14f))
                                val hills = Path().apply {
                                    moveTo(-14f, -1f)
                                    lineTo(-4f, -10f)
                                    lineTo(3f, -3f)
                                    lineTo(8f, -7f)
                                    lineTo(14f, -1f)
                                    close()
                                }
                                drawPath(hills, color = p.rearFg)
                            }
                            translate(top = -shift) {
                                drawRect(p.frontBg, Offset(-halfW, 0f), Size(PILL_W, halfH))
                                drawCircle(p.frontFg, radius = 3.4f, center = Offset(0f, 7.5f))
                                val body = Path().apply {
                                    moveTo(-7.8f, 20f)
                                    cubicTo(-7.8f, 14.5f, -4.2f, 12.2f, 0f, 12.2f)
                                    cubicTo(4.2f, 12.2f, 7.8f, 14.5f, 7.8f, 20f)
                                    close()
                                }
                                drawPath(body, color = p.frontFg)
                            }
                            drawLine(p.pillRim, Offset(-halfW, 0f), Offset(halfW, 0f), strokeWidth = 1.1f)
                        }
                        GlowGuideCamera.OFF -> Unit
                    }
                    if (bottomFlashAlpha > 0.001f) {
                        drawRect(
                            color = BOTTOM_FLASH,
                            topLeft = Offset(-halfW, 0f),
                            size = Size(PILL_W, halfH),
                            alpha = clamp01(bottomFlashAlpha),
                        )
                    }
                }
                drawRoundRect(
                    color = p.pillRim,
                    topLeft = Offset(-halfW, -halfH),
                    size = Size(PILL_W, PILL_H),
                    cornerRadius = CornerRadius(halfW, halfW),
                    style = Stroke(width = 1.4f),
                )
            }
        }
    }
}

private fun DrawScope.drawTouchDisc(
    x: Float,
    y: Float,
    opacity: Float,
    scale: Float,
    ripplePhase: Float,
    p: GlowGuideScenePalette,
    onNight: Boolean = false,
) {
    val op = clamp01(opacity)
    if (op <= 0.001f) return
    val fill = if (onNight) p.touchFillNight else p.touchFillDay
    val stroke = if (onNight) p.touchStrokeNight else p.touchStrokeDay
    val center = Offset(x, y)
    if (ripplePhase > 0f && ripplePhase < 1f) {
        val r = 8.5f + easeOut(ripplePhase) * 14f
        val ra = (1f - ripplePhase) * 0.65f * op
        drawCircle(color = stroke, radius = r, center = center, alpha = ra, style = Stroke(width = 1.6f))
    }
    val discR = 8.5f * scale
    drawCircle(color = fill, radius = discR, center = center, alpha = op)
    drawCircle(color = stroke, radius = discR, center = center, alpha = op, style = Stroke(width = 1.8f * scale))
}

private fun DrawScope.drawMicPip(
    cx: Float,
    cy: Float,
    muted: Boolean,
    p: GlowGuideScenePalette,
) {
    drawRoundRect(
        color = if (muted) p.pipBg else p.pipOnBg,
        topLeft = Offset(cx - 14f, cy - 10f),
        size = Size(28f, 20f),
        cornerRadius = CornerRadius(10f, 10f),
    )
    drawRoundRect(
        color = if (muted) p.pipStroke else p.pipOnStroke,
        topLeft = Offset(cx - 14f, cy - 10f),
        size = Size(28f, 20f),
        cornerRadius = CornerRadius(10f, 10f),
        style = Stroke(width = 1.2f),
    )
    val ink = if (muted) p.pipOffInk else p.pipOnInk
    drawRoundRect(
        color = ink,
        topLeft = Offset(cx - 2.3f, cy - 5.2f),
        size = Size(4.6f, 7.4f),
        cornerRadius = CornerRadius(2.3f, 2.3f),
    )
    drawArc(
        color = ink,
        startAngle = 0f,
        sweepAngle = 180f,
        useCenter = false,
        topLeft = Offset(cx - 4.4f, cy - 4.9f),
        size = Size(8.8f, 8.8f),
        style = Stroke(width = 1.3f, cap = StrokeCap.Round),
    )
    drawLine(ink, Offset(cx, cy + 3.9f), Offset(cx, cy + 6f), strokeWidth = 1.3f, cap = StrokeCap.Round)
    if (muted) {
        drawLine(p.pipOffInk, Offset(cx - 5.8f, cy + 5.6f), Offset(cx + 5.8f, cy - 5.6f), strokeWidth = 1.6f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawKeyboard(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    p: GlowGuideScenePalette,
) {
    drawRect(color = p.kbBg, topLeft = Offset(x, y), size = Size(w, h))
    val rows = intArrayOf(7, 6, 4)
    val padX = 5f
    val padY = 5f
    val rowH = (h - padY * 2f - 6f) / 3f
    val cr = CornerRadius(2f, 2f)
    rows.forEachIndexed { r, n ->
        val rw = w - padX * 2f - if (r == 1) 8f else 0f
        val rx0 = x + (w - rw) / 2f
        val ry = y + padY + r * (rowH + 3f)
        if (r == 2) {
            drawRoundRect(p.kbKey, Offset(rx0, ry), Size(rw * 0.18f, rowH), cr)
            drawRoundRect(p.kbKey, Offset(rx0 + rw * 0.22f, ry), Size(rw * 0.56f, rowH), cr)
            drawRoundRect(p.kbKey, Offset(rx0 + rw * 0.82f, ry), Size(rw * 0.18f, rowH), cr)
        } else {
            val kw = (rw - (n - 1) * 2.5f) / n
            for (i in 0 until n) {
                drawRoundRect(p.kbKey, Offset(rx0 + i * (kw + 2.5f), ry), Size(kw, rowH), cr)
            }
        }
    }
}

private fun DrawScope.drawArrowHead(
    x: Float,
    y: Float,
    angleDeg: Float,
    color: Color,
    size: Float = 5f,
) {
    val path = Path().apply {
        moveTo(-size, -size * 0.72f)
        lineTo(0f, 0f)
        lineTo(-size, size * 0.72f)
    }
    withTransform({
        translate(left = x, top = y)
        rotate(degrees = angleDeg, pivot = Offset.Zero)
    }) {
        drawPath(
            path = path,
            color = color,
            style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round),
        )
    }
}

private fun DrawScope.drawModeFourEdges(
    sh: PhoneShell,
    bandW: Float,
    kbTop: Float,
    alpha: Float,
    p: GlowGuideScenePalette,
) {
    val a = clamp01(alpha)
    if (a <= 0.001f) return
    val visibleH = (kbTop - sh.y).coerceAtLeast(0f)
    if (visibleH <= 0f) return
    val innerX = sh.x + bandW
    val innerW = (sh.w - bandW * 2f).coerceAtLeast(0f)
    val topH = min(bandW, visibleH)
    drawRect(p.edgeGlow, Offset(sh.x, sh.y), Size(bandW, visibleH), alpha = a)
    drawRect(p.edgeGlow, Offset(sh.x + sh.w - bandW, sh.y), Size(bandW, visibleH), alpha = a)
    if (innerW > 0f) {
        drawRect(p.edgeGlow, Offset(innerX, sh.y), Size(innerW, topH), alpha = a)
        val bottomTop = (kbTop - bandW).coerceAtLeast(sh.y + topH)
        val bottomH = (kbTop - bottomTop).coerceAtLeast(0f)
        if (bottomH > 0f) {
            drawRect(p.edgeGlow, Offset(innerX, bottomTop), Size(innerW, bottomH), alpha = a)
        }
    }
}

private fun DrawScope.drawGlowSceneSky(
    sky: GlowGuideSceneSky,
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    p: GlowGuideScenePalette,
    ripplePhase: Float = 0f,
    rippleMaxR: Float = 0f,
) {
    when (sky) {
        GlowGuideSceneSky.DAY -> drawGlowDaySky(x, y, w, h, p, ripplePhase = ripplePhase, rippleMaxR = rippleMaxR)
        GlowGuideSceneSky.NIGHT -> drawGlowNightSky(x, y, w, h, p)
    }
}

private fun DrawScope.drawAccessNoticePill(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    alpha: Float = 1f,
) {
    val a = clamp01(alpha)
    if (a <= 0.001f) return
    val cr = CornerRadius(4f, 4f)
    drawRoundRect(
        color = NOTICE_BG,
        topLeft = Offset(x, y),
        size = Size(w, h),
        cornerRadius = cr,
        alpha = a,
    )
    drawRoundRect(
        color = NOTICE_BORDER,
        topLeft = Offset(x, y),
        size = Size(w, h),
        cornerRadius = cr,
        alpha = a,
        style = Stroke(width = 0.9f),
    )
    val padX = 5f
    val barH = 2.4f
    val barY = y + (h - barH) * 0.5f
    val innerW = (w - padX * 2f).coerceAtLeast(0f)
    val gap = 4.5f
    val actionW = (innerW * 0.30f).coerceAtLeast(8f)
    val textW = (innerW - actionW - gap).coerceAtLeast(8f)
    drawRoundRect(
        color = NOTICE_TEXT,
        topLeft = Offset(x + padX, barY),
        size = Size(textW, barH),
        cornerRadius = CornerRadius(1.2f, 1.2f),
        alpha = a * 0.85f,
    )
    drawRoundRect(
        color = NOTICE_ACTION,
        topLeft = Offset(x + padX + textW + gap, barY),
        size = Size(actionW, barH),
        cornerRadius = CornerRadius(1.2f, 1.2f),
        alpha = a * 0.95f,
    )
}

internal fun DrawScope.drawGlowGuideScene(
    scene: GlowGuideScene,
    t: Float,
    isStatic: Boolean,
    camera: GlowGuideCamera,
    palette: GlowGuideScenePalette,
    access: GlowGuideAccess,
) {
    if (size.width <= 0f || size.height <= 0f) return
    val scale = min(size.width / VIEWBOX_W, size.height / VIEWBOX_H)
    val offsetX = (size.width - VIEWBOX_W * scale) * 0.5f
    val offsetY = (size.height - VIEWBOX_H * scale) * 0.5f
    val u = clamp01(t)
    withTransform({
        translate(left = offsetX, top = offsetY)
        scale(scaleX = scale, scaleY = scale, pivot = Offset.Zero)
    }) {
        clipRect(0f, 0f, VIEWBOX_W, VIEWBOX_H) {
            when (scene) {
                GlowGuideScene.OPEN_ANDROID -> drawOpenAndroid(u, isStatic, camera, access, palette)
                GlowGuideScene.MODE_MOBILE -> drawModeMobile(u, isStatic, camera, access, palette)
                GlowGuideScene.CAM_SWITCH_DUAL -> drawCamSwitchDual(u, isStatic, access, palette)
                GlowGuideScene.CAM_SWITCH_SINGLE -> drawCamSwitchSingle(u, isStatic, access, palette)
                GlowGuideScene.CAM_OPEN_OFF -> drawCamOpenOff(u, isStatic, access, palette)
                GlowGuideScene.CAM_MOVE -> drawCamMove(u, isStatic, access, palette)
                GlowGuideScene.CAM_PINCH -> drawCamPinch(u, isStatic, access, palette)
                GlowGuideScene.CLOSE_ANDROID -> drawCloseAndroid(u, isStatic, camera, access, palette)
            }
        }
    }
}

private fun DrawScope.drawOpenAndroid(
    t: Float,
    isStatic: Boolean,
    camera: GlowGuideCamera,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val sky = glowGuideSceneSky(GlowGuideScene.OPEN_ANDROID, t, isStatic, access)
    val isNightSky = sky == GlowGuideSceneSky.NIGHT
    val pillScale = if (camera == GlowGuideCamera.OFF) 0.68f else 0.64f
    val press = easeOut(inv(t, 0.14f, 0.22f))
    val drag = easeInOut(inv(t, 0.22f, 0.44f))
    val commit = easeOut(inv(t, 0.44f, 0.56f))
    val lift = easeOut(inv(t, 0.44f, 0.52f))
    val reset = easeInOut(inv(t, 0.80f, 0.92f))
    val barColor = if (!isStatic && isNightSky && commit > 0.5f && reset < 0.5f) NIGHT_BAR_COLOR else p.bezelStroke
    val trailColor = if (isNightSky) SPLIT_NIGHT_TRAIL else p.touchTrail

    lateinit var captured: PhoneShell
    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = barColor) { sh ->
        captured = sh
        val screenRect = Rect(sh.x, sh.y, sh.x + sh.w, sh.y + sh.h)
        if (isStatic) {
            drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p, ripplePhase = 0.45f, rippleMaxR = 38f)
            drawCameraPill(sh.x + sh.w - 17f, sh.y + 34f, pillScale, mode = camera, p = p, alpha = 0.9f)
            withTransform({ translate(top = 62f) }) {
                drawHomeMock(sh.x, sh.y, sh.w, sh.h, p)
            }
            drawLine(
                color = if (isNightSky) NIGHT_TRAIL else p.touchTrail,
                start = Offset(sh.x + 8f, sh.y + 13f),
                end = Offset(sh.x + sh.w - 8f, sh.y + 13f),
                strokeWidth = 1.1f,
                pathEffect = DASH_2_5,
                alpha = 0.65f,
            )
        } else {
            val skyOp = if (reset > 0f) 1f - easeOut(inv(reset, 0f, 0.6f)) else 1f
            withLayerAlpha(skyOp, screenRect) {
                drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p, ripplePhase = inv(t, 0.48f, 0.82f), rippleMaxR = 40f)
            }
            drawCameraPill(sh.x + sh.w - 17f, sh.y + 34f, pillScale, mode = camera, p = p, alpha = commit * skyOp)
            val homeY = if (reset > 0.5f) 0f else drag * 54f + commit * (sh.h - 46f)
            val homeOp = if (reset > 0f) {
                if (reset < 0.5f) 0f else inv(reset, 0.5f, 1f)
            } else 1f
            withLayerAlpha(homeOp, screenRect) {
                withTransform({ translate(top = homeY) }) {
                    drawHomeMock(sh.x, sh.y, sh.w, sh.h, p)
                }
            }
            val statusOp = press * (1f - commit) * 0.85f
            if (statusOp > 0.001f) {
                drawLine(
                    color = if (isNightSky && homeY > 13f) NIGHT_TRAIL else p.touchTrail,
                    start = Offset(sh.x + 8f, sh.y + 13f),
                    end = Offset(sh.x + sh.w - 8f, sh.y + 13f),
                    strokeWidth = 1.1f,
                    pathEffect = DASH_2_5,
                    alpha = statusOp,
                )
            }
        }
    }
    if (isStatic) {
        val sy0 = captured.y + 26f
        val sy1 = captured.y + 78f
        drawLine(trailColor, Offset(110f, sy0), Offset(110f, sy1), strokeWidth = 2f, cap = StrokeCap.Round, pathEffect = DASH_3_3)
        drawArrowHead(110f, sy1 + 1f, 90f, trailColor, 5f)
        drawCircle(if (isNightSky) p.touchFillNight else p.touchFillDay, radius = 7f, center = Offset(110f, sy0))
        drawCircle(if (isNightSky) p.touchStrokeNight else p.touchStrokeDay, radius = 7f, center = Offset(110f, sy0), style = Stroke(width = 1.6f))
    } else {
        val startY = captured.y + 28f
        val endY = captured.y + 92f
        val ty = lerp(startY, endY, drag)
        val trailOp = drag * (1f - lift) * 0.65f
        if (trailOp > 0.001f) {
            drawLine(trailColor, Offset(110f, startY), Offset(110f, ty), strokeWidth = 2.2f, cap = StrokeCap.Round, pathEffect = DASH_3_3_5, alpha = trailOp)
        }
        drawTouchDisc(110f, ty, press * (1f - lift) * (1f - reset), lerp(1.18f, 0.88f, press), inv(t, 0.14f, 0.28f), p)
    }
}

private fun DrawScope.drawModeMobile(
    t: Float,
    isStatic: Boolean,
    camera: GlowGuideCamera,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val state = glowGuideModeSceneState(t, isStatic, access.microphoneDenied)
    val isNight = state.sky == GlowGuideSceneSky.NIGHT
    val bandW = 13f
    val kbH = 42f
    val barColor = if (isNight) NIGHT_BAR_COLOR else p.bezelStroke
    val pillScale = if (camera == GlowGuideCamera.OFF) 0.56f else 0.52f

    lateinit var captured: PhoneShell
    drawPhoneShell(110f, 76f, 86f, 134f, p, barColor = barColor) { sh ->
        captured = sh
        if (access.microphoneDenied) {
            val kbTop = sh.y + sh.h - kbH
            drawGlowNightSky(sh.x, sh.y, sh.w, sh.h, p)
            if (isStatic) {
                drawModeFourEdges(sh, bandW, kbTop, 0.55f, p)
                drawRoundRect(p.nightText, Offset(110f - 18f, sh.y + sh.h * 0.36f), Size(36f, 3.2f), CornerRadius(1.6f, 1.6f), alpha = 0.85f)
                drawRoundRect(p.nightText, Offset(110f - 12f, sh.y + sh.h * 0.43f), Size(24f, 3.2f), CornerRadius(1.6f, 1.6f), alpha = 0.70f)
                drawKeyboard(sh.x, kbTop, sh.w, kbH, p)
                drawCameraPill(sh.x + sh.w - 15f, sh.y + 24f, pillScale, mode = camera, p = p)
                if (state.showsAccessNotice) {
                    drawAccessNoticePill(x = sh.x + 6f, y = sh.y + 16f, w = 52f, h = 13f, alpha = 1f)
                }
            } else {
                val resetFade = 1f - easeOut(inv(t, 0.92f, 1f))
                val type1 = easeOut(inv(t, 0.10f, 0.24f)) * resetFade
                val type2 = easeOut(inv(t, 0.26f, 0.38f)) * resetFade
                val w1 = type1 * 38f
                val w2 = type2 * 26f
                val onLine2 = type2 > 0.02f
                val caretX = if (onLine2) 110f + w2 / 2f + 2f else 110f + w1 / 2f + 2f
                val caretY = if (onLine2) sh.y + sh.h * 0.405f else sh.y + sh.h * 0.335f
                val rph = inv(t, 0.16f, 0.36f)
                if (rph > 0f && rph < 1f) {
                    drawCircle(
                        color = p.nightRipple,
                        radius = 3f + easeOut(rph) * 24f,
                        center = Offset(caretX, caretY + 3f),
                        alpha = sinPi(rph) * 0.45f,
                        style = Stroke(width = 1.2f),
                    )
                }
                if (w1 > 0f) {
                    drawRoundRect(p.nightText, Offset(110f - w1 / 2f, sh.y + sh.h * 0.35f), Size(w1, 3.4f), CornerRadius(1.7f, 1.7f), alpha = 0.88f)
                }
                if (w2 > 0f) {
                    drawRoundRect(p.nightText, Offset(110f - w2 / 2f, sh.y + sh.h * 0.42f), Size(w2, 3.4f), CornerRadius(1.7f, 1.7f), alpha = 0.72f)
                }
                val caretAlpha = (if (sin(t * 48f) > -0.25f) 0.95f else 0.20f) * resetFade
                if (caretAlpha > 0.01f) {
                    drawRoundRect(p.nightText, Offset(caretX, caretY), Size(1.4f, 7.5f), CornerRadius(0.7f, 0.7f), alpha = caretAlpha)
                }
                val edgeCue = easeOut(inv(t, 0.46f, 0.54f)) * (1f - easeOut(inv(t, 0.64f, 0.72f)))
                drawModeFourEdges(sh, bandW, kbTop, edgeCue * 0.75f, p)
                drawKeyboard(sh.x, kbTop, sh.w, kbH, p)
                drawCameraPill(sh.x + sh.w - 15f, sh.y + 24f, pillScale, mode = camera, p = p)
                if (state.showsAccessNotice) {
                    val noticeAlpha = easeOut(inv(t, 0.60f, 0.68f)) * (1f - easeOut(inv(t, 0.86f, 0.94f)))
                    drawAccessNoticePill(x = sh.x + 6f, y = sh.y + 16f, w = 52f, h = 13f, alpha = noticeAlpha)
                }
            }
        } else if (isStatic) {
            drawGlowDaySky(sh.x, sh.y, sh.w, sh.h, p, ripplePhase = 0.45f, rippleMaxR = 32f)
            val kbTopStatic = sh.y + sh.h - kbH
            clipRect(left = 110f, top = sh.y, right = sh.x + sh.w, bottom = sh.y + sh.h) {
                drawGlowNightSky(sh.x, sh.y, sh.w, sh.h, p)
                drawModeFourEdges(sh, bandW, kbTopStatic, 0.75f, p)
                drawRoundRect(p.nightText, Offset(114f, sh.y + sh.h * 0.31f), Size(20f, 3f), CornerRadius(1.5f, 1.5f), alpha = 0.85f)
                drawRoundRect(p.nightText, Offset(114f, sh.y + sh.h * 0.38f), Size(14f, 3f), CornerRadius(1.5f, 1.5f), alpha = 0.70f)
                drawKeyboard(sh.x, kbTopStatic, sh.w, kbH, p)
            }
            drawLine(p.touchTrail, Offset(110f, sh.y), Offset(110f, sh.y + sh.h), strokeWidth = 1.2f, pathEffect = DASH_2_2)
        } else {
            val kbUp = when {
                t < 0.23f -> 0f
                isNight -> easeOut(inv(t, 0.23f, 0.30f))
                else -> 1f - easeOut(inv(t, 0.64f, 0.70f))
            }
            val kbTop = sh.y + sh.h - kbUp * kbH
            val dayPhase = if (!isNight) {
                if (t < 0.23f) inv(t, 0f, 0.23f) else inv(t, 0.66f, 0.96f)
            } else 0f
            drawGlowDaySky(sh.x, sh.y, sh.w, sh.h, p, ripplePhase = dayPhase, rippleMaxR = 36f)
            if (isNight) {
                drawGlowNightSky(sh.x, sh.y, sh.w, sh.h, p)
                val type1 = easeOut(inv(t, 0.29f, 0.40f))
                val type2 = easeOut(inv(t, 0.41f, 0.50f))
                val w1 = type1 * 38f
                val w2 = type2 * 26f
                val onLine2 = type2 > 0.02f
                val caretX = if (onLine2) 110f + w2 / 2f + 2f else 110f + w1 / 2f + 2f
                val caretY = if (onLine2) sh.y + sh.h * 0.345f else sh.y + sh.h * 0.275f
                val rph = inv(t, 0.32f, 0.52f)
                if (rph > 0f && rph < 1f) {
                    drawCircle(
                        color = p.nightRipple,
                        radius = 3f + easeOut(rph) * 26f,
                        center = Offset(caretX, caretY + 3f),
                        alpha = sinPi(rph) * 0.45f,
                        style = Stroke(width = 1.2f),
                    )
                }
                if (w1 > 0f) {
                    drawRoundRect(p.nightText, Offset(110f - w1 / 2f, sh.y + sh.h * 0.29f), Size(w1, 3.4f), CornerRadius(1.7f, 1.7f), alpha = 0.88f)
                }
                if (w2 > 0f) {
                    drawRoundRect(p.nightText, Offset(110f - w2 / 2f, sh.y + sh.h * 0.36f), Size(w2, 3.4f), CornerRadius(1.7f, 1.7f), alpha = 0.72f)
                }
                val caretAlpha = if (sin(t * 48f) > -0.25f) 0.95f else 0.20f
                drawRoundRect(p.nightText, Offset(caretX, caretY), Size(1.4f, 7.5f), CornerRadius(0.7f, 0.7f), alpha = caretAlpha)

                val edgeCue = easeOut(inv(t, 0.54f, 0.60f))
                drawModeFourEdges(sh, bandW, kbTop, edgeCue * 0.75f, p)
            }
            if (kbUp > 0.001f) {
                drawKeyboard(sh.x, kbTop, sh.w, kbH, p)
            }
            drawCameraPill(sh.x + sh.w - 15f, sh.y + 24f, pillScale, mode = camera, p = p)
        }
    }

    // External mic-state indicator sits strictly outside the phone frame.
    drawMicPip(110f, 159f, muted = state.micPip == GlowGuideMicPipState.MUTED, p = p)

    if (access.microphoneDenied) {
        if (isStatic) {
            drawTouchDisc(captured.x + captured.w - bandW / 2f, captured.y + captured.h * 0.52f, 0.9f, 0.95f, 0f, p, onNight = true)
        } else {
            val edgeTap = inv(t, 0.52f, 0.64f)
            if (edgeTap > 0f && edgeTap < 1f) {
                val op = sinPi(edgeTap)
                drawTouchDisc(captured.x + bandW / 2f, captured.y + captured.h * 0.50f, op, lerp(1.15f, 0.84f, op), inv(t, 0.56f, 0.64f), p, onNight = true)
            }
        }
    } else if (isStatic) {
        drawTouchDisc(captured.x + captured.w - bandW / 2f, captured.y + captured.h * 0.40f, 0.9f, 0.95f, 0f, p, onNight = true)
    } else {
        val tap1 = inv(t, 0.16f, 0.27f)
        val tap2 = inv(t, 0.57f, 0.68f)
        when {
            tap1 > 0f && tap1 < 1f -> {
                val op = sinPi(tap1)
                drawTouchDisc(110f, captured.y + captured.h * 0.46f, op, lerp(1.15f, 0.84f, op), inv(t, 0.20f, 0.27f), p, onNight = t >= 0.23f)
            }
            tap2 > 0f && tap2 < 1f -> {
                val op = sinPi(tap2)
                drawTouchDisc(captured.x + bandW / 2f, captured.y + captured.h * 0.46f, op, lerp(1.15f, 0.84f, op), inv(t, 0.61f, 0.68f), p, onNight = t < 0.64f)
            }
        }
    }
}

private fun DrawScope.drawCamSwitchDual(
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val sky = glowGuideSceneSky(GlowGuideScene.CAM_SWITCH_DUAL, t, isStatic, access)
    val isNightSky = sky == GlowGuideSceneSky.NIGHT
    val px = 110f
    val py = 86f
    val baseScale = 1.55f
    // Splitting keeps the current lens (front in this example) on top.
    val rearY = py + baseScale * PILL_H / 4f
    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = if (isNightSky) NIGHT_BAR_COLOR else p.bezelStroke) { sh ->
        drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p)
        if (isStatic) {
            drawCameraPill(px, py, baseScale, mode = GlowGuideCamera.BOTH, p = p, frontOnTop = true)
        } else {
            val pop1 = sinPi(inv(t, 0.19f, 0.27f)) * 0.08f
            val pop2 = sinPi(inv(t, 0.53f, 0.61f)) * 0.08f
            val mode = when {
                t < 0.20f || t >= 0.90f -> GlowGuideCamera.FRONT
                t < 0.54f -> GlowGuideCamera.BOTH
                else -> GlowGuideCamera.REAR
            }
            val flash = sinPi(inv(t, 0.49f, 0.55f)) * 0.85f
            drawCameraPill(px, py, baseScale + pop1 + pop2, mode = mode, p = p, frontOnTop = true, bottomFlashAlpha = flash)
        }
    }
    if (isStatic) {
        drawTouchDisc(px, rearY, 0.9f, 0.96f, 0.3f, p, onNight = isNightSky)
    } else {
        val tap1 = inv(t, 0.14f, 0.24f)
        val tap2 = inv(t, 0.48f, 0.58f)
        when {
            tap1 > 0f && tap1 < 1f -> {
                val op = sinPi(tap1)
                drawTouchDisc(px, py, op, lerp(1.15f, 0.86f, op), inv(t, 0.17f, 0.24f), p, onNight = isNightSky)
            }
            tap2 > 0f && tap2 < 1f -> {
                val op = sinPi(tap2)
                drawTouchDisc(px, rearY, op, lerp(1.15f, 0.86f, op), inv(t, 0.51f, 0.58f), p, onNight = isNightSky)
            }
        }
    }
}

private fun DrawScope.drawCamSwitchSingle(
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val sky = glowGuideSceneSky(GlowGuideScene.CAM_SWITCH_SINGLE, t, isStatic, access)
    val isNightSky = sky == GlowGuideSceneSky.NIGHT
    val trailColor = if (isNightSky) NIGHT_TRAIL else p.touchTrail
    val px = 110f
    val py = 86f
    val baseScale = 1.55f
    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = if (isNightSky) NIGHT_BAR_COLOR else p.bezelStroke) { sh ->
        drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p)
        if (isStatic) {
            drawCameraPill(px, py, baseScale, mode = GlowGuideCamera.REAR, p = p)
        } else {
            val flip = inv(t, 0.24f, 0.34f)
            val sx = if (flip > 0f && flip < 1f) maxOf(0.15f, abs(cos(flip * PI).toFloat())) else 1f
            val mode = if (t >= 0.29f && t < 0.84f) GlowGuideCamera.REAR else GlowGuideCamera.FRONT
            drawCameraPill(px, py, baseScale * sx, baseScale, mode = mode, p = p)
        }
    }
    if (isStatic) {
        drawTouchDisc(px, py, 0.9f, 0.96f, 0f, p, onNight = isNightSky)
        withLayerAlpha(0.9f, VIEWBOX_RECT) {
            drawArc(
                color = trailColor,
                startAngle = 202.62f,
                sweepAngle = 134.76f,
                useCenter = false,
                topLeft = Offset(px - 26f, py - 43.846f),
                size = Size(52f, 32f),
                style = Stroke(width = 1.7f, pathEffect = DASH_3_2_5),
            )
            drawArrowHead(px + 25f, py - 33f, 36f, trailColor, 4f)
        }
    } else {
        val tap = inv(t, 0.18f, 0.30f)
        if (tap > 0f && tap < 1f) {
            val op = sinPi(tap)
            drawTouchDisc(px, py, op, lerp(1.15f, 0.86f, op), inv(t, 0.22f, 0.30f), p, onNight = isNightSky)
        }
    }
}

private fun DrawScope.drawCamOpenOff(
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val state = glowGuideCamOffSceneState(t, isStatic, access)
    val isNightSky = state.sky == GlowGuideSceneSky.NIGHT
    val ghostColor = if (isNightSky) NIGHT_GHOST else p.ghost
    val px = 110f
    val py = if (access.cameraDenied) 94f else 86f
    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = if (isNightSky) NIGHT_BAR_COLOR else p.bezelStroke) { sh ->
        drawGlowSceneSky(state.sky, sh.x, sh.y, sh.w, sh.h, p)
        if (access.cameraDenied) {
            val tapDip = if (isStatic) 0f else sinPi(inv(t, 0.22f, 0.34f))
            val sc = if (isStatic) 1.45f else lerp(1.42f, 1.32f, tapDip)
            drawCameraPill(px, py, sc, mode = state.pillMode, p = p)
            if (state.showsAccessNotice) {
                val noticeAlpha = if (isStatic) {
                    1f
                } else {
                    easeOut(inv(t, 0.28f, 0.38f)) * (1f - easeOut(inv(t, 0.78f, 0.88f)))
                }
                drawAccessNoticePill(x = sh.x + 9f, y = sh.y + 17f, w = sh.w - 18f, h = 15f, alpha = noticeAlpha)
            }
        } else if (isStatic) {
            drawCameraPill(px, py, 1.45f, mode = state.pillMode, p = p)
        } else {
            val open = springOut(inv(t, 0.25f, 0.42f))
            val sc = if (state.pillMode == GlowGuideCamera.FRONT) lerp(0.9f, 1.52f, open) else 1.38f
            drawCameraPill(px, py, sc, mode = state.pillMode, p = p)
        }
    }
    if (state.showsOpenGhost) {
        drawRoundRect(
            color = ghostColor,
            topLeft = Offset(px - 22f, py - 32f),
            size = Size(44f, 64f),
            cornerRadius = CornerRadius(22f, 22f),
            style = Stroke(width = 1.4f, pathEffect = DASH_3_3),
        )
    }
    if (isStatic) {
        drawTouchDisc(px, py, 0.9f, 0.95f, 0.3f, p, onNight = isNightSky)
    } else {
        val tap = inv(t, 0.18f, 0.30f)
        if (tap > 0f && tap < 1f) {
            val op = sinPi(tap)
            drawTouchDisc(px, py, op, lerp(1.15f, 0.86f, op), inv(t, 0.22f, 0.30f), p, onNight = isNightSky)
        }
    }
}

private fun DrawScope.drawCamMove(
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val sky = glowGuideSceneSky(GlowGuideScene.CAM_MOVE, t, isStatic, access)
    val isNightSky = sky == GlowGuideSceneSky.NIGHT
    val trailColor = if (isNightSky) NIGHT_TRAIL else p.touchTrail
    val ghostColor = if (isNightSky) NIGHT_GHOST else p.ghost
    val press = easeOut(inv(t, 0.14f, 0.22f))
    val drag = easeInOut(inv(t, 0.22f, 0.56f))
    val drop = easeOut(inv(t, 0.56f, 0.64f))
    val reset = easeInOut(inv(t, 0.82f, 0.92f))
    val hold = press * (1f - drop)

    var px = 0f
    var py = 0f
    var x1 = 0f
    var y1 = 0f
    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = if (isNightSky) NIGHT_BAR_COLOR else p.bezelStroke) { sh ->
        drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p)
        val x0 = sh.x + sh.w - 22f
        val y0 = sh.y + 38f
        x1 = sh.x + 24f
        y1 = sh.y + sh.h - 38f
        val cpx = (x0 + x1) / 2f - 10f
        val cpy = (y0 + y1) / 2f - 8f
        val curve = Path().apply {
            moveTo(x0, y0)
            quadraticTo(cpx, cpy, x1, y1)
        }
        if (isStatic) {
            drawRoundRect(ghostColor, Offset(x0 - 11f, y0 - 16f), Size(22f, 32f), CornerRadius(11f, 11f), alpha = 0.85f, style = Stroke(width = 1.2f, pathEffect = DASH_2_5))
            drawPath(curve, trailColor, alpha = 0.75f, style = Stroke(width = 1.8f, cap = StrokeCap.Round, pathEffect = DASH_3_3))
            withLayerAlpha(0.85f, VIEWBOX_RECT) {
                drawArrowHead(x1 + 9f, y1 - 7f, 138f, trailColor, 4.2f)
            }
            drawCameraPill(x1, y1, 0.82f, mode = GlowGuideCamera.FRONT, p = p)
        } else {
            val u = if (reset > 0.5f) 0f else drag
            val m = 1f - u
            px = m * m * x0 + 2f * m * u * cpx + u * u * x1
            py = m * m * y0 + 2f * m * u * cpy + u * u * y1
            val ghostOp = drag * (1f - drop) * 0.65f
            val pathOp = drag * (1f - drop) * 0.60f
            if (ghostOp > 0.001f) {
                drawRoundRect(ghostColor, Offset(x0 - 11f, y0 - 16f), Size(22f, 32f), CornerRadius(11f, 11f), alpha = ghostOp, style = Stroke(width = 1.2f, pathEffect = DASH_2_5))
            }
            if (pathOp > 0.001f) {
                drawPath(curve, trailColor, alpha = pathOp, style = Stroke(width = 1.8f, cap = StrokeCap.Round, pathEffect = DASH_3_3))
            }
            val sc = 0.82f + hold * 0.08f
            val pillOp = if (reset > 0f) abs(cos(reset * PI).toFloat()) else 1f
            drawCameraPill(px, py, sc, mode = GlowGuideCamera.FRONT, p = p, alpha = pillOp, shadowAlpha = hold * 0.8f)
        }
    }
    if (isStatic) {
        drawTouchDisc(x1, y1, 0.9f, 0.92f, 0f, p, onNight = isNightSky)
    } else {
        drawTouchDisc(px, py, hold * (1f - reset), lerp(1.14f, 0.88f, press), inv(t, 0.14f, 0.24f), p, onNight = isNightSky)
    }
}

private fun DrawScope.drawCamPinch(
    t: Float,
    isStatic: Boolean,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val sky = glowGuideSceneSky(GlowGuideScene.CAM_PINCH, t, isStatic, access)
    val isNightSky = sky == GlowGuideSceneSky.NIGHT
    val trailColor = if (isNightSky) NIGHT_TRAIL else p.touchTrail
    val ghostColor = if (isNightSky) NIGHT_GHOST else p.ghost
    val px = 110f
    val py = 86f
    val appear = easeOut(inv(t, 0.08f, 0.14f))
    val pinch = easeInOut(inv(t, 0.14f, 0.38f))
    val snap = t >= 0.38f && t < 0.67f
    val lift = easeOut(inv(t, 0.38f, 0.44f))
    val reopenTap = inv(t, 0.62f, 0.72f)
    val reopenSpring = springOut(inv(t, 0.67f, 0.80f))

    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = if (isNightSky) NIGHT_BAR_COLOR else p.bezelStroke) { sh ->
        drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p)
        if (isStatic) {
            drawRoundRect(ghostColor, Offset(px - 24f, py - 35f), Size(48f, 70f), CornerRadius(24f, 24f), alpha = 0.9f, style = Stroke(width = 1.3f, pathEffect = DASH_3_3))
            drawCameraPill(px, py, 1.25f, mode = GlowGuideCamera.OFF, p = p)
        } else {
            val ghostOp = pinch * (1f - reopenSpring) * if (t >= 0.88f) 0f else 0.75f
            if (ghostOp > 0.001f) {
                drawRoundRect(ghostColor, Offset(px - 24f, py - 35f), Size(48f, 70f), CornerRadius(24f, 24f), alpha = ghostOp, style = Stroke(width = 1.3f, pathEffect = DASH_3_3))
            }
            when {
                snap -> {
                    val snapSc = lerp(0.92f, 1.24f, springOut(inv(t, 0.38f, 0.46f)))
                    drawCameraPill(px, py, snapSc, mode = GlowGuideCamera.OFF, p = p)
                }
                t >= 0.67f -> {
                    drawCameraPill(px, py, lerp(0.85f, 1.68f, reopenSpring), mode = GlowGuideCamera.FRONT, p = p)
                }
                else -> {
                    drawCameraPill(px, py, lerp(1.68f, 0.92f, pinch), mode = GlowGuideCamera.FRONT, p = p)
                }
            }
        }
    }
    if (isStatic) {
        drawLine(trailColor, Offset(px - 36f, py - 34f), Offset(px - 14f, py - 14f), strokeWidth = 1.8f, cap = StrokeCap.Round)
        drawArrowHead(px - 13f, py - 13f, 42f, trailColor, 4f)
        drawLine(trailColor, Offset(px + 36f, py + 34f), Offset(px + 14f, py + 14f), strokeWidth = 1.8f, cap = StrokeCap.Round)
        drawArrowHead(px + 13f, py + 13f, -138f, trailColor, 4f)
    } else {
        val spread = lerp(34f, 10f, pinch)
        val dop = appear * (1f - lift)
        drawTouchDisc(px - spread * 0.78f, py - spread, dop, 0.86f, 0f, p, onNight = isNightSky)
        drawTouchDisc(px + spread * 0.78f, py + spread, dop, 0.86f, 0f, p, onNight = isNightSky)
        if (reopenTap > 0f && reopenTap < 1f) {
            val op = sinPi(reopenTap)
            drawTouchDisc(px, py, op, lerp(1.12f, 0.86f, op), inv(t, 0.65f, 0.72f), p, onNight = isNightSky)
        }
    }
}

private fun DrawScope.drawCloseAndroid(
    t: Float,
    isStatic: Boolean,
    camera: GlowGuideCamera,
    access: GlowGuideAccess,
    p: GlowGuideScenePalette,
) {
    val sky = glowGuideSceneSky(GlowGuideScene.CLOSE_ANDROID, t, isStatic, access)
    val isNightSky = sky == GlowGuideSceneSky.NIGHT
    val press = easeOut(inv(t, 0.16f, 0.24f))
    val drag = easeInOut(inv(t, 0.24f, 0.46f))
    val dismiss = easeIn(inv(t, 0.44f, 0.56f))
    val lift = easeOut(inv(t, 0.44f, 0.52f))
    val reset = easeInOut(inv(t, 0.80f, 0.92f))
    val pillScale = if (camera == GlowGuideCamera.OFF) 0.66f else 0.60f
    val barColor = if (!isStatic && isNightSky && (drag < 0.20f || reset > 0.65f)) NIGHT_BAR_COLOR else p.bezelStroke
    val trailColor = if (isNightSky) SPLIT_NIGHT_TRAIL else p.touchTrail

    lateinit var captured: PhoneShell
    drawPhoneShell(110f, 88f, 92f, 148f, p, barColor = barColor) { sh ->
        captured = sh
        val screenRect = Rect(sh.x, sh.y, sh.x + sh.w, sh.y + sh.h)
        drawHomeMock(sh.x, sh.y, sh.w, sh.h, p)
        val backChev = Path().apply {
            val midY = sh.y + sh.h * 0.56f
            moveTo(sh.x + 11f, midY - 5f)
            lineTo(sh.x + 6f, midY)
            lineTo(sh.x + 11f, midY + 5f)
        }
        if (isStatic) {
            withTransform({ translate(top = -sh.h * 0.45f) }) {
                drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p)
                drawCameraPill(sh.x + sh.w - 17f, sh.y + 30f, pillScale, mode = camera, p = p)
            }
            drawLine(p.touchTrail, Offset(sh.x + 10f, sh.y + sh.h - 14f), Offset(sh.x + sh.w - 10f, sh.y + sh.h - 14f), strokeWidth = 1.1f, pathEffect = DASH_2_5, alpha = 0.65f)
            drawPath(backChev, p.touchTrail, alpha = 0.75f, style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        } else {
            val gy = if (reset > 0.5f) 0f else -(drag * (sh.h * 0.45f) + dismiss * (sh.h * 0.65f))
            val glowOp = if (reset > 0f) {
                if (reset < 0.5f) 0f else inv(reset, 0.5f, 1f)
            } else 1f
            withLayerAlpha(glowOp, screenRect) {
                withTransform({ translate(top = gy) }) {
                    drawGlowSceneSky(sky, sh.x, sh.y, sh.w, sh.h, p, ripplePhase = inv(t, 0f, 0.30f), rippleMaxR = 34f)
                    drawCameraPill(sh.x + sh.w - 17f, sh.y + 30f, pillScale, mode = camera, p = p)
                }
            }
            val bottomOp = press * (1f - dismiss) * 0.8f
            if (bottomOp > 0.001f) {
                val bottomLineColor = if (isNightSky && drag < 0.15f) NIGHT_TRAIL else p.touchTrail
                drawLine(bottomLineColor, Offset(sh.x + 10f, sh.y + sh.h - 14f), Offset(sh.x + sh.w - 10f, sh.y + sh.h - 14f), strokeWidth = 1.1f, pathEffect = DASH_2_5, alpha = bottomOp)
            }
            val chevOp = sinPi(inv(t, 0.06f, 0.28f)) * 0.55f
            if (chevOp > 0.001f) {
                drawPath(backChev, if (isNightSky) NIGHT_TRAIL else p.touchTrail, alpha = chevOp, style = Stroke(width = 1.8f, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
    val startY = captured.y + captured.h - 26f
    val endY = captured.y + 42f
    if (isStatic) {
        drawLine(trailColor, Offset(110f, startY), Offset(110f, endY), strokeWidth = 2f, pathEffect = DASH_3_3)
        drawArrowHead(110f, endY - 1f, -90f, if (isNightSky) NIGHT_TRAIL else p.touchTrail, 5f)
        drawCircle(p.touchFillDay, radius = 7f, center = Offset(110f, startY))
        drawCircle(p.touchStrokeDay, radius = 7f, center = Offset(110f, startY), style = Stroke(width = 1.6f))
    } else {
        val ty = lerp(startY, endY, drag)
        val trailOp = drag * (1f - lift) * 0.62f
        if (trailOp > 0.001f) {
            drawLine(trailColor, Offset(110f, startY), Offset(110f, ty), strokeWidth = 2.2f, cap = StrokeCap.Round, pathEffect = DASH_3_3_5, alpha = trailOp)
        }
        drawTouchDisc(110f, ty, press * (1f - lift) * (1f - reset), lerp(1.16f, 0.88f, press), inv(t, 0.16f, 0.26f), p, onNight = isNightSky)
    }
}
