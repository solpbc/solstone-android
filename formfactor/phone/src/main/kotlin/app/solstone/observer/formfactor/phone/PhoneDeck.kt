// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.border
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import app.solstone.core.pl.TilePins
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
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
    localStart: Boolean = false,
    onCreate: (() -> Unit)? = null,
    onAlreadyHaveOne: (() -> Unit)? = null,
    onWaiting: (() -> Unit)? = null,
    waitingCount: Int? = null,
    hour: Int,
    modifier: Modifier = Modifier,
    extraSourceIds: List<String> = emptyList(),
    underGreeting: (@Composable () -> Unit)? = null,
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
    val obsidianState = LocalPhoneObsidian.current.state
    val screenshotsState = LocalPhoneScreenshots.current.state
    val calendarState = LocalPhoneCalendar.current.state
    val watchPage = LocalPhoneWatchSource.current
    val configuredPassiveSourceIds = buildSet {
        if (foldersState.folders.isNotEmpty()) add("folders")
        if (obsidianState.configured) add("obsidian")
        if (screenshotsState.confirmed || screenshotsState.accessGranted) add("screenshots")
        if (calendarState.permissionGranted || calendarState.resume || calendarState.lastSuccessAt != null) add("calendar")
    }
    // `home` on screen is what keeps the pin list fresh; the tiles client polls only then.
    val homeVisible by rememberUpdatedState(LocalPhoneTiles.current.onHomeVisible)
    // One `true` and one matching `false` per `home` on screen.
    DisposableEffect(paneOpen) {
        if (paneOpen) {
            onDispose { }
        } else {
            homeVisible(true)
            onDispose { homeVisible(false) }
        }
    }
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
        if (underGreeting != null) {
            Box(Modifier.padding(start = startInset, end = endInset, top = 4.dp)) { underGreeting() }
        }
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
            localStart = localStart,
            configuredPassiveSourceIds = configuredPassiveSourceIds,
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
                    // Paired home floats the journal pill over the bottom of the deck; unpaired
                    // home hides the pill and ends directly after its inline footer.
                    bottom = contentPadding.calculateBottomPadding() + if (localStart) ShellMetrics.sectionGap else 96.dp,
                ),
                gridState = gridState,
                onOpenSource = onOpenSource,
                onToggle = onToggle,
                onOpenImport = onOpenImport,
                onOpenAddMore = onOpenAddMore,
                localStart = localStart,
                onCreate = onCreate,
                onAlreadyHaveOne = onAlreadyHaveOne,
                onWaiting = onWaiting,
                waitingCount = waitingCount,
                sourcesFailed = loadState is LoadState.Failed,
            )
            when (loadState) {
                is LoadState.Failed -> Unit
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
    localStart: Boolean = false,
    onCreate: (() -> Unit)? = null,
    onAlreadyHaveOne: (() -> Unit)? = null,
    onWaiting: (() -> Unit)? = null,
    waitingCount: Int? = null,
    sourcesFailed: Boolean = false,
) {
    var quietExpanded by rememberSaveable { mutableStateOf(false) }
    val catalogReviews = LocalPhoneSourcesCatalog.current.state.stagedReviews
    val tiles = LocalPhoneTiles.current
    val homeFocus = LocalPhoneHomeFocus.current
    val view = LocalView.current
    val arrange = remember { DeckArrangeState() }
    val pins = tiles.state.visiblePins
    val pinsById = pins.associateBy { it.tileId }
    val sourcesById = sources.associateBy { it.sourceId }
    // Default order: today's sources, then pins in the journal's order. While tiles are dark the
    // deck is exactly today's: no pins, no saved ranking applied, nothing to arrange.
    val defaultOrder = sources.map { HomeCardKey.source(it.sourceId) } + pins.map { HomeCardKey.tile(it.tileId) }
    val arranged = if (tiles.arrangeable) arrangeHomeCards(defaultOrder, tiles.savedOrder) else defaultOrder
    val order = arrange.liveOrder?.takeIf { live -> live.toSet() == arranged.toSet() } ?: arranged
    val cardCount = order.size + NON_SOURCE_TILE_COUNT
    val rows = LocalHomeBesideJournal.current?.let { remember(columns) { mutableMapOf<Int, PhoneTileRow>() } }
    fun rowOf(index: Int) = rows?.getOrPut(index / columns) { PhoneTileRow() }
    val chipPx = with(LocalDensity.current) { TILE_CHIP_DP.dp.roundToPx() }
    // Spoken through a polite live region after each move.
    var moveAnnouncement by remember { mutableStateOf("") }
    fun commit(next: List<String>, moved: String) {
        if (next == arranged) return
        tiles.onSaveOrder(next)
        moveAnnouncement = phoneText("android.deck.tile.a11y.moved", "position" to next.indexOf(moved) + 1, "count" to next.size)
    }
    fun movesFor(key: String): HomeCardMoves {
        val at = order.indexOf(key)
        val tileId = HomeCardKey.tileId(key)
        return HomeCardMoves(
            canEarlier = at > 0,
            canLater = at in 0 until order.lastIndex,
            onEarlier = { commit(moveHomeCard(order, key, -1), key) },
            onLater = { commit(moveHomeCard(order, key, 1), key) },
            onUnpin = tileId?.let { id -> { tiles.onUnpin(id) } },
        )
    }
    // The grid's gesture detector outlives a composition, so it reads these through state.
    val orderNow by rememberUpdatedState(order)
    val dropNow by rememberUpdatedState<(String, List<String>) -> Unit>({ moved, landed -> commit(landed, moved) })

    Box(Modifier.fillMaxSize()) {
        if (moveAnnouncement.isNotEmpty()) {
            Box(
                Modifier
                    .size(1.dp)
                    .clearAndSetSemantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = moveAnnouncement
                    },
            )
        }
        val glow = LocalPhoneGlow.current.takeIf { paired }
        val glowMessage = glow?.notice
        LazyVerticalGrid(
            // Fixed column count keeps rows balanced across all breakpoints.
            columns = GridCells.Fixed(columns),
            state = gridState,
            modifier = Modifier
                .fillMaxSize()
                .glowPull(gridState, glow?.open)
                .deckArrangeGestures(
                    enabled = tiles.arrangeable,
                    grid = gridState,
                    movable = { orderNow },
                    state = arrange,
                    onLongPress = { view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) },
                    onMenu = { key -> arrange.menuKey = key },
                    onDropped = { moved, landed -> dropNow(moved, landed) },
                )
                .testTag("sourceGrid"),
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(ShellMetrics.gutter),
            verticalArrangement = Arrangement.spacedBy(ShellMetrics.gutter),
        ) {
            if (sourcesFailed) {
                item(key = "sourcesFailed", span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        text = STATUS_UNAVAILABLE,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("sourcesFailed"),
                    )
                }
            }
            if (glowMessage != null) {
                item(key = "glow", span = { GridItemSpan(maxLineSpan) }) {
                    Text(glowMessage, style = MaterialTheme.typography.bodySmall)
                }
            }
            if (localStart && onWaiting != null && waitingCount != null && waitingCount > 0) {
                item(key = "localWaiting", span = { GridItemSpan(maxLineSpan) }) {
                    androidx.compose.material3.TextButton(onWaiting, Modifier.fillMaxWidth().testTag("localWaiting")) {
                        Text(waitingLabel(waitingCount))
                    }
                }
            }
            itemsIndexed(order, key = { _, key -> key }) { index, key ->
                val lifted = arrange.draggingKey == key
                val moves = if (tiles.arrangeable) movesFor(key) else null
                Box(
                    Modifier
                        .animateItem()
                        .zIndex(if (lifted) 1f else 0f)
                        .then(if (lifted) Modifier.shellDashedSurface(MaterialTheme.colorScheme.primary, ShellMetrics.tileRadius).testTag("dropSlot") else Modifier),
                ) {
                    val cardModifier = if (lifted) {
                        Modifier
                            .graphicsLayer {
                                val t = arrange.translation(gridState, key)
                                translationX = t.x
                                translationY = t.y
                                rotationZ = -1.2f
                                scaleX = 1.03f
                                scaleY = 1.03f
                                shadowElevation = 8.dp.toPx()
                                shape = ShellMetrics.tileShape
                            }
                            .border(1.dp, MaterialTheme.colorScheme.primary, ShellMetrics.tileShape)
                    } else {
                        Modifier
                    }
                    val pin = HomeCardKey.tileId(key)?.let(pinsById::get)
                    val status = HomeCardKey.sourceId(key)?.let(sourcesById::get)
                    InTileRow(rowOf(index), key) {
                        when {
                            pin != null -> PhoneWebTileCard(
                                pin = pin,
                                iconBytes = TilePins.chooseIcon(pin.icons, chipPx)?.let { tiles.state.icons[it.cid] },
                                offline = tiles.offline,
                                index = index,
                                count = cardCount,
                                onOpen = {
                                    homeFocus?.opening()
                                    tiles.onOpenTile(pin)
                                },
                                actions = moves?.accessibilityActions().orEmpty(),
                                modifier = cardModifier,
                            )
                            status?.sourceId == WatchCourierStrings.WATCH -> {
                                val watch = LocalPhoneWatchSource.current
                                if (isWatchSourceAttention(watch)) {
                                    PhoneWatchAttentionTile(
                                        watch = watch,
                                        index = index,
                                        count = cardCount,
                                        onOpen = { onOpenSource(WatchCourierStrings.WATCH) },
                                        actions = moves?.accessibilityActions().orEmpty(),
                                        modifier = cardModifier,
                                    )
                                } else {
                                    PhoneNonSourceTile(
                                        label = sourceLabel(WatchCourierStrings.WATCH),
                                        subLine = watchTileSubLine(watch),
                                        glyph = R.drawable.phone_source_watch,
                                        index = index,
                                        count = cardCount,
                                        testTag = "sourceTile-${WatchCourierStrings.WATCH}",
                                        onOpen = { onOpenSource(WatchCourierStrings.WATCH) },
                                        dashed = false,
                                        actions = moves?.accessibilityActions().orEmpty(),
                                        modifier = cardModifier,
                                    )
                                }
                            }
                            status != null -> PhoneSourceTile(
                                status = status,
                                index = index,
                                count = cardCount,
                                onOpen = { onOpenSource(status.sourceId) },
                                onToggle = { wish -> onToggle(status.sourceId, wish) },
                                paired = paired,
                                extraActions = moves?.accessibilityActions().orEmpty(),
                                modifier = cardModifier,
                            )
                        }
                    }
                    if (moves != null) {
                        HomeCardMenu(
                            key = key,
                            expanded = arrange.menuKey == key,
                            moves = moves,
                            onDismiss = { arrange.menuKey = null },
                        )
                    }
                }
            }
            item(key = "importTile") {
                InTileRow(rowOf(order.size), "importTile") {
                    PhoneImportHomeTile(
                        state = LocalPhoneImport.current.state,
                        catalogReviews = catalogReviews,
                        index = order.size,
                        count = cardCount,
                        onOpen = onOpenImport,
                    )
                }
            }
            item(key = "addMoreTile") {
                InTileRow(rowOf(order.size + 1), "addMoreTile") {
                    PhoneNonSourceTile(
                        label = phoneText("android.setup.add.more"),
                        subLine = phoneText("android.setup.sources"),
                        glyph = R.drawable.phone_add_more,
                        index = order.size + 1,
                        count = cardCount,
                        testTag = "addMoreTile",
                        dashed = true,
                        onOpen = onOpenAddMore,
                    )
                }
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
            if (localStart && (onCreate != null || onAlreadyHaveOne != null)) {
                item(key = "unpairedFooter", span = { GridItemSpan(maxLineSpan) }) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = ShellMetrics.sectionSpacing)
                            .testTag("homeUnpairedFooter"),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        if (onCreate != null) {
                            androidx.compose.material3.Button(
                                onClick = onCreate,
                                colors = solstonePrimaryButtonColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("homeCreate"),
                            ) {
                                Text(phoneText("android.setup.local.create"))
                            }
                        }
                        if (onAlreadyHaveOne != null) {
                            androidx.compose.material3.TextButton(
                                onClick = onAlreadyHaveOne,
                                colors = solstoneWarmTextButtonColors(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("homeAlreadyHave"),
                            ) {
                                Text(phoneText("android.setup.local.have"))
                            }
                        }
                    }
                }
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
    val attentionRows = state.rows.filter { it.needsOwnerAttention }
    if (attentionRows.isNotEmpty()) {
        val sub = if (attentionRows.size == 1) {
            attentionRows.single().name
        } else {
            phoneText("android.import.tile.attention.count", "count" to attentionRows.size)
        }
        return ImportTileActiveSummary(
            marker = ImportMarkerKind.NEEDS_ATTENTION,
            stateWord = phoneText("android.push.needs.attention"),
            subLine = sub,
        )
    }
    if (state.interrupted) {
        return ImportTileActiveSummary(
            marker = ImportMarkerKind.NEEDS_ATTENTION,
            stateWord = phoneText("android.push.needs.attention"),
            subLine = phoneText("android.import.something.were.adding.didn.t"),
        )
    }
    if (state.rows.isEmpty() && mergedReviews.isEmpty()) return null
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
    val waitingRows = state.rows.filter {
        it.kind == ImportRowKind.WAITING ||
            it.kind == ImportRowKind.GOING_AGAIN ||
            (it.kind == ImportRowKind.REFUSED && !it.needsOwnerAttention)
    }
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
            ImportRecentState.PAIRING_REFUSED,
            ImportRecentState.PAIRING_INCOMPLETE,
            ImportRecentState.JOURNAL_TOO_OLD,
        ) || waitingRows.all { it.kind == ImportRowKind.REFUSED && !it.needsOwnerAttention }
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
        TileGlyph {
            Box(Modifier.size(0.dp).testTag("importTile-solid"))
            Icon(
                painter = painterResource(R.drawable.phone_import),
                contentDescription = null,
                tint = iconTint,
                modifier = Modifier.size(22.dp),
            )
        }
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
            TileStateRow(gap = 8.dp, marker = { ImportStateMarker(kind = active.marker) }) { words ->
                WholeWordText(
                    text = active.stateWord,
                    modifier = words,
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
                maxLines = tileLines(alone = 2),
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
    actions: List<CustomAccessibilityAction> = emptyList(),
    modifier: Modifier = Modifier,
) {
    PhoneTileSurface(
        modifier = modifier
            .semantics {
                role = Role.Button
                collectionItemInfo = CollectionItemInfo(index, count, 0, 1)
                if (actions.isNotEmpty()) customActions = actions
            }
            .testTag(testTag),
        onClick = onOpen,
        dashed = dashed,
    ) {
        TileGlyph {
            Box(Modifier.size(0.dp).testTag(if (dashed) "$testTag-dashed" else "$testTag-solid"))
            Icon(
                painter = painterResource(glyph),
                contentDescription = null,
                tint = shellSecondaryInk,
                modifier = Modifier.size(22.dp),
            )
        }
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

@Composable
private fun PhoneWatchAttentionTile(
    watch: WatchSourcePageModel?,
    index: Int,
    count: Int,
    onOpen: () -> Unit,
    actions: List<CustomAccessibilityAction> = emptyList(),
    modifier: Modifier = Modifier,
) {
    val label = sourceLabel(WatchCourierStrings.WATCH)
    val stateCopy = sourceStateCopy(SourceState.NEEDS_ATTENTION)
    val subLine = watch?.tileAttentionSummary
        ?: watch?.notice
        ?: watch?.oldPlayServicesNotice
        ?: phoneText("android.source.reason.couldn.t.reach.journal")
    PhoneTileSurface(
        modifier = modifier
            .testTag("sourceTile-${WatchCourierStrings.WATCH}")
            .clearAndSetSemantics {
                contentDescription = label
                stateDescription = phoneText(
                    "android.source.statecopysubline",
                    "statecopy" to stateCopy,
                    "subline" to subLine,
                )
                role = Role.Button
                collectionItemInfo = CollectionItemInfo(index, count, 0, 1)
                customActions = buildList {
                    add(CustomAccessibilityAction(label) { onOpen(); true })
                    addAll(actions)
                }
            },
        onClick = onOpen,
        bodyTestTag = "sourceBody-${WatchCourierStrings.WATCH}",
        dashed = false,
    ) {
        TileGlyph {
            Icon(
                painter = painterResource(R.drawable.phone_source_watch),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(22.dp),
            )
        }
        WholeWordText(
            text = label,
            modifier = Modifier
                .padding(top = 6.dp)
                .testTag("sourceLabel-${WatchCourierStrings.WATCH}"),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
        TileStateRow(gap = 8.dp, marker = { PhoneTileDot(SourceState.NEEDS_ATTENTION) }) { words ->
            WholeWordText(
                text = stateCopy,
                modifier = words,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
        WholeWordText(
            text = subLine,
            style = MaterialTheme.typography.bodySmall,
            color = shellSecondaryInk,
            maxLines = tileLines(alone = tileDescriptionLines()),
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}
