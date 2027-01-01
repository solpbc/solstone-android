// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.Activity
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.view.KeyEvent
import android.view.inspector.WindowInspector
import android.webkit.WebView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkQuery
import app.solstone.core.crypto.pem
import app.solstone.core.crypto.sha256Hex
import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.model.QueueState
import app.solstone.core.sources.MAIN_STREAM
import app.solstone.observer.scaffold.ObserverAppContainer
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.observer.scaffold.ObserverHarnessRuntime
import app.solstone.platform.fgs.ObserverForegroundService
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.platform.work.SyncDrainGate
import app.solstone.platform.work.syncStores
import app.solstone.testing.JournalLoopbackStandIn
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Assert.fail

internal const val TEST_DATABASE_NAME = "solstone-persistence.db"

/** Raw keys sent before the receiving window gains focus are dropped as stale by Android. */
internal fun pressSystemBackWhenFocused(activity: Activity, dialog: Boolean = false) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    waitUntil(if (dialog) "sheet window focus for Back" else "activity window focus for Back") {
        var focused = false
        instrumentation.runOnMainSync {
            focused = if (dialog) {
                WindowInspector.getGlobalWindowViews().any {
                    it !== activity.window.decorView && it.hasWindowFocus()
                }
            } else {
                activity.hasWindowFocus()
            }
        }
        focused
    }
    instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
    instrumentation.waitForIdleSync()
}

/**
 * A finished load can still be waiting for its first draw. This answers once the page as it is now is ready for
 * the next draw. Hand it to `composeRule.waitUntil`: showing the page can depend on Compose moving on.
 */
internal fun webViewReadyToDraw(webView: WebView): () -> Boolean {
    val ready = CountDownLatch(1)
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        webView.postVisualStateCallback(
            0,
            object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) = ready.countDown()
            },
        )
    }
    return { ready.count == 0L }
}

internal fun resetObserverRuntime() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    try {
        closeSessionsAndContainers(context)
        quiesceWorkAndSyncDrainGate(context)
        // A job that was still finishing finds no session, and builds a container to get one. That container can queue
        // another job, so this goes on until nothing is left open.
        var rounds = 0
        while (isAnySessionOrContainerOpen(context)) {
            check(rounds++ < 5) { "The app keeps opening its database while a test resets it" }
            closeSessionsAndContainers(context)
            quiesceWorkAndSyncDrainGate(context)
        }
    } finally {
        ObserverHarnessRuntime.runtime = null
        ObserverHarnessRuntime.hooks = null
        PhoneStatusSupplier.override = null
        PhoneJournalTestHooks.reset()
    }
}

private fun closeSessionsAndContainers(context: Context) {
    (context as? PhoneApplication)?.stopFollowingPairingForTest()
    app.solstone.platform.calendar.CalendarRuntimes.current?.close()
    app.solstone.platform.obsidian.ObsidianRuntimes.current?.close()
    app.solstone.platform.screenshots.ScreenshotsRuntimes.current?.close()
    app.solstone.platform.folders.FoldersRuntimes.current?.close()
    val runtime = ObserverHarnessRuntime.runtime
    runtime?.closeForTest()
    val appRuntime = (context as ObserverApplication).runtime
    if (appRuntime !== runtime) appRuntime.closeForTest()
}

private fun isAnySessionOrContainerOpen(context: Context): Boolean =
    app.solstone.platform.calendar.CalendarRuntimes.current != null ||
        app.solstone.platform.obsidian.ObsidianRuntimes.current != null ||
        app.solstone.platform.screenshots.ScreenshotsRuntimes.current != null ||
        app.solstone.platform.folders.FoldersRuntimes.current != null ||
        ObserverHarnessRuntime.container != null ||
        (context as ObserverApplication).runtime.containerIfInitialized != null ||
        context.hasOpenSharedPersistenceDatabaseForTest()

/** The threads still inside a job of ours. WorkManager calls a cancelled job finished before its thread has left it. */
private fun threadsInsideAJob(): List<String> =
    Thread.getAllStackTraces().filterValues { stack ->
        // The sync job runs in a coroutine, so there `doWork` is in the name of the class.
        stack.any { it.className.startsWith("app.solstone.") && "doWork" in it.className + it.methodName }
    }.keys.map { it.name }

/**
 * Cancels all pending/running WorkManager jobs (without calling `pruneWork()`, so unique-work
 * registration tests that inspect historical `CANCELLED` rows stay intact) and blocks until no
 * worker is `RUNNING`, no thread is still inside one, and [SyncDrainGate] is free.
 */
