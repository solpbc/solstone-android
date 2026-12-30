import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.testing.Test
import java.io.File

buildscript {
    repositories {
        google()
    }
    dependencies {
        // The R8 that AGP 8.9 bundles predates Kotlin 2.2 metadata and cannot read it; 8.10.21
        // is the first release that can. Drop this once AGP itself bundles 8.10 or later.
        classpath("com.android.tools:r8:8.10.24")
    }
}

plugins {
    base
    id("com.android.application") version "8.9.1" apply false
    id("com.android.library") version "8.9.1" apply false
    id("com.google.devtools.ksp") version "2.2.21-2.0.5" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
}

subprojects {
    if (path in setOf(
            ":core:folders",
            ":core:import-client",
            ":core:pl",
            ":core:push",
            ":formfactor:phone",
            ":harness",
            ":platform:work",
            ":platform:folders",
            ":platform:identity-file",
            ":platform:pl-transport-conscrypt",
            ":apps:observer-scaffold",
            ":apps:phone",
            ":apps:glasses",
            ":apps:watch",
            ":core:observer",
            ":core:phone-rust",
        )
    ) {
        val hostLibraries = rootProject.layout.projectDirectory.dir("core/phone-rust/build/rust/host")
        tasks.withType<Test>().configureEach {
            dependsOn(":core:phone-rust:hostRust")
            inputs.dir(hostLibraries)
            systemProperty("java.library.path", hostLibraries.asFile)
        }
    }
    tasks.withType<Test>().all {
        val fixtureDirectory = temporaryDir.resolve("fixtures")
        val cleanup = tasks.register<Delete>("${name}CleanupTemp") {
            delete(fixtureDirectory)
        }
        systemProperty("java.io.tmpdir", fixtureDirectory.absolutePath)
        listOf("solstone.pseudoLocale", "solstone.pseudoCatalog", "solstone.pseudoMeta", "solstone.pseudoReportDir").forEach { prop ->
            System.getProperty(prop)?.let { systemProperty(prop, it) }
        }
        doFirst {
            check(fixtureDirectory.mkdirs() || fixtureDirectory.isDirectory) {
                "Cannot create test temporary directory: $fixtureDirectory"
            }
        }
        finalizedBy(cleanup)
    }
}

fun deniedPrivacyCoordinate(group: String, name: String): String? {
    val deniedGroupPrefixes = listOf("com.segment", "io.sentry", "com.google.firebase")
    val deniedArtifacts = setOf(
        "firebase-analytics",
        "firebase-crashlytics",
        "crashlytics",
        "play-services-analytics",
        "google-analytics",
        "appcenter",
        "mixpanel",
        "bugsnag",
        "amplitude",
        "flurry",
    )
    val exactCoordinates = setOf("com.google.android.gms:play-services-analytics")

    val coordinate = "$group:$name"
    if (coordinate in exactCoordinates) return coordinate
    if (group == "com.garmin" || group.startsWith("com.garmin.")) {
        if (coordinate != "com.garmin.connectiq:ciq-companion-app-sdk") return coordinate
    }
    if (deniedGroupPrefixes.any { group == it || group.startsWith("$it.") }) return coordinate
    if (name in deniedArtifacts || name.startsWith("firebase-")) return coordinate
    return null
}

fun deniedNavigationCoordinate(group: String, name: String): String? {
    if (group == "androidx.compose.material3.adaptive" && name == "adaptive-navigation") {
        return null
    }
    if (group == "androidx.navigation" || group.startsWith("androidx.navigation.")) {
        return "$group:$name"
    }
    if (group == "androidx.navigation3" || group.startsWith("androidx.navigation3.")) {
        return "$group:$name"
    }
    return null
}

fun isImpureImportLine(line: String): Boolean {
    val trimmed = line.trim()
    return trimmed.startsWith("import android.") || trimmed.startsWith("import androidx.")
}

fun isImpureBuildLine(line: String): Boolean {
    val trimmed = line.trim()
    return Regex("""id\(["']com\.android\.""").containsMatchIn(trimmed) ||
        Regex("""["']androidx\.[^:"']*:[^"']+["']""").containsMatchIn(trimmed) ||
        Regex("""["']com\.android\.[^:"']*:[^"']+["']""").containsMatchIn(trimmed)
}

fun scanCorePurity(rootDir: File): List<String> {
    val roots = listOf(rootDir.resolve("core"), rootDir.resolve("testing"))
    val violations = mutableListOf<String>()
    roots.filter { it.exists() }.forEach { root ->
        root.walkTopDown()
            .filter { it.isFile }
            .filterNot { file ->
                file.toPath().any { part -> part.toString() == "build" }
            }
            .filter { file ->
                file.extension in setOf("kt", "java") ||
                    file.name == "build.gradle" ||
                    file.name == "build.gradle.kts"
            }
            .forEach { file ->
                file.useLines { lines ->
                    lines.forEachIndexed { index, line ->
                        val reason = when {
                            file.extension in setOf("kt", "java") && isImpureImportLine(line) ->
                                "Android import at line ${index + 1}"
                            (file.name == "build.gradle" || file.name == "build.gradle.kts") && isImpureBuildLine(line) ->
                                "Android plugin/dependency at line ${index + 1}"
                            else -> null
                        }
                        if (reason != null) {
                            violations += "${file.relativeTo(rootDir)}: $reason"
                        }
                    }
                }
            }
    }
    return violations
}

private val splGateRequiredMarkers = listOf(
    "GateInvocation.decide",
    "GateInvocationDecision.Skip",
    "syncStores",
    "RealPlStatusProbe",
    "SegmentReconciler",
    "ObserverActivity",
    "onScannedPairLink",
    "syncNow()",
    "listEvidence()",
    "audio.m4a",
    "QueueState.UPLOADED",
    "SplIntegrationGateDriverTest",
    "pair-authority.json",
    "action-result.json",
    "action-progress.json",
)

private val splGateBannedMarkers = listOf(
    Regex("""\b(Mock|Fake|Loopback|Stub)[A-Za-z0-9_]*\b""") to "test-double type",
    Regex("""RelayPairLink\s*\.\s*toString|\.toString\(\).*RelayPairLink""") to "RelayPairLink.toString",
    Regex("""\bLog\s*\.""") to "driver logging",
    Regex("""printStackTrace|getStackTrace|stackTraceToString""") to "stack trace rendering",
    Regex("""["'][^"']*\${'$'}\{?\s*pairLink|pairLink\s*\+|\+\s*pairLink""", RegexOption.IGNORE_CASE) to "pair-link interpolation",
    Regex("""RealSplGateDriverTest|g1-pair-status-register|g2-large-response-facts|g3-interrupted-stream-recovery|g4-g5-degraded-restored-status""") to "obsolete gate contract",
    Regex("""files/spl-gate|pair-link\.txt|spl-gate/result\.json""") to "obsolete gate path",
    Regex("""NetworkDenialController|svc\s+(wifi|data)""") to "driver-owned network mutation",
    Regex("""GateConnectivity""") to "device-wide gate connectivity",
)

private val splGateSideEffectMarkers = listOf(
    "syncStores(",
    "RealRelayPairProbe(",
    "RealPlStatusProbe(",
    "openRelaySyncClient(",
    "openRelayClient(",
    "executeShellCommand(",
    "GateResultWriter(",
    "pair-authority.json",
)

fun splGateBannedSinkViolations(source: String): List<String> {
    val violations = mutableListOf<String>()
    splGateBannedMarkers.forEach { (pattern, description) ->
        if (pattern.containsMatchIn(source)) violations += "banned $description"
    }
    return violations.distinct()
}

fun splGateDriverViolations(source: String): List<String> {
    if (source.isBlank()) return emptyList()
    val violations = splGateBannedSinkViolations(source).toMutableList()
    splGateRequiredMarkers.forEach { marker ->
        if (!source.contains(marker)) violations += "missing production marker $marker"
    }
    if (!source.contains("openRelaySyncClient") && !source.contains("openRelayClient")) {
        violations += "missing production relay-client opener"
    }
    val decision = source.indexOf("GateInvocation.decide")
    val skip = source.indexOf("GateInvocationDecision.Skip")
    val firstSideEffect = splGateSideEffectMarkers
        .map(source::indexOf)
        .filter { it >= 0 }
        .minOrNull()
    if (decision < 0 || skip < decision || (firstSideEffect != null && skip > firstSideEffect)) {
        violations += "inert action guard does not dominate side effects"
    }
    val authorityDelete = source.indexOf("file.delete()")
    val authorityParse = source.indexOf("parseJson(bytes.toString")
    if (authorityDelete < 0 || authorityParse < authorityDelete) {
        violations += "pair authority is not deleted before parsing"
    }
    return violations.distinct()
}

fun foregroundServiceTypeTokens(manifestText: String): Set<String> =
    Regex("""foregroundServiceType\s*=\s*["']([^"']+)["']""")
        .findAll(manifestText)
        .flatMap { match -> match.groupValues[1].split('|').asSequence() }
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()

fun parseDeclaredCaptureForegroundTypes(sourceText: String, tokenName: String): Set<String> {
    val regex = Regex("""val\s+$tokenName\s*=\s*setOf\(([^)]*)\)""")
    val match = regex.find(sourceText)
        ?: error("could not parse declared capture foreground types for $tokenName")
    return match.groupValues[1]
        .split(",")
        .map { it.trim().removeSurrounding("\"") }
        .filter { it.isNotEmpty() }
        .toSet()
}

fun intentFilterTokenGroups(manifestText: String): List<Set<String>> =
    Regex("""<intent-filter[^>]*>(.*?)</intent-filter>""", RegexOption.DOT_MATCHES_ALL)
        .findAll(manifestText)
        .map { match ->
            Regex("""android:name\s*=\s*["']([^"']+)["']""")
                .findAll(match.groupValues[1])
                .map { it.groupValues[1] }
                .toSet()
        }
        .toList()

data class IntentDataTokens(
    val scheme: String?,
    val host: String?,
    val path: String?,
)

data class IntentFilterTokens(
    val autoVerify: Boolean,
    val names: Set<String>,
    val data: List<IntentDataTokens>,
)

fun intentFilterTokens(manifestText: String): List<IntentFilterTokens> =
    Regex("""<intent-filter([^>]*)>(.*?)</intent-filter>""", RegexOption.DOT_MATCHES_ALL)
        .findAll(manifestText)
        .map { filter ->
            val body = filter.groupValues[2]
            fun attribute(text: String, name: String): String? =
                Regex("""android:$name\s*=\s*["']([^"']+)["']""")
                    .find(text)
                    ?.groupValues
                    ?.get(1)
            IntentFilterTokens(
                autoVerify = attribute(filter.groupValues[1], "autoVerify") == "true",
                names = Regex("""android:name\s*=\s*["']([^"']+)["']""")
                    .findAll(body)
                    .map { it.groupValues[1] }
                    .toSet(),
                data = Regex("""<data\b[^>]*>""")
                    .findAll(body)
                    .map { data ->
                        IntentDataTokens(
                            scheme = attribute(data.value, "scheme"),
                            host = attribute(data.value, "host"),
                            path = attribute(data.value, "path"),
                        )
                    }
                    .toList(),
            )
        }
        .toList()

fun List<IntentFilterTokens>.hasVerifiedPairLink(): Boolean {
    val view = "android.intent.action.VIEW"
    val default = "android.intent.category.DEFAULT"
    val browsable = "android.intent.category.BROWSABLE"
    return any { filter ->
        filter.autoVerify &&
            setOf(view, default, browsable).all { it in filter.names } &&
            filter.data.any { it == IntentDataTokens("https", "go.solstone.app", "/p") }
    }
}

data class ActivityIntentFilterGroup(
    val activityName: String,
    val tokenGroups: List<Set<String>>,
    val exported: Boolean? = null,
    val intentFilters: List<IntentFilterTokens> = emptyList(),
)

fun resolveManifestActivityName(raw: String, packageName: String?): String =
    when {
        raw.startsWith(".") -> (packageName ?: "") + raw
        raw.contains('.') -> raw
        else -> if (packageName.isNullOrEmpty()) raw else "$packageName.$raw"
    }

fun activityIntentFilterGroups(manifestText: String): List<ActivityIntentFilterGroup> {
    val packageName = Regex("""<manifest\b[^>]*\bpackage\s*=\s*["']([^"']+)["']""")
        .find(manifestText)
        ?.groupValues
        ?.get(1)
    val results = mutableListOf<ActivityIntentFilterGroup>()
    // activity-alias is listed first so `<activity\b` cannot swallow it. An alias
    // that carries MAIN+LAUNCHER is a launcher owner: it places an icon.
    val startPattern = Regex("""<(activity-alias|activity)\b""")
    var searchFrom = 0
    while (true) {
        val start = startPattern.find(manifestText, searchFrom) ?: break
        val tagName = start.groupValues[1]
        val gt = manifestText.indexOf('>', start.range.last + 1)
        if (gt < 0) break
        val openTag = manifestText.substring(start.range.first, gt + 1)
        val rawName = Regex("""android:name\s*=\s*["']([^"']+)["']""")
            .find(openTag)
            ?.groupValues
            ?.get(1)
        if (rawName == null) {
            searchFrom = gt + 1
            continue
        }
        val resolved = resolveManifestActivityName(rawName, packageName)
        val exported = Regex("""android:exported\s*=\s*["'](true|false)["']""")
            .find(openTag)
            ?.groupValues
            ?.get(1)
            ?.toBoolean()
        val selfClosing = openTag.trimEnd().endsWith("/>")
        if (selfClosing) {
            results += ActivityIntentFilterGroup(resolved, emptyList(), exported, emptyList())
            searchFrom = gt + 1
            continue
        }
        val closeTag = "</$tagName>"
        val close = manifestText.indexOf(closeTag, gt + 1)
        if (close < 0) {
            results += ActivityIntentFilterGroup(resolved, emptyList(), exported, emptyList())
            searchFrom = gt + 1
            continue
        }
        val body = manifestText.substring(gt + 1, close)
        val filters = intentFilterTokens(body)
        results += ActivityIntentFilterGroup(resolved, filters.map { it.names }, exported, filters)
        searchFrom = close + closeTag.length
    }
    return results
}

fun mainLauncherOwners(manifestText: String): List<String> {
    val main = "android.intent.action.MAIN"
    val launcher = "android.intent.category.LAUNCHER"
    return activityIntentFilterGroups(manifestText)
        .filter { activity -> activity.tokenGroups.any { main in it && launcher in it } }
        .map { it.activityName }
}

fun stripKotlinComments(source: String): String {
    val noBlock = Regex("""/\*.*?\*/""", setOf(RegexOption.DOT_MATCHES_ALL)).replace(source, " ")
    return noBlock.lineSequence().joinToString("\n") { line ->
        val idx = line.indexOf("//")
        if (idx >= 0) line.take(idx) else line
    }
}

fun forbiddenThemeApiViolations(source: String): List<String> {
    val stripped = stripKotlinComments(source)
    val violations = mutableListOf<String>()
    if (stripped.contains("androidx.compose.material.")) {
        violations += "material2 import"
    }
    listOf(
        "dynamicLightColorScheme",
        "dynamicDarkColorScheme",
        "dynamicTonalPalette",
        "MaterialExpressiveTheme",
        "MotionScheme",
    ).forEach { marker ->
        if (stripped.contains(marker)) violations += marker
    }
    if (Regex("""(?m)^\s*(?:import|package)\s+[\w.]*\.state\.""").containsMatchIn(stripped)) {
        violations += "state package"
    }
    if (stripped.contains(".nav.")) violations += "nav package"
    return violations.distinct()
}

fun colorLiteralViolations(source: String, fileName: String): List<String> {
    if (fileName.endsWith("SolstoneColors.kt")) return emptyList()
    val stripped = stripKotlinComments(source)
    val violations = mutableListOf<String>()
    if (Regex("""Color\s*\(\s*0x""").containsMatchIn(stripped)) {
        violations += "packed Color(0x"
    }
    listOf("Color.White", "Color.Black", "Color.Transparent").forEach { named ->
        if (stripped.contains(named)) violations += named
    }
    if (Regex("""Color\s*\(\s*(?!0x)[\d.]""").containsMatchIn(stripped)) {
        violations += "component Color ctor"
    }
    return violations
}

