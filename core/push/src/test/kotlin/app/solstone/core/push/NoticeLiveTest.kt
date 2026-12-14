// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PushKeyAccess
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoticeLiveTest {
    @Test
    fun reviewRestartIntoReplacedHistory() {
        val k = kit()
        k.lane.applyBound(scopeName, 0, null, changes("g1", 12, items = listOf(upsert(idA, 12))), true)
        val tag = k.poster.posts.single().tag
        val resumed = kit(file = k.storeFile, transport = { p ->
            if (p == NOTICE_PAGE_PATH || p == NOTICE_PROBE_LIST) NoticeFetch(200, page(1, generation = "g2", items = listOf(row(idA, 1))))
            else script(p, changes("g2", 1, links = null))
        })
        resumed.lane.step()
        assertEquals("g2", resumed.store.read().generation)
        assertEquals(listOf(tag), resumed.poster.cancels)
        assertTrue(resumed.poster.posts.isEmpty())
    }

    @Test
    fun reviewMixedGenerationPagesAreNotApplied() {
        val k = kit()
        k.lane.applyBound(scopeName, 0, null, changes("g1", 12, items = listOf(upsert(idA, 12))), true)
        val resumed = kit(file = k.storeFile, transport = { p ->
            when {
                p == NOTICE_PAGE_PATH -> NoticeFetch(200, page(1, generation = "g2", cursor = "more"))
                p.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(2, generation = "g3", items = listOf(row(idA, 1))))
                else -> script(p, changes("g1", 12))
            }
        })
        assertEquals(2_000L, resumed.lane.step())
        assertEquals("g1", resumed.store.read().generation)
        assertEquals(12L, resumed.store.read().items[idA]?.revision)
        assertEquals(true, resumed.store.read().items[idA]?.outstanding)
        assertTrue(resumed.poster.cancels.isEmpty())
        assertTrue(resumed.poster.posts.isEmpty())
    }

    @Test
    fun reviewFirstSealBeforeFirstWait() {
        val k = kit()
        k.lane.onSealed(title, bodyText, noticeLivePath(idA))
        k.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        assertEquals(1, k.poster.posts.size)
    }

    @Test
    fun reviewCancelBeforeFlag() {
        val k = kit()
        k.lane.onSealed(title, bodyText, noticeLivePath(idA))
        val tag = k.poster.posts.single().tag
        k.lane.onSealed(title, bodyText, noticeLivePath(idB))
        k.lane.applyBound(scopeName, 0, null, changes("g1", 3, links = null, items = listOf(cancel(idA, 3))), false)
        assertEquals(listOf(tag), k.poster.cancels)
    }

    @Test
    fun reviewGapSameGeneration() {
        val k = kit()
        k.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idB, 2))), true)
        assertEquals(1, k.poster.posts.size)
        k.lane.applyBound(scopeName, 0, "g1", changes("g1", 8, reset = true), true)
        assertEquals(0, k.poster.cancels.size)
    }

    @Test
    fun reviewMismatchedDetail() {
        val k = kit(transport = { NoticeFetch(200, detail(idB)) })
        k.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        assertEquals(0, k.poster.posts.size)
    }

    @Test
    fun reviewSnapshotAfterLiveRead() {
        val k = kit()
        k.lane.applyBound(scopeName, 0, null, changes("g1", 12, items = listOf(upsert(idA, 12))), true)
        val tag = k.poster.posts.single().tag
        val resumed = kit(file = k.storeFile, transport = { p ->
            if (p == NOTICE_PAGE_PATH) NoticeFetch(200, page(13, items = listOf(row(idA, 1, read = true))))
            else script(p, changes("g1", 13))
        })
        resumed.lane.step()
        assertEquals(listOf(tag), resumed.poster.cancels)
    }

    private val scopeName = "instance\nfinger"
    private val idA = hex(1)
    private val idB = hex(2)
    private val title = "TITLE_SENTINEL_ZZ"
    private val bodyText = "BODY_SENTINEL_ZZ"

    @Test
    fun packedTwentyEightAndMinusOne() {
        val decision = decodeNoticeDecision(28)
        assertEquals(NoticeEffect.Local, decision?.effect)
        assertEquals(true, decision?.accept)
        assertEquals(true, decision?.remember)
        assertNull(decodeNoticeDecision(-1))
    }

    @Test
    fun liveFactPostsTwentyEightOnce() {
        val seen = mutableListOf<NoticeFact>()
        val kit = kit(decide = { fact ->
            seen += fact
            if (fact.settled == 0 && fact.outstanding == 0) {
                assertEquals(0, fact.scopeChanged)
                assertEquals(1, fact.sameScope)
                assertEquals(3, fact.revision)
                assertEquals(0, fact.arrival)
                assertEquals(0, fact.disposition)
                assertEquals(1, fact.alert)
                assertEquals(0, fact.read)
                assertEquals(0, fact.explicitUnread)
                assertEquals(1, fact.permission)
                assertEquals(1, fact.preference)
                assertEquals(0, fact.foreground)
                28
            } else {
                8
            }
        })
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 4, items = listOf(upsert(idA, 4))), true)
        assertEquals(1, kit.poster.posts.size)
        assertEquals(noticeTag(scopeName, noticeLivePath(idA)), kit.poster.posts.single().tag)
        assertEquals(4L, kit.store.read().items[idA]?.revision)
        kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 5, items = listOf(upsert(idA, 4))), true)
        assertEquals(1, kit.poster.posts.size)
        assertEquals(1, seen.count { it.settled == 0 && it.outstanding == 0 && it.arrival == NOTICE_ARRIVAL_LIVE })
    }

    @Test
    fun oneWaitUsesTwentyAndIgnoresTheSheet() {
        var second: Boolean? = null
        var inWait = false
        val holder = arrayOfNulls<NoticeLane>(1)
        val kit = kit(
            visibleRaw = {
                if (inWait) error("wait read the sheet")
                null
            },
            transport = { path ->
                if (path.contains("/changes?")) {
                    inWait = true
                    second = holder[0]!!.beginWait()
                    inWait = false
                }
                script(path, changes("g1", 3))
            },
        )
        holder[0] = kit.lane
        assertNull(kit.lane.step())
        assertEquals(false, second)
        val changes = kit.transport.paths.filter { it.contains("/changes?") }
        assertEquals(1, changes.size)
        assertTrue(changes.single().contains("wait=20"))
        assertTrue(changes.single().contains("since="))
        assertTrue(kit.transport.paths.none { requestsViewOrRead(it) })
    }

    @Test
    fun unsupportedDoesNotWaitAndOfflineBacksOff() {
        val offline = kit(transport = { path ->
            if (path == NOTICE_PROBE_LIST) NoticeFetch(500, null) else error(path)
        })
        assertEquals(2_000L, offline.lane.step())
        assertTrue(offline.transport.paths.none { it.contains("/changes?") })

        val missing = kit(transport = { path ->
            if (path == NOTICE_PROBE_LIST) NoticeFetch(404, null) else error(path)
        })
        assertEquals(NOTICE_PARK_MS, missing.lane.step())
        val missingProbes = missing.transport.paths.size
        assertEquals(NOTICE_PARK_MS, missing.lane.step())
        assertEquals(missingProbes, missing.transport.paths.size)
        missing.lane.resume()
        assertEquals(NOTICE_PARK_MS, missing.lane.step())
        assertEquals(missingProbes + 1, missing.transport.paths.size)
        assertTrue(missing.transport.paths.none { it.contains("/changes?") })

        val other = kit(transport = { path ->
            if (path == NOTICE_PROBE_LIST) NoticeFetch(200, """{"protocol_version":2}""") else error(path)
        })
        assertEquals(NOTICE_PARK_MS, other.lane.step())
        val otherProbes = other.transport.paths.size
        assertEquals(NOTICE_PARK_MS, other.lane.step())
        assertEquals(otherProbes, other.transport.paths.size)
        assertTrue(other.transport.paths.none { it.contains("/changes?") })
    }

    @Test
    fun parkedPreferenceDoesNotProbeUntilReenabled() {
        var now = 0L
        var preference = false
        val kit = kit(
            preference = { preference },
            now = { now },
            transport = { path -> script(path, changes("g1", 1)) },
        )
        assertEquals(NOTICE_PARK_MS, kit.lane.step())
        assertTrue(kit.transport.paths.isEmpty())
        for (elapsed in listOf(2_000L, 4_000L, 30_000L)) {
            now = elapsed
            assertEquals(NOTICE_PARK_MS, kit.lane.step())
        }
        assertTrue(kit.transport.paths.isEmpty())
        preference = true
        assertNull(kit.lane.step())
        assertEquals(1, kit.transport.paths.count { it.contains("/changes?") })
    }

    @Test
    fun malformedChangesBacksOffInsteadOfSpinning() {
        val kit = kit(transport = { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(1))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                path.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(1))
                path.contains("/changes?") -> NoticeFetch(200, "nope")
                else -> error(path)
            }
        })
        assertEquals(2_000L, kit.lane.step())
        assertEquals(1, kit.transport.paths.count { it.contains("/changes?") })
        assertEquals(2_000L, kit.lane.step())
        assertEquals(1, kit.transport.paths.count { it.contains("/changes?") })
    }

    @Test
    fun wakeAlreadySetDoesNotWaitOutThePark() {
        val lock = Object()
        val kicked = java.util.concurrent.atomic.AtomicBoolean(true)
        val started = System.nanoTime()
        noticeAwait(lock, kicked, NOTICE_PARK_MS)
        assertTrue(System.nanoTime() - started < 500_000_000L)
        assertFalse(kicked.get())
    }

    @Test
    fun readyFailureStillReconciles() {
        val kit = kit(transport = { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(10))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(500, "no")
                path.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(10, items = listOf(row(idA, 9, alert = true))))
                path.contains("/changes?") -> NoticeFetch(200, changes("g1", 10))
                else -> error(path)
            }
        })
        assertNull(kit.lane.step())
        assertTrue(kit.transport.paths.any { it.startsWith(NOTICE_PAGE_PATH) })
        assertTrue(kit.poster.posts.isEmpty())
        assertEquals(10L, kit.store.read().since)
    }

    @Test
    fun apiWithoutPageCancelsAndDoesNotPost() {
        val kit = kit()
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 2, links = true, items = listOf(upsert(idA, 2), upsert(idB, 2))), true)
        assertEquals(2, kit.poster.posts.size)
        kit.poster.posts.clear()
        kit.lane.applyBound(
            scopeName,
            0,
            "g1",
            changes("g1", 3, links = null, items = listOf(upsert(idA, 3), cancel(idB, 3))),
            false,
        )
        assertTrue(kit.poster.posts.isEmpty())
        assertTrue(kit.poster.cancels.contains(noticeTag(scopeName, noticeLivePath(idB))))
        assertFalse(kit.store.read().links)
    }

    @Test
    fun twoItemRevisionsAndFirstPageCursor() {
        val kit = kit()
        kit.lane.applyBound(
            scopeName,
            0,
            null,
            changes("g1", 12, items = listOf(upsert(idA, 11), upsert(idB, 12))),
            true,
        )
        assertEquals(2, kit.poster.posts.size)
        assertEquals(11L, kit.store.read().items[idA]?.revision)
        assertEquals(12L, kit.store.read().items[idB]?.revision)
        assertEquals(12L, kit.store.read().since)

        val paged = kit(transport = { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(10))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, page(10, cursor = "next", items = listOf(row(idB, 8))))
                path.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(14, items = listOf(row(idA, 9, read = true))))
                path.contains("/changes?") -> {
                    assertTrue(path.contains("since=10"))
                    assertFalse(path.contains("since=14"))
                    NoticeFetch(200, changes("g1", 10))
                }
                else -> error(path)
            }
        })
        paged.store.edit { memory ->
            val tag = noticeTag(scopeName, noticeLivePath(idA))
            memory.copy(
                scope = scopeName,
                items = mapOf(idA to NoticeRef(idA, 4, settled = true, outstanding = true, tag = tag, order = 1)),
            ) to Unit
        }
        assertNull(paged.lane.step())
        assertTrue(paged.poster.cancels.contains(noticeTag(scopeName, noticeLivePath(idA))))
        assertTrue(paged.poster.posts.isEmpty())
    }

    @Test
    fun reconnectClearsTheReadAndKeepsTheOlderUnread() {
        val idC = hex(3)
        val tagA = noticeTag(scopeName, noticeLivePath(idA))
        val tagB = noticeTag(scopeName, noticeLivePath(idB))
        val tagC = noticeTag(scopeName, noticeLivePath(idC))
        val kit = kit(transport = { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(10))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, page(10, cursor = "next", items = listOf(row(idA, 9))))
                path.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(14))
                path.endsWith("/$idB") -> NoticeFetch(200, detail(idB))
                path.endsWith("/$idC") -> NoticeFetch(500, null)
                path.contains("/changes?") -> {
                    assertTrue(path.contains("since=10"))
                    assertFalse(path.contains("since=14"))
                    NoticeFetch(200, changes("g1", 12, items = listOf(cancel(idA, 12))))
                }
                else -> error(path)
            }
        })
        kit.store.edit { memory ->
            memory.copy(
                scope = scopeName,
                items = mapOf(
                    idA to NoticeRef(idA, 4, settled = true, outstanding = true, tag = tagA, order = 3),
                    idB to NoticeRef(idB, 3, settled = true, outstanding = true, tag = tagB, order = 1),
                    idC to NoticeRef(idC, 2, settled = true, outstanding = true, tag = tagC, order = 2),
                ),
            ) to Unit
        }
        assertNull(kit.lane.step())
        val detailB = kit.transport.paths.indexOfFirst { it.endsWith("/$idB") }
        val detailC = kit.transport.paths.indexOfFirst { it.endsWith("/$idC") }
        val changes = kit.transport.paths.indexOfFirst { it.contains("/changes?") }
        assertTrue(detailB >= 0 && detailC >= 0 && changes > detailB && changes > detailC)
        assertTrue(kit.poster.posts.isEmpty())
        assertEquals(listOf(tagA), kit.poster.cancels)
        assertEquals(false, kit.store.read().items[idA]?.outstanding)
        assertEquals(true, kit.store.read().items[idB]?.outstanding)
        assertEquals(true, kit.store.read().items[idC]?.outstanding)
        assertEquals(12L, kit.store.read().since)
    }

    @Test
    fun foregroundIsTheShownNoticeAndBothOrdersPostOnce() {
        // A load-target URL is not a visible detail. Both arrivals post.
        val kit = kit()
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        assertEquals(1, kit.poster.posts.size)
        kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 3, items = listOf(upsert(idB, 3))), true)
        assertEquals(2, kit.poster.posts.size)
        assertEquals(true, kit.store.read().items[idB]?.settled)
        kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 4, items = listOf(upsert(idB, 4))), true)
        assertEquals(2, kit.poster.posts.size)

        val liveThenSealed = kit()
        liveThenSealed.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        assertTrue(liveThenSealed.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        assertEquals(1, liveThenSealed.poster.posts.size)

        val sealedThenLive = kit()
        sealedThenLive.lane.applyBound(scopeName, 0, null, changes("g1", 1, items = emptyList()), true)
        assertTrue(sealedThenLive.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        sealedThenLive.lane.applyBound(scopeName, 0, "g1", changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        assertEquals(1, sealedThenLive.poster.posts.size)
        assertTrue(sealedThenLive.transport.paths.none { requestsViewOrRead(it) })
    }

    @Test
    fun visibleSampleRunsOncePerInterruptingBatchAndSuppressesOnlyMatchingId() {
        var samples = 0
        val kit = kit(
            visibleRaw = {
                samples += 1
                jsId(idA)
            },
            transport = { path ->
                script(path, changes("g1", 3, items = listOf(upsert(idA, 3), upsert(idB, 3))))
            },
        )
        assertNull(kit.lane.step())
        assertEquals(1, samples)
        assertEquals(listOf(noticeLivePath(idB)), kit.poster.posts.map { it.openPath })
        assertEquals(true, kit.store.read().items[idA]?.settled)
        assertEquals(false, kit.store.read().items[idA]?.outstanding)
        assertEquals(true, kit.store.read().items[idB]?.outstanding)
        assertEquals(3L, kit.store.read().since)
    }

    @Test
    fun sealedDuringBlockedChangesReadCompletesBeforeChangesUnblocks() {
        val inChanges = CountDownLatch(1)
        val releaseChanges = CountDownLatch(1)
        var samples = 0
        val kit = kit(
            visibleRaw = {
                samples += 1
                "null"
            },
            transport = { path ->
                if (path.contains("/changes?")) {
                    inChanges.countDown()
                    assertTrue(releaseChanges.await(5, TimeUnit.SECONDS))
                }
                script(path, changes("g1", 2))
            },
        )
        val worker = Thread { kit.lane.step() }
        worker.start()
        assertTrue(inChanges.await(5, TimeUnit.SECONDS))
        assertTrue(kit.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        // Posted before the blocked /changes read returned, without cancelling /changes.
        assertEquals(1, samples)
        assertEquals(0, kit.transport.cancelCount)
        assertEquals(listOf(noticeLivePath(idA)), kit.poster.posts.map { it.openPath })
        releaseChanges.countDown()
        worker.join(5_000)

        val supInChanges = CountDownLatch(1)
        val supRelease = CountDownLatch(1)
        val suppressed = kit(
            visibleRaw = { jsId(idA) },
            transport = { path ->
                if (path.contains("/changes?")) {
                    supInChanges.countDown()
                    assertTrue(supRelease.await(5, TimeUnit.SECONDS))
                }
                script(path, changes("g1", 2))
            },
        )
        val supWorker = Thread { suppressed.lane.step() }
        supWorker.start()
        assertTrue(supInChanges.await(5, TimeUnit.SECONDS))
        assertTrue(suppressed.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        assertTrue(suppressed.poster.posts.isEmpty())
        assertEquals(true, suppressed.store.read().items[idA]?.settled)
        assertEquals(false, suppressed.store.read().items[idA]?.outstanding)
        assertEquals(0, suppressed.transport.cancelCount)
        supRelease.countDown()
        supWorker.join(5_000)
    }

    @Test
    fun sealedWhileWorkerIsParkedOrBackedOffPostsImmediately() {
        val parked = kit(
            visibleRaw = { "null" },
            transport = { NoticeFetch(404, null) },
        )
        assertEquals(NOTICE_PARK_MS, parked.lane.step())
        assertTrue(parked.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        assertEquals(listOf(noticeLivePath(idA)), parked.poster.posts.map { it.openPath })

        val backedOff = kit(
            visibleRaw = { jsId(idA) },
            transport = { NoticeFetch(503, null) },
        )
        assertEquals(NOTICE_BACKOFF_MIN_MS, backedOff.lane.step())
        assertTrue(backedOff.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        assertTrue(backedOff.poster.posts.isEmpty())
        assertEquals(true, backedOff.store.read().items[idA]?.settled)
    }

    @Test
    fun nonInterruptingArrivalsNeverSampleVisibleId() {
        var samples = 0
        val kit = kit(
            visibleRaw = {
                samples += 1
                jsId(idA)
            },
            transport = { path ->
                when {
                    path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(1))
                    path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                    path == NOTICE_PAGE_PATH -> NoticeFetch(200, page(1, items = listOf(row(idA, 1, alert = true))))
                    path.contains("/changes?") -> NoticeFetch(200, changes("g1", 1))
                    path.endsWith("/$idB") -> NoticeFetch(200, detail(idB, read = true))
                    path.startsWith("/api/notifications/") -> NoticeFetch(200, detail(path.substringAfterLast('/')))
                    else -> error(path)
                }
            },
        )
        // Snapshot catch-up does not sample.
        assertNull(kit.lane.step())
        // reset: true does not sample.
        kit.lane.applyBound(scopeName, 0, "g1", changes("g2", 2, reset = true, items = listOf(upsert(idA, 2))), true)
        // links = false does not sample.
        kit.lane.applyBound(scopeName, 0, "g2", changes("g2", 3, links = false, items = listOf(upsert(idA, 3))), true)
        // pageReady = false does not sample.
        kit.lane.applyBound(scopeName, 0, "g2", changes("g2", 4, links = true, items = listOf(upsert(idA, 4))), false)
        // alert = false, cancel, and read = true do not sample.
        kit.lane.applyBound(
            scopeName,
            0,
            "g2",
            changes("g2", 5, links = true, items = listOf(upsert(idA, 5, alert = false), cancel(idA, 5), upsert(idB, 5))),
            true,
        )
        assertEquals(0, samples)
        // Already-settled sealed arrival does not sample.
        val settledKit = kit(visibleRaw = {
            samples += 1
            "null"
        })
        settledKit.store.edit { memory ->
            memory.copy(
                scope = scopeName,
                items = mapOf(idA to NoticeRef(idA, 1, settled = true, outstanding = false, tag = "", order = 1)),
            ) to Unit
        }
        assertTrue(settledKit.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        assertEquals(0, samples)
    }

    @Test
    fun pageDeactivatedMidSamplePosts() {
        val active = java.util.concurrent.atomic.AtomicBoolean(true)
        val kit = kit(
            visibleRaw = {
                active.set(false)
                if (active.get()) jsId(idA) else null
            },
            transport = { path -> script(path, changes("g1", 3, items = listOf(upsert(idA, 3)))) },
        )
        assertNull(kit.lane.step())
        assertEquals(1, kit.poster.posts.size)
        assertEquals(true, kit.store.read().items[idA]?.outstanding)
    }

    @Test
    fun scopeOrEpochChangeDuringVisibleSampleDropsWithoutLegacyFallback() {
        // Live batch dropped when pairing changes during visibleRaw.
        var liveScope = scopeName
        val liveBox = arrayOfNulls<Kit>(1)
        val liveKit = kit(
            scope = { liveScope },
            visibleRaw = {
                liveScope = "other-scope"
                liveBox[0]!!.lane.pairingChanged()
                jsId(idA)
            },
        )
        liveBox[0] = liveKit
        assertFalse(liveKit.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2))), true))
        assertTrue(liveKit.poster.posts.isEmpty())
        assertEquals("other-scope", liveKit.store.read().scope)
        assertNull(liveKit.store.read().items[idA])

        // Sealed receipt dropped on scope change during visibleRaw, and PushMessageHandler does NOT fall back.
        val key = ByteArray(32) { 9 }
        val open = noticeLivePath(idA)
        val envelope = seal(key, """{"v":1,"title":"$title","body":"$bodyText","open":"$open"}""")
        var sealedScope = scopeName
        val sealedBox = arrayOfNulls<Kit>(1)
        val sealedKit = kit(
            scope = { sealedScope },
            visibleRaw = {
                sealedScope = "other-scope"
                sealedBox[0]!!.lane.pairingChanged()
                "null"
            },
        )
        sealedBox[0] = sealedKit
        val legacyCalls = mutableListOf<String?>()
        val msgHandler = handler(key, { _, _, _, openPath -> legacyCalls += openPath }) { t, b, p ->
            sealedKit.lane.onSealed(t, b, p)
        }
        msgHandler.onMessage(envelope, true)
        assertTrue(sealedKit.poster.posts.isEmpty())
        assertTrue(legacyCalls.isEmpty())
        assertNull(sealedKit.store.read().items[idA])

        // Empty scope on a valid item path also returns true so PushMessageHandler never falls back.
        val emptyKit = kit(scope = { "" })
        val emptyLegacy = mutableListOf<String?>()
        val emptyHandler = handler(key, { _, _, _, openPath -> emptyLegacy += openPath }) { t, b, p ->
            emptyKit.lane.onSealed(t, b, p)
        }
        emptyHandler.onMessage(envelope, true)
        assertTrue(emptyKit.poster.posts.isEmpty())
        assertTrue(emptyLegacy.isEmpty())
    }

    @Test
    fun concurrentLiveAndSealedOverlappingInVisibleRawPostOnce() {
        val bothSampling = CountDownLatch(2)
        val releaseSample = CountDownLatch(1)
        val kit = kit(
            visibleRaw = {
                bothSampling.countDown()
                assertTrue(releaseSample.await(5, TimeUnit.SECONDS))
                "null"
            },
        )
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 1, items = emptyList()), true)
        val live = Thread {
            kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        }
        val sealed = Thread {
            kit.lane.onSealed(title, bodyText, noticeLivePath(idA))
        }
        live.start()
        sealed.start()
        assertTrue(bothSampling.await(5, TimeUnit.SECONDS))
        releaseSample.countDown()
        live.join(5_000)
        sealed.join(5_000)
        assertEquals(1, kit.poster.posts.size)
        assertEquals(true, kit.store.read().items[idA]?.settled)
    }

    @Test
    fun quotedVisibleIdSuppressesAndUnknownDefaultsEligible() {
        val raw = jsId(idA)
        assertEquals(idA, noticeVisibleId(raw))
        assertNotEquals(idA, raw)
        assertNull(noticeVisibleId(null))
        assertNull(noticeVisibleId("null"))
        assertNull(noticeVisibleId("{bad"))
        assertNull(noticeVisibleId(jsId(idA.dropLast(1))))
        val upper = hex(10).uppercase()
        assertNotEquals(hex(10), upper)
        assertNull(noticeVisibleId(jsId(upper)))

        val suppressed = kit(
            visibleRaw = { raw },
            transport = { path -> script(path, changes("g1", 3, items = listOf(upsert(idA, 3)))) },
        )
        assertNull(suppressed.lane.step())
        assertTrue(suppressed.poster.posts.isEmpty())
        assertEquals(true, suppressed.store.read().items[idA]?.settled)

        for (unknown in listOf<() -> String?>({ null }, { "null" }, { jsId(upper) }, { jsId(idA.dropLast(1)) }, { throw IllegalStateException("eval failed") })) {
            val missed = kit(
                visibleRaw = unknown,
                transport = { path -> script(path, changes("g1", 3, items = listOf(upsert(idA, 3)))) },
            )
            assertNull(missed.lane.step())
            assertEquals(1, missed.poster.posts.size)
        }
    }

    @Test
    fun downgradeClearsTheFlagAndWithholdsTheNextAlert() {
        val kit = kit()
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 1, links = true, items = emptyList()), true)
        assertTrue(kit.store.read().links)
        for (links in listOf<Any?>(false, null, "yes")) {
            kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 2, links = links, items = listOf(upsert(idA, 2))), true)
            assertFalse(kit.store.read().links)
        }
        assertTrue(kit.poster.posts.isEmpty())
        assertTrue(kit.lane.onSealed(title, bodyText, noticeLivePath(idA)))
        val posted = kit.poster.posts.single()
        assertEquals(noticeSealedTag(scopeName, noticeLivePath(idA)), posted.tag)
        assertEquals(noticeLivePath(idA), posted.openPath)
        kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 3, links = false, items = listOf(cancel(idA, 3))), false)
        assertEquals(listOf(posted.tag), kit.poster.cancels)
    }

    @Test
    fun alertMustBeBooleanAndCancelStillClears() {
        val kit = kit()
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 1, items = listOf(upsert(idB, 1))), true)
        val raw = """{"protocol_version":1,"generation":"g1","revision":2,"reset":false,"sealed_notice_links":true,"items":[{"id":"$idA","revision":2,"op":"upsert"},{"id":"$idA","revision":2,"op":"upsert","alert":"true"},{"id":"$idB","revision":2,"op":"cancel","alert":false}]}"""
        kit.lane.applyBound(scopeName, 0, "g1", raw, true)
        assertEquals(1, kit.poster.posts.size)
        assertTrue(kit.poster.cancels.contains(noticeTag(scopeName, noticeLivePath(idB))))
    }

    @Test
    fun resetPostsNothingAndTheNextGenerationPostsOnce() {
        val kit = kit(transport = { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(8, generation = "g2"))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                path.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(8, generation = "g2"))
                path.contains("/changes?") -> {
                    assertTrue(path.contains("generation=g2"))
                    assertFalse(path.contains("generation=g1"))
                    NoticeFetch(200, changes("g2", 9))
                }
                path.startsWith("/api/notifications/") -> NoticeFetch(200, detail(path.substringAfterLast('/'), generation = "g2"))
                else -> error(path)
            }
        })
        kit.lane.applyBound(
            scopeName,
            0,
            null,
            changes("g2", 7, reset = true, items = listOf(upsert(idA, 7))),
            true,
        )
        assertTrue(kit.poster.posts.isEmpty())
        assertEquals("g2", kit.store.read().generation)
        kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 8, items = listOf(upsert(idA, 8))), true)
        assertTrue(kit.poster.posts.isEmpty())
        assertNull(kit.lane.step())
        kit.lane.applyBound(scopeName, 0, "g2", changes("g2", 9, items = listOf(upsert(idA, 9))), true)
        assertEquals(1, kit.poster.posts.size)
    }

    @Test
    fun detailFailureHoldsTheCursorAndMissingDoesNotPost() {
        var fail = true
        val kit = kit(transport = { path ->
            if (path.endsWith("/$idA")) {
                if (fail) NoticeFetch(null, null) else NoticeFetch(200, detail(idA))
            } else {
                error(path)
            }
        })
        val body = changes("g1", 6, items = listOf(upsert(idA, 6)))
        assertTrue(kit.lane.applyBound(scopeName, 0, null, body, true))
        assertTrue(kit.poster.posts.isEmpty())
        assertNull(kit.store.read().items[idA])
        assertEquals(0L, kit.store.read().since)
        fail = false
        assertFalse(kit.lane.applyBound(scopeName, 0, null, body, true))
        assertEquals(1, kit.poster.posts.size)
        assertEquals(true, kit.store.read().items[idA]?.settled)

        val missing = kit(transport = { NoticeFetch(404, null) })
        missing.lane.applyBound(scopeName, 0, null, body, true)
        assertTrue(missing.poster.posts.isEmpty())
        assertTrue(missing.store.read().items[idA]?.outstanding != true)
    }

    @Test
    fun explicitUnreadStaysAndReadClearsOnlyThatId() {
        val kit = kit()
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2), upsert(idB, 2))), true)
        val tagA = noticeTag(scopeName, noticeLivePath(idA))
        val tagB = noticeTag(scopeName, noticeLivePath(idB))
        kit.poster.cancels.clear()
        kit.lane.applyBound(
            scopeName,
            0,
            "g1",
            changes("g1", 3, items = listOf(upsert(idA, 3, alert = false), cancel(idB, 3))),
            true,
        )
        assertEquals(2, kit.poster.posts.size)
        assertFalse(kit.poster.cancels.contains(tagA))
        assertTrue(kit.poster.cancels.contains(tagB))
        assertEquals(true, kit.store.read().items[idA]?.outstanding)
    }

    @Test
    fun staleScopeIsDiscarded() {
        var current = "scope-t"
        val kit = kit(scope = { current })
        kit.lane.applyBound("scope-t", 0, null, changes("g1", 2, items = listOf(upsert(idB, 2))), true)
        val since = kit.store.read().since
        val links = kit.store.read().links
        kit.poster.cancels.clear()
        current = "scope-t"
        kit.lane.applyBound("scope-s", 0, "g1", changes("g9", 99, links = false, items = listOf(cancel(idB, 99))), true)
        assertTrue(kit.poster.cancels.isEmpty())
        assertEquals(since, kit.store.read().since)
        assertEquals(links, kit.store.read().links)
        assertEquals(true, kit.store.read().items[idB]?.outstanding)
    }

    @Test
    fun unpairAndConsentClearBeforeTheParkedBody() {
        val release = CountDownLatch(1)
        val parked = CountDownLatch(1)
        var scopeNow = scopeName
        var waits = 0
        val kit = kit(
            scope = { scopeNow },
            transport = { path ->
                if (path.contains("/changes?")) {
                    waits += 1
                    if (waits == 1) return@kit script(path, changes("g1", 3, items = listOf(upsert(idA, 3))))
                    parked.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    NoticeFetch(200, changes("g1", 4, items = listOf(upsert(idB, 4))))
                } else {
                    script(path, changes("g1", 3, items = listOf(upsert(idA, 3))))
                }
            },
        )
        assertNull(kit.lane.step())
        assertEquals(1, kit.poster.posts.size)
        val tag = kit.poster.posts.single().tag
        val waiter = Thread { kit.lane.step() }
        waiter.start()
        assertTrue(parked.await(5, TimeUnit.SECONDS))
        scopeNow = ""
        kit.lane.pairingChanged()
        assertTrue(kit.poster.cancels.contains(tag))
        release.countDown()
        waiter.join(5_000)
        assertEquals(1, kit.poster.posts.size)

        val consentRelease = CountDownLatch(1)
        val consentParked = CountDownLatch(1)
        var preference = true
        var consentWaits = 0
        val consent = kit(
            preference = { preference },
            transport = { path ->
                if (path.contains("/changes?")) {
                    consentWaits += 1
                    if (consentWaits == 1) return@kit script(path, changes("g1", 3, items = listOf(upsert(idA, 3))))
                    consentParked.countDown()
                    assertTrue(consentRelease.await(5, TimeUnit.SECONDS))
                    NoticeFetch(200, changes("g1", 5, items = listOf(upsert(idB, 5))))
                } else {
                    script(path, changes("g1", 3, items = listOf(upsert(idA, 3))))
                }
            },
        )
        assertNull(consent.lane.step())
        val consentTag = consent.poster.posts.single().tag
        val consentWaiter = Thread { consent.lane.step() }
        consentWaiter.start()
        assertTrue(consentParked.await(5, TimeUnit.SECONDS))
        preference = false
        consent.lane.withdrawConsent()
        assertTrue(consent.poster.cancels.contains(consentTag))
        consentRelease.countDown()
        consentWaiter.join(5_000)
        consent.lane.applyBound(scopeName, consent.lane.epochNow(), "g1", changes("g1", 6, items = listOf(upsert(idB, 6))), true)
        assertEquals(1, consent.poster.posts.size)
    }

    @Test
    fun reloadClearsAReadOutstandingWithoutPosting() {
        val file = tempFile()
        val first = kit(file = file)
        first.lane.applyBound(scopeName, 0, null, changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        assertEquals(1, first.poster.posts.size)
        val second = kit(
            file = file,
            transport = { path ->
                when {
                    path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(2))
                    path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                    path == NOTICE_PAGE_PATH -> NoticeFetch(200, page(2))
                    path.endsWith("/$idA") -> NoticeFetch(200, detail(idA, read = true))
                    path.contains("/changes?") -> NoticeFetch(200, changes("g1", 2))
                    else -> error(path)
                }
            },
        )
        assertNull(second.lane.step())
        assertTrue(second.poster.posts.isEmpty())
        assertTrue(second.poster.cancels.contains(noticeTag(scopeName, noticeLivePath(idA))))
        assertEquals(false, second.store.read().items[idA]?.outstanding)
    }

    @Test
    fun overlapPostsOnceAndSixtyFourStillPost() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val kit = kit(decide = { fact ->
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
            }
            exportInteger(fact)
        })
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 1, items = emptyList()), true)
        val live = Thread {
            kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 2, items = listOf(upsert(idA, 2))), true)
        }
        val sealed = Thread {
            kit.lane.onSealed(title, bodyText, noticeLivePath(idA))
        }
        live.start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        sealed.start()
        release.countDown()
        live.join(5_000)
        sealed.join(5_000)
        assertEquals(1, kit.poster.posts.size)
        assertEquals(true, kit.store.read().items[idA]?.settled)
        assertFalse(kit.storeFile.readText().contains(title))
        assertFalse(kit.storeFile.readText().contains(bodyText))
        assertFalse(kit.storeFile.readText().contains("/app/"))

        val many = kit()
        val ids = (1..64).map { hex(100 + it) }
        many.lane.applyBound(scopeName, 0, null, changes("g1", 64, items = ids.map { upsert(it, 64) }), true)
        assertEquals(64, many.poster.posts.size)
        many.lane.applyBound(scopeName, 0, "g1", changes("g1", 65, items = listOf(upsert(hex(999), 65))), true)
        assertEquals(65, many.poster.posts.size)

        val settledIds = (1..65).map { hex(200 + it) }
        val readKit = kit(transport = { path ->
            val id = path.substringAfterLast('/')
            NoticeFetch(200, detail(id, read = true))
        })
        readKit.lane.applyBound(
            scopeName,
            0,
            null,
            changes("g1", 3, items = settledIds.map { upsert(it, 3, alert = false) }),
            false,
        )
        val kept = readKit.store.read().items.values.filter { it.settled && !it.outstanding }
        assertEquals(64, kept.size)
        assertFalse(kept.any { it.id == settledIds.first() })
    }

    @Test
    fun scopeSwitchMidStepDoesNotBleedReadyOrCursorOntoNewPairing() {
        var currentScope = "scope-a"
        val box = arrayOfNulls<Kit>(1)
        val kit = kit(
            scope = { currentScope },
            transport = { path ->
                when {
                    currentScope == "scope-a" && path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(5, generation = "ga"))
                    currentScope == "scope-a" && path == NOTICE_READY_DOCUMENT -> {
                        // Pairing switches to API-only scope-b right after scope-a's ready probe returns 200.
                        currentScope = "scope-b"
                        box[0]!!.lane.pairingChanged()
                        NoticeFetch(200, ready())
                    }
                    currentScope == "scope-b" && path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(1, generation = "gb"))
                    currentScope == "scope-b" && path == NOTICE_READY_DOCUMENT -> NoticeFetch(404, null)
                    currentScope == "scope-b" && path == NOTICE_PAGE_PATH -> NoticeFetch(200, page(1, generation = "gb"))
                    currentScope == "scope-b" && path.contains("/changes?") -> {
                        assertTrue(path.contains("generation=gb"))
                        assertFalse(path.contains("generation=ga"))
                        NoticeFetch(200, changes("gb", 2, links = true, items = listOf(upsert(idA, 2))))
                    }
                    path.startsWith("/api/notifications/") -> NoticeFetch(200, detail(path.substringAfterLast('/'), generation = "gb"))
                    else -> error("unexpected $currentScope $path")
                }
            },
        )
        box[0] = kit
        // First step aborts cleanly on scope switch without calling snapshot/changes for scope-b with scope-a's ready=true.
        assertNull(kit.lane.step())
        assertTrue(kit.poster.posts.isEmpty())
        // Next step probes scope-b fresh (ready=404 -> pageReady=false), so live upsert on API-only scope-b does NOT post.
        assertNull(kit.lane.step())
        assertTrue(kit.poster.posts.isEmpty())
        assertEquals("scope-b", kit.store.read().scope)
        assertEquals("gb", kit.store.read().generation)
    }

    @Test
    fun missingGenerationInSnapshotBacksOffInsteadOfHotLooping() {
        val kit = kit(transport = { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, """{"protocol_version":1,"revision":1,"cursor":null,"items":[]}""")
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, """{"protocol_version":1,"revision":1,"cursor":null,"items":[]}""")
                else -> error(path)
            }
        })
        assertEquals(NOTICE_BACKOFF_MIN_MS, kit.lane.step())
    }

    @Test
    fun repeatedMalformedChangesGrowsBackoffAndPairingChangeResetsIt() {
        var clock = 1_000L
        var currentScope = "scope-a"
        val kit = kit(
            scope = { currentScope },
            now = { clock },
            transport = { path ->
                when {
                    path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(1, generation = currentScope))
                    path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
                    path == NOTICE_PAGE_PATH -> NoticeFetch(200, page(1, generation = currentScope))
                    path.contains("/changes?") -> if (currentScope == "scope-a") {
                        NoticeFetch(200, """{"protocol_version":2}""")
                    } else {
                        NoticeFetch(200, changes(currentScope, 2))
                    }
                    else -> error(path)
                }
            },
        )
        assertEquals(2_000L, kit.lane.step())
        clock += 2_000L
        assertEquals(4_000L, kit.lane.step())
        clock += 4_000L
        assertEquals(8_000L, kit.lane.step())
        // Direct pairing switch clears scope-a's backoff so scope-b probes immediately without waiting 8s.
        currentScope = "scope-b"
        kit.lane.pairingChanged()
        assertNull(kit.lane.step())
        assertEquals("scope-b", kit.store.read().scope)
    }

    @Test
    fun journalCancelUsesOnlyTheJournalId() {
        val calls = mutableListOf<Pair<String, Int>>()
        cancelJournalNotice("abc") { tag, id -> calls += tag to id }
        assertEquals("abc" to 220, calls.single())
        assertTrue(calls.none { it.second == 104 || it.second == 105 || it.second == 106 || it.second == 107 })
    }

    @Test
    fun handlerRoutesTheSealedItemOnce() {
        val key = ByteArray(32) { 7 }
        val open = noticeLivePath(idA)
        val envelope = seal(key, """{"v":1,"title":"$title","body":"$bodyText","open":"$open"}""")
        val kit = kit()
        kit.lane.applyBound(scopeName, 0, null, changes("g1", 1, links = false, items = emptyList()), true)
        val legacy = mutableListOf<String?>()
        val handler = handler(key, { _, _, _, openPath -> legacy += openPath }) { title, text, path ->
            kit.lane.onSealed(title, text, path)
        }
        handler.onMessage(envelope, true)
        assertEquals(1, kit.poster.posts.size)
        assertEquals(noticeSealedTag(scopeName, open), kit.poster.posts.single().tag)
        assertEquals(open, kit.poster.posts.single().openPath)
        assertTrue(legacy.isEmpty())
        kit.lane.applyBound(scopeName, 0, "g1", changes("g1", 2, links = false, items = listOf(cancel(idA, 2))), false)
        assertEquals(listOf(noticeSealedTag(scopeName, open)), kit.poster.cancels)

        val linked = kit()
        linked.lane.applyBound(scopeName, 0, null, changes("g1", 1, links = true, items = emptyList()), true)
        val legacyLinked = mutableListOf<String?>()
        val linkedHandler = handler(key, { _, _, _, openPath -> legacyLinked += openPath }) { title, text, path ->
            linked.lane.onSealed(title, text, path)
        }
        linkedHandler.onMessage(envelope, true)
        assertEquals(noticeTag(scopeName, open), linked.poster.posts.single().tag)
        assertTrue(legacyLinked.isEmpty())
        linkedHandler.onMessage(envelope, true)
        assertEquals(1, linked.poster.posts.size)
    }

    private data class Kit(
        val lane: NoticeLane,
        val poster: RecordingPoster,
        val transport: RecordingTransport,
        val store: NoticeStore,
        val storeFile: File,
    )

    private fun kit(
        file: File = tempFile(),
        scope: () -> String = { scopeName },
        decide: (NoticeFact) -> Int = ::exportInteger,
        permission: () -> Boolean = { true },
        preference: () -> Boolean = { true },
        now: () -> Long = { 0L },
        visibleRaw: (() -> String?)? = null,
        transport: ((String) -> NoticeFetch)? = null,
    ): Kit {
        val poster = RecordingPoster()
        val http = RecordingTransport(transport ?: { path -> script(path, changes("g1", 1)) })
        val store = NoticeStore(file)
        val lane = NoticeLane(
            scope = scope,
            decide = decide,
            transport = http,
            poster = poster,
            store = store,
            permission = permission,
            preference = preference,
            now = now,
            visibleRaw = visibleRaw,
        )
        return Kit(lane, poster, http, store, file)
    }

    private fun script(path: String, changesBody: String): NoticeFetch = when {
        path == NOTICE_PROBE_LIST -> NoticeFetch(200, page(1))
        path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, ready())
        path.startsWith(NOTICE_PAGE_PATH) -> NoticeFetch(200, page(1))
        path.contains("/changes?") -> NoticeFetch(200, changesBody)
        path.startsWith("/api/notifications/") -> {
            val id = path.substringAfterLast('/').substringBefore('?')
            NoticeFetch(200, detail(id))
        }
        else -> error(path)
    }

    private class RecordingPoster : NoticePoster {
        data class Post(val tag: String, val title: String, val body: String, val openPath: String?)
        val posts = mutableListOf<Post>()
        val cancels = mutableListOf<String>()
        override fun post(tag: String, title: String, body: String, openPath: String?): Boolean {
            posts += Post(tag, title, body, openPath)
            return true
        }
        override fun cancel(tag: String) {
            cancels += tag
        }
    }

    private class RecordingTransport(private val handler: (String) -> NoticeFetch) : NoticeTransport {
        val paths = mutableListOf<String>()
        override fun get(path: String): NoticeFetch {
            paths += path
            return handler(path)
        }
        var cancelCount = 0
        override fun cancel() {
            cancelCount += 1
        }
    }

    private fun requestsViewOrRead(path: String): Boolean {
        val bare = path.substringBefore('?')
        return bare.endsWith("/view") || bare.endsWith("/read")
    }

    private fun tempFile(): File = File.createTempFile("notice-live", ".json").apply { deleteOnExit() }

    private fun hex(n: Int): String = n.toString(16).padStart(32, '0')

    /** The string `evaluateJavascript` returns for a JS string. */
    private fun jsId(id: String): String = "\"$id\""

    private fun ready(): String = """{"protocol_version":1}"""

    private fun page(revision: Long, generation: String = "g1", cursor: String? = null, items: List<String> = emptyList()): String {
        val cursorJson = if (cursor == null) "null" else "\"$cursor\""
        return """{"protocol_version":1,"generation":"$generation","revision":$revision,"cursor":$cursorJson,"items":[${items.joinToString(",")}]}"""
    }

    private fun row(id: String, revision: Long, read: Boolean = false, alert: Boolean = false): String =
        """{"id":"$id","revision":$revision,"state":"event","read":$read,"alert":$alert}"""

    private fun changes(
        generation: String,
        revision: Long,
        reset: Boolean = false,
        links: Any? = true,
        items: List<String> = emptyList(),
    ): String {
        val link = when (links) {
            null -> ""
            is Boolean -> ""","sealed_notice_links":$links"""
            else -> ""","sealed_notice_links":"$links""""
        }
        return """{"protocol_version":1,"generation":"$generation","revision":$revision,"reset":$reset$link,"items":[${items.joinToString(",")}]}"""
    }

    private fun upsert(id: String, revision: Long, alert: Boolean = true): String =
        """{"id":"$id","revision":$revision,"op":"upsert","alert":$alert}"""

    private fun cancel(id: String, revision: Long): String =
        """{"id":"$id","revision":$revision,"op":"cancel","alert":false}"""

    private fun detail(id: String, read: Boolean = false, state: String = "event", generation: String = "g1"): String =
        """{"protocol_version":1,"generation":"$generation","revision":1,"item":{"id":"$id","title":"$title","body":"$bodyText","state":"$state","read":$read,"revision":1}}"""

    private fun handler(
        key: ByteArray,
        notifier: (Int, String, String, String?) -> Unit,
        onSealed: (String, String, String) -> Boolean,
    ): PushMessageHandler = PushMessageHandler(
        pushKeys = object : PushKeyAccess {
            override fun readPushKey(generation: PairingGeneration): ByteArray = key
            override fun obtainPushKey(generation: PairingGeneration) = error("unused")
        },
        pairingNow = { PairingGeneration("instance", "finger") },
        notifier = PushNotifier { id, title, text, open -> notifier(id, title, text, open) },
        log = {},
        onSealedItem = onSealed,
    )

    private fun seal(key: ByteArray, json: String): ByteArray {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val padded = ByteArray(1024)
        bytes.copyInto(padded)
        padded[bytes.size] = 0x80.toByte()
        val nonce = ByteArray(12) { 3 }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(byteArrayOf(0x01))
        val encrypted = cipher.doFinal(padded)
        return byteArrayOf(0x01) + nonce + encrypted
    }
}

