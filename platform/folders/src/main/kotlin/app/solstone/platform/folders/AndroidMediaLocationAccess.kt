// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.folders

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import java.io.FileNotFoundException
import java.io.IOException

/** Minimum Android API level supported for unredacted photo-folder reads (Android 8.0 / API 26). */
const val ANDROID_MEDIA_LOCATION_MIN_SDK: Int = Build.VERSION_CODES.O

/** Minimum Android API level where Android defines `ACCESS_MEDIA_LOCATION` and prompts once (Android 10 / API 29). */
const val ANDROID_MEDIA_LOCATION_PROMPT_MIN_SDK: Int = Build.VERSION_CODES.Q

/** Maximum Android API level where `READ_EXTERNAL_STORAGE` (`maxSdkVersion="32"`) is declared and used (Android 12L / API 32). */
const val ANDROID_MEDIA_LOCATION_LEGACY_STORAGE_MAX_SDK: Int = Build.VERSION_CODES.S_V2

/**
 * Returns `true` on Android 10–12L (`API 29..32`), where unredacted local still-photo bytes must
 * be opened through `MediaStore.setRequireOriginal(MediaStore.getMediaUri(...))` after SAF tree
 * validation rather than plain SAF.
 */
fun usesMediaStoreOriginalRoute(sdkInt: Int): Boolean =
    sdkInt in ANDROID_MEDIA_LOCATION_PROMPT_MIN_SDK..ANDROID_MEDIA_LOCATION_LEGACY_STORAGE_MAX_SDK

/**
 * Runtime permissions required to read unredacted photo locations at [sdkInt]:
 * - Android 8.0–9 (`API 26–28`): none (no OS redaction).
 * - Android 10–12L (`API 29–32`): `[READ_EXTERNAL_STORAGE, ACCESS_MEDIA_LOCATION]` (one combined OS dialog).
 * - Android 13+ (`API 33+`): `[ACCESS_MEDIA_LOCATION]` only (`READ_EXTERNAL_STORAGE` is stripped by OS).
 */
fun androidMediaLocationRequestPermissions(sdkInt: Int): Array<String> = when {
    sdkInt < ANDROID_MEDIA_LOCATION_PROMPT_MIN_SDK -> emptyArray()
    sdkInt <= ANDROID_MEDIA_LOCATION_LEGACY_STORAGE_MAX_SDK -> arrayOf(
        Manifest.permission.READ_EXTERNAL_STORAGE,
        Manifest.permission.ACCESS_MEDIA_LOCATION,
    )
    else -> arrayOf(Manifest.permission.ACCESS_MEDIA_LOCATION)
}

/**
 * Pure fail-closed predicate for media-location access across Android 8–17+.
 *
 * - `API < 26`: fails closed (`false`).
 * - `API 26–28`: returns `true` (Android performs zero EXIF redaction and defines no permission).
 * - `API 29`: requires `READ_EXTERNAL_STORAGE` granted + `MODE_ALLOWED`, and `ACCESS_MEDIA_LOCATION`
 *   granted + (`null` when stock AOSP defines no AppOp for `ACCESS_MEDIA_LOCATION`, or
 *   `MODE_ALLOWED`). Any explicit non-allowed mode (`MODE_IGNORED`, `MODE_ERRORED`, `MODE_DEFAULT`)
 *   fails closed.
 * - `API 30–32`: requires both `READ_EXTERNAL_STORAGE` and `ACCESS_MEDIA_LOCATION` granted with
 *   both AppOps strictly `MODE_ALLOWED`.
 * - `API 33+`: requires `ACCESS_MEDIA_LOCATION` granted with its AppOp strictly `MODE_ALLOWED`.
 */
