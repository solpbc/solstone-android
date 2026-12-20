// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.animation.ValueAnimator
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.solstone.core.i18n.phoneText
import kotlin.math.cos
import kotlin.math.sin

/** Unavailable while checking credentials, including a restored pairing. */
val LocalJournalConfirmed = compositionLocalOf { true }

fun waitingLabel(count: Int): String = phoneText("android.setup.local.count", "count" to count)

@Composable
internal fun PhoneLocalStart(onStart: () -> Unit, onCreate: () -> Unit, onConnect: () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
            .padding(24.dp).testTag("welcomeCard"),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val ink = MaterialTheme.colorScheme.onSurfaceVariant
        val sun = MaterialTheme.colorScheme.primary
        val progress = remember { Animatable(if (ValueAnimator.areAnimatorsEnabled()) 0.86f else 1f) }
        LaunchedEffect(Unit) { progress.animateTo(1f, tween(460)) }
        Canvas(Modifier.widthIn(max = 270.dp).fillMaxWidth().height(120.dp).graphicsLayer {
            scaleX = progress.value
            scaleY = progress.value
        }) {
            val unit = minOf(size.width / 260f, size.height / 110f)
            val stroke = Stroke(width = unit * 2.5f)
            fun point(x: Float, y: Float) = center + Offset(x, y) * unit
            drawRoundRect(ink, point(-120f, -33f), Size(36f, 66f) * unit, CornerRadius(7f * unit), stroke)
            drawLine(ink, point(-108f, 26f), point(-96f, 26f), stroke.width)
            drawRoundRect(ink, point(78f, -30f), Size(45f, 60f) * unit, CornerRadius(5f * unit), stroke)
            drawLine(ink, point(87f, -30f), point(87f, 30f), stroke.width)
            for (side in listOf(-1f, 1f)) {
                repeat(3) { drawCircle(ink, unit * 1.6f, point(side * (49f + 9f * it), 0f)) }
            }
            drawCircle(sun, 23f * unit)
            repeat(16) {
                val angle = it * Math.PI / 8
                val direction = Offset(cos(angle).toFloat(), sin(angle).toFloat()) * unit
                drawLine(sun, center + direction * 29f, center + direction * 38f, stroke.width)
            }
        }
        val column = Modifier.widthIn(max = 480.dp).fillMaxWidth()
        Text(phoneText("android.setup.welcome.solstone"), column, textAlign = TextAlign.Center,
            style = MaterialTheme.typography.headlineMedium, fontFamily = ComfortaaBold)
        Text(phoneText("android.setup.local.intro"), column.padding(vertical = 20.dp),
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyLarge)
        Button(onStart, column.heightIn(min = 52.dp).testTag("welcomeStart")) {
            Text(phoneText("android.setup.local.start"))
        }
        Spacer(Modifier.height(12.dp))
        OutlinedButton(onCreate, column.heightIn(min = 48.dp).testTag("journalSetupSetOneUp")) {
            Text(phoneText("android.setup.local.create"))
        }
        TextButton(onConnect, column.heightIn(min = 48.dp).testTag("journalSetupAlreadyHave")) {
            Text(phoneText("android.setup.local.have"), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun PhoneJournalPrerequisite(history: Boolean = false) {
    Text(
        phoneText(if (history) "android.setup.local.history" else "android.setup.local.ask"),
        Modifier.padding(16.dp).testTag("journalPrerequisite"),
        style = MaterialTheme.typography.bodyMedium,
    )
}
