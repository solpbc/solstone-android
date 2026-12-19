// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.solstone.core.identity.PairingGraphSnapshot
import app.solstone.core.pl.PairLinkAcceptance
import app.solstone.core.pl.acceptPairLink
import app.solstone.core.pl.decodeCrockford32
import app.solstone.platform.identity.file.FilePairingGraph
import app.solstone.platform.identity.file.KeyedSetup
import app.solstone.platform.work.KeyedJournal
import app.solstone.platform.work.SyncDrainGate
import app.solstone.platform.work.SyncStores
import app.solstone.platform.work.acquireKeyed
import app.solstone.platform.work.forgetPushAfterCleared
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

internal fun approvalResult(result: KeyedSetup.Result): KeyedSetup.Result =
    if (result === KeyedSetup.Busy) KeyedSetup.Unavailable else result

// Startup recovery can share the drain gate with a background sync. Only
// actionable recovery (e.g. an unfinished comparison) needs a sheet.
internal fun quietLaunch(result: KeyedSetup.Result): Boolean =
    result === KeyedSetup.Empty || result === KeyedSetup.Busy ||
        result is KeyedSetup.Offline

internal class PhoneApproval(private val scope: CoroutineScope) {
    private var opened = false
    private var launchJob: Job? = null

    suspend fun awaitLaunch() {
        launchJob?.join()
    }

    fun onLaunch(stores: SyncStores, automatic: Boolean) {
        if (opened) return
        opened = true
        if (automatic) {
            resume(stores, automatic = true)
            launchJob = job
        }
    }

    class Panel(
        val outcome: KeyedSetup.Result,
        val replacing: Boolean = false,
        val insecure: Boolean = false,
        val intact: Boolean = false,
        val admission: KeyedJournal.Admission? = null,
        val removal: KeyedJournal.Removed? = null,
    )

    var panel by mutableStateOf<Panel?>(null)
        private set
    var waitingForMark by mutableStateOf(false)
        private set
    var approvalPending by mutableStateOf(false)
        private set
    private var ticket = AtomicBoolean()
    private var job: Job? = null
    private var reconnectJob: Job? = null
    private var setup: KeyedSetup? = null

    /**
     * Quiet foreground reconnect after [onLaunch] when the carrier dropped while backgrounded.
     * Does not open a modal dialog; if admitted, [KeyedJournal.observed] updates silently, and if
     * revoked, [observe] displays the ended notice.
     */
    fun reconnectIfConfirmed(stores: SyncStores) {
        if (!opened || panel != null || job?.isActive == true || reconnectJob?.isActive == true) return
        if (AgeSignalGate.closed()) return
        if (stores.publisher.currentSnapshot() is PairingGraphSnapshot.Committed) return
        if (!stores.keyedEnabled || stores.keyedJournal().observed.value !== KeyedJournal.Empty) return
        reconnectJob = scope.launch(Dispatchers.IO) {
            runCatching {
                stores.acquireKeyed(stop = { !isActive || AgeSignalGate.closed() })
            }
        }
    }

