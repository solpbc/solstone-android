// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.i18n

import java.util.Locale

private val HANT_REGIONS = setOf("TW", "HK", "MO")

private fun isChineseLanguage(locale: Locale): Boolean =
    locale.language.equals("zh", ignoreCase = true)

private fun isBareZh(locale: Locale): Boolean =
    isChineseLanguage(locale) && locale.script.isEmpty() && locale.country.isEmpty()

/**
 * Maximize the script of a Chinese locale tag, mirroring
 * `solstone-journal/core/crates/solstone-core-journal-app/src/i18n.rs`.
 * Explicit script wins; otherwise TW/HK/MO -> "Hant", CN/SG/bare/default -> "Hans".
 */
internal fun maximizedChineseScript(locale: Locale): String {
    val script = locale.script
    if (script.isNotEmpty()) {
        return script.lowercase(Locale.ROOT).replaceFirstChar { it.uppercaseChar() }
    }
    val region = locale.country.uppercase(Locale.ROOT)
    return if (region in HANT_REGIONS) "Hant" else "Hans"
}

/**
 * Drop bare `zh` fallback entries that appear after any non-Simplified Chinese
 * locale (such as `zh-TW`, `zh-HK`, `zh-MO`, `zh-Hant`, `zh-Hant-CN`, `zh-Latn`).
 *
 * Mirrors `filter_bare_zh_after_non_hans` in `solstone-core-journal-app/src/i18n.rs`:
 * Android and browsers frequently append a bare `zh` fallback after `zh-TW`, which
 * otherwise matches `values-b+zh+Hans` and shows Simplified Chinese to Traditional
 * Chinese readers.
 */
fun filterBareZhAfterNonHans(locales: List<Locale>): List<Locale> {
    var blockBareZh = false
    val out = ArrayList<Locale>(locales.size)
    for (locale in locales) {
        if (!isChineseLanguage(locale)) {
            out.add(locale)
            continue
        }
        if (isBareZh(locale) && blockBareZh) {
            continue
        }
        if (maximizedChineseScript(locale) != "Hans") {
            blockBareZh = true
        }
        out.add(locale)
    }
    return out
}

/**
 * Sanitize an Android `LocaleList` before resource lookup against catalogs that
 * ship `values-b+zh+Hans` without `values-b+zh+Hant`.
 *
 * 1. Drops bare `zh` when any non-Hans Chinese locale (`zh-TW`, `zh-HK`, `zh-MO`,
 *    `zh-Hant*`, `zh-Latn*`) is present in [locales]. Android's
 *    `ResourcesImpl.updateConfiguration()` runs
 *    `locales.getFirstMatchWithEnglishSupported(availableLocales)` and prepends
 *    the matched locale via `new LocaleList(bestLocale, locales)`, which reorders
 *    `[zh-TW, zh, en-US]` into `[zh, zh-TW, en-US]` before app code reads
 *    `resources.configuration.locales`. Because Android Settings emits scripted
 *    or regioned Chinese tags (`zh-Hans-CN`, `zh-Hant-TW`, etc.) and bare `zh`
 *    appears alongside a non-Hans Chinese tag as a synthesized fallback, bare
 *    `zh` is stripped whenever a non-Hans Chinese locale coexists in the list
 *    (explicit Simplified Chinese tags like `zh-CN` or `zh-Hans-TW` remain
 *    intact).
 * 2. When [supportsTraditionalChinese] is `false`, drops non-Hans Chinese locales
 *    (`zh-TW`, `zh-HK`, `zh-MO`, `zh-Hant`, `zh-Hant-CN`, `zh-Latn`) so Android's
 *    `AssetManager` cannot distance-match them onto `values-b+zh+Hans` or stop
 *    before a later supported locale such as `de` or `en-US`.
 * 3. Deduplicates preserving first-occurrence order (`LocaleList` throws
 *    `IllegalArgumentException` on duplicates) and guarantees a non-empty result
 *    (falling back to [Locale.US]).
 */
fun sanitizeLocalesForAndroidCatalog(
    locales: List<Locale>,
    supportsTraditionalChinese: Boolean = false,
): List<Locale> {
    val hasNonHansChinese = locales.any { locale ->
        isChineseLanguage(locale) && maximizedChineseScript(locale) != "Hans"
    }
    val filtered = if (hasNonHansChinese) {
        locales.filterNot(::isBareZh)
    } else {
        locales
    }
    val selected = if (supportsTraditionalChinese) {
        filtered
    } else {
        filtered.filter { locale ->
            !isChineseLanguage(locale) || maximizedChineseScript(locale) == "Hans"
        }
    }
    val deduped = selected.distinct()
    return deduped.ifEmpty { listOf(Locale.US) }
}
