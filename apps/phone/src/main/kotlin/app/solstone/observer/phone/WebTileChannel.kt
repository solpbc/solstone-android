// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Parcelable
import android.os.Process
import app.solstone.core.pl.WebTileAction
import app.solstone.core.pl.WebTileClose
import app.solstone.core.pl.WebTileViewStatus
import java.util.concurrent.atomic.AtomicReference

/**
 * The channel between the networkless `:tile` process and the owner process. `:tile` binds this
 * service, which also keeps the owner process at the visible tile's importance, presents its
 * session's token, and gets that session's binder. Every call checks the caller is this app's UID.
 */
class WebTileSessionService : Service() {
    override fun onBind(intent: Intent?): IBinder? {
        val app = application as? PhoneApplication ?: return null
        return WebTileBroker(app.webTiles)
    }
}

internal object WebTileWire {
    const val BROKER = "app.solstone.phone.IWebTileBroker"
    const val SESSION = "app.solstone.phone.IWebTileSession"
    const val SINK = "app.solstone.phone.IWebTileSink"

    const val TX_ATTACH = IBinder.FIRST_CALL_TRANSACTION

    const val TX_OPEN = IBinder.FIRST_CALL_TRANSACTION
    const val TX_RESOURCE = IBinder.FIRST_CALL_TRANSACTION + 1
    const val TX_READ = IBinder.FIRST_CALL_TRANSACTION + 2
    const val TX_STATUS = IBinder.FIRST_CALL_TRANSACTION + 3
    const val TX_VISIBLE = IBinder.FIRST_CALL_TRANSACTION + 4
    const val TX_ACTION = IBinder.FIRST_CALL_TRANSACTION + 5
    const val TX_CLOSE = IBinder.FIRST_CALL_TRANSACTION + 6
    const val TX_SET_SINK = IBinder.FIRST_CALL_TRANSACTION + 7
    const val TX_INPUT = IBinder.FIRST_CALL_TRANSACTION + 8
    const val TX_RELOAD = IBinder.FIRST_CALL_TRANSACTION + 9

    const val TX_REVOKED = IBinder.FIRST_CALL_TRANSACTION

    fun sameUid(): Boolean = Binder.getCallingUid() == Process.myUid()
}

private class WebTileBroker(private val sessions: WebTileSessions) : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(WebTileWire.BROKER)
            return true
        }
        if (!WebTileWire.sameUid()) throw SecurityException("tile channel: foreign caller")
        if (code != WebTileWire.TX_ATTACH) return super.onTransact(code, data, reply, flags)
        data.enforceInterface(WebTileWire.BROKER)
        val answer = sessions.attachOrWhy(data.readString() ?: "")
        reply?.writeNoException()
        when (answer) {
            is WebTileAttach.Attached -> { reply?.writeInt(1); reply?.writeStrongBinder(WebTileSessionBinder(sessions, answer.session)) }
            is WebTileAttach.Refused -> { reply?.writeInt(0); reply?.writeString(answer.close.wire) }
        }
        return true
    }
}

