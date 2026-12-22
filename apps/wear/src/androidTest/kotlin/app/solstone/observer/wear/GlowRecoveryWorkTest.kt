// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.wear

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.solstone.observer.wear.worker.WatchTransferWorker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class GlowRecoveryWorkTest {
    @Test
    fun recoverGlowDeduplicatesWithReplaceAndReleaseCancelsOnlyWhenCleanAndEmpty() {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val wm = WorkManager.getInstance(target)
        val root = File(target.cacheDir, "glow-recovery-test-${System.nanoTime()}").apply { mkdirs() }
        val opened = mutableListOf<app.solstone.core.observer.GlowCapture>()

        fun activeWorkInfos(): List<WorkInfo> = wm
            .getWorkInfosForUniqueWork(WatchTransferWorker.GLOW_RECOVERY_WORK_NAME)
            .get(10, TimeUnit.SECONDS)
            .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }

        fun awaitEmpty() {
            val deadline = System.currentTimeMillis() + 10_000L
            while (System.currentTimeMillis() < deadline) {
                if (activeWorkInfos().isEmpty()) return
                Thread.sleep(50)
            }
        }

        try {
            wm.cancelUniqueWork(WatchTransferWorker.GLOW_RECOVERY_WORK_NAME).result.get(10, TimeUnit.SECONDS)
            awaitEmpty()

            // Calling recoverGlow() twice replaces the unique job with a fresh WorkInfo.id.
            WatchTransferWorker.recoverGlow(target)
            val firstList = activeWorkInfos()
            assertEquals(1, firstList.size)
            val firstId = firstList.single().id

            WatchTransferWorker.recoverGlow(target)
            val secondList = activeWorkInfos()
            assertEquals(1, secondList.size)
            val secondId = secondList.single().id
            assertNotEquals("REPLACE policy must mint a fresh WorkInfo.id", firstId, secondId)

            // Guard 1 (isolated): sealedOk = false with active/ genuinely empty leaves recovery enqueued.
            val s1 = WatchSessions.open(root).also { opened += it }
            s1.finish(100)
            s1.seal()
            assertTrue(root.resolve("active").listFiles().orEmpty().none { it.isDirectory })
            WatchSessions.release(s1, root, sealedOk = false, context = target)
            opened.remove(s1)
            assertEquals(1, activeWorkInfos().size)

            // Guard 2 (isolated): !live.isEmpty() with active/ genuinely empty leaves recovery enqueued.
            val s1b = WatchSessions.open(root).also { opened += it }
            val s2 = WatchSessions.open(root).also { opened += it }
            s1b.finish(100)
            s1b.seal()
            s2.finish(100)
            s2.seal()
            assertTrue(root.resolve("active").listFiles().orEmpty().none { it.isDirectory })
            WatchSessions.release(s1b, root, sealedOk = true, context = target)
            opened.remove(s1b)
            assertEquals(1, activeWorkInfos().size)

            // Guard 3 (isolated): non-empty active/ with sealedOk = true and live becoming empty leaves recovery enqueued.
            val leftover = root.resolve("active/leftover-test-dir").apply { mkdirs() }
            WatchSessions.release(s2, root, sealedOk = true, context = target)
            opened.remove(s2)
            assertEquals(1, activeWorkInfos().size)
            leftover.deleteRecursively()

            // All guards satisfied (sealedOk = true, live empty, active/ empty): cancels WatchGlowRecovery.
            val s3 = WatchSessions.open(root).also { opened += it }
            s3.finish(100)
            s3.seal()
            assertTrue(root.resolve("active").listFiles().orEmpty().none { it.isDirectory })
            WatchSessions.release(s3, root, sealedOk = true, context = target)
            opened.remove(s3)
            awaitEmpty()
            assertTrue("Expected WatchGlowRecovery to be cancelled when clean and active/ empty", activeWorkInfos().isEmpty())
        } finally {
            for (s in opened) {
                runCatching { WatchSessions.release(s) }
            }
            runCatching {
                wm.cancelUniqueWork(WatchTransferWorker.GLOW_RECOVERY_WORK_NAME).result.get(10, TimeUnit.SECONDS)
            }
            root.deleteRecursively()
        }
    }
}
