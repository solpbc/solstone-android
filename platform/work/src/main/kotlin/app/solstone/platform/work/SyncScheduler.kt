// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import android.os.Build
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

object SyncScheduler {
    const val PERIODIC_WORK_NAME = "solstone-sync-periodic"
    const val NOW_WORK_NAME = "solstone-sync-now"
    const val AFTER_CONFIRM_WORK_NAME = "solstone-sync-after-confirm"
    const val FOLLOW_UP_WORK_NAME = "solstone-sync-follow-up"
    const val IMPORT_RETRY_WORK_NAME = "solstone-sync-import-retry"
    const val STREAM_TYPE_KEY = "stream_type"
    internal val PERIODIC_WORK_POLICY = ExistingPeriodicWorkPolicy.UPDATE
    internal val AFTER_CONFIRM_WORK_POLICY = ExistingWorkPolicy.REPLACE

    fun enqueuePeriodic(context: Context, streamType: String) {
        val request = PeriodicWorkRequestBuilder<SyncWorker>(15, TimeUnit.MINUTES)
            .setConstraints(networkConstraints())
            .setInputData(streamInputData(streamType))
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            PERIODIC_WORK_POLICY,
            request,
        )
    }

    fun enqueueNow(context: Context, streamType: String) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val request = nowWorkRequest(streamType, Build.VERSION.SDK_INT)
        // The policy depends on what is already there, read off the caller's thread: this is
        // called from the main thread at startup and from the owner's own "sync now".
        val existing = workManager.getWorkInfosForUniqueWork(NOW_WORK_NAME)
        existing.addListener(
            {
                val policy = nowWorkPolicy(runCatching { existing.get() }.getOrNull())
                workManager.enqueueUniqueWork(NOW_WORK_NAME, policy, request)
            },
            Runnable::run,
        )
    }

    fun enqueueAfterConfirm(context: Context, streamType: String) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(networkConstraints())
            .setInputData(streamInputData(streamType))
            .build()
        workManager.enqueueUniqueWork(AFTER_CONFIRM_WORK_NAME, AFTER_CONFIRM_WORK_POLICY, request)
    }

    /**
     * Make sure a sync runs after the current one, for work the current one could not reach: an
     * import shared while it was running, or more imports than one run takes.
     *
     * It has its own unique name, so a running "now" sync cannot swallow it the way KEEP drops
     * a request made during a run.
     */
    fun enqueueFollowUp(context: Context, streamType: String) {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(networkConstraints())
            .setInputData(streamInputData(streamType))
            .build()
        val existing = workManager.getWorkInfosForUniqueWork(FOLLOW_UP_WORK_NAME)
        existing.addListener(
            {
                val policy = followUpWorkPolicy(runCatching { existing.get() }.getOrNull())
                workManager.enqueueUniqueWork(FOLLOW_UP_WORK_NAME, policy, request)
            },
            Runnable::run,
        )
    }

    /**
     * One waiting follow-up is enough, so a waiting one is kept. A running one is appended to,
     * so the new follow-up runs after it rather than being dropped. Otherwise it is replaced.
     */
    internal fun followUpWorkPolicy(existing: List<WorkInfo>?): ExistingWorkPolicy =
        when {
            existing == null -> ExistingWorkPolicy.APPEND_OR_REPLACE
            existing.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.BLOCKED } -> ExistingWorkPolicy.KEEP
            existing.any { it.state == WorkInfo.State.RUNNING } -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }

    /**
     * Schedule a delayed sync run for one or more imports waiting in retry backoff.
     *
     * Runs synchronously on the worker's background thread so the delayed wakeup is committed to
     * WorkManager before the current worker returns and the OS can freeze the process.
     */
    fun enqueueImportRetry(
        context: Context,
        streamType: String,
        delayMs: Long,
        allowAppendIfRunning: Boolean = true,
    ): Boolean {
        val workManager = WorkManager.getInstance(context.applicationContext)
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setInitialDelay(delayMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            .setConstraints(networkConstraints())
            .setInputData(streamInputData(streamType))
            .build()
        val existing = runCatching {
            workManager.getWorkInfosForUniqueWork(IMPORT_RETRY_WORK_NAME).get(5, TimeUnit.SECONDS)
        }.getOrNull()
        val policy = importRetryWorkPolicy(existing, allowAppendIfRunning) ?: return false
        workManager.enqueueUniqueWork(IMPORT_RETRY_WORK_NAME, policy, request).result.get(5, TimeUnit.SECONDS)
        return true
    }

    /**
     * Never replace a currently running import-retry worker (which may be the caller itself).
     * When the caller is completing cleanly ([allowAppendIfRunning] == true), append a single
     * delayed child so WorkManager runs it once the running attempt completes. When the caller
     * itself is returning `Result.retry()` ([allowAppendIfRunning] == false), do not append a
     * blocked child behind a running import-retry worker.
     */
    internal fun importRetryWorkPolicy(
        existing: List<WorkInfo>?,
        allowAppendIfRunning: Boolean = true,
    ): ExistingWorkPolicy? =
        when {
            existing == null -> if (allowAppendIfRunning) ExistingWorkPolicy.APPEND_OR_REPLACE else null
            existing.any { it.state == WorkInfo.State.RUNNING } -> when {
                !allowAppendIfRunning -> null
                existing.any { it.state == WorkInfo.State.BLOCKED } -> ExistingWorkPolicy.KEEP
                else -> ExistingWorkPolicy.APPEND_OR_REPLACE
            }
            !allowAppendIfRunning && existing.any { it.state == WorkInfo.State.BLOCKED } -> null
            else -> ExistingWorkPolicy.REPLACE
        }

    /**
     * A request replaces a sync that is only waiting, and never one that is running.
     *
     * ⛔ Not KEEP throughout: after an unreachable journal the waiting sync sits in retry backoff,
     * which grows to hours, and KEEP dropped every request behind it, the owner's own "sync now"
     * and each finished segment's included. A running sync is kept, because replacing it would
     * cancel a drain mid-upload, and a running drain picks up what sealed under it. Unknown state
     * keeps too, the old behaviour.
     */
    internal fun nowWorkPolicy(existing: List<WorkInfo>?): ExistingWorkPolicy =
        when {
            existing == null -> ExistingWorkPolicy.KEEP
            existing.any { it.state == WorkInfo.State.RUNNING } -> ExistingWorkPolicy.KEEP
            else -> ExistingWorkPolicy.REPLACE
        }

    /**
     * The "now" sync is expedited only on API 31 and later.
     *
     * ⛔ Below 31, WorkManager runs expedited work as a foreground service and asks the worker for
     * its foreground info. [SyncWorker] has none, so the default throws and the app crashed on
     * every launch on Android 8 to 11. There the sync runs as ordinary work instead.
     */
    internal fun nowWorkRequest(streamType: String, sdkInt: Int): OneTimeWorkRequest {
        val builder = OneTimeWorkRequestBuilder<SyncWorker>()
        if (sdkInt >= Build.VERSION_CODES.S) {
            builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }
        return builder
            .setConstraints(networkConstraints())
            .setInputData(streamInputData(streamType))
            .build()
    }

    internal fun networkConstraints(): Constraints =
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

    internal fun streamInputData(streamType: String): Data =
        Data.Builder()
            .putString(STREAM_TYPE_KEY, streamType)
            .build()
}
