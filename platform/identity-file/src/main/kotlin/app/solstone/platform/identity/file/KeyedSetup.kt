// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.crypto.hex
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.decodeComparison
import app.solstone.core.pl.parseJson
import app.solstone.core.rust.PhoneRust
import java.io.Closeable
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

// One controller per graph. All operations except dismiss run on a worker.
// Only the latest presentation can be answered, even for identical marks.
class KeyedSetup internal constructor(
    private val slot: KeyedSlot,
    private val reserve: () -> Closeable,
    private val binding: SetupTransport = KeyedBinding(slot, reserve),
    private val onCleared: () -> Unit = {},
    private val prepare: (PairingGeneration) -> Boolean = { true },
) {
    sealed interface Result
    object Empty : Result
    object Busy : Result
    object ForgetPending : Result
    object Unavailable : Result
    object Invalid : Result
    object Interrupted : Result
    object UnreadableMark : Result
    object Mismatch : Result
    object Revoked : Result
    object Stale : Result
    class RemovedDuringRejoin internal constructor(val pairing: PairingGeneration) : Result

    sealed class Presentation protected constructor(internal val revision: String) : Result
    class Compare internal constructor(revision: String, val mark: JournalMark) : Presentation(revision)
    class Pending internal constructor(revision: String) : Presentation(revision)
    class Offline internal constructor(revision: String, val pairing: PairingGeneration) : Presentation(revision)
    class RemovedDuringTransfer internal constructor() : IOException("Admission removed")

    data class StoredPairing(
        val pairing: PairingGeneration,
        val caFingerprint: String,
        val isRelay: Boolean,
        val relayOrigin: String? = null,
    )

    class Connected internal constructor(
        owner: Admitted,
        internal val source: Any,
        val pairing: PairingGeneration,
        val caFingerprint: String,
        private val removal: AtomicBoolean,
        val isRelay: Boolean = false,
        val relayOrigin: String? = null,
    ) : Result, Closeable {
        val removed: Boolean get() = removal.get()
        val intact: Boolean get() = retirement.isIntact()
        val pairingIntact: Boolean get() = retirement.pairingIntact()

        internal val retirement = owner
        private val pending = AtomicReference<Admitted?>(owner)

        fun <T> handoff(build: (Streams) -> T): T {
            val owner = pending.getAndSet(null) ?: throw IOException("Admission already consumed")
            val streams = Streams(owner)
            try {
                streams.requireCurrent()
                return build(streams)
            } catch (failure: Throwable) {
                // Destruction drains a concurrent verdict. A failed destroy must
                // propagate without turning a partially observed verdict into success.
                streams.close()
                if (removed) throw RemovedDuringTransfer()
                throw failure
            }
        }

        override fun close() {
            pending.getAndSet(null)?.close()
        }
    }

    // Authority only for streams on this admission. The session handle stays in this module.
    class Streams internal constructor(private val owner: Admitted) : Closeable {
        private val closed = AtomicBoolean()

        internal fun requireCurrent() {
            if (closed.get() || !runCatching { owner.current() }.getOrDefault(false)) {
                throw IOException("Admission unavailable")
            }
        }

        fun checkActive() {
            try {
                requireCurrent()
            } catch (failure: IOException) {
                close()
                throw failure
            }
        }

        // Rust also checks the revision inside every open, including reused carriers.
        fun open(request: ByteArray): ByteArray {
            checkActive()
            return PhoneRust.splStreamOpen(owner.handle, request)
        }

        fun status(): ByteArray {
            checkActive()
            return PhoneRust.splSessionStatus(owner.handle, System.currentTimeMillis())
        }

        override fun close() {
            if (closed.compareAndSet(false, true)) owner.close()
        }
    }

    private val source = Any()

    fun issued(connected: Connected): Boolean = connected.source === source

    private fun PublicIdentity.generation() = PairingGeneration(jid, "sha256:" + hex(cid))

    // Workers can reconnect only an already confirmed record. Do not consume or
    // reissue the UI's current presentation, even if the worker cannot connect.
    fun rejoin(expected: PairingGeneration?, cancelled: () -> Boolean): Result = perform {
        if (cancelled()) return Interrupted
        val record = reserve().use {
            val saved = slot.stored() ?: return Empty
            if (saved.phase == Phase.Vacant) return Empty
            if (saved.phase != Phase.Confirmed) return Stale
            if (expected != null && saved.identity?.generation() != expected) return Stale
            saved
        }
        val outcome = connect(record, cancelled, background = true)
        if (outcome === Revoked) RemovedDuringRejoin(checkNotNull(record.identity).generation()) else outcome
    }

    private val busy = AtomicBoolean()
    private val shown = AtomicReference<Presentation?>()

    private inline fun perform(action: () -> Result): Result {
        if (!busy.compareAndSet(false, true)) return Busy
        return try {
            action()
        } catch (_: Exception) {
            Unavailable
        } finally {
            busy.set(false)
        }
    }

    fun dismiss(view: Presentation) {
        shown.compareAndSet(view, null)
    }

    @Volatile private var retryRemoval: KeyedSnapshot? = null
    private val clearEpoch = AtomicLong()

    /**
     * Non-secret summary of a confirmed pairing stored on disk, or null if vacant, unconfirmed,
     * approved-pending, forget-pending, or unavailable. Safe to call off the main thread without
     * acquiring [busy]; never creates files or mutates the legacy graph.
     */
    fun confirmedPairing(): StoredPairing? {
        val epoch = clearEpoch.get()
        if (retryRemoval != null) return null
        val saved = try { slot.stored() } catch (_: SlotUnavailable) { return null } ?: return null
        if (saved.phase != Phase.Confirmed || retryRemoval != null || clearEpoch.get() != epoch) return null
        val id = saved.identity ?: return null
        return StoredPairing(id.generation(), "sha256:" + sha256Hex(id.ca), saved.isRelay, saved.relayOrigin)
    }

    /**
     * True only when storage was read and holds no pairing at any step. Unreadable storage and an
     * unfinished forget are not vacant. Call off the main thread; like [confirmedPairing] it never
     * takes [busy] or creates files.
     */
    fun vacant(): Boolean = retryRemoval == null && try {
        slot.stored().let { it == null || it.phase == Phase.Vacant }
    } catch (_: SlotUnavailable) {
        false
    }

    private fun clearConfirmed(record: KeyedSnapshot): Result {
        retryRemoval = record
        clearEpoch.incrementAndGet()
        return try {
            slot.change(record, KeyedChange.Forget)
            retryRemoval = null
            onCleared()
            Empty
        } catch (_: SlotUnavailable) {
            // A failed rename can leave either revision. Only retry this one.
            ForgetPending
        }
    }

    fun retryForget(): Result = perform {
        val record = retryRemoval ?: return Stale
        reserve().use {
            if (clearConfirmed(record) === Empty) return Empty
            val saved = try { slot.stored() } catch (_: SlotUnavailable) { return ForgetPending }
            if (saved == null || saved.revision == record.revision) return ForgetPending
            retryRemoval = null
            if (saved.phase == Phase.Vacant) {
                onCleared()
                Empty
            } else Stale
        }
    }

    fun forget(view: Offline): Result = perform {
        reserve().use {
            val record = consume(view, Phase.Confirmed) { false } ?: return Stale
            clearConfirmed(record)
        }
    }

    fun forget(connected: Connected, retire: () -> Unit): Result = perform {
        if (!issued(connected)) return Stale
        var result: Result = Unavailable
        try {
            connected.retirement.forget(retire) { record ->
                result = if (connected.removed) {
                    onCleared()
                    Revoked
                } else clearConfirmed(record)
            }
        } catch (failure: ForgetInterrupted) {
            retryRemoval = failure.confirmed
            return ForgetPending
        }
        result
    }

    fun resume(): Result = perform {
        if (retryRemoval != null) return ForgetPending
        shown.set(null)
        reserve().use { present(slot.existing() ?: return Empty) }
    }

    fun submit(link: ByteArray, label: String, cancelled: () -> Boolean): Result =
        PhoneRust.withZeroedBytes(link) {
            perform {
                if (cancelled()) return Interrupted
                if (link.size !in 1..1024 || !accepts(link.copyOf())) return Invalid
                shown.set(null)
                val empty = reserve().use {
                    val current = slot.current()
                    if (current.phase != Phase.Vacant) return present(current)
                    current
                }
                try {
                    binding.enroll(empty, link, label, cancelled)
                } catch (_: SlotUnavailable) {
                    return storageFailure()
                } catch (_: Exception) {
                    // An interrupted COMMIT can leave a durable stage. Reopen it below.
                }
                reserve().use {
                    val current = slot.current()
                    if (current.phase == Phase.Vacant) Interrupted else present(current)
                }
            }
        }

    fun answer(view: Compare, matches: Boolean, cancelled: () -> Boolean): Result = perform {
        val approved = reserve().use {
            val held = consume(view, Phase.Unconfirmed, cancelled) ?: return Stale
            if (!matches) {
                slot.change(held, KeyedChange.Mismatch)
                return Mismatch
            }
            slot.change(held, KeyedChange.Approve)
        }
        connect(approved, cancelled)
    }

    fun abandon(view: Pending, cancelled: () -> Boolean): Result = perform {
        reserve().use {
            val held = consume(view, Phase.Approved, cancelled) ?: return Stale
            slot.change(held, KeyedChange.Abandon)
            Empty
        }
    }

    fun retry(view: Presentation, cancelled: () -> Boolean): Result = perform {
        val phase = when (view) {
            is Pending -> Phase.Approved
            is Offline -> Phase.Confirmed
            is Compare -> return Stale
        }
        val record = reserve().use { consume(view, phase, cancelled) ?: return Stale }
        connect(record, cancelled)
    }

    private fun consume(view: Presentation, phase: Phase, cancelled: () -> Boolean): KeyedSnapshot? {
        val record = slot.current()
        return record.takeIf {
            it.revision == view.revision && it.phase == phase && !cancelled() && shown.compareAndSet(view, null)
        }
    }

    private fun present(record: KeyedSnapshot): Result {
        val view = when (record.phase) {
            Phase.Vacant -> return Empty
            Phase.Unconfirmed -> {
                val mark = try {
                    PhoneRust.withZeroedBytes(binding.comparison(record)) { decodeComparison(it) }
                } catch (_: IllegalArgumentException) {
                    return UnreadableMark
                }
                Compare(record.revision, mark)
            }
            Phase.Approved -> Pending(record.revision)
            Phase.Confirmed -> Offline(record.revision, record.identity?.generation() ?: return Unavailable)
        }
        check(slot.current().revision == record.revision)
        shown.set(view)
        return view
    }

    private fun storageFailure(): Result {
        reserve().use { slot.existing() }
        return Unavailable
    }

    private fun connect(record: KeyedSnapshot, cancelled: () -> Boolean, background: Boolean = false): Result {
        // Both first approval and cold worker rejoin must finish source
        // preparation before the transport can prove this identity.
        reserve().use {
            if (cancelled() || slot.current().revision != record.revision) return Stale
            if (!prepare(checkNotNull(record.identity).generation())) return Unavailable
            if (cancelled() || slot.current().revision != record.revision) return Stale
        }
        val revoked = AtomicBoolean()
        val owner = try {
            binding.connect(record, {
                clearEpoch.incrementAndGet()
                revoked.set(true)
                onCleared()
            }, cancelled)
        } catch (_: SlotUnavailable) {
            return storageFailure()
        }
        if (owner != null) {
            var delivered = false
            try {
                if (!cancelled() && owner.current() && !cancelled()) {
                    // A worker joining the same cid invalidates an offline dialog too.
                    shown.set(null)
                    val identity = checkNotNull(record.identity)
                    return Connected(
                        owner, source, identity.generation(), "sha256:" + sha256Hex(identity.ca), revoked, record.isRelay, record.relayOrigin,
                    ).also { delivered = true }
                }
            } finally {
                if (!delivered) owner.close()
            }
        }
        return reserve().use {
            val current = slot.current()
            when {
                background && current.phase != Phase.Vacant -> Unavailable
                current.phase != Phase.Vacant -> present(current)
                revoked.get() -> {
                    onCleared()
                    Revoked
                }
                else -> Unavailable
            }
        }
    }

    companion object {
        fun accepts(link: ByteArray): Boolean =
            PhoneRust.withZeroedBytes(PhoneRust.spl2Invite(link)) { bytes ->
                val result = parseJson(bytes.decodeToString()) as? Map<*, *>
                result?.get("ok") == true && result["value"] in listOf("direct", "relay")
            }
    }
}
