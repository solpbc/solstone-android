// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.i18n.messageDigits
import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.phoneText

import android.content.Intent
import android.net.Uri
import android.os.Process
import android.content.pm.PackageManager
import android.text.Html
import android.os.BadParcelableException
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.os.Bundle
import android.text.format.Formatter
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import app.solstone.core.observer.IntakeDecision
import app.solstone.core.observer.IntakeRefusal
import app.solstone.core.observer.intakeDecision
import app.solstone.observer.formfactor.phone.IntakeRefusalLine
import app.solstone.observer.formfactor.phone.IntakeRefusalReason
import app.solstone.observer.formfactor.phone.PhoneShareSheet
import app.solstone.observer.formfactor.phone.PhoneTheme
import app.solstone.observer.formfactor.phone.ShareSheetItem
import app.solstone.observer.formfactor.phone.ShareSheetState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Where a share to solstone lands. It runs in the sharing app's task, so back returns there,
 * and each share is its own instance. Nothing is copied until the owner taps to add it: any app
 * can address this activity directly, without the system chooser, so the owner's tap is what
 * makes an import theirs.
 */
class ShareToJournalActivity : ComponentActivity() {
    private val model: ShareModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A share is a launch too: nothing is read or offered until the age check clears.
        if (AgeSignalGate.holdsLaunch(this, ::recreate)) return
        if (!model.started) {
            lifecycleScope.launch {
                val pending = withContext(Dispatchers.IO) { readShare(intent) }
                if (pending == null) {
                    finish()
                    return@launch
                }
                model.begin(pending, pending.streams.map { stream ->
                    ShareSheetItem(
                        name = stream.displayName ?: phoneText("android.phone.item"),
                        type = ownerTypeWord(stream.mime),
                        size = stream.reportedSize?.let { messageDigits(Formatter.formatShortFileSize(this@ShareToJournalActivity, it), phoneLocale()) },
                        refusal = (stream.refusal ?: knownRefusal(stream.scheme, stream.mime))?.toLine(),
                    )
                })
            }
        }
        setContent {
            val state by model.state.collectAsState()
            PhoneTheme {
                Surface(color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onSurface) {
                    PhoneShareSheet(
                        state = state,
                        onAdd = { add() },
                        onCancel = { finish() },
                        onDone = { finish() },
                    )
                }
            }
        }
    }

    private fun add() {
        val share = model.share ?: return
        val items = share.items()
        if (!model.startCopy(items.size)) return
        val intake = ImportIntake.get(applicationContext)
        val owner = model
        ShareCopyService.copy(this, share.grants) { release ->
            intake.submit(items, onProgress = owner::progress) { outcome ->
                try { owner.finished(outcome) } finally { release() }
            }
        }
    }

    private fun readShare(intent: Intent?): PendingShare? {
        intent ?: return null
        if ((intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0) return null
        val selection = try {
            readSelection(intent)
        } catch (_: BadParcelableException) {
            null
        } ?: return null
        val resolver = applicationContext.contentResolver
        val grants = mutableListOf<Uri>()
        val streams = selection.uris.map { uri ->
            val authority = uri.authority?.substringAfterLast('@')
            val granted = uri.scheme == "content" && authority != null &&
                packageManager.resolveContentProvider(authority, 0)?.applicationInfo?.uid != Process.myUid() &&
                checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) == PackageManager.PERMISSION_GRANTED
            if (granted) {
                grants.add(uri)
                resolver.intakeItemFor(uri, intent.type.takeIf { selection.uris.size == 1 })
            }
            else IntakeItem.Stream(null, null, null, null)
        }
        val attachments = selection.uris.zip(streams).associate { (uri, stream) -> uri.toString() to stream.displayName }
        val texts = selection.texts.map { renderSharedText(it, attachments) }.filterNot { text ->
            intent.action == Intent.ACTION_SEND && streams.size == 1 && streams[0].displayName == text
        }
        return PendingShare(streams, texts, selection.title, grants)
    }

    /** A refusal the item's type alone already decides, before anything is opened. */
    private fun knownRefusal(scheme: String?, mime: String?): IntakeRefusal? =
        (intakeDecision(scheme, mime, ImportIntake.canConvertHeic) as? IntakeDecision.Refuse)?.reason
}

/** The word an owner knows for a shared item's type; never the media type itself. */
internal fun ownerTypeWord(mime: String?): String {
    val type = mime?.substringBefore(';')?.trim()?.lowercase().orEmpty()
    return when {
        type == "application/pdf" -> phoneText("android.phone.pdf")
        type.startsWith("image/") -> phoneText("android.phone.image")
        type.startsWith("audio/") -> phoneText("android.phone.audio")
        type == "text/plain" -> phoneText("android.phone.text")
        else -> phoneText("android.phone.file")
    }
}

internal data class ShareSelection(val uris: List<Uri>, val texts: List<CharSequence>, val title: String?)

