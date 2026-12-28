// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.phoneText
import app.solstone.core.push.NOTICE_STATE_LOCKED
import app.solstone.core.push.NOTICE_STATE_NOT_READY
import app.solstone.core.push.NOTICE_STATE_OFFLINE
import app.solstone.core.push.NOTICE_STATE_UNSUPPORTED
import app.solstone.core.push.NoticeSettingsLine
import app.solstone.core.push.noticeSettingsLine
import app.solstone.core.push.noticeTestControlVisible
import app.solstone.core.push.noticeTestNoteShown
import app.solstone.core.push.noticeToggleShowsSupportCopy

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.Composable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.solstone.observer.harness.HarnessPlStatus
import app.solstone.observer.harness.WishStoreState
import app.solstone.observer.harness.journalRefusesThisDevice
import app.solstone.core.identity.JournalMarkPresentation

@Composable
fun PhoneYourJournalPane(
    paired: Boolean = false,
    presentation: JournalMarkPresentation = JournalMarkPresentation.Generic,
    onConnectJournal: () -> Unit,
    onForgetJournal: () -> Unit = {},
    mutationFailed: Boolean = false,
    onSetOneUp: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
    modifier: Modifier = Modifier,
) {
    val removal = LocalPhoneRemoval.current
    var confirmingForget by remember(removal.target) { mutableStateOf(false) }
    PhonePaneScaffold(
        modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.YourJournal) },
    ) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        Column(
            Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            JournalMarkCard(presentation)
            if (!paired) {
                Spacer(Modifier.height(ShellMetrics.sectionGap))
                PhoneJournalSetup(
                    onSetOneUp = onSetOneUp,
                    onAlreadyHaveOne = onAlreadyHaveOne,
                )
            }
        }
        if (paired) {
            Spacer(Modifier.height(ShellMetrics.sectionGap))
            PaneCard {
                // ⛔ No `fingerprint` row here. `mobile-shell-android.md` § 3.3.1 already ruled it
                // out of the glance — *"minus fingerprint (a verification detail — see technical
                // details below)"* — and `PhoneTechnicalDetailsPane` carries it. Rendering it in
                // both places made the same 64-hex digest a glance fact on one surface and a
                // diagnostic on the other. iOS reaches the same answer with its own
                // `DisclosureGroup("technical details")`.
                // ⛔ No connection / check-connection rows here. Status already shows
                // `how your phone connects`; technical details already show `connection`
                // and `check connection`.
                PaneNavRow(
                    label = phoneText("android.shelf.pair.new.journal"),
                    onClick = onConnectJournal,
                    modifier = Modifier.testTag("yourJournalPairNew"),
                )
                PaneRowDivider()
                PaneNavRow(
                    label = phoneText("android.shelf.forget.journal"),
                    onClick = { confirmingForget = true },
                    modifier = Modifier.testTag("yourJournalForget"),
                )
            }
        }
        // ⚠ `mutationFailed` reaches this pane only when the owner pressed THIS pane's control.
        // Driving both panes off one flag named the other pane's action for something the owner
        // never pressed.
        if (mutationFailed) PaneNote(phoneText("android.shelf.couldn.t.forget.journal.try"))
        // The subject register: the solstone app takes in what you share with it, and
        // the verb carries its object. `what this phone takes in` made the hardware the
        // perceiving subject and dropped the object -- never-list rule 1.
        if (paired) {
            PaneNote(phoneText("android.shelf.journal.holds.what.share.with"))
        }
    }
    if (confirmingForget) {
        AlertDialog(
            onDismissRequest = { confirmingForget = false },
            title = { Text(phoneText("android.shelf.forget.journal.n2")) },
            text = { Text(FORGET_JOURNAL_BODY, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(modifier = Modifier.testTag("phoneRemovalConfirm"), enabled = removal.enabled, onClick = {
                    confirmingForget = false
                    onForgetJournal()
                }) { Text(phoneText("android.shelf.forget")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingForget = false }) { Text(phoneText("android.phone.cancel")) }
            },
        )
    }
}

