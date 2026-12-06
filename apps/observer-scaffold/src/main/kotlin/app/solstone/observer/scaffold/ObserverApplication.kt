// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import android.app.Application
import app.solstone.core.model.IdentityState
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.ObserverForegroundService.ObserverServiceRehydrator
import app.solstone.platform.fgs.captureForegroundTypesFromTokens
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

    /** Phone overrides this for the networkless `:tile` process. Watch stays on the default. */
    protected open fun isIsolatedSecondaryProcess(): Boolean = false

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
        runtime = ObserverRuntime(applicationContext, spec) { context, formFactor ->
            ObserverAppContainer(context, formFactor, syncFailureReporter, gapListener)
        }
        ObserverHarnessRuntime.runtime = runtime
        ObserverForegroundService.rehydrator = ObserverServiceRehydrator {
            runtime.rehydrateFromForegroundServiceStart()
        }
    }
}