    private fun start(
        stores: SyncStores,
        work: (KeyedSetup, () -> Boolean) -> KeyedSetup.Result,
        automatic: Boolean = false,
        incomingLink: Boolean = false,
        done: (KeyedSetup.Result) -> Unit = { panel = Panel(it) },
    ) {
        if (job?.isActive == true) return
        val priorReconnect = reconnectJob
        reconnectJob = null
        priorReconnect?.cancel()
        val current = AtomicBoolean()
        ticket = current
        val controller = (stores.publisher as FilePairingGraph).keyedSetup
        val journal = stores.keyedJournal()
        setup = controller
        if (!automatic) panel = Panel(KeyedSetup.Busy)
        job = scope.launch {
            val result = withContext(Dispatchers.IO) {
                if (priorReconnect != null) {
                    withTimeoutOrNull(5_000L) { priorReconnect.cancelAndJoin() }
                }
                val cancelled = { current.get() || !isActive || AgeSignalGate.closed() }
                if (cancelled()) return@withContext Panel(KeyedSetup.Unavailable)
                fun present(live: KeyedJournal.Result): Panel = when (live) {
                    is KeyedJournal.Removed -> Panel(KeyedSetup.Revoked, removal = live)
                    is KeyedJournal.Admission -> Panel(KeyedSetup.Busy, admission = live)
                    else -> Panel(KeyedSetup.Unavailable)
                }
                try {
                    val previous = journal.observed.value
                    if (previous is KeyedJournal.Admission) return@withContext present(previous.result())
                    if (previous !== KeyedJournal.Empty) return@withContext present(previous)
                    if (!SyncDrainGate.tryAcquire()) {
                        return@withContext Panel(if (automatic) KeyedSetup.Busy else KeyedSetup.Unavailable)
                    }
                    try {
                        val live = journal.observed.value
                        if (live !== KeyedJournal.Empty) return@withContext present(live)
                        val outcome = work(controller, cancelled)
                        if (outcome is KeyedSetup.Connected) {
                            val adopted = journal.adopt(outcome, cancelled)
                            if (adopted is KeyedJournal.Removed) forgetPushAfterCleared(stores)
                            present(adopted)
                        } else {
                            if (outcome === KeyedSetup.Revoked) {
                                journal.noteRevoked()
                                forgetPushAfterCleared(stores)
                            }
                            Panel(if (automatic) outcome else approvalResult(outcome))
                        }
                    } finally {
                        SyncDrainGate.release()
                    }
                } catch (_: Exception) {
                    Panel(KeyedSetup.Unavailable)
                }
            }
            if (current.get() || ticket !== current) return@launch
            val now = journal.observed.value
            approvalPending = result.outcome is KeyedSetup.Pending && now === KeyedJournal.Empty
            waitingForMark = result.outcome is KeyedSetup.Compare && now === KeyedJournal.Empty
            when {
                automatic && now !is KeyedJournal.Removed && (now is KeyedJournal.Admission || quietLaunch(result.outcome)) -> panel = null
                now is KeyedJournal.Removed -> panel = Panel(KeyedSetup.Revoked, removal = now)
                incomingLink && (now is KeyedJournal.Admission || result.outcome is KeyedSetup.Offline) ->
                    panel = Panel(KeyedSetup.Invalid, replacing = true)
                now is KeyedJournal.Admission && now === result.admission -> panel = result
                result.admission != null || now !== KeyedJournal.Empty -> panel = Panel(KeyedSetup.Unavailable)
                else -> done(result.outcome)
            }
        }
    }

    fun observe(live: KeyedJournal.Result) {
        if (live is KeyedJournal.Admission || live is KeyedJournal.Removed) {
            waitingForMark = false
            approvalPending = false
        }
        val shown = panel
        if (live is KeyedJournal.Removed) {
            panel = Panel(KeyedSetup.Revoked, removal = live)
        } else if (shown?.admission != null && shown.admission !== live) {
            panel = Panel(KeyedSetup.Unavailable)
        } else if (live is KeyedJournal.Admission && (shown?.outcome === KeyedSetup.Unavailable || shown?.outcome is KeyedSetup.Offline)) {
            panel = Panel(KeyedSetup.Busy, admission = live)
        }
    }

    fun dismiss() {
        reconnectJob?.cancel()
        ticket.set(true)
        (panel?.outcome as? KeyedSetup.Presentation)?.let { setup?.dismiss(it) }
        panel = null
    }

    fun resume(stores: SyncStores, automatic: Boolean = false, ifEmpty: () -> Unit = {}) {
        reconnectJob?.cancel()
        if (panel != null || job?.isActive == true) return
        if (stores.publisher.currentSnapshot() is PairingGraphSnapshot.Committed) {
            ifEmpty()
            return
        }
        start(stores, { controller, cancelled ->
            val stored = controller.resume()
            if (stored is KeyedSetup.Offline) controller.retry(stored, cancelled) else stored
        }, automatic = automatic) {
            if (it === KeyedSetup.Empty) {
                panel = null
                ifEmpty()
            } else panel = Panel(it)
        }
    }

