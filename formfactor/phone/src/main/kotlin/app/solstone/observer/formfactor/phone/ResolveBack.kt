// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

sealed interface BackOutcome {
    data class ClosePane(val pane: PhonePane) : BackOutcome
    data object PopDetail : BackOutcome
    data object ShowHome : BackOutcome
    data object FallThroughToSystem : BackOutcome
}

/**
 * Three-rung back decision: close an open pane (SHELF, else JOURNAL, else STATUS),
 * else pop a detail stack of depth 1 or more, else fall through to the system.
 *
 * With [twoSides] the pages opened over status or settings sit on top of it, so they go first, and
 * a Home tucked away comes back before the app is left.
 *
 * [widthClass] is accepted so a later tablet layout can branch without changing
 * this signature. The current resolver does not branch on it.
 */
@Suppress("UNUSED_PARAMETER")
fun resolveBack(
    paneStates: PaneStates,
    detailStack: PhoneRouteStack,
    widthClass: WidthClass,
    twoSides: Boolean = false,
    homeHidden: Boolean = false,
): BackOutcome {
    if (twoSides && detailStack.depth >= 1) return BackOutcome.PopDetail
    // SHELF must remain a close outcome so the detail rung stays disabled while
    // the drawer's own back handler closes the drawer.
    val pane = PhonePane.entries.firstOrNull { paneStates.isOpen(it) }
    if (pane != null) return BackOutcome.ClosePane(pane)
    if (detailStack.depth >= 1) return BackOutcome.PopDetail
    if (twoSides && homeHidden) return BackOutcome.ShowHome
    return BackOutcome.FallThroughToSystem
}

// Keeps SHELF load-bearing for the detail-rung exclusion even though its close
// action belongs to the drawer.
fun BackOutcome.closesPane(pane: PhonePane): Boolean =
    this is BackOutcome.ClosePane && this.pane == pane

val BackOutcome.popsDetail: Boolean
    get() = this is BackOutcome.PopDetail
