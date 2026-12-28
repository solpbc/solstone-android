// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.i18n.phoneText

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.solstone.observer.harness.LoadState

sealed interface PhoneDefaultDetailStatus {
    data object Loading : PhoneDefaultDetailStatus

    data object Failed : PhoneDefaultDetailStatus

    data class Unpaired(
        val snapshot: PhoneStatusSnapshot? = null,
        val hasPendingImports: Boolean = false,
    ) : PhoneDefaultDetailStatus {
        val waitingCount: Int
            get() = snapshot?.status?.waitingCount ?: 0

        val hasWaiting: Boolean
            get() = waitingCount > 0 ||
                snapshot?.waiting?.isNotEmpty() == true ||
                hasPendingImports
    }

    data class Paired(val snapshot: PhoneStatusSnapshot) : PhoneDefaultDetailStatus
}

fun phoneDefaultDetailStatusOf(
    statusState: LoadState<PhoneStatusSnapshot>,
    hasPendingImports: Boolean = false,
): PhoneDefaultDetailStatus = when (statusState) {
    LoadState.Loading -> PhoneDefaultDetailStatus.Loading
    is LoadState.Failed -> PhoneDefaultDetailStatus.Failed
    is LoadState.Loaded -> if (statusState.value.status.paired) {
        PhoneDefaultDetailStatus.Paired(statusState.value)
    } else {
        PhoneDefaultDetailStatus.Unpaired(
            snapshot = statusState.value,
            hasPendingImports = hasPendingImports,
        )
    }
}

@Composable
internal fun PhoneDefaultDetailPane(
    status: PhoneDefaultDetailStatus,
    onConnectJournal: () -> Unit,
    onOpenSource: (String) -> Unit,
    onConfirmMark: () -> Unit,
    onRefreshStatus: (() -> Unit)?,
    journalFacts: PhoneJournalFacts,
    onOpenTechnicalDetails: () -> Unit,
    onOpenImport: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenUnknownJournal: (String?) -> Unit = {},
    onPairAgain: () -> Unit = {},
    onSetOneUp: () -> Unit = {},
    onAlreadyHaveOne: () -> Unit = onConnectJournal,
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .testTag("phoneDefaultDetail"),
    ) {
        when (status) {
            PhoneDefaultDetailStatus.Loading -> {
                PhoneDefaultStatusPane(modifier = Modifier.fillMaxSize()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(160.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier
                                .align(Alignment.Center)
                                .testTag("phoneDefaultDetailLoading"),
                        )
                    }
                }
            }
            PhoneDefaultDetailStatus.Failed -> PhoneDefaultDetailFailure(
                onRefreshStatus = onRefreshStatus,
                modifier = Modifier.fillMaxSize(),
            )
            is PhoneDefaultDetailStatus.Unpaired -> {
                val imports = LocalPhoneImport.current.state
                val hasImportWaiting = imports.rows.isNotEmpty() || imports.interrupted
                val switchesUnreadable = status.snapshot?.status?.switchesUnreadable == true
                if (status.hasWaiting || hasImportWaiting || switchesUnreadable) {
                    val model = status.snapshot?.status ?: PhoneStatusModel(
                        paired = false,
                        online = false,
                        pendingCount = 0,
                        hasContentPending = true,
                        awaitingMarkConfirmation = false,
                        recoveryCompleted = true,
                        audioAwaitingCustody = false,
                    )
                    PhoneDefaultStatusPane(modifier = Modifier.fillMaxSize()) {
                        PhoneUnpairedStatusContent(
                            model = model,
                            waiting = status.snapshot?.waiting.orEmpty(),
                            onOpenSource = onOpenSource,
                            onConnectJournal = onAlreadyHaveOne,
                            onOpenImport = onOpenImport,
                            onCreateJournal = onSetOneUp,
                        )
                    }
                } else {
                    PhoneYourJournalPane(
                        onConnectJournal = onConnectJournal,
                        onSetOneUp = onSetOneUp,
                        onAlreadyHaveOne = onAlreadyHaveOne,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
            is PhoneDefaultDetailStatus.Paired -> PhoneDefaultDetailPaired(
                snapshot = status.snapshot,
                journalFacts = journalFacts,
                onOpenTechnicalDetails = onOpenTechnicalDetails,
                onOpenImport = onOpenImport,
                onOpenSource = onOpenSource,
                onConfirmMark = onConfirmMark,
                onOpenUnknownJournal = onOpenUnknownJournal,
                onPairAgain = onPairAgain,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun PhoneDefaultDetailFailure(
    onRefreshStatus: (() -> Unit)?,
    modifier: Modifier,
) {
    PhoneDefaultStatusPane(modifier = modifier) {
        Text(
            text = STATUS_UNAVAILABLE,
            modifier = Modifier.testTag("phoneDefaultDetailFailed"),
        )
        onRefreshStatus?.let { refresh ->
            TextButton(
                onClick = refresh,
                modifier = Modifier.startsOnPageEdge().testTag("phoneDefaultDetailFailedRetry"),
            ) {
                // ⛔ `try now`, not `try again`: iOS ships this control as `try now`
                    // (SourceVocabulary), and a second word for one control on a
                    // surface § 6 makes shared canon is the exact § 5.1 defect.
                    Text(phoneText("android.phone.try.now"))
            }
        }
    }
}

@Composable
private fun PhoneDefaultDetailPaired(
    snapshot: PhoneStatusSnapshot,
    journalFacts: PhoneJournalFacts,
    onOpenTechnicalDetails: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenSource: (String) -> Unit,
    onConfirmMark: () -> Unit,
    onOpenUnknownJournal: (String?) -> Unit,
    onPairAgain: () -> Unit,
    modifier: Modifier,
) {
    PhoneDefaultStatusPane(modifier = modifier) {
        PhonePairedStatusContent(
            model = snapshot.status,
            journalFacts = journalFacts,
            onOpenTechnicalDetails = onOpenTechnicalDetails,
            onOpenImport = onOpenImport,
            waiting = snapshot.waiting,
            onOpenSource = onOpenSource,
            onConfirmMark = onConfirmMark,
            onOpenUnknownJournal = onOpenUnknownJournal,
            onPairAgain = onPairAgain,
        )
    }
}

@Composable
private fun PhoneDefaultStatusPane(
    modifier: Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    PhonePaneScaffold(
        modifier = modifier.semantics { paneTitle = spokenPaneTitle(PhonePane.STATUS) },
    ) {
        if (!LocalTitleInBar.current) {
            PaneSectionTitle(
                text = headingText(PhonePane.STATUS).orEmpty(),
                modifier = Modifier.testTag("phoneDefaultStatusHeading"),
            )
        }
        CompositionLocalProvider(LocalStatusFillsPage provides true) { content() }
    }
}
