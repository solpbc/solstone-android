// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.platform.obsidian

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.work.WorkerParameters
import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.obsidian.*
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.fetchJournalCapability
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.SegmentPayload
import app.solstone.core.sources.OBSIDIAN_STREAM
import app.solstone.core.sources.PayloadRef
import app.solstone.platform.foldersync.DISCARDED_LOCALLY
import app.solstone.platform.foldersync.FolderCheckWorker
import app.solstone.platform.foldersync.FolderChecks
import app.solstone.platform.foldersync.FolderDelivery
import app.solstone.platform.foldersync.FolderRuntime
import app.solstone.platform.foldersync.SafFolder
import app.solstone.platform.foldersync.IncompleteFolderListing
import app.solstone.platform.foldersync.journalHasSegment
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.isUnfixableFailedSegment
import java.nio.file.Path
import java.time.ZoneId
import java.util.concurrent.CancellationException

const val OBSIDIAN_WORK_NAME = "solstone-obsidian-check"
internal const val OBSIDIAN_READ_FAILURE_STREAK_KEY = "read_failure_streak"
internal const val OBSIDIAN_BACKGROUND_READ_FAILURE_THRESHOLD = 2
internal val OBSIDIAN_SETUP_ONLY_FAULTS = setOf(
    "not_vault",
    "device_storage",
    "invalid_name",
)

fun isObsidianAttentionFault(fault: String?, enabled: Boolean = true): Boolean = when {
    fault == null -> false
    fault == "turn_off_first" -> false
    fault in OBSIDIAN_SETUP_ONLY_FAULTS -> enabled
    else -> true
}

internal fun recordObsidianFailure(
    ledger: ObsidianLedger,
    globalRoot: String,
    error: Exception,
    interactive: Boolean,
    currentFault: String?,
): String? = when (error) {
    is VaultAccessException -> error.message
    is SecurityException -> "access_lost"
    else -> {
        val currentStreak = runCatching {
            ledger.get(globalRoot, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY)?.toIntOrNull() ?: 0
        }.getOrDefault(0)
        val nextStreak = if (interactive) {
            maxOf(currentStreak + 1, OBSIDIAN_BACKGROUND_READ_FAILURE_THRESHOLD)
        } else {
            currentStreak + 1
        }
        runCatching {
            ledger.put(globalRoot, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY, nextStreak.toString())
        }
        if (interactive || nextStreak >= OBSIDIAN_BACKGROUND_READ_FAILURE_THRESHOLD) {
            if (error is IncompleteFolderListing) error.message ?: "read_failed" else "read_failed"
        } else {
            currentFault
        }
    }
}

internal fun clearObsidianReadFailureStreak(ledger: ObsidianLedger, globalRoot: String) {
    runCatching { ledger.remove(globalRoot, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY) }
}

internal fun resolveObsidianEffectiveFault(
    ledger: ObsidianLedger,
    globalRoot: String,
    inMemoryFault: String?,
    enabled: Boolean,
): String? {
    if (inMemoryFault != null) return inMemoryFault
    if (!enabled) return null
    val persistedStreak = runCatching {
        ledger.get(globalRoot, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY)?.toIntOrNull() ?: 0
    }.getOrDefault(0)
    return if (persistedStreak >= OBSIDIAN_BACKGROUND_READ_FAILURE_THRESHOLD) "read_failed" else null
}

internal fun runObsidianCheckStep(
    stageExisting: () -> Unit,
    scan: () -> Unit,
    allowsDelivery: () -> Boolean,
    closeDue: () -> Unit,
    stageAfter: () -> Unit,
) {
    stageExisting()
    scan()
    if (allowsDelivery()) {
        closeDue()
        stageAfter()
    }
}

internal fun shouldTriggerObsidianCheckOnPauseChange(wasAllowed: Boolean, nowAllowed: Boolean): Boolean =
    !wasAllowed && nowAllowed

object ObsidianRuntimes : FolderRuntime<ObsidianSession>()
interface ObsidianWorkerHost { fun obsidianSessionForWork(): ObsidianSession? }

