// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.TextPaint
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import app.solstone.core.i18n.phoneLocale
import java.time.ZoneId
import java.util.Locale
import kotlin.math.ceil

/**
 * Words set in a width, in pixels. [height] is what the pill needs around them, with every letter inside:
 * some scripts reach well past a line's own height, so they get a taller [lineHeight] and room [above] and
 * [below]. Not [whole] when a word broke.
 */
internal data class StatusWords(
    val words: String,
    val lines: Int,
    val height: Int,
    val whole: Boolean = true,
    val lineHeight: TextUnit = TextUnit.Unspecified,
    val above: Int = 0,
    val below: Int = 0,
    val fontSize: TextUnit = TextUnit.Unspecified,
)

/**
 * Where Home's status goes beside the journal. Its bar is narrow there and also holds the menu and the
 * button that hides Home, which a long status never costs their place. Under the greeting it always
 * [keeps] the same height, so the tiles stay where they are. Two lines keep room around them there, as one
 * line has.
 */
internal data class StatusPlacement(val set: StatusWords, val underGreeting: Boolean, val keeps: Int = 0)

/**
 * In the bar on one line, else under the greeting, on two lines if it needs them. A status in two parts
 * breaks between them, never inside one.
 *
 * The [everyday] ones keep one place: when one of them has no room in the bar, every status goes under the
 * greeting, so nothing moves as a sync starts or ends. What waits behind a sync counts with them. A longer,
 * rarer one can still go there by itself.
 */
internal fun placeStatus(
    status: String,
    everyday: List<String>,
    barRoom: Int,
    barHeight: Int,
    greetingRoom: Int,
    aroundTwoLines: Int,
    set: (words: String, room: Int) -> StatusWords,
): StatusPlacement {
    fun onOneLine(words: String, room: Int) = set(words, room).takeIf { it.whole && it.lines == 1 }
    fun inBar(words: String) = onOneLine(words, barRoom)?.takeIf { it.height <= barHeight }
    fun under(words: String) = onOneLine(words, greetingRoom)
        ?: set(words.replace(" $PART_BREAK ", " $PART_BREAK\n"), greetingRoom).takeIf { it.whole && it.lines == 2 }
        ?: set(words, greetingRoom)
    fun kept(words: String) = under(words).let { if (it.lines > 1) it.height + aroundTwoLines * 2 else it.height }
    return inBar(status)?.takeIf { everyday.all { inBar(it) != null } }?.let { StatusPlacement(it, underGreeting = false) }
        ?: StatusPlacement(under(status), underGreeting = true, keeps = (everyday + status).maxOf(::kept))
}

private const val PART_BREAK = "\u00B7"

/** What the status says as a day goes by, with a count as long as it usually gets. */
private fun everydayStatuses(nowEpochMs: Long, zone: ZoneId): List<String> {
    val connected = PhoneStatusModel(
        paired = true,
        online = true,
        pendingCount = 0,
        hasContentPending = false,
        awaitingMarkConfirmation = false,
        recoveryCompleted = true,
        audioAwaitingCustody = false,
    )
    val offline = connected.copy(online = false)
    return listOf(
        connected,
        connected.copy(syncingLingers = true),
        connected.copy(pendingCount = 888, activelyTransferring = true),
        connected.copy(pendingCount = 888),
        connected.copy(audioAwaitingCustody = true),
        offline.copy(connecting = true),
        offline.copy(pendingCount = 888),
        offline.copy(pendingCountKnown = false),
    ).map { statusPillText(it, nowEpochMs, zone) }
}

/** What [model] has to say that a sync hides, or a lost connection, and that shows again when it ends. */
internal fun statusesBehindASync(model: PhoneStatusModel, nowEpochMs: Long, zone: ZoneId): List<String> {
    val settled = model.copy(
        connectivityKnown = true,
        online = true,
        connecting = false,
        pendingCount = 0,
        pendingCountKnown = true,
        hasContentPending = false,
        activelyTransferring = false,
        syncingLingers = false,
        audioAwaitingCustody = false,
        recoveryCompleted = true,
    )
    return listOf(statusPillText(settled, nowEpochMs, zone))
}

