// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.annotation.DrawableRes
import androidx.compose.runtime.staticCompositionLocalOf
import app.solstone.core.pl.CatalogDevice
import app.solstone.core.pl.CatalogStagedReview
import app.solstone.core.pl.SourcesCatalog
import app.solstone.core.pl.normalizeClientId
import java.util.Locale

enum class PhoneCatalogStatus {
    UNPAIRED,
    LOADING,
    LOADED,
    UNSUPPORTED,
    OFFLINE,
}

data class PhoneCatalogUiState(
    val status: PhoneCatalogStatus = PhoneCatalogStatus.UNPAIRED,
    val catalog: SourcesCatalog? = null,
    val stale: Boolean = false,
) {
    val stagedReviews: List<CatalogStagedReview>
        get() = catalog?.waiting?.stagedReviews.orEmpty()
}

data class PhoneSourcesCatalogBinding(
    val state: PhoneCatalogUiState = PhoneCatalogUiState(),
    val selfClientIds: Set<String> = emptySet(),
    val journalOpenable: Boolean = false,
    val onRefresh: () -> Unit = {},
    val onOpenJournalPath: (String) -> Unit = {},
)

val LocalPhoneSourcesCatalog = staticCompositionLocalOf { PhoneSourcesCatalogBinding() }

data class OtherDeviceSourceRow(
    val slug: String,
    val name: String,
    val description: String,
    val icon: String,
    val scopeLabel: String,
    val synonyms: List<String>,
    val activeDevices: List<CatalogDevice>,
)

/**
 * Projects `catalog.device_sources` + `catalog.devices` into read-only rows for Section 4
 * (`available on your other devices`), strictly excluding this phone's own client IDs first so
 * this phone never appears as an "other device".
 *
 * Devices without a non-blank display label are skipped so raw `client_id` hashes never appear in
 * owner copy. Rows currently active on at least one other paired device sort first, followed by
 * other-platform sources that are not offered on Android (`safari`, `terminal`, `browsers`).
 */
internal fun otherDeviceSourcesForCatalog(
    catalog: SourcesCatalog,
    selfClientIds: Set<String>,
): List<OtherDeviceSourceRow> {
    val normalizedSelf = selfClientIds
        .map(::normalizeClientId)
        .filter { it.isNotEmpty() }
        .toSet()

    val otherDevicesById = LinkedHashMap<String, CatalogDevice>()
    for (device in catalog.devices) {
        val cid = normalizeClientId(device.clientId)
        if (cid.isEmpty() || cid in normalizedSelf) continue
        if (device.label.trim().isEmpty()) continue
        otherDevicesById.putIfAbsent(cid, device.copy(label = device.label.trim()))
    }

    val activeRows = mutableListOf<OtherDeviceSourceRow>()
    val otherPlatformRows = mutableListOf<OtherDeviceSourceRow>()

    for (source in catalog.deviceSources) {
        val activeOnOthers = source.activeOn
            .map(::normalizeClientId)
            .filter { it.isNotEmpty() && it !in normalizedSelf }
            .distinct()
            .mapNotNull { otherDevicesById[it] }

        val row = OtherDeviceSourceRow(
            slug = source.slug,
            name = source.name,
            description = source.description,
            icon = source.icon,
            scopeLabel = source.scopeLabel,
            synonyms = source.synonyms,
            activeDevices = activeOnOthers,
        )
        if (activeOnOthers.isNotEmpty()) {
            activeRows += row
        } else if ("android" !in source.platforms) {
            otherPlatformRows += row
        }
    }

    return activeRows + otherPlatformRows
}

/**
 * Case-insensitive multi-token substring match used across all 4 sections of `+ add more`.
 * Every whitespace-separated token in [query] must appear in at least one searchable field.
 */
internal fun catalogSearchMatches(query: String, vararg fields: String?): Boolean =
    catalogSearchMatches(query, fields.asList())

internal fun catalogSearchMatches(query: String, fields: Iterable<String?>): Boolean {
    val tokens = query.trim().lowercase(Locale.US).split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return true
    val haystack = fields.mapNotNull { it?.trim()?.takeIf { s -> s.isNotEmpty() }?.lowercase(Locale.US) }
    if (haystack.isEmpty()) return false
    return tokens.all { token -> haystack.any { field -> field.contains(token) } }
}

/** Maps wire Lucide icon tokens from `/app/sources/api/catalog` to local stroked drawables. */
@DrawableRes
internal fun catalogIconDrawable(icon: String): Int = when (icon.trim().lowercase(Locale.US)) {
    "mic" -> R.drawable.phone_source_audio
    "monitor" -> R.drawable.phone_source_screen
    "map-pin" -> R.drawable.phone_source_location
    "calendar" -> R.drawable.phone_source_calendar
    "camera" -> R.drawable.phone_source_camera
    "watch" -> R.drawable.phone_source_watch
    "image" -> R.drawable.phone_source_screenshots
    "folder" -> R.drawable.phone_source_folders
    "book", "book-open" -> R.drawable.phone_source_obsidian
    "mail" -> R.drawable.phone_catalog_mail
    "file", "file-text" -> R.drawable.phone_catalog_file_text
    "globe" -> R.drawable.phone_catalog_globe
    "terminal" -> R.drawable.phone_catalog_terminal
    "message-square", "message-circle" -> R.drawable.phone_catalog_message
    "sparkles" -> R.drawable.phone_catalog_sparkles
    "archive" -> R.drawable.phone_catalog_archive
    "activity", "heart-pulse" -> R.drawable.phone_catalog_activity
    "rss" -> R.drawable.phone_catalog_rss
    else -> R.drawable.phone_import
}
