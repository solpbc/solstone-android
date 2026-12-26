// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.*
import androidx.core.graphics.drawable.RoundedBitmapDrawableFactory
import app.solstone.core.i18n.wholeWords
import app.solstone.core.observer.WatchGlow
import app.solstone.core.observer.WatchNote

/** The note is kept in the journal, so the catalog's invisible direction marks around the owner's word come off. */
internal fun composedNote(text: String) = text.filterNot { it == '\u2068' || it == '\u2069' }

internal class GlowMenu(
    context: Context,
    private val words: List<WatchGlow.Word>,
    private val recent: List<WatchNote>,
    private val voice: (() -> Unit)?,
    private val access: Pair<String, () -> Unit>? = null,
    private val notice: String? = null,
    private val choose: (WatchNote) -> Unit,
) : ScrollView(context) {
    private val copy = AndroidWatchCopy.from(context)
    private val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val path = mutableListOf<TapChoice>()
    private val icons = intArrayOf(R.drawable.glow_heart, R.drawable.glow_activity, R.drawable.glow_flag, R.drawable.glow_lightbulb)
    private val side = context.resources.displayMetrics.widthPixels
    private val unit = context.resources.displayMetrics.density
    private val margin = (2 * unit).toInt()
    private val rowHeight = maxOf((side * .28f).toInt(), (46 * unit).toInt())
    private val inset = (side * if (resources.configuration.isScreenRound) .135 else .07).toInt()

    init {
        addView(column, LayoutParams(-1, -2))
        isFocusableInTouchMode = true
        setOnGenericMotionListener { _, event ->
            if (event.action != MotionEvent.ACTION_SCROLL) false else {
                scrollBy(0, (-event.getAxisValue(MotionEvent.AXIS_SCROLL) *
                    ViewConfiguration.get(context).scaledVerticalScrollFactor).toInt())
                true
            }
        }
        showChoices()
    }

    fun back(): Boolean {
        if (path.isEmpty()) return false
        path.removeAt(path.lastIndex)
        showChoices()
        return true
    }

    private fun button(label: String, action: () -> Unit) = TextView(context).apply {
        keepKoreanWords()
        // The mark that more follows stays on its word's line.
        text = label.replace(" …", "\u00A0…")
        textSize = 12f
        setTextColor(Color.WHITE)
        setPadding(margin * 2, margin, margin * 2, margin)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            setColor(0xB92B3038.toInt())
            cornerRadius = unit * 13
            setStroke(1, 0x44ffffff)
        }
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun pill(label: String) = TextView(context).apply {
        keepKoreanWords()
        text = label
        textSize = 11f
        setTextColor(0xffd5dbe5.toInt())
        setPadding(margin * 2, margin * 2, margin * 2, margin * 2)
        gravity = Gravity.CENTER
        background = GradientDrawable().apply {
            setColor(0x9920252C.toInt())
            cornerRadius = unit * 13
            setStroke(1, 0x33ffffff)
        }
    }

    private fun line(view: View) {
        column.addView(view, LinearLayout.LayoutParams(-1, -2).apply {
            setMargins(inset, margin, inset, margin)
        })
        view.minimumHeight = (unit * 40).toInt()
    }

    private fun showChoices() {
        column.removeAllViews()
        val parent = path.lastOrNull()
        val list = parent?.children ?: categories
        val top = if (parent != null) .06 else if (access != null || notice != null) .12 else .18
        column.setPadding(0, (side * top).toInt(), 0, side / 5)
        if (parent == null) {
            access?.let { line(button(it.first, it.second)) }
            notice?.let { line(pill(it)) }
        }
        if (parent != null) line(button("‹  " + copy.text(parent.label)) { back() }.apply {
            contentDescription = copy.text(WatchMessage.GLOW_BACK)
        })
        val parts = path.map { it.label.name.removePrefix("GLOW_NOTE_").lowercase() }
        fun choice(item: TapChoice) = button(copy.text(item.label)) {
            if (item.children.isEmpty()) choose(WatchNote(copy.text(item.note), parts + item.label.name.removePrefix("GLOW_NOTE_").lowercase()))
            else {
                path.add(item)
                showChoices()
            }
        }
        // Two to a row while every word fits its tile, so none is broken; otherwise a line each.
        val wordRoom = side / 2 - inset - margin * 6
        for ((index, pair) in list.take(4).chunked(2).withIndex()) {
            val tiles = pair.mapIndexed { i, item ->
                choice(item).apply { if (parent == null) setCompoundDrawablesWithIntrinsicBounds(0, icons[index * 2 + i], 0, 0) }
            }
            if (tiles.any { tile -> wholeWords(tile.text.toString(), tile.textLocale).any { tile.paint.measureText(it) > wordRoom } }) {
                tiles.forEach(::line)
                continue
            }
            val row = LinearLayout(context)
            column.addView(row, LinearLayout.LayoutParams(-1, -2).apply { setMargins(inset, 0, inset, 0) })
            tiles.forEach { tile ->
                tile.minimumHeight = rowHeight
                row.addView(tile, LinearLayout.LayoutParams(0, -1, 1f).apply {
                    setMargins(margin, margin, margin, margin)
                })
            }
        }
        if (parent?.template != null) {
            words.filter { it.kind == parent.kind }.forEach { word ->
                val label = parent.row?.let { copy.text(it, word.display) } ?: word.display
                val tile = button(label) { choose(WatchNote(composedNote(copy.text(parent.template, word.display)), parts, word.kind, word.display)) }
                if (word.kind == "person") {
                    val photo = word.photo?.let {
                        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(it, 0, it.size, info)
                        if (info.outWidth == 96 && info.outHeight == 96) BitmapFactory.decodeByteArray(it, 0, it.size) else null
                    }
                    if (photo == null) {
                        val initials = word.display.split(" ")
                            .filter { it.isNotEmpty() }
                            .take(2)
                            .joinToString("") { String(Character.toChars(it.codePointAt(0))) }
                            .uppercase()
                        tile.text = "$initials   $label"
                        tile.contentDescription = label
                    } else {
                        val icon = RoundedBitmapDrawableFactory.create(resources, photo)
                        icon.isCircular = true
                        icon.setBounds(0, 0, (unit * 24).toInt(), (unit * 24).toInt())
                        tile.setCompoundDrawablesRelative(icon, null, null, null)
                    }
                }
                line(tile)
            }
        }
        list.drop(4).forEach { line(choice(it)) }
        if (parent == null && recent.isNotEmpty()) {
            column.addView(TextView(context).apply {
                keepKoreanWords()
                text = copy.text(WatchMessage.GLOW_RECENT)
                textSize = 11f
                gravity = Gravity.CENTER
                setTextColor(0xffd5dbe5.toInt())
            })
            recent.forEach { note -> line(button(note.text) { choose(note.copy(recent = true)) }) }
        }
        voice?.let { line(button(copy.text(WatchMessage.GLOW_VOICE), it)) }
        scrollTo(0, 0)
        requestFocus()
    }
}
