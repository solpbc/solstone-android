// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import android.os.SystemClock
import app.solstone.core.crypto.caSpkiFp16
import app.solstone.core.crypto.instanceIdMatchesCa
import app.solstone.core.crypto.pemToDer
import app.solstone.core.crypto.sha256
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.crypto.startsWith
import app.solstone.core.diagnostics.PairingFact
import app.solstone.core.diagnostics.pairingFactOf
import app.solstone.core.identity.ClientCredentialStore
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.IdentityMutator
import app.solstone.core.identity.IdentityStore
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.model.IdentityState
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.SourceState
import app.solstone.core.pl.EndpointStore
import app.solstone.core.pl.DirectPairLink
import app.solstone.core.pl.DirectEndpoint
import app.solstone.core.pl.PairLink
import app.solstone.core.pl.RelayPairLink
import app.solstone.core.pl.looksLikePairLink
import app.solstone.core.pl.parsePairLink
import app.solstone.core.sources.ContinuousSourceEngine
import app.solstone.core.sources.SourceCondition
import app.solstone.platform.camera.still.CameraLock
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.PermissionStatus
import app.solstone.platform.fgs.PermissionStatusReader
import app.solstone.platform.fgs.satisfiableCaptureForegroundTypes
import app.solstone.platform.pl.transport.conscrypt.relayPairEndpoint
import app.solstone.platform.work.SyncDrainGate

enum class ObserverStartMode { VisibleStart, Rehydrate, ForegroundServiceStart }

sealed interface PairLinkDispatchResult {
    data object NoLink : PairLinkDispatchResult
    data object InvalidLink : PairLinkDispatchResult
    data object Busy : PairLinkDispatchResult
    data class Attempted(val outcome: PairAttemptOutcome) : PairLinkDispatchResult
}

data class ObserverStartReadiness(
    val allowed: Boolean,
    val blockers: Set<ReasonCode>,
)

