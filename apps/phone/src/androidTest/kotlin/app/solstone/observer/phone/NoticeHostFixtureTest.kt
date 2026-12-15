// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.core.push.NoticePending
import app.solstone.core.push.noticeCovered
import app.solstone.core.push.noticeHostUpdate
import app.solstone.core.push.noticeRead
import app.solstone.core.push.noticeSelectionConsumes
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Notice host WebMessageListener bridge on a fixture WebView:
 * visibility without tap, push-delivered selection, stale-seq / tap preemption,
 * covered-selection gate ordering, single timeout, subframe isolation, and non-blocking visible-id updates.
 */
@RunWith(AndroidJUnit4::class)
class NoticeHostFixtureTest {
    private val requests = CopyOnWriteArrayList<String>()

    private data class Fixture(val view: WebView, val port: NoticeDocumentPort)

    @Test
    fun visibleWithNoTapPublishesNullIntent() {
        val fixture = openFixture("/app/notifications/")
        try {
            onMain {
                fixture.port.pushHost(
                    visible = true,
                    intent = null,
                    id = null,
                    onReading = { _, _ -> false },
                    watch = false,
                )
            }
            val shown = awaitJs(
                fixture.view,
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
            closeFixture(fixture)
        }
    }

    @Test
    fun delayedSelectionIsDeliveredImmediatelyOverWebMessageListener() {
        val nonce = "a".repeat(32)
        val id = "b".repeat(32)
        val fixture = openFixture("/app/notifications/$id")
        val deliveries = AtomicInteger(0)
        val applied = CountDownLatch(1)
        val consumed = CountDownLatch(1)
        try {
            onMain {
                fixture.port.pushHost(
                    visible = true,
                    intent = nonce,
                    id = id,
                    onReading = { visible, selection ->
                        if (visible && selection == null) applied.countDown()
                        val match = visible && selection?.intent == nonce && selection.id == id
                        if (match) {
                            deliveries.incrementAndGet()
                            consumed.countDown()
                        }
                        match
                    },
                    timeoutMs = 5_000L,
                )
            }
            assertTrue(applied.await(3, TimeUnit.SECONDS))
            assertEquals(0, deliveries.get())
            onMain {
                fixture.view.evaluateJavascript(
                    "window.__solstoneNoticeSelection = {v:1, intent:'$nonce', id:'$id'};",
                    null,
                )
            }
            assertTrue(consumed.await(3, TimeUnit.SECONDS))
            assertEquals(1, deliveries.get())
            assertTrue(requests.none { it.contains("/view") || it.contains("/read") })
        } finally {
            closeFixture(fixture)
        }
    }

    @Test
    fun laterTapPreemptsEarlierWatchAndRejectsStaleIntent() {
        val first = "a".repeat(32)
        val second = "b".repeat(32)
        val id = "c".repeat(32)
        val fixture = openFixture("/app/notifications/$id")
        val calls = CopyOnWriteArrayList<String>()
        val appliedB = CountDownLatch(1)
        val consumedB = CountDownLatch(1)
        val timeouts = AtomicInteger(0)
        try {
            onMain {
                fixture.port.pushHost(
                    visible = true,
                    intent = first,
                    id = id,
                    onReading = { _, selection ->
                        calls.add("A:${selection?.intent}")
                        false
                    },
                    onTimeout = { timeouts.incrementAndGet() },
                    timeoutMs = 150L,
                )
                fixture.port.pushHost(
                    visible = true,
                    intent = second,
                    id = id,
                    onReading = { visible, selection ->
                        calls.add("B:${selection?.intent}")
                        if (visible && selection == null) appliedB.countDown()
                        val match = selection?.intent == second
                        if (match) consumedB.countDown()
                        match
                    },
                    onTimeout = { timeouts.incrementAndGet() },
                    timeoutMs = 5_000L,
                )
            }
            assertTrue(appliedB.await(3, TimeUnit.SECONDS))
            assertTrue(calls.none { it.startsWith("A:") })

            onMain {
                fixture.view.evaluateJavascript(
                    "window.__solstoneNoticeSelection = {v:1, intent:'$first', id:'$id'};",
                    null,
                )
            }
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline && calls.none { it == "B:$first" }) {
                Thread.sleep(20)
            }
            assertTrue(calls.any { it == "B:$first" })
            assertEquals(1L, consumedB.count)

            onMain {
                fixture.view.evaluateJavascript(
                    "window.__solstoneNoticeSelection = {v:1, intent:'$second', id:'$id'};",
                    null,
                )
            }
            assertTrue(consumedB.await(3, TimeUnit.SECONDS))
            assertTrue(calls.none { it.startsWith("A:") })
            assertEquals(0, timeouts.get())
        } finally {
            closeFixture(fixture)
        }
    }

