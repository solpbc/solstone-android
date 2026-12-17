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
import app.solstone.core.pl.browser.JournalBrowserUpstream
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.pl.transport.conscrypt.ConscryptPlHttpClient
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import app.solstone.core.pl.browser.JournalBrowserOriginKeeper
import app.solstone.core.pl.browser.JournalBrowserOriginRecord
import app.solstone.core.pl.browser.JournalBrowserOriginStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

// One owner per graph. All operations that consult storage or dispose run on a worker.
class KeyedJournal internal constructor(private val setup: KeyedSetup) {
    private val state = State()
    val observed = state.observed

    sealed interface Result
    object Empty : Result
    object Unavailable : Result
    class Removed internal constructor(val pairing: PairingGeneration) : Result

    fun acknowledge(receipt: Removed) = state.acknowledge(receipt)

    // The caller holds SyncDrainGate. Never reconnect or consult a legacy client.
    fun forget(entry: Admission): KeyedSetup.Result {
        if (observed.value !== entry || !entry.current()) return KeyedSetup.Stale
        val connected = entry.connection ?: return KeyedSetup.Stale
        return setup.forget(connected, entry::deleteAndRetire)
    }

    internal fun acquire(expected: PairingGeneration?, cancelled: () -> Boolean): Result =
        state.acquire(expected, cancelled) {
            when (val result = setup.rejoin(expected, cancelled)) {
                is KeyedSetup.Connected -> adopt(result, cancelled)
                KeyedSetup.Empty -> Empty
                is KeyedSetup.RemovedDuringRejoin -> state.removal(result.pairing)
                else -> Unavailable
            }
        }

    fun adopt(connected: KeyedSetup.Connected, cancelled: () -> Boolean): Result = connected.use {
        if (!setup.issued(connected)) return Unavailable
        val client = try {
            ConscryptPlHttpClient.fromAdmission(connected)
        } catch (_: KeyedSetup.RemovedDuringTransfer) {
            return state.removal(connected.pairing)
        } catch (_: Exception) {
            return Unavailable
        }
        state.adopt(
            connected.pairing, connected.caFingerprint, client,
            JournalBrowserUpstreamAdapter.ConscryptJournalBrowserUpstream(client),
            { connected.removed }, cancelled, connected, { connected.intact },
        )
    }

    internal class State {
        private val current = MutableStateFlow<Result>(Empty)
        val observed = current.asStateFlow()
        private val joining = AtomicBoolean()

        fun acknowledge(receipt: Removed): Boolean = current.compareAndSet(receipt, Empty)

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
        ): Result {
            val previous = current.value
            val entry = Admission(pairing, ca, http, browser, removed, current, connected, intact)
            if ((previous !== Empty && previous !is Removed) || !current.compareAndSet(previous, Unavailable)) {
                browser.close()
                return Unavailable
            }
            return entry.publish(cancelled)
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
    ) : Result, Closeable {
        private val retiring = AtomicBoolean()
        private val receipt = Removed(pairing)
        // An old localhost URL must never attach to a new admission, even
        // if its device id is identical. Only this admission keeps the port.
        val origins = JournalBrowserOriginKeeper(object : JournalBrowserOriginStore {
            private var record: JournalBrowserOriginRecord? = null
            override fun read() = record
            override fun write(record: JournalBrowserOriginRecord) { this.record = record }
            override fun clear() { record = null }
        })

        internal fun publish(cancelled: () -> Boolean): Result {
            try {
                if (!cancelled() && !upstream.isPoisoned && !cancelled()) {
                    check(active.compareAndSet(Unavailable, this))
                    return if (isAlive()) this else result()
                }
            } finally {
                if (active.value !== this) close()
            }
            return result()
        }

        fun result(): Result {
            if (active.value === this && !retiring.get()) {
                if (!removed() && intact() && !upstream.isPoisoned && active.value === this && !retiring.get()) {
                    return this
                }
                close()
            }
            return if (active.value === receipt) receipt else Unavailable
        }

        fun current(): Boolean = result() === this

        fun isAlive(): Boolean = isAlive(loanClosed = false, cancelled = false)

        internal fun isAlive(loanClosed: Boolean, cancelled: Boolean): Boolean =
            !loanClosed && !cancelled && !retiring.get() && !removed() && intact() && active.value === this

        private fun checkAlive(loanClosed: Boolean = false, cancelled: Boolean = false) {
            if (!isAlive(loanClosed, cancelled)) throw IOException(SESSION_UNUSABLE)
        }

        internal fun deleteAndRetire() {
            check(retiring.compareAndSet(false, true))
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
            if (!retiring.compareAndSet(false, true)) return
            active.compareAndSet(this, Unavailable)
            retire()
        }

        private fun retire() {
            origins.retire()
            // Destroy joins any removal callback. Failure retains the fence and reservation.
            upstream.close()
            active.compareAndSet(Unavailable, if (removed()) receipt else Empty)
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
