// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.WebViewCompat
import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.sources.CaptureExclusion
import app.solstone.platform.tilehost.SolstoneTileHost
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GlowRuntimeTest {
    private fun editor(view: View): EditText? {
        if (view is EditText) return view
        if (view is ViewGroup) for (i in 0 until view.childCount) editor(view.getChildAt(i))?.let { return it }
        return null
    }

    @Test fun offlineTypingInBothSealedScenes() {
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30)
        val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
        val runtime = app.glow
        val test = InstrumentationRegistry.getInstrumentation()
        val provider = WebViewCompat.getCurrentWebViewPackage(app)
        assumeTrue(
            "The sealed scene needs a supported WebView (found ${provider?.versionName})",
            SolstoneTileHost.platformAdmits(Build.VERSION.SDK_INT, provider?.versionName),
        )
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.CAMERA))
        assertEquals(0, runtime.delivery.pending())
        assertFalse(runtime.delivery.supported())
        connectFixture(runtime)
        for ((index, name) in listOf("stars", "garden").withIndex()) {
            runtime.preferences.edit().putBoolean("requested", true).putString("scene", name).commit()
            val opened = CountDownLatch(1)
            ActivityScenario.launch(GlowActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    val decor = activity.window.decorView
                    fun ready() {
                        if (activity.isFinishing) return
                        if (activity.activeForTest && editor(decor)?.isShown == true) opened.countDown()
                        else decor.postOnAnimation { ready() }
                    }
                    ready()
                }
                assertTrue("scene did not open: $name", opened.await(20, TimeUnit.SECONDS))
                scenario.onActivity { activity ->
                    assertTrue(CaptureExclusion.phone.held)
                    val input = checkNotNull(editor(activity.window.decorView))
                    input.setText("erased")
                    input.setText("synthetic$index")
                    activity.finish()
                }
            }
            test.waitForIdleSync()
            runtime.io.submit {}.get(10, TimeUnit.SECONDS)
            test.waitForIdleSync()
            assertFalse(CaptureExclusion.phone.held)
            assertFalse(runtime.failed.value)
            assertEquals(index + 1, runtime.delivery.pending())
            val records = runtime.root.resolve("sealed").listFiles()!!.map { dir ->
                val part = parseJson(dir.resolve("parts/0").readText()) as Map<*, *>
                val writing = (part["items"] as List<*>).single() as Map<*, *>
                assertEquals("writing", writing["kind"])
                parseJson(Base64.getDecoder().decode(writing["data"] as String).decodeToString()) as Map<*, *>
            }
            assertTrue(records.any { it["text"] == "synthetic$index" })
        }
    }

    private fun connectFixture(runtime: PhoneGlow) {
        val test = InstrumentationRegistry.getInstrumentation()
        val peer = "synthetic"
        val assets = test.context.assets
        fun scene(name: String) = assets.open("$name.glow").use { Base64.getEncoder().encodeToString(it.readBytes()) }
        val bundle = toJson(mapOf("v" to 1, "stars" to scene("stars"), "garden" to scene("garden"), "words" to listOf("cedarproof")))
        val journal = object : PlHttpClient {
            override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int): HttpResponse {
                val result = when (path) {
                    "/api/system/status" -> """{"capabilities":["glow"]}"""
                    "/app/devices/ingest/glow/bundle" -> bundle
                    else -> error("unexpected request")
                }
                return HttpResponse(200, emptyMap(), result.toByteArray())
            }
        }
        runtime.delivery.pair(peer)
        assertEquals(GlowResult.CLEAN, runtime.delivery.sync(journal, peer) { true })
        assertTrue(runtime.ready.value)
    }

    /** Explicitly opted-in, disposable unpaired bench only. Never prints media.
     * Run with FrameTimeline for presented buffers, once per mode and scene. */
    @Test fun measureSceneOnBench() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30 && args.getString("glowBench") == "disposable")
        val name = args.getString("scene")
        val mode = args.getString("mode")
        require(name == "stars" || name == "garden")
        require(mode == "voice" || mode == "typing")
        val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
        val test = InstrumentationRegistry.getInstrumentation()
        val runtime = app.glow
        assertEquals(0, runtime.delivery.pending())
        assertFalse(runtime.supported.value)
        assertFalse(app.granted(Manifest.permission.CAMERA))
        assertEquals(mode == "voice", app.granted(Manifest.permission.RECORD_AUDIO))
        connectFixture(runtime)
        runtime.preferences.edit().putBoolean("requested", true).putString("scene", name).commit()
        val opened = CountDownLatch(1)
        val clock = { android.os.SystemClock.elapsedRealtimeNanos() }
        val launch = clock()
        ActivityScenario.launch(GlowActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                fun ready() {
                    if (activity.isFinishing) return
                    if (activity.activeForTest && editor(decor)?.isShown == (mode == "typing")) opened.countDown()
                    else decor.postOnAnimation { ready() }
                }
                ready()
            }
            assertTrue(opened.await(20, TimeUnit.SECONDS))
            val start = clock()
            val seconds = (args.getString("seconds") ?: "300").toLong()
            repeat(seconds.toInt()) { index ->
                scenario.onActivity { activity ->
                    assertTrue(activity.activeForTest)
                    assertNull(CaptureExclusion.phone.ordinary())
                    val input = checkNotNull(editor(activity.window.decorView))
                    assertEquals(mode == "typing", input.isShown)
                    if (input.isShown) input.setText("cedar $index")
                }
                android.os.SystemClock.sleep(((start + (index + 1L) * 1_000_000_000L - clock()) / 1_000_000L).coerceAtLeast(0))
            }
            scenario.onActivity { activity ->
                test.sendStatus(2, android.os.Bundle().apply {
                    putString("bench", "$name $mode launch=$launch start=$start stop=${clock()} dual=${GlowLenses(activity).dual}")
                })
                activity.finish()
            }
        }
        test.waitForIdleSync()
        runtime.io.submit {}.get(90, TimeUnit.SECONDS)
        test.waitForIdleSync()
        assertFalse(CaptureExclusion.phone.held)
        assertFalse(runtime.failed.value)
        assertEquals(1, runtime.delivery.pending())
        val parts = runtime.root.resolve("sealed").listFiles()!!.single().resolve("parts")
        var count = 0
        for (file in parts.listFiles()!!.filter { it.name.toIntOrNull() != null }) {
            val part = parseJson(file.readText()) as Map<*, *>
            for (item in part["items"] as List<*>) {
                assertEquals(if (mode == "voice") "voice" else "writing", (item as Map<*, *>)["kind"])
                count++
            }
        }
        assertTrue(count > 0)
    }

    @Test fun unavailableLensWithWorkingMicrophone() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30 && args.getString("glowBench") == "disposable")
        val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
        assumeTrue(!GlowLenses(app).dual)
        assertTrue(app.granted(Manifest.permission.CAMERA))
        assertTrue(app.granted(Manifest.permission.RECORD_AUDIO))
        val runtime = app.glow
        assertFalse(runtime.supported.value)
        connectFixture(runtime)
        runtime.preferences.edit().putString("camera", "both").commit()
        val ready = CountDownLatch(1)
        ActivityScenario.launch(GlowActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                fun checkReady() {
                    if (activity.isFinishing) return
                    if (activity.activeForTest) ready.countDown() else decor.postOnAnimation { checkReady() }
                }
                checkReady()
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS))
            android.os.SystemClock.sleep(500)
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                assertTrue(activity.activeForTest)
                assertFalse(checkNotNull(editor(decor)).isShown)
                assertTrue(decor.findViewWithTag<View>("camera")?.isShown == true)
                assertEquals("both", runtime.preferences.getString("camera", null))
            }
        }
    }

    @Test fun reopenCameraAfterMicDenial() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30 && args.getString("glowBench") == "disposable")
        val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
        assertTrue(app.granted(Manifest.permission.CAMERA))
        assertFalse(app.granted(Manifest.permission.RECORD_AUDIO))
        val runtime = app.glow
        assertFalse(runtime.supported.value)
        connectFixture(runtime)
        val dual = GlowLenses(app).dual
        runtime.preferences.edit().putBoolean("requested", true).putString("camera", if (dual) "off" else "both").commit()
        val ready = CountDownLatch(1)
        ActivityScenario.launch(GlowActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                fun checkReady() {
                    if (activity.isFinishing) return
                    if (activity.activeForTest) ready.countDown() else decor.postOnAnimation { checkReady() }
                }
                checkReady()
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS))
            android.os.SystemClock.sleep(500)
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                assertTrue(activity.activeForTest)
                val edit = checkNotNull(editor(decor))
                assertTrue(edit.isShown)
                if (!dual) assertTrue(decor.findViewWithTag<View>("camera")?.isShown == true)
                val warning = checkNotNull(decor.findViewWithTag<android.widget.TextView>("mic"))
                val before = warning.text
                assertTrue(warning.isShown && warning.hasOnClickListeners())
                val root = edit.parent as ViewGroup
                assertTrue(root.getChildAt(1).performAccessibilityAction(0x01010003, null))
                assertSame(warning, decor.findViewWithTag<View>("mic"))
                assertTrue(warning.isShown && warning.hasOnClickListeners())
                assertNotEquals(before, warning.text)
                assertEquals("front", runtime.preferences.getString("camera", null))
                assertTrue(root.getChildAt(1).performAccessibilityAction(0x01010003, null))
                assertSame(warning, decor.findViewWithTag<View>("mic"))
                assertEquals(before, warning.text)
                edit.setText("fixture")
                assertNull(decor.findViewWithTag<View>("mic"))
            }
        }
    }

    /** Real input lifetimes on an explicitly opted-in, unpaired disposable device.
     * Keep content local and only inspect timing and item kinds. */
    @Test fun disposableInputTransitions() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(BuildConfig.GLOW && Build.VERSION.SDK_INT >= 30 && args.getString("glowBench") == "disposable")
        val test = InstrumentationRegistry.getInstrumentation()
        val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
        val runtime = app.glow
        assertTrue(app.granted(Manifest.permission.CAMERA))
        assertTrue(app.granted(Manifest.permission.RECORD_AUDIO))
        assertEquals(0, runtime.delivery.pending())
        assertFalse(runtime.supported.value)
        connectFixture(runtime)
        runtime.preferences.edit().putBoolean("requested", true).commit()
        val ready = CountDownLatch(1)
        val typing = CountDownLatch(1)
        val closed = CountDownLatch(1)
        ActivityScenario.launch(GlowActivity::class.java).use { scenario ->
            lateinit var camera: GlowCamera
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                fun checkReady() {
                    if (activity.isFinishing) return
                    val edit = editor(decor)
                    if (activity.activeForTest && edit != null && !edit.isShown) {
                        val root = edit.parent as ViewGroup
                        camera = (0 until root.childCount).map { root.getChildAt(it) }.filterIsInstance<GlowCamera>().single()
                        assertEquals(1, camera.childCount)
                        ready.countDown()
                    } else decor.postOnAnimation { checkReady() }
                }
                checkReady()
                decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) { closed.countDown() }
                })
            }
            assertTrue(ready.await(20, TimeUnit.SECONDS))
            android.os.SystemClock.sleep(2300)
            scenario.onActivity { activity ->
                assertTrue(activity.activeForTest)
                assertNull(CaptureExclusion.phone.ordinary())
                val input = checkNotNull(editor(activity.window.decorView))
                val root = input.parent as ViewGroup
                assertTrue(root.getChildAt(1).performAccessibilityAction(0x01010002, null))
                fun waitForEditor() {
                    if (input.isShown) typing.countDown()
                    else if (!activity.isFinishing) input.postOnAnimation { waitForEditor() }
                }
                waitForEditor()
            }
            assertTrue(typing.await(5, TimeUnit.SECONDS))
            scenario.onActivity { activity ->
                checkNotNull(editor(activity.window.decorView)).setText("fixture")
                if (!GlowLenses(activity).dual) camera.toggle(0f)
            }
            android.os.SystemClock.sleep(2300)
            scenario.onActivity {
                camera.off()
                assertEquals(0, camera.childCount)
            }
            android.os.SystemClock.sleep(1300)
            test.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
            assertTrue(closed.await(10, TimeUnit.SECONDS))
        }
        test.waitForIdleSync()
        runtime.io.submit {}.get(20, TimeUnit.SECONDS)
        test.waitForIdleSync()
        assertFalse(CaptureExclusion.phone.held)
        assertFalse(runtime.failed.value)
        val parts = runtime.root.resolve("sealed").listFiles()!!.single().resolve("parts")
        val end = ((parseJson(parts.resolve("finish").readText()) as Map<*, *>)["duration_ms"] as Number).toLong()
        val items = parts.listFiles()!!.filter { it.name.toIntOrNull() != null }.flatMap {
            ((parseJson(it.readText()) as Map<*, *>)["items"] as List<*>).map { row -> row as Map<*, *> }
        }
        fun bytes(row: Map<*, *>) = Base64.getDecoder().decode(row["data"] as String)
        fun at(row: Map<*, *>) = (row["at_ms"] as Number).toLong()
        val writing = parseJson(bytes(items.single { it["kind"] == "writing" }).decodeToString()) as Map<*, *>
        val interval = (writing["typing_ms"] as List<*>).single() as List<*>
        val from = (interval.first() as Number).toLong()
        assertEquals(end, (interval.last() as Number).toLong())
        val audio = items.filter { it["kind"] == "voice" }
        assertTrue(audio.isNotEmpty())
        assertTrue(audio.all { at(it) + (bytes(it).size - 44) / 32 <= from })
        val lenses = if (GlowLenses(app).dual) listOf("front") else listOf("front", "rear")
        for (name in lenses) {
            val frames = items.filter { it["kind"] == name }.map(::at)
            assertTrue("no $name frames", frames.isNotEmpty())
            assertEquals(frames.size, frames.distinctBy { it / 1000 }.size)
            assertTrue(frames.all { it >= 0 && it < end - 1000 })
            if (name == "rear") assertTrue(frames.all { it >= from })
            if (name == "front") assertTrue(frames.first() < from)
            test.sendStatus(2, android.os.Bundle().apply {
                putString("lens", "$name bins=${frames.size} first=${frames.min()} last=${frames.max()} typing=$from end=$end")
            })
        }
    }
}
