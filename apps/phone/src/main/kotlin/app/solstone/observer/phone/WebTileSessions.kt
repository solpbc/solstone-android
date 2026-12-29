// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TilesApi
import app.solstone.core.pl.TilesAvailability
import app.solstone.core.pl.WebTileAction
import app.solstone.core.pl.WebTileClose
import app.solstone.core.pl.WebTileDescriptor
import app.solstone.core.pl.WebTileIdleVerdict
import app.solstone.core.pl.WebTileLockRule
import app.solstone.core.pl.WebTileOpenFailure
import app.solstone.core.pl.WebTileOpenPayload
import app.solstone.core.pl.WebTileRelay
import app.solstone.core.pl.WebTileRelayOutcome
import app.solstone.core.pl.WebTileViewStatus
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.parseTilesStatus
import app.solstone.core.pl.readSystemStatus
import app.solstone.core.pl.toJson
import app.solstone.platform.tilehost.TilePackage
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.SecureRandom
import java.util.concurrent.Executor

/** What the tile view shows instead of a tile, when there is no session to show. */
enum class WebTileNotice(val wire: String) {
    OFFLINE("offline"),
    FAILED("failed"),
    ENDED("ended"),
    BUSY("busy"),
    ANDROID("android"),
    WEBVIEW("webview");

    companion object {
        fun decode(text: String?): WebTileNotice? = entries.firstOrNull { it.wire == text }

        fun of(close: WebTileClose): WebTileNotice? = when (close) {
            WebTileClose.SILENT, WebTileClose.SUPERSEDED -> null
            WebTileClose.ENDED -> ENDED
            WebTileClose.FAILED -> FAILED
            WebTileClose.OFFLINE -> OFFLINE
            WebTileClose.BUSY -> BUSY
        }
    }
}

/** The `:tile` side of one session, as the owner reaches it. */
internal fun interface WebTileViewSink {
    fun revoked(token: String, close: WebTileClose)
}

/** What the owner process does outside this class: Android calls, kept out so the rules test on the JVM. */
internal interface WebTileEffects {
    /** Start (or bring forward) the tile view for [token]. */
    fun startView(token: String)
    /** Start the tile view for [token], noting whether a dashboard open owns pre-mount errors. */
    fun startView(token: String, fromDashboard: Boolean) = startView(token)
    /** Start the tile view showing only [notice]. */
    fun showNotice(notice: WebTileNotice)
    /** Bring the shell forward for a hand-off; it takes the path from [WebTileSessions.takeHandoff]. */
    fun startShellHandoff()
    fun unpin(tileId: String, done: (TileUnpinResult) -> Unit)
    fun setTileVisible(visible: Boolean)
    /** Ask the pins client for a status read now (a tile came back to the front). */
    fun refreshStatus()
    /** The owner touched or typed in the open tile. */
    fun ownerInput() {}
    /** Run [task] after [delayMs]; the returned function cancels it. */
    fun schedule(delayMs: Long, task: () -> Unit): () -> Unit
}

internal data class WebTileOpenRequest(
    val tileId: String,
    /** `dashboard_lock_revision` from this open's own status read. */
    val revisionAtOpen: String?,
    /** That read's sequence number: only a later read can close the tile. */
    val statusSeq: Long,
    /** The app's device lock: enabled and available, the rule that covers the sheet today. */
    val deviceLock: Boolean,
    val lockEpoch: Long,
    val pairing: PairingGeneration,
    /** Dashboard opens render pre-mount errors inside the dashboard itself instead of a duplicate native notice. */
    val fromDashboard: Boolean = false,
) {
    /** Either lock covers the dashboard, so either locks the tile: drives the unlock and the stop-close. */
    val locked: Boolean get() = WebTileLockRule.needsUnlock(revisionAtOpen) || deviceLock

    /** The sheet's recents rule. Drives recents protection only. */
    val protect: Boolean get() = deviceLock
}

/** What a periodic `/package` check decides for an open tile. */
internal enum class PackageCheckVerdict { KEEP, CLOSED, REFUSED }

/** What an attach answers: the session, or how it closed. */
internal sealed interface WebTileAttach {
    data class Attached(val session: WebTileSession) : WebTileAttach
    data class Refused(val close: WebTileClose) : WebTileAttach
}

/** What `TX_OPEN` answers: the payload once the package is ready, or how the session closed. */
internal sealed interface WebTileOpenAnswer {
    data class Payload(val json: String) : WebTileOpenAnswer
    data class Closed(val close: WebTileClose) : WebTileOpenAnswer
    /** Nothing yet: the view asks again. */
    data object Pending : WebTileOpenAnswer
}

/** One tile session in the owner process. Mutable fields are guarded by [WebTileSessions]' lock. */
internal class WebTileSession(val token: String, val request: WebTileOpenRequest, var result: ((WebTileOpenResult) -> Unit)?) {
    val ioLock = Any()
    var client: PlHttpClient? = null
    var sessionId: String? = null
    var descriptor: WebTileDescriptor? = null
    var readyJson: String? = null
    var ready = false
    var mounted = false
    var closed: WebTileClose? = null
    var visible = false
    /** Counts as visible until its view first attaches; the attach reports whether the view is started. */
    var viewPending = true
    /** The sheet in front came from this session's hand-off: closing it brings the tile back. */
    var handedOff = false
    // Lifecycle events belong to an activity. Its hosts change on every reload.
    @Volatile var attachment = 0L
    @Volatile var hostGeneration = 0L
    var handoffSlot: Pair<String, Long>? = null
    /** Hidden, and the sheet's last report while it was hidden was covered: it comes back only through the unlock. */
    var coveredWhileHidden = false
    var sink: WebTileViewSink? = null
    var cancelWatchdog: (() -> Unit)? = null
    /** With either lock on: how long without owner input before the tile closes; null with both off. */
    var idleMs: Long? = null
    /** The owner's last input in the tile view (or the open). */
    var lastInput = 0L
    var verifying = false
    var renewing = false
    var verifyClient: PlHttpClient? = null
}

