// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.identity.AtomicFileWriter
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.DurableTxnHook
import app.solstone.core.identity.DurableTxnStep
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Fresh-nonce protector that prepends a unique 8-byte counter to every wrapped blob, matching
 * hardware keystore behavior where every save produces distinct ciphertext bytes and SHA-256.
 */
internal class FreshNonceSecretProtector(
    var failProtect: Boolean = false,
    var failUnprotect: Boolean = false,
    var unprotectTransform: (ByteArray) -> ByteArray = { it },
) : SecretProtector {
    private val counter = AtomicInteger(0)
    var protectCalls: Int = 0
        private set
    var unprotectCalls: Int = 0
        private set

    fun resetCounts() {
        protectCalls = 0
        unprotectCalls = 0
    }

    override fun protect(plaintext: ByteArray): ByteArray {
        protectCalls += 1
        if (failProtect) throw RuntimeException("protect failed")
        val nonce = counter.incrementAndGet()
        val out = ByteArray(8 + plaintext.size)
        ByteBuffer.wrap(out, 0, 8).putLong(nonce.toLong())
        System.arraycopy(plaintext, 0, out, 8, plaintext.size)
        return out
    }

    override fun unprotect(wrapped: ByteArray): ByteArray {
        unprotectCalls += 1
        if (failUnprotect) throw RuntimeException("unprotect failed")
        require(wrapped.size >= 8) { "truncated wrapped payload" }
        return unprotectTransform(wrapped.copyOfRange(8, wrapped.size))
    }
}

class FilePairingGraphSingleFileDurabilityTest {
    @get:Rule
    val temp = TemporaryFolder()

    private class ProcessDeath : Error()

    private fun testHome(
        id: String = "home-1",
        relayOrigin: String? = "https://link.solstone.app",
        deviceToken: String? = "token-1",
        expiresAt: String? = "2030-01-01T00:00:00Z",
        state: IdentityState = IdentityState.PAIRED,
    ) = PairedHome(
        instanceId = id,
        homeLabel = "Home",
        relayOrigin = relayOrigin,
        caChainFingerprint = "sha256:ca-1",
        clientCertFingerprint = "sha256:cert-1",
        observerHandle = "obs",
        deviceToken = deviceToken,
        expiresAt = expiresAt,
        state = state,
    )

    private fun testCred(suffix: String = "1") = ClientCredential(
        privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey-$suffix\n-----END PRIVATE KEY-----\n",
        clientCertPem = "-----BEGIN CERTIFICATE-----\ncert-$suffix\n-----END CERTIFICATE-----\n",
        caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca-$suffix\n-----END CERTIFICATE-----\n"),
    )

    private val endpoint = DirectEndpoint("10.0.0.1", 7657)
    private val secondEndpoint = DirectEndpoint("10.0.0.2", 7657)

    private inner class Fixture {
        val dir = temp.newFolder()
        val identity = File(dir, "identity.tsv")
        val credentials = File(dir, "credential.pem")
        val direct = File(dir, "endpoint.txt")
        val marker = File(dir, "pairing.commit")
        val pushKey = File(dir, "push-key.bin")
        val identityBak = File(dir, "identity.tsv.bak")
        val credentialBak = File(dir, "credential.pem.bak")
        val endpointBak = File(dir, "endpoint.txt.bak")
        val protector = FreshNonceSecretProtector()
        val pushProtector = FreshNonceSecretProtector()

        fun graph(
            writer: AtomicFileWriter = AtomicFileWriter.Default,
            hook: DurableTxnHook? = null,
            withPushKey: Boolean = false,
        ) = FilePairingGraph(
            identityFile = identity,
            credentialFile = credentials,
            endpointFile = direct,
            commitMarkerFile = marker,
            protector = protector,
            fileWriter = writer,
            stepHook = hook,
            pushKeyFile = if (withPushKey) pushKey else null,
            pushKeyProtector = if (withPushKey) pushProtector else null,
        )

        fun seed(
            home: PairedHome = testHome(),
            directEndpoint: DirectEndpoint? = endpoint,
            provenance: PairingProvenance = PairingProvenance.FRESH_LINK,
            withPushKey: Boolean = false,
        ): PairingGraphSnapshot.Committed {
            val g = graph(withPushKey = withPushKey)
            val res = g.installOrReplace(
                home = home,
                credential = testCred(),
                directEndpoint = directEndpoint,
                isDirectAssociated = directEndpoint != null,
                provenance = provenance,
            )
            val committed = assertIs<GraphMutationResult.Applied>(res).snapshot
            if (withPushKey) {
                assertIs<ObtainResult.Obtained>(g.obtainPushKey(committed.pairing))
            }
            return committed
        }

        fun assertNoBackups() = assertFalse(
            dir.listFiles().orEmpty().any { it.name.endsWith(".bak") },
            "expected zero backup files, found ${dir.listFiles().orEmpty().filter { it.name.endsWith(".bak") }}",
        )
    }

    // --- Writer-level post-save crash probes ---

    private fun assertWriterLevelPostSaveCrashRecovers(op: String) {
        for (directEndpoint in listOf<DirectEndpoint?>(endpoint, null)) {
            val f = Fixture()
            val initialHome = testHome()
            val seeded = f.seed(home = initialHome, directEndpoint = directEndpoint)
            var identityOverwritten = false
            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (target == f.identity) {
                        AtomicFileWriter.Default.write(target, bytes)
                        identityOverwritten = true
                        return@AtomicFileWriter
                    }
                    if (target == f.marker && identityOverwritten && bytes.decodeToString().contains("status\tCOMMITTED")) {
                        throw ProcessDeath()
                    }
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            assertFailsWith<ProcessDeath>("$op direct=${directEndpoint != null}") {
                when (op) {
                    "update" -> graph.updateRelayAccess(seeded.pairing, "https://link.solstone.app", "token-2", "2031-01-01T00:00:00Z")
                    "revokeAccess" -> graph.revokeRelayAccess(seeded.pairing)
                    "revokePairing" -> graph.revokePairing(seeded.pairing)
                }
            }
            assertTrue(identityOverwritten, "$op must have written identity.tsv before crash")
            val restarted = f.graph()
            val recovered = assertIs<PairingGraphSnapshot.Committed>(
                restarted.currentSnapshot(),
                "$op direct=${directEndpoint != null} must not boot into Uncertain after post-save crash",
            )
            if (op == "revokePairing") {
                assertEquals(initialHome.copy(state = IdentityState.REVOKED), recovered.home)
                assertTrue(restarted.acquireDirectLeases().isEmpty())
                assertNull(restarted.acquireRelayLease())
            } else {
                assertEquals(initialHome, recovered.home)
                assertEquals(directEndpoint != null, recovered.hasDirectEndpoint)
                assertEquals(directEndpoint != null, recovered.directAssociated)
            }
            assertEquals(PairingProvenance.FRESH_LINK, recovered.provenance)
            f.assertNoBackups()
        }
    }

    @Test
    fun writerLevelPostSaveCrashInUpdateRelayAccessRecoversPriorCommitted() =
        assertWriterLevelPostSaveCrashRecovers("update")

    @Test
    fun writerLevelPostSaveCrashInRevokeRelayAccessRecoversPriorCommitted() =
        assertWriterLevelPostSaveCrashRecovers("revokeAccess")

    @Test
    fun writerLevelPostSaveCrashInRevokePairingRollsForwardToRevoked() =
        assertWriterLevelPostSaveCrashRecovers("revokePairing")

    // --- No-op short-circuits and negative controls ---

