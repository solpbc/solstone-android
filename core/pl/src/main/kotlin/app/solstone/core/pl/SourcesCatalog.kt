// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import java.util.Locale

data class CatalogStagedReview(
    val id: String,
    val source: String,
    val displayName: String,
    val fileName: String,
    val days: Long?,
    val thoughts: Long?,
    val href: String,
)

data class CatalogWaiting(
    val repairsCount: Int = 0,
    val stagedReviews: List<CatalogStagedReview> = emptyList(),
    val activeUploadsCount: Int = 0,
)

data class CatalogSync(
    val slug: String,
    val name: String,
    val description: String,
    val icon: String,
    val status: String,
    val statusLabel: String,
    val href: String,
    val synonyms: List<String> = emptyList(),
)

data class CatalogCategory(
    val slug: String,
    val label: String,
)

data class CatalogImporter(
    val slug: String,
    val name: String,
    val description: String,
    val icon: String,
    val scopeLabel: String,
    val categories: List<String> = emptyList(),
    val synonyms: List<String> = emptyList(),
    val family: List<String> = emptyList(),
    val popular: Boolean = false,
    val heavyDesktop: Boolean = false,
    val hasGuide: Boolean = false,
    val accept: String = "",
    val href: String,
)

data class CatalogDevice(
    val clientId: String,
    val label: String,
    val platform: String,
    val kind: String,
    val lastSeenAt: String? = null,
    val activeSources: List<String> = emptyList(),
)

data class CatalogDeviceSource(
    val slug: String,
    val name: String,
    val description: String,
    val icon: String,
    val platforms: List<String> = emptyList(),
    val scopeLabel: String,
    val synonyms: List<String> = emptyList(),
    val activeOn: List<String> = emptyList(),
)

/**
 * Read-only journal discovery catalog returned by `GET /app/sources/api/catalog`.
 *
 * Server-localized via `X-Solstone-Locale`. Nullable preview metrics (`days`, `thoughts`) remain
 * null while a staged preview has not finished computing; callers must never fabricate zeroes.
 */
data class SourcesCatalog(
    val version: Int,
    val waiting: CatalogWaiting = CatalogWaiting(),
    val syncs: List<CatalogSync> = emptyList(),
    val categories: List<CatalogCategory> = emptyList(),
    val importers: List<CatalogImporter> = emptyList(),
    val devices: List<CatalogDevice> = emptyList(),
    val devicesUnavailable: Boolean = false,
    val deviceSources: List<CatalogDeviceSource> = emptyList(),
) {
    companion object {
        const val API_PATH = "/app/sources/api/catalog"
        const val MAX_RESPONSE_BYTES = 512 * 1024

        fun parse(body: String): SourcesCatalog {
            val root = parseJson(body) as? Map<*, *>
                ?: throw IllegalArgumentException("catalog root must be a JSON object")
            val version = root.requirePositiveInt("version")

            val waitingObj = root["waiting"] as? Map<*, *>
            val waiting = if (waitingObj == null) {
                CatalogWaiting()
            } else {
                val staged = waitingObj.optionalObjectList("staged_reviews").map { row ->
                    CatalogStagedReview(
                        id = row.requireNonBlankString("id"),
                        source = row.optionalString("source").orEmpty(),
                        displayName = row.optionalString("display_name").orEmpty(),
                        fileName = row.optionalString("file_name").orEmpty(),
                        days = row.optionalNonNegativeLong("days"),
                        thoughts = row.optionalNonNegativeLong("thoughts"),
                        href = row.optionalString("href").orEmpty(),
                    )
                }
                CatalogWaiting(
                    repairsCount = waitingObj.optionalNonNegativeInt("repairs_count"),
                    stagedReviews = staged,
                    activeUploadsCount = waitingObj.optionalNonNegativeInt("active_uploads_count"),
                )
            }

            val syncs = root.optionalObjectList("syncs").map { row ->
                CatalogSync(
                    slug = row.requireNonBlankString("slug"),
                    name = row.optionalString("name").orEmpty(),
                    description = row.optionalString("description").orEmpty(),
                    icon = row.optionalString("icon").orEmpty(),
                    status = row.optionalString("status").orEmpty(),
                    statusLabel = row.optionalString("status_label").orEmpty(),
                    href = row.optionalString("href").orEmpty(),
                    synonyms = row.optionalStringList("synonyms"),
                )
            }

            val categories = root.optionalObjectList("categories").map { row ->
                CatalogCategory(
                    slug = row.requireNonBlankString("slug"),
                    label = row.optionalString("label").orEmpty(),
                )
            }

            val importers = root.optionalObjectList("importers").map { row ->
                CatalogImporter(
                    slug = row.requireNonBlankString("slug"),
                    name = row.optionalString("name").orEmpty(),
                    description = row.optionalString("description").orEmpty(),
                    icon = row.optionalString("icon").orEmpty(),
                    scopeLabel = row.optionalString("scope_label").orEmpty(),
                    categories = row.optionalStringList("categories"),
                    synonyms = row.optionalStringList("synonyms"),
                    family = row.optionalStringList("family"),
                    popular = row.optionalBoolean("popular"),
                    heavyDesktop = row.optionalBoolean("heavy_desktop"),
                    hasGuide = row.optionalBoolean("has_guide"),
                    accept = row.optionalString("accept").orEmpty(),
                    href = row.optionalString("href").orEmpty(),
                )
            }

            val devices = root.optionalObjectList("devices").map { row ->
                CatalogDevice(
                    clientId = row.requireNonBlankString("client_id"),
                    label = row.optionalString("label").orEmpty(),
                    platform = row.optionalString("platform").orEmpty().lowercase(Locale.US),
                    kind = row.optionalString("kind").orEmpty(),
                    lastSeenAt = row.optionalString("last_seen_at")?.takeIf { it.isNotBlank() },
                    activeSources = row.optionalStringList("active_sources"),
                )
            }

            val devicesUnavailable = root.optionalBoolean("devices_unavailable")

            val deviceSources = root.optionalObjectList("device_sources").map { row ->
                CatalogDeviceSource(
                    slug = row.requireNonBlankString("slug"),
                    name = row.optionalString("name").orEmpty(),
                    description = row.optionalString("description").orEmpty(),
                    icon = row.optionalString("icon").orEmpty(),
                    platforms = row.optionalStringList("platforms").map { it.lowercase(Locale.US) },
                    scopeLabel = row.optionalString("scope_label").orEmpty(),
                    synonyms = row.optionalStringList("synonyms"),
                    activeOn = row.optionalStringList("active_on"),
                )
            }

            return SourcesCatalog(
                version = version,
                waiting = waiting,
                syncs = syncs,
                categories = categories,
                importers = importers,
                devices = devices,
                devicesUnavailable = devicesUnavailable,
                deviceSources = deviceSources,
            )
        }
    }
}

