// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

internal sealed interface RenderEvictionDecision {
    data object Fail : RenderEvictionDecision
    data class RecoverNow(val targetUrl: String) : RenderEvictionDecision
    data class DeferUntilForegroundUnlocked(val targetUrl: String) : RenderEvictionDecision
}

/**
 * Pure state machine for recovering from Android OS background WebView renderer eviction
 * (`onRenderProcessGone(didCrash = false)`) without losing the owner's visited same-origin
 * page or thrashing in the background / cancelling an active device-lock prompt.
 */
internal class JournalRenderRecoveryState(
    private val isAllowedUrl: (origin: String, candidate: String) -> Boolean,
) {
    var lastVisitedUrl: String? = null
        private set
    var autoRecoveredWithoutCommit: Boolean = false
        private set
    var pendingRecoveryUrl: String? = null
        private set

    fun resetForSessionStop() {
        lastVisitedUrl = null
        autoRecoveredWithoutCommit = false
        pendingRecoveryUrl = null
    }

    fun onExplicitNavigation() {
        lastVisitedUrl = null
        autoRecoveredWithoutCommit = false
        pendingRecoveryUrl = null
    }

    fun onVisitedUrl(origin: String, url: String) {
        if (isAllowedUrl(origin, url)) {
            lastVisitedUrl = url
        }
    }

    fun onPageCommitted() {
        autoRecoveredWithoutCommit = false
    }

    fun onRenderProcessGone(
        didCrash: Boolean,
        hasLiveSession: Boolean,
        origin: String?,
        fallbackLoadTarget: String?,
        isForegroundStarted: Boolean,
        isDeviceLocked: Boolean,
    ): RenderEvictionDecision {
        if (didCrash || !hasLiveSession || origin == null || fallbackLoadTarget == null) {
            return RenderEvictionDecision.Fail
        }
        if (autoRecoveredWithoutCommit) {
            return RenderEvictionDecision.Fail
        }
        val targetUrl = lastVisitedUrl?.takeIf { isAllowedUrl(origin, it) } ?: fallbackLoadTarget
        autoRecoveredWithoutCommit = true
        return if (isForegroundStarted && !isDeviceLocked) {
            pendingRecoveryUrl = null
            RenderEvictionDecision.RecoverNow(targetUrl)
        } else {
            pendingRecoveryUrl = targetUrl
            RenderEvictionDecision.DeferUntilForegroundUnlocked(targetUrl)
        }
    }

    fun consumeDeferredIfReady(
        isForegroundStarted: Boolean,
        isDeviceLocked: Boolean,
        hasLiveSession: Boolean,
        origin: String?,
    ): String? {
        val pending = pendingRecoveryUrl ?: return null
        if (!isForegroundStarted || isDeviceLocked || !hasLiveSession || origin == null) {
            return null
        }
        pendingRecoveryUrl = null
        return pending.takeIf { isAllowedUrl(origin, it) } ?: origin
    }
}
