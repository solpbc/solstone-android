// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.scaffold

import app.solstone.core.diagnostics.PairingFact
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.JournalVersionRecord
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.platform.identity.file.FileClientCredentialStore
import app.solstone.platform.identity.file.FileEndpointStore
import app.solstone.platform.identity.file.FileIdentityStore
import app.solstone.platform.identity.file.FileJournalConfirmationStore
import app.solstone.platform.identity.file.FileJournalMarkStore
import app.solstone.platform.identity.file.FileJournalVersionStore
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.SecretProtector
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.ImportDao
import app.solstone.platform.persistence.room.ImportDeliveryRow
import app.solstone.platform.persistence.room.ImportItemRow
import app.solstone.platform.persistence.room.ImportRecentReceiptRow
import app.solstone.platform.persistence.room.SourceIntakeRow
import app.solstone.platform.work.PublisherIdentityMutatorAdapter
import app.solstone.platform.work.SyncStores
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RealImportBacklogTest {
    private class MemoryImportDao : ImportDao {
        private val rows = ConcurrentHashMap<String, ImportItemRow>()
        private var delivery: ImportDeliveryRow? = null
        override fun insert(row: ImportItemRow) { rows[row.id] = row }
        override fun update(row: ImportItemRow): Int = if (rows.containsKey(row.id)) { rows[row.id] = row; 1 } else 0
        override fun delete(id: String): Int = if (rows.remove(id) != null) 1 else 0
        override fun byId(id: String): ImportItemRow? = rows[id]
        override fun all(): List<ImportItemRow> = rows.values.toList()
        override fun putDelivery(row: ImportDeliveryRow) { delivery = row }
        override fun delivery(): ImportDeliveryRow? = delivery
        override fun putRecentReceipt(row: ImportRecentReceiptRow) = Unit
        override fun recentReceipts(instanceId: String, cutoff: Long, limit: Int): List<ImportRecentReceiptRow> = emptyList()
        override fun pruneExpiredReceipts(cutoff: Long): Int = 0
        override fun trimRecentReceipts(instanceId: String, keep: Int): Int = 0
        override fun intakeBySource(sourceId: String): SourceIntakeRow? = null
        override fun upsertIntake(row: SourceIntakeRow) = Unit
    }

    private val protector = object : SecretProtector {
        override fun protect(plaintext: ByteArray) = plaintext
        override fun unprotect(wrapped: ByteArray) = wrapped
    }

    @Test
    fun realImportBacklogSurfacesRefusedWhenLegacyPairingFactIsRevoked() {
        val root = Files.createTempDirectory("real-import-backlog")
        try {
            val dir = root.resolve("stores").toFile().apply { mkdirs() }
            val graph = FilePairingGraph(
                identityFile = File(dir, "identity.tsv"),
                credentialFile = File(dir, "credential.pem"),
                endpointFile = File(dir, "endpoint.txt"),
                commitMarkerFile = File(dir, "pairing.commit"),
                protector = protector,
                pushKeyFile = File(dir, "push-key.bin"),
                pushKeyProtector = protector,
            )
            val revokedHome = PairedHome(
                instanceId = "home-1",
                homeLabel = "Home",
                relayOrigin = null,
                caChainFingerprint = "sha256:ca-1",
                clientCertFingerprint = "sha256:cert-1",
                observerHandle = "obs",
                deviceToken = null,
                expiresAt = null,
                state = IdentityState.REVOKED,
            )
            val cred = ClientCredential(
                privateKeyPem = "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
                clientCertPem = "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
                caChainPem = listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
            )
            graph.installOrReplace(revokedHome, cred, DirectEndpoint("10.0.0.1", 7657), true)
            val mutator = PublisherIdentityMutatorAdapter(graph)
            val jvStore = FileJournalVersionStore(File(dir, "jv.tsv")).apply {
                save(JournalVersionRecord("home-1", "sha256:ca-1", "2.1.0"))
            }
            val jmStore = FileJournalMarkStore(File(dir, "jm.json"))
            val confirmStore = FileJournalConfirmationStore(File(dir, "confirm.json")).apply {
                confirm("sha256:cert-1")
            }
            val stores = SyncStores(
                publisher = graph,
                pushKeys = graph,
                endpointStore = FileEndpointStore(File(dir, "endpoint.txt")),
                credentialStore = FileClientCredentialStore(File(dir, "credential.pem"), protector),
                identityStore = FileIdentityStore(File(dir, "identity.tsv"), protector),
                identityMutator = mutator,
                journalVersionStore = jvStore,
                journalVersionCoordinator = JournalVersionRefreshCoordinator(jvStore),
                relayAccessCoordinator = RelayAccessRefreshCoordinator(mutator),
                journalMarkStore = jmStore,
                journalIdentityCoordinator = JournalIdentityRefreshCoordinator(store = jmStore, publisher = graph),
                journalConfirmationStore = confirmStore,
                pushRegistration = null,
            )
            val importStore = ImportCustodyStore(Files.createDirectories(root.resolve("imports")), MemoryImportDao())

            val revokedBacklog = realImportBacklog(importStore, stores) { PairingFact.REVOKED }()
            assertTrue(revokedBacklog.refused)

            val pairedBacklog = realImportBacklog(importStore, stores) { PairingFact.PAIRED }()
            assertFalse(pairedBacklog.refused)
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
