// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.push

import app.solstone.core.pl.parseJson
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

internal const val NOTICE_PROBE_LIST = "/api/notifications?limit=1"
internal const val NOTICE_READY_DOCUMENT = "/app/notifications/ready.json"
internal const val NOTICE_PAGE_PATH = "/api/notifications?limit=50"
internal const val NOTICE_CHANGES_WAIT_SECONDS = 20
internal const val NOTICE_PARK_MS = -1L
internal const val NOTICE_BACKOFF_MIN_MS = 2_000L
private const val NOTICE_BACKOFF_MAX_MS = 30_000L
private const val NOTICE_PAGE_CAP = 4

internal enum class LiveNoticeMode {
    Stop,
    Backoff,
    Reconcile,
}

/** List-present stays on the reconcile path, including when the ready document fails. */
internal fun liveNoticeMode(list: NoticeResponse): LiveNoticeMode = when (list) {
    NoticeResponse.Present -> LiveNoticeMode.Reconcile
    NoticeResponse.Locked, NoticeResponse.Denied, NoticeResponse.Offline -> LiveNoticeMode.Backoff
    else -> LiveNoticeMode.Stop
}

internal fun noticeChangesPath(generation: String, since: Long): String {
    val encoded = URLEncoder.encode(generation, Charsets.UTF_8.name())
    return "/api/notifications/changes?generation=$encoded&since=$since&wait=$NOTICE_CHANGES_WAIT_SECONDS"
}

internal fun noticeLivePath(id: String): String = "/app/notifications/$id"

internal fun noticeSealedTag(scope: String, openPath: String): String =
    noticeTag(scope, "sealed\n$openPath")

interface NoticeTransport {
    fun get(path: String): NoticeFetch
    fun cancel()
}

data class NoticeFetch(val status: Int?, val body: String?)

interface NoticePoster {
    fun post(tag: String, title: String, body: String, openPath: String?): Boolean
    fun cancel(tag: String)
}

private sealed interface DetailResult {
    data class Found(val read: Boolean, val state: String?, val title: String, val body: String) : DetailResult
    data object Missing : DetailResult
    data object Failed : DetailResult
}

private data class ChangeItem(val id: String, val revision: Long, val cancel: Boolean, val alert: Boolean)

private data class ChangeBody(
    val versionOk: Boolean,
    val generation: String,
    val revision: Long,
    val reset: Boolean,
    val links: Boolean,
    val items: List<ChangeItem>,
)

private data class PageItem(val id: String, val revision: Long, val read: Boolean, val state: String?, val alert: Boolean)

private data class PageBody(
    val generation: String?,
    val revision: Long,
    val items: List<PageItem>,
    val nextPath: String?,
)

/**
 * One subscriber for live changes and sealed receipts. The decider is the packed
 * `solstone_notice_decide` result. This type does not choose the effect itself.
 */
