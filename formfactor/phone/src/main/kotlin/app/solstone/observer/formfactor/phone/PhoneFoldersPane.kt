// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.folders.CollectionRangeEstimate
import app.solstone.core.folders.FacetOption
import app.solstone.core.folders.FacetsAvailability
import app.solstone.core.folders.FileKind
import app.solstone.core.folders.FolderInterpretation
import app.solstone.core.folders.FolderKinds
import app.solstone.core.folders.FolderMode
import app.solstone.core.folders.PhotoCollectionState
import app.solstone.core.folders.PhotoCollectionStatus
import app.solstone.core.folders.RangeSpec
import app.solstone.core.folders.spanStartMs
import app.solstone.core.folders.FolderSpan
import app.solstone.core.folders.FolderSummary
import app.solstone.core.folders.OverlapTarget
import app.solstone.core.folders.PreviewSummary
import app.solstone.core.folders.isExternalStorageTreeUri
import app.solstone.core.i18n.numberLocale
import app.solstone.core.i18n.phoneText
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.reasonDiagnosis

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.time.ZoneId
import java.util.Locale

/** Maps one folder summary onto the canonical source state vocabulary. */
fun folderSummaryState(
    folder: FolderSummary,
    folderPhotosCapability: Boolean?,
): SourceState = when {
    folder.attention != null || folder.hasActivePhotoAttention(folderPhotosCapability) -> SourceState.NEEDS_ATTENTION
    folder.mode == FolderMode.SETTING_UP -> SourceState.SETTING_UP
    folder.mode == FolderMode.PAUSED || folder.pausedByApp -> SourceState.PAUSED
    folder.mode == FolderMode.ON -> SourceState.ON
    else -> SourceState.OFF
}

/** Worst-signal-wins rollup for the single `folders` tile on Home. */
fun foldersTileState(state: PhoneFoldersState): SourceState {
    if (state.folders.isEmpty()) return SourceState.READY_TO_SET_UP
    val states = state.folders.map { folderSummaryState(it, state.folderPhotosCapability) }
    return when {
        SourceState.NEEDS_ATTENTION in states -> SourceState.NEEDS_ATTENTION
        SourceState.SETTING_UP in states -> SourceState.SETTING_UP
        SourceState.ON in states -> SourceState.ON
        SourceState.PAUSED in states -> SourceState.PAUSED
        else -> SourceState.OFF
    }
}

fun foldersSourceSubLine(state: PhoneFoldersState, paired: Boolean): String? {
    if (state.folders.isEmpty()) return null
    val attention = state.folders.filter {
        it.attention != null || it.hasActivePhotoAttention(state.folderPhotosCapability)
    }
    if (attention.isNotEmpty()) {
        return if (attention.size >= 2) {
            phoneText("android.folders.tile.attention.many", "count" to attention.size)
        } else {
            val only = attention.single()
            if (only.attention != null) {
                phoneText("android.folders.android.cant.read.tile", "folder" to only.name)
            } else if (isPhotoAccessAttentionCode(only.photoStatus?.attention?.code)) {
                phoneText("android.folders.photos.attention.access", "folder" to only.name)
            } else {
                phoneText("android.folders.photos.attention.check", "folder" to only.name)
            }
        }
    }
    val settingUp = state.folders.firstOrNull { it.mode == FolderMode.SETTING_UP }
    if (settingUp != null) {
        return phoneText("android.folders.finish.setup", "folder" to settingUp.name)
    }
    val onFolders = state.folders.filter { it.mode == FolderMode.ON && !it.pausedByApp }
    val pausedFolders = state.folders.filter { it.mode == FolderMode.PAUSED || (it.mode == FolderMode.ON && it.pausedByApp) }
    if (onFolders.isNotEmpty()) {
        if (!paired) return phoneText("android.folders.unpaired")
        if (state.capability == false) return phoneText("android.folders.journal.update")
        val backfilling = onFolders.firstOrNull { it.backfillTotal > 0L && it.backfillDone < it.backfillTotal }
        if (backfilling != null) {
            return phoneText(
                "android.folders.tile.backfillcount",
                "folder" to backfilling.name,
                "done" to backfilling.backfillDone,
                "total" to backfilling.backfillTotal,
            )
        }
        if (state.folderPhotosCapability == true) {
            val discovering = onFolders.firstOrNull { folder ->
                folder.kinds.photos && folder.photoPathOptedIn && isPhotoDiscovering(folder)
            }
            if (discovering != null) {
                return phoneText("android.folders.photos.tile.discovering", "folder" to discovering.name)
            }
            val receiving = onFolders.firstOrNull { folder ->
                folder.kinds.photos && folder.photoPathOptedIn && isPhotoReceiving(folder.photoStatus)
            }
            if (receiving != null) {
                val counts = receiving.photoStatus!!.counts
                return phoneText(
                    "android.folders.photos.tile.receiving",
                    "folder" to receiving.name,
                    "received" to counts.received,
                    "selected" to counts.selected,
                )
            }
        }
        if (pausedFolders.isNotEmpty()) {
            return phoneText(
                "android.source.shared.pair",
                "first" to phoneText("android.folders.oncount", "count" to onFolders.size),
                "second" to phoneText("android.folders.pausedcount", "count" to pausedFolders.size),
            )
        }
        return when (onFolders.size) {
            1 -> onFolders.single().name
            2 -> phoneText("android.folders.tile.two", "first" to onFolders[0].name, "second" to onFolders[1].name)
            else -> phoneText("android.folders.tile.many", "count" to onFolders.size)
        }
    }
    if (pausedFolders.isNotEmpty()) {
        return phoneText("android.folders.paused.reason")
    }
    return phoneText("android.folders.off.reason")
}

private fun overlapDescription(target: OverlapTarget): String = when (target) {
    is OverlapTarget.Obsidian -> phoneText("android.folders.overlap.obsidian", "name" to target.name)
    is OverlapTarget.Screenshots -> phoneText("android.folders.overlap.screenshots", "name" to target.name)
    is OverlapTarget.Folder -> phoneText("android.folders.overlap.folder", "name" to target.name)
}

private fun spanChoices(): List<Pair<FolderSpan, String>> = listOf(
    FolderSpan.LAST_30_DAYS to phoneText("android.screenshots.last30days"),
    FolderSpan.LAST_6_MONTHS to phoneText("android.screenshots.last6months"),
    FolderSpan.LAST_YEAR to phoneText("android.screenshots.lastyear"),
    FolderSpan.ALL to phoneText("android.screenshots.all"),
    FolderSpan.TODAY to phoneText("android.screenshots.nothingbeforetoday"),
)