fun phoneShellInsetDoctrineViolations(source: String): List<String> {
    val stripped = stripKotlinComments(source)
    val violations = mutableListOf<String>()
    fun count(token: String) = Regex.fromLiteral(token).findAll(stripped).count()
    if (count("Modifier.windowInsetsPadding(WindowInsets.safeDrawing)") != 0) {
        violations += "pre-1D host safeDrawing pad"
    }
    if (count("contentWindowInsets = WindowInsets(0, 0, 0, 0)") != 0) {
        violations += "zero contentWindowInsets"
    }
    if (count("Modifier.padding(paddingValues)") != 0) {
        violations += "host paddingValues"
    }
    if (stripped.contains("statusBarsPadding()")) {
        violations += "statusBarsPadding()"
    }
    // The content slot is fed exactly once, from a value derived from the Scaffold's own
    // `paddingValues`. ⚠ It stopped being `paddingValues` itself when the shell started reserving
    // the floating journal pill's band: the pill is drawn OVER the content slot, so the Scaffold
    // knows nothing about it, and every surface ended either behind it or flush against it.
    if (count("content(contentPadding)") != 1) {
        violations += "content(contentPadding) count=${count("content(contentPadding)")}"
    }
    // ⛔ Delegated, never frozen: the Scaffold's value is computed from the MEASURED top bar, so
    // a rebuilt PaddingValues captures a top-bar height that does not exist yet.
    if (count("base.calculateBottomPadding() + band") != 1) {
        violations += "the pill band is not added to a delegated host padding"
    }
    if (count("PaddingValues(\n") != 0) {
        violations += "host padding rebuilt rather than delegated"
    }
    // ⛔ The pill band cannot be silently dropped from that derivation.
    if (count("ShellMetrics.journalPillSlot") != 1) {
        violations += "journal pill band missing from the content padding"
    }
    if (count("WindowInsets.safeGestures") < 1) {
        violations += "WindowInsets.safeGestures count=${count("WindowInsets.safeGestures")}"
    }
    if (count("WindowInsets.safeDrawing") < 1) {
        violations += "WindowInsets.safeDrawing count=${count("WindowInsets.safeDrawing")}"
    }
    if (!stripped.contains("Modifier.fillMaxSize()")) {
        violations += "missing fillMaxSize"
    }
    return violations
}

data class PhoneBackHandlerDoctrineReport(
    val callSiteCount: Int,
    val violations: List<String>,
    val sheetCallSiteCount: Int = 0,
)

fun skipKotlinStringLiteral(source: String, index: Int): Int {
    if (index >= source.length) return index
    return when (source[index]) {
        '"' -> {
            if (source.startsWith("\"\"\"", index)) {
                val end = source.indexOf("\"\"\"", index + 3)
                if (end < 0) source.length else end + 3
            } else {
                var i = index + 1
                while (i < source.length) {
                    when (source[i]) {
                        '\\' -> i += 2
                        '"' -> return i + 1
                        else -> i++
                    }
                }
                source.length
            }
        }
        '\'' -> {
            var i = index + 1
            while (i < source.length) {
                when (source[i]) {
                    '\\' -> i += 2
                    '\'' -> return i + 1
                    else -> i++
                }
            }
            source.length
        }
        else -> index
    }
}

fun matchingDelimiter(source: String, openIndex: Int, open: Char, close: Char): Int {
    var depth = 0
    var i = openIndex
    while (i < source.length) {
        val skipped = skipKotlinStringLiteral(source, i)
        if (skipped != i) {
            i = skipped
            continue
        }
        when (source[i]) {
            open -> depth++
            close -> {
                depth--
                if (depth == 0) return i
            }
        }
        i++
    }
    return -1
}

fun phoneBackLadderBodyRange(stripped: String): IntRange? {
    val match = Regex("""fun\s+PhoneBackLadder\b""").find(stripped) ?: return null
    var i = match.range.last + 1
    while (i < stripped.length && stripped[i].isWhitespace()) i++
    if (i >= stripped.length || stripped[i] != '(') return null
    val closeParams = matchingDelimiter(stripped, i, '(', ')')
    if (closeParams < 0) return null
    i = closeParams + 1
    while (i < stripped.length && stripped[i].isWhitespace()) i++
    if (i < stripped.length && stripped[i] == ':') {
        while (i < stripped.length) {
            val skipped = skipKotlinStringLiteral(stripped, i)
            if (skipped != i) {
                i = skipped
                continue
            }
            if (stripped[i] == '{') break
            i++
        }
    }
    while (i < stripped.length && stripped[i].isWhitespace()) i++
    if (i >= stripped.length || stripped[i] != '{') return null
    val bodyOpen = i
    val bodyClose = matchingDelimiter(stripped, bodyOpen, '{', '}')
    if (bodyClose < 0) return null
    return bodyOpen..bodyClose
}

fun braceDepthAt(source: String, bodyOpen: Int, index: Int): Int {
    var depth = 0
    var i = bodyOpen
    while (i < index) {
        val skipped = skipKotlinStringLiteral(source, i)
        if (skipped != i) {
            i = skipped
            continue
        }
        when (source[i]) {
            '{' -> depth++
            '}' -> depth--
        }
        i++
    }
    return depth
}

fun argumentListHasEnabled(stripped: String, parenIndex: Int): Boolean {
    val close = matchingDelimiter(stripped, parenIndex, '(', ')')
    if (close < 0) return false
    val args = stripped.substring(parenIndex + 1, close)
    return Regex("""enabled\s*=""").containsMatchIn(args)
}

fun readPrecedingIdentifier(source: String, endIndex: Int): String {
    var i = endIndex
    while (i >= 0 && source[i].isWhitespace()) i--
    if (i < 0) return ""
    val lastChar = source[i]
    if (!lastChar.isJavaIdentifierPart() && lastChar != '$') return ""
    val end = i + 1
    while (i >= 0 && (source[i].isJavaIdentifierPart() || source[i] == '$')) {
        i--
    }
    return source.substring(i + 1, end)
}

data class BackHandlerParenFrame(val ident: String, val parenIndex: Int)

fun isSheetHandlerAncestorsLegal(source: String, callIndex: Int): Boolean {
    val parenStack = mutableListOf<BackHandlerParenFrame>()
    val braceStack = mutableListOf<Boolean>()
    var lastClosedParen: BackHandlerParenFrame? = null
    var lastClosedParenEnd = -1

    var i = 0
    while (i < callIndex && i < source.length) {
        val skipped = skipKotlinStringLiteral(source, i)
        if (skipped != i) {
            i = skipped
            continue
        }
        when (source[i]) {
            '(' -> {
                val ident = readPrecedingIdentifier(source, i - 1)
                parenStack.add(BackHandlerParenFrame(ident, i))
            }
            ')' -> {
                lastClosedParen = if (parenStack.isNotEmpty()) parenStack.removeAt(parenStack.size - 1) else null
                lastClosedParenEnd = i
            }
            '{' -> {
                var prevIdx = i - 1
                while (prevIdx >= 0 && source[prevIdx].isWhitespace()) prevIdx--
                val isIllegal = if (prevIdx >= 0 && prevIdx == lastClosedParenEnd && lastClosedParen != null) {
                    lastClosedParen.ident in setOf("if", "for", "while", "when")
                } else if (source.substring(0, i).trimEnd().endsWith("->")) {
                    true
                } else {
                    val ident = readPrecedingIdentifier(source, prevIdx)
                    ident == "else" || ident in setOf("let", "run", "also", "takeIf")
                }
                braceStack.add(isIllegal)
            }
            '}' -> {
                if (braceStack.isNotEmpty()) {
                    braceStack.removeAt(braceStack.size - 1)
                }
            }
        }
        i++
    }

    if (braceStack.any { it }) return false

    // Braceless check:
    var prevIdx = callIndex - 1
    while (prevIdx >= 0 && source[prevIdx].isWhitespace()) prevIdx--
    if (prevIdx >= 0 && prevIdx == lastClosedParenEnd && lastClosedParen != null) {
        if (lastClosedParen.ident in setOf("if", "for", "while")) return false
    }
    val prevIdent = readPrecedingIdentifier(source, prevIdx)
    if (prevIdent == "else") return false

    return true
}

fun phoneBackHandlerDoctrineReport(
    mainSources: Map<String, String>,
    moduleSources: Map<String, String>,
    phoneAppMainSources: Map<String, String>? = null,
): PhoneBackHandlerDoctrineReport {
    val violations = mutableListOf<String>()
    var callSiteCount = 0
    val callSiteRegex = Regex("""\b(?:Predictive)?BackHandler\s*\(""")
    mainSources.forEach { (path, text) ->
        val stripped = stripKotlinComments(text)
        val sites = callSiteRegex.findAll(stripped).toList()
        callSiteCount += sites.size
        val isLadderFile = path.endsWith("PhoneBackLadder.kt")
        val body = if (isLadderFile) phoneBackLadderBodyRange(stripped) else null
        if (isLadderFile && body != null) {
            val bodyText = stripped.substring(body)
            if (Regex("""\b(if|when|for|while)\b""").containsMatchIn(bodyText)) {
                violations += "PhoneBackLadder body contains control keyword"
            }
        }
        sites.forEach { site ->
            val index = site.range.first
            val parenIndex = site.range.last
            if (!argumentListHasEnabled(stripped, parenIndex)) {
                violations += "missing enabled = at $path:$index"
            }
            if (!isLadderFile) {
                violations += "handler outside PhoneBackLadder.kt: $path"
            } else if (body == null) {
                violations += "PhoneBackLadder body not found: $path"
            } else if (index !in body) {
                violations += "handler outside PhoneBackLadder body: $path"
            } else {
                val depth = braceDepthAt(stripped, body.first, index)
                if (depth != 1) {
                    violations += "nested handler at $path:$index depth=$depth"
                }
            }
        }
    }
    if (callSiteCount < 3) {
        violations += "callSites=$callSiteCount < 3"
    }
    moduleSources.forEach { (path, text) ->
        val stripped = stripKotlinComments(text)
        if (stripped.contains("onBackPressed") || stripped.contains("KEYCODE_BACK")) {
            violations += "legacy back API in $path"
        }
    }

    var sheetCallSiteCount = 0
    if (phoneAppMainSources != null) {
        val sheetCallSiteRegex = Regex("""\b(?:Predictive)?BackHandler\s*(?:(\()|(\{))""")
        phoneAppMainSources.forEach { (path, text) ->
            val stripped = stripKotlinComments(text)
            val sites = sheetCallSiteRegex.findAll(stripped).toList()
            if (path.endsWith("JournalSheet.kt")) {
                sheetCallSiteCount += sites.size
            }
            sites.forEach { site ->
                val index = site.range.first
                val isParen = site.groupValues[1] == "("
                val parenIndex = if (isParen) site.range.first + site.value.indexOf('(') else -1
                if (!isParen || !argumentListHasEnabled(stripped, parenIndex)) {
                    violations += "missing enabled = at $path:$index"
                }
                if (!isSheetHandlerAncestorsLegal(stripped, index)) {
                    violations += "sheet handler inside control flow at $path:$index"
                }
                if (!path.endsWith("JournalSheet.kt")) {
                    violations += "sheet handler outside JournalSheet.kt: $path"
                }
            }
        }
        if (sheetCallSiteCount != 1) {
            violations += "sheet callSites=$sheetCallSiteCount != 1"
        }
        val phoneLegacyPatterns = listOf(
            "onBackPressed",
            "KEYCODE_BACK",
            "NavigationBackHandler(",
            "navigationEventDispatcher.addHandler",
            "onBackPressedDispatcher.addCallback",
        )
        phoneAppMainSources.forEach { (path, text) ->
            val stripped = stripKotlinComments(text)
            if (phoneLegacyPatterns.any { stripped.contains(it) }) {
                violations += "legacy back API in $path"
            }
        }
    }

    return PhoneBackHandlerDoctrineReport(callSiteCount, violations, sheetCallSiteCount)
}

fun walkPhoneKotlin(root: File): Map<String, String> {
    if (!root.exists()) return emptyMap()
    return root.walkTopDown()
        .filter { it.isFile && it.extension == "kt" }
        .filterNot { file -> file.toPath().any { part -> part.toString() == "build" } }
        .associate { it.relativeTo(rootProject.projectDir).path to it.readText() }
}

tasks.register("checkPrivacyDeps") {
    group = "verification"
    description = "Fails if a denylisted analytics, telemetry, crash, or tracking dependency is resolved."

    doLast {
        val violations = mutableListOf<String>()
        allprojects.forEach { project ->
            project.configurations
                .filter { it.isCanBeResolved }
                .forEach { configuration ->
                    runCatching {
                        configuration.incoming.resolutionResult.allComponents.forEach { component ->
                            val module = component.id as? ModuleComponentIdentifier
                            if (module != null) {
                                val denied = deniedPrivacyCoordinate(module.group, module.module)
                                if (denied != null) {
                                    violations += "coordinate ${module.group}:${module.module}:${module.version} entered through ${project.path}:${configuration.name}"
                                }
                            }
                        }
                    }
                }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("Privacy dependency guard failed:\n${violations.distinct().sorted().joinToString("\n")}")
        }
    }
}

tasks.register("checkCorePurity") {
    group = "verification"
    description = "Fails if core/testing source or build files gain Android coupling."

    doLast {
        val violations = scanCorePurity(rootProject.projectDir)
        if (violations.isNotEmpty()) {
            throw GradleException("Core purity guard failed:\n${violations.sorted().joinToString("\n")}")
        }
    }
}

tasks.register("checkSplGateDriver") {
    group = "verification"
    description = "Checks the SPL gate driver for inertness, production composition, and secret-safe sinks."

    doLast {
        val sourceDir = rootProject.file("apps/phone/src/androidTestReal")
        val allSources = if (sourceDir.exists()) {
            sourceDir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        } else {
            emptyList()
        }
        if (allSources.isEmpty()) return@doLast
        val violations = mutableListOf<String>()
        allSources.forEach { source ->
            splGateBannedSinkViolations(source.readText()).forEach { violation ->
                violations += "${source.relativeTo(rootProject.projectDir)}: $violation"
            }
        }
        val gateSources = allSources.filter { it.readText().contains("GateInvocation") }
        if (gateSources.isNotEmpty()) {
            val gateGraph = (gateSources + allSources.filterNot(gateSources::contains))
                .joinToString("\n") { it.readText() }
            splGateDriverViolations(gateGraph)
                .filterNot { it.startsWith("banned ") }
                .forEach { violations += it }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("SPL gate driver guard failed:\n${violations.sorted().joinToString("\n")}")
        }
    }
}

tasks.register("privacyGuardSelfTest") {
    group = "verification"
    description = "Exercises privacy guard matching against synthetic coordinates."

    doLast {
        check(deniedPrivacyCoordinate("io.sentry", "sentry") != null)
        check(deniedPrivacyCoordinate("com.segment", "analytics") != null)
        check(deniedPrivacyCoordinate("com.google.firebase", "firebase-analytics") != null)
        check(deniedPrivacyCoordinate("com.google.firebase", "firebase-messaging") != null)
        check(deniedPrivacyCoordinate("org.example", "firebase-anything") != null)
        check(deniedPrivacyCoordinate("org.unifiedpush.android", "embedded-fcm-distributor") == null)
        check(deniedPrivacyCoordinate("app.solstone", "core-segment") == null)
        check(deniedPrivacyCoordinate("org.example", "segment") == null)
        check(deniedPrivacyCoordinate("org.jetbrains.kotlin", "kotlin-stdlib") == null)
    }
}

tasks.register("purityGuardSelfTest") {
    group = "verification"
    description = "Exercises core purity line predicates against synthetic inputs."

    doLast {
        check(isImpureImportLine("import androidx.core.Foo"))
        check(isImpureImportLine("import android.os.Bundle"))
        check(!isImpureImportLine("import app.solstone.core.segment.Segmenter"))
        check(!isImpureImportLine("// mentions androidx in a comment"))
        check(isImpureBuildLine("""id("com.android.library")"""))
        check(isImpureBuildLine("""implementation("androidx.core:core:1.13.1")"""))
        check(!isImpureBuildLine("""implementation(project(":core:segment"))"""))
    }
}

