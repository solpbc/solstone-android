// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.FolderSummary
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.PhoneTextReader
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkIcon
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.CatalogDevice
import app.solstone.core.pl.CatalogDeviceSource
import app.solstone.core.pl.CatalogImporter
import app.solstone.core.pl.CatalogSync
import app.solstone.core.pl.ClaimedJournalMark
import app.solstone.core.pl.JournalVersionFreshness
import app.solstone.core.pl.JournalVersionReading
import app.solstone.core.pl.MigrationClient
import app.solstone.core.pl.SharedSourceRow as PlSharedSourceRow
import app.solstone.core.pl.SourcesCatalog
import app.solstone.core.pl.TilePinOrigin
import app.solstone.core.pl.aboutBlock
import app.solstone.core.pl.decodeAbout
import app.solstone.core.pl.freshnessSuffix
import app.solstone.core.pl.journalDisplayLine
import app.solstone.core.pl.renderLine
import app.solstone.core.push.PushMessageHandler
import app.solstone.core.push.applyPresentation
import app.solstone.core.push.parsePushCatalog
import app.solstone.core.screenshots.HistoryChoice
import app.solstone.core.screenshots.confirmLabel
import app.solstone.core.spool.GapConversionState
import app.solstone.core.spool.GapDayLoss
import app.solstone.core.spool.GapNoticeRow
import app.solstone.core.spool.formatGapTechnicalDetails
import app.solstone.core.spool.formatGapTechnicalRow
import app.solstone.core.spool.gapDayLine
import app.solstone.core.watch.courier.WatchSourcePageModel
import app.solstone.observer.formfactor.shared.pairLinkDispatchText
import app.solstone.observer.formfactor.shared.pairStatusText
import app.solstone.observer.harness.ConnectivityFailure
import app.solstone.observer.harness.HarnessBacklogStatus
import app.solstone.observer.harness.HarnessPairProbeResult
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.MigrationSurface
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.PairAttemptOutcome
import app.solstone.observer.harness.PairLinkDispatchResult
import app.solstone.observer.harness.PairRoute
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.UnknownJournalAnswer
import app.solstone.observer.harness.displayFor
import app.solstone.observer.harness.migrationClientActivityLine
import app.solstone.observer.harness.migrationCopy
import app.solstone.observer.harness.reasonDiagnosis
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64
import java.util.Locale
import kotlin.test.Test
import org.junit.Assume.assumeTrue

/**
 * Dev/test-only pre-interpolation en-XA sweep for core, harness, shared, fgs, and formfactor/phone.
 * Skipped unless invoked via `make pseudo-locale` (`-Dsolstone.pseudoLocale=1`).
 */
class PhonePseudoLocaleTest {
    private data class TemplateEntry(val risk: String, val msgId: String, val template: String)
    private data class MetaEntry(
        val id: String,
        val selectorType: String,
        val selectorName: String,
        val defaultVariant: String,
        val variants: List<String>,
        val args: List<Pair<String, String>>,
    )
    private data class Violation(val scenario: String, val kind: String, val detail: String, val rendered: String)

    private val scenarios = linkedSetOf<String>()
    private val badCanaries = mutableListOf<String>()
    private val violations = mutableListOf<Violation>()
    private val zone = ZoneId.of("UTC")
    private val now = ZonedDateTime.of(2026, 12, 20, 15, 30, 0, 0, zone).toInstant().toEpochMilli()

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
        "FixtureAlpha", "FixtureBeta", "FixtureVault", "FixtureDevice", "FixtureCalendar",
        "FixtureFile", "FixtureQuery", "FixtureReason", "FixtureMaterial", "FixtureDetail",
        "FixtureError", "FixtureServerMsg", "FixtureClock", "FixtureSpan", "FixtureFolder",
        "FixtureName", "FixtureBuild", "FixtureOs", "FixtureArch", "FixtureVersion",
        "FixtureAddress", "FixtureMark", "FixtureWord", "FixtureColor", "FixtureIcon",
        "FixturePackage", "FixtureUri", "FixtureHost", "FixtureId", "FixtureArgAlpha",
        "FixtureArgBeta", "FixtureObsidian", "FixtureKind", "FixtureSource", "FixtureGapReason",
        "FixtureHandle", "FixtureClient", "FixtureTitle", "FixtureNote", "FixtureRel",
        "FixtureSent", "FixtureTotal", "FixtureDone", "FixtureSpace", "FixtureTile",
        "FixtureItem", "FixtureApp", "FixtureDate", "FixtureTime", "FixtureSummary",
        "FixtureLine", "FixtureText", "FixtureBody", "FixtureCaption", "FixtureSub",
        "FixtureLink", "FixturePath", "FixtureCode", "FixtureTag", "FixtureCheck",
        "FixtureOtherDevice", "FixtureExample", "FixtureSyncSlug", "FixtureImpSlug",
        "arm64", "x86_64",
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

