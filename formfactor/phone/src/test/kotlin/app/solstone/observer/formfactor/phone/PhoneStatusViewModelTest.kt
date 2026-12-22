// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.ClaimedJournalMark
import app.solstone.core.pl.UnknownJournalSighting
import app.solstone.observer.harness.AsyncLoad
import app.solstone.observer.harness.BackgroundRunner
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.MainPoster
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.SourceToggleResult
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesChangeListener
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.SourcesReader
import app.solstone.observer.harness.SourcesSubscription
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PhoneStatusViewModelTest {
    @Test
    fun initialLoadRunsOnceAndFirstResumeDoesNotRefresh() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        val reads = mutableListOf<HarnessBacklogStatus>()
        val viewModel = viewModel(runner, poster) {
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()).also(reads::add)
        }

        assertEquals(1, runner.pendingCount)
        viewModel.onHostResumed()
        assertEquals(1, runner.pendingCount)

        runner.runNext()
        poster.runNext()
        assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertEquals(1, reads.size)

        viewModel.onHostResumed()
        assertEquals(1, runner.pendingCount)
    }

    @Test
    fun aBackgroundStatusReplacesTheCountWithoutReadingAgainOrShowingLoading() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var reads = 0
        val viewModel = viewModel(runner, poster) {
            reads += 1
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 6, emptyList())
        }
        runner.runNext()
        poster.runNext()

        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList()))

        assertEquals(6, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
        runner.runNext()
        poster.runNext()
        assertEquals(1, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
        assertEquals(1, reads)
    }

    // Falsified by a refresh dropping a shown status to loading: the pill left the bar on every
    // return to the app until the read landed.
    @Test
    fun aRefreshKeepsTheShownStatusUntilTheNewReadLands() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var pending = 4
        val viewModel = viewModel(runner, poster) {
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), pending, emptyList())
        }
        runner.runNext()
        poster.runNext()
        viewModel.onHostResumed()

        pending = 1
        viewModel.onHostResumed()
        assertEquals(4, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
        runner.runNext()
        poster.runNext()
        assertEquals(1, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
    }

    @Test
    fun staleSuccessDoesNotPublishAfterNewerRefreshRequest() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        val first = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList())
        val second = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 2, emptyList())
        val results = ArrayDeque<() -> HarnessBacklogStatus>(listOf({ first }, { second }))
        var reads = 0
        val viewModel = viewModel(runner, poster) {
            reads += 1
            results.removeFirst().invoke()
        }

        viewModel.refresh()
        runner.runNext()
        poster.runNext()

        assertIs<LoadState.Loading>(viewModel.statusState)
        assertEquals(1, runner.pendingCount)

        runner.runNext()
        poster.runNext()
        val loaded = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertEquals(2, loaded.value.status.pendingCount)
        assertEquals(2, reads)
    }

    @Test
    fun staleFailureDoesNotPublishAfterNewerRefreshRequest() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        val boom = IllegalStateException("old read failed")
        val second = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 3, emptyList())
        val results = ArrayDeque<() -> HarnessBacklogStatus>(listOf({ throw boom }, { second }))
        var reads = 0
        val viewModel = viewModel(runner, poster) {
            reads += 1
            results.removeFirst().invoke()
        }

        viewModel.refresh()
        runner.runNext()
        poster.runNext()

        assertIs<LoadState.Loading>(viewModel.statusState)
        assertEquals(1, runner.pendingCount)

        runner.runNext()
        poster.runNext()
        val loaded = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertEquals(3, loaded.value.status.pendingCount)
        assertEquals(2, reads)
    }

    @Test
    fun staleSuccessDoesNotPublishAfterNewerFailure() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        val first = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList())
        val newerFailure = IllegalStateException("newer read failed")
        val results = ArrayDeque<() -> HarnessBacklogStatus>(listOf({ first }, { throw newerFailure }))
        var reads = 0
        val viewModel = viewModel(runner, poster) {
            reads += 1
            results.removeFirst().invoke()
        }

        viewModel.refresh()
        runner.runNext()
        poster.runNext()

        assertIs<LoadState.Loading>(viewModel.statusState)
        assertEquals(1, runner.pendingCount)

        runner.runNext()
        poster.runNext()
        val failed = assertIs<LoadState.Failed>(viewModel.statusState)
        assertEquals(newerFailure, failed.error)
        assertEquals(2, reads)
    }

    @Test
    fun repeatedRefreshDuringFlightCollapsesToOneTrailingRead() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var reads = 0
        val viewModel = viewModel(runner, poster) {
            reads += 1
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList())
        }

        viewModel.refresh()
        viewModel.refresh()
        viewModel.refresh()
        assertEquals(1, runner.pendingCount)

        runner.runNext()
        poster.runNext()
        assertEquals(1, runner.pendingCount)

        runner.runNext()
        poster.runNext()
        assertEquals(0, runner.pendingCount)
        assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertEquals(2, reads)
    }

    @Test
    fun publishAndRefreshBothReadAwaitingMarkConfirmation() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var awaiting = true
        val viewModel = viewModel(runner, poster, awaitingMarkConfirmation = { awaiting }) {
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 2, emptyList())
        }
        runner.runNext()
        poster.runNext()
        val initial = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        kotlin.test.assertTrue(initial.value.status.awaitingMarkConfirmation)

        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 3, emptyList()))
        runner.runNext()
        poster.runNext()
        val published = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        kotlin.test.assertTrue(published.value.status.awaitingMarkConfirmation)

        awaiting = false
        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 4, emptyList()))
        runner.runNext()
        poster.runNext()
        val publishedFalse = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        kotlin.test.assertFalse(publishedFalse.value.status.awaitingMarkConfirmation)
    }

    @Test
    fun publishAndRefreshBothReadCustodyAndRecoveryFacts() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var recovering = false
        var custody = true
        var gaps = PhoneGapStatus(
            losses = listOf(PhoneGapLoss("loss", 1L, 1L, false)),
            unknownPresent = true,
            unknownUnseen = true,
            unseenUnknownKeys = listOf("draft/leaf"),
            gateOpen = true,
        )
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { recovering },
            audioAwaitingCustody = { custody },
            gapStatus = { gaps },
        )
        runner.runNext()
        poster.runNext()
        val initial = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertFalse(initial.value.status.recoveryCompleted)
        assertTrue(initial.value.status.audioAwaitingCustody)
        assertEquals(listOf("loss"), initial.value.status.gapLosses.map { it.id })
        assertTrue(initial.value.status.gateOpen)

        recovering = true
        custody = false
        gaps = PhoneGapStatus()
        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 2, emptyList()))
        runner.runNext()
        poster.runNext()
        val published = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertTrue(published.value.status.recoveryCompleted)
        assertFalse(published.value.status.audioAwaitingCustody)
        assertTrue(published.value.status.gapLosses.isEmpty())
        assertFalse(published.value.status.gateOpen)
    }

    @Test
    fun visitMarksExactlyTheDisplayedIdsAndKeepsThemOnThePane() {
        val now = 1_762_000_000_000L
        val zone = ZoneId.of("UTC")
        val shown = PhoneGapLoss("shown", now, now, false)
        val later = PhoneGapLoss("later", now, now, false)
        var gaps = PhoneGapStatus(
            losses = listOf(shown),
            unknownPresent = true,
            unknownUnseen = true,
            unseenUnknownKeys = listOf("draft/leaf"),
            gateOpen = true,
        )
        val marked = mutableListOf<Pair<Set<String>, Set<String>>>()
        var seenCalls = 0
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, keys ->
                marked += ids to keys
                gaps = gaps.copy(
                    losses = gaps.losses.map { loss -> if (loss.id in ids) loss.copy(seen = true) else loss },
                    unseenUnknownKeys = gaps.unseenUnknownKeys.filter { it !in keys },
                    unknownUnseen = gaps.unseenUnknownKeys.any { it !in keys },
                )
                true
            },
            onGapSeen = { seenCalls += 1 },
            zone = zone,
            clock = { now },
        )
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        viewModel.onNow(now)
        runner.runNext()
        poster.runNext()
        assertEquals(1, runner.pendingCount)
        runner.runNext()
        poster.runNext()
        viewModel.onStatusForeground(true)
        assertEquals(listOf(setOf("shown") to setOf("draft/leaf")), marked)
        assertEquals(1, seenCalls)
        val pill = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status
        assertTrue(pill.gapLosses.single { it.id == "shown" }.seen)
        assertFalse(pill.unknownUnseen)
        val pane = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertFalse(pane.gapLosses.single { it.id == "shown" }.seen)
        assertTrue(pane.unknownUnseen)

        gaps = gaps.copy(losses = gaps.losses + later)
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1, marked.size)
        val during = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertFalse(during.gapLosses.single { it.id == "shown" }.seen)
        assertTrue(during.unknownUnseen)
        assertFalse(during.gapLosses.single { it.id == "later" }.seen)

        val stillShowing = phoneStatusContentVisible(
            sheetOpen = false,
            pairingOpen = false,
            splitDrawn = true,
            statusDetailForeground = true,
        )
        assertTrue(stillShowing)
        viewModel.onHostStop(changingConfigurations = true)
        viewModel.onStatusForeground(stillShowing)
        assertEquals(1, marked.size)
        assertEquals(0, runner.pendingCount)
        val kept = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertFalse(kept.gapLosses.single { it.id == "shown" }.seen)
        assertFalse(kept.gapLosses.single { it.id == "later" }.seen)

        viewModel.onHostResumed()
        assertEquals(0, runner.pendingCount)
        assertEquals(1, marked.size)
        val still = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertFalse(still.gapLosses.single { it.id == "shown" }.seen)
        assertFalse(still.gapLosses.single { it.id == "later" }.seen)
        viewModel.onStatusForeground(false)
        val closed = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertFalse(closed.unknownUnseen)
        assertTrue(closed.unknownPresent)

    }

    @Test
    fun aFoldToCompactWithTheSheetClosedEndsTheVisit() {
        val now = 1_762_000_000_000L
        var gaps = PhoneGapStatus(
            losses = listOf(PhoneGapLoss("shown", now, now, false)),
            gateOpen = true,
        )
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, _ ->
                marked += ids
                gaps = gaps.copy(
                    losses = gaps.losses.map { loss -> if (loss.id in ids) loss.copy(seen = true) else loss },
                )
                true
            },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("shown")), marked)
        val open = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertFalse(open.gapLosses.single { it.id == "shown" }.seen)

        val foldedHidden = phoneStatusContentVisible(
            sheetOpen = false,
            pairingOpen = false,
            splitDrawn = false,
            statusDetailForeground = false,
        )
        assertFalse(foldedHidden)
        viewModel.onHostStop(changingConfigurations = true)
        viewModel.onStatusForeground(foldedHidden)
        val folded = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.paneState()).value.status
        assertTrue(folded.gapLosses.single { it.id == "shown" }.seen)

        gaps = gaps.copy(losses = gaps.losses + PhoneGapLoss("whileFolded", now, now, false))
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1, marked.size)

        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(setOf("whileFolded"), marked.last())
    }

    @Test
    fun aVisitBeforeTheGateMarksNothing() {
        val now = 1_762_000_000_000L
        var open = false
        val gaps = {
            PhoneGapStatus(
                losses = listOf(PhoneGapLoss("loss", now, now, false)),
                gateOpen = open,
            )
        }
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = gaps,
            markSeen = { ids, _ -> marked += ids; true },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        open = true
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        viewModel.onHostStop(false)
        viewModel.onStatusForeground(true)
        assertEquals(0, runner.pendingCount)
        viewModel.onHostResumed()
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("loss")), marked)
    }

    @Test
    fun aLoadThatLandsWhileForegroundMarksWithoutASecondCall() {
        val now = 1_762_000_000_000L
        val marked = mutableListOf<Pair<Set<String>, Set<String>>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = {
                PhoneGapStatus(
                    losses = listOf(PhoneGapLoss("shown", now, now, false)),
                    unknownPresent = true,
                    unknownUnseen = true,
                    unseenUnknownKeys = listOf("draft/leaf"),
                    gateOpen = true,
                )
            },
            markSeen = { ids, keys -> marked += ids to keys; true },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        viewModel.onNow(now)
        runner.runNext()
        poster.runNext()
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("shown") to setOf("draft/leaf")), marked)
    }

    @Test
    fun resumeWithTheSheetOpenMarksWhatIsOnScreenAndAConfigurationChangeDoesNot() {
        val now = 1_762_000_000_000L
        var gaps = PhoneGapStatus(
            losses = listOf(PhoneGapLoss("shown", now, now, false)),
            gateOpen = true,
        )
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, _ ->
                marked += ids
                gaps = gaps.copy(
                    losses = gaps.losses.map { loss -> if (loss.id in ids) loss.copy(seen = true) else loss },
                )
                true
            },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("shown")), marked)

        gaps = gaps.copy(losses = gaps.losses + PhoneGapLoss("later", now, now, false))
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1, marked.size)

        viewModel.onHostStop(false)
        viewModel.onHostResumed()
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("shown"), setOf("later")), marked)

        gaps = gaps.copy(losses = gaps.losses + PhoneGapLoss("newest", now, now, false))
        viewModel.onHostStop(true)
        viewModel.onHostResumed()
        runner.runNext()
        poster.runNext()
        assertEquals(2, marked.size)
        val status = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status
        assertFalse(status.gapLosses.single { it.id == "newest" }.seen)
    }

    @Test
    fun aFailedSeenWriteLeavesTheLossUnseen() {
        val now = 1_762_000_000_000L
        var seenCalls = 0
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = {
                PhoneGapStatus(
                    losses = listOf(PhoneGapLoss("loss", now, now, false)),
                    gateOpen = true,
                )
            },
            markSeen = { _, _ -> false },
            onGapSeen = { seenCalls += 1 },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(0, seenCalls)
        val status = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status
        assertFalse(status.gapLosses.single().seen)
        viewModel.onHostStop(false)
        viewModel.onStatusForeground(true)
        assertEquals(0, runner.pendingCount)
        viewModel.onHostResumed()
        runner.runNext()
        poster.runNext()
        val again = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status
        assertFalse(again.gapLosses.single().seen)
    }

    @Test
    fun onClockChangesNowWithoutReadingAgain() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var reads = 0
        val viewModel = viewModel(runner, poster) {
            reads += 1
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList())
        }
        runner.runNext()
        poster.runNext()
        assertEquals(1, reads)
        viewModel.onNow(42L)
        assertEquals(42L, viewModel.nowEpochMs)
        assertEquals(1, reads)
        assertEquals(0, runner.pendingCount)
    }

    @Test
    fun aSeenLossSurvivesANewVisitAndTheWidePaneCountsAsOne() {
        val now = 1_762_000_000_000L
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = {
                PhoneGapStatus(
                    losses = listOf(PhoneGapLoss("loss", now, now, seen = true)),
                    gateOpen = true,
                )
            },
            markSeen = { ids, _ -> marked += ids; true },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        assertEquals(0, runner.pendingCount)
        assertTrue(phoneStatusContentVisible(sheetOpen = false, pairingOpen = false, splitDrawn = true, statusDetailForeground = true))
        assertFalse(phoneStatusContentVisible(sheetOpen = false, pairingOpen = false, splitDrawn = false, statusDetailForeground = true))
        assertTrue(phoneStatusContentVisible(sheetOpen = true, pairingOpen = false, splitDrawn = false, statusDetailForeground = false))
        assertFalse(phoneStatusContentVisible(sheetOpen = true, pairingOpen = true, splitDrawn = true, statusDetailForeground = true))
        assertFalse(phoneStatusContentVisible(sheetOpen = false, pairingOpen = false, splitDrawn = true, statusDetailForeground = false))
    }

    @Test
    fun aRouteOnTopDoesNotMarkTheLosses() {
        val now = 1_762_000_000_000L
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = {
                PhoneGapStatus(
                    losses = listOf(PhoneGapLoss("loss", now, now, false)),
                    gateOpen = true,
                )
            },
            markSeen = { ids, _ -> marked += ids; true },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(false)
        assertTrue(marked.isEmpty())
        assertEquals(0, runner.pendingCount)
    }

    @Test
    fun closingAndReopeningTheSheetMarksTheLossFoundBetweenThem() {
        val now = 1_762_000_000_000L
        var gaps = PhoneGapStatus(
            losses = listOf(PhoneGapLoss("shown", now, now, false)),
            gateOpen = true,
        )
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, _ ->
                marked += ids
                gaps = gaps.copy(
                    losses = gaps.losses.map { loss -> if (loss.id in ids) loss.copy(seen = true) else loss },
                )
                true
            },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onNow(now)
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("shown")), marked)

        viewModel.onStatusForeground(false)
        gaps = gaps.copy(losses = gaps.losses + PhoneGapLoss("between", now, now, false))
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1, marked.size)
        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(setOf("between"), marked.last())
    }

    @Test
    fun theHostRefreshesTheClockAndAReturnMarksALossFoundTheNextDay() {
        val day0 = java.time.Instant.parse("2026-10-25T12:00:00Z").toEpochMilli()
        val day1 = java.time.Instant.parse("2026-10-26T12:00:00Z").toEpochMilli()
        var now = day0
        val gaps = PhoneGapStatus(
            losses = listOf(PhoneGapLoss("loss", day1, day1, false)),
            gateOpen = true,
        )
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, _ -> marked += ids; true },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        val host = PhoneStatusHost(viewModel)
        runner.runNext()
        poster.runNext()
        assertEquals(day0, viewModel.nowEpochMs)
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        now = day1
        assertEquals(day0, viewModel.nowEpochMs)
        host.onStart()
        assertEquals(day1, viewModel.nowEpochMs)
        assertEquals(0, runner.pendingCount)
        now = day0
        host.onStart()
        viewModel.onHostStop(false)
        now = day1
        host.onResume()
        runner.runNext()
        poster.runNext()
        assertEquals(day1, viewModel.nowEpochMs)
        assertEquals(listOf(setOf("loss")), marked)
    }

    @Test
    fun nothingIsMarkedWhileTheHostIsStopped() {
        val now = 1_762_000_000_000L
        var gaps = PhoneGapStatus(
            losses = listOf(PhoneGapLoss("shown", now, now, false)),
            gateOpen = true,
        )
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, _ ->
                marked += ids
                gaps = gaps.copy(
                    losses = gaps.losses.map { loss -> if (loss.id in ids) loss.copy(seen = true) else loss },
                )
                true
            },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onStatusForeground(true)
        assertEquals(0, runner.pendingCount)
        viewModel.onHostStarted()
        viewModel.onHostResumed()
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("shown")), marked)

        gaps = gaps.copy(losses = gaps.losses + PhoneGapLoss("whileStopped", now, now, false))
        viewModel.onHostStop(false)
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1, marked.size)
        assertEquals(0, runner.pendingCount)

        viewModel.onHostResumed()
        runner.runNext()
        poster.runNext()
        runner.runNext()
        poster.runNext()
        assertEquals(setOf("whileStopped"), marked.last())
    }

    @Test
    fun anEmptyPaneDoesNotMarkALossThatAppearsUntilTheNextVisit() {
        val now = 1_762_000_000_000L
        var gaps = PhoneGapStatus(gateOpen = true)
        val marked = mutableListOf<Set<String>>()
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { gaps },
            markSeen = { ids, _ -> marked += ids; true },
            zone = ZoneId.of("UTC"),
            clock = { now },
        )
        runner.runNext()
        poster.runNext()
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        assertTrue(marked.isEmpty())
        assertEquals(0, runner.pendingCount)

        gaps = gaps.copy(losses = listOf(PhoneGapLoss("arrived", now, now, false)))
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertTrue(marked.isEmpty())
        val during = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status
        assertFalse(during.gapLosses.single().seen)

        viewModel.onStatusForeground(false)
        viewModel.onStatusForeground(true)
        runner.runNext()
        poster.runNext()
        assertEquals(listOf(setOf("arrived")), marked)
    }

    // Falsified by reaching for refresh here: reading status dials, a dial sights, and a sighting
    // would read status again.
    @Test
    fun aNewSightingShowsAtOnceWithoutReadingStatus() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var reads = 0
        var sightings = emptyList<UnknownJournalSighting>()
        val viewModel = PhoneStatusViewModel(
            read = {
                reads++
                HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList())
            },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            unknownJournals = { sightings },
        )
        runner.runNext()
        poster.runNext()
        assertEquals(1, reads)

        sightings = listOf(UnknownJournalSighting("10.0.0.1:7657", null, ClaimedJournalMark.NotPresented))
        viewModel.onUnknownJournalsChanged()

        assertEquals(0, runner.pendingCount)
        assertEquals(1, reads)
        val loaded = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertEquals(sightings, loaded.value.status.unknownJournals)
    }

    @Test
    fun statusClockDoesNotAdvanceOnBackgroundForegroundCallOrSameMinuteRoutinePublishes() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        // Minute-aligned epoch (1_762_000_020_000L % 60_000 == 0).
        var clockNow = 1_762_000_020_000L
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            clock = { clockNow },
        )
        assertEquals(1_762_000_020_000L, viewModel.nowEpochMs)
        runner.runNext()
        poster.runNext()

        // Calling onStatusForeground(true) while !hostInForeground does not advance nowEpochMs.
        clockNow += 5_000L
        viewModel.onStatusForeground(true)
        assertEquals(1_762_000_020_000L, viewModel.nowEpochMs)
        viewModel.onStatusForeground(false)

        // Routine publish() and refresh() within the same minute leave nowEpochMs unchanged.
        viewModel.onHostStarted()
        assertEquals(1_762_000_025_000L, viewModel.nowEpochMs)
        clockNow = 1_762_000_030_000L
        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()))
        runner.runNext()
        poster.runNext()
        assertEquals(1_762_000_025_000L, viewModel.nowEpochMs)

        clockNow = 1_762_000_075_000L // +55s from minute start, still same clock minute
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1_762_000_025_000L, viewModel.nowEpochMs)

        // Crossing into the next clock minute (+60s from minute start) advances nowEpochMs.
        clockNow = 1_762_000_080_000L
        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()))
        runner.runNext()
        poster.runNext()
        assertEquals(1_762_000_080_000L, viewModel.nowEpochMs)

        // While visitActive, same-minute publish leaves nowEpochMs unchanged; next minute advances it.
        clockNow = 1_762_000_085_000L
        viewModel.onStatusForeground(true)
        assertEquals(1_762_000_085_000L, viewModel.nowEpochMs)

        clockNow = 1_762_000_090_000L
        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()))
        runner.runNext()
        poster.runNext()
        assertEquals(1_762_000_085_000L, viewModel.nowEpochMs)

        clockNow = 1_762_000_140_000L
        viewModel.publish(HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()))
        runner.runNext()
        poster.runNext()
        assertEquals(1_762_000_140_000L, viewModel.nowEpochMs)

        // onHostResumed() and onNow() still update immediately within the same minute.
        clockNow = 1_762_000_145_000L
        viewModel.onHostResumed()
        assertEquals(1_762_000_145_000L, viewModel.nowEpochMs)
        viewModel.onNow(1_762_000_148_000L)
        assertEquals(1_762_000_148_000L, viewModel.nowEpochMs)
    }

    @Test
    fun realVisitStartAdvancesClockWithinSameMinuteBeforeGapSelection() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        // Minute-aligned UTC base so +15s stays strictly inside the same clock minute.
        val base = 1_762_000_020_000L
        var clockNow = base
        val marked = mutableListOf<Pair<Long, Set<String>>>()
        val loss = PhoneGapLoss(
            id = "loss-1",
            capturedEpochMs = base - 10_000L,
            foundEpochMs = base - 5_000L,
            seen = false,
        )
        lateinit var viewModel: PhoneStatusViewModel
        viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { PhoneGapStatus(losses = listOf(loss), gateOpen = true) },
            markSeen = { losses, _ ->
                marked += viewModel.nowEpochMs to losses
                true
            },
            zone = ZoneId.of("UTC"),
            clock = { clockNow },
        )
        // 1. Start foreground visit while LoadState.Loading, then advance within the same minute.
        viewModel.onHostStarted()
        viewModel.onStatusForeground(true)
        clockNow = base + 15_000L
        runner.runNext()
        poster.runNext()

        assertEquals(base + 15_000L, viewModel.nowEpochMs)
        assertEquals(1, runner.pendingCount)
        runner.runNext()
        poster.runNext()
        assertEquals(listOf((base + 15_000L) to setOf("loss-1")), marked)

        // 2. End visit, then start a new visit when already LoadState.Loaded within the same minute.
        viewModel.onStatusForeground(false)
        clockNow = base + 30_000L
        viewModel.onStatusForeground(true)
        assertEquals(base + 30_000L, viewModel.nowEpochMs)

        // 3. Falsify ordering: a loss from yesterday becomes out-of-window after UTC midnight,
        // so already-Loaded onStatusForeground(true) must update nowEpochMs BEFORE displayedGapLossIds.
        val beforeMidnight = java.time.Instant.parse("2025-11-01T23:59:30Z").toEpochMilli()
        val afterMidnight = java.time.Instant.parse("2025-11-02T00:00:10Z").toEpochMilli()
        var midnightClock = beforeMidnight
        val midnightMarked = mutableListOf<Set<String>>()
        val oldLoss = PhoneGapLoss(
            id = "old-loss",
            capturedEpochMs = beforeMidnight - 60_000L,
            foundEpochMs = beforeMidnight - 30_000L,
            seen = false,
        )
        val midnightVm = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            gapStatus = { PhoneGapStatus(losses = listOf(oldLoss), gateOpen = true) },
            markSeen = { losses, _ ->
                midnightMarked += losses
                true
            },
            zone = ZoneId.of("UTC"),
            clock = { midnightClock },
        )
        runner.runNext()
        poster.runNext()
        midnightVm.onHostStarted()
        // Advance past UTC midnight without onHostResumed() or publish(); old-loss is from day-1.
        // Note: 7-day window keeps day-1, so advance 8 days so displayedGapLossIds excludes old-loss
        // ONLY if nowEpochMs = clock() ran BEFORE displayedGapLossIds().
        midnightClock = afterMidnight + 8L * 86_400_000L
        midnightVm.onStatusForeground(true)
        assertEquals(midnightClock, midnightVm.nowEpochMs)
        assertEquals(0, runner.pendingCount)
        assertTrue(midnightMarked.isEmpty())
    }

    private fun viewModel(
        runner: ManualRunner,
        poster: ManualPoster,
        awaitingMarkConfirmation: () -> Boolean = { false },
        read: () -> HarnessBacklogStatus,
    ): PhoneStatusViewModel = PhoneStatusViewModel(
        read = read,
        sources = TestSourcesReader,
        asyncLoad = AsyncLoad(runner, poster),
        awaitingMarkConfirmation = awaitingMarkConfirmation,
        recoveryCompleted = { true },
        audioAwaitingCustody = { false },
    )
}

private class ManualRunner : BackgroundRunner {
    private val tasks = ArrayDeque<() -> Unit>()

    val pendingCount: Int get() = tasks.size

    override fun submit(task: () -> Unit) {
        tasks.addLast(task)
    }

    fun runNext() {
        tasks.removeFirst().invoke()
    }
}

private class ManualPoster : MainPoster {
    private val tasks = ArrayDeque<() -> Unit>()

    override fun post(task: () -> Unit) {
        tasks.addLast(task)
    }

    fun runNext() {
        tasks.removeFirst().invoke()
    }
}

private object TestSourcesReader : SourcesReader {
    private val snapshot = SourcesReadModel(
        observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE),
        sources = emptyList(),
    )

    override fun snapshot(): SourcesReadModel = snapshot

    override fun setWish(sourceId: String, wish: SourceWish): SourceToggleResult = SourceToggleResult.Applied

    override fun subscribe(listener: SourcesChangeListener): SourcesSubscription = SourcesSubscription {}
}