/** `settings › this device` (§ 4), backed by device and app state. */
@Composable
fun PhoneThisDevicePane(
    version: String,
    hapticsEnabled: Boolean,
    onHapticsChanged: (Boolean) -> Unit,
    onOpenTechnicalDetails: () -> Unit,
    onOpenEventLog: () -> Unit,
    onOpenProblemReports: () -> Unit,
    paired: Boolean,
    onUnpair: () -> Unit,
    deviceChoicePending: Boolean = false,
    onDeviceChoice: () -> Unit = {},
    mutationFailed: Boolean = false,
    modifier: Modifier = Modifier,
    onDashboardLock: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val removal = LocalPhoneRemoval.current
    var confirmingUnpair by remember(removal.target) { mutableStateOf(false) }
    PhonePaneScaffold(
        modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.ThisDevice) },
    ) {
        // ⛔ No leading section heading: the app bar already names the pane, and a
        // heading that repeats it is the restating defect § 3's source-detail template
        // carried. A pane's FIRST card needs no title; later sections do.
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        PaneCard {
            PaneFactRow(label = phoneText("android.shelf.name"), value = deviceName())
            PaneRowDivider()
            PaneFactRow(label = phoneText("android.about.android"), value = Build.VERSION.RELEASE.orEmpty())
            PaneRowDivider()
            PaneFactRow(label = phoneText("android.push.title"), value = version.ifBlank { phoneText("android.ownerfacts.line") })
        }
        // The row, the dialog and the button in this pane all say `unpair`; the failure note
        // is the same action and says it too.
        if (mutationFailed) PaneNote(phoneText("android.shelf.couldn.t.unpair.device.try"))
        PaneSectionTitle(phoneText("android.shelf.settings"))
        PaneCard {
            if (onDashboardLock != null) {
                PaneNavRow(label = phoneText("android.dashboard.title"), onClick = onDashboardLock)
                PaneRowDivider()
            }
            PaneSwitchRow(
                label = phoneText("android.shelf.haptics"),
                checked = hapticsEnabled,
                onCheckedChange = onHapticsChanged,
                modifier = Modifier.testTag("thisDeviceHaptics"),
            )
            PaneRowDivider()
            PaneNavRow(
                label = phoneText("android.shelf.app.permissions"),
                subLine = phoneText("android.shelf.microphone.location.camera.android.settings"),
                onClick = { context.openAppSettings() },
                modifier = Modifier.testTag("thisDevicePermissions"),
            )
            PaneRowDivider()
            PaneNavRow(label = phoneText("android.migration.technical.details"), onClick = onOpenTechnicalDetails)
            PaneRowDivider()
            PaneNavRow(label = phoneText("android.shelf.event.log"), onClick = onOpenEventLog)
            PaneRowDivider()
            PaneNavRow(label = phoneText("android.shelf.problem.reports"), onClick = onOpenProblemReports)
            if (paired && deviceChoicePending) {
                PaneRowDivider()
                PaneNavRow(label = phoneText("android.shelf.device.choice"), value = phoneText("android.shelf.not.answered"), onClick = onDeviceChoice)
            }
            if (paired) {
                PaneRowDivider()
                PaneNavRow(label = phoneText("android.shelf.unpair"), onClick = { confirmingUnpair = true })
            }
        }
    }
    if (confirmingUnpair) {
        AlertDialog(
            onDismissRequest = { confirmingUnpair = false },
            // The row says `unpair`, so the question and the button say `unpair` too. Titling it
            // `forget this journal?` over an `unpair` button gave one action three words.
            title = { Text(phoneText("android.shelf.unpair.device")) },
            text = { Text(FORGET_JOURNAL_BODY, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(modifier = Modifier.testTag("phoneRemovalConfirm"), enabled = removal.enabled, onClick = {
                    confirmingUnpair = false
                    onUnpair()
                }) { Text(phoneText("android.shelf.unpair")) }
            },
            dismissButton = {
                TextButton(onClick = { confirmingUnpair = false }) { Text(phoneText("android.phone.cancel")) }
            },
        )
    }
}

data class HeldFailedSegmentUi(
    val segmentId: String,
    val primarySourceId: String,
    val capturedEpochMs: Long,
    val reasonCode: String?,
    val attemptCount: Int,
    val removable: Boolean,
)

