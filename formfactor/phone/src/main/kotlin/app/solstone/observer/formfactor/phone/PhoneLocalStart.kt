// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solstone.core.i18n.phoneText
import kotlin.math.PI
import kotlin.math.sin

/** Unavailable while checking credentials, including a restored pairing. */
val LocalJournalConfirmed = compositionLocalOf { true }

fun waitingLabel(count: Int): String = phoneText("android.setup.local.count", "count" to count)

@Composable
internal fun PhoneLocalStart(onStart: () -> Unit, onCreate: () -> Unit, onConnect: () -> Unit) {
    // Welcome precedes PhoneShell, so apply the app theme when not already provided by a host or test.
    val content: @Composable () -> Unit = {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.safeDrawingPadding().testTag("welcomeCard")) {
                val wide = maxWidth > maxHeight && maxWidth >= 540.dp && LocalDensity.current.fontScale < 1.5f
                val shortLandscape = wide && maxHeight < 460.dp
                val tablet = LocalConfiguration.current.smallestScreenWidthDp >= 600
                Column(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                        .heightIn(min = maxHeight)
                        .padding(horizontal = 24.dp, vertical = if (shortLandscape) 8.dp else 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (wide) {
                        Column(Modifier.widthIn(max = 920.dp).fillMaxWidth()) {
                            Image(
                                painterResource(R.drawable.welcome_lockup),
                                null,
                                Modifier.width(if (shortLandscape) 118.dp else 145.dp).testTag("welcomeLockup"),
                            )
                            Spacer(Modifier.height(if (shortLandscape) 8.dp else 20.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(if (shortLandscape) 28.dp else 44.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                WelcomeStory(tablet, Modifier.weight(1f))
                                WelcomeActions(
                                    wide = true,
                                    compactVertical = shortLandscape,
                                    onStart = onStart,
                                    onCreate = onCreate,
                                    onConnect = onConnect,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    } else {
                        Image(
                            painterResource(R.drawable.welcome_lockup),
                            null,
                            Modifier.width(145.dp).testTag("welcomeLockup"),
                        )
                        Spacer(Modifier.height(20.dp))
                        Spacer(Modifier.weight(1f))
                        WelcomeStory(tablet, Modifier.widthIn(max = 395.dp).fillMaxWidth())
                        Spacer(Modifier.height(28.dp))
                        WelcomeActions(
                            wide = false,
                            compactVertical = false,
                            onStart = onStart,
                            onCreate = onCreate,
                            onConnect = onConnect,
                            modifier = Modifier.widthIn(max = 420.dp),
                        )
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
    if (LocalThemeVariant.current != null) content() else PhoneTheme(content = content)
}

@Composable
private fun WelcomeActions(
    wide: Boolean,
    compactVertical: Boolean,
    onStart: () -> Unit,
    onCreate: () -> Unit,
    onConnect: () -> Unit,
    modifier: Modifier,
) {
    val palette = MaterialTheme.colorScheme
    val align = if (wide) TextAlign.Start else TextAlign.Center
    Column(modifier, horizontalAlignment = if (wide) Alignment.Start else Alignment.CenterHorizontally) {
        Text(
            phoneText("android.setup.welcome.solstone"),
            textAlign = align, fontFamily = ComfortaaBold,
            style = MaterialTheme.typography.headlineMedium,
            fontSize = if (compactVertical) 24.sp else if (wide) 34.sp else 29.sp,
            letterSpacing = (-0.8).sp,
        )
        Text(
            phoneText("android.setup.local.intro"),
            Modifier.widthIn(max = if (wide) 414.dp else 345.dp)
                .padding(top = if (compactVertical) 6.dp else 14.dp, bottom = if (compactVertical) 12.dp else 28.dp),
            color = palette.onSurface.copy(alpha = 0.78f), textAlign = align,
            style = MaterialTheme.typography.bodyLarge,
            fontSize = if (compactVertical) 15.sp else 17.sp,
        )
        val action = Modifier
            .widthIn(max = ShellMetrics.journalActionMaxWidth)
            .fillMaxWidth()
            .heightIn(min = if (compactVertical) 48.dp else 50.dp)
        val label = MaterialTheme.typography.bodyLarge.copy(
            fontSize = if (compactVertical) 16.sp else 17.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        Button(
            onStart, action.testTag("welcomeStart"),
            colors = solstonePrimaryButtonColors(),
        ) {
            Text(phoneText("android.setup.local.start"), style = label)
        }
        Spacer(Modifier.height(if (compactVertical) 8.dp else 14.dp))
        OutlinedButton(
            onCreate, action.testTag("journalSetupSetOneUp"),
            border = BorderStroke(1.dp, palette.onSurface.copy(alpha = 0.14f)),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = palette.secondaryContainer, contentColor = palette.onSecondaryContainer,
            ),
        ) {
            Text(phoneText("android.setup.local.create"), style = label)
        }
        Spacer(Modifier.height(if (compactVertical) 2.dp else 6.dp))
        TextButton(
            onConnect,
            action.testTag("journalSetupAlreadyHave"),
            colors = solstoneWarmTextButtonColors(),
        ) {
            Text(phoneText("android.setup.local.have"), style = label)
        }
    }
}

private fun fraction(time: Float, start: Float, end: Float): Float {
    val t = ((time - start) / (end - start)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/** The vector layers share a 325 × 187 artboard. Leave the final frame still. */
@Composable
private fun WelcomeStory(tablet: Boolean, modifier: Modifier) {
    val animate = ValueAnimator.areAnimatorsEnabled()
    var replay by remember { mutableIntStateOf(0) }
    val time = remember { Animatable(if (animate) 0f else 4.2f) }
    LaunchedEffect(replay, animate) {
        if (animate) {
            time.snapTo(0f)
            time.animateTo(4.2f, tween(4200, easing = LinearEasing))
        } else {
            time.snapTo(4.2f)
        }
    }
    Column(modifier) {
        Box(Modifier.fillMaxWidth().aspectRatio(325f / 187f)) {
            val layer = Modifier.matchParentSize()
            Image(painterResource(if (tablet) R.drawable.welcome_tablet else R.drawable.welcome_phone), null, layer)
            Image(painterResource(R.drawable.welcome_sun), null, layer.graphicsLayer {
                alpha = fraction(time.value, 1.64f, 2.74f)
                translationY = (1f - alpha) * size.width / 325f * 24f
            })
            Image(painterResource(R.drawable.welcome_book), null, layer.graphicsLayer {
                alpha = 0.34f + 0.66f * fraction(time.value, 1.64f, 3.1f)
            })
            Image(painterResource(R.drawable.welcome_ink), null, layer.graphicsLayer {
                alpha = fraction(time.value, 2.37f, 2.85f)
                translationY = (1f - alpha) * size.width / 325f * 4f
            })
            listOf(R.drawable.welcome_first, R.drawable.welcome_second, R.drawable.welcome_third)
                .forEachIndexed { index, id ->
                    Image(painterResource(id), null, layer.graphicsLayer {
                        alpha = fraction(time.value - 0.26f * index, 0.33f, 0.84f)
                        translationY = (alpha - 1f) * size.width / 325f * 8f
                    })
                }
            val accent = MaterialTheme.colorScheme.primaryContainer
            val green = LocalStatusOnGreen.current
            Canvas(layer) {
                val unit = size.width / 325f
                repeat(3) { index ->
                    val local = time.value - 0.26f * index
                    val flight = fraction(local, 1.57f, 2.77f)
                    drawCircle(
                        if (index == 2) green else accent, 5f * unit,
                        Offset(78f + flight * 132f, 111f - 34f * sin(PI.toFloat() * flight)) * unit,
                        alpha = fraction(local, 1.57f, 1.72f) - fraction(local, 2.77f, 2.92f),
                    )
                }
            }
            if (animate) {
                IconButton({ replay++ }, Modifier.align(Alignment.TopEnd).testTag("welcomeReplay")) {
                    Icon(painterResource(R.drawable.welcome_replay), phoneText("android.setup.local.replay"),
                        tint = MaterialTheme.colorScheme.primary)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val caption = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.76f))
            Text(phoneText("android.setup.local.device"), Modifier.weight(1f), textAlign = TextAlign.Center, style = caption)
            Text(phoneText("android.setup.local.injournal"), Modifier.weight(1f), textAlign = TextAlign.Center, style = caption)
        }
    }
}

@Composable
fun PhoneJournalPrerequisite(
    history: Boolean = false,
    onCreateJournal: (() -> Unit)? = null,
    onConnectJournal: (() -> Unit)? = null,
) {
    val copy = phoneText(if (history) "android.setup.local.history" else "android.setup.local.ask")
    if (onCreateJournal == null && onConnectJournal == null) {
        Text(
            copy,
            Modifier.padding(16.dp).testTag("journalPrerequisite"),
            style = MaterialTheme.typography.bodyMedium,
        )
        return
    }
    Spacer(Modifier.height(ShellMetrics.sectionSpacing))
    PaneCard(Modifier.testTag("journalPrerequisite")) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(ShellMetrics.surfacePadding),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = copy,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (onCreateJournal != null) {
                Button(
                    onClick = onCreateJournal,
                    colors = solstonePrimaryButtonColors(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("journalPrerequisiteCreate"),
                ) {
                    Text(phoneText("android.setup.local.create"))
                }
            }
            if (onConnectJournal != null) {
                OutlinedButton(
                    onClick = onConnectJournal,
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .testTag("journalPrerequisiteConnect"),
                ) {
                    Text(phoneText("android.setup.local.connecttitle"))
                }
            }
        }
    }
}