    private fun checkText(scenario: String, rendered: String?, allowRawDiagnostic: Boolean = false) {
        if (rendered == null) return
        if (unbalanced(rendered)) {
            violations += Violation(scenario, "brackets", "unbalanced pseudo delimiters", rendered)
            return
        }
        if (Regex("(?<![A-Za-z⟦])null(?![A-Za-z⟧])").containsMatchIn(stripBracketed(rendered))) {
            violations += Violation(scenario, "null_leak", "literal null leaked outside brackets", rendered)
        }
        if (allowRawDiagnostic) return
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

    private fun loadMeta(tsv: File): List<MetaEntry> {
        val rows = mutableListOf<MetaEntry>()
        tsv.forEachLine(Charsets.UTF_8) { line ->
            if (line.isBlank()) return@forEachLine
            val parts = line.split('\t')
            val variants = parts[4].split(',').filter { it.isNotEmpty() }
            val args = parts[5].split(',').filter { it.isNotEmpty() }.map { spec ->
                val idx = spec.indexOf(':')
                spec.substring(0, idx) to spec.substring(idx + 1)
            }
            rows += MetaEntry(parts[0], parts[1], parts[2], parts[3], variants, args)
        }
        return rows
    }

    private fun pluralKey(n: Int): String = if (n == 1) "one" else "other"

    private fun installReader(catalog: Map<Pair<String, String>, TemplateEntry>): PhoneTextReader {
        val reader = PhoneTextReader { id, key, quantity, args ->
            val entry = if (quantity == null) {
                catalog[key to "other"]
            } else {
                catalog[key to pluralKey(quantity)] ?: catalog[key to "other"]
            } ?: error("Missing pseudo-locale template for id=$id key=$key qty=$quantity")
            String.format(Locale.US, entry.template, *args)
        }
        PhoneText.reader = reader
        PhoneText.locale = { Locale.forLanguageTag("en-XA") }
        return reader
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

    private fun writeReport(dir: File, phoneIdsChecked: Int) {
        dir.mkdirs()
        val out = buildString {
            append('{')
            append("\"module\":\"formfactor-phone\",")
            append("\"phone_ids_checked\":").append(phoneIdsChecked).append(',')
            append("\"wear_ids_checked\":0,")
            append("\"scenarios\":[").append(scenarios.joinToString(",") { jsonEscape(it) }).append("],")
            append("\"bad_canaries\":[").append(badCanaries.joinToString(",") { jsonEscape(it) }).append("],")
            append("\"violations\":[")
            append(violations.joinToString(",") { v ->
                "{\"scenario\":${jsonEscape(v.scenario)},\"kind\":${jsonEscape(v.kind)},\"detail\":${jsonEscape(v.detail)},\"rendered\":${jsonEscape(v.rendered)}}"
            })
            append("]}")
        }
        File(dir, "formfactor-phone.json").writeText(out, Charsets.UTF_8)
    }

    @Test
    fun pseudoLocaleSweep() {
        assumeTrue("SOLSTONE_PSEUDO_LOCALE disabled", System.getProperty("solstone.pseudoLocale") == "1")
        val catalogPath = File(System.getProperty("solstone.pseudoCatalog") ?: error("missing solstone.pseudoCatalog"))
        val metaPath = File(System.getProperty("solstone.pseudoMeta") ?: error("missing solstone.pseudoMeta"))
        val reportDir = File(System.getProperty("solstone.pseudoReportDir") ?: error("missing solstone.pseudoReportDir"))
        val prevReader = PhoneText.reader
        val prevLocale = PhoneText.locale
        val catalog = loadCatalog(catalogPath)
        val metaRows = loadMeta(metaPath)
        val phoneIds = catalog.values.map { it.msgId }.toSet()
        try {
            installReader(catalog)

            // 1. Pre-interpolation canary: synthetic arg MUST survive stripBracketed(), raw leak MUST fail check.
            scenarios += "canary.pre_interpolation"
            val canary = phoneText("android.about.last.seen.phrase", "relative" to "FixtureArgAlpha")
            val strippedCanary = stripBracketed(canary)
            if (!strippedCanary.contains("FixtureArgAlpha")) {
                badCanaries += "placeholder-swallowed: $canary"
            }
            if (unbalanced(canary)) {
                badCanaries += "canary-unbalanced: $canary"
            }
            val fakeLeak = phoneText("android.about.last.seen.phrase", "relative" to "execution")
            if (!stripBracketed(fakeLeak).contains("execution")) {
                badCanaries += "raw-wire-token-swallowed: $fakeLeak"
            }

            // 2. Sweep EVERY android-phone catalog key + selectors + plurals + legal verbatim
            scenarios += "catalog.phone.all"
            scenarios += "catalog.phone.selectors"
            scenarios += "catalog.phone.plurals"
            scenarios += "catalog.phone.legal"
            var checkedIds = 0
            val seenIds = mutableSetOf<String>()
            for (msg in metaRows) {
                if (msg.id !in phoneIds) continue
                seenIds += msg.id
                checkedIds++
                val isLegal = catalog.entries.firstOrNull { it.value.msgId == msg.id }?.value?.risk == "legal"
                val argPairs = msg.args.map { (name, type) ->
                    val value: Any = when (type) {
                        "cardinal", "integer" -> 2
                        else -> if (msg.id == "android.about.line.whole") {
                            when (name) {
                                "named" -> "FixtureName"
                                "built" -> " (FixtureBuild)"
                                "system" -> " · FixtureOs"
                                "architecture" -> " · arm64"
                                else -> "FixtureArgAlpha"
                            }
                        } else if (msg.selectorType == "string" && name == msg.selectorName) {
                            msg.defaultVariant
                        } else {
                            "FixtureArgAlpha"
                        }
                    }
                    name to value
                }
                val variants = if (msg.selectorType == "string") msg.variants else listOf("")
                val counts = if (msg.selectorType == "cardinal") listOf(0, 1, 2, 1000) else listOf(null)
                for (variant in variants) {
                    for (count in counts) {
                        val callArgs = argPairs.map { (k, v) ->
                            when {
                                msg.selectorType == "string" && k == msg.selectorName -> k to variant
                                msg.selectorType == "cardinal" && k == msg.selectorName && count != null -> k to count
                                else -> k to v
                            }
                        }.toTypedArray()
                        val rendered = phoneText(msg.id, *callArgs)
                        if (isLegal) {
                            if (rendered.isBlank() || rendered.contains('⟦') || rendered.contains('⟧')) {
                                violations += Violation("catalog.phone.legal", "legal_mutated", msg.id, rendered)
                            }
                        } else {
                            checkText("catalog.phone.all:${msg.id}", rendered)
                        }
                    }
                }
            }
            // Verify non-default select branches produce distinct outputs
            val routeDirect = phoneText("android.phone.source.route.fixed", "route" to "direct")
            val routeSol = phoneText("android.phone.source.route.fixed", "route" to "relay-sol")
            val routeOther = phoneText("android.phone.source.route.fixed", "route" to "relay-other")
            if (setOf(routeDirect, routeSol, routeOther).size != 3) {
                badCanaries += "route-selector-collapsed"
            }
            val jan = phoneText("android.intake.startedthismonth", "month" to "january", "day" to 5)
            val dec = phoneText("android.intake.startedthismonth", "month" to "december", "day" to 5)
            if (jan == dec) badCanaries += "month-selector-collapsed"
            val lastKnown = phoneText("android.status.reading.version.last.known", "freshness" to "last-known", "version" to "FixtureVersion")
            val current = phoneText("android.status.reading.version.last.known", "freshness" to "current", "version" to "FixtureVersion")
            if (lastKnown == current) badCanaries += "freshness-selector-collapsed"
            if (seenIds.size != phoneIds.size) {
                badCanaries += "phone-id-mismatch:${seenIds.size}!=${phoneIds.size}"
            }

            // 3. core/pl: decodeAbout & AboutLine
            scenarios += "core.pl.decode_about"
            val validAboutJson = """{"protocol_version":1,"version":"2.0.116","build":"169","os":"linux","os_version":"6.12","arch":"x86_64","about":"journal 2.0.116 (169)"}"""
            val decodedAbout = decodeAbout(validAboutJson)
            if (decodedAbout == null) {
                violations += Violation("core.pl.decode_about", "decode_null", "decodeAbout() returned null under en-XA (validates wire JSON via localized renderLine)", validAboutJson)
            }

            scenarios += "core.pl.about_line"
            val lineFull = renderLine("FixtureName", "FixtureVersion", "FixtureBuild", "FixtureOs", "FixtureOs", "FixtureArch")
            checkText("core.pl.about_line:full", lineFull)
            for (fresh in JournalVersionFreshness.entries) {
                for (delta in listOf(10_000L, 60_000L, 300_000L, 3_600_000L, 172_800_000L)) {
                    val suf = freshnessSuffix(fresh, now - delta, now)
                    checkText("core.pl.about_line:suffix:$fresh:$delta", suf)
                }
                val jdl = journalDisplayLine(JournalVersionReading("FixtureVersion", fresh, versionSeenAt = now - 120_000L), now)
                checkText("core.pl.about_line:jdl:$fresh", jdl)
            }
            checkText("core.pl.about_line:block", aboutBlock("FixtureLine", "FixtureSub"))

            // 4. core/spool: GapNotice
            scenarios += "core.spool.gap_notice"
            for (daysAgo in 0L..8L) {
                val losses = listOf(GapDayLoss(now - daysAgo * 86_400_000L, now, false))
                checkText("core.spool.gap_notice:day:$daysAgo", gapDayLine(losses, now, zone))
            }
            checkText("core.spool.gap_notice:undated", gapDayLine(listOf(GapDayLoss(null, now, false)), now, zone))
            checkText("core.spool.gap_notice:since", gapDayLine(listOf(GapDayLoss(now - 86_400_000L, now, false), GapDayLoss(now, now, false)), now, zone))
            val gapRowNullCaptured = GapNoticeRow("g1", "FixtureKind", "FixtureSource", "FixtureGapReason", "FixtureMaterial", null, now, false, 2, now, now, now)
            checkText("core.spool.gap_notice:row_null_captured", formatGapTechnicalRow(gapRowNullCaptured, zone))
            checkText("core.spool.gap_notice:details_not_run", formatGapTechnicalDetails(emptyList(), GapConversionState.NotRun, now, zone))
            checkText("core.spool.gap_notice:details_complete", formatGapTechnicalDetails(listOf(gapRowNullCaptured), GapConversionState.Complete(1), now, zone))
            checkText("core.spool.gap_notice:details_failed", formatGapTechnicalDetails(emptyList(), GapConversionState.Failed("FixtureError"), now, zone))

            // 5. core/screenshots: confirmLabel
            scenarios += "core.screenshots.plan"
            for (n in listOf(0, 1, 42)) checkText("core.screenshots.plan:$n", confirmLabel(n))
            for (ch in HistoryChoice.entries) checkText("core.screenshots.plan:$ch", confirmLabel(ch, 5))

            // 6. core/push: fallback + catalog presentation
            scenarios += "core.push.presentation"
            checkText("core.push.presentation:fallback_title", PushMessageHandler.FALLBACK_TITLE)
            checkText("core.push.presentation:fallback_body", PushMessageHandler.FALLBACK_BODY)
            val pushIr = sequenceOf(
                File("contracts/push-i18n/production/ir.json"),
                File("../contracts/push-i18n/production/ir.json"),
                File("../../contracts/push-i18n/production/ir.json"),
            ).firstOrNull { it.exists() }
            if (pushIr != null) {
                val pushCat = parsePushCatalog(pushIr.readText(Charsets.UTF_8))
                val bogus = applyPresentation(
                    "FixtureTitle",
                    "FixtureBody",
                    mapOf("code" to "push.proof.state", "args" to mapOf("state" to "bogus")),
                    pushCat,
                ) { "⟦${it.messageId}⟧" }
                checkText("core.push.presentation:bogus_enum", bogus.second)
            }

            // 7. core/watch_courier: WatchSourcePageModel
            scenarios += "core.watch_courier.model"
            val wm = WatchSourcePageModel()
            checkText("core.watch_courier.model:start", wm.startOnWatchInstruction)
            checkText("core.watch_courier.model:lastContact", wm.lastContactDisplayText)
            checkText("core.watch_courier.model:relayShort", wm.relayNoticeShort)
            checkText("core.watch_courier.model:relayFull", wm.relayNoticeFull)
            for (delta in listOf(-60_000L, 30_000L, 60_000L, 12 * 60_000L, 3 * 3_600_000L, 8 * 86_400_000L)) {
                val fmt = WatchSourcePageModel.formatLastContact(now - delta, now)
                val shortFmt = WatchSourcePageModel.formatLastContactShort(now - delta, now)
                if (delta in 0L until 60 * 60_000L) {
                    checkText("core.watch_courier.model:fmt:$delta", fmt)
                    checkText("core.watch_courier.model:short:$delta", shortFmt)
                } else {
                    // DateTimeFormatter CLDR falls back to en for synthetic en-XA (no CLDR bundle);
                    // still enforce non-blank, balanced delimiters, and no null leak.
                    if (fmt.isBlank() || unbalanced(fmt) || fmt.contains("null")) {
                        violations += Violation("core.watch_courier.model:fmt:$delta", "cldr_format", "bad date format", fmt)
                    }
                    if (shortFmt.isBlank() || unbalanced(shortFmt) || shortFmt.contains("null")) {
                        violations += Violation("core.watch_courier.model:short:$delta", "cldr_format", "bad short date format", shortFmt)
                    }
                }
            }

            // 8. harness: HarnessFacts, ReasonDiagnosis, MigrationCopy
            scenarios += "harness.facts_and_reasons"
            for (r in ReasonCode.entries) {
                checkText("harness.reason:$r", reasonDiagnosis(r))
                for (st in SourceState.entries) {
                    checkText("harness.display:$st:$r", displayFor(st, r))
                }
            }
            scenarios += "harness.migration_copy"
            for (surface in MigrationSurface.entries) {
                for (lbl in listOf(null, "", "FixtureDevice")) {
                    val mc = migrationCopy(surface, lbl)
                    checkText("harness.migration:$surface:title", mc.title)
                    checkText("harness.migration:$surface:body", mc.body)
                    checkText("harness.migration:$surface:action", mc.action)
                }
            }
            val mcClient = MigrationClient("c1", "FixtureDevice", null, "2026-12-20T15:00:00Z", "2026-12-19T12:00:00Z")
            checkText("harness.migration:activity", migrationClientActivityLine(mcClient, now))
            checkText("harness.migration:activity_bad", migrationClientActivityLine(mcClient.copy(lastSeenAt = "bad"), now))

            // 9. formfactor/shared: QrPairingRenderer
            scenarios += "shared.qr_pairing"
            checkText("shared.qr_pairing:nolink", pairLinkDispatchText(PairLinkDispatchResult.NoLink))
            checkText("shared.qr_pairing:invalid", pairLinkDispatchText(PairLinkDispatchResult.InvalidLink))
            checkText("shared.qr_pairing:busy", pairLinkDispatchText(PairLinkDispatchResult.Busy))
            for (outcome in listOf(
                PairAttemptOutcome.Linked(HarnessPairProbeResult(true, 200, 204, "{}", null, "fixture-host.example", 7657)),
                PairAttemptOutcome.Linked(HarnessPairProbeResult(true, 503, 204, "{}", null, "fixture-host.example", 7657)),
                PairAttemptOutcome.ExistingPairingActive,
                PairAttemptOutcome.ExistingPairingUnreachable,
                PairAttemptOutcome.DifferentJournalWhileUnreachable,
                PairAttemptOutcome.Retry,
                PairAttemptOutcome.NetworkUnavailable(ConnectivityFailure.DEVICE_OFFLINE, "fixture-host.example", 7657, PairRoute.DIRECT),
                PairAttemptOutcome.NetworkUnavailable(ConnectivityFailure.NAME_RESOLUTION, "fixture-host.example", 7657, PairRoute.DIRECT),
                PairAttemptOutcome.NetworkUnavailable(ConnectivityFailure.HOST_DID_NOT_ANSWER, "fixture-host.example", 443, PairRoute.RELAY),
                PairAttemptOutcome.NotVerified("fixture-host.example", 7657),
                PairAttemptOutcome.WindowClosed(401),
                PairAttemptOutcome.WindowClosed(410),
                PairAttemptOutcome.OtherFailure("FixtureError", null),
            )) {
                checkText("shared.qr_pairing:$outcome", pairStatusText(outcome))
            }

            // 10. Phone status model, snapshot, summary
            scenarios += "phone.status_model"
            scenarios += "phone.paired_summary"
            val baseModel = PhoneStatusModel(
                paired = true, online = true, pendingCount = 0, hasContentPending = false,
                awaitingMarkConfirmation = false, recoveryCompleted = true, audioAwaitingCustody = false,
                gateOpen = true,
            )
            val statusMatrix = listOf(
                "unpaired" to baseModel.copy(paired = false, online = false),
                "refused0" to baseModel.copy(refused = true),
                "refused2" to baseModel.copy(refused = true, pendingCount = 2, hasContentPending = true),
                "connecting0" to baseModel.copy(online = false, connecting = true),
                "connecting2" to baseModel.copy(online = false, connecting = true, pendingCount = 2, hasContentPending = true),
                "offline0" to baseModel.copy(online = false, networkPresent = true, journalAnswered = false),
                "offline3" to baseModel.copy(online = false, pendingCount = 3, hasContentPending = true, networkPresent = true, journalAnswered = false),
                "held0" to baseModel.copy(awaitingMarkConfirmation = true),
                "held2" to baseModel.copy(awaitingMarkConfirmation = true, pendingCount = 2, hasContentPending = true),
                "unfinished" to baseModel.copy(online = false, pairingUnfinished = true),
                "syncing2" to baseModel.copy(pendingCount = 2, hasContentPending = true, activelyTransferring = true),
                "linger" to baseModel.copy(pendingCount = 0, syncingLingers = true),
                "waiting3" to baseModel.copy(pendingCount = 3, hasContentPending = true),
                "recovery" to baseModel.copy(recoveryCompleted = false),
                "custody" to baseModel.copy(audioAwaitingCustody = true),
                "gap" to baseModel.copy(gapLosses = listOf(PhoneGapLoss("g1", now, now, false))),
                "unknown_unseen" to baseModel.copy(unknownPresent = true, unknownUnseen = true, unseenUnknownKeys = listOf("u1")),
                "unknown_seen" to baseModel.copy(unknownPresent = true, unknownUnseen = false),
                "import_attn" to baseModel.copy(importsNeedAttention = true),
                "import_review" to baseModel.copy(importReviewCount = 2),
                "cal_held" to baseModel.copy(calendarHeldForJournal = true),
                "glow_held" to baseModel.copy(glowsHeldForJournal = true),
                "imp_held" to baseModel.copy(importsHeldForJournal = true),
                "connected" to baseModel,
                "cold" to baseModel.copy(connectivityKnown = false, online = false),
                "cold_mark" to baseModel.copy(connectivityKnown = false, online = false, awaitingMarkConfirmation = true, pendingCount = 2),
                "cold_pending" to baseModel.copy(connectivityKnown = false, online = false, pendingCount = 3, hasContentPending = true),
                "unknown_pending_zero" to baseModel.copy(pendingCountKnown = false, pendingCount = 0, hasContentPending = false),
                "unknown_pending_some" to baseModel.copy(pendingCountKnown = false, pendingCount = 2, hasContentPending = true),
                "offline_unknown_pending" to baseModel.copy(online = false, pendingCountKnown = false, pendingCount = 0),
            )
            for ((name, m) in statusMatrix) {
                checkText("phone.status_model:pill:$name", statusPillText(m, now, zone))
                checkText("phone.status_model:linkFree:$name", linkFreeStatusLine(m, now, zone))
                checkText("phone.status_model:gapDay:$name", gapDaySentence(m, now, zone))
                audioCustodyLines(m, now, zone).forEach { checkText("phone.status_model:custody:$name", it) }
                val pane = statusPaneCopy(m, now, zone)
                if (pane != null) {
                    checkText("phone.status_model:pane_lead:$name", pane.lead)
                    pane.lines.forEach { checkText("phone.status_model:pane_line:$name", it) }
                }
                val summary = pairedStatusSummary(m, now, zone)
                if (m.paired && summary == null) {
                    badCanaries += "paired-summary-null:$name"
                }
                if (!m.connectivityKnown && summary?.lead == PairedStatusLead.COUNT) {
                    badCanaries += "cold-summary-leaked-count:$name"
                }
            }
            for (fresh in listOf(null) + JournalVersionFreshness.entries) {
                checkText("phone.status_model:ver:$fresh", journalVersionDisplayText(fresh?.let { JournalVersionReading("FixtureVersion", it, versionSeenAt = now) }))
            }

            scenarios += "phone.status_snapshot"
            val snap = phoneStatusSnapshotOf(
                backlog = HarnessBacklogStatus(HarnessPlStatus.Reachable(200), 0, emptyList()),
                registered = listOf(SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE)),
                awaitingMarkConfirmation = false,
                recoveryCompleted = true,
                audioAwaitingCustody = false,
            )
            checkText("phone.status_snapshot:audio", sourceLabel(snap.waiting.firstOrNull()?.sourceId ?: "audio"))

            // 11. Sources, labels, glyph, detail, intake format, notification, widget
            scenarios += "phone.source_detail"
            for (r in ReasonCode.entries) {
                val rule = sourceDetailRule(r)
                checkText("phone.source_detail:reason:$r", rule.diagnosis)
                checkText("phone.source_detail:action:$r", rule.action?.label)
                for (st in SourceState.entries) {
                    val sr = sourceDetailRule(st, r)
                    checkText("phone.source_detail:$st:$r", sr.diagnosis)
                    checkText("phone.source_detail:act:$st:$r", sr.action?.label)
                }
            }
            checkText("phone.source_detail:watch_sub", watchTileSubLine(wm))

            scenarios += "phone.source_glyph"
            val allSourceIds = listOf("audio", "screen", "location", "camera", "calendar", "obsidian", "screenshots", "folders", "watch")
            for (sid in allSourceIds) {
                checkText("phone.source_glyph:off:$sid", sourceOffSubLine(sid))
                checkText("phone.source_glyph:active:$sid", sourceActiveLine(sid))
                for (st in SourceState.entries) {
                    val ss = SourceStatus(sid, SourceWish.On, st, if (st == SourceState.PAUSED) ReasonCode.MICROPHONE_SILENCED else ReasonCode.NONE)
                    checkText("phone.source_glyph:sub:$sid:$st", sourceSubLine(ss, true))
                    checkText("phone.source_glyph:desc:$sid:$st", sourceStateDescription(ss, true))
                }
            }

            scenarios += "phone.source_labels"
            val labelSourceIds = (allSourceIds + orderedIntakeStatusIds(emptyList()) + "glow").distinct()
            for (sid in labelSourceIds) checkText("phone.source_labels:id:$sid", sourceLabel(sid))
            for (st in SourceState.entries) checkText("phone.source_labels:state:$st", sourceStateCopy(st))
            for (w in SourceWish.entries) checkText("phone.source_labels:wish:$w", sourceWishCopy(w))
            for (sf in phoneSurfaces()) checkText("phone.source_labels:heading:${sf.paneTitle}", headingText(sf))
            checkText("phone.source_labels:spoken_deck", spokenPaneTitle(PhonePane.STATUS))

            scenarios += "phone.intake_format"
            for (n in listOf(0L, 1L, 2L, 1000L)) {
                for (kind in IntakeKind.entries) {
                    for (sys in DistanceSystem.entries) {
                        checkText("phone.intake_format:$kind:$n:$sys", formatTotal(n, kind, sys, Locale.US))
                    }
                }
                checkText("phone.intake_format:dur:$n", formatDuration(n, Locale.US))
                checkText("phone.intake_format:dist_mi:$n", formatDistance(n * 1000L, DistanceSystem.MILES, Locale.US))
                checkText("phone.intake_format:dist_km:$n", formatDistance(n * 1000L, DistanceSystem.KILOMETERS, Locale.US))
            }
            for (month in 1..12) {
                val ep = ZonedDateTime.of(2026, month, 10, 12, 0, 0, 0, zone).toInstant().toEpochMilli()
                checkText("phone.intake_format:month:$month", formatStarted(ep, now, zone))
            }
            checkText("phone.intake_format:prev_year", formatStarted(ZonedDateTime.of(2025, 3, 10, 12, 0, 0, 0, zone).toInstant().toEpochMilli(), now, zone))
            for (delta in listOf(10_000L, 60_000L, 300_000L, 7_200_000L, 86_400_000L, 5 * 86_400_000L)) {
                checkText("phone.intake_format:rel:$delta", formatRelative(now - delta, now, zone))
            }

            scenarios += "phone.intake_notification"
            scenarios += "platform.fgs.notification"
            val notifNull = derivePhoneIntakeNotification(null, fgsLive = false, desiredOn = false)
            checkText("phone.intake_notification:null", notifNull.stateWord)
            checkText("phone.intake_notification:err", derivePhoneIntakeNotificationCatching({ error("boom") }, false, false).stateWord)
            for (st in SourceState.entries) {
                val model = SourcesReadModel(
                    observer = ObserverStatus(st, ReasonCode.NONE, paired = true),
                    sources = listOf(SourceStatus("audio", SourceWish.On, st, ReasonCode.NONE)),
                )
                val m = derivePhoneIntakeNotification(model, fgsLive = (st == SourceState.ON), desiredOn = true)
                checkText("phone.intake_notification:$st", m.stateWord)
            }
            checkText("platform.fgs.notification:title", app.solstone.platform.fgs.ObserverNotification.CHANNEL_NAME)

            scenarios += "phone.widget_model"
            scenarios += "phone.widget_layout"
            val widgetNull = renderPhoneObserverWidget(null, baseModel, PhoneWidgetStartOutcome.None, ReasonCode.NONE, keptCurrent = true)
            checkText("phone.widget_model:null", widgetNull.stateWord)
            checkText("phone.widget_model:hdr", phoneWidgetHeaderText(widgetNull, "FixtureSource"))
            val widgetLines = phoneWidgetCandidateLines(widgetNull, "FixtureSource")
            widgetLines.forEach {
                checkText("phone.widget_layout:line:${it.kind}", it.text)
            }
            val fitted = fitPhoneWidgetLines(widgetNull, "FixtureSource", maxLines = 3) { _, _ -> 1 }
            if (fitted.isEmpty()) badCanaries += "widget-fit-empty"
            fitted.forEach { checkText("phone.widget_layout:fit:${it.kind}", it.text) }
            val offReadModel = SourcesReadModel(
                observer = ObserverStatus(SourceState.OFF, ReasonCode.NONE, paired = true),
                sources = listOf(SourceStatus("audio", SourceWish.Off, SourceState.OFF, ReasonCode.NONE)),
            )
            val offNotice = presentAudioOffNotice(offReadModel, ReasonCode.AUDIO_CHOICE_NOT_SAVED)
            checkText("phone.widget_model:off_notice", offNotice?.let { renderPhoneObserverWidget(it, baseModel, PhoneWidgetStartOutcome.None, ReasonCode.AUDIO_CHOICE_NOT_SAVED, true).diagnosis })

            // 12. Deck, greeting, unknown journal, web tile, local start, shared source, support report
            scenarios += "phone.deck"
            scenarios += "phone.deck_partition"
            val idleImp = importTileActiveSummary(PhoneImportPaneState())
            checkText("phone.deck:idle_imp", idleImp?.subLine)
            val reviewImp = importTileActiveSummary(PhoneImportPaneState(rows = listOf(PhoneImportRow("r1", "FixtureFile", ImportRowKind.READY_TO_REVIEW, importId = "20261220_120000"))))
            checkText("phone.deck:review_imp", reviewImp?.subLine)
            val attnImp = importTileActiveSummary(PhoneImportPaneState(rows = listOf(PhoneImportRow("r2", "FixtureFile", ImportRowKind.REFUSED, error = "FixtureServerMsg"))))
            checkText("phone.deck:attn_imp", attnImp?.subLine)
            val sendImp = importTileActiveSummary(PhoneImportPaneState(rows = listOf(PhoneImportRow("r3", "FixtureFile", ImportRowKind.SENDING, resumable = true, uploadPhase = "sending"))))
            checkText("phone.deck:send_imp", sendImp?.subLine)
            val partitioned = partitionDeckSources(listOf(SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE)))
            if (partitioned.gridSources.isEmpty()) badCanaries += "deck-partition-empty"
            partitioned.gridSources.forEach { checkText("phone.deck_partition:label:${it.sourceId}", sourceLabel(it.sourceId)) }

            scenarios += "phone.greeting"
            for (h in listOf(0, 4, 5, 11, 12, 16, 17, 23)) checkText("phone.greeting:$h", greetingFor(h))

            scenarios += "phone.unknown_journal"
            checkText("phone.unknown_journal:row_addr", unknownJournalRowText("fixture-host.example"))
            checkText("phone.unknown_journal:row_null", unknownJournalRowText(null))
            checkText("phone.unknown_journal:body", unknownJournalBody("fixture-host.example", phoneText("android.unknownjournal.whatanswered")))
            checkText("phone.unknown_journal:caption_none", unknownJournalCaption(ClaimedJournalMark.NotPresented))
            checkText("phone.unknown_journal:caption_unavail", unknownJournalCaption(ClaimedJournalMark.Unavailable))

            scenarios += "phone.web_tile"
            for (orig in listOf(TilePinOrigin.Agent("FixtureName"), TilePinOrigin.OwnerFile, TilePinOrigin.Record("FixtureUri", "FixtureHandle"), TilePinOrigin.Other)) {
                checkText("phone.web_tile:origin:$orig", tileOriginLine(orig))
            }

            scenarios += "phone.local_start"
            for (n in listOf(1, 2, 1000)) checkText("phone.local_start:$n", waitingLabel(n))

            scenarios += "phone.shared_source"
            checkText("phone.shared_source:heading", sharedHeading(1))
            checkText("phone.shared_source:heading2", sharedHeading(2))
            val sr = PlSharedSourceRow("FixtureDetail", "paused", Instant.ofEpochMilli(now - 60_000L))
            checkText("phone.shared_source:line", sr.line("FixtureOtherDevice", now, spoken = false))
            checkText("phone.shared_source:spoken", sr.line("FixtureOtherDevice", now, spoken = true))

            scenarios += "phone.support_report"
            // Fixed English wire values for support.solstone.app/#report=v1 (never allowlisted globally).
            if (supportState(PhoneDefaultDetailStatus.Loading) != "loading") {
                violations += Violation("phone.support_report:loading", "wire_drift", "unexpected support wire state", supportState(PhoneDefaultDetailStatus.Loading))
            }
            if (supportState(PhoneDefaultDetailStatus.Failed) != "status unavailable") {
                violations += Violation("phone.support_report:failed", "wire_drift", "unexpected support wire state", supportState(PhoneDefaultDetailStatus.Failed))
            }
            if (supportState(PhoneDefaultDetailStatus.Unpaired(null)) != "not paired") {
                violations += Violation("phone.support_report:unpaired", "wire_drift", "unexpected support wire state", supportState(PhoneDefaultDetailStatus.Unpaired(null)))
            }
            checkText("phone.support_report:paired", supportState(PhoneDefaultDetailStatus.Paired(snap)))

            scenarios += "phone.about_facts"
            val abt = phoneAboutBlock(AndroidAboutFacts("2.1.77", "122", "16", "arm64"), null, now)
            checkText("phone.about_facts:block", abt)

            scenarios += "phone.shelf_check"
            checkText("phone.shelf_check:unreached_null", checkConnectionUnreached(null))
            checkText("phone.shelf_check:unreached_addr", checkConnectionUnreached("fixture-host.example"))
            checkText("phone.shelf_check:null", checkConnectionResult(null))
            checkText("phone.shelf_check:200", checkConnectionResult(HarnessPlStatus.Reachable(200)))
            checkText("phone.shelf_check:401", checkConnectionResult(HarnessPlStatus.Reachable(401)))
            checkText("phone.shelf_check:stopped", checkConnectionResult(HarnessPlStatus.PairedButUnreachable(null, stopped = true)))
            checkText("phone.shelf_check:unknown_journal", checkConnectionResult(HarnessPlStatus.PairedButUnreachable(null, unknownJournal = UnknownJournalAnswer("fixture-host.example"))))

            scenarios += "phone.sources_catalog"
            val cat = SourcesCatalog(
                version = 1,
                syncs = listOf(CatalogSync("FixtureSyncSlug", "FixtureName", "FixtureDetail", "sync", "active", "FixtureStatus", "/sync")),
                importers = listOf(CatalogImporter("FixtureImpSlug", "FixtureName", "FixtureDetail", "imp", "FixtureLabel", href = "/imp")),
                deviceSources = listOf(
                    CatalogDeviceSource(
                        slug = "audio",
                        name = "FixtureName",
                        description = "FixtureDetail",
                        icon = "mic",
                        platforms = listOf("linux"),
                        scopeLabel = "FixtureLabel",
                        activeOn = listOf("c-other"),
                    ),
                ),
                devices = listOf(CatalogDevice("c-other", "FixtureOtherDevice", "linux", "desktop", activeSources = listOf("audio"))),
            )
            val otherSources = otherDeviceSourcesForCatalog(cat, setOf("c-self"))
            if (otherSources.isEmpty()) badCanaries += "catalog-other-sources-empty"
            otherSources.forEach { row ->
                checkText("phone.sources_catalog:source:${row.slug}", sourceLabel(row.slug))
                row.activeDevices.forEach { dev -> checkText("phone.sources_catalog:device:${row.slug}", dev.label) }
            }

            scenarios += "phone.folders"
            val fState = PhoneFoldersState(
                folders = listOf(
                    FolderSummary(
                        id = "f1", treeUri = "content://fixture", name = "FixtureFolder", label = "FixtureFolder",
                        mode = FolderMode.ON, returning = false, kinds = FolderKinds(), facet = null, overlap = null,
                        attention = null, selectedSpan = FolderSpan.LAST_30_DAYS, preview = null,
                        backfillDone = 1L, backfillTotal = 2L, waiting = 0, itemsTakenIn = 0L,
                        lastTakenInMs = null, lastCheckedMs = null, cantRead = 0L, fallbackToDetails = 0L, pausedByApp = false,
                    ),
                ),
                paired = true, capability = true, folderPhotosCapability = true,
            )
            checkText("phone.folders:sub", foldersSourceSubLine(fState, paired = true))
            checkText("phone.folders:sub_unpaired", foldersSourceSubLine(fState.copy(paired = false), paired = false))
            for (tier in PhotoLocationCopyTier.entries) {
                checkText("phone.folders:tier_prompt:$tier", phoneText(photoLocationPromptBodyKey(tier)))
                checkText("phone.folders:tier_req:$tier", phoneText(photoLocationCanRequestDescKey(tier)))
                checkText("phone.folders:tier_set:$tier", phoneText(photoLocationSettingsDescKey(tier)))
            }
            for (rangeKey in listOf("30d", "6m", "1y", "all", "raw_range_key")) {
                checkText("phone.folders:range:$rangeKey", photoRangeLabel(rangeKey))
            }

            scenarios += "phone.calendar"
            checkText("phone.calendar:err", calendarSourceSubLine(PhoneCalendarPaneState(enabled = true, readFailed = true)))

            scenarios += "phone.obsidian"
            for (fault in listOf("device_storage", "not_vault", "invalid_name", "access_lost", "turn_off_first", "wish_not_saved", "read_failed", "FixtureUnknown")) {
                checkText("phone.obsidian:fault:$fault", obsidianFaultCopy(fault))
            }
            checkText("phone.obsidian:sub_fail", obsidianSourceSubLine(PhoneObsidianState(enabled = true, persistedReadFailure = true)))
            checkText("phone.obsidian:sub_paused", obsidianSourceSubLine(PhoneObsidianState(enabled = true, paused = true)))
            checkText("phone.obsidian:sub_warn", obsidianSourceSubLine(PhoneObsidianState(enabled = true, warningVault = "FixtureVault")))

            scenarios += "phone.screenshots"
            for (st in listOf(
                PhoneScreenshotsState(accessGranted = false),
                PhoneScreenshotsState(accessGranted = true, accessLost = true),
                PhoneScreenshotsState(accessGranted = true, enabled = true, confirmed = true),
                PhoneScreenshotsState(accessGranted = true, enabled = true, paused = true, confirmed = true),
                PhoneScreenshotsState(accessGranted = true, enabled = true, confirmed = true, capability = false),
            )) {
                checkText("phone.screenshots:sub", screenshotsSourceSubLine(st, paired = true))
                checkText("phone.screenshots:sub_unpaired", screenshotsSourceSubLine(st, paired = false))
            }
            checkText("phone.screenshots:count_fail_t", phoneText(screenshotsCountFailedKey(true)))
            checkText("phone.screenshots:count_fail_f", phoneText(screenshotsCountFailedKey(false)))

            scenarios += "phone.import"
            for (reason in IntakeRefusalReason.entries) {
                checkText("phone.import:refusal:$reason", refusalText(reason))
            }
            for (kind in ImportRowKind.entries) {
                val row = PhoneImportRow("id1", "FixtureFile", kind, error = "FixtureServerMsg", reasonCode = if (kind == ImportRowKind.REFUSED) "attached_note_update" else null)
                checkText("phone.import:detail:$kind", importRowDetailText(row))
            }
            val unmappedRefusal = PhoneImportRow("id2", "FixtureFile", ImportRowKind.REFUSED, error = "raw_server_error_leak", reasonCode = "unmapped_code")
            checkText("phone.import:unmapped_refusal", importRowDetailText(unmappedRefusal))
            val zeroByteFull = PhoneImportRow("id3", "FixtureFile", ImportRowKind.REFUSED, error = "raw_server_error_leak", reasonCode = "insufficient_journal_space", bytesTotal = 0L)
            checkText("phone.import:zero_byte_space_refusal", importRowDetailText(zeroByteFull))
            // JVM fallback when Android Context is null uses SI unit suffix (runtime uses Formatter.formatShortFileSize).
            val fallbackBytes = formatPhoneByteSize(5_242_880L, null)
            if (fallbackBytes != "5.2 MB") {
                violations += Violation("phone.import:bytes_fallback", "format_drift", "unexpected JVM byte fallback", fallbackBytes)
            }

            scenarios += "phone.journal_mark"
            val sampleMark = JournalMark(
                icon1 = JournalMarkIcon("FixtureIcon", "<svg/>", "FixtureColor", "#E8913A", 0),
                icon2 = JournalMarkIcon("FixtureIcon", "<svg/>", "FixtureColor", "#E8913A", 45),
                words = listOf("FixtureWord", "FixtureWord"),
            )
            checkText("phone.journal_mark:spoken", journalMarkSpokenForm(JournalMarkPresentation.Identified(sampleMark)))
            checkText("phone.journal_mark:unavail", journalMarkSpokenForm(JournalMarkPresentation.Unavailable))

            writeReport(reportDir, checkedIds)
        } finally {
            PhoneText.reader = prevReader
            PhoneText.locale = prevLocale
        }
    }
}
