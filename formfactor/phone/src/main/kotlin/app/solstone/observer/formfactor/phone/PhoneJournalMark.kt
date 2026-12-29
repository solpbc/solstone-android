// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import app.solstone.core.identity.PairingGeneration
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalMarkEvent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Journal mark design tokens.
 */
object JournalMarkTokens {
    val chipOneBorder = SolstoneColors.markGenericChipOne      // dashed, on paper
    val chipTwoBorder = SolstoneColors.markGenericChipTwo      // dashed, on paper
    val genericPaper = SolstoneColors.markGenericPaper         // fills the chip and runs under the dashes
    const val GENERIC_BACKING_RATIO = 3f                       // the paper under the dashes, in border widths
    const val IDENTIFIED_TINT_ALPHA = 0.12f                    // § 2.1; identified only
    const val RADIUS_RATIO = 0.25f                             // 0.25 × side
    const val BORDER_RATIO = 2f / 48f                          // above fixedBorderMaxSide
    val fixedBorder = 2.dp                                     // § 2.1: fixed up to fixedBorderMaxSide
    val fixedBorderMaxSide = 64.dp
    const val GLYPH_BOX_RATIO = 28f / 48f                      // § 2.1: 28 in a 48 side
    const val GLYPH_STROKE_UNITS = 2f                          // § 2.1: in the glyph's own units
    const val GAP_RATIO = 0.23f
    const val DASH_ON_RATIO = 3.2f / 27f
    const val DASH_OFF_RATIO = 2.4f / 27f
    val wordInk = SolstoneColors.surfaceDark                   // #1A1A1A
    val middotInk = SolstoneColors.markMiddotInk               // #6E6453
    val cardFill = SolstoneColors.markCardFill                 // warm-bright #FFFDF9
    val cardBorder = SolstoneColors.markCardBorder             // warm hairline
    val unavailableBorder = SolstoneColors.markUnavailableBorder
    val unavailableFill = SolstoneColors.markUnavailableFill
    val unavailableGlyph = SolstoneColors.markUnavailableGlyph
    val cardRadius = 12.dp
    val GENERIC_ACCESSIBLE_NAME get() = phoneText("android.journalmark.journal.not.set.up.yet")
    val UNCONFIRMED_ACCESSIBLE_NAME get() = phoneText("android.journalmark.notconfirmed")
    val LOADING_ACCESSIBLE_NAME get() = phoneText("android.journalmark.notreadyet")
    val UNAVAILABLE_ACCESSIBLE_NAME get() = phoneText("android.journalmark.journal.s.mark.unavailable.right")
    val NOT_PRESENTED_ACCESSIBLE_NAME get() = phoneText("android.journalmark.noidentity")
}

internal fun journalMarkSpokenForm(presentation: JournalMarkPresentation): String = when (presentation) {
    is JournalMarkPresentation.Identified -> {
        val mark = presentation.mark
        val words = mark.words
        check(words.size >= 2) { "an identified journal mark speaks two words" }
        listOf(mark.icon1.colorName, mark.icon2.colorName, words[0], words[1]).joinToString(", ")
    }
    JournalMarkPresentation.Unavailable -> JournalMarkTokens.UNAVAILABLE_ACCESSIBLE_NAME
    JournalMarkPresentation.Loading -> JournalMarkTokens.LOADING_ACCESSIBLE_NAME
    JournalMarkPresentation.Generic -> JournalMarkTokens.GENERIC_ACCESSIBLE_NAME
    JournalMarkPresentation.Unconfirmed -> JournalMarkTokens.UNCONFIRMED_ACCESSIBLE_NAME
}

fun parseHexColor(hex: String, defaultColor: Color): Color {
    val trimmed = hex.trim().removePrefix("#")
    if (trimmed.length != 6) return defaultColor
    val rgb = trimmed.toIntOrNull(radix = 16) ?: return defaultColor
    val packed = (0xFF shl 24) or rgb
    return Color(packed)
}

/**
 * Parses simple inner SVG elements and draws them into the canvas draw scope.
 */