    @Test
    fun noOpRevokeRelayAccessSkipsKeystoreWritesAndNotifications() {
        val f = Fixture()
        val noRelayHome = testHome(relayOrigin = null, deviceToken = null, expiresAt = null)
        f.seed(home = noRelayHome)
        val writes = mutableListOf<File>()
        val hookCalls = mutableListOf<Pair<DurableTxnStep, String>>()
        val graph = f.graph(
            writer = AtomicFileWriter { target, bytes ->
                writes += target
                AtomicFileWriter.Default.write(target, bytes)
            },
            hook = DurableTxnHook { step, op -> hookCalls += step to op },
        )
        val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
        val initialDelivered = CountDownLatch(1)
        val nextDelivered = CountDownLatch(2)
        val received = CopyOnWriteArrayList<PairingGraphSnapshot>()
        val sub = graph.subscribe {
            received += it
            initialDelivered.countDown()
            nextDelivered.countDown()
        }
        assertTrue(initialDelivered.await(2, TimeUnit.SECONDS))

        val identityBefore = f.identity.readBytes()
        val markerBefore = f.marker.readBytes()
        f.protector.resetCounts()
        writes.clear()
        hookCalls.clear()

        val result = assertIs<GraphMutationResult.Applied>(graph.revokeRelayAccess(initial.pairing))
        assertEquals(initial, result.snapshot)
        assertEquals(initial, graph.currentSnapshot())
        assertEquals(0, f.protector.protectCalls)
        assertEquals(0, f.protector.unprotectCalls)
        assertTrue(writes.isEmpty(), "expected zero file writes on no-op revokeRelayAccess, got $writes")
        assertTrue(hookCalls.isEmpty(), "expected zero stepHook calls on no-op revokeRelayAccess, got $hookCalls")
        assertContentEquals(identityBefore, f.identity.readBytes())
        assertContentEquals(markerBefore, f.marker.readBytes())

        // Drain subscriber executor deterministically via a real mutation.
        val realUpdate = assertIs<GraphMutationResult.Applied>(
            graph.updateRelayAccess(initial.pairing, "https://link.solstone.app", "token-new", null),
        )
        assertTrue(nextDelivered.await(2, TimeUnit.SECONDS))
        sub.cancel()
        assertEquals(listOf<PairingGraphSnapshot>(initial, realUpdate.snapshot), received.toList())
    }

    @Test
    fun noOpUpdateRelayAccessSkipsKeystoreWritesAndNotifications() {
        for (expiresAt in listOf<String?>("2030-01-01T00:00:00Z", null)) {
            val f = Fixture()
            val seededHome = testHome(expiresAt = expiresAt)
            f.seed(home = seededHome)
            val writes = mutableListOf<File>()
            val hookCalls = mutableListOf<Pair<DurableTxnStep, String>>()
            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    writes += target
                    AtomicFileWriter.Default.write(target, bytes)
                },
                hook = DurableTxnHook { step, op -> hookCalls += step to op },
            )
            val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
            val initialDelivered = CountDownLatch(1)
            val nextDelivered = CountDownLatch(2)
            val received = CopyOnWriteArrayList<PairingGraphSnapshot>()
            val sub = graph.subscribe {
                received += it
                initialDelivered.countDown()
                nextDelivered.countDown()
            }
            assertTrue(initialDelivered.await(2, TimeUnit.SECONDS))

            val identityBefore = f.identity.readBytes()
            val markerBefore = f.marker.readBytes()
            f.protector.resetCounts()
            writes.clear()
            hookCalls.clear()

            val result = assertIs<GraphMutationResult.Applied>(
                graph.updateRelayAccess(
                    expectedPairing = initial.pairing,
                    relayOrigin = requireNotNull(seededHome.relayOrigin),
                    deviceToken = requireNotNull(seededHome.deviceToken),
                    expiresAt = expiresAt,
                ),
            )
            assertEquals(initial, result.snapshot)
            assertEquals(initial, graph.currentSnapshot())
            assertEquals(0, f.protector.protectCalls)
            assertEquals(0, f.protector.unprotectCalls)
            assertTrue(writes.isEmpty(), "expected zero file writes on no-op updateRelayAccess, got $writes")
            assertTrue(hookCalls.isEmpty(), "expected zero stepHook calls on no-op updateRelayAccess, got $hookCalls")
            assertContentEquals(identityBefore, f.identity.readBytes())
            assertContentEquals(markerBefore, f.marker.readBytes())

