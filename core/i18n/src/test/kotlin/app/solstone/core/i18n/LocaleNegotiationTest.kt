// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class LocaleNegotiationTest {
    private fun tags(vararg values: String): List<Locale> =
        values.map(Locale::forLanguageTag)

    @Test
    fun filterBareZhMatchesJournalContractMatrix() {
        // Mirrors all 11 cases in solstone-core-journal-app/src/i18n.rs:170-194
        // 1. zh-TW, zh, en-US -> keeps zh-TW (for Hant catalogs), drops bare zh
        assertEquals(
            tags("zh-TW", "en-US"),
            filterBareZhAfterNonHans(tags("zh-TW", "zh", "en-US")),
        )
        // 2. zh-HK, zh-TW, zh, en-US -> drops bare zh
        assertEquals(
            tags("zh-HK", "zh-TW", "en-US"),
            filterBareZhAfterNonHans(tags("zh-HK", "zh-TW", "zh", "en-US")),
        )
        // 3. zh-Hant, zh, de -> drops bare zh
        assertEquals(
            tags("zh-Hant", "de"),
            filterBareZhAfterNonHans(tags("zh-Hant", "zh", "de")),
        )
        // 4. zh-Hant-CN, zh, en-US -> explicit Hant wins over CN; drops bare zh
        assertEquals(
            tags("zh-Hant-CN", "en-US"),
            filterBareZhAfterNonHans(tags("zh-Hant-CN", "zh", "en-US")),
        )
        // 5. zh-Latn, zh, en-US -> non-Hans script blocks bare zh
        assertEquals(
            tags("zh-Latn", "en-US"),
            filterBareZhAfterNonHans(tags("zh-Latn", "zh", "en-US")),
        )
        // 6. zh-TW, zh-CN -> explicit Hans survives after Hant
        assertEquals(
            tags("zh-TW", "zh-CN"),
            filterBareZhAfterNonHans(tags("zh-TW", "zh-CN")),
        )
        // 7. zh-CN, zh, en-US -> Hans does not block bare zh
        assertEquals(
            tags("zh-CN", "zh", "en-US"),
            filterBareZhAfterNonHans(tags("zh-CN", "zh", "en-US")),
        )
        // 8. zh-Hans-TW, zh, en-US -> explicit Hans wins over TW
        assertEquals(
            tags("zh-Hans-TW", "zh", "en-US"),
            filterBareZhAfterNonHans(tags("zh-Hans-TW", "zh", "en-US")),
        )
        // 9. zh, en-US -> bare zh without prior non-Hans stays
        assertEquals(
            tags("zh", "en-US"),
            filterBareZhAfterNonHans(tags("zh", "en-US")),
        )
        // 10. zh-SG, zh -> Singapore maximizes to Hans
        assertEquals(
            tags("zh-SG", "zh"),
            filterBareZhAfterNonHans(tags("zh-SG", "zh")),
        )
        // 11. zh-MO, zh, fr -> Macau maximizes to Hant; drops bare zh
        assertEquals(
            tags("zh-MO", "fr"),
            filterBareZhAfterNonHans(tags("zh-MO", "zh", "fr")),
        )
    }

    @Test
    fun sanitizeLocalesDropsNonHansForAndroidCatalogWithoutHant() {
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-TW")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-TW", "zh")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-Hant-TW", "zh")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-TW", "zh", "en-US")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-HK", "zh-TW", "zh", "en-US")))
        assertEquals(tags("de"), sanitizeLocalesForAndroidCatalog(tags("zh-Hant", "zh", "de")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-Hant-CN", "zh", "en-US")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-Latn", "zh", "en-US")))
        assertEquals(tags("fr"), sanitizeLocalesForAndroidCatalog(tags("zh-MO", "zh", "fr")))

        // Simplified Chinese cases stay intact
        assertEquals(tags("zh-CN"), sanitizeLocalesForAndroidCatalog(tags("zh-TW", "zh-CN")))
        assertEquals(tags("zh-CN"), sanitizeLocalesForAndroidCatalog(tags("zh-CN", "zh-TW")))
        assertEquals(tags("zh-CN"), sanitizeLocalesForAndroidCatalog(tags("zh-CN", "zh", "zh-TW")))
        assertEquals(tags("zh-CN", "zh", "en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-CN", "zh", "en-US")))
        assertEquals(tags("zh-Hans-TW", "zh", "en-US"), sanitizeLocalesForAndroidCatalog(tags("zh-Hans-TW", "zh", "en-US")))
        assertEquals(tags("zh", "en-US"), sanitizeLocalesForAndroidCatalog(tags("zh", "en-US")))
        assertEquals(tags("zh-SG", "zh"), sanitizeLocalesForAndroidCatalog(tags("zh-SG", "zh")))

        // Android ResourcesImpl.updateConfiguration() reorders [zh-TW, zh, ...] to [zh, zh-TW, ...]
        // via new LocaleList(bestLocale, locales) when the APK ships values-b+zh+Hans without Hant.
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh", "zh-TW")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh", "zh-TW", "en-US")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh", "zh-HK", "zh-TW", "en-US")))
        assertEquals(tags("de"), sanitizeLocalesForAndroidCatalog(tags("zh", "zh-Hant", "de")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh", "zh-Hant-CN", "en-US")))
        assertEquals(tags("en-US"), sanitizeLocalesForAndroidCatalog(tags("zh", "zh-Latn", "en-US")))
        assertEquals(
            tags("en-US"),
            sanitizeLocalesForAndroidCatalog(tags("zh-u-fw-mon", "zh-TW-u-fw-mon", "en-US")),
        )
        assertEquals(
            tags("en-US", "zh-CN"),
            sanitizeLocalesForAndroidCatalog(tags("zh", "zh-TW", "en-US", "zh-CN")),
        )
    }

    @Test
    fun sanitizeLocalesHandlesEdgeCasesAndAndroid14RegionalExtensions() {
        // Empty -> en-US
        assertEquals(listOf(Locale.US), sanitizeLocalesForAndroidCatalog(emptyList()))

        // Duplicates -> deduplicated preserving order (LocaleList forbids duplicates)
        assertEquals(
            tags("en-US"),
            sanitizeLocalesForAndroidCatalog(tags("zh-TW", "en-US", "en-US")),
        )
        assertEquals(
            tags("de", "en-US"),
            sanitizeLocalesForAndroidCatalog(tags("de", "en-US", "de")),
        )

        // Android 14+ Unicode regional preference extensions (-u-fw-mon)
        assertEquals(
            tags("en-US"),
            sanitizeLocalesForAndroidCatalog(tags("zh-TW-u-fw-mon", "zh-u-fw-mon", "en-US")),
        )
        assertEquals(
            tags("zh-CN-u-fw-mon", "zh-u-fw-mon", "en-US"),
            sanitizeLocalesForAndroidCatalog(tags("zh-CN-u-fw-mon", "zh-u-fw-mon", "en-US")),
        )

        // Legacy Locale("zh", "TW") constructor
        @Suppress("DEPRECATION")
        val legacyTw = Locale("zh", "TW")
        assertEquals(
            listOf(Locale.US),
            sanitizeLocalesForAndroidCatalog(listOf(legacyTw, Locale.forLanguageTag("zh"))),
        )

        // Pseudolocale en-XA passes through untouched
        assertEquals(
            tags("en-XA"),
            sanitizeLocalesForAndroidCatalog(tags("en-XA")),
        )

        // When Traditional Chinese is supported, zh-TW survives while bare zh is still dropped
        assertEquals(
            tags("zh-TW", "en-US"),
            sanitizeLocalesForAndroidCatalog(
                tags("zh-TW", "zh", "en-US"),
                supportsTraditionalChinese = true,
            ),
        )
    }
}
