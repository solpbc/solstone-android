// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collect

/**
 * Installs the back handlers unconditionally. The final rung is the absence of an
 * enabled handler. This composable instantiates no drawer, sheet, popup, or
 * Material surface.
 */
@Composable
fun PhoneBackLadder(
    paneStates: PaneStates,
    detailStack: PhoneRouteStack,
    widthClass: WidthClass,
    onClosePane: (PhonePane) -> Unit,
    onPopDetail: () -> Unit,
    pairingOpen: Boolean = false,
    onDismissPairing: () -> Unit = {},
    twoSides: Boolean = false,
    homeHidden: Boolean = false,
    onShowHome: () -> Unit = {},
    journalCanGoBack: Boolean = false,
    journalOverlay: PhoneJournalOverlayController? = null,
    tileOpen: Boolean = false,
    onCloseTile: () -> Unit = {},
) {
    val outcome = resolveBack(paneStates, detailStack, widthClass, twoSides, homeHidden)
    PredictiveBackHandler(enabled = !pairingOpen && !journalCanGoBack && outcome.closesPane(PhonePane.JOURNAL)) { progress ->
        try {
            progress.collect { event ->
                journalOverlay?.updatePredictiveBack(event.progress, event.swipeEdge)
            }
            finishJournalPredictiveBack(journalOverlay) { onClosePane(PhonePane.JOURNAL) }
        } catch (cancel: CancellationException) {
            journalOverlay?.cancelPredictiveBack()
            throw cancel
        }
    }
    PredictiveBackHandler(enabled = !pairingOpen && outcome.closesPane(PhonePane.STATUS)) { progress ->
        progress.collect()
        onClosePane(PhonePane.STATUS)
    }
    // On one side settings is the drawer, which closes itself.
    BackHandler(enabled = !pairingOpen && twoSides && outcome.closesPane(PhonePane.SHELF)) {
        onClosePane(PhonePane.SHELF)
    }
    BackHandler(enabled = !pairingOpen && outcome is BackOutcome.ShowHome) {
        onShowHome()
    }
    BackHandler(enabled = !pairingOpen && outcome.popsDetail) {
        onPopDetail()
    }
    // Until its own window is up, a web tile beside Home is this window's to close.
    BackHandler(enabled = !pairingOpen && tileOpen) {
        onCloseTile()
    }
    BackHandler(enabled = pairingOpen) {
        onDismissPairing()
    }
}
