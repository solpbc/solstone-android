// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal enum class DashboardSettingsUiMode {
    TOGGLE,
    PAUSED,
    SETUP,
}

internal enum class DisableUnavailableOutcome {
    NO_OP,
    REFUSED_LOCK_PRESENT,
    DISABLED,
}

/** Admission belongs to the open sheet. Outstanding challenges also belong to their document. */
internal class DashboardViewAdmission {
    var admitted by mutableStateOf(false)
        private set
    var hasPin by mutableStateOf(false)
        private set
    var pinHandoffPending by mutableStateOf(false)
    private var timeoutMs = 300_000L
    private var awayAt: Long? = null
    /** The owner's last touch in a tile that is over the page. Under it the page counts no idle time, so this does. */
    var tileTouchedAt: Long? = null
        private set
    /** Android stopped the app. Only Android says it is back then, not the tile, which runs in a process of its own. */
    var stopped = false
    private var generation = 0L

    fun isCovered(enabled: Boolean, available: Boolean): Boolean =
        enabled && !admitted && (available || (hasPin && pinHandoffPending))

    fun shouldProtectRecents(sheetOpen: Boolean, enabled: Boolean, available: Boolean): Boolean =
        sheetOpen && enabled && available

    fun settingsUiMode(enabled: Boolean, available: Boolean): DashboardSettingsUiMode = when {
        available -> DashboardSettingsUiMode.TOGGLE
        enabled -> DashboardSettingsUiMode.PAUSED
        else -> DashboardSettingsUiMode.SETUP
    }

    fun evaluateDisableWhenUnavailable(enabled: Boolean, liveSecure: Boolean): DisableUnavailableOutcome = when {
        !enabled -> DisableUnavailableOutcome.NO_OP
        liveSecure -> DisableUnavailableOutcome.REFUSED_LOCK_PRESENT
        else -> DisableUnavailableOutcome.DISABLED
    }

    fun setPolicy(pin: Boolean, seconds: Int): Boolean {
        if (seconds !in setOf(0, 60, 300, 900) || (!pin && seconds != 300)) return false
        timeoutMs = seconds * 1000L
        hasPin = pin
        if (!pin) pinHandoffPending = false
        return true
    }

    fun newDocument() {
        // A replacement page must confirm its own PIN before it can serve as a fallback.
        // Keep the last known interval for this sheet while that page reads the policy.
        // A freshly loaded PIN page starts covered on its own, so clear any prior one-shot handoff.
        hasPin = false
        pinHandoffPending = false
    }

    fun beginChallenge(): Long = ++generation

    fun invalidateChallenge() { generation++ }

    fun completeChallenge(attempt: Long, verified: Boolean, now: Long): Boolean {
        if (attempt != generation) return false
        invalidateChallenge()
        if (verified) {
            awayAt = null
            if (tileTouchedAt != null) tileTouchedAt = now
        }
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
        return admitted && (start != null && now - start >= timeoutMs || idleUnderTile(now))
    }

    /** [leave] with a tile over the page. */
    fun tileLeft(now: Long): Boolean = tileTouchedAt != null && leave(now)

    /** [resume] with a tile over the page. */
    fun tileBack(now: Long): Boolean = tileTouchedAt != null && !stopped && resume(now)

    fun tileOpened(now: Long) { tileTouchedAt = now }

    fun tileGone() { tileTouchedAt = null }

    /** Once the time is up a touch comes too late, the one that closes the tile too. */
    fun tileTouched(now: Long) {
        if (tileTouchedAt != null && !idleUnderTile(now)) tileTouchedAt = now
    }

    private fun idleUnderTile(now: Long): Boolean {
        val touched = tileTouchedAt ?: return false
        // "At once" is about leaving. For a page nobody touches it is a minute, as in dashboard-lock.js.
        return now - touched >= if (timeoutMs == 0L) 60_000L else timeoutMs
    }

    fun endView() {
        awayAt = null
        newDocument()
        timeoutMs = 300_000L
        invalidateChallenge()
        admitted = false
        pinHandoffPending = false
    }
}