// Keep this class name for WorkManager requests persisted by older installs.
class ObsidianCheckWorker(context: Context, params: WorkerParameters) : FolderCheckWorker(context, params) {
    override fun runCheck(stopped: () -> Boolean): Boolean =
        (ObsidianRuntimes.current ?: (applicationContext as? ObsidianWorkerHost)?.obsidianSessionForWork())
            ?.runCheckBlocking(stopped) == true
}

data class ObsidianWarning(val vault: String, val device: String?, val lastSynced: String, val token: String)
data class ObsidianUi(
    val configured: Boolean = false, val enabled: Boolean = false, val paused: Boolean = false,
    val settingUp: Boolean = false, val vault: String? = null, val lastChecked: Long? = null,
    val pending: Int = 0, val initialDone: Int = 0, val initialTotal: Int = 0,
    val tooLarge: Int = 0, val unavailable: Int = 0, val fault: String? = null,
    val persistedReadFailure: Boolean = false, val turnOffFirst: Boolean = false,
    val capability: Boolean? = null, val warning: ObsidianWarning? = null,
    val treeUri: String? = null,
    /** The owner turned this off or paused it, and that couldn't be saved yet. */
    val isChoiceUnsaved: Boolean = false,
    /** Obsidian is on and keeps a change that status can't count as waiting: it is paused, or its window is still open. */
    val holdsBack: Boolean = false,
)

