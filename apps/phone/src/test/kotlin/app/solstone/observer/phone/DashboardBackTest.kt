// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.identity.PairingGeneration
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PlHttpClient
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DashboardBackTest {
    private val backContract = assertNotNull(
        parseBackHostContract(File("src/main/assets/journal-web-host/back-host-contract.json").readBytes()),
    )
    private val importContract = assertNotNull(
        parseImportHostContract(File("src/main/assets/journal-web-host/import-host-contract.json").readBytes()),
    )

    private class FakeExecutor : BackJsExecutor {
        data class PendingEval(val script: String, val callback: (String?) -> Unit)
        data class PendingTimer(val delayMs: Long, val task: Runnable)

        val evals = mutableListOf<PendingEval>()
        val timers = mutableListOf<PendingTimer>()

        override fun evaluate(script: String, callback: (String?) -> Unit) {
            evals += PendingEval(script, callback)
        }

        override fun postDelayed(delayMs: Long, task: Runnable) {
            timers += PendingTimer(delayMs, task)
        }

        override fun removeCallbacks(task: Runnable) {
            timers.removeAll { it.task === task }
        }

        fun answerEval(index: Int = 0, raw: String?) {
            val pending = evals.removeAt(index)
            pending.callback(raw)
        }

        fun fireNextTimer() {
            val timer = timers.removeAt(0)
            timer.task.run()
        }
    }

    private fun stateMessage(state: String, id: String = "back:1", version: Any = 1, type: String = "back.state"): Map<String, Any?> =
        mapOf(
            "type" to type,
            "id" to id,
            "version" to version,
            "state" to state,
        )

    @Test
    fun vendoredContractMatchesImportHostAndAllStates() {
        assertEquals(importContract.capability, backContract.capability)
        assertEquals(2, backContract.version)
        assertEquals(1, backContract.messageVersion)
        assertEquals("back.state", backContract.state)
        assertEquals("solstoneJournalBackState", backContract.read)
        assertEquals("solstoneJournalBack", backContract.undo)
        assertEquals("dashboard_back", backContract.statusCapability)
        assertEquals(setOf("none", "link", "move", "layer"), backContract.states)
    }

    @Test
    fun parseBackHostContractRejectsUnsafeOrMalformedSchemas() {
        val valid = File("src/main/assets/journal-web-host/back-host-contract.json").readText()
        assertNull(parseBackHostContract(valid.replace("\"version\": 2", "\"version\": 3").encodeToByteArray()))
        assertNull(parseBackHostContract(valid.replace("\"messageVersion\": 1", "\"messageVersion\": 2").encodeToByteArray()))
        assertNull(parseBackHostContract(valid.replace("\"topFrameOnly\": true", "\"topFrameOnly\": false").encodeToByteArray()))
        assertNull(parseBackHostContract(valid.replace("\"solstoneJournalBack\"", "\"bad();call\"").encodeToByteArray()))
        assertNull(parseBackHostContract(valid.replace("\"layer\"", "\"other\"").encodeToByteArray()))
    }

    @Test
    fun importHostTemplateWiresBackStateOnlyWithBackContract() {
        val template = File("src/main/assets/journal-web-host/import-host.js").readText()
        val origin = "https://journal.example:7443"
        val withoutBack = journalImportHostScript(template, importContract, origin)
        val withBack = journalImportHostScript(template, importContract, origin, backContract = backContract)
        assertFalse("__" in withoutBack, "all placeholders filled without back contract")
        assertFalse("__" in withBack, "all placeholders filled with back contract")
        assertTrue(withoutBack.contains("const backContract = null;"))
        assertFalse(withoutBack.contains("\"back.state\""))
        assertTrue(withBack.contains("\"back.state\""))
        assertTrue(withBack.contains("back.persisted"))
        assertTrue(template.contains("...continuityTypes, ...backTypes"))
    }

    @Test
    fun receivesValidStatesIdempotentlyAndIgnoresInvalidOrRetired() {
        val exec = FakeExecutor()
        val back = DashboardBack(backContract, exec)
        assertEquals(JournalBackState.NONE, back.state)
        assertFalse(back.documentSpoke)

        assertTrue(back.receive(stateMessage("layer", id = "back:1")))
        assertEquals(JournalBackState.LAYER, back.state)
        assertTrue(back.documentSpoke)

        // Same state sent again consecutively (e.g. on visibility/show) is harmless.
        assertTrue(back.receive(stateMessage("layer", id = "back:2")))
        assertEquals(JournalBackState.LAYER, back.state)

        // JSON wire parsing path matches Map path.
        assertTrue(back.receiveJson("""{"type":"back.state","id":"back:2b","version":1,"state":"link"}"""))
        assertEquals(JournalBackState.LINK, back.state)
        assertFalse(back.receiveJson("""{"type":"back.state","id":"back:2c","version":1.5,"state":"layer"}"""))
        assertEquals(JournalBackState.LINK, back.state)

        assertTrue(back.receive(stateMessage("move", id = "back:3")))
        assertEquals(JournalBackState.MOVE, back.state)
        assertTrue(back.receive(stateMessage("link", id = "back:4")))
        assertEquals(JournalBackState.LINK, back.state)
        assertTrue(back.receive(stateMessage("none", id = "back:5")))
        assertEquals(JournalBackState.NONE, back.state)

        assertFalse(back.receive(stateMessage("unknown", id = "back:6")))
        assertFalse(back.receive(stateMessage("layer", id = "")))
        assertFalse(back.receive(stateMessage("layer", id = "back:7", version = 2)))
        assertFalse(back.receive(stateMessage("layer", id = "back:8", type = "other.state")))
        assertEquals(JournalBackState.NONE, back.state)

        back.retire()
        assertFalse(back.receive(stateMessage("layer", id = "back:9")))
        assertEquals(JournalBackState.NONE, back.state)
    }

    @Test
    fun documentStartedResetsStateAndIgnoresLateRefreshAndLateBackResult() {
        val exec = FakeExecutor()
        val back = DashboardBack(backContract, exec, timeoutMs = { 200L })
        back.receive(stateMessage("link"))
        back.refreshState()
        assertEquals(1, exec.evals.size)

        var fallbacks = 0
        back.requestBack { fallbacks++ }
        assertEquals(2, exec.evals.size)
        assertEquals(1, exec.timers.size)

        back.documentStarted()
        assertEquals(JournalBackState.NONE, back.state)
        assertFalse(back.documentSpoke)
        assertTrue(exec.timers.isEmpty(), "documentStarted cancels pending Back timeout")

        // Stale refresh and stale requestBack callbacks from prior document do nothing.
        exec.answerEval(0, "\"layer\"")
        exec.answerEval(0, "false")
        assertEquals(JournalBackState.NONE, back.state)
        assertFalse(back.documentSpoke)
        assertEquals(0, fallbacks)
    }

    @Test
    fun staleDocumentSourceIsIgnoredAndPersistedRestoreRebindsFreshly() {
        val exec = FakeExecutor()
        val back = DashboardBack(backContract, exec)
        val docA = Any()
        val docB = Any()

        assertTrue(back.receive(stateMessage("layer", id = "a:1"), source = docA))
        assertEquals(JournalBackState.LAYER, back.state)

        // New document starts -> docA is retired and late messages from docA change nothing.
        back.documentStarted()
        assertEquals(JournalBackState.NONE, back.state)
        assertFalse(back.receive(stateMessage("layer", id = "a:late"), source = docA))
        assertEquals(JournalBackState.NONE, back.state)

        // docB becomes active; docA is still rejected.
        assertTrue(back.receive(stateMessage("link", id = "b:1"), source = docB))
        assertEquals(JournalBackState.LINK, back.state)
        assertFalse(back.receive(stateMessage("layer", id = "a:late2"), source = docA))
        assertEquals(JournalBackState.LINK, back.state)

        // Persisted BFCache restore of docA forgets docB's state, retires docB, and accepts docA again.
        back.persistedRestore(docA)
        assertEquals(JournalBackState.NONE, back.state)
        assertFalse(back.documentSpoke)
        assertFalse(back.receive(stateMessage("layer", id = "b:late"), source = docB))
        assertTrue(back.receive(stateMessage("move", id = "a:2"), source = docA))
        assertEquals(JournalBackState.MOVE, back.state)
    }

    @Test
    fun refreshStateReadsLiveValueWithoutClobberingFresherPushOrMarkingOlderJournals() {
        val exec = FakeExecutor()
        val back = DashboardBack(backContract, exec)

        // Missing function (e.g. behind PIN or older journal): stays NONE and does not set documentSpoke.
        back.refreshState()
        exec.answerEval(0, "null")
        assertEquals(JournalBackState.NONE, back.state)
        assertFalse(back.documentSpoke)

        // Present function returns "link": updates state and marks documentSpoke.
        back.refreshState()
        exec.answerEval(0, "\"link\"")
        assertEquals(JournalBackState.LINK, back.state)
        assertTrue(back.documentSpoke)

        // If a fresher back.state push arrives while refreshState is in flight, the push wins.
        back.refreshState()
        back.receive(stateMessage("layer", id = "back:2"))
        exec.answerEval(0, "\"none\"")
        assertEquals(JournalBackState.LAYER, back.state)
    }

    @Test
    fun requestBackHandlesTrueFalseMissingTimeoutAndSuppressesDuplicateInFlight() {
        assertEquals(1_000L, DashboardBack.DEFAULT_TIMEOUT_MS)
        val exec = FakeExecutor()
        val back = DashboardBack(backContract, exec, timeoutMs = { 300L })
        back.receive(stateMessage("layer"))

        var fallbacks = 0
        back.requestBack { fallbacks++ }
        // Second press while first is still in flight does not schedule a second fallback.
        back.requestBack { fallbacks++ }
        assertEquals(1, exec.evals.size)
        assertEquals(1, exec.timers.size)
        assertEquals(300L, exec.timers.single().delayMs)

        // Page handled Back synchronously.
        exec.answerEval(0, "true")
        assertTrue(exec.timers.isEmpty())
        assertEquals(0, fallbacks)
        assertEquals(JournalBackState.LAYER, back.state)

        // Page declines Back -> reset to NONE and run fallback once.
        back.requestBack { fallbacks++ }
        exec.answerEval(0, "false")
        assertTrue(exec.timers.isEmpty())
        assertEquals(1, fallbacks)
        assertEquals(JournalBackState.NONE, back.state)

        // Page hangs -> timeout resets to NONE and runs fallback once; late reply ignored.
        back.receive(stateMessage("link", id = "back:2"))
        back.requestBack { fallbacks++ }
        exec.fireNextTimer()
        assertEquals(2, fallbacks)
        assertEquals(JournalBackState.NONE, back.state)
        exec.answerEval(0, "false")
        assertEquals(2, fallbacks)

        // Hiding cancels in-flight fallback timeout.
        back.receive(stateMessage("move", id = "back:3"))
        back.requestBack { fallbacks++ }
        back.cancelInFlight()
        assertTrue(exec.timers.isEmpty())
        exec.answerEval(0, "false")
        assertEquals(2, fallbacks)
    }

    @Test
    fun phoneTilePinsTracksDashboardBackCapabilityAcrossTransientOfflineAnd403() {
        val dir = Files.createTempDirectory("tile-pins-back-test").toFile()
        try {
            val pairing = PairingGeneration("inst-back", "sha256:fp-back")
            var activePairing: PairingGeneration? = pairing
            var statusReply = HttpResponse(
                200,
                emptyMap(),
                """{"capabilities":["dashboard_continuity","dashboard_back"],"tiles":{"enabled":false}}""".encodeToByteArray(),
            )
            val direct = Executor { it.run() }
            val pins = PhoneTilePins(
                dir = dir,
                authorized = { activePairing },
                open = {
                    object : PlHttpClient {
                        override fun request(
                            method: String,
                            path: String,
                            headers: Map<String, String>,
                            body: ByteArray?,
                            maxResponseBytes: Int,
                        ): HttpResponse = statusReply
                    }
                },
                chipPx = 64,
                worker = direct,
                log = {},
            )
            pins.followPairing()
            pins.onConnectivityChanged(true)
            assertEquals(pairing, pins.continuityPairing.value)
            assertEquals(pairing, pins.backPairing.value)

            // Transient offline clears continuityPairing, keeps backPairing.
            pins.onConnectivityChanged(false)
            assertNull(pins.continuityPairing.value)
            assertEquals(pairing, pins.backPairing.value)

            // 403 refusal preserves known backPairing.
            statusReply = HttpResponse(403, emptyMap(), "{}".encodeToByteArray())
            pins.onConnectivityChanged(true)
            assertEquals(pairing, pins.backPairing.value)

            // 200 from older journal without dashboard_back clears backPairing.
            statusReply = HttpResponse(
                200,
                emptyMap(),
                """{"capabilities":["dashboard_continuity"],"tiles":{"enabled":false}}""".encodeToByteArray(),
            )
            pins.refresh()
            assertNull(pins.backPairing.value)

            // Re-enabling dashboard_back then unpairing clears backPairing.
            statusReply = HttpResponse(
                200,
                emptyMap(),
                """{"capabilities":["dashboard_back"],"tiles":{"enabled":false}}""".encodeToByteArray(),
            )
            pins.refresh()
            assertEquals(pairing, pins.backPairing.value)
            activePairing = null
            pins.followPairing()
            assertNull(pins.backPairing.value)
        } finally {
            dir.deleteRecursively()
        }
    }
}
