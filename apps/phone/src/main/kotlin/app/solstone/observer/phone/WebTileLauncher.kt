// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.ContextWrapper
import app.solstone.core.pl.TilesAvailability
import app.solstone.core.pl.WebTileOpenFailure

/** What opening a tile came to. A `home` card ignores it: the tile view shows every outcome itself. */
sealed interface WebTileOpenResult {
    data object Opened : WebTileOpenResult
    data class Unsupported(val reason: String) : WebTileOpenResult
    data class Unavailable(val reason: String) : WebTileOpenResult
}

/** Where an open came from. The dashboard's `tile.open` comes from an admitted sheet, so it skips the unlock. */
enum class WebTileEntry { CARD, LINK, DASHBOARD }

/** The Android side of the open order, kept out of [WebTileOpener] so the order tests on the JVM. */
internal interface WebTileLaunchPort {
    /** `android`, `webview`, or null when this device can open tiles. */
    fun platformShortfall(): String?
    /** One status read for this open; null when it failed. May answer on any thread. */
    fun checkNow(done: (TilesFresh?) -> Unit)
    /** The app's device lock is enabled and available. */
    fun deviceLock(): Boolean
    /** The BiometricPrompt unlock; completes exactly once. */
    fun confirmUnlock(valid: () -> Boolean, done: (Boolean) -> Unit)
    /** Open the journal at `/app/tiles/` for the PIN; false when the sheet can't open. */
    fun openPinPath(): Boolean
    fun showNotice(notice: WebTileNotice)
    fun begin(request: WebTileOpenRequest, result: (WebTileOpenResult) -> Unit)
    /** The journal sheet is open, and neither the app's device-lock cover nor the page's own lock covers it. */
    fun dashboardAdmitted(): Boolean
    /** Bumped by every app lock. */
    fun lockEpoch(): Long
    /** The pin poller publishes the open's own response before invoking its callback. */
    fun epochAfterRead(start: Long, fresh: TilesFresh?): Long? = lockEpoch().takeIf { it == start }
    /** The last successful status read for this pairing said tiles are on (persisted with the pins). */
    fun tilesSeenOn(): Boolean
    /** Run on the main thread. */
    fun post(task: () -> Unit)
    /** Run on the main thread after [delayMs]. */
    fun postDelayed(delayMs: Long, task: () -> Unit)
}

/**
 * The open order: the tile id, the platform gate, this open's own status read, the
 * tiles state from it, the unlock, then `begin()`. Main thread. One open at a time: a newer one ends an
 * older one still before `begin()` as `busy`, with no view. Every path calls [result] exactly once.
 */
internal class WebTileOpener(private val port: WebTileLaunchPort) {
    private var generation = 0L

    /** Ends an open that hasn't started its view. It answers as `busy`, like one overtaken by a newer open. */
    fun cancel() {
        generation++
    }

    fun open(entry: WebTileEntry, tileId: String, result: (WebTileOpenResult) -> Unit) {
        if (!TILE_ID.matches(tileId)) {
            result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
            return
        }
        // A link can arrive from anywhere, tiles on or not: it checks the gate after the read, so a journal
        // without tiles makes it do nothing at all (tiles stay dark). Cards and `tile.open` exist only when on.
        if (entry != WebTileEntry.LINK && gateRefuses(entry, result)) return
        val mine = ++generation
        val epoch = port.lockEpoch()
        var answered = false
        fun onRead(fresh: TilesFresh?) {
            if (answered) return
            answered = true
            if (mine != generation) return result(WebTileOpenResult.Unavailable(WebTileOpenFailure.BUSY.reason))
            afterRead(entry, tileId, fresh, mine, epoch, result)
        }
        port.checkNow { fresh -> port.post { onRead(fresh) } }
        port.postDelayed(READ_WAIT_MS) { onRead(null) }
    }

