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

internal fun watchLocalizedResources(context: Context): Resources =
    sanitizeWatchResources(context.resources, context)

private fun sanitizeWatchResources(
    current: Resources,
    context: Context? = WearApp.appContext,
): Resources {
    val currentLocales = current.configuration.locales
    val original = List(currentLocales.size()) { idx -> currentLocales[idx] }
    val sanitized = sanitizeLocalesForAndroidCatalog(original)
    if (sanitized == original) return current
    val hostContext = context ?: return current
    val config = Configuration(current.configuration).apply {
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
        fun from(context: Context): AndroidWatchCopy =
            AndroidWatchCopy(watchLocalizedResources(context), preSanitized = true)
    }
}
