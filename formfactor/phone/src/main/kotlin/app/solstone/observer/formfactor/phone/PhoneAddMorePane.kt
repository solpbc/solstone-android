// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.push.noticeDeviceIsTablet
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.pl.CatalogImporter
import app.solstone.core.pl.CatalogSync
import app.solstone.core.pl.safeCatalogHref
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.observer.harness.SourceStatus

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Universal `+ add more` sheet: unified search across four sections:
 * 1. `on this phone` (instant local Android sources, off/unconfigured first)
 * 2. `connect to your journal` (live `catalog.syncs[]` -> 1-hop `/app/sources/<slug>`)
 * 3. `import from another app` (native Android import pane + `catalog.importers[]` -> 1-hop
 *    `/app/import/#guide/<slug>` + browse all `/app/sources/#add`)
 * 4. `available on your other devices` (read-only `catalog.device_sources[]`, excluding this phone)
 */
@Composable
fun PhoneAddMorePane(
    onOpenSource: (String) -> Unit,
    modifier: Modifier = Modifier,
    extraSourceIds: List<String> = emptyList(),
    sources: List<SourceStatus> = emptyList(),
    onOpenImport: () -> Unit = {},
    onConnectJournal: () -> Unit = {},
) {
    val catalogBinding = LocalPhoneSourcesCatalog.current
    val catalogState = catalogBinding.state
    val catalog = catalogState.catalog
    val foldersState = LocalPhoneFolders.current.state
    val foldersEffective = if (foldersState.folders.isNotEmpty()) foldersTileState(foldersState) else null
    val watchPage = LocalPhoneWatchSource.current
    var query by rememberSaveable { mutableStateOf("") }
    val searching = query.isNotBlank()

    LaunchedEffect(Unit) {
        catalogBinding.onRefresh()
    }

    val journalConfirmed = LocalJournalConfirmed.current
    val byId = sources.associateBy { it.sourceId }
    val orderedLocalIds = (phoneLocalSourceIds + sources.map { it.sourceId } + extraSourceIds)
        .distinct()
        .filter { id -> journalConfirmed || id != "glow" }

    fun effectiveLocalState(id: String): SourceState? = when {
        id == "folders" && byId[id]?.reason in setOf(ReasonCode.STORAGE_FULL, ReasonCode.WISH_STORE_UNREADABLE) -> byId[id]?.state
        id == "folders" && foldersEffective != null -> foldersEffective
        id == WatchCourierStrings.WATCH && id !in byId ->
            if (isWatchSourceAttention(watchPage)) SourceState.NEEDS_ATTENTION else SourceState.ON
        else -> byId[id]?.state
    }

    val catalogSynonymsBySlug = catalog?.deviceSources?.associate { it.slug to it.synonyms }.orEmpty()
    val sortedLocalIds = orderedLocalIds.sortedBy { id ->
        val state = effectiveLocalState(id)
        if (state == null || state == SourceState.OFF || state == SourceState.READY_TO_SET_UP) 0 else 1
    }
    val matchingLocalIds = sortedLocalIds.filter { id ->
        catalogSearchMatches(
            query = query,
            fields = buildList {
                add(sourceLabel(id))
                add(id)
                addAll(localSourceSearchTerms(id))
                catalogSynonymsBySlug[id]?.let(::addAll)
            },
        )
    }

    val matchingSyncs = catalog?.syncs.orEmpty().filter { sync ->
        catalogSearchMatches(
            query = query,
            fields = buildList {
                add(sync.name)
                add(sync.description)
                add(sync.slug)
                add(sync.statusLabel)
                addAll(sync.synonyms)
            },
        )
    }

    val allImporters = catalog?.importers.orEmpty()
    val candidateImporters = if (searching) {
        allImporters
    } else {
        allImporters.filter { it.popular }.ifEmpty { allImporters.take(6) }
    }
    val matchingImporters = candidateImporters.filter { importer ->
        catalogSearchMatches(
            query = query,
            fields = buildList {
                add(importer.name)
                add(importer.description)
                add(importer.slug)
                add(importer.scopeLabel)
                add(importer.accept)
                addAll(importer.synonyms)
                addAll(importer.family)
            },
        )
    }

    val tablet = noticeDeviceIsTablet(LocalConfiguration.current.smallestScreenWidthDp)
    val pickerLabel = phoneText("android.addmore.import.from.phone")
    val pickerSub = phoneText(addMoreImportSubKey(tablet))
    val showNativePickerRow = !searching || catalogSearchMatches(
        query = query,
        fields = listOf(pickerLabel, pickerSub, "files", "photos", "videos", "pdf", "folder", "export", "import"),
    )

    val otherDeviceRows = catalog?.let {
        otherDeviceSourcesForCatalog(it, catalogBinding.selfClientIds)
    }.orEmpty()
    val matchingOtherDevices = otherDeviceRows.filter { row ->
        catalogSearchMatches(
            query = query,
            fields = buildList {
                add(row.name)
                add(row.description)
                add(row.slug)
                add(row.scopeLabel)
                addAll(row.synonyms)
                row.activeDevices.forEach { dev ->
                    add(dev.label)
                    add(dev.kind)
                    add(dev.platform)
                }
            },
        )
    }

    val anyResult = matchingLocalIds.isNotEmpty() ||
        matchingSyncs.isNotEmpty() ||
        showNativePickerRow ||
        matchingImporters.isNotEmpty() ||
        matchingOtherDevices.isNotEmpty()

    PhonePaneScaffold(
        modifier
            .semantics { paneTitle = spokenPaneTitle(PhoneRoute.AddMore) }
            .testTag("addMorePane"),
    ) {
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        AddMoreSearchBar(
            query = query,
            onQueryChange = { query = it },
            onClear = { query = "" },
        )

        if (searching && !anyResult) {
            Spacer(Modifier.height(ShellMetrics.sectionGap))
            PaneCard(Modifier.testTag("addMoreSearchEmpty")) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(ShellMetrics.surfacePadding),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = when {
                            catalogState.status == PhoneCatalogStatus.UNPAIRED ->
                                phoneText("android.addmore.unpaired.note")
                            catalog == null && catalogState.status == PhoneCatalogStatus.OFFLINE ->
                                phoneText("android.addmore.offline.note")
                            catalog == null && catalogState.status == PhoneCatalogStatus.UNSUPPORTED ->
                                phoneText("android.addmore.unsupported.note")
                            else ->
                                phoneText("android.addmore.search.empty", "query" to query.trim())
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = shellSecondaryInk,
                    )
                    TextButton(
                        onClick = { query = "" },
                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("addMoreSearchEmptyClear"),
                    ) {
                        Text(phoneText("android.addmore.search.clear"))
                    }
                }
                if (catalogState.status == PhoneCatalogStatus.UNPAIRED) {
                    PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.shelf.connect.journal"),
                        onClick = onConnectJournal,
                        modifier = Modifier.testTag("addMoreConnectJournal"),
                    )
                } else if (catalogBinding.journalOpenable) {
                    PaneRowDivider()
                    if (catalog != null) {
                        PaneNavRow(
                            label = phoneText("android.addmore.browse.all.importers"),
                            onClick = { catalogBinding.onOpenJournalPath("/app/sources/#add") },
                            modifier = Modifier.testTag("addMoreBrowseAllImporters"),
                        )
                    } else {
                        PaneNavRow(
                            label = phoneText("android.addmore.fallback.import"),
                            onClick = { catalogBinding.onOpenJournalPath("/app/import/") },
                            modifier = Modifier.testTag("addMoreFallbackImport"),
                        )
                    }
                }
            }
            return@PhonePaneScaffold
        }

        // Section 1: local Android sources (always instant, never blocked by journal catalog).
        if (matchingLocalIds.isNotEmpty()) {
            PaneSectionTitle(
                text = phoneText(addMoreLocalSectionTitleKey(tablet)),
                modifier = Modifier.testTag("addMoreSection-thisPhone"),
            )
            PaneCard(Modifier.testTag("addMoreLocalCard")) {
                matchingLocalIds.forEachIndexed { index, id ->
                    if (index > 0) PaneRowDivider()
                    AddMoreLocalSourceRow(
                        id = id,
                        state = effectiveLocalState(id),
                        onOpenSource = onOpenSource,
                    )
                }
            }
        }

        // Stale notice when showing last saved catalog while journal is offline.
        if (catalog != null && catalogState.stale) {
            Spacer(Modifier.height(ShellMetrics.sectionGap))
            PaneCard(Modifier.testTag("addMoreStaleCard")) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ShellMetrics.surfacePadding, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = phoneText("android.addmore.stale.note"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        onClick = catalogBinding.onRefresh,
                        modifier = Modifier.testTag("addMoreRetryCatalog"),
                    ) {
                        Text(phoneText("android.migration.try.again"))
                    }
                }
            }
        }

        // Section 2: live journal syncs (or graceful unpaired / loading / offline / 404 fallback).
        if (catalog != null) {
            if (matchingSyncs.isNotEmpty()) {
                PaneSectionTitle(
                    text = phoneText("android.addmore.section.journal.syncs"),
                    modifier = Modifier.testTag("addMoreSection-journalSyncs"),
                )
                PaneCard(Modifier.testTag("addMoreSyncsCard")) {
                    matchingSyncs.forEachIndexed { index, sync ->
                        if (index > 0) PaneRowDivider()
                        AddMoreSyncRow(
                            sync = sync,
                            onOpen = {
                                catalogBinding.onOpenJournalPath(safeCatalogHref(sync.href, "/app/sources/"))
                            },
                        )
                    }
                }
            }
        } else if (!searching) {
            AddMoreCatalogFallbackSection(
                status = catalogState.status,
                journalOpenable = catalogBinding.journalOpenable,
                onConnectJournal = onConnectJournal,
                onRetry = catalogBinding.onRefresh,
                onOpenJournalPath = catalogBinding.onOpenJournalPath,
            )
        }

        // Section 3: import from another app (native phone picker always available + catalog importers).
        val showBrowseAll = catalogBinding.journalOpenable && catalog != null && !searching
        if (showNativePickerRow || matchingImporters.isNotEmpty() || showBrowseAll) {
            PaneSectionTitle(
                text = phoneText("android.addmore.section.import"),
                modifier = Modifier.testTag("addMoreSection-import"),
            )
            PaneCard(Modifier.testTag("addMoreImportersCard")) {
                var rowCount = 0
                if (showNativePickerRow) {
                    rowCount++
                    PaneNavRow(
                        label = pickerLabel,
                        subLine = pickerSub,
                        leadingGlyph = R.drawable.phone_import,
                        onClick = onOpenImport,
                        modifier = Modifier.testTag("addMoreImportPicker"),
                    )
                }
                matchingImporters.forEach { importer ->
                    if (rowCount > 0) PaneRowDivider()
                    rowCount++
                    AddMoreImporterRow(
                        importer = importer,
                        onOpen = {
                            catalogBinding.onOpenJournalPath(safeCatalogHref(importer.href, "/app/import/"))
                        },
                    )
                }
                if (showBrowseAll) {
                    if (rowCount > 0) PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.addmore.browse.all.importers"),
                        onClick = { catalogBinding.onOpenJournalPath("/app/sources/#add") },
                        modifier = Modifier.testTag("addMoreBrowseAllImporters"),
                    )
                }
            }
        }

        // Section 4: read-only sources available on other paired devices (self_cid excluded).
        if (catalog != null && (matchingOtherDevices.isNotEmpty() || (catalog.devicesUnavailable && !searching))) {
            PaneSectionTitle(
                text = phoneText("android.addmore.section.other.devices"),
                modifier = Modifier.testTag("addMoreSection-otherDevices"),
            )
            if (catalog.devicesUnavailable) {
                PaneNote(
                    text = phoneText("android.addmore.devices.unavailable"),
                    modifier = Modifier.testTag("addMoreDevicesUnavailableNote"),
                )
                Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            }
            if (matchingOtherDevices.isNotEmpty()) {
                PaneCard(Modifier.testTag("addMoreOtherDevicesCard")) {
                    matchingOtherDevices.forEachIndexed { index, row ->
                        if (index > 0) PaneRowDivider()
                        AddMoreOtherDeviceRow(row = row)
                    }
                }
            }
        }
    }
}

