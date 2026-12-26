// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.rust.KeyedGuard
import app.solstone.core.rust.KeyedSave
import app.solstone.core.rust.PhoneRust
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

internal interface Admitted : Closeable {
    val handle: Long
    fun current(): Boolean
    fun isIntact(): Boolean
    /** True while the pairing's revision guard remains intact, even after this connection closes cleanly. */
    fun pairingIntact(): Boolean = isIntact()
    fun forget(retire: () -> Unit, clear: (KeyedSnapshot) -> Unit) {
        throw SlotUnavailable()
    }
}

// A live Forget extends the original reservation through local publication.
// A failed destroy never releases the connection's reference.
internal class AdmissionReservation(private val release: Closeable) : Closeable {
    private var closed = false
    private var held = false

    @Synchronized fun retain(): Closeable {
        check(!closed && !held)
        held = true
        return Closeable {
            synchronized(this) {
                held = false
                if (closed) release.close()
            }
        }
    }

    @Synchronized override fun close() {
        closed = true
        if (!held) release.close()
    }

    @Synchronized fun destroyed() = closed
}

internal interface SetupTransport {
    fun comparison(expected: KeyedSnapshot): ByteArray
    fun enroll(vacancy: KeyedSnapshot, link: ByteArray, label: String, cancelled: () -> Boolean): KeyedSnapshot?
    fun connect(expected: KeyedSnapshot, revoked: () -> Unit = {}, cancelled: () -> Boolean): Admitted?
}

// Only the app process owns links. The caller must exclude legacy activity and
// bind any answer to the displayed revision. All operations run off the UI thread.
internal class KeyedBinding(
    private val slot: KeyedSlot,
    private val reserve: () -> Closeable,
) : SetupTransport {
    companion object {
        private val occupied = AtomicBoolean()

        internal fun destroyed(reply: ByteArray): Boolean =
            reply.contentEquals("""{"ok":true,"value":{"destroyed":true}}""".encodeToByteArray())

        private fun dispose(handle: Long, reservation: Closeable?) {
            // Destroy unregisters the handle and drains any verified verdict.
            if (handle != 0L) {
                PhoneRust.withZeroedBytes(PhoneRust.splSessionDestroy(handle)) {
                    // Only the pinned ABI's positive destroy receipt releases the lease.
                    if (!destroyed(it)) throw SlotUnavailable()
                }
            }
            reservation?.close()
            occupied.set(false)
        }
    }

    override fun comparison(expected: KeyedSnapshot): ByteArray {
        val current = slot.current()
        check(current.revision == expected.revision && current.phase == Phase.Unconfirmed)
        val id = checkNotNull(current.identity)
        val fields = listOf(id.ca, id.leaf, id.spki)
        val bytes = ByteBuffer.allocate(68 + fields.sumOf { it.size + 2 })
        bytes.put(id.jid.encodeToByteArray()).put(id.cid)
        for (field in fields) bytes.putShort(field.size.toShort()).put(field)
        return PhoneRust.spl2Compare(bytes.array()).also { check(slot.current().revision == expected.revision) }
    }

    override fun enroll(
        vacancy: KeyedSnapshot,
        link: ByteArray,
        label: String,
        cancelled: () -> Boolean,
    ): KeyedSnapshot? = PhoneRust.withZeroedBytes(link) {
        if (!occupied.compareAndSet(false, true)) return@withZeroedBytes null
        var reservation: Closeable? = null
        try {
            reservation = reserve()
            val name = label.encodeToByteArray()
            if (name.size !in 1..256 || link.size !in 1..1024 || cancelled() ||
                vacancy.phase != Phase.Vacant || slot.current().revision != vacancy.revision
            ) return@withZeroedBytes null
            val request = ByteBuffer.allocate(2 + name.size + link.size)
                .putShort(name.size.toShort()).put(name).put(link).array()
            enrollOnce(slot, vacancy, cancelled) { PhoneRust.spl2Enroll(request, it) }
        } finally {
            dispose(0L, reservation)
        }
    }

    override fun connect(expected: KeyedSnapshot, revoked: () -> Unit, cancelled: () -> Boolean): Admitted? {
        if (!occupied.compareAndSet(false, true)) return null
        var reservation: Closeable? = null
        var handle = 0L
        var delivered = false
        try {
            reservation = reserve()
            if (cancelled() || expected.phase !in listOf(Phase.Approved, Phase.Confirmed)) return null
            val guard = RevisionGuard(slot, expected, cancelled, revoked)
            handle = PhoneRust.spl2Open(guard)
            guard.checkStorage()
            if (handle == 0L || !guard.handoff()) return null
            return Connection(handle, reservation, guard).also { delivered = true }
        } finally {
            if (!delivered) dispose(handle, reservation)
        }
    }

    private class Connection(
        override val handle: Long,
        private val reservation: Closeable,
        private val guard: RevisionGuard,
    ) : Admitted {
        private val lease = AdmissionReservation(reservation)
        override fun current() = !closed.get() && guard.handoff()
        override fun isIntact() = !closed.get() && guard.isIntact()
        override fun pairingIntact() = guard.isIntact()

        override fun forget(retire: () -> Unit, clear: (KeyedSnapshot) -> Unit) {
            guard.forget(lease, retire, clear)
        }

        private val closed = AtomicBoolean()
        override fun close() {
            if (closed.compareAndSet(false, true)) dispose(handle, lease)
        }
    }
}

