// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.os.Build
import app.solstone.core.observer.HeicExif
import app.solstone.core.observer.INTAKE_MAX_BYTES
import app.solstone.core.observer.INTAKE_MIN_FREE_BYTES
import app.solstone.core.observer.IntakeDecision
import app.solstone.core.observer.IntakeRefusal
import app.solstone.core.observer.intakeDecision
import app.solstone.core.observer.intakeMayCopy
import app.solstone.core.observer.intakeMayStart
import app.solstone.core.observer.intakeName
import app.solstone.core.observer.intakeTextName
import app.solstone.observer.scaffold.ObserverApplication
import app.solstone.platform.persistence.room.IMPORT_SCRATCH_DIRECTORY
import app.solstone.platform.persistence.room.IMPORT_AREA_FILE
import app.solstone.platform.persistence.room.IMPORT_CONTEXT_FILE
import app.solstone.platform.persistence.room.ImportCustodyStore
import app.solstone.platform.persistence.room.SolstonePersistenceDatabase
import app.solstone.platform.persistence.room.openSolstonePersistenceDatabase
import app.solstone.platform.work.SyncScheduler
import app.solstone.platform.work.importStoreRoot
import app.solstone.core.sources.MAIN_STREAM
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One item handed to intake. Provider streams are opened on the copy worker while the activity's grant holds. */
internal sealed interface IntakeItem {
    val label: String

    data class Stream(
        val displayName: String?,
        val mime: String?,
        val scheme: String?,
        val reportedSize: Long?,
        /** Null when the stream could not be opened. */
        val input: InputStream? = null,
        /** Optional owner-written text shared alongside an image. */
        val caption: String? = null,
        /** The journal page's card and choices, when the page handed this pick over. */
        val handoff: IntakeHandoff? = null,
        val open: (() -> InputStream?)? = null,
        val capturedAt: String? = null,
        val refusal: IntakeRefusal? = null,
        val folder: ((File, (Long) -> Unit) -> List<IntakeItem>)? = null,
    ) : IntakeItem {
        override val label: String get() = displayName ?: "item"
    }

    data class Refused(override val label: String, val reason: IntakeRefusal) : IntakeItem

    data class Text(val text: String, val title: String? = null) : IntakeItem {
        override val label: String get() = title ?: intakeTextName(text)
    }
}

/** The journal import page's card ([area]) and the owner's choices for it ([context], JSON object text). */
internal data class IntakeHandoff(val area: String, val context: String)

internal data class IntakeRefused(val label: String, val reason: IntakeRefusal)

/** One item saved on this device: its queue id and the name the owner knows it by. */
internal data class IntakeSaved(val id: String, val label: String)

/** What one intake did: each item saved on this device, and each refusal with why. */
internal data class IntakeOutcome(val saved: List<IntakeSaved>, val refused: List<IntakeRefused>) {
    val accepted: Int get() = saved.size
}

internal sealed interface IntakeState {
    data object Idle : IntakeState
    data class Copying(val done: Int, val total: Int) : IntakeState
    data class Finished(val outcome: IntakeOutcome, val submission: Long) : IntakeState
}

/**
 * Copies owner-shared and owner-picked items into the import store, one intake at a time and
 * application-wide, so leaving the screen that started it doesn't stop it. A copy is checked
 * against the journal's size limit and against the free space capture needs as it goes. While an
 * intake runs, a marker records it, so one cut short by the process ending is reported afterwards
 * rather than lost silently.
 */
