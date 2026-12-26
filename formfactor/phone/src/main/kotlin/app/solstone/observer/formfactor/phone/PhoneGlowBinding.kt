// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import app.solstone.core.i18n.phoneText

class PhoneGlowBinding(
    val settings: () -> Unit,
    val open: (() -> Unit)?,
    val notice: String?,
)

val LocalPhoneGlow = compositionLocalOf<PhoneGlowBinding?> { null }

@Composable
internal fun Modifier.glowPull(
    grid: LazyGridState,
    open: (() -> Unit)?,
    quiet: Boolean = false,
): Modifier {
    if (open == null) return this
    val callback = rememberUpdatedState(open)
    val quietState = rememberUpdatedState(quiet)
    val overlay = LocalPhoneJournalOverlay.current
    val threshold = with(LocalDensity.current) { 76.dp.toPx() }
    val view = LocalView.current
    val guard = remember { GlowPullQuietGuard() }
    val connection = remember(grid, threshold, view, guard) {
        object : NestedScrollConnection {
            var pulled = 0f
            var committed = false
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (source != NestedScrollSource.UserInput || committed) return Offset.Zero
                if (guard.suppressed) {
                    pulled = 0f
                    return Offset.Zero
                }
                if (grid.firstVisibleItemIndex != 0 || grid.firstVisibleItemScrollOffset != 0 || consumed.y < 0) {
                    pulled = 0f
                    return Offset.Zero
                }
                pulled = (pulled + available.y).coerceAtLeast(0f)
                if (pulled >= threshold) {
                    committed = true
                    view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    callback.value()
                }
                return Offset.Zero
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                pulled = 0f
                committed = false
                return Velocity.Zero
            }
        }
    }
    val action = phoneText("android.glow.home.action.a11y")
    val hint = phoneText("android.glow.home.action.hint.mobile")
    return pointerInput(guard, overlay) {
        awaitPointerEventScope {
            var activePointers = 0
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val nowPressed = event.changes.count { it.pressed }
                if (activePointers == 0 && nowPressed > 0) {
                    guard.suppressed = quietState.value || overlay?.glowQuiet == true
                } else if (nowPressed == 0) {
                    guard.suppressed = false
                }
                activePointers = nowPressed
            }
        }
    }.nestedScroll(connection).semantics {
        customActions = listOf(CustomAccessibilityAction("$action. $hint") { open(); true })
    }
}

private class GlowPullQuietGuard {
    var suppressed: Boolean = false
}