class HarnessController(
    private val permissionStatusReader: PermissionStatusReader,
    private val desiredObservingStore: DesiredObservingStore,
    private val cameraLock: CameraLock,
    private val observerLifecycle: ObserverLifecycle,
    private val heartbeatFreshness: HeartbeatFreshness,
    private val pairProbe: PairProbe,
    private val relayPairProbe: RelayPairProbe,
    private val plStatusProbe: PlStatusProbe,
    private val syncEnqueue: SyncEnqueue,
    private val evidenceReader: EvidenceReader,
    private val bundleExport: BundleExport,
    private val endpointStore: EndpointStore,
    private val credentialStore: ClientCredentialStore,
    private val identityStore: IdentityStore,
    private val sourceSnapshot: () -> SourceRuntimeSnapshot,
    private val deviceLabel: String,
    private val visibleCaptureAuthority: VisibleCaptureAuthority,
    private val isUsableNetworkPresent: () -> Boolean,
    private val opportunisticSync: OpportunisticSync? = null,
    private val identityMutator: IdentityMutator? = null,
    private val publisher: app.solstone.core.identity.PairingPublisher? = null,
    private val diag: (String) -> Unit = {},
    private val declaredCaptureForegroundTypes: Set<CaptureForegroundType> = setOf(
        CaptureForegroundType.MICROPHONE,
        CaptureForegroundType.LOCATION,
        CaptureForegroundType.CAMERA,
    ),
    // Stops in deep sleep. Only the background check spacing runs on it, so a sleeping phone spends
    // what it always has: one check per minute it is actually awake.
    private val awakeMs: () -> Long = { System.nanoTime() / 1_000_000 },
    // Keeps counting in deep sleep. How long ago the journal answered is real time.
    private val realtimeMs: () -> Long = SystemClock::elapsedRealtime,
    /** Whether the screen is on, so a status drawn in the background can be seen. */
    private val screenOn: () -> Boolean = { false },
    // Whether the foreground service is up and holding its capture types — intake that started.
    private val foregroundServiceLive: () -> Boolean = { ObserverForegroundService.heldCaptureForegroundTypes != null },
    var mediaProjectionPromotable: () -> Boolean = { false },
    var onPairingCommitted: (() -> Unit)? = null,
    private val consultsConfirmation: () -> Boolean = { app.solstone.core.identity.JournalConfirmationPolicy.consults },
    /** Whether the phone has any network at all. No network is the one hard drop a phone gets. */
    private val hasNetwork: () -> Boolean = { true },
    private val currentDeviceLabel: () -> String = { deviceLabel },
) {

    /** ⛔ Set before the lifecycle is told, both ways: it may start on another thread, and goes by this. */
    var desiredOn: Boolean
        get() = desiredObservingStore.isDesiredOn()
        private set(value) {
            val old = desiredObservingStore.isDesiredOn()
            desiredObservingStore.setDesiredOn(value)
            if (old != value) {
                emitDiag("desired on=$value")
            }
        }

    var permissionStatus: PermissionStatus = permissionStatusReader.read()
        private set

    var lastPairProbe: HarnessPairProbeResult? = null
        private set

    var lastStartRefused: Boolean = false
        private set

    var sourcesReader: SourcesReader? = null
    var blockStartWhenEffectiveEmpty: (() -> Boolean)? = null
    var restartStoppedEngines: (() -> Unit)? = null
    var onEffectiveCaptureEmpty: (() -> Unit)? = null

    private val cameraStateLock = Any()
    private var nextScanToken = 0L
    private var activeScanToken: Long? = null
    private var legacyScanToken: Long? = null
    private var pairLockHeld = false
    private var cameraLockHeldByController = false
    private var reconcileInFlight = false
    private var reconcileRerunRequested = false

    fun refreshPermissions(): PermissionStatus {
        permissionStatus = permissionStatusReader.read()
        return permissionStatus
    }

    fun onPermissionsRequested(): PermissionStatus = refreshPermissions()

    fun isVisibleCaptureOwnerPresent(): Boolean = visibleCaptureAuthority.isVisibleOwnerPresent()

    fun startReadiness(mode: ObserverStartMode): ObserverStartReadiness {
        refreshPermissions()
        val blockers = linkedSetOf<ReasonCode>()
        val subset = satisfiableCaptureForegroundTypes(
            microphoneGranted = permissionStatus.microphoneGranted,
            cameraGranted = permissionStatus.cameraGranted,
            locationGranted = permissionStatus.locationGranted,
            declared = declaredCaptureForegroundTypes,
            mediaProjectionPromotable = mediaProjectionPromotable(),
        )
        if (subset.isEmpty()) {
            blockers += ReasonCode.PERMISSION_REVOKED
        }
        if (mode != ObserverStartMode.ForegroundServiceStart && !visibleCaptureAuthority.isVisibleOwnerPresent()) {
            blockers += ReasonCode.FOREGROUND_START_NOT_ALLOWED
        }
        if (mode == ObserverStartMode.Rehydrate) {
            if (!desiredOn) {
                blockers += ReasonCode.DESIRED_OFF
            }
            if (pairingFact() != PairingFact.PAIRED) {
                blockers += ReasonCode.UNPAIRED
            }
            if (blockers.isEmpty() && currentPlStatus() !is HarnessPlStatus.Reachable) {
                blockers += ReasonCode.TRANSPORT_UNAVAILABLE
            }
        }
        return ObserverStartReadiness(allowed = blockers.isEmpty(), blockers = blockers)
    }

    fun start(): Boolean {
        if (!startReadiness(ObserverStartMode.VisibleStart).allowed) {
            lastStartRefused = true
            return false
        }
        desiredOn = true
        observerLifecycle.start()
        lastStartRefused = false
        opportunisticSync?.start()
        return true
    }

    fun startWhenAlreadyForeground(): ObserverStartReadiness {
        val readiness = startReadiness(ObserverStartMode.ForegroundServiceStart)
        if (!readiness.allowed) {
            lastStartRefused = true
            return readiness
        }
        desiredOn = true
        observerLifecycle.startWhenAlreadyForeground()
        lastStartRefused = false
        opportunisticSync?.start()
        return readiness
    }

    fun recordStartRefusal() {
        lastStartRefused = true
    }

    fun stop() {
        opportunisticSync?.stop()
        desiredOn = false
        observerLifecycle.stop()
        lastStartRefused = false
    }

    fun reconcile(mode: ObserverStartMode) {
        if (reconcileInFlight) {
            // Carry the caller's mode into the rerun. Repeating the in-flight mode instead would
            // silently downgrade an owner-initiated start that overlapped a background pass, and a
            // background mode is gated by blockers a visible start does not carry.
            pendingReconcileMode = mode
            reconcileRerunRequested = true
            return
        }
        reconcileInFlight = true
        try {
            var current = mode
            do {
                reconcileRerunRequested = false
                reconcileOnce(current)
                val queued = pendingReconcileMode
                pendingReconcileMode = null
                if (reconcileRerunRequested && queued != null) {
                    current = queued
                }
            } while (reconcileRerunRequested)
        } finally {
            reconcileInFlight = false
            reconcileRerunRequested = false
            pendingReconcileMode = null
        }
    }

    @Volatile private var pendingReconcileMode: ObserverStartMode? = null

    private fun reconcileOnce(mode: ObserverStartMode) {
        if (!desiredOn) return
        // 🔴 **A live foreground service is intake that started, so a refusal recorded before it is
        // history.** The flag outranks every other reason on every source row, and nothing else
        // cleared it while intake ran: an external tester's phone read `needs attention: intake
        // couldn't start from the background` on all three sources, in the app and the shade, while
        // the service held all three types and segments kept syncing. Only `stop intake` and a
        // restart from the app cleared it.
        if (lastStartRefused && foregroundServiceLive()) {
            lastStartRefused = false
            emitDiag("reconcile mode=$mode start-refusal cleared reason=foreground-live")
        }
        val sources = sourcesReader?.snapshot()?.sources
        // 🔴 **A granted capture permission is not a reason to bring intake up; a source the owner
        // wants on is.** Start readiness is computed from permissions alone, so with a permission
        // held and every source off this started the foreground service, under that permission's
        // capture type, with nothing to take in. That is how allowing the camera to scan a pairing
        // code put a camera-typed service and its notification up behind an owner who had turned
        // nothing on. ⚠ A reader with no sources at all is a surface without per-source wishes, and
        // keeps the old behaviour.
        if (sources != null && sources.isNotEmpty() && sources.none { it.wish == SourceWish.On }) {
            emitDiag("reconcile mode=$mode result=idle reason=no-source-on")
            return
        }
        if (blockStartWhenEffectiveEmpty?.invoke() == true) {
            return
        }
        val hasTypeNotHeld = sources?.any {
            it.wish == SourceWish.On && it.reason == ReasonCode.FOREGROUND_TYPE_NOT_HELD
        } == true
        val hasStoppedEngine = sources?.any {
            it.wish == SourceWish.On && it.reason == ReasonCode.ENGINE_STOPPED
        } == true
        if (diagnostics().state == SourceState.ON && !hasTypeNotHeld) {
            if (hasStoppedEngine) {
                restartStoppedEngines?.invoke()
            }
            return
        }

        if (hasTypeNotHeld) {
            // A periodic refresh reports this condition; a visible owner action recovers it.
            if (mode == ObserverStartMode.VisibleStart && visibleCaptureAuthority.isVisibleOwnerPresent()) {
                observerLifecycle.restartCaptureForHeldTypes()
            }
            return
        }

        if (hasStoppedEngine && foregroundServiceLive()) {
            restartStoppedEngines?.invoke()
            return
        }

        val readiness = startReadiness(mode)
        if (!readiness.allowed) {
            // ⚠ Not a refusal while the service is live. Any state short of `on` reaches here — the
            // live case was a microphone another app took over (a screen recording with audio), which
            // reads `paused` — and from the background the visibility check blocks the "start". But
            // nothing was refused: Android was never asked, and intake was already running.
            if (readiness.blockers.contains(ReasonCode.FOREGROUND_START_NOT_ALLOWED) && !foregroundServiceLive()) {
                lastStartRefused = true
            }
            emitDiag("reconcile mode=$mode result=blocked blockers=${readiness.blockers.map { it.name }.sorted().joinToString(",")}")
            return
        }
        emitDiag("reconcile mode=$mode result=started")
        if (mode == ObserverStartMode.ForegroundServiceStart) {
            observerLifecycle.startWhenAlreadyForeground()
        } else {
            observerLifecycle.start()
        }
        lastStartRefused = false
        opportunisticSync?.start()
    }

    fun ensureObserving() {
        if (stopIfNothingToTakeIn()) return
        desiredOn = true
        reconcile(ObserverStartMode.VisibleStart)
    }

    /**
     * Stops intake, and stops wanting it, when no source that is on can be taken in. Also for a source
     * that ended without the owner turning it off: left wanted, intake with nothing to do reads as a
     * fault. ⚠ Never recorded as the owner's stop. Returns whether it stopped.
     */
    fun stopIfNothingToTakeIn(): Boolean {
        if (blockStartWhenEffectiveEmpty?.invoke() != true) return false
        val blocked = onEffectiveCaptureEmpty
        if (blocked != null) blocked() else stop()
        return true
    }

    fun withScanSession(block: () -> Unit): Boolean {
        val token = beginScanSessionToken() ?: return false
        try {
            block()
            return true
        } finally {
            endScanSession(token)
        }
    }

    fun beginScanSessionToken(replacingToken: Long? = null): Long? = synchronized(cameraStateLock) {
        val current = activeScanToken
        if (current != null) {
            if (replacingToken == null || replacingToken != current) return null
            val next = ++nextScanToken
            activeScanToken = next
            if (legacyScanToken == current) legacyScanToken = null
            return next
        }
        if (pairLockHeld) return null
        if (!cameraLockHeldByController) {
            if (!cameraLock.tryAcquire()) return null
            cameraLockHeldByController = true
        }
        val next = ++nextScanToken
        activeScanToken = next
        next
    }

    fun endScanSession(token: Long) {
        synchronized(cameraStateLock) {
            if (activeScanToken != token) return
            activeScanToken = null
            if (legacyScanToken == token) legacyScanToken = null
            releaseControllerCameraLockIfUnusedLocked()
        }
    }

    fun beginScanSession(): Boolean = synchronized(cameraStateLock) {
        val currentLegacy = legacyScanToken
        if (currentLegacy != null && activeScanToken == currentLegacy) return true
        if (activeScanToken != null) return false
        val token = beginScanSessionToken() ?: return false
        legacyScanToken = token
        true
    }

    fun endScanSession() {
        synchronized(cameraStateLock) {
            val token = legacyScanToken ?: return
            legacyScanToken = null
            if (activeScanToken == token) {
                activeScanToken = null
                releaseControllerCameraLockIfUnusedLocked()
            }
        }
    }

    private fun releaseControllerCameraLockIfUnusedLocked() {
        if (cameraLockHeldByController && activeScanToken == null && !pairLockHeld) {
            cameraLockHeldByController = false
            cameraLock.release()
        }
    }

    private class PinnedJournalIdentity(
        val instanceId: String,
        val caChainFingerprint: String,
        val caDer: ByteArray,
    )

    private sealed interface ReplacementPreflight {
        data class Block(val outcome: PairAttemptOutcome) : ReplacementPreflight
        data class Proceed(val requiredSameJournal: PinnedJournalIdentity? = null) : ReplacementPreflight
    }

    private sealed interface StoredJournalMatch {
        data class SameJournal(val identity: PinnedJournalIdentity) : StoredJournalMatch
        data object DifferentJournal : StoredJournalMatch
        data object Unverifiable : StoredJournalMatch
    }

    private data class AttemptResult<T>(
        val value: T,
        val accepted: Boolean,
        val restored: Boolean,
    )

    /**
     * Runs one pairing attempt, and puts back the pairing it replaced unless it [succeeded]. An
     * attempt that failed before installing anything leaves the committed pairing as it found it, so
     * there is nothing to put back. Acceptance is evaluated once before rollback so post-restore
     * state can never masquerade as success, and an unexpected error while verifying acceptance
     * still triggers rollback.
     */
    private fun <T> restoringPriorUnless(succeeded: (T) -> Boolean, attempt: () -> T): AttemptResult<T> {
        val before = committedPairing()
        val outcome = try {
            attempt()
        } catch (t: Throwable) {
            restorePriorIfReplaced(before)
            throw t
        }
        val accepted = runCatching { succeeded(outcome) }.getOrDefault(false)
        val restored = if (!accepted) restorePriorIfReplaced(before) else true
        return AttemptResult(outcome, accepted, restored)
    }

    private fun committedPairing(): app.solstone.core.identity.PairingGeneration? =
        (publisher?.currentSnapshot() as? PairingGraphSnapshot.Committed)?.pairing

    private fun restorePriorIfReplaced(before: app.solstone.core.identity.PairingGeneration?): Boolean {
        val activePublisher = publisher ?: return before == null
        val current = committedPairing() ?: return before == null
        if (current == before) return true
        if (!activePublisher.canRestorePrior(current)) return false
        return runCatching { activePublisher.restorePrior(current) is GraphMutationResult.Applied }
            .getOrDefault(false)
    }

    private fun isHttpPairSuccess(result: HarnessPairProbeResult): Boolean =
        result.pairStatus in 200..299 && result.statusStatus in 200..299

    private fun isHttpPairSuccess(outcome: PairAttemptOutcome): Boolean =
        outcome is PairAttemptOutcome.Linked && isHttpPairSuccess(outcome.result)

    private fun <T> executeScannedPairLink(
        link: PairLink,
        onBlocked: (PairAttemptOutcome) -> T,
        onMismatchWhileUnreachable: (restored: Boolean) -> T,
        isHttpSuccess: (T) -> Boolean,
        runProbe: (PairLink) -> T,
    ): T? {
        val attempt = withPairLock {
            when (val preflight = replacementPreflight(link)) {
                is ReplacementPreflight.Block -> AttemptResult(onBlocked(preflight.outcome), accepted = false, restored = true)
                is ReplacementPreflight.Proceed -> {
                    val required = preflight.requiredSameJournal
                    val run = restoringPriorUnless({
                        isHttpSuccess(it) && (required == null || committedMatchesPinnedJournal(required))
                    }) {
                        runProbe(link)
                    }
                    if (!run.accepted && required != null && isHttpSuccess(run.value)) {
                        AttemptResult(onMismatchWhileUnreachable(run.restored), accepted = false, restored = run.restored)
                    } else {
                        run
                    }
                }
            }
        } ?: return null
        if (attempt.accepted) {
            notePairingCommitted()
        }
        return attempt.value
    }

    fun onScannedPairLink(rawText: String): HarnessPairProbeResult? {
        if (!looksLikePairLink(rawText)) return null
        val link = parsePairLink(rawText)
        return executeScannedPairLink<HarnessPairProbeResult?>(
            link = link,
            onBlocked = { null },
            onMismatchWhileUnreachable = { null },
            isHttpSuccess = { it != null && isHttpPairSuccess(it) },
            runProbe = { parsed ->
                when (parsed) {
                    is DirectPairLink -> runPairProbe(rawText)
                    is RelayPairLink -> runRelayPairProbe(parsed)
                }
            },
        )
    }

    fun onScannedPairLinkClassified(rawText: String): PairAttemptOutcome {
        if (!looksLikePairLink(rawText)) return PairAttemptOutcome.Retry
        val link = try {
            parsePairLink(rawText)
        } catch (e: IllegalArgumentException) {
            return PairAttemptOutcome.OtherFailure(e.javaClass.simpleName, null)
        }
        return executeScannedPairLink(
            link = link,
            onBlocked = { it },
            onMismatchWhileUnreachable = { restored ->
                if (restored) {
                    PairAttemptOutcome.DifferentJournalWhileUnreachable
                } else {
                    PairAttemptOutcome.OtherFailure("RestorePriorFailed", null)
                }
            },
            isHttpSuccess = ::isHttpPairSuccess,
            runProbe = { parsed ->
                when (parsed) {
                    is RelayPairLink -> try {
                        PairAttemptOutcome.Linked(runRelayPairProbe(parsed))
                    } catch (e: Throwable) {
                        val endpoint = runCatching { relayPairEndpoint(parsed) }
                            .getOrElse { DirectEndpoint("", 443) }
                        classifyPairException(e, endpoint.host, endpoint.port, PairRoute.RELAY, isUsableNetworkPresent)
                    }
                    is DirectPairLink -> try {
                        PairAttemptOutcome.Linked(runPairProbe(rawText))
                    } catch (e: Throwable) {
                        val endpoint = parsed.endpoint()
                        classifyPairException(e, endpoint.host, endpoint.port, PairRoute.DIRECT, isUsableNetworkPresent)
                    }
                }
            },
        ) ?: PairAttemptOutcome.Retry
    }

    /**
     * A revoked pairing is deliberately not treated as current: pairing a fresh link is its repair.
     * A current pairing, however, must prove it is dead before this device changes credentials.
     *
     * Three narrow states allow an existing pairing to be replaced when the app asks the mark
     * question (which holds the prior pairing aside so `no` puts it back):
     * - A journal refusing this device has proven its pairing dead, the same as a revoked one.
     * - A peer answering where the paired journal should be, with no leg reaching that journal,
     *   lets the owner compare marks and repair a reset journal.
     * - When every saved route is silent (`PairedButUnreachable`, no leg answered by the journal),
     *   a fresh code whose CA pin matches this device's verified pinned CA may dial to restore reach
     *   to that same journal, subject to exact full-CA proof before the replacement is admitted.
     */
    private fun replacementPreflight(link: PairLink): ReplacementPreflight {
        if (pairingFact() != PairingFact.PAIRED) return ReplacementPreflight.Proceed()
        val status = probePlStatus()
        val answerable = consultsConfirmation()
        if (answerable && status.journalRefusesThisDevice()) return ReplacementPreflight.Proceed()
        return when (status) {
            is HarnessPlStatus.Reachable -> ReplacementPreflight.Block(PairAttemptOutcome.ExistingPairingActive)
            is HarnessPlStatus.PairedButUnreachable -> when {
                answerable && status.unknownJournal != null && !status.journalAnswered ->
                    ReplacementPreflight.Proceed()
                answerable && !status.journalAnswered -> when (val match = classifyLinkAgainstPinnedJournal(link)) {
                    is StoredJournalMatch.SameJournal -> ReplacementPreflight.Proceed(requiredSameJournal = match.identity)
                    StoredJournalMatch.DifferentJournal ->
                        ReplacementPreflight.Block(PairAttemptOutcome.DifferentJournalWhileUnreachable)
                    StoredJournalMatch.Unverifiable ->
                        ReplacementPreflight.Block(PairAttemptOutcome.ExistingPairingUnreachable)
                }
                else -> ReplacementPreflight.Block(PairAttemptOutcome.ExistingPairingUnreachable)
            }
            // The persisted pairing fact and the probe disagree: the current journal record is
            // gone, so this is the same repair path as a journal-side revocation.
            HarnessPlStatus.NotPaired -> ReplacementPreflight.Proceed()
        }
    }

    private fun classifyLinkAgainstPinnedJournal(link: PairLink): StoredJournalMatch {
        val activePublisher = publisher ?: return StoredJournalMatch.Unverifiable
        val snapshot = activePublisher.currentSnapshot() as? PairingGraphSnapshot.Committed
            ?: return StoredJournalMatch.Unverifiable
        if (snapshot.home.state != IdentityState.PAIRED) return StoredJournalMatch.Unverifiable
        val caPem = runCatching { activePublisher.pinnedCaPem(snapshot.pairing) }.getOrNull()
            ?: return StoredJournalMatch.Unverifiable
        if (runCatching { instanceIdMatchesCa(snapshot.home.instanceId, caPem) }.getOrNull() != true) {
            return StoredJournalMatch.Unverifiable
        }
        val caDer = runCatching { pemToDer(caPem, "CERTIFICATE") }.getOrNull()
            ?: return StoredJournalMatch.Unverifiable
        if ("sha256:" + sha256Hex(caDer) != snapshot.home.caChainFingerprint) {
            return StoredJournalMatch.Unverifiable
        }
        val matchesPin = when (link) {
            is DirectPairLink ->
                link.caFingerprintPrefix.size == 16 && startsWith(sha256(caDer), link.caFingerprintPrefix)
            is RelayPairLink -> {
                if (link.caFpSpki.size != 16) return StoredJournalMatch.DifferentJournal
                val storedSpkiFp = runCatching { caSpkiFp16(caPem) }.getOrNull()
                    ?: return StoredJournalMatch.Unverifiable
                storedSpkiFp.contentEquals(link.caFpSpki)
            }
        }
        return if (matchesPin) {
            StoredJournalMatch.SameJournal(
                PinnedJournalIdentity(
                    instanceId = snapshot.home.instanceId,
                    caChainFingerprint = snapshot.home.caChainFingerprint,
                    caDer = caDer,
                ),
            )
        } else {
            StoredJournalMatch.DifferentJournal
        }
    }

    private fun committedMatchesPinnedJournal(expected: PinnedJournalIdentity): Boolean {
        val activePublisher = publisher ?: return false
        val snapshot = activePublisher.currentSnapshot() as? PairingGraphSnapshot.Committed ?: return false
        if (snapshot.home.instanceId != expected.instanceId) return false
        if (snapshot.home.caChainFingerprint != expected.caChainFingerprint) return false
        val caPem = runCatching { activePublisher.pinnedCaPem(snapshot.pairing) }.getOrNull() ?: return false
        val caDer = runCatching { pemToDer(caPem, "CERTIFICATE") }.getOrNull() ?: return false
        return caDer.contentEquals(expected.caDer)
    }

    private fun notePairingCommitted() {
        opportunisticSync?.onPairingSuccess()
        onPairingCommitted?.invoke()
    }

    fun dispatchPairLink(rawText: String?): PairLinkDispatchResult {
        if (rawText == null) return PairLinkDispatchResult.NoLink
        if (!looksLikePairLink(rawText)) return PairLinkDispatchResult.InvalidLink
        try {
            parsePairLink(rawText)
        } catch (_: IllegalArgumentException) {
            return PairLinkDispatchResult.InvalidLink
        }
        return when (val outcome = onScannedPairLinkClassified(rawText)) {
            PairAttemptOutcome.Retry -> PairLinkDispatchResult.Busy
            else -> PairLinkDispatchResult.Attempted(outcome)
        }
    }

    /** A fresh check, never the cache: an owner's own connection check and a pairing preflight. */
    fun probePlStatus(): HarnessPlStatus {
        val key = routineProbeKey()
        val startedAt = realtimeMs()
        val status = plStatusProbe.probe()
        val finishedAwake = awakeMs()
        routineProbe = RoutineProbe(key, startedAt, realtimeMs(), finishedAwake, status)
        synchronized(connection) {
            val finishedAt = connectionNow()
            followPairing(key, finishedAt)
            if (status.journalHeard()) connection.heard(finishedAt) else connection.unheard(finishedAt)
        }
        return status
    }

    /**
     * The last check for the current pairing, without dialling. Only a pairing with no check yet is
     * checked here, so a status read never waits on the network otherwise.
     */
    fun currentPlStatus(): HarnessPlStatus {
        val key = routineProbeKey()
        routineProbe?.takeIf { it.key == key }?.let { return it.status }
        return synchronized(checkLock) {
            routineProbe?.takeIf { it.key == key }?.status ?: probePlStatus()
        }
    }

    /**
     * Checks the journal when one is due. Returns whether the connection may have changed: it
     * checked, or the network came or went. With the app in the
     * foreground a check may start [FOREGROUND_CHECK_SPACING_MS] after the previous one started, in
     * real time, so opening the app after a sleep checks at once. In the background it starts
     * [ROUTINE_PROBE_MAX_AGE_MS] of awake time after the previous one finished, the same budget the
     * status tick always had, so a phone that wakes briefly and often dials no more than before.
     * The one addition: with the screen on and the background lease run out, which only a sleep can
     * cause, it checks at once, so a widget the owner can see doesn't wait out that minute. A new
     * pairing is checked at once. With no network at all there is nothing to dial, and the presenter
     * already reads offline.
     *
     * ⛔ Not a fresh check per status read. The 5 s status tick once probed twice a tick, a new TLS
     * session to the journal every 2.5 s for as long as the app ran.
     */
    fun checkIfDue(): Boolean = synchronized(checkLock) {
        val networkPresent = hasNetwork()
        val networkChanged = networkPresent != lastNetworkPresent
        lastNetworkPresent = networkPresent
        synchronized(connection) { connection.network(networkPresent, connectionNow()) }
        if (!networkPresent) {
            if (networkChanged) opportunisticSync?.onNetworkLost()
            return networkChanged
        }
        if (networkChanged) {
            opportunisticSync?.onUsableNetwork(runEmptySpoolRecovery = false)
        }
        val last = routineProbe
        val due = last == null || last.key != routineProbeKey() || if (foreground) {
            realtimeMs() - last.startedMs !in 0 until FOREGROUND_CHECK_SPACING_MS
        } else {
            awakeMs() - last.finishedAwakeMs !in 0 until ROUTINE_PROBE_MAX_AGE_MS ||
                (screenOn() && realtimeMs() - last.finishedMs >= connectionTiming.backgroundLeaseMs)
        }
        if (due) probePlStatus()
        due || networkChanged
    }

    /**
     * Awake milliseconds until the next routine background journal check becomes due, or null
     * when no background check cadence is pending (in foreground, not paired, or offline).
     */
    fun nextBackgroundCheckInMs(): Long? {
        if (foreground || pairingFact() != PairingFact.PAIRED || !hasNetwork()) return null
        val last = routineProbe ?: return 0L
        if (last.key != routineProbeKey()) return 0L
        val elapsed = awakeMs() - last.finishedAwakeMs
        return if (elapsed < 0L || elapsed >= ROUTINE_PROBE_MAX_AGE_MS) {
            0L
        } else {
            ROUTINE_PROBE_MAX_AGE_MS - elapsed
        }
    }

    /** The app came to the foreground or left it. Coming forward starts a new connecting episode. */
    fun onForeground(inForeground: Boolean) {
        foreground = inForeground
        synchronized(connection) { connection.foreground(inForeground, connectionNow()) }
    }

    /** What every status surface shows about the connection now, and the waiting count beside it. */
    fun presentConnection(pendingCount: Int, activelyTransferring: Boolean = false): PresentedStatus {
        val key = routineProbeKey()
        return synchronized(connection) {
            val now = connectionNow()
            followPairing(key, now)
            connection.present(now, pendingCount, activelyTransferring)
        }
    }

    /** How long until the presented connection changes on its own, or null when only evidence changes it. */
    fun connectionChangeInMs(): Long? {
        val now = realtimeMs()
        return synchronized(connection) { connection.nextChangeAt(now) }?.let { it - now }
    }

    /** The time for the presenter. A sleep that outlasted [WAKE_GAP_MS] starts a new episode first. */
    private fun connectionNow(): Long {
        val now = realtimeMs()
        val slept = now - awakeMs()
        if (slept - lastSleptMs >= WAKE_GAP_MS) connection.woke(now)
        lastSleptMs = slept
        return now
    }

    private fun followPairing(key: Any, nowMs: Long) {
        if (connectionKey == key) return
        connectionKey = key
        connection.reset(nowMs)
    }

    @Volatile private var routineProbe: RoutineProbe? = null
    @Volatile private var foreground = false
    private var lastNetworkPresent = true
    private val checkLock = Any()
    private val connectionTiming = ConnectionTiming()
    private val connection = ConnectionPresenter(realtimeMs(), connectionTiming)
    private var lastSleptMs = realtimeMs() - awakeMs()
    private var connectionKey: Any? = null

    private data class RoutineProbe(
        val key: Any,
        val startedMs: Long,
        val finishedMs: Long,
        val finishedAwakeMs: Long,
        val status: HarnessPlStatus,
    )

    private fun pairingFactFromSnapshot(snap: app.solstone.core.identity.PairingGraphSnapshot): PairingFact =
        when (snap) {
            is app.solstone.core.identity.PairingGraphSnapshot.Absent -> PairingFact.UNPAIRED
            is app.solstone.core.identity.PairingGraphSnapshot.Uncertain -> PairingFact.UNPAIRED
            is app.solstone.core.identity.PairingGraphSnapshot.Committed -> {
                when (snap.home.state) {
                    IdentityState.REVOKED -> PairingFact.REVOKED
                    IdentityState.PAIRED -> PairingFact.PAIRED
                    else -> PairingFact.UNPAIRED
                }
            }
        }

    private fun routineProbeKey(): Any {
        if (publisher != null) {
            val snap = publisher.currentSnapshot()
            val home = (snap as? app.solstone.core.identity.PairingGraphSnapshot.Committed)?.home
            return Triple(pairingFactFromSnapshot(snap), home?.instanceId, home?.clientCertFingerprint)
        }
        return identityStore.load().let { Triple(pairingFact(), it?.instanceId, it?.clientCertFingerprint) }
    }

    fun syncNow(): SyncNowResult {
        val fact = pairingFact()
        if (fact != PairingFact.PAIRED) return SyncNowResult.NotPaired(fact)
        return try {
            syncEnqueue.enqueueNow()
            SyncNowResult.Enqueued
        } catch (throwable: Throwable) {
            SyncNowResult.EnqueueFailed(throwable.message)
        }
    }

    fun schedulePeriodicSync() {
        syncEnqueue.enqueuePeriodic()
    }

    fun listEvidence(): List<HarnessEvidenceSegment> = evidenceReader.listEvidence()

    fun syncState(): HarnessSyncState = evidenceReader.syncState()

    fun pairingFact(): PairingFact {
        if (publisher != null) {
            return pairingFactFromSnapshot(publisher.currentSnapshot())
        }
        val identity = identityStore.load()

        return pairingFactOf(
            credentialPresent = credentialStore.load() != null,
            endpointPresent = endpointStore.load() != null,
            relayOriginPresent = identity?.relayOrigin != null,
            identityState = identity?.state,
        )
    }


    fun exportSegment(segment: HarnessEvidenceSegment): HarnessExportResult = bundleExport.export(segment)

    fun globalFactInputs(): HarnessFactInputs {
        val snapshot = sourceSnapshot()
        val identity: app.solstone.core.model.PairedHome?
        val credentialPresent: Boolean
        val endpointPresent: Boolean
        val identityPersistenceOk: Boolean
        if (publisher != null) {
            when (val pairingSnap = publisher.currentSnapshot()) {
                is app.solstone.core.identity.PairingGraphSnapshot.Committed -> {
                    identity = pairingSnap.home
                    credentialPresent = true
                    endpointPresent = pairingSnap.hasDirectEndpoint
                    identityPersistenceOk = identityMutator?.lastPersistenceIssue() == null
                }
                is app.solstone.core.identity.PairingGraphSnapshot.Absent -> {
                    identity = null
                    credentialPresent = false
                    endpointPresent = false
                    identityPersistenceOk = identityMutator?.lastPersistenceIssue() == null
                }
                is app.solstone.core.identity.PairingGraphSnapshot.Uncertain -> {
                    identity = identityStore.load()
                    credentialPresent = credentialStore.load() != null
                    endpointPresent = endpointStore.load() != null
                    identityPersistenceOk = false
                }
            }
        } else {
            identity = identityStore.load()
            credentialPresent = credentialStore.load() != null
            endpointPresent = endpointStore.load() != null
            identityPersistenceOk = identityMutator?.lastPersistenceIssue() == null
        }
        return HarnessFactInputs(
            desiredOn = desiredOn,
            engineRunning = snapshot.engineRunning,
            permissionStatus = permissionStatusReader.read().also { permissionStatus = it },
            fgsHeartbeatFresh = heartbeatFreshness.isFresh(),
            fgsStartEvidence = heartbeatFreshness.hasStartEvidence(),
            providerEmitting = snapshot.providerEmitting,
            storageOk = snapshot.storageOk,
            identityPersistenceOk = identityPersistenceOk,
            credentialPresent = credentialPresent,
            endpointPresent = endpointPresent,
            relayOriginPresent = identity?.relayOrigin != null,
            identityState = identity?.state,
            silenced = snapshot.silenced,
            engineStartIssued = snapshot.engineStartIssued,
            declaredCaptureForegroundTypes = declaredCaptureForegroundTypes,
        )
    }

    fun diagnostics(): HarnessDiagnostics = assembleDiagnostics(globalFactInputs())

    private fun runPairProbe(rawText: String): HarnessPairProbeResult {
        val result = pairProbe.pairAndProbe(rawText, currentDeviceLabel())
        lastPairProbe = result
        return result
    }

    private fun runRelayPairProbe(link: RelayPairLink): HarnessPairProbeResult {
        val result = relayPairProbe.pairOverRelay(link, currentDeviceLabel())
        lastPairProbe = result
        return result
    }

    private fun <T> withPairLock(block: () -> T): T? {
        val entered = synchronized(cameraStateLock) {
            if (pairLockHeld) return null
            if (!cameraLockHeldByController) {
                if (!cameraLock.tryAcquire()) return null
                cameraLockHeldByController = true
            }
            pairLockHeld = true
            true
        }
        if (!entered) return null
        if (!SyncDrainGate.tryAcquire()) {
            synchronized(cameraStateLock) {
                pairLockHeld = false
                releaseControllerCameraLockIfUnusedLocked()
            }
            return null
        }
        return try {
            block()
        } finally {
            SyncDrainGate.release()
            synchronized(cameraStateLock) {
                pairLockHeld = false
                releaseControllerCameraLockIfUnusedLocked()
            }
        }
    }

    private fun emitDiag(line: String) {
        runCatching { diag(line) }
    }
}

