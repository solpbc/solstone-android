// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.CatalogStagedReview
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import java.time.ZoneId

private const val NON_SOURCE_TILE_COUNT = 2

@Composable
fun PhoneDeck(
    loadState: LoadState<SourcesReadModel>,
    contentPadding: PaddingValues,
    gridState: LazyGridState,
    widthClass: WidthClass,
    paneOpen: Boolean,
    onOpenSource: (String) -> Unit,
    onToggle: (String, SourceWish) -> Unit,
    onOpenImport: () -> Unit,
    onOpenAddMore: () -> Unit,
    showWelcome: Boolean = false,
    onConnectJournal: () -> Unit = {},
    onSetOneUp: () -> Unit = {},
    onSendLink: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    hour: Int,
    modifier: Modifier = Modifier,
    extraSourceIds: List<String> = emptyList(),
) {
    val hide = if (paneOpen) Modifier.clearAndSetSemantics { } else Modifier
    val greeting = greetingFor(hour)
    val margin =
        if (widthClass == WidthClass.COMPACT) PHONE_CONTENT_MARGIN_DP.dp
        else PHONE_CONTENT_MARGIN_WIDE_DP.dp
    val columns = if (widthClass == WidthClass.COMPACT) 2 else 3
    val layoutDirection = LocalLayoutDirection.current
    val startInset = margin + contentPadding.calculateStartPadding(layoutDirection)
    val endInset = margin + contentPadding.calculateEndPadding(layoutDirection)
    val greetingInset = contentPadding.calculateTopPadding()
    val readModel = (loadState as? LoadState.Loaded)?.value
    val paired = readModel?.observer?.paired == true
    val foldersState = LocalPhoneFolders.current.state
    val watchPage = LocalPhoneWatchSource.current
    Column(
        modifier
            .fillMaxSize()
            .semantics { paneTitle = greeting }
            .then(hide)
            .testTag("deck"),
    ) {
        PhoneGreetingSlot(
            hour,
            Modifier.padding(start = startInset, end = endInset, top = greetingInset),
        )
        val allSources = readModel?.sources.orEmpty()
        val extraSources = if (extraSourceIds.contains(WatchCourierStrings.WATCH)) {
            listOf(SourceStatus(sourceId = WatchCourierStrings.WATCH, wish = SourceWish.On, state = SourceState.ON, reason = ReasonCode.NONE))
        } else emptyList()
        val combinedSources = (allSources + extraSources).distinctBy { it.sourceId }
        val foldersEffective = if (foldersState.folders.isNotEmpty()) foldersTileState(foldersState) else null
        val partition = partitionDeckSources(
            sources = combinedSources,
            foldersEffectiveState = foldersEffective,
            watchPage = watchPage,
        )
        Box(Modifier.fillMaxSize().padding(top = ShellMetrics.sectionSpacing)) {
            PhoneSourceGrid(
                sources = partition.gridSources,
                quietSources = partition.quietSources,
                columns = columns,
                paired = paired,
                // The greeting above already consumes the top inset for this column.
                contentPadding = PaddingValues(
                    start = startInset,
                    end = endInset,
                    top = 0.dp,
                    // The journal pill floats over the bottom of the deck; without
                    // this the last row scrolls to rest underneath it.
                    bottom = contentPadding.calculateBottomPadding() + 96.dp,
                ),
                gridState = gridState,
                onOpenSource = onOpenSource,
                onToggle = onToggle,
                onOpenImport = onOpenImport,
                onOpenAddMore = onOpenAddMore,
                showWelcome = showWelcome,
                onConnectJournal = onConnectJournal,
                onSetOneUp = onSetOneUp,
                onSendLink = onSendLink,
                onAlreadyHaveOne = onAlreadyHaveOne,
            )
            when (loadState) {
                is LoadState.Failed -> {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .testTag("sourcesFailed"),
                    )
                }
                is LoadState.Loading -> {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .testTag("sourcesLoading"),
                    )
                }
                is LoadState.Loaded -> Unit
            }
        }
    }
}

