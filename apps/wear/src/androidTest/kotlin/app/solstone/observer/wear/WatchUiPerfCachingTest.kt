// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.LocaleList
import android.view.View
import android.view.ViewGroup
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchUiPerfCachingTest {
    private class CountingConfigContextWrapper(base: Context) : ContextWrapper(base) {
        val createConfigCalls = AtomicInteger(0)

        override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
            createConfigCalls.incrementAndGet()
            return super.createConfigurationContext(overrideConfiguration)
        }
    }

    private fun findViewByContentDescription(view: View, description: String): View? {
        if (view.contentDescription?.toString() == description) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                findViewByContentDescription(view.getChildAt(i), description)?.let { return it }
            }
        }
        return null
    }

    @Test
    fun androidWatchCopyCachesSequentialAndConcurrentReadsAndInvalidatesOnInPlaceLocaleChange() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val initialCfg = Configuration(target.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("zh-TW,en-US"))
        }
        val isolatedBase = target.createConfigurationContext(initialCfg)
        val rawResourcesRef = isolatedBase.resources
        val wrapper = CountingConfigContextWrapper(isolatedBase)

        val first = AndroidWatchCopy.from(wrapper)
        assertEquals(1, wrapper.createConfigCalls.get())
        assertEquals(EnglishWatchCopy.text(WatchMessage.OPEN), first.text(WatchMessage.OPEN))

        repeat(5) {
            assertSame(first, AndroidWatchCopy.from(wrapper))
        }
        assertEquals(1, wrapper.createConfigCalls.get())

        // Warmed concurrent reads across multiple threads add zero extra createConfigurationContext calls.
        val threads = 6
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)
        try {
            repeat(threads) {
                pool.execute {
                    ready.countDown()
                    go.await(5, TimeUnit.SECONDS)
                    try {
                        repeat(25) {
                            assertSame(first, AndroidWatchCopy.from(wrapper))
                        }
                    } catch (t: Throwable) {
                        failure.compareAndSet(null, t)
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(done.await(10, TimeUnit.SECONDS))
            failure.get()?.let { throw it }
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, wrapper.createConfigCalls.get())

        // Compute expected Simplified Chinese text without disturbing AndroidWatchCopy's single-entry cache.
        val zhHansExpected = AndroidWatchCopy(
            target.createConfigurationContext(
                Configuration(target.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags("zh-Hans"))
                },
            ).resources,
        ).text(WatchMessage.OPEN)
        assertNotEquals(EnglishWatchCopy.text(WatchMessage.OPEN), zhHansExpected)

        // Mutate LocaleList in place on the exact same cached Resources instance to a remapped translated locale.

        val mutatedCfg = Configuration(isolatedBase.resources.configuration).apply {
            setLocales(LocaleList.forLanguageTags("zh-TW,zh-CN"))
        }
        @Suppress("DEPRECATION")
        isolatedBase.resources.updateConfiguration(mutatedCfg, isolatedBase.resources.displayMetrics)
        assertSame(rawResourcesRef, wrapper.resources)

        val afterMutation = AndroidWatchCopy.from(wrapper)
        assertEquals(2, wrapper.createConfigCalls.get())
        assertEquals(zhHansExpected, afterMutation.text(WatchMessage.OPEN))
        assertSame(afterMutation, AndroidWatchCopy.from(wrapper))
        assertEquals(2, wrapper.createConfigCalls.get())
    }

    @Test
    fun watchFaceLayoutSkipsRedundantShowAndUpdatesOnAmbientOrModelChange() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val model = WatchFaceModel(
            controlLabel = EnglishWatchCopy.text(WatchMessage.START),
            controlStyle = WatchControlStyle.START,
            controlHint = "",
            pill = "Attention",
            header = "12s",
            headerSub = "recording",
            headerSpoken = "recording, 12 seconds",
            rows = listOf("held" to "2"),
            nextStep = "Keep phone nearby",
            notes = listOf("Saved on watch"),
        )
        val sentinel = "__watch_face_skip_sentinel__"

        instrumentation.runOnMainSync {
            val face = WatchFaceLayout(context) {}
            face.show(model)

            val headerBox = findViewByContentDescription(face, model.headerSpoken)
            assertNotNull("headerBox must carry headerSpoken contentDescription", headerBox)
            headerBox!!.contentDescription = sentinel

            // Equal model and unchanged ambient must return early and leave the sentinel untouched.
            face.show(model.copy())
            assertEquals(sentinel, headerBox.contentDescription)

            // Flipping to ambient must invalidate the cache and overwrite the sentinel.
            face.setAmbient(true)
            face.show(model)
            assertEquals(model.headerSpoken, headerBox.contentDescription)

            // Flipping back out of ambient must also overwrite the sentinel.
            headerBox.contentDescription = sentinel
            face.setAmbient(false)
            face.show(model)
            assertEquals(model.headerSpoken, headerBox.contentDescription)

            // Mutating any WatchFaceModel field must overwrite the sentinel.
            headerBox.contentDescription = sentinel
            val mutated = model.copy(header = "13s", headerSpoken = "recording, 13 seconds")
            face.show(mutated)
            assertEquals(mutated.headerSpoken, headerBox.contentDescription)
        }
    }
}
