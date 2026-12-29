// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.JournalConfirmationPolicy
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.identity.confirmedFor
import app.solstone.core.model.IdentityState
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.core.pl.browser.JournalBrowserUpstreamFactory
import app.solstone.core.pl.openPairingClient
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.pl.transport.conscrypt.openAuthenticatedLeaseClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.io.IOException

/** Summary of the active pairing generation across keyed (SPL/2) and legacy (SPL/1) graphs. */
data class ActivePairing(
    val pairing: PairingGeneration,
    val caChainFingerprint: String,
    val keyed: Boolean,
    val isRelay: Boolean = false,
    val relayOrigin: String? = null,
)

private fun KeyedSetup.StoredPairing.toActive() =
    ActivePairing(pairing, caFingerprint, keyed = true, isRelay = isRelay, relayOrigin = relayOrigin)

private fun KeyedJournal.Admission.toActive() =
    ActivePairing(pairing, caFingerprint, keyed = true, isRelay = isRelay, relayOrigin = relayOrigin)

private fun SyncStores.confirmedLegacy(allowed: () -> Boolean): ActivePairing? {
    val snapshot = publisher.currentSnapshot() as? PairingGraphSnapshot.Committed ?: return null
    val pairing = snapshot.pairing
    return if (
        allowed() &&
        snapshot.home.state == IdentityState.PAIRED &&
        confirmedFor(JournalConfirmationPolicy.consults, journalConfirmationStore, pairing.clientCertFingerprint) &&
        pairingRefusalStore?.refusedFor(pairing) != true
    ) {
        ActivePairing(pairing, snapshot.home.caChainFingerprint, keyed = false)
    } else {
        null
    }
}

private fun KeyedJournal.readStored(allowBlocking: Boolean): KeyedSetup.StoredPairing? =
    if (allowBlocking) confirmedPairing() else peekConfirmedPairing()

/**
 * Live pairing authorization for opening authenticated clients and reporting online connectivity.
 * Uses keyed-first precedence and never falls back to legacy while keyed is [KeyedJournal.Removed]
 * or [KeyedJournal.Unavailable].
 */
fun SyncStores.authorizedPairing(allowed: () -> Boolean = { true }): ActivePairing? {
    val keyed = activeKeyedJournal()
    if (keyed != null) {
        return when (val state = keyed.observed.value) {
            is KeyedJournal.Admission -> if (allowed() && state.isAlive()) state.toActive() else null
            KeyedJournal.Empty -> confirmedLegacy(allowed)
            KeyedJournal.Unavailable, is KeyedJournal.Removed -> null
        }
    }
    return confirmedLegacy(allowed)
}

/**
 * Pairing identity continuity for caches (shared sources, catalog, tile pins). When
 * [includeOfflineKeyed] is true, retains the confirmed keyed pairing across cold start, transient
 * drops, and the brief [KeyedJournal.Unavailable] transition window, returning null only after
 * revocation or explicit Forget. Set [allowBlocking] to false on the main thread or inside locks;
 * [observeAuthorizedPairing] warms the cache on [Dispatchers.IO].
 */
fun SyncStores.pairingIdentity(
    includeOfflineKeyed: Boolean,
    allowBlocking: Boolean = true,
    allowed: () -> Boolean = { true },
): ActivePairing? {
    val keyed = activeKeyedJournal()
    if (keyed != null) {
        if (!allowed()) return null
        return when (val state = keyed.observed.value) {
            is KeyedJournal.Admission -> if (state.isAlive()) state.toActive() else {
                if (includeOfflineKeyed) keyed.readStored(allowBlocking)?.toActive() else null
            }
            is KeyedJournal.Removed -> null
            KeyedJournal.Unavailable -> if (includeOfflineKeyed) keyed.readStored(allowBlocking)?.toActive() else null
            KeyedJournal.Empty -> {
                val stored = if (includeOfflineKeyed) keyed.readStored(allowBlocking)?.toActive() else null
                stored ?: confirmedLegacy(allowed)
            }
        }
    }
    return confirmedLegacy(allowed)
}

/**
 * Pairing summary for import display, backlog, and scheduling. Preserves legacy unconfirmed and
 * refused visibility while keeping keyed-first precedence. Call off the main thread when
 * [includeOfflineKeyed] is true.
 */
