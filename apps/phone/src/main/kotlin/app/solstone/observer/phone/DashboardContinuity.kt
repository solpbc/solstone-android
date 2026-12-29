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
import app.solstone.core.pl.toJson
import org.json.JSONObject

/** Pure pause/resume state machine for a prepared off-screen WebView. */
internal class DashboardPreparedPauseGate(
    private val onPause: () -> Unit,
    private val onResume: () -> Unit,
) {
    private var paused = false
    private var retired = false

    val isPaused: Boolean get() = paused

    fun onPreparedSettled(ok: Boolean) {
        if (!ok || paused || retired) return
        paused = true
        onPause()
    }

    fun onPresent() {
        if (!paused || retired) return
        paused = false
        onResume()
    }

    fun onRetire() {
        retired = true
        paused = false
    }
}

internal interface ContinuityReply {
    val token: Any
    fun postMessage(message: String)
}

private class WebKitContinuityReply(private val proxy: JavaScriptReplyProxy) : ContinuityReply {
    override val token: Any get() = proxy
    override fun postMessage(message: String) = proxy.postMessage(message)
}

internal interface DashboardContinuityHost {
    fun shield(hidden: Boolean)
    fun pauseView()
    fun resumeView()
    fun pauseMedia()
    fun postVisualState(requestId: Long, onComplete: (Long) -> Unit)
}

private class WebViewContinuityHost(private val view: WebView) : DashboardContinuityHost {
    override fun shield(hidden: Boolean) = shieldDashboard(view, hidden)
    override fun pauseView() = view.onPause()
    override fun resumeView() = view.onResume()
    override fun pauseMedia() {
        view.evaluateJavascript("document.querySelectorAll('audio,video').forEach(m=>m.pause())", null)
    }
    override fun postVisualState(requestId: Long, onComplete: (Long) -> Unit) {
        view.postVisualStateCallback(requestId, object : WebView.VisualStateCallback() {
            override fun onComplete(requestId: Long) = onComplete(requestId)
        })
    }
}

/** Admission to the screen belongs to a single showing of a single document. */
internal class DashboardContinuity internal constructor(
    private val host: DashboardContinuityHost,
    preparing: Boolean,
    private val wake: () -> Unit,
) {
    constructor(view: WebView, preparing: Boolean, wake: () -> Unit) :
        this(WebViewContinuityHost(view), preparing, wake)

    private val session = java.util.UUID.randomUUID().toString()
    private var sequence = 1L
    private var received = 0L
    private var visibility = if (preparing) "preparing" else "visible"
    private var availability = "unknown"
    private var document: ContinuityReply? = null
    var participating by mutableStateOf(false)
        private set
    var prepared by mutableStateOf<Boolean?>(null)
        private set
    var fenced by mutableStateOf(preparing)
        private set
    private var retired = false
    private val preparedPause = DashboardPreparedPauseGate(
        onPause = host::pauseView,
        onResume = host::resumeView,
    )

    init {
        if (preparing) shield(true)
    }

    private fun stateMap(): Map<String, Any> = linkedMapOf(
        "session" to session,
        "sequence" to sequence,
        "version" to 1,
        "visibility" to visibility,
        "availability" to availability,
    )

    fun initial(): String = toJson(stateMap())

    fun documentStarted() {
        document = null
        received = 0
        participating = false
        sequence++
    }

    private fun publish() {
        sequence++
        document?.postMessage(toJson(linkedMapOf("continuity" to stateMap())))
    }

    fun hide() {
        if (retired || visibility == "hidden") return
        visibility = "hidden"
        shield(true)
        if (participating) {
            fenced = true
            publish()
        }
        host.pauseMedia()
    }

    fun present(online: Boolean, covered: Boolean) {
        if (retired) return
        preparedPause.onPresent()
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

    private fun shield(hidden: Boolean) = host.shield(hidden)

    fun retire() {
        if (retired) return
        retired = true
        preparedPause.onRetire()
        visibility = "retired"
        publish()
        document = null
    }

    fun receive(message: JSONObject, reply: JavaScriptReplyProxy) {
        val number = message.opt("sequence")
        val seq = when (number) {
            is Int -> number.toLong()
            is Long -> number
            else -> null
        }
        val answers = (message.opt("answers") as? Number)?.toString()
        receiveEvent(
            type = message.opt("type") as? String,
            sessionId = message.opt("session") as? String,
            id = message.optString("id"),
            messageSequence = seq,
            answers = answers,
            state = message.opt("state") as? String,
            reason = message.opt("reason") as? String,
            reply = WebKitContinuityReply(reply),
        )
    }

    internal fun receiveEvent(
        type: String?,
        sessionId: String?,
        id: String?,
        messageSequence: Long?,
        answers: String?,
        state: String?,
        reason: String?,
        reply: ContinuityReply,
    ) {
        if (retired || sessionId != session || id.isNullOrBlank()) return
        if (messageSequence == null || messageSequence <= received) return
        val currentDoc = document
        if (currentDoc != null && currentDoc.token !== reply.token) return
        when (type) {
            "continuity.ready" -> {
                document = reply
                participating = true
                if (visibility != "visible") fenced = true
                publish()
            }
            "continuity.settled" -> {
                if (currentDoc == null || reply.token !== currentDoc.token || answers != sequence.toString()) return
                if (visibility == "preparing") {
                    val ok = state == "content" || state == "empty" || state == "locked"
                    prepared = ok
                    preparedPause.onPreparedSettled(ok)
                } else if (visibility == "visible" && fenced &&
                    state in setOf("content", "empty", "locked", "error")
                ) {
                    val docToken = reply.token
                    host.postVisualState(sequence) { requestId ->
                        if (!retired && document?.token === docToken && visibility == "visible" && sequence == requestId) {
                            fenced = false
                        }
                    }
                }
            }
            "continuity.wake" -> {
                if (currentDoc == null || reply.token !== currentDoc.token || visibility != "visible" ||
                    reason !in setOf("blocked", "refused")) return
                retry()
            }
            else -> return
        }
        received = messageSequence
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