internal fun quiesceWorkAndSyncDrainGate(context: Context, timeoutMs: Long = 25_000L) {
    val wm = WorkManager.getInstance(context)
    fun runningWork(): List<WorkInfo> =
        wm.getWorkInfos(WorkQuery.fromStates(listOf(WorkInfo.State.RUNNING)))
            .get(5, TimeUnit.SECONDS)

    wm.cancelAllWork().result.get(5, TimeUnit.SECONDS)
    val deadline = System.currentTimeMillis() + timeoutMs
    var settledOnce = false
    while (System.currentTimeMillis() < deadline) {
        val running = runningWork()
        if (running.isEmpty() && threadsInsideAJob().isEmpty() && !SyncDrainGate.inUse()) {
            if (settledOnce) return
            // Re-cancel once after the gate clears in case a finishing worker enqueued follow-up work.
            wm.cancelAllWork().result.get(5, TimeUnit.SECONDS)
            settledOnce = true
            continue
        }
        settledOnce = false
        Thread.sleep(50)
    }
    val remaining = runningWork().map { "${it.id}(${it.tags.joinToString(",")})" }
    throw IllegalStateException(
        "Timed out after ${timeoutMs}ms waiting for WorkManager/SyncDrainGate quiescence: " +
            "runningWork=$remaining, threadsInsideAJob=${threadsInsideAJob()}, " +
            "syncDrainGateInUse=${SyncDrainGate.inUse()}",
    )
}

internal fun waitForForegroundServiceEntered(timeoutMs: Long = 10_000L) {
    waitUntil("foreground service heldCaptureForegroundTypes != null", timeoutMs) {
        ObserverForegroundService.heldCaptureForegroundTypes != null
    }
}

internal fun waitForForegroundServiceStopped(timeoutMs: Long = 10_000L) {
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    waitUntil("foreground service heldCaptureForegroundTypes == null", timeoutMs) {
        ObserverForegroundService.heldCaptureForegroundTypes == null
    }
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
}

internal fun resetPersistence(context: Context) {
    context.deleteDatabase(TEST_DATABASE_NAME)
    // The import intake lasts as long as the process. Kept, it would go on writing to the deleted file, and a
    // reading connection it opened later would get the new one: an item is saved, and then isn't listed.
    ImportIntake.forgetForTest()
    context.filesDir.resolve("spool").deleteRecursively()
    context.filesDir.resolve("screenshots").deleteRecursively()
    context.filesDir.resolve("mock-export").deleteRecursively()
    context.filesDir.resolve("source-wishes").delete()
    context.getSharedPreferences("phone-shell", Context.MODE_PRIVATE).edit().remove("home-started").commit()
    context.filesDir.resolve(PhoneHeldSocialJoinStore.FILE_NAME).delete()
    context.getSharedPreferences("desired-observing-persistence-test", Context.MODE_PRIVATE)
        .edit()
        .clear()
        .commit()
    context.getSharedPreferences("phone_widget_start_outcome", Context.MODE_PRIVATE)
        .edit()
        .clear()
        .commit()
    // 🔴 Both of these are PERSISTED owner decisions, so leaving them behind makes the whole suite
    // order-dependent on whichever test touched them. Measured: one test's `stop intake` broadcast
    // set `phone_owner_stopped`, and the next SEVEN tests failed with `Timed out waiting for … on`
    // because resume then correctly refused to restart intake the owner had stopped.
    listOf(
        "phone_owner_stopped",
        "phone_notification_prompt",
        "phone_photo_location_prompt",
        "phone_capture_permission_requests",
    ).forEach { name ->
        context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
    }
    // A leftover request flag says glow asked for the microphone, so a granted one no longer turns
    // audio on for the tests that rely on it. Camera and guidedPeer also persist across tests.
    context.getSharedPreferences(GLOW_PREFERENCES, Context.MODE_PRIVATE).edit()
        .remove(GLOW_PREF_LEGACY_REQUESTED)
        .remove(GLOW_PREF_REQUESTED_MIC)
        .remove(GLOW_PREF_REQUESTED_CAMERA)
        .remove("camera")
        .remove("guidedPeer")
        .commit()
}

internal fun obtainObserverContainer(): ObserverAppContainer {
    val app = ApplicationProvider.getApplicationContext<Context>() as ObserverApplication
    val runtime = ObserverHarnessRuntime.runtime ?: app.runtime.also {
        ObserverHarnessRuntime.runtime = it
    }
    return runtime.container()
}

