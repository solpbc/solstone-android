// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceState
import app.solstone.core.pl.DirectEndpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HarnessControllerRehydrateTest {
    @Test
    fun rehydrateRefusedWhenNoOwnerEvenIfOtherwiseReady() {
        val lines = mutableListOf<String>()
        val f = fixture(
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
            visibleCaptureAuthority = FakeVisibleCaptureAuthority(present = false),
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
            diag = { lines += it },
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(0, f.lifecycle.starts)
        assertTrue(lines.single().contains("FOREGROUND_START_NOT_ALLOWED"))
        assertTrue(
            ReasonCode.FOREGROUND_START_NOT_ALLOWED in
                f.controller.startReadiness(ObserverStartMode.Rehydrate).blockers,
        )
    }

    @Test
    fun reconcileSelfHealsWhenTransportBlockerClears() {
        var pl: HarnessPlStatus = HarnessPlStatus.PairedButUnreachable("down")
        var now = 0L
        val f = fixture(
            plStatusProbe = PlStatusProbe { pl },
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
            awakeMs = { now },
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(0, f.lifecycle.starts)

        // No-permanent-stranding regression: RED on current main, where only FGS-triggered
        // rehydrate exists, so a blocker that clears later never recovers. The status tick checks
        // again once ROUTINE_PROBE_MAX_AGE_MS has passed, so recovery lands within that bound.
        pl = HarnessPlStatus.Reachable(200)
        now += ROUTINE_PROBE_MAX_AGE_MS
        f.controller.checkIfDue()
        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(1, f.lifecycle.starts)
        assertTrue(f.controller.desiredOn)
    }

    @Test
    fun reconcileNoopsWhenNotDesired() {
        val f = fixture(plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) })

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(0, f.lifecycle.starts)
    }

    @Test
    fun reconcilePipelineDiedAttemptsStart() {
        val f = fixture(
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(1, f.lifecycle.starts)
    }

    @Test
    fun reconcileIsIdempotentAcrossTwoTriggers() {
        lateinit var f: Fixture
        f = fixture(
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
            sourceSnapshotProvider = {
                SourceRuntimeSnapshot(
                    engineRunning = f.lifecycle.starts > 0,
                    providerEmitting = true,
                    storageOk = true,
                    silenced = SilencedFact.NOT_SILENCED,
                )
            },
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)
        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(1, f.lifecycle.starts)
    }

    @Test
    fun reconcileRegistersNetworkOnceAcrossRepeats() {
        val f = fixture(
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
            networkAvailability = FakeNetworkAvailability(),
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)
        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(1, f.networkAvailability?.startCalls)
    }

    @Test
    fun startReadinessSurfacesCanonicalReasons() {
        val permission = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
        )
        permission.desiredStore.setDesiredOn(true)
        assertTrue(
            ReasonCode.PERMISSION_REVOKED in
                permission.controller.startReadiness(ObserverStartMode.Rehydrate).blockers,
        )

        val unpaired = fixture(
            endpointStore = FakeEndpointStore(null),
            credentialStore = FakeCredentialStore(null),
            identityStore = FakeIdentityStore(null),
            plStatusProbe = PlStatusProbe { HarnessPlStatus.NotPaired },
        )
        unpaired.desiredStore.setDesiredOn(true)
        assertTrue(ReasonCode.UNPAIRED in unpaired.controller.startReadiness(ObserverStartMode.Rehydrate).blockers)

        val transport = fixture(plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("down") })
        transport.desiredStore.setDesiredOn(true)
        assertTrue(
            ReasonCode.TRANSPORT_UNAVAILABLE in
                transport.controller.startReadiness(ObserverStartMode.Rehydrate).blockers,
        )

        val notDesired = fixture(plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) })
        assertTrue(ReasonCode.DESIRED_OFF in notDesired.controller.startReadiness(ObserverStartMode.Rehydrate).blockers)
    }

    @Test
    fun reconcileAlreadyOnDoesNotProbeTransport() {
        var probeCalls = 0
        val f = fixture(
            plStatusProbe = PlStatusProbe {
                probeCalls += 1
                HarnessPlStatus.Reachable(200)
            },
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(0, probeCalls)
        assertEquals(0, f.lifecycle.starts)
    }

    @Test
    fun reconcileUnpairedDoesNotProbeTransport() {
        var probeCalls = 0
        val f = fixture(
            endpointStore = FakeEndpointStore(null),
            credentialStore = FakeCredentialStore(null),
            identityStore = FakeIdentityStore(null),
            plStatusProbe = PlStatusProbe {
                probeCalls += 1
                HarnessPlStatus.NotPaired
            },
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(0, probeCalls)
        assertEquals(0, f.lifecycle.starts)
    }

    @Test
    fun productionWiringRehydrateSelfHealsWithVisibleOwner() {
        val ownerRegistry = VisibleCaptureOwnerRegistry()
        ownerRegistry.acquire()
        val f = fixture(
            visibleCaptureAuthority = ownerRegistry,
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
        )
        f.desiredStore.setDesiredOn(true)

        f.controller.reconcile(ObserverStartMode.Rehydrate)

        assertEquals(1, f.lifecycle.starts)
    }

    @Test
    fun desiredOnWithoutEngineRunningDiagnosticsNeedsAttention() {
        val f = fixture(
            snapshot = SourceRuntimeSnapshot(
                engineRunning = false,
                providerEmitting = true,
                storageOk = true,
                silenced = SilencedFact.UNKNOWN,
            ),
            endpointStore = FakeEndpointStore(DirectEndpoint("10.0.0.2", 7657)),
            credentialStore = FakeCredentialStore(credential()),
            identityStore = FakeIdentityStore(pairedHome()),
        )
        f.desiredStore.setDesiredOn(true)
        f.heartbeat.fresh = false
        f.heartbeat.startEvidence = false

        val diagnostics = f.controller.diagnostics()

        assertEquals(SourceState.NEEDS_ATTENTION, diagnostics.state)
        assertEquals(ReasonCode.REBOOTED, diagnostics.reason)
    }
}