private fun DrawScope.drawSvgMarkup(svg: String, color: Color, chipSide: Float) {
    val glyphBox = chipSide * JournalMarkTokens.GLYPH_BOX_RATIO
    val scale = glyphBox / 24f
    val glyphStroke = Stroke(
        width = JournalMarkTokens.GLYPH_STROKE_UNITS * scale,
        cap = StrokeCap.Round,
        join = StrokeJoin.Round,
    )
    val offsetX = (chipSide - glyphBox) / 2f
    val offsetY = offsetX

    val elementRegex = Regex("<(path|circle|line|rect|ellipse|polyline|polygon)\\s+([^>]*)/?>")
    val attrRegex = Regex("""([a-zA-Z0-9_\-]+)\s*=\s*["']([^"']*)["']""")

    elementRegex.findAll(svg).forEach { match ->
        val tag = match.groupValues[1]
        val attrsStr = match.groupValues[2]
        val attrs = attrRegex.findAll(attrsStr).associate { it.groupValues[1] to it.groupValues[2] }

        when (tag) {
            "path" -> {
                val d = attrs["d"] ?: return@forEach
                val androidPath = androidx.core.graphics.PathParser.createPathFromPathData(d)
                val composePath = androidPath.asComposePath()
                val matrix = androidx.compose.ui.graphics.Matrix().apply {
                    translate(offsetX, offsetY)
                    scale(scale, scale)
                }
                composePath.transform(matrix)
                drawPath(composePath, color = color, style = glyphStroke)
            }
            "circle" -> {
                val cx = (attrs["cx"]?.toFloatOrNull() ?: 0f) * scale + offsetX
                val cy = (attrs["cy"]?.toFloatOrNull() ?: 0f) * scale + offsetY
                val r = (attrs["r"]?.toFloatOrNull() ?: 0f) * scale
                drawCircle(color = color, radius = r, center = Offset(cx, cy), style = glyphStroke)
            }
            "ellipse" -> {
                val cx = (attrs["cx"]?.toFloatOrNull() ?: 0f) * scale + offsetX
                val cy = (attrs["cy"]?.toFloatOrNull() ?: 0f) * scale + offsetY
                val rx = (attrs["rx"]?.toFloatOrNull() ?: 0f) * scale
                val ry = (attrs["ry"]?.toFloatOrNull() ?: 0f) * scale
                val topLeft = Offset(cx - rx, cy - ry)
                val size = Size(rx * 2f, ry * 2f)
                drawOval(color = color, topLeft = topLeft, size = size, style = glyphStroke)
            }
            "line" -> {
                val x1 = (attrs["x1"]?.toFloatOrNull() ?: 0f) * scale + offsetX
                val y1 = (attrs["y1"]?.toFloatOrNull() ?: 0f) * scale + offsetY
                val x2 = (attrs["x2"]?.toFloatOrNull() ?: 0f) * scale + offsetX
                val y2 = (attrs["y2"]?.toFloatOrNull() ?: 0f) * scale + offsetY
                drawLine(color = color, start = Offset(x1, y1), end = Offset(x2, y2), strokeWidth = glyphStroke.width, cap = StrokeCap.Round)
            }
            "rect" -> {
                val x = (attrs["x"]?.toFloatOrNull() ?: 0f) * scale + offsetX
                val y = (attrs["y"]?.toFloatOrNull() ?: 0f) * scale + offsetY
                val w = (attrs["width"]?.toFloatOrNull() ?: 0f) * scale
                val h = (attrs["height"]?.toFloatOrNull() ?: 0f) * scale
                val rx = (attrs["rx"]?.toFloatOrNull() ?: 0f) * scale
                if (rx > 0f) {
                    drawRoundRect(color = color, topLeft = Offset(x, y), size = Size(w, h), cornerRadius = CornerRadius(rx, rx), style = glyphStroke)
                } else {
                    drawRect(color = color, topLeft = Offset(x, y), size = Size(w, h), style = glyphStroke)
                }
            }
            "polyline", "polygon" -> {
                val pointsStr = attrs["points"] ?: return@forEach
                val coords = pointsStr.trim().split(Regex("""[\s,]+""")).mapNotNull { it.toFloatOrNull() }
                if (coords.size >= 4) {
                    val p = androidx.compose.ui.graphics.Path()
                    p.moveTo(coords[0] * scale + offsetX, coords[1] * scale + offsetY)
                    var i = 2
                    while (i + 1 < coords.size) {
                        p.lineTo(coords[i] * scale + offsetX, coords[i + 1] * scale + offsetY)
                        i += 2
                    }
                    if (tag == "polygon") p.close()
                    drawPath(p, color = color, style = glyphStroke)
                }
            }
        }
    }
}

/**
 * One chip: a tinted, bordered tile holding a glyph.
 */
