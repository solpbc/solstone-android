// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Activity
import android.app.Instrumentation
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.CompoundButton
import android.widget.FrameLayout
import android.widget.RemoteViews
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.ExperimentalGlanceApi
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.glance.appwidget.runComposition
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import app.solstone.observer.formfactor.phone.PhoneObserverWidgetModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicReference

/**
 * Draws the home-screen widget the way a launcher does, taps its switch in front of the owner, and waits for
 * [ShortcutDispatchActivity] to answer. Null when the tap didn't go there.
 */
internal fun tapWidgetSwitch(
    scenario: ActivityScenario<out Activity>,
    context: Context,
    model: PhoneObserverWidgetModel,
): Activity? {
    val test = InstrumentationRegistry.getInstrumentation()
    val drawn = drawWidget(context, model)
    val relay = Instrumentation.ActivityMonitor(ShortcutDispatchActivity::class.java.name, null, false)
    test.addMonitor(relay)
    try {
        scenario.onActivity { activity ->
            val switch = findSwitch(drawn.apply(activity, FrameLayout(activity)))
            requireNotNull(switch) { "the widget has no switch" }.performClick()
        }
        val answered = test.waitForMonitorWithTimeout(relay, 10_000L) ?: return null
        waitUntil("the tap's answer") { answered.isFinishing || answered.isDestroyed }
        test.waitForIdleSync()
        return answered
    } finally {
        test.removeMonitor(relay)
    }
}

/**
 * Keeps one drawing of the home-screen widget going, as Glance does between updates, while [whileKept] runs. It is
 * handed a reader for whether the switch in the latest drawing is on; null until the first one.
 */
@OptIn(ExperimentalGlanceApi::class)
internal fun withKeptWidgetDrawing(context: Context, whileKept: (switchReadsOn: () -> Boolean?) -> Unit) {
    val latest = AtomicReference<RemoteViews?>()
    val drawing = CoroutineScope(Dispatchers.Main)
    drawing.launch { PhoneObserverWidget().runComposition(context, sizes = listOf(WIDGET_SIZE)).collect(latest::set) }
    try {
        whileKept {
            latest.get()?.let { drawn ->
                val on = AtomicReference<Boolean?>()
                InstrumentationRegistry.getInstrumentation().runOnMainSync {
                    on.set(requireNotNull(findSwitch(drawn.apply(context, FrameLayout(context)))).isChecked)
                }
                on.get()
            }
        }
    } finally {
        drawing.cancel()
    }
}

private val WIDGET_SIZE = DpSize(250.dp, 110.dp)

@OptIn(ExperimentalGlanceRemoteViewsApi::class)
private fun drawWidget(context: Context, model: PhoneObserverWidgetModel): RemoteViews = runBlocking {
    GlanceRemoteViews().compose(context, WIDGET_SIZE) { PhoneObserverWidgetContent(model) }.remoteViews
}

private fun findSwitch(view: View): CompoundButton? = when (view) {
    is CompoundButton -> view
    is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { findSwitch(view.getChildAt(it)) }
    else -> null
}
