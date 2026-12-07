// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class JournalTileHostTest {
    private val tileContract = assertNotNull(parseTileHostContract(File("src/main/assets/journal-web-host/tile-host-contract.json").readBytes()))
    private val importContract = assertNotNull(parseImportHostContract(File("src/main/assets/journal-web-host/import-host-contract.json").readBytes()))
    private val tileId = "tl_" + "0".repeat(23) + "1"
    private var on = true
    private val opens = mutableListOf<String>()
    private var outcome: WebTileOpenResult = WebTileOpenResult.Opened
    private val answers = mutableListOf<Map<String, Any?>>()
    private val host = JournalTileHost(tileContract, { on }) { id, result -> opens += id; result(outcome); result(outcome) }

    private fun send(message: Map<String, Any?>) = host.handle(message) { answers += it }

    @Test
    fun theVendoredContractMatchesTheImportHost() {
        assertEquals("tile.open", tileContract.open)
        assertEquals("tile.result", tileContract.result)
        assertEquals(importContract.capability, tileContract.capability)
        assertEquals(2, tileContract.version)
    }

    @Test
    fun tileOpenAnswersTileResultOnceForEachOutcome() {
        send(mapOf("type" to "tile.open", "id" to "r1", "tileId" to tileId))
        assertEquals(mapOf("type" to "tile.result", "id" to "r1", "status" to "opened"), answers.single())
        outcome = WebTileOpenResult.Unavailable("journal_offline")
        send(mapOf("type" to "tile.open", "id" to "r2", "tileId" to tileId))
        assertEquals(mapOf("type" to "tile.result", "id" to "r2", "status" to "unavailable", "reason" to "journal_offline"), answers.last())
        outcome = WebTileOpenResult.Unsupported("platform_gate")
        send(mapOf("type" to "tile.open", "id" to "r3", "tileId" to tileId))
        assertEquals(mapOf("type" to "tile.result", "id" to "r3", "status" to "unsupported", "reason" to "platform_gate"), answers.last())
        assertEquals(3, answers.size, "a second callback from the opener is dropped")
    }

    @Test
    fun unsupportedWhenTilesAreOffOrTheMessageIsMalformed() {
        on = false
        send(mapOf("type" to "tile.open", "id" to "r1", "tileId" to tileId))
        on = true
        send(mapOf("type" to "tile.open", "id" to "r2", "tileId" to "tl_BAD"))
        send(mapOf("type" to "tile.open", "requestId" to "r3", "tileId" to tileId))
        assertEquals(listOf("r1", "r2", null), answers.map { it["id"] })
        assertTrue(answers.all { it["type"] == "unsupported" })
        assertTrue(opens.isEmpty())
    }

    @Test
    fun theTemplateAdvertisesTileOpenOnlyWithTheTileContract() {
        val template = File("src/main/assets/journal-web-host/import-host.js").readText()
        val origin = "https://journal.example:7443"
        val off = journalImportHostScript(template, importContract, origin)
        val onScript = journalImportHostScript(template, importContract, origin, tileContract = tileContract)
        assertTrue(off.substringAfterLast("})(").contains("null, \"$origin\""), "no tile contract: tileTypes stays empty")
        assertFalse(off.substringAfterLast("})(").contains("tile.open"))
        assertTrue(onScript.substringAfterLast("})(").contains("\"tile.open\""))
        assertTrue("__" !in onScript.substringAfterLast("})("), "every placeholder is filled")
        assertTrue(template.contains("...dashboardTypes, ...tileTypes]"), "tile.open joins types only through tileTypes")
    }
}