class NoticeLane(
    private val scope: () -> String,
    private val decide: (NoticeFact) -> Int,
    private val transport: NoticeTransport,
    private val poster: NoticePoster,
    private val store: NoticeStore,
    private val permission: () -> Boolean,
    private val preference: () -> Boolean,
    private val now: () -> Long = { System.currentTimeMillis() },
    private val visibleRaw: (() -> String?)? = null,
) {
    private val inWait = AtomicBoolean(false)
    private val epoch = AtomicLong(0)
    private val resumeRequested = AtomicBoolean(false)
    private var launched = false
    private var needsSnapshot = true
    private var knownReady = false
    private var stoppedFor: String? = null
    private var notBefore = 0L
    private var backoffMs = NOTICE_BACKOFF_MIN_MS
    private var lastStepScope: String? = null
    private var lastStepEpoch: Long = -1L

    fun beginWait(): Boolean = inWait.compareAndSet(false, true)

    internal fun epochNow(): Long = epoch.get()

    /** Clears an unsupported park so the next pass may probe once. */
    fun resume() {
        resumeRequested.set(true)
    }

    /** One pass. A returned delay is how long the caller waits before the next pass. [NOTICE_PARK_MS] waits for a signal. */
    fun step(): Long? {
        if (resumeRequested.getAndSet(false)) {
            stoppedFor = null
            notBefore = 0
            backoffMs = NOTICE_BACKOFF_MIN_MS
        }
        val stepEpoch = epoch.get()
        val stepScope = scope()
        if (stepScope != lastStepScope || stepEpoch != lastStepEpoch) {
            lastStepScope = stepScope
            lastStepEpoch = stepEpoch
            knownReady = false
            needsSnapshot = true
            stoppedFor = null
            notBefore = 0
            backoffMs = NOTICE_BACKOFF_MIN_MS
        }
        if (stepScope.isEmpty()) {
            adoptScope()
            knownReady = false
            stoppedFor = null
            return NOTICE_PARK_MS
        }
        adoptScope()
        if (epoch.get() != stepEpoch || scope() != stepScope) return null
        if (!permission() || !preference()) {
            if (inWait.get() || store.read().items.values.any { it.outstanding }) withdrawConsent()
            knownReady = false
            return NOTICE_PARK_MS
        }
        // An unsupported journal stays quiet until resume, retry, or a new pairing.
        if (stoppedFor == stepScope) return NOTICE_PARK_MS
        val clock = now()
        if (clock < notBefore) return notBefore - clock

        val held = store.read()
        val skipProbes = knownReady && launched && !needsSnapshot && held.generation != null && held.scope == stepScope
        val list = if (skipProbes) {
            NoticeResponse.Present
        } else {
            val listFetch = transport.get(NOTICE_PROBE_LIST)
            classifyNoticeResponse(listFetch.status, listFetch.body)
        }
        if (epoch.get() != stepEpoch || scope() != stepScope) return null
        val ready = if (skipProbes) {
            NoticeResponse.Present
        } else if (list == NoticeResponse.Present) {
            val readyFetch = transport.get(NOTICE_READY_DOCUMENT)
            classifyNoticeResponse(readyFetch.status, readyFetch.body)
        } else {
            null
        }
        if (epoch.get() != stepEpoch || scope() != stepScope) return null
        when (liveNoticeMode(list)) {
            LiveNoticeMode.Stop -> {
                knownReady = false
                stoppedFor = stepScope
                notBefore = 0
                backoffMs = NOTICE_BACKOFF_MIN_MS
                return NOTICE_PARK_MS
            }
            LiveNoticeMode.Backoff -> {
                knownReady = false
                stoppedFor = null
                val wait = backoffMs
                notBefore = clock + wait
                backoffMs = (backoffMs * 2).coerceAtMost(NOTICE_BACKOFF_MAX_MS)
                return wait
            }
            LiveNoticeMode.Reconcile -> {
                stoppedFor = null
                notBefore = 0
                val pageReady = ready == NoticeResponse.Present
                if (!launched || needsSnapshot || store.read().generation == null) {
                    if (!snapshot(stepScope, stepEpoch)) {
                        if (epoch.get() != stepEpoch || scope() != stepScope) return null
                        needsSnapshot = true
                        knownReady = false
                        return NOTICE_BACKOFF_MIN_MS
                    }
                    if (epoch.get() != stepEpoch || scope() != stepScope) return null
                    launched = true
                    needsSnapshot = false
                }
                val memory = store.read()
                if (epoch.get() != stepEpoch || scope() != stepScope || memory.scope != stepScope) return null
                val generation = memory.generation
                if (generation == null) {
                    needsSnapshot = true
                    knownReady = false
                    return NOTICE_BACKOFF_MIN_MS
                }
                if (!beginWait()) return null
                val fetch = try {
                    if (epoch.get() != stepEpoch || scope() != stepScope) return null
                    transport.get(noticeChangesPath(generation, memory.since))
                } finally {
                    endWait()
                }
                if (epoch.get() != stepEpoch || scope() != stepScope) return null
                if (!permission() || !preference()) {
                    withdrawConsent()
                    return NOTICE_PARK_MS
                }
                if (fetch.status == null) {
                    needsSnapshot = true
                    knownReady = false
                    return NOTICE_BACKOFF_MIN_MS
                }
                if (fetch.status != 200 || fetch.body == null) {
                    knownReady = false
                    if (fetch.status == 404 || fetch.status == 501) {
                        stoppedFor = stepScope
                        backoffMs = NOTICE_BACKOFF_MIN_MS
                        return NOTICE_PARK_MS
                    }
                    needsSnapshot = true
                    return NOTICE_BACKOFF_MIN_MS
                }
                val parsed = parseChanges(fetch.body)
                if (parsed == null || !parsed.versionOk) {
                    knownReady = false
                    val wait = backoffMs
                    notBefore = now() + wait
                    backoffMs = (backoffMs * 2).coerceAtMost(NOTICE_BACKOFF_MAX_MS)
                    return wait
                }
                if (applyBound(stepScope, stepEpoch, generation, fetch.body, pageReady)) return NOTICE_BACKOFF_MIN_MS
                if (epoch.get() != stepEpoch || scope() != stepScope) return null
                backoffMs = NOTICE_BACKOFF_MIN_MS
                knownReady = pageReady
                return null
            }
        }
    }

    /**
     * Applies one changes body that was requested for [boundScope] at [boundEpoch].
     * Returns true when the body was unusable or a detail failure left the cursor where it was.
     */
    fun applyBound(
        boundScope: String,
        boundEpoch: Long,
        boundGeneration: String?,
        body: String,
        pageReady: Boolean,
    ): Boolean {
        val parsed = parseChanges(body) ?: return true
        if (!parsed.versionOk) return true
        if (responseIsStale(boundScope, boundEpoch, boundGeneration)) return false
        val details = linkedMapOf<String, DetailResult>()
        if (!parsed.reset) {
            for (item in parsed.items) {
                if (item.cancel) continue
                when (val detail = fetchDetail(item.id, parsed.generation)) {
                    DetailResult.Failed -> return true
                    else -> details[item.id] = detail
                }
            }
        }
        val visibleId = if (visibleRaw != null && !parsed.reset && batchInterrupts(store.read(), boundScope, boundEpoch, boundGeneration, parsed, details, pageReady)) {
            sampleVisibleId()
        } else {
            null
        }
        val gap = store.edit { memory ->
            if (storedResponseIsStale(memory, boundScope, boundEpoch, boundGeneration)) {
                return@edit memory to false
            }
            val base = memory.copy(scope = boundScope)
            // A reset for the generation already held is a gap, not a new journal.
            val sameGenerationGap = parsed.reset && base.generation != null && base.generation == parsed.generation
            val next = when {
                sameGenerationGap -> base.copy(since = parsed.revision, links = parsed.links)
                parsed.reset -> resetScope(base, parsed)
                else -> applyChanges(base, parsed, details, pageReady, visibleId)
            }
            next to sameGenerationGap
        }
        if (gap) needsSnapshot = true
        return false
    }

    fun onSealed(title: String, body: String, open: String): Boolean {
        val id = noticeItemId(open) ?: return false
        val boundScope = scope()
        val boundEpoch = epoch.get()
        // Any valid item path belongs to this lane; never fall back to the legacy notifier on stale or empty scope.
        if (boundScope.isEmpty()) return true
        val visibleId = if (visibleRaw != null && sealedInterrupts(boundScope, id)) {
            sampleVisibleId()
        } else {
            null
        }
        store.edit { memory ->
            if (scope() != boundScope || epoch.get() != boundEpoch) return@edit memory to Unit
            if (memory.scope.isNotEmpty() && memory.scope != boundScope) return@edit memory to Unit
            applySealed(memory, boundScope, title, body, open, id, bit(visibleId == id)) to Unit
        }
        return true
    }

    /** Drops outstanding journal tags now. A parked read is cancelled before it is applied. */
    fun withdrawConsent() {
        if (permission() && preference()) return
        epoch.incrementAndGet()
        store.edit { memory ->
            var next = memory
            for (ref in memory.items.values) {
                if (!ref.outstanding) continue
                if (ref.tag.isNotEmpty()) poster.cancel(ref.tag)
                next = next.copy(items = next.items + (ref.id to ref.copy(outstanding = false)))
            }
            next to Unit
        }
        transport.cancel()
    }

    /** The pairing changed. Outstanding tags for the scope we no longer hold are dropped first. */
    fun pairingChanged() {
        epoch.incrementAndGet()
        adoptScope()
        transport.cancel()
    }

    private fun endWait() {
        inWait.set(false)
    }

    /** A body from an older scope, epoch, or generation is not applied and is not fetched. */
    private fun responseIsStale(boundScope: String, boundEpoch: Long, boundGeneration: String?): Boolean {
        if (scope() != boundScope || epoch.get() != boundEpoch) return true
        return storedResponseIsStale(store.read(), boundScope, boundEpoch, boundGeneration)
    }

    private fun storedResponseIsStale(
        memory: NoticeMemory,
        boundScope: String,
        boundEpoch: Long,
        boundGeneration: String?,
    ): Boolean {
        if (scope() != boundScope || epoch.get() != boundEpoch) return true
        if (memory.scope.isNotEmpty() && memory.scope != boundScope) return true
        return memory.generation != null && boundGeneration != null && memory.generation != boundGeneration
    }

    private fun adoptScope() {
        val current = scope()
        store.edit { memory ->
            if (memory.scope == current) return@edit memory to Unit
            for (ref in memory.items.values) {
                if (ref.outstanding && ref.tag.isNotEmpty()) poster.cancel(ref.tag)
            }
            NoticeMemory(scope = current) to Unit
        }
    }

    private fun snapshot(boundScope: String, boundEpoch: Long): Boolean {
        var path: String? = NOTICE_PAGE_PATH
        var page = 0
        var sinceFromFirst: Long? = null
        var generation: String? = null
        val seen = linkedMapOf<String, PageItem>()
        while (path != null && page < NOTICE_PAGE_CAP) {
            val fetch = transport.get(path)
            if (fetch.status != 200 || fetch.body == null) return false
            val parsed = parsePage(fetch.body) ?: return false
            if (page == 0) {
                sinceFromFirst = parsed.revision
                generation = parsed.generation
            } else if (parsed.generation != generation) {
                // Pages from two generations are not one snapshot. Retry the whole read.
                return false
            }
            for (item in parsed.items) seen[item.id] = item
            val outstanding = store.read().items.values.filter { it.outstanding && journalId(it.id) }.map { it.id }
            path = if (outstanding.all { it in seen }) null else parsed.nextPath
            page++
        }
        val missing = store.read().items.values
            .filter { it.outstanding && journalId(it.id) && it.id !in seen }
            .map { it.id }
        val details = linkedMapOf<String, DetailResult>()
        for (id in missing) details[id] = fetchDetail(id, generation)
        val firstSince = sinceFromFirst ?: return false
        return store.edit { memory ->
            if (scope() != boundScope || epoch.get() != boundEpoch) return@edit memory to false
            if (memory.scope.isNotEmpty() && memory.scope != boundScope) return@edit memory to false
            // A stored generation that names a different journal is cleared before the new rows.
            val replaced = memory.generation != null && generation != null && memory.generation != generation
            var next = if (replaced) {
                for (ref in memory.items.values) {
                    if (ref.outstanding && ref.tag.isNotEmpty()) poster.cancel(ref.tag)
                }
                NoticeMemory(
                    scope = boundScope,
                    generation = generation,
                    since = firstSince,
                    links = memory.links,
                )
            } else {
                var kept = memory.copy(scope = boundScope, since = firstSince)
                if (generation != null) kept = kept.copy(generation = generation)
                kept
            }
            for (item in seen.values) {
                next = applyCatchUp(next, item.id, item.revision, item.read, item.state, item.alert, null, null)
            }
            for ((id, detail) in details) {
                val ref = next.items[id]
                next = when (detail) {
                    DetailResult.Failed -> next
                    DetailResult.Missing -> clearRef(next, ref)
                    is DetailResult.Found -> if (detail.read || ref == null) {
                        clearRef(next, ref)
                    } else {
                        applyCatchUp(next, id, ref.revision ?: firstSince, false, detail.state, false, null, null)
                    }
                }
            }
            next to true
        }
    }

    private fun resetScope(memory: NoticeMemory, parsed: ChangeBody): NoticeMemory {
        val fact = NoticeFact(
            scopeChanged = 1,
            sameScope = 1,
            revision = NOTICE_REVISION_NEWER,
            arrival = NOTICE_ARRIVAL_LIVE,
            disposition = NOTICE_DISPOSITION_EVENT,
            alert = 1,
            read = 0,
            explicitUnread = 0,
            settled = 0,
            outstanding = 0,
            permission = bit(permission()),
            preference = bit(preference()),
            foreground = 0,
        )
        val decision = decodeNoticeDecision(decide(fact))
        if (decision?.effect == NoticeEffect.Reset) {
            // The reset call writes nothing from the payload that arrived with it.
        }
        for (ref in memory.items.values) {
            if (ref.outstanding && ref.tag.isNotEmpty()) poster.cancel(ref.tag)
        }
        return NoticeMemory(
            scope = memory.scope,
            generation = parsed.generation,
            since = parsed.revision,
            links = parsed.links,
        )
    }

    private fun applyChanges(
        memory: NoticeMemory,
        parsed: ChangeBody,
        details: Map<String, DetailResult>,
        pageReady: Boolean,
        visibleId: String?,
    ): NoticeMemory {
        var next = memory.copy(links = parsed.links, generation = parsed.generation)
        for (item in parsed.items) {
            if (item.cancel) {
                next = applyLiveItem(
                    next,
                    item.id,
                    item.revision,
                    NOTICE_ARRIVAL_CATCH_UP,
                    NOTICE_DISPOSITION_WITHDRAWN,
                    alert = false,
                    read = false,
                    explicitUnread = false,
                    title = null,
                    body = null,
                    openPath = noticeLivePath(item.id),
                )
                continue
            }
            when (val detail = details[item.id]) {
                null, DetailResult.Failed -> return memory
                DetailResult.Missing -> {
                    val existing = next.items[item.id]
                    if (existing?.outstanding == true) next = clearRef(next, existing)
                }
                is DetailResult.Found -> {
                    val existing = next.items[item.id]
                    val explicit = existing?.settled == true && !detail.read
                    val arrival = if (pageReady && parsed.links && item.alert) {
                        NOTICE_ARRIVAL_LIVE
                    } else {
                        NOTICE_ARRIVAL_CATCH_UP
                    }
                    val disposition = dispositionCode(detail.state)
                    next = applyLiveItem(
                        next,
                        item.id,
                        item.revision,
                        arrival,
                        disposition,
                        alert = item.alert,
                        read = detail.read,
                        explicitUnread = explicit,
                        title = detail.title,
                        body = detail.body,
                        openPath = noticeLivePath(item.id),
                        foreground = bit(visibleId != null && visibleId == item.id),
                    )
                }
            }
        }
        return next.copy(since = parsed.revision)
    }

    private fun applyCatchUp(
        memory: NoticeMemory,
        id: String,
        revision: Long,
        read: Boolean,
        state: String?,
        alert: Boolean,
        title: String?,
        body: String?,
    ): NoticeMemory {
        val stored = memory.items[id]
        // A row revision is not the feed cursor. An older number still describes this alert.
        val compared = if (stored?.outstanding == true && stored.revision != null && revision < stored.revision) {
            stored.revision
        } else {
            revision
        }
        return applyLiveItem(
            memory,
            id,
            compared,
            NOTICE_ARRIVAL_CATCH_UP,
            dispositionCode(state),
            alert = alert,
            read = read,
            explicitUnread = memory.items[id]?.settled == true && !read,
            title = title,
            body = body,
            openPath = noticeLivePath(id),
        )
    }

    private fun applyLiveItem(
        memory: NoticeMemory,
        id: String,
        revision: Long,
        arrival: Int,
        disposition: Int,
        alert: Boolean,
        read: Boolean,
        explicitUnread: Boolean,
        title: String?,
        body: String?,
        openPath: String,
        foreground: Int = 0,
    ): NoticeMemory {
        val existing = memory.items[id]
        val fact = NoticeFact(
            scopeChanged = 0,
            sameScope = 1,
            revision = noticeRevisionCode(existing?.revision, revision),
            arrival = arrival,
            disposition = disposition,
            alert = bit(alert),
            read = bit(read),
            explicitUnread = bit(explicitUnread),
            settled = bit(existing?.settled == true),
            outstanding = bit(existing?.outstanding == true),
            permission = bit(permission()),
            preference = bit(preference()),
            foreground = foreground,
        )
        val decision = decodeNoticeDecision(decide(fact)) ?: return memory
        val tagScope = memory.scope.ifEmpty { scope() }
        val tag = existing?.tag?.takeIf { it.isNotEmpty() } ?: noticeTag(tagScope, openPath)
        return applyDecision(memory, id, existing, decision, tag, title, body, openPath, revision)
    }

    private fun applyDecision(
        memory: NoticeMemory,
        id: String,
        existing: NoticeRef?,
        decision: NoticeDecision,
        tag: String,
        title: String?,
        body: String?,
        openPath: String?,
        comparedRevision: Long?,
    ): NoticeMemory {
        if (decision.effect == NoticeEffect.Reset) return memory
        var revision = existing?.revision
        var settled = existing?.settled == true
        var outstanding = existing?.outstanding == true
        var storedTag = existing?.tag ?: ""
        val order = existing?.order ?: nextOrder(memory)
        if (decision.accept && comparedRevision != null) revision = comparedRevision
        if (decision.effect == NoticeEffect.Clear && outstanding) {
            if (storedTag.isNotEmpty()) poster.cancel(storedTag)
            outstanding = false
        }
        val wantsPost = decision.effect == NoticeEffect.Local || decision.effect == NoticeEffect.Sealed
        var posted = false
        if (wantsPost && permission() && preference() && title != null && body != null && openPath != null) {
            posted = poster.post(tag, title, body, openPath)
            if (posted) {
                outstanding = true
                storedTag = tag
            }
        }
        if (decision.remember && (!wantsPost || posted)) settled = true
        val ref = NoticeRef(id, revision, settled, outstanding, storedTag, order)
        return memory.copy(items = memory.items + (id to ref))
    }

    private fun clearRef(memory: NoticeMemory, ref: NoticeRef?): NoticeMemory {
        if (ref == null) return memory
        if (ref.outstanding && ref.tag.isNotEmpty()) poster.cancel(ref.tag)
        return memory.copy(items = memory.items + (ref.id to ref.copy(outstanding = false)))
    }

    private fun sampleVisibleId(): String? {
        val raw = try {
            visibleRaw?.invoke()
        } catch (_: Exception) {
            null
        }
        return noticeVisibleId(raw)
    }

    private fun batchInterrupts(
        memory: NoticeMemory,
        boundScope: String,
        boundEpoch: Long,
        boundGeneration: String?,
        parsed: ChangeBody,
        details: Map<String, DetailResult>,
        pageReady: Boolean,
    ): Boolean {
        if (storedResponseIsStale(memory, boundScope, boundEpoch, boundGeneration)) return false
        if (!pageReady || !parsed.links) return false
        for (item in parsed.items) {
            if (item.cancel || !item.alert) continue
            val detail = details[item.id] as? DetailResult.Found ?: continue
            val existing = memory.items[item.id]
            val explicit = existing?.settled == true && !detail.read
            val disposition = dispositionCode(detail.state)
            if (liveInterrupts(memory, item.id, item.revision, NOTICE_ARRIVAL_LIVE, disposition, true, detail.read, explicit)) {
                return true
            }
        }
        return false
    }

    private fun liveInterrupts(
        memory: NoticeMemory,
        id: String,
        revision: Long,
        arrival: Int,
        disposition: Int,
        alert: Boolean,
        read: Boolean,
        explicitUnread: Boolean,
    ): Boolean {
        val existing = memory.items[id]
        val fact = NoticeFact(
            scopeChanged = 0,
            sameScope = 1,
            revision = noticeRevisionCode(existing?.revision, revision),
            arrival = arrival,
            disposition = disposition,
            alert = bit(alert),
            read = bit(read),
            explicitUnread = bit(explicitUnread),
            settled = bit(existing?.settled == true),
            outstanding = bit(existing?.outstanding == true),
            permission = bit(permission()),
            preference = bit(preference()),
            foreground = 0,
        )
        val decision = decodeNoticeDecision(decide(fact)) ?: return false
        return decision.effect == NoticeEffect.Local || decision.effect == NoticeEffect.Sealed
    }

    private fun sealedInterrupts(boundScope: String, id: String): Boolean {
        val memory = store.read()
        if (memory.scope.isNotEmpty() && memory.scope != boundScope) return false
        val existing = memory.items[id]
        val fact = NoticeFact(
            scopeChanged = 0,
            sameScope = 1,
            revision = NOTICE_REVISION_ABSENT,
            arrival = NOTICE_ARRIVAL_SEALED,
            disposition = NOTICE_DISPOSITION_NONE,
            alert = 0,
            read = 0,
            explicitUnread = 0,
            settled = bit(existing?.settled == true),
            outstanding = bit(existing?.outstanding == true),
            permission = bit(permission()),
            preference = bit(preference()),
            foreground = 0,
        )
        val decision = decodeNoticeDecision(decide(fact)) ?: return false
        return decision.effect == NoticeEffect.Sealed
    }

    private fun applySealed(
        memory: NoticeMemory,
        boundScope: String,
        title: String,
        body: String,
        open: String,
        id: String,
        foreground: Int,
    ): NoticeMemory {
        if (memory.scope.isNotEmpty() && memory.scope != boundScope) return memory
        val tag = if (memory.links) noticeTag(boundScope, open) else noticeSealedTag(boundScope, open)
        val existing = memory.items[id]
        val fact = NoticeFact(
            scopeChanged = 0,
            sameScope = 1,
            revision = NOTICE_REVISION_ABSENT,
            arrival = NOTICE_ARRIVAL_SEALED,
            disposition = NOTICE_DISPOSITION_NONE,
            alert = 0,
            read = 0,
            explicitUnread = 0,
            settled = bit(existing?.settled == true),
            outstanding = bit(existing?.outstanding == true),
            permission = bit(permission()),
            preference = bit(preference()),
            foreground = foreground,
        )
        val decision = decodeNoticeDecision(decide(fact)) ?: return memory.copy(scope = boundScope)
        return applyDecision(
            memory.copy(scope = boundScope),
            id,
            existing,
            decision,
            tag,
            title,
            body,
            open,
            comparedRevision = null,
        )
    }

    private fun fetchDetail(id: String, expectedGeneration: String?): DetailResult {
        val fetch = transport.get("/api/notifications/$id")
        if (fetch.status == null) return DetailResult.Failed
        if (fetch.status == 404) return DetailResult.Missing
        if (fetch.status != 200 || fetch.body == null) return DetailResult.Failed
        return parseDetail(fetch.body, id, expectedGeneration) ?: DetailResult.Failed
    }
}

