// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import java.math.BigDecimal
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val NOTICE_PROBE_LIST = "/api/notifications?limit=1"
internal const val NOTICE_READY_DOCUMENT = "/app/notifications/ready.json"
internal const val NOTICE_PAGE_PATH = "/api/notifications?limit=50"
internal const val NOTICE_CHANGES_WAIT_SECONDS = 20
const val NOTICE_PARK_MS = -1L
internal const val NOTICE_LOOP_FLOOR_MS = 1_000L
internal const val NOTICE_BACKOFF_MIN_MS = 2_000L
internal const val NOTICE_BACKOFF_MAX_MS = 60_000L
internal const val NOTICE_AWAIT_MAX_MS = 75_000L
internal const val NOTICE_BACKOFF_JITTER_PCT = 20
internal const val NOTICE_MAX_DETAIL_CHECKS = 8
private const val NOTICE_PAGE_CAP = 4
private const val NOTICE_MAX_SNAPSHOT_PASSES = 4

internal fun noticeChangesPath(generation: String, since: BigDecimal): String {
    val encoded = URLEncoder.encode(generation, Charsets.UTF_8.name())
    return "/api/notifications/changes?generation=$encoded&since=${since.toPlainString()}&wait=$NOTICE_CHANGES_WAIT_SECONDS"
}

internal fun noticeLivePath(id: String): String = "/app/notifications/$id"
internal fun noticeSealedTag(scope: String, openPath: String): String = noticeTag(scope, "sealed\n$openPath")

/** Says a banner is this lane's and which pairing it was posted under. Different for every banner. */
internal fun noticeMark(scope: String, tag: String): String = noticeTag(scope, "mark\n$tag")

interface NoticeTransport {
    fun get(path: String): NoticeFetch
    fun cancel() {}
}

data class NoticeFetch(val status: Int?, val body: String?, val bodyTruncated: Boolean = false)

/** One banner on screen. [mark] is null on any the lane didn't post. */
data class NoticeBanner(val tag: String, val mark: String?)

interface NoticePoster {
    fun post(tag: String, title: String, body: String, openPath: String?, mark: String): Boolean
    fun cancel(tag: String)
}

private enum class NoticeSupport { Unknown, Older, ApiOnly, PageReady }
private data class ChangeFetchTask(val id: String, val revision: BigDecimal, val alert: Boolean)

