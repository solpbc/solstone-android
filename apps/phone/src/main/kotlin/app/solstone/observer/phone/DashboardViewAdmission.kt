// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Admission belongs to the open sheet. Outstanding challenges also belong to their document. */
internal class DashboardViewAdmission {
    var admitted by mutableStateOf(false)
        private set
    var hasPin by mutableStateOf(false)
        private set
    private var timeoutMs = 300_000L
    private var awayAt: Long? = null
    private var generation = 0L

    fun setPolicy(pin: Boolean, seconds: Int): Boolean {
        if (seconds !in setOf(0, 60, 300, 900) || (!pin && seconds != 300)) return false
        timeoutMs = seconds * 1000L
        hasPin = pin
        return true
    }

    fun newDocument() {
        // A replacement page must confirm its own PIN before it can serve as a fallback.
        // Keep the last known interval for this sheet while that page reads the policy.
        hasPin = false
    }

    fun beginChallenge(): Long = ++generation

    fun invalidateChallenge() { generation++ }

    fun completeChallenge(attempt: Long, verified: Boolean): Boolean {
        if (attempt != generation) return false
        invalidateChallenge()
        if (verified) awayAt = null
        return verified
    }

    fun setAdmission(value: Boolean) { admitted = value }

    fun leave(now: Long): Boolean {
        if (awayAt == null) awayAt = now
        return admitted && timeoutMs == 0L
    }

    fun resume(now: Long): Boolean {
        val start = awayAt
        awayAt = null
        return start != null && admitted && now - start >= timeoutMs
    }

    fun endView() {
        awayAt = null
        newDocument()
        timeoutMs = 300_000L
        invalidateChallenge()
        admitted = false
    }
}
