// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

/**
 * Host-provided intake lifecycle and passive-source state hooks for [ObserverAppContainer].
 *
 * Defaults are safe no-ops for minimal form factors and direct container tests.
 */
interface ObserverHostHooks {
    /** False when the host app owns Notification 101 refreshes (e.g. phone intake controller). */
    val managesServiceNotification: Boolean get() = true

    fun isOwnerStopped(): Boolean = false
    fun onScreenOwnerStart() = Unit
    fun onScreenEnded(container: ObserverRuntimeContainer, defaultEndScreen: () -> Unit) = defaultEndScreen()
    fun onOwnerResumed(container: ObserverRuntimeContainer, defaultResume: () -> Unit) = defaultResume()

    fun calendarNeedsAttention(): Boolean = false
    fun calendarHoldsBack(): Boolean = false

    fun obsidianNeedsAttention(): Boolean = false
    fun obsidianHasAccess(): Boolean = false
    fun obsidianPaused(): Boolean = false
    fun obsidianCapability(): Boolean? = null
    fun obsidianHoldsBack(): Boolean = false
    fun obsidianHasRefused(): Boolean = false

    fun screenshotsHasAccess(): Boolean = false
    fun screenshotsPaused(): Boolean = false
    fun screenshotsCapability(): Boolean? = null
    fun screenshotsHoldsBack(): Boolean = false
    fun screenshotsHasRefused(): Boolean = false

    fun foldersNeedsAttention(): Boolean = false
    fun foldersHasAccess(): Boolean = true
    fun foldersPaused(): Boolean = false
    fun foldersPending(): Int = 0
    fun foldersHoldBack(): Boolean = false
    fun foldersHasRefused(): Boolean = false

    companion object {
        val NoOp: ObserverHostHooks = object : ObserverHostHooks {}
    }
}
