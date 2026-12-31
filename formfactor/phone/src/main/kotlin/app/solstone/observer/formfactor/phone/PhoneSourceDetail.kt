// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.core.watch.courier.WatchCourierStrings
import app.solstone.observer.harness.LoadState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.reasonDiagnosis
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import app.solstone.observer.harness.WishStoreState

val LocalPhoneWatchSource = androidx.compose.runtime.staticCompositionLocalOf<WatchSourcePageModel?> { null }

enum class SourceDetailActionKind {
    ENABLE_SOURCE,
    RETRY,
    GRANT_PERMISSIONS,
    CONNECT_JOURNAL,
    MANAGE_LOCAL_STORAGE,
    OPEN_LOCATION_SETTINGS,
    RETRY_AUDIO_OFF,
    /** The way back from `paused`, which § 5.1's sub-line promises and nothing offered. */
    RESUME_INTAKE,
}

data class SourceDetailAction(
    val label: String,
    val kind: SourceDetailActionKind = SourceDetailActionKind.RETRY,
)

data class SourceDetailRule(
    val diagnosis: String?,
    val action: SourceDetailAction?,
    val retryHonest: Boolean,
)

/**
 * The recovery half of § 5.6 — ⛔ **the diagnosis half is NOT here.**
 *
 * Every string this used to declare was byte-identical to [reasonDiagnosis]'s, which is what made
 * the duplication invisible: two copies that agree read as one table. They stopped agreeing once,
 * silently, and the stale copy kept a deleted product name alive on a reachable surface. This
 * function now owns only what is genuinely per-renderer — which action to offer, and whether a
 * bare retry can honestly help.
 */
fun sourceDetailRule(reason: ReasonCode): SourceDetailRule = SourceDetailRule(
    diagnosis = reasonDiagnosis(reason),
    action = reasonAction(reason),
    retryHonest = reasonRetryIsHonest(reason),
)

/**
 * The rule for a source, where the **state** can carry an action the reason cannot.
 *
 * 🔴 `PAUSED` has reason `NONE`, so the reason table offers nothing — and § 5.1's sub-line for it
 * *promises* a way back: **"you paused this. resume to start intake again."** Until this existed,
 * an owner who pressed `stop intake` reached a screen that said to resume and had no control to do
 * it with; the only route back was toggling the source off and on again. ⛔ A state word that
 * names an action the screen does not offer is worse than no sub-line at all.
 */
fun sourceDetailRule(state: SourceState, reason: ReasonCode): SourceDetailRule {
    val base = sourceDetailRule(reason)
    if (state != SourceState.PAUSED || base.action != null) return base
    // ⛔ Not for a microphone the system has silenced: nothing the owner presses frees it, and it
    // resumes on its own. A resume control there names an action the screen cannot perform.
    if (reason == ReasonCode.MICROPHONE_SILENCED) return base
    return base.copy(
        action = SourceDetailAction(phoneText("android.source.resume.intake"), SourceDetailActionKind.RESUME_INTAKE),
        retryHonest = true,
    )
}

