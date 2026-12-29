// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import androidx.compose.ui.graphics.toArgb
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.phone.TILE_LOADING_MS
import app.solstone.observer.formfactor.phone.secondaryInk
import app.solstone.observer.formfactor.phone.shellColors
import app.solstone.observer.formfactor.phone.R as FormR

/**
 * The same tile view on the journal's side of the window, with Home beside it. It is in the app's own task,
 * and its window covers that side alone, so Home stays in sight and takes its own touches. It looks like the
 * app's other pages there: their ground, their bar and their X.
 */
class WebTileSideActivity : WebTileActivity() {
    private val showSpinner = Runnable { spinner.visibility = View.VISIBLE }
    private var drawn = false
    private var escaping = false
    private var home: Messenger? = null
    private var inFront = false
    private var toldLeft = false
    private var toldUp = false

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        title = intent.getStringExtra(EXTRA_NAME)
        shapeBar()
        color()
        place(intent)
    }

    override fun onNewIntent(intent: Intent) {
        // A fold or a resize moves this window and touches nothing else.
        if (intent.hasExtra(EXTRA_TOKEN) || intent.hasExtra(EXTRA_NOTICE)) super.onNewIntent(intent)
        place(intent)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        color()
    }

    /**
     * The keys are the tile's while it is open, so they must always get the owner out. A page can keep Escape
     * for itself, and many keyboards have no Back key: here Escape closes the tile before the page hears of it.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode != KeyEvent.KEYCODE_ESCAPE) return super.dispatchKeyEvent(event)
        if (event.action == KeyEvent.ACTION_DOWN) {
            escaping = true
        } else if (escaping) {
            escaping = false
            if (!event.isCanceled) finish()
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        if (toldLeft) tellHome(LEFT_NO_MORE)
    }

    override fun onPause() {
        inFront = false
        // A new intent, as for a fold, pauses and resumes a window in one go. That isn't leaving.
        if (!isFinishing && !isChangingConfigurations) root.post { if (!inFront && !isFinishing) tellHome(LEFT) }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || toldUp) return
        toldUp = true
        tellHome(UP)
    }

    private fun tellHome(what: Int) {
        if (what != UP) toldLeft = what == LEFT
        // With the app gone there is no unlock left to end.
        runCatching { home?.send(Message.obtain(null, what)) }
    }

    override fun onDestroy() {
        spinner.removeCallbacks(showSpinner)
        super.onDestroy()
    }

    /** Where the right side is, in the app's window. Nothing given: the window has one side, so all of it. */
    private fun place(intent: Intent) {
        IntentCompat.getParcelableExtra(intent, EXTRA_HOME, Messenger::class.java)?.let { home = it }
        val side = Rect.unflattenFromString(intent.getStringExtra(EXTRA_SIDE).orEmpty())
        window.setGravity(Gravity.TOP or Gravity.LEFT)
        window.attributes = window.attributes.apply {
            x = side?.left ?: 0
            y = side?.top ?: 0
        }
        window.setLayout(side?.width() ?: ViewGroup.LayoutParams.MATCH_PARENT, side?.height() ?: ViewGroup.LayoutParams.MATCH_PARENT)
        // Beside Home it closes with the X of every page there. Alone it goes back, as a tile does today.
        back.setImageResource(if (side != null) FormR.drawable.phone_close else R.drawable.web_tile_back)
        back.contentDescription = phoneText(if (side != null) "android.journal.close" else "android.webtile.bar.back")
    }

    private fun shapeBar() {
        val dp = resources.displayMetrics.density
        bar.minimumHeight = (64 * dp).toInt()
        bar.setPaddingRelative((4 * dp).toInt(), 0, (4 * dp).toInt(), 0)
        (titleView.parent as View).layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { marginStart = (4 * dp).toInt() }
        ViewCompat.setAccessibilityHeading(titleView, true)
        titleView.typeface = resources.getFont(FormR.font.comfortaa_bold)
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        originView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
    }

    private fun color() {
        val colors = shellColors(this)
        val ink = colors.onSurface.toArgb()
        root.setBackgroundColor(colors.background.toArgb())
        titleView.setTextColor(ink)
        noticeView.setTextColor(ink)
        originView.setTextColor(colors.secondaryInk.toArgb())
        for (button in listOf(back, moreButton)) {
            button.imageTintList = ColorStateList.valueOf(ink)
            // The circle around a button of the app's other pages. The theme's own is wide enough to cover the
            // name. Android draws focus somewhat lighter than this color, close to the 0.1 of those pages.
            (button.background.mutate() as? RippleDrawable)?.apply {
                radius = (20 * resources.displayMetrics.density).toInt()
                setColor(ColorStateList.valueOf(colors.onSurface.copy(alpha = 0.125f).toArgb()))
            }
        }
        spinner.indeterminateTintList = ColorStateList.valueOf(colors.primary.toArgb())
        WindowCompat.getInsetsController(window, root).isAppearanceLightStatusBars =
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK != Configuration.UI_MODE_NIGHT_YES
    }

    private fun nameTheTile() {
        val name = barText(intent.getStringExtra(EXTRA_NAME).orEmpty())
        titleView.text = name
        titleView.setPadding(0, roomForMarks(name), 0, 0)
        val origin = intent.getStringExtra(EXTRA_ORIGIN)
        originView.text = origin?.let(::barText) ?: ""
        originView.visibility = if (origin == null) View.GONE else View.VISIBLE
    }

    /** A Vietnamese capital with two marks, like the first letter of "Ẩm thực", is taller than the typeface's own line. */
    private fun roomForMarks(name: String): Int {
        if (name.none { it in '\u1EA0'..'\u1EF9' }) return 0
        val ink = Rect().also { titleView.paint.getTextBounds(name, 0, name.length, it) }
        return (titleView.paint.fontMetricsInt.top - ink.top).coerceAtLeast(0)
    }

    override fun showLoading() {
        super.showLoading()
        nameTheTile()
        // Counted from when the owner asked, so the wait before this window came counts too.
        waitFrom(intent.getLongExtra(EXTRA_ASKED, SystemClock.uptimeMillis()))
    }

    private fun waitFrom(asked: Long) {
        drawn = false
        spinner.visibility = View.INVISIBLE
        spinner.removeCallbacks(showSpinner)
        spinner.postDelayed(showSpinner, (asked + TILE_LOADING_MS - SystemClock.uptimeMillis()).coerceAtLeast(0))
    }

    internal override fun showNotice(notice: WebTileNotice) {
        spinner.removeCallbacks(showSpinner)
        super.showNotice(notice)
        nameTheTile()
    }

    /** A web view is white until its page draws. The app's ground stays until then. */
    override fun pageMounted() {
        rootContainer.alpha = 0f
        if (drawn) waitFrom(SystemClock.uptimeMillis()) // the owner reloaded it
    }

    override fun pageDrawn() {
        drawn = true
        spinner.removeCallbacks(showSpinner)
        spinner.visibility = View.GONE
        rootContainer.alpha = 1f
    }

    companion object {
        const val EXTRA_SIDE = "app.solstone.phone.webtile.SIDE"
        const val EXTRA_NAME = "app.solstone.phone.webtile.NAME"
        const val EXTRA_ORIGIN = "app.solstone.phone.webtile.ORIGIN"
        const val EXTRA_ASKED = "app.solstone.phone.webtile.ASKED"
        /** Told [LEFT] when something else is over the tile, [LEFT_NO_MORE] when the owner is back at it, and [UP] once. */
        const val EXTRA_HOME = "app.solstone.phone.webtile.HOME"
        const val LEFT = 1
        const val LEFT_NO_MORE = 2
        const val UP = 3
        /** The oldest Android this was tried on. Older ones keep the full screen. */
        const val MIN_SDK = 35
    }
}
