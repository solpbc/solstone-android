// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.platform.work.ResumableImportSessionControl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportUploadSchedulerTest {
    @Test
    fun decideScheduleRoutePreservesUidtOnValidatedNetworksAndUsesLocalFallbackOnUnvalidatedLan() {
        // 1. API 35 with validated network + large/resumable pending import -> UIDT Job 7401.
        assertEquals(
            ImportScheduleRoute.UIDT_JOB,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 35,
                hasValidatedNetwork = true,
                hasPending = true,
                hasLargeOrResumable = true,
                isActive = false,
                isResumeOnly = false,
            ),
        )
        assertEquals(
            ImportScheduleRoute.UIDT_JOB,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 35,
                hasValidatedNetwork = true,
                hasPending = true,
                hasLargeOrResumable = true,
                isActive = false,
                isResumeOnly = true,
            ),
        )

        // 2. API 35 on Wi-Fi / LAN without validated internet -> single-owner local fallback
        //    (avoids both JobScheduler NETWORK_TYPE_ANY and WorkManager NetworkType.CONNECTED stalls).
        assertEquals(
            ImportScheduleRoute.LOCAL_FALLBACK,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 35,
                hasValidatedNetwork = false,
                hasPending = true,
                hasLargeOrResumable = true,
                isActive = false,
                isResumeOnly = false,
            ),
        )
        assertEquals(
            ImportScheduleRoute.LOCAL_FALLBACK,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 35,
                hasValidatedNetwork = false,
                hasPending = true,
                hasLargeOrResumable = true,
                isActive = false,
                isResumeOnly = true,
            ),
        )

        // 3. Single-owner guarantee: when a runner is already active, both scheduleForImports
        //    and resumePendingLargeImports only wake it and never start a duplicate transfer.
        for (validated in listOf(true, false)) {
            for (resumeOnly in listOf(false, true)) {
                assertEquals(
                    ImportScheduleRoute.WAKE_ACTIVE,
                    ImportUploadScheduler.decideScheduleRoute(
                        sdkInt = 35,
                        hasValidatedNetwork = validated,
                        hasPending = true,
                        hasLargeOrResumable = true,
                        isActive = true,
                        isResumeOnly = resumeOnly,
                    ),
                )
            }
        }

        // 4. API 33 validated preserves WorkManager on schedule and no-ops on resume;
        //    API 33 unvalidated uses local fallback so direct-LAN imports do not stall on WorkManager.
        assertEquals(
            ImportScheduleRoute.WORK_MANAGER,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 33,
                hasValidatedNetwork = true,
                hasPending = true,
                hasLargeOrResumable = true,
                isActive = false,
                isResumeOnly = false,
            ),
        )
        assertEquals(
            ImportScheduleRoute.NONE,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 33,
                hasValidatedNetwork = true,
                hasPending = true,
                hasLargeOrResumable = true,
                isActive = false,
                isResumeOnly = true,
            ),
        )
        assertEquals(
            ImportScheduleRoute.LOCAL_FALLBACK,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 33,
                hasValidatedNetwork = false,
                hasPending = true,
                hasLargeOrResumable = false,
                isActive = false,
                isResumeOnly = false,
            ),
        )

        // 5. Idle queue schedules nothing.
        assertEquals(
            ImportScheduleRoute.NONE,
            ImportUploadScheduler.decideScheduleRoute(
                sdkInt = 35,
                hasValidatedNetwork = false,
                hasPending = false,
                hasLargeOrResumable = false,
                isActive = false,
                isResumeOnly = false,
            ),
        )
    }

    @Test
    fun aStoppedRunThatEndsLateLeavesTheNextOneAlone() {
        val runs = ImportUploadRuns<String>()
        val released = mutableListOf<String>()
        val first = runs.start(ResumableImportSessionControl(), "wifi") { released += "first" }
        first.control.requestStop()
        val second = runs.start(ResumableImportSessionControl(), "wifi") { released += "second" }

        first.hasRemainingWork = false
        first.release()

        assertSame(second, runs.latest)
        assertTrue("Stopping the second run must still ask for another", second.hasRemainingWork)
        assertEquals(listOf("first"), released)
        runs.networkChanged("cell")
        assertEquals("A network change must reach the run that is going", "cell", second.network)
        assertEquals("wifi", first.network)
        assertFalse(second.control.isStopped)
    }

    @Test
    fun isDedicatedImportRunnerActiveOrPendingCoversActivePendingLanAndSdkTruthTable() {
        // Active runner always owns large imports regardless of API level, network validation, or JobScheduler pending state.
        for (sdkInt in listOf(26, 33, 34, 35)) {
            for (validated in listOf(true, false)) {
                for (pendingJob in listOf(true, false)) {
                    assertTrue(
                        "active runner must claim ownership for sdk=$sdkInt validated=$validated pending=$pendingJob",
                        ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(
                            sdkInt = sdkInt,
                            isActive = true,
                            hasValidatedNetwork = validated,
                            hasPendingJob = pendingJob,
                        ),
                    )
                }
            }
        }

        // Inactive + API 34+ + validated network + pending Job 7401 -> deferred to UIDT job.
        for (sdkInt in listOf(34, 35)) {
            assertTrue(
                ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(
                    sdkInt = sdkInt,
                    isActive = false,
                    hasValidatedNetwork = true,
                    hasPendingJob = true,
                ),
            )
            // Unvalidated LAN with pending Job 7401 must NOT defer (JobScheduler cannot run it without VALIDATED).
            assertFalse(
                ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(
                    sdkInt = sdkInt,
                    isActive = false,
                    hasValidatedNetwork = false,
                    hasPendingJob = true,
                ),
            )
            // No pending Job 7401 on API 34+ must NOT defer (prevents background stranding).
            assertFalse(
                ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(
                    sdkInt = sdkInt,
                    isActive = false,
                    hasValidatedNetwork = true,
                    hasPendingJob = false,
                ),
            )
            assertFalse(
                ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(
                    sdkInt = sdkInt,
                    isActive = false,
                    hasValidatedNetwork = false,
                    hasPendingJob = false,
                ),
            )
        }

        // API < 34 when inactive never defers to UIDT.
        for (sdkInt in listOf(26, 33)) {
            for (validated in listOf(true, false)) {
                for (pendingJob in listOf(true, false)) {
                    assertFalse(
                        ImportUploadScheduler.isDedicatedImportRunnerActiveOrPending(
                            sdkInt = sdkInt,
                            isActive = false,
                            hasValidatedNetwork = validated,
                            hasPendingJob = pendingJob,
                        ),
                    )
                }
            }
        }
    }
}