@Composable
internal fun PhoneSourceGrid(
    sources: List<SourceStatus>,
    columns: Int,
    contentPadding: PaddingValues,
    gridState: LazyGridState,
    onOpenSource: (String) -> Unit,
    onToggle: (String, SourceWish) -> Unit,
    onOpenImport: () -> Unit,
    onOpenAddMore: () -> Unit,
    quietSources: List<SourceStatus> = emptyList(),
    paired: Boolean = false,
    showWelcome: Boolean = false,
    onConnectJournal: () -> Unit = {},
    onSetOneUp: () -> Unit = {},
    onSendLink: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
) {
    var quietExpanded by rememberSaveable { mutableStateOf(false) }
    val catalogReviews = LocalPhoneSourcesCatalog.current.state.stagedReviews

    LazyVerticalGrid(
        // Fixed column count keeps rows balanced across all breakpoints.
        columns = GridCells.Fixed(columns),
        state = gridState,
        modifier = Modifier
            .fillMaxSize()
            .testTag("sourceGrid"),
        contentPadding = contentPadding,
        horizontalArrangement = Arrangement.spacedBy(ShellMetrics.gutter),
        verticalArrangement = Arrangement.spacedBy(ShellMetrics.gutter),
    ) {
        if (showWelcome) {
            item(key = "welcome", span = { GridItemSpan(maxLineSpan) }) {
                PhoneWelcomeCard(
                    onSetOneUp = onSetOneUp,
                    onSendLink = onSendLink,
                    onAlreadyHaveOne = onAlreadyHaveOne,
                )
            }
        }
        itemsIndexed(sources, key = { _, item -> item.sourceId }) { index, status ->
            if (status.sourceId == WatchCourierStrings.WATCH) {
                val watch = LocalPhoneWatchSource.current
                PhoneNonSourceTile(
                    label = sourceLabel(WatchCourierStrings.WATCH),
                    subLine = watchTileSubLine(watch),
                    glyph = R.drawable.phone_source_watch,
                    index = index,
                    count = sources.size + NON_SOURCE_TILE_COUNT,
                    testTag = "sourceTile-${WatchCourierStrings.WATCH}",
                    onOpen = { onOpenSource(WatchCourierStrings.WATCH) },
                    dashed = false,
                )
            } else PhoneSourceTile(
                status = status,
                index = index,
                count = sources.size + NON_SOURCE_TILE_COUNT,
                onOpen = { onOpenSource(status.sourceId) },
                onToggle = { wish -> onToggle(status.sourceId, wish) },
                paired = paired,
            )
        }
        item(key = "importTile") {
            PhoneImportHomeTile(
                state = LocalPhoneImport.current.state,
                catalogReviews = catalogReviews,
                index = sources.size,
                count = sources.size + NON_SOURCE_TILE_COUNT,
                onOpen = onOpenImport,
            )
        }
        item(key = "addMoreTile") {
            PhoneNonSourceTile(
                label = phoneText("android.setup.add.more"),
                subLine = phoneText("android.setup.sources"),
                glyph = R.drawable.phone_add_more,
                index = sources.size + 1,
                count = sources.size + NON_SOURCE_TILE_COUNT,
                testTag = "addMoreTile",
                dashed = true,
                onOpen = onOpenAddMore,
            )
        }
        if (quietSources.isNotEmpty()) {
            item(key = "quietFold", span = { GridItemSpan(maxLineSpan) }) {
                PhoneQuietSourcesFold(
                    quietSources = quietSources,
                    expanded = quietExpanded,
                    onToggleExpanded = { quietExpanded = !quietExpanded },
                    onOpenSource = onOpenSource,
                )
            }
        }
    }
}