private fun reasonAction(reason: ReasonCode): SourceDetailAction? = when (reason) {
    ReasonCode.PERMISSION_REVOKED ->
        SourceDetailAction(phoneText("android.source.grant.permissions"), SourceDetailActionKind.GRANT_PERMISSIONS)
    ReasonCode.AUTH_REVOKED ->
        SourceDetailAction(phoneText("android.migration.pair.again"), SourceDetailActionKind.CONNECT_JOURNAL)
    ReasonCode.UNPAIRED ->
        SourceDetailAction(phoneText("android.shelf.connect.journal"), SourceDetailActionKind.CONNECT_JOURNAL)
    ReasonCode.STORAGE_FULL ->
        SourceDetailAction(phoneText("android.source.manage.local.storage"), SourceDetailActionKind.MANAGE_LOCAL_STORAGE)
    ReasonCode.LOCATION_SERVICES_OFF ->
        SourceDetailAction(phoneText("android.source.open.location.settings"), SourceDetailActionKind.OPEN_LOCATION_SETTINGS)
    ReasonCode.SERVICE_KILLED,
    ReasonCode.REBOOTED,
    ReasonCode.FOREGROUND_TYPE_NOT_HELD,
    ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY -> SourceDetailAction(phoneText("android.source.start.intake.again"))
    ReasonCode.ENGINE_STOPPED -> SourceDetailAction(phoneText("android.source.start.intake.again"), SourceDetailActionKind.ENABLE_SOURCE)
    ReasonCode.FOREGROUND_START_NOT_ALLOWED -> SourceDetailAction(phoneText("android.push.start.intake"))
    ReasonCode.PERSISTENCE_FAILED -> SourceDetailAction(phoneText("android.migration.try.again"))
    ReasonCode.AUDIO_START_FAILED,
    ReasonCode.CAMERA_CAPTURE_FAILED -> SourceDetailAction(phoneText("android.migration.try.again"), SourceDetailActionKind.ENABLE_SOURCE)
    ReasonCode.SCREEN_CAPTURE_FAILED -> SourceDetailAction(phoneText("android.source.turn.again"), SourceDetailActionKind.ENABLE_SOURCE)
    ReasonCode.AUDIO_CHOICE_NOT_SAVED,
    ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE,
    ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE ->
        SourceDetailAction(phoneText("android.migration.try.again"), SourceDetailActionKind.RETRY_AUDIO_OFF)
    // ⛔ No generic retry: a lack of recent input does not establish a restartable stall, and an
    // unreachable journal does not by itself make intake fail.
    ReasonCode.PROVIDER_SILENT,
    ReasonCode.TRANSPORT_UNAVAILABLE,
    ReasonCode.MICROPHONE_SILENCED,
    ReasonCode.WISH_STORE_UNREADABLE,
    ReasonCode.DESIRED_OFF,
    ReasonCode.NONE -> null
}

private fun reasonRetryIsHonest(reason: ReasonCode): Boolean = when (reason) {
    ReasonCode.SERVICE_KILLED,
    ReasonCode.REBOOTED,
    ReasonCode.ENGINE_STOPPED,
    ReasonCode.FOREGROUND_START_NOT_ALLOWED,
    ReasonCode.FOREGROUND_TYPE_NOT_HELD,
    ReasonCode.AUDIO_START_FAILED,
    ReasonCode.CAMERA_CAPTURE_FAILED,
    ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY,
    ReasonCode.PERSISTENCE_FAILED -> true
    ReasonCode.PERMISSION_REVOKED,
    ReasonCode.AUTH_REVOKED,
    ReasonCode.UNPAIRED,
    ReasonCode.STORAGE_FULL,
    ReasonCode.LOCATION_SERVICES_OFF,
    ReasonCode.PROVIDER_SILENT,
    ReasonCode.TRANSPORT_UNAVAILABLE,
    ReasonCode.AUDIO_CHOICE_NOT_SAVED,
    ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE,
    ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE,
    ReasonCode.MICROPHONE_SILENCED,
    ReasonCode.SCREEN_CAPTURE_FAILED,
    ReasonCode.WISH_STORE_UNREADABLE,
    ReasonCode.DESIRED_OFF,
    ReasonCode.NONE -> false
}

fun resolveSourceDetailReason(
    status: SourceStatus,
    observer: ObserverStatus,
): ReasonCode = status.reason

/**
 * `source detail` (§ 3): **verdict → plain-language reason → one action → the facts**,
 * then `give this a tile on home`.
 *
 * ⚠ **The facts block restated the two lines above it.** It rendered the source's own
 * label and its wish word — so a screen already titled `audio`, already leading with
 * `on`, ended with `audio` / `on` again. That is the same defect class as iOS's tile
 * rendering "off / off": a line that repeats the line above it is noise, and here it
 * was the whole facts section. The facts now say what the verdict cannot — what the
 * owner asked for, which is a different thing from what the source is doing, and § 5.1
 * is explicit that collapsing intent and state tells an owner they made a choice they
 * did not make.
 *
 * ⚠ **The source's own switch was missing here entirely.** A source hidden from home
 * had no reachable control anywhere in the app; this is the view § 3 calls "a way in".
 */