/** Null on one side, where the status always stays in the bar. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberStatusPlacement(model: PhoneStatusModel?, homeWidth: Dp?): StatusPlacement? {
    if (model == null || homeWidth == null) return null
    val now = LocalPhoneStatusNow.current.nowEpochMs()
    val zone = ZoneId.systemDefault()
    val status = statusPillText(model, now, zone)
    val style = statusPillTextStyle()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val typeface = LocalFontFamilyResolver.current
        .resolve(style.fontFamily, style.fontWeight ?: FontWeight.Normal).value as? Typeface
    val cutout = WindowInsets.safeDrawing.getLeft(density, LayoutDirection.Ltr)
    val locale = phoneLocale()
    val everyday = remember(locale) { everydayStatuses(now, zone) } + statusesBehindASync(model, now, zone)
    return remember(status, everyday, style, measurer, density, typeface, homeWidth, cutout, locale) {
        with(density) {
            val ink = statusInk(style, typeface, locale)
            // Rounding never makes the words a hair wider than the room they were set for.
            fun room(taken: Dp) = (homeWidth - taken - STATUS_PILL_AROUND_WORDS).roundToPx() - cutout - 2
            placeStatus(
                status = status,
                everyday = everyday,
                barRoom = room(BAR_ENDS * 2 + BAR_BUTTON * 2),
                barHeight = (TopAppBarDefaults.TopAppBarExpandedHeight - BAR_CLEAR * 2).roundToPx(),
                greetingRoom = room(PHONE_CONTENT_MARGIN_DP.dp * 2),
                aroundTwoLines = AROUND_TWO_LINES.roundToPx(),
            ) { words, room -> setStatus(words, room, style, measurer, ink, locale) }
        }
    }
}

/**
 * On one side, a status that a bar with this much [room] for the pill would cut off, or that takes more than
 * the [linesKept]. Null when it is whole there, which is nearly always: this is for large text and long
 * languages.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun rememberStatusToFit(model: PhoneStatusModel?, room: Dp, linesKept: Int): StatusWords? {
    if (model == null || room == Dp.Unspecified) return null
    val status = statusPillText(model, LocalPhoneStatusNow.current.nowEpochMs(), ZoneId.systemDefault())
    val style = statusPillTextStyle()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val typeface = LocalFontFamilyResolver.current
        .resolve(style.fontFamily, style.fontWeight ?: FontWeight.Normal).value as? Typeface
    val locale = phoneLocale()
    return remember(status, style, measurer, density, typeface, room, linesKept, locale) {
        with(density) {
            val words = (room - STATUS_PILL_AROUND_WORDS).roundToPx() - 2
            val bar = TopAppBarDefaults.TopAppBarExpandedHeight
            statusToFit(fontScale, linesKept, bar.roundToPx(), (bar - BAR_CLEAR * 2).roundToPx()) { size ->
                val smaller = style.copy(fontSize = style.fontSize * size, lineHeight = style.lineHeight * size)
                setStatus(status, words, smaller, measurer, statusInk(smaller, typeface, locale), locale)
                    .copy(fontSize = smaller.fontSize)
            }
        }
    }
}

/**
 * The size at which the whole status fits. Null when the [bar] holds it as it is, on no more than [linesKept],
 * so it is drawn as it always was. One the bar holds on more lines gets one step smaller if that is enough to
 * bring it down to [linesKept], and otherwise keeps its size. One the bar would cut off gets the largest size
 * at which it is no higher than [clear], but never less than [SMALLEST] of everyday size, even if that is
 * still too high.
 */
