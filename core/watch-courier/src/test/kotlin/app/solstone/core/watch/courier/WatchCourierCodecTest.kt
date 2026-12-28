// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.watch.courier

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WatchCourierCodecTest {
    private val captureStart = Instant.parse("2026-11-09T17:00:00Z").toEpochMilli()

    @Test
    fun roundtripBundle() {
        val audioBytes = byteArrayOf(10, 20, 30, 40)
        val locationBytes = "{\"platform\":\"wearos\"}\n".toByteArray()

        val header = CourierBundleHeader(
            protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
            bundleId = "test-bundle-1",
            day = "20261109",
            segment = "100000_300",
            startEpochMs = captureStart,
            endEpochMs = captureStart + 300_000L,
            zoneId = "America/Denver",
            utcOffsetSeconds = -25200,
            sealGeneration = 1L,
        )

        val files = listOf(
            CourierFilePayload(
                name = WatchCourierProtocol.FILE_NAME_AUDIO,
                mediaType = WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                sha256 = WatchCourierCodec.sha256Hex(audioBytes),
                byteSize = audioBytes.size.toLong(),
                bytes = audioBytes,
            ),
            CourierFilePayload(
                name = WatchCourierProtocol.FILE_NAME_LOCATION,
                mediaType = WatchCourierProtocol.MEDIA_TYPE_LOCATION,
                sha256 = WatchCourierCodec.sha256Hex(locationBytes),
                byteSize = locationBytes.size.toLong(),
                bytes = locationBytes,
            ),
        )

        val baos = ByteArrayOutputStream()
        WatchCourierCodec.encodeBundle(header, files, baos)

        val decoded = WatchCourierCodec.decodeBundle(ByteArrayInputStream(baos.toByteArray()))
        assertIs<CodecResult.Success<DecodedBundle>>(decoded)

        val bundle = decoded.value
        assertEquals(header, bundle.header)
        assertEquals(files.size, bundle.files.size)
        assertEquals(files[0].name, bundle.files[0].name)
        assertEquals(files[0].sha256, bundle.files[0].sha256)
        assertTrue(files[0].bytes.contentEquals(bundle.files[0].bytes))
        assertEquals(files[1].name, bundle.files[1].name)
        assertEquals(files[1].sha256, bundle.files[1].sha256)
        assertTrue(files[1].bytes.contentEquals(bundle.files[1].bytes))
    }

    @Test
    fun roundtripReceipt() {
        val receipt = WatchBundleReceipt(
            protocolVersion = WatchCourierProtocol.PROTOCOL_VERSION,
            bundleId = "bundle-xyz",
            sha256 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
            sealGeneration = 42L,
            segmentId = "20261109/watch/100000_300",
            committedAt = 123456789L,
        )

        val bytes = WatchCourierCodec.encodeReceipt(receipt)
        val decoded = WatchCourierCodec.decodeReceipt(bytes)
        assertIs<CodecResult.Success<WatchBundleReceipt>>(decoded)
        assertEquals(receipt, decoded.value)
    }

    @Test
    fun decodeBundleRejectsVersionMismatch() {
        val header = CourierBundleHeader(
            protocolVersion = 999, // Future version
            bundleId = "bundle-1",
            day = "20261109",
            segment = "170000_300",
            startEpochMs = captureStart,
            endEpochMs = captureStart + 300_000L,
            zoneId = "UTC",
            utcOffsetSeconds = 0,
            sealGeneration = 1L,
        )
        val files = listOf(
            CourierFilePayload(
                name = WatchCourierProtocol.FILE_NAME_AUDIO,
                mediaType = WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                sha256 = WatchCourierCodec.sha256Hex(byteArrayOf(1)),
                byteSize = 1,
                bytes = byteArrayOf(1),
            ),
        )
        val baos = ByteArrayOutputStream()
        WatchCourierCodec.encodeBundle(header, files, baos)

        val result = WatchCourierCodec.decodeBundle(ByteArrayInputStream(baos.toByteArray()))
        assertIs<CodecResult.VersionMismatch>(result)
        assertEquals(999, result.version)
    }

    @Test
    fun decodeBundleRejectsMalformedBytes() {
        val garbage = byteArrayOf(0, 1, 2, 3)
        val result = WatchCourierCodec.decodeBundle(ByteArrayInputStream(garbage))
        assertIs<CodecResult.Malformed>(result)
    }

    @Test
    fun decodeReceiptRejectsMalformedBytes() {
        val garbage = byteArrayOf(9, 9, 9)
        val result = WatchCourierCodec.decodeReceipt(garbage)
        assertIs<CodecResult.Malformed>(result)
    }

    private fun validHeader(
        protocolVersion: Int = WatchCourierProtocol.PROTOCOL_VERSION,
        bundleId: String = "stream-bundle-1",
    ) = CourierBundleHeader(
        protocolVersion = protocolVersion,
        bundleId = bundleId,
        day = "20261109",
        segment = "100000_300",
        startEpochMs = captureStart,
        endEpochMs = captureStart + 300_000L,
        zoneId = "America/Denver",
        utcOffsetSeconds = -25200,
        sealGeneration = 1L,
    )

    @Test
    fun encodeBundleStreamingIsByteIdenticalToEncodeBundleForSingleAndMultiFile() {
        val audioBytes = ByteArray(20_000) { ((it * 31 + 7) and 0xFF).toByte() }
        val locationBytes = "{\"platform\":\"wearos\",\"lat\":40.015,\"lon\":-105.27}\n".toByteArray()
        val header = validHeader()
        val audioSha = WatchCourierCodec.sha256Hex(audioBytes)
        val locSha = WatchCourierCodec.sha256Hex(locationBytes)

        val tempAudio = Files.createTempFile("watch-codec-audio", ".m4a").toFile()
        try {
            tempAudio.writeBytes(audioBytes)
            val fileDigest = WatchCourierCodec.sha256File(tempAudio)
            assertEquals(audioSha, fileDigest.sha256)
            assertEquals(audioBytes.size.toLong(), fileDigest.byteSize)

            // 1-file bundle (audio only)
            val expectedSingle = ByteArrayOutputStream().also {
                WatchCourierCodec.encodeBundle(
                    header,
                    listOf(
                        CourierFilePayload(
                            WatchCourierProtocol.FILE_NAME_AUDIO,
                            WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                            audioSha,
                            audioBytes.size.toLong(),
                            audioBytes,
                        ),
                    ),
                    it,
                )
            }.toByteArray()
            val actualSingle = ByteArrayOutputStream().also {
                WatchCourierCodec.encodeBundleStreaming(
                    header,
                    listOf(
                        CourierFileSource(
                            WatchCourierProtocol.FILE_NAME_AUDIO,
                            WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                            fileDigest.sha256,
                            fileDigest.byteSize,
                            openInput = { tempAudio.inputStream() },
                        ),
                    ),
                    it,
                )
            }.toByteArray()
            assertTrue(expectedSingle.contentEquals(actualSingle))

            // 2-file bundle (audio + location)
            val expectedMulti = ByteArrayOutputStream().also {
                WatchCourierCodec.encodeBundle(
                    header,
                    listOf(
                        CourierFilePayload(
                            WatchCourierProtocol.FILE_NAME_AUDIO,
                            WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                            audioSha,
                            audioBytes.size.toLong(),
                            audioBytes,
                        ),
                        CourierFilePayload(
                            WatchCourierProtocol.FILE_NAME_LOCATION,
                            WatchCourierProtocol.MEDIA_TYPE_LOCATION,
                            locSha,
                            locationBytes.size.toLong(),
                            locationBytes,
                        ),
                    ),
                    it,
                )
            }.toByteArray()
            val actualMulti = ByteArrayOutputStream().also {
                WatchCourierCodec.encodeBundleStreaming(
                    header,
                    listOf(
                        CourierFileSource(
                            WatchCourierProtocol.FILE_NAME_AUDIO,
                            WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                            fileDigest.sha256,
                            fileDigest.byteSize,
                            openInput = { tempAudio.inputStream() },
                        ),
                        CourierFileSource(
                            WatchCourierProtocol.FILE_NAME_LOCATION,
                            WatchCourierProtocol.MEDIA_TYPE_LOCATION,
                            locSha,
                            locationBytes.size.toLong(),
                            openInput = { ByteArrayInputStream(locationBytes) },
                        ),
                    ),
                    it,
                )
            }.toByteArray()
            assertTrue(expectedMulti.contentEquals(actualMulti))
        } finally {
            tempAudio.delete()
        }
    }

    @Test
    fun encodeBundleStreamingRejectsLengthAndDigestMismatches() {
        val audioBytes = ByteArray(10_000) { (it and 0xFF).toByte() }
        val audioSha = WatchCourierCodec.sha256Hex(audioBytes)
        val header = validHeader()

        // Shorter stream than declared byteSize
        assertFailsWith<IOException> {
            WatchCourierCodec.encodeBundleStreaming(
                header,
                listOf(
                    CourierFileSource(
                        WatchCourierProtocol.FILE_NAME_AUDIO,
                        WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                        audioSha,
                        audioBytes.size.toLong(),
                        openInput = { ByteArrayInputStream(audioBytes.copyOf(audioBytes.size - 1)) },
                    ),
                ),
                ByteArrayOutputStream(),
            )
        }

        // Longer stream than declared byteSize (even with matching prefix digest)
        assertFailsWith<IOException> {
            WatchCourierCodec.encodeBundleStreaming(
                header,
                listOf(
                    CourierFileSource(
                        WatchCourierProtocol.FILE_NAME_AUDIO,
                        WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                        audioSha,
                        audioBytes.size.toLong(),
                        openInput = { ByteArrayInputStream(audioBytes + byteArrayOf(42)) },
                    ),
                ),
                ByteArrayOutputStream(),
            )
        }

        // Equal-length stream with mismatched SHA-256
        val mutated = audioBytes.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertFailsWith<IOException> {
            WatchCourierCodec.encodeBundleStreaming(
                header,
                listOf(
                    CourierFileSource(
                        WatchCourierProtocol.FILE_NAME_AUDIO,
                        WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                        audioSha,
                        audioBytes.size.toLong(),
                        openInput = { ByteArrayInputStream(mutated) },
                    ),
                ),
                ByteArrayOutputStream(),
            )
        }
    }

    @Test
    fun verifyBundleMatchesDecodeBundleForMultiBufferPayload() {
        val audioBytes = ByteArray(20_000) { ((it * 17 + 3) and 0xFF).toByte() }
        val locationBytes = "{\"platform\":\"wearos\"}\n".toByteArray()
        val header = validHeader()
        val rawBytes = ByteArrayOutputStream().also {
            WatchCourierCodec.encodeBundle(
                header,
                listOf(
                    CourierFilePayload(
                        WatchCourierProtocol.FILE_NAME_AUDIO,
                        WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                        WatchCourierCodec.sha256Hex(audioBytes),
                        audioBytes.size.toLong(),
                        audioBytes,
                    ),
                    CourierFilePayload(
                        WatchCourierProtocol.FILE_NAME_LOCATION,
                        WatchCourierProtocol.MEDIA_TYPE_LOCATION,
                        WatchCourierCodec.sha256Hex(locationBytes),
                        locationBytes.size.toLong(),
                        locationBytes,
                    ),
                ),
                it,
            )
        }.toByteArray()

        val decoded = assertIs<CodecResult.Success<DecodedBundle>>(
            WatchCourierCodec.decodeBundle(ByteArrayInputStream(rawBytes)),
        ).value
        val verified = assertIs<CodecResult.Success<VerifiedBundle>>(
            WatchCourierCodec.verifyBundle(ByteArrayInputStream(rawBytes)),
        ).value

        assertEquals(decoded.header, verified.header)
        assertEquals(decoded.bundleSha256, verified.bundleSha256)
        assertEquals(WatchCourierCodec.sha256Hex(rawBytes), verified.bundleSha256)
    }

    @Test
    fun verifyBundleClassifiesFormatErrorsAndPropagatesIoAndJvmErrors() {
        val audioBytes = ByteArray(10_000) { (it and 0xFF).toByte() }
        val validRaw = ByteArrayOutputStream().also {
            WatchCourierCodec.encodeBundle(
                validHeader(),
                listOf(
                    CourierFilePayload(
                        WatchCourierProtocol.FILE_NAME_AUDIO,
                        WatchCourierProtocol.MEDIA_TYPE_AUDIO,
                        WatchCourierCodec.sha256Hex(audioBytes),
                        audioBytes.size.toLong(),
                        audioBytes,
                    ),
                ),
                it,
            )
        }.toByteArray()

        // VersionMismatch
        val futureRaw = validRaw.copyOf().also { it[7] = 99 }
        val versionMismatch = assertIs<CodecResult.VersionMismatch>(
            WatchCourierCodec.verifyBundle(ByteArrayInputStream(futureRaw)),
        )
        assertEquals(99, versionMismatch.version)

        // EOFException mid-header and mid-payload -> Malformed
        assertIs<CodecResult.Malformed>(
            WatchCourierCodec.verifyBundle(ByteArrayInputStream(validRaw.copyOf(10))),
        )
        assertIs<CodecResult.Malformed>(
            WatchCourierCodec.verifyBundle(ByteArrayInputStream(validRaw.copyOf(validRaw.size - 1))),
        )

        // UTFDataFormatException (invalid modified UTF-8 sequence in bundleId) -> Malformed
        val badUtf = ByteArrayOutputStream().also { baos ->
            val dos = DataOutputStream(baos)
            dos.writeInt(0x534F4C57)
            dos.writeInt(WatchCourierProtocol.PROTOCOL_VERSION)
            dos.writeShort(2)
            dos.writeByte(0xC0)
            dos.writeByte(0x00)
            dos.flush()
        }.toByteArray()
        assertIs<CodecResult.Malformed>(WatchCourierCodec.verifyBundle(ByteArrayInputStream(badUtf)))

        // DateTimeException (invalid calendar date in header) -> Malformed
        val badDate = ByteArrayOutputStream().also { baos ->
            val dos = DataOutputStream(baos)
            dos.writeInt(0x534F4C57)
            dos.writeInt(WatchCourierProtocol.PROTOCOL_VERSION)
            dos.writeUTF("bundle-bad-date")
            dos.writeUTF("20260230")
            dos.writeUTF("100000_300")
            dos.writeLong(captureStart)
            dos.writeLong(captureStart + 300_000L)
            dos.writeUTF("UTC")
            dos.writeInt(0)
            dos.writeLong(1L)
            dos.writeInt(1)
            dos.flush()
        }.toByteArray()
        assertIs<CodecResult.Malformed>(WatchCourierCodec.verifyBundle(ByteArrayInputStream(badDate)))

        // Per-file SHA-256 mismatch -> Malformed
        val flippedPayload = validRaw.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        assertIs<CodecResult.Malformed>(WatchCourierCodec.verifyBundle(ByteArrayInputStream(flippedPayload)))

        // Trailing bytes -> Malformed
        assertIs<CodecResult.Malformed>(
            WatchCourierCodec.verifyBundle(ByteArrayInputStream(validRaw + byteArrayOf(0x00))),
        )

        // Mid-stream non-EOF IOException inside payload bytes must propagate (never misclassified as Malformed)
        val failingIoStream = object : InputStream() {
            private var pos = 0
            override fun read(): Int {
                if (pos >= 4096) throw IOException("simulated disk read error")
                return validRaw[pos++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= 4096) throw IOException("simulated disk read error")
                val n = minOf(len, 4096 - pos)
                System.arraycopy(validRaw, pos, b, off, n)
                pos += n
                return n
            }
        }
        assertFailsWith<IOException> { WatchCourierCodec.verifyBundle(failingIoStream) }

        // OutOfMemoryError must propagate (never misclassified as Malformed)
        val failingOomStream = object : InputStream() {
            override fun read(): Int = throw OutOfMemoryError("simulated oom")
            override fun read(b: ByteArray, off: Int, len: Int): Int = throw OutOfMemoryError("simulated oom")
        }
        assertFailsWith<OutOfMemoryError> { WatchCourierCodec.verifyBundle(failingOomStream) }
    }
}