@Composable
internal fun PhoneSourceDetail(
    loadState: LoadState<SourcesReadModel>,
    sourceId: String,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onManageLocalStorage: () -> Unit,
    modifier: Modifier = Modifier,
    onToggle: (SourceWish) -> Unit = {},
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
    onDismissScreenFailure: () -> Unit = {},
) {
    val readModel = (loadState as? LoadState.Loaded)?.value
    val paired = readModel?.observer?.paired == true
    PhonePaneScaffold(modifier) {
        if (sourceId == WatchCourierStrings.WATCH) {
            val pageModel = LocalPhoneWatchSource.current ?: WatchSourcePageModel()
            WatchSourceDetailTemplate(
                pageModel = pageModel,
                paired = paired,
                onConnectJournal = onConnectJournal,
                onManageLocalStorage = onManageLocalStorage,
            )
        } else {
            val status = readModel?.sources?.firstOrNull { it.sourceId == sourceId }
            if (status != null) {
                SourceDetailTemplate(
                    status = status,
                    reason = resolveSourceDetailReason(status, readModel.observer),
                    paired = paired,
                    unreadableSwitches = readModel.unreadableSwitches,
                    onStartObserving = onStartObserving,
                    onGrantPermissions = onGrantPermissions,
                    onConnectJournal = onConnectJournal,
                    onManageLocalStorage = onManageLocalStorage,
                    onToggle = onToggle,
                    onOpenLocationSettings = onOpenLocationSettings,
                    onRetryAudioOff = onRetryAudioOff,
                    onDismissScreenFailure = onDismissScreenFailure,
                )
            } else {
                PaneNote(STATUS_UNAVAILABLE)
            }
        }
    }
}

/** The watch tile never says off or zero: only when the watch last checked in. */
internal fun watchTileSubLine(page: WatchSourcePageModel?): String =
    page?.lastContactShortText?.let { phoneText("android.source.checked" , "it" to (it)) } ?: phoneText("android.source.notcheckedyet")

