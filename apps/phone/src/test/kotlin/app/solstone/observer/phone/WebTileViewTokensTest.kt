// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WebTileViewTokensTest {
    /** Decisions run after the lifecycle pass, as the activity posts them. */
    private val posted = ArrayDeque<() -> Unit>()
    private var ended = 0

    private fun refuse(tokens: WebTileViewTokens, token: String) {
        posted.addLast { if (tokens.shouldEnd(token)) ended++ }
    }

    private fun runPosted() {
        while (posted.isNotEmpty()) posted.removeFirst()()
    }

    @Test
    fun anOldRefusalBeforeTheNewTokenArrivesDoesNotEndTheView() {
        val tokens = WebTileViewTokens()
        tokens.receive("old")
        refuse(tokens, "old") // onStart re-check of the superseded session
        assertTrue(tokens.receive("new")) // onNewIntent, same pass
        runPosted()
        assertEquals(0, ended)
        assertEquals("new", tokens.current)
    }

    @Test
    fun anOldRevokeAfterTheNewTokenDoesNotEndTheView() {
        val tokens = WebTileViewTokens()
        tokens.receive("old")
        tokens.receive("new")
        refuse(tokens, "old")
        runPosted()
        assertEquals(0, ended)
    }

    @Test
    fun aRefusalOfTheNewestTokenEndsTheView() {
        val tokens = WebTileViewTokens()
        tokens.receive("t")
        refuse(tokens, "t")
        runPosted()
        assertEquals(1, ended)
    }

    @Test
    fun theSameTokenAgainIsANoOpAndANoticeClears() {
        val tokens = WebTileViewTokens()
        assertTrue(tokens.receive("t"))
        assertFalse(tokens.receive("t"))
        tokens.clear()
        refuse(tokens, "t")
        runPosted()
        assertEquals(0, ended)
    }
}
