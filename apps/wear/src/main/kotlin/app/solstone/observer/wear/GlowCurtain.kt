// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.Manifest
import android.animation.ValueAnimator
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.*
import android.widget.*
import androidx.activity.OnBackPressedCallback
import androidx.core.view.ViewCompat
import app.solstone.core.observer.GlowCapture
import app.solstone.core.observer.WatchGlow
import app.solstone.core.observer.WatchNote
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.observer.wear.service.WearCaptureForegroundService
import app.solstone.observer.wear.worker.GlowCourier
import app.solstone.observer.wear.worker.WatchTransferWorker
import app.solstone.platform.audio.GlowMicrophone
import java.time.OffsetDateTime
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal class GlowCurtain(
    private val host: WearMainActivity,
    private val face: WatchFaceLayout,
    private val registerWrist: (Wrist) -> Boolean = Wrist::start,
    private val available: () -> Boolean,
) : FrameLayout(host) {
    private val copy = AndroidWatchCopy.from(host)
    private val prefs = host.getSharedPreferences("glow", Context.MODE_PRIVATE)
    private val choices = GlowChoices(host)
    private val root = WatchGlow.root(host.noBackupFilesDir)
    private var scene: GlowScene? = null
    private var menu: GlowMenu? = null
    private var panelView: View? = null
    private var snapshot: ByteArray? = null
    private var snapshotGen: Long = -1L
    @Volatile private var capture: GlowCapture? = null
    private var checkpointInFlight = AtomicBoolean(false)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var mic: GlowMicrophone? = null
    private var opening = 0L
    private val notes = mutableListOf<WatchNote>()
    internal val wrist = Wrist(host) { close() }
    private var words = emptyList<WatchGlow.Word>()
    private var permissionPending = false
    private var night = false
    private var holdingRecorder = false
    private var started = false
    private var preview = false
    private var suspended = false
    private var micBanner: WatchMessage? = null
    private var showDeniedHelp = false
    private var x0 = 0f
    private var y0 = 0f
    private var intercept = false
    private var possible = false
    private var armed = false
    private val slop = ViewConfiguration.get(host).scaledTouchSlop
    private val back = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (menu?.back() != true) close()
        }
    }

    init {
        addView(face)
        host.onBackPressedDispatcher.addCallback(host, back)
        ViewCompat.addAccessibilityAction(face, copy.text(WatchMessage.GLOW_OPEN)) { _, _ ->
            if (available() && scene == null) {
                reveal()
                open()
            }
            true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlowCourier.onChange = { post {
            val current = GlowCourier.cached(host)
            if (scene != null && !snapshot.contentEquals(current)) close()
        } }
    }

    override fun onDetachedFromWindow() {
        GlowCourier.onChange = null
        close()
        super.onDetachedFromWindow()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val dy = event.y - y0
        val dx = abs(event.x - x0)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                intercept = false
                armed = false
                possible = if (scene == null) face.atTop() && available() else event.y >= height * .83f
                x0 = event.x
                y0 = event.y
            }
            MotionEvent.ACTION_MOVE -> {
                if (possible && !intercept && maxOf(abs(dy), dx) > slop) {
                    possible = false
                    if (abs(dy) > dx && (if (scene == null) dy > 0 else dy < 0)) {
                        val cancel = MotionEvent.obtain(event)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                        intercept = true
                        if (scene == null) {
                            val (gen, cached) = GlowCourier.cachedWithGeneration(host)
                            if (cached != null) {
                                reveal(gen, cached)
                            } else {
                                preview = true
                                snapshot = null
                                snapshotGen = -1L
                            }
                        }
                    }
                }
                if (intercept) {
                    val progress = (if (preview) dy else -dy) / height
                    if (!armed && progress >= .29f && scene != null) {
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    armed = progress >= .29f
                    if (preview && scene != null) face.translationY = height * progress.coerceIn(0f, .65f) * .78f
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_UP -> {
                if (intercept) {
                    intercept = false
                    val commit = event.actionMasked == MotionEvent.ACTION_UP && armed
                    if (preview) {
                        if (commit) open() else close()
                    } else if (commit) close()
                    return true
                }
                if (event.actionMasked == MotionEvent.ACTION_UP && capture != null && dx <= slop && abs(dy) <= slop) {
                    scene?.ripple(event.x, event.y)
                    if (night && hasMic() && (event.x < width * .10 || event.x > width * .90)) {
                        choose(true)
                        return true
                    }
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
            val amount = -event.getAxisValue(MotionEvent.AXIS_SCROLL) * ViewConfiguration.get(host).scaledVerticalScrollFactor
            val scroll = menu ?: panelView as? ScrollView
            if (scroll != null) {
                scroll.scrollBy(0, amount.toInt())
                return true
            }
            if (amount < 0 && scene == null && face.atTop() && available()) {
                val (gen, cached) = GlowCourier.cachedWithGeneration(host)
                if (cached == null) {
                    notice(WatchMessage.GLOW_SETUP)
                    return true
                }
                reveal(gen, cached)
                open()
                return true
            }
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun reveal(prefetchedGen: Long? = null, prefetchedData: ByteArray? = null) {
        preview = true
        back.isEnabled = true
        if (prefetchedGen != null) {
            snapshotGen = prefetchedGen
            snapshot = prefetchedData
        } else {
            val (gen, cached) = GlowCourier.cachedWithGeneration(host)
            snapshotGen = gen
            snapshot = cached
        }
        face.setGlowOpen(true)
        scene = GlowScene(host, choices.garden).also {
            ViewCompat.addAccessibilityAction(it, copy.text(WatchMessage.GLOW_CLOSE)) { _, _ -> close(); true }
            addView(it, 0, LayoutParams(-1, -1))
        }
        // Paper during the silent pull once the guide has been seen and the microphone is
        // allowed, matching the phone and Apple Watch. The first open shows the guide on night, and
        // so does a glow that opens on the notes, where the microphone stays off.
        val cached = snapshot
        if (cached != null && cached.size >= 36 && hasMic() && !choices.tapping &&
            prefs.getString("guided", null) == cached.copyOfRange(0, 36).decodeToString()
        ) scene?.ground(false)
    }

    private fun snapshotStillCurrent(data: ByteArray?): Boolean {
        if (data == null) return false
        if (GlowCourier.currentGeneration() == snapshotGen) return true
        val (gen, latest) = GlowCourier.cachedWithGeneration(host)
        if (!data.contentEquals(latest)) return false
        snapshotGen = gen
        return true
    }

    private fun open() {
        if (!available()) {
            close()
            return
        }
        val data = snapshot
        if (data == null) {
            close()
            notice(WatchMessage.GLOW_SETUP)
            return
        }
        if (!snapshotStillCurrent(data)) return close()
        preview = false
        // Commit the handoff before night covers the face, even on first use.
        val key: String
        try {
            if (!registerWrist(wrist)) {
                notice(if (wrist.hasSensor) WatchMessage.GLOW_OPEN_FAILED else WatchMessage.GLOW_WRIST)
                return close()
            }
            WearCaptureForegroundService.enterGlow()
            holdingRecorder = true
            if (data.size < 36) return openFailed()
            key = data.copyOfRange(0, 36).decodeToString()
            words = if (data.size > 36) WatchGlow.decode(data.copyOfRange(36, data.size)) else emptyList()
            if (prefs.getString("guided", null) != key) prefs.edit().remove("recent").apply()
            runCatching {
                val recent = org.json.JSONArray(prefs.getString("recent", "[]") ?: "[]")
                for (i in 0 until recent.length()) {
                    val item = recent.getJSONObject(i)
                    val path = item.getJSONArray("parts")
                    val kind = item.optString("kind").ifEmpty { null }
                    val value = item.optString("value").ifEmpty { null }
                    if (kind == null || words.any { it.kind == kind && it.display == value }) {
                        notes.add(WatchNote(item.getString("text"), List(path.length()) { path.getString(it) }, kind, value))
                    }
                }
            }.onFailure {
                notes.clear()
                prefs.edit().remove("recent").apply()
            }
        } catch (_: Exception) {
            return openFailed()
        }
        scene?.words = words.map { it.word }.filter { it.length <= 18 }.ifEmpty {
            listOf(WatchMessage.GLOW_NOTE_CALM, WatchMessage.GLOW_NOTE_PEACEFUL,
                WatchMessage.GLOW_NOTE_MOMENT, WatchMessage.GLOW_NOTE_HOME).map { copy.text(it) }
        }.shuffled()
        face.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        face.animate().translationY(height.toFloat()).setDuration(170).withEndAction {
            if (scene == null || preview || !available()) return@withEndAction close()
            if (prefs.getString("guided", null) == key) enter() else guide(key)
        }.start()
    }

    private fun guide(key: String) {
        val panel = ScrollView(host)
        panel.setBackgroundColor(0xe6101623.toInt())
        val body = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            val pad = this@GlowCurtain.width / 7
            setPadding(pad, pad, pad, pad)
        }
        for (label in listOf(WatchMessage.GLOW_TITLE, WatchMessage.GLOW_GUIDE, WatchMessage.GLOW_HELP, WatchMessage.GLOW_FINISH, WatchMessage.GLOW_ENTRY)) {
            body.addView(TextView(host).apply {
                keepKoreanWords()
                text = copy.text(label)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                textSize = 13f
                setPadding(0, 0, 0, 12)
            })
        }
        body.addView(Button(host).apply {
            keepKoreanWords()
            text = copy.text(WatchMessage.GLOW_OK)
            isAllCaps = false
            backgroundTintList = android.content.res.ColorStateList.valueOf(0xffffcc80.toInt())
            setTextColor(0xff24190f.toInt())
            setOnClickListener {
                prefs.edit().putString("guided", key).apply()
                removeView(panel)
                panelView = null
                enter()
            }
        }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(body)
        panelView = panel
        panel.isFocusableInTouchMode = true
        addView(panel)
        panel.requestFocus()
    }

    /** A glow that opens in the notes has no use for the microphone, so it doesn't ask for it. */
    private fun enter() {
        askedForMic = false
        if (choices.tapping) begin() else askMic()
    }

    private var askedForMic = false
    private fun askMic() {
        if (host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) begin()
        else {
            permissionPending = true
            askedForMic = true
            host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION)
        }
    }

    fun permissionResult() {
        if (!permissionPending) return
        permissionPending = false
        if (hasWindowFocus() && available()) begin() else startOnFocus = true
    }

    private var startOnFocus = false
    override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        super.onWindowFocusChanged(hasWindowFocus)
        if (hasWindowFocus && startOnFocus && available()) begin()
    }

    private fun nowNs() = SystemClock.elapsedRealtimeNanos() - opening
    private fun elapsed() = nowNs() / 1_000_000

    private fun begin() {
        startOnFocus = false
        if (scene == null || !available() || !snapshotStillCurrent(snapshot) ||
            host.getSystemService(KeyguardManager::class.java).isDeviceLocked) return close()
        if (started) {
            if (night) {
                if (hasMic()) choose(true) else showMenu()
            }
            return
        }
        try {
            started = true
            keepScreenOn = true
            opening = SystemClock.elapsedRealtimeNanos()
            checkpointInFlight = AtomicBoolean(false)
            capture = WatchSessions.open(root)
            WatchTransferWorker.recoverGlow(host.applicationContext)
            WatchTransferWorker.armRecovery(host.applicationContext)
            switch(!choices.tapping)
            postDelayed(checkpoint, 1000)
        } catch (_: Exception) {
            openFailed()
        }
    }

    private val checkpoint = object : Runnable {
        override fun run() {
            val session = capture ?: return
            if (host.getSystemService(KeyguardManager::class.java).isDeviceLocked) return close()
            if (night) {
                val at = elapsed()
                val inFlight = checkpointInFlight
                WatchGlowSessionIo.submitCheckpoint(
                    executor = WatchSessions.seal,
                    inFlight = inFlight,
                    isActive = { capture === session },
                    checkpoint = { session.checkpoint(at) },
                    postToMain = { block -> mainHandler.post(block) },
                    onFailure = ::failed,
                )
            }
            postDelayed(this, 1000)
        }
    }

    /** The owner's own switch, which the next glow opens in. */
    private fun choose(voice: Boolean) {
        choices.tapping = !voice
        switch(voice)
    }

    private fun switch(voice: Boolean, banner: WatchMessage? = null) {
        val session = capture ?: return
        val art = scene ?: return
        try {
            mic?.close()
            mic = null
            clearMenu()
            micBanner = banner
            if (voice && hasMic()) {
                session.voice(elapsed())
                val audio = GlowMicrophone(host, session, ::nowNs, 3f, "", art::level,
                    { if (session === capture) failed() }, { true },
                    { if (session === capture) switch(false, WatchMessage.GLOW_LOST) })
                if (audio.start() == null) {
                    mic = audio
                    micBanner = null
                    showDeniedHelp = false
                } else {
                    micBanner = WatchMessage.GLOW_MUTE
                }
            } else if (!hasMic()) {
                micBanner = WatchMessage.GLOW_DENIED
            }
            night = mic == null
            art.ground(night)
            if (night) {
                if (hasMic()) {
                    art.setOnClickListener { choose(true) }
                    art.isClickable = true
                    art.contentDescription = copy.text(WatchMessage.GLOW_SWITCH)
                } else {
                    art.setOnClickListener(null)
                    art.isClickable = false
                    art.contentDescription = copy.text(WatchMessage.GLOW_DENIED)
                }
                session.typing(elapsed())
                showMenu()
            } else {
                art.setOnClickListener { choose(false) }
                art.isClickable = true
                art.contentDescription = copy.text(WatchMessage.GLOW_TAP)
            }
        } catch (_: Exception) { failed() }
    }

    private val returnToMenu = Runnable { if (night && capture != null) showMenu() }
    private fun clearMenu() {
        removeCallbacks(returnToMenu)
        menu?.let { removeView(it) }
        menu = null
        panelView?.let { removeView(it) }
        panelView = null
    }

    private fun hasMic() = host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun showMenu() {
        clearMenu()
        val recent = notes.asReversed().distinct().take(6)
        // A lapsed one-time grant looks like a refusal here, so ask once before pointing at settings.
        val prompt = !askedForMic || host.shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
        val access = if (hasMic()) null else {
            val label = copy.text(WatchMessage.GLOW_DENIED) + "\n" +
                copy.text(if (prompt) WatchMessage.GLOW_ALLOW else WatchMessage.OPEN_SETTINGS)
            label to {
                if (prompt) askMic() else {
                    showDeniedHelp = true
                    showMenu()
                    runCatching {
                        host.startActivity(android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:" + host.packageName)))
                    }
                    Unit
                }
            }
        }
        val notice = if (access != null) {
            if (showDeniedHelp) copy.text(WatchMessage.GLOW_PERMISSION) else null
        } else {
            micBanner?.takeIf { it == WatchMessage.GLOW_MUTE || it == WatchMessage.GLOW_LOST }?.let { copy.text(it) }
        }
        val choices = GlowMenu(host, words, recent, if (access == null) ({ choose(true) }) else null, access, notice, ::append)
        menu = choices
        addView(choices)
        choices.requestFocus()
    }

    private fun append(note: WatchNote) {
        val session = capture ?: return
        try {
            session.tap(note, elapsed())
            val text = note.text
            val original = note.copy(recent = false)
            notes.remove(original)
            notes.add(original)
            if (notes.size > 6) notes.removeAt(0)
            val saved = org.json.JSONArray()
            notes.forEach { item ->
                saved.put(org.json.JSONObject().put("text", item.text).put("parts", org.json.JSONArray(item.parts))
                    .put("kind", item.kind).put("value", item.value))
            }
            prefs.edit().putString("recent", saved.toString()).apply()
            clearMenu()
            scene?.landed(text)
            if (text.length > 24 || !ValueAnimator.areAnimatorsEnabled()) {
                panelView = TextView(host).also {
                    it.keepKoreanWords()
                    it.gravity = Gravity.CENTER
                    it.setTextColor(Color.WHITE)
                    it.setPadding(width / 7, 0, width / 7, 0)
                    it.text = text
                    addView(it)
                }
            }
            announceForAccessibility(text)
            postDelayed(returnToMenu, 1100)
        } catch (_: Exception) { failed() }
    }

    fun ambient(value: Boolean) {
        suspended = value
        scene?.ambient = value
        menu?.visibility = if (value) INVISIBLE else VISIBLE
        panelView?.visibility = if (value) INVISIBLE else VISIBLE
    }

    fun stop() {
        // The Wear permission prompt is a full-screen activity. It stops us
        // even on the first grant. Only an already-muted prompt can survive.
        if (!permissionPending || mic != null || host.isFinishing) close()
    }

    fun pause() {
        if (!permissionPending && !suspended) close()
    }

    private fun notice(message: WatchMessage) {
        if (face.isAttachedToWindow) {
            face.showGlowNotice(message)
        } else {
            // Sealing can finish after the activity has gone away.
            Toast.makeText(host.applicationContext, copy.text(message), Toast.LENGTH_LONG).show()
        }
    }

    private fun saveError() = if (host.noBackupFilesDir.usableSpace < WatchCourierProtocol.STORAGE_FLOOR_BYTES) {
        WatchMessage.GLOW_FULL
    } else {
        WatchMessage.GLOW_SAVE
    }
    private fun openFailed() {
        notice(WatchMessage.GLOW_OPEN_FAILED)
        close()
    }
    private fun failed() {
        notice(saveError())
        close()
    }

    fun close() {
        startOnFocus = false
        permissionPending = false
        val session = capture
        capture = null
        mic?.fence()
        wrist.stop()
        removeCallbacks(checkpoint)
        val end = elapsed()
        runCatching { mic?.close() }.onFailure { notice(saveError()) }
        mic = null
        if (session != null) {
            val ctx = host.applicationContext
            WatchGlowSessionIo.submitFinishAndSeal(
                executor = WatchSessions.seal,
                finish = { session.finish(end) },
                seal = { session.seal() },
                onError = { mainHandler.post { notice(saveError()) } },
                onRelease = { sealedOk -> WatchSessions.release(session, root, sealedOk, ctx) },
                onEnqueue = { WatchTransferWorker.enqueue(ctx, urgent = true) },
            )
        }
        if (holdingRecorder) WearCaptureForegroundService.leaveGlow()
        holdingRecorder = false
        started = false
        keepScreenOn = false
        face.animate().cancel()
        face.translationY = 0f
        face.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        clearMenu()
        scene?.let { removeView(it) }
        scene = null
        snapshot = null
        snapshotGen = -1L
        notes.clear()
        words = emptyList()
        preview = false
        night = false
        micBanner = null
        showDeniedHelp = false
        back.isEnabled = false
        face.requestFocus()
        face.setGlowOpen(false)
    }

    companion object {
        const val PERMISSION = 104
    }
}

// Startup and WorkManager can recover abandoned files while a new glow is open.
// Snapshot only non-live directories under the creation lock. Hash off the UI thread.
internal object WatchSessions {
    val seal = Executors.newSingleThreadExecutor()
    private val live = mutableSetOf<String>()
    private val recovery = Any()

    @Synchronized fun open(root: java.io.File) =
        GlowCapture.watch(root, OffsetDateTime.now()).also { live.add(it.id) }

    @Synchronized fun hasLive(): Boolean = live.isNotEmpty()

    fun hasActiveOrPending(root: java.io.File): Boolean {
        // Check in seal order (live -> active -> sealed) so a concurrent move from active/ to sealed/
        // cannot slip past both checks.
        synchronized(this) {
            if (live.isNotEmpty()) return true
            val hasActive = root.resolve("active").listFiles().orEmpty()
                .any { it.isDirectory && it.resolve("opened").isFile }
            if (hasActive) return true
        }
        return WatchGlow.windows(root).isNotEmpty()
    }

    fun hasRecoverableOrSealed(root: java.io.File): Boolean {
        val hasRecoverableActive = synchronized(this) {
            root.resolve("active").listFiles().orEmpty()
                .any { it.isDirectory && it.name !in live && it.resolve("opened").isFile }
        }
        return hasRecoverableActive || WatchGlow.windows(root).isNotEmpty()
    }

    @Synchronized fun release(
        session: GlowCapture,
        root: java.io.File? = null,
        sealedOk: Boolean = false,
        context: android.content.Context? = null,
    ) {
        live.remove(session.id)
        if (sealedOk && live.isEmpty() && context != null && root != null) {
            val activeDir = root.resolve("active")
            val activeEmpty = !activeDir.exists() || activeDir.listFiles()?.none { it.isDirectory } == true
            if (activeEmpty) {
                WatchTransferWorker.cancelGlowRecovery(context)
            }
        }
    }

    fun recover(root: java.io.File): Boolean = synchronized(recovery) {
        val abandoned = synchronized(this) {
            root.resolve("active").listFiles().orEmpty().filter { it.name !in live }
        }
        val ok = GlowCapture.recover(root) { it in abandoned }
        for (dir in abandoned) {
            if (dir.isDirectory && !dir.resolve("opened").isFile) {
                val stillNotLive = synchronized(this) { dir.name !in live }
                if (stillNotLive) runCatching { dir.deleteRecursively() }
            }
        }
        ok
    }
}

/** Serializes Wear Glow periodic checkpoints and close-time finish/seal off the UI thread. */
internal object WatchGlowSessionIo {
    fun submitCheckpoint(
        executor: Executor,
        inFlight: AtomicBoolean,
        isActive: () -> Boolean,
        checkpoint: () -> Unit,
        postToMain: (() -> Unit) -> Unit,
        onFailure: () -> Unit,
    ): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        executor.execute {
            try {
                if (!isActive()) return@execute
                checkpoint()
            } catch (_: Exception) {
                if (isActive()) {
                    postToMain {
                        if (isActive()) onFailure()
                    }
                }
            } finally {
                inFlight.set(false)
            }
        }
        return true
    }

    fun submitFinishAndSeal(
        executor: Executor,
        finish: () -> Unit,
        seal: () -> Unit,
        onError: () -> Unit,
        onRelease: (sealedOk: Boolean) -> Unit,
        onEnqueue: () -> Unit,
    ) {
        executor.execute {
            var sealedOk = false
            try {
                val finished = runCatching { finish() }.onFailure { onError() }.isSuccess
                if (finished) {
                    sealedOk = runCatching { seal() }.onFailure { onError() }.isSuccess
                }
            } finally {
                onRelease(sealedOk)
            }
            onEnqueue()
        }
    }
}
