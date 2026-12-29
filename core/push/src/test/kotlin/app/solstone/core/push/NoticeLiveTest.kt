// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NoticeLiveTest {
    private val idA = "aa".repeat(16)
    private val idB = "bb".repeat(16)
    private val idC = "cc".repeat(16)
    private val scopeA = "inst-a\nfp-a"
    private val scopeB = "inst-b\nfp-b"

    private class FakePoster : NoticePoster {
        val posted = mutableListOf<Posted>()
        val cancelled = mutableListOf<String>()
        var allowPost: Boolean = true

        /** What Android still shows. It outlives the lane and its store, as it does when the app is killed. */
        val showing = linkedMapOf<String, String?>()

        fun banners() = showing.map { (tag, mark) -> NoticeBanner(tag, mark) }

        data class Posted(val tag: String, val title: String, val body: String, val openPath: String?)

        override fun post(tag: String, title: String, body: String, openPath: String?, mark: String): Boolean {
            if (!allowPost) return false
            showing[tag] = mark
            posted += Posted(tag, title, body, openPath)
            return true
        }

        override fun cancel(tag: String) {
            cancelled += tag
            showing -= tag
        }
    }

    private class FakeTransport(
        private val respond: (String) -> NoticeFetch,
    ) : NoticeTransport {
        val paths = mutableListOf<String>()
        var cancels = 0

        override fun get(path: String): NoticeFetch {
            paths += path
            return respond(path)
        }

        override fun cancel() {
            cancels++
        }
    }

    private fun tempStore(): Pair<File, NoticeStore> {
        val dir = Files.createTempDirectory("notice-live-test").toFile()
        dir.deleteOnExit()
        val file = File(dir, "notice-live.json")
        return file to NoticeStore(file)
    }

    private fun listJson(
        generation: String = "g1",
        revision: Long = 1L,
        unreadTotal: Long = 0L,
        cursor: String? = null,
        items: List<String> = emptyList(),
    ): String {
        val cursorJson = cursor?.let { "\"$it\"" } ?: "null"
        return """{"protocol_version":1,"generation":"$generation","revision":$revision,"unread_total":$unreadTotal,"cursor":$cursorJson,"items":[${items.joinToString(",")}]}"""
    }

    private fun changesJson(
        generation: String = "g1",
        revision: Long,
        reset: Boolean = false,
        links: Boolean = false,
        items: List<String> = emptyList(),
    ): String =
        """{"protocol_version":1,"generation":"$generation","revision":$revision,"unread_total":0,"reset":$reset,"sealed_notice_links":$links,"items":[${items.joinToString(",")}]}"""

    private fun detailJson(
        id: String,
        generation: String = "g1",
        title: String = "Hello",
        body: String = "World",
        state: String = "event",
        read: Boolean = false,
    ): String =
        """{"protocol_version":1,"generation":"$generation","revision":1,"item":{"id":"$id","title":"$title","body":"$body","state":"$state","read":$read,"revision":1}}"""

    @Test
    fun realJniDispatchHandlesValidLargeU64EmptyAndInvalidInputs() {
        val largeRev = Long.MAX_VALUE - 5L
        val step = NoticeRust.bookStep(
            book = null,
            command = mapOf("cmd" to "advance_cursor", "revision" to BigDecimal.valueOf(largeRev)),
        )
        assertNotNull(step)
        assertTrue(step.dirty)
        assertEquals(BigDecimal.valueOf(largeRev), step.book["feed_revision"])

        // Direct decide op through real JNI.
        val decision = NoticeRust.decide(
            mapOf(
                "scope_changed" to false,
                "same_scope" to true,
                "revision" to "newer",
                "arrival" to "live",
                "disposition" to "event",
                "alert" to true,
                "read" to false,
                "explicit_unread" to false,
                "settled" to false,
                "outstanding" to false,
                "permission" to true,
                "preference" to true,
                "foreground" to false,
            ),
        )
        assertEquals(NoticeDecision(NoticeEffect.Local, accept = true, remember = true), decision)

        // Backoff handles negative Kotlin seeds safely via unsigned masking.
        val d1 = NoticeRust.backoffMs(1, 2_000L, 60_000L, seed = -1L, jitterPct = 20)
        val d5 = NoticeRust.backoffMs(5, 2_000L, 60_000L, seed = Long.MIN_VALUE, jitterPct = 20)
        assertTrue(d1 in 2_000L..2_400L, "d1=$d1")
        assertTrue(d5 in 25_600L..38_400L, "d5=$d5")

        // Empty, malformed UTF-8, invalid JSON, and unknown fields all return ok=false without crashing.
        for (raw in listOf(
            ByteArray(0),
            byteArrayOf(0xff.toByte(), 0xfe.toByte()),
            "{bad".toByteArray(),
            """{"op":"unknown"}""".toByteArray(),
            """{"op":"list_probe","status":200,"body":null,"bodyTruncated":true}""".toByteArray(),
        )) {
            val env = NoticeRust.dispatchRaw(raw)
            assertNotNull(env)
            assertEquals(false, env["ok"])
            assertTrue((env["error"] as? String).orEmpty().isNotEmpty())
        }
    }

    @Test
    fun sealedLinksFalseAndApiOnlyStayCatchUpWhileLinksTruePostsOnceAndMarksPosted() {
        val (file, store) = tempStore()
        val poster = FakePoster()
        var linksOn = false
        var rev = 1L
        var readyStatus = 404
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 1L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(readyStatus, if (readyStatus == 200) """{"protocol_version":1}""" else "")
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson(revision = 1L))
                path.startsWith("/api/notifications/changes") -> {
                    rev++
                    val item = """{"id":"$idA","revision":$rev,"op":"upsert","alert":true}"""
                    NoticeFetch(200, changesJson(revision = rev, links = linksOn, items = listOf(item)))
                }
                path == "/api/notifications/$idA" -> NoticeFetch(200, detailJson(idA))
                else -> error("unexpected $path")
            }
        }
        val clock = AtomicLong(10_000L)
        val lane = NoticeLane(
            scope = { scopeA },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
            visibleRaw = { null },
            clockMs = { clock.addAndGet(2_000L) },
        )

        // ApiOnly (404 ready.json) stays on catch-up reconcile: never posts live alerts.
        assertNull(lane.step())
        assertTrue(poster.posted.isEmpty())
        assertEquals(BigDecimal.valueOf(2L), store.read().feedRevision)

        // Now journal becomes PageReady, but sealed_notice_links == false still suppresses live local alerts.
        readyStatus = 200
        lane.pairingChanged()
        assertNull(lane.step())
        assertTrue(poster.posted.isEmpty())

        // With PageReady + sealed_notice_links == true + alert == true, posts once and persists links in outer envelope.
        linksOn = true
        assertNull(lane.step())
        assertEquals(1, poster.posted.size)
        assertEquals(noticeLivePath(idA), poster.posted.single().openPath)
        assertEquals(noticeTag(scopeA, noticeLivePath(idA)), poster.posted.single().tag)
        assertTrue(file.readText().contains("\"links\":true"))
        assertTrue(NoticeStore(file).read().links)

        // Repeating the same already-settled item at a newer revision does not double-post.
        assertNull(lane.step())
        assertEquals(1, poster.posted.size)
    }

    @Test
    fun coldBackgroundOnSealedAdoptsScopeSoFirstForegroundStepDoesNotWipeIt() {
        val (_, store) = tempStore()
        val poster = FakePoster()
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 5L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> NoticeFetch(
                    200,
                    listJson(
                        revision = 5L,
                        items = listOf("""{"id":"$idA","title":"Hi","body":"Body","state":"event","read":false,"alert":true}"""),
                    ),
                )
                path.startsWith("/api/notifications/changes") -> NoticeFetch(200, changesJson(revision = 5L, links = false))
                else -> error("unexpected $path")
            }
        }
        val lane = NoticeLane(
            scope = { scopeA },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
            visibleRaw = { null },
            clockMs = { 50_000L },
        )

        // Cold process: book has pairing_scope == "" when UnifiedPush delivers a sealed item.
        assertEquals("", store.read().scope)
        assertTrue(lane.onSealed("Hi", "Body", noticeLivePath(idA)))
        assertEquals(1, poster.posted.size)
        assertEquals(scopeA, store.read().scope)
        assertEquals(noticeSealedTag(scopeA, noticeLivePath(idA)), poster.posted.single().tag)
        assertNull(poster.posted.single().openPath)

        // First foreground step on the same scope must NOT wipe the book or cancel the banner.
        lane.step()
        assertTrue(poster.cancelled.isEmpty())
    }

    @Test
    fun activeOsReconcileSkipsOnNullAndClearsSwipedAwayWhenPresentAndWritesOnlyWhenDirty() {
        val (file, store) = tempStore()
        val poster = FakePoster()
        var activeIds: List<String>? = null
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 1L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson(revision = 1L))
                path == "/api/notifications/$idA" -> NoticeFetch(200, detailJson(idA))
                path.startsWith("/api/notifications/changes") -> NoticeFetch(200, changesJson(revision = 1L, links = false))
                else -> error("unexpected $path")
            }
        }
        val lane = NoticeLane(
            scope = { scopeA },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
            visibleRaw = { null },
            activeBanners = { activeIds?.map { NoticeBanner(it, mark = null) } },
            clockMs = { 50_000L },
        )

        assertTrue(lane.onSealed("T", "B", noticeLivePath(idA)))
        val tagA = poster.posted.single().tag
        // Unknown NotificationManager (null) must NOT clear outstanding.
        lane.step()
        val entriesAfterNull = store.read().book?.get("entries") as Map<*, *>
        assertEquals(true, (entriesAfterNull[idA] as Map<*, *>)["outstanding"])

        // Repeat no-op changes step must not rewrite disk when dirty == false.
        val beforeMtime = file.lastModified()
        file.setLastModified(beforeMtime - 10_000L)
        val pinnedMtime = file.lastModified()
        lane.step()
        assertEquals(pinnedMtime, file.lastModified())

        // Now NotificationManager reports empty active notifications -> swiped away clears outstanding.
        activeIds = emptyList()
        lane.resume()
        lane.step()
        val entriesAfterSwipe = store.read().book?.get("entries") as Map<*, *>
        assertEquals(false, (entriesAfterSwipe[idA] as Map<*, *>)["outstanding"])
        assertNotEquals(tagA, (entriesAfterSwipe[idA] as Map<*, *>)["os_id"])
    }

    @Test
    fun partialDetailFailureAbortsAdvanceCursorAndBacksOffMonotonically() {
        val (_, store) = tempStore()
        val poster = FakePoster()
        var detailStatus = 503
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 1L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson(revision = 1L))
                path.startsWith("/api/notifications/changes") -> NoticeFetch(
                    200,
                    changesJson(
                        revision = 4L,
                        links = true,
                        items = listOf("""{"id":"$idB","revision":4,"op":"upsert","alert":true}"""),
                    ),
                )
                path == "/api/notifications/$idB" -> NoticeFetch(detailStatus, if (detailStatus == 200) detailJson(idB) else "")
                else -> error("unexpected $path")
            }
        }
        val lane = NoticeLane(
            scope = { scopeA },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
            visibleRaw = { null },
            nextSeed = { 42L },
        )

        val d1 = lane.step()
        val d2 = lane.step()
        assertNotNull(d1)
        assertNotNull(d2)
        assertTrue(d1 in 2_000L..2_400L, "d1=$d1")
        assertTrue(d2 > d1, "expected exponential growth d2=$d2 > d1=$d1")
        // Cursor must stay at 1 because detail fetch failed.
        assertEquals(BigDecimal.ONE, store.read().feedRevision)
        assertTrue(poster.posted.isEmpty())

        // Recovery succeeds and advances cursor to 4.
        detailStatus = 200
        lane.step()
        assertEquals(BigDecimal.valueOf(4L), store.read().feedRevision)
        assertEquals(1, poster.posted.size)
    }

    @Test
    fun fastEmptyChangesEnforcesOneSecondLoopFloorAndLegacyV1StoreMigratesCleanly() {
        val (file, store) = tempStore()
        // Pre-Rust v1 file resets cleanly without crashing.
        file.writeText("""{"scope":"old","generation":"g0","since":99,"links":true,"items":[]}""")
        assertEquals("", store.read().scope)
        assertFalse(file.exists())

        val poster = FakePoster()
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 1L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson(revision = 1L))
                path.startsWith("/api/notifications/changes") -> NoticeFetch(200, changesJson(revision = 1L))
                else -> error("unexpected $path")
            }
        }
        val lane = NoticeLane(
            scope = { scopeA },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
            clockMs = { 1000L },
        )
        val delay = lane.step()
        assertEquals(NOTICE_LOOP_FLOOR_MS, delay)
    }

    @Test
    fun consentWithdrawalUnpairAndOlderJournalBehaveDistinctly() {
        val (_, store) = tempStore()
        val poster = FakePoster()
        var currentScope = scopeA
        var perm = true
        var listStatus = 200
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(listStatus, if (listStatus == 200) listJson(revision = 1L) else "")
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson(revision = 1L))
                path.startsWith("/api/notifications/changes") -> NoticeFetch(200, changesJson(revision = 1L))
                else -> error("unexpected $path")
            }
        }
        val lane = NoticeLane(
            scope = { currentScope },
            transport = transport,
            poster = poster,
            store = store,
            permission = { perm },
            preference = { true },
        )

        assertTrue(lane.onSealed("Hi", "Body", noticeLivePath(idC)))
        val tagC = poster.posted.single().tag

        // Consent off clears outstanding banner and parks.
        perm = false
        assertEquals(NOTICE_PARK_MS, lane.step())
        assertTrue(tagC in poster.cancelled)

        // Pairing change clears scope and parks when unpaired.
        perm = true
        assertTrue(lane.onSealed("Hi", "Body", noticeLivePath(idA)))
        val tagA = poster.posted.last().tag
        currentScope = ""
        lane.pairingChanged()
        assertTrue(tagA in poster.cancelled)
        assertEquals(NOTICE_PARK_MS, lane.step())

        // 2.0.109 journal (404 on list probe) parks until resume().
        currentScope = scopeB
        listStatus = 404
        assertEquals(NOTICE_PARK_MS, lane.step())
        val probesBefore = transport.paths.size
        assertEquals(NOTICE_PARK_MS, lane.step())
        assertEquals(probesBefore, transport.paths.size)
        lane.resume()
        listStatus = 200
        lane.step()
        assertTrue(transport.paths.size > probesBefore)
    }

    @Test
    fun midStepPairingChangeCannotBleedGenerationLinksOrCursorIntoNewBook() {
        val (_, store) = tempStore()
        val poster = FakePoster()
        var currentScope = scopeA
        lateinit var lane: NoticeLane
        var triggerSwapOnSnapshot = true
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 5L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> {
                    if (triggerSwapOnSnapshot) {
                        triggerSwapOnSnapshot = false
                        currentScope = scopeB
                        lane.pairingChanged()
                    }
                    NoticeFetch(
                        200,
                        listJson(
                            generation = "gen-old",
                            revision = 99L,
                            items = listOf("""{"id":"$idA","title":"Old","body":"Body","state":"event","read":false,"alert":true}"""),
                        ),
                    )
                }
                path.startsWith("/api/notifications/changes") -> {
                    currentScope = ""
                    lane.pairingChanged()
                    NoticeFetch(200, changesJson(generation = "gen-old", revision = 100L, links = true))
                }
                else -> error("unexpected $path")
            }
        }
        lane = NoticeLane(
            scope = { currentScope },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
        )

        // Mid-snapshot pairing switch from scopeA -> scopeB must leave scopeB clean with zero scopeA contamination.
        assertNull(lane.step())
        val afterSwap = store.read()
        assertEquals(scopeB, afterSwap.scope)
        assertEquals("", afterSwap.generation)
        assertEquals(BigDecimal.ZERO, afterSwap.feedRevision)
        assertFalse(afterSwap.links)

        // Now establish scopeB snapshot, then unpair mid-changes: scopeB's links/cursor must NOT bleed into empty scope.
        assertNull(lane.step())
        val afterUnpair = store.read()
        assertEquals("", afterUnpair.scope)
        assertEquals("", afterUnpair.generation)
        assertEquals(BigDecimal.ZERO, afterUnpair.feedRevision)
        assertFalse(afterUnpair.links)
    }

    @Test
    fun corruptPersistedBookRecoversWithBoundScopeIntact() {
        val (file, store) = tempStore()
        // Valid outer v2 envelope, but semantically corrupt NoticeBook (outstanding=true with os_id=null).
        file.writeText(
            """{"v":2,"links":true,"book":{"version":1,"pairing_scope":"inst-a\nfp-a","generation":"g1","feed_revision":3,"entries":{"$idA":{"settled":true,"outstanding":true,"revision":3,"os_id":null,"seen_read":false,"touched_seq":1}}}}""",
        )
        val poster = FakePoster()
        val transport = FakeTransport { path ->
            when {
                path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson(revision = 5L))
                path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson(revision = 5L))
                path == "/api/notifications/$idB" -> NoticeFetch(200, detailJson(idB))
                path.startsWith("/api/notifications/changes") -> NoticeFetch(200, changesJson(revision = 5L))
                else -> error("unexpected $path")
            }
        }
        val lane = NoticeLane(
            scope = { scopeA },
            transport = transport,
            poster = poster,
            store = store,
            permission = { true },
            preference = { true },
            clockMs = { 50_000L },
        )

        assertTrue(lane.onSealed("T", "B", noticeLivePath(idB)))
        assertEquals(scopeA, store.read().scope)
        assertEquals(1, poster.posted.size)
        // Subsequent foreground step sees matching scopeA and does NOT wipe or cancel idB.
        lane.step()
        assertTrue(poster.cancelled.isEmpty())
    }

    @Test
    fun noticeAwaitHonorsPreKickAndLongBackoff() {
        val lock = Object()
        val kicked = AtomicBoolean(true)
        val startNs = System.nanoTime()
        noticeAwait(lock, kicked, NOTICE_PARK_MS)
        assertFalse(kicked.get())
        assertTrue((System.nanoTime() - startNs) < 500_000_000L)
    }

    /** One phone: its notice file, what Android shows, and the lane of whichever process is running. */
    private inner class Phone {
        private val dir = Files.createTempDirectory("notice-live-save").toFile()
        val file = File(dir, "notice-live.json")
        val screen = FakePoster()
        var scope = scopeA
        var on = true
        val saveFailures = mutableListOf<Exception>()
        lateinit var store: NoticeStore
        lateinit var lane: NoticeLane

        /** An ordinary journal push: the same id and a tag of the same shape, not posted by the lane. */
        val ordinary = noticeTag(scopeA, "/app/today").also { screen.showing[it] = null }

        init {
            start()
        }

        fun start() {
            store = NoticeStore(file) { saveFailures += it }
            lane = NoticeLane(
                scope = { scope },
                transport = FakeTransport { path ->
                    when {
                        path == NOTICE_PROBE_LIST -> NoticeFetch(200, listJson())
                        path == NOTICE_READY_DOCUMENT -> NoticeFetch(200, """{"protocol_version":1}""")
                        path == NOTICE_PAGE_PATH -> NoticeFetch(200, listJson())
                        path.startsWith("/api/notifications/changes") -> NoticeFetch(200, changesJson(revision = 1L))
                        else -> error("unexpected $path")
                    }
                },
                poster = screen,
                store = store,
                permission = { true },
                preference = { on },
                visibleRaw = { null },
                activeBanners = { screen.banners() },
                requestVisibleRefresh = {},
            )
        }

        /** While [block] runs, nothing can be written beside the notice file. What was there survives. */
        fun <T> withoutStorage(block: () -> T): T {
            val away = File(dir.parentFile, dir.name + ".away")
            check(dir.renameTo(away) && dir.createNewFile())
            try {
                return block()
            } finally {
                check(dir.delete() && away.renameTo(dir))
            }
        }

        fun seal(id: String): String {
            assertTrue(lane.onSealed("T", "B", noticeLivePath(id)))
            return screen.posted.last().tag
        }

        fun turnOff() {
            on = false
            lane.withdrawConsent()
        }

        fun pair(next: String) {
            scope = next
            lane.pairingChanged()
        }

        fun outstanding(): Int = (NoticeStore(file).read().book?.get("entries") as? Map<*, *>).orEmpty().values
            .count { (it as Map<*, *>)["outstanding"] == true }
    }

    private val endings: Map<String, (Phone) -> Unit> = mapOf(
        "off" to { it.turnOff() },
        "unpaired" to { it.pair("") },
        "replaced" to { it.pair(scopeB) },
    )

    @Test
    fun bannersClearWhenTheNoticeFileCannotBeWritten() {
        for ((name, end) in endings) {
            val phone = Phone()
            val tag = phone.seal(idA)
            phone.withoutStorage { end(phone) }
            assertEquals(listOf(phone.ordinary), phone.screen.showing.keys.toList(), name)
            assertEquals(1, phone.outstanding(), "$name: the older file still names the banner")
            assertEquals(1, phone.saveFailures.size, name)
            phone.withoutStorage { end(phone) }
            assertEquals(1, phone.saveFailures.size, "$name: one report for one stretch of failures")

            // The same process writes what it knows on its next pass, though nothing new happened.
            end(phone)
            assertEquals(0, phone.outstanding(), name)

            // Killed before that pass, a new process finds the banner in the older file.
            val killed = Phone()
            val again = killed.seal(idA)
            assertEquals(tag, again)
            killed.withoutStorage { end(killed) }
            killed.screen.cancelled.clear()
            killed.start()
            end(killed)
            assertTrue(tag in killed.screen.cancelled, name)
            assertEquals(0, killed.outstanding(), name)
        }
    }

    @Test
    fun aPostWhoseSaveFailedIsStillKnownInThisProcess() {
        val phone = Phone()
        phone.seal(idA)
        val tag = phone.withoutStorage { phone.seal(idB) }
        assertTrue(tag in phone.screen.showing)
        assertEquals(1, phone.outstanding(), "the file must not know the second banner")
        phone.screen.showing[tag] = null // no mark to go by: the book in memory has to know it
        phone.turnOff()
        assertEquals(listOf(phone.ordinary), phone.screen.showing.keys.toList())
    }

    @Test
    fun aBannerLostToAFailedSaveAndAKillClearsAndOthersStay() {
        for (hadFile in listOf(true, false)) {
            for ((name, end) in endings) {
                val phone = Phone()
                if (hadFile) phone.seal(idA)
                val lost = phone.withoutStorage { phone.seal(idB) }
                assertEquals(hadFile, phone.file.exists())
                phone.start()
                assertFalse(lost in (phone.store.read().book?.toString().orEmpty()), "the file must not know this banner")

                end(phone)
                assertEquals(listOf(phone.ordinary), phone.screen.showing.keys.toList(), "$name file=$hadFile")
            }
        }
    }

    @Test
    fun aNewPairingClearsTheOldOnesLostBannerAndKeepsItsOwn() {
        // Through a push, which adopts the new pairing on its own.
        val pushed = Phone()
        val old = pushed.withoutStorage { pushed.seal(idA) }
        pushed.start()
        pushed.scope = scopeB
        val fresh = pushed.seal(idC)
        assertFalse(old in pushed.screen.showing)
        pushed.lane.pairingChanged()
        assertEquals(setOf(pushed.ordinary, fresh), pushed.screen.showing.keys.toSet())

        // Through the first foreground pass of a new process.
        val opened = Phone()
        val stale = opened.withoutStorage { opened.seal(idA) }
        opened.start()
        opened.scope = scopeB
        opened.lane.step()
        assertFalse(stale in opened.screen.showing)
        assertTrue(opened.ordinary in opened.screen.showing)
    }

    @Test
    fun aLostBannerStaysWhileNothingChanges() {
        val phone = Phone()
        val lost = phone.withoutStorage { phone.seal(idA) }
        phone.start()
        phone.lane.step()
        phone.lane.pairingChanged()
        phone.lane.withdrawConsent() // consent is still on, so there is nothing to withdraw
        assertTrue(lost in phone.screen.showing)
    }

    @Test
    fun aMarkIsDifferentForEveryBannerAndNamesNothing() {
        val tagA = noticeTag(scopeA, noticeLivePath(idA))
        val tagB = noticeTag(scopeA, noticeLivePath(idB))
        val marks = setOf(noticeMark(scopeA, tagA), noticeMark(scopeA, tagB), noticeMark(scopeB, tagA), tagA, tagB)
        assertEquals(5, marks.size)
        for (mark in marks) assertTrue(Regex("[0-9a-f]{64}").matches(mark))
    }
}