data class PhoneHeldSegmentsBinding(
    val items: List<HeldFailedSegmentUi> = emptyList(),
    val onRefresh: () -> Unit = {},
    val onRemove: (segmentId: String, onDone: (Boolean) -> Unit) -> Unit = { _, done -> done(false) },
)

val LocalPhoneHeldSegments = compositionLocalOf { PhoneHeldSegmentsBinding() }

internal const val HELD_DELETE_ACTION_KEY = "android.technical.held.delete"
internal const val HELD_DELETE_TITLE_KEY = "android.technical.held.remove.title"
internal const val HELD_DELETE_BODY_KEY = "android.technical.held.delete.body"
internal const val HELD_DELETE_FAILED_KEY = "android.technical.held.remove.failed"
internal const val HELD_SECTION_NOTE_KEY = "android.technical.held.section.note"

@Composable
fun PhoneTechnicalDetailsPane(
    facts: PhoneJournalFacts,
    onCheckConnection: () -> Unit,
    onOpenEventLog: () -> Unit,
    modifier: Modifier = Modifier,
    gapDetails: String = phoneText("android.gap.not.run"),
    heldSegments: List<HeldFailedSegmentUi>? = null,
    onRemoveHeldSegment: ((segmentId: String, onDone: (Boolean) -> Unit) -> Unit)? = null,
    unreadableSwitches: WishStoreState.Unreadable? = null,
) {
    val localHeld = LocalPhoneHeldSegments.current
    val effectiveHeld = heldSegments ?: localHeld.items
    val effectiveRemove = onRemoveHeldSegment ?: localHeld.onRemove
    var pendingConfirm by remember(effectiveHeld) { mutableStateOf<HeldFailedSegmentUi?>(null) }
    var removeFailedId by remember(effectiveHeld) { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (heldSegments == null) localHeld.onRefresh()
    }
    pendingConfirm?.let { item ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(phoneText(HELD_DELETE_TITLE_KEY)) },
            text = { Text(phoneText(HELD_DELETE_BODY_KEY), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingConfirm = null
                        removeFailedId = null
                        effectiveRemove(item.segmentId) { ok ->
                            if (!ok) removeFailedId = item.segmentId
                        }
                    },
                    modifier = Modifier.testTag("technicalHeldConfirmRemove"),
                ) {
                    Text(phoneText(HELD_DELETE_ACTION_KEY))
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) {
                    Text(phoneText("android.phone.cancel"))
                }
            },
        )
    }
    PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.TechnicalDetails) }) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        PaneCard {
            PaneFactRow(label = phoneText("android.shelf.connection"), value = facts.connection)
            PaneRowDivider()
            PaneFactRow(label = phoneText("android.push.intake"), value = facts.intake)
            PaneRowDivider()
            // ⛔ No `reconnects` / `errors` rows. Nothing ever wrote them, so they read `—`
            // forever, which is a measurement claim with no measurement behind it. The event log
            // below carries the same ground with real events in it.
            PaneFactRow(label = phoneText("android.shelf.fingerprint"), value = facts.fingerprint)
            PaneRowDivider()
            // The saved addresses this phone tries before the relay.
            PaneFactRow(label = phoneText("android.shelf.address"), value = facts.address)
            PaneRowDivider()
            if (!LocalJournalConfirmed.current) PhoneJournalPrerequisite()
            else PaneNavRow(label = phoneText("android.shelf.check.connection"), subLine = facts.check, onClick = onCheckConnection)
            PaneRowDivider()
            PaneNavRow(label = phoneText("android.shelf.event.log"), onClick = onOpenEventLog)
        }
        if (effectiveHeld.isNotEmpty()) {
            PaneSectionTitle(phoneText("android.import.device"))
            PaneCard(modifier = Modifier.testTag("technicalHeldSegmentsCard")) {
                Text(
                    text = phoneText(HELD_SECTION_NOTE_KEY),
                    style = MaterialTheme.typography.bodySmall,
                    color = shellSecondaryInk,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                )
                if (removeFailedId != null) {
                    Text(
                        text = phoneText(HELD_DELETE_FAILED_KEY),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .testTag("technicalHeldRemoveError"),
                    )
                }
                val locale = phoneLocale()
                effectiveHeld.forEachIndexed { index, item ->
                    if (index > 0) PaneRowDivider()
                    val formattedTime = remember(item.capturedEpochMs, locale) {
                        DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT)
                            .withLocale(locale)
                            .withZone(ZoneId.systemDefault())
                            .format(Instant.ofEpochMilli(item.capturedEpochMs))
                    }
                    val detailLine = buildList {
                        add(formattedTime)
                        item.reasonCode?.takeIf { it.isNotBlank() }?.let(::add)
                        if (item.attemptCount > 0) add("${item.attemptCount}x")
                    }.joinToString(" · ")
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 10.dp)
                            .testTag("technicalHeldRow-${item.segmentId}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                text = sourceLabel(item.primarySourceId),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = detailLine,
                                style = MaterialTheme.typography.bodySmall,
                                color = shellSecondaryInk,
                            )
                            if (!item.removable) {
                                Text(
                                    text = phoneText("android.technical.held.unproven.note"),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = shellSecondaryInk,
                                    modifier = Modifier.testTag("technicalHeldUnproven-${item.segmentId}"),
                                )
                            }
                        }
                        if (item.removable) {
                            TextButton(
                                onClick = { pendingConfirm = item },
                                modifier = Modifier.testTag("technicalHeldRemove-${item.segmentId}"),
                            ) {
                                Text(phoneText(HELD_DELETE_ACTION_KEY))
                            }
                        }
                    }
                }
            }
        }
        if (unreadableSwitches != null) {
            val recovery = LocalPhoneSwitchesRecovery.current
            var switchesCopied by remember(unreadableSwitches.detail) { mutableStateOf(false) }
            PaneSectionTitle(phoneText("android.technical.switches.label"))
            PaneCard(Modifier.testTag("technicalSwitchesUnreadableCard")) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (unreadableSwitches.detail.isNotBlank()) {
                        androidx.compose.runtime.CompositionLocalProvider(
                            androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr,
                        ) {
                            SelectionContainer {
                                Text(
                                    text = unreadableSwitches.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.testTag("technicalSwitchesUnreadableDetail"),
                                )
                            }
                        }
                        if (recovery.onCopyDetail != null) {
                            TextButton(
                                onClick = { switchesCopied = recovery.onCopyDetail.invoke(unreadableSwitches.detail) },
                                modifier = Modifier.testTag("technicalSwitchesUnreadableCopy"),
                            ) {
                                Text(
                                    phoneText(
                                        if (switchesCopied) "android.about.copied" else "android.about.copy",
                                    ),
                                )
                            }
                        }
                    } else {
                        Text(
                            text = phoneText("android.switches.unreadable.no.detail"),
                            style = MaterialTheme.typography.bodySmall,
                            color = shellSecondaryInk,
                            modifier = Modifier.testTag("technicalSwitchesUnreadableDetail"),
                        )
                    }
                }
            }
        }
        PaneSectionTitle(phoneText("android.shelf.gap.record"))
        PaneCard {
            Text(
                text = gapDetails,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("gapTechnicalDetails"),
            )
        }
    }
}