@Composable
private fun WatchSourceDetailTemplate(
    pageModel: WatchSourcePageModel,
    paired: Boolean,
    onConnectJournal: () -> Unit,
    onManageLocalStorage: () -> Unit,
) {
    Spacer(Modifier.height(ShellMetrics.sectionGap))
    if (isWatchSourceAttention(pageModel)) {
        SourceVerdict(SourceState.NEEDS_ATTENTION)
    } else {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .testTag(VERDICT_TEST_TAG),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = when {
                    pageModel.firstReceiptEpochMs == null -> pageModel.startOnWatchInstruction
                    pageModel.isSilenceStale && (pageModel.watchWaitingCount ?: 0) > 0 ->
                        phoneText("android.source.waitingwatch")
                    else -> phoneText("android.source.heardwatch")
                },
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }
    }

    PaneNote(phoneText("android.source.sessioncontrolswatchphone"))
    pageModel.notice?.let { PaneNote(it) }
    pageModel.oldPlayServicesNotice?.let { PaneNote(it) }
    if (pageModel.storageLow) {
        PaneNote(phoneText("android.source.phonestoragealmostfull"))
    }
    if (!paired) {
        PaneNote(phoneText("android.source.materialstaysdevicesuntil"))
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        Button(
            onClick = onConnectJournal,
            colors = solstonePrimaryButtonColors(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sourceDetailJournalSetup"),
        ) {
            Text(phoneText("android.shelf.connect.journal"))
        }
    }
    if (pageModel.actionLabel != null && pageModel.onAction != null) {
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        Button(
            onClick = requireNotNull(pageModel.onAction),
            shape = ShellMetrics.wrappingButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(ACTION_TEST_TAG),
        ) {
            Text(requireNotNull(pageModel.actionLabel))
        }
    }
    if (pageModel.secondaryActionLabel != null && pageModel.onSecondaryAction != null) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        OutlinedButton(
            onClick = requireNotNull(pageModel.onSecondaryAction),
            shape = ShellMetrics.wrappingButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("sourceDetailSecondaryAction"),
        ) {
            Text(requireNotNull(pageModel.secondaryActionLabel))
        }
    }
    if (pageModel.storageLow) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        OutlinedButton(
            onClick = onManageLocalStorage,
            shape = ShellMetrics.wrappingButtonShape,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(phoneText("android.source.managephonestorage")) }
    }

    Spacer(Modifier.height(ShellMetrics.sectionSpacing))
    PaneNote(pageModel.relayNoticeShort)
    pageModel.relayNoticeFull?.let { PaneNote(it) }

    PaneSectionTitle(phoneText("android.source.details"))
    PaneCard(modifier = Modifier.testTag(FACTS_TEST_TAG)) {
        PaneFactRow(label = phoneText("android.source.lastcheck"), value = pageModel.lastContactDisplayText)
        if (pageModel.firstReceiptEpochMs != null) {
            PaneRowDivider()
            PaneFactRow(label = phoneText("android.source.firstreceived"), value = WatchSourcePageModel.formatTime(requireNotNull(pageModel.firstReceiptEpochMs)))
        }
        PaneRowDivider()
        PaneFactRow(label = phoneText("android.source.heldphone"), value = pageModel.waitingCount?.toString() ?: phoneText("android.gap.unknown"))
        PaneRowDivider()
        PaneFactRow(label = phoneText("android.source.heldwatch"), value = pageModel.watchWaitingText
            ?: pageModel.watchWaitingCount?.let { phoneText("android.source.lastcheck2" , "it" to (it)) } ?: phoneText("android.gap.unknown"))
    }
}

