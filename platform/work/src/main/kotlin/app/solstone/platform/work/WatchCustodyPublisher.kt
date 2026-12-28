// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.work

import app.solstone.core.model.QueueState
import app.solstone.core.model.SegmentKey
import app.solstone.core.model.WireKeys
import app.solstone.core.segment.SealedSegment
import app.solstone.core.segment.SegmentPayload
import app.solstone.core.sources.PayloadRef
import app.solstone.core.sources.WATCH_STREAM
import app.solstone.core.spool.FileSpoolWriter
import app.solstone.core.spool.PayloadBytesProvider
import app.solstone.core.watch.courier.CodecResult
import app.solstone.core.watch.courier.DecodedBundle
import app.solstone.core.watch.courier.WatchBundleReceipt
import app.solstone.core.watch.courier.WatchCourierCodec
import app.solstone.core.watch.courier.WatchCourierProtocol
import app.solstone.platform.persistence.room.IntentSegmentMatch
import app.solstone.platform.persistence.room.SegmentDao
import app.solstone.platform.persistence.room.SegmentDao.WatchBundleCustodyResult
import app.solstone.platform.persistence.room.SegmentFileRow
import app.solstone.platform.persistence.room.SegmentRow
import app.solstone.platform.persistence.room.WatchBundleReceiptRow
import app.solstone.platform.persistence.room.WatchIntentFileDescriptor
import app.solstone.platform.persistence.room.WatchReceiptIntent
import app.solstone.platform.persistence.room.WatchReceiptIntentStore
import app.solstone.platform.persistence.room.WatchSpoolCustodyLock
import app.solstone.platform.persistence.room.occupiedDirSegments
import app.solstone.platform.persistence.room.segmentRowId
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Path
import java.time.LocalDate
import java.time.format.DateTimeFormatter

sealed interface PublishBundleResult {
    data class Ack(val receipt: WatchBundleReceipt) : PublishBundleResult
    data class Conflict(val reason: String) : PublishBundleResult
    data class VersionMismatch(val version: Int) : PublishBundleResult
    data class Rejected(val reason: String) : PublishBundleResult
}