@Composable
fun PhoneProblemReportsPane(
    reports: List<String>,
    onSaveReport: () -> Unit,
    onReportProblem: () -> Unit,
    modifier: Modifier = Modifier,
) {
    PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.ProblemReports) }) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        PaneCard {
            PaneNavRow(
                label = phoneText("android.shelf.save.problem.report"),
                onClick = onSaveReport,
                modifier = Modifier.testTag("problemReportsSave"),
            )
            PaneRowDivider()
            PaneNavRow(
                label = phoneText("android.shelf.report.problem"),
                subLine = phoneText("android.shelf.review.send.support.site"),
                onClick = onReportProblem,
                modifier = Modifier.testTag("problemReportsSend"),
            )
        }
        if (reports.isNotEmpty()) {
            PaneSectionTitle(phoneText("android.shelf.saved.device"))
            PaneCard {
                reports.forEachIndexed { index, savedAt ->
                    if (index > 0) PaneRowDivider()
                    PaneFactRow(label = phoneText("android.shelf.saved"), value = savedAt)
                }
            }
        }
    }
}

// `check connection` ran a real probe and said nothing about it: no spinner, no result, no
// timestamp. These are what it says now.
val CHECK_CONNECTION_RUNNING get() = phoneText("android.shelf.checking")
val CHECK_CONNECTION_REACHED get() = phoneText("android.shelf.reached.journal")
val CHECK_CONNECTION_UNREACHED get() = phoneText("android.shelf.couldn.t.reach.journal")