            // Drain subscriber executor deterministically via a real mutation.
            val realUpdate = assertIs<GraphMutationResult.Applied>(
                graph.updateRelayAccess(initial.pairing, "https://link.solstone.app", "token-2", expiresAt),
            )
            assertTrue(nextDelivered.await(2, TimeUnit.SECONDS))
            sub.cancel()
            assertEquals(listOf<PairingGraphSnapshot>(initial, realUpdate.snapshot), received.toList())
        }
    }

    @Test
    fun updateRelayAccessWithSameFieldsWritesAndReenablesWhenRelayLiveEligibleIsFalse() {
        val f = Fixture()
        val seededHome = testHome()
        f.seed(home = seededHome)
        val writes = mutableListOf<File>()
        val graph = f.graph(
            writer = AtomicFileWriter { target, bytes ->
                writes += target
                AtomicFileWriter.Default.write(target, bytes)
            },
        )
        val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())

        // Fail revokeRelayAccess so relayLiveEligible becomes false while home still holds relay fields.
        f.protector.failProtect = true
        assertIs<GraphMutationResult.PersistenceFailed>(graph.revokeRelayAccess(initial.pairing))
        val disabled = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
        assertFalse(disabled.relayLiveEligible)
        assertEquals(seededHome, disabled.home)

        val initialDelivered = CountDownLatch(1)
        val updatedDelivered = CountDownLatch(2)
        val received = CopyOnWriteArrayList<PairingGraphSnapshot>()
        val sub = graph.subscribe {
            received += it
            initialDelivered.countDown()
            updatedDelivered.countDown()
        }
        assertTrue(initialDelivered.await(2, TimeUnit.SECONDS))

        f.protector.failProtect = false
        f.protector.resetCounts()
        writes.clear()

        val result = assertIs<GraphMutationResult.Applied>(
            graph.updateRelayAccess(
                expectedPairing = disabled.pairing,
                relayOrigin = requireNotNull(seededHome.relayOrigin),
                deviceToken = requireNotNull(seededHome.deviceToken),
                expiresAt = seededHome.expiresAt,
            ),
        )
        assertTrue(f.protector.protectCalls > 0)
        assertTrue(writes.isNotEmpty())
        assertTrue(result.snapshot.relayLiveEligible)
        assertTrue(result.snapshot.revisions.relayAccessRevision > disabled.revisions.relayAccessRevision)
        assertNotNull(graph.acquireRelayLease())
        assertTrue(updatedDelivered.await(2, TimeUnit.SECONDS))
        sub.cancel()
        assertEquals(listOf<PairingGraphSnapshot>(disabled, result.snapshot), received.toList())
    }

    @Test
    fun revokeRelayAccessWritesOnRetryAfterFailedRevokeAndWhenOnlyExpiresAtIsSet() {
        // Retry after failed revoke (relayLiveEligible already false, home still has relay fields).
        run {
            val f = Fixture()
            val seededHome = testHome()
            f.seed(home = seededHome)
            val writes = mutableListOf<File>()
            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    writes += target
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
            f.protector.failProtect = true
            assertIs<GraphMutationResult.PersistenceFailed>(graph.revokeRelayAccess(initial.pairing))
            assertFalse(assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).relayLiveEligible)

            f.protector.failProtect = false
            f.protector.resetCounts()
            writes.clear()

            val retry = assertIs<GraphMutationResult.Applied>(graph.revokeRelayAccess(initial.pairing))
            assertTrue(f.protector.protectCalls > 0)
            assertTrue(writes.isNotEmpty())
            assertNull(retry.snapshot.home.relayOrigin)
            assertNull(retry.snapshot.home.deviceToken)
            assertNull(retry.snapshot.home.expiresAt)
            assertFalse(retry.snapshot.relayLiveEligible)

            val restarted = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot())
            assertNull(restarted.home.relayOrigin)
            assertNull(restarted.home.deviceToken)
            assertNull(restarted.home.expiresAt)
        }

        // Only expiresAt is non-null (relayOrigin and deviceToken already null, relayLiveEligible false).
        run {
            val f = Fixture()
            val expiresOnlyHome = testHome(relayOrigin = null, deviceToken = null, expiresAt = "2030-01-01T00:00:00Z")
            f.seed(home = expiresOnlyHome)
            val writes = mutableListOf<File>()
            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    writes += target
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
            assertFalse(initial.relayLiveEligible)
            f.protector.resetCounts()
            writes.clear()

            val result = assertIs<GraphMutationResult.Applied>(graph.revokeRelayAccess(initial.pairing))
            assertTrue(f.protector.protectCalls > 0)
            assertTrue(writes.isNotEmpty())
            assertNull(result.snapshot.home.expiresAt)
            assertNull(assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot()).home.expiresAt)
        }
    }

    @Test
    fun updateRelayAccessWritesWhenOnlyExpiresAtChanges() {
        val f = Fixture()
        val initialHome = testHome(expiresAt = "2030-01-01T00:00:00Z")
        f.seed(home = initialHome)
        val writes = mutableListOf<File>()
        val graph = f.graph(
            writer = AtomicFileWriter { target, bytes ->
                writes += target
                AtomicFileWriter.Default.write(target, bytes)
            },
        )
        val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
        f.protector.resetCounts()
        writes.clear()

        val updated = assertIs<GraphMutationResult.Applied>(
            graph.updateRelayAccess(
                expectedPairing = initial.pairing,
                relayOrigin = requireNotNull(initialHome.relayOrigin),
                deviceToken = requireNotNull(initialHome.deviceToken),
                expiresAt = "2031-06-01T00:00:00Z",
            ),
        )
        assertTrue(f.protector.protectCalls > 0)
        assertTrue(writes.isNotEmpty())
        assertEquals("2031-06-01T00:00:00Z", updated.snapshot.home.expiresAt)
        assertEquals(
            "2031-06-01T00:00:00Z",
            assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot()).home.expiresAt,
        )
    }

    // --- Full DurableTxnStep death matrix for ACCESS_UPDATE and REVOKE_ACCESS ---

    private fun assertRelayOpDeathMatrix(op: CommitInFlightOp) {
        val initialHome = testHome()
        val expectedNewHome = when (op) {
            CommitInFlightOp.ACCESS_UPDATE -> initialHome.copy(
                deviceToken = "token-2",
                expiresAt = "2031-01-01T00:00:00Z",
            )
            CommitInFlightOp.REVOKE_ACCESS -> initialHome.copy(
                relayOrigin = null,
                deviceToken = null,
                expiresAt = null,
            )
            else -> error("unexpected op $op")
        }

        fun runOp(graph: FilePairingGraph, seeded: PairingGraphSnapshot.Committed) {
            when (op) {
                CommitInFlightOp.ACCESS_UPDATE -> graph.updateRelayAccess(
                    seeded.pairing,
                    requireNotNull(initialHome.relayOrigin),
                    "token-2",
                    "2031-01-01T00:00:00Z",
                )
                CommitInFlightOp.REVOKE_ACCESS -> graph.revokeRelayAccess(seeded.pairing)
                else -> error("unexpected op $op")
            }
        }

        for (directEndpoint in listOf<DirectEndpoint?>(endpoint, null)) {
            // Control run verifies every DurableTxnStep is visited (non-vacuous).
            val control = Fixture()
            val controlSeed = control.seed(home = initialHome, directEndpoint = directEndpoint)
            val visited = mutableSetOf<DurableTxnStep>()
            val opNames = mutableSetOf<String>()
            val controlGraph = control.graph(
                hook = DurableTxnHook { step, opName ->
                    visited += step
                    opNames += opName
                },
            )
            runOp(controlGraph, controlSeed)
            assertEquals(DurableTxnStep.entries.toSet(), visited, "$op direct=${directEndpoint != null}")
            assertEquals(setOf(op.name), opNames)

            for (crashStep in DurableTxnStep.entries) {
                val f = Fixture()
                val seeded = f.seed(home = initialHome, directEndpoint = directEndpoint)
                val credBytesBefore = f.credentials.readBytes()
                val epBytesBefore = if (directEndpoint != null) f.direct.readBytes() else null

                // Plant stale non-identity backups to confirm identity-only rollback never touches siblings.
                f.credentialBak.writeBytes("stale-credential-backup".toByteArray(Charsets.UTF_8))
                f.endpointBak.writeBytes("stale-endpoint-backup".toByteArray(Charsets.UTF_8))

                val crashingGraph = f.graph(
                    hook = DurableTxnHook { step, _ ->
                        if (step == crashStep) throw ProcessDeath()
                    },
                )
                assertFailsWith<ProcessDeath>("$op direct=${directEndpoint != null} step=$crashStep") {
                    runOp(crashingGraph, seeded)
                }

                val restarted = f.graph()
                val recovered = assertIs<PairingGraphSnapshot.Committed>(
                    restarted.currentSnapshot(),
                    "$op direct=${directEndpoint != null} step=$crashStep must recover Committed",
                )
                val postDecision = crashStep == DurableTxnStep.DURABLE_COMMIT_DECISION ||
                    crashStep == DurableTxnStep.CLEANUP
                assertEquals(
                    if (postDecision) expectedNewHome else initialHome,
                    recovered.home,
                    "$op direct=${directEndpoint != null} step=$crashStep",
                )
                assertEquals(directEndpoint != null, recovered.hasDirectEndpoint)
                assertEquals(directEndpoint != null, recovered.directAssociated)
                assertEquals(PairingProvenance.FRESH_LINK, recovered.provenance)
                assertContentEquals(credBytesBefore, f.credentials.readBytes())
                if (directEndpoint != null) {
                    assertContentEquals(requireNotNull(epBytesBefore), f.direct.readBytes())
                } else {
                    assertFalse(f.direct.exists())
                }
                f.assertNoBackups()
            }
        }
    }

    @Test
    fun processDeathAtEveryStepInUpdateRelayAccessRecoversCleanly() =
        assertRelayOpDeathMatrix(CommitInFlightOp.ACCESS_UPDATE)

    @Test
    fun processDeathAtEveryStepInRevokeRelayAccessRecoversCleanly() =
        assertRelayOpDeathMatrix(CommitInFlightOp.REVOKE_ACCESS)

    @Test
    fun processDeathOnFreshNonceSameFieldsReenableRestoresIdentityFromBackup() {
        val f = Fixture()
        val initialHome = testHome()
        f.seed(home = initialHome)

        var crashOnRename = false
        val graph = f.graph(
            hook = DurableTxnHook { step, op ->
                if (crashOnRename && op == CommitInFlightOp.ACCESS_UPDATE.name && step == DurableTxnStep.RENAME_REPLACE) {
                    throw ProcessDeath()
                }
            },
        )
        val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())

        // Trigger a failed revokeRelayAccess so relayLiveEligible becomes false while fields stay identical.
        f.protector.failProtect = true
        assertIs<GraphMutationResult.PersistenceFailed>(graph.revokeRelayAccess(initial.pairing))
        assertFalse(assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).relayLiveEligible)
        f.protector.failProtect = false

        val priorIdentityBytes = f.identity.readBytes()
        val priorIdentityChecksum = PairingCommitMarker.checksumOf(f.identity)
        crashOnRename = true

        assertFailsWith<ProcessDeath> {
            graph.updateRelayAccess(
                expectedPairing = initial.pairing,
                relayOrigin = requireNotNull(initialHome.relayOrigin),
                deviceToken = requireNotNull(initialHome.deviceToken),
                expiresAt = initialHome.expiresAt,
            )
        }
        // Confirm fresh-nonce wrapping actually diverged identity.tsv SHA-256 on disk.
        assertNotEquals(priorIdentityChecksum, PairingCommitMarker.checksumOf(f.identity))

        val restarted = f.graph()
        val recovered = assertIs<PairingGraphSnapshot.Committed>(restarted.currentSnapshot())
        assertEquals(initialHome, recovered.home)
        assertContentEquals(priorIdentityBytes, f.identity.readBytes())
        f.assertNoBackups()
    }

    // --- Full DurableTxnStep death matrix, retry, write failures, and tamper checks for REVOKE_PAIRING ---

    @Test
    fun processDeathAtEveryStepInRevokePairingRollsForwardToRevoked() {
        val initialHome = testHome()
        val revokedHome = initialHome.copy(state = IdentityState.REVOKED)

        for (directEndpoint in listOf<DirectEndpoint?>(endpoint, null)) {
            val control = Fixture()
            val controlSeed = control.seed(home = initialHome, directEndpoint = directEndpoint)
            val visited = mutableSetOf<DurableTxnStep>()
            val opNames = mutableSetOf<String>()
            assertIs<GraphMutationResult.Applied>(
                control.graph(
                    hook = DurableTxnHook { step, opName ->
                        visited += step
                        opNames += opName
                    },
                ).revokePairing(controlSeed.pairing),
            )
            assertEquals(DurableTxnStep.entries.toSet(), visited, "REVOKE_PAIRING direct=${directEndpoint != null}")
            assertEquals(setOf(CommitInFlightOp.REVOKE_PAIRING.name), opNames)

            for (crashStep in DurableTxnStep.entries) {
                val f = Fixture()
                val seeded = f.seed(home = initialHome, directEndpoint = directEndpoint)
                val crashingGraph = f.graph(
                    hook = DurableTxnHook { step, _ ->
                        if (step == crashStep) throw ProcessDeath()
                    },
                )
                assertFailsWith<ProcessDeath>("REVOKE_PAIRING direct=${directEndpoint != null} step=$crashStep") {
                    crashingGraph.revokePairing(seeded.pairing)
                }

                f.protector.resetCounts()
                val restarted = f.graph()
                val recovered = assertIs<PairingGraphSnapshot.Committed>(
                    restarted.currentSnapshot(),
                    "REVOKE_PAIRING direct=${directEndpoint != null} step=$crashStep must roll forward",
                )
                assertEquals(revokedHome, recovered.home)
                assertEquals(PairingProvenance.FRESH_LINK, recovered.provenance)
                assertEquals(if (directEndpoint != null) listOf(directEndpoint) else emptyList(), recovered.directEndpoints)
                assertEquals(directEndpoint != null, recovered.directAssociated)
                assertTrue(restarted.acquireDirectLeases().isEmpty())
                assertNull(restarted.acquireRelayLease())
                f.assertNoBackups()

                if (crashStep == DurableTxnStep.RENAME_REPLACE ||
                    crashStep == DurableTxnStep.DURABILITY_ACK ||
                    crashStep == DurableTxnStep.READ_BACK
                ) {
                    assertEquals(
                        0,
                        f.protector.protectCalls,
                        "post-save REVOKE_PAIRING recovery at $crashStep must not re-encrypt identity.tsv",
                    )
                }
            }
        }
    }

    @Test
    fun revokePairingTransientRecoveryRetrySucceedsAfterPreSaveAndPostSaveCrashes() {
        val initialHome = testHome()
        val revokedHome = initialHome.copy(state = IdentityState.REVOKED)

        // Pre-save crash (STAGING_WRITE) + transient protect failure.
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            assertFailsWith<ProcessDeath> {
                f.graph(hook = DurableTxnHook { step, _ -> if (step == DurableTxnStep.STAGING_WRITE) throw ProcessDeath() })
                    .revokePairing(seeded.pairing)
            }
            f.protector.failProtect = true
            val firstRetry = f.graph()
            assertIs<PairingGraphSnapshot.Uncertain>(firstRetry.currentSnapshot())
            val retainedMarker = PairingCommitMarker.parse(f.marker)
            assertEquals(CommitMarkerStatus.IN_FLIGHT, retainedMarker?.status)
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, retainedMarker?.inFlightOp)
            assertTrue(f.identityBak.exists())

            f.protector.failProtect = false
            val secondRetry = f.graph()
            val recovered = assertIs<PairingGraphSnapshot.Committed>(secondRetry.currentSnapshot())
            assertEquals(revokedHome, recovered.home)
            assertEquals(listOf(endpoint), recovered.directEndpoints)
            assertTrue(recovered.directAssociated)
            assertEquals(PairingProvenance.FRESH_LINK, recovered.provenance)
            assertEquals(initialHome.relayOrigin, recovered.home.relayOrigin)
            assertEquals(initialHome.deviceToken, recovered.home.deviceToken)
            f.assertNoBackups()
        }

        // Pre-save crash (STAGING_WRITE) + transient identity.tsv write failure.
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            assertFailsWith<ProcessDeath> {
                f.graph(hook = DurableTxnHook { step, _ -> if (step == DurableTxnStep.STAGING_WRITE) throw ProcessDeath() })
                    .revokePairing(seeded.pairing)
            }
            val firstRetry = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (target == f.identity) throw IOException("identity write unavailable")
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            assertIs<PairingGraphSnapshot.Uncertain>(firstRetry.currentSnapshot())
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())

            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot())
            assertEquals(revokedHome, recovered.home)
            f.assertNoBackups()
        }

        // Post-save crash (RENAME_REPLACE) + transient unprotect failure.
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            assertFailsWith<ProcessDeath> {
                f.graph(hook = DurableTxnHook { step, _ -> if (step == DurableTxnStep.RENAME_REPLACE) throw ProcessDeath() })
                    .revokePairing(seeded.pairing)
            }
            f.protector.failUnprotect = true
            val firstRetry = f.graph()
            assertIs<PairingGraphSnapshot.Uncertain>(firstRetry.currentSnapshot())
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())

            f.protector.failUnprotect = false
            f.protector.resetCounts()
            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot())
            assertEquals(revokedHome, recovered.home)
            assertEquals(0, f.protector.protectCalls)
            f.assertNoBackups()
        }

        // Post-save crash (RENAME_REPLACE) + transient commitMarkerFile write failure.
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            assertFailsWith<ProcessDeath> {
                f.graph(hook = DurableTxnHook { step, _ -> if (step == DurableTxnStep.RENAME_REPLACE) throw ProcessDeath() })
                    .revokePairing(seeded.pairing)
            }
            val firstRetry = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (target == f.marker) throw IOException("marker write unavailable")
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            assertIs<PairingGraphSnapshot.Uncertain>(firstRetry.currentSnapshot())
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())

            f.protector.resetCounts()
            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot())
            assertEquals(revokedHome, recovered.home)
            assertEquals(0, f.protector.protectCalls)
            f.assertNoBackups()
        }
    }

    @Test
    fun revokePairingInProcessWriteFailuresEnforceMonotonicFence() {
        val initialHome = testHome()
        val revokedHome = initialHome.copy(state = IdentityState.REVOKED)

        // Pre-IN_FLIGHT failures (backup write and IN_FLIGHT marker write) preserve prior Committed(PAIRED).
        for (failTarget in listOf("bak", "marker")) {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            val preIdentity = f.identity.readBytes()
            val preMarker = f.marker.readBytes()
            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (failTarget == "bak" && target == f.identityBak) throw IOException("bak failed")
                    if (failTarget == "marker" && target == f.marker) throw IOException("marker failed")
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            val result = graph.revokePairing(seeded.pairing)
            assertIs<GraphMutationResult.PersistenceFailed>(result, failTarget)
            val current = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
            assertEquals(initialHome, current.home)
            assertContentEquals(preIdentity, f.identity.readBytes())
            assertContentEquals(preMarker, f.marker.readBytes())
            f.assertNoBackups()
        }

        // Post-IN_FLIGHT failure 1: identityStore.save throws.
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            val graph = f.graph()
            f.protector.failProtect = true
            val result = graph.revokePairing(seeded.pairing)
            assertIs<GraphMutationResult.DurabilityUncertain>(result)
            assertIs<PairingGraphSnapshot.Uncertain>(graph.currentSnapshot())
            assertTrue(graph.acquireDirectLeases().isEmpty())
            assertNull(graph.acquireRelayLease())
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())

            f.protector.failProtect = false
            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot())
            assertEquals(revokedHome, recovered.home)
            f.assertNoBackups()
        }

        // Post-IN_FLIGHT failure 2: read-back mismatch (deterministic subscriber barrier + no READ_BACK hook + roll-forward).
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            val visitedSteps = mutableListOf<DurableTxnStep>()
            val graph = f.graph(
                hook = DurableTxnHook { step, op ->
                    if (op == CommitInFlightOp.REVOKE_PAIRING.name) visitedSteps += step
                },
            )
            val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
            val initialDelivered = CountDownLatch(1)
            val allDelivered = CountDownLatch(3)
            val received = CopyOnWriteArrayList<PairingGraphSnapshot>()
            val sub = graph.subscribe {
                received += it
                initialDelivered.countDown()
                allDelivered.countDown()
            }
            assertTrue(initialDelivered.await(2, TimeUnit.SECONDS))

            var corruptOnce = true
            f.protector.unprotectTransform = { bytes ->
                if (corruptOnce) {
                    corruptOnce = false
                    "corrupted-tsv".toByteArray(Charsets.UTF_8)
                } else {
                    bytes
                }
            }

            val result = graph.revokePairing(initial.pairing)
            assertIs<GraphMutationResult.DurabilityUncertain>(result)
            assertIs<PairingGraphSnapshot.Uncertain>(graph.currentSnapshot())
            assertTrue(graph.acquireDirectLeases().isEmpty())
            assertNull(graph.acquireRelayLease())
            assertFalse(DurableTxnStep.READ_BACK in visitedSteps, "READ_BACK hook must not fire on mismatch")
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())

            // Verify roll-forward on a separate restart before draining with forget().
            val fRestart = Fixture()
            val seedRestart = fRestart.seed(home = initialHome)
            val gRestart = fRestart.graph()
            var corruptRestart = true
            fRestart.protector.unprotectTransform = { bytes ->
                if (corruptRestart) {
                    corruptRestart = false
                    "corrupted-tsv".toByteArray(Charsets.UTF_8)
                } else {
                    bytes
                }
            }
            assertIs<GraphMutationResult.DurabilityUncertain>(gRestart.revokePairing(seedRestart.pairing))
            assertEquals(revokedHome, assertIs<PairingGraphSnapshot.Committed>(fRestart.graph().currentSnapshot()).home)
            fRestart.assertNoBackups()

            // Deterministic subscriber barrier on the first graph via trailing forget().
            assertIs<GraphMutationResult.Cleared>(graph.forget())
            assertTrue(allDelivered.await(2, TimeUnit.SECONDS))
            sub.cancel()
            assertEquals(
                listOf(
                    PairingGraphSnapshot.Committed::class,
                    PairingGraphSnapshot.Uncertain::class,
                    PairingGraphSnapshot.Absent::class,
                ),
                received.map { it::class },
            )
        }

        // Post-IN_FLIGHT failure 3: COMMITTED marker write throws.
        run {
            val f = Fixture()
            val seeded = f.seed(home = initialHome)
            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (target == f.marker && bytes.decodeToString().contains("status\tCOMMITTED")) {
                        throw IOException("commit marker write failed")
                    }
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            val result = graph.revokePairing(seeded.pairing)
            assertIs<GraphMutationResult.DurabilityUncertain>(result)
            assertIs<PairingGraphSnapshot.Uncertain>(graph.currentSnapshot())
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())

            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot())
            assertEquals(revokedHome, recovered.home)
            f.assertNoBackups()
        }

        // Post-commit-marker exception (DURABLE_COMMIT_DECISION and CLEANUP), including relayLiveEligible == false.
        for (failStep in listOf(DurableTxnStep.DURABLE_COMMIT_DECISION, DurableTxnStep.CLEANUP)) {
            for (disableRelayFirst in listOf(false, true)) {
                val f = Fixture()
                f.seed(home = initialHome)
                var armHook = false
                val graph = f.graph(
                    hook = DurableTxnHook { step, op ->
                        if (armHook && op == CommitInFlightOp.REVOKE_PAIRING.name && step == failStep) {
                            throw RuntimeException("post-decision hook error at $step")
                        }
                    },
                )
                val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
                if (disableRelayFirst) {
                    f.protector.failProtect = true
                    assertIs<GraphMutationResult.PersistenceFailed>(graph.revokeRelayAccess(initial.pairing))
                    f.protector.failProtect = false
                }
                val preRevoke = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
                assertEquals(!disableRelayFirst, preRevoke.relayLiveEligible)

                armHook = true
                val result = assertIs<GraphMutationResult.Applied>(
                    graph.revokePairing(preRevoke.pairing),
                    "failStep=$failStep disableRelayFirst=$disableRelayFirst",
                )
                assertEquals(revokedHome, result.snapshot.home)
                assertTrue(result.snapshot.revisions.pairingRevision > preRevoke.revisions.pairingRevision)
                assertTrue(result.snapshot.revisions.directRouteRevision > preRevoke.revisions.directRouteRevision)
                assertTrue(result.snapshot.revisions.relayAccessRevision > preRevoke.revisions.relayAccessRevision)
                assertEquals(!disableRelayFirst, result.snapshot.relayLiveEligible)
                f.assertNoBackups()
            }
        }
    }

    @Test
    fun revokePairingStructuralTamperFailsClosedWithoutWritingCommitted() {
        fun prepareCrashedRevoke(directEndpoint: DirectEndpoint? = endpoint): Fixture {
            val f = Fixture()
            val seeded = f.seed(home = testHome(), directEndpoint = directEndpoint)
            assertFailsWith<ProcessDeath> {
                f.graph(hook = DurableTxnHook { step, _ -> if (step == DurableTxnStep.STAGING_WRITE) throw ProcessDeath() })
                    .revokePairing(seeded.pairing)
            }
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, PairingCommitMarker.parse(f.marker)?.inFlightOp)
            assertTrue(f.identityBak.exists())
            return f
        }

        // (a) Corrupted credential.pem
        run {
            val f = prepareCrashedRevoke()
            f.credentials.writeBytes("corrupted-credential".toByteArray(Charsets.UTF_8))
            assertIs<PairingGraphSnapshot.Uncertain>(f.graph().currentSnapshot())
            val m = PairingCommitMarker.parse(f.marker)
            assertEquals(CommitMarkerStatus.IN_FLIGHT, m?.status)
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, m?.inFlightOp)
            assertTrue(f.identityBak.exists())
        }

        // (b1) Missing identity.tsv.bak
        run {
            val f = prepareCrashedRevoke()
            assertTrue(f.identityBak.delete())
            assertIs<PairingGraphSnapshot.Uncertain>(f.graph().currentSnapshot())
            val m = PairingCommitMarker.parse(f.marker)
            assertEquals(CommitMarkerStatus.IN_FLIGHT, m?.status)
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, m?.inFlightOp)
        }

        // (b2) Mismatched identity.tsv.bak
        run {
            val f = prepareCrashedRevoke()
            f.identityBak.writeBytes("tampered-identity-backup".toByteArray(Charsets.UTF_8))
            assertIs<PairingGraphSnapshot.Uncertain>(f.graph().currentSnapshot())
            val m = PairingCommitMarker.parse(f.marker)
            assertEquals(CommitMarkerStatus.IN_FLIGHT, m?.status)
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, m?.inFlightOp)
            assertTrue(f.identityBak.exists())
        }

        // (c) Unparseable endpoint.txt whose checksum matches priorEndpointChecksum
        run {
            val f = prepareCrashedRevoke()
            val garbageEndpoint = "not-a-valid-endpoint\n".toByteArray(Charsets.UTF_8)
            f.direct.writeBytes(garbageEndpoint)
            val parsed = assertNotNull(PairingCommitMarker.parse(f.marker))
            val adjusted = parsed.copy(priorEndpointChecksum = PairingCommitMarker.checksumOf(garbageEndpoint))
            f.marker.writeText(adjusted.toSerializedString())

            assertIs<PairingGraphSnapshot.Uncertain>(f.graph().currentSnapshot())
            val m = PairingCommitMarker.parse(f.marker)
            assertEquals(CommitMarkerStatus.IN_FLIGHT, m?.status)
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, m?.inFlightOp)
            assertTrue(f.identityBak.exists())
        }

        // (d) priorDirectAssociated == true && !priorHasDirectEndpoint
        run {
            val f = prepareCrashedRevoke(directEndpoint = null)
            val parsed = assertNotNull(PairingCommitMarker.parse(f.marker))
            val malformed = parsed.copy(
                priorHasDirectEndpoint = false,
                priorDirectAssociated = true,
                priorEndpointChecksum = null,
            )
            f.marker.writeText(malformed.toSerializedString())

            assertIs<PairingGraphSnapshot.Uncertain>(f.graph().currentSnapshot())
            val m = PairingCommitMarker.parse(f.marker)
            assertEquals(CommitMarkerStatus.IN_FLIGHT, m?.status)
            assertEquals(CommitInFlightOp.REVOKE_PAIRING, m?.inFlightOp)
            assertTrue(f.identityBak.exists())
        }
    }

    // --- Pre-live-write marker faults, stale .bak hygiene, malformed IN_FLIGHT, pre-staging guard, post-decision reload ---

    @Test
    fun preLiveWriteMarkerFaultFromCommittedCleansStagedBackupsWithoutRollback() {
        for (op in listOf("installOrReplace", "associateDirectIfProven", "forget")) {
            val f = Fixture()
            val seeded = f.seed(home = testHome(), directEndpoint = endpoint)
            val preIdentity = f.identity.readBytes()
            val preCred = f.credentials.readBytes()
            val preEp = f.direct.readBytes()
            val preMarker = f.marker.readBytes()

            val graph = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (target == f.marker) throw IOException("persistent marker write fault")
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            when (op) {
                "installOrReplace" -> {
                    val res = graph.installOrReplace(
                        home = testHome(id = "home-2").copy(clientCertFingerprint = "sha256:cert-2"),
                        credential = testCred("2"),
                        directEndpoint = secondEndpoint,
                        isDirectAssociated = true,
                    )
                    assertIs<GraphMutationResult.PersistenceFailed>(res)
                }
                "associateDirectIfProven" -> {
                    assertFalse(graph.associateDirectIfProven(seeded.pairing, secondEndpoint) { true })
                }
                "forget" -> {
                    assertIs<GraphMutationResult.PersistenceFailed>(graph.forget())
                }
            }
            val current = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot(), op)
            assertEquals(seeded.home, current.home)
            assertContentEquals(preIdentity, f.identity.readBytes())
            assertContentEquals(preCred, f.credentials.readBytes())
            assertContentEquals(preEp, f.direct.readBytes())
            assertContentEquals(preMarker, f.marker.readBytes())
            f.assertNoBackups()
        }
    }

    @Test
    fun preLiveWriteMarkerFaultFromRetainedUncertainPreservesExistingInFlightAndBackups() {
        for (retainedOp in listOf(CommitInFlightOp.REVOKE_PAIRING, CommitInFlightOp.ACCESS_UPDATE)) {
            for (attemptedOp in listOf("installOrReplace", "forget")) {
                val f = Fixture()
                val initialHome = testHome()
                val seeded = f.seed(home = initialHome)

                // Crash at RENAME_REPLACE so IN_FLIGHT + identity.tsv.bak are on disk.
                assertFailsWith<ProcessDeath> {
                    val crashing = f.graph(
                        hook = DurableTxnHook { step, _ ->
                            if (step == DurableTxnStep.RENAME_REPLACE) throw ProcessDeath()
                        },
                    )
                    when (retainedOp) {
                        CommitInFlightOp.REVOKE_PAIRING -> crashing.revokePairing(seeded.pairing)
                        CommitInFlightOp.ACCESS_UPDATE -> crashing.updateRelayAccess(
                            seeded.pairing,
                            requireNotNull(initialHome.relayOrigin),
                            "token-2",
                            null,
                        )
                        else -> error("unexpected")
                    }
                }
                assertEquals(retainedOp, PairingCommitMarker.parse(f.marker)?.inFlightOp)
                assertTrue(f.identityBak.exists())

                val markerBefore = f.marker.readBytes()
                val bakBefore = f.identityBak.readBytes()

                // Start in Uncertain with retained IN_FLIGHT + .bak by failing unprotect during init.
                f.protector.failUnprotect = true
                val uncertainGraph = f.graph(
                    writer = AtomicFileWriter { target, bytes ->
                        if (target == f.marker) throw IOException("marker write fault")
                        AtomicFileWriter.Default.write(target, bytes)
                    },
                )
                assertIs<PairingGraphSnapshot.Uncertain>(uncertainGraph.currentSnapshot())

                // Attempt installOrReplace or forget while commitMarkerFile persistently fails.
                val res = when (attemptedOp) {
                    "installOrReplace" -> uncertainGraph.installOrReplace(
                        home = testHome(id = "home-2").copy(clientCertFingerprint = "sha256:cert-2"),
                        credential = testCred("2"),
                        directEndpoint = secondEndpoint,
                        isDirectAssociated = true,
                    )
                    "forget" -> uncertainGraph.forget()
                    else -> error("unexpected")
                }
                assertIs<GraphMutationResult.PersistenceFailed>(res, "$retainedOp / $attemptedOp")
                assertIs<PairingGraphSnapshot.Uncertain>(uncertainGraph.currentSnapshot())
                assertContentEquals(markerBefore, f.marker.readBytes(), "$retainedOp / $attemptedOp marker mutated")
                assertContentEquals(bakBefore, f.identityBak.readBytes(), "$retainedOp / $attemptedOp backup mutated")

                // Subsequent healthy restart still recovers the retained IN_FLIGHT operation cleanly.
                f.protector.failUnprotect = false
                val recovered = assertIs<PairingGraphSnapshot.Committed>(
                    f.graph().currentSnapshot(),
                    "$retainedOp / $attemptedOp restart must recover",
                )
                if (retainedOp == CommitInFlightOp.REVOKE_PAIRING) {
                    assertEquals(initialHome.copy(state = IdentityState.REVOKED), recovered.home)
                } else {
                    assertEquals(initialHome, recovered.home)
                }
                f.assertNoBackups()
            }
        }
    }

    @Test
    fun relayOnlyStaleEndpointBakRollbackCleansStrayFiles() {
        // Pre-staging stale endpoint.txt.bak before installOrReplace, associateDirectIfProven, and forget.
        for (op in listOf("installOrReplace", "associateDirectIfProven", "forget")) {
            val f = Fixture()
            val initialHome = testHome()
            val seeded = f.seed(home = initialHome, directEndpoint = null)
            assertFalse(f.direct.exists())
            f.endpointBak.writeText("10.9.9.9\n7657\n")

            val crashStep = if (op == "forget") DurableTxnStep.STAGING_WRITE else DurableTxnStep.RENAME_REPLACE
            assertFailsWith<ProcessDeath>(op) {
                val crashing = f.graph(hook = DurableTxnHook { step, _ -> if (step == crashStep) throw ProcessDeath() })
                when (op) {
                    "installOrReplace" -> crashing.installOrReplace(
                        home = testHome(id = "home-2").copy(clientCertFingerprint = "sha256:cert-2"),
                        credential = testCred("2"),
                        directEndpoint = endpoint,
                        isDirectAssociated = true,
                    )
                    "associateDirectIfProven" -> crashing.associateDirectIfProven(seeded.pairing, endpoint) { true }
                    "forget" -> crashing.forget()
                }
            }

            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot(), op)
            assertEquals(initialHome, recovered.home)
            assertFalse(recovered.hasDirectEndpoint)
            assertFalse(f.direct.exists())
            assertNull(PairingCommitMarker.parse(f.marker)?.endpointChecksum)
            f.assertNoBackups()
        }

        // Post-STAGING_WRITE: stale endpoint.txt.bak planted alongside stray live endpoint.txt before recovery.
        for (op in listOf("installOrReplace", "associateDirectIfProven")) {
            val f = Fixture()
            val initialHome = testHome()
            val seeded = f.seed(home = initialHome, directEndpoint = null)
            assertFalse(f.direct.exists())

            assertFailsWith<ProcessDeath>(op) {
                val crashing = f.graph(
                    hook = DurableTxnHook { step, _ ->
                        if (step == DurableTxnStep.RENAME_REPLACE) throw ProcessDeath()
                    },
                )
                when (op) {
                    "installOrReplace" -> crashing.installOrReplace(
                        home = testHome(id = "home-2").copy(clientCertFingerprint = "sha256:cert-2"),
                        credential = testCred("2"),
                        directEndpoint = endpoint,
                        isDirectAssociated = true,
                    )
                    "associateDirectIfProven" -> crashing.associateDirectIfProven(seeded.pairing, endpoint) { true }
                }
            }
            assertTrue(f.direct.exists(), "$op must have written stray endpoint.txt before crash")
            f.endpointBak.writeText("10.9.9.9\n7657\n")

            val recovered = assertIs<PairingGraphSnapshot.Committed>(f.graph().currentSnapshot(), op)
            assertEquals(initialHome, recovered.home)
            assertFalse(recovered.hasDirectEndpoint)
            assertFalse(f.direct.exists())
            assertNull(PairingCommitMarker.parse(f.marker)?.endpointChecksum)
            f.assertNoBackups()
        }
    }

    @Test
    fun malformedOrUnrecoverableInFlightRollbackFailsClosedWithoutTouchingLiveFiles() {
        // Part 1: live identity.tsv mismatches priorIdentityChecksum with missing or corrupt identity.tsv.bak.
        for (op in listOf(CommitInFlightOp.ACCESS_UPDATE, CommitInFlightOp.REVOKE_ACCESS, CommitInFlightOp.REPLACE)) {
            for (corruptInsteadOfMissing in listOf(false, true)) {
                val f = Fixture()
                val seeded = f.seed(home = testHome())
                assertFailsWith<ProcessDeath>("$op corrupt=$corruptInsteadOfMissing") {
                    val crashing = f.graph(
                        hook = DurableTxnHook { step, _ ->
                            if (step == DurableTxnStep.RENAME_REPLACE) throw ProcessDeath()
                        },
                    )
                    when (op) {
                        CommitInFlightOp.ACCESS_UPDATE -> crashing.updateRelayAccess(
                            seeded.pairing,
                            "https://link.solstone.app",
                            "token-2",
                            null,
                        )
                        CommitInFlightOp.REVOKE_ACCESS -> crashing.revokeRelayAccess(seeded.pairing)
                        CommitInFlightOp.REPLACE -> crashing.installOrReplace(
                            home = testHome(id = "home-2").copy(clientCertFingerprint = "sha256:cert-2"),
                            credential = testCred("2"),
                            directEndpoint = secondEndpoint,
                            isDirectAssociated = true,
                        )
                        else -> error("unexpected")
                    }
                }
                if (corruptInsteadOfMissing) {
                    f.identityBak.writeBytes("corrupted-backup".toByteArray(Charsets.UTF_8))
                } else {
                    assertTrue(f.identityBak.delete())
                }

                assertIs<PairingGraphSnapshot.Uncertain>(f.graph().currentSnapshot(), "$op corrupt=$corruptInsteadOfMissing")
                val m = PairingCommitMarker.parse(f.marker)
                assertEquals(CommitMarkerStatus.IN_FLIGHT, m?.status)
                assertEquals(op, m?.inFlightOp)
                if (corruptInsteadOfMissing) assertTrue(f.identityBak.exists())
            }
        }

        // Part 2: malformed IN_FLIGHT markers must fail closed without touching or deleting any live file.
        val malformedCases: List<Pair<String, (Fixture, PairingCommitMarker) -> PairingCommitMarker>> = listOf(
            "ACCESS_UPDATE_ABSENT" to { _, base -> base.copy(inFlightOp = CommitInFlightOp.ACCESS_UPDATE, priorStatus = CommitMarkerStatus.ABSENT) },
            "ACCESS_UPDATE_NULL" to { _, base -> base.copy(inFlightOp = CommitInFlightOp.ACCESS_UPDATE, priorStatus = null) },
            "REVOKE_ACCESS_ABSENT" to { _, base -> base.copy(inFlightOp = CommitInFlightOp.REVOKE_ACCESS, priorStatus = CommitMarkerStatus.ABSENT) },
            "REVOKE_ACCESS_NULL" to { _, base -> base.copy(inFlightOp = CommitInFlightOp.REVOKE_ACCESS, priorStatus = null) },
            "NONE_ABSENT" to { _, base -> base.copy(inFlightOp = CommitInFlightOp.NONE, priorStatus = CommitMarkerStatus.ABSENT) },
            "NONE_NULL" to { _, base -> base.copy(inFlightOp = CommitInFlightOp.NONE, priorStatus = null) },
            "DIRECT_MISSING_EP_CHECKSUM" to { _, base ->
                base.copy(inFlightOp = CommitInFlightOp.REPLACE, priorHasDirectEndpoint = true, priorEndpointChecksum = null)
            },
            "NO_DIRECT_UNEXPECTED_EP_CHECKSUM" to { _, base ->
                base.copy(
                    inFlightOp = CommitInFlightOp.REPLACE,
                    priorHasDirectEndpoint = false,
                    priorDirectAssociated = false,
                    priorEndpointChecksum = "deadbeef",
                )
            },
            "MISSING_PRIOR_INSTANCE_ID" to { _, base ->
                base.copy(inFlightOp = CommitInFlightOp.REPLACE, priorInstanceId = null)
            },
            "MISSING_PRIOR_CERT" to { _, base ->
                base.copy(inFlightOp = CommitInFlightOp.REPLACE, priorClientCertSha256 = null)
            },
            "PRIOR_STATUS_UNCERTAIN" to { _, base ->
                base.copy(inFlightOp = CommitInFlightOp.REPLACE, priorStatus = CommitMarkerStatus.UNCERTAIN)
            },
            "PRIOR_STATUS_IN_FLIGHT" to { _, base ->
                base.copy(inFlightOp = CommitInFlightOp.REPLACE, priorStatus = CommitMarkerStatus.IN_FLIGHT)
            },
        )

        for ((label, transform) in malformedCases) {
            val f = Fixture()
            val seeded = f.seed(home = testHome(), directEndpoint = endpoint, withPushKey = true)
            f.identityBak.writeBytes(f.identity.readBytes())
            val baseInFlight = PairingCommitMarker(
                status = CommitMarkerStatus.IN_FLIGHT,
                inFlightOp = CommitInFlightOp.REPLACE,
                inFlightStep = CommitInFlightStep.STAGING_WRITE,
                priorStatus = CommitMarkerStatus.COMMITTED,
                priorInstanceId = seeded.home.instanceId,
                priorClientCertSha256 = seeded.home.clientCertFingerprint,
                priorHasDirectEndpoint = true,
                priorDirectAssociated = true,
                priorHasRelayAccess = true,
                priorIdentityChecksum = PairingCommitMarker.checksumOf(f.identity),
                priorCredentialChecksum = PairingCommitMarker.checksumOf(f.credentials),
                priorEndpointChecksum = PairingCommitMarker.checksumOf(f.direct),
                priorPairingProvenance = PairingProvenance.FRESH_LINK,
            )
            val malformed = transform(f, baseInFlight)
            f.marker.writeText(malformed.toSerializedString())

            val idBefore = f.identity.readBytes()
            val credBefore = f.credentials.readBytes()
            val epBefore = f.direct.readBytes()
            val pushBefore = f.pushKey.readBytes()
            val markerBefore = f.marker.readBytes()
            val bakBefore = f.identityBak.readBytes()

            val recovered = f.graph(withPushKey = true)
            assertIs<PairingGraphSnapshot.Uncertain>(recovered.currentSnapshot(), label)
            assertTrue(f.identity.exists(), "$label deleted identity.tsv")
            assertTrue(f.credentials.exists(), "$label deleted credential.pem")
            assertTrue(f.direct.exists(), "$label deleted endpoint.txt")
            assertTrue(f.pushKey.exists(), "$label deleted push-key.bin")
            assertTrue(f.identityBak.exists(), "$label deleted identity.tsv.bak")
            assertContentEquals(idBefore, f.identity.readBytes(), "$label modified identity.tsv")
            assertContentEquals(credBefore, f.credentials.readBytes(), "$label modified credential.pem")
            assertContentEquals(epBefore, f.direct.readBytes(), "$label modified endpoint.txt")
            assertContentEquals(pushBefore, f.pushKey.readBytes(), "$label modified push-key.bin")
            assertContentEquals(markerBefore, f.marker.readBytes(), "$label modified pairing.commit")
            assertContentEquals(bakBefore, f.identityBak.readBytes(), "$label modified identity.tsv.bak")
        }
    }

    @Test
    fun preStagingMissingOrStrayCommittedFileFailsClosedWithoutIntermediateSnapshot() {
        for (op in listOf("updateRelayAccess", "revokeRelayAccess", "revokePairing")) {
            for (fault in listOf("missingCredential", "missingEndpoint", "strayEndpoint")) {
                val f = Fixture()
                val directEndpoint = if (fault == "strayEndpoint") null else endpoint
                val seeded = f.seed(home = testHome(), directEndpoint = directEndpoint)
                val graph = f.graph()
                val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())

                val initialDelivered = CountDownLatch(1)
                val allDelivered = CountDownLatch(3)
                val received = CopyOnWriteArrayList<PairingGraphSnapshot>()
                val sub = graph.subscribe {
                    received += it
                    initialDelivered.countDown()
                    allDelivered.countDown()
                }
                assertTrue(initialDelivered.await(2, TimeUnit.SECONDS))

                when (fault) {
                    "missingCredential" -> assertTrue(f.credentials.delete())
                    "missingEndpoint" -> assertTrue(f.direct.delete())
                    "strayEndpoint" -> f.direct.writeText("10.0.0.9\n7657\n")
                }
                val markerBefore = f.marker.readBytes()

                val res = when (op) {
                    "updateRelayAccess" -> graph.updateRelayAccess(
                        seeded.pairing,
                        "https://link.solstone.app",
                        "token-2",
                        null,
                    )
                    "revokeRelayAccess" -> graph.revokeRelayAccess(seeded.pairing)
                    "revokePairing" -> graph.revokePairing(seeded.pairing)
                    else -> error("unexpected")
                }

                assertIs<GraphMutationResult.DurabilityUncertain>(res, "$op / $fault")
                assertIs<PairingGraphSnapshot.Uncertain>(graph.currentSnapshot(), "$op / $fault")
                assertContentEquals(markerBefore, f.marker.readBytes(), "$op / $fault must not write IN_FLIGHT")

                // Trailing forget() deterministically drains the subscriber queue.
                assertIs<GraphMutationResult.Cleared>(graph.forget())
                assertTrue(allDelivered.await(2, TimeUnit.SECONDS))
                sub.cancel()
                assertEquals(
                    listOf(
                        PairingGraphSnapshot.Committed::class,
                        PairingGraphSnapshot.Uncertain::class,
                        PairingGraphSnapshot.Absent::class,
                    ),
                    received.map { it::class },
                    "$op / $fault must emit no intermediate Committed snapshot",
                )
            }
        }
    }

    @Test
    fun postCommitDecisionReloadFailureTransitionsToUncertainAndPreservesBackups() {
        for (op in listOf("updateRelayAccess", "revokeRelayAccess", "revokePairing")) {
            val f = Fixture()
            val seeded = f.seed(home = testHome())
            val graph = f.graph(
                hook = DurableTxnHook { step, _ ->
                    if (step == DurableTxnStep.DURABLE_COMMIT_DECISION) {
                        f.protector.failUnprotect = true
                        throw RuntimeException("post-decision hook fault")
                    }
                },
            )
            val initial = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())

            val initialDelivered = CountDownLatch(1)
            val uncertainDelivered = CountDownLatch(1)
            val received = CopyOnWriteArrayList<PairingGraphSnapshot>()
            val sub = graph.subscribe {
                received += it
                initialDelivered.countDown()
                if (it is PairingGraphSnapshot.Uncertain) uncertainDelivered.countDown()
            }
            assertTrue(initialDelivered.await(2, TimeUnit.SECONDS))

            val result = when (op) {
                "updateRelayAccess" -> graph.updateRelayAccess(
                    seeded.pairing,
                    "https://link.solstone.app",
                    "token-2",
                    null,
                )
                "revokeRelayAccess" -> graph.revokeRelayAccess(seeded.pairing)
                "revokePairing" -> graph.revokePairing(seeded.pairing)
                else -> error("unexpected")
            }

            assertIs<GraphMutationResult.DurabilityUncertain>(result, op)
            assertIs<PairingGraphSnapshot.Uncertain>(graph.currentSnapshot(), op)
            assertTrue(uncertainDelivered.await(2, TimeUnit.SECONDS), "$op must notify subscriber of Uncertain")
            sub.cancel()
            assertTrue(received.last() is PairingGraphSnapshot.Uncertain, op)
            assertTrue(f.identityBak.exists(), "$op must preserve backup when post-decision reload fails")
            assertEquals(initial.pairing, seeded.pairing)
        }
    }

    @Test
    fun plantedStaleIdentityBakWithBackupWriteFaultPreservesPriorCommitted() {
        val f = Fixture()
        val seeded = f.seed(home = testHome())
        val priorIdentity = f.identity.readBytes()
        val priorMarker = f.marker.readBytes()
        f.identityBak.writeBytes("stale-planted-identity-backup".toByteArray(Charsets.UTF_8))

        val graph = f.graph(
            writer = AtomicFileWriter { target, bytes ->
                if (target == f.identityBak) throw IOException("backup write fault")
                AtomicFileWriter.Default.write(target, bytes)
            },
        )
        val result = graph.updateRelayAccess(seeded.pairing, "https://link.solstone.app", "token-2", null)
        assertIs<GraphMutationResult.PersistenceFailed>(result)
        assertContentEquals(priorIdentity, f.identity.readBytes())
        assertContentEquals(priorMarker, f.marker.readBytes())
        assertFalse(f.identityBak.exists())
        val current = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
        assertEquals(seeded.home, current.home)
    }

    @Test
    fun persistentIdentityWriteFaultDuringUpdateRelayAccessRollsBackCleanly() {
        val f = Fixture()
        val seeded = f.seed(home = testHome())
        val priorIdentity = f.identity.readBytes()
        val priorMarker = f.marker.readBytes()

        val graph = f.graph(
            writer = AtomicFileWriter { target, bytes ->
                if (target == f.identity) throw IOException("persistent identity write fault")
                AtomicFileWriter.Default.write(target, bytes)
            },
        )
        val result = graph.updateRelayAccess(seeded.pairing, "https://link.solstone.app", "token-2", null)
        assertIs<GraphMutationResult.PersistenceFailed>(result)
        assertContentEquals(priorIdentity, f.identity.readBytes())
        assertContentEquals(priorMarker, f.marker.readBytes())
        val current = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot())
        assertEquals(seeded.home, current.home)
        f.assertNoBackups()
    }

    @Test
    fun recoverOrAdoptReturnsUncertainWhenMarkerUnreadableAfterInFlightRestore() {
        for (corruptInsteadOfMissing in listOf(true, false)) {
            val f = Fixture()
            val seeded = f.seed(home = testHome())
            assertFailsWith<ProcessDeath> {
                f.graph(
                    hook = DurableTxnHook { step, _ ->
                        if (step == DurableTxnStep.RENAME_REPLACE) throw ProcessDeath()
                    },
                ).updateRelayAccess(seeded.pairing, "https://link.solstone.app", "token-2", null)
            }
            assertEquals(CommitMarkerStatus.IN_FLIGHT, PairingCommitMarker.parse(f.marker)?.status)

            val restarted = f.graph(
                writer = AtomicFileWriter { target, bytes ->
                    if (target == f.marker) {
                        if (corruptInsteadOfMissing) {
                            AtomicFileWriter.Default.write(target, "unparseable-marker\n".toByteArray(Charsets.UTF_8))
                        } else {
                            target.delete()
                        }
                        return@AtomicFileWriter
                    }
                    AtomicFileWriter.Default.write(target, bytes)
                },
            )
            assertIs<PairingGraphSnapshot.Uncertain>(
                restarted.currentSnapshot(),
                "unreadable marker after restore (corrupt=$corruptInsteadOfMissing) must return Uncertain, never Absent",
            )
        }
    }
}