private class WebTileSessionBinder(
    private val sessions: WebTileSessions,
    private val session: WebTileSession,
) : Binder() {
    @Volatile private var attachment = 0L

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == INTERFACE_TRANSACTION) {
            reply?.writeString(WebTileWire.SESSION)
            return true
        }
        if (!WebTileWire.sameUid()) throw SecurityException("tile channel: foreign caller")
        data.enforceInterface(WebTileWire.SESSION)
        when (code) {
            WebTileWire.TX_OPEN -> {
                val answer = sessions.awaitOpen(session, attachment = attachment)
                reply?.writeNoException()
                when (answer) {
                    is WebTileOpenAnswer.Payload -> { reply?.writeInt(1); reply?.writeString(answer.json) }
                    is WebTileOpenAnswer.Closed -> { reply?.writeInt(0); reply?.writeString(answer.close.wire) }
                    WebTileOpenAnswer.Pending -> reply?.writeInt(2)
                }
            }
            WebTileWire.TX_RESOURCE -> {
                val file = data.readString()?.let { sessions.resource(session, it, attachment) }
                val fd = file?.let { runCatching { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }.getOrNull() }
                reply?.writeNoException()
                if (fd == null) reply?.writeInt(0) else {
                    reply?.writeInt(1)
                    if (reply != null) fd.writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE) else fd.close()
                }
            }
            WebTileWire.TX_READ -> {
                val generation = data.readLong()
                val tileReply = data.readString()?.let { sessions.relay(session, it, generation) }
                reply?.writeNoException()
                if (tileReply == null) reply?.writeInt(0) else { reply?.writeInt(1); reply?.writeString(tileReply) }
            }
            WebTileWire.TX_STATUS -> {
                val generation = data.readLong()
                WebTileViewStatus.decode(data.readString())?.let { sessions.viewStatus(session, it, generation) }
                reply?.writeNoException()
            }
            WebTileWire.TX_VISIBLE -> {
                val closed = sessions.visible(session, data.readInt() == 1, attachment)
                reply?.writeNoException()
                if (closed == null) reply?.writeInt(1) else { reply?.writeInt(0); reply?.writeString(closed.wire) }
            }
            WebTileWire.TX_ACTION -> {
                val generation = data.readLong()
                WebTileAction.decode(data.readString())?.let { sessions.action(session, it, generation) }
                reply?.writeNoException()
            }
            WebTileWire.TX_CLOSE -> {
                sessions.closeFromView(session, attachment)
                reply?.writeNoException()
            }
            WebTileWire.TX_INPUT -> {
                sessions.input(session, data.readLong())
                reply?.writeNoException()
            }
            WebTileWire.TX_SET_SINK -> {
                val sink = data.readStrongBinder()
                val generation = sink?.let { sessions.setSink(session, RemoteSink(it)) } ?: 0L
                attachment = generation
                if (sink != null && generation != 0L) {
                    // Close only this attachment even if its death arrives after recreation.
                    runCatching { sink.linkToDeath({ sessions.closeFromView(session, generation) }, 0) }
                        .onFailure { sessions.closeFromView(session, generation) }
                }
                reply?.writeNoException()
                reply?.writeLong(generation)
            }
            WebTileWire.TX_RELOAD -> {
                val answer = sessions.reload(session, data.readLong())
                reply?.writeNoException()
                reply?.writeLong(answer.generation)
                reply?.writeString(answer.close?.wire)
            }
            else -> return super.onTransact(code, data, reply, flags)
        }
        return true
    }
}

private class RemoteSink(private val binder: IBinder) : WebTileViewSink {
    override fun revoked(token: String, close: WebTileClose) {
        val data = Parcel.obtain()
        try {
            data.writeInterfaceToken(WebTileWire.SINK)
            data.writeString(token)
            data.writeString(close.wire)
            binder.transact(WebTileWire.TX_REVOKED, data, null, IBinder.FLAG_ONEWAY)
        } catch (_: Exception) {
            // The view is already gone.
        } finally {
            data.recycle()
        }
    }
}

internal data class WebTileReload(val generation: Long, val close: WebTileClose? = null)

/** Binder can revoke while UI work is queued. No pending open or reload can restore a closed remote. */
internal class WebTileRemoteState {
    @Volatile var generation = 0L
        private set
    private val reason = AtomicReference<WebTileClose?>()
    val terminal: WebTileClose? get() = reason.get()

    fun revoke(close: WebTileClose): WebTileClose {
        reason.compareAndSet(null, close)
        return checkNotNull(terminal)
    }

    fun advance(answer: WebTileReload): Boolean {
        answer.close?.let { revoke(it) }
        if (answer.generation == 0L) return false
        generation = answer.generation
        return allows(generation)
    }

    fun allows(captured: Long): Boolean = captured != 0L && captured == generation && terminal == null
}

/** The `:tile` side: the owner's session, reached over its binder. Calls block; run them off the main thread. */
internal class WebTileRemote(private val binder: IBinder) {
    sealed interface Open {
        data class Payload(val json: String) : Open
        data class Closed(val close: WebTileClose) : Open
        data object Pending : Open
    }

