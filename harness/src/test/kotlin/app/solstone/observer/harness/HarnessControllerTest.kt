// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.diagnostics.PairingFact
import app.solstone.core.model.IdentityState
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.DirectEndpoint
import app.solstone.platform.pl.transport.conscrypt.DirectPairCodeExpiredException
import app.solstone.platform.pl.transport.conscrypt.RelayPairWindowClosedException
import app.solstone.platform.work.SyncDrainGate
import java.io.IOException
import java.net.UnknownHostException
import java.net.ConnectException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class HarnessControllerTest {
    @Test
    fun pairLinkDispatchRejectsAbsentMalformedAndInvalidLinks() {
        val controller = fixture().controller

        assertEquals(PairLinkDispatchResult.NoLink, controller.dispatchPairLink(null))
        assertEquals(PairLinkDispatchResult.InvalidLink, controller.dispatchPairLink("not a pair link"))
        assertEquals(
            PairLinkDispatchResult.InvalidLink,
            controller.dispatchPairLink("https://go.solstone.app/p#NOT-BASE32"),
        )
    }

    @Test
    fun pairLinkDispatchMapsLockContentionToBusyWithoutCallingProbe() {
        var calls = 0
        val lock = RecordingCameraLock().also { it.held = true }
        val controller = fixture(
            cameraLock = lock,
            pairProbe = PairProbe { _, _ ->
                calls += 1
                error("probe should not run")
            },
        ).controller

        assertEquals(PairLinkDispatchResult.Busy, controller.dispatchPairLink(validPairLink()))
        assertEquals(0, calls)
    }

    @Test
    fun pairLinkDispatchWrapsEveryClassifiedOutcomeWithoutRetry() {
        val linked = fixture().controller.dispatchPairLink(validPairLink())
        val directNetworkFailure = fixture(
            pairProbe = PairProbe { _, _ -> throw IOException("failed", ConnectException("refused")) },
        ).controller.dispatchPairLink(validPairLink())
        val relayWindowClosed = fixture(
            relayPairProbe = RelayPairProbe { _, _ -> throw RelayPairWindowClosedException() },
        ).controller.dispatchPairLink(validRelayPairLink())
        val otherFailure = fixture(
            pairProbe = PairProbe { _, _ -> error("failed") },
        ).controller.dispatchPairLink(validPairLink())

        val results = listOf(linked, directNetworkFailure, relayWindowClosed, otherFailure)
        assertIs<PairAttemptOutcome.Linked>((linked as PairLinkDispatchResult.Attempted).outcome)
        assertIs<PairAttemptOutcome.NetworkUnavailable>(
            (directNetworkFailure as PairLinkDispatchResult.Attempted).outcome,
        )
        assertIs<PairAttemptOutcome.WindowClosed>((relayWindowClosed as PairLinkDispatchResult.Attempted).outcome)
        assertIs<PairAttemptOutcome.OtherFailure>((otherFailure as PairLinkDispatchResult.Attempted).outcome)
        assertTrue(results.none { it is PairLinkDispatchResult.Attempted && it.outcome == PairAttemptOutcome.Retry })
    }

    @Test
    fun currentWorkingPairingRefusesReplacementWithoutRunningEitherPairProbe() {
        var directCalls = 0
        var relayCalls = 0
        val f = fixture(
            pairProbe = PairProbe { _, _ -> directCalls += 1; error("must not replace") },
            relayPairProbe = RelayPairProbe { _, _ -> relayCalls += 1; error("must not replace") },
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(200) },
        )

        assertEquals(
            PairLinkDispatchResult.Attempted(PairAttemptOutcome.ExistingPairingActive),
            f.controller.dispatchPairLink(validPairLink()),
        )
        assertEquals(0, directCalls)
        assertEquals(0, relayCalls)
    }

    @Test
    fun currentPairingThatCannotBeCheckedRefusesReplacementWithoutRunningPairProbe() {
        var calls = 0
        val f = fixture(
            pairProbe = PairProbe { _, _ -> calls += 1; error("must not replace") },
            plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
        )

        assertEquals(
            PairLinkDispatchResult.Attempted(PairAttemptOutcome.ExistingPairingUnreachable),
            f.controller.dispatchPairLink(validPairLink()),
        )
        assertEquals(0, calls)
    }

    // Falsified by the notice's `pair again` hitting "couldn't check": a journal whose identity was
    // reset answers as an unknown journal, and that owner's only way forward is a new link.
    @Test
    fun anUnknownJournalAtTheSavedAddressLetsAFreshLinkReplaceThePairing() {
        var calls = 0
        val f = fixture(
            pairProbe = PairProbe { _, _ -> calls += 1; error("replacing") },
            plStatusProbe = PlStatusProbe {
                HarnessPlStatus.PairedButUnreachable("x", "10.0.0.1:7657", UnknownJournalAnswer("10.0.0.1:7657"))
            },
        )

        assertNotEquals(
            PairLinkDispatchResult.Attempted(PairAttemptOutcome.ExistingPairingUnreachable),
            runCatching { f.controller.dispatchPairLink(validPairLink()) }.getOrNull(),
        )
        assertEquals(1, calls)
    }

    // Falsified by pair again answering "already connected to a working journal" on a 401 or 403,
    // which the owner has no way past from the screen that offered it.
    @Test
    fun aJournalRefusingThisDeviceLetsAFreshLinkReplaceThePairing() {
        listOf(401, 403).forEach { code ->
            var calls = 0
            val f = fixture(
                pairProbe = PairProbe { _, _ -> calls += 1; error("replacing") },
                plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(code) },
            )
            runCatching { f.controller.dispatchPairLink(validPairLink()) }
            assertEquals(1, calls)
        }
    }

    // Falsified by replacing on a sighting when another leg reached the paired journal and it answered
    // with 46, or a 49 below the limit: that journal is still there.
    @Test
    fun anUnknownJournalBesideALegThatReachedTheJournalKeepsThePairing() {
        var calls = 0
        val f = fixture(
            pairProbe = PairProbe { _, _ -> calls += 1; error("must not replace") },
            plStatusProbe = PlStatusProbe {
                HarnessPlStatus.PairedButUnreachable(
                    "x",
                    "10.0.0.1:7657",
                    UnknownJournalAnswer("10.0.0.1:7657"),
                    journalAnswered = true,
                )
            },
        )
        assertEquals(
            PairLinkDispatchResult.Attempted(PairAttemptOutcome.ExistingPairingUnreachable),
            f.controller.dispatchPairLink(validPairLink()),
        )
        assertEquals(0, calls)
    }

    // Falsified by an app that never asks the mark question replacing a pairing on these grounds:
    // nothing could ever put it back.
    @Test
    fun anAppThatAsksNoQuestionReplacesNothingOnASightingOrARefusal() {
        listOf(
            HarnessPlStatus.PairedButUnreachable("x", "10.0.0.1:7657", UnknownJournalAnswer("10.0.0.1:7657")) to
                PairAttemptOutcome.ExistingPairingUnreachable,
            HarnessPlStatus.Reachable(401) to PairAttemptOutcome.ExistingPairingActive,
            HarnessPlStatus.Reachable(403) to PairAttemptOutcome.ExistingPairingActive,
        ).forEach { (status, outcome) ->
            var calls = 0
            val f = fixture(
                pairProbe = PairProbe { _, _ -> calls += 1; error("must not replace") },
                plStatusProbe = PlStatusProbe { status },
                consultsConfirmation = { false },
            )
            assertEquals(PairLinkDispatchResult.Attempted(outcome), f.controller.dispatchPairLink(validPairLink()))
            assertEquals(0, calls)
        }
    }

    // Falsified by treating every non-200 as dead: a journal having a bad moment keeps its pairing.
    @Test
    fun aJournalAnsweringAnythingElseKeepsItsPairing() {
        var calls = 0
        val f = fixture(
            pairProbe = PairProbe { _, _ -> calls += 1; error("must not replace") },
            plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(500) },
        )
        assertEquals(
            PairLinkDispatchResult.Attempted(PairAttemptOutcome.ExistingPairingActive),
            f.controller.dispatchPairLink(validPairLink()),
        )
        assertEquals(0, calls)
    }

    @Test
    fun revokedPairingReplacesWithFreshLink() {
        var calls = 0
        val f = fixture(
            identityStore = FakeIdentityStore(pairedHome(state = IdentityState.REVOKED)),
            pairProbe = PairProbe { _, _ ->
                calls += 1
                HarnessPairProbeResult(true, 200, 200, "", "home", "10.0.0.2", 7657)
            },
            plStatusProbe = PlStatusProbe { error("revoked pairing must not block repair") },
        )

        assertTrue(f.controller.dispatchPairLink(validPairLink()) is PairLinkDispatchResult.Attempted)
        assertEquals(1, calls)
    }

    @Test
    fun aCommittedPairRunsTheHookAndAFailedPairDoesNot() {
        var commits = 0
        val paired = fixture()
        paired.controller.onPairingCommitted = { commits += 1 }
        assertIs<PairLinkDispatchResult.Attempted>(paired.controller.dispatchPairLink(validPairLink()))
        assertEquals(1, commits)

        val failed = fixture(
            pairProbe = PairProbe { _, _ -> throw IOException("failed", ConnectException("refused")) },
        )
        failed.controller.onPairingCommitted = { commits += 1 }
        assertIs<PairAttemptOutcome.NetworkUnavailable>(
            (failed.controller.dispatchPairLink(validPairLink()) as PairLinkDispatchResult.Attempted).outcome,
        )
        assertEquals(1, commits)
    }

    @Test
    fun startRefusedUntilRequiredPermissionsAreGranted() {
        val allDenied = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
        )
        assertFalse(allDenied.controller.start())
        assertEquals(0, allDenied.lifecycle.starts)
        assertNotEquals(SourceState.ON, allDenied.controller.diagnostics().state)

        val subsetGranted = fixture(
            permissionStatus = grantedPermissions().copy(cameraGranted = false),
        )
        assertTrue(subsetGranted.controller.start())
        assertEquals(1, subsetGranted.lifecycle.starts)

        val granted = fixture()
        assertTrue(granted.controller.start())
        assertEquals(1, granted.lifecycle.starts)
    }

    @Test
    fun successfulStartStartsOpportunisticSync() {
        val f = fixture(networkAvailability = FakeNetworkAvailability())

        assertTrue(f.controller.start())

        assertEquals(1, f.networkAvailability?.startCalls)
    }

    @Test
    fun refusedStartDoesNotStartOpportunisticSync() {
        val f = fixture(
            permissionStatus = grantedPermissions().copy(
                microphoneGranted = false,
                cameraGranted = false,
                locationGranted = false,
            ),
            networkAvailability = FakeNetworkAvailability(),
        )

        assertFalse(f.controller.start())

        assertEquals(0, f.networkAvailability?.startCalls)
    }

    @Test
    fun neverPairedDeviceTurnedOnMapsUnpaired() {
        val f = fixture(
            endpointStore = FakeEndpointStore(),
            credentialStore = FakeCredentialStore(),
            identityStore = FakeIdentityStore(),
        )
        assertTrue(f.controller.start())
        val diagnostics = f.controller.diagnostics()
        assertEquals(SourceState.ON, diagnostics.state)
        assertEquals(ReasonCode.NONE, diagnostics.reason)
    }

    @Test
    fun relayPairedIdentityWithoutDirectEndpointIsPaired() {
        val f = fixture(
            endpointStore = FakeEndpointStore(null),
            credentialStore = FakeCredentialStore(credential()),
            identityStore = FakeIdentityStore(pairedHome(relayOrigin = "https://link.solstone.app")),
        )

        assertEquals(PairingFact.PAIRED, f.controller.pairingFact())
    }

    @Test
    fun syncNowEnqueuesExactlyOnce() {
        val f = fixture()
        assertEquals(SyncNowResult.Enqueued, f.controller.syncNow())
        assertEquals(1, f.sync.calls)
    }

    @Test
    fun syncNowRefusesUnpairedWithoutEnqueue() {
        val f = fixture(
            endpointStore = FakeEndpointStore(),
            credentialStore = FakeCredentialStore(),
            identityStore = FakeIdentityStore(),
        )

        assertEquals(SyncNowResult.NotPaired(PairingFact.UNPAIRED), f.controller.syncNow())
        assertEquals(0, f.sync.calls)
    }

    @Test
    fun syncNowDistinguishesRevokedPairingWithoutEnqueue() {
        val f = fixture(identityStore = FakeIdentityStore(pairedHome(state = IdentityState.REVOKED)))

        assertEquals(SyncNowResult.NotPaired(PairingFact.REVOKED), f.controller.syncNow())
        assertEquals(0, f.sync.calls)
    }

    @Test
    fun syncNowReportsEnqueueFailure() {
        val f = fixture()
        f.sync.enqueueNowFailure = IllegalStateException("queue unavailable")

        assertEquals(SyncNowResult.EnqueueFailed("queue unavailable"), f.controller.syncNow())
        assertEquals(1, f.sync.calls)
    }

    @Test
    fun syncNowMessagesDescribeEveryOutcomeHonestly() {
        assertEquals(
            "Not paired. Use \"Scan pair QR\" to link this device.",
            syncNowMessage(SyncNowResult.NotPaired(PairingFact.UNPAIRED)),
        )
        assertEquals(
            "Pairing revoked. Use \"Scan pair QR\" to link this device again.",
            syncNowMessage(SyncNowResult.NotPaired(PairingFact.REVOKED)),
        )
        assertEquals(
            "Sync enqueued. The outcome appears in Last success / Last failure.",
            syncNowMessage(SyncNowResult.Enqueued),
        )
        assertEquals(
            "Couldn't enqueue sync: queue unavailable",
            syncNowMessage(SyncNowResult.EnqueueFailed("queue unavailable")),
        )
        assertEquals("Couldn't enqueue sync: unknown", syncNowMessage(SyncNowResult.EnqueueFailed(null)))
        assertEquals("Couldn't enqueue sync: unknown", syncNowMessage(SyncNowResult.EnqueueFailed("")))
        assertEquals("Couldn't enqueue sync: unknown", syncNowMessage(SyncNowResult.EnqueueFailed("   ")))
    }

    @Test
    fun schedulePeriodicSyncEnqueuesExactlyOnce() {
        val f = fixture()
        f.controller.schedulePeriodicSync()
        assertEquals(1, f.sync.enqueuePeriodicCalls)
    }

    @Test
    fun invalidPairLinkDoesNothing() {
        val f = fixture()
        assertNull(f.controller.onScannedPairLink("nope"))
        assertTrue(f.cameraLock.events.isEmpty())
    }

    @Test
    fun scannedPairLinkReturnsBusyWhileSyncOwnsIdentityBoundary() {
        val f = fixture()
        assertTrue(SyncDrainGate.tryAcquire())
        try {
            assertNull(f.controller.onScannedPairLink(validPairLink()))
            assertEquals(listOf("acquire", "release"), f.cameraLock.events)
        } finally {
            SyncDrainGate.release()
        }
    }

    @Test
    fun scannedPairLinkSuccessFlushesPendingAfterPairLock() {
        val evidence = FakeEvidenceReader(sync = HarnessSyncState(2, null, null))
        val f = fixture(
            evidenceReader = evidence,
            networkAvailability = FakeNetworkAvailability(),
        )

        assertTrue(f.controller.onScannedPairLink(validPairLink()) != null)

        assertEquals(1, f.sync.calls)
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
    }

    @Test
    fun pairSuccessAlwaysEnqueuesNow() {
        val evidence = FakeEvidenceReader(sync = HarnessSyncState(0, null, null))
        val f = fixture(
            evidenceReader = evidence,
            networkAvailability = FakeNetworkAvailability(),
        )

        assertTrue(f.controller.onScannedPairLink(validPairLink()) != null)

        assertEquals(1, f.sync.calls)
    }

    @Test
    fun scannedPairLinkNonSuccessDoesNotFlushPending() {
        val evidence = FakeEvidenceReader(sync = HarnessSyncState(2, null, null))
        val f = fixture(
            pairProbe = PairProbe { _, _ ->
                HarnessPairProbeResult(true, 200, 503, "nope", "home", "10.0.0.2", 7657)
            },
            evidenceReader = evidence,
            networkAvailability = FakeNetworkAvailability(),
        )

        assertTrue(f.controller.onScannedPairLink(validPairLink()) != null)

        assertEquals(0, f.sync.calls)
    }

    @Test
    fun stopFlushesOpportunisticSyncBeforeStoppingLifecycle() {
        val evidence = FakeEvidenceReader(sync = HarnessSyncState(2, null, null))
        val f = fixture(
            evidenceReader = evidence,
            networkAvailability = FakeNetworkAvailability(),
        )

        f.controller.start()
        f.controller.stop()

        assertEquals(1, f.sync.calls)
        assertEquals(1, f.networkAvailability?.stopCalls)
        assertEquals(1, f.lifecycle.stops)
        assertFalse(f.controller.desiredOn)
    }

    @Test
    fun ownerStopEnqueuesEvenWhenNoPendingEvidence() {
        val evidence = FakeEvidenceReader(sync = HarnessSyncState(0, null, null))
        val f = fixture(
            evidenceReader = evidence,
            networkAvailability = FakeNetworkAvailability(),
        )

        f.controller.start()
        f.controller.stop()

        assertEquals(1, f.sync.calls)
    }

    @Test
    fun scanReleasesLockWhenPairProbeFails() {
        val f = fixture(pairProbe = PairProbe { _, _ -> error("pair failed") })
        try {
            f.controller.onScannedPairLink(validPairLink())
            fail("pair failure should propagate")
        } catch (_: IllegalStateException) {
        }
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
        assertFalse(f.cameraLock.held)
    }

    @Test
    fun scannedRelayPairLinkDispatchesRelayProbe() {
        var directCalls = 0
        var relayCalls = 0
        val f = fixture(
            pairProbe = PairProbe { _, _ ->
                directCalls += 1
                error("direct should not run")
            },
            relayPairProbe = RelayPairProbe { link, _ ->
                relayCalls += 1
                assertContentEquals(hexBytes("0123456789abcdef"), link.s)
                assertContentEquals(hexBytes("deadbeefcafebabe0123456789abcdef"), link.caFpSpki)
                HarnessPairProbeResult(true, 200, 200, "", "home", "link.solstone.app", 443)
            },
        )

        val result = f.controller.onScannedPairLink(validRelayPairLink())

        assertEquals(0, directCalls)
        assertEquals(1, relayCalls)
        assertEquals(443, result?.endpointPort)
        assertEquals(PairConnectionMode.PAIRING, result?.connectionMode)
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
    }

    @Test
    fun scanReleasesLockWhenRelayPairProbeFails() {
        val f = fixture(relayPairProbe = RelayPairProbe { _, _ -> error("relay pair failed") })
        try {
            f.controller.onScannedPairLink(validRelayPairLink())
            fail("relay pair failure should propagate")
        } catch (_: IllegalStateException) {
        }
        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
        assertFalse(f.cameraLock.held)
    }

    @Test
    fun classifiedRelayPairWindowClosedMapsRefreshCode() {
        val f = fixture(relayPairProbe = RelayPairProbe { _, _ -> throw RelayPairWindowClosedException() })

        val outcome = f.controller.onScannedPairLinkClassified(validRelayPairLink())

        assertEquals(PairAttemptOutcome.WindowClosed(401), outcome)
    }

    /**
     * AC4 relay-link red proof: relay connectivity failures must classify instead of escaping the scan callback.
     */
    @Test
    fun classifiedRelayPairWebSocketFailedMapsNetworkUnavailable() {
        val f = fixture(
            relayPairProbe = RelayPairProbe { _, _ ->
                throw IOException("WebSocket failed", UnknownHostException("h"))
            },
        )

        val outcome = f.controller.onScannedPairLinkClassified(validRelayPairLink())

        assertEquals(
            PairAttemptOutcome.NetworkUnavailable(
                ConnectivityFailure.NAME_RESOLUTION,
                "link.solstone.app",
                443,
                PairRoute.RELAY,
            ),
            outcome,
        )
    }

    /**
     * AC4 relay-link red proof: non-connectivity relay failures must classify as OtherFailure.
     */
    @Test
    fun classifiedRelayPairGenericIoMapsOtherFailure() {
        val f = fixture(relayPairProbe = RelayPairProbe { _, _ -> throw IOException("boom") })

        val outcome = f.controller.onScannedPairLinkClassified(validRelayPairLink())

        assertEquals(PairAttemptOutcome.OtherFailure("IOException", null), outcome)
    }

    @Test
    fun malformedRelayOriginFailureStillReturnsClassifiedOutcome() {
        var relayCalls = 0
        val f = fixture(
            relayPairProbe = RelayPairProbe { _, _ ->
                relayCalls += 1
                throw IllegalArgumentException("bad origin")
            },
        )

        val outcome = f.controller.onScannedPairLinkClassified(relayPairLink("not a URL"))

        assertEquals(0, relayCalls)
        assertEquals(PairAttemptOutcome.OtherFailure("PairLinkRefusedException", null), outcome)
    }

    @Test
    fun realClosedPortDirectAndUnresolvableRelayErrorsClassifyAsNetworkUnavailable() {
        val closedPort = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val directBytes = ByteArray(40).also { b ->
            b[0] = 0x04
            b[1] = 0x01
            byteArrayOf(127, 0, 0, 1).copyInto(b, 2)
            b[6] = ((closedPort shr 8) and 0xff).toByte()
            b[7] = (closedPort and 0xff).toByte()
            ByteArray(16) { 0x11 }.copyInto(b, 8)
            ByteArray(16) { 0x22 }.copyInto(b, 24)
        }
        val directLink = "https://go.solstone.app/p#${encodeCrockford(directBytes)}"
        val directErr = assertFailsWith<Throwable> {
            app.solstone.platform.pl.transport.conscrypt.pairAndProbe(
                pairLink = directLink,
                deviceLabel = "test",
                credentialStore = object : app.solstone.core.identity.ClientCredentialStore {
                    override fun save(credential: app.solstone.core.identity.ClientCredential) = Unit
                    override fun load(): app.solstone.core.identity.ClientCredential? = null
                    override fun clear() = Unit
                },
                identityStore = object : app.solstone.core.identity.IdentityStore {
                    override fun save(home: app.solstone.core.model.PairedHome) = Unit
                    override fun load(): app.solstone.core.model.PairedHome? = null
                    override fun clear() = Unit
                },
                endpointStore = object : app.solstone.core.pl.EndpointStore {
                    override fun save(endpoint: app.solstone.core.pl.DirectEndpoint) = Unit
                    override fun load(): app.solstone.core.pl.DirectEndpoint? = null
                    override fun clear() = Unit
                },
            )
        }
        assertEquals(
            PairAttemptOutcome.NetworkUnavailable(
                ConnectivityFailure.HOST_DID_NOT_ANSWER,
                "127.0.0.1",
                closedPort,
                PairRoute.DIRECT,
            ),
            classifyPairException(directErr, "127.0.0.1", closedPort, PairRoute.DIRECT) { true },
        )
        assertEquals(
            PairAttemptOutcome.NetworkUnavailable(
                ConnectivityFailure.DEVICE_OFFLINE,
                "127.0.0.1",
                closedPort,
                PairRoute.DIRECT,
            ),
            classifyPairException(directErr, "127.0.0.1", closedPort, PairRoute.DIRECT) { false },
        )

        val relayErr = assertFailsWith<Throwable> {
            app.solstone.platform.pl.transport.conscrypt.pairOverRelay(
                link = app.solstone.core.pl.RelayPairLink(
                    ByteArray(8) { 1 },
                    ByteArray(16) { 2 },
                    "https://nonexistent.invalid",
                ),
                deviceLabel = "test",
                httpsPoster = app.solstone.platform.pl.transport.conscrypt.defaultHttpsPoster(),
                relayPairDialer = app.solstone.platform.pl.transport.conscrypt.defaultRelayPairDialer(),
                credentialStore = object : app.solstone.core.identity.ClientCredentialStore {
                    override fun save(credential: app.solstone.core.identity.ClientCredential) = Unit
                    override fun load(): app.solstone.core.identity.ClientCredential? = null
                    override fun clear() = Unit
                },
                identityStore = object : app.solstone.core.identity.IdentityStore {
                    override fun save(home: app.solstone.core.model.PairedHome) = Unit
                    override fun load(): app.solstone.core.model.PairedHome? = null
                    override fun clear() = Unit
                },
            )
        }
        assertEquals(
            PairAttemptOutcome.NetworkUnavailable(
                ConnectivityFailure.NAME_RESOLUTION,
                "nonexistent.invalid",
                443,
                PairRoute.RELAY,
            ),
            classifyPairException(relayErr, "nonexistent.invalid", 443, PairRoute.RELAY) { true },
        )
    }

    @Test
    fun classifiedRelayPairFailureReleasesLock() {
        val f = fixture(relayPairProbe = RelayPairProbe { _, _ -> throw IOException("boom") })

        f.controller.onScannedPairLinkClassified(validRelayPairLink())

        assertEquals(listOf("acquire", "release"), f.cameraLock.events)
        assertFalse(f.cameraLock.held)
    }

    /**
     * AC4 direct-link red proof: before direct classified failures were caught, this path threw.
     */
    @Test
    fun classifiedDirectPairConnectivityFailureUsesNetworkSeam() {
        val failure = IOException("direct failed", ConnectException("refused"))
        val online = fixture(pairProbe = PairProbe { _, _ -> throw failure })
        val offline = fixture(
            pairProbe = PairProbe { _, _ -> throw failure },
            isUsableNetworkPresent = { false },
        )

        assertEquals(
            PairAttemptOutcome.NetworkUnavailable(
                ConnectivityFailure.HOST_DID_NOT_ANSWER,
                "10.0.0.2",
                7657,
                PairRoute.DIRECT,
            ),
            online.controller.onScannedPairLinkClassified(validPairLink()),
        )
        assertEquals(
            PairAttemptOutcome.NetworkUnavailable(
                ConnectivityFailure.DEVICE_OFFLINE,
                "10.0.0.2",
                7657,
                PairRoute.DIRECT,
            ),
            offline.controller.onScannedPairLinkClassified(validPairLink()),
        )
    }

    @Test
    fun classifiedDirectPairGenericFailureMapsOtherFailure() {
        val f = fixture(pairProbe = PairProbe { _, _ -> error("direct pair failed") })

        val outcome = f.controller.onScannedPairLinkClassified(validPairLink())

        assertEquals(PairAttemptOutcome.OtherFailure("IllegalStateException", null), outcome)
    }

    @Test
    fun classifiedDirectPairCodeExpiredMapsWindowClosed410() {
        val f = fixture(
            pairProbe = PairProbe { _, _ ->
                throw DirectPairCodeExpiredException("10.0.0.2", 7657)
            },
        )

        val outcome = f.controller.onScannedPairLinkClassified(validPairLink())

        assertEquals(PairAttemptOutcome.WindowClosed(410), outcome)
    }

    @Test
    fun classifiedDirectPairCodeExpiredFromAlertWithSocketCauseStillMapsWindowClosed410() {
        val f = fixture(
            pairProbe = PairProbe { _, _ ->
                throw DirectPairCodeExpiredException(
                    "10.0.0.2",
                    7657,
                    app.solstone.core.pl.JournalRefusalException(
                        app.solstone.core.pl.HandshakeFailure.TLS_REFUSED,
                        app.solstone.core.pl.ALERT_CERTIFICATE_REQUIRED,
                        java.net.SocketException("Broken pipe"),
                    ),
                )
            },
        )

        val outcome = f.controller.onScannedPairLinkClassified(validPairLink())

        assertEquals(PairAttemptOutcome.WindowClosed(410), outcome)
    }

    @Test
    fun revokedAfterPairingMapsAuthRevokedAndPairedButUnreachable() {
        val endpoint = FakeEndpointStore(DirectEndpoint("10.0.0.2", 7657))
        val credentials = FakeCredentialStore(credential())
        val identity = FakeIdentityStore(pairedHome(IdentityState.REVOKED))
        val f = fixture(
            endpointStore = endpoint,
            credentialStore = credentials,
            identityStore = identity,
            plStatusProbe = RealPlStatusProbe(endpoint, credentials, identity),
        )

        val diagnostics = f.controller.diagnostics()
        assertEquals(SourceState.NEEDS_ATTENTION, diagnostics.state)
        assertEquals(ReasonCode.AUTH_REVOKED, diagnostics.reason)
        assertIs<HarnessPlStatus.PairedButUnreachable>(f.controller.probePlStatus())
    }

    private fun validRelayPairLink(): String =
        "https://go.solstone.app/p#0R0J6HB7H6NWVVR1VTPVXVYAZTXBW0938NKRKAYDXW00"

    private fun relayPairLink(origin: String): String {
        val originBytes = origin.toByteArray(Charsets.UTF_8)
        val bytes = ByteArray(27 + originBytes.size)
        bytes[0] = 0x06
        hexBytes("0123456789abcdef").copyInto(bytes, 1)
        bytes[9] = 0x01
        hexBytes("deadbeefcafebabe0123456789abcdef").copyInto(bytes, 10)
        bytes[26] = originBytes.size.toByte()
        originBytes.copyInto(bytes, 27)
        return "https://go.solstone.app/p#${encodeCrockford(bytes)}"
    }

    private fun encodeCrockford(bytes: ByteArray): String {
        val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
        val output = StringBuilder()
        var buffer = 0
        var bits = 0
        bytes.forEach { raw ->
            buffer = (buffer shl 8) or (raw.toInt() and 0xff)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                output.append(alphabet[(buffer shr bits) and 31])
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        if (bits > 0) output.append(alphabet[(buffer shl (5 - bits)) and 31])
        return output.toString()
    }
}

private fun hexBytes(value: String): ByteArray {
    val out = ByteArray(value.length / 2)
    for (index in out.indices) {
        out[index] = value.substring(index * 2, index * 2 + 2).toInt(16).toByte()
    }
    return out
}
