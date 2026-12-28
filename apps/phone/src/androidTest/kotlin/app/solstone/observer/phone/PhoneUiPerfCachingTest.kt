// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.os.LocaleList
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.i18n.PhoneText
import app.solstone.core.i18n.phoneLocale
import app.solstone.core.i18n.phoneText
import app.solstone.observer.formfactor.shared.AndroidPhoneText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class PhoneUiPerfCachingTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()

    private class CountingContextWrapper(base: Context, private val eachTakesMs: Long = 0) : ContextWrapper(base) {
        val createConfigCalls = AtomicInteger(0)

        override fun createConfigurationContext(overrideConfiguration: Configuration): Context {
            createConfigCalls.incrementAndGet()
            if (eachTakesMs > 0) Thread.sleep(eachTakesMs)
            return super.createConfigurationContext(overrideConfiguration)
        }
    }

    @Test
    fun firstReadsOnSeveralThreadsLookTheLanguageUpOnce() {
        val isolated = app.createConfigurationContext(
            Configuration(app.resources.configuration).apply { setLocale(Locale.forLanguageTag("qaa")) },
        )
        val pool = Executors.newFixedThreadPool(6)
        try {
            repeat(2) {
                // Long enough that every thread is inside at once, if more than one gets in.
                val wrapper = CountingContextWrapper(isolated, eachTakesMs = 100)
                val text = AndroidPhoneText(wrapper)
                val together = CyclicBarrier(6)
                List(6) {
                    pool.submit(Callable {
                        together.await(5, TimeUnit.SECONDS)
                        text.resources()
                    })
                }.forEach { it.get(15, TimeUnit.SECONDS) }
                assertEquals(1, wrapper.createConfigCalls.get())
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun androidPhoneTextCachesResourcesAndInvalidatesOnInPlaceLocaleMutation() {
        val savedReader = PhoneText.reader
        val savedLocale = PhoneText.locale
        val savedPattern = PhoneText.monthDayPattern
        try {
            // Capture uncached English baseline for comparison without pinning literal copy.
            val enBaselineCtx = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.US) },
            )
            AndroidPhoneText(enBaselineCtx).install()
            val expectedEnStatus = phoneText("android.phone.status.unavailable")
            val expectedEnPlural = phoneText("android.intake.photos", "count" to 0)
            val expectedEnRaw = phoneText("android.legal.license.ofl")

            val deBaselineCtx = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply { setLocale(Locale.GERMAN) },
            )
            AndroidPhoneText(deBaselineCtx).install()
            val expectedDeStatus = phoneText("android.phone.status.unavailable")
            assertNotEquals(expectedEnStatus, expectedDeStatus)

            // Android can promote a supported second locale before the reader sees the list.
            // A single private-use language forces the reader to resolve the English fallback.
            val unsupported = Locale.forLanguageTag("qaa")
            val isolated = app.createConfigurationContext(
                Configuration(app.resources.configuration).apply {
                    setLocale(unsupported)
                },
            )
            val wrapper = CountingContextWrapper(isolated)
            val rawBefore = wrapper.resources
            assertEquals(unsupported, rawBefore.configuration.locales[0])
            val phoneTextImpl = AndroidPhoneText(wrapper)
            phoneTextImpl.install()

            val firstStatus = phoneText("android.phone.status.unavailable")
            val firstPlural = phoneText("android.intake.photos", "count" to 0)
            val firstRaw = phoneText("android.legal.license.ofl")
            val firstLocale = phoneLocale()
            val afterFirstCalls = wrapper.createConfigCalls.get()
            assertEquals("English fallback should create one context", 1, afterFirstCalls)
            assertEquals(expectedEnStatus, firstStatus)
            assertEquals(expectedEnPlural, firstPlural)
            assertEquals(expectedEnRaw, firstRaw)
            assertEquals(Locale.ENGLISH.language, firstLocale.language)

            // Repeated render() and phoneLocale() calls hit the cache with zero extra contexts.
            repeat(20) {
                assertEquals(firstStatus, phoneText("android.phone.status.unavailable"))
                assertEquals(firstPlural, phoneText("android.intake.photos", "count" to 0))
                assertEquals(firstRaw, phoneText("android.legal.license.ofl"))
                assertEquals(firstLocale, phoneLocale())
            }
            assertEquals(1, wrapper.createConfigCalls.get())

            // Concurrent reads across threads complete race-free with zero extra context creation.
            val pool = Executors.newFixedThreadPool(6)
            val failure = AtomicReference<Throwable?>(null)
            val done = CountDownLatch(6)
            try {
                repeat(6) {
                    pool.execute {
                        try {
                            repeat(100) {
                                if (phoneText("android.phone.status.unavailable") != firstStatus) {
                                    error("inconsistent cached render")
                                }
                                if (phoneLocale() != firstLocale) {
                                    error("inconsistent cached locale")
                                }
                            }
                        } catch (t: Throwable) {
                            failure.compareAndSet(null, t)
                        } finally {
                            done.countDown()
                        }
                    }
                }
                assertTrue(done.await(15, TimeUnit.SECONDS))
                assertEquals(null, failure.get())
                assertEquals(1, wrapper.createConfigCalls.get())
            } finally {
                pool.shutdownNow()
            }

            // In-place LocaleList mutation on the SAME Resources instance invalidates immediately.
            @Suppress("DEPRECATION")
            isolated.resources.updateConfiguration(
                Configuration(isolated.resources.configuration).apply {
                    setLocales(LocaleList.forLanguageTags("zh-Hant,zh,de"))
                },
                isolated.resources.displayMetrics,
            )
            assertSame("In-place config update must preserve Resources identity", rawBefore, wrapper.resources)
            val afterMutationStatus = phoneText("android.phone.status.unavailable")
            assertEquals(expectedDeStatus, afterMutationStatus)
            assertEquals("de", phoneLocale().language)
            val afterMutationCalls = wrapper.createConfigCalls.get()
            assertTrue("Cache must re-resolve after in-place LocaleList change", afterMutationCalls > 1)

            // Repeated calls after mutation stay cached.
            repeat(10) {
                assertEquals(expectedDeStatus, phoneText("android.phone.status.unavailable"))
                assertEquals("de", phoneLocale().language)
            }
            assertEquals(afterMutationCalls, wrapper.createConfigCalls.get())

            // Unknown key throws NoSuchElementException on both first and second direct render() calls.
            var firstThrew = false
            try {
                phoneTextImpl.render("unknown", "nonexistent_key_261222", null, emptyArray())
            } catch (_: NoSuchElementException) {
                firstThrew = true
            }
            var secondThrew = false
            try {
                phoneTextImpl.render("unknown", "nonexistent_key_261222", null, emptyArray())
            } catch (_: NoSuchElementException) {
                secondThrew = true
            }
            assertTrue("First unknown key lookup must throw NoSuchElementException", firstThrew)
            assertTrue("Second unknown key lookup must throw NoSuchElementException (never cache 0)", secondThrew)
        } finally {
            PhoneText.reader = savedReader
            PhoneText.locale = savedLocale
            PhoneText.monthDayPattern = savedPattern
        }
    }

    @Test
    fun keyedAdmissionLivenessLoopPollsWhileStartedStopsOnStopAndResumesOnStart() = runBlocking(Dispatchers.Main.immediate) {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        owner.registry.currentState = Lifecycle.State.STARTED

        val calls = AtomicInteger(0)
        val ticks = Channel<Int>(Channel.UNLIMITED)
        val job = launch {
            runKeyedAdmissionLivenessLoop(
                lifecycle = owner.lifecycle,
                periodMs = 40L,
                ioDispatcher = Dispatchers.Unconfined,
                check = { ticks.trySend(calls.incrementAndGet()) },
            )
        }

        // Fires immediately on admission and repeats on cadence while STARTED.
        assertEquals(1, withTimeout(2_000L) { ticks.receive() })
        assertEquals(2, withTimeout(2_000L) { ticks.receive() })

        // Moving to CREATED (ON_STOP) stops polling cleanly.
        owner.registry.currentState = Lifecycle.State.CREATED
        val atStop = calls.get()
        delay(160L)
        assertEquals("Polling must pause while stopped", atStop, calls.get())

        // Moving back to STARTED (ON_START) resumes immediately.
        owner.registry.currentState = Lifecycle.State.STARTED
        val resumed = withTimeout(2_000L) { ticks.receive() }
        assertTrue("Polling must resume immediately on ON_START", resumed > atStop)

        // Cancelling (admitted -> null) stops polling cleanly.
        job.cancel()
        val atCancel = calls.get()
        delay(160L)
        assertEquals("Polling must stop when cancelled", atCancel, calls.get())
    }
}