tasks.register("splGateDriverGuardSelfTest") {
    group = "verification"
    description = "Exercises SPL gate driver source predicates against synthetic safe and unsafe inputs."

    doLast {
        val safe = """
            val decision = GateInvocation.decide(extras)
            if (decision is GateInvocationDecision.Skip) return
            val stores = syncStores(context)
            val status = RealPlStatusProbe(stores.endpointStore, stores.credentialStore, stores.identityStore)
            val client = openRelaySyncClient(origin, instanceId, token, credential)
            val reconciler = SegmentReconciler(client)
            val activity = ObserverActivity()
            activity.onScannedPairLink(pairLink)
            activity.syncNow()
            activity.listEvidence()
            val recorded = "audio.m4a"
            val uploaded = QueueState.UPLOADED
            class SplIntegrationGateDriverTest
            val authority = "pair-authority.json"
            val result = "action-result.json"
            val progress = "action-progress.json"
            file.delete()
            parseJson(bytes.toString())
        """.trimIndent()
        check(splGateDriverViolations("").isEmpty())
        check(splGateDriverViolations(safe).isEmpty())
        val cleanNonGate = "class ExistingRealFlavorRuntimeTest"
        check(splGateBannedSinkViolations(cleanNonGate).isEmpty())
        check(splGateBannedSinkViolations("$cleanNonGate\nLog.i(\"tag\", \"message\")").isNotEmpty())
        check(splGateBannedSinkViolations("$cleanNonGate\n\"pair=\$pairLink\"").isNotEmpty())
        listOf(
            "MockTransport",
            "FakeClient",
            "LoopbackSession",
            "StubRelay",
            "RelayPairLink.toString",
            "Log.i",
            "stackTraceToString",
            "\"pair=\$pairLink\"",
            "RealSplGateDriverTest",
            "g1-pair-status-register",
            "files/spl-gate/result.json",
            "NetworkDenialController",
            "svc wifi disable",
            "GateConnectivity",
        ).forEach { banned ->
            check(splGateDriverViolations("$safe\n$banned").isNotEmpty()) { "guard missed $banned" }
        }
        splGateRequiredMarkers.forEach { marker ->
            check(splGateDriverViolations(safe.replace(marker, "removed")).isNotEmpty()) {
                "guard missed required marker $marker"
            }
        }
        check(splGateDriverViolations(safe.replace("openRelaySyncClient", "removed")).isNotEmpty())
        val sideEffectFirst = "executeShellCommand(\"fixed\")\n$safe"
        check("inert action guard does not dominate side effects" in splGateDriverViolations(sideEffectFirst))
    }
}

tasks.register("manifestGuardSelfTest") {
    group = "verification"
    description = "Exercises manifest foreground service type token parsing."

    doLast {
        val manifestXml = """<service android:foregroundServiceType="microphone|location|camera" />"""
        val tokens = foregroundServiceTypeTokens(manifestXml)
        check(tokens == setOf("microphone", "location", "camera"))
        check("dataSync" !in tokens)

        val kotlinSource = """val SAMPLE_DECLARED_CAPTURE_FOREGROUND_TYPES = setOf("microphone", "location", "camera")"""
        val parsedKotlinTypes = parseDeclaredCaptureForegroundTypes(kotlinSource, "SAMPLE_DECLARED_CAPTURE_FOREGROUND_TYPES")
        check(parsedKotlinTypes == tokens)

        val noLocationTokens = foregroundServiceTypeTokens("""<service android:foregroundServiceType="microphone|camera" />""")
        check(noLocationTokens == setOf("microphone", "camera"))
    }
}

tasks.register("launcherHomeGuardSelfTest") {
    group = "verification"
    description = "Exercises intent-filter token grouping for the launcher/HOME manifest guard."
    doLast {
        val main = "android.intent.action.MAIN"
        val launcher = "android.intent.category.LAUNCHER"
        val home = "android.intent.category.HOME"
        val default = "android.intent.category.DEFAULT"
        fun List<Set<String>>.hasFilter(vararg names: String) = any { g -> names.all { it in g } }

        val both = intentFilterTokenGroups(
            """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """<intent-filter><action android:name="$main" /><category android:name="$home" /><category android:name="$default" /></intent-filter>"""
        )
        check(both.hasFilter(main, launcher))
        check(both.hasFilter(main, home, default))

        val launcherOnly = intentFilterTokenGroups(
            """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>"""
        )
        check(launcherOnly.hasFilter(main, launcher))
        check(!launcherOnly.hasFilter(main, home, default))
        check(launcherOnly.none { home in it })

        // HOME and DEFAULT on SEPARATE filters must NOT satisfy co-occurrence.
        val split = intentFilterTokenGroups(
            """<intent-filter><action android:name="$main" /><category android:name="$home" /></intent-filter>""" +
                """<intent-filter><action android:name="$main" /><category android:name="$default" /></intent-filter>"""
        )
        check(!split.hasFilter(main, home, default))
    }
}

tasks.register("appLinksGuardSelfTest") {
    group = "verification"
    description = "Exercises verified App Links intent-filter parsing."
    doLast {
        val view = "android.intent.action.VIEW"
        val default = "android.intent.category.DEFAULT"
        val browsable = "android.intent.category.BROWSABLE"

        val valid = intentFilterTokens(
            """<intent-filter android:autoVerify="true"><action android:name="$view" />""" +
                """<category android:name="$default" /><category android:name="$browsable" />""" +
                """<data android:scheme="https" android:host="go.solstone.app" android:path="/p" /></intent-filter>"""
        )
        check(valid.hasVerifiedPairLink())

        val notVerified = intentFilterTokens(
            """<intent-filter><action android:name="$view" /><category android:name="$default" />""" +
                """<category android:name="$browsable" /><data android:scheme="https" android:host="go.solstone.app" android:path="/p" /></intent-filter>"""
        )
        check(!notVerified.hasVerifiedPairLink())

        val explicitlyFalse = intentFilterTokens(
            """<intent-filter android:autoVerify="false"><action android:name="$view" /><category android:name="$default" />""" +
                """<category android:name="$browsable" /><data android:scheme="https" android:host="go.solstone.app" android:path="/p" /></intent-filter>"""
        )
        check(!explicitlyFalse.hasVerifiedPairLink())

        val wrongScheme = intentFilterTokens(
            """<intent-filter android:autoVerify="true"><action android:name="$view" /><category android:name="$default" />""" +
                """<category android:name="$browsable" /><data android:scheme="http" android:host="go.solstone.app" android:path="/p" /></intent-filter>"""
        )
        check(!wrongScheme.hasVerifiedPairLink())

        val wrongHost = intentFilterTokens(
            """<intent-filter android:autoVerify="true"><action android:name="$view" /><category android:name="$default" />""" +
                """<category android:name="$browsable" /><data android:scheme="https" android:host="example.invalid" android:path="/p" /></intent-filter>"""
        )
        check(!wrongHost.hasVerifiedPairLink())

        val wrongPath = intentFilterTokens(
            """<intent-filter android:autoVerify="true"><action android:name="$view" /><category android:name="$default" />""" +
                """<category android:name="$browsable" /><data android:scheme="https" android:host="go.solstone.app" android:path="/other" /></intent-filter>"""
        )
        check(!wrongPath.hasVerifiedPairLink())

        val split = intentFilterTokens(
            """<intent-filter android:autoVerify="true"><action android:name="$view" /><category android:name="$default" /><category android:name="$browsable" /></intent-filter>""" +
                """<intent-filter><data android:scheme="https" android:host="go.solstone.app" android:path="/p" /></intent-filter>"""
        )
        check(!split.hasVerifiedPairLink())
    }
}

tasks.register("phoneLauncherCountGuardSelfTest") {
    group = "verification"
    description = "Exercises MAIN+LAUNCHER owner parsing for the phone launcher-count guard."
    doLast {
        val main = "android.intent.action.MAIN"
        val launcher = "android.intent.category.LAUNCHER"
        val observer = "app.solstone.observer.scaffold.ObserverActivity"
        val one = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(one == listOf(observer))

        val two = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity>""" +
                """<activity android:name=".probe.ProbeIndexActivity">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(
            two.toSet() == setOf(
                observer,
                "app.solstone.observer.phone.probe.ProbeIndexActivity",
            ),
        )

        val selfClosingThenLauncher =
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name=".PhoneShellActivity" android:exported="false" />""" +
                """<activity android:name="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>"""
        val selfClosingGroups = activityIntentFilterGroups(selfClosingThenLauncher)
        check(
            selfClosingGroups.any {
                it.activityName == "app.solstone.observer.phone.PhoneShellActivity" &&
                    it.tokenGroups.isEmpty()
            },
        )
        check(mainLauncherOwners(selfClosingThenLauncher) == listOf(observer))

        val alias = "app.solstone.observer.phone.Alias"
        val aliasOwnsLauncher = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity-alias android:name=".Alias" android:targetActivity="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity-alias></manifest>""",
        )
        check(aliasOwnsLauncher == listOf(alias))

        val aliasSilentBesideLauncher = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity-alias android:name=".Alias" android:targetActivity="$observer" />""" +
                """<activity android:name="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(aliasSilentBesideLauncher == listOf(observer))
        check(alias !in aliasSilentBesideLauncher)

        val aliasAndActivity = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity-alias android:name=".Alias" android:targetActivity="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity-alias>""" +
                """<activity android:name="$observer">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(aliasAndActivity.toSet() == setOf(alias, observer))

        val component = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name="androidx.activity.ComponentActivity" android:exported="true" />""" +
                """</manifest>""",
        )
        check(component.isEmpty())

        val three = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name="$observer"><intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter></activity>""" +
                """<activity android:name=".probe.ProbeIndexActivity"><intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter></activity>""" +
                """<activity android:name=".Other"><intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter></activity>""" +
                """</manifest>""",
        )
        check(three.size == 3)

        val wrongOwner = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name=".Other"><intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter></activity>""" +
                """</manifest>""",
        )
        check(wrongOwner == listOf("app.solstone.observer.phone.Other"))
        check(observer !in wrongOwner)

        val split = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name="$observer">""" +
                """<intent-filter><action android:name="$main" /></intent-filter>""" +
                """<intent-filter><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(split.isEmpty())

        val nested = mainLauncherOwners(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name="$observer">""" +
                """<meta-data android:name="x" android:value="y" />""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(nested == listOf(observer))

        val exportedTrue = activityIntentFilterGroups(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name=".PhoneShellActivity" android:exported="true">""" +
                """<intent-filter><action android:name="$main" /><category android:name="$launcher" /></intent-filter>""" +
                """</activity></manifest>""",
        )
        check(exportedTrue.single().exported == true)
        check(exportedTrue.single().intentFilters.single().names == setOf(main, launcher))

        val exportedFalse = activityIntentFilterGroups(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name=".PhoneShellActivity" android:exported="false" />""" +
                """</manifest>""",
        )
        check(exportedFalse.single().exported == false)

        val exportedAbsent = activityIntentFilterGroups(
            """<manifest package="app.solstone.observer.phone">""" +
                """<activity android:name=".PhoneShellActivity" />""" +
                """</manifest>""",
        )
        check(exportedAbsent.single().exported == null)
    }
}

tasks.register("forbiddenThemeApiGuardSelfTest") {
    group = "verification"
    description = "Exercises forbidden theme-API predicates, including the M2 trailing-dot trap."
    doLast {
        check(forbiddenThemeApiViolations("import androidx.compose.material.Text").isNotEmpty())
        check(forbiddenThemeApiViolations("import androidx.compose.material3.Text").isEmpty())
        check(
            forbiddenThemeApiViolations(
                "import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo",
            ).isEmpty(),
        )
        check(forbiddenThemeApiViolations("dynamicLightColorScheme()").isNotEmpty())
        check(forbiddenThemeApiViolations("lightColorScheme()").isEmpty())
        check(forbiddenThemeApiViolations("MaterialExpressiveTheme").isNotEmpty())
        check(forbiddenThemeApiViolations("MotionScheme").isNotEmpty())
        check(
            forbiddenThemeApiViolations(
                "import app.solstone.observer.formfactor.phone.state.Foo",
            ).isNotEmpty(),
        )
        check(
            forbiddenThemeApiViolations(
                "import app.solstone.observer.formfactor.phone.nav.Bar",
            ).isNotEmpty(),
        )
        check(
            forbiddenThemeApiViolations(
                "import app.solstone.observer.formfactor.phone.PhoneShell",
            ).isEmpty(),
        )
        check(
            forbiddenThemeApiViolations(
                "package app.solstone.observer.formfactor.phone.state.models",
            ).isNotEmpty(),
        )
        check(
            forbiddenThemeApiViolations(
                "val label = status.state.name",
            ).isEmpty(),
        )
    }
}

tasks.register("colorLiteralGuardSelfTest") {
    group = "verification"
    description = "Exercises colour-construction location predicates."
    doLast {
        check(
            colorLiteralViolations("val x = Color(0xFFE8913A)", "PhoneShell.kt").isNotEmpty(),
        )
        check(
            colorLiteralViolations("val x = Color(0xFFE8913A)", "SolstoneColors.kt").isEmpty(),
        )
        check(
            colorLiteralViolations("Color.White", "SolstoneColorSchemes.kt").isNotEmpty(),
        )
        check(
            colorLiteralViolations("Color.Black", "SolstoneColorSchemes.kt").isNotEmpty(),
        )
        check(
            colorLiteralViolations("Color.Transparent", "SolstoneColorSchemes.kt").isNotEmpty(),
        )
        check(
            colorLiteralViolations("Color(1f, 1f, 1f)", "SolstoneColorSchemes.kt").isNotEmpty(),
        )
        check(
            colorLiteralViolations("Color(255, 255, 255)", "SolstoneColorSchemes.kt").isNotEmpty(),
        )
        check(
            colorLiteralViolations("SolstoneColors.surfaceWhite", "SolstoneColorSchemes.kt").isEmpty(),
        )
        check(
            colorLiteralViolations("MINIMUM_TOUCH_TARGET_DP = 48", "PhoneMetrics.kt").isEmpty(),
        )
    }
}

tasks.register("phoneShellInsetDoctrineGuardSelfTest") {
    group = "verification"
    description = "Exercises PhoneShell inset-doctrine snippet matching."
    doLast {
        val good = """
            Scaffold(
                modifier = Modifier.fillMaxSize(),
                contentWindowInsets = WindowInsets.safeDrawing
                    .union(WindowInsets.safeGestures)
                    .only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ) { paddingValues ->
                val contentPadding = JournalPillBandPadding(paddingValues, ShellMetrics.journalPillSlot)
                Box(Modifier.fillMaxSize()) { content(contentPadding) }
            }
            private class JournalPillBandPadding(base: PaddingValues, band: Dp) : PaddingValues {
                override fun calculateBottomPadding(): Dp = base.calculateBottomPadding() + band
            }
        """.trimIndent()
        check(phoneShellInsetDoctrineViolations(good).isEmpty())
        // ⚠ Mutation proof for the three clauses added when the shell began reserving the pill
        // band: a gate never observed to fail is a hypothesis, not a gate.
        check(
            phoneShellInsetDoctrineViolations(
                good.replace(" + band", ""),
            ).isNotEmpty(),
        )
        check(
            phoneShellInsetDoctrineViolations(
                good.replace("content(contentPadding)", "content(paddingValues)"),
            ).isNotEmpty(),
        )
        // 🔴 The exact regression the instrumented gate caught: rebuilding the host padding
        // freezes a top-bar height that has not been measured yet.
        check(
            phoneShellInsetDoctrineViolations(
                good.replace(
                    "JournalPillBandPadding(paddingValues, ShellMetrics.journalPillSlot)",
                    "PaddingValues(\n    top = paddingValues.calculateTopPadding(),\n)",
                ),
            ).isNotEmpty(),
        )
        val pre1d = """
            Scaffold(
                modifier = Modifier.windowInsetsPadding(WindowInsets.safeDrawing),
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
            ) { paddingValues ->
                Box(Modifier.padding(paddingValues)) { }
            }
        """.trimIndent()
        check(phoneShellInsetDoctrineViolations(pre1d).isNotEmpty())
        check(phoneShellInsetDoctrineViolations(good + "\nstatusBarsPadding()").isNotEmpty())
        check(phoneShellInsetDoctrineViolations("").isNotEmpty())
        check(phoneShellInsetDoctrineViolations(good + "\n// statusBarsPadding()").isEmpty())
    }
}

