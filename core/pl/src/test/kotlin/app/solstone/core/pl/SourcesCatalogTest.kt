// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SourcesCatalogTest {
    @Test
    fun parsesFullJournalCatalogPayloadWithNullablePreviewFields() {
        val catalog = SourcesCatalog.parse(REALISTIC_PAYLOAD)
        assertEquals(1, catalog.version)
        assertEquals(1, catalog.waiting.repairsCount)
        assertEquals(2, catalog.waiting.activeUploadsCount)
        assertEquals(2, catalog.waiting.stagedReviews.size)

        val firstReview = catalog.waiting.stagedReviews[0]
        assertEquals("20261204_120000", firstReview.id)
        assertEquals("day_one", firstReview.source)
        assertEquals("Day One", firstReview.displayName)
        assertEquals("dayone-export.zip", firstReview.fileName)
        assertEquals(42L, firstReview.days)
        assertEquals(18L, firstReview.thoughts)
        assertEquals("/app/import/20261204_120000", firstReview.href)

        val pendingPreview = catalog.waiting.stagedReviews[1]
        assertEquals("20261204_121500", pendingPreview.id)
        assertNull(pendingPreview.days)
        assertNull(pendingPreview.thoughts)

        assertEquals(listOf("email", "granola"), catalog.syncs.map { it.slug })
        assertEquals("attention", catalog.syncs[0].status)
        assertEquals("/app/sources/email", catalog.syncs[0].href)
        assertEquals(listOf("gmail", "imap"), catalog.syncs[0].synonyms)

        assertEquals(listOf("popular", "blogs"), catalog.categories.map { it.slug })

        assertEquals(3, catalog.importers.size)
        val oldBlogs = catalog.importers.first { it.slug == "old_blogs" }
        assertEquals("rss", oldBlogs.icon)
        assertEquals(listOf("WordPress", "Blogger", "Tumblr"), oldBlogs.family)
        assertEquals(".xml,.zip", oldBlogs.accept)
        assertTrue(oldBlogs.popular)
        assertFalse(oldBlogs.heavyDesktop)
        assertEquals("/app/import/#guide/old_blogs", oldBlogs.href)

        val appleHealth = catalog.importers.first { it.slug == "apple_health" }
        assertEquals("heart-pulse", appleHealth.icon)
        assertTrue(appleHealth.heavyDesktop)

        assertFalse(catalog.devicesUnavailable)
        assertEquals(2, catalog.devices.size)
        assertEquals("sha256:aaaa", catalog.devices[0].clientId)
        assertEquals("2026-12-04T10:00:00Z", catalog.devices[0].lastSeenAt)
        assertNull(catalog.devices[1].lastSeenAt)

        assertEquals(listOf("audio", "terminal"), catalog.deviceSources.map { it.slug })
        assertEquals(listOf("sha256:bbbb"), catalog.deviceSources[1].activeOn)
    }

    @Test
    fun rejectsMalformedOrUnsupportedPayload() {
        assertFailsWith<IllegalArgumentException> { SourcesCatalog.parse("[]") }
        assertFailsWith<IllegalArgumentException> { SourcesCatalog.parse("{}") }
        assertFailsWith<IllegalArgumentException> { SourcesCatalog.parse("""{"version":0}""") }
        assertFailsWith<IllegalArgumentException> { SourcesCatalog.parse("""{"version":"1"}""") }
        assertFailsWith<IllegalArgumentException> {
            SourcesCatalog.parse("""{"version":1,"syncs":[{"slug":""}]}""")
        }
        assertFailsWith<IllegalArgumentException> {
            SourcesCatalog.parse("""{"version":1,"waiting":{"staged_reviews":[{"id":"20261204_120000","days":-1}]}}""")
        }
    }

    @Test
    fun normalizesClientIdsAcrossPrefixAndCase() {
        assertEquals("0123abcd", normalizeClientId("sha256:0123ABCD"))
        assertEquals("0123abcd", normalizeClientId("  SHA256:0123abcd  "))
        assertEquals("0123abcd", normalizeClientId("0123abcd"))
        assertEquals("", normalizeClientId("   "))
        assertEquals("", normalizeClientId(null))
    }

    @Test
    fun validatesStrictAsciiImportIds() {
        assertTrue(isValidCatalogImportId("20261204_120000"))
        assertFalse(isValidCatalogImportId(null))
        assertFalse(isValidCatalogImportId(""))
        assertFalse(isValidCatalogImportId("20261204_12000"))
        assertFalse(isValidCatalogImportId("20261204-120000"))
        assertFalse(isValidCatalogImportId("20261204_12000a"))
        assertFalse(isValidCatalogImportId("../20261204_120000"))
    }

    companion object {
        private val REALISTIC_PAYLOAD = """
        {
          "version": 1,
          "waiting": {
            "repairs_count": 1,
            "active_uploads_count": 2,
            "staged_reviews": [
              {
                "id": "20261204_120000",
                "source": "day_one",
                "display_name": "Day One",
                "file_name": "dayone-export.zip",
                "days": 42,
                "thoughts": 18,
                "href": "/app/import/20261204_120000"
              },
              {
                "id": "20261204_121500",
                "source": "apple_health",
                "display_name": "Apple Health",
                "file_name": "export.zip",
                "days": null,
                "thoughts": null,
                "href": "/app/import/20261204_121500"
              }
            ]
          },
          "syncs": [
            {
              "slug": "email",
              "name": "email",
              "description": "bring in messages from Gmail or IMAP",
              "icon": "mail",
              "status": "attention",
              "status_label": "needs sign-in",
              "href": "/app/sources/email",
              "synonyms": ["gmail", "imap"]
            },
            {
              "slug": "granola",
              "name": "Granola",
              "description": "meeting notes from Granola",
              "icon": "file-text",
              "status": "connected",
              "status_label": "connected",
              "href": "/app/sources/granola",
              "synonyms": ["meetings", "notes"]
            }
          ],
          "categories": [
            {"slug": "popular", "label": "popular"},
            {"slug": "blogs", "label": "blogs"}
          ],
          "importers": [
            {
              "slug": "day_one",
              "name": "Day One",
              "description": "past journal entries",
              "icon": "book",
              "scope_label": "one-time import",
              "categories": ["popular", "journals"],
              "synonyms": ["diary", "journal"],
              "family": [],
              "popular": true,
              "heavy_desktop": false,
              "has_guide": true,
              "accept": ".zip,.json",
              "href": "/app/import/#guide/day_one"
            },
            {
              "slug": "old_blogs",
              "name": "old blogs",
              "description": "bring in past blog exports",
              "icon": "rss",
              "scope_label": "one-time import",
              "categories": ["popular", "blogs"],
              "synonyms": ["blog", "posts"],
              "family": ["WordPress", "Blogger", "Tumblr"],
              "popular": true,
              "heavy_desktop": false,
              "has_guide": true,
              "accept": ".xml,.zip",
              "href": "/app/import/#guide/old_blogs"
            },
            {
              "slug": "apple_health",
              "name": "Apple Health",
              "description": "workouts, sleep, and body records",
              "icon": "heart-pulse",
              "scope_label": "one-time import",
              "categories": ["fitness"],
              "synonyms": ["health", "workouts"],
              "family": [],
              "popular": false,
              "heavy_desktop": true,
              "has_guide": true,
              "accept": ".zip,.xml",
              "href": "/app/import/#guide/apple_health"
            }
          ],
          "devices": [
            {
              "client_id": "sha256:aaaa",
              "label": "Pixel",
              "platform": "android",
              "kind": "phone",
              "last_seen_at": "2026-12-04T10:00:00Z",
              "active_sources": ["audio"]
            },
            {
              "client_id": "sha256:bbbb",
              "label": "MacBook Pro",
              "platform": "macos",
              "kind": "mac",
              "last_seen_at": null,
              "active_sources": ["terminal"]
            }
          ],
          "devices_unavailable": false,
          "device_sources": [
            {
              "slug": "audio",
              "name": "audio",
              "description": "ambient voice and notes",
              "icon": "mic",
              "platforms": ["ios", "android", "macos"],
              "scope_label": "all apps",
              "synonyms": ["microphone", "voice"],
              "active_on": ["sha256:aaaa"]
            },
            {
              "slug": "terminal",
              "name": "terminal",
              "description": "command-line sessions",
              "icon": "terminal",
              "platforms": ["macos", "linux", "windows"],
              "scope_label": "mac, windows, linux",
              "synonyms": ["tmux", "shell"],
              "active_on": ["sha256:bbbb"]
            }
          ]
        }
        """.trimIndent()
    }
}
