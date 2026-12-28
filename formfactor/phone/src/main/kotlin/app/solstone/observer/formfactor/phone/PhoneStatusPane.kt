// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.push.noticeDeviceIsTablet
import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import app.solstone.observer.harness.SourceStatus

/**
 * The status pane — a card anchored to the status pill, expanding **downward**.
 *
 * ⚠ **It was a `Popup` aligned `BottomCenter` against the pill's own bounds**, which in
 * Compose aligns the popup's bottom edge to the anchor's bottom edge — so a pane taller
 * than the pill grew *upward*, off the top of the screen, covering the app bar and the
 * pill that opened it. Drawn on `colorScheme.surface`, which on this theme is the same
 * cream as the ground, the result was unstyled text floating over the deck with no
 * visible container at all. § 2.3 is specific about the shape this takes on Android:
 * *"a pill-anchored popup expanding downward"*, and a surface entering from the top
 * edge reads as a notification.
 *
 * ⛔ The direction assignment is not a platform's to re-map (§ 2.3), which is why this
 * is a positioner rather than a different presentation.
 */
@Composable
fun PhoneStatusPane(
    model: PhoneStatusModel,
    waiting: List<SourceStatus>,
    onDismiss: () -> Unit,
    onOpenSource: (String) -> Unit,
    onConfirmMark: () -> Unit,
    modifier: Modifier = Modifier,
    onConnectJournal: () -> Unit = {},
    journalFacts: PhoneJournalFacts = PhoneJournalFacts(),
    onOpenTechnicalDetails: () -> Unit = {},
    onOpenImport: (() -> Unit)? = null,
    onOpenUnknownJournal: (String?) -> Unit = {},
    onPairAgain: () -> Unit = {},
    onCreateJournal: (() -> Unit)? = null,
) {
    val density = LocalDensity.current
    val gapPx = with(density) { 8.dp.roundToPx() }
    val marginPx = with(density) { ShellMetrics.screenMargin.roundToPx() }
    // 🔴 The pane spans the content width rather than taking a fixed 340dp maximum.
    //
    // At 340dp, trailing-aligned on a 411dp phone, the pane stopped 39dp short of the leading
    // margin — and home's greeting (`PhoneGreetingSlot`, a start-aligned `fillMaxWidth` heading)
    // sits directly behind it. So one glyph of `good evening` stayed visible past the pane's left
    // edge: not a card floating over content, which is what the shadow says, but a `g` orphaned
    // beside it, which reads as a clipping defect. ⛔ The fix is not a scrim — § 3.3's
    // `scrim: none needed` stands, and a status-bar protection here would stack with the app
    // bar's own. Nothing behind the pane can peek once the pane reaches both margins.
    val windowWidth = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val paneWidth = (windowWidth - ShellMetrics.screenMargin * 2)
        .coerceIn(ShellMetrics.statusPaneMinWidth, ShellMetrics.statusPaneMaxWidth)
    Popup(
        popupPositionProvider = remember(gapPx, marginPx) {
            AnchoredBelowPositionProvider(gapPx = gapPx, screenMarginPx = marginPx)
        },
        onDismissRequest = onDismiss,
        properties = PopupProperties(
            focusable = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = true,
        ),
    ) {
        Surface(
            modifier = modifier
                .width(paneWidth)
                .testTag("statusPane")
                .semantics { paneTitle = spokenPaneTitle(PhonePane.STATUS) },
            shape = ShellMetrics.cardShape,
            color = shellSurface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            // A popup floats over content, so it needs a shadow to separate from the
            // ground rather than a hairline alone.
            shadowElevation = 8.dp,
        ) {
            // The popup is its own window, and the platform clips that window to the
            // screen instead of scrolling it. The full source list is taller than the
            // room under the status pill on compact phones and at large text, so cap
            // the column and scroll inside it to keep journal facts and technical
            // details reachable.
            Column(
                Modifier
                    .heightIn(max = statusPaneMaxHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(ShellMetrics.surfacePadding)
                    .fillMaxWidth(),
            ) {
                headingText(PhonePane.STATUS)?.let { heading ->
                    Text(
                        text = heading,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .semantics { heading() }
                            .testTag("statusPaneHeading"),
                    )
                    Spacer(Modifier.height(ShellMetrics.sectionSpacing))
                }
                if (model.paired) {
                    PhonePairedStatusContent(
                        model = model,
                        waiting = waiting,
                        onOpenSource = onOpenSource,
                        onConfirmMark = onConfirmMark,
                        journalFacts = journalFacts,
                        onOpenTechnicalDetails = onOpenTechnicalDetails,
                        onOpenImport = onOpenImport,
                        onOpenUnknownJournal = onOpenUnknownJournal,
                        onPairAgain = onPairAgain,
                        onDismiss = onDismiss,
                    )
                } else {
                    PhoneUnpairedStatusContent(
                        model = model,
                        waiting = waiting,
                        onOpenSource = onOpenSource,
                        onConnectJournal = onConnectJournal,
                        onOpenImport = onOpenImport,
                        onCreateJournal = onCreateJournal,
                        onDismiss = onDismiss,
                    )
                }
            }
        }
    }
}

@Composable
internal fun PhoneUnpairedStatusContent(
    model: PhoneStatusModel,
    waiting: List<SourceStatus>,
    onOpenSource: (String) -> Unit,
    onConnectJournal: () -> Unit,
    onOpenImport: (() -> Unit)? = null,
    onCreateJournal: (() -> Unit)? = null,
    onDismiss: () -> Unit = {},
) {
    val count = model.waitingCount
    val unreadable = model.unreadableSwitches
    if (unreadable != null) {
        SwitchesUnreadableBlock(
            failure = unreadable,
            showLeadHeading = true,
        )
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        if (count != null && count > 0) {
            PaneLead(waitingLabel(count))
        }
    } else {
        PaneLead(if (count != null && count > 0) waitingLabel(count) else phoneText("android.setup.local.device"))
    }
    if (onCreateJournal != null) {
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        androidx.compose.material3.Button(
            onClick = onCreateJournal,
            colors = solstonePrimaryButtonColors(),
            modifier = Modifier
                .widthIn(max = ShellMetrics.journalActionMaxWidth)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .testTag("statusPaneCreate"),
        ) {
            Text(phoneText("android.setup.local.create"))
        }
    }
    Spacer(Modifier.height(4.dp))
    TextButton(
        onClick = onConnectJournal,
        colors = solstoneWarmTextButtonColors(),
        modifier = Modifier
            .widthIn(max = ShellMetrics.journalActionMaxWidth)
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .testTag("statusPaneConnect"),
    ) {
        Text(phoneText("android.setup.local.have"))
    }
    PhoneStatusWaitingRows(waiting, onOpenSource, onOpenImport, onDismiss)
    PhoneIntakeStatusRows(onOpenSource, onOpenImport, paired = false)
}

/** Status filling a page beside Home, not the popup: everything on it starts on the page's one left edge. */
internal val LocalStatusFillsPage = compositionLocalOf { false }

/** Moves a plain text button left by its own padding, so its words start on the page's edge. */
@Composable
internal fun Modifier.startsOnPageEdge(): Modifier = if (LocalStatusFillsPage.current) {
    offset(x = -ButtonDefaults.TextButtonContentPadding.calculateStartPadding(LocalLayoutDirection.current))
} else this

@Composable
internal fun PhonePairedStatusContent(
    model: PhoneStatusModel,
    waiting: List<SourceStatus>,
    onOpenSource: (String) -> Unit,
    onConfirmMark: () -> Unit,
    journalFacts: PhoneJournalFacts = PhoneJournalFacts(),
    onOpenTechnicalDetails: () -> Unit = {},
    onOpenImport: (() -> Unit)? = null,
    onOpenUnknownJournal: (String?) -> Unit = {},
    onPairAgain: () -> Unit = {},
    onDismiss: () -> Unit = {},
) {
    // Unreadable switches first if present, then count/summary, waiting, intake rows, journal facts.
    model.unreadableSwitches?.let { unreadable ->
        SwitchesUnreadableBlock(
            failure = unreadable,
            showLeadHeading = true,
        )
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
    }
    PhonePairedStatusSummary(model, onConfirmMark, onPairAgain)
    PhoneStatusWaitingRows(waiting, onOpenSource, onOpenImport, onDismiss)
    PhoneIntakeStatusRows(onOpenSource, onOpenImport)
    Spacer(Modifier.height(ShellMetrics.sectionSpacing))
    val inset = if (LocalStatusFillsPage.current) 0.dp else ShellMetrics.surfacePadding
    val tablet = noticeDeviceIsTablet(LocalConfiguration.current.smallestScreenWidthDp)
    PaneFactRow(label = phoneText("android.status.journal.version"), value = journalFacts.version, inset = inset)
    PaneFactRow(label = phoneText(statusConnectionLabelKey(tablet)), value = journalFacts.location, inset = inset)
    PhoneUnknownJournalRows(model.unknownJournals, onOpenUnknownJournal, inset)
    TextButton(
        onClick = onOpenTechnicalDetails,
        modifier = Modifier.startsOnPageEdge().testTag("statusTechnicalDetails"),
    ) {
        Text(phoneText("android.migration.technical.details"))
    }
}

internal fun statusConnectionLabelKey(tablet: Boolean): String =
    if (tablet) "android.status.how.tablet.connects" else "android.status.how.phone.connects"

@Composable
private fun PhonePairedStatusSummary(
    model: PhoneStatusModel,
    onConfirmMark: () -> Unit,
    onPairAgain: () -> Unit,
) {
    val imports = LocalPhoneImport.current.state
    val catalogReviews = LocalPhoneSourcesCatalog.current.state.stagedReviews
    val mergedReviewCount = mergedStagedReviews(imports, catalogReviews).size
    val copy = statusPaneCopy(
        model = model,
        nowEpochMs = LocalPhoneStatusNow.current.nowEpochMs(),
        zone = java.time.ZoneId.systemDefault(),
        importsNeedYou = imports.hasNeedsAttention || imports.recent.needsOwner,
        importsReadyToReview = mergedReviewCount,
        importsHeldForJournal = imports.recent.heldForJournal,
    ) ?: return
    if (copy.count) PaneCount(model.pendingCount)
    if (copy.pulsingSyncLine) {
        val pulseAlpha = statusPulseAlpha()
        val orange = MaterialTheme.colorScheme.primaryContainer
        if (copy.lead != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .testTag("statusPaneSyncPulse")
                        .size(12.dp)
                        .alpha(pulseAlpha),
                ) {
                    PhoneTileDot(mark = TileDotMark.DISC, color = orange)
                }
                Spacer(Modifier.width(7.dp))
                PaneLead(copy.lead)
            }
            copy.lines.forEach { PaneSubLine(it) }
        } else {
            copy.lines.forEachIndexed { index, line ->
                if (index == 0) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier
                                .testTag("statusPaneSyncPulse")
                                .size(12.dp)
                                .alpha(pulseAlpha),
                        ) {
                            PhoneTileDot(mark = TileDotMark.DISC, color = orange)
                        }
                        Spacer(Modifier.width(7.dp))
                        PaneSubLine(line)
                    }
                } else {
                    PaneSubLine(line)
                }
            }
        }
    } else {
        copy.lead?.let { PaneLead(it) }
        copy.lines.forEach { PaneSubLine(it) }
    }
    if (copy.confirm) {
        TextButton(
            onClick = onConfirmMark,
            modifier = Modifier.startsOnPageEdge().testTag("statusConfirmMark"),
        ) {
            Text(phoneText("android.status.confirm.mark"))
        }
    }
    if (copy.finishPairing) {
        // The same step as confirming: both reopen the pairing where it stopped.
        TextButton(
            onClick = onConfirmMark,
            modifier = Modifier.startsOnPageEdge().testTag("statusFinishPairing"),
        ) {
            Text(phoneText("android.migration.try.again"))
        }
    }
    if (copy.pairAgain) {
        TextButton(
            onClick = onPairAgain,
            modifier = Modifier.startsOnPageEdge().testTag("statusPairAgain"),
        ) {
            Text(PAIR_AGAIN)
        }
    }
}

