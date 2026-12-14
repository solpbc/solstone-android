// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.watch.courier.GarminSlv3Protocol
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.phone.buildWatchReadErrorFallback
import app.solstone.observer.phone.buildWearWatchSourcePageModel
import app.solstone.observer.phone.garmin.GarminWatchPage.DeadEnd
import app.solstone.observer.phone.wear.PhoneWatchContactStore
import app.solstone.observer.phone.wear.WatchPlatform
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The watch page names one Garmin dead end at a time, the one the owner must clear first. */
class GarminWatchPageTest {
    private fun contact(
        version: Int? = GarminSlv3Protocol.PROTO_VERSION,
        storageFull: Boolean = false,
        sealedWaiting: Int? = 0,
    ) = PhoneWatchContactStore.Contact(
        at = 1L,
        version = version,
        sealedWaiting = sealedWaiting,
        platform = WatchPlatform.GARMIN,
        storageFull = storageFull,
    )

    private fun status(
        connect: GarminEnvironmentProbe.ConnectAppStatus = GarminEnvironmentProbe.ConnectAppStatus.READY,
        device: GarminDeviceStatus = GarminDeviceStatus.CONNECTED,
        app: GarminWatchAppStatus = GarminWatchAppStatus.Installed(1),
    ) = GarminStatusSnapshot(connectAppStatus = connect, deviceStatus = device, deviceName = null, watchAppStatus = app)

    @Test
    fun aHealthyFreshLinkNamesNothing() {
        assertNull(GarminWatchPage.deadEnd(status(), contact(), stale = false))
    }

    @Test
    fun garminConnectComesBeforeEverythingElse() {
        val missing = status(GarminEnvironmentProbe.ConnectAppStatus.NOT_INSTALLED, GarminDeviceStatus.NOT_PAIRED, GarminWatchAppStatus.NotInstalled)
        assertEquals(DeadEnd.CONNECT_MISSING, GarminWatchPage.deadEnd(missing, contact(storageFull = true), stale = true))
        val old = status(GarminEnvironmentProbe.ConnectAppStatus.UPGRADE_NEEDED, GarminDeviceStatus.NOT_PAIRED)
        assertEquals(DeadEnd.CONNECT_OLD, GarminWatchPage.deadEnd(old, contact(), stale = true))
    }

    @Test
    fun thenPairingThenTheWatchApp() {
        assertEquals(DeadEnd.NOT_PAIRED, GarminWatchPage.deadEnd(status(device = GarminDeviceStatus.NOT_PAIRED, app = GarminWatchAppStatus.NotInstalled), contact(), stale = true))
        assertEquals(DeadEnd.APP_MISSING, GarminWatchPage.deadEnd(status(app = GarminWatchAppStatus.NotInstalled), contact(storageFull = true), stale = true))
    }

    @Test
    fun thenVersionsThenAFullWatchThenSilenceWhenWaiting() {
        assertEquals(DeadEnd.WATCH_TOO_OLD, GarminWatchPage.deadEnd(status(), contact(version = GarminSlv3Protocol.PROTO_VERSION - 1, storageFull = true), stale = true))
        assertEquals(DeadEnd.PHONE_TOO_OLD, GarminWatchPage.deadEnd(status(), contact(version = GarminSlv3Protocol.PROTO_VERSION + 1), stale = true))
        assertEquals(DeadEnd.WATCH_FULL, GarminWatchPage.deadEnd(status(), contact(storageFull = true), stale = true))
        assertNull(GarminWatchPage.deadEnd(status(), contact(sealedWaiting = 0), stale = true))
        assertNull(GarminWatchPage.deadEnd(status(), contact(sealedWaiting = null), stale = true))
        assertEquals(DeadEnd.QUIET, GarminWatchPage.deadEnd(status(), contact(sealedWaiting = 2), stale = true))
    }

    @Test
    fun anUnknownStatusNeverInventsADeadEnd() {
        val unknown = status(device = GarminDeviceStatus.UNKNOWN, app = GarminWatchAppStatus.Unknown)
        assertNull(GarminWatchPage.deadEnd(unknown, contact(), stale = false))
        assertNull(GarminWatchPage.deadEnd(null, contact(), stale = false))
    }