// JNI translates callback exceptions into a refusal. Preserve a local storage
// failure even when the unchanged prior revision can still be read.
private class StorageFailure {
    private val failed = AtomicBoolean()

    inline fun <T> observe(action: () -> T): T = try {
        action()
    } catch (failure: SlotUnavailable) {
        failed.set(true)
        throw failure
    }

    fun hasFailed(): Boolean = failed.get()

    fun checkStorage() {
        if (failed.get()) throw SlotUnavailable()
    }
}

internal fun enrollOnce(
    slot: KeyedSlot,
    vacancy: KeyedSnapshot,
    cancelled: () -> Boolean,
    issue: (KeyedSave) -> Int,
): KeyedSnapshot? {
    val storage = StorageFailure()
    val attempt = StageAttempt()
    val thread = Thread.currentThread()
    val result = issue(KeyedSave { bytes ->
        PhoneRust.withZeroedBytes(bytes) {
            if (thread !== Thread.currentThread() || attempt.revision != null || cancelled()) {
                return@withZeroedBytes false
            }
            val (phase, record) = KeyedRecord.decode(bytes)
            checkNotNull(record).use {
                check(phase == Phase.Unconfirmed)
                if (cancelled()) return@withZeroedBytes false
                storage.checkStorage()
                storage.observe {
                    val staged = slot.stage(vacancy, it, attempt)
                    slot.current().revision == staged.revision && !cancelled()
                }
            }
        }
    })
    // A write may be visible even if directory sync or readback reported failure.
    if (result == 0) {
        slot.abandonStage(attempt)
        storage.checkStorage()
        return null
    }
    storage.checkStorage()
    val opened = slot.current()
    return opened.takeIf {
        result in 1..2 && it.phase == Phase.Unconfirmed && it.revision == attempt.revision && !cancelled()
    }
}

internal class ForgetInterrupted(val confirmed: KeyedSnapshot) : Exception()

internal class RevisionGuard(
    private val slot: KeyedSlot,
    @Volatile private var expected: KeyedSnapshot,
    private var cancelled: (() -> Boolean)?,
    private val revoked: () -> Unit,
) : KeyedGuard {
    constructor(slot: KeyedSlot, expected: KeyedSnapshot, cancelled: (() -> Boolean)?) :
        this(slot, expected, cancelled, {})

    private val storage = StorageFailure()
    private val revoking = AtomicBoolean()
    fun checkStorage() = storage.checkStorage()

    // Wait-free local check for active streams and receipts. Relies on
    // KeyedBinding.occupied and reserveKeyed() preventing a sibling instance from
    // replacing this revision without retiring the guard; handoff() still verifies
    // slot.current() at request boundaries.
    fun isIntact(): Boolean {
        val snapshot = expected
        return !storage.hasFailed() && !revoking.get() &&
            snapshot.phase == Phase.Confirmed && !slot.isFenced(snapshot)
    }

    private fun current(): Boolean =
        expected.phase in listOf(Phase.Approved, Phase.Confirmed) && cancelled?.invoke() != true &&
            slot.current().revision == expected.revision && cancelled?.invoke() != true

    fun forget(lease: AdmissionReservation, retire: () -> Unit, clear: (KeyedSnapshot) -> Unit) {
        lease.retain().use {
            val record = confirmed()
            retire()
            check(lease.destroyed())
            try {
                checkStorage()
            } catch (_: SlotUnavailable) {
                // A stream may have translated a failed slot read to a network
                // failure. Withhold this exact revision until explicit retry.
                slot.fence(record)
                throw ForgetInterrupted(record)
            }
            clear(record)
        }
    }

    @Synchronized private fun confirmed(): KeyedSnapshot {
        check(handoff())
        return expected
    }

    @Synchronized
    fun handoff(): Boolean = storage.observe {
        checkStorage()
        if (expected.phase != Phase.Confirmed || !current()) return@observe false
        cancelled = null
        true
    }

    @Synchronized
    override fun guard(operation: Int): Boolean = storage.observe {
        if (operation != 2) checkStorage()
        applyVerdict(operation)
    }

    private fun applyVerdict(operation: Int): Boolean = when (operation) {
        0 -> current()
        1 -> {
            if (current() && expected.phase == Phase.Approved) {
                expected = slot.change(expected, KeyedChange.TrafficOk)
            }
            expected.phase == Phase.Confirmed && current()
        }
        2 -> {
            // Never suppress a verified revoke because the caller is leaving.
            revoking.set(true)
            expected = slot.change(expected, KeyedChange.Revoked)
            revoked()
            true
        }
        else -> false
    }

    @Synchronized
    override fun proof(output: ByteArray): Int = storage.observe {
        checkStorage()
        if (!current()) return 0
        slot.withProof(expected) { material ->
            if (material.port == 0) {
                val jid = material.identity.jid.encodeToByteArray()
                val origin = material.origin.encodeToByteArray()
                val needed = 50 + jid.size + 2 + origin.size + material.bundle.size
                if (output.size < needed) return@withProof 0
                val buf = ByteBuffer.wrap(output)
                buf.put(material.handle).put(material.device).putShort(0)
                    .put(jid).putShort(origin.size.toShort()).put(origin).put(material.bundle)
                buf.position()
            } else {
                val csv = material.addresses.joinToString(",").encodeToByteArray()
                val needed = 50 + csv.size
                if (output.size < needed) return@withProof 0
                val buf = ByteBuffer.wrap(output)
                buf.put(material.handle).put(material.device).putShort(material.port.toShort()).put(csv)
                buf.position()
            }
        }
    }
}