class NoticeLane(
    private val scope: () -> String,
    private val transport: NoticeTransport,
    private val poster: NoticePoster,
    private val store: NoticeStore,
    private val permission: () -> Boolean,
    private val preference: () -> Boolean,
    private val visibleRaw: () -> String? = { NoticePageSample.read() },
    private val activeBanners: () -> List<NoticeBanner>? = { null },
    private val requestVisibleRefresh: () -> Unit = { NoticePageSample.requestRefresh() },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val nextSeed: () -> Long = { System.nanoTime() },
) {
    private val epoch = AtomicLong(0L)
    @Volatile private var scopedSupport: Pair<String, NoticeSupport>? = null
    @Volatile private var resnapshotNeeded = true
    @Volatile private var reconcileNeeded = true
    @Volatile private var consecutiveErrors = 0

    private fun supportFor(boundScope: String): NoticeSupport =
        scopedSupport?.takeIf { it.first == boundScope }?.second ?: NoticeSupport.Unknown

    private fun setSupport(boundScope: String, stepEpoch: Long, next: NoticeSupport) {
        if (!epochChanged(boundScope, stepEpoch)) {
            scopedSupport = boundScope to next
        }
    }

    fun pairingChanged() {
        epoch.incrementAndGet()
        transport.cancel()
        scopedSupport = null
        resnapshotNeeded = true
        reconcileNeeded = true
        consecutiveErrors = 0
        val clear = store.withLock { state ->
            val current = scope()
            val (step, _) = runBookStep(state.book, mapOf("cmd" to "apply_pairing_change", "new_scope" to current), current)
            cancelMarked(activeBanners(), keepScope = current)
            NoticeStoreUpdate(
                state = NoticeStoreState(book = step.book, links = false),
                persist = step.dirty || state.links,
                result = step.effect.stringList("clear_os_ids"),
            )
        }
        cancelAll(clear)
    }

    fun withdrawConsent() {
        epoch.incrementAndGet()
        transport.cancel()
        val clear = store.withLock { state ->
            val lens = lensMap(includeVisible = false)
            val (step, recovered) = runBookStep(state.book, mapOf("cmd" to "apply_lens", "lens" to lens), state.scope)
            if (lens["permission"] != true || lens["preference"] != true) {
                cancelMarked(activeBanners(), keepScope = "")
            }
            NoticeStoreUpdate(
                state = NoticeStoreState(book = step.book, links = if (recovered) false else state.links),
                persist = step.dirty || (recovered && state.links),
                result = step.effect.stringList("clear_os_ids"),
            )
        }
        cancelAll(clear)
    }

    fun resume() {
        reconcileNeeded = true
        if (scopedSupport?.second == NoticeSupport.Older) scopedSupport = null
        consecutiveErrors = 0
    }

    fun backoffDelayMs(): Long {
        val count = (consecutiveErrors + 1).coerceAtMost(20)
        consecutiveErrors = count
        return NoticeRust.backoffMs(count, NOTICE_BACKOFF_MIN_MS, NOTICE_BACKOFF_MAX_MS, nextSeed(), NOTICE_BACKOFF_JITTER_PCT)
    }

    fun onSealed(title: String, body: String, open: String): Boolean {
        val parsed = NoticeRust.parseOpenPath(open) as? NoticeOpenPath.Notice ?: return false
        val id = parsed.id
        return store.withLock { state ->
            val boundScope = scope()
            if (boundScope.isEmpty()) return@withLock NoticeStoreUpdate(state, persist = false, result = false)
            var working = state
            var dirty = false
            if (working.scope != boundScope) {
                val (pairingStep, _) = runBookStep(
                    working.book,
                    mapOf("cmd" to "apply_pairing_change", "new_scope" to boundScope),
                    boundScope,
                )
                cancelAll(pairingStep.effect.stringList("clear_os_ids"))
                cancelMarked(activeBanners(), keepScope = boundScope)
                working = NoticeStoreState(book = pairingStep.book, links = false)
                dirty = dirty || pairingStep.dirty || state.links
            }
            val (sealedStep, recovered) = runBookStep(
                working.book,
                mapOf("cmd" to "apply_sealed", "id" to id, "lens" to lensMap(includeVisible = true)),
                boundScope,
            )
            working = NoticeStoreState(book = sealedStep.book, links = if (recovered) false else working.links)
            dirty = dirty || sealedStep.dirty || (recovered && state.links)
            (sealedStep.effect["clear_os_id"] as? String)?.let(poster::cancel)
            if (sealedStep.effect["should_post"] == true) {
                val tag = if (working.links) noticeTag(boundScope, open) else noticeSealedTag(boundScope, open)
                val postOpen = if (working.links) open else null
                if (poster.post(tag, title, body, postOpen, noticeMark(boundScope, tag))) {
                    val (markStep, _) = runBookStep(
                        working.book,
                        mapOf("cmd" to "mark_posted", "id" to id, "os_id" to tag, "revision" to null),
                        boundScope,
                    )
                    working = working.copy(book = markStep.book)
                    dirty = dirty || markStep.dirty
                }
            }
            NoticeStoreUpdate(state = working, persist = dirty, result = true)
        }
    }

    /**
     * Runs one foreground live-lane cycle. Returns [NOTICE_PARK_MS] to park until kicked,
     * a positive delay in milliseconds for backoff / loop floor, or `null` to continue immediately.
     */
    fun step(): Long? {
        val startedAt = clockMs()
        val stepEpoch = epoch.get()
        val boundScope = scope()
        if (boundScope.isEmpty()) {
            if (store.read().scope.isNotEmpty()) pairingChanged()
            return NOTICE_PARK_MS
        }
        val adopted = store.withLock { state ->
            if (epochChanged(boundScope, stepEpoch)) return@withLock NoticeStoreUpdate(state, persist = false, result = null)
            if (state.scope == boundScope) return@withLock NoticeStoreUpdate(state, persist = false, result = false to emptyList<String>())
            val (step, _) = runBookStep(state.book, mapOf("cmd" to "apply_pairing_change", "new_scope" to boundScope), boundScope)
            NoticeStoreUpdate(
                state = NoticeStoreState(book = step.book, links = false),
                persist = step.dirty || state.links,
                result = true to step.effect.stringList("clear_os_ids"),
            )
        } ?: return null
        if (adopted.first) {
            cancelAll(adopted.second)
            scopedSupport = null
            resnapshotNeeded = true
            reconcileNeeded = true
        }
        if (!permission() || !preference()) {
            withdrawConsent()
            return NOTICE_PARK_MS
        }
        reconcileActiveOsIfNeeded(boundScope, stepEpoch)
        requestVisibleRefresh()

        if (supportFor(boundScope) == NoticeSupport.Unknown) {
            runProbe(boundScope, stepEpoch)?.let { return it }
        }
        if (supportFor(boundScope) == NoticeSupport.Older) return NOTICE_PARK_MS
        if (epochChanged(boundScope, stepEpoch)) return null

        if (resnapshotNeeded || store.read().generation.isEmpty()) {
            runSnapshot(boundScope, stepEpoch)?.let { return it }
        }
        if (epochChanged(boundScope, stepEpoch)) return null

        runChanges(boundScope, stepEpoch)?.let { return it }
        if (epochChanged(boundScope, stepEpoch)) return null

        val elapsed = (clockMs() - startedAt).coerceAtLeast(0L)
        return if (elapsed < NOTICE_LOOP_FLOOR_MS) NOTICE_LOOP_FLOOR_MS - elapsed else null
    }

    private fun runProbe(boundScope: String, stepEpoch: Long): Long? {
        val listFetch = transport.get(NOTICE_PROBE_LIST)
        if (epochChanged(boundScope, stepEpoch)) return null
        return when (val list = NoticeRust.listProbe(listFetch.status, listFetch.body, listFetch.bodyTruncated)) {
            ListProbeOutcome.Older -> { setSupport(boundScope, stepEpoch, NoticeSupport.Older); consecutiveErrors = 0; NOTICE_PARK_MS }
            ListProbeOutcome.Locked, ListProbeOutcome.Denied, ListProbeOutcome.Retry -> backoffDelayMs()
            is ListProbeOutcome.NeedsReady -> {
                val readyFetch = transport.get(NOTICE_READY_DOCUMENT)
                if (epochChanged(boundScope, stepEpoch)) return null
                when (NoticeRust.readyProbe(list.meta, readyFetch.status, readyFetch.body, readyFetch.bodyTruncated)) {
                    ReadyProbeOutcome.Ready -> { setSupport(boundScope, stepEpoch, NoticeSupport.PageReady); consecutiveErrors = 0; null }
                    ReadyProbeOutcome.ApiOnly -> { setSupport(boundScope, stepEpoch, NoticeSupport.ApiOnly); consecutiveErrors = 0; null }
                    ReadyProbeOutcome.Locked, ReadyProbeOutcome.Denied, ReadyProbeOutcome.Retry -> backoffDelayMs()
                }
            }
        }
    }

    private fun runSnapshot(boundScope: String, stepEpoch: Long): Long? {
        repeat(NOTICE_MAX_SNAPSHOT_PASSES) {
            if (epochChanged(boundScope, stepEpoch)) return null
            val page = fetchMergedSnapshotPage(boundScope, stepEpoch)
            if (page == null) {
                if (epochChanged(boundScope, stepEpoch)) return null
                return if (supportFor(boundScope) == NoticeSupport.Older) NOTICE_PARK_MS else backoffDelayMs()
            }
            val effect = applyBoundCommand(boundScope, stepEpoch) {
                mapOf(
                    "cmd" to "apply_snapshot",
                    "page" to page.raw,
                    "lens" to lensMap(includeVisible = true),
                    "max_detail_checks" to NOTICE_MAX_DETAIL_CHECKS,
                )
            } ?: return if (epochChanged(boundScope, stepEpoch)) null else backoffDelayMs()
            cancelAll(effect.stringList("clear_os_ids"))

            val needDetails = effect.stringList("need_detail_ids")
            for (id in needDetails) {
                if (epochChanged(boundScope, stepEpoch)) return null
                if (!fetchAndApplyDetail(id, page.generation, page.revision, "catch_up", false, boundScope, stepEpoch)) {
                    return if (epochChanged(boundScope, stepEpoch)) null else backoffDelayMs()
                }
            }
            (effect["advance_cursor"] as? BigDecimal)?.let { advance ->
                if (applyBoundCommand(boundScope, stepEpoch) { mapOf("cmd" to "advance_cursor", "revision" to advance) } == null) {
                    return if (epochChanged(boundScope, stepEpoch)) null else backoffDelayMs()
                }
            }
            if (effect["more_detail_checks_pending"] != true) {
                if (epochChanged(boundScope, stepEpoch)) return null
                resnapshotNeeded = false
                consecutiveErrors = 0
                return null
            }
            if (needDetails.isEmpty()) return backoffDelayMs()
        }
        return NOTICE_LOOP_FLOOR_MS
    }

    private fun fetchMergedSnapshotPage(boundScope: String, stepEpoch: Long): ParsedCollection? {
        var path: String? = NOTICE_PAGE_PATH
        var pageIndex = 0
        var firstPage: ParsedCollection? = null
        val mergedItems = mutableListOf<Any?>()
        val seenIds = HashSet<String>()
        var lastCursor: String? = null
        while (path != null && pageIndex < NOTICE_PAGE_CAP) {
            if (epochChanged(boundScope, stepEpoch)) return null
            val fetch = transport.get(path)
            if (epochChanged(boundScope, stepEpoch)) return null
            if (fetch.status == 404 || fetch.status == 501) {
                setSupport(boundScope, stepEpoch, NoticeSupport.Older)
                consecutiveErrors = 0
                return null
            }
            if (fetch.status != 200 || fetch.body == null || fetch.bodyTruncated) return null
            val parsed = NoticeRust.parseCollection(fetch.body) ?: return null
            if (firstPage == null) firstPage = parsed else if (parsed.generation != firstPage.generation) return null
            for (item in (parsed.raw["items"] as? List<*>).orEmpty()) {
                val id = (item as? Map<*, *>)?.get("id") as? String
                if (id != null && seenIds.add(id)) mergedItems += item
            }
            lastCursor = parsed.cursor
            val outstanding = outstandingIds(store.read().book)
            path = if (outstanding.all { it in seenIds } || lastCursor.isNullOrBlank()) null
            else "$NOTICE_PAGE_PATH&cursor=${URLEncoder.encode(lastCursor, Charsets.UTF_8.name())}"
            pageIndex++
        }
        val base = firstPage ?: return null
        val combined = linkedMapOf<String, Any?>(
            "generation" to base.generation,
            "revision" to base.revision,
            "unread_total" to (base.raw["unread_total"] ?: BigDecimal.ZERO),
            "cursor" to lastCursor,
            "items" to mergedItems,
        )
        return ParsedCollection(combined, base.generation, base.revision, lastCursor)
    }

    private fun runChanges(boundScope: String, stepEpoch: Long): Long? {
        val currentState = store.read()
        if (currentState.scope != boundScope) return null
        val generation = currentState.generation
        if (generation.isEmpty()) { resnapshotNeeded = true; return null }
        val fetch = transport.get(noticeChangesPath(generation, currentState.feedRevision))
        if (epochChanged(boundScope, stepEpoch)) return null
        if (!permission() || !preference()) { withdrawConsent(); return NOTICE_PARK_MS }
        if (fetch.status == 404 || fetch.status == 501) { setSupport(boundScope, stepEpoch, NoticeSupport.Older); consecutiveErrors = 0; return NOTICE_PARK_MS }
        if (fetch.status != 200 || fetch.body == null || fetch.bodyTruncated) return backoffDelayMs()
        val parsed = NoticeRust.parseChanges(fetch.body) ?: return backoffDelayMs()
        val effect = applyBoundCommand(boundScope, stepEpoch, newLinks = parsed.sealedNoticeLinks) {
            mapOf("cmd" to "apply_changes", "batch" to parsed.raw, "lens" to lensMap(includeVisible = true))
        } ?: return if (epochChanged(boundScope, stepEpoch)) null else backoffDelayMs()
        cancelAll(effect.stringList("clear_os_ids"))

        if (effect["need_resnapshot"] == true) {
            if (!epochChanged(boundScope, stepEpoch)) {
                resnapshotNeeded = true
                consecutiveErrors = 0
            }
            return null
        }

        val pageReady = supportFor(boundScope) == NoticeSupport.PageReady
        for (task in parseChangeTasks(effect["fetch_details"])) {
            if (epochChanged(boundScope, stepEpoch)) return null
            val arrival = if (pageReady && parsed.sealedNoticeLinks && task.alert) "live" else "catch_up"
            if (!fetchAndApplyDetail(task.id, parsed.generation, task.revision, arrival, task.alert, boundScope, stepEpoch)) {
                return if (epochChanged(boundScope, stepEpoch)) null else backoffDelayMs()
            }
        }
        (effect["advance_cursor"] as? BigDecimal)?.let { advance ->
            if (applyBoundCommand(boundScope, stepEpoch) { mapOf("cmd" to "advance_cursor", "revision" to advance) } == null) {
                return if (epochChanged(boundScope, stepEpoch)) null else backoffDelayMs()
            }
        }
        consecutiveErrors = 0
        return null
    }

    private fun fetchAndApplyDetail(
        id: String,
        expectedGeneration: String,
        revision: BigDecimal,
        arrival: String,
        changeAlert: Boolean,
        boundScope: String,
        stepEpoch: Long,
    ): Boolean {
        val fetch = transport.get("/api/notifications/$id")
        if (epochChanged(boundScope, stepEpoch)) return false
        if (fetch.status == 404) {
            val effect = applyBoundCommand(boundScope, stepEpoch) {
                mapOf(
                    "cmd" to "apply_missing",
                    "id" to id,
                    "expected_generation" to expectedGeneration,
                    "revision" to revision,
                    "lens" to lensMap(includeVisible = true),
                )
            } ?: return false
            (effect["clear_os_id"] as? String)?.let(poster::cancel)
            return true
        }
        if (fetch.status != 200 || fetch.body == null || fetch.bodyTruncated) return false
        val detail = NoticeRust.parseDetail(fetch.body, expectedId = id) ?: return false
        if (detail.generation != expectedGeneration) return false
        return store.withLock { state ->
            if (epochChanged(boundScope, stepEpoch) || state.scope != boundScope) {
                return@withLock NoticeStoreUpdate(state, persist = false, result = false)
            }
            val (step, recovered) = runBookStep(
                state.book,
                mapOf(
                    "cmd" to "apply_detail",
                    "detail" to detail.raw,
                    "arrival" to arrival,
                    "change_alert" to changeAlert,
                    "change_revision" to revision,
                    "lens" to lensMap(includeVisible = true),
                ),
                boundScope,
            )
            var working = NoticeStoreState(book = step.book, links = if (recovered) false else state.links)
            var dirty = step.dirty || (recovered && state.links)
            (step.effect["clear_os_id"] as? String)?.let(poster::cancel)
            if (step.effect["should_post"] == true) {
                val openPath = noticeLivePath(detail.id)
                val tag = noticeTag(boundScope, openPath)
                if (poster.post(tag, detail.title, detail.body, openPath, noticeMark(boundScope, tag))) {
                    val (markStep, _) = runBookStep(
                        working.book,
                        mapOf("cmd" to "mark_posted", "id" to detail.id, "os_id" to tag, "revision" to revision),
                        boundScope,
                    )
                    working = working.copy(book = markStep.book)
                    dirty = dirty || markStep.dirty
                }
            }
            NoticeStoreUpdate(state = working, persist = dirty, result = true)
        }
    }

    private fun reconcileActiveOsIfNeeded(boundScope: String, stepEpoch: Long) {
        if (!reconcileNeeded) return
        store.withLock { state ->
            if (!reconcileNeeded || epochChanged(boundScope, stepEpoch) || state.scope != boundScope) {
                return@withLock NoticeStoreUpdate(state, persist = false, result = Unit)
            }
            val active = activeBanners() ?: return@withLock NoticeStoreUpdate(state, persist = false, result = Unit)
            reconcileNeeded = false
            cancelMarked(active, keepScope = boundScope)
            val (step, recovered) = runBookStep(
                state.book,
                mapOf("cmd" to "reconcile_active_os_ids", "active_os_ids" to active.map { it.tag }),
                boundScope,
            )
            NoticeStoreUpdate(
                state = NoticeStoreState(book = step.book, links = if (recovered) false else state.links),
                persist = step.dirty || (recovered && state.links),
                result = Unit,
            )
        }
    }

    private fun applyBoundCommand(
        boundScope: String,
        stepEpoch: Long,
        newLinks: Boolean? = null,
        commandBuilder: () -> Map<String, Any?>,
    ): Map<*, *>? = store.withLock { state ->
        if (epochChanged(boundScope, stepEpoch) || state.scope != boundScope) {
            return@withLock NoticeStoreUpdate(state, persist = false, result = null)
        }
        val (step, recovered) = runBookStep(state.book, commandBuilder(), boundScope)
        val nextLinks = when {
            newLinks != null -> newLinks
            recovered -> false
            else -> state.links
        }
        NoticeStoreUpdate(
            state = NoticeStoreState(book = step.book, links = nextLinks),
            persist = step.dirty || nextLinks != state.links,
            result = step.effect,
        )
    }

    private fun runBookStep(
        book: Map<*, *>?,
        command: Map<String, Any?>,
        expectedScope: String,
    ): Pair<BookStepOutcome, Boolean> {
        NoticeRust.bookStep(book, command)?.let { return it to false }
        // Corrupt persisted book: seed a fresh book with expectedScope before applying command.
        val seeded = if (expectedScope.isNotEmpty() && command["cmd"] != "apply_pairing_change") {
            NoticeRust.bookStep(null, mapOf("cmd" to "apply_pairing_change", "new_scope" to expectedScope))?.book
        } else {
            null
        }
        val recovered = NoticeRust.bookStep(seeded, command)
            ?: error("Rust notice book_step rejected command ${command["cmd"]}")
        return recovered.copy(dirty = true) to true
    }

    private fun lensMap(includeVisible: Boolean): Map<String, Any?> = mapOf(
        "permission" to permission(),
        "preference" to preference(),
        "foreground_notice_id" to if (includeVisible) noticeVisibleId(visibleRaw()) else null,
        "history_visible" to false,
    )

    private fun epochChanged(boundScope: String, stepEpoch: Long): Boolean =
        epoch.get() != stepEpoch || scope() != boundScope

    /**
     * Cancels the lane's own banners except those of [keepScope]. The book can lose one: a post whose
     * save failed is unknown once the app is killed. A banner without a mark is never touched here.
     */
    private fun cancelMarked(active: List<NoticeBanner>?, keepScope: String) {
        for ((tag, mark) in active.orEmpty()) {
            if (mark == null) continue
            if (keepScope.isEmpty() || mark != noticeMark(keepScope, tag)) poster.cancel(tag)
        }
    }

    private fun cancelAll(tags: List<String>) {
        for (tag in tags) if (tag.isNotEmpty()) poster.cancel(tag)
    }
}