tasks.register("checkForbiddenThemeApis") {
    group = "verification"
    description = "Fails if forbidden theme APIs, colour construction, or state/nav packages appear."
    doLast {
        val violations = mutableListOf<String>()
        val roots = listOf(
            rootProject.file("formfactor/phone/src"),
            rootProject.file("apps/phone/src/main"),
        )
        roots.filter { it.exists() }.forEach { root ->
            root.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filterNot { file -> file.toPath().any { part -> part.toString() == "build" } }
                .forEach { file ->
                    val relative = file.relativeTo(rootProject.projectDir).path
                    val text = file.readText()
                    forbiddenThemeApiViolations(text).forEach { violation ->
                        violations += "$relative: $violation"
                    }
                    if (relative.startsWith("formfactor/phone/src/")) {
                        colorLiteralViolations(text, file.name).forEach { violation ->
                            violations += "$relative: $violation"
                        }
                    }
                    val pathParts = file.toPath().map { it.toString() }
                    if ("state" in pathParts || "nav" in pathParts) {
                        violations += "$relative: state/ or nav/ path"
                    }
                    if (
                        relative.startsWith("formfactor/phone/src/main/") &&
                        file.name != "PhoneMetrics.kt" &&
                        stripKotlinComments(text).contains("MINIMUM_TOUCH_TARGET_DP")
                    ) {
                        violations += "$relative: MINIMUM_TOUCH_TARGET_DP outside PhoneMetrics"
                    }
                    if (
                        relative.startsWith("formfactor/phone/src/") &&
                        stripKotlinComments(text).contains("announceForAccessibility")
                    ) {
                        violations += "$relative: announceForAccessibility"
                    }
                }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Forbidden theme API guard failed:\n${violations.sorted().joinToString("\n")}",
            )
        }
    }
}

tasks.register("checkPhoneShellInsetDoctrine") {
    group = "verification"
    description = "Checks PhoneShell.kt for the single inset-mechanism snippets."
    doLast {
        val file = rootProject.file(
            "formfactor/phone/src/main/kotlin/app/solstone/observer/formfactor/phone/PhoneShell.kt",
        )
        val violations = phoneShellInsetDoctrineViolations(file.readText())
        if (violations.isNotEmpty()) {
            throw GradleException(
                "PhoneShell inset doctrine failed:\n${violations.joinToString("\n")}",
            )
        }
    }
}

tasks.register("checkPhoneBackHandlerDoctrine") {
    group = "verification"
    description = "Fails if phone back-handler doctrine is violated."
    doLast {
        val mainSources = walkPhoneKotlin(rootProject.file("formfactor/phone/src/main"))
        val moduleSources = walkPhoneKotlin(rootProject.file("formfactor/phone/src"))
        val phoneAppMainSources = walkPhoneKotlin(rootProject.file("apps/phone/src/main"))
        val report = phoneBackHandlerDoctrineReport(mainSources, moduleSources, phoneAppMainSources)
        logger.lifecycle("phone back-handler doctrine: ladderCallSites=${report.callSiteCount} sheetCallSites=${report.sheetCallSiteCount}")
        if (report.violations.isNotEmpty()) {
            throw GradleException(
                "Phone back-handler doctrine guard failed:\n${report.violations.joinToString("\n")}",
            )
        }
    }
}

tasks.register("phoneBackHandlerDoctrineGuardSelfTest") {
    group = "verification"
    description = "Exercises phone back-handler doctrine predicates against synthetic inputs."
    doLast {
        val ladderPath =
            "formfactor/phone/src/main/kotlin/app/solstone/observer/formfactor/phone/PhoneBackLadder.kt"
        val goodLadder = """
            @Composable
            fun PhoneBackLadder(
                paneStates: PaneStates,
                detailStack: PhoneRouteStack,
                widthClass: WidthClass,
                onClosePane: (PhonePane) -> Unit,
                onPopDetail: () -> Unit,
            ) {
                val outcome = resolveBack(paneStates, detailStack, widthClass)
                PredictiveBackHandler(enabled = outcome.closesPane(PhonePane.SHELF)) { progress ->
                    progress.collect()
                    onClosePane(PhonePane.SHELF)
                }
                PredictiveBackHandler(enabled = outcome.closesPane(PhonePane.JOURNAL)) { progress ->
                    progress.collect()
                    onClosePane(PhonePane.JOURNAL)
                }
                PredictiveBackHandler(enabled = outcome.closesPane(PhonePane.STATUS)) { progress ->
                    progress.collect()
                    onClosePane(PhonePane.STATUS)
                }
                BackHandler(enabled = outcome.popsDetail) {
                    onPopDetail()
                }
            }
        """.trimIndent()
        val good = phoneBackHandlerDoctrineReport(mapOf(ladderPath to goodLadder), emptyMap())
        check(good.violations.isEmpty())
        check(good.callSiteCount == 4)

        val productionMirror = """
            @Composable
            fun PhoneBackLadder(
                paneStates: PaneStates,
                detailStack: PhoneRouteStack,
                widthClass: WidthClass,
                onClosePane: (PhonePane) -> Unit,
                onPopDetail: () -> Unit,
            ) {
                val outcome = resolveBack(paneStates, detailStack, widthClass)
                PredictiveBackHandler(enabled = outcome.closesPane(PhonePane.JOURNAL)) { progress ->
                    progress.collect()
                    onClosePane(PhonePane.JOURNAL)
                }
                PredictiveBackHandler(enabled = outcome.closesPane(PhonePane.STATUS)) { progress ->
                    progress.collect()
                    onClosePane(PhonePane.STATUS)
                }
                BackHandler(enabled = outcome.popsDetail) {
                    onPopDetail()
                }
            }
        """.trimIndent()
        val productionReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to productionMirror),
            emptyMap(),
        )
        check(productionReport.violations.isEmpty())
        check(productionReport.callSiteCount == 3)

        val twoRung = productionMirror.replace(
            """    PredictiveBackHandler(enabled = outcome.closesPane(PhonePane.STATUS)) { progress ->
        progress.collect()
        onClosePane(PhonePane.STATUS)
    }
""",
            "",
        )
        val twoRungReport = phoneBackHandlerDoctrineReport(mapOf(ladderPath to twoRung), emptyMap())
        check(twoRungReport.callSiteCount == 2)
        check(twoRungReport.violations.any { it.startsWith("callSites=2 < 3") })

        val missingEnabled = goodLadder.replace(
            "BackHandler(enabled = outcome.popsDetail)",
            "BackHandler()",
        )
        check(
            phoneBackHandlerDoctrineReport(mapOf(ladderPath to missingEnabled), emptyMap())
                .violations.any { it.startsWith("missing enabled =") },
        )

        val ifWrapped = """
            fun PhoneBackLadder() {
                PredictiveBackHandler(enabled = true) {}
                PredictiveBackHandler(enabled = true) {}
                PredictiveBackHandler(enabled = true) {}
                if (x) {
                    BackHandler(enabled = true) {}
                }
            }
        """.trimIndent()
        val ifReport = phoneBackHandlerDoctrineReport(mapOf(ladderPath to ifWrapped), emptyMap())
        check(ifReport.violations.any { it.contains("control keyword") })
        check(ifReport.violations.any { it.contains("nested handler") })

        val secondFile = phoneBackHandlerDoctrineReport(
            mapOf(
                ladderPath to goodLadder,
                "Other.kt" to "BackHandler(enabled = true) {}",
            ),
            emptyMap(),
        )
        check(secondFile.violations.any { it.startsWith("handler outside PhoneBackLadder.kt:") })

        val empty = phoneBackHandlerDoctrineReport(emptyMap(), emptyMap())
        check(empty.callSiteCount == 0)
        check(empty.violations.any { it.startsWith("callSites=0 < 3") })

        val commented = goodLadder + "\n// BackHandler(enabled = true) {}\n"
        val commentedReport = phoneBackHandlerDoctrineReport(mapOf(ladderPath to commented), emptyMap())
        check(commentedReport.violations.isEmpty())
        check(commentedReport.callSiteCount == 4)

        val fixturePath = "formfactor/phone/src/test/resources/phone-back-handler-doctrine-violation.txt"
        val fixture = rootProject.file(fixturePath)
        check(fixture.exists()) { "missing phone-back-handler-doctrine fixture: $fixturePath" }
        val fixtureText = fixture.readText()
        val wrapped = """
            fun PhoneBackLadder() {
                PredictiveBackHandler(enabled = true) {}
                PredictiveBackHandler(enabled = true) {}
                PredictiveBackHandler(enabled = true) {}
                BackHandler(enabled = true) {}
            $fixtureText
            }
        """.trimIndent()
        val conditionalReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to wrapped),
            emptyMap(),
        )
        check(conditionalReport.callSiteCount >= 4)
        check(conditionalReport.violations.none { it.startsWith("handler outside PhoneBackLadder.kt:") })
        check(
            conditionalReport.violations.any { it.contains("control keyword") } &&
                conditionalReport.violations.any { it.contains("nested handler") },
        )
        val locationReport = phoneBackHandlerDoctrineReport(
            mapOf("PaneContent.kt" to fixtureText),
            emptyMap(),
        )
        check(locationReport.violations.any { it.startsWith("handler outside PhoneBackLadder.kt:") })

        val legacy = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            mapOf("Foo.kt" to "override fun onBackPressed() {}"),
        )
        check(legacy.violations.any { it.startsWith("legacy back API in ") })

        val commentedLegacy = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            mapOf("Foo.kt" to "// onBackPressed\n// KEYCODE_BACK"),
        )
        check(commentedLegacy.violations.none { it.startsWith("legacy back API in ") })

        val runNested = goodLadder.replace(
            "    BackHandler(enabled = outcome.popsDetail) {\n        onPopDetail()\n    }\n}",
            "    BackHandler(enabled = outcome.popsDetail) {\n        onPopDetail()\n    }\n    run { BackHandler(enabled = true) {} }\n}",
        )
        val runReport = phoneBackHandlerDoctrineReport(mapOf(ladderPath to runNested), emptyMap())
        check(runReport.callSiteCount == 5)
        check(runReport.violations.any { it.contains("nested handler") && it.contains("depth=2") })

        val sibling = goodLadder + "\nfun Other() { BackHandler(enabled = true) {} }\n"
        val siblingReport = phoneBackHandlerDoctrineReport(mapOf(ladderPath to sibling), emptyMap())
        check(siblingReport.violations.any { it.startsWith("handler outside PhoneBackLadder body:") })

        val sheetPath = "apps/phone/src/main/kotlin/app/solstone/observer/phone/JournalSheet.kt"
        val cleanSheetFile = """
            fun Sheet() {
                ModalBottomSheet {
                    BackHandler(enabled = journalCanGoBack) {
                        webView?.let { it.goBack() }
                    }
                }
            }
        """.trimIndent()

        val sheetMissingEnabled = """
            fun Sheet() {
                ModalBottomSheet {
                    BackHandler() {
                        webView?.goBack()
                    }
                }
            }
        """.trimIndent()
        val sheetMissingEnabledReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetMissingEnabled),
        )
        check(sheetMissingEnabledReport.callSiteCount == 4)
        check(sheetMissingEnabledReport.sheetCallSiteCount == 1)
        check(sheetMissingEnabledReport.violations.single().startsWith("missing enabled ="))

        val sheetParenless = """
            fun Sheet() {
                ModalBottomSheet {
                    BackHandler {
                        webView?.goBack()
                    }
                }
            }
        """.trimIndent()
        val sheetParenlessReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetParenless),
        )
        check(sheetParenlessReport.callSiteCount == 4)
        check(sheetParenlessReport.sheetCallSiteCount == 1)
        check(sheetParenlessReport.violations.single().startsWith("missing enabled ="))

        val sheetIfWrapped = """
            fun Sheet() {
                ModalBottomSheet {
                    if (journalCanGoBack) {
                        BackHandler(enabled = journalCanGoBack) {
                            webView?.let { it.goBack() }
                        }
                    }
                }
            }
        """.trimIndent()
        val sheetIfReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetIfWrapped),
        )
        check(sheetIfReport.callSiteCount == 4)
        check(sheetIfReport.sheetCallSiteCount == 1)
        check(sheetIfReport.violations.single().startsWith("sheet handler inside control flow at "))

        val sheetElseWrapped = """
            fun Sheet() {
                ModalBottomSheet {
                    if (x) {
                        Text("stay")
                    } else {
                        BackHandler(enabled = journalCanGoBack) {
                            webView?.let { it.goBack() }
                        }
                    }
                }
            }
        """.trimIndent()
        val sheetElseReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetElseWrapped),
        )
        check(sheetElseReport.callSiteCount == 4)
        check(sheetElseReport.sheetCallSiteCount == 1)
        check(sheetElseReport.violations.single().startsWith("sheet handler inside control flow at "))

        val sheetWhenWrapped = """
            fun Sheet() {
                ModalBottomSheet {
                    when (mode) {
                        Mode.Show -> Box {
                            BackHandler(enabled = journalCanGoBack) {
                                webView?.let { it.goBack() }
                            }
                        }
                    }
                }
            }
        """.trimIndent()
        val sheetWhenReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetWhenWrapped),
        )
        check(sheetWhenReport.callSiteCount == 4)
        check(sheetWhenReport.sheetCallSiteCount == 1)
        check(sheetWhenReport.violations.single().startsWith("sheet handler inside control flow at "))

        val sheetLetWrapped = """
            fun Sheet() {
                ModalBottomSheet {
                    webView?.let {
                        BackHandler(enabled = journalCanGoBack) {
                            webView?.let { it.goBack() }
                        }
                    }
                }
            }
        """.trimIndent()
        val sheetLetReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetLetWrapped),
        )
        check(sheetLetReport.callSiteCount == 4)
        check(sheetLetReport.sheetCallSiteCount == 1)
        check(sheetLetReport.violations.single().startsWith("sheet handler inside control flow at "))

        val sheetRunWrapped = """
            fun Sheet() {
                ModalBottomSheet {
                    run {
                        BackHandler(enabled = journalCanGoBack) {
                            webView?.let { it.goBack() }
                        }
                    }
                }
            }
        """.trimIndent()
        val sheetRunReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetRunWrapped),
        )
        check(sheetRunReport.callSiteCount == 4)
        check(sheetRunReport.sheetCallSiteCount == 1)
        check(sheetRunReport.violations.single().startsWith("sheet handler inside control flow at "))

        val otherPath = "apps/phone/src/main/kotlin/app/solstone/observer/phone/Other.kt"
        val sheetSecondFileReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(
                sheetPath to cleanSheetFile,
                otherPath to "fun Other() { BackHandler(enabled = true) {} }",
            ),
        )
        check(sheetSecondFileReport.callSiteCount == 4)
        check(sheetSecondFileReport.sheetCallSiteCount == 1)
        check(sheetSecondFileReport.violations.single().startsWith("sheet handler outside JournalSheet.kt:"))

        val sheetZeroHandlers = """
            fun Sheet() {
                Text("close")
            }
        """.trimIndent()
        val sheetZeroReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetZeroHandlers),
        )
        check(sheetZeroReport.callSiteCount == 4)
        check(sheetZeroReport.sheetCallSiteCount == 0)
        check(sheetZeroReport.violations.single() == "sheet callSites=0 != 1")

        val sheetTwoHandlers = """
            fun Sheet() {
                ModalBottomSheet {
                    BackHandler(enabled = journalCanGoBack) {
                        webView?.let { it.goBack() }
                    }
                    BackHandler(enabled = journalCanGoBack) {
                        webView?.let { it.goBack() }
                    }
                }
            }
        """.trimIndent()
        val sheetTwoReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetTwoHandlers),
        )
        check(sheetTwoReport.callSiteCount == 4)
        check(sheetTwoReport.sheetCallSiteCount == 2)
        check(sheetTwoReport.violations.single() == "sheet callSites=2 != 1")

        val sheetLegacyReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(
                sheetPath to cleanSheetFile,
                otherPath to "override fun onBackPressed() {}",
            ),
        )
        check(sheetLegacyReport.callSiteCount == 4)
        check(sheetLegacyReport.sheetCallSiteCount == 1)
        check(sheetLegacyReport.violations.single().startsWith("legacy back API in "))

        val sheetNavLegacyReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(
                sheetPath to cleanSheetFile,
                otherPath to "fun Foo() { NavigationBackHandler(enabled = true) {} }",
            ),
        )
        check(sheetNavLegacyReport.callSiteCount == 4)
        check(sheetNavLegacyReport.sheetCallSiteCount == 1)
        check(sheetNavLegacyReport.violations.single().startsWith("legacy back API in "))

        val sheetNavDispatcherReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(
                sheetPath to cleanSheetFile,
                otherPath to "fun Foo() { navigationEventDispatcher.addHandler() }",
            ),
        )
        check(sheetNavDispatcherReport.callSiteCount == 4)
        check(sheetNavDispatcherReport.sheetCallSiteCount == 1)
        check(sheetNavDispatcherReport.violations.single().startsWith("legacy back API in "))

        val sheetOnBackDispatcherReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(
                sheetPath to cleanSheetFile,
                otherPath to "fun Foo() { onBackPressedDispatcher.addCallback() }",
            ),
        )
        check(sheetOnBackDispatcherReport.callSiteCount == 4)
        check(sheetOnBackDispatcherReport.sheetCallSiteCount == 1)
        check(sheetOnBackDispatcherReport.violations.single().startsWith("legacy back API in "))

        val sheetCleanWithSiblings = """
            fun Sheet() {
                if (condition) {
                    val a = 1
                }
                when (x) {
                    1 -> val b = 2
                }
                value?.let {
                    val c = 3
                }
                ModalBottomSheet {
                    BackHandler(enabled = journalCanGoBack) {
                        webView?.let { it.goBack() }
                    }
                }
            }
        """.trimIndent()
        val sheetCleanReport = phoneBackHandlerDoctrineReport(
            mapOf(ladderPath to goodLadder),
            emptyMap(),
            mapOf(sheetPath to sheetCleanWithSiblings),
        )
        check(sheetCleanReport.violations.isEmpty())
        check(sheetCleanReport.callSiteCount == 4)
        check(sheetCleanReport.sheetCallSiteCount == 1)
    }
}

