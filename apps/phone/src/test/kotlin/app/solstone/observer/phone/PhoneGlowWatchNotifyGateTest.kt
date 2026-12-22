// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.phone

import app.solstone.core.observer.GlowCapture
import app.solstone.core.observer.GlowDelivery
import app.solstone.core.observer.GlowResult
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.time.OffsetDateTime
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PhoneGlowWatchNotifyGateTest {
    private fun glowResource(name: String): ByteArray {
        val start = File(System.getProperty("user.dir")).canonicalFile
        val repoRoot = generateSequence(start) { it.parentFile }
            .first { it.resolve("core/observer/src/test/resources/glow/$name").isFile }
        return repoRoot.resolve("core/observer/src/test/resources/glow/$name").readBytes()
    }

    private fun validBundle(words: List<String>): ByteArray = toJson(
        mapOf(
            "v" to 1,
            "stars" to Base64.getEncoder().encodeToString(glowResource("stars.glow")),
            "garden" to Base64.getEncoder().encodeToString(glowResource("garden.glow")),
            "words" to words,
        ),
    ).toByteArray()

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private inner class FakeGlowJournal(var bundleBody: ByteArray) : PlHttpClient {
        var statusJson: String = """{"capabilities":["glow","glow_watch"]}"""
        var wordsJson: String? = null
        var postReply: (String, MutableMap<String, Any>) -> Int = { _, _ -> 201 }

        override fun request(
            method: String,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?,
            maxResponseBytes: Int,
        ): HttpResponse {
            if (path == "/api/system/status") {
                return HttpResponse(200, emptyMap(), statusJson.toByteArray())
            }
            if (path.endsWith("/bundle")) {
                return HttpResponse(200, emptyMap(), bundleBody)
            }
            if (path.endsWith("/words")) {
                val payload = wordsJson ?: return HttpResponse(404, emptyMap(), ByteArray(0))
                return HttpResponse(200, emptyMap(), payload.toByteArray())
            }
            val parsed = parseJson(checkNotNull(body).decodeToString()) as Map<*, *>
            val fields = mutableMapOf<String, Any>(
                "id" to parsed["id"]!!,
                "sha256" to sha256Hex(body),
            )
            parsed["index"]?.let { fields["index"] = it }
            val code = postReply(path, fields)
            return HttpResponse(code, emptyMap(), toJson(fields).toByteArray())
        }
    }

    @Test
    fun realGlowDeliverySuppressesPhoneOnlyChurnEmitsWatchChangesAndIsolatesReadFaults() {
        val root = Files.createTempDirectory("phone-glow-watch-gate").toFile()
        val watches = Executors.newSingleThreadExecutor()
        try {
            var clockMs = 1_000_000L
            val notifications = AtomicInteger(0)
            val readErrors = mutableListOf<Exception>()
            val queued = AtomicBoolean(false)
            val supported = AtomicBoolean(false)
            lateinit var delivery: GlowDelivery
            val gate = WatchSnapshotNotifyGate(
                readSnapshot = { delivery.watchSnapshot() },
                notifyWatch = { notifications.incrementAndGet() },
                onReadError = { readErrors += it },
            )
            fun scheduleNotify() {
                if (queued.compareAndSet(false, true)) {
                    watches.execute {
                        queued.set(false)
                        gate.check()
                    }
                }
            }
            fun drainWatches() {
                // Drain twice to catch any re-queued follow-up triggered during a check.
                watches.submit {}.get(5, TimeUnit.SECONDS)
                watches.submit {}.get(5, TimeUnit.SECONDS)
            }

            delivery = GlowDelivery(root = root, now = { clockMs }) {
                val before = supported.get()
                val nowSupported = delivery.supported()
                supported.set(nowSupported)
                if (nowSupported || before) scheduleNotify()
            }
            val journal = FakeGlowJournal(validBundle(listOf("cedar")))

            // 1. Pair + enable glow + glow_watch -> emits once.
            delivery.pair("peer-a")
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(1, notifications.get())

            // 2. Phone bundle refresh after 24h -> suppressed (watch snapshot unchanged).
            clockMs += 86_400_000L + 1_000L
            journal.bundleBody = validBundle(listOf("cedar", "pine"))
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(listOf("cedar", "pine"), delivery.load()?.words)
            assertEquals(1, notifications.get())

            // 3. Phone Glow capture + upload retire -> suppressed.
            val phoneGlow = GlowCapture.open(root, OffsetDateTime.parse("2026-12-22T10:00:00-07:00"))
            phoneGlow.typing(0)
            phoneGlow.edit("quiet note", 500)
            phoneGlow.finish(4_000)
            phoneGlow.seal()
            assertEquals(1, delivery.pending())
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(0, delivery.pending())
            assertEquals(1, notifications.get())

            // 4. Conflict + discardConflicts -> suppressed.
            val conflictGlow = GlowCapture.open(root, OffsetDateTime.parse("2026-12-22T10:05:00-07:00"))
            conflictGlow.typing(0)
            conflictGlow.edit("conflict note", 500)
            conflictGlow.finish(4_000)
            conflictGlow.seal()
            journal.postReply = { _, fields ->
                fields["reason_code"] = "glow_conflict"
                409
            }
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            val conflicts = delivery.conflicts()
            assertEquals(setOf(conflictGlow.id), conflicts)
            assertEquals(1, notifications.get())
            assertTrue(delivery.discardConflicts(conflicts).isEmpty())
            drainWatches()
            assertTrue(delivery.conflicts().isEmpty())
            assertEquals(1, notifications.get())
            journal.postReply = { _, _ -> 201 }

            // 5. refreshWords content change -> emits; identical words after 24h -> suppressed.
            journal.statusJson = """{"capabilities":["glow","glow_watch","glow_typed_words"]}"""
            val wordsV1 = """{"v":1,"rev":"${"a".repeat(64)}","words":[{"word":"maya","display":"Maya","kind":"person"}]}"""
            journal.wordsJson = wordsV1
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(2, notifications.get())

            clockMs += 86_400_000L + 1_000L
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(2, notifications.get())

            clockMs += 86_400_000L + 1_000L
            journal.wordsJson = """{"v":1,"rev":"${"b".repeat(64)}","words":[{"word":"maya","display":"Maya","kind":"person"},{"word":"leo","display":"Leo","kind":"person"}]}"""
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(3, notifications.get())

            // 6. Fault injection: replace cache/watchKey with a directory so watchSnapshot() throws IOException.
            // GlowDelivery operations must still succeed, no wearUpdate fires, and stored hash is NOT poisoned.
            val watchKeyFile = root.resolve("cache/watchKey")
            val savedWatchKey = watchKeyFile.readBytes()
            assertTrue(watchKeyFile.delete())
            assertTrue(watchKeyFile.mkdir())
            assertTrue(delivery.discardConflicts(emptySet()).isEmpty())
            drainWatches()
            assertEquals(3, notifications.get())
            assertEquals(1, readErrors.size)

            // Clear the fault restoring the exact pre-fault watchKey bytes: stored hash stays valid so
            // unchanged snapshot still suppresses notifications.
            assertTrue(watchKeyFile.delete())
            watchKeyFile.writeBytes(savedWatchKey)
            assertTrue(delivery.discardConflicts(emptySet()).isEmpty())
            drainWatches()
            assertEquals(3, notifications.get())
            assertEquals(1, readErrors.size)

            // 7. Capability withdrawal (non-null -> null) -> emits once.
            journal.statusJson = """{"capabilities":[]}"""
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(4, notifications.get())

            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(4, notifications.get())

            // 8. Re-enable glow + glow_watch -> emits once, then pair(null) -> emits once.
            journal.statusJson = """{"capabilities":["glow","glow_watch"]}"""
            assertEquals(GlowResult.CLEAN, delivery.sync(journal, "peer-a") { true })
            drainWatches()
            assertEquals(5, notifications.get())

            delivery.pair(null)
            drainWatches()
            assertEquals(6, notifications.get())
        } finally {
            watches.shutdownNow()
            root.deleteRecursively()
        }
    }
}
