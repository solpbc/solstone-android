// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneSocialStatusProbeTest {
    private class RecordingClient(
        private val responder: () -> HttpResponse,
    ) : PlHttpClient {
        var method: String? = null
        var path: String? = null
        var headers: Map<String, String> = emptyMap()
        var body: ByteArray? = null
        var maxResponseBytes: Int = -1

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            this.method = method
            this.path = path
            this.headers = headers
            this.body = body
            this.maxResponseBytes = maxResponseBytes
            return responder()
        }
    }

    @Test
    fun probeSendsGetNoCacheAndSixtyFourKibCap() {
        val client = RecordingClient {
            HttpResponse(
                status = 200,
                headers = mapOf("content-type" to "application/json"),
                body = """{"built":true,"signed_in":false}""".toByteArray(Charsets.UTF_8),
            )
        }

        val result = probeSocialStatus(client)

        assertEquals(SocialStatusProbeResult.Supported, result)
        assertEquals("GET", client.method)
        assertEquals(SOCIAL_STATUS_PATH, client.path)
        assertEquals("no-cache", client.headers["Cache-Control"])
        assertEquals("application/json", client.headers["Accept"])
        assertNull(client.body)
        assertEquals(64 * 1024, client.maxResponseBytes)
    }

    @Test
    fun classifies200ValidJsonAsSupportedAndNonJsonAsUnreachable() {
        assertEquals(
            SocialStatusProbeResult.Supported,
            classifySocialStatusResponse(200, """{"built":true,"signed_in":true}"""),
        )
        assertEquals(
            SocialStatusProbeResult.Supported,
            classifySocialStatusResponse(200, "{}"),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            classifySocialStatusResponse(200, "<!doctype html><html></html>"),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            classifySocialStatusResponse(200, ""),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            classifySocialStatusResponse(200, "[1,2,3]"),
        )
    }

    @Test
    fun classifies404And501AsNeedsUpdate() {
        assertEquals(
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate),
            probeSocialStatus(RecordingClient { HttpResponse(404, emptyMap(), ByteArray(0)) }),
        )
        assertEquals(
            SocialStatusProbeResult.Held(JoinHeldReason.NeedsUpdate),
            probeSocialStatus(RecordingClient { HttpResponse(501, emptyMap(), ByteArray(0)) }),
        )
    }

    @Test
    fun classifies302AsNotReadyWithoutFollowingRedirect() {
        val client = RecordingClient {
            HttpResponse(302, mapOf("location" to "/init"), ByteArray(0))
        }
        assertEquals(
            SocialStatusProbeResult.Held(JoinHeldReason.NotReady),
            probeSocialStatus(client),
        )
    }

    @Test
    fun classifiesServerAndOtherStatusesAsUnreachable() {
        listOf(500, 502, 503, 504, 401, 403, 301, 204).forEach { status ->
            assertEquals(
                SocialStatusProbeResult.Unreachable,
                classifySocialStatusResponse(status, "{}"),
                "status=$status",
            )
        }
    }

    @Test
    fun classifiesTransportAndTimeoutErrorsAsUnreachable() {
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            probeSocialStatus(RecordingClient { throw IOException("offline") }),
        )
        assertEquals(
            SocialStatusProbeResult.Unreachable,
            probeSocialStatus(RecordingClient { throw SocketTimeoutException("timeout") }),
        )
    }

    @Test
    fun joinHeldCatalogKeysResolveForAllReasonsAndStatusLines() {
        val reasonKeys = JoinHeldReason.entries.flatMap { reason ->
            listOf(joinHeldTitleKey(reason), joinHeldBodyKey(reason))
        }
        val statusKeys = JoinHeldStatusLine.entries.map(::joinHeldStatusKey)
        val buttonKeys = listOf(
            "android.journal.join.held.try.again",
            "android.journal.join.held.open.journal",
            "android.journal.join.held.discard",
            "android.journal.join.held.save.failed",
            "android.journal.join.held.cleanup.failed",
        )
        val allKeys = (reasonKeys + statusKeys + buttonKeys).distinct()
        assertEquals(14, allKeys.size)
        allKeys.forEach { key ->
            assertTrue(key.startsWith("android.journal.join.held."), key)
            assertTrue(phoneText(key).isNotBlank(), key)
        }
    }
}
