// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.math.BigDecimal

/** What the journal page reports Back would undo next (`contracts/journal-web-host/back-host-contract.json`). */
internal enum class JournalBackState(val wire: String) {
    NONE("none"),
    LINK("link"),
    MOVE("move"),
    LAYER("layer"),
    ;

    companion object {
        fun fromWire(value: String?): JournalBackState? = entries.firstOrNull { it.wire == value }
    }
}

/** The vendored `back-host-contract.json`: tokens shared between the journal page and the app. */
internal data class BackHostContract(
    val json: String,
    val capability: String,
    val version: Int,
    val messageVersion: Int,
    val state: String,
    val states: Set<String>,
    val read: String,
    val undo: String,
    val statusCapability: String,
    val unsupported: String,
)

private val JS_IDENTIFIER = Regex("^[A-Za-z_$][A-Za-z0-9_$]*$")

internal fun parseBackHostContract(bytes: ByteArray): BackHostContract? = runCatching {
    val text = String(bytes, Charsets.UTF_8)
    val root = parseJson(text) as Map<*, *>
    val version = (root["version"] as? BigDecimal)?.intValueExact() ?: return null
    val messageVersion = (root["messageVersion"] as? BigDecimal)?.intValueExact() ?: return null
    if (version != 2 || messageVersion != 1) return null
    if (root["topFrameOnly"] != true) return null
    fun name(key: String) = (root[key] as? String)?.takeIf { it.isNotEmpty() }
    val capability = name("capability") ?: return null
    val state = name("state") ?: return null
    val read = name("read")?.takeIf(JS_IDENTIFIER::matches) ?: return null
    val undo = name("undo")?.takeIf(JS_IDENTIFIER::matches) ?: return null
    val statusCapability = name("statusCapability") ?: return null
    val unsupported = name("unsupported") ?: return null
    val states = (root["states"] as? List<*>)?.map { it as String }?.toSet() ?: return null
    if (!states.containsAll(JournalBackState.entries.map { it.wire })) return null
    BackHostContract(
        json = toJson(root),
        capability = capability,
        version = version,
        messageVersion = messageVersion,
        state = state,
        states = states,
        read = read,
        undo = undo,
        statusCapability = statusCapability,
        unsupported = unsupported,
    )
}.getOrNull()

internal fun parseBackStateMessage(contract: BackHostContract, message: Map<*, *>): JournalBackState? {
    if (message["type"] != contract.state) return null
    val version = when (val raw = message["version"]) {
        is BigDecimal -> runCatching { raw.intValueExact() }.getOrNull()
        is Int -> raw
        is Long -> if (raw in Int.MIN_VALUE..Int.MAX_VALUE) raw.toInt() else null
        else -> null
    } ?: return null
    if (version != contract.messageVersion) return null
    val id = message["id"] as? String ?: return null
    if (id.isBlank()) return null
    val wire = message["state"] as? String ?: return null
    if (wire !in contract.states) return null
    return JournalBackState.fromWire(wire)
}

internal fun parseEvaluatedBackState(raw: String?): JournalBackState? {
    val trimmed = raw?.trim() ?: return null
    if (trimmed.isEmpty() || trimmed == "null" || trimmed == "undefined") return null
    val decoded = runCatching { parseJson(trimmed) }.getOrNull() as? String ?: return null
    return JournalBackState.fromWire(decoded)
}

internal fun parseEvaluatedBackUndo(raw: String?): Boolean = raw?.trim() == "true"

internal fun backStateReadScript(contract: BackHostContract): String =
    "(function(){try{var f=window[\"${contract.read}\"];return typeof f==='function'?f():null;}catch(_){return null;}})()"

internal fun backUndoScript(contract: BackHostContract): String =
    "(function(){try{var f=window[\"${contract.undo}\"];return typeof f==='function'&&f()===true;}catch(_){return false;}})()"

/** Seam over [WebView.evaluateJavascript] and main-thread delayed callbacks so [DashboardBack] runs on JVM. */
internal interface BackJsExecutor {
    fun evaluate(script: String, callback: (String?) -> Unit)
    fun postDelayed(delayMs: Long, task: Runnable)
    fun removeCallbacks(task: Runnable)
}

