// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.i18n

import java.text.NumberFormat
import java.util.Locale

internal data class PhoneArgument(val name: String, val type: String, val numericStyle: String)
internal data class PhoneMessage(
    val key: String,
    val arguments: List<PhoneArgument>,
    val selector: String,
    val selectorType: String,
    val defaultVariant: String,
    val variants: Set<String>,
    val english: Map<String, Map<String, String>>,
)

/** The Android application installs its native reader; shared JVM tests use the same catalog. */
object PhoneText {
    @Volatile var reader: PhoneTextReader = PhoneTextReader { id, key, quantity, args ->
        val message = phoneMessages.getValue(id)
        val variant = if (message.selectorType == "string") {
            message.variants.firstOrNull { key.endsWith("_v" + it.toByteArray().joinToString("") { b -> "%02x".format(b) }) } ?: message.defaultVariant
        } else ""
        val forms = message.english.getValue(variant)
        String.format(Locale.US, forms[if (quantity == 1) "one" else "other"] ?: forms.getValue("other"), *args)
    }
    @Volatile var locale: () -> Locale = { Locale.US }
    /** A short month and day in the order a language writes them. The Android application installs Android's own. */
    @Volatile var monthDayPattern: (Locale) -> String = { "MMM d" }
}

fun interface PhoneTextReader {
    fun render(id: String, key: String, quantity: Int?, arguments: Array<out Any?>): String
}

fun phoneLocale(): Locale = PhoneText.locale()

/**
 * The language to give a number or `java.text` date formatter. Android writes Marathi and Burmese
 * numbers in native digits by default, and our messages use 0-9. Never send this tag anywhere: it
 * is only for formatting.
 */
fun numberLocale(locale: Locale = phoneLocale()): Locale =
    if (locale.language == "mr" || locale.language == "my") Locale.Builder().setLocale(locale).setUnicodeLocaleKeyword("nu", "latn").build() else locale

/** Text a system formatter already wrote in [locale], with the digits our messages use. */
fun messageDigits(text: String, locale: Locale): String = when (locale.language) {
    "mr" -> text.map { if (it in '\u0966'..'\u096f') '0' + (it - '\u0966') else it }.joinToString("")
    "my" -> text.map { if (it in '\u1040'..'\u1049') '0' + (it - '\u1040') else it }.joinToString("")
    else -> text
}

/**
 * The count to pick a plural form by. Android 8 to 10 still give a Marathi 0 the singular noun, and
 * our messages give it the plural, as 2 has. The number shown is an argument, so it stays 0.
 */
fun pluralQuantity(quantity: Int, locale: Locale = phoneLocale()): Int =
    if (quantity == 0 && locale.language == "mr") 2 else quantity

const val JOURNAL_LOCALE_HEADER = "X-Solstone-Locale"

/**
 * Returns the app's selected catalog language tag when it is not English, or
 * `null` in English so requests send nothing new.
 */
fun journalLocaleHeaderValue(locale: Locale = phoneLocale()): String? {
    val tag = locale.toLanguageTag().trim()
    if (tag.isEmpty()) return null
    if (tag.equals("en-US", ignoreCase = true) || tag.equals("en", ignoreCase = true)) return null
    if (tag.contains('\r') || tag.contains('\n')) return null
    return tag
}

fun phoneText(id: String, vararg arguments: Pair<String, Any?>): String {
    val message = phoneMessages.getValue(id)
    val supplied = arguments.toMap()
    val variant = if (message.selectorType == "string") {
        // Kotlin's original nullable when expressions used their else branch for absent facts.
        supplied[message.selector]?.toString()?.takeIf { it in message.variants } ?: message.defaultVariant
    } else ""
    val key = if (message.selectorType == "string") message.key + "_v" + variant.toByteArray().joinToString("") { "%02x".format(it) } else message.key
    val quantity = if (message.selectorType == "cardinal") (supplied.getValue(message.selector) as Number).toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt() else null
    val values = message.arguments.map { arg ->
        val value = if (message.selectorType == "string" && arg.name == message.selector) supplied[arg.name] ?: variant else supplied.getValue(arg.name)
        when (arg.type) {
            "cardinal", "integer" -> NumberFormat.getIntegerInstance(numberLocale(supplied["_locale"] as? Locale ?: phoneLocale())).apply {
                isGroupingUsed = arg.numericStyle == "locale-formatted"
            }.format(value)
            else -> value?.toString() ?: "null"
        }
    }.toTypedArray()
    return PhoneText.reader.render(id, key, quantity?.let { pluralQuantity(it) }, values)
}
