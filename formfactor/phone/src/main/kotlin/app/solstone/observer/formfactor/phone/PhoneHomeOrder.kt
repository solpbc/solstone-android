// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

/**
 * The keys `home` ranks its movable cards by.
 *
 * A source card is `source:<id>` and a pinned tile is `tile:<tile_id>`, so the two never collide.
 * `import` and `add more` have no key: they stay last and are never drop targets.
 */
object HomeCardKey {
    private const val SOURCE = "source:"
    private const val TILE = "tile:"

    fun source(sourceId: String): String = SOURCE + sourceId
    fun tile(tileId: String): String = TILE + tileId
    fun isTile(key: String): Boolean = key.startsWith(TILE)
    fun sourceId(key: String): String? = key.takeIf { it.startsWith(SOURCE) }?.removePrefix(SOURCE)
    fun tileId(key: String): String? = key.takeIf { it.startsWith(TILE) }?.removePrefix(TILE)
}

/**
 * Applies this device's saved ranking to whatever is on the grid right now.
 *
 * [defaultOrder] is today's source order followed by pins in the journal's order. The saved list is
 * a ranking of keys, not a list of positions:
 * 1. Keys in [saved] keep their saved order.
 * 2. A source not in [saved] keeps its default place after its nearest default-order neighbour.
 * 3. A pin not in [saved] goes after every other card.
 * 4. A saved key that is not on the grid is skipped (and drops out at the next save).
 */
fun arrangeHomeCards(defaultOrder: List<String>, saved: List<String>): List<String> {
    val present = defaultOrder.toHashSet()
    val result = saved.filter { it in present }.distinct().toMutableList()
    val placed = result.toHashSet()
    defaultOrder.forEachIndexed { index, key ->
        if (HomeCardKey.isTile(key) || key in placed) return@forEachIndexed
        var anchor = -1
        for (j in index - 1 downTo 0) {
            val at = result.indexOf(defaultOrder[j])
            if (at >= 0) {
                anchor = at
                break
            }
        }
        result.add(anchor + 1, key)
        placed += key
    }
    for (key in defaultOrder) {
        if (HomeCardKey.isTile(key) && placed.add(key)) result += key
    }
    return result
}

/** Moves [key] by [delta] places, clamped to the movable cards. Unknown keys change nothing. */
fun moveHomeCard(order: List<String>, key: String, delta: Int): List<String> {
    val from = order.indexOf(key)
    if (from < 0) return order
    return moveHomeCardTo(order, key, (from + delta).coerceIn(0, order.lastIndex))
}

fun moveHomeCardTo(order: List<String>, key: String, to: Int): List<String> {
    val from = order.indexOf(key)
    if (from < 0 || from == to || to !in order.indices) return order
    return order.toMutableList().apply { add(to, removeAt(from)) }
}
