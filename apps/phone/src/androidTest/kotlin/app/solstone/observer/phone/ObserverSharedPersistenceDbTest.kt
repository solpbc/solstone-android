// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.phone

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.observer.scaffold.ObserverApplication
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ObserverSharedPersistenceDbTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        resetObserverRuntime()
        resetPersistence(context)
    }

    @After
    fun tearDown() {
        resetObserverRuntime()
        resetPersistence(context)
    }

    @Test
    fun sharedPersistenceDbIsolatesColdCourierSharesWithContainerAndReopensCleanlyAfterReset() {
        val app = context as ObserverApplication
        assertNull(app.runtime.containerIfInitialized)

        // 1. Opening persistenceDatabase() before container creation does not boot ObserverAppContainer.
        val courierDb = app.persistenceDatabase()
        assertNull(app.runtime.containerIfInitialized)
        assertEquals(0, courierDb.segmentDao().pendingCount(MAIN_STREAM))

        // 2. Subsequent container creation reuses the exact same database instance.
        val container = obtainObserverContainer()
        assertSame(courierDb, container.persistenceDatabase())

        // 3. resetObserverRuntime() + resetPersistence() + seededObserverContainer() closes the prior
        // shared DB and reopens a fresh instance reading the newly seeded database file cleanly.
        resetObserverRuntime()
        resetPersistence(context)
        val reopenedContainer = seededObserverContainer {
            seedPendingEvidence(context, id = "shared-db-reopen-1")
        }
        val reopenedDb = reopenedContainer.persistenceDatabase()
        assertNotSame(courierDb, reopenedDb)
        assertSame(app.persistenceDatabase(), reopenedDb)
        assertEquals(1, reopenedDb.segmentDao().pendingCount(MAIN_STREAM))

        // 4. Courier-only opens (never creating a container) also close cleanly across resetObserverRuntime().
        resetObserverRuntime()
        resetPersistence(context)
        val courierOnlyDb = app.persistenceDatabase()
        assertNull(app.runtime.containerIfInitialized)
        assertEquals(0, courierOnlyDb.segmentDao().pendingCount(MAIN_STREAM))

        resetObserverRuntime()
        resetPersistence(context)
        seedPendingEvidence(context, id = "shared-db-courier-only-2")
        val freshCourierDb = app.persistenceDatabase()
        assertNull(app.runtime.containerIfInitialized)
        assertNotSame(courierOnlyDb, freshCourierDb)
        assertEquals(1, freshCourierDb.segmentDao().pendingCount(MAIN_STREAM))
    }
}