/**
 * The failed check, naming the address only when one was actually dialed. A check that stopped
 * before dialing (a missing credential or identity) has no address to name, and keeps the plain
 * words.
 */
fun checkConnectionUnreached(address: String?): String =
    address?.takeIf(String::isNotBlank)?.let { phoneText("android.shelf.couldn.t.reach.journal.at" , "it" to (it)) } ?: CHECK_CONNECTION_UNREACHED

/**
 * What a finished `check connection` says. A peer that is not the paired journal answering is not
 * "couldn't reach": the check names what the status pane names.
 */
fun checkConnectionResult(probed: HarnessPlStatus?): String = when {
    probed?.journalRefusesThisDevice() == true -> STATUS_REFUSED_LEAD
    else -> checkConnectionAnswer(probed)
}

private fun checkConnectionAnswer(probed: HarnessPlStatus?): String = when (probed) {
    is HarnessPlStatus.Reachable -> CHECK_CONNECTION_REACHED
    is HarnessPlStatus.PairedButUnreachable -> probed.unknownJournal
        ?.let { unknownJournalRowText(it.address) }
        ?: checkConnectionUnreached(probed.address)
    else -> CHECK_CONNECTION_UNREACHED
}

// ⚠ Three states, not two, and the third is not the one it first looks like. `forget()` clears
// the identity, credential and endpoint and nothing else — ⛔ **it does not clear the spool or the
// segment table**, and `segmentsForDrain` selects on `stream` + `state` alone (`home_instance_id`
// records only which journal a send attempt went to, so a back-off earned at one journal never
// delays the next). So anything already taken in and not yet delivered survives, and drains to
// whichever journal this phone pairs to next. The confirm
// names that third population — anything still waiting — and says it goes to the journal you
// pair next.
data class PhoneRemoval(val target: Any? = null, val enabled: Boolean = true)
val LocalPhoneRemoval = compositionLocalOf { PhoneRemoval() }

val FORGET_JOURNAL_BODY get() = phoneText("android.shelf.nothing.more.from.device.goes")

// ⛔ Deliberately does NOT enumerate the events. Four review rounds each found a different
// writer missing from the list — the widget's own switch, a sync that threw before its emit
// point — because an enumeration is a completeness claim and this log's writers are not a
// closed set. What the owner needs here is that an empty log is normal and what it is for.
internal val EVENT_LOG_EMPTY get() = phoneText("android.shelf.nothing.yet.fills.as.app")

@Composable
fun PhoneEventLogPane(
    loadEventLog: suspend () -> String = { "" },
    modifier: Modifier = Modifier,
) {
    var loaded by remember(loadEventLog) { mutableStateOf<String?>(null) }
    LaunchedEffect(loadEventLog) {
        loaded = try {
            loadEventLog()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Throwable) {
            phoneText("android.phone.event.log.couldn.t.be")
        }
    }
    val text = when (val content = loaded) {
        null -> ""
        else -> content.ifBlank { EVENT_LOG_EMPTY }
    }
    PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.EventLog) }) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        SelectionContainer {
            Text(
                text = text,
                style = androidx.compose.material3.MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
            )
        }
    }
}

sealed interface PhoneJournalNotificationRow {
    data object On : PhoneJournalNotificationRow
    data object NeedsDeliveryApp : PhoneJournalNotificationRow
    data object ChooseDeliveryApp : PhoneJournalNotificationRow
    data object InsecureAddress : PhoneJournalNotificationRow
    data class DeliveryAppStopped(val appName: String) : PhoneJournalNotificationRow
}

