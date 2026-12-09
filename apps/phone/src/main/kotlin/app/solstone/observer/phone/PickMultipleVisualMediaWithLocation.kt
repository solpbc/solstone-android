// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.Intent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts

/**
 * `PickMultipleVisualMedia` contract that opts into Android's zero-permission Photo Picker
 * location-metadata prompt (`MediaStore.EXTRA_REQUEST_LOCATION_METADATA_ACCESS`).
 *
 * On Android MediaProvider extensions that support the extra (SDK Extensions 23+), Android's
 * system photo picker asks the owner whether to include photo locations and returns unredacted
 * bytes when approved. On older extensions or Android versions, the extra is ignored cleanly with
 * zero additional manifest permissions.
 */
internal class PickMultipleVisualMediaWithLocation :
    ActivityResultContracts.PickMultipleVisualMedia() {

    override fun createIntent(context: Context, input: PickVisualMediaRequest): Intent =
        super.createIntent(context, input).putExtra(EXTRA_REQUEST_LOCATION_METADATA_ACCESS, true)

    internal companion object {
        const val EXTRA_REQUEST_LOCATION_METADATA_ACCESS: String =
            "android.provider.extra.REQUEST_LOCATION_METADATA_ACCESS"
    }
}
