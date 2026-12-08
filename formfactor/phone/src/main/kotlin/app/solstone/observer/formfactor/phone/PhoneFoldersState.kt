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
)

val LocalPhoneFolders = staticCompositionLocalOf { PhoneFoldersBinding() }
