// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import app.solstone.core.i18n.phoneText
import app.solstone.core.pl.WebTileAction
import app.solstone.core.pl.WebTileClose
import app.solstone.core.pl.WebTileDescriptor
import app.solstone.core.pl.WebTileOpenPayload
import app.solstone.core.pl.WebTileViewStatus
import app.solstone.observer.formfactor.phone.tileOriginLine
import app.solstone.platform.tilehost.SolstoneTileActivity
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.platform.tilehost.TileHostException
import app.solstone.platform.tilehost.TilePackage
import app.solstone.platform.tilehost.TilePackageInput
import app.solstone.platform.tilehost.TileSessionClient
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The full-screen tile view, in the networkless `:tile` process. It shows one session (by token) or one
 * notice. Every journal call goes to the owner process over [WebTileRemote]; this process never opens a
 * socket.
 */
open class WebTileActivity : SolstoneTileActivity() {
    private val tokens = WebTileViewTokens()
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "solstone-tile-view").apply { isDaemon = true } }
    /** Input reports go on their own thread: the io thread may be inside a `TX_OPEN` wait. */
    private val inputIo = Executors.newSingleThreadExecutor { Thread(it, "solstone-tile-input").apply { isDaemon = true } }
    private var lastInputSent = 0L

    private var bound = false
    private var broker: IBinder? = null
    private var started = false
    private var remote: WebTileRemote? = null
    private var attachedToken: String? = null
    private var fromDashboard = false
    private var mounted = false
    private var payload: WebTileOpenPayload? = null
    private var pkg: TilePackage? = null
    private var client: RemoteTileClient? = null
    private var supersedeWait: Runnable? = null

    private lateinit var content: FrameLayout
    protected lateinit var spinner: ProgressBar
    protected lateinit var noticeView: TextView
    private var noticeWordStyle = 0
    protected lateinit var root: LinearLayout
    protected lateinit var bar: LinearLayout
    protected lateinit var back: ImageButton
    protected lateinit var titleView: TextView
    protected lateinit var originView: TextView
    protected lateinit var moreButton: ImageButton

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            broker = service
            val token = tokens.current
            if (token != null && attachedToken != token) attach(token)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            broker = null
            if (tokens.current != null) ownerGone()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (orphanSweepDone.compareAndSet(false, true)) runCatching { SolstoneTileHost.retireOrphanProfiles() }
        buildViews()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        started = true
        if (remote != null) sendVisible(true)
    }

    override fun onStop() {
        started = false
        hide()
        remote?.visible(false)
        super.onStop()
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        noteInput()
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        noteInput()
        return super.dispatchKeyEvent(event)
    }

    /** Wheel, trackpad and hover (TalkBack's touch exploration), which the page also counts. */
    override fun dispatchGenericMotionEvent(ev: MotionEvent): Boolean {
        noteInput()
        return super.dispatchGenericMotionEvent(ev)
    }

    /** Owner input restarts the session's idle close; at most one report a second. */
    private fun noteInput() {
        val r = remote ?: return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastInputSent < INPUT_REPORT_MS) return
        lastInputSent = now
        val generation = client?.generation ?: r.hostGeneration
        inputIo.execute { r.input(generation) }
    }

    override fun onDestroy() {
        tokens.clear()
        val r = remote
        if (isFinishing && r != null) {
            // Its own thread: the view's io thread may be waiting in TX_OPEN, which this answers.
            Thread({ r.close() }, "solstone-tile-close").start()
        }
        remote = null
        supersedeWait?.let(main::removeCallbacks)
        closeHost()
        runCatching { SolstoneTileHost.retireOrphanProfiles() }
        if (bound) runCatching { unbindService(connection) }
        io.shutdown()
        inputIo.shutdown()
        super.onDestroy()
    }

    // ---- intents and sessions ----

    private fun handleIntent(intent: Intent?) {
        val token = intent?.getStringExtra(EXTRA_TOKEN)
        val fromDashboardIntent = intent?.getBooleanExtra(EXTRA_FROM_DASHBOARD, false) ?: false
        val notice = WebTileNotice.decode(intent?.getStringExtra(EXTRA_NOTICE))
        when {
            token != null -> if (tokens.receive(token)) {
                fromDashboard = fromDashboardIntent
                mounted = false
                switchTo(token)
            }
            notice != null -> {
                fromDashboard = false
                mounted = false
                tokens.clear()
                remote?.let(::closeOffMain) // a notice displaces the session view: close it
                detach()
                showNotice(notice)
            }
            tokens.current == null && !noticeShowing() -> finish()
        }
    }

    private fun switchTo(token: String) {
        supersedeWait?.let(main::removeCallbacks)
        supersedeWait = null
        detach()
        showLoading()
        if (!bound) {
            bound = bindService(Intent(this, WebTileSessionService::class.java), connection, Context.BIND_AUTO_CREATE)
            if (!bound) return ownerGone()
        }
        if (broker != null) attach(token)
    }

    /** `TX_CLOSE` on its own thread: the io thread may be inside a `TX_OPEN` long-poll. */
    private fun closeOffMain(r: WebTileRemote) {
        Thread({ r.close() }, "solstone-tile-close").start()
    }

    private fun detach() {
        closeHost()
        remote = null
        attachedToken = null
        mounted = false
        payload = null
        pkg = null
    }

    private fun attach(token: String) {
        val b = broker ?: return
        attachedToken = token
        io.execute {
            when (val a = WebTileRemote.attach(b, token)) {
                is WebTileRemote.Companion.Attach.Refused -> main.post { onClosed(token, a.close) }
                is WebTileRemote.Companion.Attach.Attached -> openOn(token, a.remote)
            }
        }
    }

    /** On the io thread: the gate, `TX_OPEN` until it answers, the package from the owner's verified files. */
    private fun openOn(token: String, r: WebTileRemote) {
        val registered = tokens.registerSink(token) {
            r.setSink { t, close -> main.post { onClosed(t, close) } }
        }
        val generation = r.hostGeneration
        r.linkToDeath { close -> main.post { onClosed(token, close) } }
        main.post {
            if (isChangingConfigurations || (isDestroyed && !isFinishing)) return@post
            if (tokens.current != token || isFinishing) {
                closeOffMain(r) // displaced before it attached: nothing will show it
                return@post
            }
            remote = r
            // The attach always reports, started or not: that ends the session's visible-until-attached default.
            sendVisible(started)
        }
        if (!registered) return
        val gate = runCatching { SolstoneTileHost.checkProcessGate(this) }.getOrNull()
        val shortfall = gate?.shortfall() ?: if (gate == null) "other" else null
        if (shortfall != null) {
            val notice = when (shortfall) {
                "android" -> WebTileNotice.ANDROID
                "webview" -> WebTileNotice.WEBVIEW
                else -> WebTileNotice.FAILED
            }
            main.post {
                if (!attached(token, r) || !r.state.allows(generation)) return@post
                report(r, WebTileViewStatus.Refused(shortfall))
                if (fromDashboard && !mounted) ownerGone() else endWith(notice)
            }
            return
        }
        var answer = r.open()
        while (answer is WebTileRemote.Open.Pending && tokens.current == token && !isDestroyed) answer = r.open()
        when (answer) {
            is WebTileRemote.Open.Pending -> Unit
            is WebTileRemote.Open.Closed -> main.post { onClosed(token, answer.close) }
            is WebTileRemote.Open.Payload -> try {
                val p = WebTileOpenPayload.decode(answer.json) ?: throw TileHostException("payload", "unreadable")
                val built = buildPackage(r, p.descriptor)
                val acceptProxy = SolstoneTileHost.prepareProxy(checkNotNull(gate))
                main.post {
                    if (!attached(token, r) || !r.state.allows(generation)) return@post
                    acceptProxy()
                    if (r.state.allows(generation)) mount(token, r, p, built)
                }
            } catch (_: Exception) {
                main.post {
                    if (!attached(token, r) || !r.state.allows(generation)) return@post
                    report(r, WebTileViewStatus.Failed("verify"))
                    onClosed(token, if (fromDashboard && !mounted) WebTileClose.SILENT else WebTileClose.FAILED)
                }
            }
        }
    }

    // A recreated activity can attach to the same session while our open worker is finishing.
    private fun attached(token: String, r: WebTileRemote) =
        !isFinishing && !isDestroyed && !isChangingConfigurations &&
            tokens.current == token && attachedToken == token && remote === r

    private fun buildPackage(r: WebTileRemote, d: WebTileDescriptor): TilePackage {
        val bytesByCid = HashMap<String, ByteArray>()
        fun bytes(cid: String, cap: Int): ByteArray = bytesByCid.getOrPut(cid) {
            val fd = r.resource(cid) ?: throw TileHostException("resource", "missing")
            ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readCapped(cap) }
        }
        val manifest = bytes(d.manifestCid, WebTileDescriptor.MAX_MANIFEST_BYTES)
        val inputs = d.resources.map { res ->
            TilePackageInput(
                path = res.path,
                contentType = res.contentType,
                bytes = bytes(res.cid, WebTileDescriptor.MAX_RESOURCE_BYTES.toInt()),
                expectedCid = res.cid,
                extraCsp = res.csp,
            )
        }
        return TilePackage.fromVerifiedInputs(manifest, d.manifestCid, inputs)
    }

    private fun mount(token: String, r: WebTileRemote, p: WebTileOpenPayload, built: TilePackage) {
        if (tokens.current != token || isDestroyed) return
        payload = p
        pkg = built
        protectRecents(p.protect)
        titleView.text = barText(p.descriptor.name)
        val origin = p.descriptor.origin?.let(::tileOriginLine)
        originView.text = origin?.let(::barText) ?: ""
        originView.visibility = if (origin == null) View.GONE else View.VISIBLE
        if (buildHost(r, p, built)) {
            mounted = true
            report(r, WebTileViewStatus.Mounted)
        } else {
            mountFailed(token, r)
        }
    }

    private fun mountFailed(token: String, r: WebTileRemote) {
        val reason = r.state.terminal
        if (reason == null) report(r, WebTileViewStatus.Failed("mount"))
        val fallback = if (fromDashboard && !mounted) WebTileClose.SILENT else WebTileClose.FAILED
        onClosed(token, reason ?: fallback)
    }

    private fun buildHost(r: WebTileRemote, p: WebTileOpenPayload, built: TilePackage): Boolean = try {
        closeHost()
        // Every opening retries removing earlier tiles' profiles: a deletion Chromium deferred is retried.
        runCatching { SolstoneTileHost.retireOrphanProfiles() }
        check(r.state.allows(r.hostGeneration))
        val c = RemoteTileClient(r, p.readyJson)
        client = c
        val opened = SolstoneTileHost.open(
            this, built, c,
            onOwnerInput = { main.post { if (client === c) noteInput() } },
            onRendererGone = ::onRendererGone,
            onPageDrawn = { main.post { if (client === c) pageDrawn() } },
        )
        if (!c.isAuthorized()) {
            opened.close()
            throw IllegalStateException("tile session closed")
        }
        mountHost(opened)
        noticeView.visibility = View.GONE
        pageMounted()
        moreButton.isEnabled = true
        moreButton.visibility = View.VISIBLE
        true
    } catch (_: Exception) {
        closeHost()
        false
    }

    /** The page is in place and starts to load. */
    protected open fun pageMounted() {
        spinner.visibility = View.GONE
    }

    /** The page has drawn. */
    protected open fun pageDrawn() = Unit

    private fun report(r: WebTileRemote, status: WebTileViewStatus) {
        val generation = r.hostGeneration
        io.execute { r.status(status, generation) }
    }

    private fun onRendererGone(failed: SolstoneTileHost) {
        val r = remote ?: return
        // The menu disables itself while retiring this host for a reload.
        if (isDestroyed || isFinishing || !moreButton.isEnabled || client?.isAuthorized() != true) return
        tokens.rendererGone(failed, host) {
            report(r, WebTileViewStatus.Failed("renderer"))
            endWith(WebTileNotice.FAILED)
        }
    }

    /** `TX_VISIBLE` for the attached token: reveal on `open`, otherwise act on how the session closed. */
    private fun sendVisible(visible: Boolean) {
        val r = remote ?: return
        val token = attachedToken ?: return
        val closed = r.visible(visible)
        if (!visible) return
        val reason = closed ?: r.state.terminal
        if (reason == null) reveal() else onClosed(token, reason)
    }

    /** A push, an answer or a refusal: acts only for the newest token. */
    private fun onClosed(token: String, close: WebTileClose) {
        if (!tokens.shouldEnd(token) || isDestroyed) return
        if (close == WebTileClose.SUPERSEDED) {
            // The next intent may already be in flight or may have been canceled by a lock.
            hide()
            detach()
            showLoading()
            if (supersedeWait == null) {
                val wait = Runnable { if (tokens.current == token) finish() }
                supersedeWait = wait
                main.postDelayed(wait, SUPERSEDE_WAIT_MS)
            }
            return
        }
        val notice = WebTileNotice.of(close) ?: return ownerGone()
        endWith(notice)
    }

    private fun endWith(notice: WebTileNotice) {
        tokens.clear()
        detach()
        showNotice(notice)
    }

    private fun ownerGone() {
        hide()
        tokens.clear()
        detach()
        showLoading()
        finish()
    }

    private fun closeHost() {
        host?.close()
        host = null
        client?.close()
        client = null
        if (::content.isInitialized) rootContainer.removeAllViews()
    }

    // ---- views ----

    private fun buildViews() {
        val dp = resources.displayMetrics.density
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (56 * dp).toInt()
        }
        back = ImageButton(this).apply {
            setImageResource(R.drawable.web_tile_back)
            background = selectableBorderless()
            contentDescription = phoneText("android.webtile.bar.back")
            setOnClickListener { finish() }
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        originView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        titles.addView(titleView)
        titles.addView(originView)
        moreButton = ImageButton(this).apply {
            setImageResource(R.drawable.web_tile_more)
            background = selectableBorderless()
            contentDescription = phoneText("android.webtile.bar.more")
            visibility = View.GONE
            setOnClickListener { showMenu(it) }
        }
        val touch = (48 * dp).toInt()
        bar.addView(back, LinearLayout.LayoutParams(touch, touch))
        bar.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(moreButton, LinearLayout.LayoutParams(touch, touch))

        content = FrameLayout(this)
        spinner = ProgressBar(this)
        noticeView = TextView(this).apply {
            if (android.os.Build.VERSION.SDK_INT >= 33) noticeWordStyle = lineBreakWordStyle
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            val pad = (32 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }
        // The base activity made its container the content view; it moves under the native bar.
        (rootContainer.parent as? ViewGroup)?.removeView(rootContainer)
        content.addView(rootContainer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(spinner, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        content.addView(noticeView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        // Android 15 draws the status icons directly over the activity's themed background.
        if (Build.VERSION.SDK_INT >= 35) {
            WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars =
                resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
    }

    private fun selectableBorderless() = TypedValue().let { tv ->
        theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)
        getDrawable(tv.resourceId)
    }

    private fun showMenu(anchor: View) {
        val r = remote ?: return
        val generation = client?.generation ?: return
        PopupMenu(this, anchor).apply {
            menu.add(0, MENU_RELOAD, 0, phoneText("android.webtile.menu.reload"))
            menu.add(0, MENU_MANAGE, 1, phoneText("android.webtile.menu.manage"))
            menu.add(0, MENU_UNPIN, 2, phoneText("android.webtile.menu.unpin"))
            setOnMenuItemClickListener { item ->
                if (remote !== r || client?.generation != generation) return@setOnMenuItemClickListener true
                when (item.itemId) {
                    MENU_RELOAD -> reload(r)
                    MENU_MANAGE -> Thread({ r.action(WebTileAction.MANAGE, generation) }, "solstone-tile-action").start()
                    MENU_UNPIN -> Thread({ r.action(WebTileAction.UNPIN, generation) }, "solstone-tile-action").start()
                }
                true
            }
        }.show()
    }

    /** Rebuilds the host from the package this view already verified; the journal session stays. */
    private fun reload(r: WebTileRemote) {
        val p = payload ?: return
        val built = pkg ?: return
        val token = attachedToken ?: return
        if (!attached(token, r) || !moreButton.isEnabled) return
        moreButton.isEnabled = false
        client?.close()
        io.execute {
            val advanced = r.reload()
            val generation = r.hostGeneration
            main.post {
                if (!attached(token, r)) return@post
                moreButton.isEnabled = true
                if (!advanced || !r.state.allows(generation) || !buildHost(r, p, built)) {
                    mountFailed(token, r)
                }
            }
        }
    }

    protected open fun showLoading() {
        titleView.text = ""
        originView.visibility = View.GONE
        moreButton.visibility = View.GONE
        noticeView.visibility = View.GONE
        spinner.visibility = View.VISIBLE
    }

    internal open fun showNotice(notice: WebTileNotice) {
        titleView.text = ""
        originView.visibility = View.GONE
        moreButton.visibility = View.GONE
        spinner.visibility = View.GONE
        if (android.os.Build.VERSION.SDK_INT >= 33) noticeView.lineBreakWordStyle = noticeWordStyle
        noticeView.textLocales = resources.configuration.locales
        noticeView.keepKoreanWords()
        noticeView.text = phoneText(
            when (notice) {
                WebTileNotice.OFFLINE -> "android.webtile.notice.offline"
                WebTileNotice.FAILED -> "android.webtile.notice.failed"
                WebTileNotice.ENDED -> "android.webtile.notice.closed"
                WebTileNotice.BUSY -> "android.webtile.notice.busy"
                WebTileNotice.ANDROID -> "android.webtile.notice.android"
                WebTileNotice.WEBVIEW -> "android.webtile.notice.webview"
            },
        )
        noticeView.visibility = View.VISIBLE
        content.visibility = View.VISIBLE
    }

    private fun noticeShowing(): Boolean = ::noticeView.isInitialized && noticeView.visibility == View.VISIBLE

    /** Stopped, the live view shows nothing until the owner answers that the session is still open. */
    private fun hide() {
        if (tokens.current != null) content.visibility = View.INVISIBLE
    }

    private fun reveal() {
        content.visibility = View.VISIBLE
    }

    private fun protectRecents(protect: Boolean) {
        if (!protect) return
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        else window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    companion object {
        const val EXTRA_TOKEN = "app.solstone.phone.webtile.TOKEN"
        const val EXTRA_NOTICE = "app.solstone.phone.webtile.NOTICE"
        const val EXTRA_FROM_DASHBOARD = "app.solstone.phone.webtile.FROM_DASHBOARD"
        private const val SUPERSEDE_WAIT_MS = 5_000L
        private const val MENU_RELOAD = 1
        private const val MENU_MANAGE = 2
        private const val MENU_UNPIN = 3
        private val orphanSweepDone = AtomicBoolean(false)
        private const val INPUT_REPORT_MS = 1_000L

        /** The tile's own text in the native bar, without bidi and other format characters that could disguise it. */
        internal fun barText(raw: String): String =
            raw.filterNot { Character.getType(it) == Character.FORMAT.toInt() }
    }
}

/** At most [cap] bytes, or a refusal: the owner already checked the size and the CID. */
private fun InputStream.readCapped(cap: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = read(buf)
        if (n < 0) break
        if (out.size() + n > cap) throw TileHostException("resource_too_large", "over cap")
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/** The tile host's session, over the owner channel. Reads relay; there are no tile preferences in stage 1. */
private class RemoteTileClient(private val remote: WebTileRemote, private val readyJson: String) : TileSessionClient {
    val generation = remote.hostGeneration
    @Volatile private var closed = false
    @Volatile private var push: ((String) -> Unit)? = null
    private val readySent = AtomicBoolean(false)

    override fun isAuthorized(): Boolean = !closed && remote.state.allows(generation)

    override fun read(requestJson: String): Result<String> {
        if (!isAuthorized()) return Result.failure(TileHostException("closed", "closed"))
        return remote.read(requestJson, generation)?.let { Result.success(it) } ?: Result.failure(TileHostException("closed", "closed"))
    }

    override fun prefGet(key: String): Result<String?> = Result.failure(TileHostException("unavailable", "no preferences"))

    override fun prefPut(key: String, value: String): Result<Unit> = Result.failure(TileHostException("unavailable", "no preferences"))

    /** The tile is listening: the journal's `ready` is its first data push. */
    override fun notifyReady() {
        if (!isAuthorized() || !readySent.compareAndSet(false, true)) return
        if (readyJson.trimStart().startsWith("{")) push?.invoke(readyJson)
    }

    override fun registerPushCallback(cb: (String) -> Unit) {
        push = cb
    }

    override fun close() {
        closed = true
        push = null
    }
}
