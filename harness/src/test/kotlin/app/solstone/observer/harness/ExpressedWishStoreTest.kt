// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceState
import app.solstone.core.sources.SOURCES_WITHOUT_OBSERVER
import app.solstone.core.sources.EmissionSink
import app.solstone.core.sources.SourceCondition
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.capturePermissionGranted
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The wish store records what the owner expressed, and nothing else.
 *
 * ⚠ Every assertion here is about the **persisted bytes and the expressed set**. Piece 2 changes no
 * state word and no actuation; that is asserted too, because a criterion nobody states is a
 * criterion nobody keeps.
 */
class ExpressedWishStoreTest {
    @Test
    fun screenSessionIsRememberedOffAndNeverResumesAfterRegistryRecreation() {
        val store = InMemorySourceWishStore(mapOf("camera" to SourceWish.Off))
        fun fresh(): SourceRegistry {
            val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
            return SourceRegistry(f.controller,
                listOf(SourceRegistration("screen", FakeSourceEngine(conditionValue = running()),
                    captureForegroundType = CaptureForegroundType.MEDIA_PROJECTION)),
                MainPoster { it() }, store)
        }
        val original = fresh()
        original.setWish("screen", SourceWish.On)
        assertEquals(SourceWish.On, original.snapshot().sources.single().wish)
        assertEquals(mapOf("camera" to SourceWish.Off, "screen" to SourceWish.Off),
            (store.read() as WishStoreState.Loaded).wishes)
        val restarted = fresh().snapshot().sources.single()
        assertEquals(SourceWish.Off, restarted.wish)
        assertEquals(SourceState.OFF, restarted.state)
        assertTrue(restarted.wishExpressed)

        // A stale On entry is history of a prior session, never fresh OS consent.
        store.saveAll(mapOf("screen" to SourceWish.On))
        assertEquals(SourceState.OFF, fresh().snapshot().sources.single().state)
    }

