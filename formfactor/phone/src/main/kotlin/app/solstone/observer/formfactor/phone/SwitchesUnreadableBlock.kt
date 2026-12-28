// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.solstone.core.i18n.phoneText
import app.solstone.observer.harness.WishSaveOutcome
import app.solstone.observer.harness.WishStoreReadFailureKind
import app.solstone.observer.harness.WishStoreState

data class PhoneSwitchesRecoveryBinding(
    val onRetryRead: ((onDone: (Boolean) -> Unit) -> Unit)? = null,
    val onResetToAllOff: ((onDone: (WishSaveOutcome) -> Unit) -> Unit)? = null,
    val onGetHelp: ((detail: String) -> Unit)? = null,
    val onCopyDetail: ((detail: String) -> Boolean)? = null,
)

val LocalPhoneSwitchesRecovery = staticCompositionLocalOf { PhoneSwitchesRecoveryBinding() }

internal const val SWITCHES_UNREADABLE_BLOCK_TAG = "switchesUnreadableBlock"
internal const val SWITCHES_UNREADABLE_RETRY_TAG = "switchesUnreadableRetry"
internal const val SWITCHES_UNREADABLE_RESET_TAG = "switchesUnreadableReset"
internal const val SWITCHES_UNREADABLE_RESET_CONFIRM_TAG = "switchesUnreadableResetConfirm"
internal const val SWITCHES_UNREADABLE_RESET_ERROR_TAG = "switchesUnreadableResetError"
internal const val SWITCHES_UNREADABLE_GET_HELP_TAG = "switchesUnreadableGetHelp"
internal const val SWITCHES_UNREADABLE_TECH_TOGGLE_TAG = "switchesUnreadableTechnicalDetailsToggle"
internal const val SWITCHES_UNREADABLE_TECH_BODY_TAG = "switchesUnreadableTechnicalDetailsBody"
internal const val SWITCHES_UNREADABLE_COPY_TAG = "switchesUnreadableCopyDetail"

fun switchesUnreadableSupportState(detail: String): String {
    val clean = detail.trim()
    return if (clean.isEmpty()) {
        "can't read switches"
    } else {
        "can't read switches: $clean".take(500)
    }
}

/**
 * Shared diagnostic and recovery block surfaced on Status Pane, Source Detail, and passive source
 * panes whenever `source-wishes` exists on disk and cannot be read.
 *
 * Carries: plain explanation + step naming the controls below, honest recovery action(s) branched
 * by failure kind (`IO_ERROR` offers non-destructive `try again` + `start with switches off`;
 * `DAMAGED_CONTENT` offers `start with switches off` directly), `get help`, and a closed
 * `technical details` disclosure holding the sanitized error verbatim with an explicit copy button.
 */
