// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import app.solstone.core.crypto.jidFromCaPem
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.core.rust.PhoneRust

/** The mark of the journal whose CA this is. Costly: call it off the main thread, and keep it. */
fun journalMarkFromCaPem(caPem: String): JournalMark = journalMarkFromJid(jidFromCaPem(caPem))

/** The same mark `spl_core::mark::mark_from_jid` gives for [jid], derived in shared Rust. */
fun journalMarkFromJid(jid: String): JournalMark {
    val req = toJson(mapOf("jid" to jid)).toByteArray(Charsets.UTF_8)
    return decodeMark(PhoneRust.splDeriveMark(req), strict = false)
}

fun decodeComparison(raw: ByteArray): JournalMark = decodeMark(raw, strict = true)

private fun decodeMark(raw: ByteArray, strict: Boolean): JournalMark {
    val root = parseJson(raw.toString(Charsets.UTF_8)) as? Map<*, *>
        ?: throw IllegalArgumentException("malformed mark derivation response")
    if (root["ok"] != true) {
        val err = root["error"] as? Map<*, *>
        val msg = err?.get("message") as? String ?: "failed to derive journal mark"
        throw IllegalArgumentException(msg)
    }
    val value = root["value"] as? Map<*, *>
        ?: throw IllegalArgumentException("missing journal mark value")
    if (strict) {
        for (key in listOf("icon1", "icon2")) {
            val icon = requireNotNull(value[key] as? Map<*, *>)
            require(exactJsonInteger(icon["rot"]) in setOf(0L, 45L))
        }
    }
    val icon1 = parseMarkIcon(value["icon1"] as? Map<*, *>)
    val icon2 = parseMarkIcon(value["icon2"] as? Map<*, *>)
    val words = (value["words"] as? List<*>)?.map { it as? String ?: throw IllegalArgumentException("invalid mark word") }
        ?: throw IllegalArgumentException("missing mark words")
    require(words.size == 2) { "expected two mark words" }
    if (strict) {
        require(words.none { it.isBlank() })
        for (icon in listOf(icon1, icon2)) {
            require(icon.name.isNotBlank() && icon.svg.isNotBlank() && icon.colorName.isNotBlank())
            require(icon.colorHex.matches(Regex("#[a-fA-F0-9]{6}")))
        }
    }
    return JournalMark(icon1 = icon1, icon2 = icon2, words = words)
}

private fun parseMarkIcon(map: Map<*, *>?): JournalMarkIcon {
    requireNotNull(map) { "missing journal mark icon" }
    val color = map["color"] as? Map<*, *> ?: throw IllegalArgumentException("missing journal mark color")
    val rot = exactJsonInteger(map["rot"])?.toInt()
        ?: (map["rot"] as? Number)?.toInt()
        ?: throw IllegalArgumentException("missing journal mark rotation")
    return JournalMarkIcon(
        name = map["name"] as? String ?: throw IllegalArgumentException("missing icon name"),
        svg = map["svg"] as? String ?: throw IllegalArgumentException("missing icon svg"),
        colorName = color["name"] as? String ?: throw IllegalArgumentException("missing color name"),
        colorHex = color["hex"] as? String ?: throw IllegalArgumentException("missing color hex"),
        rot = rot,
    )
}