/** One actor owns the private ledger, provider scans and the handoff to the normal spool. */
class ObsidianSession(
    context: Context, private val database: SolstonePersistenceDatabase, spoolDir: Path,
    private val wishOn: () -> Boolean, private val setEnabled: (Boolean) -> Boolean,
    private val ownerStopWitness: () -> String?, private val onSealed: () -> Unit,
    private val onChanged: () -> Unit,
    private val currentJournalId: () -> String? = { null },
    private val safFolder: SafFolder = SafFolder(context.contentResolver),
    private val mayReleaseTree: (String) -> Boolean = { false },
) {
    private val appContext = context.applicationContext
    private val ledger = SqliteObsidianLedger(appContext)
    private val reader = SafObsidianVault(safFolder)
    private val engine = ObsidianEngine(ledger, ZoneId.systemDefault())
    private val delivery = FolderDelivery(spoolDir, database)
    @Volatile private var listener: () -> Unit = {}
    @Volatile private var pauseRequested = false
    @Volatile private var offRequested = false
    @Volatile private var stopRequested = false
    @Volatile private var acknowledgedStop: String? = null
    @Volatile var ui = ObsidianUi(); private set
    private var capability: Boolean? = null
    private var warning: ObsidianWarning? = null
    private var fault: String? = null
    private var turnOffFirst = false
    private var lastDuration = 0L
    private var globalPause = false
    private val global = SqliteObsidianLedger.GLOBAL_ROOT

    /** Off or a pause that isn't saved yet. Both count from the moment they are chosen. */
    private var offOwed = false
    private var pauseOwed = false
    private var owedLook = false
    private val checks = FolderChecks(
        appContext, OBSIDIAN_WORK_NAME, ObsidianCheckWorker::class.java, "obsidian-read",
        check = ::checkNow, onFailure = { recordFailure(it, interactive = false) }, backgroundWanted = ::backgroundWanted,
        foregroundDelayMs = {
            when {
                owesSave() -> 60_000L
                isOn() -> (lastDuration * 100).coerceIn(60_000L, 900_000L)
                else -> null
            }
        },
    )
    init { ObsidianRuntimes.register(this); checks.submit { refresh() } }
    fun setListener(next: () -> Unit) { listener = next }
    private fun isOn(): Boolean = wishOn() && !offOwed
    private fun owesSave(): Boolean = offOwed || pauseOwed
    fun hasAccess(): Boolean = ui.configured && ui.fault != "access_lost"
    fun isPaused(): Boolean = ui.paused || ownerStopHolds() || stopRequested
    fun hasRefused(): Boolean = ui.let { it.enabled && it.tooLarge > 0 }
    private fun ownerStopHolds() = obsidianOwnerStopHolds(ownerStopWitness(), acknowledgedStop)
    fun allowsDelivery(): Boolean = !pauseRequested && !offRequested && !stopRequested && !ui.paused && !ownerStopHolds() && wishOn()
    fun onProcessStart() = checks.submit { applyCounters(); schedule(); refresh() }
    fun onForeground(value: Boolean) {
        checks.onForeground(value)
        if (!value) {
            checks.submit {
                if (owesSave()) {
                    settleWhatIsOwed()
                    refresh()
                }
            }
        }
    }
    fun onPauseChanged() = checks.submit {
        val wasAllowed = allowsDelivery()
        if (ownerStopWitness() == null) stopRequested = false
        refresh()
        if (shouldTriggerObsidianCheckOnPauseChange(wasAllowed, allowsDelivery())) {
            checks.checkNow()
        }
    }
    fun onOwnerStopRequested(saved: Boolean) {
        stopRequested = true
        checks.submit { if (!saved) fault = "wish_not_saved"; refresh() }
    }

    /** Reconciles scheduling and UI state right after `source-wishes` recovers or resets. */
    fun onSwitchesReadable() = checks.submit {
        settleWhatIsOwed()
        if (backgroundWanted()) checks.scheduleBackground() else checks.stopScheduling()
        checks.reschedule()
        refresh()
        if (allowsDelivery()) checks.checkNow()
    }
    private fun acknowledgeOwnerStop(token: String?) {
        if (token == null) ledger.remove(global, "settings", "owner_stop_ack")
        else ledger.put(global, "settings", "owner_stop_ack", token)
    }
    fun check(interactive: Boolean = true) = checks.submit {
        try {
            checks.checkNow()
        } catch (e: Exception) {
            recordFailure(e, interactive = interactive)
        }
    }
    fun checkPassive() = checks.submit { checks.checkNow() }

    /** Reconciles delivered or locally retired batches against the ledger without walking the vault. */
    fun observeDelivery() = checks.submit {
        runCatching { stageBatches() }
        refresh()
    }

    internal fun observeDeliveryBlocking() {
        checks.blocking(10) {
            runCatching { stageBatches() }
            refresh()
        }
    }
    fun choose(uri: Uri) {
        val acceptedStop = ownerStopWitness()
        checks.cancelCheck()
        checks.submitChoice(uri) {
            turnOffFirst = false
            ui = ui.copy(settingUp = true, turnOffFirst = false); changed()
            var releaseOnFailure = false
            try {
                val chosen = reader.validate(uri) {
                    val held = safFolder.hasReadGrant(uri)
                    safFolder.persist(uri)
                    releaseOnFailure = !held
                }
                val current = ledger.get(global, "settings", "root")
                if (isOn() && current != null && current != chosen.root) throw VaultAccessException("turn_off_first")
                saveChoice {
                    ledger.put(chosen.root, "meta", "uri", uri.toString())
                    ledger.put(chosen.root, "meta", "vault", chosen.name)
                    ledger.put(global, "settings", "root", chosen.root)
                    ledger.remove(global, "settings", "paused")
                    ledger.remove(global, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY)
                    acknowledgeOwnerStop(acceptedStop)
                }
                releaseOnFailure = false
                saveOn()
                if (current != null && current != chosen.root) {
                    ledger.get(current, "meta", "uri")?.let { old ->
                        checks.releaseIfUnused(Uri.parse(old), safFolder, mayReleaseTree)
                    }
                }
                offRequested = false; pauseRequested = false; pauseOwed = false; stopRequested = false
                fault = null; turnOffFirst = false; warning = null; refresh(); schedule(); checks.checkNow()
            } catch (e: Exception) {
                if (releaseOnFailure) checks.releaseIfUnused(uri, safFolder, mayReleaseTree)
                recordFailure(e, interactive = true)
            }
        }
    }
    fun turnOn() {
        val acceptedStop = ownerStopWitness()
        checks.submitChoice {
            try {
                val root = ledger.get(global, "settings", "root") ?: return@submitChoice
                val uri = ledger.get(root, "meta", "uri") ?: return@submitChoice
                reader.validate(Uri.parse(uri))
                saveOn()
                saveChoice {
                    ledger.remove(global, "settings", "paused")
                    ledger.remove(global, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY)
                    acknowledgeOwnerStop(acceptedStop)
                }
                offRequested = false; pauseRequested = false; pauseOwed = false; stopRequested = false
                fault = null; turnOffFirst = false; warning = null; refresh(); schedule(); checks.checkNow()
            } catch (e: Exception) {
                recordFailure(e, interactive = true)
            }
        }
    }
    fun turnOff() {
        offRequested = true
        checks.cancelCheck()
        checks.submitChoice {
            offOwed = true
            settleWhatIsOwed()
            refresh()
        }
    }
    fun pause() {
        pauseRequested = true
        checks.submitChoice {
            pauseOwed = true
            settleWhatIsOwed()
            refresh()
        }
    }

    /** Save what the owner chose. What can't be saved now is tried again at the next look. */
    private fun settleWhatIsOwed() {
        if (offOwed && setEnabled(false)) {
            offOwed = false
            runCatching { clearObsidianReadFailureStreak(ledger, global) }
            warning = null; fault = null; turnOffFirst = false
            checks.stopScheduling()
        }
        if (pauseOwed) pauseOwed = runCatching { ledger.put(global, "settings", "paused", "1") }.isFailure
    }

    /** What is saved still says on while Off is owed. */
    private fun saveOn() {
        if (!offOwed && !setEnabled(true)) throw VaultAccessException("wish_not_saved")
        offOwed = false
    }

    private fun saveChoice(changes: () -> Unit) {
        try {
            ledger.transaction(changes)
        } catch (_: Exception) {
            throw VaultAccessException("wish_not_saved")
        }
    }
    fun resume() {
        val acceptedStop = ownerStopWitness()
        checks.submitChoice {
            try {
                saveChoice { ledger.remove(global, "settings", "paused"); acknowledgeOwnerStop(acceptedStop) }
                pauseRequested = false; pauseOwed = false; stopRequested = false; refresh()
                checks.checkNow(); onSealed()
            } catch (e: Exception) {
                recordFailure(e, interactive = true)
            }
        }
    }
    fun continueWarning() = checks.submitChoice {
        warning?.let { saveChoice { ledger.put(global, OBSIDIAN_APPROVALS, it.token, "1") } }
        warning = null; refresh(); onSealed()
    }
    fun cancelWarning() = turnOff()

    /**
     * A new pairing: the next check sends the tree's current notes once, after the same-name check,
     * as a first turn-on does. The tree and its grant, the owner's pause, and what is already waiting
     * stay. Runs before the pairing is confirmed, so it is saved before anything can go to the new
     * journal. Returns once saved, or false if that did not happen in time.
     */
    fun restartFirstSetup(): Boolean {
        checks.cancelCheck()
        return checks.restartFirstSetup {
            // A batch the last journal took is settled first, so it does not count toward this
            // journal's first send.
            runCatching { stageBatches() }
            engine.firstSetupAgain(global)
            clearObsidianReadFailureStreak(ledger, global)
            fault = null; turnOffFirst = false; warning = null; capability = null
            refresh()
            true
        }
    }

    /** Invoked by the normal authenticated sender, only after mark confirmation. */
    fun prepareDelivery(client: PlHttpClient, pairingCurrent: () -> Boolean, fingerprint: String = ""): Boolean =
        try {
            askBeforeDelivery(client, pairingCurrent, fingerprint)
        } catch (error: Exception) {
            logDeliveryFailure(error)
            false
        }

    /** The journal is asked from here, so a choice the owner makes meanwhile doesn't wait for its answer. */
    private fun askBeforeDelivery(client: PlHttpClient, pairingCurrent: () -> Boolean, fingerprint: String): Boolean {
        fun isAllowed() = allowsDelivery() && pairingCurrent()
        val isAsked = checks.blocking(60, ::logDeliveryFailure) {
            capability = null
            refresh()
            isAllowed()
        }
        if (isAsked != true) return false
        val answer = fetchJournalCapability(client, OBSIDIAN_CAPABILITY, fingerprint)
        val pending = checks.blocking(60, ::logDeliveryFailure) {
            capability = answer
            refresh()
            if (answer != true || !isAllowed()) return@blocking null
            val names = ledger.batches().map { it.vault }.distinct()
            names.filter { name -> ledger.get(global, OBSIDIAN_APPROVALS, obsidianApprovalKey(name)) == null }
        } ?: return false
        val listed = if (pending.isEmpty()) emptyList() else fetchOtherObsidianVaults(client) ?: return false
        return checks.blocking(60, ::logDeliveryFailure) {
            if (!isAllowed()) return@blocking false
            for (name in pending) {
                val token = obsidianApprovalKey(name)
                val match = listed.firstOrNull { it.vault == name }
                if (match != null) {
                    warning = ObsidianWarning(name, match.device, match.lastSyncedAt, token)
                    refresh(); return@blocking false
                }
                ledger.put(global, OBSIDIAN_APPROVALS, token, "1")
            }
            warning = null; refresh(); isAllowed()
        } ?: false
    }

    private fun logDeliveryFailure(error: Throwable) {
        android.util.Log.w("ObsidianSource", "delivery check failed: ${error.javaClass.simpleName}")
    }

    fun runCheckBlocking(stopped: () -> Boolean): Boolean = checks.runFromWorker(stopped)

    private fun checkNow(signal: CancellationSignal) {
        settleWhatIsOwed()
        if (!isOn()) { refresh(); return }
        val root = ledger.get(global, "settings", "root") ?: return
        val uri = ledger.get(root, "meta", "uri") ?: return
        val began = SystemClock.elapsedRealtime()
        try {
            fun cancelled(): Boolean {
                // A waiting choice, such as Off, goes before the notes that are left. The next look finds them.
                if (Thread.currentThread().isInterrupted || checks.hasWaitingChoice) signal.cancel()
                return signal.isCanceled
            }
            applyCounters(::cancelled)
            runObsidianCheckStep(
                stageExisting = ::stageBatches,
                scan = {
                    val vault = reader.validate(Uri.parse(uri), signal = signal)
                    val entries = reader.walk(vault, signal)
                    val stage = ObsidianReadStage(ledger, root)
                    val needed = engine.entriesNeedingRead(root, entries)
                    stage.fill(needed, { reader.read(vault, it, signal) }, System::currentTimeMillis,
                        cancelled = ::cancelled,
                        progress = { done, total -> if (done % 100 == 0) { ui = ui.copy(settingUp = ui.lastChecked == null, initialTotal = total); changed() } })
                    signal.throwIfCanceled()
                    val now = System.currentTimeMillis()
                    engine.scan(root, vault.name, entries, now, stage::read,
                        cancelled = ::cancelled,
                        readStageToken = stage.token)
                    applyCounters(::cancelled)
                    stage.clearApplied()
                    signal.throwIfCanceled()
                },
                allowsDelivery = ::allowsDelivery,
                closeDue = { engine.closeDueWindows(System.currentTimeMillis(), ::cancelled) },
                stageAfter = ::stageBatches,
            )
            clearObsidianReadFailureStreak(ledger, global)
            fault = null
            turnOffFirst = false
            refresh()
        } finally {
            lastDuration = SystemClock.elapsedRealtime() - began
        }
    }
    private fun applyCounters(stopped: () -> Boolean = { false }) {
        while (true) {
            if (stopped()) throw CancellationException("Obsidian counter apply cancelled")
            val ops = pendingObsidianCounters(ledger)
            if (ops.isEmpty()) return
            database.obsidianIntakeDao().apply(ops, System.currentTimeMillis()) { !stopped() }
            retireObsidianCounters(ledger, ops)
        }
    }
    private fun stageBatches() {
        var staged = false
        for (batch in ledger.batches()) {
            val row = delivery.receipt(batch.keys.day, "obsidian", batch.name)
            if (row != null && row.state == QueueState.EVICTED && row.lastError == DISCARDED_LOCALLY) {
                ledger.transaction {
                    ledger.retireBatch(batch.root, batch.name)
                }
                continue
            }
            if (row.journalHasSegment() || row?.lastError == "removed_in_journal") {
                ledger.transaction {
                    val sent = ledger.get(batch.root, "meta", "initial_sent")?.toInt() ?: 0
                    ledger.put(batch.root, "meta", "initial_sent", (sent + batch.initialNotes).toString())
                    ledger.retireBatch(batch.root, batch.name)
                }
                continue
            }
            // Another journal can retry the existing spool. Do not seal a second copy.
            if (row != null && isUnfixableFailedSegment(row, row.homeInstanceId)) continue
            if (row == null || !delivery.hasPayload(row, batch.name)) {
                val bytes = ledger.batchBytes(batch.root, batch.name) ?: error("Obsidian bytes unavailable")
                val segment = SealedSegment("obsidian", SegmentKey(batch.keys.day, batch.keys.segment), batch.keys,
                    listOf(SegmentPayload("obsidian", PayloadRef(batch.name, OBSIDIAN_MEDIA_TYPE, bytes.size.toLong(), batch.name.removePrefix("obsidian_").removeSuffix(".jsonl")),
                        batch.keys.startEpochMs, batch.keys.endEpochMs)), emptyList())
                check(delivery.seal(segment, bytes) != null) { "spool_not_saved" }
                staged = true
            }
            ledger.markSpooled(batch.root, batch.name)
        }
        if (staged) onSealed()
    }
    private fun backgroundWanted() = owesSave() || (isOn() && ledger.get(global, "settings", "root") != null)

    private fun schedule() {
        if (backgroundWanted()) checks.scheduleBackground()
    }

    private fun refresh() {
        val owesSave = owesSave()
        if (owesSave != owedLook) {
            owedLook = owesSave
            checks.reschedule()
        }
        val root = ledger.get(global, "settings", "root")
        val roots = ledger.roots(); val batches = ledger.batches()
        fun meta(key: String): String? = root?.let { ledger.get(it, "meta", key) }
        acknowledgedStop = ledger.get(global, "settings", "owner_stop_ack")
        globalPause = ownerStopHolds() || stopRequested
        val enabled = isOn()
        val persistedStreak = runCatching {
            ledger.get(global, "settings", OBSIDIAN_READ_FAILURE_STREAK_KEY)?.toIntOrNull() ?: 0
        }.getOrDefault(0)
        val persistedReadFailure = enabled && persistedStreak >= OBSIDIAN_BACKGROUND_READ_FAILURE_THRESHOLD
        val effectiveFault = resolveObsidianEffectiveFault(ledger, global, fault, enabled)
        val instance = currentJournalId()
        val latestObsidian = delivery.latestDelivered(OBSIDIAN_STREAM, instance)
        val activeBatches = batches.filter { batch ->
            if (!batch.spooled) return@filter true
            val row = delivery.receipt(batch.keys.day, "obsidian", batch.name)
            row == null || !isUnfixableFailedSegment(row, instance, latestObsidian)
        }
        ui = ObsidianUi(configured = root != null, enabled = enabled, paused = globalPause || pauseOwed || ledger.get(global, "settings", "paused") == "1",
            vault = meta("vault"), lastChecked = meta("last_scan")?.toLong(),
            pending = roots.sumOf { ledger.keys(it, "pending").size } + activeBatches.sumOf { it.lines },
            initialDone = meta("initial_sent")?.toInt() ?: 0, initialTotal = meta("initial_total")?.toInt() ?: 0,
            tooLarge = meta("too_large")?.toInt() ?: 0, unavailable = meta("unavailable")?.toInt() ?: 0,
            fault = effectiveFault, persistedReadFailure = persistedReadFailure, turnOffFirst = turnOffFirst,
            capability = capability, warning = warning,
            treeUri = meta("uri"), isChoiceUnsaved = owesSave,
            holdsBack = enabled && (ledger.holdsUnspooledChanges() || (root != null && meta("last_scan") == null)),
)
        changed()
    }
    private fun recordFailure(error: Exception, interactive: Boolean = false) {
        if (error is android.os.OperationCanceledException || error is InterruptedException || error is CancellationException) return
        android.util.Log.w("ObsidianSource", "check failed: ${error.javaClass.simpleName}")
        if (error is VaultAccessException && error.message == "turn_off_first") {
            turnOffFirst = true
            refresh()
            return
        }
        fault = recordObsidianFailure(ledger, global, error, interactive, fault)
        refresh()
    }
    private fun changed() { onChanged(); listener() }
    fun close() {
        ObsidianRuntimes.unregister(this)
        checks.close()
        check(checks.awaitClosed(10)) { "Obsidian reads did not stop" }
        ledger.close()
    }
}
