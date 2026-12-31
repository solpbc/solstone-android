// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.phoneText

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.solstone.core.pl.PairLinkAcceptance
import app.solstone.core.pl.acceptPairLink
import app.solstone.observer.formfactor.phone.PairingMismatchResult
import app.solstone.observer.formfactor.phone.PairingSuccessMark
import app.solstone.observer.formfactor.phone.PhonePairingEvent
import app.solstone.observer.formfactor.phone.PhonePairingSession
import app.solstone.observer.formfactor.phone.PhonePairingState
import app.solstone.observer.formfactor.phone.R as FormfactorR
import app.solstone.observer.formfactor.phone.SUPPORT_SITE_URL
import app.solstone.observer.formfactor.phone.ShellMetrics
import app.solstone.observer.formfactor.phone.shellHairline
import app.solstone.observer.formfactor.phone.shellSecondaryInk
import app.solstone.observer.formfactor.phone.shellSurface
import app.solstone.observer.formfactor.phone.solstonePrimaryButtonColors
import app.solstone.observer.formfactor.phone.solstoneWarmTextButtonColors
import app.solstone.observer.formfactor.shared.CAMERA_OFF_FOR_SCAN
import app.solstone.observer.formfactor.shared.Camera2QrPreviewView
import app.solstone.observer.formfactor.shared.OPEN_ANDROID_SETTINGS
import app.solstone.observer.formfactor.shared.pairLinkDispatchText
import app.solstone.observer.harness.HarnessController
import app.solstone.observer.harness.PairLinkDispatchResult
import app.solstone.observer.scaffold.CameraAsk
import app.solstone.observer.scaffold.ScanEntry
import app.solstone.observer.scaffold.scanEntry
import app.solstone.platform.work.SyncStores