@Composable
private fun JournalMarkChip(
    side: Dp,
    border: Color,
    rotationDegrees: Float,
    isGeneric: Boolean = false,
    isUnavailable: Boolean = false,
    glyphMarkup: String? = null,
) {
    Box(
        Modifier
            .size(side)
            .rotate(rotationDegrees),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(side)) {
            val s = size.minDimension
            val strokeWidth = if (s <= JournalMarkTokens.fixedBorderMaxSide.toPx()) {
                JournalMarkTokens.fixedBorder.toPx()
            } else {
                s * JournalMarkTokens.BORDER_RATIO
            }
            val radius = CornerRadius(s * JournalMarkTokens.RADIUS_RATIO)
            val inset = strokeWidth / 2f
            val boxSize = Size(s - strokeWidth, s - strokeWidth)
            val topLeft = Offset(inset, inset)
            drawRoundRect(
                color = when {
                    isUnavailable -> JournalMarkTokens.unavailableFill
                    isGeneric -> JournalMarkTokens.genericPaper
                    else -> border.copy(alpha = JournalMarkTokens.IDENTIFIED_TINT_ALPHA)
                },
                topLeft = topLeft,
                size = boxSize,
                cornerRadius = radius,
            )
            if (isGeneric) {
                // Paper under the dashes too, so the gaps never show the ground behind the mark.
                drawRoundRect(
                    color = JournalMarkTokens.genericPaper,
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = radius,
                    style = Stroke(width = strokeWidth * JournalMarkTokens.GENERIC_BACKING_RATIO),
                )
                drawRoundRect(
                    color = border,
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = radius,
                    style = Stroke(
                        width = strokeWidth,
                        pathEffect = PathEffect.dashPathEffect(
                            floatArrayOf(
                                s * JournalMarkTokens.DASH_ON_RATIO,
                                s * JournalMarkTokens.DASH_OFF_RATIO,
                            ),
                        ),
                    ),
                )
            } else {
                drawRoundRect(
                    color = border,
                    topLeft = topLeft,
                    size = boxSize,
                    cornerRadius = radius,
                    style = Stroke(width = strokeWidth),
                )
                if (glyphMarkup != null) {
                    drawSvgMarkup(glyphMarkup, border, s)
                }
            }
        }
        if (isUnavailable) {
            // The chip keeps its size under large text, so its question mark is drawn at the usual size.
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density)) {
                Text(
                    text = "?",
                    color = JournalMarkTokens.unavailableGlyph,
                    fontSize = (side.value * 0.58f).sp,
                    lineHeight = side.value.sp,
                )
            }
        }
    }
}

/**
 * Chip pair: chip 1 and chip 2.
 *
 * A rotated chip's true bounding box is wider than its side (`S · 1.4143` diagonal),
 * so any rotated chip is wrapped in a reserved square to avoid corner clipping.
 */
@Composable
fun JournalMarkChips(
    side: Dp,
    mark: JournalMark? = null,
    unavailable: Boolean = false,
    modifier: Modifier = Modifier,
    /** The no-identity slot: the dashed chips, in neutral ink, because nothing here is ours. */
    neutral: Boolean = false,
) {
    val diamondBox = side * 1.4143f
    val icon1 = mark?.icon1
    val icon2 = mark?.icon2

    val color1 = if (neutral) JournalMarkTokens.middotInk else if (unavailable) JournalMarkTokens.unavailableBorder else if (icon1 != null) parseHexColor(icon1.colorHex, JournalMarkTokens.chipOneBorder) else JournalMarkTokens.chipOneBorder
    val color2 = if (neutral) JournalMarkTokens.middotInk else if (unavailable) JournalMarkTokens.unavailableBorder else if (icon2 != null) parseHexColor(icon2.colorHex, JournalMarkTokens.chipTwoBorder) else JournalMarkTokens.chipTwoBorder

    val rot1 = if (unavailable) 0f else (icon1?.rot ?: 0).toFloat()
    val rot2 = if (unavailable) 0f else (icon2?.rot ?: 45).toFloat()

    val isGeneric = mark == null && !unavailable

    Row(
        modifier = modifier.clearAndSetSemantics { },
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (rot1 != 0f) {
            Box(Modifier.size(diamondBox), contentAlignment = Alignment.Center) {
                JournalMarkChip(
                    side = side,
                    border = color1,
                    rotationDegrees = rot1,
                    isGeneric = isGeneric,
                    isUnavailable = unavailable,
                    glyphMarkup = icon1?.svg,
                )
            }
        } else {
            JournalMarkChip(
                side = side,
                border = color1,
                rotationDegrees = rot1,
                isGeneric = isGeneric,
                isUnavailable = unavailable,
                glyphMarkup = icon1?.svg,
            )
        }

        Spacer(Modifier.width(side * JournalMarkTokens.GAP_RATIO))

        if (rot2 != 0f) {
            Box(Modifier.size(diamondBox), contentAlignment = Alignment.Center) {
                JournalMarkChip(
                    side = side,
                    border = color2,
                    rotationDegrees = rot2,
                    isGeneric = isGeneric,
                    isUnavailable = unavailable,
                    glyphMarkup = icon2?.svg,
                )
            }
        } else {
            JournalMarkChip(
                side = side,
                border = color2,
                rotationDegrees = rot2,
                isGeneric = isGeneric,
                isUnavailable = unavailable,
                glyphMarkup = icon2?.svg,
            )
        }
    }
}

/**
 * Journal mark word pair: word 1 and word 2.
 */
