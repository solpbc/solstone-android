// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.AtomicFileWriter
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.DurableTxnHook
import app.solstone.core.identity.DurableTxnStep
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.GraphRevisions
import app.solstone.core.identity.ObtainResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.identity.PairingLease
import app.solstone.core.identity.PairingPublisher
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.PersistenceIssue
import app.solstone.core.identity.PushKeyAccess
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.identity.SubscriptionHandle
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class FilePairingGraph(
    private val identityFile: File,
    private val credentialFile: File,
    private val endpointFile: File,
    private val commitMarkerFile: File,
    private val protector: SecretProtector,
    private val fileWriter: AtomicFileWriter = AtomicFileWriter.Default,
    private val stepHook: DurableTxnHook? = null,
    private val pushKeyFile: File? = null,
    private val pushKeyProtector: SecretProtector? = null,
    private val boundary: PairingBoundary? = null,
    private val prepareKeyed: (PairingGeneration) -> Boolean = { true },
    private val keyedPushKeyFile: File? = null,
) : PairingPublisher, PushKeyAccess {
    private val lock = Any()
    private var legacyOperations = 0
    private var keyedOperation = false
    private val identityStore = FileIdentityStore(identityFile, protector, fileWriter = fileWriter)
    private val credentialStore = FileClientCredentialStore(credentialFile, protector, fileWriter = fileWriter)
    private val endpointStore = FileEndpointStore(endpointFile, fileWriter = fileWriter)

    val legacyIdentity = identities(identityStore)
    val legacyCredential = credentials(credentialStore)
    val legacyEndpoints = endpoints(endpointStore)

    private val identityBakFile = File(identityFile.parentFile, "${identityFile.name}.bak")
    private val credentialBakFile = File(credentialFile.parentFile, "${credentialFile.name}.bak")
    private val endpointBakFile = File(endpointFile.parentFile, "${endpointFile.name}.bak")

    private val priorIdentityFile = File(identityFile.parentFile, "${identityFile.name}.prior")
    private val priorCredentialFile = File(credentialFile.parentFile, "${credentialFile.name}.prior")
    private val priorEndpointFile = File(endpointFile.parentFile, "${endpointFile.name}.prior")
    private val priorRecordFile = File(commitMarkerFile.parentFile, "${commitMarkerFile.name}.prior")

    private val sequenceGen = AtomicLong(0)
    private var pairingRev = 1L
    private var directRev = 1L
    private var relayRev = 1L

    private val subscribers = CopyOnWriteArrayList<GraphSubscriber>()

    @Volatile
    private var currentSnapshotState: PairingGraphSnapshot

    init {
        require((pushKeyFile == null) == (pushKeyProtector == null)) {
            "pushKeyFile and pushKeyProtector must both be null or both non-null"
        }
        require(keyedPushKeyFile == null || pushKeyProtector != null) {
            "keyedPushKeyFile requires pushKeyProtector"
        }
        currentSnapshotState = synchronized(lock) {
            try {
                if (!legacyAllowed()) {
                    check(cleanLegacyAbsence())
                    return@synchronized PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
                }
                recoverOrAdoptLocked().also { snapshot ->
                    if (snapshot !is PairingGraphSnapshot.Uncertain) {
                        cleanBackupAndStagingFiles()
                    }
                }
            } catch (_: Exception) {
                // Keep the in-flight marker and backups so a later start can retry recovery.
                PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
            }
        }
        synchronized(lock) { if (legacyAllowed()) dropStalePriorLocked() }
    }

    private fun legacyAllowed(): Boolean = !keyedOperation && (boundary?.permitsLegacy() ?: true)

    private fun cleanLegacyAbsence(): Boolean {
        val files = listOfNotNull(identityFile, credentialFile, endpointFile, identityBakFile,
            credentialBakFile, endpointBakFile, priorIdentityFile, priorCredentialFile, priorEndpointFile,
            priorRecordFile, pushKeyFile)
        val dir = commitMarkerFile.parentFile ?: return false
        if (files.any { it.parentFile != dir }) return false
        // A new installation may not have created the legacy directory yet.
        val names = dir.list()?.toSet() ?: return dir.parentFile?.list()?.contains(dir.name) == false
        if (files.any { it.name in names }) return false
        // An interrupted atomicWriteOwnerOnly can leave a wrapped credential here.
        if (names.any { it.startsWith("sec") && it.endsWith(".tmp") }) return false
        return commitMarkerFile.name !in names ||
            PairingCommitMarker.parse(commitMarkerFile)?.status == CommitMarkerStatus.ABSENT
    }

    override fun reserveLegacy(expected: PairingGeneration?): Closeable = synchronized(lock) {
        if (!legacyAllowed()) throw IOException("pairing unavailable")
        if (expected != null) {
            val current = currentSnapshotState as? PairingGraphSnapshot.Committed
            if (current?.pairing != expected || current.home.state != IdentityState.PAIRED) {
                throw IOException("pairing changed")
            }
        }
        legacyOperations++
        once { legacyOperations-- }
    }

    internal fun reserveKeyed(): Closeable = synchronized(lock) {
        if (boundary == null || keyedOperation || legacyOperations != 0 ||
            currentSnapshotState !is PairingGraphSnapshot.Absent || !cleanLegacyAbsence()
        ) throw SlotUnavailable()
        keyedOperation = true
        once { keyedOperation = false }
    }

    private fun once(release: () -> Unit): Closeable {
        val closed = AtomicBoolean()
        return Closeable {
            if (closed.compareAndSet(false, true)) synchronized(lock) { release() }
        }
    }

    val keyedSetup: KeyedSetup by lazy {
        KeyedSetup(checkNotNull(boundary).slot, ::reserveKeyed, prepare = prepareKeyed, onCleared = ::clearKeyedPushKey)
    }

    internal fun <T> legacyRead(read: () -> T): T? = synchronized(lock) {
        if (legacyAllowed()) read() else null
    }

    internal fun legacyWrite(write: () -> Unit) = synchronized(lock) {
        if (!legacyAllowed()) throw IOException("pairing unavailable")
        write()
    }

    override fun currentSnapshot(): PairingGraphSnapshot = currentSnapshotState

    override fun subscribe(observer: (PairingGraphSnapshot) -> Unit): SubscriptionHandle {
        val subscriber = GraphSubscriber(observer)
        synchronized(lock) {
            subscribers.add(subscriber)
            // Queue the initial value while the mutation lock is held. A later
            // mutation can therefore never be queued ahead of this snapshot.
            subscriber.publish(currentSnapshotState)
        }
        return SubscriptionHandle {
            if (subscribers.remove(subscriber)) subscriber.cancel()
        }
    }

    override fun <T> withMutationBoundary(block: () -> T): T = synchronized(lock) {
        block()
    }

    override fun acquireDirectLease(): PairingLease.Direct? {
        val snap = currentSnapshotState as? PairingGraphSnapshot.Committed ?: return null
        if (!snap.isDirectEligible) return null
        val cred = credentialStore.load() ?: return null
        val ep = endpointStore.load() ?: return null
        return PairingLease.Direct(snap, cred, ep)
    }

    override fun acquireDirectLeases(): List<PairingLease.Direct> = synchronized(lock) {
        val snap = currentSnapshotState as? PairingGraphSnapshot.Committed ?: return emptyList()
        if (snap.home.state != app.solstone.core.model.IdentityState.PAIRED) return emptyList()
        val cred = credentialStore.load() ?: return emptyList()
        snap.directEndpoints.map { PairingLease.Direct(snap, cred, it) }
    }

    override fun acquireRelayLease(): PairingLease.Relay? {
        val snap = currentSnapshotState as? PairingGraphSnapshot.Committed ?: return null
        if (!snap.isRelayEligible) return null
        val cred = credentialStore.load() ?: return null
        val origin = snap.home.relayOrigin ?: return null
        val token = snap.home.deviceToken ?: return null
        return PairingLease.Relay(snap, cred, origin, snap.home.instanceId, token)
    }

    override fun pinnedCaPem(expected: PairingGeneration): String? = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed
        if (current?.pairing != expected) return null
        credentialStore.load()?.caChainPem?.firstOrNull()
    }

    override fun validateLease(lease: PairingLease): Boolean {
        val snap = currentSnapshotState as? PairingGraphSnapshot.Committed ?: return false
        if (snap.pairing != lease.snapshot.pairing) return false
        if (snap.revisions.pairingRevision != lease.snapshot.revisions.pairingRevision) return false
        return when (lease) {
            is PairingLease.Direct -> snap.hasDirectEndpoint && snap.home.state == app.solstone.core.model.IdentityState.PAIRED && snap.revisions.directRouteRevision == lease.snapshot.revisions.directRouteRevision
            is PairingLease.Relay -> snap.isRelayEligible && snap.revisions.relayAccessRevision == lease.snapshot.revisions.relayAccessRevision
        }
    }

    override fun installOrReplace(
        home: PairedHome,
        credential: ClientCredential,
        directEndpoint: DirectEndpoint?,
        isDirectAssociated: Boolean,
        provenance: PairingProvenance,
        directEndpoints: List<DirectEndpoint>,
    ): GraphMutationResult = synchronized(lock) {
        installLocked(home, credential, directEndpoints.distinct(), isDirectAssociated, provenance, replacePairing = true)
    }

    override fun replaceDirectEndpoints(
        expected: PairingGraphSnapshot.Committed,
        endpoints: List<DirectEndpoint>,
    ): GraphMutationResult = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed
            ?: return GraphMutationResult.Conflict("No committed pairing")
        if (current.pairing != expected.pairing || current.revisions.pairingRevision != expected.revisions.pairingRevision || current.revisions.directRouteRevision != expected.revisions.directRouteRevision) {
            return GraphMutationResult.Conflict("Pairing changed")
        }
        if (endpoints.isEmpty()) return GraphMutationResult.Conflict("Empty address set")
        val ordered = endpoints.distinct()
        if (current.directEndpoints == ordered && current.directAssociated) return GraphMutationResult.Applied(current)
        val credential = credentialStore.load() ?: return GraphMutationResult.Conflict("Missing credential")
        installLocked(current.home, credential, ordered, true, current.provenance, replacePairing = false)
    }

    private fun installLocked(
        home: PairedHome,
        credential: ClientCredential,
        directEndpoints: List<DirectEndpoint>,
        isDirectAssociated: Boolean,
        provenance: PairingProvenance,
        replacePairing: Boolean,
    ): GraphMutationResult {
        if (!legacyAllowed()) return GraphMutationResult.Conflict("pairing unavailable")
        val directEndpoint = directEndpoints.firstOrNull()
        val op = if (!replacePairing) CommitInFlightOp.ADDRESS_UPDATE else if (currentSnapshotState is PairingGraphSnapshot.Committed) CommitInFlightOp.REPLACE else CommitInFlightOp.INSTALL
        val priorCommitted = currentSnapshotState as? PairingGraphSnapshot.Committed
        var inFlightMarker: PairingCommitMarker? = null
        var durableDecision = false
        return try {
            // Step 1: STAGING_WRITE - backup prior files when replacing a committed pairing and write IN_FLIGHT marker
            if (priorCommitted != null) {
                if (identityFile.exists()) fileWriter.write(identityBakFile, identityFile.readBytes()) else identityBakFile.delete()
                if (credentialFile.exists()) fileWriter.write(credentialBakFile, credentialFile.readBytes()) else credentialBakFile.delete()
                if (priorCommitted.hasDirectEndpoint && endpointFile.exists()) {
                    fileWriter.write(endpointBakFile, endpointFile.readBytes())
                } else {
                    endpointBakFile.delete()
                }
            }

            val stagedMarker = PairingCommitMarker(
                status = CommitMarkerStatus.IN_FLIGHT,
                inFlightOp = op,
                inFlightStep = CommitInFlightStep.STAGING_WRITE,
                priorStatus = if (priorCommitted != null) CommitMarkerStatus.COMMITTED else CommitMarkerStatus.ABSENT,
                priorInstanceId = priorCommitted?.home?.instanceId,
                priorClientCertSha256 = priorCommitted?.home?.clientCertFingerprint,
                priorHasDirectEndpoint = priorCommitted?.hasDirectEndpoint ?: false,
                priorDirectAssociated = priorCommitted?.directAssociated ?: false,
                priorHasRelayAccess = priorCommitted?.home?.let { it.relayOrigin != null && it.deviceToken != null } ?: false,
                priorIdentityChecksum = if (priorCommitted != null && identityBakFile.exists()) PairingCommitMarker.checksumOf(identityBakFile) else null,
                priorCredentialChecksum = if (priorCommitted != null && credentialBakFile.exists()) PairingCommitMarker.checksumOf(credentialBakFile) else null,
                priorEndpointChecksum = if (priorCommitted?.hasDirectEndpoint == true && endpointBakFile.exists()) PairingCommitMarker.checksumOf(endpointBakFile) else null,
                priorPairingProvenance = priorCommitted?.provenance,
            )
            writeCommitMarker(stagedMarker)
            inFlightMarker = stagedMarker
            stepHook?.onStep(DurableTxnStep.STAGING_WRITE, op.name)

            // Step 2: RENAME_REPLACE - write live files
            credentialStore.save(credential)
            identityStore.save(home)
            if (directEndpoint != null) {
                endpointStore.saveAll(directEndpoints)
            } else {
                endpointStore.clear()
            }
            stepHook?.onStep(DurableTxnStep.RENAME_REPLACE, op.name)

            // Step 3: DURABILITY_ACK
            stepHook?.onStep(DurableTxnStep.DURABILITY_ACK, op.name)

            // Step 4: READ_BACK
            val identInspect = identityStore.inspect()
            val credInspect = credentialStore.inspect()
            val epInspect = endpointStore.inspectAll()

            val identOk = identInspect is StoreInspectResult.Ready && identInspect.value == home
            val credOk = credInspect is StoreInspectResult.Ready && credInspect.value == credential
            val epOk = if (directEndpoint != null) {
                epInspect is StoreInspectResult.Ready && epInspect.value == directEndpoints
            } else {
                epInspect is StoreInspectResult.Missing
            }

            if (!identOk || !credOk || !epOk) {
                if (!rollbackInFlightLocked(stagedMarker)) {
                    return GraphMutationResult.DurabilityUncertain(IllegalStateException("Read-back and rollback failed"))
                }
                inFlightMarker = null
                stepHook?.onStep(DurableTxnStep.READ_BACK, op.name)
                return GraphMutationResult.PersistenceFailed(IllegalStateException("Read-back verification failed"))
            }
            stepHook?.onStep(DurableTxnStep.READ_BACK, op.name)

            // Step 5: DURABLE_COMMIT_DECISION
            val commitMarker = PairingCommitMarker(
                status = CommitMarkerStatus.COMMITTED,
                instanceId = home.instanceId,
                clientCertSha256 = home.clientCertFingerprint,
                hasDirectEndpoint = directEndpoint != null,
                directAssociated = directEndpoint != null && isDirectAssociated,
                hasRelayAccess = home.relayOrigin != null && home.deviceToken != null,
                identityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityFile)) { "Missing identity file before commit" },
                credentialChecksum = checkNotNull(PairingCommitMarker.checksumOf(credentialFile)) { "Missing credential file before commit" },
                endpointChecksum = if (directEndpoint != null) {
                    checkNotNull(PairingCommitMarker.checksumOf(endpointFile)) { "Missing endpoint file before commit" }
                } else {
                    null
                },
                pairingProvenance = provenance,
            )
            writeCommitMarker(commitMarker)
            durableDecision = true
            stepHook?.onStep(DurableTxnStep.DURABLE_COMMIT_DECISION, op.name)

            // Step 6: CLEANUP
            cleanBackupAndStagingFiles()
            stepHook?.onStep(DurableTxnStep.CLEANUP, op.name)

            if (replacePairing) pairingRev++
            directRev++
            if (replacePairing) relayRev++

            val newCommitted = PairingGraphSnapshot.Committed(
                sequenceNumber = sequenceGen.incrementAndGet(),
                revisions = GraphRevisions(pairingRev, directRev, relayRev),
                home = home,
                hasDirectEndpoint = directEndpoint != null,
                directAssociated = directEndpoint != null && isDirectAssociated,
                relayLiveEligible = home.relayOrigin != null && home.deviceToken != null,
                directEndpoint = directEndpoint,
                directEndpoints = directEndpoints,
                provenance = provenance,
            )
            currentSnapshotState = newCommitted
            notifySubscribers(newCommitted)
            GraphMutationResult.Applied(newCommitted)
        } catch (e: Exception) {
            if (!durableDecision) {
                val marker = inFlightMarker
                if (marker != null) {
                    if (!rollbackInFlightLocked(marker)) return GraphMutationResult.DurabilityUncertain(e)
                } else if (priorCommitted != null) {
                    cleanBackupAndStagingFiles()
                }
                GraphMutationResult.PersistenceFailed(e)
            } else {
                val recovered = PairingCommitMarker.parse(commitMarkerFile)?.let(::loadCommittedFromMarker)
                if (recovered is PairingGraphSnapshot.Committed) {
                    if (replacePairing) pairingRev++
                    directRev++
                    if (replacePairing) relayRev++
                    val committed = recovered.copy(revisions = GraphRevisions(pairingRev, directRev, relayRev))
                    currentSnapshotState = committed
                    cleanBackupAndStagingFiles()
                    notifySubscribers(committed)
                    GraphMutationResult.Applied(committed)
                } else {
                    val uncertain = PairingGraphSnapshot.Uncertain(
                        sequenceNumber = sequenceGen.incrementAndGet(),
                        reason = PersistenceIssue.PERSISTENCE_FAILED,
                    )
                    currentSnapshotState = uncertain
                    notifySubscribers(uncertain)
                    GraphMutationResult.DurabilityUncertain(e)
                }
            }
        }
    }

    private data class SingleFilePreconditions(
        val priorCredentialChecksum: String,
        val priorEndpointChecksum: String?,
    )

    private fun readSingleFilePreconditionsLocked(current: PairingGraphSnapshot.Committed): SingleFilePreconditions? {
        return try {
            if (!identityFile.exists() || !credentialFile.exists()) return null
            if (endpointFile.exists() != current.hasDirectEndpoint) return null
            val credChecksum = PairingCommitMarker.checksumOf(credentialFile) ?: return null
            val epChecksum = if (current.hasDirectEndpoint) {
                PairingCommitMarker.checksumOf(endpointFile) ?: return null
            } else {
                null
            }
            SingleFilePreconditions(credChecksum, epChecksum)
        } catch (_: Exception) {
            null
        }
    }

    private fun failUncertainLocked(cause: Throwable): GraphMutationResult.DurabilityUncertain {
        val uncertain = PairingGraphSnapshot.Uncertain(
            sequenceNumber = sequenceGen.incrementAndGet(),
            reason = PersistenceIssue.PERSISTENCE_FAILED,
        )
        currentSnapshotState = uncertain
        notifySubscribers(uncertain)
        return GraphMutationResult.DurabilityUncertain(cause)
    }

    override fun updateRelayAccess(
        expectedPairing: PairingGeneration,
        relayOrigin: String,
        deviceToken: String,
        expiresAt: String?,
    ): GraphMutationResult = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed
            ?: return GraphMutationResult.Conflict("No committed pairing")
        if (current.pairing != expectedPairing) {
            return GraphMutationResult.Conflict("Pairing mismatch")
        }
        if (current.home.relayOrigin == relayOrigin &&
            current.home.deviceToken == deviceToken &&
            current.home.expiresAt == expiresAt &&
            current.relayLiveEligible
        ) {
            return GraphMutationResult.Applied(current)
        }

        val preconditions = readSingleFilePreconditionsLocked(current)
            ?: return failUncertainLocked(IllegalStateException("Committed pairing files missing or unreadable"))

        val updatedHome = current.home.copy(
            relayOrigin = relayOrigin,
            deviceToken = deviceToken,
            expiresAt = expiresAt,
        )
        var inFlightMarker: PairingCommitMarker? = null
        var durableDecision = false
        try {
            fileWriter.write(identityBakFile, identityFile.readBytes())
            val priorIdentityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityBakFile)) {
                "Missing identity backup checksum"
            }
            val stagedMarker = PairingCommitMarker(
                status = CommitMarkerStatus.IN_FLIGHT,
                inFlightOp = CommitInFlightOp.ACCESS_UPDATE,
                inFlightStep = CommitInFlightStep.STAGING_WRITE,
                priorStatus = CommitMarkerStatus.COMMITTED,
                priorInstanceId = current.home.instanceId,
                priorClientCertSha256 = current.home.clientCertFingerprint,
                priorHasDirectEndpoint = current.hasDirectEndpoint,
                priorDirectAssociated = current.directAssociated,
                priorHasRelayAccess = current.home.relayOrigin != null && current.home.deviceToken != null,
                priorIdentityChecksum = priorIdentityChecksum,
                priorCredentialChecksum = preconditions.priorCredentialChecksum,
                priorEndpointChecksum = preconditions.priorEndpointChecksum,
                priorPairingProvenance = current.provenance,
            )
            writeCommitMarker(stagedMarker)
            inFlightMarker = stagedMarker
            stepHook?.onStep(DurableTxnStep.STAGING_WRITE, CommitInFlightOp.ACCESS_UPDATE.name)

            identityStore.save(updatedHome)
            stepHook?.onStep(DurableTxnStep.RENAME_REPLACE, CommitInFlightOp.ACCESS_UPDATE.name)
            stepHook?.onStep(DurableTxnStep.DURABILITY_ACK, CommitInFlightOp.ACCESS_UPDATE.name)

            val inspect = identityStore.inspect()
            if (inspect !is StoreInspectResult.Ready || inspect.value != updatedHome) {
                if (!rollbackInFlightLocked(stagedMarker)) {
                    return GraphMutationResult.DurabilityUncertain(IllegalStateException("Relay access read-back and rollback failed"))
                }
                inFlightMarker = null
                stepHook?.onStep(DurableTxnStep.READ_BACK, CommitInFlightOp.ACCESS_UPDATE.name)
                return GraphMutationResult.PersistenceFailed(IllegalStateException("Relay access readback failed"))
            }
            stepHook?.onStep(DurableTxnStep.READ_BACK, CommitInFlightOp.ACCESS_UPDATE.name)

            val marker = PairingCommitMarker(
                status = CommitMarkerStatus.COMMITTED,
                instanceId = updatedHome.instanceId,
                clientCertSha256 = updatedHome.clientCertFingerprint,
                hasDirectEndpoint = current.hasDirectEndpoint,
                directAssociated = current.directAssociated,
                hasRelayAccess = true,
                identityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityFile)) { "Missing identity file before commit" },
                credentialChecksum = checkNotNull(PairingCommitMarker.checksumOf(credentialFile)) { "Missing credential file before commit" },
                endpointChecksum = if (current.hasDirectEndpoint) {
                    checkNotNull(PairingCommitMarker.checksumOf(endpointFile)) { "Missing endpoint file before commit" }
                } else {
                    null
                },
                pairingProvenance = current.provenance,
            )
            writeCommitMarker(marker)
            durableDecision = true
            stepHook?.onStep(DurableTxnStep.DURABLE_COMMIT_DECISION, CommitInFlightOp.ACCESS_UPDATE.name)

            cleanBackupAndStagingFiles()
            stepHook?.onStep(DurableTxnStep.CLEANUP, CommitInFlightOp.ACCESS_UPDATE.name)

            relayRev++
            val updatedSnapshot = current.copy(
                sequenceNumber = sequenceGen.incrementAndGet(),
                revisions = GraphRevisions(pairingRev, directRev, relayRev),
                home = updatedHome,
                relayLiveEligible = true,
            )
            currentSnapshotState = updatedSnapshot
            notifySubscribers(updatedSnapshot)
            GraphMutationResult.Applied(updatedSnapshot)
        } catch (e: Exception) {
            if (!durableDecision) {
                val marker = inFlightMarker
                if (marker != null) {
                    if (!rollbackInFlightLocked(marker)) return GraphMutationResult.DurabilityUncertain(e)
                } else {
                    cleanBackupAndStagingFiles()
                }
                GraphMutationResult.PersistenceFailed(e)
            } else {
                val recovered = PairingCommitMarker.parse(commitMarkerFile)?.let(::loadCommittedFromMarker)
                if (recovered is PairingGraphSnapshot.Committed) {
                    relayRev++
                    val committed = recovered.copy(
                        sequenceNumber = sequenceGen.incrementAndGet(),
                        revisions = GraphRevisions(pairingRev, directRev, relayRev),
                        relayLiveEligible = true,
                    )
                    currentSnapshotState = committed
                    cleanBackupAndStagingFiles()
                    notifySubscribers(committed)
                    GraphMutationResult.Applied(committed)
                } else {
                    failUncertainLocked(e)
                }
            }
        }
    }

    override fun revokeRelayAccess(
        expectedPairing: PairingGeneration,
    ): GraphMutationResult = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed
            ?: return GraphMutationResult.Conflict("No committed pairing")
        if (current.pairing != expectedPairing) {
            return GraphMutationResult.Conflict("Pairing mismatch")
        }
        if (current.home.relayOrigin == null &&
            current.home.deviceToken == null &&
            current.home.expiresAt == null &&
            !current.relayLiveEligible
        ) {
            return GraphMutationResult.Applied(current)
        }

        val preconditions = readSingleFilePreconditionsLocked(current)
            ?: return failUncertainLocked(IllegalStateException("Committed pairing files missing or unreadable"))

        // Immediately disable live relay without advancing pairing or direct route revision.
        relayRev++
        val liveDisabledSnapshot = current.copy(
            sequenceNumber = sequenceGen.incrementAndGet(),
            revisions = GraphRevisions(pairingRev, directRev, relayRev),
            relayLiveEligible = false,
        )
        currentSnapshotState = liveDisabledSnapshot
        notifySubscribers(liveDisabledSnapshot)

        val strippedHome = current.home.copy(
            relayOrigin = null,
            deviceToken = null,
            expiresAt = null,
        )
        var inFlightMarker: PairingCommitMarker? = null
        var durableDecision = false
        try {
            fileWriter.write(identityBakFile, identityFile.readBytes())
            val priorIdentityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityBakFile)) {
                "Missing identity backup checksum"
            }
            val stagedMarker = PairingCommitMarker(
                status = CommitMarkerStatus.IN_FLIGHT,
                inFlightOp = CommitInFlightOp.REVOKE_ACCESS,
                inFlightStep = CommitInFlightStep.STAGING_WRITE,
                priorStatus = CommitMarkerStatus.COMMITTED,
                priorInstanceId = current.home.instanceId,
                priorClientCertSha256 = current.home.clientCertFingerprint,
                priorHasDirectEndpoint = current.hasDirectEndpoint,
                priorDirectAssociated = current.directAssociated,
                priorHasRelayAccess = current.home.relayOrigin != null && current.home.deviceToken != null,
                priorIdentityChecksum = priorIdentityChecksum,
                priorCredentialChecksum = preconditions.priorCredentialChecksum,
                priorEndpointChecksum = preconditions.priorEndpointChecksum,
                priorPairingProvenance = current.provenance,
            )
            writeCommitMarker(stagedMarker)
            inFlightMarker = stagedMarker
            stepHook?.onStep(DurableTxnStep.STAGING_WRITE, CommitInFlightOp.REVOKE_ACCESS.name)

            identityStore.save(strippedHome)
            stepHook?.onStep(DurableTxnStep.RENAME_REPLACE, CommitInFlightOp.REVOKE_ACCESS.name)
            stepHook?.onStep(DurableTxnStep.DURABILITY_ACK, CommitInFlightOp.REVOKE_ACCESS.name)

            val inspect = identityStore.inspect()
            if (inspect !is StoreInspectResult.Ready || inspect.value != strippedHome) {
                if (!rollbackInFlightLocked(stagedMarker)) {
                    return GraphMutationResult.DurabilityUncertain(IllegalStateException("Relay revocation read-back and rollback failed"))
                }
                inFlightMarker = null
                stepHook?.onStep(DurableTxnStep.READ_BACK, CommitInFlightOp.REVOKE_ACCESS.name)
                return GraphMutationResult.PersistenceFailed(IllegalStateException("Relay revocation readback failed"))
            }
            stepHook?.onStep(DurableTxnStep.READ_BACK, CommitInFlightOp.REVOKE_ACCESS.name)

            val marker = PairingCommitMarker(
                status = CommitMarkerStatus.COMMITTED,
                instanceId = strippedHome.instanceId,
                clientCertSha256 = strippedHome.clientCertFingerprint,
                hasDirectEndpoint = current.hasDirectEndpoint,
                directAssociated = current.directAssociated,
                hasRelayAccess = false,
                identityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityFile)) { "Missing identity file before commit" },
                credentialChecksum = checkNotNull(PairingCommitMarker.checksumOf(credentialFile)) { "Missing credential file before commit" },
                endpointChecksum = if (current.hasDirectEndpoint) {
                    checkNotNull(PairingCommitMarker.checksumOf(endpointFile)) { "Missing endpoint file before commit" }
                } else {
                    null
                },
                pairingProvenance = current.provenance,
            )
            writeCommitMarker(marker)
            durableDecision = true
            stepHook?.onStep(DurableTxnStep.DURABLE_COMMIT_DECISION, CommitInFlightOp.REVOKE_ACCESS.name)

            cleanBackupAndStagingFiles()
            stepHook?.onStep(DurableTxnStep.CLEANUP, CommitInFlightOp.REVOKE_ACCESS.name)

            val strippedSnapshot = liveDisabledSnapshot.copy(
                sequenceNumber = sequenceGen.incrementAndGet(),
                home = strippedHome,
            )
            currentSnapshotState = strippedSnapshot
            notifySubscribers(strippedSnapshot)
            GraphMutationResult.Applied(strippedSnapshot)
        } catch (e: Exception) {
            if (!durableDecision) {
                val marker = inFlightMarker
                if (marker != null) {
                    if (!rollbackInFlightLocked(marker)) return GraphMutationResult.DurabilityUncertain(e)
                } else {
                    cleanBackupAndStagingFiles()
                }
                GraphMutationResult.PersistenceFailed(e)
            } else {
                val recovered = PairingCommitMarker.parse(commitMarkerFile)?.let(::loadCommittedFromMarker)
                if (recovered is PairingGraphSnapshot.Committed) {
                    val stripped = recovered.copy(
                        sequenceNumber = sequenceGen.incrementAndGet(),
                        revisions = liveDisabledSnapshot.revisions,
                        relayLiveEligible = false,
                    )
                    currentSnapshotState = stripped
                    cleanBackupAndStagingFiles()
                    notifySubscribers(stripped)
                    GraphMutationResult.Applied(stripped)
                } else {
                    failUncertainLocked(e)
                }
            }
        }
    }

    override fun revokePairing(expectedPairing: PairingGeneration): GraphMutationResult = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed
            ?: return GraphMutationResult.Conflict("No committed pairing")
        if (current.pairing != expectedPairing) {
            return GraphMutationResult.Conflict("Pairing mismatch")
        }
        if (current.home.state == IdentityState.REVOKED) return GraphMutationResult.Applied(current)

        val preconditions = readSingleFilePreconditionsLocked(current)
            ?: return failUncertainLocked(IllegalStateException("Committed pairing files missing or unreadable"))

        val revokedHome = current.home.copy(state = IdentityState.REVOKED)
        var inFlightMarker: PairingCommitMarker? = null
        var durableDecision = false
        try {
            fileWriter.write(identityBakFile, identityFile.readBytes())
            val priorIdentityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityBakFile)) {
                "Missing identity backup checksum"
            }
            val stagedMarker = PairingCommitMarker(
                status = CommitMarkerStatus.IN_FLIGHT,
                inFlightOp = CommitInFlightOp.REVOKE_PAIRING,
                inFlightStep = CommitInFlightStep.STAGING_WRITE,
                priorStatus = CommitMarkerStatus.COMMITTED,
                priorInstanceId = current.home.instanceId,
                priorClientCertSha256 = current.home.clientCertFingerprint,
                priorHasDirectEndpoint = current.hasDirectEndpoint,
                priorDirectAssociated = current.directAssociated,
                priorHasRelayAccess = current.home.relayOrigin != null && current.home.deviceToken != null,
                priorIdentityChecksum = priorIdentityChecksum,
                priorCredentialChecksum = preconditions.priorCredentialChecksum,
                priorEndpointChecksum = preconditions.priorEndpointChecksum,
                priorPairingProvenance = current.provenance,
            )
            writeCommitMarker(stagedMarker)
            inFlightMarker = stagedMarker
            stepHook?.onStep(DurableTxnStep.STAGING_WRITE, CommitInFlightOp.REVOKE_PAIRING.name)

            identityStore.save(revokedHome)
            stepHook?.onStep(DurableTxnStep.RENAME_REPLACE, CommitInFlightOp.REVOKE_PAIRING.name)
            stepHook?.onStep(DurableTxnStep.DURABILITY_ACK, CommitInFlightOp.REVOKE_PAIRING.name)

            val inspect = identityStore.inspect()
            if (inspect !is StoreInspectResult.Ready || inspect.value != revokedHome) {
                // Once REVOKE_PAIRING is in-flight, never roll back to PAIRED; leave recovery material for roll-forward.
                return failUncertainLocked(IllegalStateException("Revoked state readback failed"))
            }
            stepHook?.onStep(DurableTxnStep.READ_BACK, CommitInFlightOp.REVOKE_PAIRING.name)

            writeCommitMarker(
                PairingCommitMarker(
                    status = CommitMarkerStatus.COMMITTED,
                    instanceId = revokedHome.instanceId,
                    clientCertSha256 = revokedHome.clientCertFingerprint,
                    hasDirectEndpoint = current.hasDirectEndpoint,
                    directAssociated = current.directAssociated,
                    hasRelayAccess = revokedHome.relayOrigin != null && revokedHome.deviceToken != null,
                    identityChecksum = checkNotNull(PairingCommitMarker.checksumOf(identityFile)) { "Missing identity file before commit" },
                    credentialChecksum = checkNotNull(PairingCommitMarker.checksumOf(credentialFile)) { "Missing credential file before commit" },
                    endpointChecksum = if (current.hasDirectEndpoint) {
                        checkNotNull(PairingCommitMarker.checksumOf(endpointFile)) { "Missing endpoint file before commit" }
                    } else {
                        null
                    },
                    pairingProvenance = current.provenance,
                ),
            )
            durableDecision = true
            stepHook?.onStep(DurableTxnStep.DURABLE_COMMIT_DECISION, CommitInFlightOp.REVOKE_PAIRING.name)

            cleanBackupAndStagingFiles()
            stepHook?.onStep(DurableTxnStep.CLEANUP, CommitInFlightOp.REVOKE_PAIRING.name)

            // Every lease and every snapshot taken before the stop is obsolete.
            pairingRev++
            directRev++
            relayRev++
            val revoked = current.copy(
                sequenceNumber = sequenceGen.incrementAndGet(),
                revisions = GraphRevisions(pairingRev, directRev, relayRev),
                home = revokedHome,
            )
            currentSnapshotState = revoked
            notifySubscribers(revoked)
            GraphMutationResult.Applied(revoked)
        } catch (e: Exception) {
            if (!durableDecision) {
                if (inFlightMarker == null) {
                    cleanBackupAndStagingFiles()
                    GraphMutationResult.PersistenceFailed(e)
                } else {
                    // Never roll back an in-flight revocation; keep IN_FLIGHT + backup for startup roll-forward.
                    failUncertainLocked(e)
                }
            } else {
                val recovered = PairingCommitMarker.parse(commitMarkerFile)?.let(::loadCommittedFromMarker)
                if (recovered is PairingGraphSnapshot.Committed) {
                    pairingRev++
                    directRev++
                    relayRev++
                    val committed = recovered.copy(
                        sequenceNumber = sequenceGen.incrementAndGet(),
                        revisions = GraphRevisions(pairingRev, directRev, relayRev),
                        relayLiveEligible = current.relayLiveEligible && recovered.relayLiveEligible,
                    )
                    currentSnapshotState = committed
                    cleanBackupAndStagingFiles()
                    notifySubscribers(committed)
                    GraphMutationResult.Applied(committed)
                } else {
                    failUncertainLocked(e)
                }
            }
        }
    }

    override fun forget(): GraphMutationResult = synchronized(lock) {
        if (!legacyAllowed()) return GraphMutationResult.Conflict("pairing unavailable")
        val priorCommitted = currentSnapshotState as? PairingGraphSnapshot.Committed
        var inFlightMarker: PairingCommitMarker? = null
        var durableDecision = false
        try {
            // Step 1: STAGING_WRITE - backup live files when committed and write IN_FLIGHT(FORGET)
            if (priorCommitted != null) {
                if (identityFile.exists()) fileWriter.write(identityBakFile, identityFile.readBytes()) else identityBakFile.delete()
                if (credentialFile.exists()) fileWriter.write(credentialBakFile, credentialFile.readBytes()) else credentialBakFile.delete()
                if (priorCommitted.hasDirectEndpoint && endpointFile.exists()) {
                    fileWriter.write(endpointBakFile, endpointFile.readBytes())
                } else {
                    endpointBakFile.delete()
                }
            }

            val stagedMarker = PairingCommitMarker(
                status = CommitMarkerStatus.IN_FLIGHT,
                inFlightOp = CommitInFlightOp.FORGET,
                inFlightStep = CommitInFlightStep.STAGING_WRITE,
                priorStatus = if (priorCommitted != null) CommitMarkerStatus.COMMITTED else CommitMarkerStatus.ABSENT,
                priorInstanceId = priorCommitted?.home?.instanceId,
                priorClientCertSha256 = priorCommitted?.home?.clientCertFingerprint,
                priorHasDirectEndpoint = priorCommitted?.hasDirectEndpoint ?: false,
                priorDirectAssociated = priorCommitted?.directAssociated ?: false,
                priorHasRelayAccess = priorCommitted?.home?.let { it.relayOrigin != null && it.deviceToken != null } ?: false,
                priorIdentityChecksum = if (priorCommitted != null && identityBakFile.exists()) PairingCommitMarker.checksumOf(identityBakFile) else null,
                priorCredentialChecksum = if (priorCommitted != null && credentialBakFile.exists()) PairingCommitMarker.checksumOf(credentialBakFile) else null,
                priorEndpointChecksum = if (priorCommitted?.hasDirectEndpoint == true && endpointBakFile.exists()) PairingCommitMarker.checksumOf(endpointBakFile) else null,
                priorPairingProvenance = priorCommitted?.provenance,
            )
            writeCommitMarker(stagedMarker)
            inFlightMarker = stagedMarker
            stepHook?.onStep(DurableTxnStep.STAGING_WRITE, CommitInFlightOp.FORGET.name)

            // Step 2: DURABLE_COMMIT_DECISION - write ABSENT marker
            writeCommitMarker(PairingCommitMarker.absent())
            durableDecision = true
            stepHook?.onStep(DurableTxnStep.DURABLE_COMMIT_DECISION, CommitInFlightOp.FORGET.name)

            // Step 3: RENAME_REPLACE - delete artifacts
            pushKeyFile?.delete()
            identityStore.clear()
            credentialStore.clear()
            endpointStore.clear()
            stepHook?.onStep(DurableTxnStep.RENAME_REPLACE, CommitInFlightOp.FORGET.name)

            // Step 4: CLEANUP
            cleanBackupAndStagingFiles()
            deletePriorFilesLocked()
            stepHook?.onStep(DurableTxnStep.CLEANUP, CommitInFlightOp.FORGET.name)

            pairingRev++
            directRev++
            relayRev++

            val absent = PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
            currentSnapshotState = absent
            notifySubscribers(absent)
            GraphMutationResult.Cleared(absent)
        } catch (e: Exception) {
            if (durableDecision) {
                cleanBackupAndStagingFiles()
                deletePriorFilesLocked()
                pushKeyFile?.delete()
                identityStore.clear()
                credentialStore.clear()
                endpointStore.clear()
                pairingRev++
                directRev++
                relayRev++
                val absent = PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
                currentSnapshotState = absent
                notifySubscribers(absent)
                GraphMutationResult.Cleared(absent)
            } else {
                val marker = inFlightMarker
                if (marker != null) {
                    if (!rollbackInFlightLocked(marker)) return GraphMutationResult.DurabilityUncertain(e)
                } else if (priorCommitted != null) {
                    // Backup or IN_FLIGHT write failed before any live file or marker changed.
                    cleanBackupAndStagingFiles()
                }
                GraphMutationResult.PersistenceFailed(e)
            }
        }
    }

    fun clearKeyedPushKey() {
        synchronized(lock) {
            keyedPushKeyFile?.delete()
        }
    }

    private fun activePushKeyFileLocked(generation: PairingGeneration): File? {
        val snap = currentSnapshotState as? PairingGraphSnapshot.Committed
        if (snap != null) {
            return if (snap.pairing == generation) pushKeyFile else null
        }
        if (currentSnapshotState is PairingGraphSnapshot.Absent && boundary != null && keyedPushKeyFile != null) {
            val keyed = keyedSetup.confirmedPairing()
            if (keyed != null && keyed.pairing == generation) return keyedPushKeyFile
        }
        return null
    }

    override fun readPushKey(generation: PairingGeneration): ByteArray? = synchronized(lock) {
        val file = activePushKeyFileLocked(generation) ?: return null
        val parsed = readPushKeyFileLocked(file) ?: return null
        if (parsed.generation != generation) return null
        parsed.keyBytes
    }

    override fun obtainPushKey(generation: PairingGeneration): ObtainResult = synchronized(lock) {
        val prot = pushKeyProtector
        if (pushKeyFile == null || prot == null) {
            return ObtainResult.Failed(IllegalStateException("push key store is not configured"))
        }
        val file = activePushKeyFileLocked(generation) ?: return ObtainResult.Refused
        val existing = readPushKeyFileLocked(file)
        if (existing != null && existing.generation == generation) {
            return ObtainResult.Obtained(existing.keyBytes)
        }

        val keyBytes = ByteArray(32)
        java.security.SecureRandom().nextBytes(keyBytes)
        val payload = encodePushKeyPayload(generation, keyBytes)
        try {
            val wrapped = prot.protect(payload)
            fileWriter.write(file, WRAP_MARKER + wrapped)
            ObtainResult.Obtained(keyBytes)
        } catch (e: Exception) {
            ObtainResult.Failed(e)
        }
    }

    private data class ParsedPushKeyPayload(
        val generation: PairingGeneration,
        val keyBytes: ByteArray,
    )

    private fun readPushKeyFileLocked(file: File): ParsedPushKeyPayload? {
        val prot = pushKeyProtector ?: return null
        if (!file.exists()) return null
        val bytes = try { file.readBytes() } catch (_: Exception) { return null }
        if (!bytes.startsWithMarker()) return null
        val wrapped = bytes.copyOfRange(WRAP_MARKER.size, bytes.size)
        val payload = try { prot.unprotect(wrapped) } catch (_: Exception) { return null }
        return parsePushKeyPayload(payload)
    }

    private fun parsePushKeyPayload(payload: ByteArray): ParsedPushKeyPayload? {
        if (payload.size < 6 + 2 + 2 + 32) return null
        val magic = "SOLPK1".toByteArray(Charsets.US_ASCII)
        if (!payload.copyOfRange(0, 6).contentEquals(magic)) return null
        var offset = 6
        if (offset + 2 > payload.size) return null
        val instLen = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
        offset += 2
        if (offset + instLen > payload.size) return null
        val instanceId = String(payload, offset, instLen, Charsets.UTF_8)
        offset += instLen

        if (offset + 2 > payload.size) return null
        val certLen = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
        offset += 2
        if (offset + certLen > payload.size) return null
        val certFingerprint = String(payload, offset, certLen, Charsets.UTF_8)
        offset += certLen

        if (payload.size - offset != 32) return null
        val keyBytes = payload.copyOfRange(offset, offset + 32)
        return ParsedPushKeyPayload(PairingGeneration(instanceId, certFingerprint), keyBytes)
    }

    private fun encodePushKeyPayload(generation: PairingGeneration, keyBytes: ByteArray): ByteArray {
        require(keyBytes.size == 32)
        val magic = "SOLPK1".toByteArray(Charsets.US_ASCII)
        val instBytes = generation.instanceId.toByteArray(Charsets.UTF_8)
        val certBytes = generation.clientCertFingerprint.toByteArray(Charsets.UTF_8)
        val out = ByteArray(6 + 2 + instBytes.size + 2 + certBytes.size + 32)
        System.arraycopy(magic, 0, out, 0, 6)
        var offset = 6
        out[offset] = ((instBytes.size shr 8) and 0xFF).toByte()
        out[offset + 1] = (instBytes.size and 0xFF).toByte()
        offset += 2
        System.arraycopy(instBytes, 0, out, offset, instBytes.size)
        offset += instBytes.size

        out[offset] = ((certBytes.size shr 8) and 0xFF).toByte()
        out[offset + 1] = (certBytes.size and 0xFF).toByte()
        offset += 2
        System.arraycopy(certBytes, 0, out, offset, certBytes.size)
        offset += certBytes.size

        System.arraycopy(keyBytes, 0, out, offset, 32)
        return out
    }

    override fun associateDirectIfProven(
        expectedPairing: PairingGeneration,
        endpoint: DirectEndpoint,
        proof: () -> Boolean,
    ): Boolean = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed ?: return false
        if (current.pairing != expectedPairing) return false

        val proven = try {
            proof()
        } catch (_: Exception) {
            false
        }
        if (!proven) return false

        if (current.directAssociated && endpoint in current.directEndpoints) return true
        val credential = credentialStore.load() ?: return false
        val endpoints = current.directEndpoints.ifEmpty { listOf(endpoint) }
        val result = installLocked(current.home, credential, endpoints, true, current.provenance, replacePairing = false)
        result is GraphMutationResult.Applied
    }

    private fun recoverOrAdoptLocked(): PairingGraphSnapshot {
        val markerExists = commitMarkerFile.exists()
        val marker = PairingCommitMarker.parse(commitMarkerFile)
        if (marker == null) {
            if (markerExists) {
                return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
            }
            return adoptLegacyLocked()
        }

        if (marker.status == CommitMarkerStatus.IN_FLIGHT) {
            if (marker.inFlightOp == CommitInFlightOp.REVOKE_PAIRING) {
                return completeInFlightRevokePairingLocked(marker)
            }
            restorePriorFromBackupLocked(marker)
            val restoredMarker = PairingCommitMarker.parse(commitMarkerFile)
                ?: return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
            if (restoredMarker.status == CommitMarkerStatus.ABSENT) {
                return PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
            }
            return loadCommittedFromMarker(restoredMarker)
        }

        if (marker.status == CommitMarkerStatus.ABSENT) {
            cleanBackupAndStagingFiles()
            pushKeyFile?.delete()
            identityFile.delete()
            credentialFile.delete()
            endpointFile.delete()
            return PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
        }

        if (marker.status == CommitMarkerStatus.UNCERTAIN) {
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        return loadCommittedFromMarker(marker)
    }

    private fun completeInFlightRevokePairingLocked(marker: PairingCommitMarker): PairingGraphSnapshot {
        fun uncertain() = PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)

        if (marker.status != CommitMarkerStatus.IN_FLIGHT || marker.inFlightOp != CommitInFlightOp.REVOKE_PAIRING) {
            return uncertain()
        }
        if (marker.priorStatus != CommitMarkerStatus.COMMITTED) return uncertain()
        val priorInstanceId = marker.priorInstanceId ?: return uncertain()
        val priorClientCertSha256 = marker.priorClientCertSha256 ?: return uncertain()
        val priorIdentityChecksum = marker.priorIdentityChecksum ?: return uncertain()
        val priorCredentialChecksum = marker.priorCredentialChecksum ?: return uncertain()
        if (marker.priorDirectAssociated && !marker.priorHasDirectEndpoint) return uncertain()
        val priorEndpointChecksum = marker.priorEndpointChecksum
        if (marker.priorHasDirectEndpoint && priorEndpointChecksum == null) return uncertain()
        if (!marker.priorHasDirectEndpoint && priorEndpointChecksum != null) return uncertain()

        if (!credentialFile.exists() || PairingCommitMarker.checksumOf(credentialFile) != priorCredentialChecksum) {
            return uncertain()
        }
        val credInspect = credentialStore.inspect()
        if (credInspect !is StoreInspectResult.Ready ||
            !certFingerprintMatches(credInspect.value.clientCertPem, priorClientCertSha256)
        ) {
            return uncertain()
        }

        val epInspect = endpointStore.inspectAll()
        val epValid = if (marker.priorHasDirectEndpoint) {
            endpointFile.exists() &&
                PairingCommitMarker.checksumOf(endpointFile) == priorEndpointChecksum &&
                epInspect is StoreInspectResult.Ready
        } else {
            !endpointFile.exists() && epInspect is StoreInspectResult.Missing
        }
        if (!epValid) return uncertain()

        if (!identityBakFile.exists() || PairingCommitMarker.checksumOf(identityBakFile) != priorIdentityChecksum) {
            return uncertain()
        }
        val priorInspect = FileIdentityStore(identityBakFile, protector, fileWriter = fileWriter).inspect()
        if (priorInspect !is StoreInspectResult.Ready) return uncertain()
        val priorHome = priorInspect.value
        val priorRelayPresent = priorHome.relayOrigin != null && priorHome.deviceToken != null
        if (priorHome.instanceId != priorInstanceId ||
            priorHome.clientCertFingerprint != priorClientCertSha256 ||
            priorRelayPresent != marker.priorHasRelayAccess
        ) {
            return uncertain()
        }

        val revokedHome = priorHome.copy(state = IdentityState.REVOKED)
        val liveInspect = identityStore.inspect()
        if (liveInspect !is StoreInspectResult.Ready || liveInspect.value != revokedHome) {
            identityStore.save(revokedHome)
            val verified = identityStore.inspect()
            if (verified !is StoreInspectResult.Ready || verified.value != revokedHome) {
                return uncertain()
            }
        }

        val revokedIdentityChecksum = PairingCommitMarker.checksumOf(identityFile) ?: return uncertain()
        val committedMarker = PairingCommitMarker(
            status = CommitMarkerStatus.COMMITTED,
            instanceId = revokedHome.instanceId,
            clientCertSha256 = revokedHome.clientCertFingerprint,
            hasDirectEndpoint = marker.priorHasDirectEndpoint,
            directAssociated = marker.priorDirectAssociated,
            hasRelayAccess = marker.priorHasRelayAccess,
            identityChecksum = revokedIdentityChecksum,
            credentialChecksum = priorCredentialChecksum,
            endpointChecksum = priorEndpointChecksum,
            pairingProvenance = marker.priorPairingProvenance ?: PairingProvenance.UNKNOWN_LEGACY,
        )
        writeCommitMarker(committedMarker)
        return loadCommittedFromMarker(committedMarker)
    }

    private fun loadCommittedFromMarker(marker: PairingCommitMarker): PairingGraphSnapshot {
        if (marker.status != CommitMarkerStatus.COMMITTED) {
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }
        val identInspect = identityStore.inspect()
        val credInspect = credentialStore.inspect()
        val epInspect = endpointStore.inspectAll()

        if (identInspect !is StoreInspectResult.Ready || credInspect !is StoreInspectResult.Ready) {
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        val home = identInspect.value
        val credential = credInspect.value
        val identMatches = PairingCommitMarker.checksumOf(identityFile) == marker.identityChecksum
        val credMatches = PairingCommitMarker.checksumOf(credentialFile) == marker.credentialChecksum
        val pairingMatches = marker.instanceId == home.instanceId &&
            marker.clientCertSha256 == home.clientCertFingerprint &&
            certFingerprintMatches(credential.clientCertPem, home.clientCertFingerprint)
        if (!identMatches || !credMatches || !pairingMatches) {
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        val epPresent = epInspect is StoreInspectResult.Ready
        val epMatches = epPresent == marker.hasDirectEndpoint &&
            if (epPresent) {
                PairingCommitMarker.checksumOf(endpointFile) == marker.endpointChecksum
            } else {
                !endpointFile.exists() && epInspect is StoreInspectResult.Missing && marker.endpointChecksum == null
            }
        val relayPresent = home.relayOrigin != null && home.deviceToken != null
        if (!epMatches || relayPresent != marker.hasRelayAccess || (marker.directAssociated && !epPresent)) {
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        return PairingGraphSnapshot.Committed(
            sequenceNumber = sequenceGen.incrementAndGet(),
            revisions = GraphRevisions(pairingRev, directRev, relayRev),
            home = home,
            hasDirectEndpoint = epPresent,
            directAssociated = marker.directAssociated,
            relayLiveEligible = marker.hasRelayAccess,
            directEndpoint = (epInspect as? StoreInspectResult.Ready)?.value?.firstOrNull(),
            directEndpoints = (epInspect as? StoreInspectResult.Ready)?.value.orEmpty(),
            provenance = marker.pairingProvenance ?: PairingProvenance.UNKNOWN_LEGACY,
        )
    }

    private fun adoptLegacyLocked(): PairingGraphSnapshot {
        val identInspect = identityStore.inspect()
        val credInspect = credentialStore.inspect()
        val epInspect = endpointStore.inspectAll()

        if (identInspect is StoreInspectResult.Missing && credInspect is StoreInspectResult.Missing && epInspect is StoreInspectResult.Missing) {
            writeCommitMarker(PairingCommitMarker.absent())
            return PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
        }

        if (identInspect !is StoreInspectResult.Ready || credInspect !is StoreInspectResult.Ready) {
            writeCommitMarker(PairingCommitMarker.uncertain())
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        val home = identInspect.value
        val cred = credInspect.value

        if (!certFingerprintMatches(cred.clientCertPem, home.clientCertFingerprint)) {
            writeCommitMarker(PairingCommitMarker.uncertain())
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        if (epInspect is StoreInspectResult.Unreadable) {
            writeCommitMarker(PairingCommitMarker.uncertain())
            return PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        }

        val epPresent = epInspect is StoreInspectResult.Ready
        val marker = PairingCommitMarker(
            status = CommitMarkerStatus.COMMITTED,
            instanceId = home.instanceId,
            clientCertSha256 = home.clientCertFingerprint,
            hasDirectEndpoint = epPresent,
            directAssociated = false,
            hasRelayAccess = home.relayOrigin != null && home.deviceToken != null,
            identityChecksum = PairingCommitMarker.checksumOf(identityFile),
            credentialChecksum = PairingCommitMarker.checksumOf(credentialFile),
            endpointChecksum = if (epPresent) PairingCommitMarker.checksumOf(endpointFile) else null,
            pairingProvenance = PairingProvenance.UNKNOWN_LEGACY,
        )
        writeCommitMarker(marker)

        return PairingGraphSnapshot.Committed(
            sequenceNumber = sequenceGen.incrementAndGet(),
            revisions = GraphRevisions(pairingRev, directRev, relayRev),
            home = home,
            hasDirectEndpoint = epPresent,
            directAssociated = false,
            relayLiveEligible = home.relayOrigin != null && home.deviceToken != null,
            directEndpoint = (epInspect as? StoreInspectResult.Ready)?.value?.firstOrNull(),
            directEndpoints = (epInspect as? StoreInspectResult.Ready)?.value.orEmpty(),
            provenance = PairingProvenance.UNKNOWN_LEGACY,
        )
    }

    private fun certFingerprintMatches(certPem: String, expectedFingerprint: String): Boolean {
        val expected = expectedFingerprint.removePrefix("sha256:").lowercase()
        val computed = runCatching {
            val der = pemToDer(certPem, "CERTIFICATE")
            sha256Hex(der).lowercase()
        }.getOrNull()
        if (computed != null && computed == expected) return true
        val rawClean = certPem.replace("-----BEGIN CERTIFICATE-----", "")
            .replace("-----END CERTIFICATE-----", "")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .lowercase()
        return rawClean == expected
    }

    private fun rollbackInFlightLocked(marker: PairingCommitMarker): Boolean = try {
        restorePriorFromBackupLocked(marker)
        val restored = PairingCommitMarker.parse(commitMarkerFile)?.let { prior ->
            if (prior.status == CommitMarkerStatus.ABSENT) PairingGraphSnapshot.Absent(sequenceGen.incrementAndGet())
            else loadCommittedFromMarker(prior)
        } ?: PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        if (restored !is PairingGraphSnapshot.Committed || currentSnapshotState !is PairingGraphSnapshot.Committed) {
            currentSnapshotState = restored
            notifySubscribers(restored)
        }
        restored !is PairingGraphSnapshot.Uncertain
    } catch (_: Exception) {
        val uncertain = PairingGraphSnapshot.Uncertain(sequenceGen.incrementAndGet(), PersistenceIssue.PERSISTENCE_FAILED)
        currentSnapshotState = uncertain
        notifySubscribers(uncertain)
        false
    }

    private fun restorePriorFromBackupLocked(marker: PairingCommitMarker) {
        require(marker.status == CommitMarkerStatus.IN_FLIGHT) { "Rollback requires an in-flight marker" }
        require(marker.inFlightOp != CommitInFlightOp.NONE && marker.inFlightOp != CommitInFlightOp.REVOKE_PAIRING) {
            "Rollback unsupported for ${marker.inFlightOp}"
        }
        val identityOnly = marker.inFlightOp == CommitInFlightOp.ACCESS_UPDATE ||
            marker.inFlightOp == CommitInFlightOp.REVOKE_ACCESS
        if (marker.priorStatus == null || marker.priorStatus == CommitMarkerStatus.ABSENT) {
            check(marker.inFlightOp == CommitInFlightOp.INSTALL || marker.inFlightOp == CommitInFlightOp.FORGET) {
                "Absent prior status is invalid for ${marker.inFlightOp}"
            }
            pushKeyFile?.delete()
            identityFile.delete()
            credentialFile.delete()
            endpointFile.delete()
            cleanBackupAndStagingFiles()
            writeCommitMarker(PairingCommitMarker.absent())
        } else if (marker.priorStatus == CommitMarkerStatus.COMMITTED) {
            // Validate all static prior-marker invariants before touching any live file.
            val priorInstanceId = checkNotNull(marker.priorInstanceId) { "Missing priorInstanceId" }
            val priorClientCertSha256 = checkNotNull(marker.priorClientCertSha256) { "Missing priorClientCertSha256" }
            check(!(marker.priorDirectAssociated && !marker.priorHasDirectEndpoint)) { "Invalid prior endpoint association" }
            val priorIdentityChecksum = checkNotNull(marker.priorIdentityChecksum) { "Missing priorIdentityChecksum" }
            val priorCredentialChecksum = checkNotNull(marker.priorCredentialChecksum) { "Missing priorCredentialChecksum" }
            val priorEndpointChecksum = marker.priorEndpointChecksum
            if (marker.priorHasDirectEndpoint) {
                checkNotNull(priorEndpointChecksum) { "Missing priorEndpointChecksum" }
            } else {
                check(priorEndpointChecksum == null) { "Unexpected priorEndpointChecksum" }
            }

            if (PairingCommitMarker.checksumOf(identityFile) != priorIdentityChecksum && identityBakFile.exists()) {
                val bakBytes = identityBakFile.readBytes()
                if (PairingCommitMarker.checksumOf(bakBytes) == priorIdentityChecksum) {
                    fileWriter.write(identityFile, bakBytes)
                }
            }
            if (!identityOnly) {
                if (PairingCommitMarker.checksumOf(credentialFile) != priorCredentialChecksum && credentialBakFile.exists()) {
                    val bakBytes = credentialBakFile.readBytes()
                    if (PairingCommitMarker.checksumOf(bakBytes) == priorCredentialChecksum) {
                        fileWriter.write(credentialFile, bakBytes)
                    }
                }
                if (!marker.priorHasDirectEndpoint) {
                    endpointFile.delete()
                } else if (PairingCommitMarker.checksumOf(endpointFile) != priorEndpointChecksum && endpointBakFile.exists()) {
                    val bakBytes = endpointBakFile.readBytes()
                    if (PairingCommitMarker.checksumOf(bakBytes) == priorEndpointChecksum) {
                        fileWriter.write(endpointFile, bakBytes)
                    }
                }
            }

            // Refuse to write COMMITTED or delete backups unless restored live bytes match every prior checksum.
            check(PairingCommitMarker.checksumOf(identityFile) == priorIdentityChecksum) {
                "Identity rollback checksum verification failed"
            }
            check(PairingCommitMarker.checksumOf(credentialFile) == priorCredentialChecksum) {
                "Credential rollback checksum verification failed"
            }
            if (marker.priorHasDirectEndpoint) {
                check(endpointFile.exists() && PairingCommitMarker.checksumOf(endpointFile) == priorEndpointChecksum) {
                    "Endpoint rollback checksum verification failed"
                }
            } else {
                check(!endpointFile.exists()) { "Unexpected endpoint remained after rollback" }
            }

            val priorMarker = PairingCommitMarker(
                status = CommitMarkerStatus.COMMITTED,
                instanceId = priorInstanceId,
                clientCertSha256 = priorClientCertSha256,
                hasDirectEndpoint = marker.priorHasDirectEndpoint,
                directAssociated = marker.priorDirectAssociated,
                hasRelayAccess = marker.priorHasRelayAccess,
                identityChecksum = priorIdentityChecksum,
                credentialChecksum = priorCredentialChecksum,
                endpointChecksum = priorEndpointChecksum,
                pairingProvenance = marker.priorPairingProvenance ?: PairingProvenance.UNKNOWN_LEGACY,
            )
            writeCommitMarker(priorMarker)
            cleanBackupAndStagingFiles()
        } else {
            throw IllegalStateException("Unsupported priorStatus for rollback: ${marker.priorStatus}")
        }
    }

    private fun writeCommitMarker(marker: PairingCommitMarker) {
        val bytes = marker.toSerializedString().toByteArray()
        fileWriter.write(commitMarkerFile, bytes)
    }

    private data class PriorRecord(
        val heldFor: List<PairingGeneration>,
        val directAssociated: Boolean,
        val provenance: PairingProvenance,
    )

    private class Prior(
        val record: PriorRecord,
        val home: PairedHome,
        val credential: ClientCredential,
        val endpoints: List<DirectEndpoint>,
    )

    override fun holdPriorFor(replacement: PairingGeneration): Unit = synchronized(lock) {
        val current = currentSnapshotState as? PairingGraphSnapshot.Committed ?: return
        if (current.pairing == replacement) return
        val existing = readPriorRecordLocked()
        if (existing != null && current.pairing in existing.heldFor) {
            writePriorRecordLocked(existing.copy(heldFor = existing.heldFor + replacement))
            return
        }
        deletePriorFilesLocked()
        // The stored bytes as they are: still under the same protection as the live files.
        fileWriter.write(priorIdentityFile, identityFile.readBytes())
        fileWriter.write(priorCredentialFile, credentialFile.readBytes())
        if (endpointFile.exists()) fileWriter.write(priorEndpointFile, endpointFile.readBytes())
        writePriorRecordLocked(PriorRecord(listOf(replacement), current.directAssociated, current.provenance))
    }

    override fun canRestorePrior(current: PairingGeneration): Boolean = synchronized(lock) {
        (currentSnapshotState as? PairingGraphSnapshot.Committed)?.pairing == current &&
            readPriorRecordLocked()?.let { current in it.heldFor } == true
    }

    override fun restorePrior(current: PairingGeneration): GraphMutationResult = synchronized(lock) {
        if (!legacyAllowed()) return GraphMutationResult.Conflict("pairing unavailable")
        if ((currentSnapshotState as? PairingGraphSnapshot.Committed)?.pairing != current) {
            return GraphMutationResult.Conflict("Pairing changed")
        }
        val record = readPriorRecordLocked()?.takeIf { current in it.heldFor }
            ?: return GraphMutationResult.Conflict("No prior pairing")
        // Files that can't be read right now, a locked keystore say, are still the owner's pairing.
        // The record stays for another try, and nothing here falls through to forgetting it.
        val prior = readPriorLocked(record)
            ?: return GraphMutationResult.PersistenceFailed(IllegalStateException("Prior pairing unreadable"))
        val result = installLocked(
            prior.home,
            prior.credential,
            prior.endpoints,
            prior.record.directAssociated,
            prior.record.provenance,
            replacePairing = true,
        )
        if (result is GraphMutationResult.Applied) deletePriorFilesLocked()
        result
    }

    override fun discardPrior(current: PairingGeneration): Unit = synchronized(lock) {
        if (!legacyAllowed()) return
        if (readPriorRecordLocked()?.let { current in it.heldFor } == true) deletePriorFilesLocked()
    }

    /** A record no longer names the committed pairing: its install never landed, or it was restored. */
    private fun dropStalePriorLocked() {
        when (val snapshot = currentSnapshotState) {
            is PairingGraphSnapshot.Uncertain -> Unit
            is PairingGraphSnapshot.Absent -> deletePriorFilesLocked()
            is PairingGraphSnapshot.Committed ->
                if (readPriorRecordLocked()?.let { snapshot.pairing in it.heldFor } != true) deletePriorFilesLocked()
        }
    }

    private fun readPriorLocked(record: PriorRecord): Prior? = runCatching {
        val home = FileIdentityStore(priorIdentityFile, protector, fileWriter = fileWriter).load() ?: return null
        val credential = FileClientCredentialStore(priorCredentialFile, protector, fileWriter = fileWriter).load() ?: return null
        val endpoints = if (priorEndpointFile.exists()) {
            FileEndpointStore(priorEndpointFile, fileWriter = fileWriter).loadAll()
        } else {
            emptyList()
        }
        Prior(record, home, credential, endpoints)
    }.getOrNull()

    private fun readPriorRecordLocked(): PriorRecord? {
        if (!priorRecordFile.exists()) return null
        return runCatching {
            val root = parseJson(priorRecordFile.readText(Charsets.UTF_8)) as Map<*, *>
            PriorRecord(
                heldFor = (root["held_for"] as List<*>).map { entry ->
                    val held = entry as Map<*, *>
                    PairingGeneration(held["instance_id"] as String, held["client_cert_fingerprint"] as String)
                },
                directAssociated = root["direct_associated"] as Boolean,
                provenance = PairingProvenance.valueOf(root["provenance"] as String),
            )
        }.getOrNull()
    }

    private fun writePriorRecordLocked(record: PriorRecord) {
        val text = toJson(
            mapOf(
                "held_for" to record.heldFor.map {
                    mapOf("instance_id" to it.instanceId, "client_cert_fingerprint" to it.clientCertFingerprint)
                },
                "direct_associated" to record.directAssociated,
                "provenance" to record.provenance.name,
            ),
        )
        fileWriter.write(priorRecordFile, text.toByteArray(Charsets.UTF_8))
    }

    private fun deletePriorFilesLocked() {
        priorRecordFile.delete()
        priorIdentityFile.delete()
        priorCredentialFile.delete()
        priorEndpointFile.delete()
    }

    private fun cleanBackupAndStagingFiles() {
        identityBakFile.delete()
        credentialBakFile.delete()
        endpointBakFile.delete()
    }

    private fun notifySubscribers(snapshot: PairingGraphSnapshot) {
        for (subscriber in subscribers) {
            subscriber.publish(snapshot)
        }
    }

    private class GraphSubscriber(
        private val observer: (PairingGraphSnapshot) -> Unit,
    ) {
        private val cancelled = AtomicBoolean(false)
        private val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "FilePairingGraph-subscriber").apply { isDaemon = true }
        }

        fun publish(snapshot: PairingGraphSnapshot) {
            if (cancelled.get()) return
            executor.submit {
                if (!cancelled.get()) runCatching { observer(snapshot) }
            }
        }

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) executor.shutdownNow()
        }
    }
}
