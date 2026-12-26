// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.model.IdentityState
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceState
import app.solstone.core.sources.SourceCondition
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class HarnessFactsTest {
    @Test
    fun missingPermissionsAndStaleHeartbeatAreNeverOn() {
        val allPermissionsDenied = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
        )
        allPermissionsDenied.controller.start()
        assertNotEquals(SourceState.ON, allPermissionsDenied.controller.diagnostics().state)
        assertEquals(ReasonCode.PERMISSION_REVOKED, allPermissionsDenied.controller.diagnostics().reason)

        val cameraDenied = fixture(permissionStatus = grantedPermissions().copy(cameraGranted = false))
        cameraDenied.controller.start()
        assertNotEquals(ReasonCode.PERMISSION_REVOKED, cameraDenied.controller.diagnostics().reason)

        val f = fixture()
        f.controller.start()
        f.heartbeat.fresh = false
        val diagnostics = f.controller.diagnostics()
        assertEquals(SourceState.NEEDS_ATTENTION, diagnostics.state)
        assertEquals(ReasonCode.SERVICE_KILLED, diagnostics.reason)
    }

    @Test
    fun relayPairedHealthyInputsReduceToOn() {
        val diagnostics = assembleDiagnostics(
            HarnessFactInputs(
                desiredOn = true,
                engineRunning = true,
                permissionStatus = grantedPermissions(),
                fgsHeartbeatFresh = true,
                providerEmitting = true,
                storageOk = true,
                credentialPresent = true,
                endpointPresent = false,
                relayOriginPresent = true,
                identityState = IdentityState.PAIRED,
                silenced = SilencedFact.NOT_SILENCED,
            ),
        )

        assertEquals(SourceState.ON, diagnostics.state)
        assertEquals(ReasonCode.NONE, diagnostics.reason)
    }

    @Test
    fun aPairingMissingItsCredentialOrRouteNeedsAttentionWhileANeverPairedOneIsOn() {
        fun diagnostics(credential: Boolean, endpoint: Boolean, relay: Boolean, identity: IdentityState?) =
            assembleDiagnostics(
                HarnessFactInputs(
                    desiredOn = true,
                    engineRunning = true,
                    permissionStatus = grantedPermissions(),
                    fgsHeartbeatFresh = true,
                    providerEmitting = true,
                    storageOk = true,
                    credentialPresent = credential,
                    endpointPresent = endpoint,
                    relayOriginPresent = relay,
                    identityState = identity,
                    silenced = SilencedFact.NOT_SILENCED,
                ),
            )
        val neverPaired = diagnostics(credential = false, endpoint = false, relay = false, identity = null)
        assertEquals(SourceState.ON to ReasonCode.NONE, neverPaired.state to neverPaired.reason)

        listOf(
            diagnostics(credential = false, endpoint = true, relay = false, identity = IdentityState.PAIRED),
            diagnostics(credential = true, endpoint = false, relay = false, identity = IdentityState.PAIRED),
        ).forEach { broken ->
            assertEquals(SourceState.NEEDS_ATTENTION to ReasonCode.UNPAIRED, broken.state to broken.reason)
        }
    }

    @Test
    fun sourceConditionsAggregateAndReachDiagnosticsWithoutMergingFreshness() {
        val unknown = sourceRuntimeSnapshotOf(
            engineRunning = true,
            providerEmitting = true,
            storageOk = true,
            conditions = listOf(condition(SilencedFact.NOT_SILENCED), condition(SilencedFact.UNKNOWN)),
        )
        assertEquals(SilencedFact.UNKNOWN, unknown.silenced)
        assertEquals(SourceState.ON, diagnosticsFor(unknown.silenced).state)

        val silenced = sourceRuntimeSnapshotOf(
            engineRunning = true,
            providerEmitting = true,
            storageOk = true,
            conditions = listOf(
                condition(SilencedFact.NOT_SILENCED),
                condition(SilencedFact.UNKNOWN),
                condition(SilencedFact.SILENCED),
            ),
        )
        assertEquals(SilencedFact.SILENCED, silenced.silenced)
        assertEquals(SourceState.PAUSED, diagnosticsFor(silenced.silenced).state)
        assertEquals(
            SilencedFact.UNKNOWN,
            sourceRuntimeSnapshotOf(true, true, true, emptyList()).silenced,
        )
    }

    @Test
    fun throwingConditionIsOmittedByContainerSnapshotAssembly() {
        val snapshot = sourceRuntimeSnapshotFromEngines(
            engines = listOf(FakeSourceEngine(throwOnCondition = RuntimeException("condition failed"))),
            providerEmitting = true,
            storageOk = true,
            engineStartIssued = true,
        )
        val f = fixture(snapshot = snapshot)
        f.desiredStore.setDesiredOn(true)

        val diagnostics = f.controller.diagnostics()

        assertNotEquals(SourceState.ON, diagnostics.state)
        assertEquals(SourceState.NEEDS_ATTENTION, diagnostics.state)
        assertEquals(ReasonCode.ENGINE_STOPPED, diagnostics.reason)

        f.heartbeat.fresh = false
        f.heartbeat.startEvidence = false
        val rebooted = f.controller.diagnostics()
        assertEquals(SourceState.NEEDS_ATTENTION, rebooted.state)
        assertEquals(ReasonCode.REBOOTED, rebooted.reason)
    }

    private fun diagnosticsFor(silenced: SilencedFact) =
        assembleDiagnostics(
            HarnessFactInputs(
                desiredOn = true,
                engineRunning = true,
                permissionStatus = grantedPermissions(),
                fgsHeartbeatFresh = true,
                providerEmitting = true,
                storageOk = true,
                credentialPresent = true,
                endpointPresent = true,
                relayOriginPresent = false,
                identityState = IdentityState.PAIRED,
                silenced = silenced,
            ),
        )

    private fun condition(silenced: SilencedFact) =
        SourceCondition(
            desiredOn = true,
            running = true,
            available = true,
            needsAttention = false,
            paused = false,
            silenced = silenced,
        )

    @Test
    fun persistenceFailedInputsReduceToNeedsAttention() {
        val diagnostics = assembleDiagnostics(
            HarnessFactInputs(
                desiredOn = true,
                engineRunning = true,
                permissionStatus = grantedPermissions(),
                fgsHeartbeatFresh = true,
                providerEmitting = true,
                storageOk = true,
                identityPersistenceOk = false,
                credentialPresent = true,
                endpointPresent = true,
                relayOriginPresent = false,
                identityState = IdentityState.PAIRED,
                silenced = SilencedFact.NOT_SILENCED,
            ),
        )

        assertEquals(SourceState.NEEDS_ATTENTION, diagnostics.state)
        assertEquals(ReasonCode.PERSISTENCE_FAILED, diagnostics.reason)
        assertEquals("needs attention: couldn't save journal access on this device", diagnostics.display)
    }
}