class WatchCustodyPublisher(
    private val spoolDir: Path,
    private val dao: SegmentDao,
    private val nowProvider: () -> Long = System::currentTimeMillis,
) {
    fun publish(
        bundleInput: InputStream,
        onFirstCommit: () -> Unit = {},
    ): PublishBundleResult {
        val decodedResult = WatchCourierCodec.decodeBundle(bundleInput)
        val decoded = when (decodedResult) {
            is CodecResult.Success -> decodedResult.value
            is CodecResult.VersionMismatch -> return PublishBundleResult.VersionMismatch(decodedResult.version)
            is CodecResult.Malformed -> return PublishBundleResult.Rejected("Malformed bundle: ${decodedResult.reason}")
        }
        return publishDecoded(decoded, onFirstCommit)
    }

    fun publishDecoded(
        decoded: DecodedBundle,
        onFirstCommit: () -> Unit = {},
    ): PublishBundleResult {
        val header = decoded.header
        val bundleSha = decoded.bundleSha256

        if (!header.day.matches(DAY_PATTERN) ||
            runCatching { LocalDate.parse(header.day, DateTimeFormatter.BASIC_ISO_DATE) }.isFailure
        ) {
            return PublishBundleResult.Rejected("Invalid recording day: ${header.day}")
        }
        if (!header.segment.matches(SEGMENT_PATTERN)) {
            return PublishBundleResult.Rejected("Invalid recording key: ${header.segment}")
        }

        return WatchSpoolCustodyLock.withLock(spoolDir) {
            val intentStore = WatchReceiptIntentStore(spoolDir)

            // Fast-path duplicate check before writing an intent or sealing to disk.
            val existing = dao.receiptByBundleId(header.bundleId)
            if (existing != null) {
                intentStore.delete(header.bundleId)
                return@withLock if (existing.sha256.equals(bundleSha, ignoreCase = true)) {
                    PublishBundleResult.Ack(
                        WatchBundleReceipt(
                            protocolVersion = header.protocolVersion,
                            bundleId = header.bundleId,
                            sha256 = bundleSha,
                            sealGeneration = header.sealGeneration,
                            segmentId = existing.segmentId,
                            committedAt = existing.committedAt,
                        ),
                    )
                } else {
                    PublishBundleResult.Conflict("Existing bundle ${header.bundleId} carries differing SHA-256")
                }
            }

            // Recover a prior seal-to-Room crash before sealing a duplicate copy.
            val pendingIntent = intentStore.read(header.bundleId)
            if (pendingIntent != null) {
                when (val match = WatchReceiptIntentStore.findMatchingUnclaimedSegmentDir(spoolDir, pendingIntent, dao)) {
                    is IntentSegmentMatch.Verified -> {
                        val segmentRow = SegmentRow(
                            id = match.segmentId,
                            day = pendingIntent.day,
                            stream = WATCH_STREAM,
                            segment = pendingIntent.segment,
                            dirSegment = File(match.segmentDir.toString()).name,
                            state = QueueState.SEALED,
                            byteSize = match.parsed.manifest.files.sumOf { it.byteSize },
                            sealedAt = pendingIntent.startEpochMs,
                            homeInstanceId = null,
                            observerHandle = null,
                        )
                        val fileRows = match.parsed.manifest.files.map { file ->
                            SegmentFileRow(
                                segmentId = match.segmentId,
                                sourceId = file.sourceId,
                                name = file.name,
                                sha256 = file.sha256,
                                byteSize = file.byteSize,
                                mediaType = file.mediaType,
                                captureStartEpochMs = file.captureStartEpochMs,
                                captureEndEpochMs = file.captureEndEpochMs,
                            )
                        }
                        val receiptRow = WatchBundleReceiptRow(
                            bundleId = pendingIntent.bundleId,
                            sha256 = pendingIntent.sha256,
                            sealGeneration = pendingIntent.sealGeneration,
                            segmentId = match.segmentId,
                            committedAt = pendingIntent.committedAt,
                        )
                        val txResult = dao.insertWatchBundleReceiptTransaction(receiptRow, segmentRow, fileRows)
                        intentStore.delete(pendingIntent.bundleId)
                        if (txResult == WatchBundleCustodyResult.INSERTED) {
                            onFirstCommit()
                        }
                        if (!pendingIntent.sha256.equals(bundleSha, ignoreCase = true) ||
                            txResult == WatchBundleCustodyResult.CONFLICT_DIFFERENT_SHA
                        ) {
                            return@withLock PublishBundleResult.Conflict("Existing bundle ${header.bundleId} carries differing SHA-256")
                        }
                        return@withLock PublishBundleResult.Ack(
                            WatchBundleReceipt(
                                protocolVersion = header.protocolVersion,
                                bundleId = pendingIntent.bundleId,
                                sha256 = pendingIntent.sha256,
                                sealGeneration = pendingIntent.sealGeneration,
                                segmentId = match.segmentId,
                                committedAt = pendingIntent.committedAt,
                            ),
                        )
                    }
                    is IntentSegmentMatch.CorruptPayload -> {
                        if (!pendingIntent.sha256.equals(bundleSha, ignoreCase = true)) {
                            return@withLock PublishBundleResult.Conflict("Existing bundle ${header.bundleId} carries differing SHA-256")
                        }
                        return@withLock PublishBundleResult.Rejected("Corrupt staged watch payload for ${header.bundleId}")
                    }
                    IntentSegmentMatch.None -> Unit
                }
            }

            val filePayloadMap = decoded.files.associateBy { it.name }
            val wireKeys = WireKeys(
                day = header.day,
                segment = header.segment,
                startEpochMs = header.startEpochMs,
                endEpochMs = header.endEpochMs,
                zoneId = header.zoneId,
                utcOffsetSeconds = header.utcOffsetSeconds,
            )

            val payloads = decoded.files.map { file ->
                SegmentPayload(
                    sourceId = WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO,
                    ref = PayloadRef(
                        name = file.name,
                        mediaType = file.mediaType,
                        byteSize = file.byteSize,
                        sha256 = file.sha256,
                    ),
                    captureStartEpochMs = header.startEpochMs,
                    captureEndEpochMs = header.endEpochMs,
                )
            }

            val sealedSegment = SealedSegment(
                stream = WATCH_STREAM,
                key = SegmentKey(header.day, header.segment),
                wireKeys = wireKeys,
                payloads = payloads,
                gaps = emptyList(),
            )

            val committedAt = nowProvider()
            val intent = WatchReceiptIntent(
                bundleId = header.bundleId,
                sha256 = bundleSha,
                sealGeneration = header.sealGeneration,
                day = header.day,
                segment = header.segment,
                startEpochMs = header.startEpochMs,
                endEpochMs = header.endEpochMs,
                committedAt = committedAt,
                zoneId = header.zoneId,
                utcOffsetSeconds = header.utcOffsetSeconds,
                files = decoded.files.map { file ->
                    WatchIntentFileDescriptor(
                        sourceId = WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO,
                        name = file.name,
                        sha256 = file.sha256,
                        byteSize = file.byteSize,
                        mediaType = file.mediaType,
                    )
                },
            )
            intentStore.write(intent)

            val spoolWriter = FileSpoolWriter(
                baseDir = spoolDir,
                occupiedLeaves = { day, stream -> dao.occupiedDirSegments(day, stream) },
            )
            val provider = object : PayloadBytesProvider {
                override fun open(payload: SegmentPayload): InputStream {
                    val file = filePayloadMap[payload.ref.name] ?: error("Payload missing: ${payload.ref.name}")
                    return ByteArrayInputStream(file.bytes)
                }

                override fun release(payload: SegmentPayload) {}
            }

            val sealResult = try {
                spoolWriter.seal(sealedSegment, provider)
            } catch (t: Throwable) {
                runCatching {
                    if (WatchReceiptIntentStore.findMatchingUnclaimedSegmentDir(spoolDir, intent, dao) is IntentSegmentMatch.None) {
                        intentStore.delete(header.bundleId)
                    }
                }
                throw t
            }

            val dirSegment = File(sealResult.directory.toString()).name
            val segmentId = segmentRowId(header.day, WATCH_STREAM, dirSegment)

            val segmentRow = SegmentRow(
                id = segmentId,
                day = header.day,
                stream = WATCH_STREAM,
                segment = header.segment,
                dirSegment = dirSegment,
                state = QueueState.SEALED,
                byteSize = decoded.files.sumOf { it.byteSize },
                sealedAt = header.startEpochMs,
                homeInstanceId = null,
                observerHandle = null,
            )

            val fileRows = decoded.files.map { file ->
                SegmentFileRow(
                    segmentId = segmentId,
                    sourceId = WatchCourierProtocol.SOURCE_ID_WATCH_AUDIO,
                    name = file.name,
                    sha256 = file.sha256,
                    byteSize = file.byteSize,
                    mediaType = file.mediaType,
                    captureStartEpochMs = header.startEpochMs,
                    captureEndEpochMs = header.endEpochMs,
                )
            }

            val receiptRow = WatchBundleReceiptRow(
                bundleId = header.bundleId,
                sha256 = bundleSha,
                sealGeneration = header.sealGeneration,
                segmentId = segmentId,
                committedAt = committedAt,
            )

            val txResult = dao.insertWatchBundleReceiptTransaction(receiptRow, segmentRow, fileRows)
            intentStore.delete(header.bundleId)

            val receipt = WatchBundleReceipt(
                protocolVersion = header.protocolVersion,
                bundleId = header.bundleId,
                sha256 = bundleSha,
                sealGeneration = header.sealGeneration,
                segmentId = segmentId,
                committedAt = committedAt,
            )

            when (txResult) {
                WatchBundleCustodyResult.INSERTED -> {
                    onFirstCommit()
                    PublishBundleResult.Ack(receipt)
                }
                WatchBundleCustodyResult.DUPLICATE_SAME_SHA -> {
                    PublishBundleResult.Ack(receipt)
                }
                WatchBundleCustodyResult.CONFLICT_DIFFERENT_SHA -> {
                    PublishBundleResult.Conflict("Conflict: existing bundle with different sha")
                }
            }
        }
    }

    private companion object {
        val DAY_PATTERN = Regex("[0-9]{8}")
        val SEGMENT_PATTERN = Regex("[0-9]{6}_[1-9][0-9]*")
    }
}