fun SyncStores.displayPairing(includeOfflineKeyed: Boolean = false): ActivePairing? {
    val keyed = activeKeyedJournal()
    if (keyed != null) {
        when (val state = keyed.observed.value) {
            is KeyedJournal.Admission -> return if (state.isAlive()) state.toActive() else {
                if (includeOfflineKeyed) keyed.confirmedPairing()?.toActive() else null
            }
            is KeyedJournal.Removed -> return null
            KeyedJournal.Unavailable -> return if (includeOfflineKeyed) keyed.confirmedPairing()?.toActive() else null
            KeyedJournal.Empty -> {
                if (includeOfflineKeyed) {
                    keyed.confirmedPairing()?.toActive()?.let { return it }
                }
            }
        }
    }
    val committed = (publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.home ?: return null
    return ActivePairing(
        pairing = PairingGeneration(committed.instanceId, committed.clientCertFingerprint),
        caChainFingerprint = committed.caChainFingerprint,
        keyed = false,
    )
}

internal fun currentPushPairing(
    mutator: IdentityMutator,
    keyed: KeyedJournal?,
    allowBlocking: Boolean = true,
): PairingGeneration? {
    if (keyed == null) return mutator.currentPairingGeneration()
    return when (val state = keyed.observed.value) {
        is KeyedJournal.Admission -> if (state.isAlive()) state.pairing else keyed.readStored(allowBlocking)?.pairing
        KeyedJournal.Empty -> keyed.readStored(allowBlocking)?.pairing ?: mutator.currentPairingGeneration()
        KeyedJournal.Unavailable -> keyed.readStored(allowBlocking)?.pairing
        is KeyedJournal.Removed -> null
    }
}

/**
 * Owner-confirmed journal instance id for stamping gap notices across legacy (SPL/1) and keyed
 * (SPL/2) pairings. Follows SyncWorker precedence: legacy [PairingGraphSnapshot.Committed] wins
 * when paired and mark-confirmed; [PairingGraphSnapshot.Uncertain] returns null without falling
 * through; [PairingGraphSnapshot.Absent] checks keyed pairing, returning null when
 * [KeyedJournal.Removed] or unconfirmed.
 */
fun SyncStores.confirmedJournalId(): String? =
    when (val snapshot = publisher.currentSnapshot()) {
        is PairingGraphSnapshot.Committed ->
            if (
                snapshot.home.state == IdentityState.PAIRED &&
                confirmedFor(
                    JournalConfirmationPolicy.consults,
                    journalConfirmationStore,
                    snapshot.pairing.clientCertFingerprint,
                )
            ) {
                snapshot.home.instanceId
            } else {
                null
            }
        is PairingGraphSnapshot.Uncertain -> null
        is PairingGraphSnapshot.Absent -> {
            val keyed = activeKeyedJournal() ?: return null
            when (val state = keyed.observed.value) {
                is KeyedJournal.Admission ->
                    if (state.isAlive()) state.pairing.instanceId else keyed.confirmedPairing()?.pairing?.instanceId
                is KeyedJournal.Removed -> null
                KeyedJournal.Unavailable, KeyedJournal.Empty -> keyed.confirmedPairing()?.pairing?.instanceId
            }
        }
    }

/**
 * Current pairing generation for push registration, message decryption, and notice scoping across
 * keyed (SPL/2) and legacy (SPL/1) graphs. Set [allowBlocking] to false on the main thread.
 */
fun SyncStores.pushPairingGeneration(allowBlocking: Boolean = true): PairingGeneration? =
    currentPushPairing(identityMutator, activeKeyedJournal(), allowBlocking)

/**
 * A guard for the journal notification controls of the pairing [shown] (or [shownKeyed]) to the
 * owner. The guard keeps the pairing captured when built, so a delayed action stops after the owner
 * changes or clears pairings.
 */
fun SyncStores.journalPushControls(
    shown: PairingGraphSnapshot,
    shownKeyed: PairingGeneration? = null,
    keyedEmpty: () -> Boolean,
): () -> Boolean = guard@{
    val keyed = activeKeyedJournal() ?: return@guard true
    val current = publisher.currentSnapshot()
    when (shown) {
        is PairingGraphSnapshot.Committed ->
            keyed.observed.value === KeyedJournal.Empty &&
                (current as? PairingGraphSnapshot.Committed)?.pairing == shown.pairing
        is PairingGraphSnapshot.Absent -> {
            if (current !is PairingGraphSnapshot.Absent) return@guard false
            if (shownKeyed != null) {
                when (val state = keyed.observed.value) {
                    is KeyedJournal.Admission -> state.isAlive() && state.pairing == shownKeyed
                    KeyedJournal.Empty -> keyed.peekConfirmedPairing()?.pairing == shownKeyed
                    KeyedJournal.Unavailable, is KeyedJournal.Removed -> false
                }
            } else {
                keyed.observed.value === KeyedJournal.Empty && keyedEmpty()
            }
        }
        is PairingGraphSnapshot.Uncertain -> false
    }
}

/** Open an authenticated HTTP client for [expected] using the live keyed admission or legacy graph. */
fun SyncStores.openAuthorizedClient(
    expected: PairingGeneration,
    cancelled: () -> Boolean = { false },
    allowed: () -> Boolean = { true },
): PlHttpClient {
    if (!allowed() || cancelled()) throw IOException("pairing unavailable")
    val keyed = activeKeyedJournal()
    if (keyed != null) {
        when (val state = keyed.observed.value) {
            is KeyedJournal.Admission -> {
                if (state.pairing != expected) throw IOException("pairing changed")
                return state.upload(cancelled)
            }
            KeyedJournal.Empty -> Unit
            KeyedJournal.Unavailable, is KeyedJournal.Removed -> throw IOException("pairing unavailable")
        }
    }
    return openPairingClient(publisher) { lease ->
        if (lease.snapshot.pairing != expected || authorizedPairing(allowed)?.pairing != expected) {
            throw IOException("pairing changed")
        }
        openAuthenticatedLeaseClient(lease)
    }
}

/**
 * Whether [expected] is the pairing this phone holds, connected or not. Null when it can't tell yet,
 * because the newer pairing is offline or a store can't be read: don't send or end anything on that.
 * Call off the main thread.
 */
fun SyncStores.holdsPairing(expected: PairingGeneration): Boolean? {
    val older = when (val snapshot = publisher.currentSnapshot()) {
        is PairingGraphSnapshot.Committed ->
            snapshot.pairing == expected && snapshot.home.state == IdentityState.PAIRED
        is PairingGraphSnapshot.Absent -> false
        is PairingGraphSnapshot.Uncertain -> null
    }
    val keyed = activeKeyedJournal() ?: return older
    val state = keyed.observed.value
    if (state is KeyedJournal.Removed) return false
    if (state is KeyedJournal.Admission && state.isAlive()) return state.pairing == expected
    val stored = keyed.confirmedPairing()
    return when {
        stored != null -> if (stored.pairing == expected) null else false
        state !== KeyedJournal.Empty -> null
        // With nothing stored, only a newer slot known to be empty makes the older answer final.
        else -> older.takeIf { it == true || keyed.vacant() }
    }
}

/** A browser connection to one journal, and whether it goes through the relay. */
class PairedBrowser(val upstream: JournalBrowserUpstream, val isRelay: Boolean)

/**
 * Opens a browser connection to [expected] and no other journal, reconnecting a newer pairing that
 * is only offline. Call off the main thread.
 */
fun SyncStores.openPairedBrowser(
    expected: PairingGeneration,
    stop: () -> Boolean = { false },
    older: (onLegOpened: (Boolean) -> Unit) -> JournalBrowserUpstreamFactory = { onLegOpened ->
        JournalBrowserUpstreamAdapter(publisher, handshakeGuard, onLegOpened = onLegOpened)
    },
): PairedBrowser {
    if (stop()) throw IOException("pairing unavailable")
    val keyed = activeKeyedJournal()
    if (keyed != null) {
        val live = keyed.observed.value as? KeyedJournal.Admission
        // A poisoned admission can still be published until current() retires it.
        val admission = when {
            live?.pairing == expected && live.current() -> live
            keyed.confirmedPairing()?.pairing == expected ->
                acquireKeyed(expected, stop) as? KeyedJournal.Admission ?: throw IOException("offline")
            else -> null
        }
        if (admission != null) return PairedBrowser(admission.browser(), admission.isRelay)
    }
    val committed = (publisher.currentSnapshot() as? PairingGraphSnapshot.Committed)?.pairing
    if (committed != expected || holdsPairing(expected) != true) throw IOException("pairing unavailable")
    var isRelay = false
    val upstream = older { isRelay = it }.open()
    return PairedBrowser(upstream, isRelay)
}

/**
 * Subscribe to pairing, confirmation, refusal, and (when [SyncStores.keyedEnabled]) keyed
 * admission/clear changes. When keyed is enabled, warms [KeyedJournal.confirmedPairing] on
 * [Dispatchers.IO] before attaching listeners so an initial legacy `Absent` snapshot cannot observe
 * an unwarmed cache and wipe stored state.
 */
fun SyncStores.observeAuthorizedPairing(onChange: () -> Unit): SubscriptionHandle {
    val keyed = activeKeyedJournal()
    val lock = Any()
    var cancelled = false
    var pubHandle: SubscriptionHandle? = null
    var removeConfirm: (() -> Unit)? = null
    var removeRefusal: (() -> Unit)? = null
    var scope: CoroutineScope? = null

    fun attachLegacy() {
        val pub = publisher.subscribe { onChange() }
        val conf = journalConfirmationStore.addListener(onChange)
        val ref = pairingRefusalStore?.addListener(onChange)
        val drop = synchronized(lock) {
            if (cancelled) true else {
                pubHandle = pub
                removeConfirm = conf
                removeRefusal = ref
                false
            }
        }
        if (drop) {
            pub.cancel()
            conf()
            ref?.invoke()
        }
    }

    if (keyed == null) {
        attachLegacy()
    } else {
        val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        synchronized(lock) { scope = ioScope }
        ioScope.launch {
            keyed.confirmedPairing()
            if (synchronized(lock) { cancelled }) return@launch
            attachLegacy()
            keyed.observed.combine(keyed.cleared) { o, c -> o to c }.collect {
                if (synchronized(lock) { !cancelled }) onChange()
            }
        }
    }

    return SubscriptionHandle {
        val (pub, conf, ref, io) = synchronized(lock) {
            if (cancelled) return@SubscriptionHandle
            cancelled = true
            Quad(pubHandle, removeConfirm, removeRefusal, scope).also {
                pubHandle = null
                removeConfirm = null
                removeRefusal = null
                scope = null
            }
        }
        pub?.cancel()
        conf?.invoke()
        ref?.invoke()
        io?.cancel()
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

/**
 * Default keyed acquisition closure for background callers. Returns null when keyed pairing is
 * disabled so callers skip the keyed branch completely.
 */
fun SyncStores.defaultAcquireKeyed(): ((() -> Boolean) -> KeyedJournal.Result)? {
    val keyed = activeKeyedJournal() ?: return null
    return { stop -> acquireKeyedWithBriefGate(keyed, expected = null, stop = stop) }
}

/**
 * Acquire a keyed admission for [expected] (or any confirmed pairing if null), reusing an already
 * live admission without taking [SyncDrainGate] and releasing [SyncDrainGate] immediately after a
 * cold reconnect attempt returns. Returns null when keyed pairing is disabled.
 */
fun SyncStores.acquireKeyed(
    expected: PairingGeneration? = null,
    stop: () -> Boolean = { false },
): KeyedJournal.Result? {
    val keyed = activeKeyedJournal() ?: return null
    return acquireKeyedWithBriefGate(keyed, expected, stop)
}

private fun acquireKeyedWithBriefGate(
    journal: KeyedJournal,
    expected: PairingGeneration?,
    stop: () -> Boolean,
): KeyedJournal.Result {
    if (stop()) return KeyedJournal.Unavailable
    when (val live = journal.observed.value) {
        is KeyedJournal.Admission ->
            return if (expected == null || expected == live.pairing) live.result() else KeyedJournal.Unavailable
        is KeyedJournal.Removed ->
            return if (expected == null || expected == live.pairing) live else KeyedJournal.Unavailable
        KeyedJournal.Unavailable -> return KeyedJournal.Unavailable
        KeyedJournal.Empty -> Unit
    }
    if (!SyncDrainGate.tryAcquire()) return KeyedJournal.Unavailable
    return try {
        journal.acquire(expected, stop)
    } finally {
        SyncDrainGate.release()
    }
}
