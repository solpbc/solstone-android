// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JournalLookedForAgainTest {
    @Test
    fun theJournalIsLookedForOnlyWhileTheAppIsOnScreen() = runBlocking(Dispatchers.Main.immediate) {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        val looks = AtomicInteger(0)
        suspend fun looksPast(count: Int) = withTimeout(5_000) { while (looks.get() <= count) delay(10) }

        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        val looking = launch { owner.lifecycle.lookForTheJournalAgain(firstMs = 20, mostMs = 40) { looks.incrementAndGet() } }
        looksPast(2)

        owner.lifecycle.currentState = Lifecycle.State.CREATED
        val asleep = looks.get()
        delay(1_000)
        assertEquals("looked for with the app off the screen", asleep, looks.get())

        owner.lifecycle.currentState = Lifecycle.State.RESUMED
        looksPast(asleep)
        looking.cancelAndJoin()
    }
}