tasks.register("checkNoNavigationLibrary") {
    group = "verification"
    description = "Fails if a Navigation Compose or Navigation3 dependency is resolved."

    doLast {
        val violations = mutableListOf<String>()
        allprojects.forEach { project ->
            project.configurations
                .filter { it.isCanBeResolved }
                .forEach { configuration ->
                    runCatching {
                        configuration.incoming.resolutionResult.allComponents.forEach { component ->
                            val module = component.id as? ModuleComponentIdentifier
                            if (module != null) {
                                val denied = deniedNavigationCoordinate(module.group, module.module)
                                if (denied != null) {
                                    violations += "coordinate ${module.group}:${module.module}:${module.version} entered through ${project.path}:${configuration.name}"
                                }
                            }
                        }
                    }
                }
        }
        if (violations.isNotEmpty()) {
            throw GradleException("Navigation library guard failed:\n${violations.distinct().sorted().joinToString("\n")}")
        }
    }
}

tasks.register("navigationLibraryGuardSelfTest") {
    group = "verification"
    description = "Exercises navigation-library coordinate matching against synthetic coordinates."
    doLast {
        check(deniedNavigationCoordinate("androidx.navigation", "navigation-compose") != null)
        check(deniedNavigationCoordinate("androidx.navigation3", "navigation3-ui") != null)
        check(deniedNavigationCoordinate("androidx.navigation.compose", "navigation-compose") != null)
        check(deniedNavigationCoordinate("androidx.navigationevent", "navigationevent") == null)
        check(deniedNavigationCoordinate("androidx.navigationevent", "navigationevent-android") == null)
        check(deniedNavigationCoordinate("androidx.navigationevent", "navigationevent-compose") == null)
        check(deniedNavigationCoordinate("androidx.navigationevent", "navigationevent-compose-android") == null)
        check(
            deniedNavigationCoordinate("androidx.compose.material3.adaptive", "adaptive-navigation") == null,
        )
        check(deniedNavigationCoordinate("androidx.compose.material3.adaptive", "adaptive") == null)
    }
}

tasks.register("checkPairingPublisherArchitectureGuard") {
    group = "verification"
    description = "Fails if production call sites perform direct mutations on identity, credential, or endpoint stores instead of using PairingPublisher."

    doLast {
        val violations = mutableListOf<String>()
        rootProject.projectDir.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .forEach { file ->
                val rel = file.relativeTo(rootProject.projectDir).path
                violations += pairingPublisherArchitectureViolations(file.readText(), rel)
            }
        if (violations.isNotEmpty()) {
            throw GradleException("PairingPublisher architecture guard failed:\n${violations.joinToString("\n")}")
        }
    }
}

tasks.register("pairingPublisherGuardSelfTest") {
    group = "verification"
    description = "Exercises PairingPublisher architecture guard predicates against synthetic safe and unsafe inputs."

    doLast {
        val safeCode = """
            val snapshot = publisher.currentSnapshot()
            publisher.installOrReplace(home, credential, endpoint)
            publisher.updateRelayAccess(gen, origin, token, expiresAt)
            publisher.forget()
        """.trimIndent()
        check(pairingPublisherArchitectureViolations(safeCode, "apps/phone/src/main/kotlin/app/solstone/observer/phone/Foo.kt").isEmpty())

        val unsafeIdentity = "identityStore.save(home)"
        check(pairingPublisherArchitectureViolations(unsafeIdentity, "apps/phone/src/main/kotlin/app/solstone/observer/phone/Foo.kt").isNotEmpty())

        val unsafeCredClear = "credentialStore.clear()"
        check(pairingPublisherArchitectureViolations(unsafeCredClear, "platform/work/src/main/kotlin/app/solstone/platform/work/Bar.kt").isNotEmpty())

        val unsafeEndpoint = "endpointStore.save(endpoint)"
        check(pairingPublisherArchitectureViolations(unsafeEndpoint, "harness/src/main/kotlin/app/solstone/observer/harness/Baz.kt").isNotEmpty())

        // pl-transport-conscrypt pair paths must be covered
        check(pairingPublisherArchitectureViolations(unsafeIdentity, "platform/pl-transport-conscrypt/src/main/kotlin/app/solstone/platform/pl/transport/conscrypt/PlPairing.kt").isNotEmpty())
        check(pairingPublisherArchitectureViolations(unsafeEndpoint, "platform/pl-transport-conscrypt/src/main/kotlin/app/solstone/platform/pl/transport/conscrypt/RelayPairing.kt").isNotEmpty())

        // FilePairingGraph and File*Store are exempt
        check(pairingPublisherArchitectureViolations(unsafeIdentity, "platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FilePairingGraph.kt").isEmpty())
        check(pairingPublisherArchitectureViolations(unsafeIdentity, "platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FileIdentityStore.kt").isEmpty())

        // Tests and mocks are exempt
        check(pairingPublisherArchitectureViolations(unsafeIdentity, "apps/phone/src/test/kotlin/app/solstone/observer/phone/Test.kt").isEmpty())
        check(pairingPublisherArchitectureViolations(unsafeIdentity, "apps/observer-scaffold/src/mock/kotlin/app/solstone/observer/scaffold/Mock.kt").isEmpty())
    }
}

fun pairingPublisherArchitectureViolations(content: String, relativePath: String): List<String> {
    val normalized = relativePath.replace('\\', '/')
    if (normalized.startsWith("platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FilePairingGraph") ||
        normalized.startsWith("platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FileIdentityStore") ||
        normalized.startsWith("platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FileClientCredentialStore") ||
        normalized.startsWith("platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FileEndpointStore") ||
        normalized.startsWith("platform/identity-file/src/main/kotlin/app/solstone/platform/identity/file/FileIdentityMutator") ||
        normalized.startsWith("apps/validation-rogbid/") ||
        normalized.contains("/src/test/") ||
        normalized.contains("/src/androidTest/") ||
        normalized.contains("/src/androidTestReal/") ||
        normalized.contains("/src/mock/") ||
        normalized.startsWith("testing/")
    ) {
        return emptyList()
    }

    val violations = mutableListOf<String>()
    val lines = content.lines()
    val storeMutationRegex = Regex("""\b(identityStore|credentialStore|endpointStore)\s*\.\s*(save|clear)\b""")
    lines.forEachIndexed { index, line ->
        val trimmed = line.trim()
        if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed
        if (storeMutationRegex.containsMatchIn(line)) {
            violations += "$relativePath:${index + 1}: direct store mutation forbidden outside FilePairingGraph authority: $trimmed"
        }
    }
    return violations
}

// The pure-JVM modules (core/*, platform/camera-still) compile against the host JDK, not
// android.jar. So a JDK API that Android does not have compiles, passes the JVM unit tests, and
// fails on the phone at its first call. That shipped once: the segment upload asked
// java.time.zone.ZoneRulesProvider for its zone ids, the class does not exist on Android, and every
// send threw NoSuchMethodError while every gate was green. This guard reads each platform reference
// in the compiled bytecode those modules ship in the app and checks it against the SDK's
// api-versions.xml at the app's minSdk, so that class of defect fails `make ci` instead.

val androidPlatformPackagePrefixes = listOf(
    "java/", "javax/", "jdk/", "sun/", "com/sun/", "org/w3c/", "org/xml/", "org/json/", "android/", "dalvik/",
)

// D8 rewrites these invokedynamic bootstraps into plain classes, so the device never resolves them.
val androidDesugaredBootstrapOwners = setOf(
    "java/lang/invoke/LambdaMetafactory",
    "java/lang/invoke/StringConcatFactory",
    "java/lang/runtime/ObjectMethods",
)

// "owner.member" (member = field name, or method name + descriptor) to the reason the device is fine.
// ⛔ Every entry needs a reason a reader can check, such as a D8 backport at this minSdk.
val androidApiSurfaceAllowlist: Map<String, String> = mapOf()

fun isAndroidPlatformType(internalName: String): Boolean =
    androidPlatformPackagePrefixes.any { internalName.startsWith(it) }

data class AndroidApiMember(val since: Int?, val removed: Int?)

data class AndroidApiClass(
    val since: Int,
    val removed: Int?,
    val supers: List<String>,
    val members: Map<String, AndroidApiMember>,
)

data class AndroidApiReference(val owner: String, val member: String?, val site: String)

fun parseAndroidApiVersions(xml: File): Map<String, AndroidApiClass> {
    val classes = HashMap<String, AndroidApiClass>()
    javax.xml.parsers.SAXParserFactory.newInstance().newSAXParser().parse(
        xml,
        object : org.xml.sax.helpers.DefaultHandler() {
            var name: String? = null
            var since = 1
            var removed: Int? = null
            val supers = mutableListOf<String>()
            val members = HashMap<String, AndroidApiMember>()

            override fun startElement(uri: String?, localName: String?, qName: String, attributes: org.xml.sax.Attributes) {
                fun level(attribute: String) = attributes.getValue(attribute)?.toIntOrNull()
                when (qName) {
                    "class" -> {
                        name = attributes.getValue("name")
                        since = level("since") ?: 1
                        removed = level("removed")
                        supers.clear()
                        members.clear()
                    }
                    "extends", "implements" -> if (name != null) supers += attributes.getValue("name")
                    "method", "field" -> if (name != null) {
                        members[attributes.getValue("name")] = AndroidApiMember(level("since"), level("removed"))
                    }
                }
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                if (qName == "class") {
                    name?.let { classes[it] = AndroidApiClass(since, removed, supers.toList(), HashMap(members)) }
                    name = null
                }
            }
        },
    )
    return classes
}

fun collectAndroidApiReferences(classBytes: ByteArray): List<AndroidApiReference> {
    val refs = mutableListOf<AndroidApiReference>()
    var site = ""
    fun type(t: org.objectweb.asm.Type) {
        val element = if (t.sort == org.objectweb.asm.Type.ARRAY) t.elementType else t
        if (element.sort == org.objectweb.asm.Type.OBJECT) refs += AndroidApiReference(element.internalName, null, site)
    }
    fun internalName(name: String) =
        type(if (name.startsWith("[")) org.objectweb.asm.Type.getType(name) else org.objectweb.asm.Type.getObjectType(name))
    fun descriptor(desc: String) {
        val t = org.objectweb.asm.Type.getType(desc)
        if (t.sort == org.objectweb.asm.Type.METHOD) {
            t.argumentTypes.forEach(::type)
            type(t.returnType)
        } else {
            type(t)
        }
    }
    fun member(owner: String, key: String, desc: String) {
        descriptor(desc)
        // A method on an array type (clone) is the VM's, so only the element type needs checking.
        if (owner.startsWith("[")) internalName(owner) else refs += AndroidApiReference(owner, key, site)
    }
    fun handle(h: org.objectweb.asm.Handle) =
        member(h.owner, if (h.tag <= org.objectweb.asm.Opcodes.H_PUTSTATIC) h.name else h.name + h.desc, h.desc)
    fun constant(value: Any?) {
        when (value) {
            is org.objectweb.asm.Type ->
                if (value.sort == org.objectweb.asm.Type.METHOD) descriptor(value.descriptor) else type(value)
            is org.objectweb.asm.Handle -> handle(value)
        }
    }
    val methodVisitor = object : org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
        override fun visitTypeInsn(opcode: Int, type: String) = internalName(type)
        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) =
            member(owner, name, descriptor)
        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) =
            member(owner, name + descriptor, descriptor)
        override fun visitInvokeDynamicInsn(
            name: String,
            descriptor: String,
            bootstrap: org.objectweb.asm.Handle,
            vararg arguments: Any?,
        ) {
            descriptor(descriptor)
            if (bootstrap.owner !in androidDesugaredBootstrapOwners) handle(bootstrap)
            arguments.forEach(::constant)
        }
        override fun visitLdcInsn(value: Any?) = constant(value)
        override fun visitMultiANewArrayInsn(descriptor: String, numDimensions: Int) = descriptor(descriptor)
        override fun visitTryCatchBlock(
            start: org.objectweb.asm.Label,
            end: org.objectweb.asm.Label,
            handler: org.objectweb.asm.Label,
            type: String?,
        ) {
            type?.let(::internalName)
        }
    }
    var className = ""
    org.objectweb.asm.ClassReader(classBytes).accept(
        object : org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            override fun visit(
                version: Int,
                access: Int,
                name: String,
                signature: String?,
                superName: String?,
                interfaces: Array<out String>?,
            ) {
                className = name
                site = name
                superName?.let(::internalName)
                interfaces?.forEach(::internalName)
            }
            override fun visitField(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                value: Any?,
            ): org.objectweb.asm.FieldVisitor? {
                site = "$className.$name"
                descriptor(descriptor)
                return null
            }
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): org.objectweb.asm.MethodVisitor {
                site = "$className.$name"
                descriptor(descriptor)
                exceptions?.forEach(::internalName)
                return methodVisitor
            }
        },
        org.objectweb.asm.ClassReader.SKIP_DEBUG or org.objectweb.asm.ClassReader.SKIP_FRAMES,
    )
    return refs
}

// The member's API level and removal, searched up the Android hierarchy the way the runtime resolves it.
fun findAndroidApiMember(
    owner: String,
    key: String,
    api: Map<String, AndroidApiClass>,
    seen: MutableSet<String> = mutableSetOf(),
): AndroidApiMember? {
    if (!seen.add(owner)) return null
    val declaring = api[owner] ?: return null
    declaring.members[key]?.let { return AndroidApiMember(it.since ?: declaring.since, it.removed) }
    if (key.startsWith("<init>")) return null
    return (declaring.supers + "java/lang/Object").firstNotNullOfOrNull { findAndroidApiMember(it, key, api, seen) }
}

fun androidApiSurfaceViolation(ref: AndroidApiReference, api: Map<String, AndroidApiClass>, minSdk: Int): String? {
    if (!isAndroidPlatformType(ref.owner)) return null
    val target = if (ref.member == null) ref.owner else "${ref.owner}.${ref.member}"
    if (target in androidApiSurfaceAllowlist) return null
    val owner = api[ref.owner] ?: return "$target: ${ref.owner} is not in the Android SDK (used by ${ref.site})"
    owner.removed?.let { return "$target: ${ref.owner} was removed in API $it (used by ${ref.site})" }
    if (owner.since > minSdk) return "$target: ${ref.owner} needs API ${owner.since}, minSdk is $minSdk (used by ${ref.site})"
    val key = ref.member ?: return null
    val member = findAndroidApiMember(ref.owner, key, api)
        ?: return "$target: not in the Android SDK (used by ${ref.site})"
    member.removed?.let { return "$target: removed in API $it (used by ${ref.site})" }
    val since = maxOf(owner.since, member.since ?: 1)
    if (since > minSdk) return "$target: needs API $since, minSdk is $minSdk (used by ${ref.site})"
    return null
}