internal const val JOURNAL_NTFY_URL = "https://f-droid.org/packages/io.heckel.ntfy/"

data class PhoneNoticeDoor(
    val stateId: String? = null,
    val openIsItem: Boolean = false,
    val historySupported: Boolean = false,
    val probeKey: String = "",
    val onEarlier: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onOpened: () -> Unit = {},
    val controlsAvailable: Boolean = true,
)

val LocalPhoneNoticeDoor = staticCompositionLocalOf { PhoneNoticeDoor() }

@Composable
private fun NoticeSentence(text: String, tag: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ShellMetrics.surfacePadding, vertical = 8.dp)
            .testTag(tag),
    )
}

/** `settings › notifications`: history first, then alerts on this phone or tablet. */
@Composable
fun PhoneNotificationsPane(
    appNotificationsAllowed: Boolean,
    journalChannelBlocked: Boolean,
    paired: Boolean,
    tablet: Boolean,
    testSent: Boolean = false,
    testFailed: Boolean = false,
    onOpenSettings: () -> Unit,
    onSendTest: () -> Unit,
    onPair: () -> Unit = {},
    onConnectionDetails: () -> Unit = {},
    onGetNtfy: ((String) -> Unit)? = null,
    journalNotificationRow: PhoneJournalNotificationRow? = null,
    onChooseJournalDeliveryApp: () -> Unit = {},
    journalPushOn: Boolean = false,
    onJournalPushChange: (Boolean) -> Unit = {},
    journalDeliveredBy: String? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val openNtfy = onGetNtfy ?: { url -> context.openUrl(url) }
    val door = LocalPhoneNoticeDoor.current
    if (!door.controlsAvailable) {
        PhonePaneScaffold(modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.Notifications) }) {
            PaneCard {
                PaneNavRow(
                    label = phoneText("android.phone.notice.perm.cta"),
                    onClick = onOpenSettings,
                    modifier = Modifier.testTag("notificationsOpenSettings"),
                )
            }
        }
        return
    }
    LaunchedEffect(paired, door.probeKey) {
        if (paired) door.onOpened()
    }
    val note = noticeTestNoteShown(testSent, testFailed)
    PhonePaneScaffold(
        modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.Notifications) },
    ) {
        PaneSectionTitle(
            phoneText("android.phone.notice.history.section"),
            Modifier.testTag("notificationsHistorySection"),
        )
        PaneCard {
            if (!paired) {
                NoticeSentence(phoneText("android.phone.notice.history.unpaired"), "notice-unpaired")
                PaneRowDivider()
                PaneNavRow(
                    label = phoneText("android.phone.notice.history.pair"),
                    onClick = onPair,
                    modifier = Modifier.testTag("notificationsPair"),
                )
            } else {
                when (door.stateId) {
                    NOTICE_STATE_OFFLINE -> {
                        NoticeSentence(phoneText("android.phone.notice.history.offline"), NOTICE_STATE_OFFLINE)
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.phone.notice.history.connection"),
                            onClick = onConnectionDetails,
                            modifier = Modifier.testTag("notificationsConnection"),
                        )
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.migration.try.again"),
                            onClick = door.onRetry,
                            modifier = Modifier.testTag("notificationsNoticeRetry"),
                        )
                    }
                    NOTICE_STATE_LOCKED -> {
                        NoticeSentence(phoneText("android.phone.notice.history.locked"), NOTICE_STATE_LOCKED)
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.phone.notice.history.open"),
                            onClick = door.onRetry,
                            modifier = Modifier.testTag("notificationsHistory"),
                        )
                    }
                    NOTICE_STATE_UNSUPPORTED -> {
                        NoticeSentence(phoneText("android.phone.notice.history.older"), NOTICE_STATE_UNSUPPORTED)
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.phone.notice.history.open"),
                            onClick = door.onRetry,
                            modifier = Modifier.testTag("notificationsHistory"),
                        )
                    }
                    NOTICE_STATE_NOT_READY -> {
                        val failed = if (door.openIsItem) {
                            "android.phone.notice.history.item"
                        } else {
                            "android.phone.notice.history.failed"
                        }
                        NoticeSentence(phoneText(failed), NOTICE_STATE_NOT_READY)
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.migration.try.again"),
                            onClick = door.onRetry,
                            modifier = Modifier.testTag("notificationsNoticeRetry"),
                        )
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.phone.notice.history.open"),
                            onClick = door.onRetry,
                            modifier = Modifier.testTag("notificationsHistory"),
                        )
                    }
                    else -> {
                        PaneNavRow(
                            label = phoneText("android.phone.notice.history.open"),
                            onClick = door.onEarlier,
                            modifier = Modifier.testTag("notificationsHistory"),
                        )
                    }
                }
            }
        }
        PaneSectionTitle(
            phoneText(if (tablet) "android.phone.notice.local.tablet" else "android.phone.notice.local.phone"),
            Modifier.testTag("notificationsLocalSection"),
        )
        PaneCard {
            if (!LocalJournalConfirmed.current && !journalPushOn) {
                PhoneJournalPrerequisite()
            } else PaneSwitchRow(
                label = phoneText("android.phone.notice.local.toggle"),
                subLine = if (noticeToggleShowsSupportCopy(paired, door.historySupported)) {
                    if (journalPushOn) {
                        phoneText(if (tablet) "android.phone.notice.local.on.tablet" else "android.phone.notice.local.on.phone")
                    } else {
                        phoneText("android.phone.notice.local.off")
                    }
                } else {
                    null
                },
                checked = journalPushOn,
                onCheckedChange = onJournalPushChange,
                switchModifier = Modifier.testTag("notificationsJournalSwitch"),
            )
            when (noticeSettingsLine(appNotificationsAllowed, journalChannelBlocked)) {
                NoticeSettingsLine.Denied -> {
                    PaneRowDivider()
                    NoticeSentence(phoneText("android.phone.notice.perm.denied"), "notice-perm-denied")
                    PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.phone.notice.perm.cta"),
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag("notificationsOpenSettings"),
                    )
                }
                NoticeSettingsLine.ChannelBlocked -> {
                    PaneRowDivider()
                    NoticeSentence(phoneText("android.phone.notice.channel.blocked"), "notice-channel-blocked")
                    PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.phone.notice.perm.cta"),
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag("notificationsOpenSettings"),
                    )
                }
                NoticeSettingsLine.Hidden -> Unit
            }
            if (journalPushOn) {
                if (journalDeliveredBy != null) {
                    PaneRowDivider()
                    PaneNavRow(
                        label = phoneText("android.phone.notice.up.ready", "delivery_app" to journalDeliveredBy),
                        onClick = onChooseJournalDeliveryApp,
                        modifier = Modifier.testTag("notificationsDeliveredBy"),
                    )
                }
                when (journalNotificationRow) {
                    PhoneJournalNotificationRow.NeedsDeliveryApp -> {
                        PaneRowDivider()
                        NoticeSentence(
                            phoneText(if (tablet) "android.phone.notice.up.missing.tablet" else "android.phone.notice.up.missing.phone"),
                            "notice-up-missing",
                        )
                        PaneRowDivider()
                        PaneExternalRow(
                            label = phoneText("android.shelf.get.ntfy"),
                            onClick = { openNtfy(JOURNAL_NTFY_URL) },
                            modifier = Modifier.testTag("notificationsGetNtfy"),
                        )
                    }
                    PhoneJournalNotificationRow.ChooseDeliveryApp -> {
                        PaneRowDivider()
                        PaneNavRow(
                            label = phoneText("android.phone.notice.up.choose"),
                            onClick = onChooseJournalDeliveryApp,
                            modifier = Modifier.testTag("notificationsChooseApp"),
                        )
                    }
                    PhoneJournalNotificationRow.InsecureAddress -> {
                        PaneRowDivider()
                        NoticeSentence(phoneText("android.phone.notice.up.insecure"), "notice-up-insecure")
                    }
                    is PhoneJournalNotificationRow.DeliveryAppStopped -> {
                        PaneRowDivider()
                        NoticeSentence(
                            phoneText("android.phone.notice.up.stopped", "delivery_app" to journalNotificationRow.appName),
                            "notice-up-stopped",
                        )
                    }
                    PhoneJournalNotificationRow.On, null -> Unit
                }
            }
            if (noticeTestControlVisible(
                    journalPushOn = journalPushOn,
                    appNotificationsAllowed = appNotificationsAllowed,
                    journalChannelMuted = journalChannelBlocked,
                    rowIsOn = journalNotificationRow == PhoneJournalNotificationRow.On,
                )
            ) {
                PaneRowDivider()
                PaneNavRow(
                    label = phoneText("android.shelf.send.test.notification"),
                    onClick = onSendTest,
                    modifier = Modifier.testTag("notificationsSendTest"),
                )
            }
        }
        if (note.failed) {
            PaneNote(phoneText("android.phone.notice.test.failed"))
        } else if (note.sent) {
            PaneNote(phoneText(if (tablet) "android.phone.notice.test.sent.tablet" else "android.phone.notice.test.sent.phone"))
        }
        PaneNote(phoneText("android.shelf.when.there.s.something.worth"))
        PaneNote(phoneText("android.push.short.heads.up.never.content"))
    }
}

