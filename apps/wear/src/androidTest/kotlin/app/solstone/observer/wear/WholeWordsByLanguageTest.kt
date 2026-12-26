// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.i18n.wholeWords
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.core.watch.courier.WatchSessionEndReason
import app.solstone.core.watch.courier.WatchSessionReduction
import app.solstone.core.watch.courier.WatchSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

/** On a device because these depend on Android's own line-break rules, which the JVM tests don't have. */
class WholeWordsByLanguageTest {
    private fun words(text: String, tag: String) = wholeWords(text, Locale.forLanguageTag(tag))

    @Test fun languagesWithoutSpacesComeApartIntoWords() {
        val phrases = mapOf(
            "th" to "พื้นที่จัดเก็บเต็ม",
            "my" to "မိုက်ခရိုဖုန်းရပ်သွားသည်",
            "zh-Hans" to "手表存储空间已满",
            "ja" to "ストレージがいっぱいです",
        )
        for ((tag, phrase) in phrases) {
            val words = words(phrase, tag)
            assertTrue("$tag: $words", words.size > 1)
            assertEquals(tag, phrase, words.joinToString(""))
        }
    }

    @Test fun languagesWithSpacesComeApartAtThem() {
        assertEquals(listOf("berhenti", "tiba-tiba"), words("berhenti tiba-tiba", "id"))
        assertEquals(listOf("die", "Uhr", "ist", "voll."), words("die Uhr ist voll.", "de"))
        assertEquals(listOf("a", "last-minute", "change"), words("a last-minute change", "en"))
        assertEquals(listOf("an", "idea\u00A0…"), words("an idea\u00A0…", "en"))
    }

    @Test fun noHeadlineIsSmallerThanTheLineUnderIt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val base = instrumentation.targetContext
        for (tag in listOf("en", "de", "id", "th", "my", "zh-Hans", "ja")) for (scale in listOf(1f, 1.24f)) {
            val context = base.createConfigurationContext(
                Configuration(base.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(tag))
                    fontScale = scale
                },
            )
            val copy = AndroidWatchCopy(context.resources)
            for (reason in WatchSessionEndReason.entries) {
                val facts = WatchFaceFacts(
                    WatchSessionReduction(WatchSessionState.ENDED, reason), engaged = false, elapsedMs = null,
                    savedCount = 3, lostMarker = false, notificationsOff = false, notificationsAsked = false,
                    locationOff = false, locationAsked = false, peerVersion = WatchCourierProtocol.PROTOCOL_VERSION,
                    peerContactAt = null, nowMs = 0L,
                )
                val model = WatchFacePresenter.present(facts, copy) { "" }.copy(pill = null)
                instrumentation.runOnMainSync {
                    val face = WatchFaceLayout(context) {}.apply { show(model) }
                    val width = (192 * context.resources.displayMetrics.density).toInt()
                    val exactly = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
                    face.measure(exactly, exactly)
                    val under = texts(face).first { it.text.toString() == model.rows.first().first }.textSize
                    val headline = texts(face).first { it.text.toString() == model.header }.textSize
                    assertTrue("$tag at $scale, $reason: $headline under $under", headline >= under)
                }
            }
        }
    }

    @Test fun glowWarningsKeepTheirRecoveryAndAcknowledgementOnTheSmallWatch() {
        val run = InstrumentationRegistry.getInstrumentation()
        val base = run.targetContext
        val issues = listOf(
            WatchMessage.GLOW_SETUP, WatchMessage.GLOW_WRIST, WatchMessage.GLOW_OPEN_FAILED,
            WatchMessage.GLOW_FULL, WatchMessage.GLOW_SAVE,
        )
        for (tag in listOf("en-US", "de", "fr", "es-419", "pt-BR", "my", "th")) for (scale in listOf(1f, 1.24f)) {
            val context = base.createConfigurationContext(
                Configuration(base.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags(tag))
                    fontScale = scale
                },
            )
            val copy = AndroidWatchCopy.from(context)
            val width = (192 * context.resources.displayMetrics.density).toInt()
            val exactly = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
            run.runOnMainSync {
                for (issue in issues) {
                    val face = WatchFaceLayout(context) {}
                    face.showGlowNotice(issue)
                    face.measure(exactly, exactly)
                    face.layout(0, 0, width, width)
                    for (key in listOf(issue, WatchMessage.GLOW_OK)) {
                        val view = texts(face).single { it.text.toString() == copy.text(key) }
                        val layout = view.layout
                        val where = "$tag at $scale, $key"
                        assertTrue(where, view.width > 0 && layout.lineCount > 0)
                        assertEquals(where, view.text.length, layout.getLineEnd(layout.lineCount - 1))
                        assertEquals(where, 0, layout.getEllipsisCount(layout.lineCount - 1))
                        assertTrue(where, layout.height <= view.height)
                    }
                }
            }
        }
    }

    private fun texts(view: View): List<TextView> = when (view) {
        is TextView -> listOf(view)
        is ViewGroup -> (0 until view.childCount).flatMap { texts(view.getChildAt(it)) }
        else -> emptyList()
    }
}
