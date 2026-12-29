// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import app.solstone.core.watch.courier.GarminSlabSpool
import app.solstone.observer.phone.wear.PhoneWatchContactStore
import app.solstone.observer.phone.wear.WatchPlatform
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminWatchContactStoreTest {

    @Test
    fun freshStoreIsInactiveAndHasNoContact() {
        val dir = Files.createTempDirectory("garmin-contact-fresh").toFile()
        try {
            val store = PhoneWatchContactStore(dir)
            assertFalse(store.isGarminActivated())
            assertNull(store.read())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun garminActivationAndContactPersistAtomicallyInUnifiedWatchStore() {
        val dir = Files.createTempDirectory("garmin-contact-persist").toFile()
        try {
            val store = PhoneWatchContactStore(dir)
            store.recordGarminActivated()
            assertTrue(store.isGarminActivated())
            val activated = PhoneWatchContactStore(dir).read()
            assertEquals(WatchPlatform.GARMIN, activated?.platform)
            assertEquals(false, activated?.hasWatchContact)
            assertEquals(0L, activated?.at)

            store.recordGarminContact(
                epochMs = 1795850000_000L,
                version = 1,
                waitingSlabs = 14,
                deviceId = 3646641882L,
                deviceName = "Forerunner 970",
                storageFull = true,
                lastEndReason = 4,
            )

            val reloaded = PhoneWatchContactStore(dir).read()
            assertEquals(WatchPlatform.GARMIN, reloaded?.platform)
            assertEquals(true, reloaded?.hasWatchContact)
            assertEquals(1795850000_000L, reloaded?.at)
            assertEquals(1, reloaded?.version)
            assertEquals(14, reloaded?.sealedWaiting)
            assertEquals(3646641882L, reloaded?.deviceId)
            assertEquals("Forerunner 970", reloaded?.deviceName)
            assertEquals(true, reloaded?.storageFull)
            assertEquals(4, reloaded?.lastEndReason)

            // Pure background drain completion clears storageFull and waitingSlabs while preserving device + end reason
            store.recordGarminContact(
                epochMs = 1795850060_000L,
                version = 1,
                waitingSlabs = 0,
                deviceId = 3646641882L,
                deviceName = "Forerunner 970",
                storageFull = false,
            )
            val drained = PhoneWatchContactStore(dir).read()
            assertEquals(0, drained?.sealedWaiting)
            assertEquals(false, drained?.storageFull)
            assertEquals(4, drained?.lastEndReason)
            assertEquals("Forerunner 970", drained?.deviceName)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun activationLinkMatchesOnlyCanonicalGoSolstoneGarminRoute() {
        assertTrue(GarminEnvironmentProbe.isGarminActivationLink("https://go.solstone.app/garmin"))
        assertTrue(GarminEnvironmentProbe.isGarminActivationLink("https://go.solstone.app/garmin/"))
        assertFalse(GarminEnvironmentProbe.isGarminActivationLink("https://go.solstone.app/p#abc"))
        assertFalse(GarminEnvironmentProbe.isGarminActivationLink("https://go.solstone.app/j#abc"))
        assertFalse(GarminEnvironmentProbe.isGarminActivationLink("http://go.solstone.app/garmin"))
        assertFalse(GarminEnvironmentProbe.isGarminActivationLink("https://evil.example/garmin"))
        assertFalse(GarminEnvironmentProbe.isGarminActivationLink(null))
    }

    @Test
    fun routineSlabContactThrottleCapsFsyncsWithoutSlidingWindowStarvationAndPreservesImmediateWrites() {
        val dir = Files.createTempDirectory("garmin-contact-throttle").toFile()
        try {
            val store = PhoneWatchContactStore(dir)
            val contactFile = File(dir, "phone_watch_contact.txt")
            fun fileKey(): Any =
                Files.readAttributes(contactFile.toPath(), BasicFileAttributes::class.java).fileKey()

            val devId = 3646641882L
            val routineAction = GarminSlabSpool.SlabAction(
                ackSeq = 1L,
                shouldAck = true,
                isBgOrigin = false,
                isMorePending = true,
                watchProtoVer = 1,
                segmentsCommitted = 0,
                rejectedReason = null,
                queueDrained = false,
            )

            // Negative twin 1: isolate the previous.hasWatchContact (at == 0L) guard directly after
            // recordGarminActivated() with ALL non-at fields equal to previous and synthetic epochMs < 30s!
            store.recordGarminActivated()
            val keyAfterActivate = fileKey()
            store.recordGarminContact(
                epochMs = 5_000L,
                minTimestampOnlyIntervalMs = GARMIN_SLAB_CONTACT_PERSIST_INTERVAL_MS,
            )
            assertNotEquals(keyAfterActivate, fileKey(), "at == 0L guard must write immediately even when all non-at fields match and epochMs < 30s")
            assertEquals(5_000L, store.read()?.at)

            // Routine slab helper populates watch metadata on first slab contact
            val keyBeforeFirstSlab = fileKey()
            recordGarminRoutineSlabContact(store, 6_000L, routineAction, devId, "Forerunner 970")
            assertNotEquals(keyBeforeFirstSlab, fileKey())
            assertEquals(6_000L, store.read()?.at)

            // 12 routine slabs over 0..30s with unchanged metadata -> exact 2 disk writes (at 100_000L and 130_000L)
            val baseT = 100_000L
            var writes = 0
            var lastKey = fileKey()
            for (i in 0 until 12) {
                val ts = baseT + (i * 3_000L) // 100s, 103s, ..., 130s (i=10), 133s (i=11)
                recordGarminRoutineSlabContact(store, ts, routineAction, devId, "Forerunner 970")
                val k = fileKey()
                if (k != lastKey) {
                    writes++
                    lastKey = k
                }
            }
            assertEquals(2, writes, "12 routine slabs across 33s should produce exactly 2 disk writes (0s and 30s)")
            assertEquals(baseT + 30_000L, store.read()?.at)

            // Sliding-window starvation check: 65s stream at 20s intervals (Garmin FG burst cadence) -> >= 3 writes with advancing at=
            val burstBase = 500_000L
            var burstWrites = 0
            lastKey = fileKey()
            for (offsetSec in listOf(0L, 20L, 40L, 60L, 80L)) {
                recordGarminRoutineSlabContact(store, burstBase + offsetSec * 1_000L, routineAction, devId, "Forerunner 970")
                val k = fileKey()
                if (k != lastKey) {
                    burstWrites++
                    lastKey = k
                }
            }
            assertEquals(3, burstWrites, "0s, 40s, 80s must each flush to disk without sliding-window starvation")
            assertEquals(burstBase + 80_000L, store.read()?.at)

            // Negative twin 2: queueDrained / metadata change within < 30s persists immediately
            val drainedAction = routineAction.copy(isMorePending = false, queueDrained = true)
            recordGarminRoutineSlabContact(store, burstBase + 82_000L, drainedAction, devId, "Forerunner 970")
            assertNotEquals(lastKey, fileKey(), "queueDrained change must write immediately")
            assertEquals(0, store.read()?.sealedWaiting)
            assertEquals(false, store.read()?.storageFull)
            assertEquals(burstBase + 82_000L, store.read()?.at)

            // Negative twin 3: backward clock jump persists immediately
            val keyBeforeJump = fileKey()
            recordGarminRoutineSlabContact(store, burstBase + 70_000L, routineAction, devId, "Forerunner 970")
            assertNotEquals(keyBeforeJump, fileKey(), "backward clock jump must write immediately")
            assertEquals(burstBase + 70_000L, store.read()?.at)

            // Negative twin 4: default unthrottled (0L) & Wear recordContact persist immediately
            val keyBeforeDefault = fileKey()
            store.recordGarminContact(epochMs = burstBase + 71_000L, version = 1, deviceId = devId, deviceName = "Forerunner 970")
            assertNotEquals(keyBeforeDefault, fileKey(), "default minTimestampOnlyIntervalMs=0L must stay unthrottled")

            val keyBeforeWear = fileKey()
            store.recordContact(epochMs = burstBase + 72_000L, version = 1)
            assertNotEquals(keyBeforeWear, fileKey(), "Wear recordContact must stay unthrottled")
        } finally {
            dir.deleteRecursively()
        }
    }
}
