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
        var sourceReads = 0
        val countingSources = object : SourcesReader {
            override fun snapshot(): SourcesReadModel {
                sourceReads += 1
                return TestSourcesReader.snapshot()
            }

            override fun setWish(sourceId: String, wish: SourceWish): SourceToggleResult =
                TestSourcesReader.setWish(sourceId, wish)

            override fun subscribe(listener: SourcesChangeListener): SourcesSubscription =
                TestSourcesReader.subscribe(listener)
        }
        val viewModel = PhoneStatusViewModel(
            read = {
                reads += 1
                HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 6, emptyList())
            },
            sources = countingSources,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
        )
        runner.runNext()
        poster.runNext()
        assertEquals(1, reads)
        assertEquals(1, sourceReads)

        val incoming = phoneStatusSnapshotOf(
            backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList()),
            registered = emptyList(),
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        viewModel.publish(incoming)

        // Applied synchronously on main with zero background runner work or duplicate source reads
        assertEquals(0, runner.pendingCount)
        assertEquals(1, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
        assertEquals(1, reads)
        assertEquals(1, sourceReads)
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
        var awaitingCalls = 0
        val viewModel = viewModel(
            runner,
            poster,
            awaitingMarkConfirmation = {
                awaitingCalls++
                true
            },
        ) {
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 2, emptyList())
        }
        runner.runNext()
        poster.runNext()
        val initial = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertTrue(initial.value.status.awaitingMarkConfirmation)
        assertEquals(1, awaitingCalls)

        viewModel.publish(
            phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 3, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = true,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
            ),
        )
        val published = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertTrue(published.value.status.awaitingMarkConfirmation)
        assertEquals(1, awaitingCalls, "publish(snapshot) must not re-invoke awaitingMarkConfirmation()")

        viewModel.publish(
            phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 4, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
            ),
        )
        val publishedFalse = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertFalse(publishedFalse.value.status.awaitingMarkConfirmation)
        assertEquals(1, awaitingCalls, "publish(snapshot) must not re-invoke awaitingMarkConfirmation()")
    }

    @Test
    fun publishAndRefreshBothReadCustodyAndRecoveryFacts() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var recoveryCalls = 0
        var custodyCalls = 0
        var gapCalls = 0
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = {
                recoveryCalls++
                false
            },
            audioAwaitingCustody = {
                custodyCalls++
                true
            },
            gapStatus = {
                gapCalls++
                PhoneGapStatus(
                    unknownPresent = true,
                    technicalDetails = "complete 1",
                )
            },
        )
        runner.runNext()
        poster.runNext()
        val initial = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertFalse(initial.value.status.recoveryCompleted)
        assertTrue(initial.value.status.audioAwaitingCustody)
        assertTrue(initial.value.status.unknownPresent)
        assertEquals("complete 1", initial.value.status.gapTechnicalDetails)
        assertEquals(1, recoveryCalls)
        assertEquals(1, custodyCalls)
        assertEquals(1, gapCalls)

        viewModel.publish(
            phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 2, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
                gaps = PhoneGapStatus(),
            ),
        )
        val published = assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState)
        assertTrue(published.value.status.recoveryCompleted)
        assertFalse(published.value.status.audioAwaitingCustody)
        assertFalse(published.value.status.unknownPresent)
        assertEquals(1, recoveryCalls, "publish(snapshot) must not re-invoke recoveryCompleted()")
        assertEquals(1, custodyCalls, "publish(snapshot) must not re-invoke audioAwaitingCustody()")
        assertEquals(1, gapCalls, "publish(snapshot) must not re-invoke gapStatus()")
    }

    @Test
    fun publishIsIgnoredWhileReadIsInFlight() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        var pending = 1
        val viewModel = viewModel(runner, poster) {
            HarnessBacklogStatus(HarnessPlStatus.Reachable(200), pending, emptyList())
        }
        runner.runNext()
        poster.runNext()
        assertEquals(1, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)

        // Start a refresh so readInFlight == true
        pending = 7
        viewModel.refresh()
        assertEquals(1, runner.pendingCount)

        // Background publish during in-flight refresh must be ignored
        viewModel.publish(
            phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 99, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
            ),
        )
        assertEquals(1, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)

        // In-flight refresh still completes normally and publishes 7
        runner.runNext()
        poster.runNext()
        assertEquals(7, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
    }

    @Test
    fun publishIsIgnoredWhenCapturedStatusStateIsSet() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        val captured = phoneStatusSnapshotOf(
            backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 42, emptyList()),
            registered = emptyList(),
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        val viewModel = PhoneStatusViewModel(
            read = { error("captured state should not read") },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            capturedStatusState = LoadState.Loaded(captured),
        )
        assertEquals(42, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)

        viewModel.publish(
            phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()),
                registered = emptyList(),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
            ),
        )
        assertEquals(42, assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.pendingCount)
    }

    @Test
    fun publishStampsCurrentUnknownJournalsOnMainThread() {
        val runner = ManualRunner()
        val poster = ManualPoster()
        val sightings = mutableListOf<app.solstone.core.pl.UnknownJournalSighting>()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            unknownJournals = { sightings.toList() },
        )
        runner.runNext()
        poster.runNext()

        val sighting = app.solstone.core.pl.UnknownJournalSighting(
            address = "192.168.4.99:21000",
            claimedJournalId = "other-id",
            mark = app.solstone.core.pl.ClaimedJournalMark.Pending,
        )
        sightings.add(sighting)
        viewModel.onUnknownJournalsChanged()
        assertEquals(listOf(sighting), assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.unknownJournals)

        // Background snapshot built without sightings must not overwrite newer main-thread sightings
        val bgSnapshot = phoneStatusSnapshotOf(
            backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 1, emptyList()),
            registered = emptyList(),
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            unknownJournals = emptyList(),
        )
        viewModel.publish(bgSnapshot)
        assertEquals(listOf(sighting), assertIs<LoadState.Loaded<PhoneStatusSnapshot>>(viewModel.statusState).value.status.unknownJournals)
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
    fun theHostRefreshesTheClockOnStartAndResume() {
        val day0 = java.time.Instant.parse("2026-10-25T12:00:00Z").toEpochMilli()
        val day1 = java.time.Instant.parse("2026-10-26T12:00:00Z").toEpochMilli()
        var now = day0
        val runner = ManualRunner()
        val poster = ManualPoster()
        val viewModel = PhoneStatusViewModel(
            read = { HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()) },
            sources = TestSourcesReader,
            asyncLoad = AsyncLoad(runner, poster),
            awaitingMarkConfirmation = { false },
            recoveryCompleted = { true },
            audioAwaitingCustody = { false },
            clock = { now },
        )
        val host = PhoneStatusHost(viewModel)
        runner.runNext()
        poster.runNext()
        assertEquals(day0, viewModel.nowEpochMs)
        now = day1
        host.onStart()
        assertEquals(day1, viewModel.nowEpochMs)
        assertEquals(0, runner.pendingCount)
        now = day0
        host.onResume()
        assertEquals(day0, viewModel.nowEpochMs)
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
    fun statusClockDoesNotAdvanceOnSameMinuteRoutinePublishesAndAdvancesOnMinuteBoundary() {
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

        // Routine publish() and refresh() within the same minute leave nowEpochMs unchanged.
        clockNow = 1_762_000_025_000L
        viewModel.onHostStarted()
        assertEquals(1_762_000_025_000L, viewModel.nowEpochMs)
        clockNow = 1_762_000_030_000L
        val quietSnapshot = phoneStatusSnapshotOf(
            backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()),
            registered = emptyList(),
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
        )
        viewModel.publish(quietSnapshot)
        assertEquals(1_762_000_025_000L, viewModel.nowEpochMs)

        clockNow = 1_762_000_075_000L // +55s from minute start, still same clock minute
        viewModel.refresh()
        runner.runNext()
        poster.runNext()
        assertEquals(1_762_000_025_000L, viewModel.nowEpochMs)

        // Crossing into the next clock minute (+60s from minute start) advances nowEpochMs.
        clockNow = 1_762_000_080_000L
        viewModel.publish(quietSnapshot)
        assertEquals(1_762_000_080_000L, viewModel.nowEpochMs)

        // onHostResumed() and onNow() still update immediately within the same minute.
        clockNow = 1_762_000_085_000L
        viewModel.onHostResumed()
        assertEquals(1_762_000_085_000L, viewModel.nowEpochMs)
        viewModel.onNow(1_762_000_088_000L)
        assertEquals(1_762_000_088_000L, viewModel.nowEpochMs)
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
