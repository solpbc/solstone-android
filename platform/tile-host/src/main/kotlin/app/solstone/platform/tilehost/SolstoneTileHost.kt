// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
//
// Reusable locked-down Android WebView host for DASL Web Tiles.
// Designed for integration inside solstone-android's dedicated `:tile` process
// declared with `<deny-permission android:name="android.permission.INTERNET"/>`.
//
// Defense-in-depth layers:
//   1. Admission gate: API 30+ (required for per-process <deny-permission>),
//      dedicated `:tile` process check, live kernel AF_INET/AF_INET6 socket
//      refusal check (EACCES/EPERM), WebView provider major version >= 152,
//      and required androidx.webkit 1.18.0 feature checks.
//   2. Process isolation: WebView.setDataDirectorySuffix("tile"), fresh named
//      Profile per opening (old profiles deleted on cold start), zero access
//      to solstone's owner-process files or database (only UID-checked Binder).
//   3. Network containment:
//        - OS-enforced <deny-permission INTERNET> in `:tile`
//        - WebView ProxyController override pointing at sink 127.0.0.1:9 (no fallback)
//        - Connection-Allowlist: (response-origin) on every synthesized response
//        - Strict CSP (default-src 'none', connect-src 'self', webrtc 'block', etc.)
//        - WebSettings.blockNetworkLoads = true, safeBrowsingEnabled = false,
//          speculativeLoading = DISABLED, attribution = DISABLED, bfcache = false
//        - shouldInterceptRequest exact allowlist (returns 403 on every miss)
//        - ServiceWorkerController blocking all service worker fetches
//   4. Native surface containment:
//        - shouldOverrideUrlLoading cancels every navigation after initial load
//        - DownloadListener discards every download silently
//        - WebChromeClient denies geolocation, permissions, popups, file chooser,
//          and JS modal dialogs (alert/confirm/prompt/beforeunload)
//        - WebAuthenticationSupport.NONE, PaymentRequestEnabled = false
//        - Document-start script strips RTCPeerConnection, webkitRTCPeerConnection,
//          RTCDataChannel, and Navigator.prototype.geolocation across all frames
//   5. Scoped DASL `tp-data` bridge:
//        - addWebMessageListener bound to the exact per-opening virtual HTTPS
//          origin `https://<uuid>.tile.invalid` (chosen over custom `tile://`
//          because Chromium enforces Connection-Allowlist: (response-origin) and
//          exact-origin WebMessageListener matching on virtual HTTPS origins)
//        - Unsolicited pushes delivered over JavaScriptReplyProxy.postMessage
//          (no evaluateJavascript -> zero synthetic user activation)

// QUALIFIED_BASELINE
// Private-data tiles stay refused unless the process is API 30 or newer and the
// WebView major version is at least 152. Qualified on Android API 36 and API 37
// with WebView 157.0.8103.50.
// Reference source SHA-256 (the qualified sources; since then the gate
// predicate went public, the gate shortfall was added and the channel was
// clamped to the journal's 65,536-byte message bound):
//   TilePackage.kt          8d48c1ae6662a507b57ffd50dd65ed005bb9efe98900018eadb0d2dbf6d2fc6c
//   TileBridgeContract.kt   ac660f92dd888a5e8bb6d160fff18a30d912fa03393a8760df7326337c45192d
//   SolstoneTileHost.kt     a15027de6a4f3c3d9b75b8273bd609dba5bfe7fae2830ec789237ae970258c00
//   SolstoneTileActivity.kt 81a7b00456d50a865d55694005336233e3d1a52edc6677660cddd23db4ef6268
// Invariants kept: virtual https://<uuid>.tile.invalid origin, host CSP
// script-src 'self' 'unsafe-inline' and worker-src 'none', Connection-Allowlist
// (response-origin), no remote origins, safe browsing off, same-UID Binder checks.

package app.solstone.platform.tilehost

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ServiceWorkerClient
import android.webkit.ServiceWorkerController
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.KeyEvent as ImeKeyEvent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import androidx.webkit.ProfileStore
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.ScriptHandler
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.webkit.JavaScriptReplyProxy
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileDescriptor
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

