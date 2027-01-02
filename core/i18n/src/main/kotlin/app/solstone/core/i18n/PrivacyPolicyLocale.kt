// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2027 sol pbc
package app.solstone.core.i18n

import java.util.Locale

const val PRIVACY_POLICY_BASE_URL = "https://solpbc.org/privacy"

/**
 * Non-English locales whose privacy policy is published at `https://solpbc.org/<slug>/privacy`.
 * Add a locale only after `https://solpbc.org/<slug>/privacy` serves that `Content-Language`.
 */
val PRIVACY_POLICY_LOCALES: Set<String> = linkedSetOf(
    "de",
    "es-419",
    "fr",
    "hi",
    "id",
    "it",
    "ja",
    "ko",
    "my",
    "pt-BR",
    "te",
    "th",
    "zh-Hans",
)

private val PRIVACY_SLUG_BY_TAG: Map<String, String> =
    PRIVACY_POLICY_LOCALES.associate { tag ->
        tag.lowercase(Locale.ROOT) to tag.lowercase(Locale.ROOT)
    }

/**
 * Lowercase path slug for the published translated privacy policy matching [locale],
 * or `null` when English or an unpublished language should open the bare `/privacy` URL.
 */
fun privacyPolicySlug(locale: Locale = phoneLocale()): String? {
    val tag = locale.toLanguageTag().trim()
    if (tag.isEmpty() || tag.equals("und", ignoreCase = true)) return null
    PRIVACY_SLUG_BY_TAG[tag.lowercase(Locale.ROOT)]?.let { return it }

    val rawLang = locale.language.lowercase(Locale.ROOT)
    val lang = if (rawLang == "in") "id" else rawLang
    return when (lang) {
        "zh" -> if (maximizedChineseScript(locale) == "Hans") PRIVACY_SLUG_BY_TAG["zh-hans"] else null
        "es" -> PRIVACY_SLUG_BY_TAG["es-419"]
        "pt" -> PRIVACY_SLUG_BY_TAG["pt-br"]
        else -> PRIVACY_SLUG_BY_TAG[lang]
    }
}

/**
 * Privacy policy URL to open for [locale]: localized `https://solpbc.org/<slug>/privacy`
 * when a translated policy is published, or bare `https://solpbc.org/privacy` otherwise.
 */
fun privacyPolicyUrl(locale: Locale = phoneLocale()): String {
    val slug = privacyPolicySlug(locale)
    return if (slug != null) "https://solpbc.org/$slug/privacy" else PRIVACY_POLICY_BASE_URL
}

/**
 * Whether to show the one-line notice saying the privacy policy is in English.
 *
 * Shown only for non-English locales that do not yet have a published translated policy
 * (and for the `en-XA` pseudo-locale). Hidden for all English locales, undetermined locales,
 * and every locale in [PRIVACY_POLICY_LOCALES].
 */
fun shouldShowEnglishPrivacyNotice(locale: Locale = phoneLocale()): Boolean {
    val tag = journalLocaleHeaderValue(locale) ?: return false
    if (tag.equals("und", ignoreCase = true)) return false
    if (locale.language.equals("en", ignoreCase = true) && !locale.country.equals("XA", ignoreCase = true)) {
        return false
    }
    return privacyPolicySlug(locale) == null
}
