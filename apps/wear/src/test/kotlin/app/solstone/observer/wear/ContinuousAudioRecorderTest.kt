// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import android.content.ContextWrapper
import app.solstone.core.watch.courier.CodecResult
import app.solstone.core.watch.courier.DecodedBundle
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.core.watch.courier.WatchSessionEndReason
import app.solstone.observer.wear.capture.AudioCaptureDevice
import app.solstone.observer.wear.capture.ContinuousAudioRecorder
import app.solstone.observer.wear.spool.WatchSpoolStore
import app.solstone.platform.audio.AacAdtsRemuxer
import app.solstone.platform.audio.AacRemux
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ContinuousAudioRecorderTest {

    private class FakeAudioCaptureDevice(
        var throwOnStart: Throwable? = null,
        var initialSilenced: Boolean = false,
        var customInputStream: InputStream? = null,
        var silenceReportedDuringStart: Boolean? = null,
    ) : AudioCaptureDevice {
        var prepared = false
        var started = false
        var stopped = false
        var released = false
        var silenceCallbackUnregistered = false
        var errorCallback: (() -> Unit)? = null
        var silenceCallback: ((Boolean) -> Unit)? = null

        override fun prepare(onError: () -> Unit) {
            this.prepared = true
            this.errorCallback = onError
        }

        override fun start(): InputStream {
            throwOnStart?.let { throw it }
            this.started = true
            silenceReportedDuringStart?.let { silenceCallback?.invoke(it) }
            return customInputStream ?: ByteArrayInputStream(ByteArray(0))
        }

        override fun registerSilenceCallback(onSilencedChanged: (Boolean) -> Unit): Boolean {
            this.silenceCallback = onSilencedChanged
            return initialSilenced
        }

        override fun unregisterSilenceCallback() {
            this.silenceCallbackUnregistered = true
            this.silenceCallback = null
        }

        override fun stop() {
            this.stopped = true
        }

        override fun release() {
            this.released = true
        }

        fun triggerError() {
            errorCallback?.invoke()
        }

        fun triggerSilenceChanged(silenced: Boolean) {
            silenceCallback?.invoke(silenced)
        }
    }

    private fun createTestContext(tempDir: File): ContextWrapper {
        return object : ContextWrapper(null) {
            override fun getFilesDir(): File = File(tempDir, "files").apply { mkdirs() }
            override fun getCacheDir(): File = File(tempDir, "cache").apply { mkdirs() }
        }
    }

    private fun buildAdtsFrame(payload: ByteArray = byteArrayOf(1, 2, 3)): ByteArray {
        val frameLength = 7 + payload.size
        val header = ByteArray(frameLength)
        header[0] = 0xFF.toByte()
        header[1] = 0xF1.toByte()
        header[2] = 0x50.toByte()
        header[3] = (0x80 or ((frameLength shr 11) and 0x03)).toByte()
        header[4] = ((frameLength shr 3) and 0xFF).toByte()
        header[5] = (((frameLength and 0x07) shl 5) or 0x1F).toByte()
        header[6] = 0xFC.toByte()
        System.arraycopy(payload, 0, header, 7, payload.size)
        return header
    }

    @Test
    fun nativeConfigurationEmittedDuringStartIsNotMissedOrOverwritten() {
        val tempDir = Files.createTempDirectory("recorder-initial-config").toFile()
        val input = PipedInputStream(PipedOutputStream())
        val device = FakeAudioCaptureDevice(
            initialSilenced = true,
            customInputStream = input,
            silenceReportedDuringStart = false,
        )
        val recorder = ContinuousAudioRecorder(
            context = createTestContext(tempDir),
            spoolStore = WatchSpoolStore(tempDir),
            captureDeviceFactory = { device },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )
        try {
            recorder.start()
            assertTrue(recorder.snapshot().startSucceeded)
            assertFalse(recorder.snapshot().clientSilenced, "Native start configuration must replace the unknown initial state")
            device.triggerSilenceChanged(true)
            assertTrue(recorder.snapshot().clientSilenced)
            device.triggerSilenceChanged(false)
            assertFalse(recorder.snapshot().clientSilenced)
        } finally {
            recorder.stop()
            input.close()
        }
    }

    @Test
    fun silencedCallbackSetsSnapshotAndLeavesSessionStarted() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val fakeDevice = FakeAudioCaptureDevice(
            initialSilenced = false,
            customInputStream = PipedInputStream(PipedOutputStream()),
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        val initialSnapshot = recorder.snapshot()
        assertTrue(initialSnapshot.startSucceeded)
        assertFalse(initialSnapshot.clientSilenced)

        // Trigger silence callback
        fakeDevice.triggerSilenceChanged(true)
        val silencedSnapshot = recorder.snapshot()
        assertTrue(silencedSnapshot.startSucceeded)
        assertTrue(silencedSnapshot.clientSilenced)

        recorder.stop()
        assertTrue(fakeDevice.stopped)
        assertTrue(fakeDevice.released)
        assertTrue(fakeDevice.silenceCallbackUnregistered)
    }

    @Test
    fun advancingFramesWithSilencedFalseStayNotSilenced() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val pos = PipedOutputStream()
        val pis = PipedInputStream(pos)
        val fakeDevice = FakeAudioCaptureDevice(
            initialSilenced = false,
            customInputStream = pis,
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        assertTrue(recorder.snapshot().startSucceeded)

        // Feed ADTS frames
        val frame = buildAdtsFrame()
        pos.write(frame)
        pos.flush()

        // Wait for frame to be processed
        var received = false
        for (i in 0 until 50) {
            Thread.sleep(20)
            if (recorder.snapshot().lastInputTimestampEpochMs != null) {
                received = true
                break
            }
        }
        assertTrue(received, "Expected frame input timestamp to update")
        val snap = recorder.snapshot()
        assertNotNull(snap.lastInputTimestampEpochMs)
        assertFalse(snap.clientSilenced, "Client silenced should stay false as bytes advance")

        recorder.stop()
    }

    @Test
    fun startThrowingSecurityExceptionYieldsPermissionFailureAndReleasesFake() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val fakeDevice = FakeAudioCaptureDevice(
            throwOnStart = SecurityException("RECORD_AUDIO permission denied"),
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        val snap = recorder.snapshot()
        assertFalse(snap.startSucceeded)
        assertEquals(WatchSessionEndReason.PERMISSION_FAILURE, snap.terminalReason)
        assertTrue(fakeDevice.released)
        assertTrue(fakeDevice.silenceCallbackUnregistered)
    }

    @Test
    fun anyOtherStartThrowYieldsSensorFailure() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val fakeDevice = FakeAudioCaptureDevice(
            throwOnStart = RuntimeException("hardware mic busy"),
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        val snap = recorder.snapshot()
        assertFalse(snap.startSucceeded)
        assertEquals(WatchSessionEndReason.SENSOR_FAILURE, snap.terminalReason)
        assertTrue(fakeDevice.released)
        assertTrue(fakeDevice.silenceCallbackUnregistered)
    }

    @Test
    fun eofWhileRecordingYieldsSensorFailure() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val pos = PipedOutputStream()
        val pis = PipedInputStream(pos)
        val fakeDevice = FakeAudioCaptureDevice(
            initialSilenced = false,
            customInputStream = pis,
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        assertTrue(recorder.snapshot().startSucceeded)

        // Close stream to trigger EOF while recording
        pos.close()

        // Wait for EOF detection
        var stoppedAsSensorFailure = false
        for (i in 0 until 50) {
            Thread.sleep(20)
            if (recorder.snapshot().terminalReason == WatchSessionEndReason.SENSOR_FAILURE) {
                stoppedAsSensorFailure = true
                break
            }
        }
        assertTrue(stoppedAsSensorFailure, "Expected SENSOR_FAILURE on EOF while recording")
    }

    @Test
    fun eofAfterOwnerStopDoesNotReplaceOwnerStopReason() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val pos = PipedOutputStream()
        val pis = PipedInputStream(pos)
        val fakeDevice = FakeAudioCaptureDevice(
            initialSilenced = false,
            customInputStream = pis,
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        assertTrue(recorder.snapshot().startSucceeded)

        // Owner stops first
        recorder.stop(WatchSessionEndReason.OWNER_STOP)
        assertEquals(WatchSessionEndReason.OWNER_STOP, recorder.snapshot().terminalReason)

        // Then stream hits EOF
        pos.close()
        Thread.sleep(50)

        // Must still be OWNER_STOP
        assertEquals(WatchSessionEndReason.OWNER_STOP, recorder.snapshot().terminalReason)
    }

    @Test
    fun errorCallbackYieldsSensorFailure() {
        val tempDir = Files.createTempDirectory("recorder-test").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val pos = PipedOutputStream()
        val pis = PipedInputStream(pos)
        val fakeDevice = FakeAudioCaptureDevice(
            initialSilenced = false,
            customInputStream = pis,
        )

        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        assertTrue(recorder.snapshot().startSucceeded)

        fakeDevice.triggerError()
        val snap = recorder.snapshot()
        assertFalse(snap.startSucceeded)
        assertEquals(WatchSessionEndReason.SENSOR_FAILURE, snap.terminalReason)

        pos.close()
    }

    @Test
    fun bufferedAdtsReadingReducesSyscallsWithByteExactParity() {
        val tempDir = Files.createTempDirectory("recorder-buffered-adts").toFile()
        val spoolStore = WatchSpoolStore(tempDir)
        val context = createTestContext(tempDir)

        val expectedConcat = java.io.ByteArrayOutputStream()
        val wireBytes = java.io.ByteArrayOutputStream()
        // Prefix with non-sync junk bytes (including false 0xFF 0x00) to verify sync recovery.
        wireBytes.write(byteArrayOf(0x00, 0x12, 0xFF.toByte(), 0x00, 0x77, 0xAB.toByte()))
        for (i in 0 until 20) {
            val payload = ByteArray(24 + (i % 8)) { ((i * 13 + it) and 0xFF).toByte() }
            val frame = buildAdtsFrame(payload)
            expectedConcat.write(frame)
            wireBytes.write(frame)
        }
        val rawStreamBytes = wireBytes.toByteArray()
        val readCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val allowRead = java.util.concurrent.CountDownLatch(1)
        val underlying = ByteArrayInputStream(rawStreamBytes)
        val countingInput = object : InputStream() {
            override fun read(): Int {
                allowRead.await(5, java.util.concurrent.TimeUnit.SECONDS)
                readCalls.incrementAndGet()
                return underlying.read()
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                allowRead.await(5, java.util.concurrent.TimeUnit.SECONDS)
                readCalls.incrementAndGet()
                return underlying.read(b, off, len)
            }
        }
        val fakeDevice = FakeAudioCaptureDevice(
            initialSilenced = false,
            customInputStream = countingInput,
        )
        val recorder = ContinuousAudioRecorder(
            context = context,
            spoolStore = spoolStore,
            captureDeviceFactory = { fakeDevice },
            elapsedClock = { System.nanoTime() / 1_000_000L },
        )

        recorder.start()
        val sessionId = spoolStore.readLiveSessionId()!!
        allowRead.countDown()
        val expected = expectedConcat.toByteArray()
        val framesFile = File(tempDir, "sessions/$sessionId/raw_frames.adts")
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline &&
            (recorder.snapshot().terminalReason == null || framesFile.length() < expected.size)
        ) {
            Thread.sleep(20)
        }

        assertEquals(WatchSessionEndReason.SENSOR_FAILURE, recorder.snapshot().terminalReason, "EOF must end with SENSOR_FAILURE")
        assertTrue(framesFile.isFile, "raw_frames.adts must exist")
        assertTrue(framesFile.readBytes().contentEquals(expected), "Buffered reader must emit byte-exact concatenated ADTS frames")
        assertTrue(
            readCalls.get() <= 4,
            "BufferedInputStream must collapse 20 ADTS frames into <= 4 underlying read() calls, observed ${readCalls.get()}",
        )
    }

    private val hour = 3_600_000L
    private val ten = java.time.Instant.parse("2026-11-09T10:00:00Z").toEpochMilli()
    private val copyingRemuxer = AacAdtsRemuxer { input, output ->
        output.writeBytes(input.readBytes())
        AacRemux(64, output.length())
    }

    /** Records one frame per clock reading and returns once every one of them is in, still recording. */
    private fun recordFrames(
        dir: File,
        store: WatchSpoolStore,
        clock: List<Long>,
        settled: (ContinuousAudioRecorder) -> Boolean,
    ): ContinuousAudioRecorder {
        // The recorder reads the clock once while it starts, before the first frame.
        val readings = java.util.concurrent.ConcurrentLinkedQueue(listOf(clock.first()) + clock)
        val output = PipedOutputStream()
        val recorder = ContinuousAudioRecorder(
            context = createTestContext(dir),
            spoolStore = store,
            captureDeviceFactory = { FakeAudioCaptureDevice(customInputStream = PipedInputStream(output, 1 shl 16)) },
            elapsedClock = { System.nanoTime() / 1_000_000L },
            wallClock = { readings.poll() ?: clock.last() },
            remuxer = copyingRemuxer,
            startSending = {},
        )
        recorder.start()
        clock.indices.forEach { output.write(buildAdtsFrame(byteArrayOf(it.toByte()))) }
        output.flush()
        waitFor("the frames to be recorded") { settled(recorder) }
        return recorder
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!done()) {
            assertTrue(System.nanoTime() < deadline, "Timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    private fun audioIn(bundle: File): List<Byte> {
        val decoded = assertIs<CodecResult.Success<DecodedBundle>>(WatchCourierCodec.decodeBundle(bundle.inputStream())).value
        assertTrue(decoded.header.endEpochMs > decoded.header.startEpochMs)
        // Each frame carries its own index as its only payload byte.
        return decoded.files.single { it.name == WatchCourierProtocol.FILE_NAME_AUDIO }.bytes.toList().chunked(8).map { it.last() }
    }

    @Test
    fun aClockSetBackMidWindowKeepsEveryFrameInTwoRecordings() {
        val dir = Files.createTempDirectory("recorder-clock-back").toFile()
        val store = WatchSpoolStore(dir)
        val clock = List(3) { ten + it * 64L } + List(3) { ten - hour + it * 64L }
        val recorder = recordFrames(dir, store, clock) { it.snapshot().lastInputTimestampEpochMs == clock.last() }
        recorder.stop()
        waitFor("both recordings to be saved") { store.listPendingFiles().size == 2 }

        // Oldest recording clock first: the frames after the step back.
        assertEquals(listOf(listOf<Byte>(3, 4, 5), listOf<Byte>(0, 1, 2)), store.listPendingFiles().map(::audioIn))
        assertEquals(2, store.listStagedBundles().map { it.second.bundleId }.toSet().size)
        assertFalse(store.hasLostMarker())
    }

    @Test
    fun aSmallStepBackOnTheSecondFrameStillSavesOneRecording() {
        val dir = Files.createTempDirectory("recorder-small-step").toFile()
        val store = WatchSpoolStore(dir)
        val recorder = recordFrames(dir, store, listOf(ten, ten - 200)) { it.snapshot().lastInputTimestampEpochMs == ten - 200 }
        recorder.stop()
        waitFor("the recording to be saved") { store.listPendingFiles().size == 1 }

        assertEquals(listOf<Byte>(0, 1), audioIn(store.listPendingFiles().single()))
        assertFalse(store.hasLostMarker())
    }

    @Test
    fun aRecordingThatDoesNotReadBackIsBuiltAgainAndRecordingGoesOn() {
        val dir = Files.createTempDirectory("recorder-unreadable-seal").toFile()
        val failures = java.util.concurrent.atomic.AtomicInteger(1)
        val store = WatchSpoolStore(
            spoolDir = dir,
            remuxer = copyingRemuxer,
            decodeStagedBundle = { if (failures.getAndDecrement() > 0) null else WatchSpoolStore.decodeStagedBundleFromDisk(it) },
        )
        val clock = listOf(ten, ten + 64, ten + 300_000)
        val recorder = recordFrames(dir, store, clock) { store.hasLostMarker() }
        try {
            assertTrue(recorder.receiving, "One recording that couldn't be saved must not end the session")
            assertTrue(store.listPendingFiles().isEmpty())

            store.recoverAbandonedSessions()

            assertEquals(listOf<Byte>(0, 1), audioIn(store.listPendingFiles().single()))
            assertTrue(recorder.receiving)
        } finally {
            recorder.stop()
        }
        waitFor("the second recording to be saved") { store.listPendingFiles().size == 2 }
        assertEquals(listOf(listOf<Byte>(0, 1), listOf<Byte>(2)), store.listPendingFiles().map(::audioIn))
    }

    @Test
    fun aFailedWriteRightAfterAWindowRollsOverSavesThatWindowOnce() {
        val dir = Files.createTempDirectory("recorder-rollover-failure").toFile()
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        fun openStore(generation: String) = WatchSpoolStore(
            spoolDir = dir,
            remuxer = copyingRemuxer,
            processGeneration = generation,
            syncOpenFrameStream = { if (syncs.incrementAndGet() == 3) throw java.io.IOException("disk") else it.fd.sync() },
        )
        val store = openStore("now")
        val recorder = recordFrames(dir, store, listOf(ten, ten + 64, ten + 300_000)) {
            it.snapshot().terminalReason != null && store.listPendingFiles().isNotEmpty()
        }
        assertEquals(WatchSessionEndReason.SENSOR_FAILURE, recorder.snapshot().terminalReason)
        waitFor("the raw audio to be let go") { File(dir, "sessions").listFiles().orEmpty().isEmpty() }

        // What a restarted app would find to send.
        openStore("restarted").recoverAbandonedSessions()

        assertEquals(listOf<Byte>(0, 1), audioIn(store.listPendingFiles().single()))
        assertFalse(store.hasLostMarker())
    }

    @Test
    fun boundarySyncFailureDuringRolloverStopsCleanlyAndSavesPriorWindowOnce() {
        val dir = Files.createTempDirectory("recorder-boundary-sync-failure").toFile()
        val syncs = java.util.concurrent.atomic.AtomicInteger()
        fun openStore(generation: String) = WatchSpoolStore(
            spoolDir = dir,
            remuxer = copyingRemuxer,
            processGeneration = generation,
            // Sync 1 = frame 0 immediate sync; frame 1 is dirty; sync 2 = rotateOpenSession boundary sync.
            syncOpenFrameStream = { if (syncs.incrementAndGet() == 2) throw java.io.IOException("disk") else it.fd.sync() },
            elapsedClock = { 0L },
        )
        val store = openStore("now")
        val recorder = recordFrames(dir, store, listOf(ten, ten + 64, ten + 300_000)) {
            it.snapshot().terminalReason != null && store.listPendingFiles().isNotEmpty()
        }
        assertEquals(WatchSessionEndReason.SENSOR_FAILURE, recorder.snapshot().terminalReason)
        waitFor("the raw audio to be let go") { File(dir, "sessions").listFiles().orEmpty().isEmpty() }

        openStore("restarted").recoverAbandonedSessions()

        assertEquals(listOf<Byte>(0, 1), audioIn(store.listPendingFiles().single()))
        assertFalse(store.hasLostMarker())
    }

    @Test
    fun readFramesLoopNotifiesImmediatelyOnFirstFrameAndTenSecondGapWithUpdatedSnapshot() {
        val dir = Files.createTempDirectory("recorder-status-push").toFile()
        val store = WatchSpoolStore(dir)
        // Elapsed clock: start() reads 1_000L; frame 0 -> 1_064L (fires); frame 1 -> 11_063L (+9_999 ms, no fire);
        // frame 2 -> 21_063L (+10_000 ms, fires).
        val elapsedQueue = java.util.concurrent.ConcurrentLinkedQueue(listOf(1_000L, 1_064L, 11_063L, 21_063L))
        val wallQueue = java.util.concurrent.ConcurrentLinkedQueue(listOf(ten, ten + 64L, ten + 10_063L, ten + 20_063L))
        val output = PipedOutputStream()
        val observedSnapshots = java.util.Collections.synchronizedList(mutableListOf<Pair<Long?, Long?>>())
        lateinit var recorder: ContinuousAudioRecorder
        recorder = ContinuousAudioRecorder(
            context = createTestContext(dir),
            spoolStore = store,
            captureDeviceFactory = { FakeAudioCaptureDevice(customInputStream = PipedInputStream(output, 1 shl 16)) },
            elapsedClock = { elapsedQueue.poll() ?: 21_063L },
            wallClock = { wallQueue.poll() ?: (ten + 20_063L) },
            remuxer = copyingRemuxer,
            startSending = {},
            onSessionStatusChanged = {
                val snap = recorder.snapshot()
                if (snap.lastInputElapsedMs != null) {
                    observedSnapshots += snap.lastInputElapsedMs to snap.lastInputTimestampEpochMs
                }
            },
        )
        try {
            recorder.start()
            // Frame 0: first accepted frame -> immediate notification with fresh snapshot.
            output.write(buildAdtsFrame(byteArrayOf(0)))
            output.flush()
            waitFor("first frame status notification") { observedSnapshots.size >= 1 }
            assertEquals(1, observedSnapshots.size)
            assertEquals(1_064L to (ten + 64L), observedSnapshots[0])

            // Frame 1: 9_999 ms elapsed gap -> must NOT trigger status notification.
            output.write(buildAdtsFrame(byteArrayOf(1)))
            output.flush()
            waitFor("frame 1 accepted") { recorder.snapshot().lastInputElapsedMs == 11_063L }
            assertEquals(1, observedSnapshots.size, "9,999 ms gap must not fire status notification")

            // Frame 2: 10_000 ms elapsed gap -> fires once with fresh snapshot already visible.
            output.write(buildAdtsFrame(byteArrayOf(2)))
            output.flush()
            waitFor("gap recovery status notification") { observedSnapshots.size >= 2 }
            assertEquals(2, observedSnapshots.size)
            assertEquals(21_063L to (ten + 20_063L), observedSnapshots[1])
        } finally {
            recorder.stop()
            runCatching { output.close() }
        }
    }

    @Test
    fun completedWindowWithNoValidAudioRecordsFailureStopsAndTriggersSending() {
        val dir = Files.createTempDirectory("recorder-no-valid-audio").toFile()
        val store = WatchSpoolStore(dir)
        val sendCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val remuxedSessions = java.util.Collections.synchronizedList(mutableListOf<String>())
        val clock = listOf(ten, ten + 300_000L)
        val readings = java.util.concurrent.ConcurrentLinkedQueue(listOf(clock.first()) + clock)
        val output = PipedOutputStream()
        val recorder = ContinuousAudioRecorder(
            context = createTestContext(dir),
            spoolStore = store,
            captureDeviceFactory = { FakeAudioCaptureDevice(customInputStream = PipedInputStream(output, 1 shl 16)) },
            elapsedClock = { System.nanoTime() / 1_000_000L },
            wallClock = { readings.poll() ?: clock.last() },
            remuxer = AacAdtsRemuxer { input, out ->
                remuxedSessions += (input.parentFile?.name ?: "")
                out.writeBytes(input.readBytes())
                AacRemux(64, out.length())
            },
            startSending = { sendCalls.incrementAndGet() },
        )
        try {
            recorder.start()
            val firstSessionId = store.readLiveSessionId()!!
            output.write(buildAdtsFrame(byteArrayOf(0)))
            output.flush()
            waitFor("first frame recorded") { recorder.snapshot().lastInputTimestampEpochMs == ten }

            // Corrupt the closed-to-be window's raw_frames.adts before window rollover.
            File(dir, "sessions/$firstSessionId/raw_frames.adts").writeBytes(byteArrayOf(1, 2, 3, 4))

            output.write(buildAdtsFrame(byteArrayOf(1)))
            output.flush()
            waitFor("NoValidAudio failure recorded and recorder stopped") {
                store.hasLostMarker() && recorder.snapshot().terminalReason != null && sendCalls.get() > 0
            }

            assertEquals(WatchSessionEndReason.SENSOR_FAILURE, recorder.snapshot().terminalReason)
            assertFalse(recorder.receiving)
            val marker = File(dir, "loss_$firstSessionId.marker")
            assertTrue(marker.isFile, "Expected loss marker for corrupted session")
            assertEquals("no_valid_audio", marker.readText().trim())
            assertFalse(firstSessionId in remuxedSessions, "Remuxer must not run when raw session has no valid ADTS")
            assertTrue(sendCalls.get() >= 1)
        } finally {
            recorder.stop()
            runCatching { output.close() }
        }
    }
}