fun Project.registerAndroidApiSurfaceCheck() {
    tasks.register("checkAndroidApiSurface") {
        group = "verification"
        description = "Fails if a pure-JVM module the app ships calls a JDK API that Android lacks at minSdk."
        dependsOn(
            provider {
                rootProject.subprojects
                    .filter { it.plugins.hasPlugin("org.jetbrains.kotlin.jvm") }
                    .map { "${it.path}:classes" }
            },
        )
        doLast {
            val android = project.extensions.getByType(com.android.build.gradle.BaseExtension::class.java)
            val minSdk = android.defaultConfig.minSdkVersion?.apiLevel
                ?: throw GradleException("$path: no minSdk to check against")
            val compileSdk = android.compileSdkVersion
                ?: throw GradleException("$path: no compileSdk to check against")
            val apiFile = File(android.sdkDirectory, "platforms/$compileSdk/data/api-versions.xml")
            if (!apiFile.isFile) throw GradleException("Android API database not found: $apiFile")
            val api = parseAndroidApiVersions(apiFile)

            val shipped = project.configurations.getByName("realReleaseRuntimeClasspath")
                .incoming.resolutionResult.allComponents
                .mapNotNull { (it.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath }
                .map { rootProject.project(it) }
                .filter { it.plugins.hasPlugin("org.jetbrains.kotlin.jvm") }
                .sortedBy { it.path }
            if (shipped.isEmpty()) {
                throw GradleException("No pure-JVM module found in the release runtime classpath, so nothing would be checked")
            }

            var classCount = 0
            var platformRefs = 0
            val violations = sortedSetOf<String>()
            shipped.forEach { module ->
                val classFiles = module.extensions.getByType(org.gradle.api.tasks.SourceSetContainer::class.java)
                    .getByName("main").output.classesDirs.files
                    .filter { it.isDirectory }
                    .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "class" }.toList() }
                if (classFiles.isEmpty()) throw GradleException("${module.path} has no compiled classes to check")
                classFiles.forEach { classFile ->
                    classCount++
                    collectAndroidApiReferences(classFile.readBytes())
                        .filter { isAndroidPlatformType(it.owner) }
                        .forEach { ref ->
                            platformRefs++
                            androidApiSurfaceViolation(ref, api, minSdk)?.let { violations += "${module.path}: $it" }
                        }
                }
            }
            println(
                "Android API surface: $platformRefs platform references in $classCount classes from " +
                    "${shipped.size} modules (${shipped.joinToString { it.path }}) checked against $compileSdk at minSdk $minSdk",
            )
            if (violations.isNotEmpty()) {
                throw GradleException(
                    "Android API surface guard failed. These compile against the host JDK but fail on a phone:\n" +
                        violations.joinToString("\n"),
                )
            }
        }
    }
}

tasks.register("androidApiSurfaceGuardSelfTest") {
    group = "verification"
    description = "Exercises the Android API surface guard against a synthetic API table and generated bytecode."

    doLast {
        val api = mapOf(
            "java/lang/Object" to AndroidApiClass(1, null, emptyList(), mapOf("hashCode()I" to AndroidApiMember(null, null))),
            "java/time/ZoneId" to AndroidApiClass(
                26,
                null,
                listOf("java/lang/Object"),
                mapOf("getAvailableZoneIds()Ljava/util/Set;" to AndroidApiMember(null, null)),
            ),
            "java/lang/CharSequence" to AndroidApiClass(
                1,
                null,
                listOf("java/lang/Object"),
                mapOf(
                    "isEmpty()Z" to AndroidApiMember(35, null),
                    "length()I" to AndroidApiMember(null, null),
                ),
            ),
            "java/lang/String" to AndroidApiClass(1, null, listOf("java/lang/Object", "java/lang/CharSequence"), emptyMap()),
            "java/util/Gone" to AndroidApiClass(1, null, emptyList(), mapOf("x" to AndroidApiMember(null, 23))),
        )
        fun violation(owner: String, member: String?) =
            androidApiSurfaceViolation(AndroidApiReference(owner, member, "Site.m"), api, 26)

        check(violation("java/time/zone/ZoneRulesProvider", "getAvailableZoneIds()Ljava/util/Set;")!!.contains("not in the Android SDK"))
        check(violation("java/time/ZoneId", "getAvailableZoneIds()Ljava/util/Set;") == null)
        check(violation("java/time/ZoneId", "nope()V")!!.contains("not in the Android SDK"))
        check(violation("java/lang/String", "length()I") == null) // inherited through implements
        check(violation("java/lang/String", "hashCode()I") == null) // inherited from Object
        check(violation("java/lang/String", "isEmpty()Z")!!.contains("needs API 35"))
        check(violation("java/util/Gone", "x")!!.contains("removed in API 23"))
        check(violation("app/solstone/Anything", "whatever()V") == null)
        check(androidApiSurfaceViolation(AndroidApiReference("java/time/ZoneId", null, "Site.m"), api, 25)!!.contains("needs API 26"))

        // The bytecode half: a generated class making the exact call that shipped must be seen.
        val writer = org.objectweb.asm.ClassWriter(0)
        writer.visit(org.objectweb.asm.Opcodes.V17, org.objectweb.asm.Opcodes.ACC_PUBLIC, "probe/Zones", null, "java/lang/Object", null)
        val method = writer.visitMethod(org.objectweb.asm.Opcodes.ACC_STATIC, "ids", "()Ljava/util/Set;", null, null)
        method.visitCode()
        method.visitMethodInsn(
            org.objectweb.asm.Opcodes.INVOKESTATIC,
            "java/time/zone/ZoneRulesProvider",
            "getAvailableZoneIds",
            "()Ljava/util/Set;",
            false,
        )
        method.visitInsn(org.objectweb.asm.Opcodes.ARETURN)
        method.visitMaxs(1, 0)
        method.visitEnd()
        writer.visitEnd()
        val refs = collectAndroidApiReferences(writer.toByteArray())
        check(
            refs.contains(
                AndroidApiReference("java/time/zone/ZoneRulesProvider", "getAvailableZoneIds()Ljava/util/Set;", "probe/Zones.ids"),
            ),
        )
        check(refs.any { it.owner == "java/util/Set" && it.member == null })
    }
}

tasks.register<Exec>("verifyJournalWebHostContractPin") {
    workingDir = rootDir
    commandLine("python3", "tools/gate/verify-journal-web-host-contract.py")
}

tasks.register<Exec>("verifyPushI18nLock") {
    workingDir = rootDir
    commandLine("python3", "tools/gate/verify-push-i18n-lock.py")
}

tasks.named("check") {
    dependsOn(
        "androidApiSurfaceGuardSelfTest",
        "checkPrivacyDeps",
        "checkCorePurity",
        "checkSplGateDriver",
        "privacyGuardSelfTest",
        "purityGuardSelfTest",
        "splGateDriverGuardSelfTest",
        "manifestGuardSelfTest",
        "launcherHomeGuardSelfTest",
        "appLinksGuardSelfTest",
        "phoneLauncherCountGuardSelfTest",
        "forbiddenThemeApiGuardSelfTest",
        "colorLiteralGuardSelfTest",
        "phoneShellInsetDoctrineGuardSelfTest",
        "checkForbiddenThemeApis",
        "checkPhoneShellInsetDoctrine",
        "checkPhoneBackHandlerDoctrine",
        "phoneBackHandlerDoctrineGuardSelfTest",
        "checkNoNavigationLibrary",
        "navigationLibraryGuardSelfTest",
        "checkPairingPublisherArchitectureGuard",
        "pairingPublisherGuardSelfTest",
        "verifyJournalWebHostContractPin",
        "verifyPushI18nLock",
    )
}


fun Project.registerMicrophoneManifestCheck(
    requireLocation: Boolean = true,
    coarseLocationOnly: Boolean = false,
    declaredTypesSource: File,
    declaredTypesToken: String,
    otherTypes: Set<String> = emptySet(),
) {
    tasks.register("checkRealDebugMicrophoneManifest") {
        group = "verification"
        description = "Checks the realDebug merged manifest for microphone foreground service declarations."
        dependsOn("processRealDebugManifest")

        doLast {
            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realDebug/processRealDebugManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }
            if (!declaredTypesSource.exists()) {
                throw GradleException("Declared types source not found: ${declaredTypesSource.relativeTo(rootProject.projectDir)}")
            }
            val expectedTypes = parseDeclaredCaptureForegroundTypes(declaredTypesSource.readText(), declaredTypesToken) + otherTypes
            val text = manifest.readText()
            val failures = mutableListOf<String>()
            if (!text.contains("android.permission.FOREGROUND_SERVICE_MICROPHONE")) {
                failures += "missing FOREGROUND_SERVICE_MICROPHONE permission"
            }
            if (!text.contains("android.permission.FOREGROUND_SERVICE_CAMERA")) {
                failures += "missing FOREGROUND_SERVICE_CAMERA permission"
            }
            val foregroundServiceTypes = foregroundServiceTypeTokens(text)
            if (foregroundServiceTypes != expectedTypes) {
                failures += "foregroundServiceType tokens $foregroundServiceTypes != declared $expectedTypes"
            }
            if (requireLocation) {
                if (!text.contains("android.permission.FOREGROUND_SERVICE_LOCATION")) {
                    failures += "missing FOREGROUND_SERVICE_LOCATION permission"
                }
                if ("location" !in foregroundServiceTypes) {
                    failures += "missing location in foregroundServiceType"
                }
            } else {
                if (text.contains("android.permission.FOREGROUND_SERVICE_LOCATION")) {
                    failures += "must not declare FOREGROUND_SERVICE_LOCATION permission"
                }
                if ("location" in foregroundServiceTypes) {
                    failures += "must not declare location in foregroundServiceType"
                }
            }
            if (coarseLocationOnly) {
                if (!text.contains("android.permission.ACCESS_COARSE_LOCATION")) {
                    failures += "missing ACCESS_COARSE_LOCATION permission"
                }
                if (text.contains("android.permission.ACCESS_FINE_LOCATION")) {
                    failures += "must not declare ACCESS_FINE_LOCATION permission"
                }
                if (text.contains("android.permission.ACCESS_BACKGROUND_LOCATION")) {
                    failures += "must not declare ACCESS_BACKGROUND_LOCATION permission"
                }
            }
            if (text.contains("dataSync")) {
                failures += "must not declare dataSync"
            }
            if (failures.isNotEmpty()) {
                throw GradleException("${project.path} realDebug microphone manifest check failed:\n${failures.joinToString("\n")}")
            }
        }
    }
}

fun Project.registerLauncherHomeManifestCheck(requireHome: Boolean) {
    tasks.register("checkRealDebugLauncherManifest") {
        group = "verification"
        description = "Checks the realDebug merged manifest for the launcher and (glasses only) HOME intent-filters."
        dependsOn("processRealDebugManifest")
        doLast {
            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realDebug/processRealDebugManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }
            val text = manifest.readText()
            val main = "android.intent.action.MAIN"
            val launcher = "android.intent.category.LAUNCHER"
            val home = "android.intent.category.HOME"
            val default = "android.intent.category.DEFAULT"
            val groups = intentFilterTokenGroups(text)
            fun hasFilter(vararg names: String) = groups.any { g -> names.all { it in g } }
            val failures = mutableListOf<String>()
            if (!hasFilter(main, launcher)) {
                failures += "missing MAIN + LAUNCHER intent-filter"
            }
            if (requireHome) {
                if (!hasFilter(main, home, default)) {
                    failures += "missing MAIN + HOME + DEFAULT intent-filter"
                }
            } else {
                if (groups.any { home in it }) {
                    failures += "must not declare CATEGORY_HOME"
                }
            }
            if (failures.isNotEmpty()) {
                throw GradleException("${project.path} realDebug launcher manifest check failed:\n${failures.joinToString("\n")}")
            }
        }
    }
}

fun Project.registerPhoneLauncherCountManifestCheck() {
    tasks.register("checkPhoneLauncherCountManifest") {
        group = "verification"
        description = "Checks realDebug and realRelease merged manifests for MAIN+LAUNCHER owners."
        dependsOn("processRealDebugManifest", "processRealReleaseManifest")
        doLast {
            val debugManifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realDebug/processRealDebugManifest/AndroidManifest.xml")
                .get()
                .asFile
            val releaseManifest = layout.buildDirectory
                .file(
                    "intermediates/merged_manifests/realRelease/processRealReleaseManifest/AndroidManifest.xml",
                )
                .get()
                .asFile
            if (!debugManifest.exists()) {
                throw GradleException(
                    "Merged manifest not found: ${debugManifest.relativeTo(rootProject.projectDir)}",
                )
            }
            if (!releaseManifest.exists()) {
                throw GradleException(
                    "Merged manifest not found: ${releaseManifest.relativeTo(rootProject.projectDir)}",
                )
            }
            val shell = "app.solstone.observer.phone.PhoneShellActivity"
            val probe = "app.solstone.observer.phone.probe.ProbeIndexActivity"
            val failures = mutableListOf<String>()
            val releaseOwners = mainLauncherOwners(releaseManifest.readText())
            if (releaseOwners != listOf(shell)) {
                failures += "realRelease MAIN+LAUNCHER owners=$releaseOwners expected=[$shell]"
            }
            val debugOwners = mainLauncherOwners(debugManifest.readText()).toSet()
            val expectedDebug = setOf(shell, probe)
            if (debugOwners != expectedDebug) {
                failures += "realDebug MAIN+LAUNCHER owners=$debugOwners expected=$expectedDebug"
            }
            if (failures.isNotEmpty()) {
                throw GradleException(
                    "${project.path} launcher-count manifest check failed:\n${failures.joinToString("\n")}",
                )
            }
        }
    }
}

fun Project.registerReleaseAppLinksManifestCheck() {
    tasks.register("checkRealReleaseAppLinksManifest") {
        group = "verification"
        description = "Checks the realRelease merged manifest for the verified pair App Link and its exported owner."
        dependsOn("processRealReleaseManifest")
        doLast {
            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realRelease/processRealReleaseManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }
            val owner = "app.solstone.observer.phone.PhoneShellActivity"
            val ownerGroup = activityIntentFilterGroups(manifest.readText())
                .firstOrNull { it.activityName == owner }
            val failures = mutableListOf<String>()
            if (ownerGroup == null) {
                failures += "missing activity $owner"
            } else {
                if (ownerGroup.exported != true) {
                    failures += "$owner exported=${ownerGroup.exported} expected=true"
                }
                if (!ownerGroup.intentFilters.hasVerifiedPairLink()) {
                    failures += "$owner missing verified https://go.solstone.app/p VIEW intent-filter"
                }
            }
            if (failures.isNotEmpty()) {
                throw GradleException(
                    "${project.path} realRelease App Links manifest check failed:\n${failures.joinToString("\n")}",
                )
            }
        }
    }
}

fun Project.registerPhoneShellExportManifestCheck() {
    tasks.register("checkPhoneShellExportManifest") {
        group = "verification"
        description = "Checks realDebug and realRelease merged manifests for PhoneShellActivity's exported flag."
        dependsOn("processRealDebugManifest", "processRealReleaseManifest")
        doLast {
            val shell = "app.solstone.observer.phone.PhoneShellActivity"
            val debugManifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realDebug/processRealDebugManifest/AndroidManifest.xml")
                .get()
                .asFile
            val releaseManifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realRelease/processRealReleaseManifest/AndroidManifest.xml")
                .get()
                .asFile
            val variants = listOf("realDebug" to debugManifest, "realRelease" to releaseManifest)
            variants.forEach { (_, manifest) ->
                if (!manifest.exists()) {
                    throw GradleException(
                        "Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}",
                    )
                }
            }
            val failures = mutableListOf<String>()
            variants.forEach { (variant, manifest) ->
                val group = activityIntentFilterGroups(manifest.readText())
                    .firstOrNull { it.activityName == shell }
                if (group == null) {
                    failures += "$variant missing activity $shell"
                } else if (group.exported != true) {
                    failures += "$variant $shell exported=${group.exported} expected=true"
                }
            }
            if (failures.isNotEmpty()) {
                throw GradleException(
                    "${project.path} phone shell export manifest check failed:\n${failures.joinToString("\n")}",
                )
            }
        }
    }
}

