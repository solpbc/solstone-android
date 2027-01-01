// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.pl.JournalVersionFreshness
import app.solstone.core.pl.JournalVersionReading
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PhoneStatusModelTest {
    @Test
    fun pillOrderPutsWaitingAheadOfImportsAndConnected() {
        val now = at(2026, 10, 25, 15, 0)
        val unknown = ready(unknownPresent = true)
        assertEquals("on this device", statusPillText(unknown.copy(paired = false), now, ny))
        assertEquals(StatusPillKind.NOT_PAIRED, statusPillKind(unknown.copy(paired = false), now, ny))
        assertEquals("offline · 0 waiting", statusPillText(unknown.copy(online = false), now, ny))
        assertEquals(StatusPillKind.OFFLINE, statusPillKind(unknown.copy(online = false), now, ny))
        assertEquals("confirm the mark", statusPillText(unknown.copy(awaitingMarkConfirmation = true), now, ny))
        assertEquals(
            "confirm the mark · 2 waiting",
            statusPillText(unknown.copy(awaitingMarkConfirmation = true, pendingCount = 2, hasContentPending = true), now, ny),
        )
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(unknown.copy(awaitingMarkConfirmation = true), now, ny))
        assertEquals("4 waiting", statusPillText(unknown.copy(pendingCount = 4, hasContentPending = true), now, ny))
        assertEquals(StatusPillKind.WAITING, statusPillKind(unknown.copy(pendingCount = 4, hasContentPending = true), now, ny))
        assertEquals("4 syncing", statusPillText(unknown.copy(pendingCount = 4, hasContentPending = true, activelyTransferring = true), now, ny))
        assertEquals(StatusPillKind.SYNCING, statusPillKind(unknown.copy(pendingCount = 4, hasContentPending = true, activelyTransferring = true), now, ny))
        assertEquals("syncing", statusPillText(unknown.copy(pendingCount = 0, syncingLingers = true), now, ny))
        assertEquals(StatusPillKind.SYNCING, statusPillKind(unknown.copy(pendingCount = 0, syncingLingers = true), now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(unknown.copy(audioAwaitingCustody = true), now, ny))
        assertEquals(StatusPillKind.WAITING, statusPillKind(unknown.copy(audioAwaitingCustody = true), now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(unknown.copy(recoveryCompleted = false), now, ny))
        assertEquals(StatusPillKind.WAITING, statusPillKind(unknown.copy(recoveryCompleted = false), now, ny))
        assertEquals("connected", statusPillText(unknown, now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(unknown, now, ny))
        assertEquals("connected", statusPillText(ready(), now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(ready(), now, ny))
    }

    @Test
    fun failedCheckNamesAnAddressOnlyWhenOneWasDialed() {
        assertEquals("couldn't reach your journal at 192.0.2.1:7657", checkConnectionUnreached("192.0.2.1:7657"))
        // A check that never dialed (a missing credential, say) keeps the plain words.
        assertEquals("couldn't reach your journal", checkConnectionUnreached(null))
        assertEquals("couldn't reach your journal", checkConnectionUnreached(""))
    }

    @Test
    fun fourPillStatesRenderQuotedCopy() {
        assertEquals(
            "connected",
            statusPillText(PhoneStatusModel(paired = true, online = true, pendingCount = 0, hasContentPending = false, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false)),
        )
        assertEquals(
            "3 syncing",
            statusPillText(PhoneStatusModel(paired = true, online = true, pendingCount = 3, hasContentPending = true, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false, activelyTransferring = true)),
        )
        assertEquals(
            "3 waiting",
            statusPillText(PhoneStatusModel(paired = true, online = true, pendingCount = 3, hasContentPending = true, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false, activelyTransferring = false)),
        )
        assertEquals(
            "offline · 2 waiting",
            statusPillText(PhoneStatusModel(paired = true, online = false, pendingCount = 2, hasContentPending = true, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false)),
        )
        assertEquals(
            "on this device",
            statusPillText(PhoneStatusModel(paired = false, online = true, pendingCount = 4, hasContentPending = true, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false)),
        )
    }

    @Test
    fun awaitingMarkConfirmationPrecedence() {
        val beatsConnected = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = true,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(beatsConnected))

        val beatsSyncing = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 5,
            hasContentPending = true,
            awaitingMarkConfirmation = true,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(beatsSyncing))

        val awaitingBeatsOffline = PhoneStatusModel(
            paired = true,
            online = false,
            pendingCount = 2,
            hasContentPending = true,
            awaitingMarkConfirmation = true,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(awaitingBeatsOffline))
        assertEquals("confirm the mark · 2 waiting", statusPillText(awaitingBeatsOffline))
        assertTrue(statusPaneCopy(awaitingBeatsOffline)!!.confirm)
        val refused = awaitingBeatsOffline.copy(refused = true)
        assertEquals(StatusPillKind.REFUSED, statusPillKind(refused))
        assertTrue(statusPaneCopy(refused)!!.pairAgain)
        assertFalse(statusPaneCopy(refused)!!.confirm)

        val notPairedModel = PhoneStatusModel(
            paired = false,
            online = true,
            pendingCount = 0,
            hasContentPending = false,
            awaitingMarkConfirmation = true,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        assertEquals(StatusPillKind.NOT_PAIRED, statusPillKind(notPairedModel))
        assertEquals("on this device", statusPillText(notPairedModel))
    }

    @Test
    fun pendingFlagIsNotSummedIntoCount() {
        val model = PhoneStatusModel(
            paired = true,
            online = true,
            pendingCount = 3,
            hasContentPending = true,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            activelyTransferring = true,
        )
        assertEquals("3 syncing", statusPillText(model))
        assertFalse(statusPillText(model).contains("4"))
    }

    @Test
    fun retiredOfflineFormDoesNotAppear() {
        val text = statusPillText(
            PhoneStatusModel(paired = true, online = false, pendingCount = 38, hasContentPending = true, awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false),
        )
        assertEquals("offline · 38 waiting", text)
        assertFalse(text.contains("38 offline"))
    }

    @Test
    fun custodyAndRecoveryStillWait() {
        val now = at(2026, 10, 25, 15, 0)
        val custody = ready(audioAwaitingCustody = true)
        assertEquals(StatusPillKind.WAITING, statusPillKind(custody, now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(custody, now, ny))
        assertEquals(
            listOf(STATUS_WAITING_TO_SYNC_LEAD, STATUS_ON_THIS_DEVICE),
            audioCustodyLines(custody, now, ny),
        )

        val recovering = ready(recoveryCompleted = false)
        assertEquals(StatusPillKind.WAITING, statusPillKind(recovering, now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(recovering, now, ny))
        assertEquals(emptyList(), audioCustodyLines(recovering, now, ny))
    }

    @Test
    fun calendarHeldLeavesThePillConnectedAndShowsJournalUpdate() {
        val now = at(2026, 10, 25, 15, 0)
        val held = ready(calendarHeldForJournal = true)
        assertEquals("connected", statusPillText(held, now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(held, now, ny))
        val pane = statusPaneCopy(held, now, ny)!!
        assertEquals("journal needs an update", pane.lead)
        assertFalse("all caught up" == pane.lead || "all caught up" in pane.lines)
    }

    @Test
    fun heldWatchGlowsReadAsAJournalUpdateNotAsCaughtUp() {
        val now = at(2026, 10, 25, 15, 0)
        val calm = statusPaneCopy(ready(), now, ny)!!
        val held = ready().copy(glowsHeldForJournal = true)
        val pane = statusPaneCopy(held, now, ny)!!
        val calendar = statusPaneCopy(ready(calendarHeldForJournal = true), now, ny)!!
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(held, now, ny))
        assertEquals(calendar.lead, pane.lead)
        assertFalse(pane.lead == calm.lead)
        assertFalse(pane.lines == calendar.lines)
        assertEquals(1, pane.lines.size)
    }

    @Test
    fun supportCopyClearsUnknownAndKeepsConnectionWords() {
        val withUnknown = ready(
            unknownPresent = true,
            audioAwaitingCustody = true,
            pendingCount = 3,
            awaitingMarkConfirmation = true,
        )
        val cleared = withUnknown.clearedForSupport()
        assertEquals(withUnknown.audioAwaitingCustody, cleared.audioAwaitingCustody)
        assertEquals(withUnknown.recoveryCompleted, cleared.recoveryCompleted)
        assertEquals(withUnknown.pendingCount, cleared.pendingCount)
        assertEquals(withUnknown.awaitingMarkConfirmation, cleared.awaitingMarkConfirmation)
        assertFalse(cleared.unknownPresent)
        assertEquals("confirm the mark · 3 waiting", supportOf(cleared))
        assertEquals(
            "connected",
            supportOf(ready(unknownPresent = true).clearedForSupport()),
        )
        assertEquals("offline · 2 waiting", supportOf(ready(online = false, pendingCount = 2).clearedForSupport()))
        assertEquals("not paired", supportState(PhoneDefaultDetailStatus.Unpaired()))
        assertEquals("4 waiting", supportOf(ready(pendingCount = 4).clearedForSupport()))
        assertEquals("4 syncing", supportOf(ready(pendingCount = 4).copy(activelyTransferring = true).clearedForSupport()))
        assertEquals("confirm the mark", supportOf(ready(awaitingMarkConfirmation = true).clearedForSupport()))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, supportOf(ready(audioAwaitingCustody = true).clearedForSupport()))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, supportOf(ready(recoveryCompleted = false).clearedForSupport()))
    }

    @Test
    fun unknownPresentRendersCalmNothingWaitingWithoutAssertingDelivery() {
        val now = at(2026, 10, 25, 15, 0)
        val unknown = ready(unknownPresent = true)
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(unknown, now, ny))
        assertEquals("connected", statusPillText(unknown, now, ny))
        assertTrue(audioCustodyLines(unknown, now, ny).isEmpty())
        val pane = statusPaneCopy(unknown, now, ny)!!
        assertEquals("nothing waiting to sync", pane.lead)
        assertTrue(pane.lines.isEmpty())
        assertFalse(pane.lines.contains("everything is in your journal"))
    }

    @Test
    fun caughtUpCopyRendersAllCaughtUpWhenNothingUnknownOrHeld() {
        val now = at(2026, 10, 25, 15, 0)
        val pane = statusPaneCopy(ready(), now, ny)!!
        assertEquals("all caught up", pane.lead)
        assertEquals(listOf("everything is in your journal"), pane.lines)
        val imports = statusPaneCopy(ready(), now, ny, importsNeedYou = true)!!
        assertEquals("imports need you", imports.lead)
        assertEquals(listOf("open import to see why"), imports.lines)
        val held = statusPaneCopy(ready(calendarHeldForJournal = true), now, ny)!!
        assertEquals("journal needs an update", held.lead)
    }

    @Test
    fun aJournalThatHasTakenNothingInIsOnlyConnected() {
        val now = at(2026, 10, 25, 15, 0)
        val connected = phoneText("android.source.connected")
        val nothingWaiting = phoneText("android.status.nothing.waiting.sync")
        val fresh = ready(journalTookIn = false)
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(fresh, now, ny))
        val pane = statusPaneCopy(fresh, now, ny)!!
        assertEquals(connected, pane.lead)
        assertEquals(listOf(nothingWaiting), pane.lines)

        val refused = ready(journalTookIn = true).copy(hasRefusedItem = true)
        val quiet = statusPaneCopy(refused, now, ny)!!
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(refused, now, ny))
        assertEquals(connected, quiet.lead)
        assertEquals(listOf(nothingWaiting), quiet.lines)
        assertEquals(TileDotMark.DISC, statusPillMark(StatusPillKind.CONNECTED, holdsBack = refused.holdsBack))

        // unknownPresent outranks hasRefusedItem; holdsBack outranks both.
        val unknownAndRefused = refused.copy(unknownPresent = true)
        val unknownPane = statusPaneCopy(unknownAndRefused, now, ny)!!
        assertEquals(nothingWaiting, unknownPane.lead)
        assertTrue(unknownPane.lines.isEmpty())
        assertEquals(TileDotMark.DISC, statusPillMark(StatusPillKind.CONNECTED, holdsBack = unknownAndRefused.holdsBack))

        val heldAndRefused = unknownAndRefused.copy(holdsBack = true)
        val heldRefusedPane = statusPaneCopy(heldAndRefused, now, ny)!!
        assertEquals(connected, heldRefusedPane.lead)
        assertTrue(heldRefusedPane.lines.isEmpty())
        assertEquals(TileDotMark.RING, statusPillMark(StatusPillKind.CONNECTED, holdsBack = heldAndRefused.holdsBack))

        assertEquals(phoneText("android.status.all.caught.up"), statusPaneCopy(refused.copy(hasRefusedItem = false), now, ny)!!.lead)

        // Something kept here that can't go yet leaves only the connection to say, before or after the first delivery.
        for (tookIn in listOf(false, true)) {
            for (unknown in listOf(false, true)) {
                val holding = ready(journalTookIn = tookIn, unknownPresent = unknown).copy(holdsBack = true)
                assertEquals(StatusPillKind.CONNECTED, statusPillKind(holding, now, ny))
                val held = statusPaneCopy(holding, now, ny)!!
                assertEquals(connected, held.lead)
                assertTrue(held.lines.isEmpty())
            }
        }

        // What needs the owner, or an update, still comes first.
        val both = fresh.copy(holdsBack = true)
        assertEquals(phoneText("android.status.imports.need"), statusPaneCopy(both, now, ny, importsNeedYou = true)!!.lead)
        assertEquals(
            phoneText("android.status.journal.needs.update"),
            statusPaneCopy(both.copy(calendarHeldForJournal = true), now, ny)!!.lead,
        )
    }

    @Test
    fun journalVersionDisplayTextFormatsExpectedCopy() {
        assertEquals("unknown", journalVersionDisplayText(null))
        assertEquals(
            "unknown",
            journalVersionDisplayText(
                app.solstone.core.pl.JournalVersionReading(
                    version = "0.9.1",
                    freshness = app.solstone.core.pl.JournalVersionFreshness.NEVER_OBSERVED,
                ),
            ),
        )
        assertEquals(
            "0.9.1 (last known)",
            journalVersionDisplayText(
                app.solstone.core.pl.JournalVersionReading(
                    version = "0.9.1",
                    freshness = app.solstone.core.pl.JournalVersionFreshness.LAST_KNOWN,
                ),
            ),
        )
        assertEquals(
            "0.9.1",
            journalVersionDisplayText(
                app.solstone.core.pl.JournalVersionReading(
                    version = "0.9.1",
                    freshness = app.solstone.core.pl.JournalVersionFreshness.CURRENT,
                ),
            ),
        )
    }

    @Test
    fun importReviewAndAttentionPillAndPanePrecedenceWhenNothingIsWaiting() {
        val now = at(2026, 11, 22, 12, 0)
        val reviewOnly = ready().copy(importReviewCount = 1)
        assertEquals(StatusPillKind.IMPORT_REVIEW, statusPillKind(reviewOnly, now, ny))
        assertEquals("1 ready to review", statusPillText(reviewOnly, now, ny))
        val reviewPane = statusPaneCopy(reviewOnly, now, ny)!!
        assertEquals("1 import ready to review", reviewPane.lead)
        assertEquals(listOf("open import to review and start."), reviewPane.lines)

        val multiReview = ready().copy(importReviewCount = 3)
        assertEquals("3 ready to review", statusPillText(multiReview, now, ny))
        assertEquals("3 imports ready to review", statusPaneCopy(multiReview, now, ny)!!.lead)

        // needs attention wins over ready to review: non-green connected, no fault text rollup in pill.
        val both = ready().copy(importReviewCount = 2, importsNeedAttention = true)
        assertEquals(StatusPillKind.IMPORT_ATTENTION, statusPillKind(both, now, ny))
        assertEquals("connected", statusPillText(both, now, ny))
        val attentionPane = statusPaneCopy(both, now, ny)!!
        assertEquals("imports need you", attentionPane.lead)
        assertEquals(listOf("open import to see why"), attentionPane.lines)

        // pendingCount > 0 still wins over both import review and import attention.
        val waiting = both.copy(pendingCount = 2, hasContentPending = true)
        assertEquals(StatusPillKind.WAITING, statusPillKind(waiting, now, ny))
        assertEquals("2 waiting", statusPillText(waiting, now, ny))
        val syncing = waiting.copy(activelyTransferring = true)
        assertEquals(StatusPillKind.SYNCING, statusPillKind(syncing, now, ny))
        assertEquals("2 syncing", statusPillText(syncing, now, ny))

        // Support copy clears import states back to connected.
        assertEquals("connected", supportOf(both.clearedForSupport()))
    }

    @Test
    fun importsHeldForJournalKeepsPillConnectedAndAvoidsCaughtUpLie() {
        val now = at(2026, 11, 22, 12, 0)
        val held = ready().copy(importsHeldForJournal = true)
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(held, now, ny))
        val pane = statusPaneCopy(held, now, ny)!!
        assertEquals(phoneText("android.status.journal.needs.update"), pane.lead)
        assertTrue(phoneText("android.import.imports.wait.until.journal.updated") in pane.lines)
        assertFalse(phoneText("android.status.all.caught.up") == pane.lead)
        assertFalse(phoneText("android.status.everything.journal") in pane.lines)

        // Pane parameter path (from PhoneStatusPane reading ImportRecentState.JOURNAL_TOO_OLD) behaves identically.
        val fromParam = statusPaneCopy(ready(), now, ny, importsHeldForJournal = true)!!
        assertEquals(phoneText("android.status.journal.needs.update"), fromParam.lead)
        assertTrue(phoneText("android.import.imports.wait.until.journal.updated") in fromParam.lines)

        // Support copy clears the hold back to all caught up.
        val cleared = statusPaneCopy(held.clearedForSupport(), now, ny)!!
        assertEquals(phoneText("android.status.all.caught.up"), cleared.lead)
    }

    @Test
    fun activeSyncingCalmWaitingLingerAndRecoveryUncountedInvariants() {
        val now = at(2026, 12, 14, 12, 0)

        // 1. Calm WAITING (pending > 0, not actively transferring): non-pulsing, shows count + waiting + connected.
        val calmWaiting = ready(pendingCount = 3)
        assertEquals(StatusPillKind.WAITING, statusPillKind(calmWaiting, now, ny))
        assertFalse(statusPillPulses(StatusPillKind.WAITING))
        val calmCopy = statusPaneCopy(calmWaiting, now, ny)!!
        assertTrue(calmCopy.count)
        assertFalse(calmCopy.pulsingSyncLine)
        assertNull(calmCopy.lead)
        assertEquals(listOf(STATUS_WAITING_TO_SYNC_LEAD, phoneText("android.source.connected")), calmCopy.lines)

        // 2. Active SYNCING (pending > 0, activelyTransferring, even with audioAwaitingCustody):
        // pulsing, shows count + syncing, never emits contradictory waiting/on-this-device lines.
        val activeSync = ready(pendingCount = 3, audioAwaitingCustody = true).copy(activelyTransferring = true)
        assertEquals(StatusPillKind.SYNCING, statusPillKind(activeSync, now, ny))
        assertTrue(statusPillPulses(StatusPillKind.SYNCING))
        val syncCopy = statusPaneCopy(activeSync, now, ny)!!
        assertTrue(syncCopy.count)
        assertTrue(syncCopy.pulsingSyncLine)
        assertFalse(STATUS_WAITING_TO_SYNC_LEAD in syncCopy.lines)
        assertFalse(STATUS_ON_THIS_DEVICE in syncCopy.lines)

        // 3. Post-drain linger (pending == 0, syncingLingers): pulsing, count = false, no "0".
        val linger = ready(pendingCount = 0).copy(syncingLingers = true)
        assertEquals(StatusPillKind.SYNCING, statusPillKind(linger, now, ny))
        assertFalse(statusPillText(linger, now, ny).contains("0"))
        val lingerCopy = statusPaneCopy(linger, now, ny)!!
        assertFalse(lingerCopy.count)
        assertTrue(lingerCopy.pulsingSyncLine)
        assertEquals(phoneText("android.status.syncing.journal"), lingerCopy.lead)

        // 4. !recoveryCompleted and audioAwaitingCustody with pending == 0: WAITING, count = false, waiting once.
        for (model in listOf(ready(recoveryCompleted = false), ready(audioAwaitingCustody = true))) {
            assertEquals(StatusPillKind.WAITING, statusPillKind(model, now, ny))
            assertFalse(statusPillText(model, now, ny).contains("0"))
            val copy = statusPaneCopy(model, now, ny)!!
            assertFalse(copy.count)
            assertFalse(copy.pulsingSyncLine)
            assertEquals(STATUS_WAITING_TO_SYNC_LEAD, copy.lead)
            assertEquals(listOf(STATUS_ON_THIS_DEVICE), copy.lines)
        }

        // 5. Widget inherits WAITING vs SYNCING when keptCurrent and keeps link-free fallback when off.
        val widgetWaiting = renderPhoneObserverWidget(null, calmWaiting, PhoneWidgetStartOutcome.None, keptCurrent = true)
        val widgetSyncing = renderPhoneObserverWidget(null, activeSync.copy(audioAwaitingCustody = false), PhoneWidgetStartOutcome.None, keptCurrent = true)
        val widgetCold = renderPhoneObserverWidget(null, calmWaiting, PhoneWidgetStartOutcome.None, keptCurrent = false)
        assertEquals(statusPillText(calmWaiting), widgetWaiting.syncText)
        assertEquals(statusPillText(activeSync.copy(audioAwaitingCustody = false)), widgetSyncing.syncText)
        assertNull(widgetCold.syncText)

        // 6. Glow and import row labels.
        assertEquals(R.drawable.phone_catalog_sparkles, sourceGlyph("glow"))
        assertEquals(phoneText("android.glow.settings.title"), sourceLabel("glow"))
        assertEquals(phoneText("android.setup.import"), sourceLabel("import"))
    }

    @Test
    fun offlineStatusOffersPairAgainOnlyWhenNetworkPresentAndJournalSilent() {
        val offlineZeroWithNetwork = ready(online = false, pendingCount = 0).copy(networkPresent = true)
        val paneZero = statusPaneCopy(offlineZeroWithNetwork)!!
        assertFalse(paneZero.count)
        assertEquals(STATUS_CANT_REACH_JOURNAL, paneZero.lead)
        assertTrue(OFFLINE_PAIR_AGAIN_DETAIL in paneZero.lines)
        assertTrue(paneZero.pairAgain)

        val offlinePendingWithNetwork = ready(online = false, pendingCount = 3).copy(networkPresent = true)
        val panePending = statusPaneCopy(offlinePendingWithNetwork)!!
        assertTrue(panePending.count)
        assertNull(panePending.lead)
        assertEquals(
            listOf(STATUS_ON_THIS_DEVICE, STATUS_CANT_REACH_JOURNAL, OFFLINE_PAIR_AGAIN_DETAIL),
            panePending.lines,
        )
        assertTrue(panePending.pairAgain)

        // Airplane mode (no network) omits pair again and address-drift guidance, and omits bare 0 at zero pending.
        val airplaneZero = statusPaneCopy(ready(online = false, pendingCount = 0).copy(networkPresent = false))!!
        assertFalse(airplaneZero.count)
        assertEquals(STATUS_CANT_REACH_JOURNAL, airplaneZero.lead)
        assertFalse(OFFLINE_PAIR_AGAIN_DETAIL in airplaneZero.lines)
        assertFalse(airplaneZero.pairAgain)

        val airplanePending = statusPaneCopy(ready(online = false, pendingCount = 2).copy(networkPresent = false))!!
        assertTrue(airplanePending.count)
        assertFalse(airplanePending.pairAgain)
        assertFalse(OFFLINE_PAIR_AGAIN_DETAIL in airplanePending.lines)

        // Connecting window, cold redraw, answered-leg probe, and awaiting mark confirmation all suppress offline pair again.
        assertFalse(statusPaneCopy(offlineZeroWithNetwork.copy(connecting = true))!!.pairAgain)
        assertFalse(statusPaneCopy(offlineZeroWithNetwork.copy(connectivityKnown = false))!!.pairAgain)
        assertFalse(statusPaneCopy(offlineZeroWithNetwork.copy(journalAnswered = true))!!.pairAgain)
        assertFalse(statusPaneCopy(offlineZeroWithNetwork.copy(awaitingMarkConfirmation = true))!!.pairAgain)
    }

    private val ny: ZoneId = ZoneId.of("America/New_York")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ny).toInstant().toEpochMilli()

    private fun ready(
        unknownPresent: Boolean = false,
        audioAwaitingCustody: Boolean = false,
        recoveryCompleted: Boolean = true,
        pendingCount: Int = 0,
        awaitingMarkConfirmation: Boolean = false,
        online: Boolean = true,
        paired: Boolean = true,
        calendarHeldForJournal: Boolean = false,
        journalTookIn: Boolean = true,
    ) = PhoneStatusModel(
        paired = paired,
        online = online,
        pendingCount = pendingCount,
        hasContentPending = pendingCount > 0,
        awaitingMarkConfirmation = awaitingMarkConfirmation,
        recoveryCompleted = recoveryCompleted,
        audioAwaitingCustody = audioAwaitingCustody,
        unknownPresent = unknownPresent,
        calendarHeldForJournal = calendarHeldForJournal,
        journalTookIn = journalTookIn,
    )

    private fun supportOf(model: PhoneStatusModel): String =
        supportState(PhoneDefaultDetailStatus.Paired(PhoneStatusSnapshot(model, emptyList())))

    @Test
    fun withAdmissionCoversActiveOfflineAndInactiveWithVersion() {
        val base = ready(paired = false, online = false).copy(journalAnswered = false, networkPresent = true)
        assertSame(base, base.withAdmission(active = false, pairedOffline = false))

        val reading = JournalVersionReading("2.0.112", JournalVersionFreshness.CURRENT)
        val active = base.withAdmission(active = true, journalVersion = reading)
        assertTrue(active.paired && active.online && active.connectivityKnown && active.journalAnswered)
        assertEquals(reading, active.journalVersion)

        val offline = base.withAdmission(active = false, journalVersion = reading.copy(freshness = JournalVersionFreshness.LAST_KNOWN), pairedOffline = true)
        assertTrue(offline.paired && !offline.online && !offline.connecting && offline.connectivityKnown && offline.journalAnswered)
        assertEquals(StatusPillKind.OFFLINE, statusPillKind(offline))
        assertFalse(statusPaneCopy(offline)!!.pairAgain)
        assertEquals("2.0.112", offline.journalVersion?.version)

        // Nothing has read the link or the waiting count yet, so neither is claimed.
        val cold = base.copy(connectivityKnown = false).withAdmission(active = false, pairedOffline = true)
        assertTrue(cold.paired)
        assertEquals(StatusPillKind.CONNECTING, statusPillKind(cold))
        assertEquals(STATUS_CONNECTING, statusPillText(cold))
    }

    @Test
    fun aPairingTheOwnerHasToFinishNeverReadsAsOfflineOrRefused() {
        val unpaired = ready(paired = false, online = false, pendingCount = 2).copy(networkPresent = true)

        val mark = unpaired.withPairingToFinish(waitingForMark = true)
        assertEquals("confirm the mark · 2 waiting", statusPillText(mark))
        val markPane = statusPaneCopy(mark)!!
        assertTrue(markPane.confirm)
        assertFalse(markPane.pairAgain || markPane.finishPairing)

        for (read in listOf(true, false)) {
            val stopped = unpaired.copy(connectivityKnown = read).withPairingToFinish(waitingForMark = false)
            assertEquals(StatusPillKind.PAIRING_UNFINISHED, statusPillKind(stopped))
            assertEquals(phoneText("android.pairing.approval.unfinished"), statusPillText(stopped))
            assertEquals(phoneText("android.pairing.approval.unfinished"), linkFreeStatusLine(stopped))
            val pane = statusPaneCopy(stopped)!!
            assertTrue(pane.finishPairing)
            assertFalse(pane.pairAgain || pane.confirm)
            assertTrue(phoneText("android.pairing.approval.pending") in pane.lines)
        }
    }

    @Test
    fun coldRedrawKeepsMarkConfirmationAndSuppressesLeakedCounts() {
        val now = at(2026, 12, 20, 12, 0)
        val coldMark = ready(online = false, awaitingMarkConfirmation = true, pendingCount = 3)
            .copy(connectivityKnown = false)
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(coldMark, now, ny))
        assertEquals(phoneText("android.status.confirm.mark"), statusPillText(coldMark, now, ny))
        val markPane = statusPaneCopy(coldMark, now, ny)!!
        assertFalse(markPane.count)
        assertTrue(markPane.confirm)
        assertEquals(phoneText("android.status.waiting.confirm.journal.s.mark"), markPane.lead)

        val coldPending = ready(online = false, pendingCount = 4).copy(connectivityKnown = false)
        assertEquals(StatusPillKind.CONNECTING, statusPillKind(coldPending, now, ny))
        val pendingPane = statusPaneCopy(coldPending, now, ny)!!
        assertFalse(pendingPane.count)
        assertEquals(STATUS_CONNECTING, pendingPane.lead)
    }

    @Test
    fun unknownPendingCountWithoutKnownBacklogShowsUnavailableInsteadOfWaiting() {
        val now = at(2026, 12, 20, 12, 0)
        val unknownZero = ready(pendingCount = 0).copy(pendingCountKnown = false)
        assertEquals(StatusPillKind.UNAVAILABLE, statusPillKind(unknownZero, now, ny))
        assertEquals(STATUS_UNAVAILABLE, statusPillText(unknownZero, now, ny))
        val zeroPane = statusPaneCopy(unknownZero, now, ny)!!
        assertFalse(zeroPane.count)
        assertEquals(STATUS_UNAVAILABLE, zeroPane.lead)
        assertTrue(zeroPane.lines.isEmpty())

        val unknownWithBacklog = ready(pendingCount = 2).copy(pendingCountKnown = false)
        assertEquals(StatusPillKind.WAITING, statusPillKind(unknownWithBacklog, now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(unknownWithBacklog, now, ny))
        val backlogPane = statusPaneCopy(unknownWithBacklog, now, ny)!!
        assertFalse(backlogPane.count)
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, backlogPane.lead)
        assertEquals(listOf(STATUS_ON_THIS_DEVICE), backlogPane.lines)
    }

    @Test
    fun applyStatusOverlayProjectsAdmissionUnfinishedReviewsAndPreservesUnreadableSwitches() {
        val baseUnpaired = ready(paired = false, online = false, pendingCount = 2).copy(
            journalAnswered = false,
            networkPresent = true,
            importReviewCount = 1,
        )
        val version = JournalVersionReading("2.1.0", JournalVersionFreshness.CURRENT)

        // Active admission + higher merged review count.
        val active = baseUnpaired.applyStatusOverlay(
            PhoneStatusOverlay(
                admissionActive = true,
                journalVersion = version,
                mergedImportReviewCount = 4,
            ),
        )
        assertTrue(active.paired && active.online && active.connectivityKnown && active.journalAnswered)
        assertEquals(version, active.journalVersion)
        assertEquals(4, active.importReviewCount)

        // Lower merged review count never decreases an existing count.
        val keptHigher = active.applyStatusOverlay(
            PhoneStatusOverlay(
                admissionActive = true,
                journalVersion = version,
                mergedImportReviewCount = 2,
            ),
        )
        assertEquals(4, keptHigher.importReviewCount)

        // Paired offline admission promotes reviews without clobbering offline status.
        val offline = baseUnpaired.applyStatusOverlay(
            PhoneStatusOverlay(
                admissionPairedOffline = true,
                journalVersion = version.copy(freshness = JournalVersionFreshness.LAST_KNOWN),
                mergedImportReviewCount = 3,
            ),
        )
        assertTrue(offline.paired && !offline.online && !offline.connecting)
        assertEquals(3, offline.importReviewCount)

        // Unfinished pairing on unpaired base maps cleanly to AWAITING_MARK_CONFIRMATION / PAIRING_UNFINISHED.
        val awaitingMark = baseUnpaired.applyStatusOverlay(
            PhoneStatusOverlay(
                pairingToFinish = true,
                waitingForMark = true,
                mergedImportReviewCount = 5,
            ),
        )
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(awaitingMark))
        assertEquals(1, awaitingMark.importReviewCount)

        val unfinished = baseUnpaired.applyStatusOverlay(
            PhoneStatusOverlay(
                pairingToFinish = true,
                waitingForMark = false,
                mergedImportReviewCount = 5,
            ),
        )
        assertEquals(StatusPillKind.PAIRING_UNFINISHED, statusPillKind(unfinished))
        assertEquals(1, unfinished.importReviewCount)

        // Contradictory admission + pairingToFinish keeps admission (never overwrites admitted pairing).
        val admittedWins = baseUnpaired.applyStatusOverlay(
            PhoneStatusOverlay(
                admissionActive = true,
                pairingToFinish = true,
                waitingForMark = true,
                mergedImportReviewCount = 3,
            ),
        )
        assertTrue(admittedWins.paired && admittedWins.online)
        assertFalse(admittedWins.awaitingMarkConfirmation || admittedWins.pairingUnfinished)
        assertEquals(3, admittedWins.importReviewCount)

        // Already legacy-paired status is never overwritten by pairingToFinish.
        val legacyPaired = ready(paired = true, online = true, pendingCount = 0)
        val legacyPreserved = legacyPaired.applyStatusOverlay(
            PhoneStatusOverlay(
                pairingToFinish = true,
                waitingForMark = true,
                mergedImportReviewCount = 2,
            ),
        )
        assertTrue(legacyPreserved.paired && legacyPreserved.online)
        assertFalse(legacyPreserved.awaitingMarkConfirmation || legacyPreserved.pairingUnfinished)
        assertEquals(2, legacyPreserved.importReviewCount)

        // Unpaired, refused, and awaiting-mark models do not promote mergedImportReviewCount.
        assertEquals(1, baseUnpaired.applyStatusOverlay(PhoneStatusOverlay(mergedImportReviewCount = 9)).importReviewCount)
        val refused = ready(paired = true, online = false).copy(refused = true, importReviewCount = 1)
        assertEquals(1, refused.applyStatusOverlay(PhoneStatusOverlay(mergedImportReviewCount = 9)).importReviewCount)
        val markWaiting = ready(paired = true, online = true, awaitingMarkConfirmation = true).copy(importReviewCount = 1)
        assertEquals(1, markWaiting.applyStatusOverlay(PhoneStatusOverlay(mergedImportReviewCount = 9)).importReviewCount)

        // unreadableSwitches survives every overlay branch and keeps SWITCHES_UNREADABLE precedence.
        val unreadable = app.solstone.observer.harness.WishStoreState.Unreadable(
            app.solstone.observer.harness.WishStoreReadFailureKind.IO_ERROR,
            "IOException",
        )
        val overlaidUnreadable = baseUnpaired.copy(unreadableSwitches = unreadable).applyStatusOverlay(
            PhoneStatusOverlay(admissionActive = true, mergedImportReviewCount = 5),
        )
        assertEquals(unreadable, overlaidUnreadable.unreadableSwitches)
        assertEquals(StatusPillKind.SWITCHES_UNREADABLE, statusPillKind(overlaidUnreadable))
    }
}