@Composable
private fun SourceDetailTemplate(
    status: SourceStatus,
    reason: ReasonCode,
    paired: Boolean,
    unreadableSwitches: WishStoreState.Unreadable? = null,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onManageLocalStorage: () -> Unit,
    onToggle: (SourceWish) -> Unit,
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
    onDismissScreenFailure: () -> Unit = {},
) {
    val rule = sourceDetailRule(status.state, reason)
    val subLine = sourceSubLine(status, paired)
    val switchesUnreadable = reason == ReasonCode.WISH_STORE_UNREADABLE
    Spacer(Modifier.height(ShellMetrics.sectionGap))
    // The verdict: the state, said once, in the words the deck tile used.
    SourceVerdict(status.state)
    val activeLine = sourceActiveLine(status.sourceId)
    if (switchesUnreadable) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        SwitchesUnreadableBlock(
            failure = unreadableSwitches ?: WishStoreState.Unreadable(),
            showLeadHeading = false,
        )
    } else {
        // The active line is said once on this page, under the switch, so it is not repeated here.
        if (subLine != null && subLine != rule.diagnosis && subLine != activeLine) {
            Text(
                text = subLine,
                style = MaterialTheme.typography.bodyMedium,
                color = shellSecondaryInk,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        rule.diagnosis?.let { diagnosis ->
            Text(
                text = diagnosis,
                style = MaterialTheme.typography.bodyMedium,
                color = shellSecondaryInk,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp)
                    .testTag(REASON_TEST_TAG),
            )
        }
        rule.action?.let { action ->
            Spacer(Modifier.height(ShellMetrics.sectionSpacing))
            SourceDetailActionControl(
                action = action,
                sourceId = status.sourceId,
                retryHonest = rule.retryHonest,
                onStartObserving = onStartObserving,
                onGrantPermissions = onGrantPermissions,
                onConnectJournal = onConnectJournal,
                onManageLocalStorage = onManageLocalStorage,
                onEnableSource = { onToggle(SourceWish.On) },
                onOpenLocationSettings = onOpenLocationSettings,
                onRetryAudioOff = onRetryAudioOff,
            )
        }
    }
    if (status.sourceId == "screen" && status.wish == SourceWish.Off && status.state == SourceState.NEEDS_ATTENTION && status.reason == ReasonCode.SCREEN_CAPTURE_FAILED) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        OutlinedButton(
            onClick = onDismissScreenFailure,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(DISMISS_TEST_TAG),
        ) {
            Text(phoneText("android.journal.dismiss"))
        }
    }
    if (status.state == SourceState.ON && !paired) {
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        Text(
            text = phoneText("android.source.device.not.processed.until.connect"),
            style = MaterialTheme.typography.bodyMedium,
            color = shellSecondaryInk,
        )
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        Button(
            onClick = onConnectJournal,
            colors = solstonePrimaryButtonColors(),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("sourceDetailJournalSetup"),
        ) {
            Text(phoneText("android.shelf.connect.journal"))
        }
    }
    if (sourceEarnsSwitch(status.sourceId) && !switchesUnreadable) {
        // ⛔ No section heading here: the app bar already names the source, and a
        // heading repeating it is the same restating-the-line-above defect this pane's
        // facts block carried.
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        PaneCard {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = ShellMetrics.rowMinHeight)
                    .padding(horizontal = ShellMetrics.surfacePadding),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = phoneText("android.source.taking"),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Switch(
                        checked = status.wish == SourceWish.On,
                        onCheckedChange = { checked ->
                            onToggle(if (checked) SourceWish.On else SourceWish.Off)
                        },
                        modifier = Modifier.testTag(SOURCE_SWITCH_TEST_TAG),
                        colors = solstoneSwitchColors(),
                    )
                }
            }
        }
        // In every state, so the owner reads what turning it on does before they do.
        activeLine?.let { PaneNote(it, modifier = Modifier.testTag(ACTIVE_LINE_TEST_TAG)) }
        if (status.sourceId == "screen") {
            PaneNote(phoneText("android.source.while.solstone.app.takes.video"))
            PaneNote(phoneText("android.source.android.asks.each.time.turn"))
            if (status.wish == SourceWish.Off && status.wishExpressed && status.reason == ReasonCode.NONE) {
                PaneNote(phoneText("android.source.session.ended.turn.again.choose"))
            }
        }
    }
    // The facts. ⛔ Not the label and not the state word — both are already on screen. The only
    // thing this block adds is § 5.1's intent-vs-state split, so ⛔ do not collapse the two rows to
    // make the labels read better: that reintroduces the defect the split exists to prevent.
    //
    // `you asked for` was retired 2026-09-10: it named internal wish state, and it was literally
    // false on a fresh install, where the wish defaults to On without the owner choosing it.
    // `your setting` is true whether the value was chosen or defaulted, and it still reads as the
    // owner's rather than the system's. ⚠ It survives only while every value in this row is one
    // the owner can select — `SourceWish` is `{ Off, On }` and both are selectable. A computed
    // value entering this set would re-break the label. Contract: `mobile-shell.md` § 5.
    //
    // ⛔ When absence becomes representable — a source with no expressed wish, per § 5.1 — this row
    // is OMITTED rather than filled with a dash, a blank or `not set`. Not merely because there is
    // no value: once `right now` reads `ready to set up`, a wish row restates it, which is the
    // defect that shaped this block. The row below stays.
    PaneSectionTitle(phoneText("android.source.details"))
    PaneCard(modifier = Modifier.testTag(FACTS_TEST_TAG)) {
        // ⛔ Omitted when the owner has expressed nothing: there is no setting to state, and the
        // resolved `Off` behind it is the app's resolution rather than their choice. ⚠ It would also
        // restate `right now`, which already reads `ready to set up` — the exact duplication this
        // block was rebuilt to remove.
        if (status.wishExpressed) {
            PaneFactRow(label = phoneText("android.source.setting"), value = sourceWishCopy(status.wish))
            PaneRowDivider()
        }
        PaneFactRow(label = phoneText("android.source.right.now"), value = sourceStateCopy(status.state))
        PaneRowDivider()
        PhoneIntakeFactRows(status.sourceId)
    }
}