/**
 * Normalizes a paired device client ID or certificate fingerprint for equality comparison across
 * `sha256:`-prefixed and bare lowercase hex forms. Returns empty string for blank input.
 */
fun normalizeClientId(raw: String?): String {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    return trimmed.lowercase(Locale.US).removePrefix("sha256:").trim()
}

/** Strict ASCII `YYYYMMDD_HHMMSS` import identifier used by `/app/import/<id>`. */
fun isValidCatalogImportId(raw: String?): Boolean {
    if (raw == null || raw.length != 15 || raw[8] != '_') return false
    for (i in 0 until 15) {
        if (i == 8) continue
        if (raw[i] !in '0'..'9') return false
    }
    return true
}

private fun Map<*, *>.requirePositiveInt(key: String): Int {
    val number = this[key] as? Number
        ?: throw IllegalArgumentException("catalog field '$key' must be an integer")
    val asLong = number.toLong()
    require(asLong >= 1L && asLong <= Int.MAX_VALUE && number.toDouble() == asLong.toDouble()) {
        "catalog field '$key' must be a positive integer"
    }
    return asLong.toInt()
}

private fun Map<*, *>.optionalNonNegativeInt(key: String): Int {
    val raw = this[key] ?: return 0
    val number = raw as? Number
        ?: throw IllegalArgumentException("catalog field '$key' must be a number")
    val asLong = number.toLong()
    require(asLong >= 0L && asLong <= Int.MAX_VALUE && number.toDouble() == asLong.toDouble()) {
        "catalog field '$key' must be a non-negative integer"
    }
    return asLong.toInt()
}

private fun Map<*, *>.optionalNonNegativeLong(key: String): Long? {
    val raw = this[key] ?: return null
    val number = raw as? Number
        ?: throw IllegalArgumentException("catalog field '$key' must be a number or null")
    val asLong = number.toLong()
    require(asLong >= 0L && number.toDouble() == asLong.toDouble()) {
        "catalog field '$key' must be a non-negative integer"
    }
    return asLong
}

private fun Map<*, *>.requireNonBlankString(key: String): String {
    val value = this[key] as? String
        ?: throw IllegalArgumentException("catalog field '$key' must be a string")
    require(value.isNotBlank()) { "catalog field '$key' must not be blank" }
    return value
}

private fun Map<*, *>.optionalString(key: String): String? {
    val raw = this[key] ?: return null
    return raw as? String
        ?: throw IllegalArgumentException("catalog field '$key' must be a string or null")
}

private fun Map<*, *>.optionalBoolean(key: String): Boolean {
    val raw = this[key] ?: return false
    return raw as? Boolean
        ?: throw IllegalArgumentException("catalog field '$key' must be a boolean")
}

private fun Map<*, *>.optionalStringList(key: String): List<String> {
    val raw = this[key] ?: return emptyList()
    val list = raw as? List<*>
        ?: throw IllegalArgumentException("catalog field '$key' must be a list")
    return list.map { item ->
        item as? String
            ?: throw IllegalArgumentException("catalog field '$key' entries must be strings")
    }
}

private fun Map<*, *>.optionalObjectList(key: String): List<Map<*, *>> {
    val raw = this[key] ?: return emptyList()
    val list = raw as? List<*>
        ?: throw IllegalArgumentException("catalog field '$key' must be a list")
    return list.map { item ->
        item as? Map<*, *>
            ?: throw IllegalArgumentException("catalog field '$key' entries must be objects")
    }
}
