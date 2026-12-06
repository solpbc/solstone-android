// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
//
// Scoped authorization, per-pin preference store, and same-UID Binder contract
// between solstone's owner process (holds journal data + grants) and the
// networkless `:tile` process (renders untrusted DASL Web Tile code).

package app.solstone.platform.tilehost

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class TileScope(
    val ownerId: String,
    val pinId: String,
    val manifestCid: String,
    val grantGeneration: Long,
)

interface TilePinStore {
    fun get(key: String, scope: TileScope): String?
    fun put(key: String, value: String, scope: TileScope)
}

class MemoryPinStore(
    private val isAuthorized: (TileScope) -> Boolean,
) : TilePinStore {
    private val data = ConcurrentHashMap<Pair<TileScope, String>, String>()

    override fun get(key: String, scope: TileScope): String? {
        if (!isAuthorized(scope)) throw TileHostException("unauthorized", "grant revoked")
        return data[scope to key]
    }

    override fun put(key: String, value: String, scope: TileScope) {
        if (!isAuthorized(scope)) throw TileHostException("unauthorized", "grant revoked")
        data[scope to key] = value
    }
}

fun interface TileReadHandler {
    /** Execute a scoped synthetic/journal read; may block on worker executor. */
    fun read(scope: TileScope, request: JSONObject): JSONObject
}

interface TileSessionClient {
    fun isAuthorized(): Boolean
    fun read(requestJson: String): Result<String>
    fun prefGet(key: String): Result<String?>
    fun prefPut(key: String, value: String): Result<Unit>
    fun notifyReady()
    fun registerPushCallback(cb: (String) -> Unit)
    fun close()
}

/** Local in-process session client (useful for unit tests / single-process harness). */
class LocalTileSession(
    private val scope: TileScope,
    private val store: TilePinStore?,
    private val authCheck: (TileScope) -> Boolean,
    private val readHandler: TileReadHandler?,
) : TileSessionClient {
    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var pushCb: ((String) -> Unit)? = null
    private val queued = ArrayDeque<String>()
    private val lock = Any()
    private val onReadyListeners = mutableListOf<() -> Unit>()

    fun onReady(fn: () -> Unit) {
        synchronized(lock) {
            if (ready && !closed) fn() else onReadyListeners.add(fn)
        }
    }

    fun sendPush(payload: JSONObject): Boolean {
        val raw = payload.toString()
        if (closed || !ready || !authCheck(scope) || raw.toByteArray(Charsets.UTF_8).size > MAX_MSG_BYTES) {
            return false
        }
        val cb = synchronized(lock) {
            if (closed || !ready) return false
            val c = pushCb
            if (c == null) {
                if (queued.size >= MAX_QUEUED_PUSHES) return false
                queued.addLast(raw)
                return true
            }
            c
        }
        cb(raw)
        return true
    }

    override fun isAuthorized(): Boolean = !closed && authCheck(scope)

    override fun read(requestJson: String): Result<String> {
        if (closed || !authCheck(scope)) return Result.failure(TileHostException("closed", "unauthorized"))
        val handler = readHandler ?: return Result.failure(TileHostException("unavailable", "no reader"))
        return try {
            val req = JSONObject(requestJson)
            val reply = handler.read(scope, req)
            if (closed || !authCheck(scope)) {
                Result.failure(TileHostException("denied", "revoked mid-flight"))
            } else {
                val out = reply.toString()
                if (out.toByteArray(Charsets.UTF_8).size > MAX_MSG_BYTES) {
                    Result.failure(TileHostException("too_large", "reply exceeds limit"))
                } else {
                    Result.success(out)
                }
            }
        } catch (t: Throwable) {
            Result.failure(TileHostException("denied", t.message ?: "denied"))
        }
    }

    override fun prefGet(key: String): Result<String?> {
        if (closed || !authCheck(scope)) return Result.failure(TileHostException("closed", "unauthorized"))
        val st = store ?: return Result.failure(TileHostException("unavailable", "no store"))
        return try {
            Result.success(st.get(key, scope))
        } catch (t: Throwable) {
            Result.failure(TileHostException("denied", t.message ?: "denied"))
        }
    }

    override fun prefPut(key: String, value: String): Result<Unit> {
        if (closed || !authCheck(scope)) return Result.failure(TileHostException("closed", "unauthorized"))
        val st = store ?: return Result.failure(TileHostException("unavailable", "no store"))
        return try {
            st.put(key, value, scope)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(TileHostException("denied", t.message ?: "denied"))
        }
    }

    override fun notifyReady() {
        val cbs = synchronized(lock) {
            if (closed) return
            ready = true
            val list = onReadyListeners.toList()
            onReadyListeners.clear()
            list
        }
        cbs.forEach { it() }
    }

    override fun registerPushCallback(cb: (String) -> Unit) {
        val pending = synchronized(lock) {
            pushCb = cb
            val p = queued.toList()
            queued.clear()
            p
        }
        pending.forEach { cb(it) }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            ready = false
            pushCb = null
            queued.clear()
            onReadyListeners.clear()
        }
    }

    companion object {
        const val MAX_MSG_BYTES = 256 * 1024
        const val MAX_QUEUED_PUSHES = 64
    }
}

