// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone.garmin

import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.solstone.core.observer.GarminGlow
import app.solstone.core.observer.GarminGlowMessage
import app.solstone.core.observer.WatchGlow
import app.solstone.core.rust.PhoneRust
import app.solstone.core.watch.courier.GarminSlv3Protocol
import app.solstone.observer.phone.BuildConfig
import app.solstone.observer.phone.PhoneApplication
import com.garmin.android.connectiq.IQApp
import com.garmin.android.connectiq.IQDevice
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** A Garmin's glow messages through the installed app, its own storage and its own clip check. */
@RunWith(AndroidJUnit4::class)
class GarminGlowRuntimeTest {
    private val app = ApplicationProvider.getApplicationContext<PhoneApplication>()
    private val root = WatchGlow.root(app.noBackupFilesDir)
    private val session = UUID.randomUUID()
    private val window = UUID.randomUUID()

    @After fun clean() {
        root.resolve("garmin/windows/$window").deleteRecursively()
        root.resolve("garmin/received/$window").delete()
        root.resolve("sealed/$window").deleteRecursively()
    }

    private fun hear(bytes: ByteArray) {
        val done = CountDownLatch(1)
        GarminCourierRuntime.handleIncomingMessage(
            app, IQDevice(7L, "synthetic"), IQApp(GarminSlv3Protocol.SOLSTONE_GARMIN_APP_ID), listOf(bytes), done::countDown,
        )
        assertTrue(done.await(20, TimeUnit.SECONDS))
    }

    private fun message(kind: Int, payload: ByteArray, magic: String = "SLG1", item: UUID = UUID.randomUUID()): ByteArray {
        val out = ByteBuffer.allocate(82 + payload.size).put(magic.toByteArray()).put(1).put(0).put(kind.toByte()).put(0)
        for (one in listOf(session, window, item)) out.putLong(one.mostSignificantBits).putLong(one.leastSignificantBits)
        return out.putLong(System.currentTimeMillis()).putShort(0).putShort(0).putShort(1).putInt(0).putInt(0)
            .putShort(payload.size.toShort()).putShort(GarminGlowMessage.tag(payload).toShort()).put(payload).array()
    }

    @Test fun aNoteIsKeptAndBecomesAGlow() {
        assumeTrue(BuildConfig.GLOW)
        val note = """{"text":"tired","category":"body","parts":["body","tired"]}""".toByteArray()
        hear(message(2, note, magic = "SLG9"))
        assertFalse(root.resolve("garmin/windows/$window").exists())
        val item = UUID.randomUUID()
        hear(message(2, note, item = item))
        assertTrue(root.resolve("garmin/windows/$window/$item.item").isFile)
        hear(message(3, """{"items":["$item"],"duration":100}""".toByteArray()))
        assertTrue(root.resolve("sealed/$window/parts/finish").isFile)
        assertFalse(root.resolve("garmin/windows/$window").exists())
        // This app has no journal, and says so once it knows.
        val until = SystemClock.elapsedRealtime() + 20_000
        while (app.garminOffer() == null && SystemClock.elapsedRealtime() < until) SystemClock.sleep(100)
        val offer = checkNotNull(app.garminOffer())
        assertEquals("", offer.mark)
        assertFalse(offer.glow)
    }

    @Test fun theClipCheckIsInTheApp() {
        assertArrayEquals(byteArrayOf(3), PhoneRust.clipPrepare("not a clip".toByteArray()))
        // Three packets, and it takes them as they are.
        val answer = PhoneRust.clipPrepare(GarminGlow.PROBE)
        assertArrayEquals(byteArrayOf(0, 3), answer.copyOf(2))
        assertArrayEquals(GarminGlow.PROBE, answer.copyOfRange(18, answer.size))
    }
}
