// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.app.Application
import android.content.Context

class WearApp : Application() {
    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        val root = noBackupFilesDir.resolve("glow")
        WatchSessions.seal.execute {
            root.resolve("retired").listFiles()?.forEach { it.deleteRecursively() }
            WatchSessions.recover(root)
        }
    }

    companion object {
        @Volatile
        internal var appContext: Context? = null
    }
}
