// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson

/** The vendored `tile-host-contract.json`: the dashboard's `tile.open` tokens. */
internal data class TileHostContract(
    val json: String,
    val capability: String,
    val version: Int,
    val open: String,
    val result: String,
    val unsupported: String,
)

internal fun parseTileHostContract(bytes: ByteArray): TileHostContract? = runCatching {
    val text = String(bytes, Charsets.UTF_8)
    val root = parseJson(text) as Map<*, *>
    val statuses = (root["statuses"] as List<*>).map { it as String }
    require(statuses.containsAll(listOf(STATUS_OPENED, STATUS_UNSUPPORTED, STATUS_UNAVAILABLE)))
    TileHostContract(
        json = toJson(root),
        capability = root["capability"] as String,
        version = (root["version"] as Number).toInt(),
        open = root["open"] as String,
        result = root["result"] as String,
        unsupported = root["unsupported"] as String,
    )
}.getOrNull()

private const val STATUS_OPENED = "opened"
private const val STATUS_UNSUPPORTED = "unsupported"
private const val STATUS_UNAVAILABLE = "unavailable"
private val TILE_ID = Regex("^tl_[0-9a-f]{24}$")

/**
 * The dashboard's `tile.open` (D2). It answers `{type: tile.result, id, status, reason?}`, or
 * `unsupported` when tiles aren't on for this journal. The page only sees `tile.open` in `types` when
 * they were on as the sheet was built; [tilesOn] is checked again here.
 */
internal class JournalTileHost(
    private val contract: TileHostContract,
    private val tilesOn: () -> Boolean,
    private val open: (tileId: String, result: (WebTileOpenResult) -> Unit) -> Unit,
) {
    fun handles(type: Any?): Boolean = type == contract.open

    fun handle(message: Map<*, *>, answer: (Map<String, Any?>) -> Unit) {
        val id = message["id"] as? String
        val tileId = message["tileId"] as? String
        if (id == null || id.isEmpty() || id.length > 128 || tileId == null || !TILE_ID.matches(tileId) || !tilesOn()) {
            answer(mapOf("type" to contract.unsupported, "id" to id))
            return
        }
        var answered = false
        open(tileId) { result ->
            synchronized(this) {
                if (answered) return@open
                answered = true
            }
            answer(resultBody(id, result))
        }
    }

    private fun resultBody(id: String, result: WebTileOpenResult): Map<String, Any?> = when (result) {
        WebTileOpenResult.Opened -> linkedMapOf("type" to contract.result, "id" to id, "status" to STATUS_OPENED)
        is WebTileOpenResult.Unsupported ->
            linkedMapOf("type" to contract.result, "id" to id, "status" to STATUS_UNSUPPORTED, "reason" to result.reason)
        is WebTileOpenResult.Unavailable ->
            linkedMapOf("type" to contract.result, "id" to id, "status" to STATUS_UNAVAILABLE, "reason" to result.reason)
    }
}
