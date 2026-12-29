// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.diagnostics.PairingFact
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.JournalConfirmation
import app.solstone.core.identity.JournalConfirmationStore
import app.solstone.core.identity.JournalMarkRecord
import app.solstone.core.identity.JournalMarkStore
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.identity.JournalVersionStore
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ImportDao
import app.solstone.platform.persistence.room.ImportDeliveryRow
import app.solstone.platform.persistence.room.ImportItemRow
import app.solstone.platform.persistence.room.ImportRecentReceiptRow
import app.solstone.platform.persistence.room.SourceIntakeRow
import app.solstone.platform.work.PublisherIdentityMutatorAdapter
import app.solstone.platform.work.SyncStores
import java.nio.file.Files
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ImportPaneSourceSnapshotTest {
    private class InMemoryImportDao : ImportDao {
        val rows = ConcurrentHashMap<String, ImportItemRow>()
        val receipts = mutableListOf<ImportRecentReceiptRow>()
        var deliveryRow: ImportDeliveryRow? = null
        override fun insert(row: ImportItemRow) { rows[row.id] = row }
        override fun update(row: ImportItemRow): Int = if (rows.containsKey(row.id)) { rows[row.id] = row; 1 } else 0
        override fun delete(id: String): Int = if (rows.remove(id) != null) 1 else 0
        override fun byId(id: String): ImportItemRow? = rows[id]
        override fun all(): List<ImportItemRow> = rows.values.sortedBy { it.createdAt }
        override fun putDelivery(row: ImportDeliveryRow) { deliveryRow = row }
        override fun delivery(): ImportDeliveryRow? = deliveryRow
        override fun putRecentReceipt(row: ImportRecentReceiptRow) { receipts += row }
        override fun recentReceipts(instanceId: String, cutoff: Long, limit: Int): List<ImportRecentReceiptRow> =
            receipts.filter { it.instanceId == instanceId }.take(limit)
        override fun pruneExpiredReceipts(cutoff: Long): Int = 0
        override fun trimRecentReceipts(instanceId: String, keep: Int): Int = 0
        override fun intakeBySource(sourceId: String): SourceIntakeRow? = null
        override fun upsertIntake(row: SourceIntakeRow) = Unit
    }

    private object ImmediateExecutor : AbstractExecutorService() {
        override fun execute(command: Runnable) = command.run()
        override fun shutdown() = Unit
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(timeout: Long, unit: TimeUnit) = true
    }

    private class StaticPublisher(var snap: PairingGraphSnapshot) : PairingPublisher, PushKeyAccess {
        override fun currentSnapshot(): PairingGraphSnapshot = snap
        override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle = SubscriptionHandle {}
        override fun <T> withMutationBoundary(block: () -> T): T = block()
        override fun acquireDirectLease(): PairingLease.Direct? = null
        override fun acquireRelayLease(): PairingLease.Relay? = null
        override fun validateLease(lease: PairingLease): Boolean = false
        override fun installOrReplace(
            home: PairedHome,
            credential: ClientCredential,
            directEndpoint: DirectEndpoint?,
            isDirectAssociated: Boolean,
            provenance: PairingProvenance,
            directEndpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun replaceDirectEndpoints(
            expected: PairingGraphSnapshot.Committed,
            endpoints: List<DirectEndpoint>,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun updateRelayAccess(
            expectedPairing: PairingGeneration,
            relayOrigin: String,
            deviceToken: String,
            expiresAt: String?,
        ): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun revokeRelayAccess(expectedPairing: PairingGeneration): GraphMutationResult =
            GraphMutationResult.Conflict("unused")
        override fun forget(): GraphMutationResult = GraphMutationResult.Conflict("unused")
        override fun associateDirectIfProven(
            expectedPairing: PairingGeneration,
            endpoint: DirectEndpoint,
            proof: () -> Boolean,
        ): Boolean = false
        override fun readPushKey(generation: PairingGeneration): ByteArray? = null
        override fun obtainPushKey(generation: PairingGeneration): ObtainResult = ObtainResult.Obtained(ByteArray(0))
    }

    internal fun <P> buildStores(publisher: P, version: JournalVersionRecord?): SyncStores
        where P : PairingPublisher, P : PushKeyAccess {
        val throwingIdentity = object : IdentityStore {
            override fun load(): PairedHome? = error("identityStore.load must not be called")
            override fun save(home: PairedHome) = error("unused")
            override fun clear() = error("unused")
        }
        val throwingCred = object : ClientCredentialStore {
            override fun load(): ClientCredential? = error("credentialStore.load must not be called")
            override fun save(credential: ClientCredential) = error("unused")
            override fun clear() = error("unused")
        }
        val throwingEndpoint = object : EndpointStore {
            override fun load(): app.solstone.core.pl.DirectEndpoint? = error("endpointStore.load must not be called")
            override fun save(endpoint: app.solstone.core.pl.DirectEndpoint) = error("unused")
            override fun clear() = error("unused")
        }
        val versionStore = object : JournalVersionStore {
            private var rec = version
            override fun load(): JournalVersionRecord? = rec
            override fun save(record: JournalVersionRecord) { rec = record }
            override fun clear() { rec = null }
        }
        val markStore = object : JournalMarkStore {
            private var mark: JournalMarkRecord? = null
            override fun load(): JournalMarkRecord? = mark
            override fun save(record: JournalMarkRecord) { mark = record }
            override fun clear() { mark = null }
        }
        val confirmStore = object : JournalConfirmationStore {
            override fun inspect(): StoreInspectResult<JournalConfirmation> = StoreInspectResult.Missing
            override fun confirm(fingerprint: String) = Unit
            override fun settle() = Unit
            override fun addListener(listener: () -> Unit): () -> Unit = {}
        }
        val mutator: IdentityMutator = PublisherIdentityMutatorAdapter(publisher)
        return SyncStores(
            publisher = publisher,
            pushKeys = publisher,
            endpointStore = throwingEndpoint,
            credentialStore = throwingCred,
            identityStore = throwingIdentity,
            identityMutator = mutator,
            journalVersionStore = versionStore,
            journalVersionCoordinator = JournalVersionRefreshCoordinator(versionStore),
            relayAccessCoordinator = RelayAccessRefreshCoordinator(mutator),
            journalMarkStore = markStore,
            journalIdentityCoordinator = JournalIdentityRefreshCoordinator(markStore, publisher = publisher),
            journalConfirmationStore = confirmStore,
        )
    }

    @Test
    fun readImportPaneReadsPairingFromPublisherWithoutTouchingIdentityStore() {
        val dao = InMemoryImportDao().apply {
            putDelivery(ImportDeliveryRow(id = 1, instanceId = "inst-1", lastDeliveredAt = 1_000L))
        }
        val root = Files.createTempDirectory("import-pane-snap")
        val custody = ImportCustodyStore(root, dao)
        val intake = ImportIntake(
            store = custody,
            root = root.toFile(),
            requestRun = {},
            usableSpace = { 1_000_000_000L },
            executor = ImmediateExecutor,
        )

        val home = PairedHome(
            instanceId = "inst-1",
            homeLabel = "home",
            relayOrigin = null,
            caChainFingerprint = "sha256:ca-1",
            clientCertFingerprint = "sha256:cert-1",
            observerHandle = "phone",
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val publisher = StaticPublisher(
            PairingGraphSnapshot.Committed(
                sequenceNumber = 1L,
                revisions = GraphRevisions(1, 1, 1),
                home = home,
                hasDirectEndpoint = true,
                directAssociated = true,
                relayLiveEligible = false,
            ),
        )
        val stores = buildStores(publisher, JournalVersionRecord("inst-1", "sha256:ca-1", "0.9.5"))

        val pairedState = readImportPane(
            intake = intake,
            stores = stores,
            pairingFact = PairingFact.PAIRED,
            awaitingConfirmation = false,
            online = true,
        )
        assertTrue(pairedState.journalOpenable)
        assertEquals(app.solstone.observer.formfactor.phone.ImportRecentState.DELIVERED, pairedState.recent)

        publisher.snap = PairingGraphSnapshot.Absent(2L)
        val absentState = readImportPane(
            intake = intake,
            stores = stores,
            pairingFact = PairingFact.UNPAIRED,
            awaitingConfirmation = false,
            online = true,
        )
        assertFalse(absentState.journalOpenable)
        assertEquals(app.solstone.observer.formfactor.phone.ImportRecentState.NOTHING_YET, absentState.recent)

        val keyed = app.solstone.platform.work.ActivePairing(
            pairing = app.solstone.core.identity.PairingGeneration("inst-1", "sha256:keyed-dev"),
            caChainFingerprint = "sha256:ca-1",
            keyed = true,
        )
        dao.putRecentReceipt(
            ImportRecentReceiptRow("rec-1", "note.txt", "imp-1", "inst-1", System.currentTimeMillis()),
        )
        val refusalStore = app.solstone.platform.identity.file.FilePairingRefusalStore(root.resolve("refusal.json").toFile()).apply {
            markRefused(keyed.pairing)
        }
        val keyedStores = stores.copy(pairingRefusalStore = refusalStore)
        val keyedOnline = readImportPane(
            intake = intake,
            stores = keyedStores,
            pairingFact = PairingFact.REVOKED,
            awaitingConfirmation = true,
            online = true,
            activePairing = keyed,
        )
        assertTrue(keyedOnline.journalOpenable)
        assertEquals(app.solstone.observer.formfactor.phone.ImportRecentState.DELIVERED, keyedOnline.recent)
        assertEquals(1, keyedOnline.recentReceipts.size)
        assertEquals("note.txt", keyedOnline.recentReceipts.single().filename)

        val keyedOffline = readImportPane(
            intake = intake,
            stores = keyedStores,
            pairingFact = PairingFact.UNPAIRED,
            awaitingConfirmation = false,
            online = false,
            activePairing = keyed,
        )
        assertTrue(keyedOffline.journalOpenable)
        assertEquals(app.solstone.observer.formfactor.phone.ImportRecentState.DELIVERED, keyedOffline.recent)
        assertEquals(1, keyedOffline.recentReceipts.size)
    }
}
