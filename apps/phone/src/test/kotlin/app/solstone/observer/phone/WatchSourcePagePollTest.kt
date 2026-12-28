// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.formfactor.phone.WatchSourcePageModel
import app.solstone.observer.phone.wear.PhoneWatchContactStore
import app.solstone.observer.phone.wear.WatchPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class WatchSourcePagePollTest {
    @Test
    fun idlePollWithNoContactAndNoReceiptShortCircuitsBeforeIpcAndDbReads() {
        var storageReads = 0
        var heldReads = 0
        var playServicesReads = 0
        var garminBuilds = 0

        val page = pollWatchSourcePage(
            contact = null,
            firstReceiptEpochMs = null,
            storageLow = { storageReads++; false },
            heldOnPhone = { heldReads++; 0 },
            playServicesAvailable = { playServicesReads++; true },
            nowMs = 1_000_000L,
            buildGarmin = { _, _, _, _, _ -> garminBuilds++; WatchSourcePageModel() },
            onUpdateSolstoneApp = {},
            onUpdatePlayServices = {},
        )

        assertNull(page)
        assertEquals(0, storageReads)
        assertEquals(0, heldReads)
        assertEquals(0, playServicesReads)
        assertEquals(0, garminBuilds)
    }

    @Test
    fun wearContactOrReceiptRunsProvidersAndPreservesModelEqualityWithStableCallbacks() {
        var storageReads = 0
        var heldReads = 0
        var playServicesReads = 0
        val onUpdateApp = {}
        val onUpdatePlay = {}
        val contact = PhoneWatchContactStore.Contact(
            at = 1_000_000L,
            version = WatchCourierProtocol.PROTOCOL_VERSION - 1,
            sealedWaiting = 2,
            platform = WatchPlatform.WEAR,
        )

        val firstTick = pollWatchSourcePage(
            contact = contact,
            firstReceiptEpochMs = 500_000L,
            storageLow = { storageReads++; false },
            heldOnPhone = { heldReads++; 3 },
            playServicesAvailable = { playServicesReads++; false },
            nowMs = 1_005_000L,
            buildGarmin = { _, _, _, _, _ -> error("must not build garmin for wear contact") },
            onUpdateSolstoneApp = onUpdateApp,
            onUpdatePlayServices = onUpdatePlay,
        )
        val secondTick = pollWatchSourcePage(
            contact = contact,
            firstReceiptEpochMs = 500_000L,
            storageLow = { storageReads++; false },
            heldOnPhone = { heldReads++; 3 },
            playServicesAvailable = { playServicesReads++; false },
            nowMs = 1_007_000L,
            buildGarmin = { _, _, _, _, _ -> error("must not build garmin for wear contact") },
            onUpdateSolstoneApp = onUpdateApp,
            onUpdatePlayServices = onUpdatePlay,
        )

        assertNotNull(firstTick)
        assertEquals(firstTick, secondTick)
        assertEquals(2, storageReads)
        assertEquals(2, heldReads)
        assertEquals(2, playServicesReads)

        // Receipt-only (null contact) also evaluates providers.
        val receiptOnly = pollWatchSourcePage(
            contact = null,
            firstReceiptEpochMs = 500_000L,
            storageLow = { storageReads++; false },
            heldOnPhone = { heldReads++; 1 },
            playServicesAvailable = { playServicesReads++; true },
            nowMs = 1_009_000L,
            buildGarmin = { _, _, _, _, _ -> error("must not build garmin") },
            onUpdateSolstoneApp = onUpdateApp,
            onUpdatePlayServices = onUpdatePlay,
        )
        assertNotNull(receiptOnly)
        assertEquals(3, storageReads)
        assertEquals(3, heldReads)
        assertEquals(3, playServicesReads)

        // Error fallback preserves equality with stable retry callback.
        val retry = {}
        val fallback1 = buildWatchReadErrorFallback(contact = contact, priorPage = firstTick, onRetry = retry)
        val fallback2 = buildWatchReadErrorFallback(contact = contact, priorPage = firstTick, onRetry = retry)
        assertEquals(fallback1, fallback2)
    }

    @Test
    fun garminContactDispatchesToGarminBuilderWithoutPlayServicesCheck() {
        var playServicesReads = 0
        var garminBuilds = 0
        val garmin = PhoneWatchContactStore.Contact(
            at = 1_000_000L,
            version = 1,
            sealedWaiting = 0,
            platform = WatchPlatform.GARMIN,
        )

        val page = pollWatchSourcePage(
            contact = garmin,
            firstReceiptEpochMs = null,
            storageLow = { false },
            heldOnPhone = { 4 },
            playServicesAvailable = { playServicesReads++; true },
            nowMs = 1_005_000L,
            buildGarmin = { _, _, held, _, _ ->
                garminBuilds++
                WatchSourcePageModel(waitingCount = held)
            },
            onUpdateSolstoneApp = {},
            onUpdatePlayServices = {},
        )

        assertNotNull(page)
        assertEquals(4, page.waitingCount)
        assertEquals(1, garminBuilds)
        assertEquals(0, playServicesReads)
    }
}
