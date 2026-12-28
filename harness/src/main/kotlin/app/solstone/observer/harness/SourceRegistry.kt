// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.diagnostics.PairingFact
import app.solstone.core.diagnostics.SourceFacts
import app.solstone.core.diagnostics.reduce
import app.solstone.core.model.SilencedFact
import app.solstone.core.model.ReasonCode
import app.solstone.core.sources.ContinuousSourceEngine
import app.solstone.core.sources.EmissionSink
import app.solstone.core.sources.SOURCES_WITHOUT_OBSERVER
import app.solstone.core.sources.SourceCondition
import app.solstone.platform.fgs.CaptureForegroundType
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.fgs.capturePermission
import app.solstone.platform.fgs.capturePermissionGranted
import app.solstone.platform.fgs.PermissionStatus

class SourcesSubscription(private val closeAction: () -> Unit) {
    private var closed = false

    fun close() {
        if (closed) return
        closed = true
        closeAction()
    }
}

interface SourcesReader {
    fun snapshot(): SourcesReadModel
    fun setWish(sourceId: String, wish: SourceWish): SourceToggleResult
    fun subscribe(listener: SourcesChangeListener): SourcesSubscription

    /**
     * The runtime permissions this one source needs, so it can be asked for its own and nothing
     * else.
     *
     * Empty for an unknown source and for a source that declares no capture type — ⛔ an empty
     * result means *ask for nothing*, never *ask for everything*, which is the behaviour this
     * replaces. ✅ That is also why the default is empty rather than abstract: asking for nothing is
     * the fail-safe direction, so a fake that has no opinion cannot accidentally over-request.
     */
    fun requiredPermissions(sourceId: String): List<String> = emptyList()

    /**
     * A fresh read of the runtime permission state.
     *
     * 🔴 **The migration backfill has to run HERE and not only at construction, and the reason is a
     * real owner rather than a test.** A capture permission granted **outside the app, in system
     * Settings**, is an affirmative grant, and an affirmative grant IS an expressed wish — but
     * nothing reconstructs the registry when the owner comes back, so a construction-only backfill
     * leaves that source reading `ready to set up` forever with the permission sitting granted.
     *
     * 🔴 **Call this from an activity lifecycle point, never from `refreshPermissions()`.** Hooking
     * the query was the first attempt and it was wrong twice over: a dozen internal paths call
     * `refreshPermissions` — including `startReadiness` inside `reconcile` — so a query acquired a
     * side effect, and `ObserverAppContainer` runs on ONE `newSingleThreadExecutor`, so expressing
     * and actuating inside it starves whatever is queued behind. Two instrumented tests started
     * failing **order-dependently** and passing in isolation.
     *
     * ✅ Returning from system Settings is an activity resume, so `onResume` is both the narrowest
     * place the event can be observed and the only place it actually happens.
     *
     * ⚠ Default no-op, so a fake that models only reads is unaffected.
     */
    fun onPermissionStatus(status: PermissionStatus) = Unit

    /**
     * A runtime permission request for [sourceId] is on screen, or has just closed.
     *
     * ⚠ Without it a source reads `needs attention: permissions needed` **while the dialog asking
     * for that permission is up** — the fault word arriving as the direct result of saying yes.
     * ⛔ One source at a time: the request is per-source now, so a second one replaces the first
     * rather than accumulating.
     */
    fun setPermissionRequestInFlight(sourceId: String?) = Unit
}

