// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TilesPinsTest {
    private val rev = "4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945"

    /** One (bytes, CID) pair computed outside every app (Python `hashlib` and `base64.b32encode`). */
    @Test
    fun iconCidCheckReadsAnIndependentVector() {
        val bytes = "solstone tile icon cid vector 1".encodeToByteArray()
        val raw = "bafkreiamwkjl4g2rn2cjsj7jc7ibor3fld6soilu2dr6su2xdgileu5mva"
        val dagCbor = "bafyreiamwkjl4g2rn2cjsj7jc7ibor3fld6soilu2dr6su2xdgileu5mva"
        assertTrue(TilesApi.iconMatchesCid(raw, bytes))
        val changed = bytes.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFalse(TilesApi.iconMatchesCid(raw, changed))
        assertFalse(TilesApi.iconMatchesCid(dagCbor, bytes))
        assertFalse(TilesApi.iconMatchesCid(raw.dropLast(4), bytes))
        assertFalse(TilesApi.iconMatchesCid("bafkrei!!", bytes))
    }

    @Test
    fun statusWithoutTheCapabilityIsOff() {
        val body = """{"ok":true,"capabilities":["shared_sources"],"sources_rev":"r"}"""
        assertEquals(TilesAvailability.Off, parseTilesStatus(200, body).availability)
    }

    @Test
    fun statusWithoutCapabilitiesAtAllIsOff() {
        assertEquals(TilesAvailability.Off, parseTilesStatus(200, """{"ok":true}""").availability)
    }

    @Test
    fun capabilityWithoutTheRevisionFieldIsOff() {
        val body = """{"capabilities":["tiles"]}"""
        assertEquals(TilesAvailability.Off, parseTilesStatus(200, body).availability)
    }

    @Test
    fun nullRevisionIsUnreadableNotOff() {
        // The contract's status_corrupt_registry_200 vector: tiles advertised, revision null.
        val body = """{"capabilities":["shared_sources","tiles"],"tiles_pins_rev":null}"""
        assertEquals(TilesAvailability.Unreadable, parseTilesStatus(200, body).availability)
    }

    @Test
    fun revisionStringIsOn() {
        val body = """{"capabilities":["tiles"],"tiles_pins_rev":"$rev"}"""
        assertEquals(TilesAvailability.On(rev), parseTilesStatus(200, body).availability)
    }

    @Test
    fun anUnreachableOrFailedReadIsUnknown() {
        assertEquals(TilesAvailability.Unknown, parseTilesStatus(502, "").availability)
        assertEquals(TilesAvailability.Unknown, parseTilesStatus(200, "not json").availability)
        assertEquals(TilesAvailability.Unknown, parseTilesStatus(200, """{"capabilities":"tiles"}""").availability)
    }

    @Test
    fun aRefusedReadIsUnavailable() {
        assertEquals(TilesAvailability.Unavailable, parseTilesStatus(403, "").availability)
    }

    @Test
    fun dashboardLockRevisionPassesThroughOnlyWhenPresent() {
        val absent = """{"capabilities":["tiles"],"tiles_pins_rev":"$rev"}"""
        assertNull(parseTilesStatus(200, absent).dashboardLockRevision)
        val present = """{"capabilities":["tiles"],"tiles_pins_rev":"$rev","dashboard_lock_revision":"lock-7"}"""
        assertEquals("lock-7", parseTilesStatus(200, present).dashboardLockRevision)
        val numeric = """{"capabilities":[],"dashboard_lock_revision":12}"""
        assertEquals("12", parseTilesStatus(200, numeric).dashboardLockRevision)
    }

    @Test
    fun parsesTheContractPinsVector() {
        val body = """{"items":[],"pins_rev":"$rev"}"""
        val snapshot = TilePins.parse(body)
        assertEquals(rev, snapshot.revision)
        assertTrue(snapshot.items.isEmpty())
    }

    @Test
    fun parsesItemsInPinOrderAndSkipsMalformedOnes() {
        val snapshot = TilePins.parse(PINS_BODY)
        assertEquals(listOf(TILE_A, TILE_B, TILE_C), snapshot.items.map { it.tileId })
        val (a, b, c) = snapshot.items
        assertEquals(TilePinOrigin.Agent("Claude"), a.origin)
        assertEquals("who i talked with this month", a.title)
        assertEquals(TilePinOrigin.OwnerFile, b.origin)
        assertEquals("gib", b.title)
        assertEquals(TilePinOrigin.Record("at://did:plc:example/app.tile/1", "alice.example.com"), c.origin)
    }

    @Test
    fun malformedEnvelopeThrows() {
        assertFailsWith<IllegalArgumentException> { TilePins.parse("""{"items":[]}""") }
        assertFailsWith<IllegalArgumentException> { TilePins.parse("""{"pins_rev":"x"}""") }
    }

    @Test
    fun choosesTheSmallestRasterIconAtLeastTwiceTheChip() {
        val icons = listOf(
            TilePinIcon(CID_1, "image/svg+xml", "any", null),
            TilePinIcon(CID_2, "image/png", "48x48", null),
            TilePinIcon(CID_3, "image/png", "192x192", "any maskable"),
            TilePinIcon(CID_4, "image/webp", "512x512", null),
            TilePinIcon(CID_5, "image/png", "96x96", "maskable"),
        )
        assertEquals(CID_3, TilePins.chooseIcon(icons, chipPx = 68)?.cid)
        assertEquals(CID_4, TilePins.chooseIcon(icons, chipPx = 200)?.cid)
        // Nothing big enough: the largest declared raster.
        assertEquals(CID_4, TilePins.chooseIcon(icons, chipPx = 400)?.cid)
    }

    @Test
    fun svgOnlyOrOversizeMeansLetterChip() {
        assertNull(TilePins.chooseIcon(listOf(TilePinIcon(CID_1, "image/svg+xml")), 68))
        assertNull(TilePins.chooseIcon(listOf(TilePinIcon(CID_2, "image/png", "2048x2048")), 68))
    }

    @Test
    fun letterChipUsesPackageColoursOnlyAtFourPointFiveToOne() {
        val good = pin(theme = "#F2C14E", background = "#1F3A5F")
        assertEquals(0xFF1F3A5F.toInt() to 0xFFF2C14E.toInt(), TilePins.letterChipColors(good))
        val short = pin(theme = "#fff", background = "#000")
        assertEquals(0xFF000000.toInt() to 0xFFFFFFFF.toInt(), TilePins.letterChipColors(short))
        val close = pin(theme = "#777777", background = "#888888")
        assertNull(TilePins.letterChipColors(close))
        assertNull(TilePins.letterChipColors(pin(theme = "red", background = "#000000")))
        assertNull(TilePins.letterChipColors(pin(theme = null, background = "#000000")))
    }

    @Test
    fun chipLetterIsTheFirstLetterOfTheTitleAsWritten() {
        assertEquals("s", TilePins.chipLetter(pin(name = "sleep and walking rhythm")))
        assertEquals("w", TilePins.chipLetter(pin(name = "  “where my week took me”")))
        assertEquals("G", TilePins.chipLetter(pin(name = "long name", short = "Gib")))
    }

    private fun pin(
        theme: String? = null,
        background: String? = null,
        name: String = "x",
        short: String? = null,
    ) = TilePin(TILE_A, CID_1, name, short, theme, background)

    companion object {
        const val TILE_A = "tl_0000000000000000000000a1"
        const val TILE_B = "tl_0000000000000000000000b2"
        const val TILE_C = "tl_0000000000000000000000c3"
        const val CID_1 = "bafkreiaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val CID_2 = "bafkreibbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        const val CID_3 = "bafkreicccccccccccccccccccccccccccccccccccccccccccccccccccc"
        const val CID_4 = "bafkreiddddddddddddddddddddddddddddddddddddddddddddddddddddd"
        const val CID_5 = "bafkreieeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
        const val MANIFEST = "bafyreimanifestaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

        val PINS_BODY = """
            {"pins_rev":"r2","items":[
              {"tile_id":"$TILE_C","manifest_cid":"$MANIFEST","name":"minesweeper","icons":[],
               "origin":{"kind":"atproto_record","uri":"at://did:plc:example/app.tile/1","handle_hint":"alice.example.com"},
               "pinned_at_ms":300,"has_pending_update":false,"has_wasm_asset":false},
              {"tile_id":"$TILE_A","manifest_cid":"$MANIFEST","name":"who i talked with this month",
               "icons":[{"src":"icon.png","cid":"$CID_2","content_type":"image/png","sizes":"192x192"}],
               "origin":{"kind":"agent","label":"Claude"},"pinned_at_ms":100,"has_pending_update":true,"has_wasm_asset":false},
              {"tile_id":"not-a-tile","manifest_cid":"$MANIFEST","name":"bad","origin":{"kind":"owner_file"},"pinned_at_ms":1},
              {"tile_id":"$TILE_B","manifest_cid":"$MANIFEST","name":"gib the cat","short_name":"gib",
               "theme_color":"#F2C14E","background_color":"#1F3A5F",
               "origin":{"kind":"owner_file"},"pinned_at_ms":200,"has_pending_update":false,"has_wasm_asset":true}
            ]}
        """.trimIndent()
    }
}
