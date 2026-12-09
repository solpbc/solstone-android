// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.os.Bundle
import app.solstone.core.folders.FolderSpan
import app.solstone.observer.formfactor.phone.PendingPhotoLocationAction

internal const val STATE_PHOTO_LOCATION_IN_FLIGHT = "photo_location_request_in_flight"
internal const val STATE_PHOTO_LOCATION_ACTION_KIND = "photo_location_action_kind"
internal const val STATE_PHOTO_LOCATION_ACTION_FOLDER_ID = "photo_location_action_folder_id"
internal const val STATE_PHOTO_LOCATION_ACTION_SPAN = "photo_location_action_span"

private const val ACTION_KIND_CONFIRM = "confirm"
private const val ACTION_KIND_OPT_IN = "opt_in"
private const val ACTION_KIND_INLINE = "inline"

/**
 * Unconditionally persists any in-flight photo-location deferred action across both configuration
 * changes and process death while Android's system permission dialog or picker is in front.
 */
internal fun savePendingPhotoLocationState(
    outState: Bundle,
    requestInFlight: Boolean,
    pendingAction: PendingPhotoLocationAction?,
) {
    outState.putBoolean(STATE_PHOTO_LOCATION_IN_FLIGHT, requestInFlight)
    when (pendingAction) {
        is PendingPhotoLocationAction.ConfirmFolder -> {
            outState.putString(STATE_PHOTO_LOCATION_ACTION_KIND, ACTION_KIND_CONFIRM)
            outState.putString(STATE_PHOTO_LOCATION_ACTION_FOLDER_ID, pendingAction.folderId)
            outState.putString(STATE_PHOTO_LOCATION_ACTION_SPAN, pendingAction.span.wire)
        }
        is PendingPhotoLocationAction.OptInFolderPhotos -> {
            outState.putString(STATE_PHOTO_LOCATION_ACTION_KIND, ACTION_KIND_OPT_IN)
            outState.putString(STATE_PHOTO_LOCATION_ACTION_FOLDER_ID, pendingAction.folderId)
        }
        PendingPhotoLocationAction.InlineOnly -> {
            outState.putString(STATE_PHOTO_LOCATION_ACTION_KIND, ACTION_KIND_INLINE)
        }
        null -> Unit
    }
}

internal data class RestoredPhotoLocationState(
    val requestInFlight: Boolean,
    val pendingAction: PendingPhotoLocationAction?,
)

internal fun restorePendingPhotoLocationState(savedInstanceState: Bundle?): RestoredPhotoLocationState {
    if (savedInstanceState == null) return RestoredPhotoLocationState(false, null)
    val inFlight = savedInstanceState.getBoolean(STATE_PHOTO_LOCATION_IN_FLIGHT, false)
    val action = when (savedInstanceState.getString(STATE_PHOTO_LOCATION_ACTION_KIND)) {
        ACTION_KIND_CONFIRM -> {
            val folderId = savedInstanceState.getString(STATE_PHOTO_LOCATION_ACTION_FOLDER_ID)
            val span = FolderSpan.fromWire(savedInstanceState.getString(STATE_PHOTO_LOCATION_ACTION_SPAN))
            folderId?.let { PendingPhotoLocationAction.ConfirmFolder(it, span) }
        }
        ACTION_KIND_OPT_IN -> {
            val folderId = savedInstanceState.getString(STATE_PHOTO_LOCATION_ACTION_FOLDER_ID)
            folderId?.let { PendingPhotoLocationAction.OptInFolderPhotos(it) }
        }
        ACTION_KIND_INLINE -> PendingPhotoLocationAction.InlineOnly
        else -> null
    }
    return RestoredPhotoLocationState(requestInFlight = inFlight, pendingAction = action)
}

internal data class PhotoLocationPermissionOutcome(
    val recordSystemDialogRequested: Boolean,
    val actionToExecute: PendingPhotoLocationAction?,
)

/**
 * Resolves `onRequestPermissionsResult` for `ACCESS_MEDIA_LOCATION` safely:
 * - Never indexes `grantResults[0]` (empty array when interrupted or dismissed with Back).
 * - Only records `systemDialogRequested = true` when Android delivered a non-empty answer, so a
 *   canceled dialog stays `CAN_REQUEST` rather than stranding the owner in app settings.
 * - Always returns the pending deferred folder action so Confirm / Opt-In never stalls.
 */
internal fun resolvePhotoLocationPermissionResult(
    grantResults: IntArray,
    pendingAction: PendingPhotoLocationAction?,
): PhotoLocationPermissionOutcome = PhotoLocationPermissionOutcome(
    recordSystemDialogRequested = grantResults.isNotEmpty(),
    actionToExecute = pendingAction,
)
