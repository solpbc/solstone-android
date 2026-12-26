// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JournalNoticeNavigationPolicyTest {
    private val origin = "http://0123456789abcdef0123456789abcdef.localhost:41234/"
    private val noticePath = "/app/notifications/${"bb".repeat(16)}"

    @Test
    fun matchingNoticePathWithIntentReplacesWebViewAndArmsIntent() {
        val nav = explicitNoticeNavigation(
            origin = origin,
            validatedPath = noticePath,
            noticePath = noticePath,
            noticeIntent = "nonce-1",
            continuityFenced = false,
        )
        assertEquals(origin + noticePath.removePrefix("/"), nav.targetUrl)
        assertEquals("nonce-1", nav.armedNoticeIntent)
        assertTrue(nav.replaceWebView)
    }

    @Test
    fun leadingSlashNormalizationStillRecognizesNoticeTarget() {
        val nav = explicitNoticeNavigation(
            origin = origin,
            validatedPath = noticePath.removePrefix("/"),
            noticePath = noticePath,
            noticeIntent = "nonce-2",
            continuityFenced = false,
        )
        assertEquals("nonce-2", nav.armedNoticeIntent)
        assertTrue(nav.replaceWebView)
    }

    @Test
    fun matchingNoticePathWithoutIntentDoesNotReplaceWhenUnfenced() {
        val nav = explicitNoticeNavigation(
            origin = origin,
            validatedPath = noticePath,
            noticePath = noticePath,
            noticeIntent = null,
            continuityFenced = false,
        )
        assertNull(nav.armedNoticeIntent)
        assertFalse(nav.replaceWebView)
    }

    @Test
    fun nonNoticeNavigationReusesWebViewUnlessContinuityFenced() {
        val unfenced = explicitNoticeNavigation(
            origin = origin,
            validatedPath = "/app/import/20261122_120000",
            noticePath = noticePath,
            noticeIntent = "nonce-3",
            continuityFenced = false,
        )
        assertNull(unfenced.armedNoticeIntent)
        assertFalse(unfenced.replaceWebView)

        val fenced = explicitNoticeNavigation(
            origin = origin,
            validatedPath = "/app/import/20261122_120000",
            noticePath = noticePath,
            noticeIntent = "nonce-3",
            continuityFenced = true,
        )
        assertNull(fenced.armedNoticeIntent)
        assertTrue(fenced.replaceWebView)
    }

    @Test
    fun rootNormalOpenReusesWebViewWhenUnfenced() {
        val nav = explicitNoticeNavigation(
            origin = origin,
            validatedPath = null,
            noticePath = null,
            noticeIntent = null,
            continuityFenced = false,
        )
        assertEquals(origin, nav.targetUrl)
        assertNull(nav.armedNoticeIntent)
        assertFalse(nav.replaceWebView)
    }
}
