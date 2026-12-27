// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

internal class DashboardDocumentPort(
    val webView: WebView,
    private val lock: DashboardDeviceLock,
    backContract: BackHostContract? = null,
) {
    var continuity: DashboardContinuity? = null
    val back: DashboardBack? = backContract?.let { DashboardBack(it, WebViewBackJsExecutor(webView)) }
    private var document: JavaScriptReplyProxy? = null
    /** The document reporting its cover and activity; it can report before it sends a policy. */
    private var page: JavaScriptReplyProxy? = null

    private val retired = java.util.Collections.newSetFromMap(java.util.WeakHashMap<JavaScriptReplyProxy, Boolean>())

    fun documentStarted() {
        if (lock.activePort !== this) return
        continuity?.documentStarted()
        back?.documentStarted(document, page)
        document?.let(retired::add)
        page?.let(retired::add)
        document = null
        page = null
        lock.newDocument()
    }

    fun receive(data: String?, reply: JavaScriptReplyProxy) {
        if (lock.activePort !== this) return
        if (data == null) return
        val message = runCatching { JSONObject(data) }.getOrNull() ?: return
        if (message.opt("id") !is String) return
        val type = message.opt("type")
        if (back != null) {
            if (type == "back.persisted" && message.opt("version") == 1) {
                back.persistedRestore(reply)
                return
            }
            if (type == back.contract.state) {
                back.receiveJson(data, source = reply)
                return
            }
        }
        if (reply in retired) return
        if (message.opt("version") != 1) return
        when (type) {
            "continuity.ready", "continuity.settled", "continuity.wake" -> {
                if (page != null && page !== reply) return
                page = reply
                continuity?.receive(message, reply)
            }
            "dashboardLock.policy" -> {
                val pin = message.opt("pinEnabled") as? Boolean ?: return
                val seconds = message.opt("timeoutSeconds") as? Int ?: return
                if (document != null && document !== reply) return
                document = reply
                lock.policy(pin, seconds, reply::postMessage)
            }
            "dashboardLock.pinCovered" -> if (document === reply) lock.pageCoveredForPin()
            "dashboardLock.lock" -> if (document === reply) lock.lock()
            "dashboardLock.openSettings" -> if (document === reply) lock.settingsOpen = true
            // Closing is always safe, so the page's lock counts from any of its live documents.
            "dashboardLock.engaged" -> lock.pageLockEngaged()
            "dashboardLock.covered", "dashboardLock.activity" -> {
                if (page != null && page !== reply) return
                page = reply
                if (type == "dashboardLock.activity") lock.pageActivity()
                else lock.pageCover(message.opt("covered") as? Boolean ?: return)
            }
        }
    }
}

internal fun installDashboardPort(
    view: WebView,
    url: String,
    lock: DashboardDeviceLock,
    backContract: BackHostContract? = null,
): DashboardDocumentPort? {
    val origin = journalOriginOf(url) ?: return null
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
        !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return null
    val port = DashboardDocumentPort(view, lock, backContract)
    try {
        WebViewCompat.addWebMessageListener(view, "solstoneDashboardPort", setOf(origin)) { _, message, source, main, reply ->
            if (main && source.toString().trimEnd('/') == origin) port.receive(message.data, reply)
        }
    } catch (_: RuntimeException) {
        return null
    }
    lock.activePort = port
    return port
}
