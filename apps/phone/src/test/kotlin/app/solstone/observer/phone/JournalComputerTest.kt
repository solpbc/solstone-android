// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import kotlin.test.Test
import kotlin.test.assertEquals

class JournalComputerTest {
    @Test
    fun installerOpensTheSelectedComputerPanel() {
        assertEquals(
            listOf(
                "https://solstone.app/install#macos",
                "https://solstone.app/install#windows",
                "https://solstone.app/install#linux",
            ),
            JournalComputer.entries.map { it.link },
        )
    }
}