    @Test
    fun coveredSelectionConsumesOnlyAfterAppliedUnlocksGateAndHostEventRuns() {
        val nonce = "a".repeat(32)
        val id = "b".repeat(32)
        val fixture = openFixture("/app/notifications/$id")
        val readings = CopyOnWriteArrayList<String>()
        val consumed = CountDownLatch(1)
        val pending = NoticePending(nonce, "scope", "/app/notifications/$id", navigated = true)
        var gate = noticeCovered()
        try {
            evalJs(
                fixture.view,
                """
                window.__solstoneNoticeSelection = {v:1, intent:'$nonce', id:'$id'};
                window.addEventListener('solstone:notice-host', function() {
                  var host = window.__solstoneNoticeHost;
                  if (host && host.visible === true && host.intent === '$nonce') {
                    window.__solstoneNoticeSelection = {v:1, intent:'$nonce', id:'$id'};
                  }
                });
                """.trimIndent(),
            )
            onMain {
                fixture.port.pushHost(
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
                    timeoutMs = 5_000L,
                )
            }
            assertTrue(consumed.await(3, TimeUnit.SECONDS))
            val noneAt = readings.indexOf("none")
            assertTrue("applied must unlock gate before selection consumes: $readings", noneAt >= 0)
            assertTrue(readings.indexOfLast { it == nonce } > noneAt)
        } finally {
            closeFixture(fixture)
        }
    }

    @Test
    fun watchTimesOutOnceWhenNoSelectionArrives() {
        val id = "e".repeat(32)
        val fixture = openFixture("/app/notifications/$id")
        val timeouts = AtomicInteger(0)
        val timedOut = CountDownLatch(1)
        try {
            onMain {
                fixture.port.pushHost(
                    visible = true,
                    intent = "d".repeat(32),
                    id = id,
                    onReading = { _, _ -> false },
                    onTimeout = {
                        timeouts.incrementAndGet()
                        timedOut.countDown()
                    },
                    timeoutMs = 120L,
                )
            }
            assertTrue(timedOut.await(3, TimeUnit.SECONDS))
            Thread.sleep(200)
            assertEquals(1, timeouts.get())
        } finally {
            closeFixture(fixture)
        }
    }

    @Test
    fun subframeCannotSpoofSelectionOrVisibleIdAndMainFrameUpdatesTrackAsyncChanges() {
        val idMain = "1".repeat(32)
        val idSub = "2".repeat(32)
        val fixture = openFixture(
            path = "/app/notifications/$idMain",
            html = """
                <!doctype html><html><body>
                <iframe id="sub" src="https://journal.invalid/subframe"></iframe>
                </body></html>
            """.trimIndent(),
            subframeHtml = """
                <!doctype html><html><body><script>
                window.__solstoneVisibleNoticeId = function() { return '$idSub'; };
                window.__solstoneNoticeSelection = {v:1, intent:'${"f".repeat(32)}', id:'$idSub'};
                </script></body></html>
            """.trimIndent(),
        )
        try {
            onMain { fixture.port.setVisible(true) }
            // Subframe must NOT have __solstoneNoticeApply or mutate port's lastVisibleId.
            assertEquals("false", awaitJs(fixture.view, "String(!!document.getElementById('sub').contentWindow.__solstoneNoticeApply)"))
            assertNull(fixture.port.readVisibleId())

            // Main-frame dynamic getter updates when __solstoneNoticeSelection writes null (browsing with no tap).
            evalJs(
                fixture.view,
                """
                window.__currentVis = null;
                window.__solstoneVisibleNoticeId = function() { return window.__currentVis; };
                window.__currentVis = '$idMain';
                window.__solstoneNoticeSelection = null;
                """.trimIndent(),
            )
            val deadline = System.currentTimeMillis() + 3_000
            while (System.currentTimeMillis() < deadline && fixture.port.readVisibleId() != idMain) {
                Thread.sleep(20)
            }
            assertEquals(idMain, fixture.port.readVisibleId())

            // Covering immediately hides the cached visible id.
            onMain { fixture.port.setVisible(false) }
            assertNull(fixture.port.readVisibleId())
        } finally {
            closeFixture(fixture)
        }
    }

