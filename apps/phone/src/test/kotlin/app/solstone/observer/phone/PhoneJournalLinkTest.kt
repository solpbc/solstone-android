// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

class PhoneJournalLinkTest {
    @Test
    fun preservesRawTokenAndMomentAtBothBounds() {
        listOf("a", "AZaz09_-", "a".repeat(512), "b".repeat(512) + "~235959").forEach { token ->
            val result = assertIs<PhoneJournalLink.Open>(phoneJournalLink("https://go.solstone.app/j#$token"))
            assertEquals("/app/open/$token", result.path)
            assertFalse(result.toString().contains(result.path))
        }
    }

    @Test
    fun malformedJournalLinksAreRefusedWithoutDecoding() {
        listOf("", "a".repeat(513), "abc=", "abc+", "abc/", "abc%2D", "abc~12345", "abc~1234567",
            "abc~12a456", "abc~123456~123456", "abc#def", "abc\n").forEach { token ->
            assertIs<PhoneJournalLink.Invalid>(phoneJournalLink("https://go.solstone.app/j#$token"))
        }
        listOf("https://go.solstone.app/j", "https://go.solstone.app/j?x=1#abc=",
            "https://user@go.solstone.app/j#abc", "http://go.solstone.app/j#abc",
            "https://go.solstone.app:443/j#abc", "https://other.test/j#abc").forEach {
            assertIs<PhoneJournalLink.Invalid>(phoneJournalLink(it))
        }
    }

    @Test
    fun aQueryIsIgnoredAndTheFragmentIsKeptExactly() {
        listOf("?utm_source=chatgpt.com", "?", "?a=1&b=%20").forEach { query ->
            val result = assertIs<PhoneJournalLink.Open>(phoneJournalLink("https://go.solstone.app/j$query#Ab_-9~090020"))
            assertEquals("/app/open/Ab_-9~090020", result.path)
        }
    }

    @Test
    fun pairingAndLauncherRemainSeparate() {
        assertIs<PhoneJournalLink.Other>(phoneJournalLink(null))
        assertIs<PhoneJournalLink.Other>(phoneJournalLink("https://go.solstone.app/p#abc"))
    }

    @Test
    fun journalRootDeepLinkGrammarIsStrictAscii() {
        listOf(
            "solstone://journal",
            "solstone://journal/",
            "SOLSTONE://JOURNAL",
            "SolStone://Journal/",
        ).forEach { valid ->
            assertIs<PhoneJournalLink.Journal>(phoneJournalLink(valid), valid)
        }

        listOf(
            "solstone://journal/open",
            "solstone://journal/agents",
            "solstone://journal//",
            "solstone://journal?x=1",
            "solstone://journal?",
            "solstone://journal#frag",
            "solstone://journal#",
            "solstone://user@journal",
            "solstone://user:pass@journal",
            "solstone://pair@journal",
            "solstone://journal:443",
            " solstone://journal",
            "solstone://journal ",
            "solstone://journal\n",
            "\u00A0solstone://journal",
            "\u3000solstone://journal",
        ).forEach { invalid ->
            assertIs<PhoneJournalLink.Invalid>(phoneJournalLink(invalid), invalid)
        }

        listOf(
            "solstone://journals",
            "solstone://open/#abc",
            "solstone://pair#abc",
            "https://go.solstone.app/journal#a",
            "\u017Folstone://journal",
            "sol\u017Ftone://journal",
        ).forEach { other ->
            assertIs<PhoneJournalLink.Other>(phoneJournalLink(other), other)
        }
    }

