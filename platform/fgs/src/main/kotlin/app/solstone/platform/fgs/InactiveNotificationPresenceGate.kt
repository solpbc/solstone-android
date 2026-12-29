// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.fgs

/**
 * Tracks whether the inactive/boot notification might currently exist in the shade, so routine
 * `refreshInactiveNotification` ticks avoid waking the main thread and querying
 * `NotificationManager.activeNotifications` every 5 s once absence is established.
 *
 * Uses a monotonic generation counter so a concurrent post (from `ObserverForegroundService` or
 * `ObserverBootReceiver`) is never cleared by an older in-flight absence check.
 */
class InactiveNotificationPresenceGate {
    private var possiblyPresent = true
    private var generation = 0L

    @Synchronized
    fun shouldCheck(): Boolean = possiblyPresent

    @Synchronized
    fun snapshotGeneration(): Long = generation

    @Synchronized
    fun markPossiblyPresent() {
        generation++
        possiblyPresent = true
    }

    @Synchronized
    fun markAbsent(observedGeneration: Long) {
        if (observedGeneration == generation) {
            possiblyPresent = false
        }
    }

    @Synchronized
    fun markCancelled() {
        generation++
        possiblyPresent = false
    }
}