data class TileProcessGateStatus(
    val apiLevel: Int,
    val processName: String,
    val isTileProcess: Boolean,
    val inet4SocketDenied: Boolean,
    val inet4Errno: String,
    val inet6SocketDenied: Boolean,
    val inet6Errno: String,
    val webViewPackage: String,
    val webViewVersion: String,
    val webViewMajor: Int,
    val multiProfileSupported: Boolean,
    val proxyOverrideSupported: Boolean,
    val webMessageListenerSupported: Boolean,
    val documentStartSupported: Boolean,
) {
    fun isAdmissible(): Boolean {
        // The stored major is the same parse checkProcessGate recorded. Passing that
        // major through isProcessGateSatisfied keeps the API 30 and WebView 152 rule
        // on this exact field.
        val versionForGate = if (webViewMajor > 0) webViewMajor.toString() else null
        return SolstoneTileHost.isProcessGateSatisfied(apiLevel, versionForGate) &&
            isTileProcess &&
            inet4SocketDenied &&
            inet6SocketDenied &&
            multiProfileSupported &&
            webMessageListenerSupported
    }

    /**
     * Which part refused, for the notice: `android` (API below 30), `webview` (too old, or missing a
     * WebView feature the host needs) or `other` (sockets not denied, wrong process). Null when admitted.
     */
    fun shortfall(): String? {
        if (isAdmissible()) return null
        SolstoneTileHost.platformShortfall(apiLevel, if (webViewMajor > 0) webViewMajor.toString() else null)?.let { return it }
        if (!multiProfileSupported || !webMessageListenerSupported) return "webview"
        return "other"
    }

    fun toJson(): JSONObject = JSONObject()
        .put("apiLevel", apiLevel)
        .put("processName", processName)
        .put("isTileProcess", isTileProcess)
        .put("inet4SocketDenied", inet4SocketDenied)
        .put("inet4Errno", inet4Errno)
        .put("inet6SocketDenied", inet6SocketDenied)
        .put("inet6Errno", inet6Errno)
        .put("webViewPackage", webViewPackage)
        .put("webViewVersion", webViewVersion)
        .put("webViewMajor", webViewMajor)
        .put("multiProfileSupported", multiProfileSupported)
        .put("proxyOverrideSupported", proxyOverrideSupported)
        .put("webMessageListenerSupported", webMessageListenerSupported)
        .put("documentStartSupported", documentStartSupported)
        .put("admissible", isAdmissible())

    companion object {
        const val MIN_WEBVIEW_MAJOR = 152
    }
}

/** A callback only completes its own attempt. The current attachment accepts it on the UI thread. */
internal class TileProxyGate {
    @Volatile private var installed = false

    fun prepare(
        supported: Boolean,
        timeoutMs: Long = 2_000,
        install: (CompletableFuture<Unit>) -> Unit,
    ): () -> Unit {
        if (!supported || installed) return {}
        val ack = CompletableFuture<Unit>()
        install(ack)
        ack.get(timeoutMs, TimeUnit.MILLISECONDS)
        return { installed = true }
    }

    fun requireReady(supported: Boolean) {
        if (supported && !installed) throw TileHostException("gate_failed", "proxy unavailable")
    }
}

/** The session can be revoked after a worker finishes and before the UI thread handles its reply. */
internal fun tileReply(closed: AtomicBoolean, authorized: () -> Boolean, send: () -> Unit) = Runnable {
    if (!closed.get() && authorized()) send()
}

