// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

/**
 * Host seam letting [SyncWorker] defer large or already-resumable imports while a dedicated
 * upload runner (such as the phone app's API 34+ user-initiated job or direct-LAN fallback) is
 * active or pending, while still picking them up whenever no dedicated runner is scheduled.
 */
interface ImportUploadRunnerHost {
    fun isDedicatedImportRunnerActiveOrPending(): Boolean
    fun dedicatedImportThresholdBytes(instanceId: String): Long
}
