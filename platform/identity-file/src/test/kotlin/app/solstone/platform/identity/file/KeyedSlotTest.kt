// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.crypto.hex
import app.solstone.core.crypto.sha256
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.openAddressRefreshingClient
import app.solstone.core.rust.PhoneRust
import java.io.Closeable
import java.io.IOException
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.READ
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.*

class KeyedSlotTest {
    private val root = Files.createTempDirectory("slot").toFile()
    private val target = File(root, "spl2.sealed")
    private val protector = TestProtector()
    private val disk = TestPublication()
    private fun open() = KeyedSlot(root, protector, disk)
    private val slot = open()

    @AfterTest fun clean() { root.deleteRecursively() }

    private class TestProtector : SecretProtector {
        val key = KeyGenerator.getInstance("AES").generateKey()
        var lastPlain = byteArrayOf()
        var unprotects = 0
        var failUnprotect = false
        var onUnprotect: (() -> Unit)? = null
        override fun protect(plaintext: ByteArray): ByteArray {
            lastPlain = plaintext
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return cipher.iv + cipher.doFinal(plaintext)
        }

        override fun unprotect(wrapped: ByteArray): ByteArray {
            unprotects++
            onUnprotect?.invoke()
            check(!failUnprotect)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped, 0, 12))
            return cipher.doFinal(wrapped, 12, wrapped.size - 12).also { lastPlain = it }
        }
    }

    private class TestPublication : Publication {
        var fail = ""
        var replaced = false
        var dirSyncs = 0
        var onSync: (() -> Unit)? = null
        override fun sync(output: FileOutputStream) {
            check(fail != "file")
            output.fd.sync()
        }
        override fun replace(from: File, to: File) {
            check(fail != "replace")
            Files.move(from.toPath(), to.toPath(), ATOMIC_MOVE)
            replaced = true
        }
        override fun syncDirectory(dir: File) {
            dirSyncs++
            onSync?.invoke()
            check(fail != "directory" || !replaced)
            FileChannel.open(dir.toPath(), READ).use { it.force(true) }
            replaced = false
        }
    }

    private fun generation(hosted: Boolean = false): KeyedMaterial {
        val leaf = byteArrayOf(4, 5, 6)
        return KeyedMaterial(
            PublicIdentity("ba0305ce-1729-8fe9-8f35-9129d3342be6", byteArrayOf(1), leaf, byteArrayOf(2), sha256(leaf)),
            ByteArray(16) { 42 }, ByteArray(64) { 77 }, ByteArray(32) { 11 },
            if (hosted) emptyList() else listOf("192.168.0.1", "10.1.1.1"),
            if (hosted) 0 else 7657,
            if (hosted) "https://link.solstone.app" else "",
            if (hosted) ByteArray(20) { 33 } else byteArrayOf(),
        )
    }

    private fun reach(phase: Phase, targetSlot: KeyedSlot = slot): KeyedSnapshot {
        val empty = targetSlot.current()
        if (phase == Phase.Vacant) return empty
        val stored = targetSlot.stage(empty, generation())
        if (phase == Phase.Unconfirmed) return stored
        val approved = targetSlot.change(stored, KeyedChange.Approve)
        if (phase == Phase.Approved) return approved
        return targetSlot.change(approved, KeyedChange.TrafficOk)
    }

    private val legacy = File(root, "pl")
    private fun graph() = FilePairingGraph(
        File(legacy, "identity.tsv"), File(legacy, "credential.pem"), File(legacy, "endpoint.txt"),
        File(legacy, "pairing.commit"), protector, boundary = PairingBoundary(open()),
    )

    private fun FilePairingGraph.install() = installOrReplace(
        PairedHome(
            instanceId = "home", homeLabel = "home", relayOrigin = "https://link.solstone.app",
            caChainFingerprint = "sha256:ca", clientCertFingerprint = "sha256:client",
            observerHandle = "obs", deviceToken = "token", expiresAt = null, state = IdentityState.PAIRED,
        ),
        ClientCredential(
            privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey-1\n-----END PRIVATE KEY-----\n",
            clientCertPem = "-----BEGIN CERTIFICATE-----\ncert-1\n-----END CERTIFICATE-----\n",
            caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca-1\n-----END CERTIFICATE-----\n"),
        ), DirectEndpoint("10.0.0.1", 7657), true,
    )

    @Test fun freshInstallDoesNotTouchSlotAndBothCeremoniesExcludeEachOther() {
        val graph = graph()
        val one = graph.reserveLegacy()
        val two = graph.reserveLegacy()
        one.close()
        one.close()
        assertFailsWith<SlotUnavailable> { graph.reserveKeyed() }
        two.close()
        graph.reserveKeyed().use {
            assertFailsWith<SlotUnavailable> { graph.reserveKeyed() }
            assertFailsWith<IOException> { graph.reserveLegacy() }
            assertIs<GraphMutationResult.Conflict>(graph.install())
            assertIs<GraphMutationResult.Conflict>(graph.forget())
        }
        assertFalse(target.exists())
        assertFalse(File(root, "spl2.lock").exists())
        graph.reserveLegacy().close()
        assertIs<GraphMutationResult.Applied>(graph.install())
        assertFailsWith<SlotUnavailable> { graph.reserveKeyed() }
        assertNotNull(graph.legacyCredential.load())
    }

    @Test fun allSealedPhasesBlockLegacyUntilRevokedOwnerCloses() {
        var snapshot = reach(Phase.Unconfirmed)
        for (change in listOf(KeyedChange.Approve, KeyedChange.TrafficOk, KeyedChange.Revoked)) {
            val graph = graph()
            assertIs<PairingGraphSnapshot.Absent>(graph.currentSnapshot())
            assertFailsWith<IOException> { graph.reserveLegacy() }
            assertIs<GraphMutationResult.Conflict>(graph.install())
            assertIs<GraphMutationResult.Conflict>(graph.forget())
            graph.reserveKeyed().use {
                snapshot = slot.change(snapshot, change)
                assertFailsWith<IOException> { graph.reserveLegacy() }
            }
        }
        assertEquals(Phase.Vacant, snapshot.phase)
        graph().reserveLegacy().close()
    }

    @Test fun unreadableAndMixedStartupsKeepAllEvidenceAndHideLegacyReaders() {
        assertIs<GraphMutationResult.Applied>(graph().install())
        reach(Phase.Confirmed)
        for (name in listOf("credential.pem.prior", "endpoint.txt.bak")) File(legacy, name).writeText("keep")
        fun evidence() = legacy.listFiles()!!.associate { it.name to it.readBytes().toList() }
        val before = evidence()
        repeat(2) {
            if (it == 1) target.writeBytes(byteArrayOf(1))
            val graph = graph()
            assertIs<PairingGraphSnapshot.Uncertain>(graph.currentSnapshot())
            assertNull(graph.acquireRelayLease())
            assertNull(graph.acquireDirectLease())
            assertTrue(graph.acquireDirectLeases().isEmpty())
            assertNull(graph.legacyIdentity.load())
            assertNull(graph.legacyCredential.load())
            assertIs<StoreInspectResult.Unreadable>(graph.legacyCredential.inspect())
            assertTrue(graph.legacyEndpoints.loadAll().isEmpty())
            assertFailsWith<IOException> { graph.legacyIdentity.clear() }
            assertFailsWith<IOException> { graph.reserveLegacy() }
            assertFailsWith<SlotUnavailable> { graph.reserveKeyed() }
            assertIs<GraphMutationResult.Conflict>(graph.forget())
            assertEquals(before, evidence())
        }
    }

    @Test fun interruptedWriteWithAbsentMarkerPreservesStagedCredentialAndBlocksKeyedSetup() {
        val graph = graph()
        assertIs<GraphMutationResult.Applied>(graph.install())
        val wrapped = File(legacy, "credential.pem").readBytes()
        assertIs<GraphMutationResult.Cleared>(graph.forget())
        val staged = Files.createTempFile(legacy.toPath(), "sec", ".tmp").toFile()
        staged.writeBytes(wrapped)
        val restarted = graph()
        assertIs<PairingGraphSnapshot.Absent>(restarted.currentSnapshot())
        assertFailsWith<SlotUnavailable> { restarted.reserveKeyed() }
        assertContentEquals(wrapped, staged.readBytes())
        restarted.reserveLegacy().close()
    }

    @Test fun forgottenGenerationCannotOpenAndAlreadyOpenRefreshMustDrain() {
        val graph = graph()
        assertIs<GraphMutationResult.Applied>(graph.install())
        val pairing = (graph.currentSnapshot() as PairingGraphSnapshot.Committed).pairing
        assertFailsWith<IOException> {
            openAddressRefreshingClient(graph, pairing) { throw IOException("open failed") }
        }
        val client = openAddressRefreshingClient(graph, pairing) {
            object : PlHttpClient {
                override fun request(method: String, path: String, headers: Map<String, String>,
                    body: ByteArray?, maxResponseBytes: Int) = HttpResponse(404, emptyMap(), byteArrayOf())
            }
        }
        assertIs<GraphMutationResult.Cleared>(graph.forget())
        assertFailsWith<IOException> { openAddressRefreshingClient(graph, pairing) { fail("stale dial") } }
        assertFailsWith<SlotUnavailable> { graph.reserveKeyed() }
        (client as Closeable).close()
        client.close()
        graph.reserveKeyed().close()
        for (name in listOf("identity.tsv", "credential.pem.prior", "endpoint.txt.bak", "pairing.commit.prior")) {
            val residue = File(legacy, name)
            residue.writeText("keep")
            assertFailsWith<SlotUnavailable> { graph.reserveKeyed() }
            assertTrue(residue.delete())
        }
    }

    // The default hosted route, with a synthetic all-zero window and secret.
    private fun invite() = ("1" + "0".repeat(79)).encodeToByteArray()

    private inner class Transport : SetupTransport {
        var issues = 0
        var opens = 0
        var closes = 0
        var afterIssue = {}
        var afterHandoff = {}
        var revokeOnClose = false
        var admit = false
        var revoke = false
        var broken = false

        override fun comparison(expected: KeyedSnapshot): ByteArray {
            check(expected.phase == Phase.Unconfirmed)
            if (broken) return """{"ok":true,"value":{}}""".encodeToByteArray()
            val jid = checkNotNull(expected.identity).jid
            return PhoneRust.splDeriveMark("""{"jid":"$jid"}""".encodeToByteArray())
        }

        override fun enroll(
            vacancy: KeyedSnapshot, link: ByteArray, label: String, cancelled: () -> Boolean,
        ): KeyedSnapshot? {
            assertContentEquals(invite(), link)
            issues++
            enrollOnce(slot, vacancy, cancelled) { save ->
                if (runCatching { save.save(stageBytes()) }.getOrDefault(false)) 1 else 0
            }
            afterIssue()
            return null
        }

        override fun connect(expected: KeyedSnapshot, revoked: () -> Unit, cancelled: () -> Boolean): Admitted? {
            opens++
            val guard = RevisionGuard(slot, expected, cancelled, revoked)
            if (revoke) {
                check(guard.guard(2))
                return null
            }
            if (!admit) return null
            val success = runCatching { guard.guard(1) }.getOrDefault(false)
            guard.checkStorage()
            check(success && guard.handoff())
            afterHandoff()
            return object : Admitted {
                override val handle = 1L
                override fun current() = guard.handoff()
                override fun isIntact() = guard.isIntact()
                override fun close() {
                    closes++
                    if (revokeOnClose) check(guard.guard(2))
                }
            }
        }
    }

    @Test fun workersLeavePendingQuestionsAndInterruptedCreationAlone() {
        val transport = Transport()
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        assertSame(KeyedSetup.Empty, setup.rejoin(null) { false })
        assertFalse(target.exists())
        File(root, "spl2.lock").createNewFile()
        val reopened = KeyedSetup(open(), graph()::reserveKeyed, transport)
        assertSame(KeyedSetup.Unavailable, reopened.rejoin(null) { false })
        assertFalse(target.exists())
        reach(Phase.Unconfirmed)
        val compare = assertIs<KeyedSetup.Compare>(reopened.resume())
        assertSame(KeyedSetup.Stale, reopened.rejoin(null) { false })
        assertEquals(0, transport.opens)
        val pending = assertIs<KeyedSetup.Pending>(reopened.answer(compare, true) { false })
        assertSame(KeyedSetup.Stale, reopened.rejoin(null) { false })
        assertEquals(1, transport.opens)
        assertSame(KeyedSetup.Empty, reopened.abandon(pending) { false })
    }

    @Test fun workerCannotRejoinUntilPreparationSucceedsForTheConfirmedPairing() {
        val transport = Transport().also { it.admit = true }
        var allow = false
        val prepared = mutableListOf<app.solstone.core.identity.PairingGeneration>()
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport) { pairing ->
            prepared.add(pairing)
            allow
        }
        val saved = reach(Phase.Confirmed)
        assertSame(KeyedSetup.Unavailable, setup.rejoin(null) { false })
        assertEquals(0, transport.opens)
        assertEquals(saved.revision, slot.current().revision)
        allow = true
        val owner = assertIs<KeyedSetup.Connected>(setup.rejoin(null) { false })
        owner.use {
            assertEquals(1, transport.opens)
            assertEquals(listOf(it.pairing, it.pairing), prepared)
        }
    }

    @Test fun rejoinBindsThePairingAndKeepsRemovalThroughDestruction() {
        val transport = Transport().also { it.admit = true }
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        val confirmed = reach(Phase.Confirmed)
        val first = assertIs<KeyedSetup.Connected>(setup.rejoin(null) { false })
        assertTrue(setup.issued(first))
        assertFalse(graph().keyedSetup.issued(first))
        first.close()
        assertSame(KeyedSetup.Stale, setup.rejoin(first.pairing.copy(instanceId = "other")) { false })
        assertEquals(1, transport.opens)
        val second = assertIs<KeyedSetup.Connected>(setup.rejoin(first.pairing) { false })
        assertEquals(confirmed.revision, slot.current().revision)
        transport.revokeOnClose = true
        second.handoff { it }.close()
        assertTrue(second.removed)
        assertFalse(first.removed)
        assertEquals(Phase.Vacant, slot.current().phase)
    }

    @Test fun failedTransferDrainsRemovalAndReportsItOnlyOnce() {
        val transport = Transport().also { it.admit = true }
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        reach(Phase.Confirmed)
        val first = assertIs<KeyedSetup.Connected>(setup.rejoin(null) { false })
        assertFailsWith<IllegalStateException> { first.handoff { error("wrapper failed") } }
        assertFalse(first.removed)
        assertEquals(1, transport.closes)
        val second = assertIs<KeyedSetup.Connected>(setup.rejoin(first.pairing) { false })
        transport.revokeOnClose = true
        assertFailsWith<KeyedSetup.RemovedDuringTransfer> { second.handoff { error("wrapper failed") } }
        assertTrue(second.removed)
        assertEquals(Phase.Vacant, slot.current().phase)
        val retry = assertFailsWith<IOException> { second.handoff { it } }
        assertFalse(retry is KeyedSetup.RemovedDuringTransfer)
        assertEquals(2, transport.closes)
    }

    @Test fun callbackStorageFailuresSurviveNativeRefusalAndReadablePrior() {
        val transport = Transport()
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        val vacant = slot.current()
        disk.fail = "file"
        assertSame(KeyedSetup.Unavailable, setup.submit(invite(), "phone") { false })
        assertEquals(vacant.revision, slot.current().revision)
        disk.fail = ""
        val approved = reach(Phase.Approved)
        val pending = assertIs<KeyedSetup.Pending>(setup.resume())
        transport.admit = true
        disk.fail = "replace"
        assertSame(KeyedSetup.Unavailable, setup.retry(pending) { false })
        assertEquals(approved.revision, slot.current().revision)
        assertSame(KeyedSetup.Stale, setup.abandon(pending) { false })
    }

    @Test fun lockOnlyFirstCreationRecoversExclusivelyAndCorruptSlotNeverResets() {
        val graph = graph()
        val setup = graph.keyedSetup
        assertSame(KeyedSetup.Empty, setup.resume())
        assertFalse(target.exists())
        val invalid = "bad".encodeToByteArray()
        assertSame(KeyedSetup.Invalid, setup.submit(invalid, "phone") { false })
        assertTrue(invalid.all { it == 0.toByte() })
        assertFalse(target.exists())
        graph.reserveLegacy().use {
            assertSame(KeyedSetup.Unavailable, setup.submit(invite(), "phone") { false })
        }
        assertTrue(File(root, "spl2.lock").createNewFile())
        val afterLock = graph()
        assertFailsWith<IOException> { afterLock.reserveLegacy() }
        assertSame(KeyedSetup.Empty, afterLock.keyedSetup.resume())
        afterLock.reserveLegacy().close()
        target.writeBytes(byteArrayOf(1))
        assertSame(KeyedSetup.Unavailable, graph().keyedSetup.resume())
        assertContentEquals(byteArrayOf(1), target.readBytes())
    }

    @Test fun stagedAttemptResumesWithoutIssuanceOrApprovalAndRejectsStaleAnswers() {
        val transport = Transport()
        val graph = graph()
        val setup = KeyedSetup(slot, graph::reserveKeyed, transport)
        val concurrent = invite()
        transport.afterIssue = {
            assertSame(KeyedSetup.Busy, setup.submit(concurrent, "phone") { false })
            throw IOException("lost response")
        }
        val original = invite()
        val first = assertIs<KeyedSetup.Compare>(setup.submit(original, "phone") { false })
        assertTrue(original.all { it.toInt() == 0 } && concurrent.all { it.toInt() == 0 })
        assertEquals(1, transport.issues)
        val second = assertIs<KeyedSetup.Compare>(setup.submit(invite(), "phone") { false })
        assertEquals(1, transport.issues)
        assertEquals(first.mark, second.mark)
        assertSame(KeyedSetup.Stale, setup.answer(first, true) { false })
        setup.dismiss(second)
        assertSame(KeyedSetup.Stale, setup.answer(second, true) { false })
        transport.broken = true
        val held = slot.current()
        assertSame(KeyedSetup.UnreadableMark, setup.resume())
        assertEquals(held.revision, slot.current().revision)
        assertEquals(Phase.Unconfirmed, slot.current().phase)
        transport.broken = false
        val resumed = KeyedSetup(open(), graph::reserveKeyed, transport)
        val previous = assertIs<KeyedSetup.Compare>(resumed.resume())
        slot.change(slot.current(), KeyedChange.Abandon)
        reach(Phase.Unconfirmed)
        assertSame(KeyedSetup.Stale, resumed.answer(previous, true) { false })
        val current = assertIs<KeyedSetup.Compare>(resumed.resume())
        assertSame(KeyedSetup.Mismatch, resumed.answer(current, false) { false })
        assertEquals(0, transport.opens)
        assertSame(KeyedSetup.Empty, resumed.resume())
    }

    @Test fun approvalIsNotAdmissionAndOnlyCurrentUnfinishedAttemptCanBeAbandoned() {
        val transport = Transport()
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        reach(Phase.Unconfirmed)
        val question = assertIs<KeyedSetup.Compare>(setup.resume())
        val pending = assertIs<KeyedSetup.Pending>(setup.answer(question, true) { false })
        assertSame(KeyedSetup.Stale, setup.answer(question, true) { false })
        assertEquals(Phase.Approved, slot.current().phase)
        val retry = assertIs<KeyedSetup.Pending>(setup.retry(pending) { false })
        assertSame(KeyedSetup.Stale, setup.abandon(pending) { false })
        assertSame(KeyedSetup.Stale, setup.abandon(retry) { true })
        assertEquals(Phase.Approved, slot.current().phase)
        assertSame(KeyedSetup.Empty, setup.abandon(retry) { false })
        assertSame(KeyedSetup.Empty, setup.resume())
        assertEquals(2, transport.opens)
    }

    @Test fun cancelAfterHandoffClosesOnceAndOnlyVerifiedRemovalReportsRevocation() {
        val transport = Transport()
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        reach(Phase.Approved)
        var cancelled = false
        transport.admit = true
        transport.afterHandoff = { cancelled = true }
        val pending = assertIs<KeyedSetup.Pending>(setup.resume())
        val offline = assertIs<KeyedSetup.Offline>(setup.retry(pending) { cancelled })
        assertEquals(1, transport.closes)
        assertSame(KeyedSetup.Stale, setup.abandon(pending) { false })
        assertEquals(Phase.Confirmed, slot.current().phase)
        transport.admit = false
        val retained = assertIs<KeyedSetup.Offline>(setup.retry(offline) { false })
        transport.admit = true
        assertIs<KeyedSetup.Connected>(setup.retry(retained) { false }).close()
        assertEquals(2, transport.closes)
        transport.revoke = true
        assertSame(KeyedSetup.Revoked, setup.retry(assertIs<KeyedSetup.Offline>(setup.resume())) { false })
        assertSame(KeyedSetup.Empty, setup.resume())
    }

    private fun stageBytes() = generation().use { KeyedRecord.encode(Phase.Unconfirmed, it) }

    @Test fun lostCommitResponsePreservesOnlyTheGuardedUnconfirmedStage() {
        val raw = stageBytes()
        val pending = assertNotNull(enrollOnce(slot, slot.current(), { false }) {
            assertTrue(it.save(raw))
            assertFalse(it.save(stageBytes()))
            1
        })
        assertTrue(raw.all { it.toInt() == 0 })
        assertEquals(Phase.Unconfirmed, pending.phase)
        assertEquals(pending.revision, open().current().revision)
        assertFailsWith<SlotUnavailable> { slot.withProof(pending) { fail("premature proof") } }
        assertFalse(RevisionGuard(slot, pending, null).guard(1))
    }

    @Test fun cancellationBeforeCommitAbandonsButLateCancellationPreserves() {
        for (result in listOf(0, 2)) {
            var cancel = false
            assertNull(enrollOnce(slot, slot.current(), { cancel }) {
                assertTrue(it.save(stageBytes()))
                cancel = true
                result
            })
            assertEquals(if (result == 0) Phase.Vacant else Phase.Unconfirmed, open().current().phase)
        }
    }

    @Test fun failedSyncAfterRenameAbandonsOnlyTheAttemptedRevision() {
        val vacant = slot.current()
        assertFailsWith<SlotUnavailable> {
            enrollOnce(slot, vacant, { false }) {
                disk.fail = "directory"
                assertFailsWith<SlotUnavailable> { it.save(stageBytes()) }
                disk.fail = ""
                0
            }
        }
        assertEquals(Phase.Vacant, open().current().phase)
        val attempt = StageAttempt()
        val previous = slot.stage(slot.current(), generation(), attempt)
        val next = slot.stage(slot.change(previous, KeyedChange.Abandon), generation())
        slot.abandonStage(attempt)
        assertEquals(next.revision, open().current().revision)
    }

    @Test fun freshProofAndConfirmationFollowTheRevisionAndRevokeIgnoresCancellation() {
        for (hosted in listOf(false, true)) {
            val first = slot.stage(slot.current(), generation(hosted))
            val approved = slot.change(first, KeyedChange.Approve)
            var cancelled = false
            val owner = RevisionGuard(slot, approved) { cancelled }
            val copy = ByteArray(256)
            val size = owner.proof(copy)
            assertContentEquals(ByteArray(16) { 42 }, copy.sliceArray(0..15))
            assertContentEquals(ByteArray(32) { 11 }, copy.sliceArray(16..47))
            if (hosted) {
                assertEquals(0, copy[48].toInt())
                assertEquals(0, copy[49].toInt())
                val originLen = ((copy[86].toInt() and 0xff) shl 8) or (copy[87].toInt() and 0xff)
                assertEquals("https://link.solstone.app".length, originLen)
                assertEquals("https://link.solstone.app", copy.decodeToString(88, 88 + originLen))
                assertEquals(88 + originLen + 20, size)
            } else {
                assertEquals(7657, ((copy[48].toInt() and 0xff) shl 8) or (copy[49].toInt() and 0xff))
                assertEquals("192.168.0.1,10.1.1.1", copy.decodeToString(50, size))
            }
            assertEquals(0, owner.proof(ByteArray(size - 1)))
            assertTrue(owner.guard(1))
            val confirmed = open().current()
            assertNotEquals(approved.revision, confirmed.revision)
            assertTrue(owner.guard(1))
            assertEquals(confirmed.revision, slot.current().revision)
            assertEquals(size, owner.proof(copy))
            cancelled = true
            assertFalse(owner.handoff())
            assertTrue(owner.guard(2))
            assertFalse(owner.guard(0))
            assertEquals(Phase.Vacant, slot.current().phase)
        }
    }

    @Test fun cancellationDuringLastDiskReadPreventsHandoff() {
        val confirmed = reach(Phase.Confirmed)
        val warm = RevisionGuard(slot, confirmed, null)
        val syncsBefore = disk.dirSyncs
        val unprotectsBefore = protector.unprotects
        assertTrue(warm.handoff())
        assertEquals(syncsBefore, disk.dirSyncs)
        assertEquals(unprotectsBefore, protector.unprotects)

        var cancelled = false
        val owner = RevisionGuard(open(), confirmed) { cancelled }
        protector.onUnprotect = { cancelled = true }
        try {
            assertFalse(owner.handoff())
        } finally {
            protector.onUnprotect = null
        }
        assertTrue(cancelled)
        assertFalse(owner.guard(0))
        assertTrue(slot.current().let { it.phase == Phase.Confirmed && it.revision == confirmed.revision })
    }

    @Test fun failedOrMissingDestroyReceiptNeverReleasesTheLease() {
        assertFalse(KeyedBinding.destroyed(PhoneRust.splSessionDestroy(0)))
        assertFalse(KeyedBinding.destroyed("""{"ok":false}""".encodeToByteArray()))
        assertFalse(KeyedBinding.destroyed(byteArrayOf()))
        assertTrue(KeyedBinding.destroyed("""{"ok":true,"value":{"destroyed":true}}""".encodeToByteArray()))
    }

    @Test fun staleRevokeDoesNotRemoveASuccessor() {
        val confirmed = reach(Phase.Confirmed)
        val owner = RevisionGuard(slot, confirmed, null)
        slot.change(confirmed, KeyedChange.Revoked)
        val replacement = reach(Phase.Approved)
        assertEquals(0, owner.proof(ByteArray(100)))
        assertFalse(owner.guard(1))
        assertFailsWith<SlotUnavailable> { owner.guard(2) }
        assertEquals(replacement.revision, slot.current().revision)
    }

    @Test fun nativeBindingsRefuseBadInputAndLeaveLegacyCallable() {
        val binding = KeyedBinding(slot) { java.io.Closeable {} }
        val bytes = "bad".encodeToByteArray()
        assertTrue(PhoneRust.spl2Invite(bytes).decodeToString().contains("\"ok\":false"))
        assertTrue(bytes.all { it.toInt() == 0 })
        val link = "bad".encodeToByteArray()
        val vacant = slot.current()
        assertNull(binding.enroll(vacant, link, "phone") {
            assertNull(KeyedBinding(open()) { java.io.Closeable {} }.enroll(vacant, byteArrayOf(1), "phone") { fail("duplicate lease") })
            false
        })
        assertTrue(link.all { it.toInt() == 0 })
        val record = reach(Phase.Unconfirmed)
        assertTrue(binding.comparison(record).decodeToString().contains("\"ok\":false"))
        assertNull(binding.connect(record) { false })
        assertEquals(0L, PhoneRust.spl2Open(RevisionGuard(slot, record, null)))
        val request = """{"jid":"ba0305ce-1729-8fe9-8f35-9129d3342be6"}""".encodeToByteArray()
        assertTrue(PhoneRust.splDeriveMark(request).decodeToString().contains("\"ok\":true"))
    }

    @Test fun nativeOpenReadsProofOnceAndDecodesPackedDirectRoute() {
        val accepted = java.util.concurrent.atomic.AtomicBoolean()
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5_000
            val listener = Thread {
                runCatching { server.accept().use { accepted.set(true) } }
            }.apply { isDaemon = true; start() }
            val leaf = byteArrayOf(4, 5, 6)
            val material = KeyedMaterial(
                PublicIdentity("ba0305ce-1729-8fe9-8f35-9129d3342be6", byteArrayOf(1), leaf, byteArrayOf(2), sha256(leaf)),
                ByteArray(16) { 42 }, ByteArray(64) { 77 }, ByteArray(32) { 11 },
                listOf("127.0.0.1"), server.localPort, "", byteArrayOf(),
            )
            val confirmed = slot.change(slot.change(slot.stage(slot.current(), material), KeyedChange.Approve), KeyedChange.TrafficOk)
            val before = protector.unprotects
            assertEquals(0L, PhoneRust.spl2Open(RevisionGuard(slot, confirmed, null)))
            listener.join(5_000)
            assertTrue(accepted.get())
            assertEquals(before + 1, protector.unprotects)
        }
    }

    @Test fun forgetRequiresTheSameDisplayedConfirmationAndNeverDials() {
        reach(Phase.Confirmed)
        val transport = Transport()
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        val old = assertIs<KeyedSetup.Offline>(setup.resume())
        val view = assertIs<KeyedSetup.Offline>(setup.resume())
        assertSame(KeyedSetup.Stale, setup.forget(old))
        assertSame(KeyedSetup.Empty, setup.forget(view))
        assertEquals(Phase.Vacant, slot.current().phase)
        assertNull(slot.current().identity)
        assertTrue(protector.lastPlain.all { it.toInt() == 0 })
        assertEquals(0, transport.opens)
        val replacement = reach(Phase.Confirmed)
        assertSame(KeyedSetup.Stale, setup.forget(view))
        assertEquals(replacement.revision, slot.current().revision)
    }

    @Test fun confirmedPairingReportsOnlyConfirmedAndNotForgetPending() {
        val setup = KeyedSetup(slot, graph()::reserveKeyed, Transport())
        assertNull(setup.confirmedPairing())
        reach(Phase.Unconfirmed)
        assertNull(setup.confirmedPairing())
        slot.change(slot.current(), KeyedChange.Approve)
        assertNull(setup.confirmedPairing())
        slot.change(slot.current(), KeyedChange.TrafficOk)
        val direct = assertNotNull(setup.confirmedPairing())
        assertFalse(direct.isRelay)
        assertEquals("ba0305ce-1729-8fe9-8f35-9129d3342be6", direct.pairing.instanceId)

        // ForgetPending hides confirmedPairing until retryForget completes.
        val offline = assertIs<KeyedSetup.Offline>(setup.resume())
        assertEquals(direct.pairing, offline.pairing)
        disk.fail = "replace"
        assertSame(KeyedSetup.ForgetPending, setup.forget(offline))
        assertNull(setup.confirmedPairing())
        disk.fail = ""
        assertSame(KeyedSetup.Empty, setup.retryForget())
        assertNull(setup.confirmedPairing())

        // Relay confirmed pairing reports isRelay = true.
        val staged = slot.stage(slot.current(), generation(hosted = true))
        val approved = slot.change(staged, KeyedChange.Approve)
        slot.change(approved, KeyedChange.TrafficOk)
        val relay = assertNotNull(setup.confirmedPairing())
        assertTrue(relay.isRelay)

        // SlotUnavailable fails closed to null.
        val broken = KeyedSetup(open(), graph()::reserveKeyed, Transport())
        protector.failUnprotect = true
        assertNull(broken.confirmedPairing())
    }

    @Test fun vacantIsTrueOnlyWhenNothingIsStoredAtAnyStep() {
        val setup = KeyedSetup(slot, graph()::reserveKeyed, Transport())
        assertTrue(setup.vacant())
        reach(Phase.Unconfirmed)
        assertFalse(setup.vacant())
        slot.change(slot.current(), KeyedChange.Approve)
        assertFalse(setup.vacant())
        slot.change(slot.current(), KeyedChange.TrafficOk)
        assertFalse(setup.vacant())

        val offline = assertIs<KeyedSetup.Offline>(setup.resume())
        disk.fail = "replace"
        assertSame(KeyedSetup.ForgetPending, setup.forget(offline))
        assertFalse(setup.vacant())
        disk.fail = ""
        assertSame(KeyedSetup.Empty, setup.retryForget())
        assertTrue(setup.vacant())

        // Storage that cannot be read is not the same as holding nothing.
        val broken = KeyedSetup(open(), graph()::reserveKeyed, Transport())
        protector.failUnprotect = true
        assertFalse(broken.vacant())
    }

    @Test fun successfulWorkerRejoinInvalidatesTheUnansweredOfflineDialog() {
        val target = reach(Phase.Confirmed)
        val setup = KeyedSetup(slot, graph()::reserveKeyed, Transport().apply { admit = true })
        val shown = assertIs<KeyedSetup.Offline>(setup.resume())
        assertIs<KeyedSetup.Connected>(setup.rejoin(null) { false }).close()
        assertSame(KeyedSetup.Stale, setup.forget(shown))
        assertEquals(target.revision, slot.current().revision)
    }

    @Test fun failedForgetMustReconcileBeforeReopeningAndCannotEraseAReplacement() {
        for (fault in listOf("file", "replace", "directory")) {
            val saved = reach(Phase.Confirmed)
            val setup = KeyedSetup(slot, graph()::reserveKeyed, Transport())
            val shown = assertIs<KeyedSetup.Offline>(setup.resume())
            disk.replaced = false
            disk.fail = fault
            assertSame(KeyedSetup.ForgetPending, setup.forget(shown))
            assertFailsWith<SlotUnavailable> { open().withProof(saved) { fail() } }
            disk.fail = ""
            assertSame(KeyedSetup.ForgetPending, setup.resume())
            if (fault == "directory") {
                assertEquals(Phase.Vacant, slot.current().phase)
                val newer = reach(Phase.Confirmed)
                assertSame(KeyedSetup.Stale, setup.retryForget())
                assertEquals(newer.revision, slot.current().revision)
            } else {
                assertSame(KeyedSetup.Empty, setup.retryForget())
                assertEquals(Phase.Vacant, slot.current().phase)
            }
        }
    }

    @Test fun liveForgetRequiresPositiveDestroyEvenWhenDeleteReturned() {
        val record = reach(Phase.Confirmed)
        val graph = graph()
        val lease = AdmissionReservation(graph.reserveKeyed())
        val guard = RevisionGuard(slot, record, null)
        var attempted = false
        assertFailsWith<IllegalStateException> {
            guard.forget(lease, { attempted = true }) { fail("cleared without destroy") }
        }
        assertTrue(attempted)
        assertEquals(record.revision, slot.current().revision)
        assertFails { graph.reserveKeyed() }
    }

    @Test fun interruptedSlotReadDuringDeleteFencesLiveForgetAfterPositiveDestroy() {
        val record = reach(Phase.Confirmed)
        val graph = graph()
        val lease = AdmissionReservation(graph.reserveKeyed())
        val guard = RevisionGuard(slot, record, null)
        val failed = assertFailsWith<ForgetInterrupted> {
            guard.forget(lease, {
                protector.failUnprotect = true
                try {
                    assertFailsWith<SlotUnavailable> { guard.proof(ByteArray(256)) }
                } finally {
                    protector.failUnprotect = false
                }
                assertFalse(slot.isFenced(record))
                lease.close()
                assertFails { graph.reserveKeyed() }
            }) { fail("storage failure must not clear") }
        }
        assertEquals(record.revision, failed.confirmed.revision)
        assertFailsWith<SlotUnavailable> { open().current() }
        graph.reserveKeyed().use { slot.change(failed.confirmed, KeyedChange.Forget) }
        assertEquals(Phase.Vacant, slot.current().phase)
    }

    @Test fun concurrentVerifiedRemovalWinsAtLiveRetirement() {
        val record = reach(Phase.Confirmed)
        val graph = graph()
        val lease = AdmissionReservation(graph.reserveKeyed())
        var revoked = false
        val guard = RevisionGuard(slot, record, null) { revoked = true }
        guard.forget(lease, {
            assertTrue(guard.guard(2))
            lease.close()
        }) {
            assertFails { graph.reserveKeyed() }
            assertTrue(revoked)
            assertEquals(Phase.Vacant, slot.current().phase)
        }
        graph.reserveKeyed().close()
    }

    @Test fun reservationExtendsBeyondPositiveDestroyButNeverAReportedFailure() {
        val graph = graph()
        val active = AdmissionReservation(graph.reserveKeyed())
        active.retain().use {
            active.close()
            assertTrue(active.destroyed())
            assertFails { graph.reserveLegacy(null) }
            assertFails { graph.reserveKeyed() }
        }
        val failed = AdmissionReservation(graph.reserveKeyed())
        failed.retain().use { assertFalse(failed.destroyed()) }
        assertFails { graph.reserveLegacy(null) }
        assertFails { graph.reserveKeyed() }
    }

    @Test fun everyTransitionRequiresTheRightStateAndRevision() {
        val allowed = mapOf(
            Phase.Unconfirmed to mapOf(KeyedChange.Approve to Phase.Approved, KeyedChange.Mismatch to Phase.Vacant, KeyedChange.Abandon to Phase.Vacant),
            Phase.Approved to mapOf(KeyedChange.TrafficOk to Phase.Confirmed, KeyedChange.Abandon to Phase.Vacant, KeyedChange.Revoked to Phase.Vacant),
            Phase.Confirmed to mapOf(KeyedChange.Revoked to Phase.Vacant, KeyedChange.Forget to Phase.Vacant),
        )
        for (phase in Phase.entries) for (action in KeyedChange.entries) {
            target.delete()
            val currentSlot = open()
            val original = reach(phase, currentSlot)
            val next = allowed[phase]?.get(action)
            if (next == null) {
                assertFailsWith<SlotUnavailable> { currentSlot.change(original, action) }
                assertEquals(original.revision, open().current().revision)
            } else {
                val changed = currentSlot.change(original, action)
                assertEquals(next, changed.phase)
                assertNotEquals(original.revision, changed.revision)
                assertFailsWith<SlotUnavailable> { open().change(original, action) }
                assertEquals(changed.revision, open().current().revision)
            }
        }
    }

    @Test fun lostReplyRetainsProofOnlyAndWipesBuffers() {
        val staged = reach(Phase.Unconfirmed)
        assertFailsWith<SlotUnavailable> { slot.withProof(staged) { fail() } }
        val approved = slot.change(staged, KeyedChange.Approve)
        assertFalse(open().current().let { it.phase == Phase.Confirmed && it.revision == approved.revision })
        var borrowed: KeyedMaterial? = null
        slot.withProof(approved) {
            borrowed = it
            assertContentEquals(ByteArray(32) { 11 }, it.device)
            assertEquals(listOf("192.168.0.1", "10.1.1.1"), it.addresses)
            assertEquals(approved.revision, open().current().revision)
        }
        assertTrue(checkNotNull(borrowed).device.all { it == 0.toByte() })
        assertTrue(protector.lastPlain.all { it == 0.toByte() })
        val confirmed = open().change(approved, KeyedChange.TrafficOk)
        assertTrue(slot.current().let { it.phase == Phase.Confirmed && it.revision == confirmed.revision })
        assertFailsWith<SlotUnavailable> { slot.withProof(approved) { fail() } }
        assertFalse(target.readBytes().toString(Charsets.ISO_8859_1).contains("M".repeat(64)))
    }

    @Test fun oneWinnerAndNoAbaAfterAbandon() {
        val vacancy = slot.current()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val results = List(2) {
                pool.submit<Boolean> {
                    start.await()
                    runCatching { open().stage(vacancy, generation(true)) }.isSuccess
                }
            }
            start.countDown()
            assertEquals(1, results.count { it.get(10, TimeUnit.SECONDS) })
        } finally { pool.shutdownNow() }
        val pending = slot.current()
        val approved = slot.change(pending, KeyedChange.Approve)
        slot.withProof(approved) { assertEquals("https://link.solstone.app", it.origin) }
        val vacant = slot.change(approved, KeyedChange.Abandon)
        val stale = generation()
        assertFailsWith<SlotUnavailable> { slot.stage(vacancy, stale) }
        assertTrue(stale.privateKey.all { it.toInt() == 0 })
        val newer = slot.stage(vacant, generation())
        assertFailsWith<SlotUnavailable> { slot.change(pending, KeyedChange.Approve) }
        assertEquals(newer.revision, slot.current().revision)
        val successor = slot.change(newer, KeyedChange.Approve)
        assertFailsWith<SlotUnavailable> { slot.change(approved, KeyedChange.Revoked) }
        assertEquals(successor.revision, slot.current().revision)
    }

    @Test fun mixedRouteRefusedOnStageAndAuthenticatedReopen() {
        val vacant = slot.current()
        val direct = generation()
        val relay = generation(true)
        val mixed = KeyedMaterial(direct.identity, direct.handle, direct.privateKey, direct.device,
            direct.addresses, direct.port, relay.origin, relay.bundle)
        val raw = KeyedRecord.encode(Phase.Unconfirmed, direct)
        val hosted = KeyedRecord.encode(Phase.Unconfirmed, relay)
        assertFailsWith<SlotUnavailable> { slot.stage(vacant, mixed) }
        assertEquals(vacant.revision, slot.current().revision)

        // Replace the two empty trailing fields with the two populated relay fields.
        val tailLength = relay.origin.length + relay.bundle.size + 4
        val sealed = protector.protect(raw.copyOf(raw.size - 4) + hosted.copyOfRange(hosted.size - tailLength, hosted.size))
        target.writeBytes(sealed)
        assertFailsWith<SlotUnavailable> { open().current() }
        assertContentEquals(sealed, target.readBytes())
    }

    @Test fun brokenRecordWrongKeyAndContentionNeverCreateVacancy() {
        val expected = reach(Phase.Confirmed)
        val raw = target.readBytes()
        RandomAccessFile(File(root, "spl2.lock"), "rw").use { guard ->
            guard.channel.lock().use { assertFailsWith<SlotUnavailable> { open().current() } }
        }
        assertFailsWith<SlotUnavailable> { KeyedSlot(root, TestProtector(), disk).current() }
        assertContentEquals(raw, target.readBytes())
        val plain = protector.unprotect(raw)
        for (bad in listOf(
            byteArrayOf(), raw.copyOf(4), raw + 1.toByte(), protector.protect(plain + 0.toByte()),
            protector.protect(plain.copyOf().apply { this[3] = 2 }),
        )) {
            target.writeBytes(bad)
            assertFailsWith<SlotUnavailable> { open().current() }
            assertFailsWith<SlotUnavailable> { open().change(expected, KeyedChange.Revoked) }
            assertContentEquals(bad, target.readBytes())
        }
    }

    @Test fun directoryFailureWithholdsTheSurvivorUntilResynced() {
        val ready = reach(Phase.Approved)
        disk.fail = "directory"
        assertFailsWith<SlotUnavailable> { slot.change(ready, KeyedChange.TrafficOk) }
        assertFailsWith<SlotUnavailable> { open().current() }
        disk.fail = ""
        val survivor = open().current()
        assertEquals(Phase.Confirmed, survivor.phase)
        assertNotEquals(ready.revision, survivor.revision)
    }

    @Test fun failedRemovalFencesEveryInstanceUntilRetry() {
        for (failure in listOf("file", "replace")) {
            val current = reach(Phase.Confirmed)
            val raw = target.readBytes()
            disk.fail = failure
            assertFailsWith<SlotUnavailable> { slot.change(current, KeyedChange.Revoked) }
            assertContentEquals(raw, target.readBytes())
            disk.fail = ""
            assertFailsWith<SlotUnavailable> { open().withProof(current) { fail() } }
            val vacant = open().change(current, KeyedChange.Revoked)
            assertEquals(Phase.Vacant, vacant.phase)
            assertEquals(vacant.revision, slot.current().revision)
        }
    }

    @Test fun warmReadsSkipSyncAndDecryptWhileColdAndInvalidationReload() {
        val vacant = reach(Phase.Vacant)
        var syncs = disk.dirSyncs
        var unprotects = protector.unprotects
        repeat(10) {
            assertEquals(vacant.revision, slot.current().revision)
            assertEquals(vacant.revision, slot.stored()?.revision)
            assertEquals(vacant.revision, slot.existing()?.revision)
            assertTrue(slot.permitsLegacy())
        }
        assertEquals(syncs, disk.dirSyncs)
        assertEquals(unprotects, protector.unprotects)

        val confirmed = reach(Phase.Confirmed)
        val guard = RevisionGuard(slot, confirmed, null)
        syncs = disk.dirSyncs
        unprotects = protector.unprotects
        repeat(10) {
            assertEquals(confirmed.revision, slot.current().revision)
            assertEquals(confirmed.revision, slot.stored()?.revision)
            assertEquals(confirmed.revision, slot.existing()?.revision)
            assertFalse(slot.permitsLegacy())
            assertTrue(guard.handoff())
            assertTrue(guard.guard(0))
        }
        assertEquals(syncs, disk.dirSyncs)
        assertEquals(unprotects, protector.unprotects)

        // Negative twin: cold instance decrypts once on a synced root without extra dir sync.
        assertEquals(confirmed.revision, open().current().revision)
        assertEquals(syncs, disk.dirSyncs)
        assertEquals(unprotects + 1, protector.unprotects)

        // Wrong protector cannot hit a warm sibling cache.
        assertFailsWith<SlotUnavailable> { KeyedSlot(root, TestProtector(), disk).current() }

        // withProof never caches secrets and skips dir sync once synced again.
        assertEquals(confirmed.revision, open().current().revision)
        syncs = disk.dirSyncs
        unprotects = protector.unprotects
        var borrowed: KeyedMaterial? = null
        slot.withProof(confirmed) {
            borrowed = it
            assertEquals(confirmed.identity?.jid, it.identity.jid)
        }
        assertEquals(syncs, disk.dirSyncs)
        assertEquals(unprotects + 1, protector.unprotects)
        assertTrue(checkNotNull(borrowed).device.all { it == 0.toByte() })
        assertTrue(protector.lastPlain.all { it == 0.toByte() })

        // Cross-instance write invalidates the first instance.
        val cleared = open().change(confirmed, KeyedChange.Revoked)
        assertEquals(cleared.revision, slot.current().revision)
        assertTrue(slot.permitsLegacy())

        // External fence invalidates a warm sibling immediately.
        val fenced = reach(Phase.Confirmed)
        assertEquals(fenced.revision, slot.current().revision)
        open().fence(fenced)
        assertFailsWith<SlotUnavailable> { slot.current() }
        open().change(fenced, KeyedChange.Revoked)

        // Stale removal must not leak the superseded revision into fenced.
        val old = reach(Phase.Confirmed)
        slot.change(old, KeyedChange.Revoked)
        val newer = reach(Phase.Confirmed)
        assertFailsWith<SlotUnavailable> { slot.change(old, KeyedChange.Revoked) }
        assertFalse(slot.isFenced(old))
        assertEquals(newer.revision, slot.current().revision)
    }

    @Test fun absentCacheSkipsListAndLockOnlyFailureInvalidatesSibling() {
        val lockFile = File(root, "spl2.lock")
        val warm = open()
        repeat(10) { assertTrue(warm.permitsLegacy()) }
        assertFalse(target.exists())
        assertFalse(lockFile.exists())
        assertEquals(0, disk.dirSyncs)
        assertEquals(0, protector.unprotects)

        // Direct on-disk lock proves warm Absent skipped root.list(), while cold reads see it
        // and never cache the lock-only state.
        assertTrue(lockFile.createNewFile())
        assertTrue(warm.permitsLegacy())
        val cold = open()
        assertFalse(cold.permitsLegacy())
        assertFailsWith<SlotUnavailable> { cold.stored() }
        assertTrue(lockFile.delete())
        assertTrue(cold.permitsLegacy())

        // Failed cold creation after spl2.lock exists invalidates a sibling's Absent cache.
        val sibling = open()
        assertTrue(sibling.permitsLegacy())
        val creator = open()
        disk.onSync = { error("sync-fail") }
        try {
            assertFailsWith<SlotUnavailable> { creator.current() }
        } finally {
            disk.onSync = null
        }
        assertTrue(lockFile.exists())
        assertFalse(target.exists())
        assertFalse(sibling.permitsLegacy())
        assertFailsWith<SlotUnavailable> { sibling.stored() }
    }

    @Test fun changeFailureFaultMatrixAndSyncRecovery() {
        for (fault in listOf("file", "replace")) {
            val staged = reach(Phase.Unconfirmed)
            disk.fail = fault
            assertFailsWith<SlotUnavailable> { slot.change(staged, KeyedChange.Approve) }
            val syncs = disk.dirSyncs
            assertEquals(staged.revision, slot.current().revision)
            assertEquals(syncs + 1, disk.dirSyncs)
            assertEquals(staged.revision, open().current().revision)
            assertEquals(syncs + 1, disk.dirSyncs)
            disk.fail = ""
            assertEquals(Phase.Vacant, slot.change(staged, KeyedChange.Abandon).phase)
        }

        for (fault in listOf("file", "replace")) {
            val confirmed = reach(Phase.Confirmed)
            disk.fail = fault
            assertFailsWith<SlotUnavailable> { slot.change(confirmed, KeyedChange.Revoked) }
            assertFailsWith<SlotUnavailable> { slot.current() }
            disk.fail = ""
            assertFailsWith<SlotUnavailable> { slot.current() }
            assertEquals(Phase.Vacant, slot.change(confirmed, KeyedChange.Revoked).phase)
        }

        val ready = reach(Phase.Approved)
        disk.replaced = false
        disk.fail = "directory"
        assertFailsWith<SlotUnavailable> { slot.change(ready, KeyedChange.TrafficOk) }
        assertFailsWith<SlotUnavailable> { slot.current() }
        assertFailsWith<SlotUnavailable> { open().current() }
        disk.fail = ""
        val syncs = disk.dirSyncs
        val survivor = open().current()
        assertEquals(Phase.Confirmed, survivor.phase)
        assertEquals(syncs + 1, disk.dirSyncs)
    }

    @Test fun revisionGuardIsIntactFailsClosedWithoutTouchingDisk() {
        val first = reach(Phase.Confirmed)
        val storageGuard = RevisionGuard(slot, first, null)
        assertTrue(storageGuard.isIntact())
        protector.failUnprotect = true
        try {
            assertFailsWith<SlotUnavailable> { storageGuard.proof(ByteArray(256)) }
        } finally {
            protector.failUnprotect = false
        }
        assertFalse(slot.isFenced(first))
        var syncs = disk.dirSyncs
        var unprotects = protector.unprotects
        assertFalse(storageGuard.isIntact())
        assertEquals(syncs, disk.dirSyncs)
        assertEquals(unprotects, protector.unprotects)

        val fenceGuard = RevisionGuard(slot, first, null)
        assertTrue(fenceGuard.isIntact())
        slot.fence(first)
        assertFalse(fenceGuard.isIntact())
        slot.change(first, KeyedChange.Revoked)

        val second = reach(Phase.Confirmed)
        val failedRevoke = RevisionGuard(slot, second, null)
        assertTrue(failedRevoke.isIntact())
        disk.fail = "file"
        assertFailsWith<SlotUnavailable> { failedRevoke.guard(2) }
        disk.fail = ""
        syncs = disk.dirSyncs
        unprotects = protector.unprotects
        assertFalse(failedRevoke.isIntact())
        assertEquals(syncs, disk.dirSyncs)
        assertEquals(unprotects, protector.unprotects)
        slot.change(second, KeyedChange.Revoked)

        val third = reach(Phase.Confirmed)
        val okRevoke = RevisionGuard(slot, third, null)
        assertTrue(okRevoke.isIntact())
        assertTrue(okRevoke.guard(2))
        assertFalse(okRevoke.isIntact())
    }

    @Test fun confirmedPairingReturnsNullAcrossConcurrentRevocationAndForget() {
        // 1. Verified revocation callback bumps clearEpoch even while retryRemoval stays null.
        val saved = reach(Phase.Confirmed)
        val savedBytes = target.readBytes()
        val connectReady = CountDownLatch(1)
        val unprotectEntered = CountDownLatch(1)
        val unprotectRelease = CountDownLatch(1)
        val revokeDone = CountDownLatch(1)
        val transport = object : SetupTransport {
            override fun comparison(expected: KeyedSnapshot) = error("unused")
            override fun enroll(vacancy: KeyedSnapshot, link: ByteArray, label: String, cancelled: () -> Boolean) = error("unused")
            override fun connect(expected: KeyedSnapshot, revoked: () -> Unit, cancelled: () -> Boolean): Admitted? {
                // Force the warm slot to reload through protector.unprotect on the concurrent reader.
                open().change(saved, KeyedChange.Revoked)
                Files.write(target.toPath(), savedBytes)
                connectReady.countDown()
                assertTrue(unprotectEntered.await(5, TimeUnit.SECONDS))
                revoked()
                unprotectRelease.countDown()
                assertTrue(revokeDone.await(5, TimeUnit.SECONDS))
                open().change(saved, KeyedChange.Revoked)
                return null
            }
        }
        val setup = KeyedSetup(slot, graph()::reserveKeyed, transport)
        val offline = assertIs<KeyedSetup.Offline>(setup.resume())
        val retryOutcome = java.util.concurrent.atomic.AtomicReference<KeyedSetup.Result>()
        val retryThread = Thread { retryOutcome.set(setup.retry(offline) { false }) }.apply { start() }
        assertTrue(connectReady.await(5, TimeUnit.SECONDS))
        protector.onUnprotect = {
            if (Thread.currentThread().name == "confirmed-reader") {
                unprotectEntered.countDown()
                assertTrue(unprotectRelease.await(5, TimeUnit.SECONDS))
            }
        }
        val loaded = java.util.concurrent.atomic.AtomicReference<Any?>("unset")
        val readerThread = Thread {
            try {
                loaded.set(setup.confirmedPairing())
            } finally {
                protector.onUnprotect = null
            }
        }.apply { name = "confirmed-reader"; start() }
        readerThread.join(5_000)
        revokeDone.countDown()
        retryThread.join(5_000)
        assertNull(loaded.get())
        assertSame(KeyedSetup.Revoked, retryOutcome.get())
        assertNull(setup.confirmedPairing())

        // 2. ForgetPending hides confirmedPairing() until retryForget() completes to Empty.
        reach(Phase.Confirmed)
        val setup2 = KeyedSetup(slot, graph()::reserveKeyed, Transport())
        assertNotNull(setup2.confirmedPairing())
        val offline2 = assertIs<KeyedSetup.Offline>(setup2.resume())
        disk.fail = "file"
        assertSame(KeyedSetup.ForgetPending, setup2.forget(offline2))
        assertNull(setup2.confirmedPairing())
        disk.fail = ""
        assertSame(KeyedSetup.Empty, setup2.retryForget())
        assertNull(setup2.confirmedPairing())
    }

    @Test fun keyedPushKeyFollowsConfirmedLifecycleAndKeepsLegacyAbsenceClean() {
        val keyedPushFile = File(root, "push-key.bin")
        val legacyPushFile = File(legacy, "push-key.bin")
        val pushProtector = TestProtector()
        fun keyedGraph(b: PairingBoundary = PairingBoundary(open())) = FilePairingGraph(
            File(legacy, "identity.tsv"), File(legacy, "credential.pem"), File(legacy, "endpoint.txt"),
            File(legacy, "pairing.commit"), protector,
            pushKeyFile = legacyPushFile,
            pushKeyProtector = pushProtector,
            boundary = b,
            keyedPushKeyFile = keyedPushFile,
        )

        // Vacant, Unconfirmed, and Approved refuse obtain and return null on read.
        val unconfirmed = reach(Phase.Unconfirmed)
        val gen = unconfirmed.identity!!.let { PairingGeneration(it.jid, "sha256:" + hex(it.cid)) }
        val otherGen = PairingGeneration(gen.instanceId, "sha256:" + "99".repeat(32))
        assertIs<ObtainResult.Refused>(keyedGraph().obtainPushKey(gen))
        assertNull(keyedGraph().readPushKey(gen))

        val approved = slot.change(unconfirmed, KeyedChange.Approve)
        assertIs<ObtainResult.Refused>(keyedGraph().obtainPushKey(gen))
        assertNull(keyedGraph().readPushKey(gen))

        // Confirmed obtains a wrapped 32-byte key in keyedPushFile without touching legacyPushFile.
        slot.change(approved, KeyedChange.TrafficOk)
        val g1 = keyedGraph()
        val obtained = assertIs<ObtainResult.Obtained>(g1.obtainPushKey(gen))
        assertEquals(32, obtained.bytes.size)
        assertTrue(keyedPushFile.exists())
        assertFalse(legacyPushFile.exists())
        assertFalse(keyedPushFile.readBytes().decodeToString().contains("SOLPK1"))
        assertIs<ObtainResult.Refused>(g1.obtainPushKey(otherGen))
        assertNull(g1.readPushKey(otherGen))

        // Fresh graph startup and reserveKeyed still succeed with keyedPushFile present.
        val g2 = keyedGraph()
        assertIs<PairingGraphSnapshot.Absent>(g2.currentSnapshot())
        assertContentEquals(obtained.bytes, g2.readPushKey(gen))
        g2.reserveKeyed().close()

        // Stray legacy push-key.bin still blocks reserveKeyed and fails startup closed to Uncertain.
        legacy.mkdirs()
        legacyPushFile.writeBytes(byteArrayOf(1, 2, 3))
        val mixed = keyedGraph()
        assertIs<PairingGraphSnapshot.Uncertain>(mixed.currentSnapshot())
        assertFailsWith<SlotUnavailable> { mixed.reserveKeyed() }
        assertNull(mixed.readPushKey(gen))
        assertIs<ObtainResult.Refused>(mixed.obtainPushKey(gen))
        assertTrue(legacyPushFile.delete())

        // ForgetPending hides confirmedPairing and refuses push key until retryForget reaches Vacant and deletes it.
        val setupGraph = keyedGraph(PairingBoundary(slot))
        val offline = assertIs<KeyedSetup.Offline>(setupGraph.keyedSetup.resume())
        disk.fail = "file"
        assertSame(KeyedSetup.ForgetPending, setupGraph.keyedSetup.forget(offline))
        assertNull(setupGraph.readPushKey(gen))
        assertIs<ObtainResult.Refused>(setupGraph.obtainPushKey(gen))
        disk.fail = ""
        assertSame(KeyedSetup.Empty, setupGraph.keyedSetup.retryForget())
        assertFalse(keyedPushFile.exists())
        assertNull(setupGraph.readPushKey(gen))

        // Clean forget deletes keyedPushFile too, and onCleared runs on Revoked connect callback.
        val confirmed2 = reach(Phase.Confirmed)
        val gen2 = confirmed2.identity!!.let { PairingGeneration(it.jid, "sha256:" + hex(it.cid)) }
        val g3 = keyedGraph(PairingBoundary(slot))
        assertIs<ObtainResult.Obtained>(g3.obtainPushKey(gen2))
        assertTrue(keyedPushFile.exists())
        val offline2 = assertIs<KeyedSetup.Offline>(g3.keyedSetup.resume())
        assertSame(KeyedSetup.Empty, g3.keyedSetup.forget(offline2))
        assertFalse(keyedPushFile.exists())

        val confirmed3 = reach(Phase.Confirmed)
        val gen3 = confirmed3.identity!!.let { PairingGeneration(it.jid, "sha256:" + hex(it.cid)) }
        val g4 = keyedGraph(PairingBoundary(slot))
        assertIs<ObtainResult.Obtained>(g4.obtainPushKey(gen3))
        assertTrue(keyedPushFile.exists())
        val revokeTransport = Transport().apply { revoke = true }
        val revokeSetup = KeyedSetup(slot, g4::reserveKeyed, revokeTransport, onCleared = g4::clearKeyedPushKey)
        val offline3 = assertIs<KeyedSetup.Offline>(revokeSetup.resume())
        assertSame(KeyedSetup.Revoked, revokeSetup.retry(offline3) { false })
        assertFalse(keyedPushFile.exists())
    }
}