/**
 * `settings › help` (§ 4): get help, report a problem, and the support address.
 */
@Composable
fun PhoneHelpPane(
    reading: app.solstone.core.pl.JournalVersionReading?,
    status: PhoneDefaultDetailStatus,
    modifier: Modifier = Modifier,
    aboutBlock: String? = null,
) {
    val context = LocalContext.current
    val reportFacts = remember(context) { readAndroidAboutFacts(context) }
    val reportAbout = aboutBlock ?: rememberPhoneAboutBlock(reportFacts, reading)
    PhonePaneScaffold(
        modifier.semantics { paneTitle = spokenPaneTitle(PhoneRoute.Help) },
    ) {
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        PaneCard {
            PaneExternalRow(
                label = phoneText("android.shelf.get.help"),
                subLine = phoneText("android.shelf.support.solstone.app"),
                onClick = { context.openUrl(SUPPORT_SITE_URL) },
                modifier = Modifier.testTag("helpSupportSite"),
            )
            PaneRowDivider()
            PaneExternalRow(
                label = phoneText("android.shelf.report.problem"),
                subLine = phoneText("android.shelf.review.send.support.site"),
                onClick = {
                    val facts = reportFacts
                    context.openUrl(
                        supportReportUrl(
                            version = facts.versionName,
                            build = facts.build,
                            osVersion = facts.osVersion,
                            state = supportState(status),
                            about = reportAbout,
                        ),
                    )
                },
                modifier = Modifier.testTag("helpReportProblem"),
            )
            PaneRowDivider()
            PaneExternalRow(
                label = phoneText("android.shelf.email.support"),
                subLine = SUPPORT_EMAIL,
                onClick = { context.openMail(SUPPORT_EMAIL) },
                modifier = Modifier.testTag("helpSupportEmail"),
            )
        }
    }
}

private fun deviceName(): String {
    val manufacturer = Build.MANUFACTURER.orEmpty().trim()
    val model = Build.MODEL.orEmpty().trim()
    return when {
        model.isEmpty() -> manufacturer
        manufacturer.isEmpty() -> model
        model.startsWith(manufacturer, ignoreCase = true) -> model
        else -> phoneText("android.shelf.manufacturer.model" , "manufacturer" to (manufacturer), "model" to (model))
    }
}

private fun Context.openUrl(url: String) {
    startActivitySafely(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
}

private fun Context.openMail(address: String) {
    startActivitySafely(Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$address")))
}

private fun Context.openAppSettings() {
    startActivitySafely(
        Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.fromParts("package", packageName, null),
        ),
    )
}

/**
 * ⚠ A missing handler is not a crash. Every route out of this app goes through an
 * implicit intent, and a device with no browser or no mail client resolves none of
 * them; the app declines quietly rather than taking the owner down with it.
 */
private fun Context.startActivitySafely(intent: Intent) {
    try {
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // Nothing on this device can open it. Staying put is the honest outcome.
    }
}