@Composable
fun JournalMarkWords(
    first: String,
    second: String,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    val style = TextStyle(
        fontFamily = ComfortaaBold,
        fontWeight = FontWeight.Bold,
        fontSize = fontSize,
    )
    Row(
        modifier = modifier.clearAndSetSemantics { },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = first, color = JournalMarkTokens.wordInk, style = style)
        Text(text = " · ", color = JournalMarkTokens.middotInk, style = style)
        Text(text = second, color = JournalMarkTokens.wordInk, style = style)
    }
}

/**
 * The words in a card too narrow to promise one line: one text, so two long words wrap between them
 * rather than squeezing the second. A line break takes the dot's place: the dot never ends a line or
 * starts one.
 */
@Composable
private fun JournalMarkWordsWrapping(
    first: String,
    second: String,
    fontSize: TextUnit,
) {
    val style = TextStyle(
        fontFamily = ComfortaaBold,
        fontWeight = FontWeight.Bold,
        fontSize = fontSize,
        textAlign = TextAlign.Center,
    )
    var wrapped by remember(first, second) { mutableStateOf(false) }
    Text(
        text = buildAnnotatedString {
            withStyle(SpanStyle(color = JournalMarkTokens.wordInk)) { append(first) }
            if (wrapped) {
                append("\n")
            } else {
                withStyle(SpanStyle(color = JournalMarkTokens.middotInk)) { append(" · ") }
            }
            withStyle(SpanStyle(color = JournalMarkTokens.wordInk)) { append(second) }
        },
        style = style,
        onTextLayout = { if (it.lineCount > 1) wrapped = true },
    )
}

/**
 * Journal mark card with chips and words.
 */
@Composable
fun JournalMarkCard(
    presentation: JournalMarkPresentation = JournalMarkPresentation.Generic,
    modifier: Modifier = Modifier,
    size: JournalMarkCardSize = JournalMarkCardSize.Full,
) {
    val mark = (presentation as? JournalMarkPresentation.Identified)?.mark
    val isUnavailable = presentation is JournalMarkPresentation.Unavailable

    val (word1, word2) = journalMarkDisplayWords(presentation)

    JournalMarkCardFrame(journalMarkSpokenForm(presentation), size, modifier) {
        JournalMarkChips(side = size.chipSide, mark = mark, unavailable = isUnavailable)
        Spacer(Modifier.height(size.gap))
        JournalMarkCardWords(word1, word2, size)
    }
}

internal fun journalMarkDisplayWords(presentation: JournalMarkPresentation): Pair<String, String> =
    when (presentation) {
        is JournalMarkPresentation.Identified -> {
            val words = presentation.mark.words
            check(words.size >= 2) { "an identified journal mark displays two words" }
            words[0] to words[1]
        }
        JournalMarkPresentation.Unavailable ->
            phoneText("android.journalmark.fallbackmark") to phoneText("android.journalmark.fallbackunavailable")
        JournalMarkPresentation.Generic, JournalMarkPresentation.Loading, JournalMarkPresentation.Unconfirmed -> {
            val parts = journalMarkWordPair(phoneText("android.journalmark.yourjournal"))
            parts.first() to parts.getOrElse(1) { "" }
        }
    }

/** The two parts of one translated phrase, so each language puts them in its own order. */
internal fun journalMarkWordPair(phrase: String): List<String> =
    phrase.split('\u00B7').map { it.trim() }

/** The slot for a peer that presented no identity. Same geometry as every mark, in neutral ink. */
@Composable
internal fun JournalMarkNotPresentedCard(
    modifier: Modifier = Modifier,
    size: JournalMarkCardSize = JournalMarkCardSize.Full,
) {
    val words = journalMarkWordPair(phoneText("android.journalmark.notpresented"))
    JournalMarkCardFrame(JournalMarkTokens.NOT_PRESENTED_ACCESSIBLE_NAME, size, modifier) {
        JournalMarkChips(side = size.chipSide, neutral = true)
        Spacer(Modifier.height(size.gap))
        JournalMarkCardWords(words.getOrElse(0) { "" }, words.getOrElse(1) { "" }, size)
    }
}

@Composable
private fun JournalMarkCardWords(first: String, second: String, size: JournalMarkCardSize) {
    // Speak the card once while keeping the rendered words in the unmerged tree.
    Box(Modifier.clearAndSetSemantics { }) {
        JournalMarkWordsWrapping(first, second, size.wordSize)
    }
}

/** [Compact] puts two cards side by side on a phone. */
enum class JournalMarkCardSize(
    internal val chipSide: Dp,
    internal val gap: Dp,
    internal val wordSize: TextUnit,
    internal val horizontalPadding: Dp,
    internal val verticalPadding: Dp,
) {
    Full(48.dp, 12.dp, 18.sp, 22.dp, 18.dp),
    Compact(36.dp, 8.dp, 13.sp, 8.dp, 12.dp),
}

