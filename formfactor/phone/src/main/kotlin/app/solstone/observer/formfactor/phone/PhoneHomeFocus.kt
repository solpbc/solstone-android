// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusEvent

/**
 * What on Home had focus when it opened something on the right, so that closing it gives focus
 * back. Compose can restore a focused child too, but only one level down, and a tile is deeper.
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
    return focusRequester(home.requester(opener)).onFocusEvent { if (it.hasFocus) home.took(opener) }
}
