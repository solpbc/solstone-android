// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import app.solstone.observer.formfactor.phone.PhoneJournalGestureMath
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.abs

/** Pure inset filter for [JournalHolder] so consumed insets are never forwarded twice to WebView. */
internal object JournalInsetFilter {
    fun filteredBottomNavInset(
        forwardGestureBar: Boolean,
        imeVisible: Boolean,
        tappableBottom: Int,
        navBottom: Int,
    ): Int = if (forwardGestureBar && !imeVisible && tappableBottom == 0) navBottom.coerceAtLeast(0) else 0
}

/**
 * Pure fresh-touch, fail-closed state machine for deciding whether a downward finger drag on a
 * live journal page pulls the full-screen journal home (or puts the keyboard away first).
 */
internal class PagePullStateMachine {
    companion object {
        const val PROBE_WAIT_MS: Long = 100L
    }

    enum class Verdict {
        DENIED,
        PENDING,
        ALLOW,
    }

    sealed interface MoveAction {
        data object Ignore : MoveAction
        data object ConsumeKeyboard : MoveAction
        data object DismissIme : MoveAction
        data class Drag(val downwardPx: Float) : MoveAction
        data object CancelDrag : MoveAction
    }

    sealed interface EndAction {
        data object None : EndAction
        data object CommitClose : EndAction
        data object SpringBack : EndAction
    }

    var activeGestureId: Long = 0L
        private set
    var verdict: Verdict = Verdict.DENIED
        private set
    var intercepting: Boolean = false
        private set
    var consumedKeyboard: Boolean = false
        private set

    private var inTouch = false
    private var passedSlop = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var downEventTimeMs = 0L
    private var interceptRawY = 0f
    private val samples = ArrayList<PhoneJournalGestureMath.DragSample>(24)

    fun onDocumentStarted() {
        // Retire any in-flight gesture token so stale replies from the previous document cannot match.
        activeGestureId += 1L
        if (!intercepting) {
            verdict = Verdict.DENIED
        }
    }

    /**
     * Begins a fresh single-finger touch. Returns a gesture token to send to [JournalPullPort] if
     * the native preconditions pass, or `null` if the touch is immediately locked [Verdict.DENIED].
     */
    fun onDown(
        pullEnabled: Boolean,
        probeReady: Boolean,
        pointerCount: Int,
        webViewScrollY: Int,
        scrollTolerancePx: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
    ): Long? {
        activeGestureId += 1L
        inTouch = true
        passedSlop = false
        intercepting = false
        consumedKeyboard = false
        downRawX = rawX
        downRawY = rawY
        downEventTimeMs = eventTimeMs
        interceptRawY = rawY
        samples.clear()
        samples.add(PhoneJournalGestureMath.DragSample(rawY, eventTimeMs))

        if (!pullEnabled || !probeReady || pointerCount != 1 || webViewScrollY > scrollTolerancePx) {
            verdict = Verdict.DENIED
            return null
        }
        verdict = Verdict.PENDING
        return activeGestureId
    }

    /** Applies a DOM eligibility reply from [JournalPullPort] if and only if its token matches. */
    fun onProbeVerdict(gestureId: Long, allow: Boolean) {
        if (!inTouch || gestureId != activeGestureId || verdict != Verdict.PENDING) return
        verdict = if (allow) Verdict.ALLOW else Verdict.DENIED
    }

