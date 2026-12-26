// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver

/** A fold running top to bottom through the window, in dp from the window's left edge. */
data class PhoneCrease(val start: Float, val end: Float, val halfOpen: Boolean)

/** One side at a time, or Home on the left with the journal resting on the right. */
sealed interface PhoneSides {
    data object One : PhoneSides

    /** Widths in dp. [gap] is the strip a half-open fold leaves between them. */
    data class Two(val home: Float, val gap: Float, val right: Float) : PhoneSides
}

internal const val TWO_SIDES_MIN_WIDTH_DP = 660f
internal const val TWO_SIDES_MIN_HEIGHT_DP = 480f
private const val JOURNAL_SHARE_DP = 436f
private const val HOME_MIN_DP = 320f
private const val HOME_MAX_DP = 404f
private const val JOURNAL_MIN_DP = 340f
private const val TILE_MIN_DP = 136f
private const val HALF_OPEN_GAP_DP = 28f

/** Half of the narrowest window with two sides, once a half-open fold has taken its gap. */
private const val RIGHT_MIN_DP = (TWO_SIDES_MIN_WIDTH_DP - HALF_OPEN_GAP_DP) / 2

/**
 * The one layout rule, from the window's real size: never its size class, whose steps are too
 * coarse, and never the device. ⚠ [fontScale] is the raw setting. Android stops growing very large
 * text, so a tile width read back through `sp` would stay near its default and never go to one side.
 */
fun planPhoneSides(
    widthDp: Float,
    heightDp: Float,
    fontScale: Float,
    leftInsetDp: Float = 0f,
    crease: PhoneCrease? = null,
): PhoneSides {
    if (widthDp < TWO_SIDES_MIN_WIDTH_DP || heightDp < TWO_SIDES_MIN_HEIGHT_DP) return PhoneSides.One
    val twoTiles = leftInsetDp + PHONE_CONTENT_MARGIN_DP * 2 + ShellMetrics.gutter.value + TILE_MIN_DP * fontScale * 2
    val meeting = crease?.let {
        val gap = maxOf(it.end - it.start, if (it.halfOpen) HALF_OPEN_GAP_DP else 0f)
        val home = (it.start + it.end - gap) / 2
        PhoneSides.Two(home, gap, widthDp - home - gap)
    }?.takeIf { it.home >= twoTiles && it.right >= RIGHT_MIN_DP }
    if (meeting != null) return meeting
    val usual = (widthDp - JOURNAL_SHARE_DP).coerceIn(HOME_MIN_DP, HOME_MAX_DP)
    // Larger text grows Home for its tiles, but not across a crease.
    val most = if (crease == null) minOf(HOME_MAX_DP, widthDp - JOURNAL_MIN_DP) else usual
    if (twoTiles > most) return PhoneSides.One
    val home = maxOf(usual, twoTiles)
    return PhoneSides.Two(home, 0f, widthDp - home)
}

/** What is open: a status or settings page, and the pages opened over it. */
data class PhoneOpenPages(
    val panes: PaneStates = PaneStates.Empty,
    val stack: PhoneRouteStack = PhoneRouteStack.Empty,
) {
    val isEmpty: Boolean get() = panes == PaneStates.Empty && stack.depth == 0
}

/**
 * What the screen remembers about its two sides. It outlives a fold, a resize and a restart.
 *
 * [two] is the shape last drawn, or null before the first. [parked] is what was open on the right
 * when the window went to one side without room for it, and [shownInstead] what one side showed.
 */
data class PhoneSidesMemory(
    val two: Boolean? = null,
    val touchedRight: Boolean = false,
    val homeHidden: Boolean = false,
    val parked: PhoneOpenPages? = null,
    val shownInstead: PhoneOpenPages = PhoneOpenPages(),
)

/** The window crossed between one side and two. [journalStays]: an open journal is what shows. */
internal data class PhoneSidesCrossing(
    val memory: PhoneSidesMemory,
    val pages: PhoneOpenPages,
    val journalStays: Boolean,
)

/**
 * Going to one side keeps the side touched last, Home when nothing was. Going to two puts back what
 * was open there, unless the owner has since opened something else. Without a journal the right side
 * rests on status, so that is what stays.
 */
internal fun crossPhoneSides(
    memory: PhoneSidesMemory,
    pages: PhoneOpenPages,
    toTwo: Boolean,
    journalOpen: Boolean,
    journalRests: Boolean = true,
): PhoneSidesCrossing = when {
    memory.two == null -> PhoneSidesCrossing(memory.copy(two = toTwo), pages, journalStays = true)
    toTwo -> {
        // A journal open over one side is what the owner is looking at, so nothing covers it.
        val back = when {
            journalOpen -> PhoneOpenPages()
            pages == memory.shownInstead -> memory.parked ?: pages
            else -> pages
        }
        PhoneSidesCrossing(
            memory.copy(two = true, touchedRight = journalOpen || !pages.isEmpty, parked = null, shownInstead = PhoneOpenPages()),
            back,
            journalStays = true,
        )
    }
    !memory.touchedRight && !memory.homeHidden ->
        PhoneSidesCrossing(memory.copy(two = false, parked = pages, shownInstead = PhoneOpenPages()), PhoneOpenPages(), journalStays = false)
    pages.isEmpty && journalRests ->
        PhoneSidesCrossing(memory.copy(two = false, parked = null), pages, journalStays = true)
    pages.isEmpty -> {
        val status = PhoneOpenPages(panes = PaneStates.Empty.open(PhonePane.STATUS))
        PhoneSidesCrossing(memory.copy(two = false, parked = pages, shownInstead = status), status, journalStays = false)
    }
    else -> {
        // One side shows a page alone, or the popup or drawer alone, never a page under a drawer.
        val shown = if (pages.stack.depth > 0) pages.copy(panes = PaneStates.Empty) else pages
        PhoneSidesCrossing(memory.copy(two = false, parked = pages, shownInstead = shown), shown, journalStays = false)
    }
}

/** On one side, what was parked is dropped once the owner opens or closes something. */
internal fun PhoneSidesMemory.forgetParkedUnless(showing: PhoneOpenPages): PhoneSidesMemory =
    if (two == false && parked != null && showing != shownInstead) copy(parked = null) else this

private fun encodeOpenPages(pages: PhoneOpenPages): List<List<String>> =
    listOf(encodePaneStates(pages.panes), encodePhoneRouteStack(pages.stack))

private fun decodeOpenPages(saved: List<List<String>>): PhoneOpenPages =
    PhoneOpenPages(decodePaneStates(saved[0]), decodePhoneRouteStack(saved[1]))

internal val PhoneSidesMemorySaver: Saver<PhoneSidesMemory, Any> = listSaver(
    save = {
        listOf(
            it.two?.toString().orEmpty(),
            it.touchedRight,
            it.homeHidden,
            it.parked?.let(::encodeOpenPages).orEmpty(),
            encodeOpenPages(it.shownInstead),
        )
    },
    restore = {
        @Suppress("UNCHECKED_CAST")
        PhoneSidesMemory(
            two = (it[0] as String).toBooleanStrictOrNull(),
            touchedRight = it[1] as Boolean,
            homeHidden = it[2] as Boolean,
            parked = (it[3] as List<List<String>>).takeIf(List<*>::isNotEmpty)?.let(::decodeOpenPages),
            shownInstead = decodeOpenPages(it[4] as List<List<String>>),
        )
    },
)
