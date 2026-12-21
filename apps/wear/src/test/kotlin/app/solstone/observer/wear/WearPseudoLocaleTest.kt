// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.core.watch.courier.WatchSessionEndReason
import app.solstone.core.watch.courier.WatchSessionReduction
import app.solstone.core.watch.courier.WatchSessionState
import java.io.File
import java.util.Base64
import java.util.Locale
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * Dev/test-only pre-interpolation en-XA sweep for apps/wear.
 * Skipped unless invoked via `make pseudo-locale` (`-Dsolstone.pseudoLocale=1`).
 */
class WearPseudoLocaleTest {
    private data class Violation(val scenario: String, val kind: String, val detail: String, val rendered: String)

    private val scenarios = linkedSetOf<String>()
    private val badCanaries = mutableListOf<String>()
    private val violations = mutableListOf<Violation>()
    private val now = 1_800_000_000_000L

    private val allowedPhrases = listOf("sol pbc", "solstone.me")
    private val allowedExact = setOf("solstone", "vit", "FixtureArgAlpha", "FixtureArgBeta", "FixtureClock", "FixtureLabel", "FixtureValue", "FixtureName")
    private val alphaRun = Regex("[A-Za-z][A-Za-z0-9'\\u2019-]*")

    private fun stripBracketed(text: String): String {
        val out = StringBuilder(text.length)
        var depth = 0
        for (ch in text) {
            when (ch) {
                '⟦' -> depth++
                '⟧' -> if (depth > 0) {
                    depth--
                    if (depth == 0) out.append(' ')
                }
                else -> if (depth == 0) out.append(ch)
            }
        }
        return out.toString()
    }

    private fun unbalanced(text: String): Boolean {
        var depth = 0
        for (ch in text) {
            when (ch) {
                '⟦' -> depth++
                '⟧' -> {
                    depth--
                    if (depth < 0) return true
                }
            }
        }
        return depth != 0
    }

    private fun checkText(scenario: String, rendered: String?) {
        if (rendered == null) return
        if (unbalanced(rendered)) {
            violations += Violation(scenario, "brackets", "unbalanced pseudo delimiters", rendered)
            return
        }
        var outside = stripBracketed(rendered)
        if (Regex("(?<![A-Za-z⟦])null(?![A-Za-z⟧])").containsMatchIn(outside)) {
            violations += Violation(scenario, "null_leak", "literal null leaked outside brackets", rendered)
        }
        for (phrase in allowedPhrases) outside = outside.replace(phrase, " ")
        val hits = alphaRun.findAll(outside)
            .map { it.value }
            .filter { it.length > 1 && it !in allowedExact }
            .toList()
        if (hits.isNotEmpty()) {
            violations += Violation(scenario, "unbracketed", "unallowlisted runs: ${hits.joinToString(",")}", rendered)
        }
    }