@Composable
private fun JournalMarkCardFrame(
    accessibleName: String,
    size: JournalMarkCardSize,
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .shellSurface(
                color = JournalMarkTokens.cardFill,
                hairline = JournalMarkTokens.cardBorder,
                shape = RoundedCornerShape(JournalMarkTokens.cardRadius),
            )
            .padding(horizontal = size.horizontalPadding, vertical = size.verticalPadding)
            .semantics(mergeDescendants = true) {
                contentDescription = accessibleName
            }
            .testTag("journalMarkCard"),
        horizontalAlignment = Alignment.CenterHorizontally,
        content = content,
    )
}

internal enum class PairingPromptAction { Confirm, Drop }

internal sealed class PairingPromptShape {
    abstract val showsQuestion: Boolean
    abstract val card: JournalMarkPresentation?
    abstract val withBody: Boolean
    abstract val primary: PairingPromptAction?
    abstract val secondary: PairingPromptAction?
    abstract val primaryEnabled: Boolean

    object Connecting : PairingPromptShape() {
        override val showsQuestion: Boolean = false
        override val card: JournalMarkPresentation? = null
        override val withBody: Boolean = false
        override val primary: PairingPromptAction? = null
        override val secondary: PairingPromptAction? = null
        override val primaryEnabled: Boolean = false
    }

    data class Unverified(
        override val withBody: Boolean,
        override val card: JournalMarkPresentation,
        override val primaryEnabled: Boolean,
    ) : PairingPromptShape() {
        override val showsQuestion: Boolean = false
        override val primary: PairingPromptAction = PairingPromptAction.Confirm
        override val secondary: PairingPromptAction = PairingPromptAction.Drop
    }

    data class Match(
        override val card: JournalMarkPresentation,
        override val primaryEnabled: Boolean,
    ) : PairingPromptShape() {
        override val showsQuestion: Boolean = true
        override val withBody: Boolean = false
        override val primary: PairingPromptAction = PairingPromptAction.Confirm
        override val secondary: PairingPromptAction = PairingPromptAction.Drop
    }
}

internal const val PAIRING_CONNECTING_TAG = "pairingConnecting"
internal const val PAIRING_CONTINUE_ANYWAY_TAG = "pairingContinueAnyway"
internal const val PAIRING_CANCEL_PAIRING_TAG = "pairingCancelPairing"
internal const val PAIRING_YES_TAG = "pairingYes"
internal const val PAIRING_NO_MATCH_TAG = "pairingNoMatch"
internal const val PAIRING_TRY_AGAIN_TAG = "pairingTryAgain"
internal const val PAIRING_ANSWER_NOT_SAVED_TAG = "pairingAnswerNotSaved"
internal const val PAIRING_SCAN_AGAIN_TAG = "pairingScanAgain"
internal const val PAIRING_NOT_CHANGED_TAG = "pairingNotChanged"
internal const val PAIRING_GET_HELP_TAG = "pairingGetHelp"

internal fun pairingPromptRequestsMark(
    coordinator: JournalIdentityRefreshCoordinator?,
    presentation: JournalMarkPresentation,
    presentationGeneration: PairingGeneration?,
    currentPairing: PairingGeneration?,
): Boolean {
    if (coordinator == null) return false
    if (currentPairing == null) return false
    if (presentationGeneration != currentPairing) return true
    return when (presentation) {
        JournalMarkPresentation.Loading,
        JournalMarkPresentation.Unavailable -> true
        is JournalMarkPresentation.Identified,
        JournalMarkPresentation.Unconfirmed,
        JournalMarkPresentation.Generic -> false
    }
}

internal fun pairingPromptShape(
    coordinator: JournalIdentityRefreshCoordinator?,
    presentation: JournalMarkPresentation,
    presentationGeneration: PairingGeneration?,
    currentPairing: PairingGeneration?,
    awaiting: Boolean = false,
): PairingPromptShape {
    if (coordinator == null) {
        return PairingPromptShape.Unverified(
            withBody = false,
            card = JournalMarkPresentation.Generic,
            primaryEnabled = isPairingConfirmationEnabled(
                coordinator = coordinator,
                presentationGeneration = presentationGeneration,
                currentPairing = currentPairing,
                presentation = JournalMarkPresentation.Generic,
            ),
        )
    }
    if (awaiting) {
        return PairingPromptShape.Connecting
    }
    if (presentationGeneration != currentPairing || presentation is JournalMarkPresentation.Loading) {
        return PairingPromptShape.Connecting
    }
    return when (presentation) {
        JournalMarkPresentation.Unconfirmed,
        JournalMarkPresentation.Generic -> PairingPromptShape.Unverified(
            withBody = false,
            card = JournalMarkPresentation.Generic,
            primaryEnabled = isPairingConfirmationEnabled(
                coordinator = coordinator,
                presentationGeneration = presentationGeneration,
                currentPairing = currentPairing,
                presentation = JournalMarkPresentation.Generic,
            ),
        )
        JournalMarkPresentation.Unavailable -> PairingPromptShape.Unverified(
            withBody = true,
            card = JournalMarkPresentation.Unavailable,
            primaryEnabled = isPairingConfirmationEnabled(
                coordinator = coordinator,
                presentationGeneration = presentationGeneration,
                currentPairing = currentPairing,
                presentation = JournalMarkPresentation.Unavailable,
            ),
        )
        is JournalMarkPresentation.Identified -> PairingPromptShape.Match(
            card = presentation,
            primaryEnabled = isPairingConfirmationEnabled(
                coordinator = coordinator,
                presentationGeneration = presentationGeneration,
                currentPairing = currentPairing,
                presentation = presentation,
            ),
        )
        JournalMarkPresentation.Loading -> {
            // Current-generation Loading is handled in step 2, and this arm must not request.
            error("unreachable")
        }
    }
}

