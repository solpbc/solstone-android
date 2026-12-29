// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.lazy.grid.LazyGridItemInfo
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import app.solstone.core.i18n.phoneText

/**
 * Arranging `home`: a long press with no movement opens the card's menu; a long press then a
 * drag lifts the card and moves it, with the slot it will land in drawn dashed.
 *
 * The grid has no drag of its own, so one detector on the grid does it. It reads the pointer in
 * the initial pass, so once a long press is claimed the card's own tap and the grid's scroll see
 * the gesture as consumed: a long press never also opens the card.
 */
@Stable
internal class DeckArrangeState {
    /** The order while a drag is in progress; null otherwise. */
    var liveOrder by mutableStateOf<List<String>?>(null)
    var draggingKey by mutableStateOf<String?>(null)
    var menuKey by mutableStateOf<String?>(null)
    private var startOffset = IntOffset.Zero
    private var dragged by mutableStateOf(Offset.Zero)

    fun start(key: String, order: List<String>, item: LazyGridItemInfo) {
        menuKey = null
        draggingKey = key
        liveOrder = order
        startOffset = item.offset
        dragged = Offset.Zero
    }

    /** Moves the dragged card under the pointer, reordering when its centre crosses another card. */
    fun drag(delta: Offset, grid: LazyGridState) {
        val key = draggingKey ?: return
        val order = liveOrder ?: return
        dragged += delta
        val current = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return
        val centre = Offset(
            startOffset.x + dragged.x + current.size.width / 2f,
            startOffset.y + dragged.y + current.size.height / 2f,
        )
        val target = grid.layoutInfo.visibleItemsInfo.firstOrNull { item ->
            item.key != key && item.key in order &&
                centre.x >= item.offset.x && centre.x <= item.offset.x + item.size.width &&
                centre.y >= item.offset.y && centre.y <= item.offset.y + item.size.height
        } ?: return
        liveOrder = moveHomeCardTo(order, key, order.indexOf(target.key as String))
    }

    /** The dragged card's translation from the slot it currently occupies. */
    fun translation(grid: LazyGridState, key: String): Offset {
        val current = grid.layoutInfo.visibleItemsInfo.firstOrNull { it.key == key } ?: return dragged
        return Offset(
            startOffset.x + dragged.x - current.offset.x,
            startOffset.y + dragged.y - current.offset.y,
        )
    }

    /** Ends a drag and returns the dragged key and the order it landed on. */
    fun finish(): Pair<String, List<String>>? {
        val landed = draggingKey?.let { key -> liveOrder?.let { key to it } }
        liveOrder = null
        draggingKey = null
        dragged = Offset.Zero
        return landed
    }
}

internal fun Modifier.deckArrangeGestures(
    enabled: Boolean,
    grid: LazyGridState,
    movable: () -> List<String>,
    state: DeckArrangeState,
    onLongPress: () -> Unit,
    onMenu: (String) -> Unit,
    onDropped: (String, List<String>) -> Unit,
): Modifier = if (!enabled) this else pointerInput(grid) {
    val slop = viewConfiguration.touchSlop
    val longPressMs = viewConfiguration.longPressTimeoutMillis
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val order = movable()
        val item = grid.layoutInfo.visibleItemsInfo.firstOrNull { info ->
            info.key in order &&
                down.position.x >= info.offset.x && down.position.x <= info.offset.x + info.size.width &&
                down.position.y >= info.offset.y && down.position.y <= info.offset.y + info.size.height
        } ?: return@awaitEachGesture
        val key = item.key as String
        // Until the long press, nothing is consumed: a tap opens the card and a swipe scrolls.
        val released = withTimeoutOrNull(longPressMs) {
            var gone = false
            while (!gone) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id }
                gone = change == null ||
                    change.changedToUpIgnoreConsumed() ||
                    change.isConsumed ||
                    (change.position - down.position).getDistance() > slop
            }
            true
        }
        if (released != null) return@awaitEachGesture
        onLongPress()
        var dragging = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id }
            event.changes.forEach { it.consume() }
            if (change == null || change.changedToUpIgnoreConsumed()) break
            if (!dragging && (change.position - down.position).getDistance() > slop) {
                dragging = true
                state.start(key, order, item)
            }
            if (dragging) state.drag(change.position - change.previousPosition, grid)
        }
        if (dragging) state.finish()?.let { (moved, landed) -> onDropped(moved, landed) } else onMenu(key)
    }
}

/** The move actions a card offers, in its menu and to accessibility services. */
internal data class HomeCardMoves(
    val canEarlier: Boolean,
    val canLater: Boolean,
    val onEarlier: () -> Unit,
    val onLater: () -> Unit,
    /** Tile cards only. */
    val onUnpin: (() -> Unit)? = null,
) {
    fun accessibilityActions(): List<CustomAccessibilityAction> = buildList {
        if (canEarlier) add(CustomAccessibilityAction(phoneText("android.deck.tile.menu.earlier")) { onEarlier(); true })
        if (canLater) add(CustomAccessibilityAction(phoneText("android.deck.tile.menu.later")) { onLater(); true })
        onUnpin?.let { unpin ->
            add(CustomAccessibilityAction(phoneText("android.deck.tile.menu.unpin")) { unpin(); true })
        }
    }
}

@Composable
internal fun HomeCardMenu(
    key: String,
    expanded: Boolean,
    moves: HomeCardMoves,
    onDismiss: () -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("cardMenu-$key"),
    ) {
        DropdownMenuItem(
            text = { Text(phoneText("android.deck.tile.menu.earlier"), textAlign = TextAlign.Start) },
            enabled = moves.canEarlier,
            onClick = { onDismiss(); moves.onEarlier() },
            modifier = Modifier.testTag("cardMenuEarlier-$key"),
        )
        DropdownMenuItem(
            text = { Text(phoneText("android.deck.tile.menu.later"), textAlign = TextAlign.Start) },
            enabled = moves.canLater,
            onClick = { onDismiss(); moves.onLater() },
            modifier = Modifier.testTag("cardMenuLater-$key"),
        )
        moves.onUnpin?.let { unpin ->
            DropdownMenuItem(
                text = { Text(phoneText("android.deck.tile.menu.unpin"), textAlign = TextAlign.Start) },
                onClick = { onDismiss(); unpin() },
                modifier = Modifier.testTag("cardMenuUnpin-$key"),
            )
        }
    }
}
