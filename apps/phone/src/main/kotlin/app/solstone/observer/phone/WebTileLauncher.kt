// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context

/** What opening a tile came to. A `home` card ignores it: the tile view shows every outcome itself. */
sealed interface WebTileOpenResult {
    data object Opened : WebTileOpenResult
    data class Unsupported(val reason: String) : WebTileOpenResult
    data class Unavailable(val reason: String) : WebTileOpenResult
}

/**
 * "Open this tile here": the one entry point a `home` card calls on tap.
 *
 * `tileId` is the only input the tile view relies on; `manifestCid` and `title` are hints it may
 * show while it loads and re-reads itself. Until the tile view lands this does nothing, which is
 * harmless while tiles are dark.
 */
object WebTileLauncher {
    @Suppress("UNUSED_PARAMETER")
    fun open(context: Context, tileId: String, manifestCid: String, title: String): WebTileOpenResult =
        WebTileOpenResult.Unavailable("not_available")
}
