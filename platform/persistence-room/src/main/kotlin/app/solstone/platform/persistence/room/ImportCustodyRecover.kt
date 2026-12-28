// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import android.content.Context
import kotlin.concurrent.thread

fun startImportCustodyRecover(
    context: Context,
    databaseProvider: (() -> SolstonePersistenceDatabase)? = null,
): Thread = startImportCustodyRecoverInternal(
    context = context,
    databaseProvider = databaseProvider,
    openOwnedDb = ::openSolstonePersistenceDatabase,
)

internal fun startImportCustodyRecoverInternal(
    context: Context,
    databaseProvider: (() -> SolstonePersistenceDatabase)? = null,
    openOwnedDb: (Context) -> SolstonePersistenceDatabase = ::openSolstonePersistenceDatabase,
): Thread {
    val appContext = context.applicationContext
    return thread(name = "import-custody-recover", isDaemon = false) {
        var ownedDb: SolstonePersistenceDatabase? = null
        try {
            val sharedDb = databaseProvider?.invoke()
            val db = sharedDb ?: openOwnedDb(appContext).also { ownedDb = it }
            val store = ImportCustodyStore(
                root = appContext.filesDir.toPath().resolve("import"),
                dao = db.importDao(),
            )
            store.recover()
        } catch (_: Exception) {
            // Background recovery failure must not crash the process
        } finally {
            try {
                ownedDb?.close()
            } catch (_: Exception) {
            }
        }
    }
}
