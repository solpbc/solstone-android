// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.PhoneTextReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class PhoneSourceLabelsPerfTest {
    @Test
    fun sourceLabelReadsCatalogOnceAndUnknownOrIdListsReadZeroTimes() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        try {
            var calls = 0
            PhoneText.reader = PhoneTextReader { id, key, quantity, arguments ->
                calls++
                savedReader.render(id, key, quantity, arguments)
            }

            assertEquals(phoneSourceLabels.keys.toList(), phoneLocalSourceIds)

            for (sourceId in phoneLocalSourceIds) {
                calls = 0
                val label = sourceLabel(sourceId)
                assertEquals(1, calls, "sourceLabel($sourceId) should perform one lookup")
                assertEquals(phoneSourceLabels.getValue(sourceId), label)
            }

            calls = 0
            assertEquals("unknown-source", sourceLabel("unknown-source"))
            assertEquals(0, calls, "unknown source should perform zero catalog lookups")

            calls = 0
            val ordered = orderedIntakeStatusIds(emptyList())
            assertEquals(0, calls, "orderedIntakeStatusIds should perform zero catalog lookups")
            val expected = phoneLocalSourceIds + "import"
            assertEquals(expected.size, ordered.size)
            assertEquals(expected.toSet(), ordered.toSet())
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
        }
    }

    @Test
    fun solstoneTypographyReturnsCachedSingleton() {
        assertSame(solstoneTypography(), solstoneTypography())
    }
}