    private inline fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val d = Parcel.obtain()
        val r = Parcel.obtain()
        return try {
            d.writeInterfaceToken(WebTileWire.SESSION)
            write(d)
            if (!binder.transact(code, d, r, 0)) throw IllegalStateException("tile channel closed")
            r.readException()
            read(r)
        } finally {
            d.recycle()
            r.recycle()
        }
    }

    fun open(): Open = runCatching {
        call(WebTileWire.TX_OPEN, {}) { r ->
            when (r.readInt()) {
                1 -> Open.Payload(r.readString() ?: "")
                2 -> Open.Pending
                else -> Open.Closed(WebTileClose.decode(r.readString()))
            }
        }
    }.getOrElse { Open.Closed(WebTileClose.SILENT) }

    fun resource(cid: String): ParcelFileDescriptor? = runCatching {
        call(WebTileWire.TX_RESOURCE, { it.writeString(cid) }) { r ->
            if (r.readInt() == 1) ParcelFileDescriptor.CREATOR.createFromParcel(r) else null
        }
    }.getOrNull()

    val state = WebTileRemoteState()
    val hostGeneration get() = state.generation

    fun reload(): Boolean = try {
        val answer = call(WebTileWire.TX_RELOAD, { it.writeLong(hostGeneration) }) { reply ->
            WebTileReload(reply.readLong(), reply.readString()?.let { WebTileClose.decode(it) })
        }
        state.advance(answer)
    } catch (_: DeadObjectException) {
        state.revoke(WebTileClose.SILENT)
        false
    } catch (_: Exception) {
        false
    }

    fun read(envelope: String, generation: Long): String? = runCatching {
        call(WebTileWire.TX_READ, { it.writeLong(generation); it.writeString(envelope) }) { r -> if (r.readInt() == 1) r.readString() else null }
    }.getOrNull()

    fun status(status: WebTileViewStatus, generation: Long) {
        runCatching { call(WebTileWire.TX_STATUS, { it.writeLong(generation); it.writeString(WebTileViewStatus.encode(status)) }) {} }
    }

    /** Null while the session is open; otherwise how it closed (`silent` when the owner is gone). */
    fun visible(visible: Boolean): WebTileClose? = runCatching {
        call(WebTileWire.TX_VISIBLE, { it.writeInt(if (visible) 1 else 0) }) { r ->
            if (r.readInt() == 1) null else WebTileClose.decode(r.readString())
        }
    }.getOrDefault(WebTileClose.SILENT)?.let { state.revoke(it) }

    fun action(action: WebTileAction, generation: Long) {
        runCatching { call(WebTileWire.TX_ACTION, { it.writeLong(generation); it.writeString(action.wire) }) {} }
    }

    fun close() {
        runCatching { call(WebTileWire.TX_CLOSE, {}) {} }
    }

    /** The owner touched or typed in the tile view: it restarts the idle close. */
    fun input(generation: Long) {
        runCatching { call(WebTileWire.TX_INPUT, { it.writeLong(generation) }) {} }
    }

    /** [onRevoked] runs on a binder thread with the session's token and how it closed. */
    fun setSink(onRevoked: (String, WebTileClose) -> Unit) {
        val sink = object : Binder() {
            override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                if (code == INTERFACE_TRANSACTION) {
                    reply?.writeString(WebTileWire.SINK)
                    return true
                }
                if (code != WebTileWire.TX_REVOKED) return super.onTransact(code, data, reply, flags)
                if (!WebTileWire.sameUid()) return false
                data.enforceInterface(WebTileWire.SINK)
                val token = data.readString() ?: return true
                onRevoked(token, state.revoke(WebTileClose.decode(data.readString())))
                return true
            }
        }
        val initial = runCatching {
            call(WebTileWire.TX_SET_SINK, { it.writeStrongBinder(sink) }) { it.readLong() }
        }.getOrDefault(0L)
        state.advance(WebTileReload(initial))
    }

    fun linkToDeath(onDeath: (WebTileClose) -> Unit) {
        fun lost() = onDeath(state.revoke(WebTileClose.SILENT))
        runCatching { binder.linkToDeath({ lost() }, 0) }.onFailure { lost() }
    }

    companion object {
        /** What `TX_ATTACH` on the broker answered. */
        sealed interface Attach {
            data class Attached(val remote: WebTileRemote) : Attach
            data class Refused(val close: WebTileClose) : Attach
        }

        /** `TX_ATTACH` on the broker [WebTileSessionService] returned; `silent` when the owner is gone. */
        fun attach(broker: IBinder, token: String): Attach = runCatching {
            val d = Parcel.obtain()
            val r = Parcel.obtain()
            try {
                d.writeInterfaceToken(WebTileWire.BROKER)
                d.writeString(token)
                if (!broker.transact(WebTileWire.TX_ATTACH, d, r, 0)) return Attach.Refused(WebTileClose.SILENT)
                r.readException()
                if (r.readInt() == 1) {
                    r.readStrongBinder()?.let { Attach.Attached(WebTileRemote(it)) } ?: Attach.Refused(WebTileClose.SILENT)
                } else {
                    Attach.Refused(WebTileClose.decode(r.readString()))
                }
            } finally {
                d.recycle()
                r.recycle()
            }
        }.getOrElse { Attach.Refused(WebTileClose.SILENT) }
    }
}
