// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput

/**
 * What on Home opened something on the right, so that closing it gives focus back there. It is what
 * was pressed or had focus last: a press gives no focus, and what it opened can be closed with a key.
 * Compose can restore a focused child too, but only one level down, and a tile is deeper.
 */
internal class PhoneHomeFocus {
    private val openers = mutableMapOf<String, FocusRequester>()
    private var last: String? = null
    private var opened: String? = null

    fun requester(opener: String): FocusRequester = openers.getOrPut(opener) { FocusRequester() }

    fun took(opener: String) {
        last = opener
    }

    fun opening() {
        opened = last
    }

    fun giveBack() {
        opened?.let(openers::get)?.requestFocus()
    }
}

/** Null on one side, where nothing on Home stays in view under what it opened. */
internal val LocalPhoneHomeFocus = compositionLocalOf<PhoneHomeFocus?> { null }

/** Marks something on Home that opens a page on the right. Goes before what makes it focusable. */
@Composable
internal fun Modifier.opensOnTheRight(opener: String?): Modifier {
    val home = LocalPhoneHomeFocus.current
    if (home == null || opener == null) return this
    return focusRequester(home.requester(opener))
        .onFocusEvent { if (it.hasFocus) home.took(opener) }
        .pointerInput(home, opener) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                home.took(opener)
            }
        }
}
