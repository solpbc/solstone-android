// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.content.ContentResolver
import android.net.Uri
import android.os.CancellationSignal
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicReference
import okio.Pipe
import okio.buffer
import okio.source

// A provider may never return from an open, query or read. Keep those calls off the
// serial custody writer and bound even the number of uncooperative provider threads.
private const val PROVIDER_IDLE_MS = 60_000L
private val providerWorkers = ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, SynchronousQueue<Runnable>(),
    { task -> Thread(task, "journal-import-provider").apply { isDaemon = true } })

private fun <T> providerTask(block: () -> T): Future<T> = try {
    providerWorkers.submit(Callable { block() })
} catch (e: RejectedExecutionException) {
    throw IOException("Provider is busy", e)
}

internal fun <T> providerMetadata(timeoutMs: Long = PROVIDER_IDLE_MS, block: (CancellationSignal) -> T): T {
    val signal = CancellationSignal()
    val work = providerTask { block(signal) }
    return try {
        work.get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: TimeoutException) {
        work.cancel(true)
        signal.cancel()
        throw IOException("Provider did not respond", e)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    } catch (e: InterruptedException) {
        work.cancel(true)
        signal.cancel()
        Thread.currentThread().interrupt()
        throw IOException("Provider query interrupted", e)
    }
}

internal fun ContentResolver.openProviderImport(uri: Uri, rendition: String? = null): InputStream =
    providerStream { signal ->
        val descriptor = if (rendition == null) openAssetFileDescriptor(uri, "r", signal)
            else openTypedAssetFileDescriptor(uri, rendition, null, signal)
        if (descriptor == null) throw IOException("Provider did not return a file")
        try {
            descriptor.createInputStream()
        } catch (e: Exception) {
            descriptor.close()
            throw e
        }
    }

/** A progressing slow transfer can run indefinitely. Only an idle read expires. */
internal fun providerStream(timeoutMs: Long = PROVIDER_IDLE_MS, open: (CancellationSignal) -> InputStream): InputStream {
    val signal = CancellationSignal()
    val pipe = Pipe(128L * 1024)
    pipe.source.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
    val failure = AtomicReference<Exception?>()
    val active = AtomicReference<InputStream?>()
    val work = providerTask {
        try {
            open(signal).use { input ->
                active.set(input)
                signal.throwIfCanceled()
                val sink = pipe.sink.buffer()
                sink.writeAll(input.source())
                sink.flush()
            }
        } catch (e: Exception) {
            failure.set(e)
        } finally {
            active.set(null)
            pipe.sink.close()
        }
    }
    return object : FilterInputStream(pipe.source.buffer().inputStream()) {
        private fun checked(n: Int): Int {
            if (n < 0) failure.get()?.let { throw IOException("Provider read failed", it) }
            return n
        }
        override fun read() = checked(super.read())
        override fun read(bytes: ByteArray, offset: Int, size: Int) = checked(super.read(bytes, offset, size))
        override fun close() {
            super.close()
            if (!work.isDone) {
                work.cancel(true)
                signal.cancel()
                runCatching { active.getAndSet(null)?.close() }
            }
        }
    }
}