    @Test
    fun endingScreenStillStopsTheEngineWhenTheWishStoreCanNoLongerWrite() {
        val store = object : SourceWishStore {
            var saved: Map<String, SourceWish> = emptyMap()
            var fail = false
            override fun read(): WishStoreState = WishStoreState.Loaded(saved)
            override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
                if (fail) return WishSaveOutcome.OriginalIntact()
                saved = wishes
                return WishSaveOutcome.Committed
            }
        }
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        val engine = FakeSourceEngine(conditionValue = running())
        val registry = SourceRegistry(f.controller,
            listOf(SourceRegistration("screen", engine, captureForegroundType = CaptureForegroundType.MEDIA_PROJECTION)),
            MainPoster { it() }, store)
        registry.setWish("screen", SourceWish.On)
        registry.engines.single().start(EmissionSink {})
        assertEquals(1, engine.startCalls)
        store.fail = true
        assertFalse(registry.setWish("screen", SourceWish.Off) is SourceToggleResult.NotSaved)
        assertEquals(1, engine.stopCalls)
        assertEquals(SourceState.OFF, registry.snapshot().sources.single().state)
        assertEquals(SourceWish.Off, registry.snapshot().sources.single().wish)
        assertEquals(mapOf("screen" to SourceWish.Off), store.saved)
    }

    @Test
    fun oneOwnerActWritesOneEntry() {
        val store = InMemorySourceWishStore()
        val registry = registry(store, allDenied())

        registry.setWish("audio", SourceWish.Off)

        val written = (store.read() as WishStoreState.Loaded).wishes
        assertEquals(mapOf("audio" to SourceWish.Off), written, "one act, one entry: $written")
    }

    @Test
    fun turningOneSourceOnDoesNotExpressTheOthers() {
        val store = InMemorySourceWishStore()
        val registry = registry(store, allDenied())

        registry.setWish("camera", SourceWish.On)

        assertTrue(registry.isWishExpressed("camera"))
        assertFalse(registry.isWishExpressed("audio"), "audio was never chosen")
        assertFalse(registry.isWishExpressed("location"), "location was never chosen")
    }

    @Test
    fun aGrantedPermissionWithNoEntryIsBackfilledBecauseThatSourceHasBeenRunning() {
        val store = InMemorySourceWishStore()
        registry(store, onlyCameraGranted())

        val written = (store.read() as WishStoreState.Loaded).wishes
        assertEquals(mapOf("camera" to SourceWish.On), written, "backfill: $written")
    }

    @Test
    fun backfillDoesNotWriteScreenOn() {
        val store = InMemorySourceWishStore()
        val fakes = listOf("audio", "location", "camera", "screen").associateWith { FakeSourceEngine(conditionValue = running()) }
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
            "screen" to CaptureForegroundType.MEDIA_PROJECTION,
        )
        val f = fixture(permissionStatus = onlyCameraGranted(), snapshot = snapshot())
        SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            } + calendarRegistration(),
            MainPoster { it() },
            store,
        )
        val written = (store.read() as WishStoreState.Loaded).wishes
        assertEquals(mapOf("camera" to SourceWish.On), written)
        assertFalse("screen" in written)
        assertFalse("calendar" in written)
    }

    @Test
    fun anUngrantedSourceWithNoEntryStaysABSENT() {
        val store = InMemorySourceWishStore()
        val registry = registry(store, onlyCameraGranted())

        val written = (store.read() as WishStoreState.Loaded).wishes
        // ⛔ The direction that turns the migration into the event it was written to prevent.
        assertFalse("audio" in written, "audio must not be written: $written")
        assertFalse("location" in written, "location must not be written: $written")
        assertFalse(registry.isWishExpressed("audio"))
    }

    @Test
    fun anExplicitOffIsNeverBackfilledToOn() {
        val store = InMemorySourceWishStore(mapOf("camera" to SourceWish.Off))
        val registry = registry(store, onlyCameraGranted())

        val written = (store.read() as WishStoreState.Loaded).wishes
        assertEquals(SourceWish.Off, written["camera"], "a deliberate Off must survive: $written")
        assertTrue(registry.isWishExpressed("camera"))
    }

    @Test
    fun theBackfillIsIdempotentAcrossRunsAndAfterAnOwnerTurnsASourceOff() {
        val store = InMemorySourceWishStore()
        registry(store, onlyCameraGranted())
        val afterFirst = (store.read() as WishStoreState.Loaded).wishes

        registry(store, onlyCameraGranted())
        assertEquals(afterFirst, (store.read() as WishStoreState.Loaded).wishes, "second run changed it")

        val third = registry(store, onlyCameraGranted())
        third.setWish("camera", SourceWish.Off)
        val afterOff = (store.read() as WishStoreState.Loaded).wishes
        registry(store, onlyCameraGranted())
        assertEquals(afterOff, (store.read() as WishStoreState.Loaded).wishes, "backfilled over an Off")
        assertEquals(SourceWish.Off, afterOff["camera"])
    }

    @Test
    fun anUnreadableStoreFailsClosedForAllSourcesAndDoesNotOverwriteOnSetWish() {
        val store = UnreadableWishStore()
        val fakes = listOf("audio", "location", "camera").associateWith { FakeSourceEngine(conditionValue = running()) }
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
        )
        val f = fixture(permissionStatus = onlyCameraGranted(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            },
            MainPoster { it() },
            store,
        )

        val snap = registry.snapshot()
        assertEquals(SourceState.NEEDS_ATTENTION, snap.observer.state)
        assertEquals(ReasonCode.WISH_STORE_UNREADABLE, snap.observer.reason)
        kotlin.test.assertNotNull(snap.unreadableSwitches)
        snap.sources.forEach { row ->
            assertFalse(row.wishExpressed, "${row.sourceId} must not claim owner chose off")
            assertEquals(SourceWish.Off, row.wish, "${row.sourceId} must fail closed")
            assertEquals(SourceState.NEEDS_ATTENTION, row.state, row.sourceId)
            assertEquals(ReasonCode.WISH_STORE_UNREADABLE, row.reason, row.sourceId)
        }
        registry.engines.forEach { it.start(EmissionSink { }) }
        fakes.forEach { (id, fake) -> assertEquals(0, fake.startCalls, "$id must not actuate while unreadable") }
        assertTrue(store.writes.isEmpty(), "never write over an unreadable store automatically")

        // Ordinary setWish must refuse without overwriting the unreadable file.
        val toggleResult = registry.setWish("audio", SourceWish.On)
        kotlin.test.assertIs<SourceToggleResult.NotSaved>(toggleResult)
        assertTrue(store.writes.isEmpty(), "ordinary setWish must not overwrite unreadable store")
    }

    @Test
    fun explicitResetWritesCaptureSourcesOffAndBlocksBackfillResurrectionOnRestart() {
        val dir = java.nio.file.Files.createTempDirectory("harness-reset-backfill").toFile()
        val file = dir.resolve("source-wishes")
        file.writeText("corrupted line without tab\n")

        val fakes = listOf("audio", "location", "camera", "screen").associateWith { FakeSourceEngine(conditionValue = running()) }
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
            "screen" to CaptureForegroundType.MEDIA_PROJECTION,
        )
        val f1 = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        f1.desiredStore.setDesiredOn(true)
        val first = SourceRegistry(
            f1.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            } + calendarRegistration() + screenshotsRegistration(),
            MainPoster { it() },
            FileSourceWishStore(file),
        )
        assertTrue(first.storeUnreadable)
        assertEquals(WishSaveOutcome.Committed, first.resetUnreadableStore())
        assertFalse(first.storeUnreadable)

        val readAfterReset = FileSourceWishStore(file).read()
        kotlin.test.assertIs<WishStoreState.Loaded>(readAfterReset)
        assertEquals(
            mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off, "camera" to SourceWish.Off),
            readAfterReset.wishes,
        )

        // Fresh registry under granted permissions must keep every capture source Off (no backfill resurrection).
        val rebuiltFakes = listOf("audio", "location", "camera", "screen").associateWith { FakeSourceEngine(conditionValue = running()) }
        val f2 = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        f2.desiredStore.setDesiredOn(true)
        val rebuilt = SourceRegistry(
            f2.controller,
            rebuiltFakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            } + calendarRegistration() + screenshotsRegistration(),
            MainPoster { it() },
            FileSourceWishStore(file),
        )
        rebuilt.engines.forEach { it.start(EmissionSink { }) }
        rebuiltFakes.forEach { (id, fake) -> assertEquals(0, fake.startCalls, "$id must stay off after reset+restart") }
        assertEquals(SourceState.OFF, rebuilt.snapshot().sources.single { it.sourceId == "audio" }.state)
        assertEquals(SourceState.OFF, rebuilt.snapshot().sources.single { it.sourceId == "location" }.state)
        assertEquals(SourceState.OFF, rebuilt.snapshot().sources.single { it.sourceId == "camera" }.state)
        assertEquals(SourceState.READY_TO_SET_UP, rebuilt.snapshot().sources.single { it.sourceId == "calendar" }.state)
    }

    @Test
    fun setWishOnCommittedCallbackRunsOnlyOnSaveAndBeforeSubscriberNotification() {
        val events = mutableListOf<String>()
        val failingStore = object : SourceWishStore {
            var fail = true
            var saved: Map<String, SourceWish> = emptyMap()
            override fun read(): WishStoreState = WishStoreState.Loaded(saved)
            override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
                if (fail) return WishSaveOutcome.OriginalIntact("write failed: IOException")
                saved = wishes
                return WishSaveOutcome.Committed
            }
        }
        val f = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        val reg = SourceRegistry(
            f.controller,
            listOf(reg("audio", CaptureForegroundType.MICROPHONE)),
            MainPoster { it() },
            failingStore,
        )
        reg.subscribe { events += "notify" }

        val failed = reg.setWish("audio", SourceWish.On, onCommitted = { events += "committed" })
        kotlin.test.assertIs<SourceToggleResult.NotSaved>(failed)
        assertTrue(events.isEmpty(), "NotSaved must not fire onCommitted or notify: $events")

        failingStore.fail = false
        val ok = reg.setWish("audio", SourceWish.On, onCommitted = { events += "committed" })
        assertFalse(ok is SourceToggleResult.NotSaved)
        assertEquals(listOf("committed", "notify"), events)
    }

    @Test
    fun aConfirmedCalendarOnIsPersisted() {
        val store = InMemorySourceWishStore()
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        val registry = SourceRegistry(
            f.controller,
            listOf(calendarRegistration()),
            MainPoster { it() },
            store,
        )
        registry.setWish("calendar", SourceWish.On)
        assertEquals(mapOf("calendar" to SourceWish.On), (store.read() as WishStoreState.Loaded).wishes)
    }

    @Test
    fun unreadableStoreSaveFailsReturnsNotSavedAndKeepsUnreadableState() {
        val store = FailingSaveUnreadableWishStore()
        val fakes = listOf("audio", "location", "camera").associateWith { FakeSourceEngine(conditionValue = running()) }
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
        )
        val f = fixture(permissionStatus = onlyCameraGranted(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            },
            MainPoster { it() },
            store,
        )
        registry.engines.forEach { it.start(EmissionSink { }) }
        fakes.forEach { (id, fake) -> assertEquals(0, fake.startCalls, "unreadable must fail closed: $id") }

        val result = registry.setWish("audio", SourceWish.Off)
        kotlin.test.assertIs<SourceToggleResult.NotSaved>(result)
        kotlin.test.assertIs<WishSaveOutcome.OriginalIntact>(result.outcome)
        assertTrue(store.writes.isEmpty(), "ordinary setWish must not attempt write while unreadable")

        val resetOutcome = registry.resetUnreadableStore()
        kotlin.test.assertIs<WishSaveOutcome.OriginalIntact>(resetOutcome)
        assertTrue(registry.storeUnreadable, "failed reset must keep storeUnreadable true")
        registry.snapshot().sources.forEach { row ->
            assertEquals(SourceWish.Off, row.wish, "${row.sourceId} must stay Off")
            assertEquals(ReasonCode.WISH_STORE_UNREADABLE, row.reason, row.sourceId)
        }
        fakes.forEach { (id, fake) -> assertEquals(0, fake.startCalls, "startCalls must stay 0 for $id") }
    }

    /**
     * ⚠ The permission is **denied** here, and that is the whole fixture. An unexpressed source
     * with a *granted* permission is indistinguishable from a pre-upgrade install that has been
     * running for months, and the backfill claims it — correctly, and asserted two tests up. This
     * one is the other half: nothing expressed, nothing granted, so nothing to claim.
     */
    @Test
    fun anUnexpressedSourceIsReadyToSetUpAndIsNotActuated() {
        val store = InMemorySourceWishStore()
        val fakes = listOf("audio", "location", "camera").associateWith { FakeSourceEngine(conditionValue = running()) }
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
        )
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(
                    sourceId = id,
                    engine = engine,
                    requiredPermissionsGranted = { capturePermissionGranted(types.getValue(id), it) },
                    captureForegroundType = types.getValue(id),
                )
            },
            MainPoster { it() },
            store,
        )

        // ⚠ This asserted the opposite while the store change landed on its own — a source with no
        // entry still resolved on and still actuated, which is what made that step
        // behaviour-preserving. Reading meaning into absence is what inverts it.
        registry.snapshot().sources.forEach { row ->
            assertFalse(row.wishExpressed, row.sourceId)
            assertEquals(SourceWish.Off, row.wish, row.sourceId)
            // 🔴 Not NEEDS_ATTENTION, and the reducer order is what decides it: a missing
            // permission on a source the owner never asked for is not a fault. A source whose
            // permission the owner declined stays `ready to set up`.
            assertEquals(SourceState.READY_TO_SET_UP, row.state, row.sourceId)
            assertEquals(ReasonCode.NONE, row.reason, row.sourceId)
        }
        registry.engines.forEach { it.start(EmissionSink { }) }
        // ⚠ `registry.engines` are the BOUND wrappers, not the fakes — asking a wrapper for
        // `startCalls` would cast to null and assert 0 against nothing. Hold the fakes.
        fakes.forEach { (id, fake) ->
            assertEquals(0, fake.startCalls, "⛔ never a label over a source that is quietly on: $id")
        }

        // ✅ Positive control, in the test rather than beside it: the same instrument that just read
        // three zeros has to read a one when the owner actually asks. Without this, a fixture that
        // never wires the engines at all passes the block above.
        registry.setWish("audio", SourceWish.On)
        assertEquals(1, fakes.getValue("audio").startCalls, "an expressed wish must actuate")
        assertEquals(0, fakes.getValue("camera").startCalls, "and only that one")
        assertEquals(0, fakes.getValue("location").startCalls, "and only that one")
        val audio = registry.snapshot().sources.single { it.sourceId == "audio" }
        assertTrue(audio.wishExpressed)
        // ⚠ Denied permission on a source the owner DID ask for is the fault it always was.
        assertEquals(SourceState.NEEDS_ATTENTION, audio.state)
        assertEquals(ReasonCode.PERMISSION_REVOKED, audio.reason)
    }

    /**
     * 🔴 **A permission granted OUTSIDE the app, in system Settings.**
     *
     * § 5.1 makes an affirmative grant an expression, and this is the
     * grant no in-app callback ever sees. The backfill used to run once, at construction, so this
     * owner's source read `ready to set up` forever with the permission sitting granted — the state
     * word saying *"you haven't asked for this"* to someone who just did.
     *
     * ⚠ It also fixes an instrumented failure with the same root cause and a different trigger: a
     * test process whose permissions are granted by a rule that runs AFTER the application object
     * is built. Same defect, and the device gate found it before an owner did.
     */
    @Test
    fun aPermissionGrantedAfterConstructionIsExpressedAndActuatedOnTheNextRefresh() {
        val store = InMemorySourceWishStore()
        val fakes = listOf("audio", "location", "camera").associateWith { FakeSourceEngine(conditionValue = running()) }
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
        )
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            },
            MainPoster { it() },
            store,
        )
        // The pipeline has handed each source its sink; nothing is wished on, so nothing started.
        registry.engines.forEach { it.start(EmissionSink { }) }
        assertFalse(registry.isWishExpressed("camera"))
        assertEquals(0, fakes.getValue("camera").startCalls)

        // The owner goes to Settings and allows the camera, then comes back to the app. No
        // in-app callback fires for the grant itself; the activity's `onResume` is the event.
        f.permissions.status = onlyCameraGranted()
        registry.onPermissionStatus(f.controller.refreshPermissions())

        assertTrue(registry.isWishExpressed("camera"), "an affirmative grant is an expression")
        assertEquals(SourceWish.On, registry.snapshot().sources.single { it.sourceId == "camera" }.wish)
        // ⛔ Marking it on without starting it is the halves-apart failure the whole rule exists to
        // prevent: the label would say on and nothing would be taken in.
        assertEquals(1, fakes.getValue("camera").startCalls, "expressed AND running")
        assertEquals(mapOf("camera" to SourceWish.On), (store.read() as WishStoreState.Loaded).wishes)

        // ⛔ And only that one. The two the owner did not touch are untouched.
        assertFalse(registry.isWishExpressed("audio"))
        assertFalse(registry.isWishExpressed("location"))
        assertEquals(0, fakes.getValue("audio").startCalls)
        assertEquals(0, fakes.getValue("location").startCalls)

        // ✅ Idempotent: a second resume over the same state writes nothing and starts nothing new.
        registry.onPermissionStatus(f.controller.refreshPermissions())
        assertEquals(1, fakes.getValue("camera").startCalls)
        assertEquals(mapOf("camera" to SourceWish.On), (store.read() as WishStoreState.Loaded).wishes)
    }

    @Test
    fun aRefreshNeverWritesOverAnExplicitOffOrAnUnreadableStore() {
        val chose = InMemorySourceWishStore(mapOf("camera" to SourceWish.Off))
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = registryOn(f, chose)
        f.permissions.status = onlyCameraGranted()
        registry.onPermissionStatus(f.controller.refreshPermissions())
        assertEquals(SourceWish.Off, (chose.read() as WishStoreState.Loaded).wishes["camera"], "a deliberate Off survives")
        assertEquals(SourceWish.Off, registry.snapshot().sources.single { it.sourceId == "camera" }.wish)

        val unreadable = UnreadableWishStore()
        val g = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        g.desiredStore.setDesiredOn(true)
        val unreadableRegistry = registryOn(g, unreadable)
        g.permissions.status = onlyCameraGranted()
        unreadableRegistry.onPermissionStatus(g.controller.refreshPermissions())
        assertTrue(unreadable.writes.isEmpty(), "⛔ never write over a store we could not read: ${unreadable.writes}")
    }

    /**
     * 🔴 **Consent to one thing is not consent to another.** The pairing scanner needs the camera to
     * read one code, and the grant it asks for is the same permission the camera source captures
     * with. The refresh two tests up reads that grant as the owner asking for the source — so
     * allowing the camera to scan a code turned timed photos on and started intake.
     *
     * The scanner path records `Off` for an unexpressed camera source *before* it asks. ⛔ Nothing
     * about the backfill changes; the control below is the same grant without that call.
     */
    @Test
    fun aCameraGrantMadeForThePairingScannerDoesNotTurnTheCameraSourceOn() {
        val store = InMemorySourceWishStore()
        val fakes = threeRunningFakes()
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = registryOver(f, fakes, store)
        registry.engines.forEach { it.start(EmissionSink { }) }

        // The scanner is about to ask for the camera.
        assertTrue(registry.expressOffIfUnexpressed("camera"), "nothing was expressed, so it writes")
        // The owner allows it, and the next resume observes the grant.
        f.permissions.status = onlyCameraGranted()
        registry.onPermissionStatus(f.controller.refreshPermissions())

        val camera = registry.snapshot().sources.single { it.sourceId == "camera" }
        assertEquals(SourceWish.Off, camera.wish, "scanning a code is not asking for photos")
        assertEquals(SourceState.OFF, camera.state)
        assertEquals(0, fakes.getValue("camera").startCalls, "⛔ nothing may be actuated")
        assertEquals(mapOf("camera" to SourceWish.Off), (store.read() as WishStoreState.Loaded).wishes)
        // ⛔ And the two sources the scanner has nothing to do with are untouched.
        assertFalse(registry.isWishExpressed("audio"))
        assertFalse(registry.isWishExpressed("location"))

        // A later process start runs the construction-time backfill over the same grant.
        val restartedFakes = threeRunningFakes()
        val restarted = registryOver(f, restartedFakes, store)
        restarted.engines.forEach { it.start(EmissionSink { }) }
        assertEquals(SourceWish.Off, restarted.snapshot().sources.single { it.sourceId == "camera" }.wish)
        assertEquals(0, restartedFakes.getValue("camera").startCalls)

        // ✅ The owner's own control still works afterwards: asking is asking.
        restarted.setWish("camera", SourceWish.On)
        assertEquals(1, restartedFakes.getValue("camera").startCalls)
        assertEquals(mapOf("camera" to SourceWish.On), (store.read() as WishStoreState.Loaded).wishes)
    }

    /**
     * 🔴 The other half of the same consent: with the camera source held `Off`, the grant must not
     * bring the foreground service up either. Start readiness looks only at permissions, so a held
     * camera permission used to start a camera-typed service with nothing to take in.
     */
    @Test
    fun aCapturePermissionWithNoSourceOnDoesNotBringIntakeUp() {
        val store = InMemorySourceWishStore()
        val fakes = threeRunningFakes()
        val f = fixture(permissionStatus = allDenied(), snapshot = notRunning())
        val registry = registryOver(f, fakes, store)
        registry.expressOffIfUnexpressed("camera")
        f.permissions.status = onlyCameraGranted()
        registry.onPermissionStatus(f.controller.refreshPermissions())

        // What the shell does on every resume the owner has not stopped.
        f.controller.ensureObserving()
        assertEquals(0, f.lifecycle.starts, "⛔ nothing is on, so nothing is brought up")

        // ✅ Positive control: the same call starts intake once the owner turns the source on.
        registry.setWish("camera", SourceWish.On)
        f.controller.ensureObserving()
        assertEquals(1, f.lifecycle.starts, "asking is asking")
    }

    /** ✅ Control for the test above: the same grant, without the scanner path, still backfills On. */
    @Test
    fun theSameCameraGrantWithoutTheScannerPathStillBackfillsOn() {
        val store = InMemorySourceWishStore()
        val fakes = threeRunningFakes()
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = registryOver(f, fakes, store)
        registry.engines.forEach { it.start(EmissionSink { }) }

        f.permissions.status = onlyCameraGranted()
        registry.onPermissionStatus(f.controller.refreshPermissions())

        assertEquals(SourceWish.On, registry.snapshot().sources.single { it.sourceId == "camera" }.wish)
        assertEquals(1, fakes.getValue("camera").startCalls, "existing behaviour preserved")
        assertEquals(mapOf("camera" to SourceWish.On), (store.read() as WishStoreState.Loaded).wishes)
    }

    @Test
    fun theScannerPathNeverWritesOverAWishTheOwnerExpressedOrAStoreItCouldNotRead() {
        val chose = InMemorySourceWishStore(mapOf("camera" to SourceWish.On))
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        val registry = registryOn(f, chose)
        assertFalse(registry.expressOffIfUnexpressed("camera"), "an expressed On is the owner's")
        assertEquals(SourceWish.On, (chose.read() as WishStoreState.Loaded).wishes["camera"])
        assertFalse(registry.expressOffIfUnexpressed("no-such-source"))

        val unreadable = UnreadableWishStore()
        val unreadableRegistry = registryOn(fixture(permissionStatus = allDenied(), snapshot = snapshot()), unreadable)
        assertFalse(unreadableRegistry.expressOffIfUnexpressed("camera"))
        assertTrue(unreadable.writes.isEmpty(), "⛔ never write over a store we could not read: ${unreadable.writes}")
    }

    private fun threeRunningFakes(): Map<String, FakeSourceEngine> =
        listOf("audio", "location", "camera").associateWith { FakeSourceEngine(conditionValue = running()) }

    private fun registryOver(f: Fixture, fakes: Map<String, FakeSourceEngine>, store: SourceWishStore): SourceRegistry {
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
            "camera" to CaptureForegroundType.CAMERA,
        )
        return SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            },
            MainPoster { it() },
            store,
        )
    }

    private fun registryOn(f: Fixture, store: SourceWishStore) = SourceRegistry(
        f.controller,
        listOf(
            reg("audio", CaptureForegroundType.MICROPHONE),
            reg("location", CaptureForegroundType.LOCATION),
            reg("camera", CaptureForegroundType.CAMERA),
        ),
        MainPoster { it() },
        store,
    )

    @Test
    fun aSourceWhosePermissionDialogIsOpenReadsSettingUp() {
        val store = InMemorySourceWishStore()
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = registryOn(f, store)

        registry.setWish("camera", SourceWish.On)
        // Settled, no dialog: the fault it has always been.
        assertEquals(
            app.solstone.core.model.SourceState.NEEDS_ATTENTION,
            registry.snapshot().sources.single { it.sourceId == "camera" }.state,
        )

        registry.setPermissionRequestInFlight("camera")
        val asking = registry.snapshot().sources
        assertEquals(
            app.solstone.core.model.SourceState.SETTING_UP,
            asking.single { it.sourceId == "camera" }.state,
            "the dialog for this source is on screen",
        )
        // ⛔ Only that source. A request for one source must not launder another's real fault.
        assertEquals(
            app.solstone.core.model.SourceState.READY_TO_SET_UP,
            asking.single { it.sourceId == "audio" }.state,
        )

        registry.setPermissionRequestInFlight(null)
        assertEquals(
            app.solstone.core.model.SourceState.NEEDS_ATTENTION,
            registry.snapshot().sources.single { it.sourceId == "camera" }.state,
            "the answer settled and it is a fault again",
        )
    }

    /**
     * 🔴 **`paused`, not `setting up`, and the discriminator is the owner's stop rather than the
     * observer being down.**
     *
     * Pressing `stop intake` leaves a wish-on source with no engine. That read `setting up` and the
     * sub-line `getting ready…` — indefinitely, after the owner had deliberately stopped it. ⛔ And
     * the first fix was `!controller.desiredOn`, which is the *same* conflation one level down: the
     * window between launch and the pipeline coming up is genuinely `setting up`, and four
     * committed tests said so by name.
     */
    @Test
    fun anOwnerStopPausesAWishOnSourceAndTheTransientStartWindowDoesNot() {
        val store = InMemorySourceWishStore(mapOf("camera" to SourceWish.On))
        var stopped = false
        val f = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = SourceRegistry(
            f.controller,
            listOf(reg("camera", CaptureForegroundType.CAMERA)),
            MainPoster { it() },
            store,
            ownerStopped = { stopped },
        )

        // A running source reads `on`.
        assertEquals(
            app.solstone.core.model.SourceState.ON,
            registry.snapshot().sources.single().state,
        )

        stopped = true
        assertEquals(
            app.solstone.core.model.SourceState.PAUSED,
            registry.snapshot().sources.single().state,
            "the owner stopped it; nothing is getting ready",
        )
        // ⚠ And their setting is untouched — stopping intake is not turning the source off.
        assertEquals(SourceWish.On, registry.snapshot().sources.single().wish)

        stopped = false
        assertEquals(
            app.solstone.core.model.SourceState.ON,
            registry.snapshot().sources.single().state,
            "asking again is asking",
        )

        // ⛔ The reading the first attempt broke, and the reason the seam is an owner stop rather
        // than `!controller.desiredOn`: a wish-on source whose engine has not come up yet, with no
        // owner stop, is genuinely `setting up`. Four committed tests say so by name.
        val notRunning = SourceRegistry(
            f.controller,
            listOf(
                SourceRegistration(
                    "camera",
                    FakeSourceEngine(conditionValue = running().copy(running = false)),
                    { capturePermissionGranted(CaptureForegroundType.CAMERA, it) },
                    CaptureForegroundType.CAMERA,
                ),
            ),
            MainPoster { it() },
            InMemorySourceWishStore(mapOf("camera" to SourceWish.On)),
            ownerStopped = { false },
        )
        assertEquals(
            app.solstone.core.model.SourceState.SETTING_UP,
            notRunning.snapshot().sources.single().state,
        )
    }

    private class UnreadableWishStore : SourceWishStore {
        val writes = mutableListOf<Map<String, SourceWish>>()
        override fun read(): WishStoreState =
            WishStoreState.Unreadable(WishStoreReadFailureKind.IO_ERROR, "IOException: simulated read error")
        override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
            writes += wishes
            return WishSaveOutcome.Committed
        }
    }

    private fun registry(store: SourceWishStore, status: app.solstone.platform.fgs.PermissionStatus): SourceRegistry {
        val f = fixture(permissionStatus = status, snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        return SourceRegistry(
            f.controller,
            listOf(
                reg("audio", CaptureForegroundType.MICROPHONE),
                reg("location", CaptureForegroundType.LOCATION),
                reg("camera", CaptureForegroundType.CAMERA),
            ),
            MainPoster { it() },
            store,
        )
    }

    private class TrackingMemoryWishStore(initial: Map<String, SourceWish> = emptyMap()) : SourceWishStore {
        var saved: Map<String, SourceWish> = initial
        override fun read(): WishStoreState = WishStoreState.Loaded(saved)
        override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
            saved = wishes
            return WishSaveOutcome.Committed
        }
    }

    @Test
    fun clearExpressedWishRemovesOneIdAndKeepsOthers() {
        val store = TrackingMemoryWishStore(mapOf("audio" to SourceWish.On, "location" to SourceWish.On))
        val registry = registry(store = store, status = allDenied())

        assertTrue(registry.isWishExpressed("audio"))
        assertTrue(registry.isWishExpressed("location"))

        registry.clearExpressedWish("audio")

        assertFalse(registry.isWishExpressed("audio"))
        assertTrue(registry.isWishExpressed("location"))
        assertEquals(SourceWish.Off, registry.snapshot().sources.first { it.sourceId == "audio" }.wish)
        assertEquals(SourceWish.On, registry.snapshot().sources.first { it.sourceId == "location" }.wish)
        assertEquals(mapOf("location" to SourceWish.On), store.saved)
    }

    @Test
    fun clearExpressedWishDoesNotWriteOnUnreadableStore() {
        val store = UnreadableWishStore()
        val registry = registry(store = store, status = grantedPermissions())

        registry.clearExpressedWish("audio")
        assertTrue(store.writes.isEmpty())
    }

    /**
     * The scanner asks for the camera and gets it, with a saved file that can't be read at first and
     * has no entry for the camera. Asserts the camera is off and saved that way once it can be read.
     */
    private fun scanWithAFileThatReadsLate(readsBeforeTheScan: Boolean) {
        val file = java.nio.file.Files.createTempDirectory("harness-scan").toFile().resolve("source-wishes")
        assertTrue(file.mkdir())
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val fakes = threeRunningFakes()
        val registry = registryOver(f, fakes, FileSourceWishStore(file))
        registry.engines.forEach { it.start(EmissionSink { }) }
        fun letItRead() {
            assertTrue(file.delete())
            file.writeText("audio\tOff\n")
        }

        if (readsBeforeTheScan) letItRead()
        registry.expressOffIfUnexpressed("camera")
        f.permissions.status = onlyCameraGranted()
        registry.onPermissionStatus(f.controller.refreshPermissions())
        assertEquals(SourceWish.Off, registry.snapshot().sources.single { it.sourceId == "camera" }.wish)
        assertEquals(0, fakes.getValue("camera").startCalls)
        if (!readsBeforeTheScan) letItRead()
        registry.setWish("location", SourceWish.Off)

        assertEquals(SourceWish.Off, registry.snapshot().sources.single { it.sourceId == "camera" }.wish)
        assertEquals(0, fakes.getValue("camera").startCalls)
        assertEquals("audio\tOff\ncamera\tOff\nlocation\tOff\n", file.readText())
    }

    @Test
    fun aScanAfterTheStoreReadsAgainDoesNotTurnTheCameraSourceOn() = scanWithAFileThatReadsLate(readsBeforeTheScan = true)

    @Test
    fun aScanBeforeTheStoreReadsAgainDoesNotTurnTheCameraSourceOn() = scanWithAFileThatReadsLate(readsBeforeTheScan = false)

    @Test
    fun explicitResetAfterScanSavesAllCaptureSourcesOffWithoutOrdinaryOverwrite() {
        val store = UnreadableWishStore()
        val registry = registryOn(fixture(permissionStatus = allDenied(), snapshot = snapshot()), store)
        registry.expressOffIfUnexpressed("camera")
        kotlin.test.assertIs<SourceToggleResult.NotSaved>(registry.setWish("location", SourceWish.Off))
        assertTrue(store.writes.isEmpty(), "ordinary setWish must not overwrite unreadable store")

        assertEquals(WishSaveOutcome.Committed, registry.resetUnreadableStore())
        assertEquals(
            mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off, "camera" to SourceWish.Off),
            store.writes.single(),
        )
    }

    /** Saves are atomic, so this is rare. Read as no entry, the granted camera would turn itself on. */
    @Test
    fun aSourceWhoseSavedLineIsDamagedStaysOffAndTheRestKeepTheirChoices() {
        val file = java.nio.file.Files.createTempDirectory("harness-damaged").toFile().resolve("source-wishes")
        file.writeText("audio\tOn\ncamera\tOf\n")
        val fakes = threeRunningFakes()
        val f = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = registryOver(f, fakes, FileSourceWishStore(file))
        registry.engines.forEach { it.start(EmissionSink { }) }

        val wishes = registry.snapshot().sources.associate { it.sourceId to it.wish }
        assertEquals(mapOf("audio" to SourceWish.On, "location" to SourceWish.On, "camera" to SourceWish.Off), wishes)
        assertEquals(0, fakes.getValue("camera").startCalls)
        assertEquals(1, fakes.getValue("audio").startCalls)
    }

    @Test
    fun sourcesOutsideTheObserverFailClosedAndStayUnexpressedOnReset() {
        val store = UnreadableWishStore()
        val outside = SOURCES_WITHOUT_OBSERVER.map { calendarRegistration().copy(sourceId = it) }
        val registry = SourceRegistry(
            fixture(permissionStatus = grantedPermissions(), snapshot = snapshot()).controller,
            listOf(reg("audio", CaptureForegroundType.MICROPHONE), reg("location", CaptureForegroundType.LOCATION)) + outside,
            MainPoster { it() },
            store,
        )
        registry.snapshot().sources.filter { it.sourceId in SOURCES_WITHOUT_OBSERVER }.forEach {
            assertEquals(SourceWish.Off, it.wish, it.sourceId)
            assertFalse(it.wishExpressed, it.sourceId)
            assertEquals(SourceState.NEEDS_ATTENTION, it.state, it.sourceId)
            assertEquals(ReasonCode.WISH_STORE_UNREADABLE, it.reason, it.sourceId)
        }
        kotlin.test.assertIs<SourceToggleResult.NotSaved>(registry.setWish("location", SourceWish.Off))
        assertTrue(store.writes.isEmpty())

        assertEquals(WishSaveOutcome.Committed, registry.resetUnreadableStore())
        assertEquals(listOf(mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off)), store.writes)
    }

    @Test
    fun endingScreenStillSucceedsWhileUnreadableAndResetClearsUnreadable() {
        val store = UnreadableWishStore()
        val registry = SourceRegistry(
            fixture(permissionStatus = allDenied(), snapshot = snapshot()).controller,
            listOf(
                reg("audio", CaptureForegroundType.MICROPHONE),
                reg("screen", CaptureForegroundType.MEDIA_PROJECTION),
                screenshotsRegistration(),
            ),
            MainPoster { it() },
            store,
        )
        assertFalse(registry.setWish("screen", SourceWish.Off) is SourceToggleResult.NotSaved)
        assertTrue(store.writes.isEmpty())
        assertFalse(registry.isReadAndNotOn("screenshots"), "ending a screen session saves nothing")

        kotlin.test.assertIs<SourceToggleResult.NotSaved>(registry.setWish("audio", SourceWish.Off))
        assertFalse(registry.isReadAndNotOn("screenshots"), "ordinary setWish must not overwrite")

        assertEquals(WishSaveOutcome.Committed, registry.resetUnreadableStore())
        assertTrue(registry.isReadAndNotOn("screenshots"))
    }

    @Test
    fun resetUnreadableStoreStillStartsAllOffEvenIfOldFileBecomesReadableBeforeConfirmation() {
        val file = java.nio.file.Files.createTempDirectory("harness-reset-wins").toFile().resolve("source-wishes")
        assertTrue(file.mkdir())
        val audio = FakeSourceEngine(conditionValue = running())
        val location = FakeSourceEngine(conditionValue = running())
        val f = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = SourceRegistry(
            f.controller,
            listOf(
                SourceRegistration("audio", audio, captureForegroundType = CaptureForegroundType.MICROPHONE),
                SourceRegistration("location", location, captureForegroundType = CaptureForegroundType.LOCATION),
            ),
            MainPoster { it() },
            FileSourceWishStore(file),
        )
        registry.engines.forEach { it.start(EmissionSink { }) }
        assertTrue(registry.storeUnreadable)

        // Simulate a transient I/O error clearing before the owner confirms "start with switches off".
        assertTrue(file.delete())
        file.writeText("audio\tOn\nlocation\tOn\n")

        assertEquals(WishSaveOutcome.Committed, registry.resetUnreadableStore())
        assertFalse(registry.storeUnreadable)
        val loaded = kotlin.test.assertIs<WishStoreState.Loaded>(FileSourceWishStore(file).read())
        assertEquals(mapOf("audio" to SourceWish.Off, "location" to SourceWish.Off), loaded.wishes)
        assertEquals(0, audio.startCalls)
        assertEquals(0, location.startCalls)
    }

    /** A registry made while its saved file is there and can't be read. By the time [act] runs it can. */
    private fun onceReadable(
        saved: String,
        status: app.solstone.platform.fgs.PermissionStatus = allDenied(),
        act: (SourceRegistry, FakeSourceEngine) -> Unit,
    ): String {
        val file = java.nio.file.Files.createTempDirectory("harness-read-again").toFile().resolve("source-wishes")
        assertTrue(file.mkdir())
        val audio = FakeSourceEngine(conditionValue = running())
        val registry = SourceRegistry(
            fixture(permissionStatus = status, snapshot = snapshot()).controller,
            listOf(
                SourceRegistration("audio", audio, captureForegroundType = CaptureForegroundType.MICROPHONE),
                reg("location", CaptureForegroundType.LOCATION),
                calendarRegistration(),
                screenshotsRegistration(),
            ),
            MainPoster { it() },
            FileSourceWishStore(file),
        )
        registry.engines.forEach { it.start(EmissionSink { }) }
        assertEquals(0, audio.startCalls, "unreadable store must not start audio")
        assertFalse(registry.clearExpressedWish("calendar"))
        assertTrue(file.delete())
        file.writeText(saved)
        act(registry, audio)
        return file.readText()
    }

    @Test
    fun changingOneSourceKeepsWhatTheStoreSaysOnceItReadsAgain() {
        val written = onceReadable("audio\tOff\nscreenshots\tOn\n") { registry, audio ->
            var changes = 0
            registry.onStoreReadAgain = { changes++ }
            registry.setWish("location", SourceWish.Off)
            registry.setWish("location", SourceWish.Off)
            assertEquals(1, changes, "the app hears once that the store recovered")

            val wishes = registry.snapshot().sources.associate { it.sourceId to it.wish }
            assertEquals(SourceWish.On, wishes["screenshots"])
            assertEquals(SourceWish.Off, wishes["audio"])
            assertEquals(0, audio.startCalls)
            assertFalse(registry.isWishExpressed("calendar"))
        }
        assertEquals("audio\tOff\nscreenshots\tOn\nlocation\tOff\n", written)
    }

    /** A normal start turns it on too: a granted permission with no entry. */
    @Test
    fun aRunningSourceWithoutAnEntryGoesOnOnceTheStoreReadsAgain() {
        val granted = allDenied().copy(microphoneGranted = true)
        val written = onceReadable("screenshots\tOn\n", granted) { registry, audio ->
            assertTrue(registry.clearExpressedWish("calendar"))
            assertEquals(SourceWish.On, registry.snapshot().sources.single { it.sourceId == "audio" }.wish)
            assertEquals(1, audio.startCalls)
            assertEquals(0, audio.stopCalls)
        }
        assertEquals("screenshots\tOn\naudio\tOn\n", written)
    }

    @Test
    fun aWishIsClearedOnceTheStoreReadsAgain() {
        val written = onceReadable("calendar\tOn\nscreenshots\tOn\n") { registry, _ ->
            assertTrue(registry.clearExpressedWish("calendar"))
        }
        assertEquals("screenshots\tOn\n", written)
    }

    @Test
    fun stopEnginesOutsideStopsEngineAndLeavesWish() {
        val fakes = mapOf(
            "audio" to FakeSourceEngine(conditionValue = running()),
            "location" to FakeSourceEngine(conditionValue = running()),
        )
        val types = mapOf(
            "audio" to CaptureForegroundType.MICROPHONE,
            "location" to CaptureForegroundType.LOCATION,
        )
        val f = fixture(permissionStatus = grantedPermissions(), snapshot = snapshot())
        val registry = SourceRegistry(
            f.controller,
            fakes.map { (id, engine) ->
                SourceRegistration(id, engine, { capturePermissionGranted(types.getValue(id), it) }, types.getValue(id))
            },
            MainPoster { it() },
            TrackingMemoryWishStore(mapOf("audio" to SourceWish.On, "location" to SourceWish.On)),
        )

        registry.engines.forEach { it.start(EmissionSink { }) }
        assertEquals(1, fakes.getValue("audio").startCalls)
        assertEquals(1, fakes.getValue("location").startCalls)

        registry.stopEnginesOutside(setOf(CaptureForegroundType.LOCATION))

        assertEquals(1, fakes.getValue("audio").stopCalls)
        assertEquals(0, fakes.getValue("location").stopCalls)
        assertEquals(SourceWish.On, registry.snapshot().sources.first { it.sourceId == "audio" }.wish)
    }

    private class FailingSaveUnreadableWishStore : SourceWishStore {
        val writes = mutableListOf<Map<String, SourceWish>>()
        override fun read(): WishStoreState =
            WishStoreState.Unreadable(WishStoreReadFailureKind.IO_ERROR, "IOException: simulated read error")
        override fun saveAll(wishes: Map<String, SourceWish>): WishSaveOutcome {
            writes += wishes
            return WishSaveOutcome.OriginalIntact("write failed: IOException")
        }
    }

    @Test
    fun resumeCharacterizationWithColdOffRepairedWishFile() {
        val dir = java.nio.file.Files.createTempDirectory("harness-resume-char").toFile()
        val file = dir.resolve("source-wishes")
        val store = FileSourceWishStore(file)
        store.saveAll(mapOf("audio" to SourceWish.Off, "location" to SourceWish.On, "camera" to SourceWish.On))
        assertEquals("audio\tOff\nlocation\tOn\ncamera\tOn\n", file.readText())

        // 1. Both markers present: desiredStore is off (setDesiredOn(false)), ownerStopped returns true.
        // Location permission is granted (the later grant). Call controller.reconcile(VisibleStart) and controller.reconcile(Rehydrate).
        // Assert lifecycle.starts stays 0.
        val f1 = fixture(permissionStatus = onlyLocationGranted(), snapshot = notRunning())
        f1.desiredStore.setDesiredOn(false)
        val registry1 = SourceRegistry(
            controller = f1.controller,
            registrations = listOf(
                reg("audio", CaptureForegroundType.MICROPHONE),
                reg("location", CaptureForegroundType.LOCATION),
                reg("camera", CaptureForegroundType.CAMERA),
            ),
            main = MainPoster { it() },
            wishStore = store,
            ownerStopped = { true },
        )
        f1.controller.reconcile(ObserverStartMode.VisibleStart)
        f1.controller.reconcile(ObserverStartMode.Rehydrate)
        assertEquals(0, f1.lifecycle.starts, "both markers present must keep lifecycle.starts at 0")

        // 2. One marker missing, owner-stopped unset: ownerStopped returns false, desired-on is false.
        // Call ensureObserving(). Assert lifecycle.starts becomes 1.
        val f2 = fixture(permissionStatus = onlyLocationGranted(), snapshot = notRunning())
        f2.desiredStore.setDesiredOn(false)
        val registry2 = SourceRegistry(
            controller = f2.controller,
            registrations = listOf(
                reg("audio", CaptureForegroundType.MICROPHONE),
                reg("location", CaptureForegroundType.LOCATION),
                reg("camera", CaptureForegroundType.CAMERA),
            ),
            main = MainPoster { it() },
            wishStore = store,
            ownerStopped = { false },
        )
        f2.controller.ensureObserving()
        assertEquals(1, f2.lifecycle.starts, "ensureObserving starts observing when owner-stopped is unset")

        // 3. One marker missing, desired-off unset: ownerStopped returns true, desiredStore.setDesiredOn(true) before reconcile.
        // Call reconcile(VisibleStart). Assert lifecycle.starts increases.
        val f3 = fixture(permissionStatus = onlyLocationGranted(), snapshot = notRunning())
        f3.desiredStore.setDesiredOn(true)
        val registry3 = SourceRegistry(
            controller = f3.controller,
            registrations = listOf(
                reg("audio", CaptureForegroundType.MICROPHONE),
                reg("location", CaptureForegroundType.LOCATION),
                reg("camera", CaptureForegroundType.CAMERA),
            ),
            main = MainPoster { it() },
            wishStore = store,
            ownerStopped = { true },
        )
        f3.controller.reconcile(ObserverStartMode.VisibleStart)
        assertEquals(1, f3.lifecycle.starts, "desiredStore setDesiredOn(true) allows reconcile to start observing")
    }

    @Test
    fun independentCalendarHonorsOwnerStopAndHealthWithoutRequiringAnObserver() {
        val f = fixture(permissionStatus = allDenied(), snapshot = snapshot())
        val engine = FakeSourceEngine(conditionValue = running())
        var stopped = false
        val registry = SourceRegistry(f.controller, listOf(calendarRegistration().copy(engine = engine)),
            MainPoster { it() }, InMemorySourceWishStore(mapOf("calendar" to SourceWish.On)),
            ownerStopped = { stopped })
        assertEquals(SourceState.ON, registry.snapshot().sources.single().state)
        stopped = true
        assertEquals(SourceState.PAUSED, registry.snapshot().sources.single().state)
        stopped = false
        engine.conditionValue = running().copy(needsAttention = true)
        assertEquals(SourceState.NEEDS_ATTENTION, registry.snapshot().sources.single().state)
        assertEquals(SourceWish.On, registry.snapshot().sources.single().wish)
    }

    @Test
    fun independentCalendarDoesNotMakeTheObserverRunningOrJoinItsPipeline() {
        val f = fixture(permissionStatus = grantedPermissions(), snapshot = notRunning())
        val audio = FakeSourceEngine(conditionValue = running().copy(running = false))
        val calendar = FakeSourceEngine(conditionValue = running())
        val registry = SourceRegistry(f.controller,
            listOf(reg("audio", CaptureForegroundType.MICROPHONE).copy(engine = audio),
                calendarRegistration().copy(engine = calendar)),
            MainPoster { it() },
            InMemorySourceWishStore(mapOf("audio" to SourceWish.On, "calendar" to SourceWish.On)))
        fun observerSnapshot() = sourceRuntimeSnapshotFromEngines(registry.engines,
            providerEmitting = false, storageOk = true, engineStartIssued = false)
        assertFalse(observerSnapshot().engineRunning)
        registry.engines.forEach { it.start(EmissionSink { }) }
        assertEquals(1, audio.startCalls)
        assertEquals(0, calendar.startCalls)
        audio.conditionValue = running()
        assertTrue(observerSnapshot().engineRunning)
        assertEquals(SourceState.ON, registry.snapshot().sources.single { it.sourceId == "calendar" }.state)
    }

    private fun screenshotsRegistration() = SourceRegistration(
        sourceId = "screenshots",
        engine = FakeSourceEngine(conditionValue = running()),
        requiredPermissionsGranted = { true },
        captureForegroundType = null,
        runsWithoutObserver = true,
    )

    private fun calendarRegistration() = SourceRegistration(
        sourceId = "calendar",
        engine = FakeSourceEngine(conditionValue = running()),
        requiredPermissionsGranted = { true },
        captureForegroundType = null,
        runsWithoutObserver = true,
    )

    private fun reg(id: String, type: CaptureForegroundType) = SourceRegistration(
        sourceId = id,
        engine = FakeSourceEngine(conditionValue = running()),
        requiredPermissionsGranted = { capturePermissionGranted(type, it) },
        captureForegroundType = type,
    )

    private fun allDenied() = grantedPermissions().copy(
        microphoneGranted = false,
        cameraGranted = false,
        locationGranted = false,
    )

    private fun onlyCameraGranted() = grantedPermissions().copy(
        microphoneGranted = false,
        cameraGranted = true,
        locationGranted = false,
    )

    private fun onlyLocationGranted() = grantedPermissions().copy(
        microphoneGranted = false,
        cameraGranted = false,
        locationGranted = true,
    )

    private fun snapshot() = SourceRuntimeSnapshot(
        engineRunning = true,
        providerEmitting = true,
        storageOk = true,
        silenced = SilencedFact.NOT_SILENCED,
        engineStartIssued = true,
    )

    private fun notRunning() = snapshot().copy(engineRunning = false, engineStartIssued = false)

    private fun running() = SourceCondition(
        desiredOn = true,
        running = true,
        available = true,
        needsAttention = false,
        paused = false,
        silenced = SilencedFact.NOT_SILENCED,
    )
}
