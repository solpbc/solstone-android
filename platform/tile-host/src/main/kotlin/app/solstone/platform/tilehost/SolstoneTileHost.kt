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
// Reference source SHA-256:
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
import java.util.concurrent.CountDownLatch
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

    private fun attachClientsAndLoad() {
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

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?,
            ): WebResourceResponse {
                if (closed.get() || !session.isAuthorized()) {
                    return emptyStatus(403, "Forbidden")
                }
                val req = request ?: return emptyStatus(403, "Forbidden")
                val method = req.method?.uppercase() ?: ""
                val uri = req.url ?: return emptyStatus(403, "Forbidden")
                val reqOrigin = "${uri.scheme?.lowercase()}://${uri.host?.lowercase()}" +
                    if (uri.port != -1) ":${uri.port}" else ""

                if (method != "GET" || reqOrigin != origin || uri.encodedQuery != null) {
                    interceptedMisses.add("$method $uri")
                    return emptyStatus(403, "Forbidden")
                }
                val path = uri.encodedPath?.ifEmpty { "/" } ?: "/"
                if (path == TilePackage.DATA_MODULE_PATH) {
                    return jsResponse(buildDataModuleSource(bridgeObjectName))
                }
                if (path == TilePackage.PIN_STORE_MODULE_PATH) {
                    return jsResponse(buildPinStoreModuleSource(bridgeObjectName))
                }
                val res = pkg.get(path) ?: run {
                    interceptedMisses.add("MISS $path")
                    return emptyStatus(404, "Not Found")
                }
                val (mime, charset) = splitContentType(res.contentType)
                val headers = synthesizedHeaders(res.contentType, res.extraCsp)
                return WebResourceResponse(
                    mime,
                    charset,
                    200,
                    "OK",
                    headers,
                    ByteArrayInputStream(res.bytes),
                )
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                close()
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
        fun replyErr(code: String) {
            if (id.isEmpty()) return
            val env = JSONObject().put("type", "reply").put("id", id).put("ok", false).put("error", code).toString()
            mainHandler.post { try { proxy.postMessage(env) } catch (_: Throwable) {} }
        }
        fun replyOk(value: Any?) {
            if (id.isEmpty()) return
            val env = JSONObject().put("type", "reply").put("id", id).put("ok", true)
                .put("value", value ?: JSONObject.NULL).toString()
            mainHandler.post { try { proxy.postMessage(env) } catch (_: Throwable) {} }
        }

        if (closed.get() || view !== webView || !isMainFrame || sourceOrigin.toString() != origin || !session.isAuthorized()) {
            replyErr("closed")
            return
        }
        if (!fitsMessagePayload(raw)) {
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

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready.set(false)
        replyProxy = null
        workerExec.shutdownNow()
        val teardown = Runnable {
            try {
                docStartHandle?.remove()
            } catch (_: Throwable) {}
            try {
                WebViewCompat.removeWebMessageListener(webView, bridgeObjectName)
            } catch (_: Throwable) {}
            try {
                webView.stopLoading()
                webView.loadUrl("about:blank")
                webView.clearHistory()
                webView.clearCache(true)
                webView.removeAllViews()
                (webView.parent as? android.view.ViewGroup)?.removeView(webView)
                webView.destroy()
            } catch (_: Throwable) {}
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
                try {
                    ProfileStore.getInstance().deleteProfile(profileName)
                } catch (_: Throwable) {
                    // If Chromium defers profile deletion until process exit,
                    // retireOrphanProfiles() removes it on the next `:tile` cold start.
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) teardown.run() else mainHandler.post(teardown)
    }

    companion object {
        const val MAX_MESSAGE_BYTES = 256 * 1024
        const val MAX_IN_FLIGHT_READS = 8
        const val MAX_PREF_KEY_BYTES = 128
        const val MAX_PREF_VALUE_BYTES = 4096
        const val TILE_DATA_SUFFIX = "tile"
        const val PROFILE_PREFIX = "soltile-"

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
                "fullscreen=(), usb=(), serial=(), bluetooth=(), interest-cohort=(), browsing-topics=()"


        internal fun parseWebViewMajorVersion(versionName: String?): Int? {
            if (versionName == null) return null
            return versionName.substringBefore('.').toIntOrNull()
        }

        internal fun isProcessGateSatisfied(sdkInt: Int, webViewVersionName: String?): Boolean {
            val major = parseWebViewMajorVersion(webViewVersionName) ?: return false
            return sdkInt >= 30 && major >= TileProcessGateStatus.MIN_WEBVIEW_MAJOR
        }

        internal fun fitsMessagePayload(payload: String): Boolean =
            payload.toByteArray(Charsets.UTF_8).size <= MAX_MESSAGE_BYTES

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

        @SuppressLint("SetJavaScriptEnabled")
        @OptIn(WebSettingsCompat.ExperimentalSpeculativeLoading::class)
        fun open(
            context: Context,
            pkg: TilePackage,
            session: TileSessionClient,
            fixedOpeningIdForTesting: String? = null,
        ): SolstoneTileHost {
            if (!session.isAuthorized()) {
                throw TileHostException("unauthorized", "session not authorized")
            }
            val gate = checkProcessGate(context)
            if (!gate.isAdmissible()) {
                throw TileHostException("gate_failed", gate.toJson().toString())
            }

            // Sink proxy inside the dedicated `:tile` process (never affects main journal process).
            // RFC 863 discard port 9 on loopback; combined with EACCES on AF_INET, fails immediately.
            if (gate.proxyOverrideSupported) {
                val latch = CountDownLatch(1)
                val cfg = ProxyConfig.Builder()
                    .addProxyRule("http://127.0.0.1:9")
                    .removeImplicitRules()
                    .build()
                ProxyController.getInstance().setProxyOverride(cfg, { it.run() }) { latch.countDown() }
                latch.await(2, TimeUnit.SECONDS)
            }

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

            val wv = WebView(context)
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
            host.attachClientsAndLoad()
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
