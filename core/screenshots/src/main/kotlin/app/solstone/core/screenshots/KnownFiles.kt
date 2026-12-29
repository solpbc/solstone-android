// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.screenshots

import java.net.URLDecoder
import java.net.URLEncoder

/**
 * What an earlier folder read already settled about one file, so a check does not open it again.
 * A folder of thousands of photos or screenshots is otherwise read whole on every app open and
 * every background check. A file whose size or change time moved is read again.
 */
data class KnownFile(val documentId: String, val size: Long, val modifiedMs: Long, val verdict: KnownVerdict)

sealed interface KnownVerdict {
    /** The file carries no screenshot record; that cannot change while the bytes do not. */
    data object NotScreenshot : KnownVerdict

    /** This exact file is already in the journal paired now. A new pairing forgets it. */
    data object InJournal : KnownVerdict

    /** Immutable screenshot header facts parsed from this exact `(size, modifiedMs)` file. */
    data class Header(
        val kind: ShotKind,
        val localDateTime: String?,
        val offset: String?,
        val end: ShotEnd?,
    ) : KnownVerdict
}

/** The verdict that still holds for a listed file, or null when it must be read. */
fun knownVerdict(known: KnownFile?, size: Long?, modifiedMs: Long?): KnownVerdict? {
    if (known == null || size == null || modifiedMs == null) return null
    return if (known.size == size && known.modifiedMs == modifiedMs) known.verdict else null
}

fun encodeKnown(files: Collection<KnownFile>): String = buildString {
    for (f in files) {
        when (val v = f.verdict) {
            KnownVerdict.NotScreenshot ->
                appendLine("${enc(f.documentId)}\t${f.size}\t${f.modifiedMs}\tnot")
            KnownVerdict.InJournal ->
                appendLine("${enc(f.documentId)}\t${f.size}\t${f.modifiedMs}\tin")
            is KnownVerdict.Header ->
                appendLine(
                    "${enc(f.documentId)}\t${f.size}\t${f.modifiedMs}\thdr\t${v.kind.name}\t" +
                        "${enc(v.localDateTime.orEmpty())}\t${enc(v.offset.orEmpty())}\t${v.end?.name.orEmpty()}",
                )
        }
    }
}

fun decodeKnown(text: String): Map<String, KnownFile> {
    val out = linkedMapOf<String, KnownFile>()
    for (line in text.lineSequence()) {
        val f = line.split('\t')
        if (f.size < 4) continue
        val size = f[1].toLongOrNull() ?: continue
        val modified = f[2].toLongOrNull() ?: continue
        val verdict = when (f[3]) {
            "not" -> KnownVerdict.NotScreenshot
            // A line written before the record was journal-free names a journal, maybe an earlier
            // one. It proves nothing about the journal paired now, so that file is read again.
            "in" -> if (f.size == 4) KnownVerdict.InJournal else continue
            "hdr" -> {
                if (f.size != 8) continue
                val kind = runCatching { ShotKind.valueOf(f[4]) }.getOrNull() ?: continue
                val localDateTime = decOrNull(f[5])?.ifEmpty { null } ?: if (f[5].isEmpty()) null else continue
                val offset = decOrNull(f[6])?.ifEmpty { null } ?: if (f[6].isEmpty()) null else continue
                val end = if (f[7].isEmpty()) {
                    null
                } else {
                    runCatching { ShotEnd.valueOf(f[7]) }.getOrNull() ?: continue
                }
                KnownVerdict.Header(kind, localDateTime, offset, end)
            }
            else -> continue
        }
        val id = decOrNull(f[0]) ?: continue
        out[id] = KnownFile(id, size, modified, verdict)
    }
    return out
}

private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun decOrNull(value: String): String? = runCatching { URLDecoder.decode(value, "UTF-8") }.getOrNull()
