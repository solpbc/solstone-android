// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import android.app.Application
import app.solstone.core.model.IdentityState
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverForegroundService.ObserverServiceRehydrator
import app.solstone.platform.fgs.captureForegroundTypesFromTokens
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.platform.persistence.room.startImportCustodyRecover
import app.solstone.platform.work.JournalConfirmationGrandfather
import app.solstone.platform.work.PersistenceDatabaseHost
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.syncStores

open class ObserverApplication(
    val spec: FormFactorSpec,
    private val syncFailureReporter: (String, Throwable) -> Unit = { _, _ -> },
    private val gapListener: (String, String, String, String) -> Unit = { _, _, _, _ -> },
) : Application(), PersistenceDatabaseHost {
    lateinit var runtime: ObserverRuntime
        private set

    private val persistenceDbLock = Any()
    private var sharedPersistenceDb: SolstonePersistenceDatabase? = null
    @Volatile private var importCustodyRecoverThread: Thread? = null

    /** Phone overrides this for the networkless `:tile` process. Watch stays on the default. */
    protected open fun isIsolatedSecondaryProcess(): Boolean = false

    /** Host-provided intake and passive-source hooks installed when [ObserverAppContainer] is built. */
    protected open fun hostHooks(): ObserverHostHooks = ObserverHostHooks.NoOp

    /**
     * Process-shared persistence database for background couriers, workers, and [ObserverAppContainer].
     * Does not initialize [ObserverAppContainer] or start observer polling/source sessions.
     */
    override fun persistenceDatabase(): SolstonePersistenceDatabase {
        check(!isIsolatedSecondaryProcess()) { "Secondary process may not open persistence database" }
        return synchronized(persistenceDbLock) {
            sharedPersistenceDb ?: openSolstonePersistenceDatabase(applicationContext).also {
                sharedPersistenceDb = it
            }
        }
    }

    fun hasOpenSharedPersistenceDatabaseForTest(): Boolean =
        synchronized(persistenceDbLock) { sharedPersistenceDb != null }

    private fun releaseSharedPersistenceDatabaseForTest(): () -> Unit {
        val recoverThread = importCustodyRecoverThread
        if (recoverThread != null && recoverThread !== Thread.currentThread()) {
            runCatching { recoverThread.join(5_000L) }
            if (!recoverThread.isAlive) importCustodyRecoverThread = null
        }
        val db = synchronized(persistenceDbLock) { sharedPersistenceDb.also { sharedPersistenceDb = null } }
        return { db?.close() }
    }

    override fun onCreate() {
        super.onCreate()
        if (isIsolatedSecondaryProcess()) return
        ObserverForegroundService.declaredCaptureForegroundTypes =
            captureForegroundTypesFromTokens(spec.declaredCaptureForegroundTypes)
        val stores = syncStores(applicationContext)
        importCustodyRecoverThread = startImportCustodyRecover(
            context = applicationContext,
            databaseProvider = ::persistenceDatabase,
        )
        JournalConfirmationGrandfather.grandfather(stores.publisher, stores.journalConfirmationStore)
        SyncScheduler.enqueuePeriodic(applicationContext, spec.stream)
        if (stores.identityMutator.current()?.state == IdentityState.PAIRED) {
            SyncScheduler.enqueueNow(applicationContext, spec.stream)
        }
        runtime = ObserverRuntime(
            appContext = applicationContext,
            spec = spec,
            containerFactory = { context, formFactor ->
                ObserverAppContainer(
                    context = context,
                    spec = formFactor,
                    syncFailureReporter = syncFailureReporter,
                    gapListener = gapListener,
                    database = persistenceDatabase(),
                    ownsDatabase = false,
                    hostHooks = hostHooks(),
                )
            },
            releaseDatabaseForTest = ::releaseSharedPersistenceDatabaseForTest,
        )
        ObserverHarnessRuntime.runtime = runtime
        ObserverForegroundService.rehydrator = ObserverServiceRehydrator {
            runtime.rehydrateFromForegroundServiceStart()
        }
    }
}
