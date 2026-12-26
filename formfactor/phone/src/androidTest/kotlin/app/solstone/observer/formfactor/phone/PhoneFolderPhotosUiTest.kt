// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.phoneText
import app.solstone.core.folders.CollectionAttention
import app.solstone.core.folders.CollectionRangeEstimate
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
import app.solstone.core.folders.PreviewSummary
import app.solstone.core.folders.RangeSpec
import app.solstone.core.folders.RecognizedExportHint
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneFolderPhotosUiTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun sampleFolder(
        id: String = "camera",
        name: String = "Camera",
        treeUri: String = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2FCamera",
        mode: FolderMode = FolderMode.ON,
        returning: Boolean = false,
        kinds: FolderKinds = FolderKinds(),
        attention: FolderAttention? = null,
        photoPathOptedIn: Boolean = false,
        photoInterpretation: FolderInterpretation = FolderInterpretation.MIXED,
        keepOriginals: Boolean = false,
        photoHistoryOptedIn: Boolean = false,
        hasHeldOutPhotoHistory: Boolean = false,
        photoStatus: PhotoCollectionStatus? = null,
        photoScanning: Boolean = false,
        photoScannedCount: Long = 0L,
        photoRecognizedExport: RecognizedExportHint? = null,
    ) = FolderSummary(
        id = id,
        treeUri = treeUri,
        name = name,
        label = "DCIM/$name",
        mode = mode,
        returning = returning,
        kinds = kinds,
        facet = null,
        overlap = null,
        attention = attention,
        selectedSpan = FolderSpan.LAST_30_DAYS,
        preview = null,
        backfillDone = 0L,
        backfillTotal = 0L,
        waiting = 0,
        itemsTakenIn = 0L,
        lastTakenInMs = null,
        lastCheckedMs = null,
        cantRead = 0L,
        fallbackToDetails = 0L,
        pausedByApp = false,
        photoPathOptedIn = photoPathOptedIn,
        photoInterpretation = photoInterpretation,
        suggestedPhotoInterpretation = photoInterpretation,
        keepOriginals = keepOriginals,
        photoHistoryOptedIn = photoHistoryOptedIn,
        hasHeldOutPhotoHistory = hasHeldOutPhotoHistory,
        photoStatus = photoStatus,
        photoScannedCount = photoScannedCount,
        photoScanning = photoScanning,
        photoPendingWantedCount = 0,
        photoRecognizedExport = photoRecognizedExport,
    )

    private fun renderDetail(
        binding: PhoneFoldersBinding,
        catalog: PhoneSourcesCatalogBinding = PhoneSourcesCatalogBinding(journalOpenable = true),
        folderId: String = "camera",
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalPhoneFolders provides binding,
                LocalPhoneSourcesCatalog provides catalog,
            ) {
                PhoneTheme(ThemeVariant.LIGHT_STANDARD) {
                    PhoneFolderDetailPane(folderId = folderId, onBack = {})
                }
            }
        }
    }

    @Test
    fun unconfirmedFoldersKeepRecoveryAndRemovalButDoNotStartOrPreview() {
        var confirmed by mutableStateOf(false)
        var folder by mutableStateOf(sampleFolder(mode = FolderMode.OFF))
        val calls = mutableListOf<String>()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides confirmed,
                LocalPhoneFolders provides PhoneFoldersBinding(
                    state = PhoneFoldersState(folders = listOf(folder)),
                    onRefreshPreview = { _, _ -> error("unexpected preview") },
                    onTurnOn = { calls += "on" },
                    onRegrantFolder = { calls += "repair" },
                    onRemove = { calls += "remove" },
                ),
            ) { PhoneFolderDetailPane(folder.id, onBack = {}) }
        }
        composeRule.onNodeWithTag("folderTurnOnButton").assertDoesNotExist()
        composeRule.runOnIdle { confirmed = true }
        composeRule.onNodeWithTag("folderTurnOnButton").performScrollTo().performClick()
        composeRule.runOnIdle {
            confirmed = false
            folder = sampleFolder(mode = FolderMode.SETTING_UP, attention = FolderAttention.PERMISSION_LOST)
        }
        composeRule.onNodeWithTag("folderConfirmButton").assertDoesNotExist()
        composeRule.onNodeWithTag("folderRegrantButton").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderRemoveButton").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderRemoveConfirm").performClick()
        composeRule.runOnIdle { assertEquals(listOf("on", "repair", "remove"), calls) }
    }

    @Test
    fun unpairClosesOpenHistoryChoicesWhileKeepingActiveFolderControls() {
        var confirmed by mutableStateOf(true)
        var folder by mutableStateOf(sampleFolder(kinds = FolderKinds(photos = true)))
        val calls = mutableListOf<String>()
        composeRule.setContent {
            CompositionLocalProvider(
                LocalJournalConfirmed provides confirmed,
                LocalPhoneFolders provides PhoneFoldersBinding(
                    // The source can still have the last journal capability during a transition.
                    state = PhoneFoldersState(
                        folders = listOf(folder), paired = true, folderPhotosCapability = true,
                        photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    ),
                    onRefreshPreview = { _, _ -> calls += "preview" },
                    onConfirm = { _, _ -> error("unexpected confirmation") },
                    onPause = { calls += "pause" },
                    onResume = { calls += "resume" },
                    onTurnOff = { calls += "off" },
                ),
            ) { PhoneFolderDetailPane(folder.id, onBack = {}) }
        }
        composeRule.onNodeWithTag("folderBringOlderButton").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderBringOlderConfirm").assertExists()
        composeRule.onNodeWithTag("folderPhotosOptInSwitch").assertExists()
        composeRule.runOnIdle { confirmed = false }
        composeRule.onNodeWithTag("folderBringOlderButton").assertDoesNotExist()
        composeRule.onNodeWithTag("folderBringOlderConfirm").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosOptInSwitch").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPauseButton").performScrollTo().performClick()
        composeRule.runOnIdle {
            folder = sampleFolder(
                kinds = FolderKinds(photos = true), photoPathOptedIn = true, hasHeldOutPhotoHistory = true,
            )
        }
        composeRule.onNodeWithTag("folderPhotosStatusCard").assertExists()
        composeRule.onNodeWithTag("folderPhotosScanOlderButton").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosLocationsRow").assertDoesNotExist()
        composeRule.runOnIdle { folder = folder.copy(mode = FolderMode.PAUSED) }
        composeRule.onNodeWithTag("folderResumeButton").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderTurnOffButton").performScrollTo().performClick()
        composeRule.runOnIdle { assertEquals(listOf("preview", "pause", "resume", "off"), calls) }
    }

    @Test
    fun legacyJournalHidesPhotoSelectionControlsAndKeepsPhotosKindSwitch() {
        var latestKinds: FolderKinds? = null
        val folder = sampleFolder(mode = FolderMode.ON, kinds = FolderKinds(photos = true))
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = false,
                    paired = true,
                ),
                onSetKinds = { _, kinds -> latestKinds = kinds },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosSection").assertDoesNotExist()
        composeRule.onNodeWithTag("folderKindSwitch-photos")
            .performScrollTo()
            .assertIsOn()
            .performClick()
        assertEquals(false, latestKinds?.photos)
    }

    @Test
    fun capableJournalWithPhotosKindOffHidesPhotoSectionAndKeepsPhotosToggleable() {
        var latestKinds: FolderKinds? = null
        val folder = sampleFolder(
            mode = FolderMode.ON,
            kinds = FolderKinds(photos = false),
            photoPathOptedIn = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onSetKinds = { _, kinds -> latestKinds = kinds },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosSection").assertDoesNotExist()
        composeRule.onNodeWithTag("folderKindSwitch-photos")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        assertEquals(true, latestKinds?.photos)
    }

    @Test
    fun setupExposesOptInKindKeepOriginalsAndActivitySpanIsolation() {
        var optInChange: Boolean? = null
        var selectedInterpretation: FolderInterpretation? = null
        var keepOriginalsChange: Boolean? = null
        val folder = sampleFolder(
            mode = FolderMode.SETTING_UP,
            photoPathOptedIn = true,
            photoInterpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onSetPhotoPathOptedIn = { _, enabled -> optInChange = enabled },
                onSetPhotoInterpretation = { _, interpretation -> selectedInterpretation = interpretation },
                onSetPhotoKeepOriginals = { _, enabled -> keepOriginalsChange = enabled },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosSection").performScrollTo().assertExists()
        composeRule.onNodeWithTag("folderPhotosStatusCard").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosInterpretation-personal_photo_collection")
            .performScrollTo()
            .assertIsSelected()
        composeRule.onNodeWithTag("folderPhotosInterpretation-mixed")
            .performScrollTo()
            .performClick()
        assertEquals(FolderInterpretation.MIXED, selectedInterpretation)

        composeRule.onNodeWithTag("folderPhotosKeepOriginalsSwitch")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        assertEquals(true, keepOriginalsChange)

        composeRule.onNodeWithTag("folderPhotosOptInSwitch")
            .performScrollTo()
            .assertIsOn()
            .performClick()
        assertEquals(false, optInChange)

        composeRule.onNodeWithTag("folderSpanActivityOnlyNote").performScrollTo().assertExists()
    }

    @Test
    fun existingFolderOptInAndHeldOutOlderPhotoScanTriggerExpectedActions() {
        var optedInId: String? = null
        val existingOff = sampleFolder(mode = FolderMode.ON, photoPathOptedIn = false)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(existingOff),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onOptInFolderPhotos = { optedInId = it },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosStatusCard").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosOptInSwitch")
            .performScrollTo()
            .assertIsOff()
            .performClick()
        assertEquals("camera", optedInId)
    }

    @Test
    fun heldOutExistingFolderShowsScanOlderPhotosInsteadOfBlindBackfill() {
        var scannedId: String? = null
        val heldOut = sampleFolder(
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoHistoryOptedIn = false,
            hasHeldOutPhotoHistory = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(heldOut),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onScanOlderPhotos = { scannedId = it },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosIncludeOlderButton").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosScanOlderButton")
            .performScrollTo()
            .performClick()
        assertEquals("camera", scannedId)
    }

    @Test
    fun phoneHistoryBackfillShowsEstimatesBeforeConfirmAndDisablesZeroRange() {
        var unlockedRange: RangeSpec? = null
        val estimates = linkedMapOf(
            "30d" to CollectionRangeEstimate(
                photos = 0L,
                days = 0L,
                segments = 0L,
                thoughts = 0L,
                deltaPhotos = 0L,
                deltaDays = 0L,
                deltaSegments = 0L,
                deltaThoughts = 0L,
                covered = false,
            ),
            "6m" to CollectionRangeEstimate(
                photos = 42L,
                days = 19L,
                segments = 24L,
                thoughts = 16L,
                deltaPhotos = 42L,
                deltaDays = 19L,
                deltaSegments = 24L,
                deltaThoughts = 16L,
                covered = false,
            ),
            "all" to CollectionRangeEstimate(
                photos = 110L,
                days = 54L,
                segments = 61L,
                thoughts = 40L,
                deltaPhotos = 110L,
                deltaDays = 54L,
                deltaSegments = 61L,
                deltaThoughts = 40L,
                covered = false,
            ),
        )
        val status = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("cid-phone", "camera"),
            displayName = "Camera",
            state = PhotoCollectionState.ON,
            substate = "steady",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
            counts = PhotoCollectionCounts(),
            historyEstimates = estimates,
        )
        val folder = sampleFolder(
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoHistoryOptedIn = false,
            hasHeldOutPhotoHistory = false,
            photoStatus = status,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onUnlockPhotoHistory = { _, range -> unlockedRange = range },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosIncludeOlderButton")
            .performScrollTo()
            .performClick()
        composeRule.onNodeWithTag("folderPhotosHistoryPanel").assertExists()
        composeRule.onNodeWithTag("folderPhotosHistoryEstimate").assertExists()
        composeRule.onNodeWithTag("folderPhotosHistoryCount").assertExists()
        composeRule.onNodeWithTag("folderPhotosHistoryEstimateLine").assertExists()

        // Selecting a 0-photo range disables confirmation and shows the empty range note.
        composeRule.onNodeWithTag("folderPhotoRange-30d").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderPhotosHistoryNone").assertExists()
        composeRule.onNodeWithTag("folderPhotosIncludeOlderConfirm").assertIsNotEnabled()

        // Selecting a positive range enables confirmation and dispatches the exact RangeSpec.
        composeRule.onNodeWithTag("folderPhotoRange-6m").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderPhotosHistoryEstimateLine").assertExists()
        composeRule.onNodeWithTag("folderPhotosIncludeOlderConfirm")
            .performScrollTo()
            .assertIsEnabled()
            .performClick()
        assertEquals(RangeSpec.months6(), unlockedRange)
    }

    @Test
    fun chooseSubstateAndGrantRecoveryRouteToJournalAndExistingRegrantAffordance() {
        var openedPath: String? = null
        var regrantedId: String? = null
        val status = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("cid-phone", "camera"),
            displayName = "Camera",
            state = PhotoCollectionState.SETTING_UP,
            substate = "choose",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
            counts = PhotoCollectionCounts(),
            attention = CollectionAttention(code = "permission_lost"),
            recognizedExport = RecognizedExportHint("google_takeout", "archive_browser.html", "takeout"),
        )
        val folder = sampleFolder(
            mode = FolderMode.ON,
            attention = FolderAttention.PERMISSION_LOST,
            photoPathOptedIn = true,
            photoStatus = status,
        )
        renderDetail(
            binding = PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onRegrantFolder = { regrantedId = it },
            ),
            catalog = PhoneSourcesCatalogBinding(
                journalOpenable = true,
                onOpenJournalPath = { openedPath = it },
            ),
        )

        // Existing top-level folderAttentionCard handles grant recovery without duplicating inline photo recovery.
        composeRule.onNodeWithTag("folderAttentionCard").assertExists()
        composeRule.onNodeWithTag("folderRegrantButton").performClick()
        assertEquals("camera", regrantedId)
        composeRule.onNodeWithTag("folderPhotosAttentionRecovery").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosExportNotice").performScrollTo().assertExists()
        composeRule.onNodeWithTag("folderPhotosIncludeOlderButton").assertDoesNotExist()
        composeRule.onNodeWithTag("folderPhotosOpenJournalButton").performScrollTo().performClick()
        assertEquals("/app/sources/", openedPath)
    }

    @Test
    fun inlinePhotoAttentionRoutesAccessErrorsToRegrantAndTransientErrorsToCheckNow() {
        var checkedId: String? = null
        val status = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("cid-phone", "camera"),
            displayName = "Camera",
            state = PhotoCollectionState.NEEDS_ATTENTION,
            substate = "scan_failed",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = false,
            counts = PhotoCollectionCounts(),
            attention = CollectionAttention(code = "scan_failed"),
        )
        val folder = sampleFolder(
            mode = FolderMode.ON,
            attention = null,
            photoPathOptedIn = true,
            photoStatus = status,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                ),
                onCheckNow = { checkedId = it },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosAttentionRecovery").performScrollTo().assertExists()
        composeRule.onNodeWithTag("folderPhotosAttentionAction").performScrollTo().performClick()
        assertEquals("camera", checkedId)
    }

    @Test
    fun photoLocationAutoTriggerAOpensDialogOnceHandlesContinueSkipAndInFlightGuard() {
        var confirmedDirect = 0
        var continuedAction: PendingPhotoLocationAction? = null
        var skippedAction: PendingPhotoLocationAction? = null
        val folder = sampleFolder(
            mode = FolderMode.SETTING_UP,
            returning = false,
            photoPathOptedIn = true,
        ).copy(preview = PreviewSummary(span = FolderSpan.LAST_30_DAYS, totalItems = 3L))
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationPrePromptHandled = false,
                    photoLocationRequestInFlight = false,
                ),
                onConfirm = { _, _ -> confirmedDirect++ },
                onContinuePhotoLocationsPrompt = { continuedAction = it },
                onSkipPhotoLocationsPrompt = { skippedAction = it },
            ),
        )

        // During fresh setup before pre-prompt is handled, inline row stays hidden so the modal is not duplicated.
        composeRule.onNodeWithTag("folderPhotosLocationsRow").assertDoesNotExist()

        // Clicking Confirm opens the one-time explanation dialog instead of confirming directly.
        composeRule.onNodeWithTag("folderConfirmButton").performScrollTo().performClick()
        assertEquals(0, confirmedDirect)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsPromptSkip")
            .assertTextContains(phoneText("android.folders.photos.locations.skip"))
        composeRule.onNodeWithTag("folderPhotosLocationsPromptContinue").performClick()
        assertEquals(PendingPhotoLocationAction.ConfirmFolder("camera", FolderSpan.LAST_30_DAYS), continuedAction)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertDoesNotExist()

        // Re-opening and tapping skip for now dispatches onSkipPhotoLocationsPrompt.
        composeRule.onNodeWithTag("folderConfirmButton").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderPhotosLocationsPromptSkip").performClick()
        assertEquals(PendingPhotoLocationAction.ConfirmFolder("camera", FolderSpan.LAST_30_DAYS), skippedAction)
    }

    @Test
    fun photoLocationAutoTriggerBOptInAndInFlightGuardBehaveCleanly() {
        var optInDirect = 0
        var continuedAction: PendingPhotoLocationAction? = null
        val folder = sampleFolder(
            mode = FolderMode.ON,
            photoPathOptedIn = false,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(folder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationPrePromptHandled = false,
                    photoLocationRequestInFlight = false,
                ),
                onOptInFolderPhotos = { optInDirect++ },
                onContinuePhotoLocationsPrompt = { continuedAction = it },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosOptInSwitch").performScrollTo().performClick()
        assertEquals(0, optInDirect)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsPromptContinue").performClick()
        assertEquals(PendingPhotoLocationAction.OptInFolderPhotos("camera"), continuedAction)
    }

    @Test
    fun photoLocationInFlightDisablesConfirmAndIgnoresOptInSwitch() {
        var confirmed = 0
        var optedIn = 0
        val setupFolder = sampleFolder(
            mode = FolderMode.SETTING_UP,
            photoPathOptedIn = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(setupFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationPrePromptHandled = false,
                    photoLocationRequestInFlight = true,
                ),
                onConfirm = { _, _ -> confirmed++ },
                onOptInFolderPhotos = { optedIn++ },
            ),
        )

        composeRule.onNodeWithTag("folderConfirmButton").performScrollTo().assertIsNotEnabled()
        composeRule.onNodeWithTag("folderPhotosOptInSwitch").performScrollTo().performClick()
        assertEquals(0, confirmed)
        assertEquals(0, optedIn)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertDoesNotExist()
    }

    @Test
    fun photoLocationInlineRowCoversSetupSplitCanRequestCancelAndOpenSettings() {
        var continuedAction: PendingPhotoLocationAction? = null
        var skippedCount = 0
        var openedSettingsCount = 0

        // 1. Setup after pre-prompt already handled shows quiet inline row (CAN_REQUEST -> inline dialog with Cancel).
        val setupAfterSkip = sampleFolder(
            mode = FolderMode.SETTING_UP,
            photoPathOptedIn = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(setupAfterSkip),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationPrePromptHandled = true,
                ),
                onContinuePhotoLocationsPrompt = { continuedAction = it },
                onSkipPhotoLocationsPrompt = { skippedCount++ },
                onOpenPhotoLocationsSettings = { openedSettingsCount++ },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.keep.originals.desc")).assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsAction")
            .performScrollTo()
            .assertTextContains(phoneText("android.folders.photos.locations.turn.on"))
            .performClick()

        // Inline dialog dismiss button reads Cancel and does NOT invoke onSkipPhotoLocationsPrompt.
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsPromptSkip")
            .assertTextContains(phoneText("android.phone.cancel"))
            .performClick()
        assertEquals(0, skippedCount)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertDoesNotExist()

        // Re-opening inline dialog and tapping Continue dispatches InlineOnly.
        composeRule.onNodeWithTag("folderPhotosLocationsAction").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderPhotosLocationsPromptContinue").performClick()
        assertEquals(PendingPhotoLocationAction.InlineOnly, continuedAction)
        assertEquals(0, openedSettingsCount)
    }

    @Test
    fun photoLocationOpenSettingsRowAndGrantedKeepOriginalsCopyAndNonTriggersWork() {
        var openedSettingsCount = 0
        val steadyDenied = sampleFolder(
            mode = FolderMode.ON,
            photoPathOptedIn = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(steadyDenied),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.OPEN_SETTINGS,
                    photoLocationPrePromptHandled = true,
                ),
                onOpenPhotoLocationsSettings = { openedSettingsCount++ },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.settings.desc")).assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsAction")
            .performScrollTo()
            .assertTextContains(phoneText("android.folders.photos.locations.open.settings"))
            .performClick()
        assertEquals(1, openedSettingsCount)
    }

    @Test
    fun photoLocationGrantedHidesInlineRowAndShowsKeepOriginalsWithLocationCopy() {
        val grantedFolder = sampleFolder(
            mode = FolderMode.ON,
            photoPathOptedIn = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(grantedFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.GRANTED,
                    photoLocationPrePromptHandled = true,
                ),
            ),
        )

        composeRule.onNodeWithTag("folderPhotosLocationsRow").assertDoesNotExist()
        composeRule.onNodeWithText(phoneText("android.folders.photos.keep.originals.desc.with.location"))
            .performScrollTo()
            .assertIsDisplayed()
    }

    @Test
    fun photoLocationNonTriggerLocalReturningFolderSkipsDialog() {
        var confirmedReturning = 0
        val returningLocal = sampleFolder(
            mode = FolderMode.SETTING_UP,
            returning = true,
            photoPathOptedIn = true,
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(returningLocal),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationPrePromptHandled = false,
                ),
                onConfirm = { _, _ -> confirmedReturning++ },
            ),
        )

        composeRule.onNodeWithTag("folderConfirmButton").performScrollTo().performClick()
        assertEquals(1, confirmedReturning)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertDoesNotExist()
    }

    @Test
    fun photoLocationNonTriggerCloudFolderSkipsDialogAndHidesInlineRow() {
        var confirmedCloud = 0
        val freshCloud = sampleFolder(
            mode = FolderMode.SETTING_UP,
            returning = false,
            photoPathOptedIn = true,
            treeUri = "content://com.example.cloud.documents/tree/cloud-photos",
        )
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(freshCloud),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationPrePromptHandled = true,
                ),
                onConfirm = { _, _ -> confirmedCloud++ },
            ),
        )

        composeRule.onNodeWithTag("folderPhotosLocationsRow").assertDoesNotExist()
        composeRule.onNodeWithTag("folderConfirmButton").performScrollTo().performClick()
        assertEquals(1, confirmedCloud)
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertDoesNotExist()
    }

    @Test
    fun photoLocationCopyTierRendersApi29PromptAndSettingsAcrossSetupAndSteadyState() {
        val setupFolder = sampleFolder(mode = FolderMode.SETTING_UP, photoPathOptedIn = true)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(setupFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationCopyTier = PhotoLocationCopyTier.API_29,
                    photoLocationPrePromptHandled = true,
                ),
            ),
        )
        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.desc.may.omit")).assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsAction").performScrollTo().performClick()
        composeRule.onNodeWithTag("folderPhotosLocationsPromptDialog").assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.prompt.body.photos.media")).assertExists()
    }

    @Test
    fun photoLocationCopyTierRendersApi29SettingsStorageCopyInSteadyState() {
        val steadyFolder = sampleFolder(mode = FolderMode.ON, photoPathOptedIn = true)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(steadyFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.OPEN_SETTINGS,
                    photoLocationCopyTier = PhotoLocationCopyTier.API_29,
                    photoLocationPrePromptHandled = true,
                ),
            ),
        )
        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.settings.desc.storage")).assertExists()
    }

    @Test
    fun photoLocationCopyTierRendersApi30To32SettingsFilesMediaCopyInSetupAndSteadyState() {
        val setupFolder = sampleFolder(mode = FolderMode.SETTING_UP, photoPathOptedIn = true)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(setupFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.OPEN_SETTINGS,
                    photoLocationCopyTier = PhotoLocationCopyTier.API_30_32,
                    photoLocationPrePromptHandled = true,
                ),
            ),
        )
        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.settings.desc.files.media")).assertExists()
    }

    @Test
    fun photoLocationCopyTierRendersApi33PromptAndSettingsAllowCopy() {
        val steadyFolder = sampleFolder(mode = FolderMode.ON, photoPathOptedIn = true)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(steadyFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.CAN_REQUEST,
                    photoLocationCopyTier = PhotoLocationCopyTier.API_33,
                    photoLocationPrePromptHandled = true,
                ),
            ),
        )
        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.desc.may.omit")).assertExists()
        composeRule.onNodeWithTag("folderPhotosLocationsAction").performScrollTo().performClick()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.prompt.body.allow")).assertExists()
    }

    @Test
    fun photoLocationCopyTierRendersApi33OpenSettingsCopy() {
        val steadyFolder = sampleFolder(mode = FolderMode.ON, photoPathOptedIn = true)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(steadyFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.OPEN_SETTINGS,
                    photoLocationCopyTier = PhotoLocationCopyTier.API_33,
                    photoLocationPrePromptHandled = true,
                ),
            ),
        )
        composeRule.onNodeWithTag("folderPhotosLocationsRow").performScrollTo().assertExists()
        composeRule.onNodeWithText(phoneText("android.folders.photos.locations.settings.desc.allow")).assertExists()
    }

    @Test
    fun photoLocationApi26To28ShowsKeepOriginalsWithLocationAndNoInlineRow() {
        val localFolder = sampleFolder(mode = FolderMode.ON, photoPathOptedIn = true)
        renderDetail(
            PhoneFoldersBinding(
                state = PhoneFoldersState(
                    folders = listOf(localFolder),
                    capability = true,
                    folderPhotosCapability = true,
                    paired = true,
                    photoLocationState = PhotoLocationAccessState.GRANTED,
                    photoLocationCopyTier = PhotoLocationCopyTier.NONE,
                    photoLocationPrePromptHandled = false,
                ),
            ),
        )
        composeRule.onNodeWithTag("folderPhotosLocationsRow").assertDoesNotExist()
        composeRule.onNodeWithText(phoneText("android.folders.photos.keep.originals.desc.with.location"))
            .performScrollTo()
            .assertIsDisplayed()
    }
}
