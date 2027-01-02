// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2027 sol pbc
package app.solstone.core.i18n

import java.io.File
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PrivacyPolicyLocaleTest {
    private fun shippedPhoneLocales(): List<String> {
        var root = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (!File(root, "i18n/generated/phone-locales.json").isFile) {
            root = root.parentFile ?: error("could not locate i18n/generated/phone-locales.json")
        }
        val text = File(root, "i18n/generated/phone-locales.json").readText(Charsets.UTF_8)
        val locales = Regex("\"([^\"]+)\"").findAll(text).map { it.groupValues[1] }.toList()
        assertTrue(locales.isNotEmpty(), "expected shipped phone locales")
        return locales
    }

    @Test
    fun publishedLocalesOpenLowercaseLocalizedPolicyWithoutNotice() {
        val shipped = shippedPhoneLocales().toSet()
        for (tag in PRIVACY_POLICY_LOCALES) {
            assertTrue(tag in shipped, "published privacy locale $tag must be in phone-locales.json")
            val locale = Locale.forLanguageTag(tag)
            assertFalse(locale.language.equals("en", ignoreCase = true), "English stays out of PRIVACY_POLICY_LOCALES")
            val expectedSlug = tag.lowercase(Locale.ROOT)
            assertEquals(expectedSlug, privacyPolicySlug(locale), tag)
            assertEquals("https://solpbc.org/$expectedSlug/privacy", privacyPolicyUrl(locale), tag)
            assertFalse(shouldShowEnglishPrivacyNotice(locale), "$tag has a published policy")
        }
        assertEquals("https://solpbc.org/pt-br/privacy", privacyPolicyUrl(Locale.forLanguageTag("pt-BR")))
        assertEquals("https://solpbc.org/zh-hans/privacy", privacyPolicyUrl(Locale.forLanguageTag("zh-Hans")))
        assertEquals("https://solpbc.org/es-419/privacy", privacyPolicyUrl(Locale.forLanguageTag("es-419")))
        assertEquals("https://solpbc.org/te/privacy", privacyPolicyUrl(Locale.forLanguageTag("te")))
    }

    @Test
    fun unpublishedShippedLocalesAndSentinelKeepBareUrlAndShowNotice() {
        val shipped = shippedPhoneLocales()
        val unpublished = shipped.filter { it != "en-US" && it !in PRIVACY_POLICY_LOCALES }
        for (tag in unpublished + listOf("qaa", "en-XA")) {
            val locale = Locale.forLanguageTag(tag)
            assertNull(privacyPolicySlug(locale), tag)
            assertEquals(PRIVACY_POLICY_BASE_URL, privacyPolicyUrl(locale), tag)
            assertTrue(shouldShowEnglishPrivacyNotice(locale), "$tag has no published policy")
        }
    }

    @Test
    fun englishAndUndeterminedLocalesKeepBareUrlWithoutNotice() {
        val locales = listOf(
            Locale.US,
            Locale.ENGLISH,
            Locale.UK,
            Locale.forLanguageTag("en-US"),
            Locale.forLanguageTag("en-GB"),
            Locale.forLanguageTag("en-AU"),
            Locale.ROOT,
            Locale.forLanguageTag("und"),
        )
        for (locale in locales) {
            assertNull(privacyPolicySlug(locale), locale.toLanguageTag())
            assertEquals(PRIVACY_POLICY_BASE_URL, privacyPolicyUrl(locale), locale.toLanguageTag())
            assertFalse(shouldShowEnglishPrivacyNotice(locale), locale.toLanguageTag())
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun regionalAndLegacyTagsFollowAppAndSiteResolution() {
        assertEquals("id", privacyPolicySlug(Locale("in")))
        assertEquals("id", privacyPolicySlug(Locale("in", "ID")))
        assertEquals("https://solpbc.org/id/privacy", privacyPolicyUrl(Locale("in", "ID")))
        assertFalse(shouldShowEnglishPrivacyNotice(Locale("in", "ID")))

        assertEquals("de", privacyPolicySlug(Locale.GERMANY))
        assertEquals("fr", privacyPolicySlug(Locale.FRANCE))
        assertEquals("te", privacyPolicySlug(Locale.forLanguageTag("te-IN")))
        assertEquals("es-419", privacyPolicySlug(Locale.forLanguageTag("es-MX")))
        assertEquals("es-419", privacyPolicySlug(Locale.forLanguageTag("es-ES")))
        assertEquals("pt-br", privacyPolicySlug(Locale.forLanguageTag("pt-PT")))
        assertEquals("zh-hans", privacyPolicySlug(Locale.forLanguageTag("zh-CN")))
        assertEquals("zh-hans", privacyPolicySlug(Locale.forLanguageTag("zh-Hans-CN")))
        assertEquals("zh-hans", privacyPolicySlug(Locale.forLanguageTag("zh")))

        for (tag in listOf("zh-TW", "zh-HK", "zh-MO", "zh-Hant", "zh-Hant-CN", "zh-Latn")) {
            val locale = Locale.forLanguageTag(tag)
            assertNull(privacyPolicySlug(locale), tag)
            assertEquals(PRIVACY_POLICY_BASE_URL, privacyPolicyUrl(locale), tag)
            assertTrue(shouldShowEnglishPrivacyNotice(locale), tag)
        }
    }
}
