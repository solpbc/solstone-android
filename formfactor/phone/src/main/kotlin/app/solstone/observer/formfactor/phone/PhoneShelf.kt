// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText
import app.solstone.core.i18n.shouldShowEnglishPrivacyNotice

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

private val shelfWidth = 360.dp
private val shelfRowHorizontalPadding: Dp
    @Composable @ReadOnlyComposable
    get() = if (LocalTitleInBar.current) ShellMetrics.screenMargin else 24.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PhoneShelfSheet(
    drawerState: DrawerState,
    modifier: Modifier = Modifier,
    semanticsVisible: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    ModalDrawerSheet(
        drawerState = drawerState,
        // The shelf is the app's own drawer and it opens onto the app's own ground.
        // It was taking Material's default sheet colour, which is the grey the whole
        // shell is not — the same "opening anything from home steps out of the
        // product" defect the iOS pass found across five panes.
        drawerContainerColor = MaterialTheme.colorScheme.background,
        drawerContentColor = MaterialTheme.colorScheme.onBackground,
        modifier = modifier
            .width(shelfWidth)
            .then(
                if (semanticsVisible) {
                    Modifier.testTag("phoneShelfSheet")
                } else {
                    Modifier.clearAndSetSemantics { }.testTag("phoneShelfSheet")
                },
            ),
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PhoneShelfContent(
    shelfOpen: Boolean,
    onNavigate: (PhoneRoute) -> Unit,
    version: String,
    firstRowFocusRequester: FocusRequester,
    onOpenPrivacy: () -> Unit = {},
) {
    val onOpenLicences = { onNavigate(PhoneRoute.Licences) }
    var previousShelfOpen by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(shelfOpen) {
        val previous = previousShelfOpen
        previousShelfOpen = shelfOpen
        if (previous == false && shelfOpen) {
            firstRowFocusRequester.requestFocus()
        }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { paneTitle = spokenPaneTitle(PhonePane.SHELF) },
    ) {
        if (!LocalTitleInBar.current) {
            Spacer(Modifier.height(20.dp))
            Text(
                text = headingText(PhonePane.SHELF).orEmpty(),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier
                    .padding(horizontal = shelfRowHorizontalPadding)
                    .semantics { heading() }
                    .testTag("shelfHeading"),
            )
            Spacer(Modifier.height(12.dp))
        }
        PhoneShelfRow(
            text = phoneText("android.source.journal"),
            rowTag = "shelfRow-yourJournal",
            textTag = "shelfRowText-yourJournal",
            onClick = { onNavigate(PhoneRoute.YourJournal) },
            modifier = Modifier.focusRequester(firstRowFocusRequester),
        )
        LocalPhoneGlow.current?.let { glow ->
            PhoneShelfRow(
                text = phoneText("android.glow.settings.title"),
                rowTag = "shelfRow-glow",
                textTag = "shelfRowText-glow",
                onClick = glow.settings,
            )
        }
        PhoneShelfRow(
            text = phoneText("android.source.device"),
            rowTag = "shelfRow-thisDevice",
            textTag = "shelfRowText-thisDevice",
            onClick = { onNavigate(PhoneRoute.ThisDevice) },
        )
        PhoneShelfRow(
            text = phoneText("android.phone.notifications"),
            rowTag = "shelfRow-notifications",
            textTag = "shelfRowText-notifications",
            onClick = { onNavigate(PhoneRoute.Notifications) },
        )
        PhoneShelfRow(
            text = phoneText("android.phone.help"),
            rowTag = "shelfRow-help",
            textTag = "shelfRowText-help",
            onClick = { onNavigate(PhoneRoute.Help) },
        )
        PhoneShelfRow(
            text = phoneText("android.source.about.solstone"),
            rowTag = "shelfRow-aboutSolstone",
            textTag = "shelfRowText-aboutSolstone",
            onClick = { onNavigate(PhoneRoute.AboutSolstone) },
            showDivider = false,
        )
        Spacer(Modifier.height(ShellMetrics.sectionGap))
        // The footer. It was three left-flush `Text`s at x=0, outside the rows' own
        // inset, so it read as unrelated debris below the list rather than as the
        // shelf's own footer.
        //
        // 🔴 **`terms` is gone and the other two are now real controls.** § 4 prescribed
        // `privacy · terms · version`, and CLO's read (2026-09-03) is that the app owes
        // no terms-of-service document at all: it is free, has no account and no service
        // relationship, and the AGPL's own §§ 15-16 already carry the warranty and
        // liability disclaimers a client-app EULA exists for — while AGPL § 7/§ 10 make
        // adding further terms on top either near-empty or strikeable. So there is no
        // gap behind the word; `solpbc.org/terms` 404s because nothing is owed there.
        //
        // ⚠ **And § 2.4 was the wrong authority for removing it.** These were inert
        // `Text` nodes, so `terms` was never a control that failed. The real defect is
        // notice quality: in footer position a reader takes these words for links, so an
        // inert word naming a document we do not have is a misleading label — and the
        // *more* serious half was that `privacy` was equally inert, when a reachable
        // privacy link is the one thing app stores actually require.
        // Under large text the version goes on a line of its own rather than breaking apart.
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = shelfRowHorizontalPadding),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            FooterLink(
                text = phoneText("android.shelf.privacy"),
                tag = "shelfPrivacy",
                onClick = onOpenPrivacy,
            )
            Text("·", style = MaterialTheme.typography.bodySmall, color = shellSecondaryInk, modifier = Modifier.align(Alignment.CenterVertically))
            FooterLink(
                text = phoneText("android.source.licenses"),
                tag = "shelfLicenses",
                onClick = onOpenLicences,
            )
            Text("·", style = MaterialTheme.typography.bodySmall, color = shellSecondaryInk, modifier = Modifier.align(Alignment.CenterVertically))
            Text(
                text = version,
                style = MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
                modifier = Modifier.align(Alignment.CenterVertically).testTag("shelfVersion"),
            )
        }
        if (shouldShowEnglishPrivacyNotice()) {
            Text(
                text = phoneText("android.legal.english.notice.support"),
                style = MaterialTheme.typography.bodySmall,
                color = shellSecondaryInk,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = shelfRowHorizontalPadding)
                    .testTag("shelfPrivacyEnglishNotice"),
            )
        }
        Spacer(Modifier.height(20.dp))
    }
}

