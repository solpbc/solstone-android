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
import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import app.solstone.core.sources.CaptureExclusion
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GlowRuntimeTest {
    @Test fun darkPhoneDoesNotInitializeGlow() {
        assumeTrue(!BuildConfig.GLOW)
        val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
        assertFalse(app.noBackupFilesDir.resolve("glow").exists())
        assertEquals(0, app.pendingGlows())
    }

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
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.RECORD_AUDIO))
        assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.CAMERA))
        assertEquals(0, runtime.delivery.pending())
        assertFalse(runtime.delivery.supported())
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
}
