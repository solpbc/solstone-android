// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class InAppJournalRoutesTest {
    @Test
    fun admitsCanonicalInAppCatalogAndImportRoutes() {
        val valid = listOf(
            "/app/sources/",
            "/app/sources/email",
            "/app/sources/granola",
            "/app/sources/#add",
            "/app/sources/?add=calendar",
            "/app/sources/?add=ics#add",
            "/app/sources/?add=day_one#add",
            "/app/import/",
            "/app/import/20261204_120000",
            "/app/import/#guide/day_one",
            "/app/import/#guide/old_blogs",
            "/app/import/#guide/google-takeout",
            "/app/import/?action=drop",
            "/app/import/?source=chatgpt",
            "/app/today",
        )
        for (path in valid) {
            assertEquals(path, validInAppJournalOpenPath(path), "expected admitted: $path")
        }
    }

    @Test
    fun rejectsTraversalUnknownQueryFragmentsAndUnsafeInput() {
        val invalid = listOf(
            null,
            "",
            "/",
            "/sources/#add",
            "//evil.example/app/sources/",
            "/app/../secret",
            "/app/sources/..#add",
            "/app/sources/#other",
            "/app/sources/#add/extra",
            "/app/sources/?add=",
            "/app/sources/?add=UPPER",
            "/app/sources/?add=a&b=c",
            "/app/sources/?add=calendar#other",
            "/app/sources/?add=calendar#add#extra",
            "/app/import/#guide/",
            "/app/import/#guide/a/b",
            "/app/import/#guide/day_one?x=1",
            "/app/import/?action=other",
            "/app/import/?source=bad%20slug",
            "/app/import/?foo=bar",
            "/app/sources/\n#add",
            "/app/sources/\\#add",
            "https://example.com/app/sources/#add",
        )
        for (path in invalid) {
            assertNull(validInAppJournalOpenPath(path), "expected rejected: $path")
        }
    }

    @Test
    fun extractsCanonicalQueryAndFragmentFromVisitedUrls() {
        assertEquals(
            "/app/import/#guide/day_one",
            visitedInAppJournalPathFromUrl("http://127.0.0.1:41234/app/import/#guide/day_one"),
        )
        assertEquals(
            "/app/sources/?add=ics#add",
            visitedInAppJournalPathFromUrl("http://127.0.0.1:41234/app/sources/?add=ics#add"),
        )
        assertEquals(
            "/app/sources/#add",
            visitedInAppJournalPathFromUrl("http://127.0.0.1:41234/app/sources/#add"),
        )
        // Unknown query drops back to safe base path rather than failing rotation restore.
        assertEquals(
            "/app/sources/",
            visitedInAppJournalPathFromUrl("http://127.0.0.1:41234/app/sources/?unknown=1"),
        )
        assertNull(visitedInAppJournalPathFromUrl("http://127.0.0.1:41234/outside"))
    }

    @Test
    fun safeCatalogHrefFallsBackWhenInvalid() {
        assertEquals("/app/import/#guide/day_one", safeCatalogHref("/app/import/#guide/day_one", "/app/import/"))
        assertEquals("/app/import/", safeCatalogHref("/app/import/?bad=1", "/app/import/"))
        assertEquals("/app/sources/", safeCatalogHref("", "/app/sources/"))
    }
}