    @Test
    fun journalRootIntentTransitionsStayNonStickyAndClearOtherPendingLinks() {
        val armedWithOtherLinks = PhoneJournalLinkPendingState(
            pendingJournalLinkPath = "/app/open/abc",
            pendingSocialJoinOpen = true,
            pendingJournalRootOpen = false,
            invalidJournalLink = true,
        )

        // Paired + confirmed arms root open and clears prior pending link/social-join/invalid flags.
        val paired = reducePhoneJournalLinkIntent(
            current = armedWithOtherLinks,
            link = PhoneJournalLink.Journal,
            pairingCommitted = true,
            pairingRefused = false,
            awaitingMarkConfirmation = false,
        )
        assertEquals(PhoneJournalLinkPendingState(pendingJournalRootOpen = true), paired.state)
        assertFalse(paired.openMark)

        // Paired + awaiting mark confirmation arms root open and requests OpenMark.
        val awaitingMark = reducePhoneJournalLinkIntent(
            current = PhoneJournalLinkPendingState(),
            link = PhoneJournalLink.Journal,
            pairingCommitted = true,
            pairingRefused = false,
            awaitingMarkConfirmation = true,
        )
        assertEquals(PhoneJournalLinkPendingState(pendingJournalRootOpen = true), awaitingMark.state)
        assertEquals(true, awaitingMark.openMark)

        // Unpaired or refused stays non-sticky with zero error.
        val unpaired = reducePhoneJournalLinkIntent(
            current = armedWithOtherLinks,
            link = PhoneJournalLink.Journal,
            pairingCommitted = false,
            pairingRefused = false,
            awaitingMarkConfirmation = false,
        )
        assertEquals(PhoneJournalLinkPendingState(), unpaired.state)
        assertFalse(unpaired.openMark)

        val refused = reducePhoneJournalLinkIntent(
            current = armedWithOtherLinks,
            link = PhoneJournalLink.Journal,
            pairingCommitted = true,
            pairingRefused = true,
            awaitingMarkConfirmation = true,
        )
        assertEquals(PhoneJournalLinkPendingState(), refused.state)
        assertFalse(refused.openMark)

        // Invalid and Open links clear any previously armed pendingJournalRootOpen.
        val armedRoot = PhoneJournalLinkPendingState(pendingJournalRootOpen = true)
        val afterInvalid = reducePhoneJournalLinkIntent(
            current = armedRoot,
            link = PhoneJournalLink.Invalid,
            pairingCommitted = true,
            pairingRefused = false,
            awaitingMarkConfirmation = false,
        )
        assertEquals(PhoneJournalLinkPendingState(invalidJournalLink = true), afterInvalid.state)

        val afterOpen = reducePhoneJournalLinkIntent(
            current = armedRoot,
            link = PhoneJournalLink.Open("/app/open/token"),
            pairingCommitted = true,
            pairingRefused = false,
            awaitingMarkConfirmation = false,
        )
        assertEquals(PhoneJournalLinkPendingState(pendingJournalLinkPath = "/app/open/token"), afterOpen.state)
    }

    @Test
    fun journalRootEffectPreservesOpenJournalTransitionsOffSocialJoinAndClearsOnUnpairOrRefusal() {
        // Closed -> opens normal journal root.
        assertEquals(
            PhoneJournalRootEffectAction.OPEN_NORMAL,
            decidePhoneJournalRootEffect(
                pendingJournalRootOpen = true,
                pairingCommitted = true,
                journalRefused = false,
                pairingOpen = false,
                journalConfirmed = true,
                journalOpen = false,
                showingSocialJoin = false,
            ),
        )

        // Already open on Normal, Path, or TileRecord (!showingSocialJoin) -> clears flag without reloading.
        assertEquals(
            PhoneJournalRootEffectAction.CLEAR_ONLY,
            decidePhoneJournalRootEffect(
                pendingJournalRootOpen = true,
                pairingCommitted = true,
                journalRefused = false,
                pairingOpen = false,
                journalConfirmed = true,
                journalOpen = true,
                showingSocialJoin = false,
            ),
        )

        // Already open on held SocialJoin card -> transitions to Normal root.
        assertEquals(
            PhoneJournalRootEffectAction.OPEN_NORMAL,
            decidePhoneJournalRootEffect(
                pendingJournalRootOpen = true,
                pairingCommitted = true,
                journalRefused = false,
                pairingOpen = false,
                journalConfirmed = true,
                journalOpen = true,
                showingSocialJoin = true,
            ),
        )

        // Awaiting mark confirmation while Committed & not refused -> waits (NONE).
        assertEquals(
            PhoneJournalRootEffectAction.NONE,
            decidePhoneJournalRootEffect(
                pendingJournalRootOpen = true,
                pairingCommitted = true,
                journalRefused = false,
                pairingOpen = true,
                journalConfirmed = false,
                journalOpen = false,
                showingSocialJoin = false,
            ),
        )

        // Unpair or refusal clears pendingJournalRootOpen even while pairingOpen == true.
        assertEquals(
            PhoneJournalRootEffectAction.CLEAR_ONLY,
            decidePhoneJournalRootEffect(
                pendingJournalRootOpen = true,
                pairingCommitted = false,
                journalRefused = false,
                pairingOpen = true,
                journalConfirmed = false,
                journalOpen = false,
                showingSocialJoin = false,
            ),
        )
        assertEquals(
            PhoneJournalRootEffectAction.CLEAR_ONLY,
            decidePhoneJournalRootEffect(
                pendingJournalRootOpen = true,
                pairingCommitted = true,
                journalRefused = true,
                pairingOpen = true,
                journalConfirmed = true,
                journalOpen = false,
                showingSocialJoin = false,
            ),
        )
    }
}
