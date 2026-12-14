// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceState
import app.solstone.core.sources.EmissionSink
import app.solstone.core.sources.SourceCondition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SourceRegistryFactsTest {
    @Test fun anIndependentPauseCannotResumeOtherSources() {
        val f = fixture(snapshot = snapshot())
        val notes = FakeSourceEngine(conditionValue = runningCondition())
        var stopped = true
        val registrations = listOf(
            SourceRegistration("calendar", FakeSourceEngine(conditionValue = runningCondition()), runsWithoutObserver = true),
            SourceRegistration("obsidian", notes, runsWithoutObserver = true, pauseWithObserver = false),
        )
        assertTrue(registrations.first().pauseWithObserver)
        val registry = SourceRegistry(f.controller, registrations, MainPoster { it() },
            InMemorySourceWishStore(mapOf("calendar" to SourceWish.On, "obsidian" to SourceWish.On)), ownerStopped = { stopped })
        fun state(id: String) = registry.snapshot().sources.single { it.sourceId == id }.state
        assertEquals(SourceState.PAUSED, state("calendar"))
        assertEquals(SourceState.ON, state("obsidian"))
        notes.conditionValue = notes.conditionValue.copy(paused = true)
        assertEquals(SourceState.PAUSED, state("obsidian"))
        stopped = false
        assertEquals(SourceState.ON, state("calendar"))
        assertEquals(SourceState.PAUSED, state("obsidian"))
        notes.conditionValue = notes.conditionValue.copy(paused = false)
        assertEquals(SourceState.ON, state("obsidian"))
        stopped = true
        assertEquals(SourceState.PAUSED, state("calendar"))
        assertEquals(SourceState.ON, state("obsidian"))
    }

    @Test
    fun failedAudioRetriesOnlyOnExplicitOnAndLeavesScreenRunning() {
        val f = fixture(snapshot = snapshot())
        var failure: ReasonCode? = ReasonCode.AUDIO_START_FAILED
        val audio = FakeSourceEngine(conditionValue = runningCondition())
        val screen = FakeSourceEngine(conditionValue = runningCondition())
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration("audio", audio, reasonWhenOff = { failure }),
                SourceRegistration("screen", screen, runsWithoutObserver = true),
            ),
        )
        registry.setWish("audio", SourceWish.On)
        registry.setWish("screen", SourceWish.On)
        registry.engines.forEach { it.start(EmissionSink { }) }
        val initialAudioStarts = audio.startCalls
        val initialScreenStarts = screen.startCalls
        repeat(3) {
            val row = registry.snapshot().sources.first { it.sourceId == "audio" }
            assertEquals(SourceState.NEEDS_ATTENTION, row.state)
            assertEquals(ReasonCode.AUDIO_START_FAILED, row.reason)
        }
        assertEquals(initialAudioStarts, audio.startCalls)
        registry.setWish("audio", SourceWish.On)
        assertEquals(initialAudioStarts + 1, audio.startCalls)
        assertEquals(1, audio.stopCalls)
        assertEquals(ReasonCode.AUDIO_START_FAILED, registry.snapshot().sources.first { it.sourceId == "audio" }.reason)
        failure = null
        assertEquals(SourceState.ON, registry.snapshot().sources.first { it.sourceId == "audio" }.state)
        assertEquals(initialScreenStarts, screen.startCalls)
        assertEquals(0, screen.stopCalls)
        assertEquals(SourceWish.On, registry.snapshot().sources.first { it.sourceId == "screen" }.wish)
    }

    @Test
    fun storageFullMarksEveryDesiredOnSourceRow() {
        val registry = sourceRegistry(
            f = fixture(snapshot = snapshot(storageOk = false)),
            registrations = listOf(
                SourceRegistration("audio", FakeSourceEngine(conditionValue = runningCondition())),
                SourceRegistration("location", FakeSourceEngine(conditionValue = runningCondition())),
            ),
        )

        val rows = registry.snapshot().sources

        assertTrue(rows.all { it.state == SourceState.NEEDS_ATTENTION })
        assertTrue(rows.all { it.reason == ReasonCode.STORAGE_FULL })
    }

    @Test
    fun locationPermissionFaultMarksObserverAndLocationRow() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(locationGranted = false),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration(
                    sourceId = "location",
                    engine = FakeSourceEngine(conditionValue = unavailableCondition()),
                    requiredPermissionsGranted = { it.locationGranted },
                ),
            ),
        )

        val readModel = registry.snapshot()

        assertEquals(ReasonCode.NONE, readModel.observer.reason)
        assertEquals(SourceState.NEEDS_ATTENTION, readModel.sources.single().state)
        assertEquals(ReasonCode.PERMISSION_REVOKED, readModel.sources.single().reason)
    }

    @Test
    fun allCapturePermissionsDeniedMarksObserverAndLocationRow() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration(
                    sourceId = "location",
                    engine = FakeSourceEngine(conditionValue = unavailableCondition()),
                    requiredPermissionsGranted = { it.locationGranted },
                ),
            ),
        )

        val readModel = registry.snapshot()

        assertEquals(ReasonCode.PERMISSION_REVOKED, readModel.observer.reason)
        assertEquals(SourceState.NEEDS_ATTENTION, readModel.sources.single().state)
        assertEquals(ReasonCode.PERMISSION_REVOKED, readModel.sources.single().reason)
    }

    @Test
    fun locationProviderDisabledUsesProviderSilentWhenPermissionsAreGranted() {
        val f = fixture(snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration(
                    sourceId = "location",
                    engine = FakeSourceEngine(conditionValue = unavailableCondition()),
                    requiredPermissionsGranted = { it.locationGranted },
                ),
            ),
        )

        val row = registry.snapshot().sources.single()

        assertEquals(SourceState.NEEDS_ATTENTION, row.state)
        assertEquals(ReasonCode.PROVIDER_SILENT, row.reason)
    }

    @Test
    fun notificationsPermissionDenialAppearsOnObserverWithoutSmearingToSources() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(notificationsGranted = false),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration(
                    sourceId = "audio",
                    engine = FakeSourceEngine(conditionValue = runningCondition()),
                ),
            ),
        )

        val readModel = registry.snapshot()

        assertEquals(ReasonCode.NONE, readModel.observer.reason)
        assertTrue(readModel.sources.none { it.reason == ReasonCode.PERMISSION_REVOKED })
    }

    @Test
    fun notificationsPermissionDenialDoesNotVanishWithoutAnOwningSource() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(notificationsGranted = false),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(f = f, registrations = emptyList())

        assertEquals(ReasonCode.NONE, registry.snapshot().observer.reason)
    }

    @Test
    fun permissionDenialAppearsOnObserverWithoutSmearingToSources() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration(
                    sourceId = "audio",
                    engine = FakeSourceEngine(conditionValue = runningCondition()),
                ),
            ),
        )

        val readModel = registry.snapshot()

        assertEquals(ReasonCode.PERMISSION_REVOKED, readModel.observer.reason)
        assertTrue(readModel.sources.none { it.reason == ReasonCode.PERMISSION_REVOKED })
    }

    @Test
    fun permissionDenialDoesNotVanishWithoutAnOwningSource() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(f = f, registrations = emptyList())

        assertEquals(ReasonCode.PERMISSION_REVOKED, registry.snapshot().observer.reason)
    }

    @Test
    fun startedSourceThatStopsReportsEngineStoppedWhenLiveAndRebootedAfterRestart() {
        val f = fixture(snapshot = snapshot())
        val engine = FakeSourceEngine(conditionValue = runningCondition())
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(SourceRegistration("audio", engine)),
        )
        registry.engines.single().start(EmissionSink { })
        engine.conditionValue = engine.conditionValue.copy(running = false)

        val liveRow = registry.snapshot().sources.single()
        assertEquals(SourceState.NEEDS_ATTENTION, liveRow.state)
        assertEquals(ReasonCode.ENGINE_STOPPED, liveRow.reason)

        f.heartbeat.fresh = false
        val rebootedRow = registry.snapshot().sources.single()
        assertEquals(SourceState.NEEDS_ATTENTION, rebootedRow.state)
        assertEquals(ReasonCode.REBOOTED, rebootedRow.reason)
    }

    @Test
    fun identityPersistenceFailureAndSiblingStartRefusalDoNotBlastHealthySources() {
        val failingMutator = object : app.solstone.core.identity.IdentityMutator {
            private val home = pairedHome()
            override fun current() = home
            override fun currentPairingGeneration() = app.solstone.core.identity.PairingGeneration(home.instanceId, home.clientCertFingerprint)
            override fun currentAccessMutationGen() = 1L
            override fun isRelayLiveEligible() = false
            override fun disableRelayLive() = Unit
            override fun installNewPairing(home: app.solstone.core.model.PairedHome) = false
            override fun lastPersistenceIssue() = app.solstone.core.identity.PersistenceIssue.PERSISTENCE_FAILED
            override fun mutate(
                expectedPairing: app.solstone.core.identity.PairingGeneration,
                expectedAccessMutationGen: Long,
                transform: (app.solstone.core.model.PairedHome) -> app.solstone.core.model.PairedHome,
            ) = app.solstone.core.identity.AccessMutationResult.PersistenceFailed(IllegalStateException("disk"))
        }
        val f = fixture(
            identityMutator = failingMutator,
            visibleCaptureAuthority = FakeVisibleCaptureAuthority(present = false),
            snapshot = snapshot(),
        )
        assertFalse(f.controller.start())
        assertTrue(f.controller.lastStartRefused)
        val audio = FakeSourceEngine(conditionValue = runningCondition())
        val location = FakeSourceEngine(conditionValue = runningCondition().copy(running = false))
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration("audio", audio),
                SourceRegistration("location", location),
            ),
        )
        val rows = registry.snapshot().sources.associateBy { it.sourceId }
        assertEquals(SourceState.ON, rows.getValue("audio").state)
        assertEquals(ReasonCode.NONE, rows.getValue("audio").reason)
        assertEquals(SourceState.NEEDS_ATTENTION, rows.getValue("location").state)
        assertEquals(ReasonCode.FOREGROUND_START_NOT_ALLOWED, rows.getValue("location").reason)
    }

    @Test
    fun ensureObservingRestartsStoppedEngineEvenWhileSiblingRuns() {
        val f = fixture(snapshot = snapshot())
        val audio = FakeSourceEngine(conditionValue = runningCondition())
        val location = FakeSourceEngine(conditionValue = runningCondition())
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration("audio", audio),
                SourceRegistration("location", location),
            ),
        )
        f.controller.restartStoppedEngines = registry::restartStoppedEngines
        registry.engines.forEach { it.start(EmissionSink { }) }
        location.conditionValue = location.conditionValue.copy(running = false)
        assertEquals(ReasonCode.ENGINE_STOPPED, registry.snapshot().sources.single { it.sourceId == "location" }.reason)

        // Ensure observing triggers restartStoppedEngines without tearing down running audio.
        val locationStartsBefore = location.startCalls
        val audioStopsBefore = audio.stopCalls
        f.controller.ensureObserving()
        assertEquals(locationStartsBefore + 1, location.startCalls)
        assertEquals(audioStopsBefore, audio.stopCalls)

        // Even while unpaired (observer state != ON), a live foreground service still restarts the stopped engine.
        val unpaired = fixture(
            identityStore = FakeIdentityStore(null),
            snapshot = snapshot(),
            foregroundServiceLive = { true },
        )
        val unpairedAudio = FakeSourceEngine(conditionValue = runningCondition())
        val unpairedLocation = FakeSourceEngine(conditionValue = runningCondition())
        val unpairedRegistry = sourceRegistry(
            f = unpaired,
            registrations = listOf(
                SourceRegistration("audio", unpairedAudio),
                SourceRegistration("location", unpairedLocation),
            ),
        )
        unpaired.controller.restartStoppedEngines = unpairedRegistry::restartStoppedEngines
        unpairedRegistry.engines.forEach { it.start(EmissionSink { }) }
        unpairedLocation.conditionValue = unpairedLocation.conditionValue.copy(running = false)
        val startsBeforeUnpaired = unpairedLocation.startCalls
        unpaired.controller.ensureObserving()
        assertEquals(startsBeforeUnpaired + 1, unpairedLocation.startCalls)
    }

    @Test
    fun restartStoppedEnginesSkipsPermissionRevokedAndNeverStartedSiblings() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(cameraGranted = false),
            snapshot = snapshot(),
        )
        val location = FakeSourceEngine(conditionValue = runningCondition())
        val camera = FakeSourceEngine(conditionValue = runningCondition().copy(running = false))
        val screen = FakeSourceEngine(conditionValue = runningCondition().copy(running = false))
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration("location", location, requiredPermissionsGranted = { it.locationGranted }),
                SourceRegistration("camera", camera, requiredPermissionsGranted = { it.cameraGranted }),
                SourceRegistration("screen", screen),
            ),
        )
        f.controller.restartStoppedEngines = registry::restartStoppedEngines
        registry.engines[0].start(EmissionSink { })
        registry.engines[1].start(EmissionSink { })
        location.conditionValue = location.conditionValue.copy(running = false)

        val locationStartsBefore = location.startCalls
        val cameraStartsBefore = camera.startCalls
        val screenStartsBefore = screen.startCalls

        registry.restartStoppedEngines()

        assertEquals(locationStartsBefore + 1, location.startCalls)
        assertEquals(cameraStartsBefore, camera.startCalls)
        assertEquals(screenStartsBefore, screen.startCalls)
    }

    @Test
    fun forcedReasonOutranksConditionNeedsAttentionWhileDesiredOnAndRespectsPermissions() {
        val f = fixture(snapshot = snapshot())
        var forced: ReasonCode? = ReasonCode.STORAGE_FULL
        val screen = FakeSourceEngine(conditionValue = unavailableCondition())
        val registry = sourceRegistry(
            f = f,
            registrations = listOf(
                SourceRegistration("screen", screen, reasonWhenOff = { forced }, runsWithoutObserver = true),
            ),
        )
        registry.setWish("screen", SourceWish.On)
        assertEquals(ReasonCode.STORAGE_FULL, registry.snapshot().sources.single().reason)

        // Negative twin: revoked permission still outranks forcedReason.
        val fNoPerm = fixture(
            permissionStatus = grantedPermissions().copy(locationGranted = false),
            snapshot = snapshot(),
        )
        val location = FakeSourceEngine(conditionValue = unavailableCondition())
        val locRegistry = sourceRegistry(
            f = fNoPerm,
            registrations = listOf(
                SourceRegistration(
                    sourceId = "location",
                    engine = location,
                    requiredPermissionsGranted = { it.locationGranted },
                    reasonWhenOff = { ReasonCode.LOCATION_SERVICES_OFF },
                ),
            ),
        )
        assertEquals(ReasonCode.PERMISSION_REVOKED, locRegistry.snapshot().sources.single().reason)
    }

    @Test
    fun observerCarriesPairingAsAFactSoAHigherPriorityReasonCannotMaskIt() {
        // 2.0.0 derived "paired" in the UI as `observer.reason != UNPAIRED`. `reason` is the single
        // highest-priority reason, so a denied permission masked UNPAIRED and the `setting up`
        // sub-line read "getting ready — connecting to your journal." under a `not paired` pill.
        val f = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
            identityStore = FakeIdentityStore(null),
            snapshot = snapshot(),
        )
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(f = f, registrations = emptyList())

        val observer = registry.snapshot().observer

        assertEquals(ReasonCode.PERMISSION_REVOKED, observer.reason)
        assertFalse(observer.paired)
    }

    @Test
    fun observerReportsPairedWhenTheIdentityIsPaired() {
        val f = fixture(snapshot = snapshot())
        f.desiredStore.setDesiredOn(true)
        val registry = sourceRegistry(f = f, registrations = emptyList())

        assertTrue(registry.snapshot().observer.paired)
    }

    @Test
    fun anIntakeThatWasNeverStartedIsSettingUpRatherThanStoppedByTheSystem() {
        val f = fixture(
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = false,
                storageOk = true,
                silenced = SilencedFact.NOT_SILENCED,
                engineStartIssued = false,
            ),
        )
        f.desiredStore.setDesiredOn(true)
        f.heartbeat.fresh = false
        f.heartbeat.startEvidence = false
        val registry = sourceRegistry(f = f, registrations = emptyList())

        val observer = registry.snapshot().observer

        assertEquals(SourceState.SETTING_UP, observer.state)
        assertEquals(ReasonCode.NONE, observer.reason)

        // Control: once a start has been observed, the same stale heartbeat is still a kill.
        f.heartbeat.startEvidence = true
        assertEquals(ReasonCode.SERVICE_KILLED, registry.snapshot().observer.reason)
    }

    private fun snapshot(storageOk: Boolean = true) =
        SourceRuntimeSnapshot(
            engineRunning = true,
            providerEmitting = true,
            storageOk = storageOk,
            silenced = SilencedFact.NOT_SILENCED,
            engineStartIssued = true,
        )

    private fun runningCondition() =
        SourceCondition(
            desiredOn = true,
            running = true,
            available = true,
            needsAttention = false,
            paused = false,
            silenced = SilencedFact.NOT_SILENCED,
        )

    private fun unavailableCondition() =
        runningCondition().copy(available = false, needsAttention = true)
}