internal sealed class PairingPromptWait {
    object None : PairingPromptWait()
    object OpenPending : PairingPromptWait()
    data class Ticket(val ticket: Long) : PairingPromptWait()
}

internal fun pairingPromptWaitAfterRequest(
    requestsMark: Boolean,
    ticket: Long?,
): PairingPromptWait {
    if (!requestsMark) return PairingPromptWait.None
    if (ticket == null) return PairingPromptWait.None
    return PairingPromptWait.Ticket(ticket)
}

internal fun isPairingConfirmationEnabled(
    coordinator: JournalIdentityRefreshCoordinator?,
    presentationGeneration: PairingGeneration?,
    currentPairing: PairingGeneration?,
    presentation: JournalMarkPresentation,
): Boolean {
    if (coordinator == null) return true
    if (presentationGeneration != currentPairing) return false
    return when (presentation) {
        is JournalMarkPresentation.Identified,
        JournalMarkPresentation.Generic,
        JournalMarkPresentation.Unconfirmed,
        JournalMarkPresentation.Unavailable -> true
        JournalMarkPresentation.Loading -> false
    }
}

@Composable
fun PairingSuccessMark(
    coordinator: JournalIdentityRefreshCoordinator?,
    onConfirmed: () -> Unit = {},
    onMismatch: suspend () -> PairingMismatchResult = { PairingMismatchResult.Disconnected },
    onMismatchCleared: () -> Unit = { onConfirmed() },
    onYes: (suspend (PairingGeneration) -> Boolean)? = null,
    requestMark: (() -> Long?)? = null,
    currentPairing: () -> PairingGeneration? = { null },
    onHelp: () -> Unit = {},
    // The scanner, for after a mismatch has already disconnected this phone. `null` where this view
    // has no scanner to open, and then no `scan again` is offered.
    onScanAgain: (() -> Unit)? = null,
    cleanupInProgress: Boolean = false,
    modifier: Modifier = Modifier,
    waitingContent: @Composable () -> Unit = {},
) {
    val activePairing = currentPairing()
    var presentation by remember(activePairing, coordinator) {
        mutableStateOf(coordinator?.currentPresentation() ?: JournalMarkPresentation.Generic)
    }
    var generation by remember(activePairing, coordinator) {
        mutableStateOf(coordinator?.currentPresentationGeneration())
    }
    var answeredThrough by remember(activePairing, coordinator) {
        mutableStateOf(coordinator?.answeredThrough() ?: 0L)
    }
    var waitState by remember(activePairing, coordinator) {
        val seededRequests = pairingPromptRequestsMark(
            coordinator = coordinator,
            presentation = coordinator?.currentPresentation() ?: JournalMarkPresentation.Generic,
            presentationGeneration = coordinator?.currentPresentationGeneration(),
            currentPairing = activePairing,
        )
        mutableStateOf<PairingPromptWait>(
            if (seededRequests) PairingPromptWait.OpenPending else PairingPromptWait.None
        )
    }

    val view = LocalView.current
    DisposableEffect(coordinator) {
        if (coordinator != null) {
            val remove = coordinator.addMarkListener { event ->
                val action = {
                    when (event) {
                        is JournalMarkEvent.Presented -> {
                            generation = event.generation
                            presentation = event.presentation
                        }
                        is JournalMarkEvent.Answered -> {
                            if (event.through > answeredThrough) {
                                answeredThrough = event.through
                            }
                        }
                    }
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    action()
                } else {
                    view.post(action)
                }
            }
            onDispose { remove() }
        } else {
            onDispose { }
        }
    }

    val effectiveWait = when (val current = waitState) {
        is PairingPromptWait.Ticket -> if (answeredThrough >= current.ticket) PairingPromptWait.None else current
        else -> current
    }
    val awaiting = effectiveWait != PairingPromptWait.None

    val shape = pairingPromptShape(
        coordinator = coordinator,
        presentation = presentation,
        presentationGeneration = generation,
        currentPairing = activePairing,
        awaiting = awaiting,
    )

    LaunchedEffect(activePairing, coordinator) {
        val currentPres = coordinator?.currentPresentation() ?: presentation
        val currentGen = coordinator?.currentPresentationGeneration()
        val requests = pairingPromptRequestsMark(
            coordinator = coordinator,
            presentation = currentPres,
            presentationGeneration = currentGen,
            currentPairing = activePairing,
        )
        val ticket = if (requests) requestMark?.invoke() else null
        waitState = pairingPromptWaitAfterRequest(requests, ticket)
    }

    var confirmation by remember { mutableStateOf(PairingConfirmation.Waiting) }
    var mismatchResult by remember { mutableStateOf<PairingMismatchResult?>(null) }
    var answerNotSaved by remember(activePairing) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val bodyColor = MaterialTheme.colorScheme.onBackground

    val onConfirmClick: () -> Unit = {
        val presented = generation
        if (presented != null && !cleanupInProgress) {
            answerNotSaved = false
            scope.launch {
                val saver = onYes
                val ok = withContext(Dispatchers.IO) {
                    saver?.invoke(presented) == true
                }
                if (ok) {
                    confirmation = PairingConfirmation.Confirmed
                    onConfirmed()
                } else if (saver != null) {
                    answerNotSaved = true
                }
            }
        }
    }

    val onDropClick: () -> Unit = onDropClick@{
        if (cleanupInProgress || confirmation == PairingConfirmation.Removing) return@onDropClick
        confirmation = PairingConfirmation.Removing
        answerNotSaved = false
        scope.launch {
            mismatchResult = withContext(Dispatchers.IO) { onMismatch() }
            confirmation = when (mismatchResult) {
                PairingMismatchResult.LocalFailure -> PairingConfirmation.Failed
                PairingMismatchResult.NotChanged -> {
                    onMismatchCleared()
                    PairingConfirmation.NotChanged
                }
                else -> {
                    onMismatchCleared()
                    PairingConfirmation.Mismatched
                }
            }
        }
    }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.fillMaxWidth(),
    ) {
        val card = shape.card.takeUnless { confirmation == PairingConfirmation.NotChanged }
        if (card != null) {
            JournalMarkCard(presentation = card)
            Spacer(Modifier.height(20.dp))
        }
        when (if (cleanupInProgress) PairingConfirmation.Removing else confirmation) {
            PairingConfirmation.Waiting -> {
                if (shape is PairingPromptShape.Match || shape is PairingPromptShape.Unverified) {
                    waitingContent()
                }
                when (shape) {
                    is PairingPromptShape.Connecting -> {
                        CircularProgressIndicator(
                            modifier = Modifier.testTag(PAIRING_CONNECTING_TAG),
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = phoneText("android.journalmark.connecting"),
                            style = MaterialTheme.typography.bodyLarge,
                            color = bodyColor,
                            textAlign = TextAlign.Center,
                        )
                    }
                    is PairingPromptShape.Unverified -> {
                        Text(
                            text = phoneText("android.journalmark.couldn.t.verify"),
                            style = MaterialTheme.typography.titleMedium,
                            color = bodyColor,
                            textAlign = TextAlign.Center,
                        )
                        if (shape.withBody) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                text = phoneText("android.journalmark.check.journal.s.mark.didn"),
                                style = MaterialTheme.typography.bodyMedium,
                                color = shellSecondaryInk,
                                textAlign = TextAlign.Center,
                            )
                        }
                        if (answerNotSaved) AnswerNotSavedLine(bodyColor)
                        Spacer(Modifier.height(20.dp))
                        Button(
                            onClick = onConfirmClick,
                            enabled = shape.primaryEnabled,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag(PAIRING_CONTINUE_ANYWAY_TAG)
                                .semantics {
                                    contentDescription = phoneText("android.journalmark.continue.pairing.without.verifying.journal")
                                },
                        ) { Text(phoneText("android.journalmark.continue.anyway")) }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onDropClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag(PAIRING_CANCEL_PAIRING_TAG)
                                .semantics {
                                    contentDescription = phoneText("android.journalmark.cancel.pairing.discard.attempt")
                                },
                        ) { Text(phoneText("android.journalmark.cancel.pairing")) }
                    }
                    is PairingPromptShape.Match -> {
                        Text(
                            text = phoneText("android.journalmark.does.match.journal"),
                            style = MaterialTheme.typography.titleMedium,
                            color = bodyColor,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = phoneText("android.journalmark.journal.shows.same.mark.its"),
                            style = MaterialTheme.typography.bodyMedium,
                            color = shellSecondaryInk,
                            textAlign = TextAlign.Center,
                        )
                        if (answerNotSaved) AnswerNotSavedLine(bodyColor)
                        Spacer(Modifier.height(20.dp))
                        Button(
                            onClick = onConfirmClick,
                            enabled = shape.primaryEnabled,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PAIRING_YES_TAG),
                        ) { Text(phoneText("android.journalmark.yes.my.journal")) }
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = onDropClick,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PAIRING_NO_MATCH_TAG),
                        ) { Text(phoneText("android.journalmark.that.doesn.t.match")) }
                    }
                }
            }
            PairingConfirmation.Removing -> Text(
                phoneText("android.journalmark.disconnecting.phone"),
                style = MaterialTheme.typography.bodyLarge,
                color = bodyColor,
                textAlign = TextAlign.Center,
            )
            PairingConfirmation.Confirmed -> Text(
                phoneText("android.journalmark.phone.connected.journal"),
                style = MaterialTheme.typography.bodyLarge,
                color = bodyColor,
                textAlign = TextAlign.Center,
            )
            // ⚠ The only states that offer `scan again` and `get help`. Under the question they were a
            // third and fourth button, and `scan again` there disconnected exactly as `that doesn't
            // match` does. Here the pairing is already gone, so `scan again` opens the scanner and
            // never disconnects a second time.
            PairingConfirmation.Mismatched -> {
                Text(
                    phoneText("android.journalmark.phone.no.longer.connected.that"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = bodyColor,
                    textAlign = TextAlign.Center,
                )
                if (onScanAgain != null) {
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onScanAgain,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(PAIRING_SCAN_AGAIN_TAG),
                    ) {
                        Text(phoneText("android.journalmark.scan.again"))
                    }
                }
                Spacer(Modifier.height(8.dp))
                GetHelpButton(onHelp)
            }
            // The pairing this one replaced is back, exactly as it was.
            PairingConfirmation.NotChanged -> {
                Text(
                    phoneText("android.journalmark.notchanged"),
                    style = MaterialTheme.typography.titleMedium,
                    color = bodyColor,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.testTag(PAIRING_NOT_CHANGED_TAG),
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    phoneText("android.journalmark.pairingstaysnothingwaiting"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = shellSecondaryInk,
                    textAlign = TextAlign.Center,
                )
                if (onScanAgain != null) {
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = onScanAgain,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag(PAIRING_SCAN_AGAIN_TAG),
                    ) {
                        Text(phoneText("android.journalmark.scan.again"))
                    }
                }
                Spacer(Modifier.height(8.dp))
                GetHelpButton(onHelp)
            }
            // The pairing is still in place, so scanning again cannot help; a retry that keeps
            // failing still leaves the owner a way to ask.
            PairingConfirmation.Failed -> {
                Text(
                    phoneText("android.journalmark.couldn.t.disconnect.phone.try"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = bodyColor,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(16.dp))
                Button(
                    onClick = { confirmation = PairingConfirmation.Waiting },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(PAIRING_TRY_AGAIN_TAG),
                ) { Text(phoneText("android.migration.try.again")) }
                Spacer(Modifier.height(8.dp))
                GetHelpButton(onHelp)
            }
        }
    }
}

