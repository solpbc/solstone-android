// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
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
import java.util.concurrent.atomic.AtomicReference

// One owner per graph. All operations that consult storage or dispose run on a worker.
internal class KeyedJournal(private val setup: KeyedSetup) {
    private val state = State()

    sealed interface Result
    object Empty : Result
    object Unavailable : Result
    class Removed internal constructor(val pairing: PairingGeneration) : Result

    fun acknowledge(receipt: Removed) = state.acknowledge(receipt)

    fun acquire(expected: PairingGeneration?, cancelled: () -> Boolean): Result =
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
            { connected.removed }, cancelled,
        )
    }

    internal class State {
        private val current = AtomicReference<Result>(Empty)
        private val joining = AtomicBoolean()

        fun acknowledge(receipt: Removed): Boolean = current.compareAndSet(receipt, Empty)

        fun removal(pairing: PairingGeneration): Result {
            val receipt = Removed(pairing)
            return if (current.compareAndSet(Empty, receipt)) receipt else Unavailable
        }

        fun acquire(expected: PairingGeneration?, cancelled: () -> Boolean, rejoin: () -> Result): Result {
            if (cancelled()) return Unavailable
            when (val live = current.get()) {
                is Admission -> return if (expected == null || expected == live.pairing) live.result() else Unavailable
                is Removed -> return if (expected == null || expected == live.pairing) live else Unavailable
                Unavailable -> return Unavailable
                Empty -> Unit
            }
            if (!joining.compareAndSet(false, true)) return Unavailable
            try {
                if (current.get() !== Empty) return Unavailable
                return rejoin()
            } finally {
                joining.set(false)
            }
        }

        fun adopt(
            pairing: PairingGeneration, ca: String, http: PlHttpClient, browser: JournalBrowserUpstream,
            removed: () -> Boolean, cancelled: () -> Boolean,
        ): Result {
            val previous = current.get()
            val entry = Admission(pairing, ca, http, browser, removed, current)
            if ((previous !== Empty && previous !is Removed) || !current.compareAndSet(previous, entry)) {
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
        private val active: AtomicReference<Result>,
    ) : Result, Closeable {
        private val retiring = AtomicBoolean()
        private val receipt = Removed(pairing)
        private val ready = AtomicBoolean()

        internal fun publish(cancelled: () -> Boolean): Result {
            try {
                if (!cancelled() && !upstream.isPoisoned && !cancelled()) ready.set(true)
            } finally {
                if (!ready.get()) close()
            }
            return result()
        }

        fun result(): Result {
            if (ready.get() && active.get() === this && !retiring.get()) {
                if (!removed() && !upstream.isPoisoned && active.get() === this && !retiring.get()) {
                    return this
                }
                close()
            }
            return if (active.get() === receipt) receipt else Unavailable
        }

        fun current(): Boolean = result() === this

        override fun close() {
            if (!retiring.compareAndSet(false, true)) return
            // Destroy joins any removal callback. Failure retains the fence and reservation.
            upstream.close()
            active.compareAndSet(this, if (removed()) receipt else Empty)
        }

        private fun checkLoan(closed: Boolean) {
            if (closed || !current()) throw IOException(SESSION_UNUSABLE)
        }

        fun upload(cancelled: () -> Boolean = { false }): CloseablePlHttpClient {
            checkLoan(false)
            return object : CloseablePlHttpClient {
                private val closed = AtomicBoolean()
                override fun close() { closed.set(true) }

                override fun request(
                    method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int,
                ): HttpResponse {
                    checkLoan(closed.get() || cancelled())
                    return http.request(method, path, headers, body, maxResponseBytes).also { checkLoan(closed.get() || cancelled()) }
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
                        private fun checkWriter() {
                            if (closed.get() || cancelled() || retiring.get() || removed() ||
                                active.get() !== this@Admission
                            ) throw IOException(SESSION_UNUSABLE)
                        }

                        override fun readChunk(target: ByteArray, offset: Int, length: Int): Int {
                            checkWriter()
                            return body.readChunk(target, offset, length).also { checkWriter() }
                        }
                    }
                    return http.requestStreaming(method, path, headers, guarded, maxResponseBytes)
                        .also { checkLoan(closed.get() || cancelled()) }
                }
            }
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
                    return upstream.request(method, path, headers, body).also { checkLoan(closed.get()) }
                }

                override fun requestStreaming(
                    method: String, path: String, headers: List<Pair<String, String>>,
                    bodySource: BrowserRequestBodySource?, responseSink: BrowserResponseSink,
                ) {
                    checkLoan(closed.get())
                    upstream.requestStreaming(method, path, headers, bodySource, object : BrowserResponseSink by responseSink {
                        override fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>) {
                            checkLoan(closed.get())
                            responseSink.onStatusAndHeaders(status, reason, headers)
                        }

                        override fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int) {
                            checkLoan(closed.get())
                            responseSink.onBodyChunk(chunk, offset, length)
                        }

                        override fun onTrailers(trailers: List<Pair<String, String>>) {
                            checkLoan(closed.get())
                            responseSink.onTrailers(trailers)
                        }

                        override fun onComplete() {
                            checkLoan(closed.get())
                            responseSink.onComplete()
                        }
                    })
                }
            }
        }
    }
}
