// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.rust

import java.nio.charset.StandardCharsets

fun interface KeyedSave {
    fun save(bytes: ByteArray): Boolean
}

interface KeyedGuard {
    fun guard(operation: Int): Boolean
    fun proof(output: ByteArray): Int
}

object PhoneRust {
    // A failed class initializer would prevent retry until process restart.
    private val loaded by lazy { System.loadLibrary("solstone_mobile") }

    inline fun <T> withZeroedBytes(bytes: ByteArray, block: (ByteArray) -> T): T {
        return try {
            block(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    inline fun <T> withZeroedUtf8Bytes(text: String, block: (ByteArray) -> T): T {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        return try {
            block(bytes)
        } finally {
            bytes.fill(0)
        }
    }

    fun read(format: Int, bytes: ByteArray): Int {
        loaded
        return recognize(format, bytes)
    }

    fun folderDelivery(selected: Boolean, other: Boolean, withinLimit: Boolean, detailsOnly: Boolean): Int {
        loaded
        return decideFolder(selected, other, withinLimit, detailsOnly)
    }

    fun classifyFolderDir(input: ByteArray): Int {
        loaded
        return nativeClassifyFolderDir(input)
    }

    fun detectFolderPackages(input: ByteArray): ByteArray? {
        loaded
        return nativeDetectFolderPackages(input)
    }

    private external fun decideFolder(selected: Boolean, other: Boolean, withinLimit: Boolean, detailsOnly: Boolean): Int
    private external fun nativeClassifyFolderDir(input: ByteArray): Int
    private external fun nativeDetectFolderPackages(input: ByteArray): ByteArray?

    fun noticeDispatch(request: ByteArray): ByteArray {
        loaded
        return nativeNoticeDispatch(request) ?: error("noticeDispatch failed")
    }

    private external fun nativeNoticeDispatch(request: ByteArray): ByteArray?

    /** For [GarminGlowInbox]. The request is laid out in Rust/src/garmin.rs. */
    internal fun garminGlow(request: ByteArray): ByteArray {
        loaded
        return nativeGarminGlow(request) ?: error("garminGlow failed")
    }

    private external fun nativeGarminGlow(request: ByteArray): ByteArray?

    /** For [GarminRest]. The answer is laid out in Rust/src/garmin.rs. */
    internal fun garminRest(clip: ByteArray): ByteArray {
        loaded
        return nativeGarminRest(clip) ?: error("garminRest failed")
    }

    private external fun nativeGarminRest(clip: ByteArray): ByteArray?

    internal fun exportDecision(total: Long, saved: Long, seekable: Boolean, status: Int, fields: ByteArray): Int {
        loaded
        return download(total, saved, seekable, status, fields)
    }

    private external fun download(total: Long, saved: Long, seekable: Boolean, status: Int, fields: ByteArray): Int

    internal fun ensureLoaded() { loaded }

    external fun proof(step: Int, http: Int, id: Int, words: ByteArray): Int
    external fun session(http: Int, item: Int, upload: Int, total: Long, reported: Long, next: Long, chunk: Long, minimum: Long): Int
    external fun receipt(offset: Long, total: Long, sent: Long, next: Long, reported: Long, complete: Int): Int
    external fun piece(size: Long, offset: Long, total: Long): Long
    external fun resume(advertised: Long, previous: Long, next: Long, total: Long, retry: Boolean): Long
    external fun grow(advertised: Long, current: Long, sent: Long, nanos: Long): Long

    fun spl2Invite(bytes: ByteArray): ByteArray = withZeroedBytes(bytes) {
        loaded
        checkNotNull(nativeSpl2Invite(it))
    }

    fun spl2Compare(bytes: ByteArray): ByteArray = withZeroedBytes(bytes) {
        loaded
        checkNotNull(nativeSpl2Compare(it))
    }

    fun spl2Enroll(bytes: ByteArray, save: KeyedSave): Int = withZeroedBytes(bytes) {
        loaded
        nativeSpl2Enroll(it, save)
    }

    fun spl2Open(guard: KeyedGuard): Long {
        loaded
        return nativeSpl2Open(guard)
    }

    private external fun nativeSpl2Invite(req: ByteArray): ByteArray?
    private external fun nativeSpl2Compare(req: ByteArray): ByteArray?
    private external fun nativeSpl2Enroll(req: ByteArray, save: KeyedSave): Int
    private external fun nativeSpl2Open(guard: KeyedGuard): Long

    fun splDeriveMark(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplDeriveMark(reqJson) ?: error("splDeriveMark failed")
    }

    fun splParsePairLink(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplParsePairLink(reqJson) ?: error("splParsePairLink failed")
    }

    fun splGenerateCsr(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplGenerateCsr(reqJson) ?: error("splGenerateCsr failed")
    }

    fun splExtractCaJid(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplExtractCaJid(reqJson) ?: error("splExtractCaJid failed")
    }

    fun splCertChainFingerprints(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplCertChainFingerprints(reqJson) ?: error("splCertChainFingerprints failed")
    }

    fun splVerifyKeyBinding(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplVerifyKeyBinding(reqJson) ?: error("splVerifyKeyBinding failed")
    }

    fun splParseRelayTokenClaims(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplParseRelayTokenClaims(reqJson) ?: error("splParseRelayTokenClaims failed")
    }

    fun splValidateRelayAccess(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplValidateRelayAccess(reqJson) ?: error("splValidateRelayAccess failed")
    }

    fun splPairStart(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplPairStart(reqJson) ?: error("splPairStart failed")
    }

    fun splPairCancel(opId: Long): ByteArray {
        loaded
        return nativeSplPairCancel(opId) ?: error("splPairCancel failed")
    }

    fun splEnrollDevice(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplEnrollDevice(reqJson) ?: error("splEnrollDevice failed")
    }

    fun splRefreshDeviceToken(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplRefreshDeviceToken(reqJson) ?: error("splRefreshDeviceToken failed")
    }

    fun splSessionCreate(reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplSessionCreate(reqJson) ?: error("splSessionCreate failed")
    }

    fun splSessionConnect(sessionId: Long, reqJson: ByteArray? = null): ByteArray {
        loaded
        return nativeSplSessionConnect(sessionId, reqJson) ?: error("splSessionConnect failed")
    }

    fun splSessionStatus(sessionId: Long, nowUnixMs: Long): ByteArray {
        loaded
        return nativeSplSessionStatus(sessionId, nowUnixMs) ?: error("splSessionStatus failed")
    }

    fun splSessionShutdown(sessionId: Long): ByteArray {
        loaded
        return nativeSplSessionShutdown(sessionId) ?: error("splSessionShutdown failed")
    }

    fun splSessionDestroy(sessionId: Long): ByteArray {
        loaded
        return nativeSplSessionDestroy(sessionId) ?: error("splSessionDestroy failed")
    }

    fun splStreamOpen(sessionId: Long, reqJson: ByteArray): ByteArray {
        loaded
        return nativeSplStreamOpen(sessionId, reqJson) ?: error("splStreamOpen failed")
    }

    fun splStreamWrite(streamHandle: Long, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): ByteArray {
        loaded
        return nativeSplStreamWrite(streamHandle, bytes, offset, length) ?: error("splStreamWrite failed")
    }

    fun splStreamFinishWrite(streamHandle: Long): ByteArray {
        loaded
        return nativeSplStreamFinishWrite(streamHandle) ?: error("splStreamFinishWrite failed")
    }

    fun splStreamRead(streamHandle: Long): ByteArray {
        loaded
        return nativeSplStreamRead(streamHandle) ?: error("splStreamRead failed")
    }

    fun splStreamCancel(streamHandle: Long): ByteArray {
        loaded
        return nativeSplStreamCancel(streamHandle) ?: error("splStreamCancel failed")
    }

    private external fun recognize(format: Int, bytes: ByteArray): Int
    private external fun nativeSplDeriveMark(reqJson: ByteArray): ByteArray?
    private external fun nativeSplParsePairLink(reqJson: ByteArray): ByteArray?
    private external fun nativeSplGenerateCsr(reqJson: ByteArray): ByteArray?
    private external fun nativeSplExtractCaJid(reqJson: ByteArray): ByteArray?
    private external fun nativeSplCertChainFingerprints(reqJson: ByteArray): ByteArray?
    private external fun nativeSplVerifyKeyBinding(reqJson: ByteArray): ByteArray?
    private external fun nativeSplParseRelayTokenClaims(reqJson: ByteArray): ByteArray?
    private external fun nativeSplValidateRelayAccess(reqJson: ByteArray): ByteArray?
    private external fun nativeSplPairStart(reqJson: ByteArray): ByteArray?
    private external fun nativeSplPairCancel(opId: Long): ByteArray?
    private external fun nativeSplEnrollDevice(reqJson: ByteArray): ByteArray?
    private external fun nativeSplRefreshDeviceToken(reqJson: ByteArray): ByteArray?
    private external fun nativeSplSessionCreate(reqJson: ByteArray): ByteArray?
    private external fun nativeSplSessionConnect(sessionId: Long, reqJson: ByteArray?): ByteArray?
    private external fun nativeSplSessionStatus(sessionId: Long, nowUnixMs: Long): ByteArray?
    private external fun nativeSplSessionShutdown(sessionId: Long): ByteArray?
    private external fun nativeSplSessionDestroy(sessionId: Long): ByteArray?
    private external fun nativeSplStreamOpen(sessionId: Long, reqJson: ByteArray): ByteArray?
    private external fun nativeSplStreamWrite(streamHandle: Long, bytes: ByteArray, offset: Int, length: Int): ByteArray?
    private external fun nativeSplStreamFinishWrite(streamHandle: Long): ByteArray?
    private external fun nativeSplStreamRead(streamHandle: Long): ByteArray?
    private external fun nativeSplStreamCancel(streamHandle: Long): ByteArray?
}
