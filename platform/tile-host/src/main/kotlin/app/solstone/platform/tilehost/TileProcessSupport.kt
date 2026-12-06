// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.tilehost

import android.app.Application
import android.content.Context
import android.os.Build

/**
 * The `:tile` process is a private process of this application. Its name is the
 * application id plus the exact suffix `:tile`.
 */
object TileProcessSupport {
    fun isTileProcessName(name: String?): Boolean = name != null && name.endsWith(":tile")

    /**
     * [Application.getProcessName] is available on API 28 and is filled in at
     * process start, so it is safe to call from [Application.attachBaseContext]
     * after `super.attachBaseContext`. Tiles require API 30, so anything older
     * is not the tile process.
     */
    fun isTileProcess(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 28) return false
        // packageName is only available once the base context is attached, which is
        // when PhoneApplication calls this. The process name itself is process-global.
        return context.packageName.isNotEmpty() && isTileProcessName(Application.getProcessName())
    }
}
