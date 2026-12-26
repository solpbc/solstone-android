// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.IntrinsicMeasurable
import androidx.compose.ui.layout.IntrinsicMeasureScope
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutModifier
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.wholeWords
import app.solstone.core.i18n.wordSafeBreaks
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Under the largest text and display size, a word wider than its slot is broken letter by
 * letter (`scre/ens/hots`, `last check/ed`), which the shell's source-name rule forbids. Two
 * answers, in order: give a label and its value or control their own lines when they cannot sit
 * side by side ([rowFit]); and only when one word cannot fit even a whole line, set that text
 * smaller so the word stays whole ([WholeWordText]).
 */

internal enum class RowFit { SIDE_BY_SIDE, STACKED }

/** Side by side only while each side's longest word fits beside the other's. */
internal fun rowFit(startMinPx: Int, endMinPx: Int, gapPx: Int, availablePx: Int): RowFit =
    if (startMinPx + gapPx + endMinPx > availablePx) RowFit.STACKED else RowFit.SIDE_BY_SIDE

/**
 * The width a value gets beside its label. A value that fits on one line keeps it. One that has to
 * wrap anyway leaves the label its own line, or half the row when both are long: the label used to
 * be squeezed to its longest word (`so / far`) for a value that took two lines all the same.
 */
internal fun valueWidth(startMinPx: Int, startMaxPx: Int, endMinPx: Int, endMaxPx: Int, sharedPx: Int): Int {
    val room = sharedPx - startMinPx
    // A value that fits still shares the row when it would leave its label three lines or more.
    if (endMaxPx <= room && startMaxPx <= 2 * (sharedPx - endMaxPx)) return endMaxPx
    return maxOf(endMinPx, minOf(room, maxOf(sharedPx - startMaxPx, sharedPx / 2)))
}

/**
 * True when a laid-out text broke a word across lines, or, with no wrapping, ran past its width.
 * [lineEnds] are each line's end offsets as the layout reports them.
 */
internal fun breaksInsideAWord(text: String, lineEnds: List<Int>, overflowedWidth: Boolean, locale: Locale): Boolean {
    if (overflowedWidth) return true
    val unspaced = lineEnds.dropLast(1).filter { end ->
        end in 1 until text.length && !text[end - 1].isWhitespace() && !text[end].isWhitespace()
    }
    return unspaced.isNotEmpty() && !wordSafeBreaks(text, locale).containsAll(unspaced)
}

/**
 * Home's width while the journal rests beside it, and null on one side. Its tiles are narrower than
 * a phone's, so [WholeWordText] takes the steps of [TileTextStep] there; a phone keeps its tile.
 */
internal val LocalHomeBesideJournal = compositionLocalOf<Dp?> { null }

/** The smallest a tile's name is set beside the journal before a word is hyphenated instead. */
internal const val SMALLEST_TILE_WORD_SP = 15f

/**
 * How a tile's text is set beside the journal. It wraps between words at its own size first; a word
 * still too wide is set smaller, down to [SMALLEST_TILE_WORD_SP], or one sp smaller where the text
 * already starts near that; one still too wide then breaks where its language hyphenates.
 */
internal data class TileTextStep(val factor: Float = 1f, val hyphenate: Boolean = false)

/** The step after [step] for text of [fontSizeSp] that still breaks a word, or [step] at the last. */
internal fun nextTileTextStep(step: TileTextStep, fontSizeSp: Float): TileTextStep {
    val smallest = minOf(SMALLEST_TILE_WORD_SP, fontSizeSp - 1f) / fontSizeSp
    return when {
        step.factor > smallest -> step.copy(factor = (step.factor * 0.95f).coerceAtLeast(smallest))
        else -> step.copy(hyphenate = true)
    }
}

