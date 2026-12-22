// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.phone.wear

import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.wearable.WearableStatusCodes
import java.util.concurrent.ExecutionException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class WatchCourierCapabilityTest {
    @Test
    fun existingCapabilityAllowsTheCallerToContinue() {
        acceptExistingCourierCapability {
            throw ExecutionException(ApiException(Status(WearableStatusCodes.DUPLICATE_CAPABILITY)))
        }
    }

    @Test
    fun otherRegistrationFailuresArePreserved() {
        val failure = ExecutionException(ApiException(Status(WearableStatusCodes.TARGET_NODE_NOT_CONNECTED)))
        assertSame(failure, assertFailsWith<ExecutionException> {
            acceptExistingCourierCapability { throw failure }
        })
    }

    @Test
    fun memoizerRegistersAtClockZeroCachesWithinTtlAndReregistersOnExpiry() {
        var nowMs = 0L
        val ttlMs = PhoneWatchCourierService.CAPABILITY_TTL_MS
        val memoizer = CourierCapabilityMemoizer(ttlMs = ttlMs, clockMs = { nowMs })
        var calls = 0

        // Starting monotonic clock at 0L catches 0L-sentinel bugs on the very first call.
        memoizer.ensure { calls++ }
        assertEquals(1, calls)

        memoizer.ensure { calls++ }
        assertEquals(1, calls)

        nowMs = ttlMs - 1L
        memoizer.ensure { calls++ }
        assertEquals(1, calls)

        nowMs = ttlMs
        memoizer.ensure { calls++ }
        assertEquals(2, calls)

        nowMs = ttlMs + 5_000L
        memoizer.ensure { calls++ }
        assertEquals(2, calls)
    }

    @Test
    fun memoizerCachesDuplicateCapabilityAndRetriesImmediatelyAfterTransientFailure() {
        var nowMs = 0L
        val memoizer = CourierCapabilityMemoizer(ttlMs = 60_000L, clockMs = { nowMs })
        var calls = 0

        val transient = ExecutionException(ApiException(Status(WearableStatusCodes.TARGET_NODE_NOT_CONNECTED)))
        assertSame(transient, assertFailsWith<ExecutionException> {
            memoizer.ensure {
                calls++
                throw transient
            }
        })
        assertEquals(1, calls)

        // Transient failure must not populate the cache; immediate retry runs and accepts DUPLICATE_CAPABILITY.
        memoizer.ensure {
            calls++
            throw ExecutionException(ApiException(Status(WearableStatusCodes.DUPLICATE_CAPABILITY)))
        }
        assertEquals(2, calls)

        nowMs = 10_000L
        memoizer.ensure { calls++ }
        assertEquals(2, calls)
    }
}
