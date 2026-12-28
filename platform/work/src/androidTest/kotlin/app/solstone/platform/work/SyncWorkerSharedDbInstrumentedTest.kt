// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import android.content.Context
import android.content.ContextWrapper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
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
import app.solstone.core.model.BundleFile
import app.solstone.core.model.BundleManifest
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.model.WireKeys
import app.solstone.core.observer.INGEST_PATH
import app.solstone.core.observer.SEGMENTS_PATH
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.HandshakeGuard
import app.solstone.core.pl.HandshakeRefusalTracker
import app.solstone.core.pl.HandshakeStop
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.JournalIdentityRefreshCoordinator
import app.solstone.core.pl.JournalVersionRefreshCoordinator
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.RefusalRecord
import app.solstone.core.pl.RefusalRecordRead
import app.solstone.core.pl.RefusalRecordStore
import app.solstone.core.pl.RelayAccessRefreshCoordinator
import app.solstone.core.segment.SealedSegment
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.core.spool.serializeManifest
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncWorkerSharedDbInstrumentedTest {
    private class HostAppContext(
        base: Context,
        private val filesRoot: File,
        private val sharedDb: SolstonePersistenceDatabase,
        private val onDbRequested: () -> Unit,
    ) : ContextWrapper(base), PersistenceDatabaseHost {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesRoot
        override fun persistenceDatabase(): SolstonePersistenceDatabase {
            onDbRequested()
            return sharedDb
        }
    }

    private class NonHostAppContext(
        base: Context,
        private val filesRoot: File,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = filesRoot
    }

    private class ThrowingFilesDirNonHostContext(
        base: Context,
        private val errorMessage: String,
    ) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun getFilesDir(): File = throw IllegalStateException(errorMessage)
    }

    private fun buildTestStores(
        pairing: PairingGeneration,
        handshakeGuard: ((PairingPublisher) -> HandshakeGuard)? = null,
    ): SyncStores {
        val home = PairedHome(
            instanceId = pairing.instanceId,
            homeLabel = "home",
            relayOrigin = null,
            caChainFingerprint = "sha256:ca-shared",
            clientCertFingerprint = pairing.clientCertFingerprint,
            observerHandle = "phone",
            deviceToken = null,
            expiresAt = null,
            state = IdentityState.PAIRED,
        )
        val cred = ClientCredential("priv", "cert", listOf("ca"))
        val endpoint = app.solstone.core.pl.DirectEndpoint("127.0.0.1", 7657)
        val committed = PairingGraphSnapshot.Committed(
            sequenceNumber = 1L,
            revisions = GraphRevisions(1L, 0L, 0L),
            home = home,
            hasDirectEndpoint = true,
            directAssociated = true,
            relayLiveEligible = false,
            directEndpoint = endpoint,
        )
        val publisher = object : PairingPublisher {
            override fun currentSnapshot(): PairingGraphSnapshot = committed
            override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle = SubscriptionHandle {}
            override fun <T> withMutationBoundary(block: () -> T): T = block()
            override fun acquireDirectLease(): PairingLease.Direct = PairingLease.Direct(committed, cred, endpoint)
            override fun acquireRelayLease(): PairingLease.Relay? = null
            override fun validateLease(lease: PairingLease): Boolean = true
            override fun installOrReplace(
                home: PairedHome,
                credential: ClientCredential,
                directEndpoint: DirectEndpoint?,
                isDirectAssociated: Boolean,
                provenance: PairingProvenance,
                directEndpoints: List<DirectEndpoint>,
            ): GraphMutationResult = error("unused")
            override fun replaceDirectEndpoints(
                expected: PairingGraphSnapshot.Committed,
                endpoints: List<DirectEndpoint>,
            ): GraphMutationResult = error("unused")
            override fun updateRelayAccess(
                expectedPairing: PairingGeneration,
                relayOrigin: String,
                deviceToken: String,
                expiresAt: String?,
            ): GraphMutationResult = error("unused")
            override fun revokeRelayAccess(expectedPairing: PairingGeneration): GraphMutationResult = error("unused")
            override fun forget(): GraphMutationResult = error("unused")
            override fun associateDirectIfProven(
                expectedPairing: PairingGeneration,
                endpoint: DirectEndpoint,
                proof: () -> Boolean,
            ): Boolean = false
        }
        val versionStore = object : JournalVersionStore {
            private var rec: JournalVersionRecord? = null
            override fun load(): JournalVersionRecord? = rec
            override fun save(record: JournalVersionRecord) { rec = record }
            override fun clear() { rec = null }
        }
        val markStore = object : JournalMarkStore {
            override fun load(): JournalMarkRecord? = null
            override fun save(record: JournalMarkRecord) = Unit
            override fun clear() = Unit
        }
        val confirmation = object : JournalConfirmationStore {
            override fun inspect(): StoreInspectResult<JournalConfirmation> =
                StoreInspectResult.Ready(JournalConfirmation(pairing.clientCertFingerprint))
            override fun confirm(fingerprint: String) = Unit
            override fun settle() = Unit
            override fun addListener(listener: () -> Unit): () -> Unit = {}
        }
        val mutator = PublisherIdentityMutatorAdapter(publisher)
        return SyncStores(
            publisher = publisher,
            pushKeys = object : PushKeyAccess {
                override fun readPushKey(generation: PairingGeneration): ByteArray? = null
                override fun obtainPushKey(generation: PairingGeneration): ObtainResult =
                    ObtainResult.Obtained(ByteArray(0))
            },
            endpointStore = object : EndpointStore {
                override fun load(): app.solstone.core.pl.DirectEndpoint = endpoint
                override fun save(endpoint: app.solstone.core.pl.DirectEndpoint) = Unit
                override fun clear() = Unit
            },
            credentialStore = object : ClientCredentialStore {
                override fun load(): ClientCredential = cred
                override fun save(credential: ClientCredential) = Unit
                override fun clear() = Unit
            },
            identityStore = object : IdentityStore {
                override fun load(): PairedHome = home
                override fun save(home: PairedHome) = Unit
                override fun clear() = Unit
            },
            identityMutator = mutator,
            journalVersionStore = versionStore,
            journalVersionCoordinator = JournalVersionRefreshCoordinator(versionStore),
            relayAccessCoordinator = RelayAccessRefreshCoordinator(mutator),
            journalMarkStore = markStore,
            journalIdentityCoordinator = JournalIdentityRefreshCoordinator(markStore, publisher = publisher),
            journalConfirmationStore = confirmation,
            handshakeGuard = handshakeGuard?.invoke(publisher),
        )
    }

    private data class SeededSpoolSegment(
        val id: String,
        val fileName: String,
        val byteSize: Int,
        val sha256: String,
    )

    private fun seedOrphanedSpoolSegment(spoolDir: File, day: String, segment: String): SeededSpoolSegment {
        val segDir = File(spoolDir, "$day/$MAIN_STREAM/$segment")
        segDir.mkdirs()
        val payload = "orphaned-payload-bytes".toByteArray()
        File(segDir, "audio.m4a").writeBytes(payload)
        val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val sealed = SealedSegment(
            stream = MAIN_STREAM,
            key = SegmentKey(day, segment),
            wireKeys = WireKeys(day, segment, 1_000L, 2_000L, "UTC", 0),
            payloads = emptyList(),
            gaps = emptyList(),
        )
        val manifest = BundleManifest(
            key = sealed.key,
            files = listOf(BundleFile("audio", "audio.m4a", sha, payload.size.toLong(), "audio/mp4", 1_000L, 2_000L)),
            gaps = emptyList(),
        )
        File(segDir, "manifest").writeText(serializeManifest(sealed, manifest))
        return SeededSpoolSegment("$day/$MAIN_STREAM/$segment", "audio.m4a", payload.size, sha)
    }

    @Test
    fun executeSyncRunUsesPersistenceDatabaseHostReconcilesSpoolAndKeepsSharedDbOpen() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = Files.createTempDirectory("sync-worker-shared-db").toFile()
        val sharedDb = Room.inMemoryDatabaseBuilder(baseContext, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val pairing = PairingGeneration("inst-shared", "sha256:client-shared")
            val stores = buildTestStores(pairing)
            val spoolDir = File(tempRoot, "spool")
            val orphaned = seedOrphanedSpoolSegment(spoolDir, "20261228", "120000_60")
            val hostDbCalls = AtomicInteger(0)
            val fallbackDbCalls = AtomicInteger(0)
            val ingestCalls = AtomicInteger(0)
            val hostContext = HostAppContext(baseContext, tempRoot, sharedDb) { hostDbCalls.incrementAndGet() }

            val fakeClient = object : PlHttpClient {
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                    maxResponseBytes: Int,
                ): HttpResponse = when {
                    method == "GET" && path == "/app/network/api/status" ->
                        HttpResponse(200, emptyMap(), ByteArray(0))
                    method == "GET" && path == "/api/system/status" ->
                        HttpResponse(200, emptyMap(), """{"capabilities":[]}""".toByteArray())
                    method == "GET" && path == "/app/network/api/clients/self" ->
                        HttpResponse(
                            200,
                            emptyMap(),
                            """{"protocol_version":1,"revision":1,"journal":{"name":"Home Journal","version":"1.2.3"},"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray(),
                        )
                    method == "PUT" && path == "/app/network/api/clients/self" ->
                        HttpResponse(
                            200,
                            emptyMap(),
                            """{"protocol_version":1,"revision":2,"journal":{"name":"Home Journal","version":"1.2.3"},"reported":null,"owner_label":null,"display_label":"Phone","updated_at":null}""".toByteArray(),
                        )
                    method == "GET" && path.startsWith(SEGMENTS_PATH) ->
                        HttpResponse(200, emptyMap(), """{"items":[],"total":0,"protocol_version":3}""".toByteArray())
                    method == "POST" && path == INGEST_PATH -> {
                        ingestCalls.incrementAndGet()
                        HttpResponse(
                            200,
                            emptyMap(),
                            """{"status":"ok","segment":"srv-shared","file_descriptors":[{"submitted":"${orphaned.fileName}","written":"${orphaned.fileName}","size":${orphaned.byteSize},"sha256":"${orphaned.sha256}","disposition":"written"}]}""".toByteArray(),
                        )
                    }
                    else -> HttpResponse(200, emptyMap(), """{"status":"ok"}""".toByteArray())
                }
            }

            val result = executeSyncRun(
                stores = stores,
                context = hostContext,
                db = null,
                spoolDir = spoolDir,
                openClient = { _, _ -> fakeClient },
                openFallbackDb = {
                    fallbackDbCalls.incrementAndGet()
                    error("fallback DB must not open when PersistenceDatabaseHost is present")
                },
            )

            assertEquals(SyncOutcome.SUCCESS, result.outcome)
            assertEquals("SyncWorker must acquire DB from PersistenceDatabaseHost once", 1, hostDbCalls.get())
            assertEquals(0, fallbackDbCalls.get())
            assertEquals("Reconciled orphaned spool segment must be drained during the same sync run", 1, ingestCalls.get())
            assertTrue("SyncWorker must not close a host-owned shared database", sharedDb.isOpen)
            val reconciledRow = sharedDb.segmentDao().segmentById(orphaned.id)
            assertNotNull(
                "SyncWorker must reconcile finalized spool segments into the shared Room DB before deliver",
                reconciledRow,
            )
            assertTrue(
                "Reconciled segment must be uploaded or evicted after ingest (was ${reconciledRow!!.state})",
                reconciledRow.state == QueueState.UPLOADED || reconciledRow.state == QueueState.EVICTED,
            )
            // Verify importDao remains usable on the same shared DB after executeSyncRun exits.
            sharedDb.importDao().all()
        } finally {
            sharedDb.close()
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun executeSyncRunClosesFallbackDbOnNormalExitStoppedGuardAndPreDeliverThrow() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val tempRoot = Files.createTempDirectory("sync-worker-fallback-db").toFile()
        val pairing = PairingGeneration("inst-fallback", "sha256:client-fallback")
        val nonHostContext = NonHostAppContext(baseContext, tempRoot)
        val normalDb = Room.inMemoryDatabaseBuilder(baseContext, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val stoppedDb = Room.inMemoryDatabaseBuilder(baseContext, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val throwingDb = Room.inMemoryDatabaseBuilder(baseContext, SolstonePersistenceDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            // 1. Normal exit without PersistenceDatabaseHost closes the fallback DB.
            val normalOpens = AtomicInteger(0)
            val normalClient = object : PlHttpClient {
                override fun request(
                    method: String,
                    path: String,
                    headers: Map<String, String>,
                    body: ByteArray?,
                    maxResponseBytes: Int,
                ): HttpResponse = when {
                    method == "GET" && path == "/app/network/api/status" ->
                        HttpResponse(200, emptyMap(), ByteArray(0))
                    method == "GET" && path == "/api/system/status" ->
                        HttpResponse(200, emptyMap(), """{"capabilities":[]}""".toByteArray())
                    else -> HttpResponse(200, emptyMap(), """{"status":"ok"}""".toByteArray())
                }
            }
            val normalResult = executeSyncRun(
                stores = buildTestStores(pairing),
                context = nonHostContext,
                db = null,
                spoolDir = File(tempRoot, "spool-normal"),
                openClient = { _, _ -> normalClient },
                openFallbackDb = {
                    normalOpens.incrementAndGet()
                    normalDb
                },
            )
            assertEquals(SyncOutcome.SUCCESS, normalResult.outcome)
            assertEquals(1, normalOpens.get())
            assertFalse("SyncWorker must close fallback DB on normal exit", normalDb.isOpen)

            // 2. Stopped HandshakeGuard returns FAILURE after fallback DB open and must still close it.
            val stoppedStore = object : RefusalRecordStore {
                override fun read(): RefusalRecordRead = RefusalRecordRead.Present(
                    RefusalRecord(
                        credential = pairing.clientCertFingerprint,
                        refusals = 3,
                        lastCountedAtMillis = 1_000L,
                        stop = HandshakeStop.TLS_ACCESS_DENIED,
                    ),
                )
                override fun write(record: RefusalRecord) = Unit
            }
            val stoppedStores = buildTestStores(pairing) { publisher ->
                HandshakeGuard(
                    tracker = HandshakeRefusalTracker(stoppedStore, wallMillis = { 2_000L }, monotonicMillis = { 2_000L }),
                    publisher = publisher,
                )
            }
            val stoppedOpens = AtomicInteger(0)
            val stoppedResult = executeSyncRun(
                stores = stoppedStores,
                context = nonHostContext,
                db = null,
                spoolDir = File(tempRoot, "spool-stopped"),
                openFallbackDb = {
                    stoppedOpens.incrementAndGet()
                    stoppedDb
                },
            )
            assertEquals(SyncOutcome.FAILURE, stoppedResult.outcome)
            assertEquals(1, stoppedOpens.get())
            assertFalse("SyncWorker must close fallback DB on guard.stopped() early return", stoppedDb.isOpen)

            // 3. Pre-deliver throw during importStoreRoot(context) after openFallbackDb must propagate
            //    and close the fallback DB via the hoisted try/finally block.
            val throwingContext = ThrowingFilesDirNonHostContext(
                baseContext,
                "simulated pre-deliver failure after fallback DB open",
            )
            val throwingOpens = AtomicInteger(0)
            try {
                executeSyncRun(
                    stores = buildTestStores(pairing),
                    context = throwingContext,
                    db = null,
                    spoolDir = File(tempRoot, "spool-throw"),
                    openFallbackDb = {
                        throwingOpens.incrementAndGet()
                        throwingDb
                    },
                )
                fail("expected simulated pre-deliver failure after fallback DB open to propagate")
            } catch (expected: IllegalStateException) {
                assertEquals("simulated pre-deliver failure after fallback DB open", expected.message)
            }
            assertEquals(1, throwingOpens.get())
            assertFalse("SyncWorker must close fallback DB on pre-deliver exception after open", throwingDb.isOpen)
        } finally {
            if (normalDb.isOpen) normalDb.close()
            if (stoppedDb.isOpen) stoppedDb.close()
            if (throwingDb.isOpen) throwingDb.close()
            tempRoot.deleteRecursively()
        }
    }
}