@Composable
internal fun PhonePairingOverlay(
    state: PhonePairingState,
    cameraAsk: CameraAsk,
    hasCamera: Boolean,
    onAskForCamera: () -> Unit,
    onScannerNeedsCamera: () -> Unit,
    dispatch: (PhonePairingEvent) -> Unit,
    controller: HarnessController,
    stores: SyncStores,
    pairingViewModel: PhonePairingViewModel,
    modifier: Modifier = Modifier,
) {
    val session = state.session
    if (session is PhonePairingSession.Closed) return

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        when (session) {
            is PhonePairingSession.Closed -> Unit
            is PhonePairingSession.Scanning -> {
                PhonePairingScanning(
                    offer = pairingViewModel.approval?.let {
                        { raw -> pairingViewModel.offerLink(raw, false, controller, stores, fromScan = true) }
                    },
                    cameraAsk = cameraAsk,
                    hasCamera = hasCamera,
                    autoAskCamera = session.fromEntry && !pairingViewModel.autoAskedCameraInSession,
                    onAskForCamera = {
                        pairingViewModel.autoAskedCameraInSession = true
                        onAskForCamera()
                    },
                    onScannerNeedsCamera = onScannerNeedsCamera,
                    dispatch = dispatch,
                    controller = controller,
                )
            }
            is PhonePairingSession.Entry -> {
                PhonePairingEntry(
                    offer = pairingViewModel.approval?.let {
                        { raw -> pairingViewModel.offerLink(raw, true, controller, stores) }
                    },
                    session = session,
                    dispatch = dispatch,
                )
            }
            is PhonePairingSession.Attempting -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.testTag("pairingAttemptingProgress"),
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = phoneText("android.journalmark.connecting"),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("pairingAttemptingStatus"),
                    )
                }
            }
            is PhonePairingSession.Held -> {
                val context = LocalContext.current
                val displayedPairing = currentPairing(stores)
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp)
                        .verticalScroll(rememberScrollState())
                        .testTag("pairingHeld"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    PairingSuccessMark(
                        waitingContent = { if (!session.disconnected) WaitingAtConfirmation() },
                        coordinator = stores.journalIdentityCoordinator,
                        currentPairing = { currentPairing(stores) },
                        requestMark = { requestPairingMark(stores) },
                        onConfirmed = {},
                        onMismatch = {
                            displayedPairing?.let { pairingViewModel.mismatch(it, controller, stores) }
                                ?: PairingMismatchResult.LocalFailure
                        },
                        onMismatchCleared = {},
                        cleanupInProgress = pairingViewModel.mismatchInProgress,
                        onYes = { presented ->
                            pairingViewModel.confirm(context, presented, controller, stores)
                        },
                        onHelp = {
                            context.openUrl(SUPPORT_SITE_URL)
                        },
                        onScanAgain = { dispatch(PhonePairingEvent.OpenScan) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingTopBar(
    onBack: () -> Unit,
    testTag: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier.testTag(testTag),
        ) {
            Icon(
                painter = painterResource(FormfactorR.drawable.phone_navigation_up),
                contentDescription = phoneText("android.phone.up"),
                tint = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

@Composable
internal fun PhonePairingScanning(
    offer: ((String) -> Unit)? = null,
    cameraAsk: CameraAsk,
    hasCamera: Boolean,
    autoAskCamera: Boolean = false,
    onAskForCamera: () -> Unit,
    onScannerNeedsCamera: () -> Unit,
    dispatch: (PhonePairingEvent) -> Unit,
    controller: HarnessController,
) {
    val context = LocalContext.current
    val entry = scanEntry(hasCamera, cameraAsk)
    var scannerStatus by remember { mutableStateOf<String?>(null) }
    var autoRequested by remember { mutableStateOf(false) }
    val onDecoded = { raw: String ->
        if (offer != null) offer(raw) else dispatch(PhonePairingEvent.Submit(acceptPairLink(raw)))
    }
    val onPasteLink = {
        dispatch(PhonePairingEvent.CloseScan)
    }

    LaunchedEffect(autoAskCamera, entry) {
        if (autoAskCamera && !autoRequested && entry == ScanEntry.AskForCamera) {
            autoRequested = true
            onAskForCamera()
        }
    }

    when (entry) {
        ScanEntry.AskForCamera -> {
            Column(Modifier.fillMaxSize()) {
                PairingTopBar(onBack = onPasteLink, testTag = "pairingScanBack")
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .wrapContentWidth()
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = phoneText("android.pairing.scan.guidance"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.fillMaxWidth().testTag("pairingScanGuidance"),
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = onAskForCamera,
                        colors = solstonePrimaryButtonColors(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("pairingScanCode"),
                    ) {
                        Text(phoneText("android.pairing.scan.code"))
                    }
                    Spacer(Modifier.height(12.dp))
                    PasteLinkButton(
                        onClick = onPasteLink,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    PairingHelpInline(Modifier.fillMaxWidth())
                }
            }
        }
        ScanEntry.AwaitAnswer -> {
            Column(Modifier.fillMaxSize()) {
                PairingTopBar(onBack = onPasteLink, testTag = "pairingScanBack")
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .wrapContentWidth()
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = phoneText("android.pairing.scan.guidance"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.fillMaxWidth().testTag("pairingScanGuidance"),
                    )
                    Spacer(Modifier.height(16.dp))
                    PasteLinkButton(
                        onClick = onPasteLink,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
        ScanEntry.CameraOff -> {
            Column(Modifier.fillMaxSize()) {
                PairingTopBar(onBack = onPasteLink, testTag = "pairingScanBack")
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .wrapContentWidth()
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(
                        text = CAMERA_OFF_FOR_SCAN,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(16.dp))
                    Button(
                        onClick = {
                            onScannerNeedsCamera()
                            val intent = Intent(
                                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                Uri.fromParts("package", context.packageName, null),
                            )
                            if (context !is Activity) {
                                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        },
                        colors = solstonePrimaryButtonColors(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text(OPEN_ANDROID_SETTINGS)
                    }
                    Spacer(Modifier.height(12.dp))
                    PasteLinkButton(
                        onClick = onPasteLink,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                    PairingHelpInline(Modifier.fillMaxWidth())
                }
            }
        }
        ScanEntry.Scan -> {
            Box(Modifier.fillMaxSize()) {
                AndroidView(
                    factory = { ctx ->
                        Camera2QrPreviewView(
                            context = ctx,
                            controller = controller,
                            threadLabel = "phone",
                            onDecoded = onDecoded,
                            status = { scannerStatus = it },
                        )
                    },
                    modifier = Modifier.fillMaxSize(),
                )
                Surface(
                    modifier = Modifier.align(Alignment.TopStart).padding(12.dp),
                    shape = CircleShape,
                    color = shellSurface.copy(alpha = 0.92f),
                ) {
                    IconButton(
                        onClick = onPasteLink,
                        modifier = Modifier.testTag("pairingScanBack"),
                    ) {
                        Icon(
                            painter = painterResource(FormfactorR.drawable.phone_navigation_up),
                            contentDescription = phoneText("android.phone.up"),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
                Surface(
                    Modifier.align(Alignment.TopEnd).padding(12.dp),
                    shape = MaterialTheme.shapes.large,
                ) { PairingHelpModal() }
                scannerStatus?.let { message ->
                    Text(
                        message,
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 68.dp, start = 16.dp, end = 16.dp),
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
                PasteLinkButton(
                    onClick = onPasteLink,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(16.dp),
                )
            }
        }
    }
}

@Composable
private fun PasteLinkButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier
            .heightIn(min = 48.dp)
            .testTag("pairingPaste"),
    ) {
        Text(phoneText("android.pairing.paste.link"))
    }
}

@Composable
private fun PhonePairingEntry(
    offer: ((String) -> Unit)?,
    session: PhonePairingSession.Entry,
    dispatch: (PhonePairingEvent) -> Unit,
) {
    var linkText by remember(session.stagedCanonical) {
        mutableStateOf(session.stagedCanonical.orEmpty())
    }
    val connect: () -> Unit = connect@{
        if (offer != null) {
            offer(linkText)
            return@connect
        }
        val acceptance = acceptPairLink(linkText)
        dispatch(PhonePairingEvent.Submit(acceptance))
        if (acceptance is PairLinkAcceptance.Accepted) {
            dispatch(PhonePairingEvent.Connect)
        }
    }

    Column(Modifier.fillMaxSize()) {
        PairingTopBar(
            onBack = { dispatch(PhonePairingEvent.Dismiss) },
            testTag = "pairingBack",
        )
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .wrapContentWidth()
                .widthIn(max = 520.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                phoneText("android.setup.local.connecttitle"),
                Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                phoneText("android.setup.local.dashboard"),
                Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.onBackground,
                style = MaterialTheme.typography.bodyLarge,
            )
            PairingHelpInline(Modifier.fillMaxWidth())
            TextField(
                value = linkText,
                onValueChange = { linkText = it },
                label = { Text(phoneText("android.pairing.pairing.link")) },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("pairingLinkField"),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(
                    onDone = { connect() },
                ),
                singleLine = true,
            )
            if (session.invalidSubmit) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = phoneText("android.pairing.enter.valid.pairing.link.from"),
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            val outcome = session.outcome
            if (outcome != null) {
                val failureText = pairLinkDispatchText(PairLinkDispatchResult.Attempted(outcome))
                if (failureText != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = failureText,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Button(
                onClick = connect,
                enabled = linkText.isNotBlank(),
                colors = solstonePrimaryButtonColors(),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("pairingConnect"),
            ) {
                Text(phoneText("android.pairing.connect"))
            }
            OutlinedButton(
                onClick = { dispatch(PhonePairingEvent.OpenScan) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("pairingScan"),
            ) {
                Text(phoneText("android.pairing.scan.code"))
            }
            TextButton(
                onClick = LocalPairingCreate.current,
                colors = solstoneWarmTextButtonColors(),
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(phoneText("android.setup.local.create"))
            }
        }
    }
}

internal val LocalPairingCreate = androidx.compose.runtime.compositionLocalOf<() -> Unit> { {} }
internal val LocalWaitingCount = androidx.compose.runtime.compositionLocalOf<Int?> { null }

@Composable
internal fun WaitingAtConfirmation() {
    val count = LocalWaitingCount.current
    if (count == 0) return
    if (count != null) {
        Text(app.solstone.observer.formfactor.phone.waitingLabel(count), style = MaterialTheme.typography.titleMedium)
    }
    Text(phoneText("android.setup.local.confirm"), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun PairingHelpInline(modifier: Modifier = Modifier) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedButton(
            onClick = { expanded = !expanded },
            border = BorderStroke(1.dp, shellHairline),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurface),
            modifier = Modifier.heightIn(min = 48.dp).testTag("pairingHelp"),
        ) {
            Text(phoneText("android.setup.local.where"))
            Spacer(Modifier.size(6.dp))
            Icon(
                painter = painterResource(
                    if (expanded) FormfactorR.drawable.phone_chevron_down else FormfactorR.drawable.phone_chevron_right,
                ),
                contentDescription = null,
                tint = shellSecondaryInk,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            val answer = remember { BringIntoViewRequester() }
            val density = LocalDensity.current
            var answerHeight by remember { mutableStateOf(0) }
            // Ask for the beginning only. The entire answer can be taller than the screen.
            LaunchedEffect(answerHeight) {
                if (answerHeight > 0) {
                    val lead = minOf(answerHeight.toFloat(), with(density) { 160.dp.toPx() })
                    answer.bringIntoView(Rect(0f, 0f, 1f, lead))
                }
            }
            Surface(
                shape = ShellMetrics.cardShape,
                color = shellSurface,
                border = BorderStroke(ShellMetrics.hairline, shellHairline),
                modifier = Modifier.fillMaxWidth().testTag("pairingHelpInline")
                    .bringIntoViewRequester(answer)
                    .onSizeChanged { answerHeight = it.height },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(ShellMetrics.surfacePadding),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    app.solstone.observer.formfactor.phone.PairingDashboard()
                    Text(
                        text = phoneText("android.setup.local.devices"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = phoneText("android.setup.local.more"),
                        style = MaterialTheme.typography.bodySmall,
                        color = shellSecondaryInk,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun PairingHelpModal(modifier: Modifier = Modifier) {
    val create = LocalPairingCreate.current
    var expanded by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { expanded = true }, modifier = modifier.testTag("pairingHelp")) {
        Text(phoneText("android.setup.local.where"))
    }
    if (expanded) {
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { expanded = false },
            containerColor = shellSurface,
            textContentColor = MaterialTheme.colorScheme.onSurface,
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(phoneText("android.setup.local.dashboard"))
                    app.solstone.observer.formfactor.phone.PairingDashboard()
                    Text(phoneText("android.setup.local.more"))
                    Text(phoneText("android.setup.local.devices"))
                }
            },
            confirmButton = {
                Button(
                    onClick = { expanded = false },
                    colors = solstonePrimaryButtonColors(),
                ) { Text(phoneText("android.import.done")) }
            },
            dismissButton = {
                TextButton(
                    onClick = { expanded = false; create() },
                    colors = solstoneWarmTextButtonColors(),
                ) {
                    Text(phoneText("android.setup.local.create"))
                }
            },
        )
    }
}
