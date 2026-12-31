// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.*
import app.solstone.core.i18n.wholeWords

/**
 * The quiet face: the sun, an attention pill only when something needs the owner, and one
 * control. Everything else sits in one panel below the fold. Text only sits on a solid underlay.
 * The face is decorative; session truth and actions come from the session controller.
 */
class WatchFaceLayout(
    context: Context,
    private val onSettings: () -> Unit = {},
    private val onAction: () -> Unit,
) : FrameLayout(context) {
    private val sky = SunArcView(context)
    private val scroll = ScrollView(context).apply {
        isFillViewport = false
        clipToPadding = false
        isFocusable = true
        isVerticalScrollBarEnabled = true
    }
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val overview = FrameLayout(context)

    private val pillDot = View(context).apply {
        background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ALERT_DOT) }
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val pillText = TextView(context).apply {
        keepKoreanWords()
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ALERT)
        gravity = Gravity.CENTER
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val pill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        minimumHeight = dp(48)
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = rounded(UNDERLAY, 24f)
        isClickable = true
        isFocusable = true
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        addView(pillDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) })
        addView(pillText, LinearLayout.LayoutParams(-2, -2))
        setOnClickListener { openDetails() }
    }

    private val panel = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(14))
        background = rounded(UNDERLAY, 22f)
    }
    private val header = text(30f, CREAM).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
    }
    private val headerSub = text(13f, CALM)
    private val headerBox = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        isFocusable = true
        addView(header); addView(headerSub)
    }
    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val nextStep = text(13f, CALM)
    private fun panelButton() = Button(context).apply {
        keepKoreanWords()
        isAllCaps = false
        textSize = 14f
        setTextColor(CREAM)
        background = rounded(CONTROL_QUIET, 24f).apply { setStroke(dp(1), HAIRLINE) }
        setPadding(dp(12), dp(4), dp(12), dp(4))
        minHeight = dp(48)
        minimumHeight = dp(48)
        visibility = View.GONE
    }
    private val notes = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val action = Button(context).apply {
        keepKoreanWords()
        isAllCaps = false
        textSize = 16f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        minHeight = dp(48)
        minimumHeight = dp(48)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        stateListAnimator = null
        setOnClickListener { if (showingSettings) onSettings() else onAction() }
    }
    private var showingSettings = false
    private val detailAction = panelButton()
    private val glowNotice = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        visibility = GONE
    }
    private var saveWarning: WatchMessage? = null
    private var entryWarning: WatchMessage? = null
    private val warning get() = saveWarning ?: entryWarning
    private var glowOpen = false
    private var revealWarning = false
    private var ambient = false
    private var style: WatchControlStyle? = null
    private var lastModel: WatchFaceModel? = null
    private var lastAmbient: Boolean? = null
    private var headerTextSizeSp: Float = 30f

    init {
        setBackgroundColor(Color.BLACK)
        addView(sky, LayoutParams(-1, -1))
        addView(scroll, LayoutParams(-1, -1))
        scroll.addView(column, FrameLayout.LayoutParams(-1, -2))
        column.addView(overview, LinearLayout.LayoutParams(-1, 0))
        overview.addView(pill, LayoutParams(-2, -2, Gravity.CENTER))
        panel.addView(glowNotice, LinearLayout.LayoutParams(-1, -2))
        panel.addView(headerBox, LinearLayout.LayoutParams(-1, -2))
        panel.addView(rule(), ruleParams())
        panel.addView(rows, LinearLayout.LayoutParams(-1, -2))
        panel.addView(nextStep, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        panel.addView(detailAction, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        panel.addView(rule(), ruleParams())
        panel.addView(notes, LinearLayout.LayoutParams(-1, -2))
        column.addView(panel, LinearLayout.LayoutParams(-1, -2))
        addView(action, LayoutParams(-1, dp(48), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL))
        scroll.setOnScrollChangeListener { _, _, _, _, _ ->
            if (lastModel?.microphoneSettings != null && showingSettings != panelInView()) updateAction()
        }
        scroll.setOnGenericMotionListener { _, event ->
            if (event.action == MotionEvent.ACTION_SCROLL && event.isFromSource(InputDevice.SOURCE_ROTARY_ENCODER)) {
                val amount = -event.getAxisValue(MotionEvent.AXIS_SCROLL) * ViewConfiguration.get(context).scaledVerticalScrollFactor
                scroll.scrollBy(0, amount.toInt())
                true
            } else false
        }
        scroll.requestFocus()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        val inset = (h * .10f).toInt()
        val controlHeight = maxOf(dp(48), (dp(24) * resources.configuration.fontScale).toInt() + dp(12))
        // A round screen is narrowest where the panel's corners pass; keep text inside the circle.
        val side = (w * .11f).toInt()
        (action.layoutParams as LayoutParams).apply {
            width = (w * .60f).toInt(); height = controlHeight; bottomMargin = inset
        }
        (scroll.layoutParams as LayoutParams).apply { bottomMargin = inset + controlHeight + dp(8) }
        (overview.layoutParams as LinearLayout.LayoutParams).apply { height = h - inset - controlHeight - dp(8) }
        (pill.layoutParams as LayoutParams).apply { width = LayoutParams.WRAP_CONTENT; gravity = Gravity.CENTER or Gravity.BOTTOM; bottomMargin = dp(10) }
        pillText.maxWidth = (w * .62f).toInt()
        (panel.layoutParams as LinearLayout.LayoutParams).apply { setMargins(side, dp(4), side, (h * .14f).toInt()) }
        // A long word in the headline is set smaller, not broken, but never smaller than the line under it.
        val fullSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, headerTextSizeSp, resources.displayMetrics)
        val paint = Paint(header.paint).apply { textSize = fullSize }
        // Letters don't scale exactly with the size, so leave a little over.
        val room = w - 2 * side - panel.paddingLeft - panel.paddingRight - dp(2)
        // A running time ("10h 5m") keeps to one line, so no number is parted from its unit.
        val widest = if (lastModel?.headerSub != null) kotlin.math.ceil(paint.measureText(header.text.toString())) else longestWord(header.text, paint)
        val fitted = headlineSize(fullSize, headerSub.textSize, room, widest)
        if (header.textSize != fitted) header.setTextSize(TypedValue.COMPLEX_UNIT_PX, fitted)
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }

    internal fun show(model: WatchFaceModel) {
        if (model == lastModel && ambient == lastAmbient) return
        lastModel = model
        lastAmbient = ambient
        if (style != model.controlStyle) {
            style = model.controlStyle
            when (model.controlStyle) {
                WatchControlStyle.START, WatchControlStyle.DETAILS -> {
                    action.background = rounded(ORANGE, 28f); action.setTextColor(ORANGE_INK)
                }
                WatchControlStyle.STOP -> {
                    action.background = rounded(CONTROL_QUIET, 28f).apply { setStroke(dp(1), HAIRLINE) }
                    action.setTextColor(CREAM)
                }
            }
        }
        updateAction()
        action.stateDescription = model.headerSpoken
        action.tooltipText = null

        val pillVisible = !ambient && model.pill != null
        pill.visibility = if (pillVisible) View.VISIBLE else View.GONE
        if (model.pill != null) {
            setIfChanged(pillText, model.pill)
            pill.contentDescription = model.pill
        }

        // The pill already names the missing permission. Lead the panel with the remedy.
        setIfChanged(header, model.header)
        header.gravity = if (model.microphoneSettings != null) Gravity.CENTER else Gravity.START
        val targetHeaderSp = when {
            model.microphoneSettings != null -> 13f
            model.headerSub != null -> 30f
            else -> 18f
        }
        if (headerTextSizeSp != targetHeaderSp) {
            headerTextSizeSp = targetHeaderSp
            header.textSize = targetHeaderSp
        }
        headerSub.visibility = if (model.headerSub == null) View.GONE else View.VISIBLE
        model.headerSub?.let { setIfChanged(headerSub, it) }
        headerBox.contentDescription = model.headerSpoken

        if (rows.childCount != model.rows.size) {
            rows.removeAllViews()
            model.rows.forEach { _ -> rows.addView(row(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(3) }) }
        }
        val copy = AndroidWatchCopy.from(context)
        model.rows.forEachIndexed { i, (label, value) ->
            val line = rows.getChildAt(i) as FactRow
            setIfChanged(line.label, label)
            setIfChanged(line.value, value)
            line.contentDescription = copy.text(WatchMessage.ROW_SPOKEN, label, value)
        }

        nextStep.visibility = if (model.nextStep == null) View.GONE else View.VISIBLE
        model.nextStep?.let { setIfChanged(nextStep, it) }

        if (notes.childCount != model.notes.size) {
            notes.removeAllViews()
            model.notes.forEachIndexed { i, _ ->
                notes.addView(text(12f, CALM), LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(6) })
            }
        }
        model.notes.forEachIndexed { i, note -> setIfChanged(notes.getChildAt(i) as TextView, note) }
    }

    fun setAmbient(value: Boolean, lowBit: Boolean = false, burnIn: Boolean = false) {
        sky.lowBitAmbient = lowBit
        sky.burnInProtection = burnIn
        ambient = value
        sky.ambient = value
        updateAmbient()
        action.visibility = if (value) View.GONE else View.VISIBLE
        scroll.visibility = if (value) View.GONE else View.VISIBLE
        revealIfReady()
    }

    // A save may finish in ambient mode or behind a later glow. Never move the
    // face while covered, or reset the reading position on a status refresh.
    internal fun setGlowOpen(open: Boolean) {
        glowOpen = open
        revealIfReady()
    }

    internal fun showGlowNotice(message: WatchMessage) {
        // Keep both failures if a retry fails before a save is acknowledged.
        when (message) {
            WatchMessage.GLOW_SAVE, WatchMessage.GLOW_FULL -> saveWarning = message
            else -> entryWarning = message
        }
        revealWarning = true
        revealIfReady()
    }

    private fun revealIfReady() {
        // The visible watch activity can lack window focus, including
        // just after closing a scene. Render for the next look regardless.
        if (!revealWarning || ambient || glowOpen) return
        val message = warning ?: return
        revealWarning = false
        val copy = AndroidWatchCopy.from(context)
        // Replace the button too. A tap begun on a previous warning must
        // never dismiss a save error that arrived while the finger was down.
        glowNotice.removeAllViews()
        val body = text(14f, ALERT).apply {
            accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
            text = copy.text(message)
            gravity = Gravity.CENTER
        }
        val ok = panelButton().apply {
            visibility = VISIBLE
            text = copy.text(WatchMessage.GLOW_OK)
            setOnClickListener {
                if (parent !== glowNotice || warning != message) return@setOnClickListener
                if (saveWarning != null) saveWarning = null else entryWarning = null
                if (warning != null) {
                    revealWarning = true
                    revealIfReady()
                    return@setOnClickListener
                }
                glowNotice.visibility = GONE
                glowNotice.removeAllViews()
                scroll.requestFocus()
                scroll.scrollTo(0, 0)
            }
        }
        glowNotice.addView(body, LinearLayout.LayoutParams(-1, -2))
        glowNotice.addView(ok, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        glowNotice.addView(rule(), ruleParams())
        glowNotice.visibility = VISIBLE
        glowNotice.post {
            if (ok.parent === glowNotice) {
                // Keep the opening line below the narrow top of a round screen.
                scroll.scrollTo(0, overview.height - (height * .12f).toInt())
            }
        }
    }

    private fun panelInView() = overview.height > 0 && scroll.scrollY >= overview.height / 2

    private fun updateAction() {
        val model = lastModel ?: return
        val settingsLabel = model.microphoneSettings?.takeIf { panelInView() }
        val settings = settingsLabel != null
        if (showingSettings != settings) {
            showingSettings = settings
            if (settings) {
                action.setAutoSizeTextTypeUniformWithConfiguration(10, 16, 1, TypedValue.COMPLEX_UNIT_SP)
            } else {
                action.setAutoSizeTextTypeWithDefaults(TextView.AUTO_SIZE_TEXT_TYPE_NONE)
                action.textSize = 16f
            }
        }
        val label = settingsLabel ?: model.controlLabel
        setIfChanged(action, label)
        if (action.contentDescription != label) action.contentDescription = label
    }

    fun atTop() = scroll.scrollY == 0
    fun openDetails() {
        scroll.smoothScrollTo(0, overview.height)
    }
    fun setDetailAction(label: String?, onClick: (() -> Unit)? = null) {
        detailAction.visibility = if (label == null || onClick == null) View.GONE else View.VISIBLE
        if (label != null) setIfChanged(detailAction, label)
        detailAction.setOnClickListener { onClick?.invoke() }
    }
    fun updateAmbient() {
        contentDescription = if (ambient) watchTimeNow(context) else null
        sky.invalidate()
    }

    private fun row() = FactRow(
        label = text(13f, CALM).apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO },
        value = text(13f, CREAM).apply {
            gravity = Gravity.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum"
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        },
        gap = dp(8),
    ).apply { isFocusable = true }

    /** A label beside its value. A long value wraps to leave the label whole words, or goes under it when it can't. */
    private inner class FactRow(val label: TextView, val value: TextView, private val gap: Int) : LinearLayout(context) {
        init {
            addView(label, LayoutParams(0, -2, 1f))
            addView(value, LayoutParams(-2, -2).apply { marginStart = gap })
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val rowWidth = MeasureSpec.getSize(widthMeasureSpec)
            val shared = (rowWidth - gap).coerceAtLeast(0)
            val labelWord = longestWord(label.text, label.paint).toInt()
            val valueWord = longestWord(value.text, value.paint).toInt()
            val labelFull = kotlin.math.ceil(label.paint.measureText(label.text.toString())).toInt()
            val valueFull = kotlin.math.ceil(value.paint.measureText(value.text.toString())).toInt()
            val room = rowWidth - gap - labelWord
            // Stack when the words cannot share a row, or when both label and value exceed 60% of
            // the row width (languages without spaces otherwise report short break chunks and crush
            // the label into a narrow column).
            val stacked = valueWord > room || (labelFull > shared * 0.6f && valueFull > shared * 0.6f)
            orientation = if (stacked) VERTICAL else HORIZONTAL
            (label.layoutParams as LayoutParams).apply { width = if (stacked) -1 else 0; weight = if (stacked) 0f else 1f }
            (value.layoutParams as LayoutParams).apply {
                width = if (stacked) -1 else -2
                if (stacked) {
                    setMargins(0, 0, 0, 0)
                } else {
                    marginStart = gap
                }
            }
            value.gravity = if (stacked) Gravity.START else Gravity.END
            val most = if (stacked) Int.MAX_VALUE else room
            if (value.maxWidth != most) value.maxWidth = most
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
    private fun longestWord(text: CharSequence, paint: Paint) =
        wholeWords(text.toString(), paint.textLocale).maxOfOrNull { kotlin.math.ceil(paint.measureText(it)) } ?: 0f
    private fun rule() = View(context).apply { setBackgroundColor(HAIRLINE); importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    private fun ruleParams() = LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(9); bottomMargin = dp(7) }
    private fun text(size: Float, color: Int) = TextView(context).apply {
        keepKoreanWords()
        textSize = size
        setTextColor(color)
    }
    private fun setIfChanged(view: TextView, value: String) { if (view.text.toString() != value) view.text = value }
    private fun dp(value: Int) = kotlin.math.ceil(value * resources.displayMetrics.density).toInt()
    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color); cornerRadius = radius * resources.displayMetrics.density
    }

    private companion object {
        // The watch face's usage tokens (wrist up), shared with the Apple Watch app.
        const val CREAM = 0xfff4eee4.toInt()
        const val CALM = 0xffd9d9e1.toInt()
        const val ALERT = 0xfffecec7.toInt()
        const val ALERT_DOT = 0xffff6b5e.toInt()
        const val UNDERLAY = 0xf22e241c.toInt()
        const val CONTROL_QUIET = 0xff2e241c.toInt()
        const val HAIRLINE = 0x47d9d9e1
        const val ORANGE = 0xffe8913a.toInt()
        const val ORANGE_INK = 0xff1e1610.toInt()
    }
}

/**
 * The headline's size: [full], or less so [longestWord] (its width at that size) fits in [room],
 * down to [least]. A word too long even then wraps.
 */
internal fun headlineSize(full: Float, least: Float, room: Int, longestWord: Float): Float =
    if (longestWord <= room) full else (full * room / longestWord).coerceIn(minOf(least, full), full)

internal fun TextView.keepKoreanWords() {
    val locale = watchLocalizedResources(context).configuration.locales[0] ?: return
    textLocale = locale
    if (locale.language != "ko") return
    if (android.os.Build.VERSION.SDK_INT >= 33) {
        lineBreakWordStyle = android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE
    }
}