    /** The shelf already asked for confirmation. Bind that choice to the same generation. */
    fun forgetOffline(stores: SyncStores, expected: KeyedSetup.StoredPairing) {
        reconnectJob?.cancel()
        if (panel != null || job?.isActive == true || AgeSignalGate.closed()) return
        start(stores, { controller, cancelled ->
            val view = controller.resume()
            if (view !is KeyedSetup.Offline || view.pairing != expected.pairing || cancelled()) {
                if (view is KeyedSetup.Presentation) controller.dismiss(view)
                KeyedSetup.Stale
            } else stores.keyedJournal().forgetOffline(view).also {
                if (it === KeyedSetup.Empty || it === KeyedSetup.ForgetPending) forgetPushAfterCleared(stores)
            }
        }) {
            panel = if (it === KeyedSetup.Empty) null else Panel(it)
        }
    }

    fun offer(
        stores: SyncStores,
        raw: String,
        connect: Boolean,
        stage: (String) -> Unit,
        legacy: (PairLinkAcceptance.Accepted) -> Unit,
    ) {
        reconnectJob?.cancel()
        if (panel != null || job?.isActive == true) return
        val accepted = acceptPairLink(raw)
        val paired = stores.publisher.currentSnapshot() is PairingGraphSnapshot.Committed
        if (accepted is PairLinkAcceptance.Rejected && insecureRelay(raw)) {
            panel = Panel(KeyedSetup.Invalid, insecure = true, intact = paired)
            return
        }
        if (paired) {
            if (accepted is PairLinkAcceptance.Accepted) legacy(accepted)
            else panel = Panel(KeyedSetup.Invalid, replacing = true)
            return
        }
        val label = phoneSpec.currentDeviceLabel()
        start(stores, { controller, cancelled ->
            val prior = controller.resume()
            when {
                prior !== KeyedSetup.Empty -> prior
                accepted is PairLinkAcceptance.Accepted -> KeyedSetup.Empty
                raw.length !in 1..1024 -> KeyedSetup.Invalid
                !connect -> if (KeyedSetup.accepts(raw.encodeToByteArray())) KeyedSetup.Empty else KeyedSetup.Invalid
                else -> controller.submit(raw.encodeToByteArray(), label, cancelled)
            }
        }, incomingLink = true) {
            if (it === KeyedSetup.Empty) {
                panel = null
                if (accepted is PairLinkAcceptance.Accepted) legacy(accepted) else stage(raw)
            } else panel = Panel(it)
        }
    }

    // Called only from the explicit removal confirmations. Keep the operation
    // in the view model through rotation and never retarget a stale button.
    fun forget(stores: SyncStores, entry: KeyedJournal.Admission) {
        if (panel != null || job?.isActive == true || AgeSignalGate.closed()) return
        val journal = stores.keyedJournal()
        if (journal.observed.value !== entry) return
        val priorReconnect = reconnectJob
        reconnectJob = null
        priorReconnect?.cancel()
        panel = Panel(KeyedSetup.Busy)
        job = scope.launch {
            val result = withContext(Dispatchers.IO) {
                if (priorReconnect != null) {
                    withTimeoutOrNull(5_000L) { priorReconnect.cancelAndJoin() }
                }
                if (!isActive) return@withContext KeyedSetup.Unavailable
                if (!SyncDrainGate.tryAcquire()) return@withContext KeyedSetup.Unavailable
                try {
                    val outcome = if (AgeSignalGate.closed()) KeyedSetup.Unavailable else journal.forget(entry)
                    if (outcome === KeyedSetup.Empty || outcome === KeyedSetup.Revoked || outcome === KeyedSetup.ForgetPending) {
                        forgetPushAfterCleared(stores)
                    }
                    outcome
                } catch (_: Exception) {
                    KeyedSetup.Unavailable
                } finally {
                    SyncDrainGate.release()
                }
            }
            val live = journal.observed.value
            panel = when {
                live is KeyedJournal.Removed -> Panel(KeyedSetup.Revoked, removal = live)
                result === KeyedSetup.Empty && live === KeyedJournal.Empty -> null
                else -> Panel(approvalResult(result))
            }
        }
    }

