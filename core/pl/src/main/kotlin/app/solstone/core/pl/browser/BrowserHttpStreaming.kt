// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.pl.browser

fun interface BrowserRequestBodySource {
    fun readChunk(target: ByteArray, offset: Int, length: Int): Int
    val contentLength: Long? get() = null
}

interface BrowserResponseSink {
    fun onStatusAndHeaders(status: Int, reason: String, headers: List<Pair<String, String>>)
    fun onBodyChunk(chunk: ByteArray, offset: Int, length: Int)
    fun onTrailers(trailers: List<Pair<String, String>>) {}
    fun onComplete()
    fun onError(cause: Throwable) {}
}
