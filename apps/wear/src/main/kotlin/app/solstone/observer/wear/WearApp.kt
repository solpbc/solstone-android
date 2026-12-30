// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.app.Application
import android.content.Context
import app.solstone.core.observer.WatchGlow
import app.solstone.observer.wear.worker.WatchTransferWorker

class WearApp : Application() {
    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        val root = noBackupFilesDir.resolve("glow")
        WatchSessions.seal.execute {
            root.resolve("retired").listFiles()?.forEach { it.deleteRecursively() }
            WatchSessions.recover(root)
            if (WatchGlow.windows(root).isNotEmpty()) {
                WatchTransferWorker.enqueue(applicationContext)
            } else {
                WatchTransferWorker.cancelRecoveryIfIdle(applicationContext)
            }
        }
    }

    companion object {
        @Volatile
        internal var appContext: Context? = null
    }
}
