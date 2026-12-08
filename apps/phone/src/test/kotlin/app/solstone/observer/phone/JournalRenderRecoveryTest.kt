// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalRenderRecoveryTest {
    private val origin = "http://tok123.localhost:41000/"

    private fun newRecovery() = JournalRenderRecoveryState { base, candidate ->
        JournalWebPolicy(base).allows(candidate)
    }

    @Test
    fun backgroundEvictionDefersUntilForegroundAndUnlockedPreservingAllowedVisitedUrl() {
        val recovery = newRecovery()
        recovery.onVisitedUrl(origin, "${origin}app/thinking/#byo-setup")
        // Unsafe / off-origin URLs are ignored and cannot replace the allowed visited URL.
        recovery.onVisitedUrl(origin, "about:blank")
        recovery.onVisitedUrl(origin, "javascript:alert(1)")
        recovery.onVisitedUrl(origin, "http://user@tok123.localhost:41000/app/evil")
        recovery.onVisitedUrl(origin, "http://other.localhost:41000/app/evil")
        recovery.onVisitedUrl(origin, "https://example.com/phish")
        assertEquals("${origin}app/thinking/#byo-setup", recovery.lastVisitedUrl)

        // Evicted while backgrounded -> deferred (never mounts replacement in background).
        val decision = recovery.onRenderProcessGone(
            didCrash = false,
            hasLiveSession = true,
            origin = origin,
            fallbackLoadTarget = origin,
            isForegroundStarted = false,
            isDeviceLocked = false,
        )
        assertEquals(
            RenderEvictionDecision.DeferUntilForegroundUnlocked("${origin}app/thinking/#byo-setup"),
            decision,
        )
        assertTrue(recovery.autoRecoveredWithoutCommit)

        // Still backgrounded -> not consumed.
        assertNull(
            recovery.consumeDeferredIfReady(
                isForegroundStarted = false,
                isDeviceLocked = false,
                hasLiveSession = true,
                origin = origin,
            ),
        )
        // Foregrounded but device lock cover active (BiometricPrompt showing) -> still deferred!
        assertNull(
            recovery.consumeDeferredIfReady(
                isForegroundStarted = true,
                isDeviceLocked = true,
                hasLiveSession = true,
                origin = origin,
            ),
        )
        // Foregrounded AND unlocked -> consumed once with the preserved visited URL.
        assertEquals(
            "${origin}app/thinking/#byo-setup",
            recovery.consumeDeferredIfReady(
                isForegroundStarted = true,
                isDeviceLocked = false,
                hasLiveSession = true,
                origin = origin,
            ),
        )
        assertNull(recovery.pendingRecoveryUrl)
    }

    @Test
    fun foregroundLockedEvictionAlsoDefersUntilUnlocked() {
        val recovery = newRecovery()
        recovery.onVisitedUrl(origin, "${origin}app/agents")

        val decision = recovery.onRenderProcessGone(
            didCrash = false,
            hasLiveSession = true,
            origin = origin,
            fallbackLoadTarget = origin,
            isForegroundStarted = true,
            isDeviceLocked = true,
        )
        assertEquals(
            RenderEvictionDecision.DeferUntilForegroundUnlocked("${origin}app/agents"),
            decision,
        )
        assertEquals(
            "${origin}app/agents",
            recovery.consumeDeferredIfReady(
                isForegroundStarted = true,
                isDeviceLocked = false,
                hasLiveSession = true,
                origin = origin,
            ),
        )
    }

    @Test
    fun explicitNavigationSupersedesStaleVisitedUrlAndPendingRecovery() {
        val recovery = newRecovery()
        recovery.onVisitedUrl(origin, "${origin}app/old")
        recovery.onRenderProcessGone(
            didCrash = false,
            hasLiveSession = true,
            origin = origin,
            fallbackLoadTarget = origin,
            isForegroundStarted = false,
            isDeviceLocked = false,
        )

        recovery.onExplicitNavigation()
        assertNull(recovery.lastVisitedUrl)
        assertNull(recovery.pendingRecoveryUrl)

        val next = recovery.onRenderProcessGone(
            didCrash = false,
            hasLiveSession = true,
            origin = origin,
            fallbackLoadTarget = "${origin}app/new-deep-link",
            isForegroundStarted = true,
            isDeviceLocked = false,
        )
        assertEquals(RenderEvictionDecision.RecoverNow("${origin}app/new-deep-link"), next)
    }

    @Test
    fun boundedToOneRecoveryPerCommitAndFailsOnCrashOrDeadSession() {
        val recovery = newRecovery()
        recovery.onVisitedUrl(origin, "${origin}app/notes")

        // First non-crash eviction while foregrounded & unlocked recovers immediately.
        assertEquals(
            RenderEvictionDecision.RecoverNow("${origin}app/notes"),
            recovery.onRenderProcessGone(
                didCrash = false,
                hasLiveSession = true,
                origin = origin,
                fallbackLoadTarget = origin,
                isForegroundStarted = true,
                isDeviceLocked = false,
            ),
        )

        // Second eviction BEFORE onPageCommitted() fails instead of looping forever.
        assertEquals(
            RenderEvictionDecision.Fail,
            recovery.onRenderProcessGone(
                didCrash = false,
                hasLiveSession = true,
                origin = origin,
                fallbackLoadTarget = origin,
                isForegroundStarted = true,
                isDeviceLocked = false,
            ),
        )

        // Once committed, a subsequent non-crash eviction can recover again.
        recovery.onPageCommitted()
        assertEquals(
            RenderEvictionDecision.RecoverNow("${origin}app/notes"),
            recovery.onRenderProcessGone(
                didCrash = false,
                hasLiveSession = true,
                origin = origin,
                fallbackLoadTarget = origin,
                isForegroundStarted = true,
                isDeviceLocked = false,
            ),
        )
        recovery.onPageCommitted()

        // Crash (didCrash == true) always fails.
        assertEquals(
            RenderEvictionDecision.Fail,
            recovery.onRenderProcessGone(
                didCrash = true,
                hasLiveSession = true,
                origin = origin,
                fallbackLoadTarget = origin,
                isForegroundStarted = true,
                isDeviceLocked = false,
            ),
        )

        // No live session always fails.
        assertEquals(
            RenderEvictionDecision.Fail,
            recovery.onRenderProcessGone(
                didCrash = false,
                hasLiveSession = false,
                origin = origin,
                fallbackLoadTarget = origin,
                isForegroundStarted = true,
                isDeviceLocked = false,
            ),
        )
    }
}