@Composable
private fun PhoneQuietSourcesFold(
    quietSources: List<SourceStatus>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    onOpenSource: (String) -> Unit,
) {
    val green = LocalStatusOnGreen.current
    val intake = LocalPhoneIntake.current
    val now = LocalPhoneStatusNow.current.nowEpochMs()
    val watchPage = LocalPhoneWatchSource.current
    val zone = ZoneId.systemDefault()
    val headerLabel = phoneText("android.deck.running.quietly", "count" to quietSources.size)
    val foldStateDesc = phoneText(
        if (expanded) "android.deck.running.quietly.expanded" else "android.deck.running.quietly.collapsed",
    )
    PaneCard(Modifier.testTag("quietFoldCard")) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ShellMetrics.rowMinHeight)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    stateDescription = foldStateDesc
                }
                .clickable(onClick = onToggleExpanded)
                .padding(horizontal = ShellMetrics.surfacePadding, vertical = 10.dp)
                .testTag("quietFoldToggle"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f),
            ) {
                Canvas(
                    Modifier
                        .size(10.dp)
                        .clearAndSetSemantics { },
                ) {
                    drawCircle(color = green, radius = size.minDimension / 2f)
                }
                Text(
                    text = headerLabel,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
            Spacer(Modifier.width(8.dp))
            Icon(
                painter = painterResource(
                    if (expanded) R.drawable.phone_chevron_down else R.drawable.phone_chevron_right,
                ),
                contentDescription = null,
                tint = shellSecondaryInk,
                modifier = Modifier.size(18.dp),
            )
        }
        if (expanded) {
            quietSources.forEach { status ->
                PaneRowDivider()
                val freshness = if (status.sourceId == WatchCourierStrings.WATCH) {
                    watchTileSubLine(watchPage)
                } else {
                    formatLastTakenIn(intake.bySource[status.sourceId], now, zone)
                        ?: sourceStateCopy(SourceState.ON)
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = ShellMetrics.rowMinHeight)
                        .semantics(mergeDescendants = true) { role = Role.Button }
                        .clickable { onOpenSource(status.sourceId) }
                        .padding(horizontal = ShellMetrics.surfacePadding, vertical = 10.dp)
                        .testTag("quietRow-${status.sourceId}"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            painter = painterResource(sourceGlyph(status.sourceId)),
                            contentDescription = null,
                            tint = shellSecondaryInk,
                            modifier = Modifier.size(18.dp),
                        )
                        Column(Modifier.weight(1f)) {
                            WholeWordText(
                                text = sourceLabel(status.sourceId),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = freshness,
                                style = MaterialTheme.typography.bodySmall,
                                color = shellSecondaryInk,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Icon(
                        painter = painterResource(R.drawable.phone_chevron_right),
                        contentDescription = null,
                        tint = shellSecondaryInk,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun PhoneWelcomeCard(
    onSetOneUp: () -> Unit,
    onSendLink: () -> Unit,
    onAlreadyHaveOne: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("welcomeCard"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(ShellMetrics.gutter),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .shellSurface(shellSurface, shellHairline, ShellMetrics.cardShape)
                .padding(ShellMetrics.surfacePadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = phoneText("android.push.title"),
                style = MaterialTheme.typography.headlineSmall,
                fontFamily = ComfortaaBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(phoneText("android.setup.welcome.solstone"), style = MaterialTheme.typography.bodyLarge)
            Text(
                phoneText("android.setup.solstone.app.takes.what.share"),
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                phoneText("android.setup.journal.always.private.only.yours"),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        PhoneJournalSetup(
            onSetOneUp = onSetOneUp,
            onSendLink = onSendLink,
            onAlreadyHaveOne = onAlreadyHaveOne,
        )
    }
}

/**
 * Active home-tile presentation for `import` using worst-signal-wins precedence:
 * `needs attention` > `ready to review` > `sending` > `waiting`.
 * Null when idle (quiet `import` / `photos and files`).
 */
internal data class ImportTileActiveSummary(
    val marker: ImportMarkerKind,
    val stateWord: String,
    val subLine: String,
)

internal fun importTileActiveSummary(
    state: PhoneImportPaneState,
    catalogReviews: List<CatalogStagedReview> = emptyList(),
    formatBytes: (Long) -> String = { formatPhoneByteSize(it) },
): ImportTileActiveSummary? {
    val mergedReviews = mergedStagedReviews(state, catalogReviews)
    if (state.rows.isEmpty() && mergedReviews.isEmpty()) return null
    val attentionRows = state.rows.filter {
        it.kind == ImportRowKind.REFUSED ||
            it.kind == ImportRowKind.MISSING_COPY ||
            it.kind == ImportRowKind.REVIEW_EXPIRED
    }
    val queueFaultHold = state.rows.isNotEmpty() && state.recent in setOf(
        ImportRecentState.PAIRING_REFUSED,
        ImportRecentState.PAIRING_INCOMPLETE,
        ImportRecentState.JOURNAL_TOO_OLD,
    )
    if (attentionRows.isNotEmpty() || queueFaultHold) {
        val sub = when {
            attentionRows.size == 1 -> attentionRows.single().name
            attentionRows.size > 1 -> phoneText("android.import.tile.attention.count", "count" to attentionRows.size)
            else -> recentText(state.recent)
        }
        return ImportTileActiveSummary(
            marker = ImportMarkerKind.NEEDS_ATTENTION,
            stateWord = phoneText("android.push.needs.attention"),
            subLine = sub,
        )
    }
    if (mergedReviews.isNotEmpty()) {
        val sub = if (mergedReviews.size == 1) {
            mergedReviews.single().displayName
        } else {
            phoneText("android.import.tile.ready.count", "count" to mergedReviews.size)
        }
        return ImportTileActiveSummary(
            marker = ImportMarkerKind.READY_TO_REVIEW,
            stateWord = phoneText("android.import.tile.ready.to.review"),
            subLine = sub,
        )
    }
    val sendingRows = state.rows.filter { it.kind == ImportRowKind.SENDING }
    if (sendingRows.isNotEmpty()) {
        val resumableSending = sendingRows.firstOrNull { it.resumable && it.bytesTotal > 0L }
        if (resumableSending != null) {
            if (resumableSending.uploadPhase == "checking") {
                return ImportTileActiveSummary(
                    marker = ImportMarkerKind.SENDING,
                    stateWord = phoneText("android.import.tile.checking"),
                    subLine = resumableSending.name,
                )
            }
            val sent = formatBytes(resumableSending.bytesSent)
            val total = formatBytes(resumableSending.bytesTotal)
            val queuedBehind = state.rows.count {
                it.id != resumableSending.id &&
                    it.kind in setOf(ImportRowKind.SENDING, ImportRowKind.WAITING, ImportRowKind.GOING_AGAIN)
            }
            val sub = if (queuedBehind > 0) {
                phoneText(
                    "android.import.tile.progress.queued",
                    "sent" to sent,
                    "total" to total,
                    "queued" to queuedBehind,
                )
            } else {
                phoneText("android.import.tile.progress", "sent" to sent, "total" to total)
            }
            return ImportTileActiveSummary(
                marker = ImportMarkerKind.SENDING,
                stateWord = phoneText("android.import.sending"),
                subLine = sub,
            )
        }
        val sub = if (sendingRows.size == 1) {
            sendingRows.single().name
        } else {
            phoneText("android.import.tile.sending.count", "count" to sendingRows.size)
        }
        return ImportTileActiveSummary(
            marker = ImportMarkerKind.SENDING,
            stateWord = phoneText("android.import.sending"),
            subLine = sub,
        )
    }
    val waitingRows = state.rows.filter { it.kind == ImportRowKind.WAITING || it.kind == ImportRowKind.GOING_AGAIN }
    if (waitingRows.isNotEmpty()) {
        val pausedResumable = waitingRows.firstOrNull {
            it.resumable && it.uploadPhase == "paused" && it.bytesTotal > 0L
        }
        if (pausedResumable != null) {
            val sent = formatBytes(pausedResumable.bytesSent)
            val total = formatBytes(pausedResumable.bytesTotal)
            val queuedBehind = waitingRows.count { it.id != pausedResumable.id }
            val sub = if (queuedBehind > 0) {
                phoneText(
                    "android.import.tile.progress.queued",
                    "sent" to sent,
                    "total" to total,
                    "queued" to queuedBehind,
                )
            } else {
                phoneText("android.import.tile.progress", "sent" to sent, "total" to total)
            }
            return ImportTileActiveSummary(
                marker = ImportMarkerKind.WAITING,
                stateWord = phoneText("android.import.tile.paused"),
                subLine = sub,
            )
        }
        val waitingForJournal = state.offline || state.recent in setOf(
            ImportRecentState.UNPAIRED,
            ImportRecentState.AWAITING_CONFIRMATION,
        )
        val sub = when {
            waitingForJournal -> phoneText("android.import.tile.waiting.journal")
            waitingRows.size == 1 -> waitingRows.single().name
            else -> phoneText("android.import.tile.waiting.count", "count" to waitingRows.size)
        }
        return ImportTileActiveSummary(
            marker = ImportMarkerKind.WAITING,
            stateWord = phoneText("android.import.waiting"),
            subLine = sub,
        )
    }
    return null
}

/**
 * Home `import` tile: solid tile, quiet when idle (`import` / `photos and files`, no switch, no
 * `on`/`off`), worst-signal-wins when active (`needs attention` > `ready to review` > `sending` >
 * `waiting`). Carries `Role.Button` always and `stateDescription` when active.
 */
@Composable
private fun PhoneImportHomeTile(
    state: PhoneImportPaneState,
    catalogReviews: List<CatalogStagedReview>,
    index: Int,
    count: Int,
    onOpen: () -> Unit,
) {
    val context = LocalContext.current
    val active = importTileActiveSummary(state, catalogReviews) { formatPhoneByteSize(it, context) }
    val label = phoneText("android.setup.import")
    val iconTint = when (active?.marker) {
        ImportMarkerKind.NEEDS_ATTENTION -> MaterialTheme.colorScheme.error
        ImportMarkerKind.READY_TO_REVIEW, ImportMarkerKind.SENDING -> MaterialTheme.colorScheme.outline
        else -> shellSecondaryInk
    }
    PhoneTileSurface(
        modifier = Modifier
            .semantics {
                role = Role.Button
                collectionItemInfo = CollectionItemInfo(index, count, 0, 1)
                if (active != null) {
                    stateDescription = phoneText(
                        "android.source.statecopysubline",
                        "statecopy" to active.stateWord,
                        "subline" to active.subLine,
                    )
                }
            }
            .testTag("importTile"),
        onClick = onOpen,
        dashed = false,
    ) {
        Box(Modifier.size(0.dp).testTag("importTile-solid"))
        Icon(
            painter = painterResource(R.drawable.phone_import),
            contentDescription = null,
            tint = iconTint,
            modifier = Modifier.size(22.dp),
        )
        WholeWordText(
            text = label,
            modifier = Modifier.padding(top = 6.dp),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        if (active == null) {
            WholeWordText(
                text = phoneText("android.setup.photos.files"),
                style = MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                ImportStateMarker(kind = active.marker)
                Spacer(Modifier.width(8.dp))
                WholeWordText(
                    text = active.stateWord,
                    style = MaterialTheme.typography.bodyMedium,
                    color = when (active.marker) {
                        ImportMarkerKind.NEEDS_ATTENTION -> MaterialTheme.colorScheme.error
                        ImportMarkerKind.READY_TO_REVIEW -> MaterialTheme.colorScheme.outline
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                )
            }
            Text(
                text = active.subLine,
                style = MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

/**
 * `add more` and non-switch destination tiles.
 *
 * Neither carries a state word or a control: they are destinations, not sources. They share
 * [PhoneTileSurface] with a source tile so the grid stays one set of peers.
 */
@Composable
private fun PhoneNonSourceTile(
    label: String,
    subLine: String,
    @androidx.annotation.DrawableRes glyph: Int,
    index: Int,
    count: Int,
    testTag: String,
    onOpen: () -> Unit,
    dashed: Boolean = true,
) {
    PhoneTileSurface(
        modifier = Modifier
            .semantics {
                role = Role.Button
                collectionItemInfo = CollectionItemInfo(index, count, 0, 1)
            }
            .testTag(testTag),
        onClick = onOpen,
        dashed = dashed,
    ) {
        Box(Modifier.size(0.dp).testTag(if (dashed) "$testTag-dashed" else "$testTag-solid"))
        Icon(
            painter = painterResource(glyph),
            contentDescription = null,
            tint = shellSecondaryInk,
            modifier = Modifier.size(22.dp),
        )
        WholeWordText(
            text = label,
            modifier = Modifier.padding(top = 6.dp),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        WholeWordText(
            text = subLine,
            style = MaterialTheme.typography.bodySmall,
            color = shellSecondaryInk,
        )
    }
}