@Composable
private fun AddMoreSearchBar(
    query: String,
    onQueryChange: (String) -> Unit,
    onClear: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .shellSurface(shellSurface, shellHairline, ShellMetrics.cardShape)
            .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.phone_search),
            contentDescription = null,
            tint = shellSecondaryInk,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (query.isEmpty()) {
                Text(
                    text = phoneText("android.addmore.search.placeholder"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = shellSecondaryInk,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyMedium.copy(
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.outline),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("addMoreSearchField"),
            )
        }
        if (query.isNotEmpty()) {
            IconButton(
                onClick = onClear,
                modifier = Modifier.testTag("addMoreSearchClear"),
            ) {
                Icon(
                    painter = painterResource(R.drawable.phone_close),
                    contentDescription = phoneText("android.addmore.search.clear"),
                    tint = shellSecondaryInk,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private val JOURNAL_GATED_LOCAL_SOURCE_IDS: Set<String> = setOf("screenshots", "calendar", "folders")

internal fun isJournalGatedUnpairedRow(
    id: String,
    state: SourceState?,
    journalConfirmed: Boolean,
): Boolean = !journalConfirmed &&
    id in JOURNAL_GATED_LOCAL_SOURCE_IDS &&
    (state == null || !isActiveLocalState(state))

@Composable
private fun AddMoreLocalSourceRow(
    id: String,
    state: SourceState?,
    onOpenSource: (String) -> Unit,
) {
    val journalConfirmed = LocalJournalConfirmed.current
    val gatedUnpaired = isJournalGatedUnpairedRow(id, state, journalConfirmed)
    val others = otherDevices(id, state)
    val subLine = when {
        gatedUnpaired -> phoneText("android.addmore.needsjournal")
        others.isNotEmpty() -> sharedHeading(others.size)
        state != null -> sourceStateCopy(state)
        else -> null
    }
    val marker: (@Composable () -> Unit)? = when {
        gatedUnpaired -> null
        others.isNotEmpty() -> { { SharedMarker() } }
        state != null && isActiveLocalState(state) -> { { PhoneTileDot(state) } }
        else -> null
    }
    PaneNavRow(
        label = sourceLabel(id),
        subLine = subLine,
        leadingGlyph = sourceGlyph(id),
        subLineMarker = marker,
        onClick = { onOpenSource(id) },
        modifier = Modifier.testTag("addMoreRow-$id"),
    )
}

@Composable
private fun AddMoreSyncRow(
    sync: CatalogSync,
    onOpen: () -> Unit,
) {
    val green = LocalStatusOnGreen.current
    val accent = MaterialTheme.colorScheme.outline
    val error = MaterialTheme.colorScheme.error
    val secondary = shellSecondaryInk
    val badgeColor = when (sync.status) {
        "attention" -> error
        "connected" -> green
        "setting_up", "paused" -> accent
        else -> secondary
    }
    val subLine = buildString {
        if (sync.statusLabel.isNotBlank()) {
            append(sync.statusLabel)
        }
        if (sync.description.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(sync.description)
        }
    }.ifEmpty { null }
    val statusMarker: (@Composable () -> Unit)? = if (sync.status in setOf("connected", "attention", "setting_up", "paused")) {
        {
            Canvas(
                Modifier
                    .size(8.dp)
                    .clearAndSetSemantics { },
            ) {
                drawCircle(color = badgeColor, radius = size.minDimension / 2f)
            }
        }
    } else null

    PaneNavRow(
        label = sync.name.ifBlank { sync.slug },
        subLine = subLine,
        leadingGlyph = catalogIconDrawable(sync.icon),
        subLineMarker = statusMarker,
        onClick = onOpen,
        modifier = Modifier.testTag("addMoreSync-${sync.slug}"),
    )
}

@Composable
private fun AddMoreImporterRow(
    importer: CatalogImporter,
    onOpen: () -> Unit,
) {
    val detail = if (importer.family.isNotEmpty()) {
        importer.family.joinToString(", ")
    } else {
        importer.description
    }
    val metaParts = buildList {
        if (importer.scopeLabel.isNotBlank()) add(importer.scopeLabel)
        if (importer.heavyDesktop) add(phoneText("android.addmore.best.on.computer"))
    }
    val subLine = when {
        detail.isNotBlank() && metaParts.isNotEmpty() -> "$detail · ${metaParts.joinToString(" · ")}"
        detail.isNotBlank() -> detail
        metaParts.isNotEmpty() -> metaParts.joinToString(" · ")
        else -> null
    }
    PaneNavRow(
        label = importer.name.ifBlank { importer.slug },
        subLine = subLine,
        leadingGlyph = catalogIconDrawable(importer.icon),
        onClick = onOpen,
        modifier = Modifier.testTag("addMoreImporter-${importer.slug}"),
    )
}

/**
 * Strictly read-only row for Section 4 (`available on your other devices`).
 * Zero switches, zero chevrons, zero click handlers, and zero `Role.Button` semantics.
 */
@Composable
private fun AddMoreOtherDeviceRow(row: OtherDeviceSourceRow) {
    val deviceLine = if (row.activeDevices.isNotEmpty()) {
        val names = row.activeDevices.joinToString(", ") { it.label }
        phoneText("android.addmore.used.on", "devices" to names)
    } else {
        row.description
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = ShellMetrics.rowMinHeight)
            .semantics(mergeDescendants = true) {}
            .padding(horizontal = ShellMetrics.surfacePadding, vertical = 10.dp)
            .testTag("addMoreOtherDevice-${row.slug}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(catalogIconDrawable(row.icon)),
            contentDescription = null,
            tint = shellSecondaryInk,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = row.name.ifBlank { row.slug },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (deviceLine.isNotBlank()) {
                Text(
                    text = deviceLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (row.activeDevices.isNotEmpty()) MaterialTheme.colorScheme.onSurface else shellSecondaryInk,
                )
            }
            if (row.scopeLabel.isNotBlank()) {
                Text(
                    text = row.scopeLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = shellSecondaryInk,
                )
            }
        }
    }
}

@Composable
private fun AddMoreCatalogFallbackSection(
    status: PhoneCatalogStatus,
    journalOpenable: Boolean,
    onConnectJournal: () -> Unit,
    onRetry: () -> Unit,
    onOpenJournalPath: (String) -> Unit,
) {
    PaneSectionTitle(
        text = phoneText("android.addmore.section.journal.syncs"),
        modifier = Modifier.testTag("addMoreSection-journalFallback"),
    )
    PaneCard(Modifier.testTag("addMoreFallbackCard")) {
        when (status) {
            PhoneCatalogStatus.UNPAIRED -> {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(ShellMetrics.surfacePadding),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = phoneText("android.addmore.unpaired.note"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = shellSecondaryInk,
                    )
                    Button(
                        onClick = onConnectJournal,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer,
                            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("addMoreConnectJournal"),
                    ) {
                        Text(phoneText("android.shelf.connect.journal"))
                    }
                }
            }
            PhoneCatalogStatus.LOADING -> {
                Text(
                    text = phoneText("android.addmore.loading"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = shellSecondaryInk,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(ShellMetrics.surfacePadding)
                        .testTag("addMoreLoading"),
                )
            }
            PhoneCatalogStatus.OFFLINE, PhoneCatalogStatus.UNSUPPORTED -> {
                val noteKey = if (status == PhoneCatalogStatus.UNSUPPORTED) {
                    "android.addmore.unsupported.note"
                } else {
                    "android.addmore.offline.note"
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ShellMetrics.surfacePadding, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = phoneText(noteKey),
                        style = MaterialTheme.typography.bodyMedium,
                        color = shellSecondaryInk,
                        modifier = Modifier.testTag("addMoreFallbackNote"),
                    )
                    if (status == PhoneCatalogStatus.OFFLINE) {
                        TextButton(
                            onClick = onRetry,
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 8.dp),
                            modifier = Modifier.testTag("addMoreRetryCatalog"),
                        ) {
                            Text(phoneText("android.migration.try.again"))
                        }
                    }
                }
                if (journalOpenable) {
                    PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.addmore.fallback.sources"),
                        onClick = { onOpenJournalPath("/app/sources/") },
                        modifier = Modifier.testTag("addMoreFallbackSources"),
                    )
                    PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.addmore.fallback.import"),
                        onClick = { onOpenJournalPath("/app/import/") },
                        modifier = Modifier.testTag("addMoreFallbackImport"),
                    )
                }
            }
            PhoneCatalogStatus.LOADED -> Unit
        }
    }
}

private fun localSourceSearchTerms(sourceId: String): List<String> = when (sourceId) {
    "audio" -> listOf("microphone", "voice", "sound", "ambient", "mic")
    "location" -> listOf("places", "gps", "visits", "map", "travel")
    "camera" -> listOf("photos", "pictures", "stills")
    "screen" -> listOf("display", "apps", "activity")
    "calendar" -> listOf("events", "schedule", "meetings")
    "obsidian" -> listOf("vault", "markdown", "notes")
    "screenshots" -> listOf("images", "screen", "captures")
    "folders" -> listOf("files", "documents", "directory")
    WatchCourierStrings.WATCH -> listOf("wear", "garmin", "wrist")
    else -> emptyList()
}

internal fun addMoreLocalSectionTitleKey(tablet: Boolean): String =
    if (tablet) "android.addmore.section.this.tablet" else "android.addmore.section.this.phone"

internal fun addMoreImportSubKey(tablet: Boolean): String =
    if (tablet) "android.addmore.import.from.tablet.sub" else "android.addmore.import.from.phone.sub"
