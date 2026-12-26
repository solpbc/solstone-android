// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * One row of Home's tiles beside the journal. A lazy grid measures each tile alone, so a tile can't
 * fill its row by itself: each says how tall its own content is, and all take the tallest.
 */
@Stable
internal class PhoneTileRow {
    private val heights = mutableStateMapOf<String, Int>()

    val tallest: Int get() = heights.values.maxOrNull() ?: 0

    fun say(tile: String, height: Int) {
        if (heights[tile] != height) heights[tile] = height
    }

    fun leave(tile: String) {
        heights.remove(tile)
    }
}

/** A tile's place in its row, or null on one side, where each tile keeps its own height. */
internal class PhoneTilePlace(val row: PhoneTileRow, val tile: String)

internal val LocalTilePlace = compositionLocalOf<PhoneTilePlace?> { null }

/** Puts [tile] in [row] while it's shown there. With no [row] the tile stands alone, as on a phone. */
@Composable
internal fun InTileRow(row: PhoneTileRow?, tile: String, content: @Composable () -> Unit) {
    if (row != null) DisposableEffect(row, tile) { onDispose { row.leave(tile) } }
    CompositionLocalProvider(LocalTilePlace provides row?.let { PhoneTilePlace(it, tile) }, content = content)
}

/** On a tile's content: as tall as the tallest content in the row. */
internal fun Modifier.asTallAsItsRow(place: PhoneTilePlace?): Modifier =
    if (place == null) {
        this
    } else {
        layout { measurable, constraints ->
            val content = measurable.measure(constraints.copy(minHeight = 0))
            place.row.say(place.tile, content.height)
            val height = maxOf(content.height, place.row.tallest, constraints.minHeight)
            layout(content.width, height) { content.place(0, 0) }
        }
    }

/** The height of the line a tile's glyph is on. In a row it's a switch's, so names share one line. */
@Composable
internal fun tileGlyphLine(alone: Dp): Dp = if (LocalTilePlace.current != null) 48.dp else alone

/** Beside the journal a tile says the whole of its line. On one side it stops at [alone] lines. */
@Composable
internal fun tileLines(alone: Int): Int = if (LocalTilePlace.current != null) Int.MAX_VALUE else alone

/** A glyph with no switch beside it. */
@Composable
internal fun TileGlyph(content: @Composable () -> Unit) {
    if (LocalTilePlace.current == null) {
        content()
    } else {
        Box(Modifier.heightIn(min = tileGlyphLine(0.dp)), contentAlignment = Alignment.CenterStart) { content() }
    }
}