fun evaluateAndroidMediaLocationAccess(
    sdkInt: Int,
    permissionGranted: Boolean,
    appOpMode: Int?,
    readExternalStorageGranted: Boolean = false,
    readExternalStorageAppOpMode: Int? = null,
): Boolean = when {
    sdkInt < ANDROID_MEDIA_LOCATION_MIN_SDK -> false
    sdkInt < ANDROID_MEDIA_LOCATION_PROMPT_MIN_SDK -> true
    sdkInt == Build.VERSION_CODES.Q ->
        readExternalStorageGranted &&
            readExternalStorageAppOpMode == AppOpsManager.MODE_ALLOWED &&
            permissionGranted &&
            (appOpMode == null || appOpMode == AppOpsManager.MODE_ALLOWED)
    sdkInt <= ANDROID_MEDIA_LOCATION_LEGACY_STORAGE_MAX_SDK ->
        readExternalStorageGranted &&
            readExternalStorageAppOpMode == AppOpsManager.MODE_ALLOWED &&
            permissionGranted &&
            appOpMode == AppOpsManager.MODE_ALLOWED
    else -> permissionGranted && appOpMode == AppOpsManager.MODE_ALLOWED
}

/**
 * Resolves an Android AppOp mode while preserving the distinction between:
 * - `null`: the platform defines no AppOp string for this permission (stock AOSP API 29 `ACCESS_MEDIA_LOCATION`).
 * - [AppOpsManager.MODE_ERRORED]: an AppOp exists (or lookup threw), but checking failed or `AppOpsManager` was absent.
 */
internal fun resolveAppOpMode(
    permissionToOp: () -> String?,
    checkOp: (String) -> Int,
): Int? {
    val op = try {
        permissionToOp()
    } catch (_: Throwable) {
        return AppOpsManager.MODE_ERRORED
    } ?: return null
    return try {
        checkOp(op)
    } catch (_: Throwable) {
        AppOpsManager.MODE_ERRORED
    }
}

/**
 * Pure SDK-parameterized wrapper for [hasAndroidMediaLocationAccess].
 *
 * Short-circuits `API 26–28` before calling [isPermissionGranted] or [checkAppOp], so API 29+
 * symbols (`ACCESS_MEDIA_LOCATION`, `unsafeCheckOpNoThrow`) are never invoked on Android 8–9.
 */
internal fun hasAndroidMediaLocationAccessForSdk(
    sdkInt: Int,
    isPermissionGranted: (String) -> Boolean,
    checkAppOp: (String) -> Int?,
): Boolean {
    if (sdkInt < ANDROID_MEDIA_LOCATION_MIN_SDK) return false
    if (sdkInt < ANDROID_MEDIA_LOCATION_PROMPT_MIN_SDK) return true
    val mediaGranted = isPermissionGranted(Manifest.permission.ACCESS_MEDIA_LOCATION)
    if (!mediaGranted) return false
    if (sdkInt <= ANDROID_MEDIA_LOCATION_LEGACY_STORAGE_MAX_SDK) {
        val readGranted = isPermissionGranted(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (!readGranted) return false
        return evaluateAndroidMediaLocationAccess(
            sdkInt = sdkInt,
            permissionGranted = true,
            appOpMode = checkAppOp(Manifest.permission.ACCESS_MEDIA_LOCATION),
            readExternalStorageGranted = true,
            readExternalStorageAppOpMode = checkAppOp(Manifest.permission.READ_EXTERNAL_STORAGE),
        )
    }
    return evaluateAndroidMediaLocationAccess(
        sdkInt = sdkInt,
        permissionGranted = true,
        appOpMode = checkAppOp(Manifest.permission.ACCESS_MEDIA_LOCATION),
    )
}

/**
 * Evaluates live photo-location access for this app process across Android 8–17+.
 */
fun hasAndroidMediaLocationAccess(context: Context): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return true
    return hasAndroidMediaLocationAccessApi29Plus(context)
}

