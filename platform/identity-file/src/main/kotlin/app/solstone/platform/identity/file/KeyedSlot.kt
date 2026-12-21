// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import android.content.Context
import android.os.Build
import android.system.Os
import android.system.OsConstants
import app.solstone.core.crypto.sha256Hex
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

internal class KeyedSnapshot internal constructor(
    val phase: Phase,
    internal val revision: String,
    val identity: PublicIdentity?,
    val isRelay: Boolean = false,
    val relayOrigin: String? = null,
)

// Set under the writer lock before rename, including a rename that later reports failure.
internal class StageAttempt {
    var revision: String? = null
}

internal enum class KeyedChange { Approve, Mismatch, Abandon, TrafficOk, Revoked, Forget }

internal class SlotUnavailable : Exception()

internal interface Publication {
    fun sync(output: FileOutputStream)
    fun replace(from: File, to: File)
    fun syncDirectory(dir: File)
}

private object AndroidPublication : Publication {
    override fun sync(output: FileOutputStream) = output.fd.sync()
    override fun replace(from: File, to: File) = Os.rename(from.path, to.path)
    override fun syncDirectory(dir: File) {
        val fd = Os.open(dir.path, OsConstants.O_RDONLY, 0)
        try { Os.fsync(fd) } finally { Os.close(fd) }
    }
}

