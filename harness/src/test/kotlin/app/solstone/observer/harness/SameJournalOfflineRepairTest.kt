// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.crypto.caSpkiFp16
import app.solstone.core.crypto.generateP256KeyPair
import app.solstone.core.crypto.jidFromCaPem
import app.solstone.core.crypto.pem
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PersistenceIssue
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.SecretProtector
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.security.KeyPair
import java.security.Signature
import javax.security.auth.x500.X500Principal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SameJournalOfflineRepairTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val protector = object : SecretProtector {
        override fun protect(plaintext: ByteArray) = plaintext
        override fun unprotect(wrapped: ByteArray) = wrapped
    }

    private fun newGraph(name: String = "g"): FilePairingGraph {
        val dir = File(temp.root, name).apply { mkdirs() }
        return FilePairingGraph(
            identityFile = File(dir, "identity.tsv"),
            credentialFile = File(dir, "credential.pem"),
            endpointFile = File(dir, "endpoint.txt"),
            commitMarkerFile = File(dir, "pairing.commit"),
            protector = protector,
        )
    }

    private data class JournalIdentity(
        val keyPair: KeyPair,
        val caPem: String,
        val caDer: ByteArray,
        val caFp: String,
        val instanceId: String,
        val directPin16: ByteArray,
        val relaySpkiPin16: ByteArray,
    )

    private fun makeJournal(cn: String, keyPair: KeyPair = generateP256KeyPair()): JournalIdentity {
        val caPem = issueCaCertPem(keyPair, cn)
        val caDer = pemToDer(caPem, "CERTIFICATE")
        return JournalIdentity(
            keyPair = keyPair,
            caPem = caPem,
            caDer = caDer,
            caFp = "sha256:" + sha256Hex(caDer),
            instanceId = jidFromCaPem(caPem),
            directPin16 = sha256(caDer).copyOf(16),
            relaySpkiPin16 = caSpkiFp16(caPem),
        )
    }

    private fun pairedHome(
        journal: JournalIdentity,
        certFp: String = "sha256:cert-old",
        instanceId: String = journal.instanceId,
        caFp: String = journal.caFp,
        state: IdentityState = IdentityState.PAIRED,
    ) = PairedHome(
        instanceId = instanceId,
        homeLabel = "journal",
        relayOrigin = "https://link.solstone.app",
        caChainFingerprint = caFp,
        clientCertFingerprint = certFp,
        observerHandle = null,
        deviceToken = "tok-old",
        expiresAt = null,
        state = state,
    )

    private fun credential(journal: JournalIdentity, tag: String = "old", caPem: String = journal.caPem) =
        ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey-$tag\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert-$tag\n-----END CERTIFICATE-----\n",
            caChainPem = listOf(caPem),
        )

    private fun FilePairingGraph.seed(
        journal: JournalIdentity,
        certFp: String = "sha256:cert-old",
        instanceId: String = journal.instanceId,
        caFp: String = journal.caFp,
        caPem: String = journal.caPem,
    ): PairingGeneration {
        val home = pairedHome(journal, certFp = certFp, instanceId = instanceId, caFp = caFp)
        assertIs<GraphMutationResult.Applied>(
            installOrReplace(home, credential(journal, tag = certFp, caPem = caPem), DirectEndpoint("10.0.0.2", 7657), true),
        )
        return PairingGeneration(home.instanceId, home.clientCertFingerprint)
    }

    private fun FilePairingGraph.replaceWith(
        journal: JournalIdentity,
        certFp: String = "sha256:cert-new",
        caPem: String = journal.caPem,
        caFp: String = journal.caFp,
        instanceId: String = journal.instanceId,
    ): PairingGeneration {
        val next = PairingGeneration(instanceId, certFp)
        holdPriorFor(next)
        val home = pairedHome(journal, certFp = certFp, instanceId = instanceId, caFp = caFp)
        assertIs<GraphMutationResult.Applied>(
            installOrReplace(home, credential(journal, tag = certFp, caPem = caPem), DirectEndpoint("10.0.0.9", 7657), true),
        )
        return next
    }

    @Test
    fun sameJournalDirectV04V05AndRelayLinksRestoreReachAndHoldPriorOnBothEntryPoints() {
        val journalA = makeJournal("journal-a")
        val links = listOf(
            "direct-v04" to directV04Link(journalA.directPin16),
            "direct-v05" to directV05Link(journalA.directPin16),
            "relay-v06" to relayV06Link(journalA.relaySpkiPin16),
        )
        for ((label, link) in links) {
            for (classified in listOf(true, false)) {
                val graph = newGraph("$label-$classified")
                val prior = graph.seed(journalA, certFp = "sha256:cert-1")
                var directCalls = 0
                var relayCalls = 0
                var commits = 0
                val f = fixture(
                    publisher = graph,
                    plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                    pairProbe = PairProbe { _, _ ->
                        directCalls += 1
                        graph.replaceWith(journalA, certFp = "sha256:cert-2")
                        HarnessPairProbeResult(true, 200, 200, "ok", "journal", "10.0.0.9", 7657, PairConnectionMode.RECONNECTING)
                    },
                    relayPairProbe = RelayPairProbe { _, _ ->
                        relayCalls += 1
                        graph.replaceWith(journalA, certFp = "sha256:cert-2")
                        HarnessPairProbeResult(true, 200, 200, "", "journal", "link.solstone.app", 443, PairConnectionMode.RECONNECTING)
                    },
                )
                f.controller.onPairingCommitted = { commits += 1 }

                if (classified) {
                    val outcome = f.controller.onScannedPairLinkClassified(link)
                    assertIs<PairAttemptOutcome.Linked>(outcome, "$label classified")
                } else {
                    val result = f.controller.onScannedPairLink(link)
                    assertEquals(200, result?.statusStatus, "$label unclassified")
                }

                val expectedDirect = if (label.startsWith("direct")) 1 else 0
                val expectedRelay = if (label.startsWith("relay")) 1 else 0
                assertEquals(expectedDirect, directCalls, label)
                assertEquals(expectedRelay, relayCalls, label)
                assertEquals(1, commits, label)
                val committed = assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).pairing
                assertEquals(PairingGeneration(journalA.instanceId, "sha256:cert-2"), committed)
                assertTrue(graph.canRestorePrior(committed), "$label must keep prior aside")
                assertEquals(prior.instanceId, committed.instanceId)
            }
        }
    }

    @Test
    fun differentJournalAndSixteenthByteMismatchBlockPreDialWithDedicatedOutcome() {
        val journalA = makeJournal("journal-a")
        val journalB = makeJournal("journal-b")
        val directLastByte = journalA.directPin16.copyOf().also { it[15] = (it[15].toInt() xor 0x01).toByte() }
        val relayLastByte = journalA.relaySpkiPin16.copyOf().also { it[15] = (it[15].toInt() xor 0x01).toByte() }

        val links = listOf(
            "diff-v04" to directV04Link(journalB.directPin16),
            "diff-v05" to directV05Link(journalB.directPin16),
            "diff-v06" to relayV06Link(journalB.relaySpkiPin16),
            "direct-byte16" to directV04Link(directLastByte),
            "relay-byte16" to relayV06Link(relayLastByte),
        )
        for ((label, link) in links) {
            val graph = newGraph(label)
            val prior = graph.seed(journalA)
            var probeCalls = 0
            val f = fixture(
                publisher = graph,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                pairProbe = PairProbe { _, _ -> probeCalls += 1; error("must not dial") },
                relayPairProbe = RelayPairProbe { _, _ -> probeCalls += 1; error("must not dial") },
            )
            assertEquals(
                PairAttemptOutcome.DifferentJournalWhileUnreachable,
                f.controller.onScannedPairLinkClassified(link),
                label,
            )
            assertNull(f.controller.onScannedPairLink(link), label)
            assertEquals(0, probeCalls, label)
            assertEquals(prior, assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).pairing)
        }
    }

    @Test
    fun reachableWorkingOrUnwellPairingStillRefusesSameJournalLinkPreDial() {
        val journalA = makeJournal("journal-a")
        val links = listOf(directV04Link(journalA.directPin16), relayV06Link(journalA.relaySpkiPin16))
        for (statusCode in listOf(200, 500)) {
            for ((idx, link) in links.withIndex()) {
                val graph = newGraph("reach-$statusCode-$idx")
                graph.seed(journalA)
                var calls = 0
                val f = fixture(
                    publisher = graph,
                    plStatusProbe = PlStatusProbe { HarnessPlStatus.Reachable(statusCode) },
                    pairProbe = PairProbe { _, _ -> calls += 1; error("must not dial") },
                    relayPairProbe = RelayPairProbe { _, _ -> calls += 1; error("must not dial") },
                )
                assertEquals(PairAttemptOutcome.ExistingPairingActive, f.controller.onScannedPairLinkClassified(link))
                assertNull(f.controller.onScannedPairLink(link))
                assertEquals(0, calls)
            }
        }
    }

    @Test
    fun answeredLegNoConfirmationOrMissingPublisherStillBlocksWithExistingPairingUnreachable() {
        val journalA = makeJournal("journal-a")
        val link = directV04Link(journalA.directPin16)

        // 1. journalAnswered == true (e.g., alert 46 on a saved leg)
        run {
            val graph = newGraph("answered")
            graph.seed(journalA)
            var calls = 0
            val f = fixture(
                publisher = graph,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("alert 46", journalAnswered = true) },
                pairProbe = PairProbe { _, _ -> calls += 1; error("must not dial") },
            )
            assertEquals(PairAttemptOutcome.ExistingPairingUnreachable, f.controller.onScannedPairLinkClassified(link))
            assertNull(f.controller.onScannedPairLink(link))
            assertEquals(0, calls)
        }

        // 2. consultsConfirmation == false (non-confirming surface)
        run {
            val graph = newGraph("no-confirm")
            graph.seed(journalA)
            var calls = 0
            val f = fixture(
                publisher = graph,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                consultsConfirmation = { false },
                pairProbe = PairProbe { _, _ -> calls += 1; error("must not dial") },
            )
            assertEquals(PairAttemptOutcome.ExistingPairingUnreachable, f.controller.onScannedPairLinkClassified(link))
            assertNull(f.controller.onScannedPairLink(link))
            assertEquals(0, calls)
        }

        // 3. publisher == null
        run {
            var calls = 0
            val f = fixture(
                publisher = null,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                pairProbe = PairProbe { _, _ -> calls += 1; error("must not dial") },
            )
            assertEquals(PairAttemptOutcome.ExistingPairingUnreachable, f.controller.onScannedPairLinkClassified(link))
            assertNull(f.controller.onScannedPairLink(link))
            assertEquals(0, calls)
        }
    }

    @Test
    fun forgedInstanceIdCorruptCaOrFingerprintMismatchFailsClosedPreDial() {
        val journalA = makeJournal("journal-a")
        val journalB = makeJournal("journal-b")
        val link = directV04Link(journalA.directPin16)

        val badCases = listOf(
            "forged-id" to { g: FilePairingGraph -> g.seed(journalA, instanceId = journalB.instanceId) },
            "corrupt-ca" to { g: FilePairingGraph ->
                g.seed(journalA, caPem = "-----BEGIN CERTIFICATE-----\nnot-valid-base64!!!\n-----END CERTIFICATE-----\n")
            },
            "fp-mismatch" to { g: FilePairingGraph -> g.seed(journalA, caFp = journalB.caFp) },
        )
        for ((name, setup) in badCases) {
            val graph = newGraph(name)
            setup(graph)
            var calls = 0
            val f = fixture(
                publisher = graph,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                pairProbe = PairProbe { _, _ -> calls += 1; error("must not dial") },
            )
            assertEquals(PairAttemptOutcome.ExistingPairingUnreachable, f.controller.onScannedPairLinkClassified(link), name)
            assertNull(f.controller.onScannedPairLink(link), name)
            assertEquals(0, calls, name)
        }
    }

    @Test
    fun postDialDifferentCaOrSameKeyResignedCaOrThrowingCaReadRollsBackAndNeverCommits() {
        val journalA = makeJournal("journal-a")
        val journalAResigned = makeJournal("journal-a-resigned", keyPair = journalA.keyPair)
        assertEquals(journalA.instanceId, journalAResigned.instanceId)
        assertFalse(journalA.caDer.contentEquals(journalAResigned.caDer))
        val journalB = makeJournal("journal-b")
        val relayLink = relayV06Link(journalA.relaySpkiPin16)

        // 1. Different full journal installed after pre-dial match
        // 2. Same instanceId / same P-256 CA keypair, but re-signed different full CA DER
        val swapCases = listOf(
            "different-journal" to journalB,
            "same-key-resigned-der" to journalAResigned,
        )
        for ((name, replacementJournal) in swapCases) {
            for (classified in listOf(true, false)) {
                val graph = newGraph("$name-$classified")
                val prior = graph.seed(journalA, certFp = "sha256:cert-prior")
                var commits = 0
                val f = fixture(
                    publisher = graph,
                    plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                    relayPairProbe = RelayPairProbe { _, _ ->
                        graph.replaceWith(replacementJournal, certFp = "sha256:cert-wrong")
                        HarnessPairProbeResult(true, 200, 200, "", "journal", "link.solstone.app", 443)
                    },
                )
                f.controller.onPairingCommitted = { commits += 1 }

                if (classified) {
                    assertEquals(
                        PairAttemptOutcome.DifferentJournalWhileUnreachable,
                        f.controller.onScannedPairLinkClassified(relayLink),
                        name,
                    )
                } else {
                    assertNull(f.controller.onScannedPairLink(relayLink), name)
                }

                assertEquals(0, commits, "$name must never call onPairingCommitted")
                assertEquals(prior, assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).pairing, name)
                assertFalse(graph.canRestorePrior(prior), "$name prior hold must be cleared after restore")
            }
        }

        // 3. Throwing pinnedCaPem on post-dial verification still triggers rollback without throwing
        for (classified in listOf(true, false)) {
            val baseGraph = newGraph("throw-ca-$classified")
            val prior = baseGraph.seed(journalA, certFp = "sha256:cert-prior")
            var failPostDialRead = false
            val throwingPublisher = object : PairingPublisher by baseGraph {
                override fun pinnedCaPem(pairing: PairingGeneration): String? {
                    if (failPostDialRead && pairing.clientCertFingerprint == "sha256:cert-bad-read") {
                        error("simulated keystore read failure")
                    }
                    return baseGraph.pinnedCaPem(pairing)
                }
            }
            var commits = 0
            val f = fixture(
                publisher = throwingPublisher,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                relayPairProbe = RelayPairProbe { _, _ ->
                    baseGraph.replaceWith(journalA, certFp = "sha256:cert-bad-read")
                    failPostDialRead = true
                    HarnessPairProbeResult(true, 200, 200, "", "journal", "link.solstone.app", 443)
                },
            )
            f.controller.onPairingCommitted = { commits += 1 }

            if (classified) {
                assertEquals(
                    PairAttemptOutcome.DifferentJournalWhileUnreachable,
                    f.controller.onScannedPairLinkClassified(relayLink),
                )
            } else {
                assertNull(f.controller.onScannedPairLink(relayLink))
            }

            assertEquals(0, commits)
            assertEquals(prior, assertIs<PairingGraphSnapshot.Committed>(baseGraph.currentSnapshot()).pairing)
        }
    }

    @Test
    fun postDialMismatchWithFailedRestoreReturnsOtherFailureNotNothingChanged() {
        val journalA = makeJournal("journal-a")
        val journalB = makeJournal("journal-b")
        val relayLink = relayV06Link(journalA.relaySpkiPin16)

        for (classified in listOf(true, false)) {
            val baseGraph = newGraph("restore-fail-$classified")
            baseGraph.seed(journalA, certFp = "sha256:cert-prior")
            val failingRestorePublisher = object : PairingPublisher by baseGraph {
                override fun restorePrior(current: PairingGeneration): GraphMutationResult =
                    GraphMutationResult.PersistenceFailed(IOException("keystore locked"))
            }
            var commits = 0
            val f = fixture(
                publisher = failingRestorePublisher,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                relayPairProbe = RelayPairProbe { _, _ ->
                    baseGraph.replaceWith(journalB, certFp = "sha256:cert-b")
                    HarnessPairProbeResult(true, 200, 200, "", "journal", "link.solstone.app", 443)
                },
            )
            f.controller.onPairingCommitted = { commits += 1 }

            if (classified) {
                val outcome = f.controller.onScannedPairLinkClassified(relayLink)
                val other = assertIs<PairAttemptOutcome.OtherFailure>(outcome)
                assertEquals("RestorePriorFailed", other.exceptionType)
            } else {
                assertNull(f.controller.onScannedPairLink(relayLink))
            }
            assertEquals(0, commits)
        }
    }

    @Test
    fun postDialAbsentOrUncertainSnapshotReturnsOtherFailureNotNothingChanged() {
        val journalA = makeJournal("journal-a")
        val relayLink = relayV06Link(journalA.relaySpkiPin16)
        val brokenSnapshots = listOf(
            "absent" to PairingGraphSnapshot.Absent(sequenceNumber = 99L),
            "uncertain" to PairingGraphSnapshot.Uncertain(
                sequenceNumber = 99L,
                reason = PersistenceIssue.DURABILITY_UNCERTAIN,
            ),
        )

        for ((label, brokenSnapshot) in brokenSnapshots) {
            for (classified in listOf(true, false)) {
                val baseGraph = newGraph("broken-snap-$label-$classified")
                baseGraph.seed(journalA, certFp = "sha256:cert-prior")
                var postDialBroken = false
                val unstablePublisher = object : PairingPublisher by baseGraph {
                    override fun currentSnapshot(): PairingGraphSnapshot =
                        if (postDialBroken) brokenSnapshot else baseGraph.currentSnapshot()
                }
                var commits = 0
                val f = fixture(
                    publisher = unstablePublisher,
                    plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                    relayPairProbe = RelayPairProbe { _, _ ->
                        postDialBroken = true
                        HarnessPairProbeResult(true, 200, 200, "", "journal", "link.solstone.app", 443)
                    },
                )
                f.controller.onPairingCommitted = { commits += 1 }

                if (classified) {
                    val outcome = f.controller.onScannedPairLinkClassified(relayLink)
                    val other = assertIs<PairAttemptOutcome.OtherFailure>(outcome)
                    assertEquals("RestorePriorFailed", other.exceptionType)
                } else {
                    assertNull(f.controller.onScannedPairLink(relayLink))
                }
                assertEquals(0, commits)
            }
        }
    }

    @Test
    fun postDialHttpFailureOrIoExceptionPreservesRealOutcomeAndRestoresPrior() {
        val journalA = makeJournal("journal-a")
        val link = directV04Link(journalA.directPin16)

        // 1. Probe returns 200/503 after installing same journal -> restores prior and returns Linked(200, 503)
        run {
            val graph = newGraph("probe-503")
            val prior = graph.seed(journalA, certFp = "sha256:cert-prior")
            var commits = 0
            val f = fixture(
                publisher = graph,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                pairProbe = PairProbe { _, _ ->
                    graph.replaceWith(journalA, certFp = "sha256:cert-2")
                    HarnessPairProbeResult(true, 200, 503, "busy", "journal", "10.0.0.9", 7657)
                },
            )
            f.controller.onPairingCommitted = { commits += 1 }

            val outcome = f.controller.onScannedPairLinkClassified(link)
            val linked = assertIs<PairAttemptOutcome.Linked>(outcome)
            assertEquals(503, linked.result.statusStatus)
            assertEquals(0, commits)
            assertEquals(prior, assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).pairing)
            assertFalse(graph.canRestorePrior(prior))
        }

        // 2. Probe throws IOException after installing -> restores prior and returns NetworkUnavailable
        run {
            val graph = newGraph("probe-io")
            val prior = graph.seed(journalA, certFp = "sha256:cert-prior")
            var commits = 0
            val f = fixture(
                publisher = graph,
                plStatusProbe = PlStatusProbe { HarnessPlStatus.PairedButUnreachable("offline") },
                pairProbe = PairProbe { _, _ ->
                    graph.replaceWith(journalA, certFp = "sha256:cert-2")
                    throw IOException("failed", ConnectException("refused"))
                },
            )
            f.controller.onPairingCommitted = { commits += 1 }

            val outcome = f.controller.onScannedPairLinkClassified(link)
            assertIs<PairAttemptOutcome.NetworkUnavailable>(outcome)
            assertEquals(0, commits)
            assertEquals(prior, assertIs<PairingGraphSnapshot.Committed>(graph.currentSnapshot()).pairing)
            assertFalse(graph.canRestorePrior(prior))
        }
    }

    private fun directV04Link(caPin16: ByteArray): String {
        val bytes = ByteArray(40)
        bytes[0] = 0x04
        bytes[1] = 0x01 // IPv4
        bytes[2] = 10; bytes[3] = 0; bytes[4] = 0; bytes[5] = 9
        bytes[6] = (7657 shr 8).toByte(); bytes[7] = (7657 and 0xff).toByte()
        for (i in 8 until 24) bytes[i] = (i - 7).toByte()
        caPin16.copyInto(bytes, 24)
        return "https://go.solstone.app/p#${encodeCrockford(bytes)}"
    }

    private fun directV05Link(caPin16: ByteArray): String {
        val bytes = ByteArray(37 + 4 * 2)
        bytes[0] = 0x05
        bytes[1] = 0x01 // IPv4
        bytes[2] = 0x02 // 2 candidates
        bytes[3] = (7657 shr 8).toByte(); bytes[4] = (7657 and 0xff).toByte()
        bytes[5] = 10; bytes[6] = 0; bytes[7] = 0; bytes[8] = 9
        bytes[9] = 10; bytes[10] = 0; bytes[11] = 0; bytes[12] = 10
        for (i in 13 until 29) bytes[i] = (i - 12).toByte()
        caPin16.copyInto(bytes, 29)
        return "https://go.solstone.app/p#${encodeCrockford(bytes)}"
    }

    private fun relayV06Link(spkiPin16: ByteArray): String {
        val bytes = ByteArray(27)
        bytes[0] = 0x06
        for (i in 1 until 9) bytes[i] = i.toByte()
        bytes[9] = 0x01
        spkiPin16.copyInto(bytes, 10)
        bytes[26] = 0x00 // default well-known relay origin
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

    private fun issueCaCertPem(caKeyPair: KeyPair, cn: String): String {
        val ecdsaOid = byteArrayOf(0x06, 0x08, 0x2a, 0x86.toByte(), 0x48, 0xce.toByte(), 0x3d, 0x04, 0x03, 0x02)
        val tbs = der(
            0x30,
            concat(
                der(0xa0, der(0x02, byteArrayOf(0x02))),
                der(0x02, byteArrayOf(0x01)),
                der(0x30, ecdsaOid),
                X500Principal("CN=$cn").encoded,
                der(0x30, concat(der(0x17, "260101000000Z".toByteArray()), der(0x17, "360101000000Z".toByteArray()))),
                X500Principal("CN=$cn").encoded,
                caKeyPair.public.encoded,
                der(
                    0xa3,
                    der(
                        0x30,
                        der(
                            0x30,
                            concat(
                                byteArrayOf(0x06, 0x03, 0x55, 0x1d, 0x13),
                                der(0x01, byteArrayOf(0xff.toByte())),
                                der(0x04, der(0x30, der(0x01, byteArrayOf(0xff.toByte())))),
                            ),
                        ),
                    ),
                ),
            ),
        )
        val sig = Signature.getInstance("SHA256withECDSA").apply {
            initSign(caKeyPair.private)
            update(tbs)
        }.sign()
        val certDer = der(0x30, concat(tbs, der(0x30, ecdsaOid), der(0x03, concat(byteArrayOf(0x00), sig))))
        return pem("CERTIFICATE", certDer)
    }

    private fun der(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            else -> { out.write(0x82); out.write(len shr 8); out.write(len and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }
}