    private fun afterRead(
        entry: WebTileEntry,
        tileId: String,
        fresh: TilesFresh?,
        mine: Long,
        start: Long,
        result: (WebTileOpenResult) -> Unit,
    ) {
        val epoch = port.epochAfterRead(start, fresh)
            ?: return result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
        val status = fresh?.status
        if (entry == WebTileEntry.LINK) {
            val availability = status?.availability
            val on = availability is TilesAvailability.On || availability == TilesAvailability.Unreadable
            val unknown = availability == null || availability == TilesAvailability.Unknown
            // A link to a journal whose last good read for this pairing said tiles are on (it persists)
            // shows the offline line when its read fails (E4); otherwise it stays silent (tiles stay dark).
            if (!on && !(unknown && port.tilesSeenOn())) return result(WebTileOpenResult.Unsupported(WebTileOpenFailure.NOT_AVAILABLE.reason))
            if (gateRefuses(entry, result)) return
        }
        when (status?.availability) {
            is TilesAvailability.On, TilesAvailability.Unreadable -> Unit
            TilesAvailability.Off -> {
                showNoticeIfNeeded(entry, WebTileNotice.ENDED)
                return result(WebTileOpenResult.Unsupported(WebTileOpenFailure.NOT_AVAILABLE.reason))
            }
            TilesAvailability.Unavailable -> {
                showNoticeIfNeeded(entry, WebTileNotice.ENDED)
                return result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
            }
            TilesAvailability.Unknown, null -> {
                showNoticeIfNeeded(entry, WebTileNotice.OFFLINE)
                return result(WebTileOpenResult.Unavailable(WebTileOpenFailure.JOURNAL_OFFLINE.reason))
            }
        }
        val request = WebTileOpenRequest(
            tileId = tileId,
            revisionAtOpen = status.dashboardLockRevision,
            statusSeq = fresh.seq,
            pairing = fresh.pairing,
            deviceLock = port.deviceLock(),
            lockEpoch = epoch,
            fromDashboard = entry == WebTileEntry.DASHBOARD,
        )
        // The dashboard's `tile.open` comes from the sheet; it skips the unlock only while that sheet is
        // admitted. A lock that fired since this open began ends it.
        val admitted = entry == WebTileEntry.DASHBOARD && port.dashboardAdmitted()
        if (port.lockEpoch() != epoch) return result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
        if (admitted || !request.locked) {
            return port.begin(request, result)
        }
        if (request.deviceLock) {
            port.confirmUnlock(valid = { mine == generation && port.lockEpoch() == epoch }) { ok ->
                when {
                    mine != generation -> result(WebTileOpenResult.Unavailable(WebTileOpenFailure.BUSY.reason))
                    !ok || port.lockEpoch() != epoch -> result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
                    else -> port.begin(request, result)
                }
            }
        } else if (port.openPinPath()) {
            // The owner unlocks with the PIN on the journal's tiles page and opens the tile from there.
            result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
        } else {
            showNoticeIfNeeded(entry, WebTileNotice.OFFLINE)
            result(WebTileOpenResult.Unavailable(WebTileOpenFailure.JOURNAL_OFFLINE.reason))
        }
    }

    private fun showNoticeIfNeeded(entry: WebTileEntry, notice: WebTileNotice) {
        if (entry != WebTileEntry.DASHBOARD) port.showNotice(notice)
    }

    private fun gateRefuses(entry: WebTileEntry, result: (WebTileOpenResult) -> Unit): Boolean {
        val notice = when (port.platformShortfall()) {
            null -> return false
            "android" -> WebTileNotice.ANDROID
            else -> WebTileNotice.WEBVIEW
        }
        showNoticeIfNeeded(entry, notice)
        result(WebTileOpenResult.Unsupported(WebTileOpenFailure.PLATFORM_GATE.reason))
        return true
    }

    companion object {
        const val READ_WAIT_MS = 10_000L
        private val TILE_ID = Regex("^tl_[0-9a-f]{24}$")
    }
}

/**
 * "Open this tile here": the entry point a `home` card, a `solstone://tile/<id>` link and the dashboard's
 * `tile.open` call. `manifestCid` and `title` are the seam's hints; the open re-reads both.
 */
object WebTileLauncher {
    @Suppress("UNUSED_PARAMETER")
    fun open(
        context: Context,
        tileId: String,
        manifestCid: String,
        title: String,
        entry: WebTileEntry = WebTileEntry.CARD,
        result: (WebTileOpenResult) -> Unit = {},
    ) {
        val shell = context.phoneShell()
        if (shell == null) {
            result(WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
            return
        }
        shell.webTileOpener.open(entry, tileId, result)
    }
}

/** The shell behind [this]. The journal sheet's WebView sits in a dialog window, whose context only wraps it. */
internal fun Context.phoneShell(): PhoneShellActivity? {
    var current: Context? = this
    while (current != null) {
        if (current is PhoneShellActivity) return current
        current = (current as? ContextWrapper)?.baseContext
    }
    return null
}
