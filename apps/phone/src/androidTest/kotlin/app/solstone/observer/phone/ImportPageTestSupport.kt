// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals

/**
 * Has an open journal page hand the app one file, and has [deliveredTo] take it. [evaluate] runs a
 * script on that page. Returns the last status the page was told, as `state import_id`.
 */
internal fun importFromPage(deliveredTo: String, receipt: String, evaluate: (String) -> String?): String {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    val context = instrumentation.targetContext
    val document = TestExportDocumentsProvider.documentUri("seekable/sample.txt")
    checkNotNull(context.contentResolver.openOutputStream(document, "wt")).use { it.write("synthetic".encodeToByteArray()) }
    // Answers for the system picker, which is not shown.
    val picker = object : Instrumentation.ActivityMonitor() {
        override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
            if (intent.action != Intent.ACTION_OPEN_DOCUMENT) return null
            return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(document))
        }
    }
    waitUntil("the page and its bridge", 15_000) {
        evaluate("document.readyState !== 'loading' && typeof window.solstoneJournalHost === 'object'") == "true"
    }
    instrumentation.addMonitor(picker)
    try {
        evaluate(
            """window.reply = null; window.told = null;
            window.addEventListener('solstone-journal-host-status', e => window.told = e.detail);
            window.solstoneJournalHost.send({type:'import.pick', id:'sample', area:'quick', accept:['text/plain'],
            multiple:false, context:{}}).then(r => window.reply = r); true""",
        )
        waitUntil("an answer about the picked file", 15_000) { evaluate("window.reply !== null") == "true" }
        assertEquals("\"queued\"", evaluate("window.reply.outcome"))
    } finally {
        instrumentation.removeMonitor(picker)
    }
    val item = checkNotNull(evaluate("window.reply.items[0].item")).trim('"')
    waitUntil("the page to hear of its file", 15_000) { evaluate("window.told ? window.told.item : ''") == "\"$item\"" }
    assertEquals("\"waiting\"", evaluate("window.told.state"))
    ImportIntake.get(context).store.recordDelivered(item, deliveredTo, receipt)
    waitUntil("the page to hear the end", 15_000) {
        evaluate("['delivered', 'gone'].includes(window.told.state)") == "true"
    }
    return checkNotNull(evaluate("window.told.state + ' ' + window.told.import_id")).trim('"')
}
