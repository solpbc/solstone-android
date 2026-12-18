// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import app.solstone.core.crypto.CaPinException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * What happened when the app dialed one address.
 *
 * [key] is the diagnostic word written to the event log; it is not owner copy.
 */
enum class DialOutcome(val key: String) {
    /** Nothing answered: a timeout, no route, or a name that did not resolve. */
    NO_ANSWER("no-answer"),

    /** Something answered, but it could not prove it is the owner's journal (TLS or pin). */
    NOT_VERIFIED("not-verified"),

    /** Anything else that stopped the connection. Never a timeout. */
    FAILED("failed"),

    /**
     * A peer answered whose certificate does not chain to the paired journal's CA: a different
     * journal at a saved address, or this journal after its CA changed.
     */
    UNKNOWN_JOURNAL("unknown-journal"),

    /** The address answered and proved itself. Logged only when it is a change. */
    CONNECTED("connected"),
}

/** Maps a dial failure to its outcome, looking through wrapping exceptions. */
fun classifyDialFailure(failure: Throwable): DialOutcome {
    val chain = generateSequence(failure) { it.cause }.take(16).toList()
    return when {
        chain.any { it is UnknownJournalException } -> DialOutcome.UNKNOWN_JOURNAL
        chain.any {
            it is SocketTimeoutException || it is NoRouteToHostException || it is UnknownHostException
        } -> DialOutcome.NO_ANSWER
        chain.any { it is CaPinException || it is SSLException } -> DialOutcome.NOT_VERIFIED
        else -> DialOutcome.FAILED
    }
}

/**
 * `host:port` as an owner reads it, with an IPv6 literal bracketed (a `%zone` stays inside).
 */
fun displayAddress(host: String, port: Int): String {
    val bracketed = if (host.count { it == ':' } >= 2 && !host.startsWith("[")) "[$host]" else host
    return "$bracketed:$port"
}

/**
 * One dial event line.
 *
 * ⛔ Built from the explicit host, port and outcome only. Never pass a transport, pairing or link
 * object's text here: a relay transport's `toString` carries its device token and instance ID,
 * and a pair link carries its nonce.
 */
fun formatDialEvent(host: String, port: Int, outcome: DialOutcome): String =
    "kind=dial host=${host.filterNot(Char::isWhitespace)} port=$port outcome=${outcome.key}"

private fun isJournalIdText(text: String): Boolean =
    text.length in 1..64 && text.all { it.isLetterOrDigit() || it == '-' }

/**
 * Writes dial events to the diagnostic log: every failure, and a success only when it is a change
 * (the first one, one after a failure, or one at a different address). A healthy sync that dials
 * the same address every few minutes therefore writes nothing, so the capped log keeps room for
 * other events.
 */
class DialEventLog(
    private val sightings: UnknownJournalSightings? = null,
    private val emit: (String) -> Unit,
) {
    private val lock = Any()
    private var lastConnected: Pair<String, Int>? = null

    /** The address this process last connected to, unless a dial has failed since. */
    fun lastConnectedAddress(): Pair<String, Int>? = synchronized(lock) { lastConnected }

    /** Where sightings stand now; a dial passes this back, so one overtaken by a re-pair says nothing. */
    fun sightingEpoch(): Long? = sightings?.epoch

    /** [throughRelay] says [host]:[port] is the relay's own address, not one the journal answers at. */
    fun record(
        host: String,
        port: Int,
        outcome: DialOutcome,
        throughRelay: Boolean = false,
        startedAt: Long? = sightingEpoch(),
    ) {
        if (sightings != null && startedAt != null && startedAt != sightings.epoch) return
        if (outcome == DialOutcome.CONNECTED) {
            sightings?.let { it.reached(sightingAddress(host, port, throughRelay), startedAt ?: it.epoch) }
        }
        recordDial(host, port, outcome)
    }

    /**
     * A dial made to pair, to whatever the link names and pinned to that link's CA. It says nothing
     * about the paired journal, so it neither ends a sighting nor starts one.
     */
    fun recordPairDial(host: String, port: Int, outcome: DialOutcome) = recordDial(host, port, outcome)

    private fun recordDial(host: String, port: Int, outcome: DialOutcome) {
        val line = synchronized(lock) {
            if (outcome == DialOutcome.CONNECTED) {
                val address = host to port
                if (lastConnected == address) return
                lastConnected = address
            } else {
                lastConnected = null
            }
            formatDialEvent(host, port, outcome)
        }
        runCatching { emit(line) }
    }

    fun recordFailure(
        host: String,
        port: Int,
        failure: Throwable,
        throughRelay: Boolean = false,
        startedAt: Long? = sightingEpoch(),
    ) {
        if (sightings != null && startedAt != null && startedAt != sightings.epoch) return
        val unknown = unknownJournalIn(failure)
        if (unknown != null) {
            recordUnknownJournal(host, port, unknown.claimedJournalId, throughRelay, startedAt)
        } else {
            // A refusal comes from the paired journal itself, proven against the pinned CA.
            if (journalRefusalIn(failure) != null) {
                sightings?.let { it.reached(sightingAddress(host, port, throughRelay), startedAt ?: it.epoch) }
            }
            record(host, port, classifyDialFailure(failure), throughRelay, startedAt)
        }
    }

    /**
     * A peer that is not the paired journal answered at [host]:[port]. [claimedJournalId] is only
     * what that peer presented, and is written as a claim: `claimed-journal=<id>`, or `none`.
     */
    fun recordUnknownJournal(
        host: String,
        port: Int,
        claimedJournalId: String?,
        throughRelay: Boolean = false,
        startedAt: Long? = sightingEpoch(),
    ) {
        sightings?.let { it.seen(sightingAddress(host, port, throughRelay), claimedJournalId, startedAt ?: it.epoch) }
        val line = synchronized(lock) {
            lastConnected = null
            formatDialEvent(host, port, DialOutcome.UNKNOWN_JOURNAL) +
                " claimed-journal=" + (claimedJournalId?.takeIf(::isJournalIdText) ?: "none")
        }
        runCatching { emit(line) }
    }

    private fun sightingAddress(host: String, port: Int, throughRelay: Boolean): String? =
        if (throughRelay) null else displayAddress(host, port)
}
