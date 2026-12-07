// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebTilesTest {
    private val id = "tl_0123456789abcdef01234567"
    private val cidA = "bafkreiaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val cidB = "bafkreibbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val cidM = "bafyreicccccccccccccccccccccccccccccccccccccccccccccccccccc"

    @Test
    fun linkAcceptsOnlyTheExactForm() {
        assertEquals(id, WebTileLink.tileId("solstone://tile/$id"))
        listOf(
            null,
            "",
            "solstone://tile/$id/",
            "solstone://tile/$id?x=1",
            "solstone://tile/$id#f",
            "solstone://user@tile/$id",
            "solstone://tile:1/$id",
            "SOLSTONE://tile/$id",
            "solstone://TILE/$id",
            "solstone://tile/TL_0123456789ABCDEF01234567",
            "solstone://tile/tl_0123456789abcdef0123456",
            "solstone://tile/tl_0123456789abcdef012345678",
            "https://tile/$id",
            "solstone://tile//$id",
            "solstone://tile/$id\n",
        ).forEach { assertNull(WebTileLink.tileId(it), "accepted $it") }
    }

    @Test
    fun recordPathAdmitsTheJournalsRecordShapesAndNothingUnsafe() {
        listOf(
            "/app/transcripts/2026-12-07?stream=phone-a#seg-120",
            "/app/activities/2026-12-07?facet=work#a-3",
            "/app/entities/#folder",
            "/app/calendar/2026-12-07",
            "/app/sources/?add=gmail",
            "/app/x?q=a%20b&r=1:2",
        ).forEach { assertEquals(it, WebTileRecordPath.valid(it), "refused $it") }
        listOf(
            null,
            "",
            "app/x",
            "/settings",
            "//app/x",
            "/app//x",
            "/app/../settings",
            "/app/x?next=//evil.example",
            "/app/x?p=..",
            "/app/x\\y",
            "/app/x\u0000",
            "/app/x\n",
            "/app/x y",
            "/app/x\"y",
            "/app/x<script>",
            "https://evil.example/app/x",
            "/app/" + "a".repeat(508),
            "/app/tiles/api/blobs/bafkreigh2akiscaildc",
            "/app/api/x?y=1",
        ).forEach { assertNull(WebTileRecordPath.valid(it), "accepted $it") }
    }

    private fun descriptorJson(origin: String = """{"kind":"agent","label":"Claude"}""", resources: String? = null) = """
        {"tile_id":"$id","manifest_cid":"$cidM","manifest_url":"/app/tiles/api/manifests/$cidM",
         "name":" Weather ","short_name":"W","origin":$origin,
         "resources":${resources ?: """[
           {"path":"/","cid":"$cidA","size":120,"content_type":"text/html; charset=utf-8",
            "headers":{"Content-Security-Policy":"img-src 'self'"}},
           {"path":"/app.js","cid":"$cidB","size":3145728,"content_type":"text/javascript"}]"""}}
    """.trimIndent()

    @Test
    fun descriptorParsesAndRoundTripsThroughTheWire() {
        val d = assertNotNull(WebTileDescriptor.parse(descriptorJson()))
        assertEquals("Weather", d.name)
        assertEquals(TilePinOrigin.Agent("Claude"), d.origin)
        assertEquals("img-src 'self'", d.resources[0].csp)
        assertEquals(setOf(cidM, cidA, cidB), d.cids)
        val payload = WebTileOpenPayload(d, """{"proto":"solstone.journal.tile","op":"ready"}""", protect = true)
        val back = assertNotNull(WebTileOpenPayload.decode(payload.encode()))
        assertEquals(d, back.descriptor)
        assertTrue(back.protect)
        assertEquals(parseJson(payload.readyJson), parseJson(back.readyJson))
    }

    @Test
    fun descriptorWithoutOriginShowsNameOnly() {
        val d = assertNotNull(WebTileDescriptor.parse(descriptorJson(origin = "null")))
        assertEquals(TilePinOrigin.Other, d.origin)
    }

    @Test
    fun descriptorRefusesWhatThePackageLimitsRefuse() {
        val over = """[{"path":"/","cid":"$cidA","size":${8L * 1024 * 1024 + 1},"content_type":"text/html"}]"""
        val dup = """[{"path":"/","cid":"$cidA","size":1,"content_type":"text/html"},{"path":"/","cid":"$cidB","size":1,"content_type":"text/html"}]"""
        val badPath = """[{"path":"/a?b","cid":"$cidA","size":1,"content_type":"text/html"}]"""
        val badCid = """[{"path":"/","cid":"Qm123","size":1,"content_type":"text/html"}]"""
        listOf(over, dup, badPath, badCid, "[]").forEach {
            assertNull(WebTileDescriptor.parse(descriptorJson(resources = it)), "accepted $it")
        }
        assertNull(WebTileDescriptor.parse("""{"tile_id":"nope"}"""))
        assertNull(WebTileDescriptor.parse("not json"))
    }

    @Test
    fun relayPassesOnlyTileReplyAndValidatesTheRecordPath() {
        val env = """{"proto":"solstone.journal.tile","v":1,"id":"r7","op":"host.openRecord","params":{}}"""
        val reply = """{"proto":"solstone.journal.tile","v":1,"id":"r7","ok":true,"result":{}}"""
        val withAction = """{"tile_reply":$reply,"host_action":{"kind":"open_record","target_kind":"entity","dashboard_path":"/app/entities/alice"}}"""
        val out = assertIs<WebTileRelayOutcome.Reply>(WebTileRelay.outcome(200, withAction, env))
        assertEquals(parseJson(reply), parseJson(out.tileReply))
        assertFalse(out.tileReply.contains("dashboard_path"))
        assertEquals("/app/entities/alice", out.recordPath)

        val plain = assertIs<WebTileRelayOutcome.Reply>(WebTileRelay.outcome(200, """{"tile_reply":$reply}""", env))
        assertEquals(parseJson(reply), parseJson(plain.tileReply))
        assertNull(plain.recordPath)

        listOf(
            """{"kind":"open_record","target_kind":"entity","dashboard_path":"https://evil.example/"}""",
            """{"kind":"open_record","target_kind":"entity","dashboard_path":"/app/x?next=//evil"}""",
            """{"kind":"open_record","dashboard_path":"/app/entities/alice"}""",
            """{"kind":"open_url","target_kind":"entity","dashboard_path":"/app/entities/alice"}""",
        ).forEach { action ->
            val dropped = assertIs<WebTileRelayOutcome.Reply>(
                WebTileRelay.outcome(200, """{"tile_reply":$reply,"host_action":$action}""", env),
            )
            assertNull(dropped.recordPath, "kept $action")
            assertEquals(parseJson(reply), parseJson(dropped.tileReply))
        }
    }

    @Test
    fun relayErrorsKeepATypedReplyAndOnlySessionNotFoundEndsTheSession() {
        val env = """{"proto":"solstone.journal.tile","v":1,"id":"r9","op":"store.get","params":{"key":"k"}}"""
        assertEquals(
            WebTileRelayOutcome.SessionGone,
            WebTileRelay.outcome(404, """{"reason_code":"session_not_found","message":"gone"}""", env),
        )
        fun code(status: Int, body: String = "{}"): Pair<Any?, Any?> {
            val r = assertIs<WebTileRelayOutcome.Reply>(WebTileRelay.outcome(status, body, env))
            val m = parseJson(r.tileReply) as Map<*, *>
            assertEquals(false, m["ok"])
            assertEquals("solstone.journal.tile", m["proto"])
            return m["id"] to (m["error"] as Map<*, *>)["code"]
        }
        assertEquals("r9" to "temporary_failure", code(503, """{"reason_code":"store_unavailable"}"""))
        assertEquals("r9" to "temporary_failure", code(500))
        assertEquals("r9" to "invalid", code(413))
        assertEquals("r9" to "invalid", code(400))
        assertEquals("r9" to "not_available", code(403))
        assertEquals("r9" to "not_available", code(404, """{"reason_code":"tile_not_found"}"""))
        assertEquals("r9" to "temporary_failure", code(200, """{"no_reply":1}"""))
        val t = parseJson(WebTileRelay.transportFailure(env).tileReply) as Map<*, *>
        assertEquals("r9", t["id"])
        assertEquals(7L, (parseJson(WebTileRelay.errorReply("""{"id":7}""", "invalid")) as Map<*, *>)["id"].let { (it as Number).toLong() })
        assertNull((parseJson(WebTileRelay.errorReply("nope", "invalid")) as Map<*, *>)["id"])
    }

    @Test
    fun relayRefusesOversizedEnvelopesBeforeSending() {
        assertFalse(WebTileRelay.tooLarge("x".repeat(65_536)))
        assertTrue(WebTileRelay.tooLarge("x".repeat(65_537)))
    }

    @Test
    fun openFailuresMapToTheDashboardReasons() {
        assertEquals(WebTileOpenFailure.NOT_AVAILABLE, WebTileOpenFailure.fromHttp(404, """{"reason_code":"tile_not_found"}"""))
        assertEquals(WebTileOpenFailure.NOT_AVAILABLE, WebTileOpenFailure.fromHttp(409, """{"reason_code":"invalid_state"}"""))
        assertEquals(WebTileOpenFailure.NOT_AVAILABLE, WebTileOpenFailure.fromHttp(403, ""))
        assertEquals(WebTileOpenFailure.SESSION_LIMIT, WebTileOpenFailure.fromHttp(429, """{"reason_code":"session_limit"}"""))
        assertEquals("busy", WebTileOpenFailure.SESSION_LIMIT.reason, "tile.result still says busy")
        assertEquals(WebTileOpenFailure.BUSY, WebTileOpenFailure.fromHttp(429, ""))
        assertEquals(WebTileOpenFailure.BUSY, WebTileOpenFailure.fromHttp(503, """{"reason_code":"store_unavailable"}"""))
        assertEquals(WebTileOpenFailure.BUSY, WebTileOpenFailure.fromHttp(500, "oops"))
    }

    @Test
    fun lockOpensBehindAnyRevisionButOff() {
        assertFalse(WebTileLockRule.needsUnlock("off"))
        assertTrue(WebTileLockRule.needsUnlock("r3"))
        assertTrue(WebTileLockRule.needsUnlock(null))
    }

    @Test
    fun onlyASuccessfulReadClosesTheTile() {
        val on = TilesAvailability.On("p1")
        assertFalse(WebTileLockRule.revokes("r3", TilesStatus(on, "r3")))
        assertTrue(WebTileLockRule.revokes("r3", TilesStatus(on, "r4")))
        assertTrue(WebTileLockRule.revokes("r3", TilesStatus(on, null)))
        assertTrue(WebTileLockRule.revokes(null, TilesStatus(on, null)))
        assertTrue(WebTileLockRule.revokes("off", TilesStatus(TilesAvailability.Unreadable, "r1")))
        assertTrue(WebTileLockRule.revokes("off", TilesStatus(TilesAvailability.Off, null)))
        assertFalse(WebTileLockRule.revokes("r3", TilesStatus(TilesAvailability.Unknown, null)))
        assertFalse(WebTileLockRule.revokes("r3", TilesStatus(TilesAvailability.Unavailable, null)))
    }

    @Test
    fun idleExpiryReopensOnlyWhenNothingChanged() {
        val d = assertNotNull(WebTileDescriptor.parse(descriptorJson()))
        val on = TilesAvailability.On("p1")
        assertEquals(WebTileIdleVerdict.REOPEN, WebTileLockRule.idleVerdict("off", TilesStatus(on, "off"), cidM, d))
        assertEquals(WebTileIdleVerdict.CLOSE_SILENT, WebTileLockRule.idleVerdict("off", TilesStatus(on, "r2"), cidM, d))
        assertEquals(WebTileIdleVerdict.CLOSE_SILENT, WebTileLockRule.idleVerdict(null, TilesStatus(on, null), cidM, d))
        assertEquals(WebTileIdleVerdict.CLOSE_SILENT, WebTileLockRule.idleVerdict("off", TilesStatus(TilesAvailability.Off), cidM, d))
        assertEquals(WebTileIdleVerdict.CLOSE_ENDED, WebTileLockRule.idleVerdict("off", TilesStatus(on, "off"), cidA, d))
        assertEquals(WebTileIdleVerdict.CLOSE_ENDED, WebTileLockRule.idleVerdict("off", TilesStatus(on, "off"), cidM, null))
        assertEquals(WebTileIdleVerdict.CLOSE_ENDED, WebTileLockRule.idleVerdict("off", null, cidM, d))
        assertEquals(WebTileIdleVerdict.CLOSE_ENDED, WebTileLockRule.idleVerdict("off", TilesStatus(TilesAvailability.Unknown), cidM, d))
    }

    @Test
    fun viewStatusActionAndCloseDecodeStrictly() {
        listOf(WebTileViewStatus.Mounted, WebTileViewStatus.Refused("webview"), WebTileViewStatus.Failed("bad_blob_cid")).forEach {
            assertEquals(it, WebTileViewStatus.decode(WebTileViewStatus.encode(it)))
        }
        assertNull(WebTileViewStatus.decode("refused:kernel"))
        assertNull(WebTileViewStatus.decode("failed:Bad Reason"))
        assertNull(WebTileViewStatus.decode(null))
        assertEquals(WebTileAction.UNPIN, WebTileAction.decode("unpin"))
        assertNull(WebTileAction.decode("delete"))
        assertEquals(WebTileClose.ENDED, WebTileClose.decode("ended"))
        assertEquals(WebTileClose.SILENT, WebTileClose.decode("weird"))
    }
}
