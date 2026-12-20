// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.CatalogDevice
import app.solstone.core.pl.CatalogDeviceSource
import app.solstone.core.pl.CatalogStagedReview
import app.solstone.core.pl.SourcesCatalog
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.core.watch.courier.WatchSourcePageModel
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneDeckPartitionAndCatalogLogicTest {
    private fun src(id: String, state: SourceState, wish: SourceWish = if (state == SourceState.ON) SourceWish.On else SourceWish.Off) =
        SourceStatus(id, wish, state, ReasonCode.NONE)

    @Test
    fun freshZeroActiveDeckKeepsInteractiveTilesAndHidesOffBackgroundFeeders() {
        val sources = listOf(
            src("audio", SourceState.OFF),
            src("camera", SourceState.OFF),
            src("location", SourceState.OFF),
            src("screen", SourceState.READY_TO_SET_UP),
            src("calendar", SourceState.READY_TO_SET_UP),
            src("obsidian", SourceState.READY_TO_SET_UP),
            src("screenshots", SourceState.READY_TO_SET_UP),
            src("folders", SourceState.READY_TO_SET_UP),
        )
        val result = partitionDeckSources(sources)
        assertEquals(listOf("audio", "camera", "screen"), result.gridSources.map { it.sourceId })
        assertTrue(result.quietSources.isEmpty())
        val local = partitionDeckSources(sources, localStart = true)
        assertEquals(listOf("audio", "screen", "location"), local.gridSources.map { it.sourceId })
        assertTrue(local.quietSources.isEmpty())
    }

    @Test
    fun smallActiveSetDoesNotFoldAwkwardly() {
        val sources = listOf(
            src("audio", SourceState.ON),
            src("camera", SourceState.ON),
            src("screen", SourceState.OFF),
            src("location", SourceState.ON),
            src("calendar", SourceState.ON),
            src("obsidian", SourceState.READY_TO_SET_UP),
        )
        // 4 active total, 2 healthy background feeders -> stays unfolded.
        val result = partitionDeckSources(sources)
        assertEquals(listOf("audio", "camera", "screen", "location", "calendar"), result.gridSources.map { it.sourceId })
        assertTrue(result.quietSources.isEmpty())
    }

    @Test
    fun foldsHealthyBackgroundFeedersWhenMoreThanTwoOrTotalActiveAtLeastFive() {
        // Case A: > 2 healthy background feeders even with interactive off (3 total active)
        val threeBg = listOf(
            src("audio", SourceState.OFF),
            src("camera", SourceState.OFF),
            src("screen", SourceState.OFF),
            src("location", SourceState.ON),
            src("calendar", SourceState.ON),
            src("obsidian", SourceState.ON),
        )
        val resA = partitionDeckSources(threeBg)
        assertEquals(listOf("audio", "camera", "screen"), resA.gridSources.map { it.sourceId })
        assertEquals(listOf("location", "calendar", "obsidian"), resA.quietSources.map { it.sourceId })

        // Case B: >= 5 total active (3 interactive + 2 healthy bg)
        val fiveTotal = listOf(
            src("audio", SourceState.ON),
            src("camera", SourceState.ON),
            src("screen", SourceState.ON),
            src("location", SourceState.ON),
            src("calendar", SourceState.ON),
        )
        val resB = partitionDeckSources(fiveTotal)
        assertEquals(listOf("audio", "camera", "screen"), resB.gridSources.map { it.sourceId })
        assertEquals(listOf("location", "calendar"), resB.quietSources.map { it.sourceId })
        val local = partitionDeckSources(fiveTotal, localStart = true)
        assertEquals(listOf("audio", "screen", "location", "camera"), local.gridSources.map { it.sourceId })
        assertEquals(listOf("calendar"), local.quietSources.map { it.sourceId })
    }

    @Test
    fun backgroundFaultPausedSettingUpAndFoldersSettingUpPromoteOutOfQuietFold() {
        val sources = listOf(
            src("audio", SourceState.ON),
            src("camera", SourceState.OFF),
            src("screen", SourceState.OFF),
            src("location", SourceState.NEEDS_ATTENTION, SourceWish.On),
            src("calendar", SourceState.PAUSED, SourceWish.On),
            src("obsidian", SourceState.ON),
            src("screenshots", SourceState.ON),
            src("folders", SourceState.READY_TO_SET_UP), // raw is READY_TO_SET_UP, effective override is SETTING_UP
        )
        val result = partitionDeckSources(sources, foldersEffectiveState = SourceState.SETTING_UP)
        assertEquals(
            listOf("audio", "camera", "screen", "location", "calendar", "folders"),
            result.gridSources.map { it.sourceId },
        )
        assertEquals(listOf("obsidian", "screenshots"), result.quietSources.map { it.sourceId })
    }

    @Test
    fun healthyIdleWatchStaysQuietWhileHardwareFaultWatchPromotes() {
        val base = listOf(
            src("audio", SourceState.OFF),
            src("camera", SourceState.OFF),
            src("screen", SourceState.OFF),
            src("location", SourceState.ON),
            src("calendar", SourceState.ON),
            src(WatchCourierStrings.WATCH, SourceState.ON),
        )
        val staleIdleWatch = WatchSourcePageModel(isSilenceStale = true, notice = "journal offline")
        val folded = partitionDeckSources(base, watchPage = staleIdleWatch)
        assertEquals(listOf("location", "calendar", WatchCourierStrings.WATCH), folded.quietSources.map { it.sourceId })

        val lowStorageWatch = WatchSourcePageModel(storageLow = true)
        val promoted = partitionDeckSources(base, watchPage = lowStorageWatch)
        assertTrue(WatchCourierStrings.WATCH in promoted.gridSources.map { it.sourceId })
        assertFalse(WatchCourierStrings.WATCH in promoted.quietSources.map { it.sourceId })
    }

    @Test
    fun otherDeviceSourcesExcludeSelfCidAndBlankLabelsAndPreserveOtherPairedDevices() {
        val catalog = SourcesCatalog(
            version = 1,
            devices = listOf(
                CatalogDevice("sha256:self01", "My Pixel", "android", "phone", activeSources = listOf("audio", "obsidian")),
                CatalogDevice("sha256:mac01", "MacBook Pro", "macos", "mac", activeSources = listOf("terminal", "obsidian")),
                CatalogDevice("sha256:blank01", "   ", "linux", "computer", activeSources = listOf("terminal")),
            ),
            deviceSources = listOf(
                CatalogDeviceSource("audio", "audio", "voice", "mic", listOf("android", "macos"), "all apps", activeOn = listOf("sha256:self01")),
                CatalogDeviceSource("obsidian", "Obsidian", "notes", "book-open", listOf("android", "macos"), "all apps", activeOn = listOf("sha256:self01", "sha256:mac01")),
                CatalogDeviceSource("terminal", "terminal", "shell", "terminal", listOf("macos", "linux", "windows"), "mac, windows, linux", activeOn = listOf("sha256:mac01", "sha256:blank01", "sha256:unknown")),
                CatalogDeviceSource("safari", "Safari", "browsing", "globe", listOf("ios", "ipados"), "iphone, ipad", activeOn = emptyList()),
            ),
        )
        // Bare hex self ID matches sha256:-prefixed self01.
        val rows = otherDeviceSourcesForCatalog(catalog, selfClientIds = setOf("SELF01"))
        assertEquals(listOf("obsidian", "terminal", "safari"), rows.map { it.slug })
        assertEquals(listOf("MacBook Pro"), rows[0].activeDevices.map { it.label })
        assertEquals(listOf("MacBook Pro"), rows[1].activeDevices.map { it.label })
        assertTrue(rows[2].activeDevices.isEmpty())
    }

    @Test
    fun unifiedSearchMatchesSynonymsFamiliesAndMultiTokenQueries() {
        assertTrue(catalogSearchMatches("wordpress", "old blogs", "WordPress", "Blogger"))
        assertTrue(catalogSearchMatches("day diary", "Day One", "diary", "journal"))
        assertTrue(catalogSearchMatches("mac terminal", "terminal", "MacBook Pro", "mac"))
        assertFalse(catalogSearchMatches("wordpress garmin", "old blogs", "WordPress"))
    }

    @Test
    fun importTileSummaryAndTapPrecedenceHonorFaultsOfflineQueueAndSingleStagedReview() {
        val remoteOne = CatalogStagedReview("20261204_120000", "day_one", "Day One", "export.zip", 10L, 4L, "/app/import/20261204_120000")
        val remoteTwo = CatalogStagedReview("20261204_121000", "ics", "Calendar", "cal.ics", null, null, "/app/import/20261204_121000")
        val invalidRemote = CatalogStagedReview("bad-id", "ics", "Bad", "bad.ics", null, null, "/app/import/bad-id")

        // Remote-only review visible even when local rows are empty; invalid ID filtered out.
        val cleanOnline = PhoneImportPaneState(journalOpenable = true, offline = false)
        val summary = importTileActiveSummary(cleanOnline, listOf(remoteOne, invalidRemote))
        assertNotNull(summary)
        assertEquals(ImportMarkerKind.READY_TO_REVIEW, summary.marker)
        assertEquals("Day One", summary.subLine)
        assertEquals(
            ImportTileTapAction.OpenStagedReview("/app/import/20261204_120000"),
            importTileTapAction(cleanOnline, listOf(remoteOne, invalidRemote)),
        )

        // Deduplicates matching local + remote review into 1 review -> still 1-tap jump.
        val matchingLocal = cleanOnline.copy(
            rows = listOf(PhoneImportRow("l1", "export.zip", ImportRowKind.READY_TO_REVIEW, importId = "20261204_120000")),
        )
        assertEquals(1, mergedStagedReviews(matchingLocal, listOf(remoteOne)).size)
        assertEquals(
            ImportTileTapAction.OpenStagedReview("/app/import/20261204_120000"),
            importTileTapAction(matchingLocal, listOf(remoteOne)),
        )

        // Two distinct staged reviews -> opens pane.
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(cleanOnline, listOf(remoteOne, remoteTwo)))

        // Offline -> opens pane even with 1 cached review.
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(cleanOnline.copy(offline = true), listOf(remoteOne)))

        // Local fault beats staged review on both tile summary and tap.
        val withFault = cleanOnline.copy(rows = listOf(PhoneImportRow("f1", "bad.zip", ImportRowKind.REFUSED, error = "refused")))
        assertEquals(ImportMarkerKind.NEEDS_ATTENTION, importTileActiveSummary(withFault, listOf(remoteOne))?.marker)
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(withFault, listOf(remoteOne)))

        // Non-paused WAITING, GOING_AGAIN, SENDING, interrupted, or active intake -> opens pane.
        val withWaiting = cleanOnline.copy(rows = listOf(PhoneImportRow("w1", "note.pdf", ImportRowKind.WAITING)))
        val withSending = cleanOnline.copy(rows = listOf(PhoneImportRow("s1", "big.zip", ImportRowKind.SENDING)))
        val withInterrupted = cleanOnline.copy(interrupted = true)
        val withIntake = cleanOnline.copy(intake = PhoneIntakeLine.Copying(0, 1))
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(withWaiting, listOf(remoteOne)))
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(withSending, listOf(remoteOne)))
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(withInterrupted, listOf(remoteOne)))
        assertEquals(ImportTileTapAction.OpenImportPane, importTileTapAction(withIntake, listOf(remoteOne)))

        // Interrupted with empty rows/reviews still surfaces NEEDS_ATTENTION on tile and hasNeedsAttention.
        assertTrue(withInterrupted.hasNeedsAttention)
        assertEquals(ImportMarkerKind.NEEDS_ATTENTION, importTileActiveSummary(withInterrupted, emptyList())?.marker)

        // attached_note_update-only and pairing/journal holds stay calm WAITING, never NEEDS_ATTENTION.
        val attachedNoteUpdateOnly = cleanOnline.copy(
            rows = listOf(PhoneImportRow("n1", "note.solnote", ImportRowKind.REFUSED, reasonCode = "attached_note_update")),
        )
        assertFalse(attachedNoteUpdateOnly.hasNeedsAttention)
        assertEquals(ImportMarkerKind.WAITING, importTileActiveSummary(attachedNoteUpdateOnly, emptyList())?.marker)

        for (hold in listOf(
            ImportRecentState.PAIRING_REFUSED,
            ImportRecentState.PAIRING_INCOMPLETE,
            ImportRecentState.JOURNAL_TOO_OLD,
        )) {
            val held = cleanOnline.copy(
                recent = hold,
                rows = listOf(PhoneImportRow("h1", "doc.pdf", ImportRowKind.WAITING)),
            )
            assertFalse(held.hasNeedsAttention)
            assertEquals(ImportMarkerKind.WAITING, importTileActiveSummary(held, emptyList())?.marker)
        }
    }

    @Test
    fun watchNeedsAttentionAndFoldersStorageFullPromoteOutOfQuietFold() {
        val base = listOf(
            src("audio", SourceState.OFF),
            src("camera", SourceState.OFF),
            src("screen", SourceState.OFF),
            src("location", SourceState.ON),
            src("calendar", SourceState.ON),
            src(WatchCourierStrings.WATCH, SourceState.ON),
            SourceStatus("folders", SourceWish.On, SourceState.NEEDS_ATTENTION, ReasonCode.STORAGE_FULL),
        )
        val garminFaultWatch = WatchSourcePageModel(needsAttention = true, notice = "watch fault")
        assertTrue(isWatchSourceAttention(garminFaultWatch))
        val promoted = partitionDeckSources(
            sources = base,
            foldersEffectiveState = SourceState.ON,
            watchPage = garminFaultWatch,
        )
        assertTrue(WatchCourierStrings.WATCH in promoted.gridSources.map { it.sourceId })
        assertTrue("folders" in promoted.gridSources.map { it.sourceId })
        assertFalse("folders" in promoted.quietSources.map { it.sourceId })
    }

    @Test
    fun journalGatedAddMoreRowLabelsOnlyInactiveGatedSourcesWhileUnpaired() {
        for (gated in listOf("screenshots", "calendar", "folders")) {
            assertTrue(isJournalGatedUnpairedRow(gated, null, journalConfirmed = false))
            assertTrue(isJournalGatedUnpairedRow(gated, SourceState.OFF, journalConfirmed = false))
            assertTrue(isJournalGatedUnpairedRow(gated, SourceState.READY_TO_SET_UP, journalConfirmed = false))
            assertFalse(isJournalGatedUnpairedRow(gated, SourceState.ON, journalConfirmed = false))
            assertFalse(isJournalGatedUnpairedRow(gated, SourceState.PAUSED, journalConfirmed = false))
            assertFalse(isJournalGatedUnpairedRow(gated, SourceState.NEEDS_ATTENTION, journalConfirmed = false))
            assertFalse(isJournalGatedUnpairedRow(gated, SourceState.READY_TO_SET_UP, journalConfirmed = true))
        }
        for (nonGated in listOf("audio", "screen", "location", "camera", "obsidian")) {
            assertFalse(isJournalGatedUnpairedRow(nonGated, SourceState.READY_TO_SET_UP, journalConfirmed = false))
        }
    }
}
