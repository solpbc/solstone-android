// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import android.text.SpannableString
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ShareSelectionRuntimeTest {
    @Test fun stalledProviderRefusesOnlyItsItemAndReleasesTheStream() {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val intake = ImportIntake.get(context)
        val closed = java.util.concurrent.CountDownLatch(1)
        val completed = java.util.concurrent.CompletableFuture<IntakeOutcome>()
        val stalled = IntakeItem.Stream("paused.txt", "text/plain", "content", null, open = {
            providerStream(200) {
                object : java.io.InputStream() {
                    override fun read(): Int {
                        closed.await()
                        return -1
                    }
                    override fun close() = closed.countDown()
                }
            }
        })
        intake.submit(listOf(stalled, IntakeItem.Text("healthy sibling")), onDone = { completed.complete(it) })
        val result = completed.get(10, java.util.concurrent.TimeUnit.SECONDS)
        try {
            assertEquals(1, result.accepted)
            assertEquals(listOf("paused.txt"), result.refused.map { it.label })
            assertEquals(app.solstone.core.observer.IntakeRefusal.UNREADABLE, result.refused.single().reason)
            assertTrue(closed.await(3, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            result.saved.forEach { intake.store.remove(it.id) }
        }
    }

    @Test fun typedVirtualRenditionsUseTheirOwnFormatAndPermitUnknownLength() {
        val resolver = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val offered = resolver.intakeItemFor(TestExportDocumentsProvider.documentUri("virtual/notebook.native"))
        assertEquals("text/markdown", offered.mime)
        assertEquals(null, offered.reportedSize)
        assertEquals("notebook", offered.displayName)
        assertEquals("virtual note body", offered.open!!.invoke()!!.use { it.readBytes().decodeToString() })
        val absent = resolver.intakeItemFor(TestExportDocumentsProvider.documentUri("virtual/notebook.unsupported"))
        assertEquals(app.solstone.core.observer.IntakeRefusal.UNAVAILABLE_RENDITION, absent.refusal)
        assertEquals(null, absent.open!!.invoke())
    }

    @Test fun mirrorsUseUriIdentityAndClipOnlyFilesAndOrderedTextSurvive() {
        val first = Uri.parse("content://documents/a")
        val second = Uri.parse("content://documents/b")
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").apply {
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(first))
            putCharSequenceArrayListExtra(Intent.EXTRA_TEXT, arrayListOf(SpannableString("first"), "second"))
            clipData = ClipData(ClipDescription("", arrayOf("*/*")), ClipData.Item(first)).apply {
                addItem(ClipData.Item(second))
                addItem(ClipData.Item("first"))
                addItem(ClipData.Item("second"))
            }
        }
        val selection = readSelection(intent)!!
        assertEquals(listOf(first, second), selection.uris)
        assertEquals(listOf("first", "second"), selection.texts.map(CharSequence::toString))
    }

    @Test fun aClipOnlyImageReferencedByRichTextIsKeptAlongsideTheBody() {
        val uri = Uri.parse("content://documents/drawing")
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").apply {
            putExtra(Intent.EXTRA_TEXT, "field drawing")
            clipData = ClipData(ClipDescription("", arrayOf("image/png")), ClipData.Item(uri)).apply {
                addItem(ClipData.Item("field drawing", "before<img src='$uri'>after"))
            }
        }
        val selection = readSelection(intent)!!
        assertEquals(listOf(uri), selection.uris)
        val body = selection.texts.single() as android.text.Spanned
        assertEquals(uri.toString(), body.getSpans(0, body.length, android.text.style.ImageSpan::class.java).single().source)
    }

    @Test fun observedBrowserThumbnailAndSelectionAreOneLink() {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain").apply {
            putExtra(Intent.EXTRA_TEXT, "https://example.org/note")
            putExtra(Intent.EXTRA_SUBJECT, "my page")
            clipData = ClipData(ClipDescription("", arrayOf("text/uri-list")),
                ClipData.Item(Uri.parse("content://com.android.chrome.FileProvider/preview.png")))
        }
        val selection = readSelection(intent)!!
        assertTrue(selection.uris.isEmpty())
        assertEquals(listOf("https://example.org/note"), selection.texts)
        assertEquals("my page", selection.title)
    }
}