@Composable
private fun AnswerNotSavedLine(color: Color) {
    Spacer(Modifier.height(12.dp))
    Text(
        text = phoneText("android.journalmark.couldntsaveanswer"),
        style = MaterialTheme.typography.bodyMedium,
        color = color,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .testTag(PAIRING_ANSWER_NOT_SAVED_TAG)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun GetHelpButton(onHelp: () -> Unit) {
    OutlinedButton(
        onClick = onHelp,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag(PAIRING_GET_HELP_TAG),
    ) {
        Text(phoneText("android.shelf.get.help"))
    }
}

enum class PairingMismatchResult { Disconnected, NotChanged, LocalFailure }

private enum class PairingConfirmation { Waiting, Confirmed, Removing, Mismatched, NotChanged, Failed }

fun createPhonePairingMarkView(
    context: Context,
    coordinator: JournalIdentityRefreshCoordinator?,
    onConfirmed: () -> Unit,
    onMismatch: suspend () -> PairingMismatchResult,
    onYes: (suspend (PairingGeneration) -> Boolean)? = null,
    requestMark: (() -> Long?)? = null,
    currentPairing: () -> PairingGeneration? = { null },
    onHelp: () -> Unit = {},
): View {
    return ComposeView(context).apply {
        setContent {
            PhoneTheme {
                PairingSuccessMark(
                    coordinator = coordinator,
                    onConfirmed = onConfirmed,
                    onMismatch = onMismatch,
                    onYes = onYes,
                    requestMark = requestMark,
                    currentPairing = currentPairing,
                    onHelp = onHelp,
                )
            }
        }
    }
}
