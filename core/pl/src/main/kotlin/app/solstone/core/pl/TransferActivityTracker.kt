// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import java.io.Closeable

/**
 * Rolling monotonic-clock byte-transfer window and active in-flight transfer counter
 * shared across Android sync/upload transports.
 *
 * Active `syncing` requires either a streaming upload currently in flight or bytes
 * confirmed transferred within [windowMs] (default 15,000 ms). Read-only probes,
 * capability checks, and retry backoff sleeps never activate this tracker.
 */
class TransferActivityTracker(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private data class ByteSample(val timestampMs: Long, val bytes: Long)

    private val lock = Any()
    private var inFlightCount = 0
    private val samples = ArrayList<ByteSample>()
    private val listeners = LinkedHashSet<() -> Unit>()

    fun addOnChangeListener(listener: () -> Unit): AutoCloseable {
        synchronized(lock) {
            listeners.add(listener)
        }
        return AutoCloseable {
            synchronized(lock) {
                listeners.remove(listener)
            }
        }
    }

    private fun snapshotListenersLocked(): List<() -> Unit> {
        if (listeners.isEmpty()) return emptyList()
        return listeners.toList()
    }

    fun inFlight(): Int = synchronized(lock) { inFlightCount }

    fun <T> withTransfer(block: () -> T): T {
        val enterListeners = synchronized(lock) {
            val wasZero = inFlightCount == 0
            inFlightCount += 1
            if (wasZero) snapshotListenersLocked() else emptyList()
        }
        enterListeners.forEach { it.invoke() }
        try {
            return block()
        } finally {
            val exitListeners = synchronized(lock) {
                inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
                if (inFlightCount == 0) snapshotListenersLocked() else emptyList()
            }
            exitListeners.forEach { it.invoke() }
        }
    }

    /**
     * Records confirmed transferred bytes into the rolling window.
     * Call only after an upload receives a confirmed 2xx reply (never on 4xx/5xx or I/O failures).
     */
    fun recordTransferredBytes(bytes: Long, atMs: Long = clockMs()) {
        if (bytes <= 0L) return
        val toNotify = synchronized(lock) {
            pruneLocked(atMs)
            samples.add(ByteSample(atMs, bytes))
            snapshotListenersLocked()
        }
        toNotify.forEach { it.invoke() }
    }

    fun nowMs(): Long = clockMs()

    fun isActivelyTransferring(nowMs: Long = clockMs()): Boolean = synchronized(lock) {
        pruneLocked(nowMs)
        inFlightCount > 0 || samples.isNotEmpty()
    }

    fun recentBytesPerSecond(nowMs: Long = clockMs()): Double = synchronized(lock) {
        pruneLocked(nowMs)
        if (samples.isEmpty() || windowMs <= 0L) return@synchronized 0.0
        val total = samples.sumOf { it.bytes }
        total.toDouble() / (windowMs.toDouble() / 1_000.0)
    }

    /**
     * Exact monotonic instant when [isActivelyTransferring] flips from `true` to `false` if no
     * new bytes arrive. Returns `null` while a transfer is in flight or when already idle.
     */
    fun nextDecayAtMs(nowMs: Long = clockMs()): Long? = synchronized(lock) {
        pruneLocked(nowMs)
        if (inFlightCount > 0 || samples.isEmpty()) return@synchronized null
        val newest = samples.maxOf { it.timestampMs }
        val expiry = newest + windowMs
        if (expiry > nowMs) expiry else null
    }

    private fun pruneLocked(nowMs: Long) {
        val cutoff = nowMs - windowMs
        samples.removeAll { it.timestampMs <= cutoff }
    }

    companion object {
        const val DEFAULT_WINDOW_MS: Long = 15_000L
    }
}

/**
 * [PlHttpClient] decorator that tracks streaming data uploads on [tracker] while leaving
 * read-only and control [request] calls untouched, and preserves [Closeable] forwarding so
 * wrapping a transport client never leaks sockets, WebSockets, or memory-ledger handles.
 */
class TransferTrackingPlHttpClient(
    private val delegate: PlHttpClient,
    private val tracker: TransferActivityTracker,
) : PlHttpClient, Closeable {
    override fun request(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: ByteArray?,
        maxResponseBytes: Int,
    ): HttpResponse = delegate.request(method, path, headers, body, maxResponseBytes)

    override fun requestStreaming(
        method: String,
        path: String,
        headers: Map<String, String>,
        body: StreamingBody,
        maxResponseBytes: Int,
    ): HttpResponse {
        val declaredLength = body.contentLength
        return tracker.withTransfer {
            val response = delegate.requestStreaming(method, path, headers, body, maxResponseBytes)
            if (response.status in 200..299 && declaredLength > 0L) {
                tracker.recordTransferredBytes(declaredLength)
            }
            response
        }
    }

    override fun close() {
        (delegate as? Closeable)?.close()
    }
}
