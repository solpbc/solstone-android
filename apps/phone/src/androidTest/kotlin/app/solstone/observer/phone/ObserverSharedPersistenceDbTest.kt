// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.phone

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.work.importStoreRoot
import java.nio.file.Files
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

    @Test
    fun importIntakeSharesProcessDatabaseRebindsAfterResetWithoutForgetAndNeverClosesSharedDb() {
        val app = context as ObserverApplication
        val sharedDb = app.persistenceDatabase()
        val importRoot = importStoreRoot(context).toPath()

        fun stageAndPublish(store: ImportCustodyStore, name: String): String {
            val id = requireNotNull(store.begin("file"))
            val bytes = "shared-db-check".toByteArray()
            Files.write(importRoot.resolve(".staging").resolve(id).resolve("payload"), bytes)
            assertEquals(true, store.publish(id, name, "text/plain", bytes.size.toLong()))
            return id
        }

        val intake1 = ImportIntake.get(context)
        val id1 = stageAndPublish(intake1.store, "shared-1.txt")
        try {
            // Item published through ImportIntake is immediately visible through the process-shared DB.
            assertEquals(1, sharedDb.importDao().all().count { it.id == id1 })
        } finally {
            intake1.store.remove(id1)
        }

        // forgetForTest() must NEVER close the process-shared database.
        ImportIntake.forgetForTest()
        assertEquals(true, sharedDb.isOpen)
        assertEquals(0, sharedDb.segmentDao().pendingCount(MAIN_STREAM))

        // Re-obtain ImportIntake pinned to sharedDb, then rotate sharedPersistenceDb via resetObserverRuntime()
        // WITHOUT calling forgetForTest(); ImportIntake.get() must detect the rotation and bind to the new DB.
        val pinned = ImportIntake.get(context)
        resetObserverRuntime()
        assertEquals(false, app.hasOpenSharedPersistenceDatabaseForTest())
        context.deleteDatabase(TEST_DATABASE_NAME)

        val rebound = ImportIntake.get(context)
        assertNotSame(pinned, rebound)
        val rotatedDb = app.persistenceDatabase()
        assertNotSame(sharedDb, rotatedDb)
        val id2 = stageAndPublish(rebound.store, "shared-2.txt")
        try {
            assertEquals(1, rotatedDb.importDao().all().count { it.id == id2 })
        } finally {
            rebound.store.remove(id2)
        }
    }
}
