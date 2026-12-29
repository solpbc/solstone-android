// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.util.concurrent.atomic.AtomicReference

/**
 * Caches the Play Services availability check for a bounded TTL so Home's 2 s watch poll
 * does not issue a PackageManager/GMS Binder IPC on every tick. Exceptions are never cached.
 */
internal class PlayServicesAvailabilityCache(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val clockMs: () -> Long,
    private val probe: () -> Boolean,
) {
    private data class Entry(val checkedAtMs: Long, val available: Boolean)
    private data class State(val generation: Long, val entry: Entry?)

    private val state = AtomicReference(State(generation = 0L, entry = null))

    fun get(): Boolean {
        val now = clockMs()
        val snap = state.get()
        val existing = snap.entry
        if (existing != null && now >= existing.checkedAtMs && (now - existing.checkedAtMs) < ttlMs) {
            return existing.available
        }
        val available = probe()
        // Only cache if no invalidation occurred while the blocking IPC probe was in flight.
        val updated = State(
            generation = snap.generation,
            entry = Entry(checkedAtMs = clockMs(), available = available),
        )
        state.compareAndSet(snap, updated)
        return available
    }

    fun invalidate() {
        while (true) {
            val current = state.get()
            val next = State(generation = current.generation + 1L, entry = null)
            if (state.compareAndSet(current, next)) return
        }
    }

    companion object {
        const val DEFAULT_TTL_MS = 60_000L
    }
}

/**
 * Single-entry atomic cache for an active import item's immutable display name so 400 ms
 * upload progress notifications do not query Room and sidecar files on every tick.
 * Never caches `null` (which `ImportCustodyStore.item()` returns on transient DB failures).
 */
internal class ImportDisplayNameCache(
    private val lookup: (String) -> String?,
) {
    private val cached = AtomicReference<Pair<String, String>?>(null)

    fun resolve(itemId: String): String? {
        val hit = cached.get()
        if (hit != null && hit.first == itemId) return hit.second
        val fetched = lookup(itemId) ?: return null
        cached.set(itemId to fetched)
        return fetched
    }
}

internal fun buildIntakeStatusSnapshot(
    backlog: app.solstone.observer.harness.HarnessBacklogStatus,
    presentedReadModel: app.solstone.observer.harness.SourcesReadModel?,
    rawReadModel: app.solstone.observer.harness.SourcesReadModel?,
    awaitingMarkConfirmation: Boolean,
    recoveryCompleted: Boolean,
    audioAwaitingCustody: Boolean,
    gaps: app.solstone.observer.formfactor.phone.PhoneGapStatus,
): app.solstone.observer.formfactor.phone.PhoneStatusSnapshot =
    app.solstone.observer.formfactor.phone.phoneStatusSnapshotOf(
        backlog = backlog,
        registered = (presentedReadModel ?: rawReadModel)?.sources.orEmpty(),
        awaitingMarkConfirmation = awaitingMarkConfirmation,
        recoveryCompleted = recoveryCompleted,
        audioAwaitingCustody = audioAwaitingCustody,
        gaps = gaps,
        unreadableSwitches = rawReadModel?.unreadableSwitches,
    )

