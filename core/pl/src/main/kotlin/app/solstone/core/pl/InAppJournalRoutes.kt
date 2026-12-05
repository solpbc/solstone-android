// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

private val PLAIN_APP_PATH = Regex("^/[A-Za-z0-9._~/-]*$")
private val CATALOG_SLUG = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

/**
 * Validates trusted in-app deep links opened inside the journal sheet (`openJournalAt`,
 * `JournalSheetTarget.Path`, and configuration-change route restoration).
 *
 * Push notifications and outside links stay on the stricter push path validator that forbids `?`
 * and `#`. This in-app validator admits plain `/app/...` paths plus the exact canonical discovery
 * and import routes that carry query parameters or hash fragments:
 * - `/app/sources/`
 * - `/app/sources/<slug>`
 * - `/app/sources/#add`
 * - `/app/sources/?add=<slug>`
 * - `/app/sources/?add=<slug>#add`
 * - `/app/import/`
 * - `/app/import/<id>`
 * - `/app/import/#guide/<slug>`
 * - `/app/import/?action=drop`
 * - `/app/import/?source=<slug>`
 */
fun validInAppJournalOpenPath(raw: String?): String? {
    if (raw.isNullOrEmpty() || raw.length > 512) return null
    if (raw.any { it.code < 0x20 || it.code == 0x7F || it.isWhitespace() }) return null
    if (!raw.startsWith("/app/") || raw.startsWith("//")) return null
    if (raw.contains("..") || raw.contains("\\") || raw.contains("//")) return null

    if (PLAIN_APP_PATH.matches(raw)) {
        return raw
    }

    if (raw == "/app/sources/#add" || raw == "/app/import/?action=drop") {
        return raw
    }
    if (raw.startsWith("/app/sources/?add=")) {
        val tail = raw.removePrefix("/app/sources/?add=")
        val slug = tail.removeSuffix("#add")
        return if (CATALOG_SLUG.matches(slug)) raw else null
    }
    if (raw.startsWith("/app/import/#guide/")) {
        val slug = raw.removePrefix("/app/import/#guide/")
        return if (CATALOG_SLUG.matches(slug)) raw else null
    }
    if (raw.startsWith("/app/import/?source=")) {
        val slug = raw.removePrefix("/app/import/?source=")
        return if (CATALOG_SLUG.matches(slug)) raw else null
    }
    return null
}

/**
 * Extracts a safe in-app journal route (preserving canonical `?query` and `#fragment` when
 * admitted) from a visited journal sheet URL for configuration-change restoration.
 */
fun visitedInAppJournalPathFromUrl(url: String?): String? {
    if (url.isNullOrBlank()) return null
    val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return null
    val rawPath = uri.rawPath ?: return null
    val rawQuery = uri.rawQuery
    val rawFragment = uri.rawFragment
    val combined = buildString {
        append(rawPath)
        if (!rawQuery.isNullOrEmpty()) {
            append('?')
            append(rawQuery)
        }
        if (!rawFragment.isNullOrEmpty()) {
            append('#')
            append(rawFragment)
        }
    }
    return validInAppJournalOpenPath(combined) ?: validInAppJournalOpenPath(rawPath)
}

/**
 * Resolves a server-supplied catalog `href` against [validInAppJournalOpenPath], falling back to
 * [fallback] if the value is blank or outside the admitted route set.
 */
fun safeCatalogHref(href: String?, fallback: String): String =
    validInAppJournalOpenPath(href) ?: fallback