    @Test
    fun itemHostUpdateRequiresExactItemPathAndSkipsMissingBootstrap() {
        val nonceA = "a".repeat(32)
        val idA = "1".repeat(32)
        val nonceB = "b".repeat(32)
        val idB = "2".repeat(32)
        val fixture = openFixture("/app/notifications/$idB")
        try {
            evalJs(fixture.view, noticeHostUpdate(true, nonceB, idB, seq = 1L))
            evalJs(
                fixture.view,
                "window.__hostEvents = 0; window.addEventListener('solstone:notice-host', function(){ window.__hostEvents++; });",
            )
            evalJs(fixture.view, noticeHostUpdate(true, nonceA, idA, seq = 2L))
            assertEquals(
                "true",
                evalJs(
                    fixture.view,
                    "(function(){ var h = window.__solstoneNoticeHost; return !!(h && h.visible === true && h.intent === '$nonceB' && h.id === '$idB' && window.__hostEvents === 0); })()",
                ),
            )
            evalJs(fixture.view, "history.pushState({}, '', '/app/notifications/');")
            evalJs(fixture.view, noticeHostUpdate(true, null, null, seq = 3L))
            evalJs(fixture.view, noticeHostUpdate(true, nonceB, idB, seq = 4L))
            assertEquals(
                "true",
                evalJs(
                    fixture.view,
                    "(function(){ var h = window.__solstoneNoticeHost; return !!(h && h.visible === true && h.intent === null && h.id === null && window.__hostEvents === 1); })()",
                ),
            )
            val noop = evalJs(
                fixture.view,
                "(function(){ delete window.__solstoneNoticeApply; try { ${noticeHostUpdate(true, nonceB, idB, 5L)} ${noticeHostUpdate(false, null, null, 6L)} return 'ok'; } catch (e) { return 'err:' + e; } })()",
            )
            assertEquals("\"ok\"", noop)
        } finally {
            closeFixture(fixture)
        }
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun openFixture(
        path: String = "/app/notifications/",
        html: String = "<!doctype html><html><body></body></html>",
        subframeHtml: String = "<!doctype html><html><body></body></html>",
    ): Fixture {
        requests.clear()
        val targetUrl = "https://journal.invalid$path"
        val ready = CountDownLatch(1)
        val ref = AtomicReference<Fixture>()
        onMain {
            val view = WebView(ApplicationProvider.getApplicationContext())
            view.settings.javaScriptEnabled = true
            val port = checkNotNull(installNoticeDocumentPort(view, targetUrl)) {
                "WebMessageListener + DOCUMENT_START_SCRIPT required on test device"
            }
            view.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    if (url == targetUrl) ready.countDown()
                }

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    requests.add(request.url.toString())
                    if (request.url.host == "journal.invalid") {
                        val body = if (request.url.path == "/subframe") subframeHtml else html
                        return WebResourceResponse(
                            "text/html",
                            "utf-8",
                            ByteArrayInputStream(body.toByteArray(Charsets.UTF_8)),
                        )
                    }
                    return null
                }
            }
            view.onResume()
            ref.set(Fixture(view, port))
            view.loadUrl(targetUrl)
        }
        assertTrue(ready.await(10, TimeUnit.SECONDS))
        return assertNotNull(ref.get()).let { ref.get() }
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

    private fun closeFixture(fixture: Fixture) {
        onMain {
            fixture.port.detach()
            fixture.view.destroy()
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
            if (last == "true" || last == "\"false\"" || last == "false") return last.trim('"')
            Thread.sleep(30)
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
