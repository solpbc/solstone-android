// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.folders.FolderSpan
import app.solstone.observer.formfactor.phone.PendingPhotoLocationAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoLocationsAndroidTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.getSharedPreferences("phone_photo_location_prompt", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun pickMultipleVisualMediaWithLocationAddsLocationMetadataExtra() {
        val contract = PickMultipleVisualMediaWithLocation()
        val intent = contract.createIntent(
            context,
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
        )
        assertTrue(
            "photo picker intent must request location metadata access",
            intent.getBooleanExtra(PickMultipleVisualMediaWithLocation.EXTRA_REQUEST_LOCATION_METADATA_ACCESS, false),
        )
    }

    @Test
    fun photoLocationPromptStorePersistsPrePromptAndSystemDialogFlagsIndependently() {
        val storeA = PhotoLocationPromptStore(context)
        assertFalse(storeA.wasPrePromptHandled())
        assertFalse(storeA.wasSystemDialogRequested())

        // Skipping pre-prompt sets only prePromptHandled (systemDialogRequested remains false).
        storeA.recordPrePromptHandled()
        val storeB = PhotoLocationPromptStore(context)
        assertTrue(storeB.wasPrePromptHandled())
        assertFalse(storeB.wasSystemDialogRequested())

        // Recording system dialog persists independently.
        storeB.recordSystemDialogRequested()
        val storeC = PhotoLocationPromptStore(context)
        assertTrue(storeC.wasPrePromptHandled())
        assertTrue(storeC.wasSystemDialogRequested())
    }

    @Test
    fun pendingPhotoLocationStateRoundTripsAllActionsAndNullThroughBundle() {
        val confirm = PendingPhotoLocationAction.ConfirmFolder("cam-1", FolderSpan.LAST_30_DAYS)
        val confirmBundle = Bundle()
        savePendingPhotoLocationState(confirmBundle, requestInFlight = true, pendingAction = confirm)
        val restoredConfirm = restorePendingPhotoLocationState(confirmBundle)
        assertTrue(restoredConfirm.requestInFlight)
        assertEquals(confirm, restoredConfirm.pendingAction)

        val optIn = PendingPhotoLocationAction.OptInFolderPhotos("cam-2")
        val optInBundle = Bundle()
        savePendingPhotoLocationState(optInBundle, requestInFlight = true, pendingAction = optIn)
        val restoredOptIn = restorePendingPhotoLocationState(optInBundle)
        assertTrue(restoredOptIn.requestInFlight)
        assertEquals(optIn, restoredOptIn.pendingAction)

        val inlineBundle = Bundle()
        savePendingPhotoLocationState(
            inlineBundle,
            requestInFlight = true,
            pendingAction = PendingPhotoLocationAction.InlineOnly,
        )
        val restoredInline = restorePendingPhotoLocationState(inlineBundle)
        assertTrue(restoredInline.requestInFlight)
        assertEquals(PendingPhotoLocationAction.InlineOnly, restoredInline.pendingAction)

        val emptyBundle = Bundle()
        savePendingPhotoLocationState(emptyBundle, requestInFlight = false, pendingAction = null)
        val restoredEmpty = restorePendingPhotoLocationState(emptyBundle)
        assertFalse(restoredEmpty.requestInFlight)
        assertNull(restoredEmpty.pendingAction)

        val nullState = restorePendingPhotoLocationState(null)
        assertFalse(nullState.requestInFlight)
        assertNull(nullState.pendingAction)
    }

    @Test
    fun permissionResultHandlerToleratesEmptyGrantResultsAndAlwaysReturnsPendingAction() {
        val confirm = PendingPhotoLocationAction.ConfirmFolder("cam-1", FolderSpan.ALL)

        // Interrupted or Back-dismissed Android permission dialog delivers empty grantResults:
        // never throws, never marks systemDialogRequested, and still returns pendingAction so setup never stalls.
        val canceled = resolvePhotoLocationPermissionResult(IntArray(0), confirm)
        assertFalse(canceled.recordSystemDialogRequested)
        assertEquals(confirm, canceled.actionToExecute)

        // Denied or granted non-empty grantResults marks systemDialogRequested=true and executes pendingAction.
        val denied = resolvePhotoLocationPermissionResult(
            intArrayOf(PackageManager.PERMISSION_DENIED),
            confirm,
        )
        assertTrue(denied.recordSystemDialogRequested)
        assertEquals(confirm, denied.actionToExecute)

        val granted = resolvePhotoLocationPermissionResult(
            intArrayOf(PackageManager.PERMISSION_GRANTED),
            PendingPhotoLocationAction.InlineOnly,
        )
        assertTrue(granted.recordSystemDialogRequested)
        assertEquals(PendingPhotoLocationAction.InlineOnly, granted.actionToExecute)

        // Two-element grantResults (API 29–32 combined request) marks systemDialogRequested=true and executes action.
        val pairDenied = resolvePhotoLocationPermissionResult(
            intArrayOf(PackageManager.PERMISSION_DENIED, PackageManager.PERMISSION_DENIED),
            confirm,
        )
        assertTrue(pairDenied.recordSystemDialogRequested)
        assertEquals(confirm, pairDenied.actionToExecute)
    }
}
