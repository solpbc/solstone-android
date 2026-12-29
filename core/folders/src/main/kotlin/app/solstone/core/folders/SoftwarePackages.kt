// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.folders

import app.solstone.core.rust.PhoneRust
import java.io.ByteArrayOutputStream
import java.nio.charset.CodingErrorAction
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets

enum class ImmediateDirClass {
    KEEP,
    SILENT_CACHE,
    EXCLUDE_PACKAGE,
    EXCLUDE_EMPTY_PACKAGE,
}

data class PackageHit(
    val relPath: String,
    val silent: Boolean,
    val empty: Boolean,
)

class SoftwarePackageDetectorException(message: String) : RuntimeException(message)

interface SoftwarePackageClassifier {
    fun classifyImmediateDir(
        dirName: String,
        childDirs: List<String>,
        childFiles: List<String>,
        siblingDirs: List<String>,
        siblingFiles: List<String>,
    ): ImmediateDirClass

    fun detectTreePackages(
        filePaths: List<String>,
        emptyDirs: List<String>,
    ): List<PackageHit>
}

object NativeSoftwarePackageClassifier : SoftwarePackageClassifier {
    const val MAX_JNI_INPUT_BYTES: Int = 32 * 1024 * 1024

    override fun classifyImmediateDir(
        dirName: String,
        childDirs: List<String>,
        childFiles: List<String>,
        siblingDirs: List<String>,
        siblingFiles: List<String>,
    ): ImmediateDirClass {
        val out = ByteArrayOutputStream(256)
        writeString(out, dirName)
        writeStringList(out, childDirs)
        writeStringList(out, childFiles)
        writeStringList(out, siblingDirs)
        writeStringList(out, siblingFiles)
        val payload = out.toByteArray()
        if (payload.size > MAX_JNI_INPUT_BYTES) {
            throw SoftwarePackageDetectorException("software-package classify input exceeded cap (${payload.size})")
        }
        return when (val code = PhoneRust.classifyFolderDir(payload)) {
            0 -> ImmediateDirClass.KEEP
            1 -> ImmediateDirClass.SILENT_CACHE
            2 -> ImmediateDirClass.EXCLUDE_PACKAGE
            3 -> ImmediateDirClass.EXCLUDE_EMPTY_PACKAGE
            else -> throw SoftwarePackageDetectorException("software-package classifier failed (code=$code)")
        }
    }

    override fun detectTreePackages(
        filePaths: List<String>,
        emptyDirs: List<String>,
    ): List<PackageHit> {
        val total = filePaths.size.toLong() + emptyDirs.size.toLong()
        if (total > Int.MAX_VALUE.toLong()) {
            throw SoftwarePackageDetectorException("software-package entry count overflow")
        }
        val out = ByteArrayOutputStream(4 + (total.toInt() * 32).coerceAtMost(1024 * 1024))
        writeU32LE(out, total.toInt())
        for (path in filePaths) {
            out.write(0)
            writeString(out, path)
        }
        for (path in emptyDirs) {
            out.write(1)
            writeString(out, path)
        }
        val payload = out.toByteArray()
        if (payload.size > MAX_JNI_INPUT_BYTES) {
            throw SoftwarePackageDetectorException("software-package tree input exceeded cap (${payload.size})")
        }
        val raw = PhoneRust.detectFolderPackages(payload)
            ?: throw SoftwarePackageDetectorException("software-package tree detector returned null")
        return decodePackageHits(raw)
    }

