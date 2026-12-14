// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.push.NOTICE_HOST_BOOTSTRAP
import app.solstone.core.push.NoticePending
import app.solstone.core.push.noticeCovered
import app.solstone.core.push.noticeHostUpdate
import app.solstone.core.push.noticeRead
import app.solstone.core.push.noticeSelectionConsumes
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The notice host on a fixture WebView: visibility without a tap, a selection that arrives
 * after the page has been showing, and a later tap whose watch replaces the earlier one.
 */
@RunWith(AndroidJUnit4::class)
class NoticeHostFixtureTest {
    private val requests = CopyOnWriteArrayList<String>()

    @Test
    fun visibleWithNoTapPublishesNullIntent() {
        val view = openFixture("/app/notifications/")
        try {
            onMain {
                pushNoticeHost(
                    view,
                    visible = true,
                    intent = null,
                    id = null,
                    onReading = { _, _ -> false },
                    watch = false,
                )
            }
            val shown = awaitJs(
                view,
                """
                (function(){
                  var h = window.__solstoneNoticeHost;
                  return !!(h && h.v === 1 && h.visible === true && h.intent === null && h.id === null);
                })()
                """.trimIndent(),
            )
            assertEquals("true", shown)
            assertTrue(requests.none { it.contains("/view") || it.contains("/read") })
        } finally {
            closeFixture(view)
        }
    }

    @Test
    fun delayedSelectionIsDeliveredAndStopsTheWatch() {
        val nonce = "a".repeat(32)
        val id = "b".repeat(32)
        val view = openFixture("/app/notifications/$id")
        val deliveries = AtomicInteger(0)
        val consumed = CountDownLatch(1)
        try {
            onMain {
                pushNoticeHost(
                    view,
                    visible = true,
                    intent = nonce,
                    id = id,
                    onReading = { visible, selection ->
                        val match = visible && selection?.intent == nonce && selection.id == id
                        if (match) {
                            deliveries.incrementAndGet()
                            consumed.countDown()
                        }
                        match
                    },
                    delayMs = 40,
                    attempts = 12,
                )
            }
            Thread.sleep(200)
            assertEquals(0, deliveries.get())
            onMain {
                view.evaluateJavascript(
                    "window.__solstoneNoticeSelection = {v:1, intent:'$nonce', id:'$id'};",
                    null,
                )
            }
            assertTrue(consumed.await(3, TimeUnit.SECONDS))
            val seen = deliveries.get()
            Thread.sleep(200)
            assertEquals(seen, deliveries.get())
            assertTrue(requests.none { it.contains("/view") || it.contains("/read") })
        } finally {
            closeFixture(view)
        }
    }