@Composable
private fun SourceDetailActionControl(
    action: SourceDetailAction,
    sourceId: String,
    retryHonest: Boolean,
    onStartObserving: () -> Unit,
    onGrantPermissions: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onManageLocalStorage: () -> Unit,
    onEnableSource: () -> Unit,
    onOpenLocationSettings: () -> Unit = {},
    onRetryAudioOff: () -> Unit = {},
) {
    val enabled = action.kind != SourceDetailActionKind.RETRY || retryHonest
    val onClick = when (action.kind) {
        SourceDetailActionKind.ENABLE_SOURCE -> onEnableSource
        SourceDetailActionKind.RETRY -> onStartObserving
        // ⛔ The source id is not decoration here: it is what makes the grant attributable, so the
        // owner is asked for this source's permission and not for every declared type.
        SourceDetailActionKind.GRANT_PERMISSIONS -> { { onGrantPermissions(sourceId) } }
        SourceDetailActionKind.CONNECT_JOURNAL -> onConnectJournal
        SourceDetailActionKind.MANAGE_LOCAL_STORAGE -> onManageLocalStorage
        SourceDetailActionKind.OPEN_LOCATION_SETTINGS -> onOpenLocationSettings
        SourceDetailActionKind.RETRY_AUDIO_OFF -> onRetryAudioOff
        // Same handler as `start intake again`: it is the owner asking for intake, which is what
        // clears the stop and brings the service back.
        SourceDetailActionKind.RESUME_INTAKE -> onStartObserving
    }
    Button(
        onClick = onClick,
        enabled = enabled,
        shape = ShellMetrics.wrappingButtonShape,
        modifier = Modifier
            .fillMaxWidth()
            .testTag(ACTION_TEST_TAG),
    ) {
        Text(action.label)
    }
}

internal const val VERDICT_TEST_TAG = "sourceDetailVerdict"
internal const val REASON_TEST_TAG = "sourceDetailReason"
internal const val ACTION_TEST_TAG = "sourceDetailAction"
internal const val DISMISS_TEST_TAG = "sourceDetailDismiss"
internal const val FACTS_TEST_TAG = "sourceDetailFacts"
internal const val SOURCE_SWITCH_TEST_TAG = "sourceDetailSwitch"
internal const val ACTIVE_LINE_TEST_TAG = "sourceDetailActiveLine"

/**
 * The verdict a source page leads with (§ 3, source detail: verdict, reason, one action, facts):
 * the tile's dot and state word, said once. Every source page carries it, the generic one and the
 * sources with their own pages (calendar, Obsidian, screenshots) alike.
 */
@Composable
internal fun SourceVerdict(state: SourceState, modifier: Modifier = Modifier, needsJournal: Boolean = false) {
    if (needsJournal && state == SourceState.READY_TO_SET_UP) {
        Text(
            text = phoneText("android.addmore.needsjournal"),
            style = MaterialTheme.typography.headlineSmall,
            modifier = modifier.fillMaxWidth().testTag(VERDICT_TEST_TAG),
        )
        return
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .testTag(VERDICT_TEST_TAG),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PhoneTileDot(state)
        Text(
            text = sourceStateCopy(state),
            style = MaterialTheme.typography.headlineSmall,
            color = if (state == SourceState.NEEDS_ATTENTION) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onBackground
            },
            modifier = Modifier.padding(start = 10.dp),
        )
    }
}

