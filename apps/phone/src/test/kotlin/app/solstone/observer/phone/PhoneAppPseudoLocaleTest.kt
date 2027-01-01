// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.PhoneTextReader
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.formfactor.phone.WatchSourcePageModel
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.observer.phone.garmin.GarminDeviceStatus
import app.solstone.observer.phone.garmin.GarminEnvironmentProbe
import app.solstone.observer.phone.garmin.GarminStatusSnapshot
import app.solstone.observer.phone.garmin.GarminWatchAppStatus
import app.solstone.observer.phone.garmin.GarminWatchPage
import app.solstone.observer.phone.wear.PhoneWatchContactStore
import app.solstone.observer.phone.wear.WatchPlatform
import app.solstone.platform.persistence.room.ImportChange
import java.io.File
import java.util.Base64
import java.util.Locale
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * Dev/test-only pre-interpolation en-XA sweep for apps/phone and core/observer.
 * Skipped unless invoked via `make pseudo-locale` (`-Dsolstone.pseudoLocale=1`).
 */
class PhoneAppPseudoLocaleTest {
    private data class TemplateEntry(val risk: String, val msgId: String, val template: String)
    private data class Violation(val scenario: String, val kind: String, val detail: String, val rendered: String)

    private val scenarios = linkedSetOf<String>()
    private val badCanaries = mutableListOf<String>()
    private val violations = mutableListOf<Violation>()
    private val now = 1_800_000_000_000L