    @Test
    fun laterTapCancelsTheEarlierWatch() {
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        val id = "c".repeat(32)
        val view = openFixture("/app/notifications/$id")
        val calls = CopyOnWriteArrayList<String>()
        val consumed = CountDownLatch(1)
        val timeouts = AtomicInteger(0)
        try {
            onMain {
                pushNoticeHost(
                    view,
                    visible = true,
                    intent = first,
                    id = id,
                    onReading = { _, selection ->
                        calls.add("A:${selection?.intent}")
                        false
                    },
                    onTimeout = { timeouts.incrementAndGet() },
                    delayMs = 40,
                    attempts = 8,
                )
                pushNoticeHost(
                    view,
                    visible = true,
                    intent = second,
                    id = id,
                    onReading = { _, selection ->
                        calls.add("B:${selection?.intent}")
                        val match = selection?.intent == second
                        if (match) consumed.countDown()
                        match
                    },
                    onTimeout = { timeouts.incrementAndGet() },
                    delayMs = 40,
                    attempts = 40,
                )
            }
            val reading = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < reading && calls.none { it.startsWith("B:") }) {
                Thread.sleep(40)
            }
            assertTrue(calls.any { it.startsWith("B:") })
            onMain {
                view.evaluateJavascript(
                    "window.__solstoneNoticeSelection = {v:1, intent:'$first', id:'$id'};",
                    null,
                )
            }
            val refused = System.currentTimeMillis() + 5_000
            while (System.currentTimeMillis() < refused && calls.none { it == "B:$first" }) {
                Thread.sleep(40)
            }
            assertTrue(calls.none { it.startsWith("A:") })
            assertTrue(calls.any { it == "B:$first" })
            assertEquals(1L, consumed.count)
            onMain {
                view.evaluateJavascript(
                    "window.__solstoneNoticeSelection = {v:1, intent:'$second', id:'$id'};",
                    null,
                )
            }
            assertTrue(consumed.await(3, TimeUnit.SECONDS))
            assertTrue(calls.none { it.startsWith("A:") })
            assertEquals(0, timeouts.get())
        } finally {
            closeFixture(view)
        }
    }

    @Test
    fun coveredSelectionConsumesOnlyAWriteAfterTheHostEvent() {
        val nonce = "a".repeat(32)
        val id = "b".repeat(32)
        val view = openFixture("/app/notifications/$id")
        val readings = CopyOnWriteArrayList<String>()
        val consumed = CountDownLatch(1)
        val pending = NoticePending(nonce, "scope", "/app/notifications/$id", navigated = true)
        var gate = noticeCovered()
        try {
            val armed = CountDownLatch(1)
            onMain {
                view.evaluateJavascript(
                    """
                    window.__solstoneNoticeSelection = {v:1, intent:'$nonce', id:'$id'};
                    window.addEventListener('solstone:notice-host', function() {
                      var host = window.__solstoneNoticeHost;
                      if (host && host.visible === true && host.intent === '$nonce') {
                        window.__solstoneNoticeSelection = {v:1, intent:'$nonce', id:'$id'};
                      }
                    });
                    """.trimIndent(),
                ) { armed.countDown() }
            }
            assertTrue(armed.await(5, TimeUnit.SECONDS))
            onMain {
                pushNoticeHost(
                    view,
                    visible = true,
                    intent = nonce,
                    id = id,
                    onReading = { visible, selection ->
                        readings.add(selection?.intent ?: "none")
                        gate = if (!visible) noticeCovered() else noticeRead(gate, true, selection != null)
                        val did = noticeSelectionConsumes(gate, visible, pending, selection)
                        if (did) consumed.countDown()
                        did
                    },
                    delayMs = 40,
                    attempts = 8,
                )
            }
            assertTrue(consumed.await(3, TimeUnit.SECONDS))
            val noneAt = readings.indexOf("none")
            assertTrue(noneAt >= 0)
            assertTrue(readings.indexOfLast { it == nonce } > noneAt)
            assertTrue(requests.none { it.contains("/view") || it.contains("/read") })
        } finally {
            closeFixture(view)
        }
    }

    @Test
    fun watchTimesOutWhenNoSelectionArrives() {
        val id = "e".repeat(32)
        val view = openFixture("/app/notifications/$id")
        val timeouts = AtomicInteger(0)
        val timedOut = CountDownLatch(1)
        try {
            onMain {
                pushNoticeHost(
                    view,
                    visible = true,
                    intent = "d".repeat(32),
                    id = id,
                    onReading = { _, _ -> false },
                    onTimeout = {
                        timeouts.incrementAndGet()
                        timedOut.countDown()
                    },
                    delayMs = 40,
                    attempts = 2,
                )
            }
            assertTrue(timedOut.await(3, TimeUnit.SECONDS))
            Thread.sleep(200)
            assertEquals(1, timeouts.get())
        } finally {
            closeFixture(view)
        }
    }

    @Test
    fun itemHostUpdateRequiresExactItemPathAndSkipsMissingBootstrap() {
        val nonceA = "a".repeat(32)
        val idA = "1".repeat(32)
        val nonceB = "b".repeat(32)
        val idB = "2".repeat(32)
        val view = openFixture("/app/notifications/$idB")
        try {
            // Valid item B applies; stale item A skips without clobbering B or firing an event.
            evalJs(view, noticeHostUpdate(true, nonceB, idB))
            evalJs(
                view,
                "window.__hostEvents = 0; window.addEventListener('solstone:notice-host', function(){ window.__hostEvents++; });",
            )
            evalJs(view, noticeHostUpdate(true, nonceA, idA))
            assertEquals(
                "true",
                evalJs(
                    view,
                    "(function(){ var h = window.__solstoneNoticeHost; return !!(h && h.visible === true && h.intent === '$nonceB' && h.id === '$idB' && window.__hostEvents === 0); })()",
                ),
            )

            // On the list route, neutral null-intent update clears host and late item B is rejected.
            evalJs(view, "history.pushState({}, '', '/app/notifications/');")
            evalJs(view, noticeHostUpdate(true, null, null))
            evalJs(view, noticeHostUpdate(true, nonceB, idB))
            assertEquals(
                "true",
                evalJs(
                    view,
                    "(function(){ var h = window.__solstoneNoticeHost; return !!(h && h.visible === true && h.intent === null && h.id === null && window.__hostEvents === 1); })()",
                ),
            )

            // Guarded item and neutral updates are silent no-ops if bootstrap has not defined __solstoneNoticeApply.
            val noop = evalJs(
                view,
                "(function(){ delete window.__solstoneNoticeApply; try { ${noticeHostUpdate(true, nonceB, idB)} ${noticeHostUpdate(false, null, null)} return 'ok'; } catch (e) { return 'err:' + e; } })()",
            )
            assertEquals("\"ok\"", noop)
            assertTrue(requests.none { it.contains("/view") || it.contains("/read") })
        } finally {
            closeFixture(view)
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun openFixture(path: String = "/app/notifications/"): WebView {
        requests.clear()
        val targetUrl = "https://journal.invalid$path"
        val ready = CountDownLatch(1)
        val ref = AtomicReference<WebView>()
        onMain {
            val view = WebView(ApplicationProvider.getApplicationContext())
            view.settings.javaScriptEnabled = true
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (url == targetUrl) {
                        view.evaluateJavascript(NOTICE_HOST_BOOTSTRAP) { ready.countDown() }
                    }
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    requests.add(request.url.toString())
                    if (request.url.host == "journal.invalid") {
                        return WebResourceResponse(
                            "text/html",
                            "utf-8",
                            ByteArrayInputStream("<!doctype html><html><body></body></html>".toByteArray(Charsets.UTF_8)),
                        )
                    }
                    return null
                }
            }
            view.onResume()
            ref.set(view)
            view.loadUrl(targetUrl)
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        return ref.get()
    }

    private fun evalJs(view: WebView, expression: String): String {
        val latch = CountDownLatch(1)
        val value = AtomicReference("")
        onMain {
            view.evaluateJavascript(expression) {
                value.set(it ?: "")
                latch.countDown()
            }
        }
        assertTrue(latch.await(5, TimeUnit.SECONDS))
        return value.get()
    }

    private fun closeFixture(view: WebView) {
        onMain {
            pushNoticeHost(
                view,
                visible = false,
                intent = null,
                id = null,
                onReading = { _, _ -> false },
                watch = false,
            )
            view.destroy()
        }
    }

    private fun awaitJs(view: WebView, expression: String, timeoutMs: Long = 5_000): String {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            val latch = CountDownLatch(1)
            val value = AtomicReference("")
            onMain {
                view.evaluateJavascript(expression) {
                    value.set(it ?: "")
                    latch.countDown()
                }
            }
            latch.await(2, TimeUnit.SECONDS)
            last = value.get()
            if (last == "true") return last
            Thread.sleep(40)
        }
        return last
    }

    private fun onMain(block: () -> Unit) {
        val error = AtomicReference<Throwable>()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                block()
            } catch (thrown: Throwable) {
                error.set(thrown)
            }
        }
        error.get()?.let { throw it }
    }
}
