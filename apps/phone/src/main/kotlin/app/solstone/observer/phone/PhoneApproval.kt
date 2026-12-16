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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean

internal fun approvalResult(result: KeyedSetup.Result): KeyedSetup.Result =
    if (result === KeyedSetup.Busy) KeyedSetup.Unavailable else result

internal class PhoneApproval(private val scope: CoroutineScope) {
    private var opened = false

    fun onLaunch(graph: FilePairingGraph, automatic: Boolean) {
        if (opened) return
        opened = true
        if (automatic) resume(graph)
    }

    class Panel(
        val outcome: KeyedSetup.Result,
        val insecure: Boolean = false,
        val intact: Boolean = false,
    )

    var panel by mutableStateOf<Panel?>(null)
        private set
    private var ticket = AtomicBoolean()
    private var job: Job? = null
    private var setup: KeyedSetup? = null

    private fun start(
        graph: FilePairingGraph,
        work: (KeyedSetup, () -> Boolean) -> KeyedSetup.Result,
        done: (KeyedSetup.Result) -> Unit = { panel = Panel(it) },
    ) {
        if (job?.isActive == true) return
        val current = AtomicBoolean()
        ticket = current
        val controller = graph.keyedSetup
        setup = controller
        panel = Panel(KeyedSetup.Busy)
        job = scope.launch {
            val result = withContext(Dispatchers.IO) {
                val outcome = work(controller) { current.get() || !isActive }
                // This slice proves setup only. The sheet never retains a live transport.
                if (outcome is KeyedSetup.Connected) {
                    try {
                        outcome.close()
                        outcome
                    } catch (_: Exception) {
                        KeyedSetup.Unavailable
                    }
                } else outcome
            }
            if (!current.get() && ticket === current) done(approvalResult(result))
        }
    }

    fun dismiss() {
        ticket.set(true)
        (panel?.outcome as? KeyedSetup.Presentation)?.let { setup?.dismiss(it) }
        panel = null
    }

    fun resume(graph: FilePairingGraph, ifEmpty: () -> Unit = {}) {
        if (panel != null || job?.isActive == true) return
        if (graph.currentSnapshot() is PairingGraphSnapshot.Committed) {
            ifEmpty()
            return
        }
        start(graph, { controller, cancelled ->
            val stored = controller.resume()
            if (stored is KeyedSetup.Offline) controller.retry(stored, cancelled) else stored
        }) {
            if (it === KeyedSetup.Empty) {
                panel = null
                ifEmpty()
            } else panel = Panel(it)
        }
    }

    fun offer(
        graph: FilePairingGraph,
        raw: String,
        connect: Boolean,
        stage: (String) -> Unit,
        legacy: (PairLinkAcceptance.Accepted) -> Unit,
    ) {
        if (panel != null || job?.isActive == true) return
        val accepted = acceptPairLink(raw)
        val paired = graph.currentSnapshot() is PairingGraphSnapshot.Committed
        if (accepted is PairLinkAcceptance.Rejected && insecureRelay(raw)) {
            panel = Panel(KeyedSetup.Invalid, insecure = true, intact = paired)
            return
        }
        if (paired) {
            if (accepted is PairLinkAcceptance.Accepted) legacy(accepted)
            else panel = Panel(KeyedSetup.Invalid, intact = true)
            return
        }
        val label = phoneSpec.currentDeviceLabel()
        start(graph, { controller, cancelled ->
            val prior = controller.resume()
            when {
                prior is KeyedSetup.Offline -> controller.retry(prior, cancelled)
                prior !== KeyedSetup.Empty -> prior
                accepted is PairLinkAcceptance.Accepted -> KeyedSetup.Empty
                raw.length !in 1..1024 -> KeyedSetup.Invalid
                !connect -> if (KeyedSetup.accepts(raw.encodeToByteArray())) KeyedSetup.Empty else KeyedSetup.Invalid
                else -> controller.submit(raw.encodeToByteArray(), label, cancelled)
            }
        }) {
            if (it === KeyedSetup.Empty) {
                panel = null
                if (accepted is PairLinkAcceptance.Accepted) legacy(accepted) else stage(raw)
            } else panel = Panel(it)
        }
    }

    enum class Action { Yes, No, Retry, Abandon, NewLink }

    fun act(graph: FilePairingGraph, shown: Panel, choice: Action, newLink: () -> Unit) {
        if (panel !== shown || job?.isActive == true) return
        val view = shown.outcome
        if (choice == Action.NewLink) {
            if (view === KeyedSetup.Invalid || view === KeyedSetup.Interrupted ||
                view === KeyedSetup.Revoked || view === KeyedSetup.Mismatch) {
                dismiss()
                newLink()
            }
            return
        }
        start(graph, { controller, cancelled ->
            when {
                view is KeyedSetup.Compare && (choice == Action.Yes || choice == Action.No) ->
                    controller.answer(view, choice == Action.Yes, cancelled)
                view is KeyedSetup.Pending && choice == Action.Abandon -> controller.abandon(view, cancelled)
                choice == Action.Retry && view is KeyedSetup.Presentation -> controller.retry(view, cancelled)
                else -> {
                    val stored = controller.resume()
                    if (stored is KeyedSetup.Offline) controller.retry(stored, cancelled) else stored
                }
            }
        }) {
            if (it === KeyedSetup.Empty) {
                panel = null
                newLink()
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