@RequiresApi(Build.VERSION_CODES.Q)
private fun hasAndroidMediaLocationAccessApi29Plus(context: Context): Boolean =
    hasAndroidMediaLocationAccessForSdk(
        sdkInt = Build.VERSION.SDK_INT,
        isPermissionGranted = { permission ->
            context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        },
        checkAppOp = { permission ->
            checkAppOpModeApi29Plus(context, permission)
        },
    )

@RequiresApi(Build.VERSION_CODES.Q)
private fun checkAppOpModeApi29Plus(context: Context, permission: String): Int? = resolveAppOpMode(
    permissionToOp = { AppOpsManager.permissionToOp(permission) },
    checkOp = { op ->
        val appOps = context.getSystemService(AppOpsManager::class.java)
            ?: return@resolveAppOpMode AppOpsManager.MODE_ERRORED
        appOps.unsafeCheckOpNoThrow(op, Process.myUid(), context.packageName)
    },
)

/** Result of resolving and opening an unredacted `MediaStore.setRequireOriginal` file descriptor on API 29–32. */
sealed interface MediaStoreOpenResult {
    data class Opened(val descriptor: ParcelFileDescriptor) : MediaStoreOpenResult

    /** Unindexed / `.nomedia` / non-MediaStore URI / MediaStore access refused: caller may fall back fail-closed to SAF. */
    data object NotIndexedOrRefused : MediaStoreOpenResult

    /** Transient I/O or transitioning-storage error on an indexed URI: caller retries later rather than poisoning state. */
    data object TransientUnavailable : MediaStoreOpenResult
}

internal fun openMediaStoreOriginalWith(
    signal: CancellationSignal?,
    resolveMediaUri: () -> Uri?,
    wrapRequireOriginal: (Uri) -> Uri,
    openPfd: (Uri, CancellationSignal?) -> ParcelFileDescriptor?,
): MediaStoreOpenResult {
    return try {
        signal?.throwIfCanceled()
        val mediaUri = resolveMediaUri() ?: return MediaStoreOpenResult.NotIndexedOrRefused
        signal?.throwIfCanceled()
        val originalUri = wrapRequireOriginal(mediaUri)
        val pfd = openPfd(originalUri, signal) ?: return MediaStoreOpenResult.TransientUnavailable
        MediaStoreOpenResult.Opened(pfd)
    } catch (e: OperationCanceledException) {
        throw e
    } catch (_: SecurityException) {
        MediaStoreOpenResult.NotIndexedOrRefused
    } catch (_: UnsupportedOperationException) {
        MediaStoreOpenResult.NotIndexedOrRefused
    } catch (_: IllegalArgumentException) {
        MediaStoreOpenResult.NotIndexedOrRefused
    } catch (_: FileNotFoundException) {
        MediaStoreOpenResult.NotIndexedOrRefused
    } catch (_: NullPointerException) {
        MediaStoreOpenResult.NotIndexedOrRefused
    } catch (_: IllegalStateException) {
        MediaStoreOpenResult.TransientUnavailable
    } catch (_: IOException) {
        MediaStoreOpenResult.TransientUnavailable
    }
}

/**
 * Resolves a SAF document inside an owner-chosen tree to its `MediaStore.setRequireOriginal`
 * descriptor on Android 10–12L (`API 29–32`). Callers MUST validate SAF tree access first.
 */
@RequiresApi(Build.VERSION_CODES.Q)
fun openAndroidMediaStoreOriginalDescriptor(
    context: Context,
    treeUri: Uri,
    documentId: String,
    signal: CancellationSignal?,
): MediaStoreOpenResult = openMediaStoreOriginalWith(
    signal = signal,
    resolveMediaUri = {
        val documentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        MediaStore.getMediaUri(context, documentUri)
    },
    wrapRequireOriginal = { mediaUri -> MediaStore.setRequireOriginal(mediaUri) },
    openPfd = { originalUri, cancel -> context.contentResolver.openFileDescriptor(originalUri, "r", cancel) },
)
