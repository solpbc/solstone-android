// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.CatalogStagedReview
import app.solstone.core.pl.isValidCatalogImportId
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.observer.harness.SourceStatus

/**
 * Interactive high-touch sources that stay visible on Home even when off or ready to set up, so a
 * fresh install opens to an inviting primary deck rather than an empty grid.
 */
internal val INTERACTIVE_SOURCE_IDS: Set<String> = setOf("audio", "camera", "screen")

/**
 * Steady background feeders on Android. When off or ready to set up they live inside `+ add more`
 * until enabled; once running healthily at scale they fold cleanly into `running quietly (N)`.
 */
internal val BACKGROUND_FEEDER_SOURCE_IDS: Set<String> = setOf(
    "location",
    "calendar",
    WatchCourierStrings.WATCH,
    "obsidian",
    "screenshots",
    "folders",
)

internal data class DeckPartition(
    val gridSources: List<SourceStatus>,
    val quietSources: List<SourceStatus>,
)

internal fun isActiveLocalState(state: SourceState): Boolean =
    state == SourceState.ON ||
        state == SourceState.SETTING_UP ||
        state == SourceState.PAUSED ||
        state == SourceState.NEEDS_ATTENTION

/**
 * Only local watch/device faults promote the watch tile out of `running quietly`. Off-wrist
 * silence (`isSilenceStale`) and journal-level notices (`refused`, unconfirmed mark, offline)
 * are not watch source faults.
 */
internal fun isWatchSourceAttention(watchPage: WatchSourcePageModel?): Boolean =
    watchPage != null && (watchPage.needsAttention || watchPage.storageLow || watchPage.oldPlayServicesNotice != null)

/**
 * Partitions local device sources into visible Home deck tiles ([DeckPartition.gridSources]) and
 * healthy background feeders folded into `running quietly (N)` ([DeckPartition.quietSources]).
 *
 * Rules:
 * - Local Home leads with audio, screen and location. Camera stays in Add more until active.
 * - Paired Home keeps audio, camera and screen on the grid.
 * - Background feeders in `OFF` or `READY_TO_SET_UP` stay out of Home (in `+ add more`).
 * - Background feeders in `NEEDS_ATTENTION`, `PAUSED`, `SETTING_UP`, or watch hardware fault
 *   always promote onto the visible Home grid — never hidden inside `running quietly`.
 * - Folding activates once healthy background feeders exceed 2 (`> 2`) OR total active sources on
 *   this device reach 5 (`>= 5`). Smaller setups (`<= 4` total active and `<= 2` healthy feeders)
 *   display directly on the grid without folding.
 */
internal fun partitionDeckSources(
    sources: List<SourceStatus>,
    foldersEffectiveState: SourceState? = null,
    watchPage: WatchSourcePageModel? = null,
    localStart: Boolean = false,
    configuredPassiveSourceIds: Set<String> = emptySet(),
): DeckPartition {
    fun effectiveStateOf(status: SourceStatus): SourceState =
        if (
            status.sourceId == "folders" &&
            status.reason !in setOf(ReasonCode.STORAGE_FULL, ReasonCode.WISH_STORE_UNREADABLE) &&
            foldersEffectiveState != null
        ) {
            foldersEffectiveState
        } else {
            status.state
        }

    var totalActiveCount = 0
    val visibleOnHome = mutableListOf<SourceStatus>()
    val healthyBackgroundFeeders = mutableListOf<SourceStatus>()

    for (status in sources) {
        val state = effectiveStateOf(status)
        val unreadable = status.reason == ReasonCode.WISH_STORE_UNREADABLE
        val active = isActiveLocalState(state)
        if (active) totalActiveCount++

        if (unreadable) {
            // Core phone sources (including location, which has no separate config store) plus any
            // locally configured passive sources stay on Home; unconfigured passive sources stay in
            // `+ add more` (still honestly `needs attention` there) rather than flooding Home.
            val showOnHome = status.sourceId in INTERACTIVE_SOURCE_IDS ||
                status.sourceId == "location" ||
                status.sourceId in configuredPassiveSourceIds
            if (showOnHome) visibleOnHome += status
            continue
        }

        if (localStart && !active && status.sourceId == "camera") continue
        val isBackground = status.sourceId in BACKGROUND_FEEDER_SOURCE_IDS
        if (!isBackground || (localStart && status.sourceId == "location")) {
            // Interactive sources and non-feeder entries stay on the visible grid.
            visibleOnHome += status
            continue
        }
        if (!active) {
            // Off / unconfigured steady background feeders stay tucked inside `+ add more`.
            continue
        }
        visibleOnHome += status
        val watchFault = status.sourceId == WatchCourierStrings.WATCH && isWatchSourceAttention(watchPage)
        if (state == SourceState.ON && !watchFault) {
            healthyBackgroundFeeders += status
        }
    }

    if (localStart) {
        // Screen is registered after the background sources. Keep the other entries in registry order.
        visibleOnHome.sortBy {
            when (it.sourceId) {
                "audio" -> 0
                "screen" -> 1
                "location" -> 2
                else -> 3
            }
        }
    }

    val shouldFoldQuietly = healthyBackgroundFeeders.isNotEmpty() &&
        (healthyBackgroundFeeders.size > 2 || totalActiveCount >= 5)
    if (!shouldFoldQuietly) {
        return DeckPartition(gridSources = visibleOnHome, quietSources = emptyList())
    }
    val quietIds = healthyBackgroundFeeders.mapTo(HashSet()) { it.sourceId }
    return DeckPartition(
        gridSources = visibleOnHome.filterNot { it.sourceId in quietIds },
        quietSources = healthyBackgroundFeeders,
    )
}