@Composable
internal fun PhoneFoldersListPane(
    onOpenFolder: (String) -> Unit,
    modifier: Modifier = Modifier,
    storageFull: Boolean = false,
    onManageLocalStorage: () -> Unit = {},
    onCreateJournal: (() -> Unit)? = null,
    onConnectJournal: (() -> Unit)? = null,
) {
    val binding = LocalPhoneFolders.current
    val state = binding.state

    LaunchedEffect(state.newlyAddedFolderId) {
        val added = state.newlyAddedFolderId
        if (added != null) {
            binding.onConsumeNewlyAdded()
            onOpenFolder(added)
        }
    }

    PhonePaneScaffold(
        modifier
            .semantics { paneTitle = spokenPaneTitle(PhoneRoute.SourceDetail("folders")) }
            .testTag("foldersListPane"),
    ) {
        val effectiveVerdict = if (storageFull) SourceState.NEEDS_ATTENTION else foldersTileState(state)
        SourceVerdict(
            effectiveVerdict, Modifier.padding(top = ShellMetrics.sectionGap),
            needsJournal = !LocalJournalConfirmed.current && state.folders.isEmpty(),
        )

        if (storageFull) {
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            PaneCard(Modifier.testTag("foldersStorageFullNotice")) {
                Column(Modifier.padding(ShellMetrics.surfacePadding)) {
                    reasonDiagnosis(ReasonCode.STORAGE_FULL)?.let { diagnosis ->
                        Text(
                            text = diagnosis,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    TextButton(
                        onClick = onManageLocalStorage,
                        shape = ShellMetrics.wrappingButtonShape,
                        modifier = Modifier.testTag("foldersManageLocalStorage"),
                    ) {
                        Text(phoneText("android.source.manage.local.storage"))
                    }
                }
            }
        }

        if (state.isChoiceUnsaved) PaneChoiceUnsavedNote()
        if (state.isAddRefused) PaneNote(phoneText("android.obsidian.choicecouldntsaved"), Modifier.testTag("addFolderRefused"))

        if (state.folders.isEmpty()) {
            PaneNote(phoneText("android.folders.intro"))
        }

        if (LocalJournalConfirmed.current) when (val notice = state.pickerNotice) {
            PhoneFoldersPickerNotice.None -> Unit
            is PhoneFoldersPickerNotice.AlreadyAdded -> {
                Spacer(Modifier.height(ShellMetrics.sectionSpacing))
                PaneCard(Modifier.testTag("foldersAlreadyAddedNotice")) {
                    Column(Modifier.padding(ShellMetrics.surfacePadding)) {
                        Text(
                            text = phoneText("android.folders.already.added", "folder" to notice.folderName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        TextButton(
                            onClick = {
                                binding.onClearPickerNotice()
                                onOpenFolder(notice.folderId)
                            },
                            modifier = Modifier.testTag("foldersOpenExisting"),
                        ) {
                            Text(phoneText("android.folders.open.folder", "folder" to notice.folderName))
                        }
                    }
                }
            }
            is PhoneFoldersPickerNotice.ProviderRefused -> {
                Spacer(Modifier.height(ShellMetrics.sectionSpacing))
                PaneCard(Modifier.testTag("foldersProviderRefusedNotice")) {
                    Column(Modifier.padding(ShellMetrics.surfacePadding)) {
                        Text(
                            text = if (notice.folderName == null) {
                                phoneText("android.folders.error.storage.refused")
                            } else {
                                phoneText("android.folders.error.cant.open")
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(
                            onClick = {
                                binding.onClearPickerNotice()
                                binding.onAddFolder()
                            },
                        ) {
                            Text(phoneText("android.folders.choose.another"))
                        }
                    }
                }
            }
        }

        if (state.folders.isNotEmpty()) {
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            PaneCard(Modifier.testTag("foldersListCard")) {
                state.folders.forEachIndexed { index, folder ->
                    if (index > 0) PaneRowDivider()
                    val rowState = folderSummaryState(folder, state.folderPhotosCapability)
                    val rowSub = buildFolderRowSubLine(
                        folder = folder,
                        rowState = rowState,
                        paired = state.paired,
                        capability = state.capability,
                        folderPhotosCapability = state.folderPhotosCapability,
                    )
                    PaneNavRow(
                        label = folder.name,
                        subLine = rowSub,
                        subLineMarker = { PhoneTileDot(rowState) },
                        onClick = { onOpenFolder(folder.id) },
                        modifier = Modifier.testTag("folderRow-${folder.id}"),
                    )
                }
            }
        }

        Spacer(Modifier.height(ShellMetrics.sectionGap))
        if (LocalJournalConfirmed.current) {
            Button(
                onClick = binding.onAddFolder,
                modifier = Modifier.testTag("foldersAddButton"),
            ) {
                Text(phoneText("android.folders.add"))
            }
            PaneNote(phoneText("android.folders.android.download.helper"))
        } else {
            PhoneJournalPrerequisite(
                history = true,
                onCreateJournal = onCreateJournal,
                onConnectJournal = onConnectJournal,
            )
        }

        val anyOn = state.folders.any {
            it.mode == FolderMode.ON &&
                it.attention == null &&
                !it.hasActivePhotoAttention(state.folderPhotosCapability) &&
                !it.pausedByApp
        }
        if (anyOn) {
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            TextButton(
                onClick = { binding.onCheckNow(null) },
                enabled = !state.checking,
                modifier = Modifier.testTag("foldersCheckAllNow"),
            ) {
                Text(phoneText("android.folders.check.now"))
            }
        }
    }
}

internal fun buildFolderRowSubLine(
    folder: FolderSummary,
    rowState: SourceState,
    paired: Boolean,
    capability: Boolean?,
    folderPhotosCapability: Boolean? = null,
): String {
    val stateWord = sourceStateCopy(rowState)
    val facet = folder.facet
    val photoActive = folderPhotosCapability == true &&
        folder.mode == FolderMode.ON &&
        !folder.pausedByApp &&
        folder.kinds.photos &&
        folder.photoPathOptedIn
    val photoStatus = folder.photoStatus
    val totalWaiting = folder.waiting + if (photoActive) folder.photoPendingWantedCount else 0
    val detail = when {
        folder.attention != null -> phoneText("android.folders.android.cant.read.tile", "folder" to folder.name)
        folder.hasActivePhotoAttention(folderPhotosCapability) ->
            if (isPhotoAccessAttentionCode(folder.photoStatus?.attention?.code)) {
                phoneText("android.folders.photos.attention.access", "folder" to folder.name)
            } else {
                phoneText("android.folders.photos.attention.check", "folder" to folder.name)
            }
        folder.mode == FolderMode.SETTING_UP -> null
        folder.mode == FolderMode.ON && !paired -> phoneText("android.folders.unpaired")
        folder.mode == FolderMode.ON && capability == false -> phoneText("android.folders.journal.update")
        folder.mode == FolderMode.ON && folder.backfillTotal > 0L && folder.backfillDone < folder.backfillTotal ->
            phoneText("android.folders.page.backfillcount", "done" to folder.backfillDone, "total" to folder.backfillTotal)
        photoActive && isPhotoDiscovering(folder) ->
            phoneText("android.folders.photos.row.discovering")
        photoActive && photoStatus?.state == PhotoCollectionState.SETTING_UP && photoStatus.substate == "choose" ->
            phoneText("android.folders.photos.row.choose")
        photoActive && isPhotoReceiving(photoStatus) ->
            phoneText(
                "android.folders.photos.status.receiving",
                "received" to photoStatus!!.counts.received,
                "selected" to photoStatus.counts.selected,
            )
        folder.mode == FolderMode.ON && totalWaiting > 0 ->
            phoneText("android.folders.tile.waitingcount", "count" to totalWaiting)
        facet != null -> facet.title
        else -> null
    }
    return if (detail != null) {
        phoneText("android.source.shared.pair", "first" to stateWord, "second" to detail)
    } else {
        stateWord
    }
}

private val HISTORICAL_PHOTO_RANGE_KEYS = listOf("30d", "6m", "1y", "all")

internal data class FolderPhotosUiSpec(
    val showSection: Boolean,
    val showControls: Boolean,
    val showStatusCard: Boolean,
    val showScanOlderPhotos: Boolean,
    val showPhoneHistoryBackfill: Boolean,
    val showJournalLink: Boolean,
    val showActivitySpanPhotoNote: Boolean,
    val showPhotoLocationsRow: Boolean = false,
    val keepOriginalsWithLocation: Boolean = false,
)

private fun isPhotoDiscovering(folder: FolderSummary): Boolean =
    folder.photoScanning ||
        (folder.photoStatus?.state == PhotoCollectionState.SETTING_UP && folder.photoStatus?.substate == "scanning")

private fun isPhotoReceiving(status: PhotoCollectionStatus?): Boolean =
    status != null && status.counts.selected > 0L && status.counts.received < status.counts.selected

internal fun hasUncoveredPhotoHistoryEstimates(status: PhotoCollectionStatus?): Boolean =
    status != null && HISTORICAL_PHOTO_RANGE_KEYS.any { key ->
        val est = status.historyEstimates[key]
        est != null && !est.covered && est.deltaPhotos > 0L
    }

internal fun resolveFolderPhotosUi(
    state: PhoneFoldersState,
    folder: FolderSummary,
    journalOpenable: Boolean,
): FolderPhotosUiSpec {
    val eligible = state.folderPhotosCapability == true &&
        folder.kinds.photos &&
        folder.mode != FolderMode.OFF
    if (!eligible) {
        return FolderPhotosUiSpec(
            showSection = false,
            showControls = false,
            showStatusCard = false,
            showScanOlderPhotos = false,
            showPhoneHistoryBackfill = false,
            showJournalLink = false,
            showActivitySpanPhotoNote = false,
        )
    }
    val optedIn = folder.photoPathOptedIn
    val isSetup = folder.mode == FolderMode.SETTING_UP
    val showControls = optedIn
    val showStatusCard = optedIn && !isSetup
    val isActive = folder.mode == FolderMode.ON &&
        !folder.pausedByApp &&
        folder.attention == null &&
        state.paired &&
        !state.offline
    val status = folder.photoStatus
    val isScanning = folder.photoScanning ||
        (status?.state == PhotoCollectionState.SETTING_UP &&
            (status.substate == "scanning" || status.substate == "scan_paused"))
    val isChoosing = status?.state == PhotoCollectionState.SETTING_UP && status.substate == "choose"
    val showScanOlderPhotos = showStatusCard &&
        isActive &&
        !folder.photoHistoryOptedIn &&
        folder.hasHeldOutPhotoHistory &&
        !isScanning
    val showPhoneHistoryBackfill = showStatusCard &&
        isActive &&
        !folder.photoHistoryOptedIn &&
        !folder.hasHeldOutPhotoHistory &&
        !isScanning &&
        !isChoosing &&
        hasUncoveredPhotoHistoryEstimates(status)
    val showJournalLink = showStatusCard && journalOpenable
    val showActivitySpanPhotoNote = optedIn &&
        !folder.photoHistoryOptedIn &&
        (isSetup || (folder.mode == FolderMode.ON && !folder.pausedByApp && folder.attention == null))
    val isLocalExternalFolder = isExternalStorageTreeUri(folder.treeUri)
    val photoLocationNeedsGrant = state.photoLocationState == PhotoLocationAccessState.CAN_REQUEST ||
        state.photoLocationState == PhotoLocationAccessState.OPEN_SETTINGS
    val showPhotoLocationsRow = isLocalExternalFolder &&
        photoLocationNeedsGrant &&
        (!isSetup || state.photoLocationPrePromptHandled)
    val keepOriginalsWithLocation = isLocalExternalFolder &&
        state.photoLocationState == PhotoLocationAccessState.GRANTED
    return FolderPhotosUiSpec(
        showSection = true,
        showControls = showControls,
        showStatusCard = showStatusCard,
        showScanOlderPhotos = showScanOlderPhotos,
        showPhoneHistoryBackfill = showPhoneHistoryBackfill,
        showJournalLink = showJournalLink,
        showActivitySpanPhotoNote = showActivitySpanPhotoNote,
        showPhotoLocationsRow = showPhotoLocationsRow,
        keepOriginalsWithLocation = keepOriginalsWithLocation,
    )
}

internal fun folderPhotosPrimaryStatus(folder: FolderSummary): String {
    if (folder.photoScanning) {
        return if (folder.photoScannedCount > 0L) {
            phoneText("android.folders.photos.status.discovering.count", "count" to folder.photoScannedCount)
        } else {
            phoneText("android.folders.photos.status.discovering")
        }
    }
    val status = folder.photoStatus
    if (status != null) {
        when {
            status.state == PhotoCollectionState.SETTING_UP && status.substate == "scan_paused" ->
                return phoneText("android.folders.photos.status.scan.paused")
            status.state == PhotoCollectionState.SETTING_UP && status.substate == "scanning" ->
                return phoneText("android.folders.photos.status.scanning")
            status.state == PhotoCollectionState.SETTING_UP && status.substate == "choose" ->
                return phoneText("android.folders.photos.status.choose")
            status.state == PhotoCollectionState.PAUSED || folder.mode == FolderMode.PAUSED || folder.pausedByApp ->
                return phoneText("android.folders.photos.status.paused")
        }
        val counts = status.counts
        return when {
            counts.selected > 0L && counts.received < counts.selected ->
                phoneText(
                    "android.folders.photos.status.receiving",
                    "received" to counts.received,
                    "selected" to counts.selected,
                )
            counts.selected > 0L ->
                phoneText(
                    "android.folders.photos.status.counts",
                    "inJournal" to counts.inJournal,
                    "selected" to counts.selected,
                )
            counts.inJournal > 0L ->
                phoneText("android.folders.photos.status.in.journal", "count" to counts.inJournal)
            !folder.photoHistoryOptedIn ->
                phoneText("android.folders.photos.status.waiting.new")
            else ->
                phoneText("android.folders.photos.status.none")
        }
    }
    return when {
        folder.mode == FolderMode.PAUSED || folder.pausedByApp ->
            phoneText("android.folders.photos.status.paused")
        !folder.photoHistoryOptedIn ->
            phoneText("android.folders.photos.status.waiting.new")
        else ->
            phoneText("android.folders.photos.status.none")
    }
}

internal fun folderPhotosSecondaryLines(folder: FolderSummary): List<String> {
    val lines = mutableListOf<String>()
    val counts = folder.photoStatus?.counts
    val waitingOnPhone = maxOf(
        counts?.waitingOnDevice ?: 0L,
        folder.photoPendingWantedCount.toLong(),
    )
    if (waitingOnPhone > 0L) {
        lines += phoneText("android.folders.photos.status.waiting.phone", "count" to waitingOnPhone)
    }
    if (counts != null) {
        if (counts.pendingAnalysis > 0L && counts.received >= counts.selected && counts.inJournal < counts.received) {
            lines += phoneText("android.folders.photos.status.pending.journal", "count" to counts.pendingAnalysis)
        }
        if (counts.unavailable > 0L) {
            lines += phoneText("android.folders.photos.status.unavailable", "count" to counts.unavailable)
        }
        if (counts.selectedOriginals > 0L) {
            lines += phoneText("android.folders.photos.status.originals", "count" to counts.selectedOriginals)
        }
        if (counts.undated > 0L) {
            lines += phoneText("android.folders.photos.status.undated", "count" to counts.undated)
        }
    }
    return lines
}

private fun photoRangeSpecForKey(key: String): RangeSpec = when (key) {
    "30d" -> RangeSpec.days30()
    "6m" -> RangeSpec.months6()
    "1y" -> RangeSpec.year1()
    "all" -> RangeSpec.all()
    else -> RangeSpec.Preset(key)
}

internal fun photoRangeLabel(key: String): String = when (key) {
    "30d" -> phoneText("android.screenshots.last30days")
    "6m" -> phoneText("android.screenshots.last6months")
    "1y" -> phoneText("android.screenshots.lastyear")
    "all" -> phoneText("android.screenshots.all")
    else -> phoneText("android.gap.unknown")
}

private fun isPhotoAccessAttentionCode(code: String?): Boolean {
    if (code.isNullOrBlank()) return false
    val lower = code.lowercase(Locale.ROOT)
    return lower.contains("permission") ||
        lower.contains("access") ||
        lower.contains("grant") ||
        lower.contains("missing") ||
        lower.contains("revoked")
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhoneFolderDetailPane(
    folderId: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onCreateJournal: (() -> Unit)? = null,
    onConnectJournal: (() -> Unit)? = null,
) {
    val binding = LocalPhoneFolders.current
    val catalogBinding = LocalPhoneSourcesCatalog.current
    val state = binding.state
    val folder = state.folders.firstOrNull { it.id == folderId }

    LaunchedEffect(folder == null) {
        if (folder == null) onBack()
    }
    if (folder == null) return
    // Another folder added from here is set up on its own. The list opens it.
    val addedBefore = remember(folderId) { state.newlyAddedFolderId }
    LaunchedEffect(state.newlyAddedFolderId) {
        val added = state.newlyAddedFolderId
        if (added != null && added != addedBefore && added != folderId) onBack()
    }
    val canSetUp = LocalJournalConfirmed.current

    // The preview lives only in memory. A folder still in setup comes back without one after
    // the process restarts or a new pairing returns it to setup, so ask for it here.
    val needsPreview = canSetUp && folder.mode == FolderMode.SETTING_UP && folder.preview == null
    LaunchedEffect(folder.id, needsPreview) {
        if (needsPreview) binding.onRefreshPreview(folder.id, folder.selectedSpan)
    }

    val now = LocalPhoneStatusNow.current.nowEpochMs()
    val zone = ZoneId.systemDefault()
    val verdict = folderSummaryState(folder, state.folderPhotosCapability)
    val photosUi = resolveFolderPhotosUi(state, folder, catalogBinding.journalOpenable)
    var showKindsError by remember(folder.id) { mutableStateOf(false) }
    var overlapOverridden by remember(folder.id, canSetUp) { mutableStateOf(false) }
    var showRemoveDialog by remember(folder.id) { mutableStateOf(false) }
    var showSoftwareConfirmDialog by remember(folder.id) { mutableStateOf(false) }
    var softwarePathsExpanded by remember(folder.id) { mutableStateOf(false) }
    var bringOlderOpen by remember(folder.id, canSetUp) { mutableStateOf(false) }
    var pendingPhotoLocationDialog by remember(folder.id, canSetUp) { mutableStateOf<PendingPhotoLocationAction?>(null) }

    PhonePaneScaffold(
        modifier
            .semantics { paneTitle = folder.name }
            .testTag("folderDetailPane-${folder.id}"),
    ) {
        SourceVerdict(verdict, Modifier.padding(top = ShellMetrics.sectionGap))
        if (folder.isChoiceUnsaved) PaneChoiceUnsavedNote()
        PaneNote(phoneText("android.folders.detail.intro", "folder" to folder.name))

        // Lost grant / missing / unreadable attention recovery (AN5)
        if (folder.attention != null) {
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            PaneCard(Modifier.testTag("folderAttentionCard")) {
                Column(Modifier.padding(ShellMetrics.surfacePadding)) {
                    Text(
                        text = phoneText("android.folders.android.cant.read.page", "folder" to folder.name),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(
                        onClick = { binding.onRegrantFolder(folder.id) },
                        modifier = Modifier.testTag("folderRegrantButton"),
                    ) {
                        Text(phoneText("android.folders.choose.this"))
                    }
                }
            }
        }

        if (!canSetUp) {
            PhoneJournalPrerequisite(
                history = true,
                onCreateJournal = onCreateJournal,
                onConnectJournal = onConnectJournal,
            )
        }

        // Overlap warning during setup (O1-O4)
        val overlap = folder.overlap
        if (canSetUp && folder.mode == FolderMode.SETTING_UP && overlap != null && !overlapOverridden) {
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            PaneCard(Modifier.testTag("folderOverlapWarning")) {
                Column(
                    Modifier.padding(ShellMetrics.surfacePadding),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = phoneText("android.folders.overlap.heading", "other" to overlapDescription(overlap)),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = phoneText("android.folders.overlap.body"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = shellSecondaryInk,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                binding.onRemove(folder.id)
                                binding.onAddFolder()
                            },
                            modifier = Modifier.testTag("folderOverlapChooseAnother"),
                        ) {
                            Text(phoneText("android.folders.choose.another"))
                        }
                        TextButton(
                            onClick = { overlapOverridden = true },
                            modifier = Modifier.testTag("folderOverlapOverride"),
                        ) {
                            Text(phoneText("android.folders.overlap.override"))
                        }
                    }
                }
            }
        }

        // Mode-specific body
        if (canSetUp && folder.mode == FolderMode.SETTING_UP) {
            FolderKindsSection(
                folder = folder,
                isEditingActive = false,
                showValidationError = showKindsError,
                onChange = { next ->
                    if (!next.anySelected()) {
                        showKindsError = true
                    } else {
                        showKindsError = false
                        binding.onSetKinds(folder.id, next)
                    }
                },
            )

            if (photosUi.showSection) {
                FolderPhotosSection(
                    folder = folder,
                    spec = photosUi,
                    photoLocationState = state.photoLocationState,
                    photoLocationCopyTier = state.photoLocationCopyTier,
                    checking = state.checking,
                    isSetup = true,
                    onToggleOptIn = { checked -> binding.onSetPhotoPathOptedIn(folder.id, checked) },
                    onSelectInterpretation = { binding.onSetPhotoInterpretation(folder.id, it) },
                    onToggleKeepOriginals = { binding.onSetPhotoKeepOriginals(folder.id, it) },
                    onScanOlderPhotos = { binding.onScanOlderPhotos(folder.id) },
                    onUnlockHistory = { range -> binding.onUnlockPhotoHistory(folder.id, range) },
                    onRegrant = { binding.onRegrantFolder(folder.id) },
                    onCheckNow = { binding.onCheckNow(folder.id) },
                    onOpenJournal = { catalogBinding.onOpenJournalPath("/app/sources/") },
                    onTurnOnPhotoLocations = { pendingPhotoLocationDialog = PendingPhotoLocationAction.InlineOnly },
                    onOpenPhotoLocationsSettings = { binding.onOpenPhotoLocationsSettings() },
                )
            }

            FolderFacetSection(
                folder = folder,
                facets = state.facets,
                facetsState = state.facetsState,
                paired = state.paired,
                offline = state.offline,
                capability = state.capability,
                isSetup = true,
                onSelectFacet = { binding.onSetFacet(folder.id, it) },
            )

            FolderSpanSection(
                selectedSpan = folder.selectedSpan,
                returning = folder.returning,
                showPhotoActivityOnlyNote = photosUi.showActivitySpanPhotoNote,
                onSelectSpan = { binding.onSelectSpan(folder.id, it) },
            )

            FolderPreviewCard(
                preview = folder.preview,
                paired = state.paired,
                offline = state.offline,
                nowEpochMs = now,
                zone = zone,
                onRetry = { binding.onRefreshPreview(folder.id, folder.selectedSpan) },
                softwarePackages = resolveFolderSoftwarePackagesPresentation(
                    folder = folder,
                    isSetup = true,
                    expanded = softwarePathsExpanded,
                ),
                onExpandSoftwarePackages = { softwarePathsExpanded = true },
                onToggleSoftwarePackages = { checked ->
                    binding.onSetIncludeSoftwarePackages(folder.id, checked)
                },
            )

            if (!folder.returning) {
                PaneNote(phoneText("android.folders.preview.before.confirm"))
            }

            // AN4 honesty line while setting up
            PaneNote(
                if (state.backgroundCheckProven) {
                    phoneText("android.folders.android.bg.proven")
                } else {
                    phoneText("android.folders.android.bg.default")
                },
            )

            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            val canConfirm = folder.kinds.anySelected() &&
                (overlap == null || overlapOverridden) &&
                !state.photoLocationRequestInFlight
            val confirmText = confirmButtonLabel(folder.selectedSpan, folder.preview)
            val confirmSpan = confirmButtonSpan(folder.selectedSpan, folder.preview)
            Button(
                onClick = {
                    if (shouldAutoPromptPhotoLocations(
                            folderPhotosCapability = state.folderPhotosCapability,
                            returning = folder.returning,
                            treeUri = folder.treeUri,
                            kindsPhotos = folder.kinds.photos,
                            photoLocationState = state.photoLocationState,
                            prePromptHandled = state.photoLocationPrePromptHandled,
                            requestInFlight = state.photoLocationRequestInFlight,
                        )
                    ) {
                        pendingPhotoLocationDialog = PendingPhotoLocationAction.ConfirmFolder(
                            folderId = folder.id,
                            span = confirmSpan,
                        )
                    } else {
                        binding.onConfirm(folder.id, confirmSpan)
                    }
                },
                enabled = canConfirm,
                modifier = Modifier.testTag("folderConfirmButton"),
            ) {
                Text(confirmText)
            }
        } else if (folder.mode != FolderMode.SETTING_UP) {
            // Steady-state status notes
            when {
                folder.mode == FolderMode.PAUSED || folder.pausedByApp ->
                    PaneNote(phoneText("android.folders.paused.reason"))
                folder.mode == FolderMode.OFF ->
                    PaneNote(phoneText("android.folders.off.reason"))
                !state.paired ->
                    PaneNote(phoneText("android.folders.unpaired"))
                state.capability == false ->
                    PaneNote(phoneText("android.folders.journal.update"))
                folder.backfillTotal > 0L && folder.backfillDone < folder.backfillTotal -> {
                    PaneNote(
                        phoneText(
                            "android.folders.page.backfillcount",
                            "done" to folder.backfillDone,
                            "total" to folder.backfillTotal,
                        ),
                    )
                    PaneNote(phoneText("android.folders.backfill.note"))
                }
            }

            // Honesty line while ON only (omitted while paused or off per AN3/AN4)
            if (folder.mode == FolderMode.ON && !folder.pausedByApp && folder.attention == null) {
                PaneNote(
                    if (state.backgroundCheckProven) {
                        phoneText("android.folders.android.bg.proven")
                    } else {
                        phoneText("android.folders.android.bg.default")
                    },
                )
            }

            // Non-fatal file-level notices (E3, E4)
            if (folder.cantRead > 0L) {
                Spacer(Modifier.height(ShellMetrics.sectionSpacing))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = phoneText("android.folders.error.cant.read.files", "count" to folder.cantRead),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { binding.onCheckNow(folder.id) }) {
                        Text(phoneText("android.migration.try.again"))
                    }
                }
            }
            if (folder.fallbackToDetails > 0L) {
                PaneNote(phoneText("android.folders.error.fallback.details", "count" to folder.fallbackToDetails))
            }

            // Controls row
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                when (folder.mode) {
                    FolderMode.ON -> {
                        OutlinedButton(
                            onClick = { binding.onPause(folder.id) },
                            modifier = Modifier.testTag("folderPauseButton"),
                        ) { Text(phoneText("android.screenshots.pause")) }
                        TextButton(
                            onClick = { binding.onTurnOff(folder.id) },
                            modifier = Modifier.testTag("folderTurnOffButton"),
                        ) { Text(phoneText("android.folders.turn.off")) }
                        TextButton(
                            onClick = { binding.onCheckNow(folder.id) },
                            enabled = !state.checking,
                            modifier = Modifier.testTag("folderCheckNowButton"),
                        ) { Text(phoneText("android.folders.check.now")) }
                    }
                    FolderMode.PAUSED -> {
                        Button(
                            onClick = { binding.onResume(folder.id) },
                            modifier = Modifier.testTag("folderResumeButton"),
                        ) { Text(phoneText("android.screenshots.resume")) }
                        TextButton(
                            onClick = { binding.onTurnOff(folder.id) },
                            modifier = Modifier.testTag("folderTurnOffButton"),
                        ) { Text(phoneText("android.folders.turn.off")) }
                    }
                    FolderMode.OFF -> if (canSetUp) {
                        Button(
                            onClick = { binding.onTurnOn(folder.id) },
                            modifier = Modifier.testTag("folderTurnOnButton"),
                        ) { Text(phoneText("android.folders.turn.on")) }
                    }
                    FolderMode.SETTING_UP -> Unit
                }
            }

            // Bring in older files (PV15)
            if (canSetUp && folder.mode == FolderMode.ON && folder.attention == null) {
                Spacer(Modifier.height(ShellMetrics.sectionSpacing))
                if (!bringOlderOpen) {
                    TextButton(
                        onClick = {
                            bringOlderOpen = true
                            binding.onRefreshPreview(folder.id, folder.selectedSpan)
                        },
                        modifier = Modifier.testTag("folderBringOlderButton"),
                    ) {
                        Text(phoneText("android.folders.bring.older"))
                    }
                } else {
                    FolderSpanSection(
                        selectedSpan = folder.selectedSpan,
                        returning = true,
                        showPhotoActivityOnlyNote = photosUi.showActivitySpanPhotoNote,
                        onSelectSpan = { binding.onSelectSpan(folder.id, it) },
                    )
                    FolderPreviewCard(
                        preview = folder.preview,
                        paired = state.paired,
                        offline = state.offline,
                        nowEpochMs = now,
                        zone = zone,
                        onRetry = { binding.onRefreshPreview(folder.id, folder.selectedSpan) },
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Button(
                            onClick = {
                                bringOlderOpen = false
                                binding.onConfirm(folder.id, confirmButtonSpan(folder.selectedSpan, folder.preview))
                            },
                            modifier = Modifier.testTag("folderBringOlderConfirm"),
                        ) {
                            Text(confirmButtonLabel(folder.selectedSpan, folder.preview))
                        }
                        TextButton(onClick = { bringOlderOpen = false }) {
                            Text(phoneText("android.phone.cancel"))
                        }
                    }
                }
            }

            // Editable kinds & facet
            FolderKindsSection(
                folder = folder,
                isEditingActive = true,
                showValidationError = showKindsError,
                onChange = { next ->
                    if (!next.anySelected()) {
                        showKindsError = true
                    } else {
                        showKindsError = false
                        binding.onSetKinds(folder.id, next)
                    }
                },
            )

            val steadySoftware = resolveFolderSoftwarePackagesPresentation(
                folder = folder,
                isSetup = false,
                expanded = softwarePathsExpanded,
            )
            if (steadySoftware.visible) {
                FolderSoftwarePackagesSection(
                    presentation = steadySoftware,
                    onExpand = { softwarePathsExpanded = true },
                    onToggle = { checked ->
                        if (checked) {
                            showSoftwareConfirmDialog = true
                        } else {
                            binding.onSetIncludeSoftwarePackages(folder.id, false)
                        }
                    },
                )
            }

            if (photosUi.showSection) {
                FolderPhotosSection(
                    folder = folder,
                    spec = photosUi,
                    photoLocationState = state.photoLocationState,
                    photoLocationCopyTier = state.photoLocationCopyTier,
                    checking = state.checking,
                    isSetup = false,
                    onToggleOptIn = { checked ->
                        if (state.photoLocationRequestInFlight) return@FolderPhotosSection
                        if (checked) {
                            if (shouldAutoPromptPhotoLocations(
                                    folderPhotosCapability = state.folderPhotosCapability,
                                    returning = false,
                                    treeUri = folder.treeUri,
                                    kindsPhotos = folder.kinds.photos,
                                    photoLocationState = state.photoLocationState,
                                    prePromptHandled = state.photoLocationPrePromptHandled,
                                    requestInFlight = state.photoLocationRequestInFlight,
                                )
                            ) {
                                pendingPhotoLocationDialog = PendingPhotoLocationAction.OptInFolderPhotos(folder.id)
                            } else {
                                binding.onOptInFolderPhotos(folder.id)
                            }
                        } else {
                            binding.onSetPhotoPathOptedIn(folder.id, false)
                        }
                    },
                    onSelectInterpretation = { binding.onSetPhotoInterpretation(folder.id, it) },
                    onToggleKeepOriginals = { binding.onSetPhotoKeepOriginals(folder.id, it) },
                    onScanOlderPhotos = { binding.onScanOlderPhotos(folder.id) },
                    onUnlockHistory = { range -> binding.onUnlockPhotoHistory(folder.id, range) },
                    onRegrant = { binding.onRegrantFolder(folder.id) },
                    onCheckNow = { binding.onCheckNow(folder.id) },
                    onOpenJournal = { catalogBinding.onOpenJournalPath("/app/sources/") },
                    onTurnOnPhotoLocations = { pendingPhotoLocationDialog = PendingPhotoLocationAction.InlineOnly },
                    onOpenPhotoLocationsSettings = { binding.onOpenPhotoLocationsSettings() },
                )
            }

            FolderFacetSection(
                folder = folder,
                facets = state.facets,
                facetsState = state.facetsState,
                paired = canSetUp && state.paired,
                offline = state.offline,
                capability = state.capability,
                isSetup = false,
                onSelectFacet = { binding.onSetFacet(folder.id, it) },
            )
        }

        // Existing setup records can still have waiting items after a journal is removed.
        if (folder.mode != FolderMode.SETTING_UP || !canSetUp) {
            PaneSectionTitle(phoneText("android.screenshots.folder"))
            PaneCard {
                PaneFactRow(
                    label = phoneText("android.screenshots.folder"),
                    value = folder.label,
                )
                if (overlap != null) {
                    PaneRowDivider()
                    PaneFactRow(
                        label = phoneText("android.folders.overlap.fact", "other" to overlapDescription(overlap)),
                        value = "",
                    )
                }
                PaneRowDivider()
                PaneFactRow(
                    label = phoneText("android.intake.sofar"),
                    value = if (folder.itemsTakenIn > 0L) {
                        phoneText("android.folders.items.count", "count" to folder.itemsTakenIn)
                    } else {
                        phoneText("android.intake.nothingyet")
                    },
                )
                folder.lastTakenInMs?.let { takenMs ->
                    PaneRowDivider()
                    PaneFactRow(
                        label = phoneText("android.intake.lasttaken"),
                        value = formatRelative(takenMs, now, zone),
                    )
                }
                folder.lastCheckedMs?.let { checkedMs ->
                    PaneRowDivider()
                    PaneFactRow(
                        label = phoneText("android.obsidian.lastchecked"),
                        value = formatRelative(checkedMs, now, zone),
                    )
                }
                if (folder.waiting > 0) {
                    PaneRowDivider()
                    PaneFactRow(
                        label = phoneText("android.screenshots.waitinggojournal"),
                        value = folder.waiting.toString(),
                    )
                }
            }

            PaneNote(phoneText("android.folders.fact.stays"))
            PaneNote(
                if (folder.kinds.other) {
                    phoneText("android.folders.fact.other.on")
                } else {
                    phoneText("android.folders.fact.other.off")
                },
            )
        }

        // Remove folder footer (F22 / F23)
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        TextButton(
            onClick = { showRemoveDialog = true },
            modifier = Modifier.testTag("folderRemoveButton"),
        ) {
            Text(phoneText("android.folders.remove"), color = MaterialTheme.colorScheme.error)
        }
    }

    pendingPhotoLocationDialog?.let { action ->
        val isInline = action is PendingPhotoLocationAction.InlineOnly
        AlertDialog(
            onDismissRequest = { pendingPhotoLocationDialog = null },
            modifier = Modifier.testTag("folderPhotosLocationsPromptDialog"),
            title = { Text(phoneText("android.folders.photos.locations.prompt.title")) },
            text = {
                Text(
                    text = phoneText(photoLocationPromptBodyKey(state.photoLocationCopyTier)),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingPhotoLocationDialog = null
                        binding.onContinuePhotoLocationsPrompt(action)
                    },
                    modifier = Modifier.testTag("folderPhotosLocationsPromptContinue"),
                ) {
                    Text(phoneText("android.folders.photos.locations.continue"))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingPhotoLocationDialog = null
                        if (!isInline) {
                            binding.onSkipPhotoLocationsPrompt(action)
                        }
                    },
                    modifier = Modifier.testTag("folderPhotosLocationsPromptSkip"),
                ) {
                    Text(
                        if (isInline) {
                            phoneText("android.phone.cancel")
                        } else {
                            phoneText("android.folders.photos.locations.skip")
                        },
                    )
                }
            },
        )
    }

    if (showSoftwareConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showSoftwareConfirmDialog = false },
            modifier = Modifier.testTag("folderSoftwareConfirmDialog"),
            title = { Text(phoneText("android.folders.software.confirm.title")) },
            text = {
                Text(
                    text = phoneText("android.folders.software.confirm.body"),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSoftwareConfirmDialog = false
                        binding.onSetIncludeSoftwarePackages(folder.id, true)
                    },
                    modifier = Modifier.testTag("folderSoftwareConfirmAction"),
                ) {
                    Text(phoneText("android.folders.software.confirm.action"))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSoftwareConfirmDialog = false }) {
                    Text(phoneText("android.phone.cancel"))
                }
            },
        )
    }

    if (showRemoveDialog) {
        AlertDialog(
            onDismissRequest = { showRemoveDialog = false },
            title = { Text(phoneText("android.folders.remove.title", "folder" to folder.name)) },
            text = {
                Text(phoneText("android.folders.remove.body", "folder" to folder.name), Modifier.verticalScroll(rememberScrollState()))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRemoveDialog = false
                        binding.onRemove(folder.id)
                        onBack()
                    },
                    modifier = Modifier.testTag("folderRemoveConfirm"),
                ) {
                    Text(phoneText("android.folders.remove"), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRemoveDialog = false }) {
                    Text(phoneText("android.phone.cancel"))
                }
            },
        )
    }
}