class SourceRegistry(
    private val controller: HarnessController,
    registrations: List<SourceRegistration>,
    private val main: MainPoster,
    private val wishStore: SourceWishStore,
    /**
     * Whether the owner has explicitly stopped intake — ⛔ **not** whether it happens to be down.
     *
     * Defaults to never-stopped, so a surface without a stop control is unaffected and a fake that
     * models only the sources keeps its meaning.
     */
    private val ownerStopped: () -> Boolean = { false },
    /**
     * Whether something other than this source asked the owner for its permission. Then a grant with no
     * entry isn't proof that the source ran, so [backfill] records `Off` for it instead of `On`.
     *
     * ⛔ Called at construction and under [lock], so it must not reach back into this registry.
     */
    private val permissionAskedElsewhere: (sourceId: String) -> Boolean = { false },
) : SourcesReader {
    private val lock = Any()
    private val wishes = LinkedHashMap<String, SourceWish>()

    /**
     * The entries the store actually holds — ⛔ never the default-filled [wishes] map.
     *
     * 🔴 `setWish` used to persist `wishes.toMap()`, and `wishes` is built by filling every
     * registration with a default. So **one owner act on one source wrote an explicit entry for
     * every registered source.** Invisible while the written value equalled the default; the moment
     * absence carries meaning it manufactures owner intent for sources nobody chose.
     */
    private val persisted = LinkedHashMap<String, SourceWish>()

    /** Ids the owner has actually expressed a wish for. ⛔ Not the same set as [wishes]'s keys. */
    private val expressed = LinkedHashSet<String>()

    /** A store that exists and would not read, with its sanitized diagnostic failure. */
    @Volatile private var unreadableState: WishStoreState.Unreadable? = null

    val storeUnreadable: Boolean get() = unreadableState != null

    fun unreadableState(): WishStoreState.Unreadable? = unreadableState

    /** Runs after a store that would not read becomes readable again or is explicitly reset. */
    @Volatile var onStoreReadAgain: (() -> Unit)? = null

    /** The one source whose permission dialog is on screen, if any. */
    @Volatile private var permissionRequestFor: String? = null
    private val bound: List<BoundSource>
    private val listeners = mutableListOf<SourcesChangeListener>()

    val engines: List<ContinuousSourceEngine>

    init {
        require(registrations.all { it.sourceId.isNotBlank() }) { "sourceId must be non-blank" }
        val ids = registrations.map { it.sourceId }
        require(ids.size == ids.toSet().size) { "sourceId values must be unique" }
        when (val state = wishStore.read()) {
            is WishStoreState.Loaded -> {
                persisted.putAll(state.withoutScreenOn())
                expressed.addAll(persisted.keys)
            }
            WishStoreState.Absent -> Unit
            is WishStoreState.Unreadable -> {
                // ⛔ Fail closed for every source. An unreadable switch store tells us nothing about
                // what the owner chose, so nothing actuates and every source surfaces `NEEDS_ATTENTION`
                // with `WISH_STORE_UNREADABLE` (with `wishExpressed = false` so detail views never claim
                // the owner chose `Off`). The unreadable file on disk stays untouched until a retry
                // succeeds or the owner explicitly chooses to start with switches off.
                unreadableState = state
            }
        }
        // 🔴 `?: SourceWish.Off`, and the flip is the behaviour half of this rule. A source the owner
        // has never asked for is NOT ACTUATED — "reads ready to set up" and "is not running" are one
        // state, never a label over a source that is quietly on. [expressed] is what tells this
        // resolved `Off` apart from an `Off` the owner chose.
        registrations.forEach { wishes[it.sourceId] = persisted[it.sourceId] ?: SourceWish.Off }
        bound = registrations.map(::BoundSource)
        engines = bound.filterNot { it.registration.runsWithoutObserver }
        controller.sourcesReader = this
        backfillAlreadyRunningSources()
    }

    override fun snapshot(): SourcesReadModel {
        val inputs = controller.globalFactInputs()
        val unreadable = unreadableState
        val globalFacts = sourceFactsFor(inputs).copy(switchesUnreadable = unreadable != null)
        // ⚠ The observer row is an aggregate, not a source, so it has no wish of its own to express.
        // Leaving the fact at its `true` default keeps it out of the new branch deliberately.
        val (state, reason) = reduce(globalFacts)
        return SourcesReadModel(
            observer = ObserverStatus(
                state = state,
                reason = reason,
                paired = globalFacts.pairing == PairingFact.PAIRED,
            ),
            sources = bound.map { it.status(globalFacts, inputs.permissionStatus) },
            unreadableSwitches = unreadable,
        )
    }

    override fun setWish(sourceId: String, wish: SourceWish): SourceToggleResult =
        setWish(sourceId, wish, onCommitted = {})

    fun setWish(
        sourceId: String,
        wish: SourceWish,
        onCommitted: () -> Unit,
    ): SourceToggleResult {
        val isScreenSessionOff = sourceId == "screen" && wish == SourceWish.Off
        if (!isScreenSessionOff) {
            tryReadStoreAgain()
        }
        val wrapper = synchronized(lock) {
            if (sourceId !in wishes) return SourceToggleResult.UnknownSource
            if (!isScreenSessionOff) {
                val unreadable = unreadableState
                if (unreadable != null) {
                    return SourceToggleResult.NotSaved(WishSaveOutcome.OriginalIntact(unreadable.detail))
                }
            }
            // ⛔ One source's act writes one source's entry. Persisting the default-filled map here
            // is what manufactured expressed wishes for every other source.
            val outcome = persistWish(sourceId, wish)
            if (outcome !is WishSaveOutcome.Committed) {
                return SourceToggleResult.NotSaved(outcome)
            }
            bound.first { it.sourceId == sourceId }
        }
        onCommitted()
        val result = wrapper.actuate(retryFailedStart = wish == SourceWish.On)
        notifyListeners()
        return result
    }

    /**
     * Non-destructively retries reading an unreadable switch store.
     *
     * Returns `true` when the store is readable (either already readable or just recovered), or
     * `false` if it remains unreadable (updating [unreadableState] with the latest sanitized error).
     */
    fun tryReadStoreAgain(): Boolean {
        var recovered = false
        var detailChanged = false
        val changed = synchronized(lock) {
            val previousUnreadable = unreadableState ?: return true
            when (val read = wishStore.read()) {
                is WishStoreState.Unreadable -> {
                    unreadableState = read
                    detailChanged = read != previousUnreadable
                    emptyList()
                }
                WishStoreState.Absent -> {
                    val before = wishes.toMap()
                    val owedOff = persisted.filter { (_, wish) -> wish == SourceWish.Off }
                    unreadableState = null
                    recovered = true
                    persisted.clear()
                    persisted.putAll(owedOff)
                    expressed.retainAll(setOf("screen"))
                    expressed.addAll(persisted.keys)
                    bound.filter { it.sourceId != "screen" }
                        .forEach { wishes[it.sourceId] = persisted[it.sourceId] ?: SourceWish.Off }
                    if (owedOff.isNotEmpty()) wishStore.saveAll(persisted.toMap())
                    backfill(controller.permissionStatus)
                    bound.filter { wishes[it.sourceId] != before[it.sourceId] }
                }
                is WishStoreState.Loaded -> {
                    val loaded = read.withoutScreenOn()
                    val before = wishes.toMap()
                    // What [expressOffIfUnexpressed] couldn't save. An entry in the store goes before it.
                    val owedOff = persisted.filter { (id, wish) -> wish == SourceWish.Off && id !in loaded }
                    unreadableState = null
                    recovered = true
                    persisted.clear()
                    persisted.putAll(loaded + owedOff)
                    // A live screen session is never in the store.
                    expressed.retainAll(setOf("screen"))
                    expressed.addAll(persisted.keys)
                    bound.filter { it.sourceId != "screen" }
                        .forEach { wishes[it.sourceId] = persisted[it.sourceId] ?: SourceWish.Off }
                    // If this isn't saved, it still counts now and goes with the next save.
                    if (owedOff.isNotEmpty()) wishStore.saveAll(persisted.toMap())
                    // As at a normal start, so a source without an entry goes on where it would have started.
                    backfill(controller.permissionStatus)
                    bound.filter { wishes[it.sourceId] != before[it.sourceId] }
                }
            }
        }
        if (recovered) {
            changed.forEach { it.actuate() }
            notifyListeners()
            // Posted, so a choice that is being saved now is in place first.
            main.post { onStoreReadAgain?.invoke() }
            return true
        }
        if (detailChanged) {
            notifyListeners()
        }
        return false
    }

    /**
     * Explicit owner recovery action: replaces the switches store with an explicit all-off store
     * for capture-permission sources (so neither Welcome nor permission backfill re-enables
     * anything on future launches). Honors the owner's confirmed choice even if a transient read
     * error cleared concurrently before confirmation reached this lock.
     */
    fun resetUnreadableStore(): WishSaveOutcome {
        var changed: List<BoundSource> = emptyList()
        val outcome = synchronized(lock) {
            val before = wishes.toMap()
            val resetMap = LinkedHashMap<String, SourceWish>()
            // Preserve any in-memory owedOff entries recorded while unreadable.
            persisted.filter { (_, wish) -> wish == SourceWish.Off }.forEach { (id, wish) ->
                resetMap[id] = wish
            }
            // Write explicit `Off` for every capture-permission source (excluding `screen`, which
            // never persists `On`) so `backfill()` will never resurrect granted permissions on
            // resume or process restart, while passive sources remain unexpressed until configured.
            bound.filter { it.registration.captureForegroundType != null && it.sourceId != "screen" }
                .forEach { resetMap[it.sourceId] = SourceWish.Off }
            val saveOutcome = wishStore.saveAll(resetMap)
            if (saveOutcome is WishSaveOutcome.Committed) {
                unreadableState = null
                persisted.clear()
                persisted.putAll(resetMap)
                expressed.retainAll(setOf("screen"))
                expressed.addAll(persisted.keys)
                bound.filter { it.sourceId != "screen" }
                    .forEach { wishes[it.sourceId] = persisted[it.sourceId] ?: SourceWish.Off }
                changed = bound.filter { wishes[it.sourceId] != before[it.sourceId] }
            }
            saveOutcome
        }
        if (outcome is WishSaveOutcome.Committed) {
            changed.forEach { it.actuate() }
            notifyListeners()
        }
        return outcome
    }

    private fun WishStoreState.Loaded.withoutScreenOn(): Map<String, SourceWish> =
        this.wishes.mapValues { (id, wish) -> if (id == "screen") SourceWish.Off else wish }

    /** ⚠ Call under [lock]. */
    private fun persistWish(sourceId: String, wish: SourceWish): WishSaveOutcome {
        if (sourceId == "screen" && wish == SourceWish.Off) {
            // Ending consent must not depend on another disk write. A successful start
            // already persisted Off; keep that history while clearing the live wish.
            wishes[sourceId] = SourceWish.Off
            expressed.add(sourceId)
            return WishSaveOutcome.Committed
        }
        val priorPersisted = persisted[sourceId]
        val priorExpressed = sourceId in expressed
        val priorWish = wishes[sourceId]
        // Remember that screen was set up, but never persist a restartable On session.
        persisted[sourceId] = if (sourceId == "screen") SourceWish.Off else wish
        wishes[sourceId] = wish
        expressed.add(sourceId)
        val outcome = wishStore.saveAll(persisted.toMap())
        if (outcome !is WishSaveOutcome.Committed) {
            if (priorPersisted != null) persisted[sourceId] = priorPersisted else persisted.remove(sourceId)
            if (!priorExpressed) expressed.remove(sourceId)
            if (priorWish != null) wishes[sourceId] = priorWish else wishes.remove(sourceId)
        } else {
            // The file now holds exactly [persisted], so it no longer counts as one that wouldn't read.
            unreadableState = null
        }
        return outcome
    }

    /**
     * An already-running source has an expressed wish, whatever the store says.
     *
     * 🔴 **A wish store that predates this rule is not evidence of absence — it is a store that was
     * never asked the question.** No permission path ever wrote a wish, so every owner who granted a
     * permission on an earlier build has an empty store while their sources have been capturing for
     * months. Without this they read correctly until the day they revoke a permission in system
     * settings, and then a source that ran for months reports never-set-up — swallowing a genuine
     * fault across the installed base while looking like the fix working.
     *
     * ✅ On this platform a granted permission **is** the proof it ran: the wish defaulted on, so a
     * granted permission meant the engine was actuated on every build up to now.
     *
     * ⚠ Runs at construction, once per process, off any render or refresh path — ⛔ never on the
     * status-poll cadence. It needs no persisted marker: after the first successful pass the entries
     * exist, so it is idempotent, and if the permission read is not yet real it simply writes
     * nothing and a later launch retries. ⛔ It never writes over an entry the owner already has.
     */
    /**
     * ⛔ Self-fetches the permission status, so it is only safe from [init].
     *
     * Calling it from a permission-refresh hook would re-enter `refreshPermissions`, which is what
     * calls the hook. [backfill] is the reentrant-safe form.
     */
    fun restartStoppedEngines() {
        val inputs = controller.globalFactInputs()
        val globalFacts = sourceFactsFor(inputs)
        var changed = false
        for (b in bound) {
            if (b.registration.runsWithoutObserver) continue
            if (!b.isStarted()) continue
            if (!b.registration.requiredPermissionsGranted(inputs.permissionStatus)) continue
            if (b.status(globalFacts, inputs.permissionStatus).reason != ReasonCode.ENGINE_STOPPED) continue
            b.actuate(retryFailedStart = true)
            changed = true
        }
        if (changed) refreshSubscribers()
    }

    private fun backfillAlreadyRunningSources() {
        val status = runCatching { controller.refreshPermissions() }.getOrNull() ?: return
        backfill(status)
    }

    /**
     * Give every source with a live capture permission and no store entry one: `On`, or `Off` when
     * the permission was [asked for by something else][permissionAskedElsewhere]. That grant says
     * nothing about the source, and builds that asked without recording an `Off` first can still hand
     * one over.
     *
     * ⚠ **Idempotent by construction:** it only ever ADDS an entry where there is none at all, so an
     * explicit `Off` the owner chose survives every run, and a second run over the same state writes
     * nothing.
     *
     * Returns the sources it newly turned on, because a caller after construction has to actuate them —
     * ⛔ marking a source on without starting it is the halves-apart failure this whole rule exists
     * to prevent.
     */
    private fun backfill(status: PermissionStatus): List<BoundSource> {
        // ⛔ Never write over a store we could not read: it tells us nothing about what the owner
        // chose, so every id in it would look missing.
        if (storeUnreadable) return emptyList()
        return synchronized(lock) {
            val missing = bound.filter { it.sourceId !in expressed }
                .filter { b ->
                    val type = b.registration.captureForegroundType ?: return@filter false
                    capturePermissionGranted(type, status)
                }
            if (missing.isEmpty()) return@synchronized emptyList()
            missing.forEach {
                val wish = if (permissionAskedElsewhere(it.sourceId)) SourceWish.Off else SourceWish.On
                persisted[it.sourceId] = wish
                expressed.add(it.sourceId)
                wishes[it.sourceId] = wish
            }
            val outcome = wishStore.saveAll(persisted.toMap())
            if (outcome !is WishSaveOutcome.Committed) {
                missing.forEach {
                    persisted.remove(it.sourceId)
                    expressed.remove(it.sourceId)
                    wishes[it.sourceId] = SourceWish.Off
                }
                return@synchronized emptyList()
            }
            missing.filter { wishes[it.sourceId] == SourceWish.On }
        }
    }

    /**
     * Record `Off` for [sourceId] when the owner has expressed nothing for it; otherwise leave it.
     *
     * 🔴 **For a capture permission that is about to be granted for something that is not this
     * source.** The pairing scanner needs the camera to read one code. [backfill] reads a live
     * capture permission with no entry as the owner having asked for the source, so without this,
     * allowing the camera to scan a code turned timed photos on and started intake — consent to one
     * thing taken as consent to another.
     *
     * ✅ [backfill] never writes over an entry, so an explicit `Off` written *before* the grant is
     * sufficient by construction; ⛔ nothing here weakens the backfill, which still owes `On` to an
     * owner who granted the permission with no entry, unless something else asked for it.
     *
     * ⚠ One atomic step rather than [isWishExpressed] then [setWish]: `setWish` overwrites, and a
     * check made outside the lock could replace an `On` the owner chose in between. Nothing is
     * actuated, because an unexpressed source resolves `Off` and was never started.
     *
     * Returns whether it wrote. Always false for an unknown source, an expressed one, and a store
     * that still would not read. There the `Off` counts at once and is saved when the store reads, if
     * it has no entry for the source, or with the next choice that replaces it.
     */
    fun expressOffIfUnexpressed(sourceId: String): Boolean {
        tryReadStoreAgain()
        val wrote = synchronized(lock) {
            if (sourceId !in wishes) return false
            if (!storeUnreadable && sourceId in expressed) return false
            wishes[sourceId] = SourceWish.Off
            if (storeUnreadable) {
                // Record owedOff in memory without overwriting the unreadable file; if the store
                // later recovers without an entry for this source, owedOff keeps it off.
                persisted[sourceId] = SourceWish.Off
                false
            } else {
                persistWish(sourceId, SourceWish.Off) is WishSaveOutcome.Committed
            }
        }
        notifyListeners()
        return wrote
    }

    /**
     * Record `Off` for each source that captures with one of [permissions] and that the owner has
     * expressed nothing for, before something else asks for them. Returns whether every one of those
     * sources now has a saved entry; ⛔ on false the caller must not ask, because the grant could turn
     * a source on.
     *
     * ⚠ Unlike [expressOffIfUnexpressed], a store that would not read changes nothing here and
     * returns false so external permission prompts stay blocked while switches cannot be read.
     */
    fun expressOffBeforeAsking(permissions: Collection<String>): Boolean {
        tryReadStoreAgain()
        val sourceIds = bound.map { it.sourceId }.filter { id -> requiredPermissions(id).any { it in permissions } }
        val settled = synchronized(lock) {
            !storeUnreadable && sourceIds.filter { it !in expressed }.all {
                persistWish(it, SourceWish.Off) is WishSaveOutcome.Committed
            }
        }
        notifyListeners()
        return settled
    }

    override fun setPermissionRequestInFlight(sourceId: String?) {
        permissionRequestFor = sourceId
        notifyListeners()
    }

    override fun onPermissionStatus(status: PermissionStatus) {
        val newlyExpressed = backfill(status)
        if (newlyExpressed.isEmpty()) return
        // ⚠ `actuate()` is a no-op until the pipeline hands this source a sink, so this cannot start
        // capture before the foreground service is up. Once it is, `BoundSource.start(sink)` starts
        // whatever is wished on. Both orders end in the same place.
        newlyExpressed.forEach { it.actuate() }
        notifyListeners()
    }

    fun clearExpressedWish(sourceId: String): Boolean {
        tryReadStoreAgain()
        if (storeUnreadable) return false
        val changed = synchronized(lock) {
            if (sourceId !in expressed) return true
            if (sourceId == "screen") {
                expressed.remove("screen")
                wishes["screen"] = SourceWish.Off
                return@synchronized true
            }
            val priorPersisted = persisted[sourceId]
            val priorWish = wishes[sourceId]
            persisted.remove(sourceId)
            expressed.remove(sourceId)
            wishes[sourceId] = SourceWish.Off
            val outcome = wishStore.saveAll(persisted.toMap())
            if (outcome !is WishSaveOutcome.Committed) {
                if (priorPersisted != null) persisted[sourceId] = priorPersisted
                expressed.add(sourceId)
                if (priorWish != null) wishes[sourceId] = priorWish
                false
            } else {
                true
            }
        }
        if (changed) {
            notifyListeners()
        }
        return changed
    }

    fun stopEnginesOutside(heldTypes: Set<CaptureForegroundType>) {
        bound.forEach { b ->
            val type = b.registration.captureForegroundType
            if (type != null && type !in heldTypes) {
                b.stopEngineOnly()
            }
        }
    }

    /** Whether the owner has expressed a wish for this source. */
    fun isWishExpressed(sourceId: String): Boolean = synchronized(lock) { sourceId in expressed }

    /** Whether the store was read and doesn't say `On`. ⛔ A store that would not read says nothing either way. */
    fun isReadAndNotOn(sourceId: String): Boolean {
        tryReadStoreAgain()
        return synchronized(lock) { !storeUnreadable && persisted[sourceId] != SourceWish.On }
    }

    override fun requiredPermissions(sourceId: String): List<String> {
        val registration = bound.firstOrNull { it.sourceId == sourceId }?.registration ?: return emptyList()
        val type = registration.captureForegroundType ?: return emptyList()
        val permission = capturePermission(type) ?: return emptyList()
        return listOf(permission)
    }

    override fun subscribe(listener: SourcesChangeListener): SourcesSubscription {
        synchronized(lock) { listeners.add(listener) }
        return SourcesSubscription {
            synchronized(lock) { listeners.remove(listener) }
        }
    }

    fun subscriberCount(): Int = synchronized(lock) { listeners.size }

    /**
     * Tell subscribers to re-read.
     *
     * Wishes are not the only thing that moves a source: engines start, stop, and become silenced
     * without the owner touching anything. Only [setWish] notified, so a reader that subscribed once
     * kept rendering the state as of the last toggle.
     */
    fun refreshSubscribers() {
        notifyListeners()
    }

    private var lastPolledSnapshot: SourcesReadModel? = null

    /**
     * The status poll's re-read: tell subscribers only when the sources read differently from the
     * last poll. Every subscriber re-reads in full, and the poll runs every few seconds whether or
     * not anything moved.
     */
    fun refreshSubscribersIfChanged() {
        val current = snapshot()
        val changed = synchronized(lock) {
            (current != lastPolledSnapshot).also { lastPolledSnapshot = current }
        }
        if (changed) notifyListeners()
    }

    private fun notifyListeners() {
        val snapshot = synchronized(lock) { listeners.toList() }
        snapshot.forEach { listener ->
            main.post { listener.onSourcesChanged() }
        }
    }

    private inner class BoundSource(
        val registration: SourceRegistration,
    ) : ContinuousSourceEngine, app.solstone.core.sources.SealWindowHoldClient {
        override fun bindSealWindowHold(hold: app.solstone.core.sources.SealWindowHold) {
            (registration.engine as? app.solstone.core.sources.SealWindowHoldClient)?.bindSealWindowHold(hold)
        }
        val sourceId = registration.sourceId
        private val inner = registration.engine
        private val actuationLock = Any()
        private var sink: EmissionSink? = null
        // Believed-running: we issued start and have not confirmed a stop.
        private var started = false

        override fun start(sink: EmissionSink) {
            synchronized(actuationLock) {
                val shouldStart = synchronized(lock) {
                    this.sink = sink
                    wishes.getValue(sourceId) == SourceWish.On
                }
                if (shouldStart) {
                    try {
                        inner.start(sink)
                    } finally {
                        synchronized(lock) { started = true }
                    }
                }
            }
        }

        override fun stop() {
            synchronized(actuationLock) {
                val shouldStop = synchronized(lock) { started }
                if (shouldStop) {
                    inner.stop()
                    synchronized(lock) { started = false }
                }
                synchronized(lock) { sink = null }
            }
        }

        override fun condition(): SourceCondition {
            val wish = synchronized(lock) { wishes.getValue(sourceId) }
            return conditionFor(wish)
        }

        fun isStarted(): Boolean = synchronized(lock) { started }

        fun status(globalFacts: SourceFacts, permissionStatus: PermissionStatus): SourceStatus {
            val (wish, isExpressed) = synchronized(lock) {
                wishes.getValue(sourceId) to (sourceId in expressed)
            }
            val selectedFacts = if (wish == SourceWish.Off) {
                val off = offFacts()
                if (registration.runsWithoutObserver) off else off.copy(forcedReason = registration.reasonWhenOff?.invoke())
            } else if (registration.runsWithoutObserver) {
                sourceFacts(globalFacts, permissionStatus).copy(
                    engineStartIssued = true,
                    foregroundTypeHeld = true,
                    startRefused = false,
                    forcedReason = registration.reasonWhenOff?.invoke(),
                )
            } else {
                sourceFacts(globalFacts, permissionStatus)
            }
            val facts = selectedFacts.copy(
                wishExpressed = isExpressed,
                permissionRequestInFlight = permissionRequestFor == sourceId,
                switchesUnreadable = globalFacts.switchesUnreadable,
            )
            val (state, reason) = reduce(facts)
            return SourceStatus(
                sourceId = sourceId,
                wish = wish,
                state = state,
                reason = reason,
                wishExpressed = isExpressed,
            )
        }

        private fun conditionFor(wish: SourceWish): SourceCondition =
            inner.condition().copy(desiredOn = wish == SourceWish.On)

        private fun offFacts(): SourceFacts =
            SourceFacts(
                desiredOn = false,
                engineRunning = false,
                permissionGranted = true,
                fgsHeartbeatFresh = true,
                providerEmitting = true,
                storageOk = true,
                pairing = PairingFact.PAIRED,
                silenced = SilencedFact.UNKNOWN,
                engineStartIssued = false,
            )

        private fun sourceFacts(globalFacts: SourceFacts, permissionStatus: PermissionStatus): SourceFacts {
            val condition = runCatching { conditionFor(SourceWish.On) }.getOrNull()
            val started = synchronized(lock) { started }
            val heldTypes = ObserverForegroundService.heldCaptureForegroundTypes
            val foregroundTypeHeld = if (heldTypes != null && registration.captureForegroundType != null) {
                if (registration.captureForegroundType !in heldTypes && registration.requiredPermissionsGranted(permissionStatus)) {
                    false
                } else {
                    true
                }
            } else {
                true
            }
            // Global inputs: storageOk is shared by every desired-on row. All-required permissions,
            // FGS heartbeat, provider freshness, and pairing remain observer-only and are neutral here.
            // Per-source inputs: wish, start-issued, running, declared permissions, silenced, paused,
            // and condition health.
            return globalFacts.copy(
                desiredOn = true,
                engineRunning = condition?.running == true,
                permissionGranted = registration.requiredPermissionsGranted(permissionStatus),
                fgsHeartbeatFresh = true,
                providerEmitting = true,
                storageOk = globalFacts.storageOk,
                identityPersistenceOk = true,
                pairing = PairingFact.PAIRED,
                silenced = condition?.silenced ?: SilencedFact.UNKNOWN,
                engineStartIssued = started,
                conditionNeedsAttention = condition?.let { it.needsAttention || !it.available } ?: true,
                // ⚠ The OWNER stopping intake pauses every source that is still wished on. Without
                // this the source kept `desiredOn = true` with no engine and read
                // `setting up / getting ready…` indefinitely — a state word that is false about
                // what the app is doing, after the owner had deliberately stopped it.
                //
                // ⛔ **NOT `!controller.desiredOn`, which was the first attempt.** That is false
                // during the transient window between launch and the pipeline coming up, where
                // `setting up` is *honest* — and four committed tests said so by name, including
                // `wishOnWhileNotRunningIsSettingUpAndObserverOff`. The discriminator is an
                // explicit owner stop, which is a different fact from "not running yet". Same
                // conflation as `Absent` vs `Unreadable`, one level down.
                paused = condition?.paused == true || (registration.pauseWithObserver && ownerStopped()),
                foregroundTypeHeld = foregroundTypeHeld,
                startRefused = controller.lastStartRefused && condition?.running != true,
                forcedReason = registration.reasonWhenOff?.invoke(),
                deviceRebooted = !globalFacts.fgsHeartbeatFresh,
            )
        }

        fun actuate(retryFailedStart: Boolean = false): SourceToggleResult {
            synchronized(actuationLock) {
                val current = synchronized(lock) { wishes.getValue(sourceId) }
                return try {
                    when (current) {
                        SourceWish.On -> {
                            val held = synchronized(lock) { sink }
                            if (held == null) {
                                SourceToggleResult.AwaitingObserver
                            } else {
                                var alreadyStarted = synchronized(lock) { started }
                                val restartableReason = registration.reasonWhenOff?.invoke()
                                val shouldRestartEngine = alreadyStarted && retryFailedStart && (
                                    restartableReason == ReasonCode.AUDIO_START_FAILED ||
                                        restartableReason == ReasonCode.CAMERA_CAPTURE_FAILED ||
                                        !inner.condition().running
                                )
                                if (shouldRestartEngine) {
                                    inner.stop()
                                    synchronized(lock) { started = false }
                                    alreadyStarted = false
                                }
                                if (!alreadyStarted) {
                                    try {
                                        inner.start(held)
                                    } finally {
                                        synchronized(lock) { started = true }
                                    }
                                }
                                SourceToggleResult.Applied
                            }
                        }
                        SourceWish.Off -> {
                            val shouldStop = synchronized(lock) { started }
                            if (shouldStop) {
                                inner.stop()
                                synchronized(lock) { started = false }
                            }
                            SourceToggleResult.Applied
                        }
                    }
                } catch (error: Throwable) {
                    SourceToggleResult.EngineFailed(error)
                }
            }
        }

        fun stopEngineOnly() {
            synchronized(actuationLock) {
                val shouldStop = synchronized(lock) { started }
                if (shouldStop) {
                    inner.stop()
                    synchronized(lock) { started = false }
                }
            }
        }
    }
}

/**
 * The screen session ended without the owner turning it off: Android took it away, or storage ran out. With nothing
 * else on, the observer stops too, and otherwise [holdWhatIsLeft].
 *
 * ⚠ That part waits for [later]. This can run inside the service's own start or destroy, and stopping a service that
 * still owes Android a foreground entry ends the app.
 */
fun screenEnded(sources: SourceRegistry, controller: HarnessController, later: MainPoster, holdWhatIsLeft: () -> Unit) {
    sources.setWish("screen", SourceWish.Off)
    later.post { if (!controller.stopIfNothingToTakeIn()) holdWhatIsLeft() }
}
