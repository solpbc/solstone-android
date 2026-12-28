// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.phone

import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.PhoneTextReader
import app.solstone.core.i18n.journalLocaleHeaderValue
import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.phoneText
import app.solstone.core.push.PushRenderCall
import app.solstone.core.push.parsePushCatalog
import app.solstone.observer.formfactor.phone.WatchSourcePageModel
import app.solstone.observer.formfactor.shared.AndroidPhoneText
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class PhoneCatalogNativeTest {
    private val app = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun unsupportedLocaleUsesSourcePluralRulesAndAnEnumDefault() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        try {
            val bnBd = Locale.forLanguageTag("bn-BD")
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
                setLocales(LocaleList(bnBd, Locale.US))
            })
            AndroidPhoneText(context).install()
            // bn-BD is unpackaged and selects one for zero; fallback English must still use its other category.
            assertEquals("0 photos", phoneText("android.intake.photos", "count" to 0))
            assertEquals("1 photo", phoneText("android.intake.photos", "count" to 1))
            assertEquals("2 photos", phoneText("android.intake.photos", "count" to 2))
            assertEquals("through a relay", phoneText("android.phone.source.route.fixed", "route" to null))
            assertEquals("through a relay", phoneText("android.phone.source.route.fixed"))
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
        }
    }

    @Test fun earlyPlaceholdersAreReboundAfterContextAttachment() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        try {
            PhoneText.reader = PhoneTextReader { _, _, _, _ -> "early placeholder" }
            val early = PhoneApplication()
            assertEquals("early placeholder", early.intakeModel().stateWord)
            PhoneText.reader = savedReader
            val attach = PhoneApplication::class.java.getDeclaredMethod("attachBaseContext", android.content.Context::class.java)
            attach.isAccessible = true
            attach.invoke(early, app)
            assertEquals(phoneText("android.phone.status.unavailable"), early.intakeModel().stateWord)
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
        }
    }

    @Test fun aWatchDateBeforeTodayReadsInTheOrderOfTheLanguage() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        val savedPattern = PhoneText.monthDayPattern
        try {
            val contact = java.time.Instant.parse("2026-12-22T12:00:00Z").toEpochMilli()
            fun read(locale: Locale): String {
                AndroidPhoneText(app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(locale) })).install()
                return WatchSourcePageModel.formatLastContactShort(contact, contact + 3 * 86_400_000L)
            }
            assertEquals("Dec 22", read(Locale.US))
            assertTrue(read(Locale.GERMAN).startsWith("22"))
            assertEquals("12月22日", read(Locale.forLanguageTag("zh-Hans")))
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
            PhoneText.monthDayPattern = savedPattern
        }
    }

    @Test fun completeLicensesSurviveAndroidPackaging() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        try {
            val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale.US) })
            AndroidPhoneText(context).install()
            // Golden hashes of the original bundled license bytes, before catalog migration.
            for ((id, hash) in mapOf(
                "android.legal.license.agpl.exact" to "8486a10c4393cee1c25392769ddd3b2d6c242d6ec7928e1414efff7dfb2f07ef",
                "android.legal.license.ofl" to "1d361a8f8e8ce6e68457dcd93fb56e162e6baa3bbb7e7573a290d44399f6b57e",
                "android.legal.license.lucide" to "653ad2fe1f4492cd4d0f0b1d3961d669b5723f50368e1db0a11ef5cabbe54c05",
            )) {
                val bytes = phoneText(id).toByteArray(Charsets.UTF_8)
                val actual = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                assertEquals(id, hash, actual)
            }
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
        }
    }

    @Test fun pushFallbackUsesSourceQuantityRulesAndHandlesMissingSelector() {
        val catalog = parsePushCatalog(app.assets.open("ir.json").bufferedReader().use { it.readText() })
        val context = app.createConfigurationContext(Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("bn-BD")) })
        val renderer = PushPresentationRenderer(context, catalog)
        assertEquals("\u20680\u2069 items are ready.", renderer.render(PushRenderCall("push.proof.count", true, 0, null, "ungrouped")))
        val presentation = mapOf("body" to mapOf("v" to java.math.BigDecimal.ONE, "catalog_epoch" to java.math.BigDecimal.ONE,
            "code" to "push.proof.state", "fallback_en" to "fallback", "args" to emptyMap<String, Any>()))
        assertEquals("fallback", renderer.renderPresentation("title", "body", presentation).second)
    }

    @Test fun traditionalChineseWithBareZhFallbackDoesNotResolveToSimplifiedChinese() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        try {
            val enContext = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.US) },
            )
            AndroidPhoneText(enContext).install()
            val enStatus = phoneText("android.phone.status.unavailable")
            val deContext = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.GERMAN) },
            )
            AndroidPhoneText(deContext).install()
            val deStatus = phoneText("android.phone.status.unavailable")
            val zhHansContext = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("zh-Hans")) },
            )
            AndroidPhoneText(zhHansContext).install()
            val zhHansStatus = phoneText("android.phone.status.unavailable")
            assertNotEquals(enStatus, zhHansStatus)
            assertNotEquals(deStatus, zhHansStatus)

            // Non-Hans Chinese + bare zh fallbacks must fall through to English (or next supported language), NEVER zh-Hans.
            for (tagList in listOf(
                "zh-TW",
                "zh-TW,zh",
                "zh-TW,zh,en-US",
                "zh-HK,zh-TW,zh,en-US",
                "zh-Hant-CN,zh,en-US",
                "zh-Latn,zh,en-US",
                "zh-TW-u-fw-mon,zh-u-fw-mon,en-US",
                "zh-TW,zh,en-US,zh-CN",
            )) {
                val ctx = app.createConfigurationContext(
                    Configuration(app.resources.configuration).apply {
                        setLocales(LocaleList.forLanguageTags(tagList))
                    },
                )
                AndroidPhoneText(ctx).install()
                assertEquals("tagList=$tagList copy", enStatus, phoneText("android.phone.status.unavailable"))
                assertNull("tagList=$tagList X-Solstone-Locale", journalLocaleHeaderValue(phoneLocale()))
            }

            // zh-Hant,zh,de -> German, not zh-Hans.
            run {
                val ctx = app.createConfigurationContext(
                    Configuration(app.resources.configuration).apply {
                        setLocales(LocaleList.forLanguageTags("zh-Hant,zh,de"))
                    },
                )
                AndroidPhoneText(ctx).install()
                assertEquals(deStatus, phoneText("android.phone.status.unavailable"))
                assertEquals("de", journalLocaleHeaderValue(phoneLocale()))
            }

            // Explicit Simplified Chinese still resolves to zh-Hans.
            for (tagList in listOf(
                "zh-TW,zh-CN",
                "zh-CN,zh,en-US",
                "zh-Hans-TW,zh,en-US",
                "zh,en-US",
            )) {
                val ctx = app.createConfigurationContext(
                    Configuration(app.resources.configuration).apply {
                        setLocales(LocaleList.forLanguageTags(tagList))
                    },
                )
                AndroidPhoneText(ctx).install()
                assertEquals("tagList=$tagList copy", zhHansStatus, phoneText("android.phone.status.unavailable"))
                assertEquals("tagList=$tagList X-Solstone-Locale", "zh-Hans", journalLocaleHeaderValue(phoneLocale()))
            }
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
        }
    }
}