/** Integers named by the export's packing. This is the stand-in the phone tests feed through the same decoder. */
private fun exportInteger(fact: NoticeFact): Int {
    if (fact.scopeChanged == 1) return 1
    if (fact.sameScope != 1 || fact.revision == NOTICE_REVISION_OLDER) return 0
    val authoritative = fact.disposition != NOTICE_DISPOSITION_NONE
    val accept = fact.revision == NOTICE_REVISION_NEWER && authoritative
    val acceptBit = if (accept) 8 else 0
    val closed = fact.disposition == NOTICE_DISPOSITION_RESOLVED || fact.disposition == NOTICE_DISPOSITION_WITHDRAWN
    if (fact.arrival == NOTICE_ARRIVAL_SEALED && fact.revision == NOTICE_REVISION_ABSENT && fact.permission == 1 && fact.preference == 1 &&
        fact.read == 0 && fact.settled == 0 && fact.outstanding == 0 && fact.explicitUnread == 0 &&
        (fact.disposition == NOTICE_DISPOSITION_NONE || fact.disposition == NOTICE_DISPOSITION_EVENT || fact.disposition == NOTICE_DISPOSITION_ACTIVE)
    ) {
        return if (fact.foreground == 1) 19 else 21
    }
    if (fact.outstanding == 1 && (fact.permission == 0 || fact.preference == 0 || fact.read == 1 || closed)) {
        val rememberBit = if (fact.read == 1 || closed) 16 else 0
        return 2 or acceptBit or rememberBit
    }
    if ((fact.read == 1 || closed) && fact.settled == 0 && (authoritative || fact.arrival == NOTICE_ARRIVAL_SEALED)) {
        return acceptBit or 16
    }
    if (fact.arrival == NOTICE_ARRIVAL_LIVE && fact.alert == 1 && fact.revision == NOTICE_REVISION_NEWER &&
        fact.permission == 1 && fact.preference == 1 && fact.read == 0 && fact.explicitUnread == 0 &&
        fact.settled == 0 && fact.outstanding == 0 &&
        (fact.disposition == NOTICE_DISPOSITION_EVENT || fact.disposition == NOTICE_DISPOSITION_ACTIVE)
    ) {
        return if (fact.foreground == 1) 27 else 28
    }
    return acceptBit
}
