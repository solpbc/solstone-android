// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.pl.TilesAvailability
import app.solstone.core.pl.TilesStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebTileOpenerTest {
    private val tileId = "tl_" + "a".repeat(24)
    private var shortfall: String? = null
    private var read: () -> TilesFresh? = { TilesFresh(9, TilesStatus(TilesAvailability.On("p"), "off")) }
    private var answerRead = true
    private val pendingReads = mutableListOf<(TilesFresh?) -> Unit>()
    private var deviceLock = false
    private var unlocks = mutableListOf<(Boolean) -> Unit>()
    private var pinOpens = true
    private val notices = mutableListOf<WebTileNotice>()
    private val begun = mutableListOf<WebTileOpenRequest>()
    private val delayed = mutableListOf<() -> Unit>()
    private var pinPathCalls = 0
    private var admitted = true
    private var epoch = 0L
    private var seenOn = false

    private val port = object : WebTileLaunchPort {
        override fun platformShortfall() = shortfall
        override fun checkNow(done: (TilesFresh?) -> Unit) { if (answerRead) done(read()) else pendingReads += done }
        override fun deviceLock() = deviceLock
        override fun confirmUnlock(valid: () -> Boolean, done: (Boolean) -> Unit) { unlocks += done }
        override fun openPinPath(): Boolean { pinPathCalls++; return pinOpens }
        override fun showNotice(notice: WebTileNotice) { notices += notice }
        override fun begin(request: WebTileOpenRequest, result: (WebTileOpenResult) -> Unit) { begun += request; result(WebTileOpenResult.Opened) }
        override fun dashboardAdmitted() = admitted
        override fun lockEpoch() = epoch
        override fun tilesSeenOn() = seenOn
        override fun post(task: () -> Unit) = task()
        override fun postDelayed(delayMs: Long, task: () -> Unit) { delayed += task }
    }
    private val opener = WebTileOpener(port)
    private val results = mutableListOf<WebTileOpenResult>()
    private fun open(entry: WebTileEntry = WebTileEntry.CARD) = opener.open(entry, tileId) { results += it }

    @Test
    fun anOldPlatformRefusesWithItsNoticeAndNoSession() {
        shortfall = "android"
        open()
        shortfall = "webview"
        open()
        assertEquals(listOf(WebTileNotice.ANDROID, WebTileNotice.WEBVIEW), notices)
        assertEquals(List<WebTileOpenResult>(2) { WebTileOpenResult.Unsupported("platform_gate") }, results)
        assertTrue(begun.isEmpty())
    }

    @Test
    fun theOpenUsesItsOwnReadAndNoAnswerIsOffline() {
        open()
        assertEquals(9, begun.single().statusSeq)
        read = { null }
        open()
        assertEquals(WebTileNotice.OFFLINE, notices.single())
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
        answerRead = false
        open()
        delayed.forEach { it() } // the 10 s bound
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
        pendingReads.single()(TilesFresh(10, TilesStatus(TilesAvailability.On("p"), "off")))
        assertEquals(3, results.size, "a late read after the bound does nothing")
    }

    @Test
    fun tilesOffOrUnavailableShowsTheClosedNotice() {
        read = { TilesFresh(3, TilesStatus(TilesAvailability.Off)) }
        open()
        read = { TilesFresh(4, TilesStatus(TilesAvailability.Unavailable)) }
        open()
        assertEquals(List(2) { WebTileNotice.ENDED }, notices)
        assertEquals(List<WebTileOpenResult>(2) { WebTileOpenResult.Unsupported("not_available") }, results)
    }

    @Test
    fun theDeviceLockAloneRequiresTheUnlock() {
        deviceLock = true
        open()
        assertTrue(begun.isEmpty())
        unlocks.single()(true)
        assertTrue(begun.single().locked)
        unlocks.clear()
        open()
        unlocks.single()(false)
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.last())
        assertEquals(1, begun.size)
    }

    @Test
    fun aJournalPinWithoutTheDeviceLockGoesThroughTheTilesPage() {
        read = { TilesFresh(5, TilesStatus(TilesAvailability.On("p"), null)) }
        open()
        assertEquals(1, pinPathCalls)
        assertTrue(begun.isEmpty())
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.single())
        pinOpens = false
        open()
        assertEquals(WebTileNotice.OFFLINE, notices.single())
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
    }

    @Test
    fun theDashboardIsAdmittedAndAnUnlockedJournalNeedsNoUnlock() {
        read = { TilesFresh(5, TilesStatus(TilesAvailability.On("p"), "r1")) }
        open(WebTileEntry.DASHBOARD)
        assertEquals(1, begun.size)
        read = { TilesFresh(6, TilesStatus(TilesAvailability.Unreadable, "off")) }
        open(WebTileEntry.LINK)
        assertEquals(2, begun.size)
        assertTrue(unlocks.isEmpty())
        assertEquals(0, pinPathCalls)
    }

    @Test
    fun aSecondTapEndsTheFirstAsBusyAndOneSessionOpens() {
        answerRead = false
        open()
        open()
        pendingReads[0](TilesFresh(7, TilesStatus(TilesAvailability.On("p"), "off")))
        pendingReads[1](TilesFresh(8, TilesStatus(TilesAvailability.On("p"), "off")))
        assertEquals(listOf<WebTileOpenResult>(WebTileOpenResult.Unavailable("busy"), WebTileOpenResult.Opened), results)
        assertEquals(8, begun.single().statusSeq)
    }

    @Test
    fun aLinkToAJournalWithoutTilesDoesNothingEvenOnAnOldDevice() {
        shortfall = "android"
        read = { TilesFresh(3, TilesStatus(TilesAvailability.Off)) }
        open(WebTileEntry.LINK)
        read = { null }
        open(WebTileEntry.LINK)
        assertTrue(notices.isEmpty(), "tiles stay dark: no notice")
        assertTrue(begun.isEmpty())
        read = { TilesFresh(4, TilesStatus(TilesAvailability.On("p"), "off")) }
        open(WebTileEntry.LINK)
        assertEquals(listOf(WebTileNotice.ANDROID), notices, "with tiles on, the gate refuses with its notice")
    }

    @Test
    fun aLinkWhoseReadFailsShowsOfflineOnlyWhenTilesWereSeenOn() {
        read = { null }
        open(WebTileEntry.LINK)
        assertTrue(notices.isEmpty(), "never seen on: silent")
        seenOn = true
        open(WebTileEntry.LINK)
        assertEquals(listOf(WebTileNotice.OFFLINE), notices)
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
        assertTrue(begun.isEmpty())
    }

    @Test
    fun theDashboardSkipsTheUnlockOnlyWhileTheSheetIsAdmitted() {
        deviceLock = true
        open(WebTileEntry.DASHBOARD)
        assertEquals(1, begun.size, "admitted: no prompt")
        admitted = false
        open(WebTileEntry.DASHBOARD)
        assertEquals(1, unlocks.size, "covered: the unlock first")
        assertEquals(1, begun.size)
    }

    @Test
    fun withOnlyThePinTheDashboardNeedsTheSheetStillOpen() {
        read = { TilesFresh(9, TilesStatus(TilesAvailability.On("p"), "r3")) }
        open(WebTileEntry.DASHBOARD)
        assertEquals(1, begun.size)
        admitted = false // the sheet closed during the read
        open(WebTileEntry.DASHBOARD)
        assertEquals(1, begun.size)
        assertEquals(1, pinPathCalls, "the PIN path, like a card")
    }

    @Test
    fun aLockDuringTheReadEndsTheOpen() {
        answerRead = false
        open()
        epoch++ // screen off fires the app's lock while the read is out
        pendingReads.single()(TilesFresh(9, TilesStatus(TilesAvailability.On("p"), "off")))
        assertTrue(begun.isEmpty())
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.single())
    }

    @Test
    fun lockCancelsPendingPinNavigationOrDevicePrompt() {
        answerRead = false
        for (device in listOf(false, true)) {
            deviceLock = device
            open()
            epoch++
            pendingReads.last()(TilesFresh(10, TilesStatus(TilesAvailability.On("p"), "r")))
        }
        assertEquals(0, pinPathCalls)
        assertTrue(unlocks.isEmpty())
        assertTrue(begun.isEmpty())
        assertEquals(List<WebTileOpenResult>(2) { WebTileOpenResult.Unavailable("not_available") }, results)
    }

    @Test
    fun aSuccessfulUnlockAfterRevocationCannotStartATile() {
        deviceLock = true
        open()
        epoch++
        unlocks.single()(true)
        assertTrue(begun.isEmpty())
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.single())
        open()
        unlocks.last()(true)
        assertEquals(1, begun.size)
        assertEquals(WebTileOpenResult.Opened, results.last())
    }

    @Test
    fun aBadTileIdOpensNothing() {
        opener.open(WebTileEntry.LINK, "tl_ABC") { results += it }
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.single())
        assertTrue(notices.isEmpty())
        assertNull(begun.firstOrNull())
    }
}
