// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.core.i18n

import java.text.BreakIterator
import java.util.Locale

/**
 * Every place a line of [text] may end without breaking a word, by the platform's own rules (on
 * Android, ICU's). Thai, Burmese, Chinese and Japanese don't put spaces between words, so looking
 * for spaces takes a whole phrase for one long word. A hyphenated word stays one word (`last-minute`).
 */
fun wordSafeBreaks(text: String, locale: Locale): List<Int> {
    val lines = BreakIterator.getLineInstance(locale).apply { setText(text) }
    return generateSequence { lines.next().takeIf { it != BreakIterator.DONE } }
        .filter { end ->
            end == text.length || (text[end - 1] != '-' &&
                (locale.language != "ko" || text[end - 1].isWhitespace()))
        }
        .toList()
}

/** The words of [text], each with its punctuation and without the spaces around it. */
fun wholeWords(text: String, locale: Locale): List<String> =
    (listOf(0) + wordSafeBreaks(text, locale))
        .zipWithNext { from, to -> text.substring(from, to).trim() }
        .filter { it.isNotEmpty() }