class SolstoneTileHost private constructor(
    private val context: Context,
    private val pkg: TilePackage,
    private val session: TileSessionClient,
    val openingId: String,
    val origin: String,
    val rootUrl: String,
    val profileName: String,
    val gateStatus: TileProcessGateStatus,
    val webView: WebView,
    private val bridgeObjectName: String,
    private val docStartHandle: ScriptHandler?,
    private val workerExec: ExecutorService,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val closed = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val allowInitialNav = AtomicBoolean(true)
    private val inFlight = AtomicInteger(0)
    @Volatile private var replyProxy: JavaScriptReplyProxy? = null

    val canceledNavigations = CopyOnWriteArrayList<String>()
    val canceledDownloads = CopyOnWriteArrayList<String>()
    val deniedPermissions = CopyOnWriteArrayList<String>()
    val deniedPopups = AtomicInteger(0)
    val deniedGeolocation = AtomicInteger(0)
    val deniedDialogs = AtomicInteger(0)
    val interceptedMisses = CopyOnWriteArrayList<String>()

    private fun attachClientsAndLoad(onRendererGone: ((SolstoneTileHost) -> Unit)?, onPageDrawn: (() -> Unit)?) {
        WebViewCompat.addWebMessageListener(
            webView,
            bridgeObjectName,
            setOf(origin),
        ) { view, message, sourceOrigin, isMainFrame, proxy ->
            handleBridgeMessage(view, message, sourceOrigin, isMainFrame, proxy)
        }

        session.registerPushCallback { json ->
            if (closed.get() || !ready.get() || !session.isAuthorized()) return@registerPushCallback
            val p = replyProxy ?: return@registerPushCallback
            val env = JSONObject().put("type", "push").put("payload", JSONObject(json)).toString()
            mainHandler.post {
                if (!closed.get() && ready.get() && session.isAuthorized()) {
                    try {
                        p.postMessage(env)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        webView.setDownloadListener { url, _, _, _, _ ->
            canceledDownloads.add(url ?: "")
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?,
            ) {
                deniedGeolocation.incrementAndGet()
                callback?.invoke(origin, false, false)
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request != null) {
                    deniedPermissions.add(request.resources?.joinToString(",") ?: "")
                    request.deny()
                }
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: android.os.Message?,
            ): Boolean {
                deniedPopups.incrementAndGet()
                return false
            }

            override fun onJsAlert(v: WebView?, u: String?, m: String?, r: JsResult?): Boolean {
                deniedDialogs.incrementAndGet(); r?.cancel(); return true
            }

            override fun onJsConfirm(v: WebView?, u: String?, m: String?, r: JsResult?): Boolean {
                deniedDialogs.incrementAndGet(); r?.cancel(); return true
            }

            override fun onJsPrompt(
                v: WebView?, u: String?, m: String?, d: String?, r: JsPromptResult?,
            ): Boolean {
                deniedDialogs.incrementAndGet(); r?.cancel(); return true
            }

            override fun onJsBeforeUnload(v: WebView?, u: String?, m: String?, r: JsResult?): Boolean {
                deniedDialogs.incrementAndGet(); r?.cancel(); return true
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?,
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                return true
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val u = request?.url?.toString() ?: ""
                if (request?.isForMainFrame == true && allowInitialNav.get() && stripFragment(u) == rootUrl) {
                    return false
                }
                canceledNavigations.add(u)
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                if (stripFragment(url ?: "") == rootUrl) {
                    allowInitialNav.set(false)
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                onPageDrawn?.invoke()
            }

            // A page that draws nothing at first still ends its wait.
            override fun onPageFinished(view: WebView?, url: String?) {
                onPageDrawn?.invoke()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse {
                val req = request ?: return emptyStatus(403, "Forbidden")
                val method = req.method?.uppercase() ?: ""
                val uri = req.url ?: return emptyStatus(403, "Forbidden")
                val reqOrigin = "${uri.scheme?.lowercase()}://${uri.host?.lowercase()}" +
                    if (uri.port != -1) ":${uri.port}" else ""
                val path = uri.encodedPath?.ifEmpty { "/" } ?: "/"

                val isClosed = closed.get()
                return when (
                    val decision = resolveIntercept(
                        closed = isClosed,
                        authorized = !isClosed && session.isAuthorized(),
                        method = method,
                        reqOrigin = reqOrigin,
                        expectedOrigin = origin,
                        hasQuery = uri.encodedQuery != null,
                        path = path,
                        pkg = pkg,
                    )
                ) {
                    is InterceptDecision.Forbidden -> {
                        if (decision.recordMiss) {
                            interceptedMisses.add("$method $uri")
                        }
                        emptyStatus(403, "Forbidden")
                    }
                    InterceptDecision.DataModule -> jsResponse(buildDataModuleSource(bridgeObjectName))
                    InterceptDecision.SolstoneModule -> jsResponse(SOLSTONE_MODULE_SOURCE)
                    InterceptDecision.PinStoreModule -> jsResponse(buildPinStoreModuleSource(bridgeObjectName))
                    is InterceptDecision.PackageAsset -> {
                        val res = decision.resource
                        val (mime, charset) = splitContentType(res.contentType)
                        val headers = synthesizedHeaders(res.contentType, res.extraCsp)
                        WebResourceResponse(
                            mime,
                            charset,
                            200,
                            "OK",
                            headers,
                            ByteArrayInputStream(res.bytes),
                        )
                    }
                    is InterceptDecision.NotFound -> {
                        interceptedMisses.add("MISS ${decision.path}")
                        emptyStatus(404, "Not Found")
                    }
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                close(rendererGone = true) { onRendererGone?.invoke(this@SolstoneTileHost) }
                return true
            }
        }

        webView.loadUrl(rootUrl)
    }

    private fun handleBridgeMessage(
        view: WebView,
        message: WebMessageCompat,
        sourceOrigin: Uri,
        isMainFrame: Boolean,
        proxy: JavaScriptReplyProxy,
    ) {
        val raw = message.data ?: return
        val obj = try { JSONObject(raw) } catch (_: Throwable) { return }
        val id = obj.optString("id", "")
        fun postReply(env: String) {
            mainHandler.post(tileReply(closed, session::isAuthorized) {
                try { proxy.postMessage(env) } catch (_: Throwable) {}
            })
        }
        fun replyErr(code: String) {
            if (id.isEmpty()) return
            val env = JSONObject().put("type", "reply").put("id", id).put("ok", false).put("error", code).toString()
            postReply(env)
        }
        fun replyOk(value: Any?) {
            if (id.isEmpty()) return
            val env = JSONObject().put("type", "reply").put("id", id).put("ok", true)
                .put("value", value ?: JSONObject.NULL).toString()
            postReply(env)
        }

        if (closed.get() || view !== webView || !isMainFrame || sourceOrigin.toString() != origin || !session.isAuthorized()) {
            replyErr("closed")
            return
        }
        if (!fitsBridgeFrame(raw)) {
            replyErr("too_large")
            return
        }
        val action = obj.optString("action", "")
        if (action == "tiles-protocol-up-data-ready") {
            replyProxy = proxy
            ready.set(true)
            replyOk(true)
            workerExec.execute { session.notifyReady() }
            return
        }
        if (!ready.get()) {
            replyErr("invalid")
            return
        }
        when (action) {
            "tiles-protocol-up-data-payload" -> {
                val payload = obj.optJSONObject("payload") ?: run { replyErr("invalid"); return }
                if (!fitsMessagePayload(payload.toString())) {
                    replyErr("too_large")
                    return
                }
                if (inFlight.incrementAndGet() > MAX_IN_FLIGHT_READS) {
                    inFlight.decrementAndGet()
                    replyErr("unavailable")
                    return
                }
                val reqStr = payload.toString()
                workerExec.execute {
                    try {
                        if (closed.get() || !session.isAuthorized()) {
                            replyErr("denied")
                            return@execute
                        }
                        val res = session.read(reqStr)
                        if (closed.get() || !session.isAuthorized()) {
                            replyErr("denied")
                        } else if (res.isSuccess) {
                            replyOk(JSONObject(res.getOrThrow()))
                        } else {
                            replyErr("denied")
                        }
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }
            }
            "solstone-pin-get" -> {
                val payload = obj.optJSONObject("payload") ?: run { replyErr("invalid"); return }
                val key = payload.optString("key", "")
                if (!fitsPreference(key, "")) {
                    replyErr("invalid_key"); return
                }
                workerExec.execute {
                    val res = session.prefGet(key)
                    if (res.isSuccess) replyOk(res.getOrNull()) else replyErr("denied")
                }
            }
            "solstone-pin-put" -> {
                val payload = obj.optJSONObject("payload") ?: run { replyErr("invalid"); return }
                val key = payload.optString("key", "")
                val value = if (payload.has("value") && !payload.isNull("value")) payload.optString("value", "") else {
                    replyErr("invalid_value"); return
                }
                if (!fitsPreference(key, "")) {
                    replyErr("invalid_key"); return
                }
                if (!fitsPreference("k", value)) {
                    replyErr("invalid_value"); return
                }
                workerExec.execute {
                    val res = session.prefPut(key, value)
                    if (res.isSuccess) replyOk(true) else replyErr("denied")
                }
            }
            else -> replyErr("unsupported")
        }
    }

    fun close() = close(rendererGone = false) {}

    private fun close(rendererGone: Boolean, afterClose: () -> Unit) {
        if (!closed.compareAndSet(false, true)) return
        ready.set(false)
        replyProxy = null
        workerExec.shutdownNow()
        val teardown = Runnable {
            // A lost renderer leaves an unusable WebView. Even then, detach and destroy it.
            if (!rendererGone) {
                runCatching { docStartHandle?.remove() }
                runCatching { WebViewCompat.removeWebMessageListener(webView, bridgeObjectName) }
                runCatching { webView.stopLoading() }
                runCatching { webView.clearHistory() }
                runCatching { webView.clearCache(true) }
                // One private profile per opening in the dedicated process. Chromium can keep
                // this profile's renderer bound after destroy. Never retry against a later view.
                if (Build.VERSION.SDK_INT >= 29) runCatching { webView.webViewRenderProcess?.terminate() }
            }
            runCatching { (webView.parent as? android.view.ViewGroup)?.removeView(webView) }
            runCatching { webView.destroy() }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                // Clear the profile's web storage and cookies first, so a deletion Chromium defers
                // leaves no tile data behind meanwhile.
                try {
                    ProfileStore.getInstance().getProfile(profileName)?.let { profile ->
                        profile.webStorage.deleteAllData()
                        profile.cookieManager.removeAllCookies(null)
                    }
                } catch (_: Throwable) {}
                try {
                    ProfileStore.getInstance().deleteProfile(profileName)
                } catch (_: Throwable) {
                    // If Chromium defers profile deletion until process exit,
                    // retireOrphanProfiles() removes it at the next opening or view teardown.
                }
            }
            afterClose()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) teardown.run() else mainHandler.post(teardown)
    }

    internal sealed interface InterceptDecision {
        data class Forbidden(val recordMiss: Boolean) : InterceptDecision
        data object DataModule : InterceptDecision
        data object SolstoneModule : InterceptDecision
        data object PinStoreModule : InterceptDecision
        data class PackageAsset(val resource: TileResource) : InterceptDecision
        data class NotFound(val path: String) : InterceptDecision
    }

    companion object {
        /** The journal's `max_message_bytes`: nothing larger crosses the bridge either way. */
        const val MAX_MESSAGE_BYTES = 65_536
        /** One bridge frame: the message plus its `{id, action}` wrapper. */
        const val MAX_BRIDGE_FRAME_BYTES = MAX_MESSAGE_BYTES + 1024
        const val MAX_IN_FLIGHT_READS = 8
        const val MAX_PREF_KEY_BYTES = 128
        const val MAX_PREF_VALUE_BYTES = 4096
        const val TILE_DATA_SUFFIX = "tile"
        const val PROFILE_PREFIX = "soltile-"

        const val SOLSTONE_MODULE_SOURCE =
            "export const proto = 'solstone.journal.tile'\nexport const v = 1\n"

        internal fun resolveIntercept(
            closed: Boolean,
            authorized: Boolean,
            method: String,
            reqOrigin: String,
            expectedOrigin: String,
            hasQuery: Boolean,
            path: String,
            pkg: TilePackage,
        ): InterceptDecision {
            if (closed || !authorized) {
                return InterceptDecision.Forbidden(recordMiss = false)
            }
            if (method != "GET" || reqOrigin != expectedOrigin || hasQuery) {
                return InterceptDecision.Forbidden(recordMiss = true)
            }
            if (path == TilePackage.DATA_MODULE_PATH) {
                return InterceptDecision.DataModule
            }
            if (path == TilePackage.SOLSTONE_MODULE_PATH) {
                return InterceptDecision.SolstoneModule
            }
            if (path == TilePackage.PIN_STORE_MODULE_PATH) {
                return InterceptDecision.PinStoreModule
            }
            val res = pkg.get(path) ?: return InterceptDecision.NotFound(path)
            return InterceptDecision.PackageAsset(res)
        }

        const val HOST_CSP =
            "default-src 'none'; " +
                "script-src 'self' 'unsafe-inline'; " +
                "style-src 'self' 'unsafe-inline'; " +
                "img-src 'self' data: blob:; " +
                "media-src 'self' data: blob:; " +
                "font-src 'self' data:; " +
                "connect-src 'self'; " +
                "frame-src 'none'; " +
                "worker-src 'none'; " +
                "child-src 'none'; " +
                "form-action 'none'; " +
                "object-src 'none'; " +
                "base-uri 'none'; " +
                "manifest-src 'none'; " +
                "sandbox allow-scripts allow-same-origin; " +
                "webrtc 'block'"

        const val PERMISSIONS_POLICY =
            "geolocation=(), camera=(), microphone=(), display-capture=(), " +
                "clipboard-read=(), clipboard-write=(), web-share=(), payment=(), " +
                "publickey-credentials-get=(), publickey-credentials-create=(), " +
                "fullscreen=(), usb=(), serial=(), bluetooth=(), interest-cohort=(), browsing-topics=(), " +
                "screen-wake-lock=()"


        fun parseWebViewMajorVersion(versionName: String?): Int? {
            if (versionName == null) return null
            return versionName.substringBefore('.').toIntOrNull()
        }

        /**
         * The platform floor for private-data tiles: API 30 (per-process `<deny-permission>`) and WebView
         * 152. Public so the app process can refuse before it launches anything.
         */
        fun platformAdmits(sdkInt: Int, webViewVersionName: String?): Boolean =
            platformShortfall(sdkInt, webViewVersionName) == null

        /** `android` when the API is below 30, else `webview` when the WebView is below 152 or unknown, else null. */
        fun platformShortfall(sdkInt: Int, webViewVersionName: String?): String? {
            if (sdkInt < 30) return "android"
            val major = parseWebViewMajorVersion(webViewVersionName) ?: return "webview"
            return if (major >= TileProcessGateStatus.MIN_WEBVIEW_MAJOR) null else "webview"
        }

        internal fun isProcessGateSatisfied(sdkInt: Int, webViewVersionName: String?): Boolean =
            platformAdmits(sdkInt, webViewVersionName)

        internal fun fitsMessagePayload(payload: String): Boolean =
            payload.toByteArray(Charsets.UTF_8).size <= MAX_MESSAGE_BYTES

        internal fun fitsBridgeFrame(frame: String): Boolean =
            frame.toByteArray(Charsets.UTF_8).size <= MAX_BRIDGE_FRAME_BYTES

        internal fun fitsPreference(key: String, value: String): Boolean {
            if (key.isEmpty()) return false
            val keyBytes = key.toByteArray(Charsets.UTF_8).size
            val valueBytes = value.toByteArray(Charsets.UTF_8).size
            return keyBytes <= MAX_PREF_KEY_BYTES && valueBytes <= MAX_PREF_VALUE_BYTES
        }

        private const val DOC_START_JS = """
            (() => {
              for (const k of ['RTCPeerConnection', 'webkitRTCPeerConnection', 'RTCDataChannel']) {
                try { Object.defineProperty(globalThis, k, { value: undefined, writable: false, configurable: false }); } catch (_) {}
              }
              try {
                Object.defineProperty(Navigator.prototype, 'geolocation', { value: undefined, writable: false, configurable: false });
              } catch (_) {}
            })();
        """

        private val processInitDone = AtomicBoolean(false)

        fun currentProcessName(): String =
            if (Build.VERSION.SDK_INT >= 28) Application.getProcessName() else ""

        /** Call once in Application.onCreate() before ANY WebView is created inside `:tile`. */
        fun initTileProcess(context: Context) {
            if (!processInitDone.compareAndSet(false, true)) return
            val proc = currentProcessName()
            if (Build.VERSION.SDK_INT >= 28 && proc.endsWith(":tile")) {
                try {
                    WebView.setDataDirectorySuffix(TILE_DATA_SUFFIX)
                } catch (_: Throwable) {
                }
            }
            WebView.setWebContentsDebuggingEnabled(false)
        }

        private fun probeSocketDenied(domain: Int, type: Int): Pair<Boolean, String> {
            var fd: FileDescriptor? = null
            return try {
                fd = Os.socket(domain, type, 0)
                false to "ALLOWED"
            } catch (e: ErrnoException) {
                val denied = e.errno == OsConstants.EACCES || e.errno == OsConstants.EPERM
                val name = OsConstants.errnoName(e.errno) ?: "errno=${e.errno}"
                denied to name
            } finally {
                if (fd != null) try { Os.close(fd) } catch (_: Throwable) {}
            }
        }

        fun checkProcessGate(context: Context): TileProcessGateStatus {
            val proc = currentProcessName()
            val (d4, e4) = probeSocketDenied(OsConstants.AF_INET, OsConstants.SOCK_STREAM)
            val (d6, e6) = probeSocketDenied(OsConstants.AF_INET6, OsConstants.SOCK_DGRAM)
            val pkgInfo = WebViewCompat.getCurrentWebViewPackage(context)
            val ver = pkgInfo?.versionName ?: ""
            val major = parseWebViewMajorVersion(ver) ?: 0
            return TileProcessGateStatus(
                apiLevel = Build.VERSION.SDK_INT,
                processName = proc,
                isTileProcess = proc.endsWith(":tile"),
                inet4SocketDenied = d4,
                inet4Errno = e4,
                inet6SocketDenied = d6,
                inet6Errno = e6,
                webViewPackage = pkgInfo?.packageName ?: "",
                webViewVersion = ver,
                webViewMajor = major,
                multiProfileSupported = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE),
                proxyOverrideSupported = WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE),
                webMessageListenerSupported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER),
                documentStartSupported = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT),
            )
        }

        fun retireOrphanProfiles(): List<String> {
            val removed = mutableListOf<String>()
            if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) return removed
            val ps = ProfileStore.getInstance()
            for (name in ps.allProfileNames) {
                if (name.startsWith(PROFILE_PREFIX)) {
                    try {
                        if (ps.deleteProfile(name)) removed.add(name)
                    } catch (_: Throwable) {}
                }
            }
            return removed
        }

        fun synthesizedHeaders(contentType: String, extraCsp: String?): Map<String, String> {
            val csp = if (extraCsp != null) "$HOST_CSP, $extraCsp" else HOST_CSP
            return linkedMapOf(
                "Content-Type" to contentType,
                "Content-Security-Policy" to csp,
                "Connection-Allowlist" to "(response-origin)",
                "Permissions-Policy" to PERMISSIONS_POLICY,
                "X-DNS-Prefetch-Control" to "off",
                "Referrer-Policy" to "no-referrer",
                "X-Content-Type-Options" to "nosniff",
                "Cache-Control" to "no-store",
                "Cross-Origin-Opener-Policy" to "same-origin",
                "Cross-Origin-Resource-Policy" to "same-origin",
            )
        }

        private val proxy = TileProxyGate()

        /** Wait on the open worker. The override and its completion both need the main thread. */
        fun prepareProxy(gate: TileProcessGateStatus): () -> Unit {
            if (!gate.isAdmissible() || gate.processName != currentProcessName()) {
                throw TileHostException("gate_failed", gate.toJson().toString())
            }
            check(Looper.myLooper() != Looper.getMainLooper())
            return proxy.prepare(gate.proxyOverrideSupported) { ack ->
                Handler(Looper.getMainLooper()).post {
                    try {
                        // Process-wide sink in :tile only. No implicit exclusions or fallback.
                        val cfg = ProxyConfig.Builder()
                            .addProxyRule("http://127.0.0.1:9")
                            .removeImplicitRules()
                            .build()
                        ProxyController.getInstance().setProxyOverride(cfg, { it.run() }) { ack.complete(Unit) }
                    } catch (e: Exception) {
                        ack.completeExceptionally(e)
                    }
                }
            }
        }

        @SuppressLint("SetJavaScriptEnabled", "UnsafeOptInUsageError")
        fun open(
            context: Context,
            pkg: TilePackage,
            session: TileSessionClient,
            fixedOpeningIdForTesting: String? = null,
            onOwnerInput: (() -> Unit)? = null,
            onRendererGone: ((SolstoneTileHost) -> Unit)? = null,
            onPageDrawn: (() -> Unit)? = null,
        ): SolstoneTileHost {
            if (!session.isAuthorized()) {
                throw TileHostException("unauthorized", "session not authorized")
            }
            val gate = checkProcessGate(context)
            if (!gate.isAdmissible()) {
                throw TileHostException("gate_failed", gate.toJson().toString())
            }

            proxy.requireReady(gate.proxyOverrideSupported)

            // Deny all service worker fetches across the `:tile` WebView engine.
            try {
                ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
                    override fun shouldInterceptRequest(request: WebResourceRequest?): WebResourceResponse =
                        emptyStatus(403, "Forbidden")
                })
            } catch (_: Throwable) {}

            val oid = (fixedOpeningIdForTesting ?: UUID.randomUUID().toString()).lowercase()
            val origin = "https://$oid.tile.invalid"
            val rootUrl = "$origin/"
            val profileName = PROFILE_PREFIX + UUID.randomUUID().toString().lowercase()
            val bridgeName = "solTile_" + UUID.randomUUID().toString().replace("-", "")

            val wv = if (onOwnerInput == null) WebView(context) else OwnerInputWebView(context, onOwnerInput)
            val profile = ProfileStore.getInstance().getOrCreateProfile(profileName)
            WebViewCompat.setProfile(wv, profile.name)
            try {
                CookieManager.getInstance().setAcceptCookie(false)
                CookieManager.getInstance().setAcceptThirdPartyCookies(wv, false)
            } catch (_: Throwable) {}
            try {
                profile.cookieManager.setAcceptCookie(false)
                profile.cookieManager.setAcceptThirdPartyCookies(wv, false)
            } catch (_: Throwable) {}

            val s = wv.settings
            s.javaScriptEnabled = true
            s.domStorageEnabled = true // scoped inside unique ephemeral Profile + unique opening origin
            s.databaseEnabled = false
            s.blockNetworkLoads = true
            s.blockNetworkImage = false // local package images served via shouldInterceptRequest
            s.allowFileAccess = false
            s.allowContentAccess = false
            @Suppress("DEPRECATION")
            s.allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            s.allowUniversalAccessFromFileURLs = false
            s.setGeolocationEnabled(false)
            s.javaScriptCanOpenWindowsAutomatically = false
            s.setSupportMultipleWindows(true) // forces popups into WebChromeClient.onCreateWindow -> false
            s.mediaPlaybackRequiresUserGesture = true
            s.cacheMode = WebSettings.LOAD_NO_CACHE
            s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            if (Build.VERSION.SDK_INT >= 26) s.safeBrowsingEnabled = false

            if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
                WebSettingsCompat.setSafeBrowsingEnabled(s, false)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_AUTHENTICATION)) {
                WebSettingsCompat.setWebAuthenticationSupport(s, WebSettingsCompat.WEB_AUTHENTICATION_SUPPORT_NONE)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.PAYMENT_REQUEST)) {
                WebSettingsCompat.setPaymentRequestEnabled(s, false)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.ATTRIBUTION_REGISTRATION_BEHAVIOR)) {
                WebSettingsCompat.setAttributionRegistrationBehavior(s, WebSettingsCompat.ATTRIBUTION_BEHAVIOR_DISABLED)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SPECULATIVE_LOADING)) {
                WebSettingsCompat.setSpeculativeLoadingStatus(s, WebSettingsCompat.SPECULATIVE_LOADING_DISABLED)
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.BACK_FORWARD_CACHE)) {
                WebSettingsCompat.setBackForwardCacheEnabled(s, false)
            }

            val docStart = if (gate.documentStartSupported) {
                WebViewCompat.addDocumentStartJavaScript(wv, DOC_START_JS, setOf("*"))
            } else {
                null
            }

            val exec = Executors.newFixedThreadPool(2)
            val host = SolstoneTileHost(
                context = context,
                pkg = pkg,
                session = session,
                openingId = oid,
                origin = origin,
                rootUrl = rootUrl,
                profileName = profileName,
                gateStatus = gate,
                webView = wv,
                bridgeObjectName = bridgeName,
                docStartHandle = docStart,
                workerExec = exec,
            )
            host.attachClientsAndLoad(onRendererGone, onPageDrawn)
            return host
        }

        private fun stripFragment(u: String): String {
            val i = u.indexOf('#')
            return if (i >= 0) u.substring(0, i) else u
        }

        private fun splitContentType(ct: String): Pair<String, String> {
            val parts = ct.split(';')
            val mime = parts[0].trim()
            var charset = "utf-8"
            for (p in parts.drop(1)) {
                val kv = p.split('=', limit = 2)
                if (kv.size == 2 && kv[0].trim().equals("charset", ignoreCase = true)) {
                    charset = kv[1].trim().trim('"')
                }
            }
            return mime to charset
        }

        private fun emptyStatus(code: Int, reason: String): WebResourceResponse =
            WebResourceResponse(
                "text/plain",
                "utf-8",
                code,
                reason,
                mapOf(
                    "Connection-Allowlist" to "(response-origin)",
                    "Cache-Control" to "no-store",
                    "X-Content-Type-Options" to "nosniff",
                ),
                ByteArrayInputStream(ByteArray(0)),
            )

        private fun jsResponse(src: String): WebResourceResponse {
            val bytes = src.toByteArray(Charsets.UTF_8)
            return WebResourceResponse(
                "text/javascript",
                "utf-8",
                200,
                "OK",
                synthesizedHeaders("text/javascript; charset=utf-8", null),
                ByteArrayInputStream(bytes),
            )
        }

        private fun buildDataModuleSource(bridgeName: String): String {
            val lit = JSONObject.quote(bridgeName)
            return """
                const port = globalThis[$lit];
                const listeners = new Set();
                const pending = new Map();
                let seq = 0;
                if (port) {
                  const prev = port.onmessage;
                  port.onmessage = ev => {
                    let msg;
                    try { msg = JSON.parse(ev.data); } catch (_) { return; }
                    if (msg.type === 'reply' && pending.has(msg.id)) {
                      const entry = pending.get(msg.id);
                      pending.delete(msg.id);
                      if (msg.ok) entry.resolve(msg.value);
                      else entry.reject(new Error(msg.error || 'denied'));
                      return;
                    } else if (msg.type === 'push') {
                      for (const fn of Array.from(listeners)) {
                        try { fn(msg.payload); } catch (_) {}
                      }
                      return;
                    }
                    if (prev) prev(ev);
                  };
                }
                const call = (action, payload) => new Promise((resolve, reject) => {
                  if (!port) { reject(new Error('closed')); return; }
                  const id = 'r' + (++seq);
                  pending.set(id, { resolve, reject });
                  try {
                    port.postMessage(JSON.stringify({ id, action, payload }));
                  } catch (e) {
                    pending.delete(id);
                    reject(e);
                  }
                });
                globalThis.__solTileCall = undefined;
                export function addDataHandler(fn) {
                  if (typeof fn === 'function') listeners.add(fn);
                }
                export function removeDataHandler(fn) {
                  listeners.delete(fn);
                }
                export function listen() {
                  return call('tiles-protocol-up-data-ready', null);
                }
                export async function sendData(payload) {
                  const reply = await call('tiles-protocol-up-data-payload', payload);
                  if (reply !== null && reply !== undefined) {
                    for (const fn of Array.from(listeners)) {
                      try { fn(reply); } catch (_) {}
                    }
                  }
                  return reply;
                }
            """.trimIndent()
        }

        private fun buildPinStoreModuleSource(bridgeName: String): String {
            val lit = JSONObject.quote(bridgeName)
            return """
                const port = globalThis[$lit];
                const pending = new Map();
                let seq = 0;
                const orig = port ? port.onmessage : null;
                if (port) {
                  port.onmessage = ev => {
                    let msg;
                    try { msg = JSON.parse(ev.data); } catch (_) { return; }
                    if (msg.type === 'reply' && pending.has(msg.id)) {
                      const entry = pending.get(msg.id);
                      pending.delete(msg.id);
                      if (msg.ok) entry.resolve(msg.value);
                      else entry.reject(new Error(msg.error || 'denied'));
                      return;
                    }
                    if (orig) orig(ev);
                  };
                }
                const call = (action, payload) => new Promise((resolve, reject) => {
                  if (!port) { reject(new Error('closed')); return; }
                  const id = 'p' + (++seq);
                  pending.set(id, { resolve, reject });
                  try {
                    port.postMessage(JSON.stringify({ id, action, payload }));
                  } catch (e) {
                    pending.delete(id);
                    reject(e);
                  }
                });
                export const get = key => call('solstone-pin-get', { key });
                export const put = (key, value) => call('solstone-pin-put', { key, value });
            """.trimIndent()
        }
    }
}