@Composable
private fun SteppedTileText(
    text: String,
    homeWidth: Dp,
    style: TextStyle,
    modifier: Modifier,
    color: Color,
    maxLines: Int,
    overflow: TextOverflow,
) {
    val fontScale = LocalDensity.current.fontScale
    val locale = phoneLocale()
    var step by remember(text, style, homeWidth, fontScale, locale) { mutableStateOf(TileTextStep()) }
    // Balanced lines, so a second line never holds one leftover character or syllable,
    // while preserving the language's word-breaking mode (phrase breaking in Korean).
    val balanced = style.copy(lineBreak = LineBreak.Heading.copy(wordBreak = style.lineBreak.wordBreak))
    val smaller = if (step.factor < 1f) {
        balanced.copy(
            fontSize = style.fontSize * step.factor,
            lineHeight = if (style.lineHeight.isSpecified) style.lineHeight * step.factor else style.lineHeight,
        )
    } else {
        balanced
    }
    Text(
        text = text,
        modifier = modifier,
        style = if (step.hyphenate) {
            smaller.copy(hyphens = Hyphens.Auto, localeList = LocaleList(locale.toLanguageTag()))
        } else {
            smaller
        },
        color = color,
        maxLines = maxLines,
        overflow = overflow,
        onTextLayout = { layout ->
            val ends = (0 until layout.lineCount).map { layout.getLineEnd(it) }
            if (!step.hyphenate && breaksInsideAWord(text, ends, layout.didOverflowWidth, locale)) {
                step = nextTileTextStep(step, style.fontSize.value)
            }
        },
    )
}

/**
 * Text that never breaks inside a word. ⚠ Judged from the real layout, not a measurement made
 * beside it: Android scales large text non-linearly, and a computed size still came out too wide
 * (`screen/shots`). When the layout breaks a word, the size steps down and the text lays out again.
 */
@Composable
internal fun WholeWordText(
    text: String,
    modifier: Modifier = Modifier,
    style: TextStyle = LocalTextStyle.current,
    color: Color = Color.Unspecified,
    softWrap: Boolean = true,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    preferSingleLineMinFactor: Float? = null,
) {
    val resolved = LocalTextStyle.current.merge(style)
    val homeWidth = LocalHomeBesideJournal.current
    if (homeWidth != null && resolved.fontSize.isSp) {
        SteppedTileText(text, homeWidth, resolved, modifier, color, maxLines, overflow)
        return
    }
    val fontScale = LocalDensity.current.fontScale
    val configuration = LocalConfiguration.current
    val screenWidthDp = configuration.screenWidthDp
    val locale = phoneLocale()
    // At the largest sizes 0.5 is about the everyday size, which already steps down for a long word
    // in a tile, so there is room to go a little further before a word breaks.
    val smallest = if (fontScale > 1.5f) 0.4f else 0.5f
    var factor by remember(text, resolved, preferSingleLineMinFactor, screenWidthDp, locale) { mutableFloatStateOf(1f) }
    val fitted = if (factor < 1f && resolved.fontSize.isSpecified) {
        resolved.copy(
            fontSize = resolved.fontSize * factor,
            lineHeight = if (resolved.lineHeight.isSpecified) resolved.lineHeight * factor else resolved.lineHeight,
        )
    } else {
        resolved
    }
    Text(
        text = text,
        modifier = modifier,
        style = fitted,
        color = color,
        softWrap = softWrap,
        maxLines = maxLines,
        overflow = overflow,
        onTextLayout = { layout ->
            val ends = (0 until layout.lineCount).map { layout.getLineEnd(it) }
            if (factor > smallest && resolved.fontSize.isSpecified && breaksInsideAWord(text, ends, layout.didOverflowWidth, locale)) {
                factor = (factor * 0.9f).coerceAtLeast(smallest)
            } else if (
                preferSingleLineMinFactor != null &&
                fontScale <= 1.25f &&
                layout.lineCount > 1 &&
                factor > preferSingleLineMinFactor &&
                resolved.fontSize.isSpecified
            ) {
                factor = (factor * 0.9f).coerceAtLeast(preferSingleLineMinFactor)
            }
        },
    )
}

/**
 * How many lines a tile's description may take before it is cut. A phrase that fits three lines at
 * the everyday size needs more under large text, and a grid row grows with its tallest tile.
 */
@Composable
internal fun tileDescriptionLines(): Int = if (LocalDensity.current.fontScale >= 1.3f) 5 else 3

/**
 * A tile's state: its mark, then its words. Beside the journal the words often take two lines, and
 * the mark stays with the first.
 */