    fun onMove(
        pointerCount: Int,
        rawX: Float,
        rawY: Float,
        eventTimeMs: Long,
        webViewScrollY: Int,
        scrollTolerancePx: Int,
        touchSlopPx: Float,
        longPressTimeoutMs: Long,
        imeVisible: Boolean,
    ): MoveAction {
        if (!inTouch) return MoveAction.Ignore

        if (pointerCount > 1) {
            val wasIntercepting = intercepting
            intercepting = false
            verdict = Verdict.DENIED
            return if (wasIntercepting) MoveAction.CancelDrag else MoveAction.Ignore
        }

        if (consumedKeyboard) return MoveAction.ConsumeKeyboard

        if (intercepting) {
            recordSample(rawY, eventTimeMs)
            return MoveAction.Drag((rawY - interceptRawY).coerceAtLeast(0f))
        }

        if (verdict == Verdict.DENIED) return MoveAction.Ignore

        val dx = rawX - downRawX
        val dy = rawY - downRawY
        val elapsedMs = (eventTimeMs - downEventTimeMs).coerceAtLeast(0L)

        // Fresh-touch & horizontal-drag lock: scrolling down or swiping sideways denies the whole touch.
        if (webViewScrollY > scrollTolerancePx ||
            dy < -touchSlopPx ||
            (abs(dx) > touchSlopPx && !PhoneJournalGestureMath.isVerticalCone(dy.coerceAtLeast(0f), abs(dx)))
        ) {
            verdict = Verdict.DENIED
            return MoveAction.Ignore
        }

        // Long press is never a pull; the clock stops once the finger passes touch slop.
        if (!passedSlop && elapsedMs >= longPressTimeoutMs) {
            verdict = Verdict.DENIED
            return MoveAction.Ignore
        }

        if (dy > touchSlopPx && PhoneJournalGestureMath.isVerticalCone(dy, abs(dx))) {
            passedSlop = true
            when (verdict) {
                Verdict.ALLOW -> {
                    if (imeVisible) {
                        consumedKeyboard = true
                        return MoveAction.DismissIme
                    }
                    intercepting = true
                    interceptRawY = rawY
                    samples.clear()
                    samples.add(PhoneJournalGestureMath.DragSample(rawY, eventTimeMs))
                    return MoveAction.Drag(0f)
                }
                Verdict.PENDING -> {
                    if (elapsedMs >= PROBE_WAIT_MS) {
                        verdict = Verdict.DENIED
                    }
                    return MoveAction.Ignore
                }
                Verdict.DENIED -> return MoveAction.Ignore
            }
        }
        return MoveAction.Ignore
    }

    fun onUpOrCancel(
        canceled: Boolean,
        rawY: Float,
        eventTimeMs: Long,
        containerHeightPx: Float,
        density: Float,
    ): EndAction {
        val wasIntercepting = intercepting
        val endAction = if (!wasIntercepting) {
            EndAction.None
        } else if (canceled || density <= 0f) {
            EndAction.SpringBack
        } else {
            val downwardPx = (rawY - interceptRawY).coerceAtLeast(0f)
            val downwardDp = downwardPx / density
            val heightDp = containerHeightPx / density
            val lastMoveMs = samples.lastOrNull()?.timeMs ?: downEventTimeMs
            val pauseMs = (eventTimeMs - lastMoveMs).coerceAtLeast(0L)
            val velDp = PhoneJournalGestureMath.releaseVelocityDpPerSec(
                samples = samples,
                releaseTimeMs = eventTimeMs,
                density = density,
                upward = false,
            )
            if (PhoneJournalGestureMath.shouldCommitClose(downwardDp, heightDp, velDp, pauseMs)) {
                EndAction.CommitClose
            } else {
                EndAction.SpringBack
            }
        }
        resetAfterTouch()
        return endAction
    }

    fun resetAfterTouch() {
        // Advance activeGestureId so any late message for the ended touch is guaranteed ignored.
        activeGestureId += 1L
        inTouch = false
        passedSlop = false
        intercepting = false
        consumedKeyboard = false
        verdict = Verdict.DENIED
        samples.clear()
    }

    private fun recordSample(rawY: Float, eventTimeMs: Long) {
        samples.add(PhoneJournalGestureMath.DragSample(rawY, eventTimeMs))
        if (samples.size > 32) samples.removeAt(0)
    }
}

