// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import android.animation.ValueAnimator
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.solstone.core.i18n.phoneText
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/** Miniature dashboard. The surrounding text provides the same directions at the owner's type size. */
@Composable
fun PairingDashboard() {
    if (androidx.compose.ui.platform.LocalDensity.current.fontScale > 1.15f) return
    val animate = ValueAnimator.areAnimatorsEnabled()
    var stage by remember(animate) { mutableIntStateOf(if (animate) 0 else 3) }
    LaunchedEffect(animate) {
        if (animate) {
            delay(1250)
            stage = 1
            delay(1100)
            stage = 2
            delay(1150)
            stage = 3
        }
    }
    val scrolled by animateFloatAsState(if (stage == 0) 0f else 1f, tween(750), label = "scroll")
    val scheme = MaterialTheme.colorScheme
    val dark = isDarkThemeGround
    val ink = scheme.onSurface
    val border = ink.copy(alpha = if (dark) 0.18f else 0.14f)
    val canvasBg = scheme.background
    val sidebarBg = scheme.surfaceContainerHigh
    val cardBg = if (dark) SolstoneColors.darkSurfaceRaised else SolstoneColors.surfaceWhite
    val frame = RoundedCornerShape(12.dp)
    Row(
        Modifier.widthIn(max = 352.dp).fillMaxWidth().height(156.dp).clip(frame)
            .background(canvasBg).border(1.dp, border, frame).clearAndSetSemantics {},
    ) {
        Column(
            Modifier.fillMaxHeight().background(sidebarBg).padding(9.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            repeat(4) { index ->
                Spacer(Modifier.size(if (index % 2 == 0) 58.dp else 48.dp, 6.dp).background(border, CircleShape))
            }
            DemoTarget(phoneText("android.setup.local.demonetwork"), stage == 0, false, dark, cardBg)
        }
        Column(
            Modifier.weight(1f).fillMaxHeight().clipToBounds()
                .layout { page, frame ->
                    // It scrolls to the page's end, so the button is whole however many lines it takes.
                    val whole = page.measure(frame.copy(minHeight = 0, maxHeight = Constraints.Infinity))
                    val toEnd = (frame.maxHeight - whole.height).coerceAtMost(0)
                    layout(whole.width, frame.maxHeight) { whole.place(0, (toEnd * scrolled).roundToInt()) }
                }
                .padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            repeat(3) {
                Column(
                    Modifier.fillMaxWidth().height(42.dp).background(cardBg, RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Spacer(Modifier.widthIn(max = 64.dp).fillMaxWidth().height(6.dp).background(ink.copy(alpha = 0.24f), CircleShape))
                    Spacer(Modifier.fillMaxWidth().height(5.dp).background(border, CircleShape))
                }
            }
            Text(phoneText("android.setup.local.demodevices"), color = ink, fontWeight = FontWeight.SemiBold,
                fontSize = 14.sp, lineHeight = 17.sp)
            DemoTarget(phoneText("android.setup.local.demopair"), stage == 2, true, dark, cardBg)
        }
    }
}

@Composable
private fun DemoTarget(label: String, active: Boolean, filled: Boolean, dark: Boolean, dotBorder: Color) {
    val scheme = MaterialTheme.colorScheme
    Box {
        Text(
            label,
            Modifier.background(
                scheme.primaryContainer.copy(alpha = if (filled) 1f else if (dark) 0.24f else 0.28f),
                RoundedCornerShape(8.dp),
            ).padding(7.dp),
            color = if (filled) scheme.onPrimaryContainer else scheme.onSurface,
            fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 17.sp,
        )
        if (active) {
            Spacer(
                Modifier.align(Alignment.BottomEnd).offset(5.dp, 5.dp).size(18.dp)
                    .background(if (dark) SolstoneColors.solOrange else scheme.primary, CircleShape)
                    .border(2.dp, dotBorder, CircleShape),
            )
        }
    }
}