/**
 * A footer word that is actually a control.
 *
 * ⛔ It carries a 48dp touch height even though the text is small — a footer link an owner
 * cannot reliably hit is the same defect as one that goes nowhere.
 */
@Composable
private fun FooterLink(text: String, tag: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .semantics(mergeDescendants = true) { role = Role.Button }
            .clickable(onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * A shelf row.
 *
 * It had no height, no divider and no affordance — five `Text`s stacked with no gap,
 * which is why the open drawer read as a paragraph rather than as a list of doors. The
 * chevron is what says "this opens something"; § 4's own table is a list of panes.
 */
@Composable
private fun PhoneShelfRow(
    text: String,
    rowTag: String,
    textTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    showDivider: Boolean = true,
) {
    Column {
        Row(
            modifier = modifier
                .fillMaxWidth()
                .heightIn(min = ShellMetrics.rowMinHeight)
                .focusable()
                .semantics(mergeDescendants = true) { role = Role.Button }
                .clickable(onClick = onClick)
                .testTag(rowTag)
                .padding(horizontal = shelfRowHorizontalPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            WholeWordText(
                text = text,
                // The chevron takes its room first, and two lines keep clear of the dividers.
                modifier = Modifier.weight(1f).padding(end = 8.dp).padding(vertical = 8.dp).testTag(textTag),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onBackground,
            )
            Icon(
                painter = painterResource(R.drawable.phone_chevron_right),
                contentDescription = null,
                tint = shellSecondaryInk,
                modifier = Modifier.size(18.dp),
            )
        }
        if (showDivider) {
            HorizontalDivider(
                modifier = Modifier.padding(
                    start = shelfRowHorizontalPadding,
                    // On a page the line ends where the other pages' rows do.
                    end = if (LocalTitleInBar.current) shelfRowHorizontalPadding else 0.dp,
                ),
                thickness = ShellMetrics.hairline,
                color = shellHairline,
            )
        }
    }
}