internal class ImportIntake(
    val store: ImportCustodyStore,
    private val root: File,
    private val requestRun: () -> Unit,
    private val usableSpace: () -> Long,
    private val canConvertHeic: Boolean = Companion.canConvertHeic,
    private val maxBytes: Long = INTAKE_MAX_BYTES,
    private val minFree: Long = INTAKE_MIN_FREE_BYTES,
    private val convertHeic: (File, File) -> Unit = ::heicToJpeg,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor { Thread(it, "import-intake").apply { isDaemon = true } },
) {
    private val submissions = java.util.concurrent.atomic.AtomicLong()
    private val running = File(root, ".intake-running")
    private val interruptedMarker = File(root, ".intake-interrupted")
    private val _state = MutableStateFlow<IntakeState>(IntakeState.Idle)
    val state: StateFlow<IntakeState> = _state.asStateFlow()

    /** Whether an earlier intake was cut short and its owner hasn't been told yet. */
    val interrupted: Boolean get() = interruptedMarker.exists()

    init {
        // An intake marker left from an earlier process means that intake never finished: its
        // staging copies are abandoned now, and the owner is told it didn't finish.
        if (running.exists()) {
            root.mkdirs()
            runCatching { interruptedMarker.createNewFile() }
            File(root, ".staging").listFiles()?.forEach { store.abandon(it.name) }
            File(root, IMPORT_SCRATCH_DIRECTORY).deleteRecursively()
            running.delete()
        }
    }

    fun dismissInterrupted() {
        interruptedMarker.delete()
    }

    /** Copy [items] on the intake thread; [onDone] receives the outcome there. */
    fun submit(items: List<IntakeItem>, onProgress: (Int, Int) -> Unit = { _, _ -> }, onDone: (IntakeOutcome) -> Unit = {}) {
        if (items.isEmpty()) return
        val submission = submissions.incrementAndGet()
        executor.execute {
            val outcome = try {
                run(items, onProgress)
            } catch (e: Exception) {
                IntakeOutcome(emptyList(), items.map { IntakeRefused(it.label, (e as? IntakeFailure)?.reason ?: IntakeRefusal.UNREADABLE) })
            }
            _state.value = IntakeState.Finished(outcome, submission)
            runCatching { onDone(outcome) }
        }
    }

    private fun run(selected: List<IntakeItem>, onProgress: (Int, Int) -> Unit): IntakeOutcome {
        root.mkdirs()
        runCatching { running.createNewFile() }
        val saved = mutableListOf<IntakeSaved>()
        val refused = mutableListOf<IntakeRefused>()
        val scratch = File(root, IMPORT_SCRATCH_DIRECTORY)
        scratch.mkdirs()
        val reserve: (Long) -> Unit = { size ->
            if (usableSpace() - size < minFree) throw IntakeFailure(IntakeRefusal.NO_SPACE)
        }
        try {
            val group = prepareNote(selected, scratch, false, reserve)
            val items = group.flatMap { item ->
                val folder = (item as? IntakeItem.Stream)?.folder
                if (folder == null) listOf(item) else try {
                    folder(scratch, reserve)
                } catch (e: Exception) {
                    listOf(IntakeItem.Refused(item.label, (e as? IntakeFailure)?.reason ?: IntakeRefusal.FOLDER))
                }
            }
            items.forEachIndexed { index, item ->
                _state.value = IntakeState.Copying(index, items.size)
                onProgress(index, items.size)
                val taken = try {
                    take(item)
                } catch (_: IOException) {
                    Taken.No(IntakeRefusal.UNREADABLE)
                } catch (_: RuntimeException) {
                    Taken.No(IntakeRefusal.UNREADABLE)
                }
                when (taken) {
                    is Taken.Yes -> saved += IntakeSaved(taken.id, item.label)
                    is Taken.No -> {
                        refused += IntakeRefused(item.label, taken.reason)
                        val caption = (item as? IntakeItem.Stream)?.caption
                        if (caption != null) {
                            val fallback = IntakeItem.Text(caption)
                            when (val result = take(fallback)) {
                                is Taken.Yes -> saved += IntakeSaved(result.id, fallback.label)
                                is Taken.No -> refused += IntakeRefused(fallback.label, result.reason)
                            }
                        }
                    }
                }
            }
        } finally {
            scratch.deleteRecursively()
            selected.forEach { (it as? IntakeItem.Stream)?.input?.let { input -> runCatching { input.close() } } }
            running.delete()
        }
        if (saved.isNotEmpty()) runCatching(requestRun)
        return IntakeOutcome(saved, refused)
    }

    private sealed interface Taken {
        data class Yes(val id: String) : Taken
        data class No(val reason: IntakeRefusal) : Taken
    }

    /** Take one item into the store: its queue id when it was saved, otherwise why it wasn't. */
    private fun take(item: IntakeItem): Taken {
        var id: String? = null
        val refusal = when (item) {
            is IntakeItem.Refused -> item.reason
            is IntakeItem.Text -> takeText(item) { id = it }
            is IntakeItem.Stream -> takeStream(item) { id = it }
        }
        return if (refusal == null) Taken.Yes(checkNotNull(id)) else Taken.No(refusal)
    }

    private fun takeText(item: IntakeItem.Text, began: (String) -> Unit): IntakeRefusal? {
        val bytes = item.text.toByteArray(Charsets.UTF_8)
        intakeMayStart(bytes.size.toLong(), usableSpace(), maxBytes, minFree)?.let { return it }
        val id = store.begin(if (item.title.isNullOrBlank()) "text" else "file")?.also(began) ?: return IntakeRefusal.NO_SPACE
        return try {
            Files.write(staged(id).toPath(), bytes)
            if (store.publish(id, intakeName(item.label, "text/plain"), "text/plain", bytes.size.toLong())) null else abandon(id, IntakeRefusal.NO_SPACE)
        } catch (e: IOException) {
            abandon(id, IntakeRefusal.NO_SPACE)
        }
    }

    private fun takeStream(item: IntakeItem.Stream, began: (String) -> Unit): IntakeRefusal? {
        item.refusal?.let { return it }
        val decision = intakeDecision(item.scheme, item.mime, canConvertHeic)
        if (decision is IntakeDecision.Refuse) return decision.reason

        intakeMayStart(item.reportedSize, usableSpace(), maxBytes, minFree)?.let { return it }
        val source = item.input ?: item.open?.invoke() ?: return IntakeRefusal.UNREADABLE
        return source.buffered().use { input ->
            input.mark(64)
            val header = ByteArray(64)
            var length = 0
            while (length < header.size) {
                val n = input.read(header, length, header.size - length)
                if (n <= 0) break
                length += n
            }
            input.reset()
            val detected = app.solstone.core.observer.intakeHeaderMime(header.copyOf(length))
            val mime = if (item.mime == null || item.mime == "application/octet-stream" || item.mime.endsWith("/*")) detected ?: item.mime else item.mime
            stageStream(item.copy(mime = mime), input, intakeDecision(item.scheme, mime, canConvertHeic), began)
        }
    }

    private fun stageStream(item: IntakeItem.Stream, input: InputStream, decision: IntakeDecision, began: (String) -> Unit): IntakeRefusal? {
        val id = store.begin("file")?.also(began) ?: return IntakeRefusal.NO_SPACE
        val payload = staged(id)
        return try {
            item.handoff?.let { writeHandoff(id, it) }
            item.capturedAt?.let { File(payload.parentFile, "captured_at.txt").writeText(it) }
            when (decision) {
                is IntakeDecision.Accept -> {
                    copy(input, payload)?.let { return abandon(id, it) }
                    if (decision.mime == "image/tiff" || item.displayName?.substringAfterLast('.')?.lowercase() in setOf("tif", "tiff")) {
                        val converted = File(payload.parentFile, "rendition.jpg")
                        val ok = try { tiffToJpeg(payload, converted) } catch (_: Exception) { false }
                        if (ok) {
                            if (converted.length() > maxBytes) return abandon(id, IntakeRefusal.TOO_LARGE)
                            if (usableSpace() < minFree) return abandon(id, IntakeRefusal.NO_SPACE)
                            Files.move(converted.toPath(), payload.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                            writeCaption(id, item.caption)
                            return finish(id, intakeName(item.displayName, "image/tiff", true), "image/jpeg", payload)
                        }
                        converted.delete()
                    }
                    if (decision.mime == "application/zip" || item.displayName?.endsWith(".zip", true) == true) {
                        normalizeAppleJournal(payload) { bytes ->
                            if (usableSpace() - bytes < minFree) throw IntakeFailure(IntakeRefusal.NO_SPACE)
                        }
                        if (payload.length() > maxBytes) return abandon(id, IntakeRefusal.TOO_LARGE)
                    }
                    writeCaption(id, item.caption)
                    finish(id, intakeName(item.displayName, decision.mime), decision.mime, payload)
                }
                IntakeDecision.ConvertToJpeg -> {
                    val raw = File(payload.parentFile, "original")
                    copy(input, raw)?.let { return abandon(id, it) }
                    // A photo this device can't decode or re-encode fails the same way every
                    // time, so it is a conversion refusal, not a read that adding again could fix.
                    try {
                        convertHeic(raw, payload)
                    } catch (_: Exception) {
                        return abandon(id, IntakeRefusal.CANNOT_CONVERT)
                    }
                    if (payload.length() > maxBytes) return abandon(id, IntakeRefusal.TOO_LARGE)
                    if (usableSpace() < minFree) return abandon(id, IntakeRefusal.NO_SPACE)
                    raw.delete()
                    writeCaption(id, item.caption)
                    finish(id, intakeName(item.displayName, item.mime.orEmpty(), convertedToJpeg = true), "image/jpeg", payload)
                }
                is IntakeDecision.Refuse -> abandon(id, decision.reason)
            }
        } catch (e: Exception) {
            abandon(id, (e as? IntakeFailure)?.reason ?: IntakeRefusal.UNREADABLE)
        }
    }

    private fun finish(id: String, name: String, mime: String, payload: File): IntakeRefusal? =
        if (store.publish(id, name, mime, payload.length())) null else abandon(id, IntakeRefusal.NO_SPACE)

    /** Copy [input] to [target], stopping at the size limit or the free-space floor. */
    private fun copy(input: InputStream, target: File): IntakeRefusal? {
        target.outputStream().use { out ->
            val buffer = ByteArray(COPY_CHUNK)
            var copied = 0L
            var sinceCheck = SPACE_CHECK_EVERY
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (copied + read > maxBytes) return IntakeRefusal.TOO_LARGE
                // The size limit is exact (above); this checks only that the next stretch of
                // the copy leaves capture its room.
                if (sinceCheck >= SPACE_CHECK_EVERY) {
                    intakeMayCopy(0, SPACE_CHECK_EVERY, usableSpace(), Long.MAX_VALUE, minFree)?.let { return it }
                    sinceCheck = 0
                }
                out.write(buffer, 0, read)
                copied += read
                sinceCheck += read
            }
        }
        return null
    }

    private fun staged(id: String): File = File(File(File(root, ".staging"), id), "payload")

    private fun writeHandoff(id: String, handoff: IntakeHandoff) {
        val dir = File(File(root, ".staging"), id)
        Files.write(File(dir, IMPORT_AREA_FILE).toPath(), handoff.area.toByteArray(Charsets.UTF_8))
        Files.write(File(dir, IMPORT_CONTEXT_FILE).toPath(), handoff.context.toByteArray(Charsets.UTF_8))
    }

    private fun writeCaption(id: String, caption: String?) {
        val trimmed = caption?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val file = File(File(File(root, ".staging"), id), "caption.txt")
        Files.write(file.toPath(), trimmed.toByteArray(Charsets.UTF_8))
    }

    private fun abandon(id: String, reason: IntakeRefusal): IntakeRefusal {
        store.abandon(id)
        return reason
    }

    /** The finished intake's result has been seen; the pane stops showing it. */
    fun consumeFinished(submission: Long) {
        val finished = _state.value as? IntakeState.Finished ?: return
        if (submission == finished.submission) _state.compareAndSet(finished, IntakeState.Idle)
    }

    internal fun shutdownExecutor() {
        executor.shutdown()
        runCatching { executor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS) }
    }

    companion object {
        /** This device can convert HEIC/HEIF photos to JPEG (Android 9 and later). */
        val canConvertHeic: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

        private const val COPY_CHUNK = 64 * 1024
        private const val SPACE_CHECK_EVERY = 4L * 1024 * 1024

        @Volatile
        private var instance: ImportIntake? = null
        private var cachedDb: SolstonePersistenceDatabase? = null
        private var ownedDb: SolstonePersistenceDatabase? = null

        /** The one intake for this process. Rebinds cleanly if the shared persistence database rotates. */
        fun get(context: Context): ImportIntake = synchronized(this) {
            val app = context.applicationContext
            val sharedDb = (app as? ObserverApplication)?.persistenceDatabase()
            val current = instance
            if (current != null && (sharedDb == null || cachedDb === sharedDb)) {
                return current
            }
            current?.shutdownExecutor()
            ownedDb?.close()
            val db = sharedDb ?: openSolstonePersistenceDatabase(app)
            cachedDb = db
            ownedDb = if (sharedDb == null) db else null
            val root = importStoreRoot(app)
            ImportIntake(
                store = ImportCustodyStore(root.toPath(), db.importDao()),
                root = root,
                requestRun = { ImportUploadScheduler.scheduleForImports(app) },
                usableSpace = { app.filesDir.usableSpace },
            ).also { instance = it }
        }

        /** For a test that has deleted the database: the next [get] binds to the new one. */
        internal fun forgetForTest() = synchronized(this) {
            instance?.shutdownExecutor()
            instance = null
            cachedDb = null
            ownedDb?.close()
            ownedDb = null
        }
    }
}

