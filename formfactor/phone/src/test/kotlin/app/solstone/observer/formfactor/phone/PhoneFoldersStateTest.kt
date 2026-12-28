// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.folders.CollectionAttention
import app.solstone.core.folders.CollectionRangeEstimate
import app.solstone.core.folders.FacetsAvailability
import app.solstone.core.folders.FolderAttention
import app.solstone.core.folders.FolderInterpretation
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.FolderSummary
import app.solstone.core.folders.PhotoCollectionCounts
import app.solstone.core.folders.PhotoCollectionRef
import app.solstone.core.folders.PhotoCollectionState
import app.solstone.core.folders.PhotoCollectionStatus
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.SourceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneFoldersStateTest {
    private fun summary(
        id: String,
        mode: FolderMode,
        attention: FolderAttention? = null,
        pausedByApp: Boolean = false,
        kinds: FolderKinds = FolderKinds(),
        waiting: Int = 0,
        photoPathOptedIn: Boolean = false,
        photoInterpretation: FolderInterpretation = FolderInterpretation.MIXED,
        keepOriginals: Boolean = false,
        photoHistoryOptedIn: Boolean = false,
        hasHeldOutPhotoHistory: Boolean = false,
        photoStatus: PhotoCollectionStatus? = null,
        photoScannedCount: Long = 0L,
        photoScanning: Boolean = false,
        photoPendingWantedCount: Int = 0,
    ) = FolderSummary(
        id = id,
        treeUri = "content://tree/$id",
        name = id,
        label = id,
        mode = mode,
        returning = false,
        kinds = kinds,
        facet = null,
        overlap = null,
        attention = attention,
        selectedSpan = FolderSpan.LAST_30_DAYS,
        preview = null,
        backfillDone = 0L,
        backfillTotal = 0L,
        waiting = waiting,
        itemsTakenIn = 0L,
        lastTakenInMs = null,
        lastCheckedMs = null,
        cantRead = 0L,
        fallbackToDetails = 0L,
        pausedByApp = pausedByApp,
        photoPathOptedIn = photoPathOptedIn,
        photoInterpretation = photoInterpretation,
        keepOriginals = keepOriginals,
        photoHistoryOptedIn = photoHistoryOptedIn,
        hasHeldOutPhotoHistory = hasHeldOutPhotoHistory,
        photoStatus = photoStatus,
        photoScannedCount = photoScannedCount,
        photoScanning = photoScanning,
        photoPendingWantedCount = photoPendingWantedCount,
    )

    private fun photoStatus(
        folderId: String = "camera",
        state: PhotoCollectionState = PhotoCollectionState.ON,
        substate: String = "steady",
        counts: PhotoCollectionCounts = PhotoCollectionCounts(),
        historyEstimates: Map<String, CollectionRangeEstimate> = emptyMap(),
        attention: CollectionAttention? = null,
    ) = PhotoCollectionStatus(
        contractVersion = 1,
        collection = PhotoCollectionRef.Folder(deviceCid = "cid-phone", folderId = folderId),
        displayName = folderId,
        state = state,
        substate = substate,
        interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
        keepOriginals = false,
        counts = counts,
        historyEstimates = historyEstimates,
        attention = attention,
    )

    @Test
    fun tileStateFollowsWorstSignalWinsAndCarriesNoSwitch() {
        assertFalse(sourceEarnsSwitch("folders"))
        assertEquals(SourceState.READY_TO_SET_UP, foldersTileState(PhoneFoldersState()))
        assertNull(foldersSourceSubLine(PhoneFoldersState(), paired = true))

        val allOff = PhoneFoldersState(folders = listOf(summary("a", FolderMode.OFF)))
        assertEquals(SourceState.OFF, foldersTileState(allOff))

        val pausedAndOff = PhoneFoldersState(
            folders = listOf(summary("a", FolderMode.OFF), summary("b", FolderMode.PAUSED)),
        )
        assertEquals(SourceState.PAUSED, foldersTileState(pausedAndOff))

        val onAndPaused = PhoneFoldersState(
            folders = listOf(summary("a", FolderMode.PAUSED), summary("b", FolderMode.ON)),
        )
        assertEquals(SourceState.ON, foldersTileState(onAndPaused))

        val settingUpAndOn = PhoneFoldersState(
            folders = listOf(summary("a", FolderMode.ON), summary("b", FolderMode.SETTING_UP)),
        )
        assertEquals(SourceState.SETTING_UP, foldersTileState(settingUpAndOn))

        val attentionAndSettingUp = PhoneFoldersState(
            folders = listOf(
                summary("a", FolderMode.SETTING_UP),
                summary("b", FolderMode.ON, attention = FolderAttention.PERMISSION_LOST),
            ),
        )
        assertEquals(SourceState.NEEDS_ATTENTION, foldersTileState(attentionAndSettingUp))
    }

    @Test
    fun aJournalThatAnswersWithoutListingFoldersNeedsAnUpdate() {
        val tooOld = folderFacetNote(
            facets = emptyList(),
            facetsState = FacetsAvailability.UNAVAILABLE,
            paired = true,
            offline = false,
            capability = false,
        )
        assertEquals(phoneText("android.folders.facet.journal.update"), tooOld)

        val unreachable = folderFacetNote(
            facets = emptyList(),
            facetsState = FacetsAvailability.UNAVAILABLE,
            paired = true,
            offline = false,
            capability = null,
        )
        assertEquals(phoneText("android.folders.facet.offline"), unreachable)
    }

    @Test
    fun folderDetailRouteRoundTripsThroughCodec() {
        val route = PhoneRoute.FolderDetail("downloads-a1b2c3d4")
        val encoded = encodePhoneRoute(route)
        assertEquals(route, decodePhoneRoute(encoded))
    }

    @Test
    fun everyPhoneTextKeyInPhoneFoldersPaneExistsInCatalog() {
        val source = java.io.File("src/main/kotlin/app/solstone/observer/formfactor/phone/PhoneFoldersPane.kt")
            .readText()
        val keys = Regex("""phoneText\(\s*"([^"]+)"""").findAll(source).map { it.groupValues[1] }.toSet()
        kotlin.test.assertTrue(keys.isNotEmpty())
        val sampleArgs = arrayOf<Pair<String, Any?>>(
            "folder" to "Downloads",
            "other" to "Obsidian",
            "name" to "Work",
            "facet" to "Work",
            "first" to "Work",
            "second" to "Personal",
            "count" to 2,
            "on" to 1,
            "paused" to 1,
            "done" to 1,
            "total" to 3,
            "items" to "3 items",
            "start" to "Nov 1",
            "end" to "Nov 27",
            "content" to "2 files",
            "meta" to "1 other",
            "size" to "12 kB",
            "segments" to "~1 segment",
            "days" to "1 day",
            "thoughts" to "~1 thought",
            "received" to 2L,
            "selected" to 5L,
            "inJournal" to 3L,
        )
        for (key in keys) {
            val resolved = app.solstone.core.i18n.phoneText(key, *sampleArgs)
            kotlin.test.assertTrue(resolved.isNotBlank(), "empty resolution for $key")
        }
    }

    @Test
    fun folderPhotosVisibilityRespectsCapabilityPhotosKindAndMode() {
        val uncoveredEstimates = mapOf(
            "30d" to CollectionRangeEstimate(
                photos = 18L,
                days = 7L,
                segments = 11L,
                thoughts = 9L,
                deltaPhotos = 18L,
                deltaDays = 7L,
                deltaSegments = 11L,
                deltaThoughts = 9L,
                covered = false,
            ),
        )
        val capableState = PhoneFoldersState(
            folderPhotosCapability = true,
            paired = true,
            offline = false,
        )

        // Legacy / unknown journal hides the entire folder-photo section.
        for (cap in listOf(null, false)) {
            val spec = resolveFolderPhotosUi(
                capableState.copy(folderPhotosCapability = cap),
                summary("cam", FolderMode.ON, photoPathOptedIn = true),
                journalOpenable = true,
            )
            assertFalse(spec.showSection)
            assertFalse(spec.showControls)
            assertFalse(spec.showStatusCard)
            assertFalse(spec.showScanOlderPhotos)
            assertFalse(spec.showPhoneHistoryBackfill)
            assertFalse(spec.showJournalLink)
            assertFalse(spec.showActivitySpanPhotoNote)
        }

        // Capable journal with Photos kind OFF keeps photo controls hidden.
        val photosOff = resolveFolderPhotosUi(
            capableState,
            summary("cam", FolderMode.ON, kinds = FolderKinds(photos = false), photoPathOptedIn = true),
            journalOpenable = true,
        )
        assertFalse(photosOff.showSection)

        // Folder turned OFF hides the section.
        val folderOff = resolveFolderPhotosUi(
            capableState,
            summary("cam", FolderMode.OFF, photoPathOptedIn = true),
            journalOpenable = true,
        )
        assertFalse(folderOff.showSection)

        // Brand-new setup opted in shows controls + activity-span note, hides status card.
        val setupOn = resolveFolderPhotosUi(
            capableState,
            summary("cam", FolderMode.SETTING_UP, photoPathOptedIn = true),
            journalOpenable = true,
        )
        assertTrue(setupOn.showSection)
        assertTrue(setupOn.showControls)
        assertFalse(setupOn.showStatusCard)
        assertFalse(setupOn.showScanOlderPhotos)
        assertFalse(setupOn.showPhoneHistoryBackfill)
        assertTrue(setupOn.showActivitySpanPhotoNote)

        // Existing folder opted out shows only the opt-in switch.
        val existingOff = resolveFolderPhotosUi(
            capableState,
            summary("cam", FolderMode.ON, photoPathOptedIn = false),
            journalOpenable = true,
        )
        assertTrue(existingOff.showSection)
        assertFalse(existingOff.showControls)
        assertFalse(existingOff.showStatusCard)
        assertFalse(existingOff.showActivitySpanPhotoNote)

        // Existing folder opted in with held-out older photos offers scan older photos only.
        val heldOut = resolveFolderPhotosUi(
            capableState,
            summary(
                "cam",
                FolderMode.ON,
                photoPathOptedIn = true,
                photoHistoryOptedIn = false,
                hasHeldOutPhotoHistory = true,
            ),
            journalOpenable = true,
        )
        assertTrue(heldOut.showStatusCard)
        assertTrue(heldOut.showScanOlderPhotos)
        assertFalse(heldOut.showPhoneHistoryBackfill)
        assertTrue(heldOut.showJournalLink)
        assertTrue(heldOut.showActivitySpanPhotoNote)

        // Scanned future-only folder with uncovered estimates offers estimate-backed backfill.
        val scannedWithEstimates = resolveFolderPhotosUi(
            capableState,
            summary(
                "cam",
                FolderMode.ON,
                photoPathOptedIn = true,
                photoHistoryOptedIn = false,
                hasHeldOutPhotoHistory = false,
                photoStatus = photoStatus(historyEstimates = uncoveredEstimates),
            ),
            journalOpenable = true,
        )
        assertFalse(scannedWithEstimates.showScanOlderPhotos)
        assertTrue(scannedWithEstimates.showPhoneHistoryBackfill)
        assertTrue(scannedWithEstimates.showJournalLink)
        assertTrue(scannedWithEstimates.showActivitySpanPhotoNote)

        // Substate "choose" suppresses inline phone backfill in favor of opening the journal.
        val chooseSubstate = resolveFolderPhotosUi(
            capableState,
            summary(
                "cam",
                FolderMode.ON,
                photoPathOptedIn = true,
                photoHistoryOptedIn = false,
                photoStatus = photoStatus(
                    state = PhotoCollectionState.SETTING_UP,
                    substate = "choose",
                    historyEstimates = uncoveredEstimates,
                ),
            ),
            journalOpenable = true,
        )
        assertFalse(chooseSubstate.showPhoneHistoryBackfill)
        assertTrue(chooseSubstate.showJournalLink)

        // Unlocked history hides scan/backfill actions and activity-span isolation note.
        val unlocked = resolveFolderPhotosUi(
            capableState,
            summary(
                "cam",
                FolderMode.ON,
                photoPathOptedIn = true,
                photoHistoryOptedIn = true,
                photoStatus = photoStatus(historyEstimates = uncoveredEstimates),
            ),
            journalOpenable = false,
        )
        assertFalse(unlocked.showScanOlderPhotos)
        assertFalse(unlocked.showPhoneHistoryBackfill)
        assertFalse(unlocked.showActivitySpanPhotoNote)
        assertFalse(unlocked.showJournalLink)

        // Offline, paused, or attention suppresses active history triggers.
        val offline = resolveFolderPhotosUi(
            capableState.copy(offline = true),
            summary(
                "cam",
                FolderMode.ON,
                photoPathOptedIn = true,
                photoStatus = photoStatus(historyEstimates = uncoveredEstimates),
            ),
            journalOpenable = true,
        )
        assertFalse(offline.showPhoneHistoryBackfill)
        val attention = resolveFolderPhotosUi(
            capableState,
            summary(
                "cam",
                FolderMode.ON,
                attention = FolderAttention.PERMISSION_LOST,
                photoPathOptedIn = true,
                photoStatus = photoStatus(historyEstimates = uncoveredEstimates),
            ),
            journalOpenable = true,
        )
        assertFalse(attention.showPhoneHistoryBackfill)
        assertFalse(attention.showActivitySpanPhotoNote)
    }

    @Test
    fun tileAndRowSubLinesDistinguishDiscoveringFromReceivingAndKeepWaitingDisjoint() {
        val discoveringFolder = summary(
            id = "Camera",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoScanning = true,
            photoScannedCount = 42L,
        )
        val receivingFolder = summary(
            id = "Camera",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoStatus = photoStatus(
                counts = PhotoCollectionCounts(selected = 10L, received = 4L, inJournal = 2L, waitingOnDevice = 6L),
            ),
        )
        val disjointWaitingFolder = summary(
            id = "Camera",
            mode = FolderMode.ON,
            waiting = 2,
            photoPathOptedIn = true,
            photoPendingWantedCount = 3,
        )

        val discoveringState = PhoneFoldersState(
            folders = listOf(discoveringFolder),
            folderPhotosCapability = true,
            paired = true,
        )
        assertEquals(SourceState.ON, foldersTileState(discoveringState))
        assertEquals(
            phoneText("android.folders.photos.tile.discovering", "folder" to "Camera"),
            foldersSourceSubLine(discoveringState, paired = true),
        )
        assertEquals(
            phoneText(
                "android.source.shared.pair",
                "first" to sourceStateCopy(SourceState.ON),
                "second" to phoneText("android.folders.photos.row.discovering"),
            ),
            buildFolderRowSubLine(discoveringFolder, SourceState.ON, paired = true, capability = true, folderPhotosCapability = true),
        )

        val receivingState = PhoneFoldersState(
            folders = listOf(receivingFolder),
            folderPhotosCapability = true,
            paired = true,
        )
        assertEquals(
            phoneText("android.folders.photos.tile.receiving", "folder" to "Camera", "received" to 4L, "selected" to 10L),
            foldersSourceSubLine(receivingState, paired = true),
        )
        assertEquals(
            phoneText(
                "android.source.shared.pair",
                "first" to sourceStateCopy(SourceState.ON),
                "second" to phoneText("android.folders.photos.status.receiving", "received" to 4L, "selected" to 10L),
            ),
            buildFolderRowSubLine(receivingFolder, SourceState.ON, paired = true, capability = true, folderPhotosCapability = true),
        )

        // Home folders tile shows folder name(s), never sync-queue counts; list rows still show combined waiting.
        val waitingState = PhoneFoldersState(
            folders = listOf(disjointWaitingFolder),
            folderPhotosCapability = true,
            paired = true,
        )
        assertEquals("Camera", foldersSourceSubLine(waitingState, paired = true))
        assertEquals("Camera", foldersSourceSubLine(waitingState.copy(folderPhotosCapability = false), paired = true))
        assertEquals(
            phoneText(
                "android.source.shared.pair",
                "first" to sourceStateCopy(SourceState.ON),
                "second" to phoneText("android.folders.tile.waitingcount", "count" to 5),
            ),
            buildFolderRowSubLine(disjointWaitingFolder, SourceState.ON, paired = true, capability = true, folderPhotosCapability = true),
        )
        assertEquals(
            phoneText(
                "android.source.shared.pair",
                "first" to sourceStateCopy(SourceState.ON),
                "second" to phoneText("android.folders.tile.waitingcount", "count" to 2),
            ),
            buildFolderRowSubLine(disjointWaitingFolder, SourceState.ON, paired = true, capability = true, folderPhotosCapability = false),
        )
    }

    @Test
    fun folderPhotoAttentionRollsUpOnlyWhenPhotoCardIsActiveAndCapable() {
        val accessAttention = CollectionAttention(code = "folder_access_lost")
        val checkAttention = CollectionAttention(code = "scan_failed")
        val activePhotoAttention = summary(
            id = "Camera",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoStatus = photoStatus(attention = accessAttention),
        )
        val capable = PhoneFoldersState(
            folders = listOf(activePhotoAttention),
            folderPhotosCapability = true,
            paired = true,
        )
        assertEquals(SourceState.NEEDS_ATTENTION, folderSummaryState(activePhotoAttention, folderPhotosCapability = true))
        assertEquals(SourceState.NEEDS_ATTENTION, foldersTileState(capable))
        assertEquals(
            phoneText("android.folders.photos.attention.access", "folder" to "Camera"),
            foldersSourceSubLine(capable, paired = true),
        )
        assertTrue(
            buildFolderRowSubLine(activePhotoAttention, SourceState.NEEDS_ATTENTION, paired = true, capability = true, folderPhotosCapability = true)
                .contains(phoneText("android.folders.photos.attention.access", "folder" to "Camera")),
        )

        val activeCheckAttention = activePhotoAttention.copy(photoStatus = photoStatus(attention = checkAttention))
        assertEquals(
            phoneText("android.folders.photos.attention.check", "folder" to "Camera"),
            foldersSourceSubLine(capable.copy(folders = listOf(activeCheckAttention)), paired = true),
        )

        // Negative twins: OFF, SETTING_UP, !photoPathOptedIn, !kinds.photos, or capability != true stay calm.
        assertEquals(SourceState.ON, foldersTileState(capable.copy(folderPhotosCapability = false)))
        assertEquals(SourceState.ON, foldersTileState(capable.copy(folderPhotosCapability = null)))
        assertEquals(SourceState.OFF, foldersTileState(capable.copy(folders = listOf(activePhotoAttention.copy(mode = FolderMode.OFF)))))
        assertEquals(SourceState.SETTING_UP, foldersTileState(capable.copy(folders = listOf(activePhotoAttention.copy(mode = FolderMode.SETTING_UP)))))
        assertEquals(SourceState.ON, foldersTileState(capable.copy(folders = listOf(activePhotoAttention.copy(photoPathOptedIn = false)))))
        assertEquals(SourceState.ON, foldersTileState(capable.copy(folders = listOf(activePhotoAttention.copy(kinds = FolderKinds(photos = false))))))
    }

    @Test
    fun photoStatusPrimaryAndSecondaryLinesCoverAllCanonicalStates() {
        assertEquals(
            phoneText("android.folders.photos.status.discovering"),
            folderPhotosPrimaryStatus(summary("c", FolderMode.ON, photoPathOptedIn = true, photoScanning = true)),
        )
        assertEquals(
            phoneText("android.folders.photos.status.discovering.count", "count" to 15L),
            folderPhotosPrimaryStatus(
                summary("c", FolderMode.ON, photoPathOptedIn = true, photoScanning = true, photoScannedCount = 15L),
            ),
        )
        assertEquals(
            phoneText("android.folders.photos.status.scan.paused"),
            folderPhotosPrimaryStatus(
                summary(
                    "c",
                    FolderMode.ON,
                    photoPathOptedIn = true,
                    photoStatus = photoStatus(state = PhotoCollectionState.SETTING_UP, substate = "scan_paused"),
                ),
            ),
        )
        assertEquals(
            phoneText("android.folders.photos.status.choose"),
            folderPhotosPrimaryStatus(
                summary(
                    "c",
                    FolderMode.ON,
                    photoPathOptedIn = true,
                    photoStatus = photoStatus(state = PhotoCollectionState.SETTING_UP, substate = "choose"),
                ),
            ),
        )
        assertEquals(
            phoneText("android.folders.photos.status.waiting.new"),
            folderPhotosPrimaryStatus(summary("c", FolderMode.ON, photoPathOptedIn = true, photoHistoryOptedIn = false)),
        )
        assertEquals(
            phoneText("android.folders.photos.status.none"),
            folderPhotosPrimaryStatus(summary("c", FolderMode.ON, photoPathOptedIn = true, photoHistoryOptedIn = true)),
        )

        val richFolder = summary(
            id = "c",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoPendingWantedCount = 2,
            photoStatus = photoStatus(
                counts = PhotoCollectionCounts(
                    selected = 10L,
                    received = 10L,
                    pendingAnalysis = 3L,
                    inJournal = 7L,
                    waitingOnDevice = 0L,
                    unavailable = 1L,
                    selectedOriginals = 4L,
                    undated = 2L,
                ),
            ),
        )
        assertEquals(
            phoneText("android.folders.photos.status.counts", "inJournal" to 7L, "selected" to 10L),
            folderPhotosPrimaryStatus(richFolder),
        )
        assertEquals(
            listOf(
                phoneText("android.folders.photos.status.waiting.phone", "count" to 2L),
                phoneText("android.folders.photos.status.pending.journal", "count" to 3L),
                phoneText("android.folders.photos.status.unavailable", "count" to 1L),
                phoneText("android.folders.photos.status.originals", "count" to 4L),
                phoneText("android.folders.photos.status.undated", "count" to 2L),
            ),
            folderPhotosSecondaryLines(richFolder),
        )
    }

    @Test
    fun photoLocationAccessStateAndAutoPromptGatesHonorAllBoundaries() {
        assertEquals(
            PhotoLocationAccessState.NOT_AVAILABLE,
            resolvePhotoLocationAccessState(sdkInt = 25, granted = true, systemDialogRequested = false, shouldShowRationale = false),
        )
        for (api in 26..28) {
            assertEquals(
                PhotoLocationAccessState.GRANTED,
                resolvePhotoLocationAccessState(sdkInt = api, granted = false, systemDialogRequested = false, shouldShowRationale = false),
            )
        }
        for (api in listOf(29, 30, 31, 32, 33, 34, 36, 37)) {
            assertEquals(
                PhotoLocationAccessState.GRANTED,
                resolvePhotoLocationAccessState(sdkInt = api, granted = true, systemDialogRequested = true, shouldShowRationale = false),
            )
            assertEquals(
                PhotoLocationAccessState.CAN_REQUEST,
                resolvePhotoLocationAccessState(sdkInt = api, granted = false, systemDialogRequested = false, shouldShowRationale = false),
            )
            assertEquals(
                PhotoLocationAccessState.CAN_REQUEST,
                resolvePhotoLocationAccessState(sdkInt = api, granted = false, systemDialogRequested = true, shouldShowRationale = true),
            )
            assertEquals(
                PhotoLocationAccessState.OPEN_SETTINGS,
                resolvePhotoLocationAccessState(sdkInt = api, granted = false, systemDialogRequested = true, shouldShowRationale = false),
            )
        }

        // Pin resolvePhotoLocationCopyTier across every API boundary.
        assertEquals(PhotoLocationCopyTier.NONE, resolvePhotoLocationCopyTier(25))
        assertEquals(PhotoLocationCopyTier.NONE, resolvePhotoLocationCopyTier(26))
        assertEquals(PhotoLocationCopyTier.NONE, resolvePhotoLocationCopyTier(28))
        assertEquals(PhotoLocationCopyTier.API_29, resolvePhotoLocationCopyTier(29))
        assertEquals(PhotoLocationCopyTier.API_30_32, resolvePhotoLocationCopyTier(30))
        assertEquals(PhotoLocationCopyTier.API_30_32, resolvePhotoLocationCopyTier(31))
        assertEquals(PhotoLocationCopyTier.API_30_32, resolvePhotoLocationCopyTier(32))
        assertEquals(PhotoLocationCopyTier.API_33, resolvePhotoLocationCopyTier(33))
        assertEquals(PhotoLocationCopyTier.API_34_PLUS, resolvePhotoLocationCopyTier(34))
        assertEquals(PhotoLocationCopyTier.API_34_PLUS, resolvePhotoLocationCopyTier(37))

        // Pin exact literal i18n keys for every tier (including untouched API 34+ and safe NONE fallback).
        assertEquals(
            "android.folders.photos.locations.prompt.body.photos.media",
            photoLocationPromptBodyKey(PhotoLocationCopyTier.API_29),
        )
        assertEquals(
            "android.folders.photos.locations.prompt.body.photos.media",
            photoLocationPromptBodyKey(PhotoLocationCopyTier.API_30_32),
        )
        assertEquals(
            "android.folders.photos.locations.prompt.body.allow",
            photoLocationPromptBodyKey(PhotoLocationCopyTier.API_33),
        )
        assertEquals(
            "android.folders.photos.locations.prompt.body",
            photoLocationPromptBodyKey(PhotoLocationCopyTier.API_34_PLUS),
        )
        assertEquals(
            "android.folders.photos.locations.prompt.body",
            photoLocationPromptBodyKey(PhotoLocationCopyTier.NONE),
        )

        assertEquals(
            "android.folders.photos.locations.desc.may.omit",
            photoLocationCanRequestDescKey(PhotoLocationCopyTier.API_29),
        )
        assertEquals(
            "android.folders.photos.locations.desc.may.omit",
            photoLocationCanRequestDescKey(PhotoLocationCopyTier.API_30_32),
        )
        assertEquals(
            "android.folders.photos.locations.desc.may.omit",
            photoLocationCanRequestDescKey(PhotoLocationCopyTier.API_33),
        )
        assertEquals(
            "android.folders.photos.locations.desc",
            photoLocationCanRequestDescKey(PhotoLocationCopyTier.API_34_PLUS),
        )
        assertEquals(
            "android.folders.photos.locations.desc",
            photoLocationCanRequestDescKey(PhotoLocationCopyTier.NONE),
        )

        assertEquals(
            "android.folders.photos.locations.settings.desc.storage",
            photoLocationSettingsDescKey(PhotoLocationCopyTier.API_29),
        )
        assertEquals(
            "android.folders.photos.locations.settings.desc.files.media",
            photoLocationSettingsDescKey(PhotoLocationCopyTier.API_30_32),
        )
        assertEquals(
            "android.folders.photos.locations.settings.desc.allow",
            photoLocationSettingsDescKey(PhotoLocationCopyTier.API_33),
        )
        assertEquals(
            "android.folders.photos.locations.settings.desc",
            photoLocationSettingsDescKey(PhotoLocationCopyTier.API_34_PLUS),
        )
        assertEquals(
            "android.folders.photos.locations.settings.desc",
            photoLocationSettingsDescKey(PhotoLocationCopyTier.NONE),
        )

        // Every returned key across all tiers (including NONE) must exist in the compiled catalog.
        for (tier in PhotoLocationCopyTier.entries) {
            assertTrue(phoneText(photoLocationPromptBodyKey(tier)).isNotBlank())
            assertTrue(phoneText(photoLocationCanRequestDescKey(tier)).isNotBlank())
            assertTrue(phoneText(photoLocationSettingsDescKey(tier)).isNotBlank())
        }

        val localTree = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera"
        val cloudTree = "content://com.example.cloud.documents/tree/root"

        // API 26–28 (GRANTED) never auto-prompts.
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = resolvePhotoLocationAccessState(28, granted = false, systemDialogRequested = false, shouldShowRationale = false),
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )

        assertTrue(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = false,
                returning = false,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = true,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = cloudTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = localTree,
                kindsPhotos = false,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.OPEN_SETTINGS,
                prePromptHandled = false,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = true,
                requestInFlight = false,
            ),
        )
        assertFalse(
            shouldAutoPromptPhotoLocations(
                folderPhotosCapability = true,
                returning = false,
                treeUri = localTree,
                kindsPhotos = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                prePromptHandled = false,
                requestInFlight = true,
            ),
        )
    }

    @Test
    fun folderPhotosUiSpecGatesQuietRowAndKeepOriginalsLocationCopy() {
        val localSetup = summary("cam", FolderMode.SETTING_UP).copy(
            treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera",
            photoPathOptedIn = true,
        )
        val localActive = localSetup.copy(mode = FolderMode.ON)
        val cloudActive = localActive.copy(treeUri = "content://com.example.cloud.documents/tree/root")

        val setupFreshSpec = resolveFolderPhotosUi(
            state = PhoneFoldersState(
                folderPhotosCapability = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                photoLocationPrePromptHandled = false,
            ),
            folder = localSetup,
            journalOpenable = true,
        )
        assertFalse(setupFreshSpec.showPhotoLocationsRow)
        assertFalse(setupFreshSpec.keepOriginalsWithLocation)

        val setupAfterSkipSpec = resolveFolderPhotosUi(
            state = PhoneFoldersState(
                folderPhotosCapability = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                photoLocationPrePromptHandled = true,
            ),
            folder = localSetup,
            journalOpenable = true,
        )
        assertTrue(setupAfterSkipSpec.showPhotoLocationsRow)
        assertFalse(setupAfterSkipSpec.keepOriginalsWithLocation)

        val upgraderSpec = resolveFolderPhotosUi(
            state = PhoneFoldersState(
                folderPhotosCapability = true,
                photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                photoLocationPrePromptHandled = false,
            ),
            folder = localActive,
            journalOpenable = true,
        )
        assertTrue(upgraderSpec.showPhotoLocationsRow)
        assertFalse(upgraderSpec.keepOriginalsWithLocation)

        val grantedLocalSpec = resolveFolderPhotosUi(
            state = PhoneFoldersState(
                folderPhotosCapability = true,
                photoLocationState = PhotoLocationAccessState.GRANTED,
                photoLocationPrePromptHandled = true,
            ),
            folder = localActive,
            journalOpenable = true,
        )
        assertFalse(grantedLocalSpec.showPhotoLocationsRow)
        assertTrue(grantedLocalSpec.keepOriginalsWithLocation)

        val grantedCloudSpec = resolveFolderPhotosUi(
            state = PhoneFoldersState(
                folderPhotosCapability = true,
                photoLocationState = PhotoLocationAccessState.GRANTED,
                photoLocationPrePromptHandled = true,
            ),
            folder = cloudActive,
            journalOpenable = true,
        )
        assertFalse(grantedCloudSpec.showPhotoLocationsRow)
        assertFalse(grantedCloudSpec.keepOriginalsWithLocation)
    }

    @Test
    fun softwarePackagesPresentationVisibilityCapAndStaysNote() {
        // Hidden when zero packages, OFF, and not rechecking.
        val cleanSetup = summary("clean", FolderMode.SETTING_UP)
        assertFalse(resolveFolderSoftwarePackagesPresentation(cleanSetup, isSetup = true, expanded = false).visible)

        // Setup preview shows up to 4 paths directly and never shows stays-note.
        val fourPaths = listOf("a/node_modules", "b/venv", "c/target", "d/pkg")
        val setupWithFour = summary("four", FolderMode.SETTING_UP).copy(
            preview = app.solstone.core.folders.PreviewSummary(
                span = FolderSpan.LAST_30_DAYS,
                excludedPackages = fourPaths,
            ),
        )
        val pFour = resolveFolderSoftwarePackagesPresentation(setupWithFour, isSetup = true, expanded = false)
        assertTrue(pFour.visible)
        assertEquals(fourPaths, pFour.visiblePaths)
        assertNull(pFour.showAllCount)
        assertEquals("android.folders.software.off.note", pFour.noteKey)
        assertFalse(pFour.showStaysNote)

        // Setup preview caps 5+ paths at 3 + show all {count}; expanding reveals all.
        val fivePaths = fourPaths + "e/dist"
        val setupWithFive = setupWithFour.copy(
            preview = app.solstone.core.folders.PreviewSummary(
                span = FolderSpan.LAST_30_DAYS,
                excludedPackages = fivePaths,
            ),
        )
        val pFiveCollapsed = resolveFolderSoftwarePackagesPresentation(setupWithFive, isSetup = true, expanded = false)
        assertTrue(pFiveCollapsed.visible)
        assertEquals(fivePaths.take(3), pFiveCollapsed.visiblePaths)
        assertEquals(5, pFiveCollapsed.showAllCount)
        val showAllText = phoneText("android.folders.software.show.all", "count" to "5")
        assertTrue(showAllText.isNotBlank() && "5" in showAllText)
        val pFiveExpanded = resolveFolderSoftwarePackagesPresentation(setupWithFive, isSetup = true, expanded = true)
        assertEquals(fivePaths, pFiveExpanded.visiblePaths)
        assertNull(pFiveExpanded.showAllCount)

        // Returning folder in setup preview shows stays-note when OFF.
        val returningSetup = setupWithFour.copy(returning = true)
        assertTrue(resolveFolderSoftwarePackagesPresentation(returningSetup, isSetup = true, expanded = false).showStaysNote)

        // Active & paused folders show section; stays-note appears only when OFF.
        val activeOn = summary("act", FolderMode.ON).copy(includeSoftwarePackages = true)
        val pActiveOn = resolveFolderSoftwarePackagesPresentation(activeOn, isSetup = false, expanded = false)
        assertTrue(pActiveOn.visible)
        assertEquals("android.folders.software.on.note", pActiveOn.noteKey)
        assertFalse(pActiveOn.showStaysNote)

        val pausedRecheck = summary("pau", FolderMode.PAUSED).copy(softwarePackagesRechecking = true)
        val pPaused = resolveFolderSoftwarePackagesPresentation(pausedRecheck, isSetup = false, expanded = false)
        assertTrue(pPaused.visible)
        assertTrue(pPaused.rechecking)
        assertTrue(pPaused.showStaysNote)

        val offWithPkgs = summary("off", FolderMode.OFF).copy(excludedPackages = fourPaths)
        assertFalse(resolveFolderSoftwarePackagesPresentation(offWithPkgs, isSetup = false, expanded = false).visible)
    }
}
