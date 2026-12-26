// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

/** The connection a journal was opened on, as it is now. */
internal enum class JournalConnection {
    /** None: the older pairing doesn't have one of its own, and the newer one can be opened while offline. */
    NONE,

    /** It is the one there is. */
    LIVE,

    /** It was only lost. Its pairing stands. */
    LOST,

    /** It ended, or its pairing isn't the current one. */
    OVER,
}

/** What the connection a journal was [openedOn] is now. */
internal fun <C : Any> journalConnection(
    openedOn: C?,
    isHere: (C) -> Boolean,
    onlyLost: (C) -> Boolean,
): JournalConnection =
    when {
        openedOn == null -> JournalConnection.NONE
        isHere(openedOn) -> JournalConnection.LIVE
        onlyLost(openedOn) -> JournalConnection.LOST
        else -> JournalConnection.OVER
    }

/**
 * Whether an opened journal that doesn't count is closed, so the next one can open. Not on the older
 * pairing: that can be there before it is drawn ([olderCommitted]), or be refused, which has its own answer.
 */
internal fun journalCloses(opened: Boolean, counts: Boolean, on: JournalConnection, olderCommitted: Boolean): Boolean =
    opened && !counts && (on != JournalConnection.NONE || !olderCommitted)

/**
 * Whether a journal that was opened counts as open. Only that keeps the next one from opening, so it must
 * have something to show. Beside Home a page can wait there for its connection. Over Home it can't, and
 * nowhere does it move to a new one.
 *
 * [olderPairing]: the older pairing can be shown now. [waiting]: the newer pairing has no connection now.
 */
internal fun journalCountsAsOpen(
    opened: Boolean,
    on: JournalConnection,
    olderPairing: Boolean,
    waiting: Boolean,
    besideHome: Boolean,
): Boolean = opened && when (on) {
    JournalConnection.LIVE -> true
    JournalConnection.LOST -> waiting && besideHome
    JournalConnection.NONE -> olderPairing || waiting && besideHome
    JournalConnection.OVER -> false
}
