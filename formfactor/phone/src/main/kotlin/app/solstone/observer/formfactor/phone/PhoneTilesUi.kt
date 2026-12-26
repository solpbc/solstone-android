// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntRect
import app.solstone.core.pl.TilePin
import app.solstone.core.pl.TilesAvailability

/**
 * What `home` knows about pinned tiles: the journal's switch, the pin list and the icon bytes the
 * device keeps for them. Package metadata only, never journal content.
 */
data class PhoneTilesUiState(
    val pairing: String? = null,
    val availability: TilesAvailability = TilesAvailability.Off,
    val dashboardLockRevision: String? = null,
    val pins: List<TilePin> = emptyList(),
    /** Icon bytes by CID. Content-addressed, so a CID's bytes never change. */
    val icons: Map<String, ByteArray> = emptyMap(),
) {
    /** Tiles dark: no cards, no menus, no arranging. */
    val dark: Boolean get() = availability == TilesAvailability.Off

    /** The journal can't be reached: cards stay and go quieter. */
    val unreachable: Boolean get() = availability == TilesAvailability.Unknown

    /** The cards to draw. Always empty while dark, whatever the device still holds. */
    val visiblePins: List<TilePin> get() = if (dark) emptyList() else pins
}

/**
 * A web tile open beside Home. This app draws its bar and ground. [drawn]: the tile's own window lies
 * over them, so nothing on the right can be read or reached here. [up]: that window can be seen.
 */
data class PhoneOpenTile(
    val number: Long,
    val title: String,
    val origin: String? = null,
    val drawn: Boolean = false,
    val up: Boolean = false,
)

data class PhoneTilesBinding(
    val state: PhoneTilesUiState = PhoneTilesUiState(),
    /** The app's own connection state; offline makes the cards quieter too. */
    val journalOffline: Boolean = false,
    /** This device's saved ranking of `home` card keys for this pairing. */
    val savedOrder: List<String> = emptyList(),
    val onSaveOrder: (List<String>) -> Unit = {},
    val onOpenTile: (TilePin) -> Unit = {},
    val onUnpin: (String) -> Unit = {},
    val onHomeVisible: (Boolean) -> Unit = {},
    /** The tile open on the right, from the moment it's asked for. */
    val open: PhoneOpenTile? = null,
    /** The open tile goes: the owner closed it, or something else takes its place. */
    val onLeave: () -> Unit = {},
    /** Where the right side is in the window, for the tile's own window to lie over. Null with one side. */
    val onRightSide: (IntRect?) -> Unit = {},
) {
    val offline: Boolean get() = journalOffline || state.unreachable

    /** Arranging is part of tiles: while tiles are dark `home` is exactly what it was. */
    val arrangeable: Boolean get() = !state.dark && !(state.unreachable && state.pins.isEmpty())
}

val LocalPhoneTiles = staticCompositionLocalOf { PhoneTilesBinding() }