    private val allowedPhrases = listOf(
        "sol pbc",
        "github.com/solpbc/solstone-android",
        "solpbc.org/privacy",
        "support.solstone.app",
        "https://creativecommons.org/licenses/by/3.0/us/",
        "fixture-host.example",
        "example.invalid",
        "solstone.me",
    )
    private val allowedExact = setOf(
        "solstone", "vit",
        "FixtureAlpha", "FixtureBeta", "FixtureArgAlpha", "FixtureArgBeta",
        "FixtureColor", "FixtureIcon", "FixtureWord", "FixtureFile", "FixtureError",
        "FixtureServerMsg", "FixtureClock", "FixtureDevice", "FixtureAddress",
        "FixtureState", "FixtureWarn",
    )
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
        if (Regex("(?<![A-Za-z⟦])null(?![A-Za-z⟧])").containsMatchIn(stripBracketed(rendered))) {
            violations += Violation(scenario, "null_leak", "literal null leaked outside brackets", rendered)
        }
        var outside = stripBracketed(rendered)
        for (phrase in allowedPhrases) outside = outside.replace(phrase, " ")
        val hits = alphaRun.findAll(outside)
            .map { it.value }
            .filter { it.length > 1 && it !in allowedExact }
            .toList()
        if (hits.isNotEmpty()) {
            violations += Violation(scenario, "unbracketed", "unallowlisted runs: ${hits.joinToString(",")}", rendered)
        }
    }

    private fun loadCatalog(tsv: File): Map<Pair<String, String>, TemplateEntry> {
        val map = linkedMapOf<Pair<String, String>, TemplateEntry>()
        tsv.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val parts = line.split('\t')
            if (parts[0] != "android-phone") return@forEachLine
            val text = String(Base64.getDecoder().decode(parts[5]), Charsets.UTF_8)
            map[parts[1] to parts[2]] = TemplateEntry(parts[3], parts[4], text)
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

    private fun writeReport(dir: File) {
        dir.mkdirs()
        val out = buildString {
            append('{')
            append("\"module\":\"apps-phone\",")
            append("\"phone_ids_checked\":0,")
            append("\"wear_ids_checked\":0,")
            append("\"scenarios\":[").append(scenarios.joinToString(",") { jsonEscape(it) }).append("],")
            append("\"bad_canaries\":[").append(badCanaries.joinToString(",") { jsonEscape(it) }).append("],")
            append("\"violations\":[")
            append(violations.joinToString(",") { v ->
                "{\"scenario\":${jsonEscape(v.scenario)},\"kind\":${jsonEscape(v.kind)},\"detail\":${jsonEscape(v.detail)},\"rendered\":${jsonEscape(v.rendered)}}"
            })
            append("]}")
        }
        File(dir, "apps-phone.json").writeText(out, Charsets.UTF_8)
    }

    @Test
    fun pseudoLocaleSweep() {
        assumeTrue("SOLSTONE_PSEUDO_LOCALE disabled", System.getProperty("solstone.pseudoLocale") == "1")
        val catalogPath = File(System.getProperty("solstone.pseudoCatalog") ?: error("missing solstone.pseudoCatalog"))
        val reportDir = File(System.getProperty("solstone.pseudoReportDir") ?: error("missing solstone.pseudoReportDir"))
        val prevReader = PhoneText.reader
        val prevLocale = PhoneText.locale
        val catalog = loadCatalog(catalogPath)
        try {
            PhoneText.reader = PhoneTextReader { id, key, quantity, args ->
                val qty = if (quantity == 1) "one" else "other"
                val entry = (if (quantity == null) catalog[key to "other"] else catalog[key to qty] ?: catalog[key to "other"])
                    ?: error("Missing pseudo-locale template for id=$id key=$key qty=$quantity")
                String.format(Locale.US, entry.template, *args)
            }
            PhoneText.locale = { Locale.forLanguageTag("en-XA") }

            scenarios += "canary.pre_interpolation"
            val canary = phoneText("android.about.last.seen.phrase", "relative" to "FixtureArgAlpha")
            if (!stripBracketed(canary).contains("FixtureArgAlpha")) badCanaries += "placeholder-swallowed"

            scenarios += "app.owner_facts"
            val unpairedFacts = phoneJournalFacts(PairingGraphSnapshot.Absent(1), null, false)
            checkText("app.owner_facts:unpaired_conn", unpairedFacts.connection)
            checkText("app.owner_facts:unpaired_intake", unpairedFacts.intake)
            val onlineStatus = PhoneStatusModel(
                paired = true, online = true, pendingCount = 0, hasContentPending = false,
                awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false,
            )
            for (relay in listOf(null, "https://link.solstone.app", "https://fixture-host.example")) {
                val home = PairedHome(
                    instanceId = "h1", homeLabel = "FixtureDevice", relayOrigin = relay,
                    caChainFingerprint = "sha256:ca", clientCertFingerprint = "sha256:client",
                    observerHandle = "phone", deviceToken = null, expiresAt = null, state = IdentityState.PAIRED,
                )
                val snap = PairingGraphSnapshot.Committed(
                    sequenceNumber = 1L, revisions = GraphRevisions(1, 1, 1), home = home,
                    hasDirectEndpoint = (relay == null), directAssociated = (relay == null), relayLiveEligible = (relay != null),
                )
                val f = phoneJournalFacts(snap, onlineStatus, true)
                checkText("app.owner_facts:loc:$relay", f.location)
                checkText("app.owner_facts:conn:$relay", f.connection)
                checkText("app.owner_facts:intake:$relay", f.intake)
            }

            scenarios += "app.approval_sheet"
            val mark = JournalMark(
                icon1 = JournalMarkIcon("FixtureIcon", "<svg/>", "FixtureColor", "#E8913A", 0),
                icon2 = JournalMarkIcon("FixtureIcon", "<svg/>", "FixtureColor", "#E8913A", 45),
                words = listOf("FixtureWord", "FixtureWord"),
            )
            checkText("app.approval_sheet:full", fullMarkText(mark))

            scenarios += "app.share_type_word"
            for (mime in listOf(null, "application/pdf", "image/png", "audio/mp4", "text/plain", "application/octet-stream")) {
                checkText("app.share_type_word:$mime", ownerTypeWord(mime))
            }

            scenarios += "app.import_pane_source"
            for (chg in ImportChange.entries) {
                checkText("app.import_pane_source:$chg", importChangeText(chg))
            }

            scenarios += "app.import_notification"
            // JVM fallback when Android Context is null uses SI unit suffixes (runtime uses Formatter.formatShortFileSize).
            val expectedSizes = listOf(512L to "512 B", 4096L to "4 KB", 5_242_880L to "5.2 MB", 2_147_483_648L to "2.1 GB")
            for ((bytes, expected) in expectedSizes) {
                val actual = formatBytesFallback(bytes)
                if (actual != expected) {
                    violations += Violation("app.import_notification:$bytes", "format_drift", "unexpected byte fallback", actual)
                }
            }

            scenarios += "app.export_notification"
            checkText("app.export_notification:channel", ExportDownloadNotification.CHANNEL_NAME)

            scenarios += "app.journal_join_held"
            for (r in JoinHeldReason.entries) {
                checkText("app.journal_join_held:title:$r", phoneText(joinHeldTitleKey(r)))
                checkText("app.journal_join_held:body:$r", phoneText(joinHeldBodyKey(r)))
            }
            for (s in JoinHeldStatusLine.entries) {
                checkText("app.journal_join_held:status:$s", phoneText(joinHeldStatusKey(s)))
            }

            scenarios += "app.shortcuts_and_tile"
            val tileCases = listOf(
                "off" to decideAudioTilePresentation(false, false, false, false, "FixtureState", "FixtureWarn"),
                "on" to decideAudioTilePresentation(false, true, true, false, "FixtureState", "FixtureWarn"),
                "attention" to decideAudioTilePresentation(false, false, false, true, "FixtureState", "FixtureWarn"),
                "age_closed" to decideAudioTilePresentation(true, true, true, false, "FixtureState", "FixtureWarn"),
            )
            for ((label, pres) in tileCases) {
                checkText("app.shortcuts_and_tile:$label", pres.subtitle)
            }
            val shortcutCases = listOf(
                "enabled" to decideGlowShortcutSet(buildEnabled = true, sdkInt = 35, platformAdmits = true, ageClosed = false),
                "age_closed" to decideGlowShortcutSet(buildEnabled = true, sdkInt = 35, platformAdmits = true, ageClosed = true),
                "old_sdk" to decideGlowShortcutSet(buildEnabled = true, sdkInt = 29, platformAdmits = false, ageClosed = false),
                "old_webview" to decideGlowShortcutSet(buildEnabled = true, sdkInt = 30, platformAdmits = false, ageClosed = false),
            )
            var sawEnabled = false
            var sawDisabled = 0
            for ((label, state) in shortcutCases) {
                when (state) {
                    GlowShortcutState.Enabled -> {
                        sawEnabled = true
                        checkText("app.shortcuts_and_tile:sc_open", phoneText("android.shortcut.glow.open"))
                        checkText("app.shortcuts_and_tile:sc_type", phoneText("android.shortcut.glow.type"))
                    }
                    is GlowShortcutState.Disabled -> {
                        sawDisabled++
                        checkText("app.shortcuts_and_tile:sc_disabled:$label", phoneText(state.messageKey))
                    }
                }
            }
            if (!sawEnabled || sawDisabled < 3) badCanaries += "shortcut-branches-incomplete"

            scenarios += "app.glow_guide"
            val accessCases = listOf(
                GlowGuideAccess(microphoneDenied = false, cameraDenied = false),
                GlowGuideAccess(microphoneDenied = false, cameraDenied = true),
                GlowGuideAccess(microphoneDenied = true, cameraDenied = false),
                GlowGuideAccess(microphoneDenied = true, cameraDenied = true),
            )
            for (cam in GlowGuideCamera.entries) {
                for (access in accessCases) {
                    val effective = glowGuideEffectiveCamera(cam, access.cameraDenied)
                    val lead = glowGuideLeadKeys(cam, access).joinToString("\n") { phoneText("android.glow.$it") }
                    checkText(
                        "app.glow_guide:lead:$cam:mic${access.microphoneDenied}:cam${access.cameraDenied}",
                        lead,
                    )
                    glowGuideTiles(effective, dual = (effective == GlowGuideCamera.BOTH)).forEach {
                        checkText("app.glow_guide:tile_title:${it.titleKey}", phoneText("android.glow.${it.titleKey}"))
                        checkText("app.glow_guide:tile_caption:${it.captionKey}", phoneText("android.glow.${it.captionKey}"))
                    }
                    glowGuideFooterKeys(effective, cameraDenied = access.cameraDenied).forEach {
                        checkText("app.glow_guide:footer:$it", phoneText("android.glow.$it"))
                    }
                }
            }

            scenarios += "app.web_tile_bar"
            checkText("app.web_tile_bar:fixture", WebTileActivity.barText("FixtureAlpha"))

            scenarios += "app.watch_source_builder"
            for (contact in listOf(
                null,
                PhoneWatchContactStore.Contact(now - 10_000L, WatchCourierProtocol.PROTOCOL_VERSION - 1, 2, WatchPlatform.WEAR),
                PhoneWatchContactStore.Contact(now - 10_000L, WatchCourierProtocol.PROTOCOL_VERSION + 1, 0, WatchPlatform.WEAR),
                PhoneWatchContactStore.Contact(now - 45 * 60_000L, WatchCourierProtocol.PROTOCOL_VERSION, null, WatchPlatform.WEAR),
                PhoneWatchContactStore.Contact(now - 45 * 60_000L, WatchCourierProtocol.PROTOCOL_VERSION, 3, WatchPlatform.WEAR),
                PhoneWatchContactStore.Contact(now + 10_000L, WatchCourierProtocol.PROTOCOL_VERSION, 0, WatchPlatform.WEAR),
            )) {
                val wm = buildWearWatchSourcePageModel(contact, 1_000L, 0, storageLow = true, playServicesAvailable = false, nowMs = now, onUpdateSolstoneApp = {}, onUpdatePlayServices = {})
                if (wm != null) {
                    checkText("app.watch_source_builder:notice", wm.notice)
                    checkText("app.watch_source_builder:action", wm.actionLabel)
                    checkText("app.watch_source_builder:oldPlay", wm.oldPlayServicesNotice)
                    val last = wm.lastContactDisplayText
                    if (contact != null && now - contact.at !in 0L until 60 * 60_000L) {
                        // DateTimeFormatter CLDR falls back to en for synthetic en-XA.
                        if (last.isBlank() || unbalanced(last) || last.contains("null")) {
                            violations += Violation("app.watch_source_builder:last", "cldr_format", "bad date format", last)
                        }
                    } else {
                        checkText("app.watch_source_builder:last", last)
                    }
                    checkText("app.watch_source_builder:tileAttn", wm.tileAttentionSummary)
                }
            }
            val errWm = buildWatchReadErrorFallback(null, WatchSourcePageModel()) {}
            if (errWm != null) {
                checkText("app.watch_source_builder:err_notice", errWm.notice)
                checkText("app.watch_source_builder:err_action", errWm.actionLabel)
            }

            scenarios += "app.garmin_watch_page"
            val garminModel = GarminWatchPage.buildForStatus(
                context = null,
                status = GarminStatusSnapshot(
                    connectAppStatus = GarminEnvironmentProbe.ConnectAppStatus.READY,
                    deviceStatus = GarminDeviceStatus.CONNECTED,
                    deviceName = "FixtureDevice",
                    watchAppStatus = GarminWatchAppStatus.Installed(1),
                ),
                contact = PhoneWatchContactStore.Contact(now - 45 * 60_000L, WatchCourierProtocol.PROTOCOL_VERSION, 0, WatchPlatform.GARMIN),
                firstReceiptEpochMs = 1_000L,
                heldOnPhone = 0,
                storageLow = true,
                nowMs = now,
            )
            checkText("app.garmin_watch_page:notice", garminModel.notice)
            checkText("app.garmin_watch_page:held", garminModel.watchWaitingText)
            checkText("app.garmin_watch_page:relay", garminModel.relayNoticeShort)

            writeReport(reportDir)
        } finally {
            PhoneText.reader = prevReader
            PhoneText.locale = prevLocale
        }
    }
}