private fun outstandingIds(book: Map<*, *>?): List<String> {
    val entries = book?.get("entries") as? Map<*, *> ?: return emptyList()
    return entries.entries.mapNotNull { (id, value) ->
        val idStr = id as? String ?: return@mapNotNull null
        if ((value as? Map<*, *>)?.get("outstanding") == true) idStr else null
    }
}

private fun Map<*, *>.stringList(key: String): List<String> =
    (this[key] as? List<*>)?.mapNotNull { it as? String }.orEmpty()

private fun parseChangeTasks(raw: Any?): List<ChangeFetchTask> =
    (raw as? List<*>).orEmpty().mapNotNull { entry ->
        val map = entry as? Map<*, *> ?: return@mapNotNull null
        val id = map["id"] as? String ?: return@mapNotNull null
        val revision = map["revision"] as? BigDecimal ?: return@mapNotNull null
        ChangeFetchTask(id, revision, map["alert"] == true)
    }

/** Waits out [delay] on a monotonic clock unless [kicked] is set. [NOTICE_PARK_MS] waits without deadline. */
fun noticeAwait(lock: Object, kicked: AtomicBoolean, delay: Long?) {
    if (delay == null || delay == 0L) return
    synchronized(lock) {
        if (delay == NOTICE_PARK_MS) {
            while (!kicked.get()) lock.wait()
        } else if (delay > 0L) {
            val bounded = delay.coerceIn(NOTICE_LOOP_FLOOR_MS, NOTICE_AWAIT_MAX_MS)
            val deadlineNs = System.nanoTime() + bounded * 1_000_000L
            while (!kicked.get()) {
                val remainNs = deadlineNs - System.nanoTime()
                if (remainNs <= 0L) break
                lock.wait((remainNs + 999_999L) / 1_000_000L)
            }
        }
        kicked.set(false)
    }
}
