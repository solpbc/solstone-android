// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import app.solstone.core.i18n.phoneText
import app.solstone.core.identity.JournalMark
import app.solstone.core.identity.JournalMarkPresentation
import app.solstone.observer.formfactor.phone.JournalMarkCard
import app.solstone.observer.phone.PhoneApproval.Action
import app.solstone.observer.formfactor.phone.PhoneStatusModel
import app.solstone.platform.identity.file.KeyedSetup

internal fun PhoneStatusModel.waitingForApproval(): Boolean? = when {
    audioAwaitingCustody || hasContentPending || pendingCount > 0 -> true
    !recoveryCompleted || !connectivityKnown || !pendingCountKnown -> null
    else -> false
}

private fun approvalText(id: String) = phoneText("android.pairing.approval.$id")

internal fun fullMarkText(mark: JournalMark) = phoneText(
    "android.pairing.approval.full",
    "color1" to mark.icon1.colorName, "picture1" to mark.icon1.name, "angle1" to mark.icon1.rot.toString(),
    "color2" to mark.icon2.colorName, "picture2" to mark.icon2.name, "angle2" to mark.icon2.rot.toString(),
    "word1" to mark.words[0], "word2" to mark.words[1],
)

@Composable
private fun ApprovalButton(id: String, modifier: Modifier = Modifier, enabled: Boolean = true, click: () -> Unit) {
    OutlinedButton(
        onClick = click,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("approval-$id"),
    ) { Text(approvalText(id)) }
}

@Composable
internal fun ApprovalQuestion(mark: JournalMark, choose: (Action) -> Unit) {
    Text(approvalText("mark"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
    JournalMarkCard(JournalMarkPresentation.Identified(mark))
    Text(approvalText("details"), style = MaterialTheme.typography.titleSmall)
    SelectionContainer { Text(fullMarkText(mark), Modifier.testTag("approval-details")) }
    Text(approvalText("compare"))
    WaitingAtConfirmation()
    ApprovalButton("no") { choose(Action.No) }
    ApprovalButton("yes") { choose(Action.Yes) }
}

@Composable
internal fun PhoneApprovalSheet(
    panel: PhoneApproval.Panel,
    waiting: Boolean?,
    dismiss: () -> Unit,
    choose: (Action) -> Unit,
) {
    var abandoning by remember(panel) { mutableStateOf(false) }
    val leave = { if (abandoning) abandoning = false else dismiss() }
    Dialog(onDismissRequest = leave) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()).padding(20.dp).semantics {
                    paneTitle = phoneText("android.source.journal")
                    liveRegion = LiveRegionMode.Polite
                },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (panel.replacing) {
                    Text(approvalText("replace"), Modifier.testTag("approval-replace"))
                } else if (panel.admission != null) {
                    Text(approvalText("connected"), Modifier.testTag("approval-connected"))
                } else when (val view = panel.outcome) {
                    is KeyedSetup.Compare -> ApprovalQuestion(view.mark, choose)
                    is KeyedSetup.Pending -> PendingApproval(abandoning, waiting, { abandoning = it }, choose)
                    is KeyedSetup.Offline -> if (abandoning) {
                        val keep = remember { FocusRequester() }
                        Text(phoneText("android.shelf.forget.journal.n2"))
                        Text(app.solstone.observer.formfactor.phone.FORGET_JOURNAL_BODY)
                        ApprovalButton("keeppaired", Modifier.focusRequester(keep)) { abandoning = false }
                        OutlinedButton(onClick = { choose(Action.Forget) }, enabled = waiting != null, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(phoneText("android.shelf.forget"))
                        }
                        LaunchedEffect(keep) { keep.requestFocus() }
                    } else {
                        Text(approvalText("unknown"))
                        Text(approvalText("retained"))
                        ApprovalButton("retry") { choose(Action.Retry) }
                        OutlinedButton(onClick = { abandoning = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                            Text(phoneText("android.shelf.forget.journal"))
                        }
                    }
                    KeyedSetup.Revoked -> {
                        Text(approvalText("ended"), Modifier.testTag("approval-ended"))
                        Text(approvalText("endedbody"))
                        if (waiting == true) Text(approvalText("queue"), Modifier.testTag("approval-queue"))
                        ApprovalButton("again", enabled = waiting != null) { choose(Action.NewLink) }
                    }
                    KeyedSetup.Invalid, KeyedSetup.Mismatch, KeyedSetup.Interrupted -> {
                        Text(approvalText(when {
                            panel.insecure -> "insecure"
                            view === KeyedSetup.Mismatch -> "mismatch"
                            view === KeyedSetup.Interrupted -> "interrupted"
                            else -> "invalid"
                        }))
                        if (panel.intact) Text(approvalText("intact"))
                        ApprovalButton("link") { choose(Action.NewLink) }
                    }
                    KeyedSetup.ForgetPending -> {
                        Text(phoneText("android.shelf.couldn.t.forget.journal.try"))
                        ApprovalButton("retry") { choose(Action.Retry) }
                    }
                    KeyedSetup.Busy -> {
                        CircularProgressIndicator()
                        Text(approvalText("checking"))
                    }
                    else -> {
                        Text(approvalText(if (view === KeyedSetup.UnreadableMark) "unreadable" else "unknown"))
                        ApprovalButton("retry") { choose(Action.Retry) }
                    }
                }
                if (!abandoning) {
                    OutlinedButton(onClick = leave, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("approval-close")) {
                        Text(phoneText("android.journal.close"))
                    }
                }
            }
        }
    }
}

@Composable
internal fun PendingApproval(
    abandoning: Boolean,
    waiting: Boolean?,
    showWarning: (Boolean) -> Unit,
    choose: (Action) -> Unit,
) {
    if (abandoning) {
        val keep = remember { FocusRequester() }
        Text(approvalText("abandon"), style = MaterialTheme.typography.titleLarge)
        if (waiting == true) Text(approvalText("queue"), Modifier.testTag("approval-queue"))
        Text(approvalText("abandonbody"))
        ApprovalButton("keep", Modifier.focusRequester(keep)) { showWarning(false) }
        ApprovalButton("restart", enabled = waiting != null) { choose(Action.Abandon) }
        LaunchedEffect(keep) { keep.requestFocus() }
    } else {
        Text(approvalText("unfinished"))
        Text(approvalText("pending"))
        ApprovalButton("retry") { choose(Action.Retry) }
        ApprovalButton("restart") { showWarning(true) }
    }
}
