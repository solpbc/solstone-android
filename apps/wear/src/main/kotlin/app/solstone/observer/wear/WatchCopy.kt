// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import app.solstone.core.i18n.sanitizeLocalesForAndroidCatalog
import java.text.NumberFormat
import java.util.Locale

private fun primaryWatchLocaleOrDefault(resources: Resources): Locale {
    val locales = resources.configuration.locales
    return if (locales.isEmpty) Locale.US else locales[0]
}

internal fun watchLocalizedResources(context: Context): Resources {
    val raw = context.resources
    return sanitizeWatchResources(raw, Configuration(raw.configuration), context)
}

private fun sanitizeWatchResources(
    current: Resources,
    currentConfig: Configuration = Configuration(current.configuration),
    context: Context? = WearApp.appContext,
): Resources {
    val currentLocales = currentConfig.locales
    val original = List(currentLocales.size()) { idx -> currentLocales[idx] }
    val sanitized = sanitizeLocalesForAndroidCatalog(original)
    if (sanitized == original) return current
    val hostContext = context ?: return current
    val config = Configuration(currentConfig).apply {
        setLocales(LocaleList(*sanitized.toTypedArray()))
    }
    return hostContext.createConfigurationContext(config).resources
}

/** The presenter stays host-testable; Android owns resource and quantity selection. */
internal interface WatchCopy {
    fun text(message: WatchMessage, vararg arguments: Any): String
    fun quantity(message: WatchMessage, quantity: Int, vararg arguments: Any): String
    fun number(value: Long): String = value.toString()
}

internal class AndroidWatchCopy private constructor(
    rawResources: Resources,
    preSanitized: Boolean,
) : WatchCopy {
    constructor(rawResources: Resources) : this(rawResources, preSanitized = false)

    private val resources: Resources by lazy {
        if (preSanitized) rawResources else sanitizeWatchResources(rawResources)
    }

    override fun text(message: WatchMessage, vararg arguments: Any): String =
        resources.getString(message.resource, *arguments)

    override fun quantity(message: WatchMessage, quantity: Int, vararg arguments: Any): String =
        resources.getQuantityString(message.resource, quantity, *arguments)

    override fun number(value: Long): String =
        NumberFormat.getIntegerInstance(primaryWatchLocaleOrDefault(resources))
            .apply { isGroupingUsed = false }.format(value)

    companion object {
        private class CachedCopy(
            val rawResources: Resources,
            val locales: LocaleList,
            val copy: AndroidWatchCopy,
        )

        @Volatile
        private var cached: CachedCopy? = null

        fun from(context: Context): AndroidWatchCopy {
            val raw = context.resources
            val currentLocales = raw.configuration.locales
            val hit = cached
            if (hit != null && hit.rawResources === raw && hit.locales == currentLocales) {
                return hit.copy
            }
            val snapConfig = Configuration(raw.configuration)
            val snapLocales = snapConfig.locales
            val copy = AndroidWatchCopy(sanitizeWatchResources(raw, snapConfig, context), preSanitized = true)
            cached = CachedCopy(raw, snapLocales, copy)
            return copy
        }
    }
}
