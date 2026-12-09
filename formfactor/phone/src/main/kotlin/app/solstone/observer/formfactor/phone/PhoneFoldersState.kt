// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.runtime.staticCompositionLocalOf
import app.solstone.core.folders.FacetOption
import app.solstone.core.folders.FacetsAvailability
import app.solstone.core.folders.FolderInterpretation
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.FolderSummary
import app.solstone.core.folders.RangeSpec
import app.solstone.core.folders.isExternalStorageTreeUri

/**
 * Android 14+ (`API >= 34`) media-location access state for local SAF photo folders.
 *
 * - [NOT_AVAILABLE]: Android 8-13 (`API < 34`), where the flow stays inactive.
 * - [GRANTED]: `ACCESS_MEDIA_LOCATION` is granted and allowed by AppOps.
 * - [CAN_REQUEST]: Android can still present the runtime permission dialog.
 * - [OPEN_SETTINGS]: Android will no longer show the in-app dialog; the owner must enable
 *   `Photos and videos` -> `Always allow all` in Android app settings.
 */
enum class PhotoLocationAccessState {
    NOT_AVAILABLE,
    GRANTED,
    CAN_REQUEST,
    OPEN_SETTINGS,
}

/** Deferred folder action paused behind the one-time photo-locations explanation dialog. */
sealed class PendingPhotoLocationAction {
    data class ConfirmFolder(val folderId: String, val span: FolderSpan) : PendingPhotoLocationAction()
    data class OptInFolderPhotos(val folderId: String) : PendingPhotoLocationAction()
    data object InlineOnly : PendingPhotoLocationAction()
}

const val PHOTO_LOCATION_UI_MIN_SDK: Int = 34

fun resolvePhotoLocationAccessState(
    sdkInt: Int,
    granted: Boolean,
    systemDialogRequested: Boolean,
    shouldShowRationale: Boolean,
): PhotoLocationAccessState = when {
    sdkInt < PHOTO_LOCATION_UI_MIN_SDK -> PhotoLocationAccessState.NOT_AVAILABLE
    granted -> PhotoLocationAccessState.GRANTED
    !systemDialogRequested || shouldShowRationale -> PhotoLocationAccessState.CAN_REQUEST
    else -> PhotoLocationAccessState.OPEN_SETTINGS
}

fun shouldAutoPromptPhotoLocations(
    folderPhotosCapability: Boolean?,
    returning: Boolean,
    treeUri: String,
    kindsPhotos: Boolean,
    photoLocationState: PhotoLocationAccessState,
    prePromptHandled: Boolean,
    requestInFlight: Boolean,
): Boolean = folderPhotosCapability == true &&
    !returning &&
    isExternalStorageTreeUri(treeUri) &&
    kindsPhotos &&
    photoLocationState == PhotoLocationAccessState.CAN_REQUEST &&
    !prePromptHandled &&
    !requestInFlight

sealed class PhoneFoldersPickerNotice {
    data object None : PhoneFoldersPickerNotice()
    data class AlreadyAdded(val folderId: String, val folderName: String) : PhoneFoldersPickerNotice()
    data class ProviderRefused(val folderName: String?) : PhoneFoldersPickerNotice()
}

data class PhoneFoldersState(
    val folders: List<FolderSummary> = emptyList(),
    val facets: List<FacetOption> = emptyList(),
    val facetsState: FacetsAvailability = FacetsAvailability.LOADING,
    val capability: Boolean? = null,
    val folderPhotosCapability: Boolean? = null,
    val pickerNotice: PhoneFoldersPickerNotice = PhoneFoldersPickerNotice.None,
    val checking: Boolean = false,
    val pendingCount: Int = 0,
    val newlyAddedFolderId: String? = null,
    val paired: Boolean = false,
    val offline: Boolean = false,
    val backgroundCheckProven: Boolean = false,
    val photoLocationState: PhotoLocationAccessState = PhotoLocationAccessState.NOT_AVAILABLE,
    val photoLocationPrePromptHandled: Boolean = false,
    val photoLocationRequestInFlight: Boolean = false,
)

data class PhoneFoldersBinding(
    val state: PhoneFoldersState = PhoneFoldersState(),
    val onAddFolder: () -> Unit = {},
    val onRegrantFolder: (String) -> Unit = {},
    val onSelectSpan: (String, FolderSpan) -> Unit = { _, _ -> },
    val onRefreshPreview: (String, FolderSpan) -> Unit = { _, _ -> },
    val onSetKinds: (String, FolderKinds) -> Unit = { _, _ -> },
    val onSetFacet: (String, FacetOption?) -> Unit = { _, _ -> },
    val onConfirm: (String, FolderSpan) -> Unit = { _, _ -> },
    val onPause: (String) -> Unit = {},
    val onResume: (String) -> Unit = {},
    val onTurnOff: (String) -> Unit = {},
    val onTurnOn: (String) -> Unit = {},
    val onRemove: (String) -> Unit = {},
    val onCheckNow: (String?) -> Unit = {},
    val onClearPickerNotice: () -> Unit = {},
    val onConsumeNewlyAdded: () -> Unit = {},
    val onOptInFolderPhotos: (String) -> Unit = {},
    val onSetPhotoPathOptedIn: (String, Boolean) -> Unit = { _, _ -> },
    val onSetPhotoInterpretation: (String, FolderInterpretation) -> Unit = { _, _ -> },
    val onSetPhotoKeepOriginals: (String, Boolean) -> Unit = { _, _ -> },
    val onScanOlderPhotos: (String) -> Unit = {},
    val onUnlockPhotoHistory: (String, RangeSpec) -> Unit = { _, _ -> },
    val onContinuePhotoLocationsPrompt: (PendingPhotoLocationAction) -> Unit = {},
    val onSkipPhotoLocationsPrompt: (PendingPhotoLocationAction) -> Unit = {},
    val onOpenPhotoLocationsSettings: () -> Unit = {},
)

val LocalPhoneFolders = staticCompositionLocalOf { PhoneFoldersBinding() }
