// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.WebViewFeature

internal class DashboardPreparation(private val context: Context) : android.content.ComponentCallbacks2 {
    var retained by mutableStateOf(false)
    var start by mutableStateOf<Long?>(null)
    var pressure by mutableStateOf(false)
        private set
    /** Beside Home the page is in use all day, so a warning then says nothing about hiding it later. */
    var resting = false

    fun eligible(): Boolean {
        if (pressure || Build.VERSION.SDK_INT < 29) return false
        val power = context.getSystemService(PowerManager::class.java)
        val network = context.getSystemService(ConnectivityManager::class.java)
        val manager = context.getSystemService(ActivityManager::class.java)
        if (power.isPowerSaveMode || power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE ||
            manager.isLowRamDevice || ActivityManager.MemoryInfo().also(manager::getMemoryInfo).lowMemory ||
            network.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_DISABLED
        ) return false
        val path = network.getNetworkCapabilities(network.activeNetwork) ?: return false
        return (path.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            (path.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                path.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    }

    fun opened() {
        // A warning evicts the old page. A later explicit open starts a fresh one.
        pressure = false
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
    override fun onLowMemory() { if (!resting) pressure = true }
    override fun onTrimMemory(level: Int) {
        if (!resting && level >= 10 && level != android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) pressure = true
    }

    companion object {
        var spent = false
    }
}