@Composable
internal fun SwitchesUnreadableBlock(
    failure: WishStoreState.Unreadable,
    showLeadHeading: Boolean,
    modifier: Modifier = Modifier,
) {
    val recovery = LocalPhoneSwitchesRecovery.current
    var trying by remember { mutableStateOf(false) }
    var resetting by remember { mutableStateOf(false) }
    var confirmResetOpen by remember { mutableStateOf(false) }
    var resetFailedDetail by remember(failure) { mutableStateOf<String?>(null) }
    var detailsExpanded by rememberSaveable(failure.kind.name, failure.detail) { mutableStateOf(false) }
    var copied by remember(failure.detail, resetFailedDetail) { mutableStateOf(false) }

    val displayDetail = buildString {
        if (failure.detail.isNotBlank()) append(failure.detail)
        val writeErr = resetFailedDetail?.takeIf(String::isNotBlank)
        if (writeErr != null) {
            if (isNotEmpty()) append('\n')
            append(writeErr)
        }
    }

    if (confirmResetOpen) {
        AlertDialog(
            onDismissRequest = { if (!resetting) confirmResetOpen = false },
            title = { Text(phoneText("android.switches.unreadable.reset.title")) },
            text = {
                Text(
                    text = phoneText("android.switches.unreadable.reset.body"),
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !resetting,
                    onClick = {
                        confirmResetOpen = false
                        val reset = recovery.onResetToAllOff ?: return@TextButton
                        resetting = true
                        resetFailedDetail = null
                        reset { outcome ->
                            resetting = false
                            when (outcome) {
                                WishSaveOutcome.Committed -> Unit
                                is WishSaveOutcome.OriginalIntact ->
                                    resetFailedDetail = outcome.detail.orEmpty()
                                is WishSaveOutcome.Uncertain ->
                                    resetFailedDetail = outcome.detail.orEmpty()
                            }
                        }
                    },
                    modifier = Modifier.testTag(SWITCHES_UNREADABLE_RESET_CONFIRM_TAG),
                ) {
                    Text(phoneText("android.switches.unreadable.reset"))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !resetting,
                    onClick = { confirmResetOpen = false },
                ) {
                    Text(phoneText("android.phone.cancel"))
                }
            },
        )
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag(SWITCHES_UNREADABLE_BLOCK_TAG),
    ) {
        if (showLeadHeading) {
            Text(
                text = phoneText("android.switches.unreadable.lead"),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.error,
            )
            Spacer(Modifier.height(6.dp))
        }
        val bodyKey = when (failure.kind) {
            WishStoreReadFailureKind.IO_ERROR -> "android.switches.unreadable.io.body"
            WishStoreReadFailureKind.DAMAGED_CONTENT -> "android.switches.unreadable.damaged.body"
        }
        Text(
            text = phoneText(bodyKey),
            style = MaterialTheme.typography.bodyMedium,
            color = shellSecondaryInk,
        )
        Spacer(Modifier.height(ShellMetrics.sectionSpacing))
        if (failure.kind == WishStoreReadFailureKind.IO_ERROR) {
            Button(
                enabled = !trying && !resetting && recovery.onRetryRead != null,
                onClick = {
                    val retry = recovery.onRetryRead ?: return@Button
                    trying = true
                    resetFailedDetail = null
                    retry { trying = false }
                },
                shape = ShellMetrics.wrappingButtonShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag(SWITCHES_UNREADABLE_RETRY_TAG),
            ) {
                Text(
                    phoneText(
                        if (trying) "android.switches.unreadable.trying"
                        else "android.migration.try.again",
                    ),
                )
            }
            Spacer(Modifier.height(8.dp))
            OutlinedButton(
                enabled = !trying && !resetting && recovery.onResetToAllOff != null,
                onClick = { confirmResetOpen = true },
                shape = ShellMetrics.wrappingButtonShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag(SWITCHES_UNREADABLE_RESET_TAG),
            ) {
                Text(phoneText("android.switches.unreadable.reset"))
            }
        } else {
            Button(
                enabled = !resetting && recovery.onResetToAllOff != null,
                onClick = { confirmResetOpen = true },
                shape = ShellMetrics.wrappingButtonShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag(SWITCHES_UNREADABLE_RESET_TAG),
            ) {
                Text(phoneText("android.switches.unreadable.reset"))
            }
        }
        if (resetFailedDetail != null) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = phoneText("android.switches.unreadable.reset.failed"),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag(SWITCHES_UNREADABLE_RESET_ERROR_TAG),
            )
        }
        if (recovery.onGetHelp != null) {
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = { recovery.onGetHelp.invoke(displayDetail) },
                modifier = Modifier
                    .startsOnPageEdge()
                    .heightIn(min = 48.dp)
                    .testTag(SWITCHES_UNREADABLE_GET_HELP_TAG),
            ) {
                Text(phoneText("android.shelf.get.help"))
            }
        }
        val foldStateDesc = phoneText(
            if (detailsExpanded) "android.deck.running.quietly.expanded"
            else "android.deck.running.quietly.collapsed",
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable { detailsExpanded = !detailsExpanded }
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    stateDescription = foldStateDesc
                }
                .testTag(SWITCHES_UNREADABLE_TECH_TOGGLE_TAG),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = phoneText("android.migration.technical.details"),
                style = MaterialTheme.typography.bodyMedium,
                color = shellSecondaryInk,
                modifier = Modifier.weight(1f),
            )
            Icon(
                painter = painterResource(
                    if (detailsExpanded) R.drawable.phone_chevron_down else R.drawable.phone_chevron_right,
                ),
                contentDescription = null,
                tint = shellSecondaryInk,
                modifier = Modifier.size(16.dp),
            )
        }
        if (detailsExpanded) {
            PaneCard(Modifier.testTag(SWITCHES_UNREADABLE_TECH_BODY_TAG)) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = ShellMetrics.surfacePadding, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (displayDetail.isNotEmpty()) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            SelectionContainer {
                                Text(
                                    text = displayDetail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                        if (recovery.onCopyDetail != null) {
                            TextButton(
                                onClick = { copied = recovery.onCopyDetail.invoke(displayDetail) },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag(SWITCHES_UNREADABLE_COPY_TAG),
                            ) {
                                Text(
                                    phoneText(
                                        if (copied) "android.about.copied" else "android.about.copy",
                                    ),
                                )
                            }
                        }
                    } else {
                        Text(
                            text = phoneText("android.switches.unreadable.no.detail"),
                            style = MaterialTheme.typography.bodySmall,
                            color = shellSecondaryInk,
                        )
                    }
                }
            }
        }
    }
}
