// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.solstone.core.pl.parseJson
import app.solstone.core.push.NOTICE_HOST_BOOTSTRAP
import app.solstone.core.push.NOTICE_SELECTION_TIMEOUT_MS
import app.solstone.core.push.NOTICE_SYNC_VISIBLE_JS
import app.solstone.core.push.NoticeSelection
import app.solstone.core.push.noticeHostUpdate
import app.solstone.core.push.noticeVisibleId
import app.solstone.core.push.parseNoticeSelectionMap
import java.math.BigDecimal
import java.util.Collections
import java.util.WeakHashMap

/**
 * Origin-bound `WebMessageListener` bridge for the journal's notice host contract.
 * Replaces 1Hz JS polling, global `WeakHashMap`s, and blocking `CountDownLatch` visibility reads.
 */
internal class NoticeDocumentPort(val webView: WebView) {
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }
    private val retired = Collections.newSetFromMap(WeakHashMap<JavaScriptReplyProxy, Boolean>())
    private var activeProxy: JavaScriptReplyProxy? = null

    @Volatile private var active: Boolean = true
    @Volatile private var visible: Boolean = false
    @Volatile private var lastVisibleId: String? = null

    private var currentSeq: Long = 0L
    private var awaitingApplied: Boolean = false
    private var watchActive: Boolean = false
    private var onReadingNow: ((Boolean, NoticeSelection?) -> Boolean)? = null
    private var onTimeoutNow: (() -> Unit)? = null
    private var timeoutTask: Runnable? = null

    fun documentStarted() {
        activeProxy?.let(retired::add)
        activeProxy = null
        lastVisibleId = null
    }

    fun setVisible(visible: Boolean) {
        this.visible = visible
    }

    fun readVisibleId(): String? = if (active && visible) lastVisibleId else null

    fun requestVisibleSync() {
        if (!active || !visible) return
        mainHandler.post {
            if (active && visible && webView.isAttachedToWindow) {
                runCatching { webView.evaluateJavascript(NOTICE_SYNC_VISIBLE_JS, null) }
            }
        }
    }

    fun pushHost(
        visible: Boolean,
        intent: String?,
        id: String?,
        onReading: (Boolean, NoticeSelection?) -> Boolean,
        onTimeout: () -> Unit = {},
        watch: Boolean = visible && intent != null,
        timeoutMs: Long = NOTICE_SELECTION_TIMEOUT_MS,
    ) {
        if (!active) return
        val seq = ++currentSeq
        val script = runCatching { noticeHostUpdate(visible, intent, id, seq) }.getOrNull() ?: return
        cancelTimeout()
        this.visible = visible
        if (!visible) {
            awaitingApplied = false
            watchActive = false
            onReadingNow = null
            onTimeoutNow = null
            onReading(false, null)
            runCatching { webView.evaluateJavascript(script, null) }
            return
        }
        onReadingNow = onReading
        onTimeoutNow = onTimeout
        awaitingApplied = true
        watchActive = watch
        if (watch && timeoutMs > 0L) {
            val task = Runnable {
                if (!active || currentSeq != seq || !watchActive) return@Runnable
                watchActive = false
                onTimeoutNow?.invoke()
            }
            timeoutTask = task
            mainHandler.postDelayed(task, timeoutMs)
        }
        runCatching { webView.evaluateJavascript(script, null) }
    }

    fun receive(data: String?, reply: JavaScriptReplyProxy) {
        if (!active || reply in retired) return
        val message = data?.let { runCatching { parseJson(it) }.getOrNull() } as? Map<*, *> ?: return
        val version = message["v"] as? BigDecimal ?: return
        if (version.compareTo(BigDecimal.ONE) != 0 || version.scale() > 0) return
        activeProxy = reply

        if (message.containsKey("visibleId")) {
            lastVisibleId = noticeVisibleId(message["visibleId"] as? String)
        }

        when (message["kind"]) {
            "applied" -> {
                val seq = (message["seq"] as? BigDecimal)?.let { runCatching { it.longValueExact() }.getOrNull() }
                if (visible && seq == currentSeq) {
                    awaitingApplied = false
                    onReadingNow?.invoke(true, null)
                }
            }
            "selection" -> {
                if (visible && !awaitingApplied) {
                    val selection = parseNoticeSelectionMap(message["selection"] as? Map<*, *>)
                    val consumed = onReadingNow?.invoke(true, selection) == true
                    if (consumed) {
                        watchActive = false
                        cancelTimeout()
                    }
                }
            }
            "visible", "sync" -> Unit
        }
    }

    fun detach() {
        active = false
        visible = false
        watchActive = false
        awaitingApplied = false
        lastVisibleId = null
        onReadingNow = null
        onTimeoutNow = null
        cancelTimeout()
        activeProxy?.let(retired::add)
        activeProxy = null
    }

    private fun cancelTimeout() {
        timeoutTask?.let(mainHandler::removeCallbacks)
        timeoutTask = null
    }
}

internal fun installNoticeDocumentPort(view: WebView, url: String): NoticeDocumentPort? {
    val origin = journalOriginOf(url) ?: return null
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
        !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    ) {
        return null
    }
    val port = NoticeDocumentPort(view)
    return try {
        WebViewCompat.addWebMessageListener(view, "solstoneNoticePort", setOf(origin)) { _, message, source, main, reply ->
            if (main && source.toString().trimEnd('/') == origin) {
                port.receive(message.data, reply)
            }
        }
        WebViewCompat.addDocumentStartJavaScript(view, NOTICE_HOST_BOOTSTRAP, setOf(origin))
        port
    } catch (_: RuntimeException) {
        port.detach()
        null
    }
}