@Composable
private fun FolderKindsSection(
    folder: FolderSummary,
    isEditingActive: Boolean,
    showValidationError: Boolean,
    onChange: (FolderKinds) -> Unit,
) {
    PaneSectionTitle(phoneText("android.folders.kinds.heading"))
    val rows = listOf(
        Triple(FileKind.NOTE, phoneText("android.folders.kind.notes"), phoneText("android.folders.kind.notes.desc")),
        Triple(FileKind.DOCUMENT, phoneText("android.folders.kind.documents"), phoneText("android.folders.kind.documents.desc")),
        Triple(FileKind.TRANSCRIPT, phoneText("android.folders.kind.transcripts"), phoneText("android.folders.kind.transcripts.desc")),
        Triple(FileKind.SCREENSHOT, phoneText("android.folders.kind.screenshots"), phoneText("android.folders.kind.screenshots.desc")),
        Triple(FileKind.PHOTO, phoneText("android.folders.kind.photos"), phoneText("android.folders.kind.photos.desc")),
        Triple(FileKind.OTHER, phoneText("android.folders.kind.other"), phoneText("android.folders.kind.other.desc")),
    )
    PaneCard(Modifier.testTag("folderKindsCard")) {
        rows.forEachIndexed { index, (kind, label, desc) ->
            if (kind == FileKind.PHOTO && !folder.kinds.photos && !LocalJournalConfirmed.current) return@forEachIndexed
            if (index > 0) PaneRowDivider()
            PaneSwitchRow(
                label = label,
                subLine = desc,
                checked = folder.kinds.enabledFor(kind),
                onCheckedChange = { checked -> onChange(folder.kinds.withKind(kind, checked)) },
                switchModifier = Modifier.testTag("folderKindSwitch-${kind.wireName}"),
            )
        }
    }
    if (showValidationError || !folder.kinds.anySelected()) {
        Text(
            text = phoneText("android.folders.kinds.validation"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .padding(top = ShellMetrics.sectionSpacing)
                .testTag("folderKindsValidation"),
        )
    }
    if (isEditingActive) {
        PaneNote(phoneText("android.folders.kinds.edit.note"))
    }
}

/** What shows in place of the facet picker, or null when the picker shows. */
internal fun folderFacetNote(
    facets: List<FacetOption>,
    facetsState: FacetsAvailability,
    paired: Boolean,
    offline: Boolean,
    capability: Boolean?,
): String? = when {
    !paired -> phoneText("android.folders.facet.unpaired")
    facets.isNotEmpty() -> null
    // A journal that answers but doesn't list folders is too old for them, not offline.
    capability == false -> phoneText("android.folders.facet.journal.update")
    offline || facetsState == FacetsAvailability.UNAVAILABLE -> phoneText("android.folders.facet.offline")
    else -> null
}

@Composable
private fun FolderFacetSection(
    folder: FolderSummary,
    facets: List<FacetOption>,
    facetsState: FacetsAvailability,
    paired: Boolean,
    offline: Boolean,
    capability: Boolean?,
    isSetup: Boolean,
    onSelectFacet: (FacetOption?) -> Unit,
) {
    PaneSectionTitle(phoneText("android.folders.facet.heading"))
    val note = folderFacetNote(facets, facetsState, paired, offline, capability)
    if (note != null) {
        PaneNote(note)
        return
    }
    PaneCard(Modifier.testTag("folderFacetCard")) {
        Row(
            Modifier
                .fillMaxWidth()
                .selectable(
                    selected = folder.facet == null,
                    role = Role.RadioButton,
                    onClick = { onSelectFacet(null) },
                )
                .padding(horizontal = ShellMetrics.surfacePadding, vertical = 6.dp)
                .testTag("folderFacet-none"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = folder.facet == null, onClick = null)
            Text(
                text = phoneText("android.folders.facet.none"),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(start = 8.dp),
            )
        }
        facets.forEach { facet ->
            PaneRowDivider()
            val selected = folder.facet?.name == facet.name
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selected,
                        role = Role.RadioButton,
                        onClick = { onSelectFacet(facet) },
                    )
                    .padding(horizontal = ShellMetrics.surfacePadding, vertical = 6.dp)
                    .testTag("folderFacet-${facet.name}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selected, onClick = null)
                Text(
                    text = facet.title,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
    val chosen = folder.facet
    PaneNote(
        when {
            chosen == null -> phoneText("android.folders.facet.none.help")
            isSetup -> phoneText("android.folders.facet.setup.help", "facet" to chosen.title)
            else -> phoneText("android.folders.facet.active.help", "facet" to chosen.title)
        },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderPhotosSection(
    folder: FolderSummary,
    spec: FolderPhotosUiSpec,
    photoLocationState: PhotoLocationAccessState,
    photoLocationCopyTier: PhotoLocationCopyTier,
    checking: Boolean,
    isSetup: Boolean,
    onToggleOptIn: (Boolean) -> Unit,
    onSelectInterpretation: (FolderInterpretation) -> Unit,
    onToggleKeepOriginals: (Boolean) -> Unit,
    onScanOlderPhotos: () -> Unit,
    onUnlockHistory: (RangeSpec) -> Unit,
    onRegrant: () -> Unit,
    onCheckNow: () -> Unit,
    onOpenJournal: () -> Unit,
    onTurnOnPhotoLocations: () -> Unit,
    onOpenPhotoLocationsSettings: () -> Unit,
) {
    val canSetUp = LocalJournalConfirmed.current
    if (!canSetUp && !folder.photoPathOptedIn) return
    var historyChooserOpen by remember(folder.id, canSetUp) { mutableStateOf(false) }
    val estimates = folder.photoStatus?.historyEstimates.orEmpty()
    val defaultRangeKey = HISTORICAL_PHOTO_RANGE_KEYS.firstOrNull { key ->
        val est = estimates[key]
        est != null && !est.covered && est.deltaPhotos > 0L
    } ?: "30d"
    var selectedRangeKey by remember(folder.id, defaultRangeKey) { mutableStateOf(defaultRangeKey) }

    LaunchedEffect(spec.showPhoneHistoryBackfill) {
        if (!spec.showPhoneHistoryBackfill) {
            historyChooserOpen = false
        }
    }

    PaneSectionTitle(
        text = phoneText("android.folders.photos.heading"),
        modifier = Modifier.testTag("folderPhotosSection"),
    )

    PaneCard(Modifier.testTag("folderPhotosOptInCard")) {
        PaneSwitchRow(
            label = phoneText("android.folders.photos.use.selection"),
            checked = folder.photoPathOptedIn,
            onCheckedChange = onToggleOptIn,
            switchModifier = Modifier.testTag("folderPhotosOptInSwitch"),
        )
        if (canSetUp && spec.showControls) {
            PaneRowDivider()
            PaneSwitchRow(
                label = phoneText("android.folders.photos.keep.originals"),
                subLine = if (spec.keepOriginalsWithLocation) {
                    phoneText("android.folders.photos.keep.originals.desc.with.location")
                } else {
                    phoneText("android.folders.photos.keep.originals.desc")
                },
                checked = folder.keepOriginals,
                onCheckedChange = onToggleKeepOriginals,
                switchModifier = Modifier.testTag("folderPhotosKeepOriginalsSwitch"),
            )
        }
        if (canSetUp && spec.showPhotoLocationsRow) {
            val openSettings = photoLocationState == PhotoLocationAccessState.OPEN_SETTINGS
            PaneRowDivider()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(
                        start = ShellMetrics.surfacePadding,
                        end = ShellMetrics.surfacePadding,
                        top = 12.dp,
                        bottom = 4.dp,
                    )
                    .testTag("folderPhotosLocationsRow"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = phoneText("android.folders.photos.locations.heading"),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = if (openSettings) {
                        phoneText(photoLocationSettingsDescKey(photoLocationCopyTier))
                    } else {
                        phoneText(photoLocationCanRequestDescKey(photoLocationCopyTier))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = shellSecondaryInk,
                )
                TextButton(
                    onClick = if (openSettings) onOpenPhotoLocationsSettings else onTurnOnPhotoLocations,
                    modifier = Modifier.testTag("folderPhotosLocationsAction"),
                ) {
                    Text(
                        if (openSettings) {
                            phoneText("android.folders.photos.locations.open.settings")
                        } else {
                            phoneText("android.folders.photos.locations.turn.on")
                        },
                    )
                }
            }
        }
    }

    PaneNote(
        text = when {
            !folder.photoPathOptedIn && isSetup && !folder.returning ->
                phoneText("android.folders.photos.use.selection.setup.off")
            !folder.photoPathOptedIn ->
                phoneText("android.folders.photos.use.selection.off")
            isSetup ->
                phoneText("android.folders.photos.use.selection.setup.on")
            !folder.photoHistoryOptedIn && folder.hasHeldOutPhotoHistory ->
                phoneText("android.folders.photos.future.only.held.out.note")
            !folder.photoHistoryOptedIn ->
                phoneText("android.folders.photos.future.only.note")
            else ->
                phoneText("android.folders.photos.use.selection.on")
        },
        modifier = Modifier.testTag("folderPhotosOptInNote"),
    )

    if (canSetUp && spec.showControls) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        Text(
            text = phoneText("android.folders.photos.interpretation"),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onBackground,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(8.dp))
        PaneCard(Modifier.testTag("folderPhotosInterpretationCard")) {
            val choices = listOf(
                FolderInterpretation.MIXED to phoneText("android.folders.photos.mixed"),
                FolderInterpretation.PERSONAL_PHOTO_COLLECTION to phoneText("android.folders.photos.personal"),
            )
            choices.forEachIndexed { index, (interpretation, label) ->
                if (index > 0) PaneRowDivider()
                val selected = folder.photoInterpretation == interpretation
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = ShellMetrics.rowMinHeight)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelectInterpretation(interpretation) },
                        )
                        .padding(horizontal = ShellMetrics.surfacePadding, vertical = 8.dp)
                        .testTag("folderPhotosInterpretation-${interpretation.wire}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
        PaneNote(
            text = phoneText("android.folders.photos.interpretation.note"),
            modifier = Modifier.testTag("folderPhotosInterpretationNote"),
        )
    }

    if (spec.showStatusCard) {
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        val status = folder.photoStatus
        val primaryStatus = folderPhotosPrimaryStatus(folder)
        val secondaryLines = folderPhotosSecondaryLines(folder)
        val exportHint = folder.photoRecognizedExport ?: status?.recognizedExport
        val photoAttention = if (folder.attention == null) status?.attention else null

        PaneCard(Modifier.testTag("folderPhotosStatusCard")) {
            Column(
                Modifier.padding(ShellMetrics.surfacePadding),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = primaryStatus,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("folderPhotosPrimaryStatus"),
                )
                secondaryLines.forEachIndexed { index, line ->
                    Text(
                        text = line,
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier.testTag("folderPhotosSecondaryStatus-$index"),
                    )
                }
                if (exportHint != null) {
                    Text(
                        text = if (exportHint.kind == "google_takeout") {
                            phoneText("android.folders.photos.export.takeout")
                        } else {
                            phoneText("android.folders.photos.export.generic")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier.testTag("folderPhotosExportNotice"),
                    )
                }
                if (photoAttention != null) {
                    val accessIssue = isPhotoAccessAttentionCode(photoAttention.code)
                    Column(
                        Modifier.testTag("folderPhotosAttentionRecovery"),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = if (accessIssue) {
                                phoneText("android.folders.photos.attention.access", "folder" to folder.name)
                            } else {
                                phoneText("android.folders.photos.attention.check", "folder" to folder.name)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(
                            onClick = if (accessIssue) onRegrant else onCheckNow,
                            enabled = accessIssue || !checking,
                            modifier = Modifier.testTag("folderPhotosAttentionAction"),
                        ) {
                            Text(
                                if (accessIssue) {
                                    phoneText("android.folders.choose.this")
                                } else {
                                    phoneText("android.folders.check.now")
                                },
                            )
                        }
                    }
                }

                if (canSetUp && spec.showScanOlderPhotos) {
                    OutlinedButton(
                        onClick = onScanOlderPhotos,
                        modifier = Modifier.testTag("folderPhotosScanOlderButton"),
                    ) {
                        Text(phoneText("android.folders.photos.scan.older"))
                    }
                }

                if (canSetUp && spec.showPhoneHistoryBackfill) {
                    if (!historyChooserOpen) {
                        OutlinedButton(
                            onClick = { historyChooserOpen = true },
                            modifier = Modifier.testTag("folderPhotosIncludeOlderButton"),
                        ) {
                            Text(phoneText("android.folders.photos.include.older"))
                        }
                    } else {
                        FolderPhotoHistoryChooser(
                            estimates = estimates,
                            selectedRangeKey = selectedRangeKey,
                            onSelectRange = { selectedRangeKey = it },
                            onConfirm = { key ->
                                historyChooserOpen = false
                                onUnlockHistory(photoRangeSpecForKey(key))
                            },
                            onCancel = { historyChooserOpen = false },
                        )
                    }
                }

                if (canSetUp && spec.showJournalLink) {
                    val isChoose = status?.state == PhotoCollectionState.SETTING_UP && status.substate == "choose"
                    if (isChoose) {
                        Button(
                            onClick = onOpenJournal,
                            modifier = Modifier.testTag("folderPhotosOpenJournalButton"),
                        ) {
                            Text(phoneText("android.folders.photos.choose.in.journal"))
                        }
                    } else {
                        TextButton(
                            onClick = onOpenJournal,
                            modifier = Modifier.testTag("folderPhotosOpenJournalButton"),
                        ) {
                            Text(phoneText("android.folders.photos.open.journal"))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FolderPhotoHistoryChooser(
    estimates: Map<String, CollectionRangeEstimate>,
    selectedRangeKey: String,
    onSelectRange: (String) -> Unit,
    onConfirm: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val availableKeys = HISTORICAL_PHOTO_RANGE_KEYS.filter { key ->
        val est = estimates[key]
        est != null && !est.covered
    }.ifEmpty { HISTORICAL_PHOTO_RANGE_KEYS }
    val activeKey = if (selectedRangeKey in availableKeys) selectedRangeKey else availableKeys.first()
    val estimate = estimates[activeKey]
    val canConfirm = estimate != null && !estimate.covered && estimate.deltaPhotos > 0L

    Column(
        Modifier
            .fillMaxWidth()
            .testTag("folderPhotosHistoryPanel"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HorizontalDivider(thickness = ShellMetrics.hairline, color = shellHairline)
        Text(
            text = phoneText("android.folders.photos.include.older.heading"),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.semantics { heading() },
        )
        Column(Modifier.fillMaxWidth()) {
            availableKeys.forEachIndexed { index, key ->
                if (index > 0) HorizontalDivider(thickness = ShellMetrics.hairline, color = shellHairline)
                val selected = activeKey == key
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = ShellMetrics.rowMinHeight)
                        .selectable(
                            selected = selected,
                            role = Role.RadioButton,
                            onClick = { onSelectRange(key) },
                        )
                        .padding(vertical = 6.dp)
                        .testTag("folderPhotoRange-$key"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Text(
                        text = photoRangeLabel(key),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
        Column(
            Modifier
                .fillMaxWidth()
                .testTag("folderPhotosHistoryEstimate"),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = phoneText("android.folders.preview.work.label"),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (canConfirm && estimate != null) {
                Text(
                    text = phoneText("android.folders.photos.include.older.count", "count" to estimate.deltaPhotos),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("folderPhotosHistoryCount"),
                )
                Text(
                    text = phoneText(
                        "android.folders.preview.estimate.line",
                        "segments" to phoneText("android.folders.preview.segments", "count" to estimate.deltaSegments),
                        "days" to phoneText("android.folders.preview.days", "count" to estimate.deltaDays),
                        "thoughts" to phoneText("android.folders.preview.thoughts", "count" to estimate.deltaThoughts),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.testTag("folderPhotosHistoryEstimateLine"),
                )
            } else {
                Text(
                    text = phoneText("android.folders.photos.include.older.none"),
                    style = MaterialTheme.typography.bodySmall,
                    color = shellSecondaryInk,
                    modifier = Modifier.testTag("folderPhotosHistoryNone"),
                )
            }
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = { onConfirm(activeKey) },
                enabled = canConfirm,
                modifier = Modifier.testTag("folderPhotosIncludeOlderConfirm"),
            ) {
                Text(
                    if (canConfirm && estimate != null) {
                        phoneText("android.folders.photos.include.older.confirm", "count" to estimate.deltaPhotos)
                    } else {
                        phoneText("android.folders.photos.include.older")
                    },
                )
            }
            TextButton(
                onClick = onCancel,
                modifier = Modifier.testTag("folderPhotosIncludeOlderCancel"),
            ) {
                Text(phoneText("android.phone.cancel"))
            }
        }
    }
}

@Composable
private fun FolderSpanSection(
    selectedSpan: FolderSpan,
    returning: Boolean,
    showPhotoActivityOnlyNote: Boolean = false,
    onSelectSpan: (FolderSpan) -> Unit,
) {
    PaneSectionTitle(phoneText("android.screenshots.beforetoday"))
    PaneCard(Modifier.testTag("folderSpanCard")) {
        spanChoices().forEachIndexed { index, (span, label) ->
            if (index > 0) PaneRowDivider()
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectable(
                        selected = selectedSpan == span,
                        role = Role.RadioButton,
                        onClick = { onSelectSpan(span) },
                    )
                    .padding(horizontal = ShellMetrics.surfacePadding, vertical = 6.dp)
                    .testTag("folderSpan-${span.wire}"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = selectedSpan == span, onClick = null)
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
    }
    if (returning) {
        PaneNote(phoneText("android.folders.preview.already.note"))
    }
    if (showPhotoActivityOnlyNote) {
        PaneNote(
            text = phoneText("android.folders.photos.span.activity.only"),
            modifier = Modifier.testTag("folderSpanActivityOnlyNote"),
        )
    }
}

@Composable
private fun FolderPreviewCard(
    preview: PreviewSummary?,
    paired: Boolean,
    offline: Boolean,
    nowEpochMs: Long,
    zone: ZoneId,
    onRetry: () -> Unit,
    softwarePackages: FolderSoftwarePackagesPresentation? = null,
    onExpandSoftwarePackages: () -> Unit = {},
    onToggleSoftwarePackages: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    PaneSectionTitle(phoneText("android.folders.preview.heading"))
    PaneCard(Modifier.testTag("folderPreviewCard")) {
        Column(
            Modifier.padding(ShellMetrics.surfacePadding),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (preview == null) {
                Text(
                    text = phoneText("android.folders.preview.checking"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = shellSecondaryInk,
                )
            } else if (preview.failed) {
                Text(
                    text = phoneText("android.folders.preview.failed"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
                TextButton(onClick = onRetry) {
                    Text(phoneText("android.migration.try.again"))
                }
            } else {
                val itemsText = phoneText("android.folders.items.count", "count" to preview.totalItems)
                val oldestMs = if (preview.span == FolderSpan.ALL) preview.oldestMs else spanStartMs(preview.span, nowEpochMs, zone)
                val newestMs = if (preview.span == FolderSpan.ALL) preview.newestMs else nowEpochMs
                val header = if (oldestMs != null && newestMs != null) {
                    phoneText(
                        "android.folders.preview.header.range",
                        "items" to itemsText,
                        "start" to formatStarted(oldestMs, nowEpochMs, zone),
                        "end" to formatStarted(newestMs, nowEpochMs, zone),
                    )
                } else {
                    itemsText
                }
                Text(
                    text = header,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )

                val sizeText = formatPhoneByteSize(preview.contentBytes, context)
                val breakdown = when {
                    preview.contentItems > 0L && preview.metadataOnlyItems > 0L -> phoneText(
                        "android.folders.preview.both",
                        "content" to phoneText("android.folders.preview.content.only", "count" to preview.contentItems, "size" to sizeText),
                        "meta" to phoneText("android.folders.preview.meta.only", "count" to preview.metadataOnlyItems),
                    )
                    preview.contentItems > 0L ->
                        phoneText("android.folders.preview.content.only", "count" to preview.contentItems, "size" to sizeText)
                    preview.metadataOnlyItems > 0L ->
                        phoneText("android.folders.preview.meta.only", "count" to preview.metadataOnlyItems)
                    else -> null
                }
                if (breakdown != null) {
                    Text(text = breakdown, style = MaterialTheme.typography.bodySmall, color = shellSecondaryInk)
                }

                val est = preview.estimate
                if (!paired) {
                    Text(
                        text = phoneText("android.folders.preview.unpaired"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                    )
                } else if (offline && est?.fromJournal != true) {
                    Text(
                        text = phoneText("android.folders.preview.offline"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                    )
                } else if (est != null) {
                    Text(
                        text = phoneText("android.folders.preview.work.label"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = phoneText(
                            "android.folders.preview.estimate.line",
                            "segments" to phoneText("android.folders.preview.segments", "count" to est.segments),
                            "days" to phoneText("android.folders.preview.days", "count" to est.days),
                            "thoughts" to phoneText("android.folders.preview.thoughts", "count" to est.thoughts),
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.testTag("folderEstimateLine"),
                    )
                    Text(
                        text = phoneText("android.folders.preview.gloss"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                    )
                }
            }
        }
        if (softwarePackages?.visible == true) {
            PaneRowDivider()
            FolderSoftwarePackagesBody(
                presentation = softwarePackages,
                onExpand = onExpandSoftwarePackages,
                onToggle = onToggleSoftwarePackages,
            )
        }
    }
    PaneNote(phoneText("android.folders.preview.scope"))
}

internal data class FolderSoftwarePackagesPresentation(
    val visible: Boolean,
    val includeSoftwarePackages: Boolean,
    val rechecking: Boolean,
    val isSetup: Boolean,
    val allPaths: List<String>,
    val visiblePaths: List<String>,
    val showAllCount: Int?,
    val noteKey: String,
    val showStaysNote: Boolean,
)

internal fun resolveFolderSoftwarePackagesPresentation(
    folder: FolderSummary,
    isSetup: Boolean,
    expanded: Boolean,
): FolderSoftwarePackagesPresentation {
    val allowedMode = if (isSetup) {
        folder.mode == FolderMode.SETTING_UP
    } else {
        folder.mode == FolderMode.ON || folder.mode == FolderMode.PAUSED
    }
    val paths = if (isSetup) {
        val preview = folder.preview
        when {
            folder.includeSoftwarePackages -> emptyList()
            preview != null && !preview.failed -> preview.excludedPackages
            else -> folder.excludedPackages
        }
    } else {
        if (folder.includeSoftwarePackages) emptyList() else folder.excludedPackages
    }
    val visible = allowedMode && (paths.isNotEmpty() || folder.includeSoftwarePackages || folder.softwarePackagesRechecking)
    val collapsed = !expanded && paths.size > 4
    val visiblePaths = if (collapsed) paths.take(3) else paths
    val showAllCount = if (collapsed) paths.size else null
    val noteKey = if (folder.includeSoftwarePackages) {
        "android.folders.software.on.note"
    } else {
        "android.folders.software.off.note"
    }
    return FolderSoftwarePackagesPresentation(
        visible = visible,
        includeSoftwarePackages = folder.includeSoftwarePackages,
        rechecking = folder.softwarePackagesRechecking,
        isSetup = isSetup,
        allPaths = paths,
        visiblePaths = visiblePaths,
        showAllCount = showAllCount,
        noteKey = noteKey,
        showStaysNote = !folder.includeSoftwarePackages && (!isSetup || folder.returning),
    )
}

@Composable
private fun FolderSoftwarePackagesSection(
    presentation: FolderSoftwarePackagesPresentation,
    onExpand: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val headingKey = if (presentation.includeSoftwarePackages) {
        "android.folders.software.heading"
    } else {
        "android.folders.software.left.out"
    }
    PaneSectionTitle(phoneText(headingKey))
    PaneCard(Modifier.testTag("folderSoftwarePackagesCard")) {
        FolderSoftwarePackagesBody(
            presentation = presentation,
            onExpand = onExpand,
            onToggle = onToggle,
        )
    }
}

@Composable
private fun FolderSoftwarePackagesBody(
    presentation: FolderSoftwarePackagesPresentation,
    onExpand: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    Column(Modifier.testTag("folderSoftwarePackagesBlock")) {
        if (!presentation.includeSoftwarePackages && presentation.visiblePaths.isNotEmpty()) {
            Column(
                Modifier.padding(
                    start = ShellMetrics.surfacePadding,
                    end = ShellMetrics.surfacePadding,
                    top = ShellMetrics.surfacePadding,
                    bottom = 8.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (presentation.isSetup) {
                    Text(
                        text = phoneText("android.folders.software.left.out"),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                presentation.visiblePaths.forEach { path ->
                    Text(
                        text = path,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = shellSecondaryInk,
                    )
                }
                presentation.showAllCount?.let { count ->
                    TextButton(
                        onClick = onExpand,
                        modifier = Modifier.testTag("folderSoftwareShowAll"),
                    ) {
                        val formatted = java.text.NumberFormat.getIntegerInstance(numberLocale()).format(count)
                        Text(phoneText("android.folders.software.show.all", "count" to formatted))
                    }
                }
            }
            PaneRowDivider()
        }
        PaneSwitchRow(
            label = phoneText("android.folders.software.toggle"),
            checked = presentation.includeSoftwarePackages,
            onCheckedChange = onToggle,
            subLine = phoneText(presentation.noteKey),
            switchModifier = Modifier.testTag("folderSoftwareToggle"),
        )
        val showSteadyRechecking = presentation.rechecking && !presentation.isSetup
        if (showSteadyRechecking || presentation.showStaysNote) {
            Column(
                Modifier.padding(
                    start = ShellMetrics.surfacePadding,
                    end = ShellMetrics.surfacePadding,
                    bottom = ShellMetrics.surfacePadding,
                ),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (showSteadyRechecking) {
                    Text(
                        text = phoneText("android.folders.preview.checking"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                    )
                }
                if (presentation.showStaysNote) {
                    Text(
                        text = phoneText("android.folders.software.stays.note"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier.testTag("folderSoftwareStaysNote"),
                    )
                }
            }
        }
    }
}

/** What the confirm button asks for. Without anything counted it offers to start from today, and means it. */
private fun confirmButtonSpan(span: FolderSpan, preview: PreviewSummary?): FolderSpan {
    val count = preview?.takeIf { !it.failed && it.span == span }?.totalItems ?: 0L
    return if (count > 0L) span else FolderSpan.TODAY
}

private fun confirmButtonLabel(span: FolderSpan, preview: PreviewSummary?): String =
    if (preview == null || confirmButtonSpan(span, preview) == FolderSpan.TODAY) {
        phoneText("android.folders.confirm.start.today")
    } else {
        phoneText("android.folders.confirm.bring.in", "count" to preview.totalItems)
    }
