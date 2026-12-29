// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.text.format.Formatter
import app.solstone.core.i18n.messageDigits
import app.solstone.core.i18n.phoneLocale
import java.util.Locale

internal const val TRANSFER_PROGRESS_MAX = 1000

/**
 * Returns true only when Android reports an active network satisfying JobScheduler's
 * `NETWORK_TYPE_ANY` UIDT connectivity constraint (`INTERNET` + `TRUSTED` + `VALIDATED`,
 * plus `NOT_BANDWIDTH_CONSTRAINED` on API 35+).
 *
 * On local Wi-Fi / LAN networks without validated internet (or isolated networks), UIDT jobs
 * stay queued with unsatisfied `CONNECTIVITY` even when a direct journal is reachable; callers
 * fall back to in-process execution so local transfers succeed and genuine disconnects pause
 * honestly instead of hanging at 0 B.
 */
internal fun hasValidatedTransferNetwork(context: Context): Boolean {
    val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java)
        ?: return false
    val activeNetwork = cm.activeNetwork ?: return false
    val caps = runCatching { cm.getNetworkCapabilities(activeNetwork) }.getOrNull()
    return capsSatisfyUidtNetwork(caps, Build.VERSION.SDK_INT)
}

internal fun capsSatisfyUidtNetwork(
    caps: NetworkCapabilities?,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean {
    if (caps == null) return false
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED)) return false
    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return false
    if (sdkInt >= 35 && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_BANDWIDTH_CONSTRAINED)) {
        return false
    }
    return true
}

internal fun scaledTransferProgress(
    bytesDone: Long,
    bytesTotal: Long,
    max: Int = TRANSFER_PROGRESS_MAX,
): Int {
    if (bytesTotal <= 0L || max <= 0) return 0
    val clamped = bytesDone.coerceIn(0L, bytesTotal)
    return ((clamped * max.toDouble()) / bytesTotal.toDouble()).toInt().coerceIn(0, max)
}

internal fun formatTransferByteSize(context: Context?, bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    if (context != null) {
        val formatted = runCatching {
            messageDigits(Formatter.formatShortFileSize(context, safe), phoneLocale())
        }.getOrNull()
        if (!formatted.isNullOrBlank()) return formatted
    }
    return formatBytesFallback(safe)
}

internal fun formatBytesFallback(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    val kb = 1_000.0
    val mb = 1_000_000.0
    val gb = 1_000_000_000.0
    return when {
        safe >= gb -> String.format(Locale.US, "%.1f GB", safe / gb)
        safe >= mb -> String.format(Locale.US, "%.1f MB", safe / mb)
        safe >= kb -> String.format(Locale.US, "%.0f KB", safe / kb)
        else -> "$safe B"
    }
}
