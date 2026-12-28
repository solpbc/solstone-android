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
 * Media-location access state for local SAF photo folders across Android 8–17+.
 *
 * - [NOT_AVAILABLE]: unsupported API level (`API < 26`).
 * - [GRANTED]: Android 8–9 (`API 26–28`, zero OS redaction) or Android 10+ with required
 *   permissions and AppOps allowed.
 * - [CAN_REQUEST]: Android 10+ where Android can still present the runtime permission dialog.
 * - [OPEN_SETTINGS]: Android 10+ where Android will no longer show the in-app dialog; the owner
 *   must turn on the media permission in Android app settings.
 */
enum class PhotoLocationAccessState {
    NOT_AVAILABLE,
    GRANTED,
    CAN_REQUEST,
    OPEN_SETTINGS,
}

/** Per-Android-version copy tier matching each OS release's permission dialog and Settings wording. */
enum class PhotoLocationCopyTier {
    NONE,
    API_29,
    API_30_32,
    API_33,
    API_34_PLUS,
}

/** Deferred folder action paused behind the one-time photo-locations explanation dialog. */
sealed class PendingPhotoLocationAction {
    data class ConfirmFolder(val folderId: String, val span: FolderSpan) : PendingPhotoLocationAction()
    data class OptInFolderPhotos(val folderId: String) : PendingPhotoLocationAction()
    data object InlineOnly : PendingPhotoLocationAction()
}

const val PHOTO_LOCATION_MIN_SDK: Int = 26
const val PHOTO_LOCATION_PROMPT_MIN_SDK: Int = 29

fun resolvePhotoLocationAccessState(
    sdkInt: Int,
    granted: Boolean,
    systemDialogRequested: Boolean,
    shouldShowRationale: Boolean,
): PhotoLocationAccessState = when {
    sdkInt < PHOTO_LOCATION_MIN_SDK -> PhotoLocationAccessState.NOT_AVAILABLE
    sdkInt < PHOTO_LOCATION_PROMPT_MIN_SDK -> PhotoLocationAccessState.GRANTED
    granted -> PhotoLocationAccessState.GRANTED
    !systemDialogRequested || shouldShowRationale -> PhotoLocationAccessState.CAN_REQUEST
    else -> PhotoLocationAccessState.OPEN_SETTINGS
}

fun resolvePhotoLocationCopyTier(sdkInt: Int): PhotoLocationCopyTier = when {
    sdkInt < PHOTO_LOCATION_PROMPT_MIN_SDK -> PhotoLocationCopyTier.NONE
    sdkInt == 29 -> PhotoLocationCopyTier.API_29
    sdkInt in 30..32 -> PhotoLocationCopyTier.API_30_32
    sdkInt == 33 -> PhotoLocationCopyTier.API_33
    else -> PhotoLocationCopyTier.API_34_PLUS
}

fun photoLocationPromptBodyKey(tier: PhotoLocationCopyTier): String = when (tier) {
    PhotoLocationCopyTier.API_29,
    PhotoLocationCopyTier.API_30_32,
    -> "android.folders.photos.locations.prompt.body.photos.media"
    PhotoLocationCopyTier.API_33 -> "android.folders.photos.locations.prompt.body.allow"
    PhotoLocationCopyTier.API_34_PLUS,
    PhotoLocationCopyTier.NONE,
    -> "android.folders.photos.locations.prompt.body"
}

fun photoLocationCanRequestDescKey(tier: PhotoLocationCopyTier): String = when (tier) {
    PhotoLocationCopyTier.API_29,
    PhotoLocationCopyTier.API_30_32,
    PhotoLocationCopyTier.API_33,
    -> "android.folders.photos.locations.desc.may.omit"
    PhotoLocationCopyTier.API_34_PLUS,
    PhotoLocationCopyTier.NONE,
    -> "android.folders.photos.locations.desc"
}

fun photoLocationSettingsDescKey(tier: PhotoLocationCopyTier): String = when (tier) {
    PhotoLocationCopyTier.API_29 -> "android.folders.photos.locations.settings.desc.storage"
    PhotoLocationCopyTier.API_30_32 -> "android.folders.photos.locations.settings.desc.files.media"
    PhotoLocationCopyTier.API_33 -> "android.folders.photos.locations.settings.desc.allow"
    PhotoLocationCopyTier.API_34_PLUS,
    PhotoLocationCopyTier.NONE,
    -> "android.folders.photos.locations.settings.desc"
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
    val isChoiceUnsaved: Boolean = false,
    val isAddRefused: Boolean = false,
    val paired: Boolean = false,
    val offline: Boolean = false,
    val backgroundCheckProven: Boolean = false,
    val photoLocationState: PhotoLocationAccessState = PhotoLocationAccessState.NOT_AVAILABLE,
    val photoLocationCopyTier: PhotoLocationCopyTier = PhotoLocationCopyTier.API_34_PLUS,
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
    val onSetIncludeSoftwarePackages: (String, Boolean) -> Unit = { _, _ -> },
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
