// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.TilesAvailability
import app.solstone.core.pl.TilesStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebTileOpenerTest {
    private val pairing = PairingGeneration("journal", "cert")
    private fun freshRead(seq: Long, status: TilesStatus) = TilesFresh(seq, status, pairing)
    private val tileId = "tl_" + "a".repeat(24)
    private var shortfall: String? = null
    private var read: () -> TilesFresh? = { freshRead(9, TilesStatus(TilesAvailability.On("p"), "off")) }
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
        pendingReads.single()(freshRead(10, TilesStatus(TilesAvailability.On("p"), "off")))
        assertEquals(3, results.size, "a late read after the bound does nothing")
    }

    @Test
    fun tilesOffOrUnavailableShowsTheClosedNotice() {
        read = { freshRead(3, TilesStatus(TilesAvailability.Off)) }
        open()
        read = { freshRead(4, TilesStatus(TilesAvailability.Unavailable)) }
        open()
        assertEquals(List(2) { WebTileNotice.ENDED }, notices)
        assertEquals(
            listOf(
                WebTileOpenResult.Unsupported("not_available"),
                WebTileOpenResult.Unavailable("not_available"),
            ),
            results,
        )
    }

    @Test
    fun dashboardSuppressesNativeNoticeAtEveryFailureSiteWhileCardsShowIt() {
        // 1. Platform gate shortfall: DASHBOARD gets Unsupported with 0 notices.
        shortfall = "webview"
        open(WebTileEntry.DASHBOARD)
        assertEquals(WebTileOpenResult.Unsupported("platform_gate"), results.last())
        assertTrue(notices.isEmpty())
        shortfall = null

        // 2. Off and Unavailable (403): DASHBOARD gets Unsupported / Unavailable with 0 notices.
        read = { freshRead(10, TilesStatus(TilesAvailability.Off)) }
        open(WebTileEntry.DASHBOARD)
        assertEquals(WebTileOpenResult.Unsupported("not_available"), results.last())
        read = { freshRead(11, TilesStatus(TilesAvailability.Unavailable)) }
        open(WebTileEntry.DASHBOARD)
        assertEquals(WebTileOpenResult.Unavailable("not_available"), results.last())
        assertTrue(notices.isEmpty())

        // 3. Unknown / offline status: DASHBOARD gets journal_offline with 0 notices.
        read = { null }
        open(WebTileEntry.DASHBOARD)
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
        assertTrue(notices.isEmpty())

        // 4. openPinPath() == false (sheet not admitted, PIN lock on, no device lock): 0 notices for DASHBOARD.
        read = { freshRead(12, TilesStatus(TilesAvailability.On("p"), "lock-1")) }
        admitted = false
        pinOpens = false
        open(WebTileEntry.DASHBOARD)
        assertEquals(WebTileOpenResult.Unavailable("journal_offline"), results.last())
        assertTrue(notices.isEmpty())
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
        read = { freshRead(5, TilesStatus(TilesAvailability.On("p"), null)) }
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
        read = { freshRead(5, TilesStatus(TilesAvailability.On("p"), "r1")) }
        open(WebTileEntry.DASHBOARD)
        assertEquals(1, begun.size)
        assertEquals(true, begun.last().fromDashboard)
        read = { freshRead(6, TilesStatus(TilesAvailability.Unreadable, "off")) }
        open(WebTileEntry.LINK)
        assertEquals(2, begun.size)
        assertEquals(false, begun.last().fromDashboard)
        open(WebTileEntry.CARD)
        assertEquals(3, begun.size)
        assertEquals(false, begun.last().fromDashboard)
        assertTrue(unlocks.isEmpty())
        assertEquals(0, pinPathCalls)
    }

    @Test
    fun aSecondTapEndsTheFirstAsBusyAndOneSessionOpens() {
        answerRead = false
        open()
        open()
        pendingReads[0](freshRead(7, TilesStatus(TilesAvailability.On("p"), "off")))
        pendingReads[1](freshRead(8, TilesStatus(TilesAvailability.On("p"), "off")))
        assertEquals(listOf<WebTileOpenResult>(WebTileOpenResult.Unavailable("busy"), WebTileOpenResult.Opened), results)
        assertEquals(8, begun.single().statusSeq)
    }

    @Test
    fun aTileTheOwnerClosedBeforeItOpenedNeverOpens() {
        answerRead = false
        open()
        opener.cancel()
        pendingReads.removeAt(0)(freshRead(7, TilesStatus(TilesAvailability.On("p"), "off")))
        answerRead = true
        deviceLock = true
        open()
        opener.cancel()
        unlocks.single()(true)
        assertEquals(List(2) { WebTileOpenResult.Unavailable("busy") }, results.toList())
        assertTrue(begun.isEmpty())
        assertTrue(notices.isEmpty())
    }

    @Test
    fun aLinkToAJournalWithoutTilesDoesNothingEvenOnAnOldDevice() {
        shortfall = "android"
        read = { freshRead(3, TilesStatus(TilesAvailability.Off)) }
        open(WebTileEntry.LINK)
        read = { null }
        open(WebTileEntry.LINK)
        assertTrue(notices.isEmpty(), "tiles stay dark: no notice")
        assertTrue(begun.isEmpty())
        read = { freshRead(4, TilesStatus(TilesAvailability.On("p"), "off")) }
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
        read = { freshRead(9, TilesStatus(TilesAvailability.On("p"), "r3")) }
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
        pendingReads.single()(freshRead(9, TilesStatus(TilesAvailability.On("p"), "off")))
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
            pendingReads.last()(freshRead(10, TilesStatus(TilesAvailability.On("p"), "r")))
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