/**
 * Waits out [delay] unless [kicked] is already set or becomes set.
 * [NOTICE_PARK_MS] waits without a deadline. A kick that arrived first is not lost.
 */
fun noticeAwait(lock: Object, kicked: java.util.concurrent.atomic.AtomicBoolean, delay: Long?) {
    if (delay == null || delay == 0L) return
    synchronized(lock) {
        if (delay == NOTICE_PARK_MS) {
            while (!kicked.get()) lock.wait()
        } else if (delay > 0) {
            val bounded = delay.coerceIn(NOTICE_BACKOFF_MIN_MS, NOTICE_BACKOFF_MAX_MS)
            val deadline = System.currentTimeMillis() + bounded
            while (!kicked.get()) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0) break
                lock.wait(remain)
            }
        }
        kicked.set(false)
    }
}

private fun nextOrder(memory: NoticeMemory): Long =
    (memory.items.values.maxOfOrNull { it.order } ?: 0L) + 1L

private fun bit(on: Boolean): Int = if (on) 1 else 0

private fun journalId(id: String): Boolean = noticeItemPath(noticeLivePath(id))

private fun dispositionCode(state: String?): Int = when (state) {
    "event" -> NOTICE_DISPOSITION_EVENT
    "active" -> NOTICE_DISPOSITION_ACTIVE
    "resolved" -> NOTICE_DISPOSITION_RESOLVED
    "withdrawn" -> NOTICE_DISPOSITION_WITHDRAWN
    else -> NOTICE_DISPOSITION_NONE
}

