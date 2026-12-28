// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.harness

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class HarnessDesiredOnTest {
    @Test
    fun stoppedWithRealHealthyFactsIsOff() {
        val f = fixture()
        assertFalse(f.controller.desiredOn)
        val diagnostics = f.controller.diagnostics()
        assertEquals(SourceState.OFF, diagnostics.state)
        assertEquals(ReasonCode.NONE, diagnostics.reason)

        f.controller.start()
        f.controller.stop()
        assertFalse(f.controller.desiredOn)
        assertEquals(SourceState.OFF, f.controller.diagnostics().state)
    }

    @Test
    fun startSetsDesiredOnStopSetsDesiredOff() {
        val f = fixture()

        f.controller.start()
        assertEquals(true, f.desiredStore.current)
        assertEquals(true, f.controller.desiredOn)

        f.controller.stop()
        assertEquals(false, f.desiredStore.current)
        assertEquals(false, f.controller.desiredOn)
    }

    /** The lifecycle may start on another thread, and only while the observer is wanted. */
    @Test
    fun theObserverIsWantedBeforeItStartsAndUnwantedBeforeItStops() {
        val wanted = mutableListOf<Pair<String, Boolean>>()
        val f = fixture()
        f.lifecycle.onStart = { wanted += "start" to f.controller.desiredOn }
        f.lifecycle.onStop = { wanted += "stop" to f.controller.desiredOn }

        f.controller.start()
        f.controller.stop()
        f.controller.startWhenAlreadyForeground()
        f.controller.stop()

        assertEquals(listOf("start" to true, "stop" to false, "start" to true, "stop" to false), wanted)
    }

    @Test
    fun sharedStoreSurvivesControllerRecreation() {
        val store = FakeDesiredObservingStore()
        val first = fixture(desiredStore = store)

        first.controller.start()
        val second = fixture(desiredStore = store)

        assertEquals(true, second.controller.desiredOn)
    }

    @Test
    fun ensureObservingWithHookTrueDoesNotStartAndDoesNotSetDesiredOn() {
        val f = fixture()
        f.controller.blockStartWhenEffectiveEmpty = { true }

        f.controller.ensureObserving()

        assertFalse(f.controller.desiredOn)
        assertFalse(f.desiredStore.current)
    }

    /** Android ended the screen session. Left wanted, an observer with nothing to do reads as a fault. */
    @Test
    fun aScreenSessionThatEndsStopsTheObserverOnlyWhenNothingElseIsOn() {
        for (audio in listOf(SourceWish.Off, SourceWish.On)) {
            val f = fixture()
            val later = mutableListOf<() -> Unit>()
            var heldWhatIsLeft = 0
            val sources = SourceRegistry(
                f.controller,
                listOf(SourceRegistration("screen", FakeSourceEngine()),
                    SourceRegistration("audio", FakeSourceEngine())),
                MainPoster { it() }, InMemorySourceWishStore(),
            )
            fun anythingOn() = sources.snapshot().sources.any { it.wish == SourceWish.On }
            f.controller.blockStartWhenEffectiveEmpty = { !anythingOn() }
            sources.setWish("screen", SourceWish.On)
            sources.setWish("audio", audio)
            f.controller.start()

            screenEnded(sources, f.controller, { later += it }) { heldWhatIsLeft++ }
            assertEquals(SourceWish.Off, sources.snapshot().sources.single { it.sourceId == "screen" }.wish)
            assertEquals(true, f.desiredStore.current, "the service must not be stopped inside its own callback")

            later.single()()
            assertEquals(audio == SourceWish.On, f.desiredStore.current, "audio $audio")
            assertEquals(if (audio == SourceWish.On) 1 else 0, heldWhatIsLeft)
        }
    }

    @Test
    fun ensureObservingWithHookNullSetsDesiredOn() {
        val f = fixture()
        f.controller.blockStartWhenEffectiveEmpty = null

        f.controller.ensureObserving()

        assertEquals(true, f.controller.desiredOn)
        assertEquals(true, f.desiredStore.current)
    }
}