/** Decode a HEIC/HEIF photo and write it as JPEG carrying its EXIF metadata (Android 9+). */
internal fun heicToJpeg(source: File, target: File) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) throw IOException("HEIC conversion needs Android 9")
    val bitmap = try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            val w = info.size.width
            val h = info.size.height
            val pixels = w.toLong() * h
            if (pixels <= 0 || pixels > 200_000_000L) throw IOException("image dimensions")
            val budget = (Runtime.getRuntime().maxMemory() / 24).coerceAtMost(32_000_000L)
            val scale = minOf(1.0, 8192.0 / maxOf(w, h), kotlin.math.sqrt(budget.toDouble() / pixels))
            decoder.setTargetSize(maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()))
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }
    } catch (e: OutOfMemoryError) { throw IOException("image memory", e) }
    try {
        encodeUprightJpeg(bitmap, readHeifExif(source)?.let(HeicExif::rebuildUprightExifTiff), target)
    } finally { bitmap.recycle() }
}

internal fun encodeUprightJpeg(bitmap: Bitmap, tiff: ByteArray?, target: File) {
    val encoded = File.createTempFile("upright-", ".jpg", target.parentFile)
    try {
        encoded.outputStream().buffered().use { out ->
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)) throw IOException("JPEG encode failed")
        }
        val header = tiff?.let { HeicExif.injectExifApp1(byteArrayOf(0xff.toByte(), 0xd8.toByte()), it) }
        encoded.inputStream().buffered().use { input ->
            target.outputStream().buffered().use { output ->
                if (header != null) {
                    if (input.read() != 255 || input.read() != 216) throw IOException("invalid JPEG")
                    output.write(header)
                }
                input.copyTo(output)
            }
        }
    } finally { encoded.delete() }
}

