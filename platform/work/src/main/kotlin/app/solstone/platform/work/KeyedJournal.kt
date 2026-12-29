// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.revokeClient
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.SESSION_UNUSABLE
import app.solstone.core.pl.StreamingBody
import app.solstone.core.pl.browser.BrowserHttpResponse
import app.solstone.core.pl.browser.BrowserRequestBodySource
import app.solstone.core.pl.browser.BrowserResponseSink
import app.solstone.core.pl.browser.JournalBrowserIdentityException
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.pl.transport.conscrypt.ConscryptPlHttpClient
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

// One owner per graph. All operations that consult storage or dispose run on a worker.
class KeyedJournal private constructor(
    private val setup: KeyedSetup?,
    internal val state: State,
    private val loadConfirmed: () -> KeyedSetup.StoredPairing?,
    private val onCleared: () -> Unit = {},
    private val onOriginInvalidated: () -> Unit = {},
    private val loadVacant: () -> Boolean = { false },
) {
    internal constructor(
        setup: KeyedSetup,
        onCleared: () -> Unit = {},
        onOriginInvalidated: () -> Unit = {},
    ) : this(setup, State(), setup::confirmedPairing, onCleared, onOriginInvalidated, setup::vacant)

    internal companion object {
        fun forTest(
            state: State = State(),
            confirmed: () -> KeyedSetup.StoredPairing? = { null },
            onCleared: () -> Unit = {},
            onOriginInvalidated: () -> Unit = {},
            vacant: () -> Boolean = { false },
        ): KeyedJournal = KeyedJournal(null, state, confirmed, onCleared, onOriginInvalidated, vacant)
    }

    val observed = state.observed
    private val clearedEpoch = MutableStateFlow(0L)
    /** Monotonic counter incremented on explicit Forget (including ForgetPending) and verified removal. */
    val cleared = clearedEpoch.asStateFlow()
    private val sessionEpochState = MutableStateFlow(0L)
    /** Monotonic counter incremented whenever the current keyed browser session is invalidated (not on transient network drops). */
    val sessionEpoch = sessionEpochState.asStateFlow()

    internal class CachedConfirmed(val clearEpoch: Long, val generation: Long, val value: KeyedSetup.StoredPairing?)
    private val cachedConfirmed = AtomicReference(CachedConfirmed(0L, 0L, null))

    internal fun confirmStart(): CachedConfirmed = cachedConfirmed.get()

    internal fun noteOriginInvalidated() {
        sessionEpochState.update { it + 1L }
        runCatching { onOriginInvalidated() }.onFailure { workerLog("w", "keyed origin invalidation callback failed", it) }
    }

    internal fun noteCleared(runCallback: Boolean = true) {
        while (true) {
            val cur = cachedConfirmed.get()
            if (cachedConfirmed.compareAndSet(cur, CachedConfirmed(cur.clearEpoch + 1L, cur.generation + 1L, null))) break
        }
        sessionEpochState.update { it + 1L }
        clearedEpoch.update { it + 1L }
        if (runCallback) runCatching { onCleared() }.onFailure { workerLog("w", "keyed clear callback failed", it) }
    }

    /** Record a verified remote revocation reported outside [acquire] / [forget] (for example setup retry). */
    fun noteRevoked() = noteCleared()

    private fun publish(start: CachedConfirmed, value: KeyedSetup.StoredPairing?): KeyedSetup.StoredPairing? {
        while (true) {
            val cur = cachedConfirmed.get()
            if (cur.clearEpoch != start.clearEpoch) return null
            if (cur.generation != start.generation) return cur.value
            val nextGen = if (value != null || cur.value != null) cur.generation + 1L else cur.generation
            if (cachedConfirmed.compareAndSet(cur, CachedConfirmed(cur.clearEpoch, nextGen, value))) {
                if (cur.value != null && value == null) noteOriginInvalidated()
                return value
            }
        }
    }

    private fun publishAuthoritative(start: CachedConfirmed, value: KeyedSetup.StoredPairing?): KeyedSetup.StoredPairing? {
        while (true) {
            val cur = cachedConfirmed.get()
            if (cur.clearEpoch != start.clearEpoch) return null
            val nextGen = cur.generation + 1L
            if (cachedConfirmed.compareAndSet(cur, CachedConfirmed(cur.clearEpoch, nextGen, value))) {
                if (cur.value != null && value == null) noteOriginInvalidated()
                return value
            }
        }
    }

    /** Wait-free read of the last confirmed stored pairing loaded off the main thread. */
    fun peekConfirmedPairing(): KeyedSetup.StoredPairing? = cachedConfirmed.get().value

    /**
     * Load and cache the confirmed stored pairing summary. Call off the main thread.
     * Never resurrects a pairing cleared while [loadConfirmed] was executing, and never lets a
     * stale empty read overwrite a newer published pairing.
     */
    fun confirmedPairing(): KeyedSetup.StoredPairing? {
        val start = cachedConfirmed.get()
        val loaded = loadConfirmed()
        return publish(start, loaded)
    }

    /** See [KeyedSetup.vacant]. Call off the main thread. */
    fun vacant(): Boolean = loadVacant()

    /**
     * Atomically reads the currently admitted pairing together with the session epoch that authorizes it.
     * Because an invalidating admission flips its retire state before advancing [sessionEpoch],
     * re-checking [sessionEpoch] after [Admission.isAlive] guarantees a dying admission can never
     * be paired with a newer epoch.
     */
    fun currentBrowserViewer(): Pair<PairingGeneration, Long>? {
        val epoch = sessionEpoch.value
        val live = (observed.value as? Admission)?.takeIf { it.isAlive() } ?: return null
        if (sessionEpoch.value != epoch) return null
        return live.pairing to epoch
    }

    /**
     * Whether [expected] is still the active keyed pairing for browser session [startEpoch].
     * Stays true across a clean network drop so the open page survives until reconnect; flips false
     * immediately on revocation, forget, loss of integrity, storage clearing, or pairing replacement.
     */
    fun pairingStillCurrent(expected: PairingGeneration, startEpoch: Long): Boolean {
        if (sessionEpoch.value != startEpoch) return false
        val cur = observed.value
        if (sessionEpoch.value != startEpoch) return false
        val ok = when (cur) {
            is Admission -> cur.pairing == expected && (cur.isAlive() || cur.isDropped())
            is Removed -> false
            Empty, Unavailable -> peekConfirmedPairing()?.pairing == expected
        }
        return ok && sessionEpoch.value == startEpoch
    }

    /**
     * Opens a browser upstream for [expected] under session [startEpoch].
     * Throws [JournalBrowserIdentityException] when the pairing or session epoch is no longer valid
     * (terminating the browser session), or plain [IOException] when only the connection is offline
     * (yielding HTTP 502 while keeping the open page alive).
     */
    fun browserUpstream(expected: PairingGeneration, startEpoch: Long): JournalBrowserUpstream {
        if (!pairingStillCurrent(expected, startEpoch)) throw JournalBrowserIdentityException()
        val live = observed.value as? Admission ?: run {
            if (!pairingStillCurrent(expected, startEpoch)) throw JournalBrowserIdentityException()
            throw IOException(SESSION_UNUSABLE)
        }
        if (live.pairing != expected) throw JournalBrowserIdentityException()
        val loan = try {
            live.browser()
        } catch (failure: IOException) {
            if (!pairingStillCurrent(expected, startEpoch)) throw JournalBrowserIdentityException()
            throw failure
        }
        if (!pairingStillCurrent(expected, startEpoch)) {
            loan.close()
            throw JournalBrowserIdentityException()
        }
        return loan
    }

    sealed interface Result
    object Empty : Result
    object Unavailable : Result
    class Removed internal constructor(val pairing: PairingGeneration) : Result

    fun acknowledge(receipt: Removed): Boolean =
        // Callers may acknowledge on the main thread; off-main-thread removal transitions already ran onCleared.
        state.acknowledge(receipt) { noteCleared(runCallback = false) }

    // The caller holds SyncDrainGate. Never reconnect or consult a legacy client.
    fun forget(entry: Admission): KeyedSetup.Result {
        if (observed.value !== entry || !entry.current()) return KeyedSetup.Stale
        val connected = entry.connection ?: return KeyedSetup.Stale
        val ownerSetup = checkNotNull(setup)
        return ownerSetup.forget(connected, entry::deleteAndRetire).also {
            if (it === KeyedSetup.Empty || it === KeyedSetup.ForgetPending || it === KeyedSetup.Revoked) {
                noteCleared()
            }
        }
    }

    fun forgetOffline(view: KeyedSetup.Offline): KeyedSetup.Result = checkNotNull(setup).forget(view).also {
        if (it === KeyedSetup.Empty || it === KeyedSetup.ForgetPending) noteCleared()
    }

    fun retryForget(): KeyedSetup.Result = checkNotNull(setup).retryForget().also {
        if (it === KeyedSetup.Empty || it === KeyedSetup.ForgetPending) noteCleared()
    }

    internal fun onConfirmedEmpty(start: CachedConfirmed): Result {
        publishAuthoritative(start, null)
        return Empty
    }

    fun acquire(expected: PairingGeneration?, cancelled: () -> Boolean): Result =
        state.acquire(expected, cancelled) {
            val ownerSetup = setup ?: return@acquire Empty
            val start = cachedConfirmed.get()
            when (val result = ownerSetup.rejoin(expected, cancelled)) {
                is KeyedSetup.Connected -> adopt(result, cancelled)
                KeyedSetup.Empty -> onConfirmedEmpty(start)
                is KeyedSetup.RemovedDuringRejoin -> {
                    noteCleared()
                    state.removal(result.pairing)
                }
                else -> Unavailable
            }
        }

    fun adopt(connected: KeyedSetup.Connected, cancelled: () -> Boolean): Result = connected.use {
        if (setup?.issued(connected) != true) return Unavailable
        val client = try {
            ConscryptPlHttpClient.fromAdmission(connected)
        } catch (_: KeyedSetup.RemovedDuringTransfer) {
            noteCleared()
            return state.removal(connected.pairing)
        } catch (_: Exception) {
            return Unavailable
        }
        adoptClient(
            pairing = connected.pairing,
            caFingerprint = connected.caFingerprint,
            http = client,
            browser = JournalBrowserUpstreamAdapter.ConscryptJournalBrowserUpstream(client),
            removed = { connected.removed },
            cancelled = cancelled,
            connected = connected,
            intact = { connected.intact },
            pairingIntact = { connected.pairingIntact },
            isRelay = connected.isRelay,
            relayOrigin = connected.relayOrigin,
        )
    }

    internal fun adoptClient(
        pairing: PairingGeneration,
        caFingerprint: String,
        http: PlHttpClient,
        browser: JournalBrowserUpstream,
        removed: () -> Boolean,
        cancelled: () -> Boolean,
        connected: KeyedSetup.Connected? = null,
        intact: () -> Boolean = { true },
        pairingIntact: () -> Boolean = intact,
        isRelay: Boolean = false,
        relayOrigin: String? = null,
        onBeforePublishHook: () -> Unit = {},
    ): Result = state.adopt(
        pairing = pairing,
        ca = caFingerprint,
        http = http,
        browser = browser,
        removed = removed,
        cancelled = cancelled,
        connected = connected,
        intact = intact,
        pairingIntact = pairingIntact,
        isRelay = isRelay,
        relayOrigin = relayOrigin,
        onRemoved = { noteCleared() },
        onSessionInvalidated = { noteOriginInvalidated() },
        onFenceAcquired = {
            val adoptedStart = cachedConfirmed.get()
            val publishConfirmed: () -> Unit = {
                onBeforePublishHook()
                publishAuthoritative(
                    adoptedStart,
                    KeyedSetup.StoredPairing(pairing, caFingerprint, isRelay, relayOrigin),
                )
            }
            publishConfirmed
        },
    )

    internal class State {
        private val current = MutableStateFlow<Result>(Empty)
        val observed = current.asStateFlow()
        private val joining = AtomicBoolean()

        fun acknowledge(receipt: Removed, beforeRelease: () -> Unit = {}): Boolean {
            if (!current.compareAndSet(receipt, Unavailable)) return false
            try {
                beforeRelease()
            } finally {
                current.compareAndSet(Unavailable, Empty)
            }
            return true
        }

        fun removal(pairing: PairingGeneration): Result {
            val receipt = Removed(pairing)
            return if (current.compareAndSet(Empty, receipt)) receipt else Unavailable
        }

        fun acquire(expected: PairingGeneration?, cancelled: () -> Boolean, rejoin: () -> Result): Result {
            if (cancelled()) return Unavailable
            when (val live = current.value) {
                is Admission -> return if (expected == null || expected == live.pairing) live.result() else Unavailable
                is Removed -> return if (expected == null || expected == live.pairing) live else Unavailable
                Unavailable -> return Unavailable
                Empty -> Unit
            }
            if (!joining.compareAndSet(false, true)) return Unavailable
            try {
                if (current.value !== Empty) return Unavailable
                return rejoin()
            } finally {
                joining.set(false)
            }
        }

        fun adopt(
            pairing: PairingGeneration, ca: String, http: PlHttpClient, browser: JournalBrowserUpstream,
            removed: () -> Boolean, cancelled: () -> Boolean,
            connected: KeyedSetup.Connected? = null,
            intact: () -> Boolean = { true },
            pairingIntact: () -> Boolean = intact,
            isRelay: Boolean = false,
            relayOrigin: String? = null,
            onRemoved: () -> Unit = {},
            onSessionInvalidated: () -> Unit = {},
            onFenceAcquired: () -> (() -> Unit) = { {} },
        ): Result {
            val previous = current.value
            val entry = Admission(
                pairing, ca, http, browser, removed, current, connected, intact, pairingIntact,
                isRelay, relayOrigin, onRemoved, onSessionInvalidated,
            )
            if ((previous !== Empty && previous !is Removed) || !current.compareAndSet(previous, Unavailable)) {
                browser.close()
                return Unavailable
            }
            val beforePublish = onFenceAcquired()
            return entry.publish(cancelled, beforePublish)
        }
    }

    // A reconnect may have the same on-disk revision. Each loan stays bound to
    // this object, including while its last completion races a new admission.
    class Admission internal constructor(
        val pairing: PairingGeneration,
        val caFingerprint: String,
        private val http: PlHttpClient,
        private val upstream: JournalBrowserUpstream,
        private val removed: () -> Boolean,
        private val active: MutableStateFlow<Result>,
        internal val connection: KeyedSetup.Connected?,
        private val intact: () -> Boolean = { true },
        private val pairingIntact: () -> Boolean = intact,
        val isRelay: Boolean = false,
        val relayOrigin: String? = null,
        private val onRemoved: () -> Unit = {},
        private val onSessionInvalidated: () -> Unit = {},
    ) : Result, Closeable {
        private enum class RetireState { LIVE, DROPPED, INVALIDATED }

        private val retireState = AtomicReference(RetireState.LIVE)
        private val receipt = Removed(pairing)

        internal fun publish(cancelled: () -> Boolean, beforePublish: () -> Unit = {}): Result {
            try {
                if (!cancelled() && !upstream.isPoisoned && !cancelled() && intact() && !removed()) {
                    beforePublish()
                    check(active.compareAndSet(Unavailable, this))
                    return if (isAlive()) this else result()
                }
            } finally {
                if (active.value !== this) close()
            }
            return result()
        }

        fun result(): Result {
            if (active.value === this && retireState.get() == RetireState.LIVE) {
                if (!removed() && intact() && !upstream.isPoisoned && active.value === this && retireState.get() == RetireState.LIVE) {
                    return this
                }
                close()
            }
            return if (active.value === receipt) receipt else Unavailable
        }

        fun current(): Boolean = result() === this

        fun isAlive(): Boolean = isAlive(loanClosed = false, cancelled = false)

        /** Only the connection ended. Nothing has said that the pairing did. */
        fun isDropped(): Boolean = retireState.get() == RetireState.DROPPED && !removed() && pairingIntact()

        internal fun isAlive(loanClosed: Boolean, cancelled: Boolean): Boolean =
            !loanClosed && !cancelled && retireState.get() == RetireState.LIVE && !removed() && intact() && active.value === this

        private fun checkAlive(loanClosed: Boolean = false, cancelled: Boolean = false) {
            if (!isAlive(loanClosed, cancelled)) throw IOException(SESSION_UNUSABLE)
        }

        internal fun deleteAndRetire() {
            check(retireState.compareAndSet(RetireState.LIVE, RetireState.INVALIDATED))
            onSessionInvalidated()
            check(active.compareAndSet(this, Unavailable))
            try {
                // Only this admitted client and its own public id. The local decision
                // stands even when the journal closes the leg without a response.
                revokeClient(http, pairing.clientCertFingerprint)
            } finally {
                retire()
            }
        }

        override fun close() {
            val target = if (intact() && !removed()) RetireState.DROPPED else RetireState.INVALIDATED
            if (!retireState.compareAndSet(RetireState.LIVE, target)) return
            if (target == RetireState.DROPPED && (!intact() || removed())) {
                retireState.set(RetireState.INVALIDATED)
            }
            if (retireState.get() == RetireState.INVALIDATED) {
                onSessionInvalidated()
            }
            active.compareAndSet(this, Unavailable)
            retire()
        }

        private fun retire() {
            try {
                // Destroy joins any removal callback. Failure retains the fence and reservation.
                upstream.close()
            } catch (t: Throwable) {
                if (retireState.getAndSet(RetireState.INVALIDATED) != RetireState.INVALIDATED) {
                    onSessionInvalidated()
                }
                throw t
            }
            val wasRemoved = removed()
            // Run onRemoved while active is still Unavailable so no observer or acknowledge/re-pair can race it.
            if (wasRemoved) {
                retireState.set(RetireState.INVALIDATED)
                try {
                    onRemoved()
                } finally {
                    active.compareAndSet(Unavailable, receipt)
                }
            } else {
                // Check pairingIntact (guard integrity) rather than intact (!closed && guard), because
                // upstream.close() legitimately closes the connection handle on a clean network drop.
                if (retireState.get() == RetireState.DROPPED && !pairingIntact() &&
                    retireState.getAndSet(RetireState.INVALIDATED) != RetireState.INVALIDATED
                ) {
                    onSessionInvalidated()
                }
                active.compareAndSet(Unavailable, Empty)
            }
        }

        private fun checkLoan(closed: Boolean) {
            if (closed || !current()) throw IOException(SESSION_UNUSABLE)
        }

        internal fun upload(cancelled: () -> Boolean = { false }): CloseablePlHttpClient {
            checkLoan(false)
            return object : CloseablePlHttpClient {
                private val closed = AtomicBoolean()
                override fun close() { closed.set(true) }

                override fun request(
                    method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int,
                ): HttpResponse {
                    checkLoan(closed.get() || cancelled())
                    return http.request(method, path, headers, body, maxResponseBytes).also { checkAlive(closed.get(), cancelled()) }
                }

                override fun requestStreaming(
                    method: String, path: String, headers: Map<String, String>, body: StreamingBody, maxResponseBytes: Int,
                ): HttpResponse {
                    try {
                        checkLoan(closed.get() || cancelled())
                    } catch (failure: Throwable) {
                        body.close()
                        throw failure
                    }
                    // Do not destroy the shared session from inside its writer.
                    // Throwing here cancels just this stream. The transport closes the body.
                    val guarded = object : StreamingBody by body {
                        override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                            checkAlive(closed.get(), cancelled())
                            return body.readChunk(target, offset, length).also { checkAlive(closed.get(), cancelled()) }
                        }
                    }
                    return http.requestStreaming(method, path, headers, guarded, maxResponseBytes)
                        .also { checkAlive(closed.get(), cancelled()) }
                }
            }
        }

        fun probe(): Boolean = upload().use {
            it.request("GET", "/app/network/api/status", emptyMap(), null).status == 200
        }

        fun browser(): JournalBrowserUpstream {
            checkLoan(false)
            return object : JournalBrowserUpstream {
                private val closed = AtomicBoolean()
                override fun close() { closed.set(true) }
                override val isPoisoned get() = closed.get() || !current()

                override fun request(
                    method: String, path: String, headers: Map<String, String>, body: ByteArray?,
                ): BrowserHttpResponse {
                    checkLoan(closed.get())
                    return upstream.request(method, path, headers, body).also { checkAlive(closed.get()) }
                }

                override fun requestStreaming(
                    method: String, path: String, headers: List<Pair<String, String>>,
                    bodySource: BrowserRequestBodySource?, responseSink: BrowserResponseSink,
                ) {
                    checkLoan(closed.get())
                    // Do not destroy the shared session from inside its reader callbacks.
                    // Transport poisoning without retirement is caught at the next current()
                    // or pool release check.
                    upstream.requestStreaming(method, path, headers, bodySource, object : BrowserResponseSink by responseSink {
                        override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                            checkAlive(closed.get())
                            responseSink.onStatusAndHeaders(status, reason, headers)
                        }

                        override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                            checkAlive(closed.get())
                            responseSink.onBodyChunk(chunk, offset, length)
                        }

                        override fun onTrailers(trailers: List<Pair<String, String>>) {
                            checkAlive(closed.get())
                            responseSink.onTrailers(trailers)
                        }

                        override fun onComplete() {
                            checkAlive(closed.get())
                            responseSink.onComplete()
                        }
                    })
                }
            }
        }
    }
}