fun Project.registerAppLinksManifestCheck() {
    tasks.register("checkRealDebugAppLinksManifest") {
        group = "verification"
        description = "Checks the realDebug merged manifest for the verified pair App Link."
        dependsOn("processRealDebugManifest")
        doLast {
            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realDebug/processRealDebugManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }
            val present = intentFilterTokens(manifest.readText()).hasVerifiedPairLink()
            if (!present) {
                throw GradleException("${project.path} realDebug App Links manifest check failed:\nmissing verified https://go.solstone.app/p VIEW intent-filter")
            }
        }
    }
}

fun Project.registerOnBackInvokedCallbackManifestCheck() {
    tasks.register("checkRealDebugOnBackInvokedCallbackManifest") {
        group = "verification"
        description = "Checks the realDebug merged manifest for enableOnBackInvokedCallback."
        dependsOn("processRealDebugManifest")
        doLast {
            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realDebug/processRealDebugManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }
            val application = Regex("""<application\b[^>]*>""", setOf(RegexOption.DOT_MATCHES_ALL))
                .find(manifest.readText())
                ?.value
                .orEmpty()
            if (!application.contains("""android:enableOnBackInvokedCallback="true"""")) {
                throw GradleException(
                    "${project.path} realDebug OnBackInvokedCallback manifest check failed:\nmissing android:enableOnBackInvokedCallback=\"true\" on <application>",
                )
            }
        }
    }
}

project(":apps:watch") {
    registerMicrophoneManifestCheck(
        declaredTypesSource = file("src/main/kotlin/app/solstone/observer/watch/WatchSpec.kt"),
        declaredTypesToken = "WATCH_DECLARED_CAPTURE_FOREGROUND_TYPES",
    )
    registerLauncherHomeManifestCheck(requireHome = false)
}

fun validatePhonePhotoLocationManifestConstraints(doc: org.w3c.dom.Document): List<String> {
    val errors = mutableListOf<String>()
    val permNodes = doc.getElementsByTagName("uses-permission")
    var readExternalElement: org.w3c.dom.Element? = null
    for (i in 0 until permNodes.length) {
        val el = permNodes.item(i) as? org.w3c.dom.Element ?: continue
        val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
        if (name == "android.permission.READ_EXTERNAL_STORAGE") {
            readExternalElement = el
            break
        }
    }
    if (readExternalElement == null) {
        errors += "missing android.permission.READ_EXTERNAL_STORAGE declaration"
    } else {
        val maxSdk = readExternalElement.getAttribute("android:maxSdkVersion")
            .ifEmpty { readExternalElement.getAttribute("maxSdkVersion") }
        if (maxSdk != "32") {
            errors += "android.permission.READ_EXTERNAL_STORAGE must declare android:maxSdkVersion=\"32\" (found '$maxSdk')"
        }
    }

    val processNodes = doc.getElementsByTagName("process")
    var tileProcess: org.w3c.dom.Element? = null
    for (i in 0 until processNodes.length) {
        val el = processNodes.item(i) as? org.w3c.dom.Element ?: continue
        val processName = el.getAttribute("android:process").ifEmpty { el.getAttribute("process") }
        if (processName == ":tile" || processName.endsWith(":tile")) {
            tileProcess = el
            break
        }
    }
    if (tileProcess == null) {
        errors += "missing <process android:process=\":tile\"> block"
    } else {
        val denied = mutableSetOf<String>()
        val childNodes = tileProcess.childNodes
        for (i in 0 until childNodes.length) {
            val child = childNodes.item(i) as? org.w3c.dom.Element ?: continue
            if (child.tagName == "deny-permission") {
                val deniedName = child.getAttribute("android:name").ifEmpty { child.getAttribute("name") }
                if (deniedName.isNotEmpty()) {
                    denied += deniedName
                }
            }
        }
        val requiredTileDenials = listOf(
            "android.permission.ACCESS_MEDIA_LOCATION",
            "android.permission.READ_EXTERNAL_STORAGE",
        )
        for (req in requiredTileDenials) {
            if (req !in denied) {
                errors += ":tile process missing <deny-permission android:name=\"$req\" />"
            }
        }
    }
    return errors
}

