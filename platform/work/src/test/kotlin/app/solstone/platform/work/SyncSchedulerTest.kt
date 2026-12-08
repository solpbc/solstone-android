// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import androidx.work.NetworkType
import androidx.work.OutOfQuotaPolicy
import kotlin.test.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SyncSchedulerTest {
    @Test
    fun periodicPlanUpdatesWorkAndRequiresConnectedNetwork() {
        assertEquals(ExistingPeriodicWorkPolicy.UPDATE, SyncScheduler.PERIODIC_WORK_POLICY)
        assertEquals(NetworkType.CONNECTED, SyncScheduler.networkConstraints().requiredNetworkType)
    }

    @Test
    fun aSyncRequestReplacesAWaitingSyncButNeverARunningOne() {
        // A sync left in retry backoff after an unreachable journal is replaced, so the next
        // request runs as soon as there is a network instead of waiting out the backoff.
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.nowWorkPolicy(listOf(info(WorkInfo.State.ENQUEUED))))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.nowWorkPolicy(listOf(info(WorkInfo.State.SUCCEEDED))))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.nowWorkPolicy(emptyList()))
        assertEquals(ExistingWorkPolicy.KEEP, SyncScheduler.nowWorkPolicy(listOf(info(WorkInfo.State.RUNNING))))
        assertEquals(ExistingWorkPolicy.KEEP, SyncScheduler.nowWorkPolicy(null))
    }

    private fun info(state: WorkInfo.State) = WorkInfo(UUID.randomUUID(), state, emptySet())

    @Test
    fun aFollowUpRunsAfterARunningOneAndIsNeverDroppedOrDoubled() {
        // A follow-up asked for while one runs goes after it; a waiting one already covers it.
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, SyncScheduler.followUpWorkPolicy(listOf(info(WorkInfo.State.RUNNING))))
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, SyncScheduler.followUpWorkPolicy(null))
        assertEquals(ExistingWorkPolicy.KEEP, SyncScheduler.followUpWorkPolicy(listOf(info(WorkInfo.State.ENQUEUED))))
        assertEquals(ExistingWorkPolicy.KEEP, SyncScheduler.followUpWorkPolicy(listOf(info(WorkInfo.State.RUNNING), info(WorkInfo.State.BLOCKED))))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.followUpWorkPolicy(listOf(info(WorkInfo.State.SUCCEEDED))))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.followUpWorkPolicy(emptyList()))
        kotlin.test.assertNotEquals(SyncScheduler.NOW_WORK_NAME, SyncScheduler.FOLLOW_UP_WORK_NAME)
    }

    @Test
    fun aSyncNowIsExpeditedOnlyFromApi31() {
        // Below 31 an expedited request needs foreground info the worker does not have, and the
        // app crashed at launch. There it runs as ordinary work; from 31 it stays expedited.
        val old = SyncScheduler.nowWorkRequest("phone", 30)
        val modern = SyncScheduler.nowWorkRequest("phone", 31)
        assertFalse(old.workSpec.expedited)
        assertTrue(modern.workSpec.expedited)
        assertEquals(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST, modern.workSpec.outOfQuotaPolicy)
        for (request in listOf(old, modern)) {
            assertEquals(NetworkType.CONNECTED, request.workSpec.constraints.requiredNetworkType)
            assertEquals("phone", request.workSpec.input.getString(SyncScheduler.STREAM_TYPE_KEY))
        }
    }

    @Test
    fun streamInputCarriesStreamType() {
        assertEquals("glasses", SyncScheduler.streamInputData("glasses").getString(SyncScheduler.STREAM_TYPE_KEY))
    }

    @Test
    fun afterConfirmWorkPolicyAndName() {
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.AFTER_CONFIRM_WORK_POLICY)
        kotlin.test.assertNotEquals(SyncScheduler.NOW_WORK_NAME, SyncScheduler.AFTER_CONFIRM_WORK_NAME)
        kotlin.test.assertNotEquals(SyncScheduler.PERIODIC_WORK_NAME, SyncScheduler.AFTER_CONFIRM_WORK_NAME)
    }

    @Test
    fun importRetryWorkPolicyAppendsBehindRunningOnlyWhenCompletingCleanlyAndReplacesOtherwise() {
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.importRetryWorkPolicy(emptyList(), allowAppendIfRunning = true))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.SUCCEEDED)), allowAppendIfRunning = true))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.ENQUEUED)), allowAppendIfRunning = true))
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.RUNNING)), allowAppendIfRunning = true))
        assertEquals(ExistingWorkPolicy.APPEND_OR_REPLACE, SyncScheduler.importRetryWorkPolicy(null, allowAppendIfRunning = true))
        assertEquals(
            ExistingWorkPolicy.KEEP,
            SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.RUNNING), info(WorkInfo.State.BLOCKED)), allowAppendIfRunning = true),
        )

        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.importRetryWorkPolicy(emptyList(), allowAppendIfRunning = false))
        assertEquals(ExistingWorkPolicy.REPLACE, SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.ENQUEUED)), allowAppendIfRunning = false))
        assertEquals(null, SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.RUNNING)), allowAppendIfRunning = false))
        assertEquals(null, SyncScheduler.importRetryWorkPolicy(listOf(info(WorkInfo.State.BLOCKED)), allowAppendIfRunning = false))
        assertEquals(null, SyncScheduler.importRetryWorkPolicy(null, allowAppendIfRunning = false))

        kotlin.test.assertNotEquals(SyncScheduler.NOW_WORK_NAME, SyncScheduler.IMPORT_RETRY_WORK_NAME)
        kotlin.test.assertNotEquals(SyncScheduler.FOLLOW_UP_WORK_NAME, SyncScheduler.IMPORT_RETRY_WORK_NAME)
        kotlin.test.assertNotEquals(SyncScheduler.AFTER_CONFIRM_WORK_NAME, SyncScheduler.IMPORT_RETRY_WORK_NAME)
        kotlin.test.assertNotEquals(SyncScheduler.PERIODIC_WORK_NAME, SyncScheduler.IMPORT_RETRY_WORK_NAME)
    }
}
