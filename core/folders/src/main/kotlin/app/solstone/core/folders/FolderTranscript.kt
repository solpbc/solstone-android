// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

private val roles = setOf("you", "user", "assistant", "human", "system", "chatgpt", "claude", "gemini")

private val ircRow = Regex("""^[0-9]{2}:[0-5][0-9](?::[0-5][0-9])?\s+<[ @+%~&]?([^>\s]{1,40})>\s+\S.*$""")
private val ircEvent = Regex("""^[0-9]{2}:[0-5][0-9](?::[0-5][0-9])?\s+-!- .+$""")
private val otterHeader = Regex("""(?:[^:]{1,60}?\s{2,})?[0-9]{1,3}:[0-5][0-9](?::[0-5][0-9])?""")

private fun textExportLayout(text: String): Boolean {
    val lines = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(257).toList()
    val speakers = mutableSetOf<String>()
    val ircSpeakers = mutableSetOf<String>()
    var ircTurns = 0
    var ircContext = 0
    for ((idx, line) in lines.take(256).withIndex()) {
        val roleLine = line.trimStart('#').trimStart()
        val role = roleLine.substringBefore(':').trim('*').lowercase()
        val hasBody = roleLine.substringAfter(':', "").trim('*', ' ').isNotEmpty() ||
            line.startsWith('#') && lines.getOrNull(idx + 1)?.startsWith('#') == false
        if (':' in roleLine && role in roles && hasBody) speakers.add(role)
        val irc = ircRow.matchEntire(line)
        if (irc != null) {
            ircTurns++
            ircSpeakers.add(irc.groupValues[1])
        } else if (line.startsWith("--- Log ") || line.startsWith("--- Day changed ") || ircEvent.matches(line)) {
            ircContext++
        }
    }
    if (speakers.size >= 2 || (ircTurns >= 3 && ircSpeakers.size >= 2 && (ircTurns + ircContext) * 3 >= lines.size * 2)) return true
    val tail = text.trimEnd().takeLast(2048).lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList().takeLast(3)
    val border = "=".repeat(62)
    if (lines.size >= 9 && lines.first() == border && lines[1].startsWith("Guild: ") &&
        lines[2].startsWith("Channel: ") && tail.size == 3 && tail.last() == border && tail.first() == border &&
        tail[1].startsWith("Exported ") && tail[1].endsWith(" message(s)") &&
        lines.drop(3).any { it.startsWith('[') && "] " in it }) return true
    if (tail.lastOrNull() != "Transcribed by https://otter.ai") return false
    var turns = 0
    var hasBody = false
    for (line in lines.takeWhile { it != "Transcribed by https://otter.ai" }) {
        if (otterHeader.matches(line)) {
            if (turns > 0 && !hasBody) return false
            turns++
            hasBody = false
        } else if (turns == 0) {
            return false
        } else {
            hasBody = true
        }
    }
    return turns >= 2 && hasBody
}

internal object StructuredExport {
    // A failed class initializer would prevent retry until process restart.
    private val loaded by lazy { System.loadLibrary("solstone_mobile") }

    fun read(format: Int, bytes: ByteArray): Int {
        loaded
        return recognize(format, bytes)
    }

    private external fun recognize(format: Int, bytes: ByteArray): Int
}

internal enum class Layout { NO_MATCH, TRANSCRIPT, UNREADABLE, FAILED }

internal fun transcriptLayout(ext: String, bytes: ByteArray?): Layout {
    if (ext == "vtt" || ext == "srt") return Layout.TRANSCRIPT
    if (bytes == null || bytes.size > MAX_STRUCTURED_EXPORT_BYTES) return Layout.NO_MATCH
    val format = when (ext) {
        "json" -> 1
        "csv" -> 2
        "tsv" -> 3
        "html" -> 4
        "txt", "md", "markdown", "log" -> {
            val text = decodeStrictUtf8(bytes)?.removePrefix("\uFEFF") ?: return Layout.NO_MATCH
            return if (textExportLayout(text)) Layout.TRANSCRIPT else Layout.NO_MATCH
        }
        else -> return Layout.NO_MATCH
    }
    return try {
        when (StructuredExport.read(format, bytes)) {
            0 -> Layout.NO_MATCH
            1 -> Layout.TRANSCRIPT
            2 -> Layout.UNREADABLE
            else -> Layout.FAILED
        }
    } catch (_: LinkageError) {
        Layout.FAILED
    }
}
