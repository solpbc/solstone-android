// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.pl.JournalVersionFreshness
import app.solstone.core.pl.JournalVersionReading
import app.solstone.core.spool.GAP_HEADLINE
import app.solstone.core.spool.GAP_TODAY
import app.solstone.core.spool.GAP_UNDATED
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
    fun pillOrderPutsWaitingAheadOfEitherNotice() {
        val now = at(2026, 10, 25, 15, 0)
        val gap = ready(
            losses = listOf(loss("a", now, now)),
            unknownPresent = true,
            unknownUnseen = true,
            gateOpen = true,
        )
        assertEquals("on this device", statusPillText(gap.copy(paired = false), now, ny))
        assertEquals(StatusPillKind.NOT_PAIRED, statusPillKind(gap.copy(paired = false), now, ny))
        assertEquals("offline · 0 waiting", statusPillText(gap.copy(online = false), now, ny))
        assertEquals(StatusPillKind.OFFLINE, statusPillKind(gap.copy(online = false), now, ny))
        assertEquals("confirm the mark", statusPillText(gap.copy(awaitingMarkConfirmation = true), now, ny))
        assertEquals(
            "confirm the mark · 2 waiting",
            statusPillText(gap.copy(awaitingMarkConfirmation = true, pendingCount = 2, hasContentPending = true), now, ny),
        )
        assertEquals(StatusPillKind.AWAITING_MARK_CONFIRMATION, statusPillKind(gap.copy(awaitingMarkConfirmation = true), now, ny))
        assertEquals("4 waiting", statusPillText(gap.copy(pendingCount = 4, hasContentPending = true), now, ny))
        assertEquals(StatusPillKind.WAITING, statusPillKind(gap.copy(pendingCount = 4, hasContentPending = true), now, ny))
        assertEquals("4 syncing", statusPillText(gap.copy(pendingCount = 4, hasContentPending = true, activelyTransferring = true), now, ny))
        assertEquals(StatusPillKind.SYNCING, statusPillKind(gap.copy(pendingCount = 4, hasContentPending = true, activelyTransferring = true), now, ny))
        assertEquals("syncing", statusPillText(gap.copy(pendingCount = 0, syncingLingers = true), now, ny))
        assertEquals(StatusPillKind.SYNCING, statusPillKind(gap.copy(pendingCount = 0, syncingLingers = true), now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(gap.copy(audioAwaitingCustody = true), now, ny))
        assertEquals(StatusPillKind.WAITING, statusPillKind(gap.copy(audioAwaitingCustody = true), now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(gap.copy(recoveryCompleted = false), now, ny))
        assertEquals(StatusPillKind.WAITING, statusPillKind(gap.copy(recoveryCompleted = false), now, ny))
        assertEquals(STATUS_UNKNOWN_RECOVERY_LEAD, statusPillText(gap, now, ny))
        assertEquals(StatusPillKind.NOTICE, statusPillKind(gap, now, ny))
        val gapOnly = gap.copy(unknownUnseen = false, unseenUnknownKeys = emptyList())
        assertEquals(GAP_HEADLINE, statusPillText(gapOnly, now, ny))
        assertEquals(StatusPillKind.NOTICE, statusPillKind(gapOnly, now, ny))
        assertEquals("connected", statusPillText(ready(gateOpen = true), now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(ready(gateOpen = true), now, ny))
    }

    @Test
    fun aClosedGateShowsNeitherNotice() {
        val now = at(2026, 10, 25, 15, 0)
        val closed = ready(
            losses = listOf(loss("a", now, now)),
            unknownPresent = true,
            unknownUnseen = true,
            gateOpen = false,
        )
        assertEquals("connected", statusPillText(closed, now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(closed, now, ny))
        assertNull(gapDaySentence(closed, now, ny))
        assertEquals(emptyList(), audioCustodyLines(closed, now, ny))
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
    fun custodyStillWaitsAndTheGapStaysInTheLines() {
        val now = at(2026, 10, 25, 15, 0)
        val custody = ready(audioAwaitingCustody = true)
        assertEquals(StatusPillKind.WAITING, statusPillKind(custody, now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(custody, now, ny))
        assertEquals(
            listOf(STATUS_WAITING_TO_SYNC_LEAD, STATUS_ON_THIS_DEVICE),
            audioCustodyLines(custody, now, ny),
        )

        val both = ready(losses = listOf(loss("a", now, now)), gateOpen = true, audioAwaitingCustody = true)
        assertEquals(StatusPillKind.WAITING, statusPillKind(both, now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(both, now, ny))
        assertEquals(
            listOf(GAP_HEADLINE, GAP_TODAY, STATUS_WAITING_TO_SYNC_LEAD, STATUS_ON_THIS_DEVICE),
            audioCustodyLines(both, now, ny),
        )

        val recovering = ready(recoveryCompleted = false, losses = listOf(loss("a", now, now)), gateOpen = true)
        assertEquals(StatusPillKind.WAITING, statusPillKind(recovering, now, ny))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, statusPillText(recovering, now, ny))
        assertEquals(listOf(GAP_HEADLINE, GAP_TODAY), audioCustodyLines(recovering, now, ny))
    }

    @Test
    fun calendarHeldLeavesThePillConnectedBesideTheGap() {
        val now = at(2026, 10, 25, 15, 0)
        val held = ready(
            losses = listOf(loss("a", now, now)),
            gateOpen = true,
            calendarHeldForJournal = true,
        )
        assertEquals("connected", statusPillText(held, now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(held, now, ny))
        val pane = statusPaneCopy(held, now, ny)!!
        assertEquals("journal needs an update", pane.lead)
        assertTrue(GAP_HEADLINE in pane.lines)
        assertTrue(GAP_TODAY in pane.lines)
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
    fun dayLineFollowsTheClockWithoutPublish() {
        val found = at(2026, 10, 25, 15, 0)
        val model = ready(losses = listOf(loss("a", found, found)), gateOpen = true)
        assertEquals(GAP_HEADLINE, statusPillText(model, found, ny))
        assertEquals(GAP_TODAY, gapDaySentence(model, found, ny))
        val later = at(2026, 11, 2, 15, 0)
        assertEquals("connected", statusPillText(model, later, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(model, later, ny))
        assertNull(gapDaySentence(model, later, ny))
    }

    @Test
    fun captureNineDaysBeforeALossFoundTodayIsUndated() {
        val found = at(2026, 10, 25, 15, 0)
        val captured = at(2026, 10, 16, 15, 0)
        val model = ready(losses = listOf(loss("a", captured, found)), gateOpen = true)
        assertEquals(GAP_UNDATED, gapDaySentence(model, found, ny))
        assertEquals(GAP_HEADLINE, statusPillText(model, found, ny))
    }

    @Test
    fun unseenLossOutsideTheWindowDoesNotChangeTheLine() {
        val now = at(2026, 10, 25, 15, 0)
        val outside = at(2026, 10, 17, 15, 0)
        val onlyOutside = ready(losses = listOf(loss("old", outside, outside)), gateOpen = true)
        assertNull(gapDaySentence(onlyOutside, now, ny))
        assertEquals("connected", statusPillText(onlyOutside, now, ny))
        val both = ready(
            losses = listOf(loss("today", now, now), loss("old", now, outside)),
            gateOpen = true,
        )
        assertEquals(GAP_TODAY, gapDaySentence(both, now, ny))
    }

    @Test
    fun daylightSavingBoundaryStaysInsideTheSevenDateWindow() {
        val found = at(2026, 11, 1, 0, 30)
        val now = at(2026, 11, 7, 0, 30)
        val model = ready(losses = listOf(loss("dst", found, found)), gateOpen = true)
        assertEquals(GAP_HEADLINE, statusPillText(model, now, ny))
        assertEquals("some of what you shared on sunday didn't reach it.", gapDaySentence(model, now, ny))
        assertEquals(at(2026, 11, 8, 0, 0), gapAlarmAt(model, now, ny))
    }

    @Test
    fun supportCopyDropsTheGapAndKeepsTheConnectionWords() {
        val now = at(2026, 10, 25, 15, 0)
        val gap = ready(
            losses = listOf(loss("a", now, now)),
            unknownPresent = true,
            unknownUnseen = true,
            gateOpen = true,
            audioAwaitingCustody = true,
            pendingCount = 3,
            awaitingMarkConfirmation = true,
        )
        val cleared = gap.clearedForSupport()
        assertEquals(gap.audioAwaitingCustody, cleared.audioAwaitingCustody)
        assertEquals(gap.recoveryCompleted, cleared.recoveryCompleted)
        assertEquals(gap.pendingCount, cleared.pendingCount)
        assertEquals(gap.awaitingMarkConfirmation, cleared.awaitingMarkConfirmation)
        assertTrue(cleared.gapLosses.isEmpty())
        assertFalse(cleared.unknownPresent)
        assertFalse(cleared.unknownUnseen)
        assertFalse(cleared.gateOpen)
        assertEquals("confirm the mark · 3 waiting", supportOf(cleared))
        assertEquals(
            "connected",
            supportOf(
                ready(
                    losses = listOf(loss("a", now, now)),
                    unknownPresent = true,
                    unknownUnseen = true,
                    gateOpen = true,
                ).clearedForSupport(),
            ),
        )
        assertEquals("offline · 2 waiting", supportOf(ready(online = false, pendingCount = 2).clearedForSupport()))
        assertEquals("not paired", supportState(PhoneDefaultDetailStatus.Unpaired()))
        assertEquals("4 waiting", supportOf(ready(pendingCount = 4).clearedForSupport()))
        assertEquals("4 syncing", supportOf(ready(pendingCount = 4).copy(activelyTransferring = true).clearedForSupport()))
        assertEquals("confirm the mark", supportOf(ready(awaitingMarkConfirmation = true).clearedForSupport()))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, supportOf(ready(audioAwaitingCustody = true).clearedForSupport()))
        assertEquals(STATUS_WAITING_TO_SYNC_LEAD, supportOf(ready(recoveryCompleted = false).clearedForSupport()))
        val reported = supportOf(cleared)
        assertFalse(reported.contains(GAP_HEADLINE))
        assertFalse(reported.contains(STATUS_UNKNOWN_RECOVERY_LEAD))
    }

    @Test
    fun oneAlarmUsesTheEarliestWindowEndAndCancelsOtherwise() {
        val now = at(2026, 10, 25, 15, 0)
        val earlier = at(2026, 10, 23, 9, 0)
        val model = ready(
            losses = listOf(loss("late", now, now), loss("early", earlier, earlier)),
            gateOpen = true,
        )
        val scheduled = mutableListOf<Long?>()
        syncGapAlarm(GapWindowScheduler { scheduled += it }, model, now, ny)
        assertEquals(at(2026, 10, 30, 0, 0), scheduled.single())
        syncGapAlarm(GapWindowScheduler { scheduled += it }, model.copy(gapLosses = model.gapLosses.map { it.copy(seen = true) }), now, ny)
        syncGapAlarm(GapWindowScheduler { scheduled += it }, model.copy(calendarHeldForJournal = true), now, ny)
        syncGapAlarm(GapWindowScheduler { scheduled += it }, ready(), now, ny)
        assertEquals(listOf(at(2026, 10, 30, 0, 0), null, null, null), scheduled)
    }

    @Test
    fun nothingWaitingAndAnUnseenGapReplacesAllCaughtUp() {
        val now = at(2026, 10, 25, 15, 0)
        val pane = statusPaneCopy(ready(losses = listOf(loss("a", now, now)), gateOpen = true), now, ny)!!
        assertEquals(GAP_HEADLINE, pane.lead)
        assertEquals(listOf(GAP_TODAY, "connected"), pane.lines)
        assertFalse("all caught up" in pane.lines || pane.lead == "all caught up")
        assertFalse("everything is in your journal" in pane.lines)
    }

    @Test
    fun seenUnknownNoticeEndsWithoutAssertingDeliveryAndANewItemShowsAgain() {
        val seen = ready(unknownPresent = true, unknownUnseen = false, gateOpen = true)
        assertTrue(audioCustodyLines(seen).isEmpty())
        val pane = statusPaneCopy(seen)!!
        assertFalse(pane.lead == STATUS_UNKNOWN_RECOVERY_LEAD)
        assertFalse(pane.lines.contains(STATUS_UNKNOWN_RECOVERY_LEAD))
        assertFalse(pane.lines.contains("everything is in your journal"))
        val new = seen.copy(unknownUnseen = true, unseenUnknownKeys = listOf("new"))
        assertEquals(STATUS_UNKNOWN_RECOVERY_LEAD, statusPaneCopy(new)!!.lead)
        assertEquals(STATUS_UNKNOWN_RECOVERY_LEAD, audioCustodyLines(new).first())
    }

    @Test
    fun caughtUpCopyIsUnchangedWhenNothingIsUnseen() {
        val now = at(2026, 10, 25, 15, 0)
        val pane = statusPaneCopy(ready(gateOpen = true), now, ny)!!
        assertEquals("all caught up", pane.lead)
        assertEquals(listOf("everything is in your journal"), pane.lines)
        val imports = statusPaneCopy(ready(), now, ny, importsNeedYou = true)!!
        assertEquals("imports need you", imports.lead)
        assertEquals(listOf("open import to see why"), imports.lines)
        val held = statusPaneCopy(ready(calendarHeldForJournal = true), now, ny)!!
        assertEquals("journal needs an update", held.lead)
    }

    @Test
    fun aGapRendersBesideACountAndAMarkLine() {
        val now = at(2026, 10, 25, 15, 0)
        val count = statusPaneCopy(
            ready(losses = listOf(loss("a", now, now)), gateOpen = true, pendingCount = 3).copy(activelyTransferring = true),
            now,
            ny,
        )!!
        assertTrue(count.count)
        assertTrue(count.pulsingSyncLine)
        assertNull(count.lead)
        assertTrue("syncing to your journal…" in count.lines)
        assertTrue(GAP_HEADLINE in count.lines)
        assertTrue(GAP_TODAY in count.lines)
        assertFalse("all caught up" in count.lines)
        val marked = statusPaneCopy(
            ready(losses = listOf(loss("a", now, now)), gateOpen = true, awaitingMarkConfirmation = true),
            now,
            ny,
        )!!
        assertEquals("waiting for you to confirm your journal's mark", marked.lead)
        assertTrue(marked.confirm)
        assertTrue(GAP_HEADLINE in marked.lines)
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

        // 7. Waiting + gap/unknown notice never duplicates the "connected" line.
        val gapNow = at(2026, 10, 25, 15, 0)
        val waitingWithGap = ready(
            pendingCount = 2,
            losses = listOf(loss("g1", gapNow, gapNow)),
            gateOpen = true,
        )
        val waitingGapPane = statusPaneCopy(waitingWithGap, gapNow, ny)!!
        assertEquals(1, waitingGapPane.lines.count { it == phoneText("android.source.connected") })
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

    private fun loss(id: String, captured: Long?, found: Long, seen: Boolean = false) =
        PhoneGapLoss(id, captured, found, seen)

    private fun ready(
        losses: List<PhoneGapLoss> = emptyList(),
        unknownPresent: Boolean = false,
        unknownUnseen: Boolean = false,
        gateOpen: Boolean = false,
        audioAwaitingCustody: Boolean = false,
        recoveryCompleted: Boolean = true,
        pendingCount: Int = 0,
        awaitingMarkConfirmation: Boolean = false,
        online: Boolean = true,
        paired: Boolean = true,
        calendarHeldForJournal: Boolean = false,
    ) = PhoneStatusModel(
        paired = paired,
        online = online,
        pendingCount = pendingCount,
        hasContentPending = pendingCount > 0,
        awaitingMarkConfirmation = awaitingMarkConfirmation,
        recoveryCompleted = recoveryCompleted,
        audioAwaitingCustody = audioAwaitingCustody,
        gapLosses = losses,
        unknownPresent = unknownPresent,
        unknownUnseen = unknownUnseen,
        unseenUnknownKeys = if (unknownUnseen) listOf("draft") else emptyList(),
        gateOpen = gateOpen,
        calendarHeldForJournal = calendarHeldForJournal,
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
    fun importsHeldForJournalSuppressesGapHeadlineLikeCalendarHeld() {
        val now = at(2026, 10, 25, 15, 0)
        val held = ready(
            losses = listOf(loss("a", now, now)),
            gateOpen = true,
        ).copy(importsHeldForJournal = true)
        assertEquals(phoneText("android.source.connected"), statusPillText(held, now, ny))
        assertEquals(StatusPillKind.CONNECTED, statusPillKind(held, now, ny))
        val pane = statusPaneCopy(held, now, ny)!!
        assertEquals(phoneText("android.status.journal.needs.update"), pane.lead)
        assertTrue(GAP_HEADLINE in pane.lines)
    }
}
