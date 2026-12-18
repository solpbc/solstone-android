// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.pl.DialEventLog
import app.solstone.core.pl.DialOutcome
import app.solstone.core.pl.JournalAttempt
import app.solstone.core.pl.JournalRefusalException
import app.solstone.core.pl.JournalVerdictListener
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.UnknownJournalSightings
import app.solstone.core.pl.displayAddress
import app.solstone.core.pl.journalRefusalIn
import app.solstone.core.pl.unknownJournalIn
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

private const val MAX_ACTIVE_DIALS = 4
private val STAGGER_NANOS = TimeUnit.MILLISECONDS.toNanos(750)

/**
 * Only the direct session opens overlap. A native verdict precedes the return from connect,
 * sometimes by the whole teardown of a refused session. Reserve its leg at the callback.
 * No dial thread runs HTTP or relay maintenance. A losing blocking native call can outlive
 * the selection until its own timeout, and must dispose of any client it returns.
 */
internal class DirectSyncDial(
    private val attempt: JournalAttempt,
    private val log: DialEventLog?,
    private val sightings: UnknownJournalSightings = DialDiagnostics.sightings,
    private val nanoTime: () -> Long = System::nanoTime,
) {
    // The caller alone owns fallback. Abandoning a race never exhausts its addresses.
    private var exhausted = false

    fun canFallBack(credentials: SyncCredentials.Ready, mutator: IdentityMutator): Boolean =
        (credentials.directCandidates.size <= 1 || exhausted) && !attempt.decided &&
            !SyncDrainGate.closed() && !Thread.currentThread().isInterrupted &&
            transportAccessStillCurrent(credentials.transport, credentials.identity, null, mutator)

    fun openWorkerClient(
        transport: SyncTransport,
        credentials: SyncCredentials.Ready,
        mutator: IdentityMutator,
        customOpen: ((SyncTransport, ClientCredential) -> PlHttpClient)?,
        cancelled: () -> Boolean = { false },
        onSelected: (SyncTransport.Direct) -> Unit = {},
    ): CloseablePlHttpClient {
        fun open(route: SyncTransport, listener: JournalVerdictListener): CloseablePlHttpClient =
            toCloseableClient(
                customOpen?.invoke(route, credentials.credential)
                    ?: openSyncClient(route, credentials.credential, listener),
            )

        if (transport is SyncTransport.Relay || credentials.directCandidates.size <= 1) {
            return recordDial(log, transport, epoch) { open(transport, attempt) }
        }
        val (winner, client) = connect(
            credentials.directCandidates.map { SyncTransport.Direct(it) },
            current = {
                !cancelled() && !SyncDrainGate.closed() &&
                    transportAccessStillCurrent(transport, credentials.identity, null, mutator)
            },
            open = ::open,
        )
        onSelected(winner)
        return client
    }

    // Sample once before checking access. A re-pair during any check must invalidate all legs.
    private val epoch = sightings.epoch
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var active = 0
    private var nextStart = 0L
    private var winner: Leg? = null
    private var finished = false
    private var result: Result<CloseablePlHttpClient>? = null
    private var lastFailure: IOException? = null

    private inner class Leg(val route: SyncTransport.Direct) : JournalVerdictListener {
        override fun onAccepted() = claim { attempt.onAccepted() }
        override fun onRefused(refusal: JournalRefusalException) = claim { attempt.onRefused(refusal) }

        private fun claim(record: () -> Unit) = lock.withLock {
            if (!finished && winner == null) {
                winner = this
                lastFailure?.let { attempt.legFailed(it) }
                lastFailure = null
                record()
            }
        }

        fun complete(opened: Result<CloseablePlHttpClient>) {
            val keep = lock.withLock {
                active--
                val error = opened.exceptionOrNull()
                val endpoint = route.endpoint
                if (finished || (winner != null && winner !== this)) {
                    // A different peer still matters to the owner. Keep its notice without
                    // changing the selected address, verdict, or a newer pairing's sightings.
                    error?.let(::unknownJournalIn)?.let { unknown ->
                        sightings.seen(displayAddress(endpoint.host, endpoint.port), unknown.claimedJournalId, epoch)
                    }
                    return@withLock false
                }
                if (error != null) {
                    log?.recordFailure(endpoint.host, endpoint.port, error, startedAt = epoch)
                    if (winner == null && error is IOException && journalRefusalIn(error) == null) {
                        lastFailure?.let { attempt.legFailed(it) }
                        lastFailure = error
                        nextStart = nanoTime()
                        changed.signal()
                        return@withLock false
                    }
                    if (journalRefusalIn(error) != null) claim { attempt.legFailed(error) }
                }
                winner = this
                result = opened
                changed.signal()
                true
            }
            if (!keep) opened.getOrNull()?.close()
        }
    }

    fun connect(
        routes: List<SyncTransport.Direct>,
        current: () -> Boolean,
        open: (SyncTransport.Direct, JournalVerdictListener) -> CloseablePlHttpClient,
    ): Pair<SyncTransport.Direct, CloseablePlHttpClient> {
        var handedOff = false
        try {
            return lock.withLock {
                val pending = routes.iterator()
                nextStart = nanoTime()
                while (result == null) {
                    if (Thread.currentThread().isInterrupted || !current()) throw InterruptedIOException()
                    if (winner == null && active == 0 && !pending.hasNext()) {
                        exhausted = true
                        throw lastFailure ?: IOException("no direct address")
                    }
                    val canStart = winner == null && active < MAX_ACTIVE_DIALS && pending.hasNext()
                    val remaining = nextStart - nanoTime()
                    if (canStart && (active == 0 || remaining <= 0)) {
                        val leg = Leg(pending.next())
                        active++
                        nextStart = nanoTime() + STAGGER_NANOS
                        thread(name = "direct-sync", isDaemon = true) {
                            if (lock.withLock { finished || winner != null }) return@thread
                            leg.complete(runCatching { open(leg.route, leg) })
                        }
                    } else {
                        val limit = TimeUnit.MILLISECONDS.toNanos(500)
                        changed.awaitNanos(if (canStart) minOf(limit, remaining) else limit)
                    }
                }
                val selected = checkNotNull(winner)
                lastFailure?.let { attempt.legFailed(it) }
                val client = checkNotNull(result).getOrThrow()
                if (Thread.currentThread().isInterrupted || !current()) throw InterruptedIOException()
                val route = selected.route
                log?.record(route.endpoint.host, route.endpoint.port, DialOutcome.CONNECTED, startedAt = epoch)
                handedOff = true
                route to client
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        } finally {
            val unused = lock.withLock {
                finished = true
                if (handedOff) null else result?.getOrNull()
            }
            unused?.close()
        }
    }
}