/**
 * Same-UID Binder bridge allowing solstone's owner process to expose scoped
 * `tp-data` reads, unsolicited pushes, and per-pin storage to `:tile` without
 * granting `:tile` access to journal files, keys, or other pins.
 *
 * Every transaction asserts `Binder.getCallingUid() == Process.myUid()`.
 */
class OwnerTileSessionBinder(
    private val inner: LocalTileSession,
) : Binder() {
    @Volatile private var remotePushSink: IBinder? = null

    init {
        inner.registerPushCallback { json ->
            val sink = remotePushSink ?: return@registerPushCallback
            val data = Parcel.obtain()
            try {
                data.writeInterfaceToken(PUSH_DESCRIPTOR)
                data.writeString(json)
                sink.transact(TX_PUSH, data, null, IBinder.FLAG_ONEWAY)
            } catch (_: Throwable) {
                // Tile process exited or detached.
            } finally {
                data.recycle()
            }
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(DESCRIPTOR)
            return true
        }
        if (Binder.getCallingUid() != Process.myUid()) {
            throw SecurityException("cross-UID tile session access denied")
        }
        data.enforceInterface(DESCRIPTOR)
        when (code) {
            TX_IS_AUTH -> {
                reply?.writeNoException()
                reply?.writeInt(if (inner.isAuthorized()) 1 else 0)
                return true
            }
            TX_READY -> {
                inner.notifyReady()
                reply?.writeNoException()
                return true
            }
            TX_READ -> {
                val req = data.readString() ?: "{}"
                val res = inner.read(req)
                reply?.writeNoException()
                if (res.isSuccess) {
                    reply?.writeInt(1)
                    reply?.writeString(res.getOrNull())
                } else {
                    reply?.writeInt(0)
                    reply?.writeString(res.exceptionOrNull()?.message ?: "denied")
                }
                return true
            }
            TX_PREF_GET -> {
                val key = data.readString() ?: ""
                val res = inner.prefGet(key)
                reply?.writeNoException()
                if (res.isSuccess) {
                    reply?.writeInt(1)
                    val v = res.getOrNull()
                    reply?.writeInt(if (v != null) 1 else 0)
                    if (v != null) reply?.writeString(v)
                } else {
                    reply?.writeInt(0)
                    reply?.writeString(res.exceptionOrNull()?.message ?: "denied")
                }
                return true
            }
            TX_PREF_PUT -> {
                val key = data.readString() ?: ""
                val value = data.readString() ?: ""
                val res = inner.prefPut(key, value)
                reply?.writeNoException()
                if (res.isSuccess) {
                    reply?.writeInt(1)
                } else {
                    reply?.writeInt(0)
                    reply?.writeString(res.exceptionOrNull()?.message ?: "denied")
                }
                return true
            }
            TX_SET_PUSH_SINK -> {
                remotePushSink = data.readStrongBinder()
                reply?.writeNoException()
                return true
            }
            TX_CLOSE -> {
                remotePushSink = null
                inner.close()
                reply?.writeNoException()
                return true
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    companion object {
        const val DESCRIPTOR = "app.solstone.platform.tilehost.ITileSession"
        const val PUSH_DESCRIPTOR = "app.solstone.platform.tilehost.ITilePushSink"
        const val TX_IS_AUTH = FIRST_CALL_TRANSACTION + 0
        const val TX_READY = FIRST_CALL_TRANSACTION + 1
        const val TX_READ = FIRST_CALL_TRANSACTION + 2
        const val TX_PREF_GET = FIRST_CALL_TRANSACTION + 3
        const val TX_PREF_PUT = FIRST_CALL_TRANSACTION + 4
        const val TX_SET_PUSH_SINK = FIRST_CALL_TRANSACTION + 5
        const val TX_CLOSE = FIRST_CALL_TRANSACTION + 6
        const val TX_PUSH = FIRST_CALL_TRANSACTION + 0
    }
}

class RemoteTileSessionProxy(
    private val binder: IBinder,
) : TileSessionClient {
    private val sinkExec: ExecutorService = Executors.newSingleThreadExecutor()

    private inline fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken(OwnerTileSessionBinder.DESCRIPTOR)
            write(d)
            if (!binder.transact(code, d, r, 0)) {
                throw TileHostException("closed", "binder transact failed")
            }
            r.readException()
            read(r)
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    override fun isAuthorized(): Boolean =
        try { call(OwnerTileSessionBinder.TX_IS_AUTH, {}, { it.readInt() == 1 }) } catch (_: Throwable) { false }

    override fun notifyReady() {
        try { call(OwnerTileSessionBinder.TX_READY, {}, {}) } catch (_: Throwable) {}
    }

    override fun read(requestJson: String): Result<String> = try {
        call(OwnerTileSessionBinder.TX_READ, { it.writeString(requestJson) }, { r ->
            if (r.readInt() == 1) Result.success(r.readString() ?: "{}")
            else Result.failure(TileHostException("denied", r.readString() ?: "denied"))
        })
    } catch (t: Throwable) {
        Result.failure(TileHostException("closed", t.message ?: "closed"))
    }

    override fun prefGet(key: String): Result<String?> = try {
        call(OwnerTileSessionBinder.TX_PREF_GET, { it.writeString(key) }, { r ->
            if (r.readInt() == 1) {
                val present = r.readInt() == 1
                Result.success(if (present) r.readString() else null)
            } else {
                Result.failure(TileHostException("denied", r.readString() ?: "denied"))
            }
        })
    } catch (t: Throwable) {
        Result.failure(TileHostException("closed", t.message ?: "closed"))
    }

    override fun prefPut(key: String, value: String): Result<Unit> = try {
        call(OwnerTileSessionBinder.TX_PREF_PUT, { it.writeString(key); it.writeString(value) }, { r ->
            if (r.readInt() == 1) Result.success(Unit)
            else Result.failure(TileHostException("denied", r.readString() ?: "denied"))
        })
    } catch (t: Throwable) {
        Result.failure(TileHostException("closed", t.message ?: "closed"))
    }

    override fun registerPushCallback(cb: (String) -> Unit) {
        val sink = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == OwnerTileSessionBinder.TX_PUSH) {
                    if (Binder.getCallingUid() != Process.myUid()) return false
                    data.enforceInterface(OwnerTileSessionBinder.PUSH_DESCRIPTOR)
                    val json = data.readString() ?: return true
                    sinkExec.execute { cb(json) }
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        try {
            call(OwnerTileSessionBinder.TX_SET_PUSH_SINK, { it.writeStrongBinder(sink) }, {})
        } catch (_: Throwable) {}
    }

    override fun close() {
        try { call(OwnerTileSessionBinder.TX_CLOSE, {}, {}) } catch (_: Throwable) {}
        sinkExec.shutdownNow()
    }
}
