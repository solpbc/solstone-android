// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.pl.parseJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhoneForegroundIdlePerfTest {
    private class RecordingContinuityHost : DashboardContinuityHost {
        val events = mutableListOf<String>()
        var pendingVisualCallback: Pair<Long, (Long) -> Unit>? = null

        override fun shield(hidden: Boolean) {
            events.add("shield:$hidden")
        }

        override fun pauseView() {
            events.add("pause")
        }

        override fun resumeView() {
            events.add("resume")
        }

        override fun pauseMedia() {
            events.add("pauseMedia")
        }

        override fun postVisualState(requestId: Long, onComplete: (Long) -> Unit) {
            events.add("visual:$requestId")
            pendingVisualCallback = requestId to onComplete
        }
    }

    private class RecordingReply(
        private val events: MutableList<String>,
        override val token: Any = Any(),
    ) : ContinuityReply {
        val messages = mutableListOf<String>()

        override fun postMessage(message: String) {
            messages.add(message)
            val root = parseJson(message) as Map<*, *>
            val continuity = root["continuity"] as Map<*, *>
            events.add("post:${continuity["visibility"]}:${continuity["sequence"]}")
        }
    }

    @Test
    fun dashboardContinuityPausesOnPreparedSettleAndResumesBeforeVisiblePublish() {
        val host = RecordingContinuityHost()
        val continuity = DashboardContinuity(host, preparing = true, wake = {})
        val initial = parseJson(continuity.initial()) as Map<*, *>
        val session = initial["session"] as String
        val reply = RecordingReply(host.events)

        // Document joins in preparing state -> continuity publishes sequence 2 ("preparing")
        continuity.receiveEvent(
            type = "continuity.ready",
            sessionId = session,
            id = "1",
            messageSequence = 1L,
            answers = null,
            state = null,
            reason = null,
            reply = reply,
        )
        assertTrue(continuity.participating)
        assertTrue(continuity.fenced)
        assertFalse("pause" in host.events)

        // Settling prepared with "content" pauses the detached WebView
        continuity.receiveEvent(
            type = "continuity.settled",
            sessionId = session,
            id = "2",
            messageSequence = 2L,
            answers = "2",
            state = "content",
            reason = null,
            reply = reply,
        )
        assertEquals(true, continuity.prepared)
        assertTrue(continuity.fenced)
        assertEquals(1, host.events.count { it == "pause" })

        // Presenting resumes the WebView STRICTLY BEFORE publishing visibility="visible"
        continuity.present(online = true, covered = false)
        val resumeIdx = host.events.indexOf("resume")
        val visiblePostIdx = host.events.indexOf("post:visible:3")
        assertTrue(resumeIdx >= 0, "present() must call resumeView()")
        assertTrue(visiblePostIdx > resumeIdx, "resumeView() must run before visibility=visible publish: ${host.events}")
        assertTrue(continuity.fenced, "fenced stays true until visual state callback completes")

        // Page settles visible -> postVisualStateCallback clears fenced
        continuity.receiveEvent(
            type = "continuity.settled",
            sessionId = session,
            id = "3",
            messageSequence = 3L,
            answers = "3",
            state = "content",
            reason = null,
            reply = reply,
        )
        val (reqId, cb) = requireNotNull(host.pendingVisualCallback)
        assertEquals(3L, reqId)
        cb(reqId)
        assertFalse(continuity.fenced)

        // hide() leaves the retained sheet WebView unpaused so hidden continuity JS stays live
        val pausesBeforeHide = host.events.count { it == "pause" }
        continuity.hide()
        assertEquals(pausesBeforeHide, host.events.count { it == "pause" })
        assertTrue("post:hidden:4" in host.events)
        assertTrue("pauseMedia" in host.events)
    }

    @Test
    fun dashboardContinuityDoesNotPauseOnErrorSettleOrResumeAfterRetire() {
        val host = RecordingContinuityHost()
        val continuity = DashboardContinuity(host, preparing = true, wake = {})
        val session = (parseJson(continuity.initial()) as Map<*, *>)["session"] as String
        val reply = RecordingReply(host.events)

        continuity.receiveEvent("continuity.ready", session, "1", 1L, null, null, null, reply)
        continuity.receiveEvent("continuity.settled", session, "2", 2L, "2", "error", null, reply)
        assertEquals(false, continuity.prepared)
        assertFalse("pause" in host.events)

        // Separate paused prepared continuity retired before present must never call resumeView()
        val host2 = RecordingContinuityHost()
        val continuity2 = DashboardContinuity(host2, preparing = true, wake = {})
        val session2 = (parseJson(continuity2.initial()) as Map<*, *>)["session"] as String
        val reply2 = RecordingReply(host2.events)
        continuity2.receiveEvent("continuity.ready", session2, "1", 1L, null, null, null, reply2)
        continuity2.receiveEvent("continuity.settled", session2, "2", 2L, "2", "empty", null, reply2)
        assertEquals(1, host2.events.count { it == "pause" })

        continuity2.retire()
        continuity2.present(online = true, covered = false)
        assertFalse("resume" in host2.events)
    }

    @Test
    fun preparedWebViewPausesOnSettleAndResumesOnPresent() {
        var pauses = 0
        var resumes = 0
        val gate = DashboardPreparedPauseGate(
            onPause = { pauses++ },
            onResume = { resumes++ },
        )

        // Error settle does not pause
        gate.onPreparedSettled(ok = false)
        assertEquals(0, pauses)
        assertFalse(gate.isPaused)

        // Successful prepared settle pauses once
        gate.onPreparedSettled(ok = true)
        gate.onPreparedSettled(ok = true)
        assertEquals(1, pauses)
        assertTrue(gate.isPaused)

        // Present resumes once
        gate.onPresent()
        gate.onPresent()
        assertEquals(1, resumes)
        assertFalse(gate.isPaused)

        // Retire prevents any further pause/resume
        gate.onRetire()
        gate.onPreparedSettled(ok = true)
        gate.onPresent()
        assertEquals(1, pauses)
        assertEquals(1, resumes)
    }

    @Test
    fun playServicesAvailabilityCacheHonorsTtlResetAndNeverCachesExceptions() {
        var nowMs = 1_000L
        var calls = 0
        var nextResult: Result<Boolean> = Result.success(true)
        val cache = PlayServicesAvailabilityCache(
            ttlMs = 60_000L,
            clockMs = { nowMs },
            probe = {
                calls++
                nextResult.getOrThrow()
            },
        )

        assertTrue(cache.get())
        assertEquals(1, calls)

        // Within TTL: returns cached true without re-probing
        nowMs += 59_999L
        assertTrue(cache.get())
        assertEquals(1, calls)

        // At TTL boundary: re-probes and caches false
        nowMs += 1L
        nextResult = Result.success(false)
        assertFalse(cache.get())
        assertEquals(2, calls)
        nowMs += 10_000L
        assertFalse(cache.get())
        assertEquals(2, calls)

        // Invalidate forces re-probe immediately
        cache.invalidate()
        nextResult = Result.failure(IllegalStateException("binder boom"))
        assertFailsWith<IllegalStateException> { cache.get() }
        assertEquals(3, calls)

        // Failed probe was not cached: next call probes again
        nextResult = Result.success(true)
        assertTrue(cache.get())
        assertEquals(4, calls)
    }

    @Test
    fun playServicesAvailabilityCacheDoesNotCacheStaleResultAfterConcurrentInvalidate() {
        var nowMs = 1_000L
        var calls = 0
        lateinit var cache: PlayServicesAvailabilityCache
        cache = PlayServicesAvailabilityCache(
            ttlMs = 60_000L,
            clockMs = { nowMs },
            probe = {
                calls++
                if (calls == 1) {
                    // Simulate Activity.onResume() or Retry calling invalidate() while probe #1 is in flight.
                    cache.invalidate()
                    false
                } else {
                    true
                }
            },
        )

        // Probe #1 returns its stale false to the caller, but must NOT populate the cache.
        assertFalse(cache.get())
        assertEquals(1, calls)

        // Immediate next call within TTL must re-probe and cache the fresh true result.
        nowMs += 1_000L
        assertTrue(cache.get())
        assertEquals(2, calls)
        nowMs += 1_000L
        assertTrue(cache.get())
        assertEquals(2, calls)
    }

    @Test
    fun importDisplayNameCacheReusesHitNeverCachesNullAndSwitchesItems() {
        val backing = mutableMapOf<String, String?>("item-1" to null, "item-2" to "second.txt")
        var lookups = 0
        val cache = ImportDisplayNameCache { id ->
            lookups++
            backing[id]
        }

        // Transient null is never cached
        assertNull(cache.resolve("item-1"))
        assertEquals(1, lookups)
        backing["item-1"] = "first.txt"
        assertEquals("first.txt", cache.resolve("item-1"))
        assertEquals(2, lookups)

        // Subsequent progress ticks reuse cached name
        repeat(9) { assertEquals("first.txt", cache.resolve("item-1")) }
        assertEquals(2, lookups)

        // New item replaces cached entry
        assertEquals("second.txt", cache.resolve("item-2"))
        assertEquals(3, lookups)
        assertEquals("second.txt", cache.resolve("item-2"))
        assertEquals(3, lookups)
    }

    @Test
    fun intakeStatusSnapshotPreservesAudioOffNoticeDecoration() {
        val raw = app.solstone.observer.harness.SourcesReadModel(
            observer = app.solstone.observer.harness.ObserverStatus(
                app.solstone.core.model.SourceState.ON,
                app.solstone.core.model.ReasonCode.NONE,
            ),
            sources = listOf(
                app.solstone.observer.harness.SourceStatus(
                    sourceId = "audio",
                    wish = app.solstone.observer.harness.SourceWish.On,
                    state = app.solstone.core.model.SourceState.ON,
                    reason = app.solstone.core.model.ReasonCode.NONE,
                ),
            ),
            unreadableSwitches = null,
        )
        val presented = app.solstone.observer.formfactor.phone.presentAudioOffNotice(
            raw,
            app.solstone.core.model.ReasonCode.STORAGE_FULL,
        )
        val snapshot = buildIntakeStatusSnapshot(
            backlog = app.solstone.observer.harness.HarnessBacklogStatus(
                app.solstone.observer.harness.HarnessPlStatus.Reachable(200),
                1,
                listOf("audio"),
            ),
            presentedReadModel = presented,
            rawReadModel = raw,
            awaitingMarkConfirmation = false,
            recoveryCompleted = true,
            audioAwaitingCustody = false,
            gaps = app.solstone.observer.formfactor.phone.PhoneGapStatus(),
        )
        assertTrue(
            snapshot.waiting.any {
                it.sourceId == "audio" &&
                    it.state == app.solstone.core.model.SourceState.NEEDS_ATTENTION &&
                    it.reason == app.solstone.core.model.ReasonCode.STORAGE_FULL
            },
        )
    }
}
