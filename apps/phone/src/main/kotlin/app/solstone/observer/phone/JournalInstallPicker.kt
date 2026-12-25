// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.phone.SolstoneColors
import app.solstone.observer.formfactor.phone.isDarkThemeGround
import app.solstone.observer.formfactor.phone.shellHairline
import app.solstone.observer.formfactor.phone.shellSecondaryInk
import app.solstone.observer.formfactor.phone.shellSurface
import app.solstone.observer.formfactor.phone.solstonePrimaryButtonColors

internal enum class JournalComputer(
    val fragment: String,
    @DrawableRes val iconRes: Int,
) {
    Mac("macos", R.drawable.ic_os_mac),
    Windows("windows", R.drawable.ic_os_windows),
    Linux("linux", R.drawable.ic_os_linux);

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
    dismiss: () -> Unit,
    launch: (Intent) -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val dark = isDarkThemeGround
    var selected by remember { mutableStateOf<JournalComputer?>(null) }
    var failedAction by remember { mutableStateOf<JournalInstallAction?>(null) }

    fun trigger(computer: JournalComputer, action: JournalInstallAction) {
        try {
            launch(action.intent(computer))
            dismiss()
        } catch (_: ActivityNotFoundException) {
            failedAction = action
        } catch (_: SecurityException) {
            failedAction = action
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        containerColor = shellSurface,
        titleContentColor = scheme.onSurface,
        textContentColor = scheme.onSurface,
        title = { Text(phoneText("android.setup.computer.prompt")) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (computer in JournalComputer.entries) {
                    val isSelected = selected == computer
                    val badgeBg = when {
                        isSelected -> scheme.primaryContainer
                        dark -> SolstoneColors.darkSurfaceRaised
                        else -> SolstoneColors.surfaceCream
                    }
                    val badgeInk = if (isSelected) {
                        scheme.onPrimaryContainer
                    } else {
                        scheme.onSurface.copy(alpha = 0.85f)
                    }
                    val cardShape = RoundedCornerShape(14.dp)
                    Surface(
                        shape = cardShape,
                        color = if (isSelected) {
                            scheme.primaryContainer.copy(alpha = if (dark) 0.16f else 0.14f)
                        } else {
                            scheme.background
                        },
                        border = BorderStroke(
                            width = if (isSelected) 1.5.dp else 1.dp,
                            color = if (isSelected) scheme.primaryContainer else shellHairline,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 52.dp)
                            .clip(cardShape)
                            .selectable(
                                selected = isSelected,
                                role = Role.RadioButton,
                                onClick = {
                                    selected = computer
                                    failedAction = null
                                },
                            )
                            .testTag("journalComputer." + computer.fragment),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(badgeBg),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    painter = painterResource(computer.iconRes),
                                    contentDescription = null,
                                    tint = badgeInk,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            Text(
                                text = computer.label,
                                style = MaterialTheme.typography.titleMedium,
                                color = scheme.onSurface,
                            )
                        }
                    }
                }
                selected?.let { computer ->
                    Spacer(Modifier.height(4.dp))
                    SelectionContainer {
                        Text(
                            text = computer.link,
                            style = MaterialTheme.typography.bodySmall,
                            color = shellSecondaryInk,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .testTag("journalInstallLink"),
                        )
                    }
                    failedAction?.let { failed ->
                        Text(
                            text = when (failed) {
                                JournalInstallAction.Open -> phoneText("android.setup.computer.openfailed")
                                JournalInstallAction.Share -> phoneText("android.setup.computer.sharefailed")
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.error,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 4.dp)
                                .testTag("journalInstallError"),
                        )
                    }
                    Button(
                        onClick = { trigger(computer, JournalInstallAction.Share) },
                        colors = solstonePrimaryButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("journalInstallShare"),
                    ) {
                        Text(phoneText("android.setup.send.yourself.link"), textAlign = TextAlign.Center)
                    }
                    OutlinedButton(
                        onClick = { trigger(computer, JournalInstallAction.Open) },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = scheme.onSurface),
                        border = BorderStroke(1.dp, scheme.onSurface.copy(alpha = 0.22f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("journalInstallOpen"),
                    ) {
                        Text(phoneText("android.setup.opensetuppage"))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = dismiss) { Text(phoneText("android.phone.cancel")) }
        },
    )
}