    internal fun decodePackageHits(raw: ByteArray): List<PackageHit> {
        if (raw.size < 4) {
            throw SoftwarePackageDetectorException("software-package tree output truncated")
        }
        var offset = 0
        fun readU32(): Int {
            if (offset + 4 > raw.size) {
                throw SoftwarePackageDetectorException("software-package tree output truncated at u32")
            }
            val v = (raw[offset].toInt() and 0xFF) or
                ((raw[offset + 1].toInt() and 0xFF) shl 8) or
                ((raw[offset + 2].toInt() and 0xFF) shl 16) or
                ((raw[offset + 3].toInt() and 0xFF) shl 24)
            offset += 4
            if (v < 0) throw SoftwarePackageDetectorException("software-package tree output count overflow")
            return v
        }
        fun readUtf8(): String {
            val len = readU32()
            if (len > raw.size - offset) {
                throw SoftwarePackageDetectorException("software-package tree output truncated at string")
            }
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            val decoded = runCatching {
                decoder.decode(ByteBuffer.wrap(raw, offset, len)).toString()
            }.getOrElse {
                throw SoftwarePackageDetectorException("software-package tree output invalid UTF-8")
            }
            offset += len
            return decoded
        }

        val count = readU32()
        val hits = ArrayList<PackageHit>(count.coerceAtMost(4096))
        repeat(count) {
            if (offset >= raw.size) {
                throw SoftwarePackageDetectorException("software-package tree output truncated at kind")
            }
            val kind = raw[offset++].toInt() and 0xFF
            val path = readUtf8()
            when (kind) {
                1 -> hits.add(PackageHit(path, silent = true, empty = false))
                2 -> hits.add(PackageHit(path, silent = false, empty = false))
                3 -> hits.add(PackageHit(path, silent = false, empty = true))
                else -> throw SoftwarePackageDetectorException("software-package tree output unknown kind $kind")
            }
        }
        if (offset != raw.size) {
            throw SoftwarePackageDetectorException("software-package tree output has trailing bytes")
        }
        return hits
    }

    private fun writeU32LE(out: ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
        out.write((value ushr 16) and 0xFF)
        out.write((value ushr 24) and 0xFF)
    }

    private fun writeString(out: ByteArrayOutputStream, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        writeU32LE(out, bytes.size)
        out.write(bytes)
    }

    private fun writeStringList(out: ByteArrayOutputStream, list: List<String>) {
        writeU32LE(out, list.size)
        for (item in list) {
            writeString(out, item)
        }
    }
}

object SoftwarePackages {
    internal val SIBLING_DEPENDENT_IMMEDIATE_DIRS: Set<String> = setOf(
        "pods",
        "carthage",
        "target",
        "build",
        "vendor",
        "obj",
        "_build",
        "deps",
        "library",
        "intermediate",
        "deriveddatacache",
        "packages",
    )

    private fun asciiFold(c: Char): Char =
        if (c in 'A'..'Z') (c.code + 32).toChar() else c

    private fun asciiEqualsLower(s: String, lowerTarget: String): Boolean {
        if (s.length != lowerTarget.length) return false
        for (i in s.indices) {
            if (asciiFold(s[i]) != lowerTarget[i]) return false
        }
        return true
    }

    fun asciiLower(s: String): String {
        val chars = CharArray(s.length)
        for (i in s.indices) {
            chars[i] = asciiFold(s[i])
        }
        return String(chars)
    }

    fun isSilentCacheDirName(name: String): Boolean = asciiEqualsLower(name, "__pycache__")

    fun needsSiblingsForImmediateDir(dirName: String): Boolean =
        SIBLING_DEPENDENT_IMMEDIATE_DIRS.any { asciiEqualsLower(dirName, it) }

    fun pathInPrefix(rel: String, prefix: String): Boolean {
        val pLen = prefix.length
        if (pLen == 0) return false
        val rLen = rel.length
        if (rLen < pLen) return false
        if (rLen > pLen && rel[pLen] != '/') return false
        for (i in 0 until pLen) {
            if (asciiFold(rel[i]) != asciiFold(prefix[i])) return false
        }
        return true
    }

    fun pathUnderPrefixes(rel: String, prefixes: Collection<String>): Boolean =
        prefixes.any { pathInPrefix(rel, it) }

    fun pathUnderPrefixesCi(rel: String, prefixes: Collection<String>): Boolean =
        pathUnderPrefixes(rel, prefixes)

    fun prefixesOverlap(a: String, b: String): Boolean =
        pathInPrefix(a, b) || pathInPrefix(b, a)

    fun prefixOverlapsBlockedCi(prefix: String, blocked: Collection<String>): Boolean =
        blocked.any { prefixesOverlap(prefix, it) }

    fun mergePackagePrefixes(prefixes: Collection<String>): List<String> {
        val ordered = prefixes
            .filter { it.isNotEmpty() }
            .sortedWith(compareBy<String>({ asciiLower(it) }, { it }))
        val kept = ArrayList<String>(ordered.size)
        for (candidate in ordered) {
            if (kept.any { pathInPrefix(candidate, it) }) continue
            kept.add(candidate)
        }
        return kept.sorted()
    }

    fun mergePrefixesCi(prefixes: Collection<String>): List<String> =
        mergePackagePrefixes(prefixes)
}
