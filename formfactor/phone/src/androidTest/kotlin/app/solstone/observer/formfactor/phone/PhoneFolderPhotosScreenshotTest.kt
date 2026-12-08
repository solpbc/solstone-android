// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.DarkMode
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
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
import app.solstone.core.folders.RecognizedExportHint
import java.io.File
import java.io.FileOutputStream
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhoneFolderPhotosScreenshotTest {
    @get:Rule
    val composeRule = createComposeRule()

    private fun folderSummary(
        id: String,
        name: String,
        label: String = "DCIM/$name",
        mode: FolderMode = FolderMode.ON,
        kinds: FolderKinds = FolderKinds(),
        attention: FolderAttention? = null,
        photoPathOptedIn: Boolean = true,
        photoInterpretation: FolderInterpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
        keepOriginals: Boolean = false,
        photoHistoryOptedIn: Boolean = false,
        hasHeldOutPhotoHistory: Boolean = false,
        photoStatus: PhotoCollectionStatus? = null,
        photoScanning: Boolean = false,
        photoScannedCount: Long = 0L,
        photoPendingWantedCount: Int = 0,
        photoRecognizedExport: RecognizedExportHint? = null,
    ) = FolderSummary(
        id = id,
        treeUri = "content://com.android.externalstorage.documents/tree/primary%3ADCIM%2F$name",
        name = name,
        label = label,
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
        waiting = 0,
        itemsTakenIn = 24L,
        lastTakenInMs = 1_796_399_400_000L,
        lastCheckedMs = 1_796_399_900_000L,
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
        photoPendingWantedCount = photoPendingWantedCount,
        photoRecognizedExport = photoRecognizedExport,
    )

    @Test
    fun captureFolderPhotosDesignQaScreenshots() {
        val now = 1_796_400_000_000L
        val clock = PhoneStatusNow { now }
        val dir = InstrumentationRegistry.getArguments().getString("additionalTestOutputDir")
            ?.let(::File)
            ?: InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null)!!
        dir.mkdirs()

        var currentDark by mutableStateOf(false)
        var currentFontScale by mutableFloatStateOf(1.0f)
        var currentFolders by mutableStateOf(PhoneFoldersBinding())
        var shotKey by mutableIntStateOf(0)
        var shot by mutableStateOf<@Composable () -> Unit>({})

        composeRule.setContent {
            DeviceConfigurationOverride(
                DeviceConfigurationOverride.DarkMode(currentDark) then
                    DeviceConfigurationOverride.FontScale(currentFontScale),
            ) {
                val variant = if (currentDark) ThemeVariant.DARK_STANDARD else ThemeVariant.LIGHT_STANDARD
                CompositionLocalProvider(
                    LocalPhoneStatusNow provides clock,
                    LocalPhoneFolders provides currentFolders,
                    LocalPhoneSourcesCatalog provides PhoneSourcesCatalogBinding(journalOpenable = true),
                ) {
                    PhoneTheme(variant) {
                        Box(
                            Modifier
                                .testTag("photoFoldersShot")
                                .background(MaterialTheme.colorScheme.background)
                                .padding(horizontal = 16.dp),
                        ) {
                            androidx.compose.runtime.key(shotKey) {
                                shot()
                            }
                        }
                    }
                }
            }
        }

        fun capture(
            name: String,
            dark: Boolean = false,
            fontScale: Float = 1.0f,
            state: PhoneFoldersState,
            afterRender: () -> Unit = {},
            content: @Composable () -> Unit,
        ) {
            composeRule.runOnIdle {
                currentDark = dark
                currentFontScale = fontScale
                currentFolders = PhoneFoldersBinding(state = state)
                shotKey++
                shot = content
            }
            composeRule.waitForIdle()
            afterRender()
            composeRule.waitForIdle()
            val image = composeRule.onNodeWithTag("photoFoldersShot").captureToImage()
            FileOutputStream(File(dir, name)).use { out ->
                image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, out)
            }
        }

        val estimates = linkedMapOf(
            "30d" to CollectionRangeEstimate(
                photos = 28L,
                days = 11L,
                segments = 16L,
                thoughts = 12L,
                deltaPhotos = 28L,
                deltaDays = 11L,
                deltaSegments = 16L,
                deltaThoughts = 12L,
                covered = false,
            ),
            "6m" to CollectionRangeEstimate(
                photos = 146L,
                days = 64L,
                segments = 88L,
                thoughts = 59L,
                deltaPhotos = 146L,
                deltaDays = 64L,
                deltaSegments = 88L,
                deltaThoughts = 59L,
                covered = false,
            ),
            "1y" to CollectionRangeEstimate(
                photos = 312L,
                days = 140L,
                segments = 184L,
                thoughts = 122L,
                deltaPhotos = 312L,
                deltaDays = 140L,
                deltaSegments = 184L,
                deltaThoughts = 122L,
                covered = false,
            ),
            "all" to CollectionRangeEstimate(
                photos = 640L,
                days = 295L,
                segments = 390L,
                thoughts = 248L,
                deltaPhotos = 640L,
                deltaDays = 295L,
                deltaSegments = 390L,
                deltaThoughts = 248L,
                covered = false,
            ),
        )

        // 1. Legacy journal (folderPhotosCapability = false, Photos ON)
        val legacyFolder = folderSummary("cam", "Camera", mode = FolderMode.ON, photoPathOptedIn = false)
        capture(
            name = "pf-01-legacy-light.png",
            state = PhoneFoldersState(folders = listOf(legacyFolder), capability = true, folderPhotosCapability = false, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderKindSwitch-photos").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "cam", onBack = {})
            }
        }

        // 2. Capable journal, Photos kind OFF
        val photosOffFolder = folderSummary("cam", "Camera", mode = FolderMode.ON, kinds = FolderKinds(photos = false))
        capture(
            name = "pf-02-photos-off-light.png",
            state = PhoneFoldersState(folders = listOf(photosOffFolder), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderKindSwitch-photos").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "cam", onBack = {})
            }
        }

        // 3 & 4. Setup DCIM/Camera (personal preselected, keep originals off, activity-span isolation) - light & dark
        val setupCamera = folderSummary(
            id = "cam",
            name = "Camera",
            mode = FolderMode.SETTING_UP,
            photoPathOptedIn = true,
            photoInterpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
        )
        for (dark in listOf(false, true)) {
            val fileName = if (dark) "pf-04-setup-camera-dark.png" else "pf-03-setup-camera-light.png"
            capture(
                name = fileName,
                dark = dark,
                state = PhoneFoldersState(folders = listOf(setupCamera), capability = true, folderPhotosCapability = true, paired = true),
                afterRender = { composeRule.onNodeWithTag("folderPhotosInterpretationCard").performScrollTo() },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneFolderDetailPane(folderId = "cam", onBack = {})
                }
            }
        }
        capture(
            name = "pf-03b-setup-span-note-light.png",
            state = PhoneFoldersState(folders = listOf(setupCamera), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderSpanActivityOnlyNote").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "cam", onBack = {})
            }
        }

        // 5. Existing folder opted out
        val existingOff = folderSummary("docs", "Pictures", label = "Pictures", mode = FolderMode.ON, photoPathOptedIn = false)
        capture(
            name = "pf-05-existing-off-light.png",
            state = PhoneFoldersState(folders = listOf(existingOff), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderPhotosOptInNote").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "docs", onBack = {})
            }
        }

        // 6. Existing opted-in folder with held-out older photos (scan older photos)
        val heldOutFolder = folderSummary(
            id = "pics",
            name = "Pictures",
            label = "Pictures",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoInterpretation = FolderInterpretation.MIXED,
            photoHistoryOptedIn = false,
            hasHeldOutPhotoHistory = true,
        )
        capture(
            name = "pf-06-held-out-scan-light.png",
            state = PhoneFoldersState(folders = listOf(heldOutFolder), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderPhotosScanOlderButton").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "pics", onBack = {})
            }
        }

        // 7. Discovering photo details on phone
        val discoveringFolder = folderSummary(
            id = "cam",
            name = "Camera",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoScanning = true,
            photoScannedCount = 342L,
        )
        capture(
            name = "pf-07-discovering-light.png",
            state = PhoneFoldersState(folders = listOf(discoveringFolder), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderPhotosStatusCard").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "cam", onBack = {})
            }
        }

        // 8 & 9. Receiving chosen photos + originals chosen + undated + Google Takeout notice - light & dark
        val richStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("cid-phone", "takeout"),
            displayName = "Takeout",
            state = PhotoCollectionState.ON,
            substate = "bringing_in",
            interpretation = FolderInterpretation.MIXED,
            keepOriginals = true,
            counts = PhotoCollectionCounts(
                scannedTotal = 420L,
                selected = 36L,
                received = 14L,
                pendingAnalysis = 4L,
                inJournal = 10L,
                waitingOnDevice = 22L,
                unavailable = 1L,
                selectedOriginals = 14L,
                undated = 5L,
            ),
            recognizedExport = RecognizedExportHint("google_takeout", "archive_browser.html", "takeout"),
        )
        val richFolder = folderSummary(
            id = "takeout",
            name = "Takeout",
            label = "Download/Takeout",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoInterpretation = FolderInterpretation.MIXED,
            keepOriginals = true,
            photoHistoryOptedIn = true,
            photoStatus = richStatus,
        )
        for (dark in listOf(false, true)) {
            val fileName = if (dark) "pf-09-receiving-rich-dark.png" else "pf-08-receiving-rich-light.png"
            capture(
                name = fileName,
                dark = dark,
                state = PhoneFoldersState(folders = listOf(richFolder), capability = true, folderPhotosCapability = true, paired = true),
                afterRender = { composeRule.onNodeWithTag("folderPhotosOpenJournalButton").performScrollTo() },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneFolderDetailPane(folderId = "takeout", onBack = {})
                }
            }
        }

        // 10 & 11. Expanded include older photos with journal estimates (1x and 200% font scale)
        val estimateStatus = PhotoCollectionStatus(
            contractVersion = 1,
            collection = PhotoCollectionRef.Folder("cid-phone", "cam"),
            displayName = "Camera",
            state = PhotoCollectionState.ON,
            substate = "steady",
            interpretation = FolderInterpretation.PERSONAL_PHOTO_COLLECTION,
            keepOriginals = false,
            counts = PhotoCollectionCounts(),
            historyEstimates = estimates,
        )
        val estimateFolder = folderSummary(
            id = "cam",
            name = "Camera",
            mode = FolderMode.ON,
            photoPathOptedIn = true,
            photoHistoryOptedIn = false,
            hasHeldOutPhotoHistory = false,
            photoStatus = estimateStatus,
        )
        for (scale in listOf(1.0f, 2.0f)) {
            val fileName = if (scale > 1.5f) {
                "pf-11-history-estimates-font200-light.png"
            } else {
                "pf-10-history-estimates-light.png"
            }
            capture(
                name = fileName,
                dark = false,
                fontScale = scale,
                state = PhoneFoldersState(folders = listOf(estimateFolder), capability = true, folderPhotosCapability = true, paired = true),
                afterRender = {
                    composeRule.onNodeWithTag("folderPhotosIncludeOlderButton").performScrollTo().performClick()
                    composeRule.waitForIdle()
                    val scrollTarget = if (scale > 1.5f) {
                        "folderPhotosIncludeOlderCancel"
                    } else {
                        "folderPhotosIncludeOlderConfirm"
                    }
                    composeRule.onNodeWithTag(scrollTarget).performScrollTo()
                },
            ) {
                Box(Modifier.width(412.dp).height(860.dp)) {
                    PhoneFolderDetailPane(folderId = "cam", onBack = {})
                }
            }
        }

        // 12. List view distinguishing discovering, receiving, and grant-lost attention
        val listFolders = listOf(
            discoveringFolder.copy(id = "f1", name = "Camera"),
            richFolder.copy(id = "f2", name = "Takeout"),
            folderSummary(
                id = "f3",
                name = "Trips",
                label = "Pictures/Trips",
                mode = FolderMode.ON,
                attention = FolderAttention.PERMISSION_LOST,
                photoPathOptedIn = true,
            ),
        )
        capture(
            name = "pf-12-list-states-light.png",
            state = PhoneFoldersState(folders = listOf(*listFolders.toTypedArray()), capability = true, folderPhotosCapability = true, paired = true),
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFoldersListPane(onOpenFolder = {})
            }
        }

        // 13 & 14. Both photo folder settings and explanations at 200% font scale (light)
        capture(
            name = "pf-13-settings-fullsize-font200-light.png",
            dark = false,
            fontScale = 2.0f,
            state = PhoneFoldersState(folders = listOf(setupCamera), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderPhotosKeepOriginalsSwitch").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "cam", onBack = {})
            }
        }
        capture(
            name = "pf-14-settings-interpretation-font200-light.png",
            dark = false,
            fontScale = 2.0f,
            state = PhoneFoldersState(folders = listOf(setupCamera), capability = true, folderPhotosCapability = true, paired = true),
            afterRender = { composeRule.onNodeWithTag("folderPhotosInterpretationNote").performScrollTo() },
        ) {
            Box(Modifier.width(412.dp).height(860.dp)) {
                PhoneFolderDetailPane(folderId = "cam", onBack = {})
            }
        }
    }
}