private fun readHeifExif(source: File): ByteArray? {
    if (Build.VERSION.SDK_INT >= 29) {
        val bytes = runCatching {
            val metadata = android.media.MediaMetadataRetriever()
            try {
                metadata.setDataSource(source.path)
                val offset = metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_EXIF_OFFSET)?.toLongOrNull()
                val size = metadata.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_EXIF_LENGTH)?.toIntOrNull()
                if (offset == null || size == null || size !in 8..1024 * 1024 || offset !in 0..source.length() - size) null
                else java.io.RandomAccessFile(source, "r").use { file ->
                    file.seek(offset)
                    val data = ByteArray(size).also(file::readFully)
                    val start = (0..minOf(32, size - 4)).firstOrNull {
                        (data[it] == 73.toByte() && data[it + 1] == 73.toByte() && data[it + 2] == 42.toByte()) ||
                            (data[it] == 77.toByte() && data[it + 1] == 77.toByte() && data[it + 3] == 42.toByte())
                    }
                    start?.let { data.copyOfRange(it, size) }
                }
            } finally { metadata.release() }
        }.getOrNull()
        if (bytes != null) return bytes
    }
    return if (source.length() <= 8L * 1024 * 1024) HeicExif.extractHeifExifTiff(source.readBytes()) else null
}