    enum class Action { Yes, No, Retry, Abandon, Forget, NewLink }

    fun act(stores: SyncStores, shown: Panel, choice: Action, newLink: () -> Unit) {
        reconnectJob?.cancel()
        if (panel !== shown || job?.isActive == true) return
        val view = shown.outcome
        if (choice == Action.NewLink) {
            val journal = stores.keyedJournal()
            if (shown.removal != null) {
                val removal = shown.removal
                job = scope.launch {
                    withContext(Dispatchers.IO) {
                        if (journal.observed.value === removal) forgetPushAfterCleared(stores)
                    }
                    if (panel !== shown) return@launch
                    if (!journal.acknowledge(removal)) return@launch
                    if (journal.observed.value !== KeyedJournal.Empty) return@launch
                    if (view === KeyedSetup.Invalid || view === KeyedSetup.Interrupted ||
                        view === KeyedSetup.Revoked || view === KeyedSetup.Mismatch) {
                        dismiss()
                        newLink()
                    }
                }
                return
            }
            if (journal.observed.value !== KeyedJournal.Empty) return
            if (view === KeyedSetup.Invalid || view === KeyedSetup.Interrupted ||
                view === KeyedSetup.Revoked || view === KeyedSetup.Mismatch) {
                dismiss()
                newLink()
            }
            return
        }
        val journal = stores.keyedJournal()
        start(stores, { controller, cancelled ->
            val outcome = when {
                view is KeyedSetup.Compare && (choice == Action.Yes || choice == Action.No) ->
                    controller.answer(view, choice == Action.Yes, cancelled)
                view is KeyedSetup.Offline && choice == Action.Forget && !cancelled() -> journal.forgetOffline(view)
                view === KeyedSetup.ForgetPending && choice == Action.Retry && !cancelled() -> journal.retryForget()
                view is KeyedSetup.Pending && choice == Action.Abandon -> controller.abandon(view, cancelled)
                choice == Action.Retry && view is KeyedSetup.Presentation -> controller.retry(view, cancelled)
                else -> {
                    val stored = controller.resume()
                    if (stored is KeyedSetup.Offline) controller.retry(stored, cancelled) else stored
                }
            }
            if ((outcome === KeyedSetup.Empty || outcome === KeyedSetup.ForgetPending) &&
                (choice == Action.Forget || view === KeyedSetup.ForgetPending)
            ) {
                forgetPushAfterCleared(stores)
            }
            outcome
        }) {
            if (it === KeyedSetup.Empty) {
                panel = null
                if (choice != Action.Forget && view !== KeyedSetup.ForgetPending) newLink()
            } else panel = Panel(it)
        }
    }
}

// Diagnostic only. The production parser has already refused the link.
internal fun insecureRelay(raw: String): Boolean {
    if (raw.length > 1024 || raw.substringBefore('#').trim().lowercase() !in
        setOf("https://go.solstone.app/p", "solstone://pair", "solstone://pair/")) return false
    val bytes = runCatching { decodeCrockford32(raw.substringAfter('#', "")) }.getOrNull() ?: return false
    try {
        if (bytes.size <= 27 || bytes[0].toInt() != 6 || bytes[9].toInt() != 1 ||
            (bytes[26].toInt() and 255) != bytes.size - 27) return false
        val origin = bytes.decodeToString(27, bytes.size)
        return origin.startsWith("http://", ignoreCase = true)
    } finally {
        bytes.fill(0)
    }
}