@Composable
internal fun TileStateRow(gap: Dp, marker: @Composable () -> Unit, words: @Composable (Modifier) -> Unit) {
    val besideJournal = LocalHomeBesideJournal.current != null
    // From a line's baseline up to the middle of its letters.
    val toMiddle = with(LocalDensity.current) { (MaterialTheme.typography.bodyMedium.fontSize.toPx() * 0.36f).roundToInt() }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(if (besideJournal) Modifier.alignBy { it.measuredHeight / 2 + toMiddle } else Modifier) { marker() }
        Spacer(Modifier.width(gap))
        words(if (besideJournal) Modifier.alignByBaseline() else Modifier)
    }
}

/**
 * Reports at least the widest whole Korean word as [minIntrinsicWidth] so [LabelValueRow] stacks
 * a label and value instead of squeezing a Korean word onto multiple lines. Android's default text
 * intrinsic measurement breaks between Hangul syllables even when phrase breaking is active.
 */
@Composable
internal fun Modifier.wholeWordMinWidth(text: String, style: TextStyle): Modifier {
    val locale = phoneLocale()
    if (locale.language != "ko" || text.isEmpty()) return this
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val minWordPx = remember(text, style, measurer, density, locale) {
        wholeWords(text, locale).maxOfOrNull { word ->
            measurer.measure(word, style, maxLines = 1, softWrap = false).size.width
        } ?: 0
    }
    if (minWordPx <= 0) return this
    return this.then(
        remember(minWordPx) {
            object : LayoutModifier {
                override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
                    val placeable = measurable.measure(constraints)
                    return layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                }

                override fun IntrinsicMeasureScope.minIntrinsicWidth(measurable: IntrinsicMeasurable, height: Int): Int =
                    maxOf(measurable.minIntrinsicWidth(height), minWordPx)
            }
        },
    )
}

/**
 * A label and its value or control: side by side while both fit, otherwise the label takes its own
 * line and the end part goes on the next, at the start ([stackedEndAtEnd] false, a value) or at the
 * end (true, a control such as a switch, as the shell places a tile's switch).
 */
@Composable
internal fun LabelValueRow(
    modifier: Modifier = Modifier,
    gap: Dp = 12.dp,
    stackedEndAtEnd: Boolean = false,
    start: @Composable () -> Unit,
    end: @Composable () -> Unit,
) {
    Layout(contents = listOf(start, end), modifier = modifier) { (startParts, endParts), constraints ->
        val s = startParts.firstOrNull()
        val e = endParts.firstOrNull()
        val available = if (constraints.hasBoundedWidth) constraints.maxWidth else Constraints.Infinity
        val gapPx = gap.roundToPx()
        val sMin = s?.minIntrinsicWidth(Constraints.Infinity) ?: 0
        val eMin = e?.minIntrinsicWidth(Constraints.Infinity) ?: 0
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        if (available != Constraints.Infinity && rowFit(sMin, eMin, gapPx, available) == RowFit.STACKED) {
            val sp = s?.measure(loose.copy(maxWidth = available))
            val ep = e?.measure(loose.copy(maxWidth = available))
            val height = (sp?.height ?: 0) + (ep?.height ?: 0)
            layout(available, maxOf(height, constraints.minHeight)) {
                sp?.placeRelative(0, 0)
                ep?.placeRelative(if (stackedEndAtEnd) available - ep.width else 0, sp?.height ?: 0)
            }
        } else {
            val eMax = e?.maxIntrinsicWidth(Constraints.Infinity) ?: 0
            val width = if (available == Constraints.Infinity) (s?.maxIntrinsicWidth(Constraints.Infinity) ?: 0) + gapPx + eMax else available
            val sMax = s?.maxIntrinsicWidth(Constraints.Infinity) ?: 0
            val endWidth = valueWidth(sMin, sMax, eMin, eMax, width - gapPx)
            val ep = e?.measure(loose.copy(maxWidth = endWidth))
            val sp = s?.measure(loose.copy(maxWidth = maxOf(0, width - gapPx - (ep?.width ?: 0))))
            val height = maxOf(sp?.height ?: 0, ep?.height ?: 0, constraints.minHeight)
            layout(width, height) {
                sp?.placeRelative(0, (height - sp.height) / 2)
                ep?.placeRelative(width - ep.width, (height - ep.height) / 2)
            }
        }
    }
}