data class SourceRuntimeSnapshot(
    val engineRunning: Boolean,
    val providerEmitting: Boolean,
    val storageOk: Boolean,
    val silenced: SilencedFact,
    val engineStartIssued: Boolean = true,
)

fun sourceRuntimeSnapshotFromEngines(
    engines: Collection<ContinuousSourceEngine>,
    providerEmitting: Boolean,
    storageOk: Boolean,
    engineStartIssued: Boolean,
): SourceRuntimeSnapshot {
    val conditions = engines.mapNotNull { engine -> runCatching { engine.condition() }.getOrNull() }
    return sourceRuntimeSnapshotOf(
        engineRunning = conditions.any { it.running },
        providerEmitting = providerEmitting,
        storageOk = storageOk,
        conditions = conditions,
        engineStartIssued = engineStartIssued,
    )
}

fun sourceRuntimeSnapshotOf(
    engineRunning: Boolean,
    providerEmitting: Boolean,
    storageOk: Boolean,
    conditions: Collection<SourceCondition>,
    engineStartIssued: Boolean = true,
): SourceRuntimeSnapshot =
    SourceRuntimeSnapshot(
        engineRunning = engineRunning,
        providerEmitting = providerEmitting,
        storageOk = storageOk,
        silenced = when {
            conditions.isEmpty() -> SilencedFact.UNKNOWN
            conditions.any { it.silenced == SilencedFact.SILENCED } -> SilencedFact.SILENCED
            conditions.any { it.silenced == SilencedFact.UNKNOWN } -> SilencedFact.UNKNOWN
            else -> SilencedFact.NOT_SILENCED
        },
        engineStartIssued = engineStartIssued,
    )

/** In the background, how long awake after a check finishes the next one may start. */
const val ROUTINE_PROBE_MAX_AGE_MS = 60_000L

/** With the app in the foreground, how long after a check starts the next one may start. */
const val FOREGROUND_CHECK_SPACING_MS = 15_000L

/** A deep sleep at least this long counts as a wake: as long as a drop takes to read offline. */
const val WAKE_GAP_MS = 30_000L
