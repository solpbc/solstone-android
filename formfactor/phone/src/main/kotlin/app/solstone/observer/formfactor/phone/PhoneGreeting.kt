// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.phoneText
import java.util.Locale

internal fun isIndonesianLocale(locale: Locale): Boolean {
    val language = locale.language.lowercase(Locale.ROOT)
    return language == "id" || language == "in"
}

fun greetingMessageId(hour: Int, locale: Locale = phoneLocale()): String = when {
    hour in 5..11 -> "android.setup.good.morning"
    isIndonesianLocale(locale) -> when (hour) {
        in 12..14 -> "android.setup.good.afternoon"
        in 15..17 -> "android.setup.good.late.afternoon"
        else -> "android.setup.good.evening"
    }
    hour in 12..16 -> "android.setup.good.afternoon"
    // Vietnamese keeps its afternoon greeting until 18:00.
    hour == 17 && locale.language == "vi" -> "android.setup.good.afternoon"
    else -> "android.setup.good.evening"
}

fun greetingFor(hour: Int, locale: Locale = phoneLocale()): String =
    phoneText(greetingMessageId(hour, locale))
