// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.platform.calendar

import android.system.Os
import android.system.OsConstants
import app.solstone.core.segment.sha256
import java.io.ByteArrayInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Content-addressed private storage keeps calendar bodies out of SQLite cursor windows. */
class CalendarPayloads(
    directory: Path,
    private val syncDirectory: (Path) -> Unit = ::fsyncDirectory,
) {
    private val directory: Path = directory.toAbsolutePath().normalize()
    private val lock = Any()
    private var directorySynced = false
    private val syncedIds = mutableSetOf<String>()

    interface Batch {
        fun put(bytes: ByteArray): String
    }

    fun put(bytes: ByteArray): String = batch { put(bytes) }

    fun <T> batch(block: Batch.() -> T): T = synchronized(lock) {
        var open = true
        val pendingIds = linkedSetOf<String>()
        var needsDirectorySync = false
        var dirReady = directorySynced && Files.isDirectory(directory)
        val handle = object : Batch {
            override fun put(bytes: ByteArray): String {
                check(open) { "calendar payload batch is closed" }
                val id = sha256(ByteArrayInputStream(bytes))
                if (!dirReady) {
                    if (!Files.isDirectory(directory)) {
                        syncedIds.clear()
                        directorySynced = false
                    }
                    Files.createDirectories(directory)
                    val parent = checkNotNull(directory.parent) {
                        "calendar payload directory has no parent: $directory"
                    }
                    syncDirectory(parent)
                    directorySynced = true
                    dirReady = true
                }
                val destination = directory.resolve(id)
                if (id in syncedIds && Files.isRegularFile(destination)) {
                    return id
                }
                if (!Files.exists(destination)) {
                    val temporary = directory.resolve(".$id-${UUID.randomUUID()}")
                    try {
                        FileOutputStream(temporary.toFile()).use { stream ->
                            stream.write(bytes)
                            stream.fd.sync()
                        }
                        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE)
                    } finally {
                        Files.deleteIfExists(temporary)
                    }
                }
                pendingIds += id
                needsDirectorySync = true
                return id
            }
        }
        val result = try {
            handle.block()
        } finally {
            open = false
        }
        if (needsDirectorySync) {
            syncDirectory(directory)
            syncedIds.addAll(pendingIds)
        }
        result
    }

    fun size(id: String): Long {
        require(id.matches(Regex("[a-f0-9]{64}")))
        return Files.size(directory.resolve(id))
    }

    fun read(id: String): ByteArray {
        require(id.matches(Regex("[a-f0-9]{64}")))
        val bytes = Files.readAllBytes(directory.resolve(id))
        check(sha256(ByteArrayInputStream(bytes)) == id) { "calendar payload checksum" }
        return bytes
    }

    fun prune(referenced: Set<String>) = synchronized(lock) {
        if (!Files.isDirectory(directory)) {
            syncedIds.clear()
            directorySynced = false
            return
        }
        syncedIds.retainAll(referenced)
        Files.newDirectoryStream(directory).use { entries ->
            entries.forEach { file -> if (file.fileName.toString() !in referenced) Files.deleteIfExists(file) }
        }
    }

    private companion object {
        fun fsyncDirectory(path: Path) {
            val fd = Os.open(path.toString(), OsConstants.O_RDONLY, 0)
            try {
                Os.fsync(fd)
            } finally {
                Os.close(fd)
            }
        }
    }
}