internal fun statusToFit(
    fontScale: Float,
    linesKept: Int,
    bar: Int,
    clear: Int,
    set: (size: Float) -> StatusWords,
): StatusWords? {
    val asItIs = set(1f)
    if (asItIs.whole && asItIs.height <= bar) {
        if (asItIs.lines <= linesKept) return null
        return set(SMALLER).takeIf { it.whole && it.lines <= linesKept } ?: asItIs
    }
    val smallest = SMALLEST / fontScale.coerceAtLeast(1f)
    var size = 1f
    while (true) {
        size = (size * SMALLER).coerceAtLeast(smallest)
        val words = set(size)
        if (words.whole && words.height <= clear || size == smallest) return words
    }
}

/** The room Home's bar has for the status on one side, after the menu. */
internal fun homeStatusRoom(screenWidth: Dp): Dp = screenWidth - BAR_ENDS * 2 - BAR_BUTTON

private fun Density.statusInk(style: TextStyle, typeface: Typeface?, locale: Locale) =
    TextPaint(Paint.ANTI_ALIAS_FLAG).also {
        it.textSize = style.fontSize.toPx()
        it.typeface = typeface
        it.textLocale = locale
    }

private fun Density.setStatus(
    words: String,
    room: Int,
    style: TextStyle,
    measurer: TextMeasurer,
    ink: Paint,
    locale: Locale,
): StatusWords {
    val width = Constraints(maxWidth = room.coerceAtLeast(0))
    // Balanced, so a second line never holds one leftover word, while keeping the
    // language's word-breaking mode (phrase breaking in Korean).
    val broken = measurer.measure(
        words,
        style.copy(lineBreak = LineBreak.Heading.copy(wordBreak = style.lineBreak.wordBreak)),
        constraints = width,
    )
    val ends = (0 until broken.lineCount).map { broken.getLineEnd(it) }
    val lines = ends.indices.map { words.substring(broken.getLineStart(it), ends[it]).trim() }
    val letters = lines.map { line -> Rect().also { ink.getTextBounds(line, 0, line.length, it) } }
    val tallest = letters.maxOf { it.bottom } - letters.minOf { it.top }
    val lineHeight = if (tallest > style.lineHeight.toPx()) tallest.toSp() else style.lineHeight
    val set = lines.joinToString("\n")
    val layout = measurer.measure(set, style.copy(lineHeight = lineHeight))
    val above = letters.indices.maxOf { -(layout.getLineBaseline(it) + letters[it].top) }
    val below = letters.indices.maxOf { layout.getLineBaseline(it) + letters[it].bottom - layout.size.height }
    val roomAbove = ceil(above).toInt().coerceAtLeast(0)
    val roomBelow = ceil(below).toInt().coerceAtLeast(0)
    val whole = !breaksInsideAWord(words, ends, broken.didOverflowWidth, locale)
    return StatusWords(
        words = if (whole) set else words,
        lines = lines.size,
        height = layout.size.height + roomAbove + roomBelow + STATUS_PILL_VERTICAL_PADDING.roundToPx() * 2,
        whole = whole,
        lineHeight = lineHeight,
        above = roomAbove,
        below = roomBelow,
    )
}

/** The room a status keeps under the greeting: always enough to tap, and the same for each everyday one. */
@Composable
internal fun StatusUnderGreeting(keeps: Int, modifier: Modifier = Modifier, pill: @Composable () -> Unit) {
    val height = with(LocalDensity.current) { keeps.toDp() }
    Box(modifier.heightIn(min = maxOf(BAR_BUTTON, height)), contentAlignment = Alignment.CenterStart) { pill() }
}

/** What Material leaves at each end of the bar, and a button's width in it. */
private val BAR_ENDS = 4.dp
private val BAR_BUTTON = 48.dp

/** One step down in size, as for the other words that have to fit. */
private const val SMALLER = 0.9f

/** The smallest a status gets to fit, next to its size at everyday text. */
private const val SMALLEST = 0.8f

/** What a status leaves free above and below it in the bar, which has the clock right over it. */
private val BAR_CLEAR = 4.dp

/** What two lines leave free above and below them under the greeting: what one line has in the room for a tap. */
private val AROUND_TWO_LINES = 7.dp