/**
 * Origin-locked main-frame bridge between [JournalHolder] and the journal document for checking
 * whether a touch at `(x, y)` starts at the top of a pullable page. Modeled on [DashboardDocumentPort]:
 * zero window globals, retired proxies ignored, and persisted BFCache restores re-announce readiness.
 */
internal class JournalPullPort(val webView: WebView) {
    var onVerdict: ((gestureId: Long, allow: Boolean) -> Unit)? = null
    var onNavigationStarted: (() -> Unit)? = null
    private var page: JavaScriptReplyProxy? = null
    private val retired = Collections.newSetFromMap(WeakHashMap<JavaScriptReplyProxy, Boolean>())

    val isReady: Boolean get() = page != null

    fun documentStarted() {
        page?.let(retired::add)
        page = null
        onNavigationStarted?.invoke()
    }

    fun probe(gestureId: Long, xPx: Float, yPx: Float): Boolean {
        val reply = page ?: return false
        return runCatching {
            reply.postMessage("p:$gestureId:$xPx:$yPx")
            true
        }.getOrDefault(false)
    }

    fun receive(data: String?, reply: JavaScriptReplyProxy) {
        if (data == null) return
        if (data == "ready") {
            // Un-retire on persisted BFCache restore (`pageshow` with `event.persisted === true`).
            retired.remove(reply)
            page = reply
            return
        }
        if (reply in retired || page !== reply) return
        if (!data.startsWith("v:")) return
        val firstColon = 1
        val secondColon = data.indexOf(':', startIndex = firstColon + 1)
        if (secondColon <= firstColon + 1 || secondColon + 1 >= data.length) return
        val id = data.substring(firstColon + 1, secondColon).toLongOrNull() ?: return
        val allow = data.substring(secondColon + 1) == "1"
        onVerdict?.invoke(id, allow)
    }
}

internal const val JOURNAL_PULL_BRIDGE_NAME = "solstoneJournalPull"

internal fun installJournalPullPort(view: WebView, url: String): JournalPullPort? {
    val origin = journalOriginOf(url) ?: return null
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT) ||
        !WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)
    ) {
        return null
    }
    val port = JournalPullPort(view)
    return try {
        WebViewCompat.addWebMessageListener(view, JOURNAL_PULL_BRIDGE_NAME, setOf(origin)) { _, message, source, main, reply ->
            if (main && source.toString().trimEnd('/') == origin) {
                port.receive(message.data, reply)
            }
        }
        WebViewCompat.addDocumentStartJavaScript(view, JOURNAL_PULL_PROBE_SCRIPT, setOf(origin))
        port
    } catch (_: RuntimeException) {
        null
    }
}

/**
 * Document-start DOM eligibility probe. Runs on the journal's exact origin in the main frame only,
 * installs zero `window` globals, and fails closed on any error or unrecognized state.
 */