fun selfTestPhonePhotoLocationManifestConstraints() {
    fun parseXml(xml: String): org.w3c.dom.Document =
        javax.xml.parsers.DocumentBuilderFactory.newInstance()
            .newDocumentBuilder()
            .parse(xml.byteInputStream(Charsets.UTF_8))
            .apply { documentElement.normalize() }

    val valid = """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <uses-permission android:name="android.permission.ACCESS_MEDIA_LOCATION" />
            <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
            <application>
                <processes>
                    <process android:process="app.solstone.observer.phone:tile">
                        <deny-permission android:name="android.permission.ACCESS_MEDIA_LOCATION" />
                        <deny-permission android:name="android.permission.READ_EXTERNAL_STORAGE" />
                    </process>
                </processes>
            </application>
        </manifest>
    """.trimIndent()
    check(validatePhonePhotoLocationManifestConstraints(parseXml(valid)).isEmpty()) {
        "valid photo-location manifest fixture must pass"
    }

    val missingMaxSdk = valid.replace(""" android:maxSdkVersion="32"""", "")
    check(validatePhonePhotoLocationManifestConstraints(parseXml(missingMaxSdk)).any { it.contains("maxSdkVersion") }) {
        "missing maxSdkVersion must fail"
    }

    val raisedMaxSdk = valid.replace("""android:maxSdkVersion="32"""", """android:maxSdkVersion="33"""")
    check(validatePhonePhotoLocationManifestConstraints(parseXml(raisedMaxSdk)).any { it.contains("maxSdkVersion") }) {
        "maxSdkVersion=33 must fail"
    }

    val missingTileProcess = """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
            <application />
        </manifest>
    """.trimIndent()
    check(validatePhonePhotoLocationManifestConstraints(parseXml(missingTileProcess)).any { it.contains(":tile") }) {
        "missing :tile process must fail"
    }

    val missingTileReadExternalDeny = valid.replace(
        """<deny-permission android:name="android.permission.READ_EXTERNAL_STORAGE" />""",
        "",
    )
    check(
        validatePhonePhotoLocationManifestConstraints(parseXml(missingTileReadExternalDeny))
            .any { it.contains("READ_EXTERNAL_STORAGE") },
    ) {
        "missing :tile READ_EXTERNAL_STORAGE deny-permission must fail"
    }

    val missingTileMediaLocDeny = valid.replace(
        """<deny-permission android:name="android.permission.ACCESS_MEDIA_LOCATION" />""",
        "",
    )
    check(
        validatePhonePhotoLocationManifestConstraints(parseXml(missingTileMediaLocDeny))
            .any { it.contains("ACCESS_MEDIA_LOCATION") },
    ) {
        "missing :tile ACCESS_MEDIA_LOCATION deny-permission must fail"
    }

    val wrongProcessScope = """
        <manifest xmlns:android="http://schemas.android.com/apk/res/android">
            <uses-permission android:name="android.permission.ACCESS_MEDIA_LOCATION" />
            <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
            <application>
                <processes>
                    <process android:process=":tile" />
                    <process android:process=":other">
                        <deny-permission android:name="android.permission.ACCESS_MEDIA_LOCATION" />
                        <deny-permission android:name="android.permission.READ_EXTERNAL_STORAGE" />
                    </process>
                </processes>
            </application>
        </manifest>
    """.trimIndent()
    check(validatePhonePhotoLocationManifestConstraints(parseXml(wrongProcessScope)).size == 2) {
        "deny-permission under a sibling process must not satisfy :tile check"
    }
}

fun Project.registerRealReleasePushManifestCheck() {
    tasks.register("checkRealReleasePushManifest") {
        group = "verification"
        description = "Checks realRelease merged manifest against real-release-push-manifest-allowlist.txt"
        dependsOn("processRealReleaseManifest")
        doLast {
            selfTestPhonePhotoLocationManifestConstraints()
            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realRelease/processRealReleaseManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }
            val allowlistFile = file("real-release-push-manifest-allowlist.txt")
            if (!allowlistFile.exists()) {
                throw GradleException("Allowlist file not found: ${allowlistFile.relativeTo(rootProject.projectDir)}")
            }

            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
            doc.documentElement.normalize()

            val photoPermissionViolations = validatePhonePhotoLocationManifestConstraints(doc)
            if (photoPermissionViolations.isNotEmpty()) {
                throw GradleException(
                    "${project.path} realRelease photo-location manifest constraint check failed:\n" +
                        photoPermissionViolations.joinToString("\n"),
                )
            }

            val permissions = mutableListOf<String>()
            val permNodes = doc.getElementsByTagName("uses-permission")
            for (i in 0 until permNodes.length) {
                val el = permNodes.item(i) as? org.w3c.dom.Element ?: continue
                val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
                if (name.isNotEmpty()) {
                    permissions += name
                }
            }
            permissions.sort()

            val exportedComponents = mutableListOf<String>()
            val componentTags = listOf("activity", "service", "receiver", "provider")
            for (tag in componentTags) {
                val nodes = doc.getElementsByTagName(tag)
                for (i in 0 until nodes.length) {
                    val el = nodes.item(i) as? org.w3c.dom.Element ?: continue
                    val exportedAttr = el.getAttribute("android:exported").ifEmpty { el.getAttribute("exported") }
                    if (exportedAttr.equals("true", ignoreCase = true)) {
                        val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
                        val permAttr = el.getAttribute("android:permission").ifEmpty { el.getAttribute("permission") }
                        val perm = if (permAttr.isNotEmpty()) permAttr else "(none)"
                        exportedComponents += "$tag: $name [permission: $perm]"
                    }
                }
            }
            exportedComponents.sort()

            val actualFormatted = buildString {
                appendLine("=== uses-permission (sorted) ===")
                permissions.forEach { appendLine(it) }
                appendLine()
                appendLine("=== exported=\"true\" components ===")
                exportedComponents.forEach { appendLine(it) }
            }.trim()

            val expectedFormatted = allowlistFile.readText().trim()
            if (actualFormatted != expectedFormatted) {
                throw GradleException(
                    "${project.path} realRelease push manifest allowlist check failed.\nExpected:\n$expectedFormatted\n\nActual:\n$actualFormatted",
                )
            }

            // Verify PhoneWatchCourierService filters
            val serviceNodes = doc.getElementsByTagName("service")
            var courierServiceElement: org.w3c.dom.Element? = null
            for (i in 0 until serviceNodes.length) {
                val el = serviceNodes.item(i) as? org.w3c.dom.Element ?: continue
                val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
                if (name == "app.solstone.observer.phone.wear.PhoneWatchCourierService") {
                    courierServiceElement = el
                    break
                }
            }
            if (courierServiceElement == null) {
                throw GradleException("PhoneWatchCourierService not found in merged manifest")
            }
            val intentFilters = courierServiceElement.getElementsByTagName("intent-filter")
            if (intentFilters.length != 1) {
                throw GradleException("PhoneWatchCourierService must have exactly 1 intent-filter, found ${intentFilters.length}")
            }
            val filterEl = intentFilters.item(0) as org.w3c.dom.Element
            val actionNodes = filterEl.getElementsByTagName("action")
            val actions = (0 until actionNodes.length).map {
                (actionNodes.item(it) as org.w3c.dom.Element).getAttribute("android:name").ifEmpty {
                    (actionNodes.item(it) as org.w3c.dom.Element).getAttribute("name")
                }
            }.toSet()
            val expectedActions = setOf(
                "com.google.android.gms.wearable.CHANNEL_EVENT",
                "com.google.android.gms.wearable.MESSAGE_RECEIVED",
            )
            if (actions != expectedActions) {
                throw GradleException("PhoneWatchCourierService actions mismatch. Expected $expectedActions, got $actions")
            }
            val dataNodes = filterEl.getElementsByTagName("data")
            if (dataNodes.length != 1) {
                throw GradleException("PhoneWatchCourierService must have exactly 1 data element, found ${dataNodes.length}")
            }
            val dataEl = dataNodes.item(0) as org.w3c.dom.Element
            val scheme = dataEl.getAttribute("android:scheme").ifEmpty { dataEl.getAttribute("scheme") }
            val host = dataEl.getAttribute("android:host").ifEmpty { dataEl.getAttribute("host") }
            val pathPrefix = dataEl.getAttribute("android:pathPrefix").ifEmpty { dataEl.getAttribute("pathPrefix") }
            if (scheme != "wear" || host != "*" || pathPrefix != "/solstone/courier/") {
                throw GradleException("PhoneWatchCourierService data mismatch: scheme='$scheme', host='$host', pathPrefix='$pathPrefix'")
            }

            // Verify GarminIncomingMessageReceiver filters and ensure unused IQGarminBindingService is stripped
            for (i in 0 until serviceNodes.length) {
                val el = serviceNodes.item(i) as? org.w3c.dom.Element ?: continue
                val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
                if (name == "com.garmin.android.connectiq.IQGarminBindingService") {
                    throw GradleException("Unused IQGarminBindingService must be stripped from merged phone manifest")
                }
            }
            val receiverNodes = doc.getElementsByTagName("receiver")
            var garminReceiverElement: org.w3c.dom.Element? = null
            for (i in 0 until receiverNodes.length) {
                val el = receiverNodes.item(i) as? org.w3c.dom.Element ?: continue
                val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
                if (name == "app.solstone.observer.phone.garmin.GarminIncomingMessageReceiver") {
                    garminReceiverElement = el
                    break
                }
            }
            if (garminReceiverElement == null) {
                throw GradleException("GarminIncomingMessageReceiver not found in merged manifest")
            }
            val garminFilters = garminReceiverElement.getElementsByTagName("intent-filter")
            if (garminFilters.length != 1) {
                throw GradleException("GarminIncomingMessageReceiver must have exactly 1 intent-filter, found ${garminFilters.length}")
            }
            val garminFilterEl = garminFilters.item(0) as org.w3c.dom.Element
            val garminActionNodes = garminFilterEl.getElementsByTagName("action")
            val garminActions = (0 until garminActionNodes.length).map {
                (garminActionNodes.item(it) as org.w3c.dom.Element).getAttribute("android:name").ifEmpty {
                    (garminActionNodes.item(it) as org.w3c.dom.Element).getAttribute("name")
                }
            }.toSet()
            val expectedGarminActions = setOf("com.garmin.android.connectiq.INCOMING_MESSAGE")
            if (garminActions != expectedGarminActions) {
                throw GradleException("GarminIncomingMessageReceiver actions mismatch. Expected $expectedGarminActions, got $garminActions")
            }
        }
    }
}

fun Project.registerRealReleasePushDexCheck() {
    tasks.register("checkRealReleasePushDex") {
        group = "verification"
        description = "Scans release APK dex files for banned telemetry and verifies presence of connector."
        dependsOn("assembleRealRelease")
        doLast {
            val apkDir = layout.buildDirectory.dir("outputs/apk/real/release").get().asFile
            val apks = apkDir.listFiles { f -> f.extension == "apk" && !f.name.contains("-unaligned") }.orEmpty()
            if (apks.isEmpty()) {
                throw GradleException("No realRelease APK found in ${apkDir.absolutePath}")
            }
            val apk = apks.first()

            val sdkDir = extensions.findByType(com.android.build.gradle.BaseExtension::class.java)?.sdkDirectory
                ?: System.getenv("ANDROID_HOME")?.let { File(it) }
                ?: System.getenv("ANDROID_SDK_ROOT")?.let { File(it) }
                ?: throw GradleException("No Android SDK found: set ANDROID_HOME or sdk.dir in local.properties")
            val buildToolsDir = File(sdkDir, "build-tools")
            val dexdump = buildToolsDir.listFiles()
                ?.sortedByDescending { it.name }
                ?.map { File(it, "dexdump") }
                ?.firstOrNull { it.canExecute() }
                ?: throw GradleException("dexdump binary not found under ${buildToolsDir.absolutePath}")

            val descriptor = Regex("""Class descriptor\s*:\s*'(L[^';]+;)'""")
            var dexCount = 0
            val classDescriptors = mutableListOf<String>()

            java.util.zip.ZipFile(apk).use { zip ->
                val dexEntries = zip.entries().asSequence()
                    .filter { it.name.startsWith("classes") && it.name.endsWith(".dex") }
                    .toList()
                dexCount = dexEntries.size
                if (dexCount == 0) {
                    throw GradleException("No dex files found inside $apk")
                }
                val tempDir = layout.buildDirectory.dir("tmp/dexdump-check").get().asFile
                tempDir.mkdirs()
                dexEntries.forEach { entry ->
                    val tempDex = File(tempDir, entry.name)
                    try {
                        zip.getInputStream(entry).use { input ->
                            tempDex.outputStream().use { output -> input.copyTo(output) }
                        }
                        val process = ProcessBuilder(dexdump.absolutePath, tempDex.absolutePath)
                            .redirectError(ProcessBuilder.Redirect.INHERIT)
                            .start()
                        val output = process.inputStream.bufferedReader().use { it.readText() }
                        val status = process.waitFor()
                        check(status == 0) { "dexdump exited $status for ${entry.name} in ${apk.name}" }

                        val classes = mutableListOf<String>()
                        var classCount = 0
                        for (line in output.lineSequence()) {
                            if (line.startsWith("Class #")) classCount++
                            val field = line.trim()
                            if (field.startsWith("Class descriptor")) {
                                val match = descriptor.matchEntire(field)
                                    ?: error("Malformed class descriptor in ${entry.name} in ${apk.name}")
                                classes += match.groupValues[1]
                            }
                        }
                        check(classCount > 0 && classes.size == classCount) {
                            "Incomplete dexdump for ${entry.name} in ${apk.name}: ${classes.size} descriptors for $classCount classes"
                        }
                        classDescriptors += classes
                    } finally {
                        tempDex.delete()
                    }
                }
            }

            println("Scanned ${classDescriptors.size} classes across $dexCount dex files in ${apk.name}")

            val allowedGmsCoordinates = setOf(
                "com.google.android.gms:play-services-wearable:20.0.1",
                "com.google.android.gms:play-services-base:18.5.0",
                "com.google.android.gms:play-services-basement:18.9.0",
                "com.google.android.gms:play-services-tasks:18.2.0",
            )
            // Google Play libraries outside the GMS group whose classes may sit under
            // com/google/android/gms/internal/: Play Age Signals keeps its internals in
            // playcore_age_signals. Their classes join the inventory, scanned for the same
            // banned tokens as the GMS artifacts.
            val approvedPlayCoordinates = setOf(
                "com.google.android.play:age-signals:0.0.6",
            )
            val approvedGarminCoordinates = setOf(
                "com.garmin.connectiq:ciq-companion-app-sdk:2.4.0",
            )
            val detachedConfig = configurations.detachedConfiguration(
                dependencies.create("com.google.android.gms:play-services-wearable:20.0.1"),
                *approvedPlayCoordinates.map { dependencies.create(it) }.toTypedArray(),
                *approvedGarminCoordinates.map { dependencies.create(it) }.toTypedArray(),
            )
            val resolvedGmsArtifacts = detachedConfig.resolvedConfiguration.resolvedArtifacts
            val resolvedGmsCoords = mutableSetOf<String>()
            val resolvedPlayCoords = mutableSetOf<String>()
            val resolvedGarminCoords = mutableSetOf<String>()
            val gmsArtifactFiles = mutableListOf<File>()

            for (artifact in resolvedGmsArtifacts) {
                val id = artifact.moduleVersion.id
                val coord = "${id.group}:${id.name}:${id.version}"
                if (coord in approvedPlayCoordinates) {
                    resolvedPlayCoords += coord
                    gmsArtifactFiles += artifact.file
                    continue
                }
                if (coord in approvedGarminCoordinates) {
                    resolvedGarminCoords += coord
                    gmsArtifactFiles += artifact.file
                    continue
                }
                if (id.group.startsWith("com.garmin")) {
                    throw GradleException(
                        "Unapproved Garmin dependency resolved: $coord. Allowed coordinates: $approvedGarminCoordinates"
                    )
                }
                if (id.group.startsWith("com.google.android.gms") || id.group.contains("gms") ||
                    id.group.startsWith("com.google.firebase") || id.group.contains("firebase") ||
                    id.name.contains("play-services") || id.name.contains("firebase")
                ) {
                    resolvedGmsCoords += coord
                    if (coord !in allowedGmsCoordinates) {
                        throw GradleException(
                            "Unapproved GMS/Firebase dependency resolved: $coord. Allowed coordinates: $allowedGmsCoordinates. All resolved GMS: $resolvedGmsCoords"
                        )
                    }
                    gmsArtifactFiles += artifact.file
                }
            }

            if (resolvedPlayCoords != approvedPlayCoordinates) {
                throw GradleException(
                    "Resolved Play library coordinates did not match. Expected: $approvedPlayCoordinates, but resolved: $resolvedPlayCoords"
                )
            }
            if (resolvedGarminCoords != approvedGarminCoordinates) {
                throw GradleException(
                    "Resolved Garmin library coordinates did not match. Expected: $approvedGarminCoordinates, but resolved: $resolvedGarminCoords"
                )
            }
            if (resolvedGmsCoords != allowedGmsCoordinates) {
                throw GradleException(
                    "Resolved GMS coordinates did not match required set. Expected: $allowedGmsCoordinates, but resolved: $resolvedGmsCoords"
                )
            }

            val bannedTokens = listOf("firebase", "analytics", "measurement", "crashlytics")
            val realInventory = mutableSetOf<String>()

            fun extractClassDescriptors(file: File): Set<String> {
                val descriptors = mutableSetOf<String>()
                fun readJarStream(input: java.io.InputStream) {
                    val zip = java.util.zip.ZipInputStream(input)
                    var entry = zip.nextEntry
                    while (entry != null) {
                        if (entry.name.endsWith(".class") && !entry.isDirectory) {
                            descriptors.add("L" + entry.name.removeSuffix(".class") + ";")
                        }
                        entry = zip.nextEntry
                    }
                }
                if (file.name.endsWith(".jar")) {
                    file.inputStream().use { readJarStream(it) }
                } else if (file.name.endsWith(".aar")) {
                    java.util.zip.ZipFile(file).use { aarZip ->
                        aarZip.entries().asSequence().forEach { entry ->
                            if (entry.name == "classes.jar" || (entry.name.startsWith("libs/") && entry.name.endsWith(".jar"))) {
                                aarZip.getInputStream(entry).use { readJarStream(it) }
                            }
                        }
                    }
                }
                return descriptors
            }

            for (file in gmsArtifactFiles) {
                val descriptors = extractClassDescriptors(file)
                for (desc in descriptors) {
                    var hasBanned = false
                    for (banned in bannedTokens) {
                        if (desc.contains(banned)) {
                            hasBanned = true
                            if (banned != "firebase") {
                                throw GradleException("Banned token '$banned' found in resolved GMS class: $desc in ${file.name}")
                            }
                        }
                    }
                    if (!hasBanned) {
                        realInventory += desc
                    }
                }
            }

            fun classifyDescriptor(descriptor: String, inventory: Set<String>): String? {
                if (descriptor.contains("crashlytics")) {
                    return "Banned crashlytics descriptor found: $descriptor"
                }
                if (descriptor.startsWith("Lcom/google/android/gms/") ||
                    descriptor.startsWith("Lcom/garmin/") ||
                    descriptor.contains("firebase")
                ) {
                    for (banned in bannedTokens) {
                        if (descriptor.contains(banned)) {
                            return "Banned descriptor found: $descriptor (matches '$banned')"
                        }
                    }
                    if (descriptor !in inventory) {
                        return "Unapproved GMS/Firebase/Garmin descriptor found: $descriptor"
                    }
                }
                return null
            }

            // Self-test verifies fixture inventory behavior against required cases
            val fixtureInventory = setOf(
                "Lcom/google/android/gms/wearable/ChannelClient;",
                "Lcom/garmin/android/connectiq/ConnectIQ;",
            )
            check(classifyDescriptor("Lcom/google/android/gms/internal/measurement/zzfi;", fixtureInventory) != null) {
                "Self-test failed: Lcom/google/android/gms/internal/measurement/zzfi; was allowed"
            }
            check(classifyDescriptor("Lcom/google/android/gms/internal/firebase/Zz;", fixtureInventory) != null) {
                "Self-test failed: gms/internal/firebase descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/google/firebase/FirebaseApp;", fixtureInventory) != null) {
                "Self-test failed: FirebaseApp descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/google/android/gms/analytics/Tracker;", fixtureInventory) != null) {
                "Self-test failed: gms/analytics descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/google/android/gms/measurement/AppMeasurement;", fixtureInventory) != null) {
                "Self-test failed: gms/measurement descriptor was allowed"
            }
            check(classifyDescriptor("com/crashlytics/android/Crashlytics;", fixtureInventory) != null) {
                "Self-test failed: crashlytics descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/google/android/gms/maps/MapView;", fixtureInventory) != null) {
                "Self-test failed: maps descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/google/android/gms/common/api/NotInTheResolvedArtifact;", fixtureInventory) != null) {
                "Self-test failed: NotInTheResolvedArtifact was allowed"
            }
            check(classifyDescriptor("Lcom/garmin/android/analytics/Tracker;", fixtureInventory) != null) {
                "Self-test failed: garmin/analytics descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/garmin/android/connectiq/NotInTheResolvedArtifact;", fixtureInventory) != null) {
                "Self-test failed: unapproved garmin descriptor was allowed"
            }
            check(classifyDescriptor("Lcom/google/android/gms/wearable/ChannelClient;", fixtureInventory) == null) {
                "Self-test failed: ChannelClient in fixture was rejected"
            }
            check(classifyDescriptor("Lcom/garmin/android/connectiq/ConnectIQ;", fixtureInventory) == null) {
                "Self-test failed: ConnectIQ in fixture was rejected"
            }

            check(realInventory.isNotEmpty()) {
                "Resolved GMS real inventory was empty"
            }
            check(realInventory.contains("Lcom/google/android/gms/wearable/ChannelClient;")) {
                "Resolved GMS real inventory did not contain Lcom/google/android/gms/wearable/ChannelClient;"
            }

            // The banned-descriptor scan above identifies third-party code by package, so R8 must
            // leave every package name as it was. A class moved to another package could carry a
            // banned SDK past the scan under a name nobody would recognise.
            val mapping = layout.buildDirectory.file("outputs/mapping/realRelease/mapping.txt").get().asFile
            if (!mapping.exists()) {
                throw GradleException("R8 mapping not found at ${mapping.relativeTo(rootProject.projectDir)}: the release build is expected to run R8")
            }
            val reverseMapping = mutableMapOf<String, String>()
            var mappedClasses = 0
            val moved = mutableListOf<String>()
            mapping.forEachLine { line ->
                if (line.startsWith("#") || line.startsWith(" ") || !line.contains(" -> ")) return@forEachLine
                val (original, output) = line.trimEnd().removeSuffix(":").split(" -> ", limit = 2)
                if (output.startsWith("R8\$\$REMOVED\$\$CLASS\$\$")) return@forEachLine
                mappedClasses++
                if (original.substringBeforeLast('.', "") != output.substringBeforeLast('.', "")) {
                    moved += "$original -> $output"
                }
                val origDesc = "L" + original.replace('.', '/') + ";"
                val outDesc = "L" + output.replace('.', '/') + ";"
                reverseMapping[outDesc] = origDesc
            }
            if (mappedClasses == 0) {
                throw GradleException("R8 mapping ${mapping.name} lists no classes")
            }
            if (moved.isNotEmpty()) {
                throw GradleException(
                    "R8 moved ${moved.size} classes out of their packages; the dex scan needs package names kept:\n" +
                        moved.take(10).joinToString("\n"),
                )
            }
            println("R8 kept the package of all $mappedClasses mapped classes")

            val gmsDescriptors = classDescriptors.filter {
                it.startsWith("Lcom/google/android/gms/") || it.contains("firebase")
            }
            check(gmsDescriptors.isNotEmpty()) {
                "Expected GMS descriptors in realRelease dex"
            }

            val violations = mutableListOf<String>()
            for (descriptor in classDescriptors) {
                val unminified = reverseMapping[descriptor] ?: descriptor
                val target = if (unminified.contains("\$\$ExternalSynthetic")) {
                    unminified.substringBefore("\$\$ExternalSynthetic") + ";"
                } else {
                    unminified
                }
                classifyDescriptor(target, realInventory)?.let { violations += it }
                if (descriptor != target) {
                    for (banned in bannedTokens) {
                        if (descriptor.contains(banned)) {
                            violations += "Banned descriptor found in dex: $descriptor (matches '$banned')"
                        }
                    }
                }
            }
            if (violations.isNotEmpty()) {
                throw GradleException("Dex purity check failed:\n${violations.joinToString("\n")}")
            }

            val hasConnector = classDescriptors.any { it.startsWith("Lorg/unifiedpush/android/connector/") }
            if (!hasConnector) {
                throw GradleException("Expected UnifiedPush connector classes (Lorg/unifiedpush/android/connector/) not found in dex")
            }
        }
    }
}

fun Project.registerNoPushGatewayCheck() {
    tasks.register("checkNoPushGateway") {
        group = "verification"
        description = "Ensures no EmbeddedDistributorReceiver subclass or custom/exported REGISTER receivers exist."
        dependsOn("processRealReleaseManifest")
        doLast {
            val scanDirs = listOf(
                projectDir.resolve("src"),
                rootProject.projectDir.resolve("apps/observer-scaffold/src"),
            )
            scanDirs.filter { it.exists() }.forEach { dir ->
                dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.forEach { file ->
                    val text = file.readText()
                    if (text.contains("EmbeddedDistributorReceiver")) {
                        throw GradleException("Found EmbeddedDistributorReceiver subclass / reference in ${file.relativeTo(rootProject.projectDir)}")
                    }
                }
            }

            val manifest = layout.buildDirectory
                .file("intermediates/merged_manifests/realRelease/processRealReleaseManifest/AndroidManifest.xml")
                .get()
                .asFile
            if (!manifest.exists()) {
                throw GradleException("Merged manifest not found: ${manifest.relativeTo(rootProject.projectDir)}")
            }

            val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(manifest)
            doc.documentElement.normalize()

            val receiverNodes = doc.getElementsByTagName("receiver")
            for (i in 0 until receiverNodes.length) {
                val el = receiverNodes.item(i) as? org.w3c.dom.Element ?: continue
                val name = el.getAttribute("android:name").ifEmpty { el.getAttribute("name") }
                val actions = mutableListOf<String>()
                val actionNodes = el.getElementsByTagName("action")
                for (j in 0 until actionNodes.length) {
                    val actionEl = actionNodes.item(j) as? org.w3c.dom.Element ?: continue
                    actions += actionEl.getAttribute("android:name").ifEmpty { actionEl.getAttribute("name") }
                }
                if ("org.unifiedpush.android.distributor.REGISTER" in actions) {
                    val exported = el.getAttribute("android:exported").ifEmpty { el.getAttribute("exported") }
                    if (exported == "true" || name.startsWith("app.solstone.")) {
                        throw GradleException("Forbidden push gateway receiver declared: $name (exported=$exported, actions=$actions)")
                    }
                }
            }
        }
    }
}

project(":apps:phone") {
    registerMicrophoneManifestCheck(
        coarseLocationOnly = true,
        declaredTypesSource = file("src/main/kotlin/app/solstone/observer/phone/PhoneSpec.kt"),
        declaredTypesToken = "PHONE_DECLARED_CAPTURE_FOREGROUND_TYPES",
        // Captures nothing. It lets a refused start enter the foreground with no permission held.
        otherTypes = setOf("shortService"),
    )
    registerLauncherHomeManifestCheck(requireHome = false)
    registerAppLinksManifestCheck()
    registerReleaseAppLinksManifestCheck()
    registerPhoneLauncherCountManifestCheck()
    registerPhoneShellExportManifestCheck()
    registerOnBackInvokedCallbackManifestCheck()
    registerRealReleasePushManifestCheck()
    registerRealReleasePushDexCheck()
    registerNoPushGatewayCheck()
    registerAndroidApiSurfaceCheck()
}

project(":apps:glasses") {
    registerMicrophoneManifestCheck(
        requireLocation = false,
        declaredTypesSource = file("src/main/kotlin/app/solstone/observer/glasses/GlassesDeclaredCaptureForegroundTypes.kt"),
        declaredTypesToken = "GLASSES_DECLARED_CAPTURE_FOREGROUND_TYPES",
    )
    registerLauncherHomeManifestCheck(requireHome = true)
}

project(":apps:validation-rogbid") {
    tasks.configureEach {
        if (name.startsWith("lint")) {
            enabled = false
        }
    }
}
