// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.Files

/** A picked document backed by a plain file, with the ways a provider or its owner can surprise the app. */
internal class FileExportDestination(
    val file: File,
    override val displayName: String = file.name,
    override var supportsRandomWrite: Boolean = true,
    var refuseSeek: Boolean = false,
    var unknownSize: Boolean = false,
    var allowReadBack: Boolean = true,
    private val availableSpaceBytes: Long? = 500_000_000L,
    private val failOnFlushMessage: String? = null,
    private val failOnClose: Boolean = false,
    private val truncateStoredOnCloseTo: Long? = null,
) : ExportDestination {
    var beforeDelete: () -> Unit = {}

    /** Runs as each read-back of the document starts and ends. */
    var onReadStart: () -> Unit = {}
    var onReadEnd: () -> Unit = {}

    /** Runs before each write reaches the file. */
    var beforeWrite: () -> Unit = {}

    /** The next write stores this many of its bytes, then fails for space. */
    var failWriteAfter: Int? = null
    var undated = false

    /** Every look at the document gives it a new write time, as a provider that serves a fresh copy would. */
    var restless = false
    private var looks = 0
    var deleted = false
    var sizeReads = 0
    var hashReads = 0
    var writerOpens = 0
    var closeCalls = 0
    override val uriString: String = file.toURI().toString()

    /** Changes the document the way another app would: new content, and a write time of its own. */
    fun edit(text: String) {
        val before = file.lastModified()
        file.writeText(text)
        file.setLastModified(before + 5_000L)
    }

    override fun currentSizeBytes(): Long? {
        if (unknownSize) return null
        sizeReads += 1
        return if (file.exists()) file.length() else 0L
    }

    override fun stampOrNull(): DocumentStamp? {
        if (undated || unknownSize || !file.exists()) return null
        val moved = if (restless) " ${++looks}" else ""
        return DocumentStamp(file.length(), "${Files.getLastModifiedTime(file.toPath())}$moved")
    }

    override fun availableSpaceBytesOrNull(): Long? = availableSpaceBytes

    override fun openWriterAt(offset: Long, truncate: Boolean): OutputStream {
        if (offset > 0) requireExportSize(file.length(), offset)
        if (offset > 0 && refuseSeek) {
            supportsRandomWrite = false
            throw IOException("no seeking")
        }
        writerOpens += 1
        file.parentFile?.mkdirs()
        val raf = RandomAccessFile(file, "rw")
        if (truncate) {
            raf.setLength(0L)
            raf.seek(0L)
        } else {
            raf.seek(offset)
        }
        return object : OutputStream() {
            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                beforeWrite()
                failWriteAfter?.let { kept ->
                    raf.write(b, off, minOf(kept, len))
                    throw IOException("write failed: ENOSPC (No space left on device)")
                }
                raf.write(b, off, len)
            }

            override fun flush() {
                if (failOnFlushMessage != null) {
                    throw IOException(failOnFlushMessage)
                }
            }

            override fun close() {
                closeCalls += 1
                try {
                    truncateStoredOnCloseTo?.let { raf.setLength(it) }
                } finally {
                    raf.close()
                }
                if (failOnClose) {
                    throw IOException("simulated provider commit failure on close")
                }
            }
        }
    }

    override fun openReader(): InputStream? {
        hashReads += 1
        if (!allowReadBack || !file.exists()) return null
        onReadStart()
        return object : FilterInputStream(file.inputStream()) {
            override fun close() {
                super.close()
                onReadEnd()
            }
        }
    }

    override fun deleteCreatedDocument() {
        beforeDelete()
        deleted = true
        file.delete()
    }
}