    @Test
    fun buildForStatusSetsWatchWaitingCountNeedsAttentionAndActionsForAllNonQuietDeadEnds() {
        val cases = listOf(
            status(connect = GarminEnvironmentProbe.ConnectAppStatus.NOT_INSTALLED) to contact(),
            status(connect = GarminEnvironmentProbe.ConnectAppStatus.UPGRADE_NEEDED) to contact(),
            status(device = GarminDeviceStatus.NOT_PAIRED) to contact(),
            status(app = GarminWatchAppStatus.NotInstalled) to contact(),
            status() to contact(version = GarminSlv3Protocol.PROTO_VERSION - 1),
            status() to contact(version = GarminSlv3Protocol.PROTO_VERSION + 1),
            status() to contact(storageFull = true),
        )
        for ((snap, c) in cases) {
            val page = GarminWatchPage.buildForStatus(
                context = null,
                status = snap,
                contact = c.copy(sealedWaiting = 3),
                firstReceiptEpochMs = 1L,
                heldOnPhone = 0,
                storageLow = false,
                nowMs = 10_000L,
            )
            assertTrue(page.needsAttention)
            assertEquals(3, page.watchWaitingCount)
            assertNotNull(page.actionLabel)
            assertNotNull(page.onAction)
            assertNotNull(page.tileAttentionSummary)
        }

        // QUIET does not alarm and idle stale with 0 waiting has no notice.
        val quietWaiting = GarminWatchPage.buildForStatus(
            context = null,
            status = status(),
            contact = contact(sealedWaiting = 2),
            firstReceiptEpochMs = 1L,
            heldOnPhone = 0,
            storageLow = false,
            nowMs = 10_000_000L,
        )
        assertFalse(quietWaiting.needsAttention)
        assertEquals(2, quietWaiting.watchWaitingCount)
        assertNotNull(quietWaiting.notice)

        val idleZero = GarminWatchPage.buildForStatus(
            context = null,
            status = status(),
            contact = contact(sealedWaiting = 0),
            firstReceiptEpochMs = 1L,
            heldOnPhone = 0,
            storageLow = false,
            nowMs = 10_000_000L,
        )
        assertFalse(idleZero.needsAttention)
        assertNull(idleZero.notice)
    }

    @Test
    fun wearBuilderAndReadErrorFallbackHonorContactPresenceAndActionRouting() {
        // Non-watch phone DB read failure returns null (never fabricates a red watch tile).
        assertNull(buildWatchReadErrorFallback(contact = null, priorPage = null, onRetry = {}))

        // Watch owner cold-start DB read failure surfaces attention with working retry action.
        var retries = 0
        val wearContact = PhoneWatchContactStore.Contact(
            at = 1_000L,
            version = WatchCourierProtocol.PROTOCOL_VERSION,
            sealedWaiting = 0,
            platform = WatchPlatform.WEAR,
        )
        val fallback = buildWatchReadErrorFallback(contact = wearContact, priorPage = null, onRetry = { retries++ })
        assertNotNull(fallback)
        assertTrue(fallback.needsAttention)
        assertNotNull(fallback.actionLabel)
        fallback.onAction!!.invoke()
        assertEquals(1, retries)

        // Wear protocol mismatch and Play Services issue set needsAttention and actions.
        var appUpdates = 0
        var gmsUpdates = 0
        val mismatch = buildWearWatchSourcePageModel(
            contact = wearContact.copy(version = WatchCourierProtocol.PROTOCOL_VERSION + 1),
            firstReceiptEpochMs = 1_000L,
            heldOnPhone = 0,
            storageLow = false,
            playServicesAvailable = false,
            nowMs = 2_000L,
            onUpdateSolstoneApp = { appUpdates++ },
            onUpdatePlayServices = { gmsUpdates++ },
        )
        assertNotNull(mismatch)
        assertTrue(mismatch.needsAttention)
        assertNotNull(mismatch.actionLabel)
        assertNotNull(mismatch.secondaryActionLabel)
        mismatch.onAction!!.invoke()
        mismatch.onSecondaryAction!!.invoke()
        assertEquals(1, appUpdates)
        assertEquals(1, gmsUpdates)

        // Stale Wear watch with 0 waiting stays calm with no notice.
        val idleWear = buildWearWatchSourcePageModel(
            contact = wearContact.copy(sealedWaiting = 0),
            firstReceiptEpochMs = 1_000L,
            heldOnPhone = 0,
            storageLow = false,
            playServicesAvailable = true,
            nowMs = 10_000_000L,
            onUpdateSolstoneApp = {},
            onUpdatePlayServices = {},
        )
        assertNotNull(idleWear)
        assertFalse(idleWear.needsAttention)
        assertNull(idleWear.notice)
    }
}
