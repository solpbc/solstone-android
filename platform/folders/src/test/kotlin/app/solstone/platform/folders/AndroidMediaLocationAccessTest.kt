// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.app.AppOpsManager
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AndroidMediaLocationAccessTest {
    @Test
    fun failsClosedBelowAndroid14() {
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 28,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 29,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 33,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
    }

    @Test
    fun grantsOnlyOnApi34PlusWithPermissionAndModeAllowed() {
        assertTrue(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 34,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        assertTrue(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 37,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
    }

    @Test
    fun failsClosedOnDeniedPermissionOrNonAllowedOrNullAppOp() {
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 36,
                permissionGranted = false,
                appOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 36,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_IGNORED,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 36,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ERRORED,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 36,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_DEFAULT,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 36,
                permissionGranted = true,
                appOpMode = null,
            ),
        )
    }
}
