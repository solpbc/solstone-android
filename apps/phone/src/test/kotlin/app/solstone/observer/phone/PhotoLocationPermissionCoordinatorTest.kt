// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.pm.PackageManager
import app.solstone.core.folders.FolderSpan
import app.solstone.observer.formfactor.phone.PendingPhotoLocationAction
import app.solstone.observer.formfactor.phone.PhotoLocationAccessState
import app.solstone.observer.formfactor.phone.resolvePhotoLocationAccessState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhotoLocationPermissionCoordinatorTest {
    private val api29To32Perms = arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.ACCESS_MEDIA_LOCATION,
    )
    private val api33PlusPerms = arrayOf(Manifest.permission.ACCESS_MEDIA_LOCATION)

    @Test
    fun resolvePhotoLocationRationaleHandlesMultiPermissionAndAppOpOnlyRevocation() {
        // API 26–28: empty permission list yields false and GRANTED state.
        assertFalse(
            resolvePhotoLocationRationale(
                requiredPermissions = emptyArray(),
                isPermissionGranted = { false },
                shouldShowRationale = { true },
            ),
        )
        assertEquals(
            PhotoLocationAccessState.GRANTED,
            resolvePhotoLocationAccessState(sdkInt = 28, granted = false, systemDialogRequested = false, shouldShowRationale = false),
        )

        // API 29–32 first deny: rationale true on ungranted permission keeps CAN_REQUEST.
        val firstDenyRationale = resolvePhotoLocationRationale(
            requiredPermissions = api29To32Perms,
            isPermissionGranted = { false },
            shouldShowRationale = { it == Manifest.permission.READ_EXTERNAL_STORAGE },
        )
        assertTrue(firstDenyRationale)
        assertEquals(
            PhotoLocationAccessState.CAN_REQUEST,
            resolvePhotoLocationAccessState(
                sdkInt = 32,
                granted = false,
                systemDialogRequested = true,
                shouldShowRationale = firstDenyRationale,
            ),
        )

        // API 29–32 partial grant (READ_EXTERNAL_STORAGE granted, ACCESS_MEDIA_LOCATION denied once with rationale).
        val partialGrantRationale = resolvePhotoLocationRationale(
            requiredPermissions = api29To32Perms,
            isPermissionGranted = { it == Manifest.permission.READ_EXTERNAL_STORAGE },
            shouldShowRationale = { it == Manifest.permission.ACCESS_MEDIA_LOCATION },
        )
        assertTrue(partialGrantRationale)

        // API 29–32 permanent deny: both ungranted with rationale false -> OPEN_SETTINGS.
        val secondDenyRationale = resolvePhotoLocationRationale(
            requiredPermissions = api29To32Perms,
            isPermissionGranted = { false },
            shouldShowRationale = { false },
        )
        assertFalse(secondDenyRationale)
        assertEquals(
            PhotoLocationAccessState.OPEN_SETTINGS,
            resolvePhotoLocationAccessState(
                sdkInt = 32,
                granted = false,
                systemDialogRequested = true,
                shouldShowRationale = secondDenyRationale,
            ),
        )

        // All runtime permissions granted, but AppOp restricted -> missing list is empty -> OPEN_SETTINGS.
        val appOpOnlyRevoked = resolvePhotoLocationRationale(
            requiredPermissions = api29To32Perms,
            isPermissionGranted = { true },
            shouldShowRationale = { true },
        )
        assertFalse(appOpOnlyRevoked)
        assertEquals(
            PhotoLocationAccessState.OPEN_SETTINGS,
            resolvePhotoLocationAccessState(
                sdkInt = 31,
                granted = false,
                systemDialogRequested = true,
                shouldShowRationale = appOpOnlyRevoked,
            ),
        )

        // API 33+ single permission rationale.
        assertTrue(
            resolvePhotoLocationRationale(
                requiredPermissions = api33PlusPerms,
                isPermissionGranted = { false },
                shouldShowRationale = { true },
            ),
        )
        assertFalse(
            resolvePhotoLocationRationale(
                requiredPermissions = api33PlusPerms,
                isPermissionGranted = { false },
                shouldShowRationale = { false },
            ),
        )
    }

    @Test
    fun resolvePhotoLocationPermissionResultHandlesEmptySingleAndTwoElementResults() {
        val action = PendingPhotoLocationAction.ConfirmFolder("cam-1", FolderSpan.LAST_30_DAYS)

        val canceled = resolvePhotoLocationPermissionResult(IntArray(0), action)
        assertFalse(canceled.recordSystemDialogRequested)
        assertEquals(action, canceled.actionToExecute)

        val single = resolvePhotoLocationPermissionResult(
            intArrayOf(PackageManager.PERMISSION_DENIED),
            action,
        )
        assertTrue(single.recordSystemDialogRequested)
        assertEquals(action, single.actionToExecute)

        val pair = resolvePhotoLocationPermissionResult(
            intArrayOf(PackageManager.PERMISSION_GRANTED, PackageManager.PERMISSION_GRANTED),
            action,
        )
        assertTrue(pair.recordSystemDialogRequested)
        assertEquals(action, pair.actionToExecute)
    }
}
