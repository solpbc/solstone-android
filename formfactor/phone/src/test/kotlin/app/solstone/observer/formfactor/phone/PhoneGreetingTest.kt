// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.push.noticeDeviceIsTablet
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PhoneGreetingTest {
    @Test
    fun greetingForMapsHourBands() {
        assertEquals("good evening", greetingFor(4))
        assertEquals("good morning", greetingFor(5))
        assertEquals("good morning", greetingFor(11))
        assertEquals("good afternoon", greetingFor(12))
        assertEquals("good afternoon", greetingFor(16))
        assertEquals("good evening", greetingFor(17))
        assertEquals("good evening", greetingFor(0))
        assertEquals("good evening", greetingFor(23))
    }

    @Test
    fun greetingMessageIdSplitsIndonesianAfternoonAndPreservesOtherLocales() {
        for (tag in listOf("en-US", "de")) {
            val loc = Locale.forLanguageTag(tag)
            assertEquals("android.setup.good.evening", greetingMessageId(4, loc))
            assertEquals("android.setup.good.morning", greetingMessageId(5, loc))
            assertEquals("android.setup.good.morning", greetingMessageId(11, loc))
            assertEquals("android.setup.good.afternoon", greetingMessageId(12, loc))
            assertEquals("android.setup.good.afternoon", greetingMessageId(14, loc))
            assertEquals("android.setup.good.afternoon", greetingMessageId(15, loc))
            assertEquals("android.setup.good.afternoon", greetingMessageId(16, loc))
            assertEquals("android.setup.good.evening", greetingMessageId(17, loc))
            assertEquals("android.setup.good.evening", greetingMessageId(18, loc))
            assertEquals("android.setup.good.evening", greetingMessageId(23, loc))
        }
        for (loc in listOf(Locale.forLanguageTag("id"), Locale.forLanguageTag("id-ID"), Locale("in", "ID"))) {
            assertEquals("android.setup.good.evening", greetingMessageId(4, loc))
            assertEquals("android.setup.good.morning", greetingMessageId(5, loc))
            assertEquals("android.setup.good.morning", greetingMessageId(11, loc))
            assertEquals("android.setup.good.afternoon", greetingMessageId(12, loc))
            assertEquals("android.setup.good.afternoon", greetingMessageId(14, loc))
            assertEquals("android.setup.good.late.afternoon", greetingMessageId(15, loc))
            assertEquals("android.setup.good.late.afternoon", greetingMessageId(16, loc))
            assertEquals("android.setup.good.late.afternoon", greetingMessageId(17, loc))
            assertEquals("android.setup.good.evening", greetingMessageId(18, loc))
            assertEquals("android.setup.good.evening", greetingMessageId(23, loc))
        }
    }

    @Test
    fun vietnameseAfternoonLastsUntilSix() {
        for (tag in listOf("vi", "vi-VN")) {
            val byHour = (0..23).groupBy { greetingMessageId(it, Locale.forLanguageTag(tag)) }
            assertEquals((5..11).toList(), byHour["android.setup.good.morning"])
            assertEquals((12..17).toList(), byHour["android.setup.good.afternoon"])
            assertEquals((0..4) + (18..23), byHour["android.setup.good.evening"])
        }
    }

    @Test
    fun tabletBoundarySelectsPhoneAt599AndTabletAt600() {
        assertFalse(noticeDeviceIsTablet(599))
        assertTrue(noticeDeviceIsTablet(600))
        assertEquals("android.status.how.phone.connects", statusConnectionLabelKey(noticeDeviceIsTablet(599)))
        assertEquals("android.status.how.tablet.connects", statusConnectionLabelKey(noticeDeviceIsTablet(600)))
        assertEquals("android.addmore.section.this.phone", addMoreLocalSectionTitleKey(noticeDeviceIsTablet(599)))
        assertEquals("android.addmore.section.this.tablet", addMoreLocalSectionTitleKey(noticeDeviceIsTablet(600)))
        assertEquals("android.addmore.import.from.phone.sub", addMoreImportSubKey(noticeDeviceIsTablet(599)))
        assertEquals("android.addmore.import.from.tablet.sub", addMoreImportSubKey(noticeDeviceIsTablet(600)))
        assertNotEquals(
            phoneText(statusConnectionLabelKey(false)),
            phoneText(statusConnectionLabelKey(true)),
        )
    }

    @Test
    fun deleteKeysAreDistinctFromImportRemoveKeys() {
        assertEquals("android.technical.held.delete", HELD_DELETE_ACTION_KEY)
        assertEquals("android.technical.held.remove.title", HELD_DELETE_TITLE_KEY)
        assertEquals("android.technical.held.delete.body", HELD_DELETE_BODY_KEY)
        assertEquals("android.technical.held.remove.failed", HELD_DELETE_FAILED_KEY)
        assertEquals("android.technical.held.section.note", HELD_SECTION_NOTE_KEY)
        assertEquals("android.import.remove", IMPORT_REMOVE_ACTION_KEY)
        assertEquals("android.import.removes.copy.device.so.won", IMPORT_REMOVE_LOCAL_BODY_KEY)
        assertNotEquals(phoneText("android.glow.delete"), phoneText(IMPORT_REMOVE_ACTION_KEY))
        assertNotEquals(phoneText(HELD_DELETE_ACTION_KEY), phoneText(IMPORT_REMOVE_ACTION_KEY))
        assertNotEquals(phoneText(HELD_DELETE_BODY_KEY), phoneText(IMPORT_REMOVE_LOCAL_BODY_KEY))
    }

    @Test
    fun compiledIndonesianResourcesDistinguishDaypartsDeleteAndTabletLabels() {
        val candidates = listOf(
            java.io.File("i18n/generated/android/android-phone/values-in/strings.xml"),
            java.io.File("../../i18n/generated/android/android-phone/values-in/strings.xml"),
        )
        val xmlFile = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate values-in/strings.xml from ${java.io.File(".").absolutePath}")
        val doc = javax.xml.parsers.DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile)
        val nodes = doc.getElementsByTagName("string")
        val map = mutableMapOf<String, String>()
        for (i in 0 until nodes.length) {
            val el = nodes.item(i) as org.w3c.dom.Element
            map[el.getAttribute("name")] = el.textContent.trim().removeSurrounding("\"")
        }
        fun idVal(id: String): String {
            val resKey = "m" + id.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }
            val value = map[resKey] ?: error("Missing $id ($resKey) in ${xmlFile.path}")
            assertTrue(value.isNotBlank(), "Blank value for $id")
            return value
        }
        assertNotEquals(idVal("android.setup.good.afternoon"), idVal("android.setup.good.late.afternoon"))
        assertNotEquals(idVal("android.glow.delete"), idVal(IMPORT_REMOVE_ACTION_KEY))
        assertNotEquals(idVal(HELD_DELETE_ACTION_KEY), idVal(IMPORT_REMOVE_ACTION_KEY))
        assertNotEquals(idVal(HELD_DELETE_BODY_KEY), idVal(IMPORT_REMOVE_LOCAL_BODY_KEY))
        assertNotEquals(idVal("android.status.how.phone.connects"), idVal("android.status.how.tablet.connects"))
        assertNotEquals(idVal("android.addmore.section.this.phone"), idVal("android.addmore.section.this.tablet"))
        assertNotEquals(idVal("android.addmore.import.from.phone.sub"), idVal("android.addmore.import.from.tablet.sub"))
    }
}