internal fun seededObserverContainer(seed: () -> Unit): ObserverAppContainer {
    seed()
    // An activity from the prior test can create and cache a container during reset. Close that
    // container so the one returned here opens the database file written by this fixture.
    resetObserverRuntime()
    return obtainObserverContainer()
}

internal fun waitForObserverContainer(): ObserverAppContainer {
    waitUntil("observer container") { ObserverHarnessRuntime.container is ObserverAppContainer }
    return ObserverHarnessRuntime.container as ObserverAppContainer
}

internal fun waitForRecovery(container: ObserverAppContainer): Boolean {
    repeat(100) {
        if (container.recoveryCompleted) return true
        Thread.sleep(100L)
    }
    return container.recoveryCompleted
}

internal fun waitUntil(label: String, timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (predicate()) return
        Thread.sleep(100)
    }
    fail("Timed out waiting for $label")
}

internal fun allActivityViews(activity: Activity): List<View> {
    val views = mutableListOf<View>()
    fun visit(view: View) {
        views += view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
    }
    visit(activity.findViewById(android.R.id.content))
    return views
}

internal fun activityTexts(activity: Activity): List<String> =
    allActivityViews(activity).filterIsInstance<TextView>().map { it.text.toString() }

internal fun seedPendingEvidence(context: Context, id: String = "pending-1") {
    seedEvidence(
        context = context,
        id = id,
        sourceIds = listOf("audio"),
        stream = MAIN_STREAM,
        state = QueueState.SEALED,
    )
}

internal fun seedEvidence(
    context: Context,
    id: String,
    sourceIds: List<String>,
    stream: String,
    state: QueueState,
    segment: String = "120000_300",
) {
    check(ObserverHarnessRuntime.container == null) {
        "Seed evidence before obtaining an observer container; concurrent Room instances can read a stale view of the test database"
    }
    val db = openSolstonePersistenceDatabase(context)
    try {
        db.segmentDao().insertSegmentWithFiles(
            SegmentRow(
                id = id,
                day = "20260617",
                stream = stream,
                segment = segment,
                dirSegment = segment,
                state = state,
                byteSize = 5,
                sealedAt = 10,
                homeInstanceId = null,
                observerHandle = null,
            ),
            sourceIds.map { sourceId ->
                SegmentFileRow(
                    segmentId = id,
                    sourceId = sourceId,
                    name = if (sourceId == "audio") "audio.m4a" else "$sourceId.bin",
                    sha256 = if (sourceId == "audio") "sha-$id" else "sha-$id-$sourceId",
                    byteSize = 5,
                    mediaType = "audio/mp4",
                    captureStartEpochMs = 1,
                    captureEndEpochMs = 2,
                )
            },
        )
    } finally {
        db.close()
    }
}

internal fun pendingEvidenceCount(context: Context): Int {
    val db = openSolstonePersistenceDatabase(context)
    return try {
        db.segmentDao().pendingCount(MAIN_STREAM)
    } finally {
        db.close()
    }
}

/** Pairs with [standIn], in place of whatever was paired before. */
internal fun installTestPairing(
    context: Context,
    standIn: JournalLoopbackStandIn,
    instanceId: String = standIn.instanceId,
): PairingGeneration {
    val stores = syncStores(context)
    val publisher = stores.publisher
    publisher.forget()

    val clientCert = JournalLoopbackStandIn.signedCertificate(
        subjectPublicKey = standIn.serverKeyPair.public,
        issuerKeyPair = standIn.caKeyPair,
        issuerSubject = "Journal CA",
        subjectName = "solstone-client",
        isCa = false,
    )
    val home = PairedHome(
        instanceId = instanceId,
        homeLabel = "Home",
        relayOrigin = null,
        caChainFingerprint = "sha256:ca-1",
        clientCertFingerprint = "sha256:" + sha256Hex(clientCert.encoded),
        observerHandle = "obs",
        deviceToken = null,
        expiresAt = null,
        state = IdentityState.PAIRED,
    )
    val cred = ClientCredential(
        privateKeyPem = pem("PRIVATE KEY", standIn.serverKeyPair.private.encoded),
        clientCertPem = pem("CERTIFICATE", clientCert.encoded),
        caChainPem = listOf(standIn.caPem),
    )
    val result = publisher.installOrReplace(
        home = home,
        credential = cred,
        directEndpoint = DirectEndpoint("127.0.0.1", standIn.port),
        isDirectAssociated = true,
    )
    assertTrue(result is GraphMutationResult.Applied)
    return PairingGeneration(home.instanceId, home.clientCertFingerprint)
}
