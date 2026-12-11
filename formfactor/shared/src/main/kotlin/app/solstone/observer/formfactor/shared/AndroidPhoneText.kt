// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.formfactor.shared

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.os.LocaleList
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.PhoneTextReader
import app.solstone.core.i18n.sanitizeLocalesForAndroidCatalog
import java.util.Locale

fun primaryLocaleOrDefault(resources: Resources): Locale {
    val locales = resources.configuration.locales
    return if (locales.isEmpty) Locale.US else locales[0]
}

fun sanitizedCatalogResources(context: Context): Resources {
    val current = context.resources
    val currentLocales = current.configuration.locales
    val original = List(currentLocales.size()) { idx -> currentLocales[idx] }
    val sanitized = sanitizeLocalesForAndroidCatalog(original)
    if (sanitized == original) return current
    val config = Configuration(current.configuration).apply {
        setLocales(LocaleList(*sanitized.toTypedArray()))
    }
    return context.createConfigurationContext(config).resources
}

/** Resources selects a supported bundle locale before its plural rules are applied. */
class AndroidPhoneText(private val context: Context) : PhoneTextReader {
    fun resources(): Resources {
        val sanitizedRes = sanitizedCatalogResources(context)
        val selected = Locale.forLanguageTag(sanitizedRes.getString(R.string.phone_catalog_locale))
        if (primaryLocaleOrDefault(sanitizedRes).toLanguageTag() == selected.toLanguageTag()) {
            return sanitizedRes
        }
        return context.createConfigurationContext(
            Configuration(sanitizedRes.configuration).apply { setLocale(selected) },
        ).resources
    }

    override fun render(id: String, key: String, quantity: Int?, arguments: Array<out Any?>): String {
        val res = resources()
        val resource = phoneResource(key)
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
    }
}