internal class WebViewBackJsExecutor(
    private val webView: WebView,
    private val main: Handler = Handler(Looper.getMainLooper()),
) : BackJsExecutor {
    override fun evaluate(script: String, callback: (String?) -> Unit) {
        val run = {
            try {
                webView.evaluateJavascript(script) { result -> callback(result) }
            } catch (_: RuntimeException) {
                callback(null)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) run() else main.post(run)
    }

    override fun postDelayed(delayMs: Long, task: Runnable) {
        main.postDelayed(task, delayMs)
    }

    override fun removeCallbacks(task: Runnable) {
        main.removeCallbacks(task)
    }
}

/**
 * Tracks the journal document's `back.state` (`none`, `link`, `move`, `layer`) and asks the page
 * to undo one step via `solstoneJournalBack()`.
 *
 * - Every document starts at [JournalBackState.NONE]; navigation or BFCache restore resets state
 *   and bumps [generation] so late callbacks from a previous document are ignored.
 * - [refreshState] reads `solstoneJournalBackState()` when the journal becomes visible again,
 *   ignoring stale reads if a fresher `back.state` push arrived while the read was in flight.
 * - [requestBack] guards against hung renderers with a short timeout; on `false`, missing
 *   function, exception, or timeout, state resets to [JournalBackState.NONE] and the host fallback
 *   runs once.
 */
internal class DashboardBack(
    val contract: BackHostContract,
    private val executor: BackJsExecutor,
    private val timeoutMs: () -> Long = { PhoneJournalTestHooks.dashboardBackTimeoutMs ?: DEFAULT_TIMEOUT_MS },
) {
    private class InFlight(val timeout: Runnable) {
        var settled = false
    }

    var state by mutableStateOf(JournalBackState.NONE)
        private set

    /** True once the current document has spoken a valid `back.state` or `solstoneJournalBackState()`. */
    var documentSpoke by mutableStateOf(false)
        private set

    private var generation = 0L
    private var stateEpoch = 0L
    private var retired = false
    private var inFlight: InFlight? = null
    private var activeSource: Any? = null
    private val retiredSources = java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>())

    fun documentStarted(vararg alsoRetire: Any?) {
        cancelInFlight()
        activeSource?.let(retiredSources::add)
        alsoRetire.forEach { it?.let(retiredSources::add) }
        activeSource = null
        generation++
        stateEpoch++
        state = JournalBackState.NONE
        documentSpoke = false
    }

    fun persistedRestore(source: Any) {
        if (retired) return
        activeSource?.takeIf { it !== source }?.let(retiredSources::add)
        retiredSources.remove(source)
        cancelInFlight()
        activeSource = source
        generation++
        stateEpoch++
        state = JournalBackState.NONE
        documentSpoke = false
    }

    fun cancelInFlight() {
        val current = inFlight ?: return
        current.settled = true
        inFlight = null
        executor.removeCallbacks(current.timeout)
    }

    fun retire() {
        if (retired) return
        retired = true
        documentStarted()
    }

    fun receive(message: Map<*, *>, source: Any? = null): Boolean {
        if (retired) return false
        if (source != null) {
            if (source in retiredSources) return false
            if (activeSource != null && activeSource !== source) return false
        }
        val parsed = parseBackStateMessage(contract, message) ?: return false
        if (source != null) activeSource = source
        stateEpoch++
        documentSpoke = true
        state = parsed
        return true
    }

    fun receiveJson(raw: String, source: Any? = null): Boolean {
        val parsed = runCatching { parseJson(raw) }.getOrNull() as? Map<*, *> ?: return false
        return receive(parsed, source)
    }

    fun refreshState() {
        if (retired) return
        val gen = generation
        val epoch = stateEpoch
        executor.evaluate(backStateReadScript(contract)) { raw ->
            if (retired || generation != gen || stateEpoch != epoch) return@evaluate
            val parsed = parseEvaluatedBackState(raw)
            if (parsed != null) {
                documentSpoke = true
                state = parsed
            } else {
                // Before the journal's PIN is entered neither function exists: treat as none
                // without marking the document as speaking the contract (preserves older journals).
                state = JournalBackState.NONE
            }
        }
    }

    fun requestBack(onFallback: () -> Unit) {
        if (retired || inFlight != null) return
        val gen = generation
        lateinit var request: InFlight
        val timeout = Runnable {
            if (retired || generation != gen || request.settled) return@Runnable
            request.settled = true
            if (inFlight === request) inFlight = null
            stateEpoch++
            state = JournalBackState.NONE
            onFallback()
        }
        request = InFlight(timeout)
        inFlight = request
        executor.postDelayed(timeoutMs().coerceAtLeast(1L), timeout)
        executor.evaluate(backUndoScript(contract)) { raw ->
            executor.removeCallbacks(timeout)
            if (inFlight === request) inFlight = null
            if (request.settled || retired || generation != gen) return@evaluate
            request.settled = true
            if (!parseEvaluatedBackUndo(raw)) {
                stateEpoch++
                state = JournalBackState.NONE
                onFallback()
            }
        }
    }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 1_000L
    }
}