@Suppress("DEPRECATION")
internal fun readSelection(intent: Intent): ShareSelection? {
    if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return null
    val extras = intent.extras
    fun values(value: Any?): List<Any?> = when (value) {
        is List<*> -> value
        is Array<*> -> value.toList()
        null -> emptyList()
        else -> listOf(value)
    }
    fun strings(value: Any?) = values(value).filterIsInstance<CharSequence>().filter(CharSequence::isNotBlank)
    fun rich(html: CharSequence) = Html.fromHtml(html.toString(), Html.FROM_HTML_MODE_COMPACT)
    fun hasImages(text: CharSequence?) = text is android.text.Spanned &&
        text.getSpans(0, text.length, android.text.style.ImageSpan::class.java).isNotEmpty()
    val streams = values(extras?.get(Intent.EXTRA_STREAM)).filterIsInstance<Uri>().toMutableSet()
    val plainTexts = strings(extras?.get(Intent.EXTRA_TEXT))
    val htmlTexts = strings(extras?.get(Intent.EXTRA_HTML_TEXT)).map(::rich)
    val texts = MutableList(maxOf(plainTexts.size, htmlTexts.size)) { i ->
        val html = htmlTexts.getOrNull(i)
        html?.takeIf(::hasImages) ?: plainTexts.getOrNull(i) ?: checkNotNull(html)
    }
    val unmatched = texts.indices.toMutableList()
    val clip = intent.clipData
    val clipUris = mutableSetOf<Uri>()
    for (i in 0 until (clip?.itemCount ?: 0)) {
        val item = clip!!.getItemAt(i)
        if (item.intent != null) continue
        item.uri?.let(clipUris::add)
        val html = item.htmlText?.let(::rich)
        val text = html?.takeIf(::hasImages) ?: item.text?.takeIf(CharSequence::isNotBlank)
            ?: html?.takeIf(CharSequence::isNotBlank) ?: continue
        val spelling = item.text?.toString() ?: text.toString()
        val mirrored = unmatched.firstOrNull { index ->
            (plainTexts.getOrNull(index) ?: texts[index]).toString() == spelling
        }
        if (mirrored == null) texts.add(text) else {
            unmatched.remove(mirrored)
            if (hasImages(text) && !hasImages(texts[mirrored])) texts[mirrored] = text
        }
    }
    // A sender can attach either a chooser thumbnail or the drawing named in its HTML.
    // Inspect all the text alternatives before suppressing a single preview URI.
    val preview = clipUris.singleOrNull()?.takeIf { uri ->
        val text = plainTexts.singleOrNull()?.toString()
        val chromePreview = uri.authority?.substringAfterLast('@') == "com.android.chrome.FileProvider" &&
            clip!!.description.hasMimeType("text/uri-list") && text != null &&
            (text.startsWith("https://") || text.startsWith("http://"))
        intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true &&
            plainTexts.isNotEmpty() && streams.isEmpty() && texts.none(::hasImages) &&
            (clip!!.description.hasMimeType("image/*") || chromePreview)
    }
    streams.addAll(clipUris.filterNot { it == preview })
    if (streams.isEmpty() && texts.isEmpty()) return null
    val title = strings(extras?.get(Intent.EXTRA_SUBJECT)).firstOrNull() ?: strings(extras?.get(Intent.EXTRA_TITLE)).firstOrNull()
    return ShareSelection(streams.toList(), texts, title?.toString())
}

/** Only a position whose image source names a selected item can bind that attachment to a note. */
private fun renderSharedText(text: CharSequence, names: Map<String, String?>): String {
    if (text !is android.text.Spanned) return text.toString()
    val spans = text.getSpans(0, text.length, android.text.style.ImageSpan::class.java)
    val body = StringBuilder(text)
    for (span in spans.sortedByDescending(text::getSpanStart)) {
        val source = span.source ?: continue
        val name = names[source] ?: source.removePrefix("Attachments/").takeIf { it in names.values } ?: continue
        if (!validNoteLeaf(name)) continue
        val path = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        body.replace(text.getSpanStart(span), text.getSpanEnd(span), "![](Attachments/" + path + ")")
    }
    return body.toString()
}

internal data class PendingShare(val streams: List<IntakeItem.Stream>, val texts: List<String>, val title: String?, val grants: List<Uri> = emptyList()) {
    fun items(): List<IntakeItem> {
        val caption = texts.singleOrNull()?.takeIf { it.toByteArray().size <= 256 * 1024 && streams.size == 1 &&
            streams.single().mime?.startsWith("image/") == true }
        if (caption != null && !possibleAttachment(caption)) return listOf(streams.single().copy(caption = caption))
        return streams + texts.map { IntakeItem.Text(it, title.takeIf { texts.size == 1 }) }
    }
}

/** Holds one share across rotation and recreation. */
internal class ShareModel(private val saved: SavedStateHandle) : ViewModel() {
    var share: PendingShare? = null
        private set
    var started = false
        private set
    private val _state = MutableStateFlow<ShareSheetState>(ShareSheetState.Review(emptyList(), null))
    val state: StateFlow<ShareSheetState> = _state

    fun begin(pending: PendingShare, items: List<ShareSheetItem>) {
        share = pending
        started = true
        _state.value = ShareSheetState.Review(
            items = items,
            textPreview = pending.texts.joinToString("\n\n").takeIf { it.isNotEmpty() },
        )
    }

    fun startCopy(total: Int): Boolean {
        val before = _state.value as? ShareSheetState.Review ?: return false
        return before.addable && _state.compareAndSet(before, ShareSheetState.Copying(0, total))
    }

    fun progress(done: Int, total: Int) {
        _state.value = ShareSheetState.Copying(done, total)
    }

    fun finished(outcome: IntakeOutcome) {
        _state.value = ShareSheetState.Done(outcome.accepted, outcome.refused.map { IntakeRefusalLine(it.label, it.reason.toLine()) })
    }
}

internal fun IntakeRefusal.toLine(): IntakeRefusalReason = IntakeRefusalReason.valueOf(name)