/**
 * A WebView that reports the owner's soft-keyboard input, which never passes the activity's key dispatch.
 * Only the system IME reaches an InputConnection, so the tile can't produce these. [onInput] may run on
 * the IME's thread.
 */
private class OwnerInputWebView(context: Context, private val onInput: () -> Unit) : WebView(context) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        val inner = super.onCreateInputConnection(outAttrs) ?: return null
        return object : InputConnectionWrapper(inner, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                onInput()
                return super.commitText(text, newCursorPosition)
            }
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                onInput()
                return super.setComposingText(text, newCursorPosition)
            }
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                onInput()
                return super.deleteSurroundingText(beforeLength, afterLength)
            }
            override fun sendKeyEvent(event: ImeKeyEvent?): Boolean {
                onInput()
                return super.sendKeyEvent(event)
            }
        }
    }

    /** TalkBack's activations and moves reach the page as accessibility actions, not touches or keys. */
    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? {
        val inner = super.getAccessibilityNodeProvider() ?: return null
        return object : AccessibilityNodeProvider() {
            override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? =
                inner.createAccessibilityNodeInfo(virtualViewId)
            override fun addExtraDataToAccessibilityNodeInfo(virtualViewId: Int, info: AccessibilityNodeInfo, extraDataKey: String, arguments: Bundle?) =
                inner.addExtraDataToAccessibilityNodeInfo(virtualViewId, info, extraDataKey, arguments)
            override fun findAccessibilityNodeInfosByText(text: String, virtualViewId: Int): MutableList<AccessibilityNodeInfo>? =
                inner.findAccessibilityNodeInfosByText(text, virtualViewId)
            override fun findFocus(focus: Int): AccessibilityNodeInfo? = inner.findFocus(focus)
            override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
                if (countsAsOwnerInput(action)) onInput()
                return inner.performAction(virtualViewId, action, arguments)
            }
        }
    }
}