// Only the app process owns links. The process-wide fence survives store recreation.
// No callback to an app, transport or presenter runs inside the file lock.
internal class KeyedSlot internal constructor(
    private val root: File,
    private val protector: SecretProtector,
    private val publication: Publication = AndroidPublication,
) {
    companion object {
        internal const val ALIAS = "app.solstone.spl2.wrap.v1"
        private val monitor = Any()
        // Wait-free reads for isFenced(); all mutations stay under monitor.
        // Collections.newSetFromMap is API 9 (ConcurrentHashMap.newKeySet requires API 24).
        private val fenced: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
        private val epochs = mutableMapOf<String, Long>()
        private val syncedEpoch = mutableMapOf<String, Long>()

        fun open(context: Context): KeyedSlot {
            if (Build.VERSION.SDK_INT >= 24 && context.isDeviceProtectedStorage) throw SlotUnavailable()
            return KeyedSlot(context.noBackupFilesDir, AndroidKeyStoreProtector(ALIAS))
        }
    }

    private sealed interface SlotState {
        object Absent : SlotState
        class Present(val snapshot: KeyedSnapshot) : SlotState
    }

    private val target = File(root, "spl2.sealed")
    private val lock = File(root, "spl2.lock")
    // Non-secret snapshot cache only; guarded by monitor. Secrets are never cached.
    private var cachedRootKey: String? = null
    private var cachedState: SlotState? = null
    private var cachedEpoch: Long = -1L
    private var lastPublished: KeyedSnapshot? = null

    private fun rootKeyLocked(): String = cachedRootKey ?: try {
        root.canonicalPath.also { cachedRootKey = it }
    } catch (_: IOException) {
        throw SlotUnavailable()
    }

    private fun currentEpochLocked(key: String): Long = epochs[key] ?: 1L

    private fun invalidateRootLocked(key: String) {
        cachedState = null
        epochs[key] = currentEpochLocked(key) + 1L
        syncedEpoch.remove(key)
    }

    private fun readCachedLocked(key: String): SlotState? {
        if (cachedEpoch != currentEpochLocked(key)) return null
        val state = cachedState ?: return null
        if (state is SlotState.Present && state.snapshot.revision in fenced) return null
        return state
    }

    private fun cacheAbsentLocked(key: String) {
        cachedState = SlotState.Absent
        cachedEpoch = currentEpochLocked(key)
    }

    internal fun isFenced(record: KeyedSnapshot): Boolean = record.revision in fenced

    // An installation that has never used keyed pairing must not create a slot or key.
    internal fun permitsLegacy(): Boolean = synchronized(monitor) {
        val key = rootKeyLocked()
        when (val cached = readCachedLocked(key)) {
            SlotState.Absent -> return@synchronized true
            is SlotState.Present -> return@synchronized cached.snapshot.phase == Phase.Vacant
            null -> Unit
        }
        val files = checkNotNull(root.list())
        if (target.name !in files) {
            if (lock.name in files) false else {
                cacheAbsentLocked(key)
                true
            }
        } else {
            current().phase == Phase.Vacant
        }
    }

    // Background rejoin cannot turn a lock-only interruption into a vacant record.
    internal fun stored(): KeyedSnapshot? = synchronized(monitor) {
        val key = rootKeyLocked()
        when (val cached = readCachedLocked(key)) {
            SlotState.Absent -> return@synchronized null
            is SlotState.Present -> return@synchronized cached.snapshot
            null -> Unit
        }
        val files = checkNotNull(root.list())
        if (target.name in files) current() else {
            if (lock.name in files) throw SlotUnavailable()
            cacheAbsentLocked(key)
            null
        }
    }

    // Only setup may recover interrupted first creation, while it excludes the legacy graph.
    internal fun existing(): KeyedSnapshot? = synchronized(monitor) {
        val key = rootKeyLocked()
        when (val cached = readCachedLocked(key)) {
            SlotState.Absent -> return@synchronized null
            is SlotState.Present -> return@synchronized cached.snapshot
            null -> Unit
        }
        val files = checkNotNull(root.list())
        if (target.name !in files && lock.name !in files) {
            cacheAbsentLocked(key)
            null
        } else {
            current()
        }
    }

    internal fun fence(record: KeyedSnapshot) {
        synchronized(monitor) {
            fenced.add(record.revision)
            cachedState = null
            val key = try { rootKeyLocked() } catch (_: SlotUnavailable) { null }
            if (key != null) {
                invalidateRootLocked(key)
            } else {
                for (entry in epochs.keys.toList()) epochs[entry] = (epochs[entry] ?: 1L) + 1L
                syncedEpoch.clear()
            }
        }
    }

    fun current(): KeyedSnapshot = synchronized(monitor) {
        val cached = readCachedLocked(rootKeyLocked())
        if (cached is SlotState.Present) return@synchronized cached.snapshot
        locked(write = false) { snapshot, _ -> snapshot }
    }

    // Takes ownership even on failure. Must complete before attempting COMMIT.
    fun stage(
        vacancy: KeyedSnapshot,
        material: KeyedMaterial,
        attempt: StageAttempt = StageAttempt(),
    ): KeyedSnapshot = material.use {
        locked(write = true) { snapshot, _ ->
            check(snapshot.phase == Phase.Vacant && snapshot.revision == vacancy.revision)
            publish(Phase.Unconfirmed, material, attempt)
        }
    }

    fun abandonStage(attempt: StageAttempt) {
        val revision = attempt.revision ?: return
        locked(write = true, removal = revision) { snapshot, _ ->
            if (snapshot.revision == revision) {
                check(snapshot.phase == Phase.Unconfirmed)
                publish(Phase.Vacant, null)
            }
        }
    }

    // Only a verified verdict for this revision can supply TrafficOk or Revoked.
    fun change(expected: KeyedSnapshot, action: KeyedChange): KeyedSnapshot {
        val removal = when (action) {
            KeyedChange.Revoked -> expected.phase in listOf(Phase.Approved, Phase.Confirmed)
            KeyedChange.Forget -> expected.phase == Phase.Confirmed
            else -> false
        }
        return locked(write = true, removal = if (removal) expected.revision else null) { snapshot, value ->
            check(expected.revision == snapshot.revision)
            val next = when (action) {
                KeyedChange.Approve -> {
                    check(snapshot.phase == Phase.Unconfirmed)
                    Phase.Approved
                }
                KeyedChange.TrafficOk -> {
                    check(snapshot.phase == Phase.Approved)
                    Phase.Confirmed
                }
                KeyedChange.Mismatch -> {
                    check(snapshot.phase == Phase.Unconfirmed)
                    Phase.Vacant
                }
                KeyedChange.Abandon -> {
                    check(snapshot.phase == Phase.Approved || snapshot.phase == Phase.Unconfirmed)
                    Phase.Vacant
                }
                KeyedChange.Forget, KeyedChange.Revoked -> {
                    check(removal && snapshot.phase == expected.phase)
                    Phase.Vacant
                }
            }
            publish(next, value.takeUnless { next == Phase.Vacant })
        }
    }

    // The material is for a fresh proof only. Recheck the revision on admission
    // and before reusing a carrier. Never retain the borrowed arrays.
    fun <T> withProof(expected: KeyedSnapshot, block: (KeyedMaterial) -> T): T {
        var copy: KeyedMaterial? = null
        try {
            locked { snapshot, material ->
                check(expected.revision == snapshot.revision)
                check(snapshot.phase == Phase.Approved || snapshot.phase == Phase.Confirmed)
                val source = checkNotNull(material)
                copy = KeyedMaterial(
                    source.identity, source.handle.copyOf(), source.privateKey.copyOf(),
                    source.device.copyOf(), source.addresses, source.port, source.origin, source.bundle.copyOf(),
                )
            }
            return block(checkNotNull(copy))
        } finally {
            copy?.close()
        }
    }

    private fun <T> locked(
        write: Boolean = false,
        removal: String? = null,
        run: (KeyedSnapshot, KeyedMaterial?) -> T,
    ): T = synchronized(monitor) {
        if (removal != null) fenced.add(removal)
        var key: String? = null
        lastPublished = null
        try {
            val resolved = rootKeyLocked()
            key = resolved
            val creating = !lock.exists() || !target.exists()
            val needsDirSync = syncedEpoch[resolved] != currentEpochLocked(resolved) || creating
            // Invalidate before opening spl2.lock so a failed first creation never leaves
            // a sibling instance caching Absent after spl2.lock exists on disk.
            if (write || removal != null || creating) invalidateRootLocked(resolved)
            RandomAccessFile(lock, "rw").use { guard ->
                checkNotNull(guard.channel.tryLock()).use {
                    // Also establishes the durability of a prior ambiguous rename.
                    if (needsDirSync) publication.syncDirectory(root)
                    if (target.name !in checkNotNull(root.list())) publish(Phase.Vacant, null)
                    val sealed = read()
                    val revision = sha256Hex(sealed)
                    if (removal != null && removal != revision) fenced.remove(removal)
                    check(revision !in fenced || removal == revision)
                    val plain = protector.unprotect(sealed)
                    val (phase, material) = try { KeyedRecord.decode(plain) } finally { plain.fill(0) }
                    material.use {
                        val snapshot = KeyedSnapshot(
                            phase,
                            revision,
                            material?.identity,
                            isRelay = material?.port == 0,
                            relayOrigin = material?.origin?.takeIf { it.isNotEmpty() },
                        )
                        val result = run(snapshot, material)
                        val finalSnapshot = lastPublished ?: snapshot
                        val epoch = currentEpochLocked(resolved)
                        syncedEpoch[resolved] = epoch
                        cachedState = SlotState.Present(finalSnapshot)
                        cachedEpoch = epoch
                        if (removal != null) fenced.remove(removal)
                        result
                    }
                }
            }
        } catch (_: Exception) {
            cachedState = null
            if (key != null) syncedEpoch.remove(key)
            throw SlotUnavailable()
        } finally {
            lastPublished = null
        }
    }

    private fun read(): ByteArray {
        val size = target.length()
        check(size in 1..524288L)
        return DataInputStream(target.inputStream()).use { input ->
            val bytes = ByteArray(size.toInt())
            input.readFully(bytes)
            check(input.read() == -1)
            bytes
        }
    }

    private fun publish(
        phase: Phase,
        value: KeyedMaterial?,
        attempt: StageAttempt? = null,
    ): KeyedSnapshot {
        val plain = KeyedRecord.encode(phase, value)
        val sealed = try { protector.protect(plain) } finally { plain.fill(0) }
        val staged = File.createTempFile("spl2-", ".tmp", root)
        try {
            check(staged.setReadable(false, false) && staged.setWritable(false, false))
            check(staged.setReadable(true, true) && staged.setWritable(true, true))
            FileOutputStream(staged).use { output ->
                output.write(sealed)
                publication.sync(output)
            }
            val revision = sha256Hex(sealed)
            attempt?.revision = revision
            publication.replace(staged, target)
            publication.syncDirectory(root)
            check(sealed.contentEquals(read()))
            return KeyedSnapshot(
                phase,
                revision,
                value?.identity,
                isRelay = value?.port == 0,
                relayOrigin = value?.origin?.takeIf { it.isNotEmpty() },
            ).also { lastPublished = it }
        } finally {
            staged.delete()
        }
    }
}
