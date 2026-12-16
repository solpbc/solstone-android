// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class KeyedJournalRuntimeTest {
    @Test fun storeWrappersShareTheProcessJournal() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val first = syncStores(app)
        val second = syncStores(app)
        assertNotSame(first, second)
        assertSame(first.keyedJournal(), second.keyedJournal())
    }
}