/**
 * The accessibility actions only the owner's own gesture makes: activating, scrolling, editing, moving
 * through the text or the page. A service moves its focus or selection by itself (following the page's
 * own focus), so those don't count, or a tile could keep itself from idling out.
 */
internal fun countsAsOwnerInput(action: Int): Boolean = action in OWNER_ACTIONS

private val OWNER_ACTIONS = setOf(
    AccessibilityNodeInfo.ACTION_CLICK,
    AccessibilityNodeInfo.ACTION_LONG_CLICK,
    AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
    AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
    AccessibilityNodeInfo.ACTION_SET_TEXT,
    AccessibilityNodeInfo.ACTION_PASTE,
    AccessibilityNodeInfo.ACTION_CUT,
    AccessibilityNodeInfo.ACTION_NEXT_AT_MOVEMENT_GRANULARITY,
    AccessibilityNodeInfo.ACTION_PREVIOUS_AT_MOVEMENT_GRANULARITY,
    AccessibilityNodeInfo.ACTION_NEXT_HTML_ELEMENT,
    AccessibilityNodeInfo.ACTION_PREVIOUS_HTML_ELEMENT,
    AccessibilityNodeInfo.ACTION_EXPAND,
    AccessibilityNodeInfo.ACTION_COLLAPSE,
    android.R.id.accessibilityActionScrollUp,
    android.R.id.accessibilityActionScrollDown,
    android.R.id.accessibilityActionScrollLeft,
    android.R.id.accessibilityActionScrollRight,
    android.R.id.accessibilityActionPageUp,
    android.R.id.accessibilityActionPageDown,
    android.R.id.accessibilityActionPageLeft,
    android.R.id.accessibilityActionPageRight,
    android.R.id.accessibilityActionImeEnter,
)
