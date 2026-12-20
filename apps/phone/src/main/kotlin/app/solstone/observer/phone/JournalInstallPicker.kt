// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import app.solstone.core.i18n.phoneText

internal enum class JournalComputer(val fragment: String) {
    Mac("macos"), Windows("windows"), Linux("linux");

    val link: String get() = "https://solstone.app/install#$fragment"
    val label: String get() = when (this) {
        Mac -> phoneText("android.setup.computer.mac")
        Windows -> phoneText("android.setup.computer.windows")
        Linux -> phoneText("android.setup.computer.linux")
    }
}

internal enum class JournalInstallAction {
    Open, Share;

    fun intent(computer: JournalComputer): Intent = when (this) {
        Open -> Intent(Intent.ACTION_VIEW, Uri.parse(computer.link))
        Share -> Intent.createChooser(
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, computer.link)
            },
            null,
        )
    }
}

@Composable
internal fun JournalInstallPicker(
    action: JournalInstallAction,
    dismiss: () -> Unit,
    launch: (Intent) -> Unit,
) {
    var failed by remember(action) { mutableStateOf<JournalComputer?>(null) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(phoneText("android.setup.computer.prompt")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                failed?.let { computer ->
                    Text(
                        when (action) {
                            JournalInstallAction.Open -> phoneText("android.setup.computer.openfailed")
                            JournalInstallAction.Share -> phoneText("android.setup.computer.sharefailed")
                        },
                    )
                    SelectionContainer { Text(computer.link) }
                }
                for (computer in JournalComputer.entries) {
                    TextButton(
                        modifier = Modifier.fillMaxWidth().testTag("journalComputer." + computer.fragment),
                        onClick = {
                            try {
                                launch(action.intent(computer))
                                dismiss()
                            } catch (_: ActivityNotFoundException) {
                                failed = computer
                            } catch (_: SecurityException) {
                                failed = computer
                            }
                        },
                    ) { Text(computer.label) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss) { Text(phoneText("android.phone.cancel")) }
        },
    )
}
