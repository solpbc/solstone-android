// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Service
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.*
import android.view.SurfaceControlViewHost
import android.view.View
import android.webkit.WebView
import app.solstone.core.observer.GlowBundle
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.platform.tilehost.SolstoneTileHost
import app.solstone.platform.tilehost.TileHostException
import app.solstone.platform.tilehost.TilePackage
import app.solstone.platform.tilehost.TilePackageInput
import app.solstone.platform.tilehost.TileSessionClient
import java.util.concurrent.Executors

internal const val MOUNT = 1
internal const val SIGNAL = 2
internal const val RESIZE = 3
internal const val END = 4
internal const val VISIBLE = 5

/** The static index is valid only for the two pinned byte sequences. Never
 * interpret an offset, MIME type or path supplied by an untrusted package. */
internal fun glowPackage(name: String, bytes: ByteArray): TilePackage {
    require(GlowBundle.pinned(name, bytes))
    val stars = name == "stars"
    val manifest = bytes.copyOfRange(2, if (stars) 806 else 839)
    fun asset(path: String, type: String, offset: Int, size: Int): TilePackageInput {
        val data = bytes.copyOfRange(offset, offset + size)
        val cid = TilePackage.computeCidV1(0x55, data)
        require(bytes.copyOfRange(offset - 32, offset).contentEquals(
            java.security.MessageDigest.getInstance("SHA-256").digest(data),
        ))
        return TilePackageInput(path, type, data, cid)
    }
    return TilePackage.fromVerifiedInputs(manifest, TilePackage.computeCidV1(0x71, manifest), listOf(
        asset("/", "text/html; charset=utf-8", if (stars) 844 else 877, if (stars) 420 else 421),
        asset("/glow.js", "text/javascript; charset=utf-8", if (stars) 1303 else 1337, if (stars) 54524 else 74477),
        asset("/icon.png", "image/png", if (stars) 55865 else 75852, if (stars) 1715 else 1717),
        asset("/style.css", "text/css; charset=utf-8", if (stars) 57618 else 77607, 363),
    ))
}

private class SceneChannel(val name: String, val ready: () -> Unit) : TileSessionClient {
    @Volatile var open = true
    @Volatile var push: ((String) -> Unit)? = null
    override fun isAuthorized() = open
    private fun denied() = TileHostException("denied", "closed")
    override fun prefGet(key: String) = Result.failure<String?>(denied())
    override fun prefPut(key: String, value: String) = Result.failure<Unit>(denied())
    override fun read(requestJson: String): Result<String> = runCatching {
        check(open)
        val event = parseJson(requestJson) as Map<*, *>
        when (event["type"]) {
            "glow.ready" -> {
                check(event["id"] == name && event["proto"] == "solstone.glow" && event["v"].toString() == "1")
                ready()
            }
            "glow.theme" -> Unit
            else -> throw denied()
        }
        "{}"
    }
    override fun notifyReady() = Unit
    override fun registerPushCallback(cb: (String) -> Unit) { push = cb }
    override fun close() { open = false; push = null }
}

@androidx.annotation.RequiresApi(30)
class GlowSceneService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "solstone-glow-scene-io").apply { isDaemon = true }
    }
    private var parent: Messenger? = null
    private var channel: SceneChannel? = null
    private var surface: SurfaceControlViewHost? = null
    private var renderer: SolstoneTileHost? = null
    private val port = Messenger(Handler(Looper.getMainLooper()) { msg ->
        if (msg.sendingUid == Process.myUid() && BuildConfig.GLOW) {
            runCatching {
                if (msg.what == MOUNT && parent == null) mount(msg)
                else if (msg.replyTo == parent) when (msg.what) {
                    SIGNAL -> msg.data.getString("signal")?.let { channel?.push?.invoke(it) }
                    RESIZE -> surface?.relayout(msg.arg1, msg.arg2)
                    END -> closeScene()
                    else -> Unit
                }
            }.onFailure { closeScene() }
        }
        true
    })

    override fun onBind(intent: Intent): IBinder? = if (BuildConfig.GLOW) port.binder else null
    override fun onUnbind(intent: Intent): Boolean { closeScene(); return false }
    override fun onDestroy() { closeScene(); io.shutdownNow(); super.onDestroy() }

    private fun closeScene() {
        val remote = parent
        parent = null
        channel?.close()
        channel = null
        surface?.release()
        surface = null
        renderer?.close()
        renderer = null
        runCatching { remote?.send(Message.obtain(null, END)) }
    }

    private fun mount(msg: Message) {
        val peer = checkNotNull(msg.replyTo)
        parent = peer
        val args = msg.data
        val width = msg.arg1
        val height = msg.arg2
        val display = checkNotNull(getSystemService(DisplayManager::class.java).getDisplay(args.getInt("display")))
        val context = createDisplayContext(display)
        val token = checkNotNull(args.getBinder("token"))
        val name = checkNotNull(args.getString("name"))
        val raw = checkNotNull(args.getByteArray("scene"))
        val words = checkNotNull(args.getStringArrayList("words"))
        val gate = SolstoneTileHost.checkProcessGate(this)
        check(gate.isAdmissible())
        io.execute {
            try {
                val pkg = glowPackage(name, raw)
                val marker = noBackupFilesDir.resolve("glow-renderer")
                if (!marker.isFile) {
                    java.io.FileOutputStream(marker).use { it.write(1); it.fd.sync() }
                    java.nio.channels.FileChannel.open(noBackupFilesDir.toPath()).use { it.force(true) }
                }
                val accept = SolstoneTileHost.prepareProxy(gate)
                main.post {
                    if (parent != peer) return@post
                    runCatching {
                        accept()
                        SolstoneTileHost.retireOrphanProfiles()
                        val client = SceneChannel(name) { main.post { if (parent == peer) reveal(peer, words) } }
                        channel = client
                        val host = SolstoneTileHost.open(context, pkg, client, onRendererGone = {
                            if (renderer === it) closeScene()
                        })
                        renderer = host
                        host.webView.apply {
                            isFocusable = false
                            isFocusableInTouchMode = false
                            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                            settings.domStorageEnabled = false
                        }
                        val holder = SurfaceControlViewHost(context, display, token)
                        surface = holder
                        holder.setView(host.webView, width, height)
                    }.onFailure { closeScene() }
                }
            } catch (_: Exception) {
                main.post { if (parent == peer) closeScene() }
            }
        }
    }

    private fun reveal(peer: Messenger, words: List<String>) {
        if (words.isNotEmpty()) channel?.push?.invoke(toJson(mapOf("type" to "glow.dictionary", "words" to words)))
        channel?.push?.invoke(toJson(mapOf("type" to "glow.state", "mode" to "typing", "reducedMotion" to !android.animation.ValueAnimator.areAnimatorsEnabled())))
        renderer?.webView?.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) {
                if (peer != parent) return
                val scene = renderer?.webView ?: return
                // Keep Home visible until the WebView has submitted a draw
                // including the scene. Attach only under the private lease.
                scene.viewTreeObserver.registerFrameCommitCallback {
                    main.post {
                        if (peer != parent) return@post
                        runCatching {
                            val pkg = checkNotNull(surface?.surfacePackage)
                            try {
                                peer.send(Message.obtain(null, VISIBLE).apply {
                                    data = Bundle().apply { putParcelable("surface", pkg) }
                                })
                            } finally { pkg.release() }
                        }.onFailure { closeScene() }
                    }
                }
                scene.invalidate()
            }
        })
    }
}
