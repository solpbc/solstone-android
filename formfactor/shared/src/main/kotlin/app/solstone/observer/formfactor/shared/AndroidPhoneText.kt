// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.formfactor.shared

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import android.text.format.DateFormat
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.PhoneTextReader
import app.solstone.core.i18n.sanitizeLocalesForAndroidCatalog
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

fun primaryLocaleOrDefault(resources: Resources): Locale {
    val locales = resources.configuration.locales
    return if (locales.isEmpty) Locale.US else locales[0]
}

fun sanitizedCatalogResources(context: Context): Resources {
    val current = context.resources
    return sanitizedCatalogResources(context, current, Configuration(current.configuration))
}

internal fun sanitizedCatalogResources(
    context: Context,
    current: Resources,
    currentConfig: Configuration,
): Resources {
    val currentLocales = currentConfig.locales
    val original = List(currentLocales.size()) { idx -> currentLocales[idx] }
    val sanitized = sanitizeLocalesForAndroidCatalog(original)
    if (sanitized == original) return current
    val config = Configuration(currentConfig).apply {
        setLocales(LocaleList(*sanitized.toTypedArray()))
    }
    return context.createConfigurationContext(config).resources
}

/** Resources selects a supported bundle locale before its plural rules are applied. */
class AndroidPhoneText(private val context: Context) : PhoneTextReader {
    private class CachedResources(
        val rawResources: Resources,
        val locales: LocaleList,
        val resolved: Resources,
    )

    @Volatile
    private var cachedResources: CachedResources? = null

    private val resourceIds = ConcurrentHashMap<String, Int>()

    /** The app and its widget can ask at once, so only one of them looks it up. */
    fun resources(): Resources = cached() ?: synchronized(this) { cached() ?: resolve() }

    private fun cached(): Resources? {
        val raw = context.resources
        return cachedResources?.takeIf { it.rawResources === raw && it.locales == raw.configuration.locales }?.resolved
    }

    private fun resolve(): Resources {
        val raw = context.resources
        val snapshotConfig = Configuration(raw.configuration)
        val snapshotLocales = snapshotConfig.locales
        val sanitizedRes = sanitizedCatalogResources(context, raw, snapshotConfig)
        val selected = Locale.forLanguageTag(sanitizedRes.getString(R.string.phone_catalog_locale))
        val resolved = if (primaryLocaleOrDefault(sanitizedRes).toLanguageTag() == selected.toLanguageTag()) {
            sanitizedRes
        } else {
            context.createConfigurationContext(
                Configuration(sanitizedRes.configuration).apply { setLocale(selected) },
            ).resources
        }
        cachedResources = CachedResources(raw, snapshotLocales, resolved)
        return resolved
    }

    private fun resolveResourceId(key: String): Int {
        resourceIds[key]?.let { return it }
        val resolved = phoneResource(key)
        if (resolved == 0) throw NoSuchElementException(key)
        resourceIds.putIfAbsent(key, resolved)
        return resolved
    }

    override fun render(id: String, key: String, quantity: Int?, arguments: Array<out Any?>): String {
        val res = resources()
        val resource = resolveResourceId(key)
        if (res.getResourceTypeName(resource) == "raw") {
            val template = res.openRawResource(resource).bufferedReader(Charsets.UTF_8).use { it.readText() }
            return String.format(primaryLocaleOrDefault(res), template, *arguments)
        }
        return if (quantity == null) res.getString(resource, *arguments)
        else res.getQuantityString(resource, quantity, *arguments)
    }

    fun install() {
        PhoneText.reader = this
        PhoneText.locale = { primaryLocaleOrDefault(resources()) }
        PhoneText.monthDayPattern = { DateFormat.getBestDateTimePattern(it, "MMMd") }
    }
}