data class MergedStagedReview(
    val importId: String,
    val displayName: String,
    val fileName: String,
    val href: String,
    val days: Long? = null,
    val thoughts: Long? = null,
    val localRow: PhoneImportRow? = null,
)

/**
 * Merges live journal `catalog.waiting.staged_reviews` with local `READY_TO_REVIEW` rows,
 * deduplicating by strict ASCII `YYYYMMDD_HHMMSS` import ID. Entries with invalid IDs or unsafe
 * paths are excluded so no review button can silently no-op.
 */
fun mergedStagedReviews(
    localState: PhoneImportPaneState,
    catalogReviews: List<CatalogStagedReview> = emptyList(),
): List<MergedStagedReview> {
    val localReadyById = linkedMapOf<String, PhoneImportRow>()
    for (row in localState.rows) {
        if (row.kind == ImportRowKind.READY_TO_REVIEW) {
            val id = row.importId
            if (isValidCatalogImportId(id)) {
                localReadyById.putIfAbsent(id!!, row)
            }
        }
    }
    val out = mutableListOf<MergedStagedReview>()
    val seen = hashSetOf<String>()

    for (remote in catalogReviews) {
        if (!isValidCatalogImportId(remote.id)) continue
        val canonicalHref = "/app/import/${remote.id}"
        if (remote.href.isNotEmpty() && remote.href != canonicalHref) continue
        if (!seen.add(remote.id)) continue
        val local = localReadyById[remote.id]
        val title = remote.displayName.trim()
            .ifEmpty { remote.fileName.trim() }
            .ifEmpty { local?.name.orEmpty() }
            .ifEmpty { remote.id }
        out += MergedStagedReview(
            importId = remote.id,
            displayName = title,
            fileName = remote.fileName.trim().ifEmpty { local?.name.orEmpty() },
            href = canonicalHref,
            days = remote.days,
            thoughts = remote.thoughts,
            localRow = local,
        )
    }

    for (row in localState.rows) {
        if (row.kind != ImportRowKind.READY_TO_REVIEW) continue
        val id = row.importId ?: continue
        if (!isValidCatalogImportId(id)) continue
        if (!seen.add(id)) continue
        out += MergedStagedReview(
            importId = id,
            displayName = row.name,
            fileName = row.name,
            href = "/app/import/$id",
            localRow = row,
        )
    }

    return out
}

internal sealed interface ImportTileTapAction {
    data object OpenImportPane : ImportTileTapAction
    data class OpenStagedReview(val path: String) : ImportTileTapAction
}

/**
 * Decides whether tapping Home's `import` tile jumps directly to `/app/import/<id>` (1 tap) or
 * opens `PhoneImportPane`.
 *
 * Jumps straight to the staged review ONLY when the journal is openable and online, no local fault
 * or active/waiting local queue or interrupted/in-progress intake exists, and exactly one valid
 * staged review is waiting.
 */
internal fun importTileTapAction(
    localState: PhoneImportPaneState,
    catalogReviews: List<CatalogStagedReview> = emptyList(),
): ImportTileTapAction {
    if (!localState.journalOpenable || localState.offline) {
        return ImportTileTapAction.OpenImportPane
    }
    val hasLocalPriorityOrQueue = localState.hasNeedsAttention ||
        localState.interrupted ||
        localState.intake != null ||
        localState.rows.any { it.kind != ImportRowKind.READY_TO_REVIEW }
    if (hasLocalPriorityOrQueue) {
        return ImportTileTapAction.OpenImportPane
    }
    val reviews = mergedStagedReviews(localState, catalogReviews)
    return if (reviews.size == 1) {
        ImportTileTapAction.OpenStagedReview(reviews.single().href)
    } else {
        ImportTileTapAction.OpenImportPane
    }
}
