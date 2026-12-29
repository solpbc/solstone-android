// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import app.solstone.core.pl.UnknownJournalSighting
import app.solstone.observer.harness.AsyncLoad
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourcesReader

class PhoneStatusViewModel(
    private val read: () -> HarnessBacklogStatus,
    private val sources: SourcesReader,
    private val asyncLoad: AsyncLoad,
    private val awaitingMarkConfirmation: () -> Boolean,
    private val recoveryCompleted: () -> Boolean,
    private val audioAwaitingCustody: () -> Boolean,
    private val gapStatus: () -> PhoneGapStatus = { PhoneGapStatus() },
    private val unknownJournals: () -> List<UnknownJournalSighting> = { emptyList() },
    private val capturedStatusState: LoadState<PhoneStatusSnapshot>? = null,
    private val clock: () -> Long = { statusWallNow() },
) : ViewModel() {
    var statusState: LoadState<PhoneStatusSnapshot> by androidx.compose.runtime.mutableStateOf(LoadState.Loading)
        private set

    var nowEpochMs by mutableLongStateOf(clock())
        private set

    private var requestedGeneration = 0L
    private var readInFlight = false
    private var trailingRefreshRequested = false
    private var hasSeenHostResume = false

    init {
        refresh()
    }

    fun refresh() {
        val generation = ++requestedGeneration
        val captured = capturedStatusState
        if (captured != null) {
            statusState = captured
            return
        }
        if (readInFlight) {
            trailingRefreshRequested = true
            return
        }
        startRead(generation)
    }

    /** The activity is started. Refreshes the clock. */
    fun onHostStarted() {
        nowEpochMs = clock()
    }

    fun onHostResumed() {
        nowEpochMs = clock()
        if (hasSeenHostResume) {
            refresh()
        } else {
            hasSeenHostResume = true
        }
    }

    /** Moves the time the pill reads. Does not read status again. */
    fun onNow(now: Long) {
        nowEpochMs = now
    }

    private fun advanceNowOnMinuteBoundary() {
        val now = clock()
        if (Math.floorDiv(now, 60_000L) != Math.floorDiv(nowEpochMs, 60_000L)) {
            nowEpochMs = now
        }
    }

    /**
     * Shows a status snapshot the app already built in the background, without reading
     * sources, gaps, or backlog a second time. Stamps current [unknownJournals] on the
     * main thread so an in-flight background read never overwrites a newer sighting.
     */
    fun publish(snapshot: PhoneStatusSnapshot) {
        if (capturedStatusState != null || readInFlight) return
        ++requestedGeneration
        val stamped = snapshot.copy(status = snapshot.status.copy(unknownJournals = unknownJournals()))
        val next = LoadState.Loaded(stamped)
        if (statusState != next) {
            statusState = next
        }
        advanceNowOnMinuteBoundary()
    }

    /**
     * Shows the sightings as they stand, without reading status again: reading status dials, and a
     * dial is what produces a sighting.
     */
    fun onUnknownJournalsChanged() {
        if (capturedStatusState != null) return
        val loaded = statusState as? LoadState.Loaded ?: return
        statusState = LoadState.Loaded(
            loaded.value.copy(status = loaded.value.status.copy(unknownJournals = unknownJournals())),
        )
    }

    private fun startRead(generation: Long) {
        readInFlight = true
        asyncLoad.load({ snapshotOf(read()) }) { incoming ->
            if (incoming is LoadState.Loading) {
                // A status already on screen stays until the new read lands: dropping it to loading
                // took the pill off the bar for every return to the app.
                if (generation == requestedGeneration && statusState !is LoadState.Loaded) statusState = incoming
                return@load
            }
            readInFlight = false
            if (generation == requestedGeneration) {
                statusState = incoming
                if (incoming is LoadState.Loaded) advanceNowOnMinuteBoundary()
            }
            if (trailingRefreshRequested) {
                trailingRefreshRequested = false
                startRead(requestedGeneration)
            }
        }
    }

    private fun snapshotOf(backlog: HarnessBacklogStatus): PhoneStatusSnapshot {
        val sourcesSnapshot = sources.snapshot()
        return phoneStatusSnapshotOf(
            backlog = backlog,
            registered = sourcesSnapshot.sources,
            awaitingMarkConfirmation = awaitingMarkConfirmation(),
            recoveryCompleted = recoveryCompleted(),
            audioAwaitingCustody = audioAwaitingCustody(),
            gaps = gapStatus(),
            unknownJournals = unknownJournals(),
            unreadableSwitches = sourcesSnapshot.unreadableSwitches,
        )
    }
}

/** The activity's start and resume for the status clock. */
class PhoneStatusHost(private val status: PhoneStatusViewModel) {
    fun onStart() {
        status.onHostStarted()
    }

    fun onResume() {
        status.onHostResumed()
    }
}
