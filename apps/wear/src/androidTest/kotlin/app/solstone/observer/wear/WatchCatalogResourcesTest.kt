// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class WatchCatalogResourcesTest {
    @Test fun nativeResourcesMatchTheEnglishReaderAndFallbackOnUnsupportedLanguages() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (locale in listOf("en-US", "en-GB", "nl-NL", "ar-EG")) {
            val config = Configuration(context.resources.configuration)
            config.setLocales(LocaleList.forLanguageTags(locale))
            val copy = AndroidWatchCopy(context.createConfigurationContext(config).resources)
            for (message in WatchMessage.entries) {
                val quantity = context.resources.getResourceTypeName(message.resource) == "plurals"
                val args = arguments(message)
                if (quantity) for (n in listOf(0,1,2,5)) {
                    assertEquals("$locale/$message/$n", EnglishWatchCopy.quantity(message,n,n.toString()), copy.quantity(message,n,n.toString()))
                } else {
                    assertEquals("$locale/$message", EnglishWatchCopy.text(message,*args), copy.text(message,*args))
                }
            }
        }
    }

    @Test fun optionalFailureReasonsStayHandled() {
        val copy = AndroidWatchCopy.from(InstrumentationRegistry.getInstrumentation().targetContext)
        for (state in app.solstone.core.watch.courier.WatchSessionState.entries) {
            assertTrue(WatchSessionCopy.label(app.solstone.core.watch.courier.WatchSessionReduction(state),copy).isNotBlank())
        }
    }

    @Test fun sunZonePointsClasspathResourceLoadsOnAndroidRuntime() {
        val denver = app.solstone.core.watch.courier.SunZonePointLookup.lookupLatLon("America/Denver")
        assertNotNull("sun-zone-points.json must load from packaged APK classpath", denver)
        assertEquals(39.74, denver!![0], 0.001)
        assertEquals(-104.98, denver[1], 0.001)
    }

    @Test fun traditionalChineseWithBareZhFallbackResolvesEnglishAndExplicitHansResolvesChinese() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        for (tagList in listOf(
            "zh-TW",
            "zh-TW,zh",
            "zh-TW,zh,en-US",
            "zh-HK,zh-TW,zh,en-US",
            "zh-Hant-CN,zh,en-US",
            "zh-Latn,zh,en-US",
            "zh-TW-u-fw-mon,zh-u-fw-mon,en-US",
        )) {
            val cfg = Configuration(context.resources.configuration)
            cfg.setLocales(LocaleList.forLanguageTags(tagList))
            val copy = AndroidWatchCopy.from(context.createConfigurationContext(cfg))
            for (msg in listOf(WatchMessage.OPEN, WatchMessage.START_A_SESSION, WatchMessage.STARTING, WatchMessage.COMPLICATION_SPOKEN)) {
                assertEquals("$tagList/$msg", EnglishWatchCopy.text(msg), copy.text(msg))
            }
        }

        // Resolve zh-Hans copy dynamically from a zh-Hans Configuration context (no hardcoded copy literals).
        val zhHansCfg = Configuration(context.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("zh-Hans"))
        }
        val zhHansCopy = AndroidWatchCopy.from(context.createConfigurationContext(zhHansCfg))
        val zhHansOpen = zhHansCopy.text(WatchMessage.OPEN)
        val zhHansStarting = zhHansCopy.text(WatchMessage.STARTING)
        assertNotEquals(EnglishWatchCopy.text(WatchMessage.OPEN), zhHansOpen)
        assertNotEquals(EnglishWatchCopy.text(WatchMessage.STARTING), zhHansStarting)

        // Negative twin: explicit Simplified Chinese still resolves to values-b+zh+Hans.
        for (tagList in listOf("zh-TW,zh-CN", "zh-CN,zh,en-US", "zh-Hans-TW,zh,en-US", "zh,en-US")) {
            val cfg = Configuration(context.resources.configuration)
            cfg.setLocales(LocaleList.forLanguageTags(tagList))
            val copy = AndroidWatchCopy.from(context.createConfigurationContext(cfg))
            assertEquals("$tagList/OPEN", zhHansOpen, copy.text(WatchMessage.OPEN))
            assertEquals("$tagList/STARTING", zhHansStarting, copy.text(WatchMessage.STARTING))
        }
    }

    private fun arguments(message: WatchMessage): Array<Any> = when (message) {
        WatchMessage.HEADER_SPOKEN -> arrayOf("running", "2 minutes")
        WatchMessage.ROW_SPOKEN -> arrayOf("held", "2")
        WatchMessage.NEXT_STEPS -> arrayOf("session", "delivery")
        WatchMessage.HOURS_MINUTES_SPOKEN -> arrayOf("1 hour", "5 minutes")
        WatchMessage.COUNT, WatchMessage.MINUTES_AGO, WatchMessage.SECONDS_SHORT, WatchMessage.MINUTES_SHORT -> arrayOf("2")
        WatchMessage.GLOW_NOTE_CALL_NAME,
        WatchMessage.GLOW_NOTE_I_M_WITH_NAME,
        WatchMessage.GLOW_NOTE_I_M_AT_NAME,
        WatchMessage.GLOW_NOTE_I_HAD_AN_IDEA_ABOUT_NAME,
        WatchMessage.GLOW_NOTE_I_M_THINKING_ABOUT_NAME,
        WatchMessage.GLOW_NOTE_I_M_WORRIED_ABOUT_NAME,
        WatchMessage.GLOW_NOTE_REMEMBER_TO_CALL_NAME -> arrayOf("Alex")
        else -> emptyArray()
    }
}
