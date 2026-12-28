// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ImportCustodyRecoverInstrumentedTest {
    private class IsolatedFilesContext(
        base: Context,
        private val filesRoot: File,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesRoot
    }

    private fun pendingRowWithoutFiles(id: String): ImportItemRow =
        ImportItemRow(
            id = id,
            payloadKind = "file",
            displayName = "orphan.txt",
            mime = "text/plain",
            byteSize = 16L,
            state = IMPORT_STATE_PENDING,
            createdAt = 1_000L,
            progressPath = null,
            progressTimestamp = null,
            progressInstanceId = null,
            backoffInstanceId = null,
            attemptCount = 0,
            nextAttemptAt = null,
            attentionError = null,
            attentionReasonCode = null,
            attentionKind = null,
            attentionInstanceId = null,
            attentionJournalVersion = null,
        )

    @Test
    fun sharedDatabaseProviderRecoversCustodyAndStaysOpen() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = Files.createTempDirectory("import-recover-shared").toFile()
        val isolatedContext = IsolatedFilesContext(baseContext, tempRoot)
        val sharedDb = Room.inMemoryDatabaseBuilder(baseContext, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val orphanDir = File(tempRoot, "import/untracked-orphan-dir").apply {
                mkdirs()
                File(this, "payload").writeText("orphan")
            }
            sharedDb.importDao().insert(pendingRowWithoutFiles("missing-copy-shared"))
            val providerCalls = AtomicInteger(0)

            val worker = startImportCustodyRecover(
                isolatedContext,
                databaseProvider = {
                    providerCalls.incrementAndGet()
                    sharedDb
                },
            )
            worker.join(5_000L)

            assertFalse("import custody recover thread must finish promptly", worker.isAlive)
            assertEquals("databaseProvider must be invoked exactly once", 1, providerCalls.get())
            assertTrue("caller-owned shared database must remain open", sharedDb.isOpen)
            assertFalse("recover() must remove orphan directory on disk", orphanDir.exists())
            val updated = sharedDb.importDao().all().single { it.id == "missing-copy-shared" }
            assertEquals(IMPORT_STATE_ATTENTION, updated.state)
            assertEquals("missing_copy", updated.attentionKind)
        } finally {
            sharedDb.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun fallbackDatabaseRecoversCustodyAndClosesWhenNoProviderSupplied() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = Files.createTempDirectory("import-recover-fallback").toFile()
        val isolatedContext = IsolatedFilesContext(baseContext, tempRoot)
        val ownedDb = Room.inMemoryDatabaseBuilder(baseContext, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val orphanDir = File(tempRoot, "import/untracked-fallback-orphan").apply {
                mkdirs()
                File(this, "payload").writeText("orphan")
            }
            ownedDb.importDao().insert(pendingRowWithoutFiles("missing-copy-fallback"))
            val openedCalls = AtomicInteger(0)

            val worker = startImportCustodyRecoverInternal(
                context = isolatedContext,
                databaseProvider = null,
                openOwnedDb = {
                    openedCalls.incrementAndGet()
                    ownedDb
                },
            )
            worker.join(5_000L)

            assertFalse("import custody recover thread must finish promptly", worker.isAlive)
            assertEquals("fallback DB must open exactly once when provider is null", 1, openedCalls.get())
            assertFalse("recover() must remove orphan directory before closing owned DB", orphanDir.exists())
            assertFalse("fallback DB opened by recover must be closed on exit", ownedDb.isOpen)
        } finally {
            if (ownedDb.isOpen) ownedDb.close()
            tempRoot.deleteRecursively()
        }
    }
}
