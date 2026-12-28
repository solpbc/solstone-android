// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone
import app.solstone.platform.audio.GlowMicrophone

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.*
import android.graphics.Color
import android.media.AudioManager
import android.os.*
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.annotation.RequiresApi
import app.solstone.core.observer.GlowCapture
import app.solstone.core.pl.toJson
import app.solstone.core.sources.CaptureExclusion
import java.io.Closeable
import java.time.OffsetDateTime
import java.time.ZoneId
import kotlin.math.min
import kotlin.math.roundToInt

internal data class GlowEdgeBands(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

internal fun computeGlowEdgeBands(
    width: Float,
    height: Float,
    minEdgePx: Float,
    maxEdgePx: Float,
    minCenterPx: Float,
    insetLeft: Float = 0f,
    insetTop: Float = 0f,
    insetRight: Float = 0f,
    insetBottom: Float = 0f,
): GlowEdgeBands {
    val safeW = width.coerceAtLeast(0f)
    val safeH = height.coerceAtLeast(0f)
    val il = insetLeft.coerceAtLeast(0f)
    val it = insetTop.coerceAtLeast(0f)
    val ir = insetRight.coerceAtLeast(0f)
    val ib = insetBottom.coerceAtLeast(0f)
    val baseEdge = (min(safeW, safeH) * 0.16f).coerceIn(minEdgePx, maxEdgePx)
    val horizEdge = min(baseEdge, ((safeW - il - ir - minCenterPx) * 0.5f).coerceAtLeast(0f))
    val vertEdge = min(baseEdge, ((safeH - it - ib - minCenterPx) * 0.5f).coerceAtLeast(0f))
    return GlowEdgeBands(
        left = il + horizEdge,
        top = it + vertEdge,
        right = ir + horizEdge,
        bottom = ib + vertEdge,
    )
}

internal fun isGlowEdgeTap(
    x: Float,
    y: Float,
    width: Float,
    height: Float,
    bands: GlowEdgeBands,
): Boolean {
    if (width <= 0f || height <= 0f) return false
    val horiz = bands.left + bands.right < width && (x < bands.left || x > width - bands.right)
    val vert = bands.top + bands.bottom < height && (y < bands.top || y > height - bands.bottom)
    return horiz || vert
}

@RequiresApi(30)
class GlowActivity : Activity(), ServiceConnection {
    private val runtime by lazy { (application as PhoneApplication).glow }
    private val main = Handler(Looper.getMainLooper())
    private val density get() = resources.displayMetrics.density
    private lateinit var root: FrameLayout
    private lateinit var surface: SurfaceView
    private lateinit var editor: EditText
    private var camera: GlowCamera? = null
    private var mic: GlowMicrophone? = null
    private var capture: GlowCapture? = null
    internal val activeForTest: Boolean get() = live()
    internal val permissionStepDoneForTest: Boolean get() = permitted
    private var generation = -1L
    private var started = 0L
    private var lease: Closeable? = null
    private var binding = false
    private var ended = false
    private var mounted = false
    private var visible = false
    private var changing = false
    private var stopped = false
    private var released = true
    private var closing: GlowCapture? = null
    private var requesting = false
    private var pausedWhileRequesting = false
    private var awaitingFocusUntilElapsedMs = 0L
    private var pendingVoiceAfterPermission = false
    private var initialTyping = false
    private var permitted = false
    private var top = false
    private var remote: Messenger? = null
    private var typing = false
    private var micReason = ""
    private val notices by lazy {
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            root.addView(this, FrameLayout.LayoutParams(-2, -2, Gravity.TOP).apply {
                topMargin = dp(48)
                rightMargin = (root.width * .32f).toInt().coerceIn(dp(136), dp(220)) + dp(24)
                leftMargin = dp(12)
            })
        }
    }
    private fun elapsedNs() = if (started == 0L) 0L else SystemClock.elapsedRealtimeNanos() - started
    private fun elapsed() = elapsedNs() / 1_000_000
    private fun authorized() = runtime.ready.value && generation == runtime.delivery.generation()
    private fun interrupted() = getSystemService(AudioManager::class.java).mode in listOf(
        AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL, AudioManager.MODE_IN_COMMUNICATION,
    )
    private fun live() = visible && capture != null && !ended && top && authorized() &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private val lock = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) { end() }
    }
    private val receiver = Messenger(Handler(Looper.getMainLooper()) { message ->
        if (!ended && message.sendingUid == Process.myUid()) {
            when (message.what) {
                VISIBLE -> {
                    val pkg = message.data.getParcelable<SurfaceControlViewHost.SurfacePackage>("surface")
                    if (pkg == null) end(true)
                    else if (capture != null) pkg.release()
                    else activate(pkg)
                }
                END -> end(true)
            }
        }
        true
    })

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.GLOW || AgeSignalGate.closed() || savedInstanceState != null || !runtime.ready.value) {
            finish()
            return
        }
        initialTyping = intent?.getBooleanExtra(GLOW_EXTRA_START_TYPING, false) == true
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.setDecorFitsSystemWindows(false)
        root = FrameLayout(this)
        root.setBackgroundColor(Color.TRANSPARENT)
        surface = SurfaceView(this).apply {
            setSecure(true)
            holder.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        root.addView(surface)
        setContentView(root)
        registerReceiver(lock, IntentFilter(Intent.ACTION_SCREEN_OFF))
        surface.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { mount() }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (mounted) send(RESIZE) else mount()
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) { if (mounted) end() }
        })
        val prefs = runtime.preferences
        val legacyRequested = prefs.getBoolean(GLOW_PREF_LEGACY_REQUESTED, false)
        val wanted = decideInitialGlowPermissions(
            initialTyping = initialTyping,
            micGranted = granted(Manifest.permission.RECORD_AUDIO),
            micRequested = legacyRequested || prefs.getBoolean(GLOW_PREF_REQUESTED_MIC, false),
            cameraGranted = granted(Manifest.permission.CAMERA),
            cameraRequested = legacyRequested || prefs.getBoolean(GLOW_PREF_REQUESTED_CAMERA, false),
        )
        // Not asking leaves glow as a denial does, and it can ask the next time it opens.
        val permissions = if (wanted.isNotEmpty() && mayAskFor(wanted)) wanted else emptyList()
        if (permissions.isNotEmpty()) {
            requesting = true
            pausedWhileRequesting = false
            val flags = glowPermissionFlagsToWrite(permissions)
            prefs.edit().apply {
                if (flags.writeMicRequested) putBoolean(GLOW_PREF_REQUESTED_MIC, true)
                if (flags.writeCameraRequested) putBoolean(GLOW_PREF_REQUESTED_CAMERA, true)
            }.apply()
            requestPermissions(permissions.toTypedArray(), REQ_INITIAL_PERMISSIONS)
        } else permitted = true
    }

    private fun mayAskFor(permissions: List<String>) = (application as PhoneApplication).glowMayAskFor(permissions)

    private fun permissionDialogInFlight(): Boolean =
        requesting || isPermissionFocusWaitActive(awaitingFocusUntilElapsedMs, SystemClock.elapsedRealtime())

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        requesting = false
        pausedWhileRequesting = false
        when (requestCode) {
            REQ_INITIAL_PERMISSIONS -> {
                permitted = true
                prepare()
            }
            REQ_VOICE_PERMISSION -> {
                awaitingFocusUntilElapsedMs = SystemClock.elapsedRealtime() + AWAITING_PERMISSION_FOCUS_TIMEOUT_MS
                resumePendingVoiceIfReady()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Android finishes onCreate -> onStart -> onResume before the initial permission dialog
        // pauses this activity. Only treat a still-active request as abandoned after onPause ran.
        if (shouldClearAbandonedPermissionRequest(requesting, pausedWhileRequesting)) {
            requesting = false
            pausedWhileRequesting = false
            awaitingFocusUntilElapsedMs = 0L
            pendingVoiceAfterPermission = false
            if (!permitted) {
                permitted = true
                prepare()
            }
        }
    }

    private fun resumePendingVoiceIfReady() {
        if (!live()) return
        awaitingFocusUntilElapsedMs = 0L
        if (pendingVoiceAfterPermission) {
            pendingVoiceAfterPermission = false
            voice()
        }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        top = isTopResumedActivity
        if (top) {
            prepare()
            resumePendingVoiceIfReady()
        } else if (!permissionDialogInFlight() && binding) end()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            prepare()
            resumePendingVoiceIfReady()
        } else if (!permissionDialogInFlight() && capture != null) end()
    }

    private fun prepare() {
        if (!permitted || !top || !hasWindowFocus() || binding || ended || isFinishing) return
        if (getSystemService(KeyguardManager::class.java).isKeyguardLocked) { end(); return }
        binding = bindService(Intent(this, GlowSceneService::class.java), this, BIND_AUTO_CREATE)
        if (!binding) end(true)
        main.postDelayed({ if (!ended && capture == null) end(true) }, 15000)
    }

    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
        if (ended) return
        remote = Messenger(binder)
        mount()
    }
    override fun onServiceDisconnected(name: ComponentName) = end(true)
    override fun onBindingDied(name: ComponentName) = end(true)
    override fun onNullBinding(name: ComponentName) = end(true)

    private fun mount() {
        if (mounted || ended || remote == null || surface.width == 0 || !surface.holder.surface.isValid) return
        val token = surface.hostToken ?: return
        generation = runtime.delivery.generation()
        mounted = true
        runtime.io.execute {
            val reserved = CaptureExclusion.phone.reserve(5000)
            val bundle = runtime.delivery.load()
            main.post {
                if (ended || !top || reserved == null || bundle == null || !authorized() || interrupted()) {
                    reserved?.close()
                    end(true)
                    return@post
                }
                lease = reserved
                runtime.revoke = { if (!authorized()) end() }
                val name = runtime.preferences.getString("scene", "stars") ?: "stars"
                send(MOUNT, Bundle().apply {
                    putBinder("token", token)
                    putInt("display", surface.display.displayId)
                    putString("name", name)
                    putByteArray("scene", if (name == "garden") bundle.garden else bundle.stars)
                    putStringArrayList("words", ArrayList(bundle.words))
                })
            }
        }
    }

    private fun send(what: Int, args: Bundle = Bundle()) {
        val peer = remote ?: return
        runCatching {
            peer.send(Message.obtain(null, what, surface.width, surface.height).apply {
                data = args
                replyTo = receiver
            })
        }.onFailure { end(true) }
    }

    private fun signal(type: String, vararg values: Pair<String, Any>) {
        if (!live()) return
        send(SIGNAL, Bundle().apply { putString("signal", toJson(mapOf("type" to "glow.$type", *values))) })
    }

    private fun activate(pkg: SurfaceControlViewHost.SurfacePackage) {
        if (ended || !top || !hasWindowFocus() || !authorized() || interrupted() ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked) { pkg.release(); end(); return }
        try {
            val current = GlowCapture.open(runtime.root, OffsetDateTime.now())
            capture = current
            runtime.screens.begin(current.id, System.currentTimeMillis(), Process.myPid(), ZoneId.systemDefault())
            installControls()
            root.viewTreeObserver.registerFrameCommitCallback {
                main.post {
                    if (ended) return@post
                    started = SystemClock.elapsedRealtimeNanos()
                    visible = true
                    if (!live() || interrupted()) { end(); return@post }
                    camera = GlowCamera(this, runtime, current, ::elapsed, ::live, ::showNotice, ::cameraChanged).also {
                        root.addView(it)
                        it.start()
                    }
                    if (initialTyping) type() else voice()
                    main.postDelayed(tick, 250)
                }
            }
            surface.setChildSurfacePackage(pkg)
            root.invalidate()
        } catch (_: Exception) { end(true) }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (ended) return
            val keepAlive = shouldTickKeepGlowAlive(
                visible = visible,
                hasCapture = capture != null,
                ended = ended,
                top = top,
                authorized = authorized(),
                keyguardLocked = getSystemService(KeyguardManager::class.java).isKeyguardLocked,
                interrupted = interrupted(),
                permissionDialogInFlight = permissionDialogInFlight(),
            )
            if (!keepAlive) { end(); return }
            val current = capture ?: return
            val at = elapsed()
            runtime.io.execute {
                runCatching { current.checkpoint(at) }.onFailure { main.post { failSave() } }
            }
            main.postDelayed(this, 250)
        }
    }

    private fun dismissNotice(input: String) {
        notices.findViewWithTag<TextView>(input)?.let(notices::removeView)
    }

    private fun cameraChanged() {
        dismissNotice("camera")
        // Update in place. Keep the Settings action and the original dismissal deadline.
        notices.findViewWithTag<TextView>("mic")?.let { it.text = noticeText(micNoticeKey(micReason)) }
    }

    private fun noticeText(key: String) = if (key.contains("denied")) {
        "${glowText(key)}   ${glowText("settings.open.os.settings")}"
    } else glowText(key)

    private fun showNotice(key: String) {
        val input = if (key.startsWith("state.camera")) "camera" else "mic"
        dismissNotice(input)
        val view = TextView(this).apply {
            keepKoreanWords()
            tag = input
            text = noticeText(key)
            setTextColor(Color.WHITE)
            setBackgroundColor(0xdd262629.toInt())
            setPadding(dp(18), dp(12), dp(18), dp(12))
            if (key.contains("denied")) {
                setOnClickListener { openGlowPermissionSettings(leave = ::end) }
            }
        }
        notices.addView(view)
        view.postDelayed({ notices.removeView(view) }, if (input == "camera") 4000 else 6000)
    }

    private fun dp(value: Int) = (value * density).roundToInt()

    private fun installControls() {
        val touch = View(this)
        val gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val insets = root.rootWindowInsets?.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime(),
                )
                val w = root.width.toFloat()
                val h = root.height.toFloat()
                val bands = computeGlowEdgeBands(
                    width = w,
                    height = h,
                    minEdgePx = dp(52).toFloat(),
                    maxEdgePx = dp(116).toFloat(),
                    minCenterPx = dp(120).toFloat(),
                    insetLeft = (insets?.left ?: 0).toFloat(),
                    insetTop = (insets?.top ?: 0).toFloat(),
                    insetRight = (insets?.right ?: 0).toFloat(),
                    insetBottom = (insets?.bottom ?: 0).toFloat(),
                )
                if (isGlowEdgeTap(e.x, e.y, w, h, bands)) voice() else type(e.y)
                return true
            }
            override fun onScroll(start: MotionEvent?, e: MotionEvent, dx: Float, dy: Float): Boolean {
                if (start != null && start.y - e.y >= dp(88)) return onFling(start, e, 0f, 0f)
                return true
            }
            override fun onFling(first: MotionEvent?, last: MotionEvent, vx: Float, vy: Float): Boolean {
                val start = first ?: return false
                val inset = root.rootWindowInsets?.getInsets(WindowInsets.Type.mandatorySystemGestures() or WindowInsets.Type.navigationBars())?.bottom ?: 0
                if (start.y > root.height / 2 && start.y < root.height - inset &&
                    (start.y - last.y >= dp(88) || vy <= -dp(420))) end()
                return true
            }
        })
        touch.setOnTouchListener { _, event ->
            pointer(event, true)
            gestures.onTouchEvent(event)
        }
        touch.setOnHoverListener { _, event -> pointer(event, false); true }
        touch.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        touch.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                fun action(id: Int, name: String) = info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, glowText(name)))
                action(0x01010001, "close.a11y")
                action(0x01010002, if (typing) "mode.voice.a11y" else "mode.type.a11y")
                action(0x01010003, if (camera?.active() == true) "camera.close.a11y" else "camera.reopen.a11y")
            }
            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                when (action) {
                    0x01010001 -> end()
                    0x01010002 -> if (typing) voice() else type()
                    0x01010003 -> camera?.let { if (it.active()) it.off() else it.toggle(0f) }
                    else -> return super.performAccessibilityAction(host, action, args)
                }
                return true
            }
        }
        root.addView(touch)
        editor = EditText(this).apply {
            keepKoreanWords()
            isSaveEnabled = false
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
            imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setBackgroundColor(Color.TRANSPARENT)
            setTextColor(Color.WHITE)
            textSize = 21f
            maxLines = 7
            visibility = View.GONE
            contentDescription = glowText("editor.placeholder.a11y")
            filters = arrayOf(android.text.InputFilter { source, start, end, dest, from, to ->
                if (!typing || !live()) return@InputFilter dest.subSequence(from, to)
                val next = dest.substring(0, from) + source.subSequence(start, end) + dest.substring(to)
                try {
                    capture!!.edit(next, elapsed())
                    null
                } catch (_: Exception) {
                    main.post { failSave() }
                    dest.subSequence(from, to)
                }
            })
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(value: Editable?) {
                    if (!typing || !live()) return
                    notices.removeAllViews()
                    post { if (typing) caret() }
                }
            })
        }
        root.addView(editor, FrameLayout.LayoutParams(-1, -2).apply { leftMargin = dp(54); rightMargin = dp(54) })
    }

    private fun pointer(e: MotionEvent, touch: Boolean) {
        signal("pointer", "x" to e.x / density, "y" to e.y / density, "isTouch" to touch,
            "tap" to (e.actionMasked == MotionEvent.ACTION_DOWN),
            "active" to (e.actionMasked !in listOf(MotionEvent.ACTION_UP, MotionEvent.ACTION_HOVER_EXIT, MotionEvent.ACTION_CANCEL)))
    }

    private fun caret() {
        val layout = editor.layout ?: return
        val index = editor.selectionStart.coerceAtLeast(0)
        val x = editor.x + editor.paddingLeft + layout.getPrimaryHorizontal(index)
        val y = editor.y + editor.paddingTop + layout.getLineBottom(layout.getLineForOffset(index)) - editor.scrollY
        signal("typing", "event" to "key", "caret" to mapOf("valid" to true, "x" to x/density, "y" to y/density),
            "zone" to mapOf("left" to editor.x/density, "right" to editor.right/density,
                "top" to editor.y/density, "bottom" to (editor.y + editor.height)/density, "hasText" to true))
    }

    private fun type(y: Float = root.height * .3f) {
        if (!live() || changing) return
        pendingVoiceAfterPermission = false
        val old = mic
        if (old != null) {
            changing = true
            old.fence()
            mic = null
            runtime.io.execute {
                val complete = runCatching { old.close() }.isSuccess
                main.post {
                    changing = false
                    if (complete) type(y) else failSave()
                }
            }
            return
        }
        if (!typing) {
            try { capture?.typing(elapsed()) } catch (_: Exception) { failSave(); return }
            typing = true
            androidx.core.view.WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = false
            signal("state", "mode" to "typing", "reducedMotion" to !android.animation.ValueAnimator.areAnimatorsEnabled())
        }
        editor.visibility = View.VISIBLE
        editor.y = y.coerceIn(dp(60).toFloat(), maxOf(dp(60).toFloat(), root.height * .48f))
        editor.requestFocus()
        editor.post { if (typing && live()) getSystemService(InputMethodManager::class.java).showSoftInput(editor, 0) }
    }

    private fun voice() {
        if (!live() || changing || mic != null || permissionDialogInFlight()) return
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            val prefs = runtime.preferences
            val micRequested = prefs.getBoolean(GLOW_PREF_LEGACY_REQUESTED, false) ||
                prefs.getBoolean(GLOW_PREF_REQUESTED_MIC, false)
            if (!micRequested && mayAskFor(listOf(Manifest.permission.RECORD_AUDIO))) {
                requesting = true
                pausedWhileRequesting = false
                pendingVoiceAfterPermission = true
                prefs.edit().putBoolean(GLOW_PREF_REQUESTED_MIC, true).apply()
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_VOICE_PERMISSION)
                return
            }
            lostMic("denied")
            return
        }
        if (typing) {
            try { capture?.voice(elapsed()) } catch (_: Exception) { failSave(); return }
            typing = false
            editor.visibility = View.GONE
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(editor.windowToken, 0)
        }
        val audio = GlowMicrophone(this, checkNotNull(capture), ::elapsedNs, runtime.preferences.getFloat("gain", 3f),
            runtime.preferences.getString("mic", "") ?: "",
            { signal("voice", "level" to it) }, ::failSave, ::authorized, ::lostMic)
        val reason = if (granted(Manifest.permission.RECORD_AUDIO)) audio.start() else "denied"
        if (reason == null) {
            dismissNotice("mic")
            androidx.core.view.WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars = true
            mic = audio
            signal("state", "mode" to "voice", "reducedMotion" to !android.animation.ValueAnimator.areAnimatorsEnabled())
        } else lostMic(reason)
    }

    private fun lostMic(reason: String) {
        if (!live()) return
        type()
        micReason = reason
        showNotice(micNoticeKey(reason))
    }

    private fun micNoticeKey(reason: String) = when {
        reason == "lost" -> "state.mic.lost"
        reason == "unavailable" && camera?.active() != true -> "state.mic.unavailable.alone"
        reason != "denied" -> "state.mic.$reason" + if (camera?.active() == true) ".mobile" else ""
        camera?.active() == true -> "state.mic.denied.mobile"
        !granted(Manifest.permission.CAMERA) -> "state.both.denied"
        else -> "state.mic.denied.desktop"
    }

    private fun failSave() { runtime.failed.value = true; end() }

    private fun end(failed: Boolean = false) {
        if (ended) return
        ended = true
        if (failed) runtime.openFailed.value = true
        val old = mic
        old?.fence()
        val at = elapsed()
        main.removeCallbacks(tick)
        if (::root.isInitialized) {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(root.windowToken, 0)
            root.visibility = View.INVISIBLE
            surface.visibility = View.GONE
        }
        if (lease != null) runtime.revoke = null
        mic = null
        camera?.close()
        camera = null
        send(END)
        remote = null
        if (binding) unbindService(this)
        binding = false
        val current = capture
        closing = current
        released = false
        runtime.io.execute {
            val ok = runCatching { old?.close() }.isSuccess
            main.post {
                if (!ok) runtime.failed.value = true
                released = true
                resumeOrdinary()
            }
            if (current != null) {
                try {
                    current.finish(at)
                    current.seal()
                    runtime.reconnected()
                } catch (_: Exception) { runtime.failed.value = true }
            }
        }
        finish()
    }

    private fun resumeOrdinary() {
        if (!stopped || !released) return
        val held = lease ?: return
        lease = null
        val current = closing
        val hidden = System.currentTimeMillis()
        if (current != null) runtime.io.execute {
            runCatching { runtime.screens.close(current.id, hidden) }.onFailure { runtime.failed.value = true }
        }
        held.close()
    }

    override fun onPause() {
        if (requesting) pausedWhileRequesting = true
        if (!permissionDialogInFlight() && binding) end()
        super.onPause()
    }
    override fun onStop() {
        awaitingFocusUntilElapsedMs = 0L
        // A runtime permission dialog is translucent and only fires onPause; onStop means the
        // owner left the app or locked the screen, so never leave an active capture running.
        if (::root.isInitialized && (capture != null || !requesting)) end()
        super.onStop()
        if (ended) { stopped = true; resumeOrdinary() }
    }
    override fun onDestroy() {
        if (::root.isInitialized) unregisterReceiver(lock)
        if (::root.isInitialized) end()
        stopped = true
        resumeOrdinary()
        super.onDestroy()
    }

    companion object {
        private const val REQ_INITIAL_PERMISSIONS = 101
        private const val REQ_VOICE_PERMISSION = 102
    }
}

internal fun TextView.keepKoreanWords() {
    val locale = app.solstone.core.i18n.phoneLocale()
    if (locale.language != "ko") return
    textLocale = locale
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        lineBreakWordStyle = android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
    }
}