    private fun loadWearCatalog(tsv: File): Map<Pair<String, String>, Pair<String, String>> {
        val map = linkedMapOf<Pair<String, String>, Pair<String, String>>()
        tsv.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val parts = line.split('\t')
            if (parts[0] != "android-wear") return@forEachLine
            val text = String(Base64.getDecoder().decode(parts[5]), Charsets.UTF_8)
            map[parts[4] to parts[2]] = parts[3] to text
        }
        return map
    }

    private fun jsonEscape(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private fun writeReport(dir: File, wearIdsChecked: Int) {
        dir.mkdirs()
        val out = buildString {
            append('{')
            append("\"module\":\"apps-wear\",")
            append("\"phone_ids_checked\":0,")
            append("\"wear_ids_checked\":").append(wearIdsChecked).append(',')
            append("\"scenarios\":[").append(scenarios.joinToString(",") { jsonEscape(it) }).append("],")
            append("\"bad_canaries\":[").append(badCanaries.joinToString(",") { jsonEscape(it) }).append("],")
            append("\"violations\":[")
            append(violations.joinToString(",") { v ->
                "{\"scenario\":${jsonEscape(v.scenario)},\"kind\":${jsonEscape(v.kind)},\"detail\":${jsonEscape(v.detail)},\"rendered\":${jsonEscape(v.rendered)}}"
            })
            append("]}")
        }
        File(dir, "apps-wear.json").writeText(out, Charsets.UTF_8)
    }

    @Test
    fun pseudoLocaleSweep() {
        assumeTrue("SOLSTONE_PSEUDO_LOCALE disabled", System.getProperty("solstone.pseudoLocale") == "1")
        val catalogPath = File(System.getProperty("solstone.pseudoCatalog") ?: error("missing solstone.pseudoCatalog"))
        val reportDir = File(System.getProperty("solstone.pseudoReportDir") ?: error("missing solstone.pseudoReportDir"))
        val catalog = loadWearCatalog(catalogPath)
        val byName = WatchMessage.entries.associateBy { msg ->
            // Match enum names against catalog keys via EnglishWatchCopy fallback for ID discovery.
            msg
        }
        val keyByEnum = mutableMapOf<WatchMessage, String>()
        val messagesJson = sequenceOf(File("i18n/messages.json"), File("../i18n/messages.json"), File("../../i18n/messages.json"))
            .first { it.exists() }.readText(Charsets.UTF_8)
        Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]+)\"").findAll(messagesJson).forEach { m ->
            val msgId = m.groupValues[1]
            val enumName = m.groupValues[2]
            WatchMessage.entries.firstOrNull { it.name == enumName }?.let { keyByEnum[it] = msgId }
        }
        val copy = object : WatchCopy {
            override fun text(message: WatchMessage, vararg arguments: Any): String {
                val id = keyByEnum.getValue(message)
                val tpl = catalog[id to "other"]?.second ?: error("Missing wear pseudo template for $id")
                return String.format(Locale.US, tpl, *arguments)
            }

            override fun quantity(message: WatchMessage, quantity: Int, vararg arguments: Any): String {
                val id = keyByEnum.getValue(message)
                val form = if (quantity == 1) "one" else "other"
                val tpl = (catalog[id to form] ?: catalog[id to "other"])?.second ?: error("Missing wear pseudo plural for $id/$form")
                return String.format(Locale.US, tpl, *arguments)
            }
        }

        scenarios += "canary.pre_interpolation"
        val canary = copy.text(WatchMessage.MINUTES_AGO, "FixtureArgAlpha")
        if (!stripBracketed(canary).contains("FixtureArgAlpha")) badCanaries += "placeholder-swallowed: $canary"

        scenarios += "catalog.wear.all"
        scenarios += "catalog.wear.plurals"
        var checked = 0
        for (msg in byName.values) {
            val id = keyByEnum[msg]
            if (id == null) {
                badCanaries += "missing-enum-mapping:${msg.name}"
                continue
            }
            checked++
            if (catalog.containsKey(id to "one")) {
                for (q in listOf(0, 1, 2, 60)) {
                    checkText("catalog.wear.plurals:${msg.name}:$q", copy.quantity(msg, q, q.toString()))
                }
            } else {
                checkText("catalog.wear.all:${msg.name}", copy.text(msg, "FixtureArgAlpha", "FixtureArgBeta"))
            }
        }

        scenarios += "wear.face_presenter"
        val faceStates = listOf(
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.ENDED), false, null, 0, false, false, false, false, false, null, null, now),
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.ENDED), false, null, null, true, true, true, true, true, WatchCourierProtocol.PROTOCOL_VERSION, now - 45 * 60_000L, now),
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.ACTIVE), true, 3_905_000L, 2, false, false, false, false, false, WatchCourierProtocol.PROTOCOL_VERSION, now - 30_000L, now),
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.STARTING), true, null, 0, false, false, false, false, false, WatchCourierProtocol.PROTOCOL_VERSION, now - 30_000L, now),
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.INTERRUPTED), true, 59_000L, 1, false, false, false, false, false, WatchCourierProtocol.PROTOCOL_VERSION - 1, now - 30_000L, now),
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.ATTENTION), true, null, 1, false, false, false, false, false, WatchCourierProtocol.PROTOCOL_VERSION + 1, now + 10_000L, now),
        ) + WatchSessionEndReason.entries.map { end ->
            WatchFaceFacts(WatchSessionReduction(WatchSessionState.ENDED, end), false, null, 3, true, true, true, true, true, WatchCourierProtocol.PROTOCOL_VERSION, now - 45 * 60_000L, now)
        }
        for ((i, f) in faceStates.withIndex()) {
            val m = WatchFacePresenter.present(f, copy) { "FixtureClock" }
            checkText("wear.face_presenter:$i:label", m.controlLabel)
            checkText("wear.face_presenter:$i:hint", m.controlHint)
            checkText("wear.face_presenter:$i:pill", m.pill)
            checkText("wear.face_presenter:$i:header", m.header)
            checkText("wear.face_presenter:$i:headerSub", m.headerSub)
            checkText("wear.face_presenter:$i:spoken", m.headerSpoken)
            m.rows.forEach { (k, v) ->
                checkText("wear.face_presenter:$i:row_k", k)
                checkText("wear.face_presenter:$i:row_v", v)
            }
            checkText("wear.face_presenter:$i:next", m.nextStep)
            m.notes.forEach { checkText("wear.face_presenter:$i:note", it) }
        }

        scenarios += "wear.session_copy"
        for (st in WatchSessionState.entries) {
            checkText("wear.session_copy:$st:null", WatchSessionCopy.label(WatchSessionReduction(st, null), copy))
            for (end in WatchSessionEndReason.entries) {
                checkText("wear.session_copy:$st:$end", WatchSessionCopy.label(WatchSessionReduction(st, end), copy))
            }
        }

        scenarios += "wear.elapsed_format"
        for (sec in listOf(0L, 1L, 2L, 59L, 60L, 120L, 3600L, 3660L, 7320L)) {
            checkText("wear.elapsed_format:disp:$sec", WatchFacePresenter.elapsedDisplay(sec, copy))
            checkText("wear.elapsed_format:spoken:$sec", WatchFacePresenter.elapsedSpoken(sec, copy))
        }

        scenarios += "wear.extra_messages"
        checkText("wear.extra_messages:row_spoken", copy.text(WatchMessage.ROW_SPOKEN, "FixtureLabel", "FixtureValue"))
        for (m in listOf(WatchMessage.OPEN, WatchMessage.OPEN_SOLSTONE, WatchMessage.START_A_SESSION, WatchMessage.TILE_SPOKEN, WatchMessage.APP_NAME, WatchMessage.COMPLICATION_UNKNOWN, WatchMessage.COMPLICATION_SPOKEN, WatchMessage.OPEN_SETTINGS, WatchMessage.OPEN_WATCH_SETTINGS, WatchMessage.START_AGAIN)) {
            checkText("wear.extra_messages:${m.name}", copy.text(m))
        }

        scenarios += "wear.glow"
        var tapChoicesVisited = 0
        fun walkChoice(choice: TapChoice) {
            tapChoicesVisited++
            checkText("wear.glow:choice_label:${choice.label.name}", copy.text(choice.label))
            checkText("wear.glow:choice_note:${choice.note.name}", copy.text(choice.note))
            choice.template?.let { tpl ->
                checkText("wear.glow:choice_template:${tpl.name}", copy.text(tpl, "FixtureName"))
            }
            choice.children.forEach(::walkChoice)
        }
        categories.forEach(::walkChoice)
        if (tapChoicesVisited < 100) badCanaries += "wear-glow-choices-too-few:$tapChoicesVisited"
        for (m in listOf(
            WatchMessage.GLOW_OPEN, WatchMessage.GLOW_CLOSE, WatchMessage.GLOW_TITLE,
            WatchMessage.GLOW_GUIDE, WatchMessage.GLOW_HELP, WatchMessage.GLOW_FINISH,
            WatchMessage.GLOW_ENTRY, WatchMessage.GLOW_OK, WatchMessage.GLOW_VOICE,
            WatchMessage.GLOW_TAP, WatchMessage.GLOW_SWITCH, WatchMessage.GLOW_MUTE,
            WatchMessage.GLOW_LOST, WatchMessage.GLOW_DENIED, WatchMessage.GLOW_PERMISSION,
            WatchMessage.GLOW_ALLOW, WatchMessage.GLOW_OPEN_FAILED, WatchMessage.GLOW_SAVE,
            WatchMessage.GLOW_FULL, WatchMessage.GLOW_WRIST, WatchMessage.GLOW_SETUP,
            WatchMessage.GLOW_PENDING, WatchMessage.GLOW_RECENT, WatchMessage.GLOW_BACK,
        )) {
            checkText("wear.glow:msg:${m.name}", copy.text(m))
        }

        writeReport(reportDir, checked)
    }
}
