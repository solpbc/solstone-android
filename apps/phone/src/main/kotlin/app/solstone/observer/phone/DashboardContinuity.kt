// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.view.View
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

/** Admission to the screen belongs to a single showing of a single document. */
internal class DashboardContinuity(
    val view: WebView,
    preparing: Boolean,
    private val wake: () -> Unit,
) {
    private val session = java.util.UUID.randomUUID().toString()
    private var sequence = 1L
    private var received = 0L
    private var visibility = if (preparing) "preparing" else "visible"
    private var availability = "unknown"
    private var document: JavaScriptReplyProxy? = null
    var participating by mutableStateOf(false)
        private set
    var prepared by mutableStateOf<Boolean?>(null)
        private set
    var fenced by mutableStateOf(preparing)
        private set
    private var retired = false

    init {
        if (preparing) shield(true)
    }

    private fun state() = JSONObject().put("session", session).put("sequence", sequence)
        .put("version", 1).put("visibility", visibility).put("availability", availability)

    fun initial() = state().toString()

    fun documentStarted() {
        document = null
        received = 0
        participating = false
        sequence++
    }

    private fun publish() {
        sequence++
        document?.postMessage(JSONObject().put("continuity", state()).toString())
    }

    fun hide() {
        if (retired || visibility == "hidden") return
        visibility = "hidden"
        shield(true)
        if (participating) {
            fenced = true
            publish()
        }
        view.evaluateJavascript("document.querySelectorAll('audio,video').forEach(m=>m.pause())", null)
    }

    fun present(online: Boolean, covered: Boolean) {
        if (retired) return
        val next = if (online) "available" else "unavailable"
        val changed = visibility != "visible" || next != availability
        availability = next
        visibility = "visible"
        if (changed) publish()
        shield(fenced || covered)
    }

    fun retry() {
        if (retired || visibility != "visible") return
        wake()
        // An offline hint suppresses the page's policy read. Let it try immediately.
        availability = "unknown"
        publish()
    }

    private fun shield(hidden: Boolean) = shieldDashboard(view, hidden)

    fun retire() {
        if (retired) return
        retired = true
        visibility = "retired"
        publish()
        document = null
    }

    fun receive(message: JSONObject, reply: JavaScriptReplyProxy) {
        if (retired || message.opt("session") != session || message.optString("id").isBlank()) return
        val number = message.opt("sequence")
        if (number !is Int && number !is Long) return
        if (message.getLong("sequence") <= received) return
        if (document != null && document !== reply) return
        when (message.opt("type")) {
            "continuity.ready" -> {
                document = reply
                participating = true
                if (visibility != "visible") fenced = true
                publish()
            }
            "continuity.settled" -> {
                if (reply !== document || message.opt("answers") !is Number ||
                    message.opt("answers").toString() != sequence.toString()) return
                val result = message.opt("state")
                if (visibility == "preparing") {
                    prepared = result == "content" || result == "empty" || result == "locked"
                } else if (visibility == "visible" && fenced &&
                    result in setOf("content", "empty", "locked", "error")
                ) {
                    view.postVisualStateCallback(sequence, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            if (!retired && document === reply && visibility == "visible" && sequence == requestId) {
                                fenced = false
                            }
                        }
                    })
                }
            }
            "continuity.wake" -> {
                if (reply !== document || visibility != "visible" ||
                    message.opt("reason") !in setOf("blocked", "refused")) return
                retry()
            }
            else -> return
        }
        received = message.getLong("sequence")
    }
}

internal fun shieldDashboard(view: WebView, hidden: Boolean) {
    if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO) && WebViewCompat.isAudioMuted(view) != hidden) {
        WebViewCompat.setAudioMuted(view, hidden)
    }
    view.alpha = if (hidden) 0f else 1f
    view.importantForAccessibility = if (hidden) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
    view.isFocusable = !hidden
    view.isFocusableInTouchMode = !hidden
    if (hidden && view.hasFocus()) view.clearFocus()
}
