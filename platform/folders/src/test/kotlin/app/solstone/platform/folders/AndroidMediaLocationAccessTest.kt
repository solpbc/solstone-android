// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.Manifest
import android.app.AppOpsManager
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidMediaLocationAccessTest {
    @Test
    fun failsClosedBelowMinSdkAndGrantsWithoutPromptOnAndroid8And9() {
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 25,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
                readExternalStorageGranted = true,
                readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        for (api in 26..28) {
            assertTrue(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = false,
                    appOpMode = null,
                    readExternalStorageGranted = false,
                    readExternalStorageAppOpMode = null,
                ),
                "API $api has no OS EXIF redaction and needs no runtime permission",
            )
            assertFalse(usesMediaStoreOriginalRoute(api))
            assertContentEquals(emptyArray(), androidMediaLocationRequestPermissions(api))
        }
    }

    @Test
    fun api29RequiresReadExternalStorageAllowedAndAcceptsNullOrAllowedMediaLocationOp() {
        assertTrue(usesMediaStoreOriginalRoute(29))
        assertContentEquals(
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION),
            androidMediaLocationRequestPermissions(29),
        )
        // Stock AOSP API 29: permissionToOp(ACCESS_MEDIA_LOCATION) == null.
        assertTrue(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 29,
                permissionGranted = true,
                appOpMode = null,
                readExternalStorageGranted = true,
                readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        assertTrue(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 29,
                permissionGranted = true,
                appOpMode = AppOpsManager.MODE_ALLOWED,
                readExternalStorageGranted = true,
                readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        // Explicit non-allowed ACCESS_MEDIA_LOCATION AppOp modes (including MODE_ERRORED from OEM check failure) fail closed.
        for (badMode in listOf(AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_DEFAULT)) {
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = 29,
                    permissionGranted = true,
                    appOpMode = badMode,
                    readExternalStorageGranted = true,
                    readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
                ),
            )
        }
        // Missing ACCESS_MEDIA_LOCATION or missing/non-allowed READ_EXTERNAL_STORAGE fails closed.
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 29,
                permissionGranted = false,
                appOpMode = null,
                readExternalStorageGranted = true,
                readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        assertFalse(
            evaluateAndroidMediaLocationAccess(
                sdkInt = 29,
                permissionGranted = true,
                appOpMode = null,
                readExternalStorageGranted = false,
                readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
            ),
        )
        for (badReadOp in listOf(null, AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_DEFAULT)) {
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = 29,
                    permissionGranted = true,
                    appOpMode = null,
                    readExternalStorageGranted = true,
                    readExternalStorageAppOpMode = badReadOp,
                ),
            )
        }
    }

    @Test
    fun api30To32RequireBothPermissionsAndBothAppOpsStrictlyAllowed() {
        for (api in 30..32) {
            assertTrue(usesMediaStoreOriginalRoute(api))
            assertContentEquals(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION),
                androidMediaLocationRequestPermissions(api),
            )
            assertTrue(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = true,
                    appOpMode = AppOpsManager.MODE_ALLOWED,
                    readExternalStorageGranted = true,
                    readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
                ),
            )
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = true,
                    appOpMode = null,
                    readExternalStorageGranted = true,
                    readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
                ),
            )
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = true,
                    appOpMode = AppOpsManager.MODE_ALLOWED,
                    readExternalStorageGranted = true,
                    readExternalStorageAppOpMode = null,
                ),
            )
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = true,
                    appOpMode = AppOpsManager.MODE_IGNORED,
                    readExternalStorageGranted = true,
                    readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
                ),
            )
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = true,
                    appOpMode = AppOpsManager.MODE_ALLOWED,
                    readExternalStorageGranted = false,
                    readExternalStorageAppOpMode = AppOpsManager.MODE_ALLOWED,
                ),
            )
        }
    }

    @Test
    fun api33PlusRequireOnlyAccessMediaLocationAllowedAndIgnoreReadExternalStorage() {
        for (api in listOf(33, 34, 36, 37)) {
            assertFalse(usesMediaStoreOriginalRoute(api))
            assertContentEquals(
                arrayOf(Manifest.permission.ACCESS_MEDIA_LOCATION),
                androidMediaLocationRequestPermissions(api),
            )
            assertTrue(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = true,
                    appOpMode = AppOpsManager.MODE_ALLOWED,
                    readExternalStorageGranted = false,
                    readExternalStorageAppOpMode = null,
                ),
            )
            for (badMode in listOf(null, AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED, AppOpsManager.MODE_DEFAULT)) {
                assertFalse(
                    evaluateAndroidMediaLocationAccess(
                        sdkInt = api,
                        permissionGranted = true,
                        appOpMode = badMode,
                    ),
                )
            }
            assertFalse(
                evaluateAndroidMediaLocationAccess(
                    sdkInt = api,
                    permissionGranted = false,
                    appOpMode = AppOpsManager.MODE_ALLOWED,
                ),
            )
        }
    }

    @Test
    fun resolveAppOpModeDistinguishesAbsentOpFromCheckErrorsAndApi26To28ShortCircuits() {
        assertNull(resolveAppOpMode(permissionToOp = { null }, checkOp = { error("must not call") }))
        assertEquals(
            AppOpsManager.MODE_ALLOWED,
            resolveAppOpMode(permissionToOp = { "android:access_media_location" }, checkOp = { AppOpsManager.MODE_ALLOWED }),
        )
        assertEquals(
            AppOpsManager.MODE_ERRORED,
            resolveAppOpMode(permissionToOp = { throw SecurityException("boom") }, checkOp = { AppOpsManager.MODE_ALLOWED }),
        )
        assertEquals(
            AppOpsManager.MODE_ERRORED,
            resolveAppOpMode(permissionToOp = { "android:access_media_location" }, checkOp = { throw IllegalStateException("no service") }),
        )

        // API 26–28 must short-circuit true without touching permission or AppOps APIs.
        for (api in 26..28) {
            assertTrue(
                hasAndroidMediaLocationAccessForSdk(
                    sdkInt = api,
                    isPermissionGranted = { error("must not query permissions on API $api") },
                    checkAppOp = { error("must not query AppOps on API $api") },
                ),
            )
        }

        // API 29 OEM check error fails closed (MODE_ERRORED != null).
        assertFalse(
            hasAndroidMediaLocationAccessForSdk(
                sdkInt = 29,
                isPermissionGranted = { true },
                checkAppOp = { perm ->
                    when (perm) {
                        Manifest.permission.READ_EXTERNAL_STORAGE -> AppOpsManager.MODE_ALLOWED
                        Manifest.permission.ACCESS_MEDIA_LOCATION -> resolveAppOpMode(
                            permissionToOp = { "oem:access_media_location" },
                            checkOp = { throw SecurityException("appops denied") },
                        )
                        else -> AppOpsManager.MODE_ERRORED
                    }
                },
            ),
        )
    }
}