internal val JOURNAL_PULL_PROBE_SCRIPT: String = """
(() => {
  if (window !== window.top) return;
  const bridge = window.$JOURNAL_PULL_BRIDGE_NAME;
  if (!bridge) return;

  const OVERLAY_SEL = 'dialog[open], [data-convey-active-dialog], [role="dialog"], [role="alertdialog"], [aria-modal="true"]';
  const BLOCKED_TARGET_SEL = '#app-dock, .app-dock, input, textarea, select, [contenteditable="true"], [contenteditable=""], [role="slider"], [data-own], [data-panel-area], .leaflet-container, .pace-chart, canvas, [draggable="true"], iframe, video[controls], audio[controls]';
  const PAGE_WRAPPER_SEL = '.entities-container, #thinkingRunsContent > section, .body-table-wrap, .body-days';

  function isVisible(el) {
    if (!el || el.nodeType !== 1) return false;
    let cur = el;
    while (cur && cur.nodeType === 1) {
      if (cur.hasAttribute('hidden')) return false;
      const cs = getComputedStyle(cur);
      if (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse') return false;
      cur = cur.parentElement;
    }
    const r = el.getBoundingClientRect();
    return r.width > 0 && r.height > 0;
  }

  function touchActionAllowsPull(value) {
    const raw = (value || 'auto').trim().toLowerCase();
    if (!raw || raw === 'auto' || raw === 'manipulation') return true;
    const tokens = raw.split(/\s+/);
    return tokens.includes('pan-y') || tokens.includes('pan-down');
  }

  function isScrollOverflow(v) {
    return v === 'auto' || v === 'scroll' || v === 'overlay';
  }

  function canPullFrom(xCss, yCss) {
    try {
      if (document.contentType !== 'text/html' || !document.body) return false;
      const vv = window.visualViewport;
      if (vv && (vv.scale > 1.01 || vv.offsetTop > 1)) return false;
      const sel = window.getSelection ? window.getSelection() : null;
      if (sel && !sel.isCollapsed) return false;
      if (document.fullscreenElement) return false;
      const pinCovered = document.documentElement.hasAttribute('data-dashboard-covered');
      if (!pinCovered && document.body.classList.contains('has-managed-dialog')) return false;

      const statusPane = document.getElementById('status-pane');
      if (statusPane && !statusPane.hasAttribute('hidden') && isVisible(statusPane)) return false;
      const diag = document.getElementById('diagnostic-console');
      if (diag && diag.classList.contains('visible') && isVisible(diag)) return false;

      try {
        const popovers = document.querySelectorAll(':popover-open');
        for (const p of popovers) {
          if (isVisible(p)) return false;
        }
      } catch (_) {}

      const overlays = document.querySelectorAll(OVERLAY_SEL);
      for (const ov of overlays) {
        if (pinCovered && ov.id === 'dashboard-lock-screen') continue;
        if (isVisible(ov)) return false;
      }

      const rootScroll = (document.scrollingElement ? document.scrollingElement.scrollTop : window.scrollY) || 0;
      if (rootScroll > 1) return false;

      const hit = document.elementFromPoint(xCss, yCss);
      if (!hit) return false;
      let el = hit.nodeType === 1 ? hit : hit.parentElement;
      while (el && el.nodeType === 1) {
        if (el.matches(BLOCKED_TARGET_SEL)) return false;
        const cs = getComputedStyle(el);
        if (!touchActionAllowsPull(cs.touchAction)) return false;
        const scrollsY = isScrollOverflow(cs.overflowY) && (el.scrollHeight > el.clientHeight + 1);
        if (scrollsY && el.scrollTop > 1) return false;
        if (el !== document.documentElement && el !== document.body) {
          const scrollsX = isScrollOverflow(cs.overflowX) && (el.scrollWidth > el.clientWidth + 1);
          if (scrollsX && !scrollsY && !el.matches(PAGE_WRAPPER_SEL)) return false;
        }
        el = el.parentElement;
      }
      return true;
    } catch (_) {
      return false;
    }
  }

  bridge.onmessage = (event) => {
    const data = typeof event.data === 'string' ? event.data : '';
    if (!data.startsWith('p:')) return;
    const parts = data.split(':');
    if (parts.length !== 4) return;
    const id = parts[1];
    const xPx = Number(parts[2]);
    const yPx = Number(parts[3]);
    if (!Number.isFinite(xPx) || !Number.isFinite(yPx)) {
      bridge.postMessage('v:' + id + ':0');
      return;
    }
    const dpr = window.devicePixelRatio || 1;
    const ok = canPullFrom(xPx / dpr, yPx / dpr);
    bridge.postMessage('v:' + id + ':' + (ok ? '1' : '0'));
  };

  window.addEventListener('pageshow', (event) => {
    if (event.persisted) {
      try { bridge.postMessage('ready'); } catch (_) {}
    }
  });

  try { bridge.postMessage('ready'); } catch (_) {}
})();
""".trimIndent()
