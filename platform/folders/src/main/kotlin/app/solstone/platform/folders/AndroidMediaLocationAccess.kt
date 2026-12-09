// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process

/**
 * Minimum Android API level where the SAF + `ACCESS_MEDIA_LOCATION` flow and its system permission
 * dialog behavior are enabled (Android 14 / API 34).
 */
const val ANDROID_MEDIA_LOCATION_MIN_SDK: Int = Build.VERSION_CODES.UPSIDE_DOWN_CAKE

/**
 * Pure fail-closed predicate for media-location access.
 *
 * Returns `true` only on Android 14+ when both the runtime permission is granted and the
 * `ACCESS_MEDIA_LOCATION` AppOp resolves to `MODE_ALLOWED`. Missing AppOps service, unresolvable
 * op string, `MODE_IGNORED`, `MODE_ERRORED`, or any non-`MODE_ALLOWED` mode fail closed.
 */
fun evaluateAndroidMediaLocationAccess(
    sdkInt: Int,
    permissionGranted: Boolean,
    appOpMode: Int?,
): Boolean = sdkInt >= ANDROID_MEDIA_LOCATION_MIN_SDK &&
    permissionGranted &&
    appOpMode == AppOpsManager.MODE_ALLOWED

/**
 * Evaluates live `ACCESS_MEDIA_LOCATION` access for this app process.
 *
 * Always fails closed on Android 8-13 (`API < 34`) or if either `checkSelfPermission` or
 * `AppOpsManager.unsafeCheckOpNoThrow` is not allowed.
 */
fun hasAndroidMediaLocationAccess(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < ANDROID_MEDIA_LOCATION_MIN_SDK) return false
    val permissionGranted = context.checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) ==
        PackageManager.PERMISSION_GRANTED
    if (!permissionGranted) return false
    val appOps = context.getSystemService(AppOpsManager::class.java)
    val op = AppOpsManager.permissionToOp(Manifest.permission.ACCESS_MEDIA_LOCATION)
    val mode = if (appOps != null && op != null) {
        runCatching {
            appOps.unsafeCheckOpNoThrow(op, Process.myUid(), context.packageName)
        }.getOrNull()
    } else {
        null
    }
    return evaluateAndroidMediaLocationAccess(
        sdkInt = Build.VERSION.SDK_INT,
        permissionGranted = permissionGranted,
        appOpMode = mode,
    )
}