private fun parseChanges(body: String): ChangeBody? {
    val root = runCatching { parseJson(body) }.getOrNull() as? Map<*, *> ?: return null
    val generation = root["generation"] as? String ?: return null
    val revision = exactJsonLong(root["revision"]) ?: return null
    val items = mutableListOf<ChangeItem>()
    for (row in root["items"] as? List<*> ?: return null) {
        val map = row as? Map<*, *> ?: return null
        val id = map["id"] as? String ?: return null
        if (!noticeItemPath(noticeLivePath(id))) return null
        val itemRevision = exactJsonLong(map["revision"]) ?: return null
        val op = map["op"] as? String ?: return null
        if (op != "upsert" && op != "cancel") return null
        items += ChangeItem(id, itemRevision, cancel = op == "cancel", alert = jsonBooleanTrue(map["alert"]))
    }
    return ChangeBody(
        versionOk = noticeProtocolVersionOne(body),
        generation = generation,
        revision = revision,
        reset = jsonBooleanTrue(root["reset"]),
        links = jsonBooleanTrue(root["sealed_notice_links"]),
        items = items,
    )
}

private fun parsePage(body: String): PageBody? {
    if (!noticeProtocolVersionOne(body)) return null
    val root = runCatching { parseJson(body) }.getOrNull() as? Map<*, *> ?: return null
    val generation = (root["generation"] as? String)?.takeIf { it.isNotBlank() } ?: return null
    val revision = exactJsonLong(root["revision"]) ?: return null
    val items = mutableListOf<PageItem>()
    for (row in root["items"] as? List<*> ?: return null) {
        val map = row as? Map<*, *> ?: return null
        val id = map["id"] as? String ?: return null
        if (!noticeItemPath(noticeLivePath(id))) return null
        val itemRevision = exactJsonLong(map["revision"]) ?: return null
        items += PageItem(
            id = id,
            revision = itemRevision,
            read = jsonBooleanTrue(map["read"]),
            state = map["state"] as? String,
            alert = jsonBooleanTrue(map["alert"]),
        )
    }
    val cursor = root["cursor"] as? String
    val next = if (cursor.isNullOrEmpty()) {
        null
    } else {
        NOTICE_PAGE_PATH + "&cursor=" + URLEncoder.encode(cursor, Charsets.UTF_8.name())
    }
    return PageBody(generation, revision, items, next)
}

private fun parseDetail(body: String, requestedId: String, expectedGeneration: String?): DetailResult.Found? {
    if (!noticeProtocolVersionOne(body)) return null
    val root = runCatching { parseJson(body) }.getOrNull() as? Map<*, *> ?: return null
    val item = root["item"] as? Map<*, *> ?: return null
    val id = item["id"] as? String ?: return null
    if (id != requestedId) return null
    if (expectedGeneration != null && root["generation"] as? String != expectedGeneration) return null
    val title = item["title"] as? String ?: return null
    val text = item["body"] as? String ?: return null
    return DetailResult.Found(
        read = jsonBooleanTrue(item["read"]),
        state = item["state"] as? String,
        title = title,
        body = text,
    )
}
