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
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.syncStores

open class ObserverApplication(
    val spec: FormFactorSpec,
    private val syncFailureReporter: (String, Throwable) -> Unit = { _, _ -> },
    private val gapListener: (String, String, String, String) -> Unit = { _, _, _, _ -> },
) : Application() {
    lateinit var runtime: ObserverRuntime
        private set

    private val persistenceDbLock = Any()
    private var sharedPersistenceDb: SolstonePersistenceDatabase? = null

    /** Phone overrides this for the networkless `:tile` process. Watch stays on the default. */
    protected open fun isIsolatedSecondaryProcess(): Boolean = false

    /**
     * Process-shared persistence database for background couriers and [ObserverAppContainer].
     * Does not initialize [ObserverAppContainer] or start observer polling/source sessions.
     */
    fun persistenceDatabase(): SolstonePersistenceDatabase {
        check(!isIsolatedSecondaryProcess()) { "Secondary process may not open persistence database" }
        return synchronized(persistenceDbLock) {
            sharedPersistenceDb ?: openSolstonePersistenceDatabase(applicationContext).also {
                sharedPersistenceDb = it
            }
        }
    }

    internal fun closeSharedPersistenceDatabaseForTest() {
        val db = synchronized(persistenceDbLock) {
            val current = sharedPersistenceDb
            sharedPersistenceDb = null
            current
        }
        db?.close()
    }

    override fun onCreate() {
        super.onCreate()
        if (isIsolatedSecondaryProcess()) return
        ObserverForegroundService.declaredCaptureForegroundTypes =
            captureForegroundTypesFromTokens(spec.declaredCaptureForegroundTypes)
        val stores = syncStores(applicationContext)
        startImportCustodyRecover(applicationContext)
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
                )
            },
            onAfterCloseForTest = ::closeSharedPersistenceDatabaseForTest,
        )
        ObserverHarnessRuntime.runtime = runtime
        ObserverForegroundService.rehydrator = ObserverServiceRehydrator {
            runtime.rehydrateFromForegroundServiceStart()
        }
    }
}