/**
 * The owner process's one tile session: it opens it, relays the tile's reads, and closes it on every
 * lock signal. The view starts at [open] in its loading state and learns the outcome through
 * [awaitOpen], so every outcome shows on screen. A session's token is its handle: the view may attach
 * again (a recreated activity) for as long as the session is open, and never after.
 */
internal class WebTileSessions(
    private val connect: (PairingGeneration, (() -> Boolean)?) -> PlHttpClient,
    private val cacheDir: File,
    private val effects: WebTileEffects,
    private val worker: Executor,
    private val verifyWorker: Executor = worker,
    private val clock: () -> Long = System::currentTimeMillis,
    private val newToken: () -> String = ::randomToken,
    private val log: (String) -> Unit = {},
) {
    private val lock = Object()
    private var current: WebTileSession? = null
    private val byToken = HashMap<String, WebTileSession>()
    /** The token of the tile the sheet in front was handed off from, until that sheet closes or a tile is in front. */
    private var handoffToken: String? = null
    /** The last `dashboardLock.policy` interval the app saw, with the lock revision current when it arrived. */
    private var policySeen: Pair<Int, String?>? = null
    /** The `dashboard_lock_revision` of the latest status read or open. */
    private var lastRevision: String? = null
    private var revisionKnown = false
    private var revokingRead: TilesFresh? = null
    /** Bumped by every app lock, so an open still before `begin()` when a lock fires can see it. */
    @Volatile var lockEpoch = 0L
        private set
    /** `PhoneShellActivity` is started (configuration changes aside). */
    private var shellStarted = false
    /** The journal sheet is composed in the shell. With [shellStarted], the app is in front showing the dashboard. */
    private var sheetShown = false
    /** The journal sheet's last report: under the device-lock cover or the page's own. */
    private var sheetCovered = false
    /** Bumped on every tile-visible or shell-started change, so a stale away check does nothing. */
    private var awayGen = 0L
    /** How recent tokens closed, so a late attach or `TX_VISIBLE` gets the reason, `superseded` included. */
    private val closedTokens = object : LinkedHashMap<String, WebTileClose>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, WebTileClose>?): Boolean = size > 8
    }

    /**
     * Open a tile, after the gate, this open's status read and the unlock. Supersedes any open
     * session, starts the view in its loading state, then fetches on the worker.
     */
    fun open(request: WebTileOpenRequest, result: (WebTileOpenResult) -> Unit): WebTileSession {
        val s = WebTileSession(newToken(), request, result)
        val old = synchronized(lock) {
            // A status callback can race the main thread between unlock and installation.
            if (request.lockEpoch != lockEpoch) {
                s.closed = WebTileClose.SILENT
                null
            } else {
                revisionKnown = true
                lastRevision = request.revisionAtOpen
                // The dashboard's idle lock (dashboard-lock.js: `timeout_seconds || 60`, in PIN and device mode
                // alike): with either lock on, no owner input in the journal view for that long closes the tile.
                // It arms at `mounted`: loading isn't idle.
                s.idleMs = idleSeconds(request)?.let { it * 1000L }
                val o = current
                current = s
                byToken[s.token] = s
                o
            }
        }
        // Revoke the old token even if a lock cancels this opening before it can send its intent.
        // SUPERSEDED detaches the old content without finishing the shared singleTask activity.
        old?.let { close(it, WebTileClose.SUPERSEDED, notify = true, failure = WebTileOpenFailure.BUSY) }
        if (isClosed(s)) {
            deliver(s, WebTileOpenResult.Unavailable(WebTileOpenFailure.NOT_AVAILABLE.reason))
            return s
        }
        effects.startView(s.token, s.request.fromDashboard)
        worker.execute { fetchAndOpen(s) }
        return s
    }

    /** A `dashboardLock.policy` the sheet's page sent: a later open at the same lock revision uses its interval. */
    fun notePolicy(seconds: Int) = synchronized(lock) {
        policySeen = seconds to lastRevision
    }

    /**
     * With the PIN off the journal's interval is always 300 s, so the device lock alone needs nothing
     * remembered. With the PIN on, the last interval seen counts only if it was seen at this open's
     * revision (a changed timeout is a new revision); otherwise 60 s, the page's own fallback.
     */
    private fun idleSeconds(r: WebTileOpenRequest): Int? {
        if (!r.locked) return null
        if (!WebTileLockRule.needsUnlock(r.revisionAtOpen)) return PIN_OFF_IDLE_SECONDS
        val (seconds, revision) = policySeen ?: return DEFAULT_IDLE_SECONDS
        return if (r.revisionAtOpen != null && revision == r.revisionAtOpen && seconds > 0) seconds else DEFAULT_IDLE_SECONDS
    }

    /** `TX_INPUT`: the owner touched or typed in the tile view, which only a visible view can take. */
    fun input(s: WebTileSession, generation: Long = s.hostGeneration) {
        val taken = synchronized(lock) {
            (s.closed == null && s.visible && s.hostGeneration == generation).also { if (it) s.lastInput = clock() }
        }
        if (taken) effects.ownerInput()
    }

    /**
     * The owner's activity in the sheet's uncovered page, as its host script counts it (the page's own
     * events). While the sheet holds a hidden tile (a hand-off), that keeps the tile from idling out.
     */
    fun sheetInput() = synchronized(lock) {
        val s = current ?: return@synchronized
        if (s.closed == null && !s.visible && shellStarted && sheetShown) s.lastInput = clock()
    }

    private fun scheduleIdle(s: WebTileSession, delayMs: Long) {
        effects.schedule(delayMs) {
            val left = synchronized(lock) {
                val idle = s.idleMs
                if (s.closed != null || idle == null) null else idle - (clock() - s.lastInput)
            } ?: return@schedule
            // Shown, not silent: the owner may be looking at it, as they'd see the dashboard's lock cover.
            if (left <= 0) close(s, WebTileClose.ENDED, notify = true) else scheduleIdle(s, left)
        }
    }

    private class OpenFailed(val failure: WebTileOpenFailure) : Exception(failure.reason)
    private class Overtaken : Exception()

    private fun isClosed(s: WebTileSession): Boolean = synchronized(lock) { s.closed != null }

    private fun fetchAndOpen(s: WebTileSession) {
        var client: PlHttpClient? = null
        var sid: String? = null
        try {
            if (isClosed(s)) throw Overtaken()
            client = connect(s.request.pairing, null)
            synchronized(lock) { if (s.closed != null) throw Overtaken() else s.client = client }
            var descriptor = fetchDescriptor(client, s.request.tileId)
            fetchPackage(client, descriptor)
            if (isClosed(s)) throw Overtaken()
            var opened = openSession(client, s.request.tileId)
            sid = opened.first
            if (opened.second != descriptor.manifestCid) {
                closeJournalSession(client, opened.first)
                sid = null
                descriptor = fetchDescriptor(client, s.request.tileId)
                fetchPackage(client, descriptor)
                if (isClosed(s)) throw Overtaken()
                opened = openSession(client, s.request.tileId)
                sid = opened.first
                if (opened.second != descriptor.manifestCid) throw OpenFailed(WebTileOpenFailure.BUSY)
            }
            val became = synchronized(lock) {
                if (s.closed != null) false else {
                    s.sessionId = opened.first
                    s.descriptor = descriptor
                    s.readyJson = opened.third
                    s.ready = true
                    lock.notifyAll()
                    true
                }
            }
            if (!became) throw Overtaken()
            s.cancelWatchdog = effects.schedule(MOUNT_TIMEOUT_MS) { watchdog(s) }
        } catch (_: Overtaken) {
            // A lock may already have closed this client, so a journal session it made closes on a fresh one.
            sid?.let { closeLater(s, it) }
            client?.closeQuietly()
        } catch (e: OpenFailed) {
            sid?.let { closeLater(s, it) }
            deliver(s, WebTileOpenResult.Unavailable(e.failure.reason))
            val preMountClose = if (s.request.fromDashboard) WebTileClose.SILENT else closeFor(e.failure)
            close(s, preMountClose, notify = true)
        } catch (e: IOException) {
            log("tile open deferred (${e.javaClass.simpleName})")
            sid?.let { closeLater(s, it) }
            deliver(s, WebTileOpenResult.Unavailable(WebTileOpenFailure.JOURNAL_OFFLINE.reason))
            val preMountClose = if (s.request.fromDashboard) WebTileClose.SILENT else WebTileClose.OFFLINE
            close(s, preMountClose, notify = true)
        }
    }

    private fun fetchDescriptor(client: PlHttpClient, tileId: String, recoveryCid: String? = null): WebTileDescriptor {
        val reply = client.request("GET", "/app/tiles/api/tiles/$tileId/package", NO_CACHE, null, WebTileDescriptor.MAX_DESCRIPTOR_BYTES)
        if (reply.status != 200) {
            if (recoveryCid != null) {
                when (packageCheckVerdict(reply.status, reply.bodyText(), tileId, recoveryCid)) {
                    PackageCheckVerdict.REFUSED -> throw TileAccessRevoked()
                    PackageCheckVerdict.CLOSED -> throw OpenFailed(WebTileOpenFailure.NOT_AVAILABLE)
                    PackageCheckVerdict.KEEP -> throw IOException("package unavailable")
                }
            }
            throw OpenFailed(WebTileOpenFailure.fromHttp(reply.status, reply.bodyText()))
        }
        val d = WebTileDescriptor.parse(reply.bodyText())
        if (d == null || d.tileId != tileId) {
            if (recoveryCid != null) throw IOException("package unreadable")
            throw OpenFailed(WebTileOpenFailure.BUSY)
        }
        return d
    }

    /** Each file CID-cache-first; a fetched one is verified against its CID before it is written. */
    private fun fetchPackage(client: PlHttpClient, d: WebTileDescriptor) {
        val wanted = linkedMapOf(d.manifestCid to WebTileDescriptor.MAX_MANIFEST_BYTES.toLong())
        // All paths naming a CID must accept the same file, including on cache hits.
        d.resources.forEach { r -> wanted.merge(r.cid, r.size) { a, b -> minOf(a, b) } }
        // The single package writer keeps only the active descriptor's bounded set.
        cacheIO {
            Files.createDirectories(cacheDir.toPath())
            if (!Files.isDirectory(cacheDir.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException()
            Files.newDirectoryStream(cacheDir.toPath()).use { entries ->
                for (entry in entries) {
                    if (entry.fileName.toString() !in wanted || !Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                        Files.deleteIfExists(entry)
                    }
                }
            }
        }
        for ((cid, size) in wanted) {
            val manifest = cid == d.manifestCid
            val file = File(cacheDir, cid)
            val cap = minOf(size, WebTileDescriptor.MAX_RESOURCE_BYTES).toInt()
            if (cacheIO {
                    file.isFile && file.length() <= cap && TilePackage.verifyCidV1(cid, file.readBytes(), allowDrisl = manifest)
                }) continue
            cacheIO { Files.deleteIfExists(file.toPath()) }
            val path = if (manifest) "/app/tiles/api/manifests/$cid" else TilesApi.blobPath(cid)
            val reply = client.request("GET", path, emptyMap(), null, cap + RESPONSE_HEAD_SLACK)
            if (reply.status != 200) throw OpenFailed(WebTileOpenFailure.fromHttp(reply.status, reply.bodyText()))
            if (reply.body.size > cap || !TilePackage.verifyCidV1(cid, reply.body, allowDrisl = manifest)) {
                throw OpenFailed(WebTileOpenFailure.BUSY)
            }
            cacheIO {
                val temp = File.createTempFile(".$cid.", ".tmp", cacheDir)
                try {
                    temp.writeBytes(reply.body)
                    if (!temp.renameTo(file)) throw OpenFailed(WebTileOpenFailure.BUSY)
                } finally {
                    Files.deleteIfExists(temp.toPath())
                }
            }
        }
    }

    private inline fun <T> cacheIO(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        throw OpenFailed(WebTileOpenFailure.BUSY)
    } catch (_: java.nio.file.DirectoryIteratorException) {
        throw OpenFailed(WebTileOpenFailure.BUSY)
    }

    /** `(session_id, manifest_cid, ready)`. */
    private fun openSession(client: PlHttpClient, tileId: String): Triple<String, String, String> {
        val reply = client.request("POST", OPEN_PATH, JSON, toJson(mapOf("tile_id" to tileId)).encodeToByteArray())
        if (reply.status != 200) throw OpenFailed(WebTileOpenFailure.fromHttp(reply.status, reply.bodyText()))
        val root = runCatching { parseJson(reply.bodyText()) as? Map<*, *> }.getOrNull() ?: throw OpenFailed(WebTileOpenFailure.BUSY)
        val sid = root["session_id"] as? String
        val cid = root["manifest_cid"] as? String
        if (!WebTileRelay.isSessionId(sid) || cid == null || !root.containsKey("ready")) throw OpenFailed(WebTileOpenFailure.BUSY)
        return Triple(sid!!, cid, toJson(root["ready"]))
    }

    // ---- the tile view's calls ----

    /** The view presents its session's token. Any open session's token attaches; a closed or unknown one doesn't. */
    fun attach(token: String): WebTileSession? = (attachOrWhy(token) as? WebTileAttach.Attached)?.session

    /** [attach], with how a refused token closed (`silent` when it is unknown). */
    fun attachOrWhy(token: String): WebTileAttach = synchronized(lock) {
        byToken[token]?.takeIf { it.closed == null && current === it }?.let { WebTileAttach.Attached(it) }
            ?: WebTileAttach.Refused(closedTokens[token] ?: WebTileClose.SILENT)
    }

    /** The latest attach owns the push sink. */
    fun setSink(s: WebTileSession, sink: WebTileViewSink?): Long = synchronized(lock) {
        if (s.closed != null || current !== s) return 0L
        s.sink = sink
        advanceHost(s).also { s.attachment = it }
    }

    /** A menu reload retains the session but retires the previous host's reads and pending navigation. */
    fun reload(s: WebTileSession, generation: Long): WebTileReload = synchronized(lock) {
        s.closed?.let { return WebTileReload(0, it) }
        if (current !== s) return WebTileReload(0, WebTileClose.SUPERSEDED)
        if (generation != s.hostGeneration) return WebTileReload(0, WebTileClose.SILENT)
        WebTileReload(advanceHost(s))
    }

    private fun advanceHost(s: WebTileSession): Long {
        // Under the same lock as handoff and takeHandoff, invalidate only an unclaimed request.
        if (s.handoffSlot != null) {
            s.handoffSlot = null
            s.handedOff = false
            if (handoffToken == s.token) handoffToken = null
        }
        return ++s.hostGeneration
    }

    /**
     * `TX_OPEN`: waits until the package is ready or the session closes, at most [timeoutMs], then
     * answers [WebTileOpenAnswer.Pending]. There is no total bound: each journal request has its own
     * socket timeout, and a failure closes the session.
     */
    fun awaitOpen(s: WebTileSession, timeoutMs: Long = OPEN_POLL_MS, attachment: Long = s.attachment): WebTileOpenAnswer = synchronized(lock) {
        val deadline = clock() + timeoutMs
        while (s.closed == null && !s.ready && s.attachment == attachment) {
            val left = deadline - clock()
            if (left <= 0) break
            lock.wait(minOf(left, 1_000L))
        }
        val closed = s.closed
        when {
            closed != null -> WebTileOpenAnswer.Closed(closed)
            s.attachment != attachment -> WebTileOpenAnswer.Closed(WebTileClose.SILENT)
            s.ready -> WebTileOpenAnswer.Payload(
                WebTileOpenPayload(s.descriptor!!, s.readyJson!!, s.request.protect).encode(),
            )
            else -> WebTileOpenAnswer.Pending
        }
    }

    /** `TX_RESOURCE`: only a CID this session's package names, and only while it is open and cached. */
    fun resource(s: WebTileSession, cid: String, attachment: Long = s.attachment): File? {
        val d = synchronized(lock) { if (s.closed != null || s.attachment != attachment) null else s.descriptor } ?: return null
        if (cid !in d.cids) return null
        return File(cacheDir, cid).takeIf { it.isFile }
    }

    fun viewStatus(s: WebTileSession, status: WebTileViewStatus, generation: Long = s.hostGeneration) {
        when (status) {
            WebTileViewStatus.Mounted -> {
                val idle = synchronized(lock) {
                    if (s.closed != null || !s.ready || current !== s || s.hostGeneration != generation) return
                    val first = !s.mounted
                    s.mounted = true
                    s.lastInput = clock()
                    s.idleMs?.takeIf { first }
                }
                s.cancelWatchdog?.invoke()
                idle?.let { scheduleIdle(s, it) }
                deliver(s, WebTileOpenResult.Opened)
            }
            is WebTileViewStatus.Refused -> {
                close(s, WebTileClose.SILENT, notify = false,
                    result = WebTileOpenResult.Unsupported(WebTileOpenFailure.PLATFORM_GATE.reason),
                ) { current === s && s.hostGeneration == generation }
            }
            is WebTileViewStatus.Failed -> {
                val preMountDashboard = synchronized(lock) { s.request.fromDashboard && !s.mounted }
                val closeKind = if (preMountDashboard) WebTileClose.SILENT else WebTileClose.FAILED
                close(s, closeKind, notify = false, failure = WebTileOpenFailure.BUSY) {
                    current === s && s.hostGeneration == generation
                }
            }
        }
    }

    /**
     * `TX_VISIBLE`. Answers null while the session is open, else how it closed, so a view coming back
     * reveals nothing for a closed session and can show its notice. Visible: the poll runs and checks at once.
     */
    fun visible(s: WebTileSession, visible: Boolean, attachment: Long = s.attachment): WebTileClose? {
        val refused = synchronized(lock) {
            s.closed?.let { return it }
            if (current !== s || s.attachment != attachment) return WebTileClose.SILENT
            // Recents, or any other way back, to a tile hidden behind a covered sheet (the page's lock now,
            // a cancelled prompt, a hand-off that landed covered): the cover is the lock, so it closes.
            visible && s.request.locked && !s.visible && !s.viewPending && s.coveredWhileHidden
        }
        if (refused) {
            closeFromView(s, attachment)
            return WebTileClose.SILENT
        }
        synchronized(lock) {
            s.closed?.let { return it }
            if (current !== s || s.attachment != attachment) return WebTileClose.SILENT
            // The last cover report, even from a sheet already closed: fail closed.
            if (!visible) s.coveredWhileHidden = sheetCovered
            s.visible = visible
            s.viewPending = false
            if (visible) {
                s.handedOff = false
                handoffToken = null
            }
            awayGen++
        }
        effects.setTileVisible(visible)
        if (visible) effects.refreshStatus() else checkAway()
        return null
    }

    /** The shell started (not a configuration change). */
    fun onShellStarted() {
        synchronized(lock) {
            shellStarted = true
            awayGen++
        }
        // Home alone is away (the sheet isn't shown), so a start must re-check like every other change.
        checkAway()
    }

    /**
     * The journal sheet was composed or disposed in the shell, or its hold or cover changed. [shown]: it holds
     * a tile (admitted, or covered with its own prompt up); [covered]: either lock's cover is up.
     */
    fun onSheetShown(shown: Boolean, covered: Boolean) {
        synchronized(lock) {
            sheetShown = shown
            sheetCovered = covered
            current?.takeIf { !it.visible && !it.viewPending }?.coveredWhileHidden = covered
            awayGen++
        }
        checkAway()
    }

    /** The shell stopped (not a configuration change). */
    fun onShellStopped() {
        synchronized(lock) {
            shellStarted = false
            awayGen++
        }
        checkAway()
    }

    /**
     * Lock item 5: a locked session closes once neither the tile is visible nor the shell is started with the
     * journal sheet open, for [AWAY_GRACE_MS]. Home alone doesn't keep it, as home alone doesn't keep the
     * dashboard admitted. Any change in between restarts it, so the order the two processes
     * report in doesn't matter.
     */
    private fun checkAway() {
        val (s, gen) = synchronized(lock) {
            val c = current?.takeIf { it.closed == null && awayNow(it) } ?: return
            c to awayGen
        }
        effects.schedule(AWAY_GRACE_MS) {
            val still = synchronized(lock) { s.closed == null && current === s && awayGen == gen && awayNow(s) }
            if (still) close(s, WebTileClose.SILENT, notify = true)
        }
    }

    private fun awayNow(s: WebTileSession): Boolean =
        s.request.locked && !s.visible && !s.viewPending && !(shellStarted && sheetShown)

    /**
     * The owner closed the sheet a tile handed off to. With [reveal] (neither the app's lock nor the page's
     * covers that sheet) the tile comes back to the front. A tile that closed meanwhile with a notice comes
     * forward to show it, whatever [reveal] says: its view holds nothing else.
     */
    fun onSheetClosed(reveal: Boolean) {
        val token = synchronized(lock) {
            val t = handoffToken ?: return
            handoffToken = null
            val c = current
            when {
                c != null && c.token == t -> c.takeIf { reveal && it.closed == null && it.handedOff && !it.visible }
                    ?.also { it.handedOff = false }?.token
                closedTokens[t]?.let(WebTileNotice::of) != null -> t
                else -> null
            }
        } ?: return
        effects.startView(token)
    }

    fun action(s: WebTileSession, action: WebTileAction, generation: Long = s.hostGeneration) {
        synchronized(lock) { if (s.closed != null || current !== s || s.hostGeneration != generation) return }
        when (action) {
            WebTileAction.MANAGE -> handoff(s, MANAGE_PATH, generation)
            WebTileAction.UNPIN -> effects.unpin(s.request.tileId) { r ->
                if (r == TileUnpinResult.UNPINNED || r == TileUnpinResult.NOT_FOUND) close(s, WebTileClose.SILENT, notify = true)
            }
        }
    }

    /** `TX_CLOSE`, or `:tile` dying: the view already knows. */
    fun closeFromView(s: WebTileSession, attachment: Long = s.attachment) {
        close(s, WebTileClose.SILENT, notify = false) { current === s && s.attachment == attachment }
    }

    /** Serialize calls, but never hold the lifecycle lock across network I/O. */
    fun relay(s: WebTileSession, envelope: String, generation: Long = s.hostGeneration): String? = synchronized(s.ioLock) {
        fun isCurrent(requireVisible: Boolean = false) = synchronized(lock) {
            current === s && s.closed == null && s.ready && s.hostGeneration == generation &&
                s.request.lockEpoch == lockEpoch && (!requireVisible || s.visible)
        }
        fun temporary() = if (isCurrent()) WebTileRelay.transportFailure(envelope).tileReply else null

        if (!isCurrent()) return null
        if (WebTileRelay.tooLarge(envelope)) return WebTileRelay.errorReply(envelope, "invalid")
        val existing = synchronized(lock) { s.client }
        val recovering = existing == null
        if (recovering && !isCurrent(requireVisible = true)) return temporary()
        val client = try {
            existing ?: connect(s.request.pairing) { !isCurrent(requireVisible = true) }.also { fresh ->
                val installed = synchronized(lock) {
                    if (!isCurrent(requireVisible = true)) false else {
                        s.client = fresh
                        true
                    }
                }
                if (!installed) {
                    fresh.closeQuietly()
                    return temporary()
                }
            }
        } catch (_: TileAccessRevoked) {
            close(s, WebTileClose.SILENT, notify = true)
            return null
        } catch (_: IOException) {
            return temporary()
        }
        try {
            if (recovering && !validate(s, client, reopen = false)) return null
            var retried = false
            while (true) {
                if (recovering && !isCurrent(requireVisible = true)) throw IOException("tile no longer visible")
                val sid = synchronized(lock) { s.sessionId.takeIf { isCurrent() } } ?: return null
                val reply = client.request("POST", WebTileRelay.dataPath(sid), JSON, envelope.encodeToByteArray(), WebTileRelay.MAX_OUT_BYTES)
                if (recovering && !isCurrent(requireVisible = true)) throw IOException("tile no longer visible")
                if (!isCurrent()) return null
                when (val outcome = WebTileRelay.outcome(reply.status, reply.bodyText(), envelope)) {
                    is WebTileRelayOutcome.Reply -> {
                        outcome.recordPath?.let { handoff(s, it, generation) }
                        return outcome.tileReply
                    }
                    WebTileRelayOutcome.SessionGone -> {
                        if (retried) {
                            close(s, WebTileClose.ENDED, notify = true)
                            return null
                        }
                        if (!validate(s, client, reopen = true)) return null
                        retried = true
                    }
                }
            }
        } catch (e: IOException) {
            // The journal may already have applied this call. Only a new call can reconnect.
            val discard = synchronized(lock) {
                if (s.client === client) s.client.also { s.client = null } else null
            }
            discard?.closeQuietly()
            log("tile read deferred (${e.javaClass.simpleName})")
            return temporary()
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    /** A dropped connection keeps its session id. Only explicit expiry permits a new one. */
    private fun validate(s: WebTileSession, client: PlHttpClient, reopen: Boolean): Boolean {
        synchronized(lock) {
            if (s.closed != null || current !== s) return false
            s.renewing = true
        }
        try {
            val verdict = try {
                checkSession(s, client, reopen)
            } catch (_: TileAccessRevoked) {
                WebTileIdleVerdict.CLOSE_SILENT
            } catch (e: IOException) {
                if (!reopen) throw e
                WebTileIdleVerdict.CLOSE_ENDED
            } catch (_: OpenFailed) {
                WebTileIdleVerdict.CLOSE_ENDED
            }
            when (verdict) {
                WebTileIdleVerdict.REOPEN -> return true
                WebTileIdleVerdict.CLOSE_SILENT -> close(s, WebTileClose.SILENT, notify = true)
                WebTileIdleVerdict.CLOSE_ENDED -> close(s, WebTileClose.ENDED, notify = true)
            }
            return false
        } finally {
            synchronized(lock) { s.renewing = false }
        }
    }

    private fun checkSession(s: WebTileSession, client: PlHttpClient, reopen: Boolean): WebTileIdleVerdict {
        val r = readSystemStatus(client)
        val status = parseTilesStatus(r.status, r.bodyText())
        val atOpen = synchronized(lock) {
            if (s.closed != null || current !== s) return WebTileIdleVerdict.CLOSE_SILENT
            // This read bypasses the pins poller. Revoke pending opens before doing any more IO.
            if (WebTileLockRule.revokes(s.request.revisionAtOpen, status)) {
                lockEpoch++
                revokingRead = null
                lastRevision = status.dashboardLockRevision
                return WebTileIdleVerdict.CLOSE_SILENT
            }
            s.descriptor?.manifestCid
        } ?: return WebTileIdleVerdict.CLOSE_SILENT
        if (!reopen) {
            if (status.availability == TilesAvailability.Unavailable) return WebTileIdleVerdict.CLOSE_SILENT
            if (status.availability == TilesAvailability.Unknown) throw IOException("status unavailable")
        }
        val descriptor = fetchDescriptor(client, s.request.tileId, recoveryCid = if (reopen) null else atOpen)
        val verdict = WebTileLockRule.idleVerdict(s.request.revisionAtOpen, status, atOpen, descriptor)
        if (!reopen || verdict != WebTileIdleVerdict.REOPEN) return verdict
        val (sid, cid, _) = openSession(client, s.request.tileId)
        val kept = synchronized(lock) {
            if (s.closed != null || current !== s || cid != atOpen) false else {
                s.sessionId = sid
                true
            }
        }
        if (kept) return WebTileIdleVerdict.REOPEN
        closeLater(s, sid)
        return if (isClosed(s)) WebTileIdleVerdict.CLOSE_SILENT else WebTileIdleVerdict.CLOSE_ENDED
    }

    // ---- lock signals ----

    /** Only the very same read published by checkNow may account for one transition.
     * A different status, a real lock or a pairing change always cancels the opening. */
    fun epochAfterRead(start: Long, fresh: TilesFresh?): Long? = synchronized(lock) {
        lockEpoch.takeIf { it == start || (it == start + 1 && fresh != null && fresh === revokingRead) }
    }

    /** Screen off, or the app's own lock: close the tile, and any open still in flight. */
    fun onLock() {
        val s = synchronized(lock) {
            lockEpoch++
            revokingRead = null
            current
        } ?: return
        close(s, WebTileClose.SILENT, notify = true)
    }

    /**
     * A status read. Only a later, successful one whose lock moved (or reads null, or tiles off) closes
     * the tile. `null` means the pairing changed (only that clears `fresh`), which closes it too.
     */
    fun onFresh(fresh: TilesFresh?) {
        val s = synchronized(lock) {
            if (fresh == null) {
                lockEpoch++
                revokingRead = null
                revisionKnown = false
                lastRevision = null
                policySeen = null
            } else if (fresh.status.availability != TilesAvailability.Unknown &&
                fresh.status.availability != TilesAvailability.Unavailable) {
                if (fresh.status.availability == TilesAvailability.Off ||
                    (revisionKnown && WebTileLockRule.revokes(lastRevision, fresh.status))) {
                    lockEpoch++
                    revokingRead = fresh
                }
                lastRevision = fresh.status.dashboardLockRevision
                revisionKnown = true
            }
            current
        } ?: return
        if (fresh == null) {
            close(s, WebTileClose.SILENT, notify = true)
            return
        }
        if (fresh.seq > s.request.statusSeq && WebTileLockRule.revokes(s.request.revisionAtOpen, fresh.status)) {
            close(s, WebTileClose.SILENT, notify = true)
            return
        }
        val expectedCid = synchronized(lock) {
            if (fresh.seq > s.request.statusSeq &&
                fresh.status.availability is TilesAvailability.On &&
                current === s &&
                s.closed == null &&
                s.ready &&
                !s.verifying &&
                !s.renewing
            ) {
                s.descriptor?.manifestCid?.also { s.verifying = true }
            } else {
                null
            }
        } ?: return
        verifyWorker.execute { verifyOpen(s, expectedCid) }
    }

    private fun verifyOpen(s: WebTileSession, expectedCid: String) {
        var client: PlHttpClient? = null
        try {
            val active = synchronized(lock) { current === s && s.closed == null && !s.renewing }
            if (!active) return
            client = connect(s.request.pairing, null)
            val proceed = synchronized(lock) {
                if (current === s && s.closed == null && !s.renewing) {
                    s.verifyClient = client
                    true
                } else {
                    false
                }
            }
            if (!proceed) return
            val reply = client.request(
                "GET",
                "/app/tiles/api/tiles/${s.request.tileId}/package",
                NO_CACHE,
                null,
                WebTileDescriptor.MAX_DESCRIPTOR_BYTES,
            )
            when (packageCheckVerdict(reply.status, reply.bodyText(), s.request.tileId, expectedCid)) {
                PackageCheckVerdict.KEEP -> {}
                PackageCheckVerdict.CLOSED -> close(s, WebTileClose.ENDED, notify = true) { current === s && !s.renewing }
                PackageCheckVerdict.REFUSED -> close(s, WebTileClose.SILENT, notify = true) { current === s && !s.renewing }
            }
        } catch (_: IOException) {
        } finally {
            synchronized(lock) {
                if (s.verifyClient === client) s.verifyClient = null
                s.verifying = false
            }
            client?.closeQuietly()
        }
    }

    /** Whether a session is open or opening, for registering the screen-off receiver. */
    fun active(): Boolean = synchronized(lock) { current != null }

    // ---- closing ----

    private fun close(
        s: WebTileSession,
        close: WebTileClose,
        notify: Boolean,
        failure: WebTileOpenFailure = WebTileOpenFailure.NOT_AVAILABLE,
        result: WebTileOpenResult = WebTileOpenResult.Unavailable(failure.reason),
        onlyIf: () -> Boolean = { true },
    ) {
        val (sink, wasCurrent, client, verifyClient, sid) = synchronized(lock) {
            if (s.closed != null || !onlyIf()) return
            s.closed = close
            byToken.remove(s.token)
            closedTokens[s.token] = close
            val was = current === s
            if (was) current = null
            lock.notifyAll()
            CloseState(
                s.sink.also { s.sink = null },
                was,
                s.client.also { s.client = null },
                s.verifyClient.also { s.verifyClient = null },
                s.sessionId,
            )
        }
        if (notify) runCatching { sink?.revoked(s.token, close) }
        s.cancelWatchdog?.invoke()
        deliver(s, result)
        client?.closeQuietly()
        verifyClient?.closeQuietly()
        if (wasCurrent) effects.setTileVisible(false)
        if (sid != null) closeLater(s, sid)
    }

    /** Best effort `POST …/close` on a fresh client; the journal's idle TTL ends the session anyway. */
    private fun closeLater(s: WebTileSession, sid: String) {
        worker.execute {
            try {
                val fresh = connect(s.request.pairing, null)
                try { closeJournalSession(fresh, sid) } finally { fresh.closeQuietly() }
            } catch (_: Exception) {
            }
        }
    }

    private data class CloseState(
        val sink: WebTileViewSink?,
        val wasCurrent: Boolean,
        val client: PlHttpClient?,
        val verifyClient: PlHttpClient?,
        val sid: String?,
    )

    private fun watchdog(s: WebTileSession) {
        val preMountClose = if (s.request.fromDashboard) WebTileClose.SILENT else WebTileClose.FAILED
        close(s, preMountClose, notify = true, failure = WebTileOpenFailure.BUSY) { !s.mounted }
    }

    private fun deliver(s: WebTileSession, r: WebTileOpenResult) {
        val cb = synchronized(lock) { s.result.also { s.result = null } }
        cb?.invoke(r)
    }

    /** Only from a visible tile: a record link relayed from the background never moves the sheet. */
    private fun handoff(s: WebTileSession, path: String, generation: Long) {
        synchronized(lock) {
            if (s.closed != null || !s.visible || s.hostGeneration != generation) return
            s.handedOff = true
            handoffToken = s.token
            s.handoffSlot = path to clock()
        }
        effects.startShellHandoff()
    }

    /** The shell takes the hand-off path, once, if it is fresh. */
    fun takeHandoff(): String? = synchronized(lock) {
        val s = current ?: return null
        val slot = s.handoffSlot
        s.handoffSlot = null
        slot?.takeIf { clock() - it.second in 0..HANDOFF_SLOT_MS }?.first
    }

    private fun closeJournalSession(client: PlHttpClient, sid: String) {
        runCatching { client.request("POST", WebTileRelay.closePath(sid), JSON, "{}".encodeToByteArray()) }
    }

    private fun PlHttpClient.closeQuietly() {
        runCatching { (this as? Closeable)?.close() }
    }

    companion object {
        const val MOUNT_TIMEOUT_MS = 15_000L
        const val OPEN_POLL_MS = 20_000L
        const val AWAY_GRACE_MS = 1_500L
        const val HANDOFF_SLOT_MS = 10_000L
        const val DEFAULT_IDLE_SECONDS = 60
        const val PIN_OFF_IDLE_SECONDS = 300
        const val OPEN_PATH = "/app/tiles/api/sessions/open"
        const val MANAGE_PATH = "/app/tiles/"
        private const val RESPONSE_HEAD_SLACK = 16 * 1024
        private val JSON = mapOf("Content-Type" to "application/json")
        private val NO_CACHE = mapOf("Cache-Control" to "no-cache")

        fun closeFor(failure: WebTileOpenFailure): WebTileClose = when (failure) {
            WebTileOpenFailure.JOURNAL_OFFLINE -> WebTileClose.OFFLINE
            WebTileOpenFailure.NOT_AVAILABLE -> WebTileClose.ENDED
            WebTileOpenFailure.SESSION_LIMIT -> WebTileClose.BUSY
            WebTileOpenFailure.BUSY, WebTileOpenFailure.PLATFORM_GATE -> WebTileClose.FAILED
        }

        internal fun packageCheckVerdict(
            status: Int,
            body: String,
            tileId: String,
            manifestCid: String,
        ): PackageCheckVerdict {
            if (status == 403) return PackageCheckVerdict.REFUSED
            if (status == 404 || status == 409) {
                val reason = WebTileRelay.reasonCode(body)
                if (status == 404 && reason == "tile_not_found") return PackageCheckVerdict.CLOSED
                if (status == 409 && reason == "invalid_state") return PackageCheckVerdict.CLOSED
                return PackageCheckVerdict.KEEP
            }
            if (status != 200) return PackageCheckVerdict.KEEP
            val obj = runCatching { parseJson(body) }.getOrNull() as? Map<*, *> ?: return PackageCheckVerdict.KEEP
            val foundId = obj["tile_id"] as? String ?: return PackageCheckVerdict.KEEP
            val foundCid = obj["manifest_cid"] as? String ?: return PackageCheckVerdict.KEEP
            if (foundId != tileId || foundCid.isEmpty()) return PackageCheckVerdict.KEEP
            return if (foundCid == manifestCid) PackageCheckVerdict.KEEP else PackageCheckVerdict.CLOSED
        }

        private val rng = SecureRandom()

        fun randomToken(): String {
            val b = ByteArray(16)
            rng.nextBytes(b)
            return b.joinToString("") { "%02x".format(it) }
        }
    }
}