@Composable
private fun PhoneStatusWaitingRows(
    waiting: List<SourceStatus>,
    onOpenSource: (String) -> Unit,
    onOpenImport: (() -> Unit)? = null,
    onDismiss: () -> Unit = {},
) {
    val glow = LocalPhoneGlow.current
    val imports = LocalPhoneImport.current.state
    val catalogReviews = LocalPhoneSourcesCatalog.current.state.stagedReviews
    val mergedReviewCount = mergedStagedReviews(imports, catalogReviews).size
    val hasImportWaiting = imports.rows.isNotEmpty() || mergedReviewCount > 0 || imports.interrupted
    if (waiting.isEmpty() && !hasImportWaiting) return
    Spacer(Modifier.height(ShellMetrics.sectionSpacing))
    // Imports waiting on this device or staged in the journal get one row opening the import pane.
    if (hasImportWaiting) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .then(if (onOpenImport != null) Modifier.clickable { onOpenImport() } else Modifier)
                .testTag("waitingRow-import"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(Modifier.weight(1f)) {
                Text(text = phoneText("android.setup.import"), style = MaterialTheme.typography.bodyLarge)
                val importSubLine = when {
                    imports.hasNeedsAttention -> phoneText("android.status.imports.need")
                    mergedReviewCount > 0 -> phoneText(
                        "android.status.ready.to.review.pill",
                        "count" to mergedReviewCount,
                    )
                    else -> recentText(imports.recent)
                }
                Text(text = importSubLine, style = MaterialTheme.typography.bodySmall, color = shellSecondaryInk)
            }
            // A chevron only where the row really opens the import pane.
            if (onOpenImport != null) {
                Icon(
                    painter = painterResource(R.drawable.phone_chevron_right),
                    contentDescription = null,
                    tint = shellSecondaryInk,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
    // § 2.2: per-source breakdowns live one level down, here. Every
    // waiting row opens that source, so status is a way in.
    waiting.forEach { status ->
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable {
                    if (status.sourceId == "glow") {
                        onDismiss()
                        glow?.settings?.invoke()
                    } else {
                        onOpenSource(status.sourceId)
                    }
                }
                .testTag("waitingRow-${status.sourceId}"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(sourceGlyph(status.sourceId)),
                    contentDescription = null,
                    tint = shellSecondaryInk,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = sourceLabel(status.sourceId),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            Icon(
                painter = painterResource(R.drawable.phone_chevron_right),
                contentDescription = null,
                tint = shellSecondaryInk,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

@Composable
private fun PaneLead(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun PaneCount(count: Int) {
    Text(
        text = count.toString(),
        style = MaterialTheme.typography.headlineSmall.merge(
            TextStyle(fontFeatureSettings = "tnum"),
        ),
        color = MaterialTheme.colorScheme.onSurface,
    )
}

@Composable
private fun PaneSubLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = shellSecondaryInk,
    )
}

/**
 * Places the pane just under its anchor, trailing-aligned, clamped inside the window.
 *
 * Compose's `Popup(alignment = …)` cannot express this: it aligns the popup *within*
 * the anchor's bounds, so any alignment that keeps the pane on screen also makes it
 * grow over the anchor. § 2.3 wants the pane to come from where its control is and
 * expand downward, which is a position, not an alignment.
 */
/** Keeps the popup inside the room under the status pill; rows scroll inside. */
private val statusPaneMaxHeight = 640.dp

private class AnchoredBelowPositionProvider(
    private val gapPx: Int,
    private val screenMarginPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val y = anchorBounds.bottom + gapPx
        val preferredX = if (layoutDirection == LayoutDirection.Ltr) {
            anchorBounds.right - popupContentSize.width
        } else {
            anchorBounds.left
        }
        val maxX = windowSize.width - popupContentSize.width - screenMarginPx
        val x = preferredX.coerceIn(screenMarginPx.coerceAtMost(maxX.coerceAtLeast(0)), maxX.coerceAtLeast(0))
        return IntOffset(x, y)
    }
}
