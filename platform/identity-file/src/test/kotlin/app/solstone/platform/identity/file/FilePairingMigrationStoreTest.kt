// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.identity.file

import app.solstone.core.identity.ClientCredential
import app.solstone.core.identity.GraphMutationResult
import app.solstone.core.identity.PairingGeneration
import app.solstone.core.identity.PairingProvenance
import app.solstone.core.identity.StoreInspectResult
import app.solstone.core.model.DirectEndpoint
import app.solstone.core.model.IdentityState
import app.solstone.core.model.PairedHome
import app.solstone.core.pl.HttpResponse
import app.solstone.core.pl.PairingMigrationChoice
import app.solstone.core.pl.PairingMigrationOwner
import app.solstone.core.pl.PairingMigrationRecord
import app.solstone.core.pl.PairingMigrationResult
import app.solstone.core.pl.PairingMigrationStage
import app.solstone.core.pl.PlHttpClient
import app.solstone.core.pl.TARGET_UNAVAILABLE_REASON
import app.solstone.core.pl.canonicalMigrationDecisionPayload
import app.solstone.core.pl.parseJson
import app.solstone.core.pl.toJson
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FilePairingMigrationStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val caller = "sha256:${"a".repeat(64)}"
    private val generation = PairingGeneration("journal-1", caller)
    private val operation = "123e4567-e89b-42d3-a456-426614174004"
    private val reasons = listOf("migration_protocol_unsupported", "migration_request_invalid")

    private fun refused(choice: PairingMigrationChoice, reason: String): PairingMigrationRecord {
        val target = if (choice == PairingMigrationChoice.REPLACE) "sha256:${"b".repeat(64)}" else null
        return PairingMigrationRecord(
            generation, caller, PairingMigrationStage.TERMINAL_REFUSED, requestSequence = 7,
            selectedCid = target, choice = choice, operationId = operation,
            canonicalPutPayload = canonicalMigrationDecisionPayload(operation, choice, target).decodeToString(),
            refusalReason = reason,
        )
    }

    // The earlier writer used the same stage for first attempts and replays.
    private fun oldRefusal(record: PairingMigrationRecord) = toJson(mapOf(
        "version" to 1, "instance_id" to "journal-1", "client_cert_fingerprint" to caller,
        "caller_cid" to caller, "stage" to "TERMINAL_REFUSED", "request_sequence" to 7,
        "selected_cid" to record.selectedCid, "choice" to record.choice!!.name, "operation_id" to operation,
        "canonical_put_payload" to record.canonicalPutPayload, "echo_mismatch" to false, "refusal_reason" to record.refusalReason,
    ))

    private inner class Attempt(val graph: FilePairingGraph, val refusal: PairingMigrationRecord) : PlHttpClient {
        val file = File(temp.root, "pairing_migration.json")
        val pending = refusal.copy(stage = PairingMigrationStage.SUBMITTED_UNKNOWN, refusalReason = null)
        val methods = mutableListOf<String>()
        val rejected = HttpResponse(400, emptyMap(), toJson(mapOf("reason_code" to refusal.refusalReason)).toByteArray())
        var putReply: HttpResponse? = rejected
        var offline = false

        fun startReady() = FilePairingMigrationStore(file).save(pending.copy(stage = PairingMigrationStage.READY_TO_SUBMIT))
        fun restart() = PairingMigrationOwner(graph, FilePairingMigrationStore(file), { this })

        override fun request(
            method: String, path: String, headers: Map<String, String>, body: ByteArray?, maxResponseBytes: Int,
        ): HttpResponse {
            if (path == "/app/network/local-endpoints") return HttpResponse(503, emptyMap(), byteArrayOf())
            assertEquals("/app/network/api/clients/self/migration", path)
            methods += method
            if (offline) throw java.io.IOException("offline")
            if (method == "GET") {
                val state = """{"protocol_version":1,"rekey_operation_id":null,"previous_cid":null,"state":"none","replaced_cid":null}"""
                return HttpResponse(200, emptyMap(), state.toByteArray())
            }
            assertEquals(pending.canonicalPutPayload, body!!.decodeToString())
            assertEquals(StoreInspectResult.Ready(pending), FilePairingMigrationStore(file).inspect())
            return putReply ?: throw java.io.IOException("reply lost")
        }
    }

    private fun forEachRefusal(check: Attempt.() -> Unit) {
        val graph = pairedGraph()
        for (choice in PairingMigrationChoice.entries) for (reason in reasons) {
            Attempt(graph, refused(choice, reason)).check()
        }
    }

    @Test
    fun restartOnlyReopensProvenUnsupported() = forEachRefusal {
        startReady()
        assertEquals(PairingMigrationResult.Terminal(refusal, true), restart().resume(generation))
        assertEquals(PairingMigrationResult.Terminal(refusal, true), restart().resume(generation))
        assertEquals(oldRefusal(refusal).replace("TERMINAL_REFUSED", "FIRST_SEND_REFUSED"), file.readText())
        val retry = restart().retryUnsupported(generation)
        if (refusal.refusalReason == "migration_protocol_unsupported") {
            val cleared = PairingMigrationRecord(generation, caller, PairingMigrationStage.SHOWN_DEFERRED, 7)
            assertEquals(PairingMigrationResult.Offer(cleared), retry)
            assertEquals(StoreInspectResult.Ready(cleared), FilePairingMigrationStore(file).inspect())
        } else {
            assertEquals(PairingMigrationResult.Pending(refusal), retry)
        }
        assertEquals(listOf("PUT"), methods)
    }

    @Test
    fun lostReplyThenRefusedReplayKeepsTheSubmittedOperation() = forEachRefusal {
        startReady()
        putReply = null
        assertEquals(PairingMigrationResult.Pending(pending), restart().resume(generation))
        putReply = rejected
        assertEquals(PairingMigrationResult.Pending(pending), restart().resume(generation))
        assertEquals(PairingMigrationResult.Pending(pending), restart().retryUnsupported(generation))
        assertEquals(StoreInspectResult.Ready(pending), FilePairingMigrationStore(file).inspect())
        assertEquals(listOf("PUT", "GET", "PUT"), methods)
    }

    @Test
    fun oldRefusalStaysUnchangedUntilExactReplaySucceeds() = forEachRefusal {
        val legacy = oldRefusal(refusal)
        file.writeText(legacy)
        offline = true
        assertEquals(PairingMigrationResult.Pending(pending), restart().resume(generation))
        assertEquals(listOf("GET"), methods)
        offline = false
        assertEquals(PairingMigrationResult.Pending(pending), restart().resume(generation))
        assertEquals(PairingMigrationResult.Pending(pending), restart().retryUnsupported(generation))
        assertEquals(PairingMigrationResult.Pending(pending), restart().keepBoth(generation))
        assertEquals(legacy, file.readText())

        val replace = refusal.choice == PairingMigrationChoice.REPLACE
        putReply = HttpResponse(200, emptyMap(), toJson(mapOf(
            "protocol_version" to 1, "operation_id" to operation, "state" to if (replace) "replaced_device" else "new_device",
            "previous_cid" to null, "cid" to caller, "replaced_cid" to refusal.selectedCid, "display_label" to "Phone",
        )).toByteArray())
        val settled = assertIs<PairingMigrationResult.Terminal>(restart().resume(generation))
        val terminal = if (replace) PairingMigrationStage.TERMINAL_REPLACED else PairingMigrationStage.TERMINAL_KEEP_BOTH
        assertEquals(pending.copy(stage = terminal), settled.record)
        assertEquals(settled, restart().resume(generation))
        assertEquals(listOf("GET", "GET", "PUT", "GET", "PUT"), methods)
    }

    @Test
    fun malformedRefusalsNeverBecomeNewOffersOrPendingRequests() {
        val graph = pairedGraph()
        val file = File(temp.root, "pairing_migration.json")
        val store = FilePairingMigrationStore(file)
        val owner = PairingMigrationOwner(graph, store, { error("no connection expected") })
        assertIs<StoreInspectResult.Missing>(store.inspect())
        assertEquals(PairingMigrationStage.OFFER_NOT_SHOWN, assertIs<PairingMigrationResult.Offer>(owner.currentOffer()).record.stage)
        store.save(refused(PairingMigrationChoice.REPLACE, reasons.first()))
        val fields = parseJson(file.readText()) as Map<*, *>
        for (stage in listOf("TERMINAL_REFUSED", "FIRST_SEND_REFUSED")) {
            val valid = fields.entries.associate { it.key as String to it.value } + ("stage" to stage)
            for (bad in listOf(
                valid - "refusal_reason", valid + ("refusal_reason" to null), valid + ("refusal_reason" to "unknown"),
                valid + ("refusal_reason" to TARGET_UNAVAILABLE_REASON), valid + ("echo_mismatch" to true),
                valid + ("canonical_put_payload" to "{}"), valid + ("caller_cid" to valid["selected_cid"]),
                valid + ("selected_cid" to null), valid + ("operation_id" to null),
            )) {
                val bytes = toJson(bad)
                file.writeText(bytes)
                assertIs<StoreInspectResult.Unreadable>(store.inspect())
                assertIs<PairingMigrationResult.Unavailable>(owner.currentOffer())
                assertIs<PairingMigrationResult.Unavailable>(owner.retryUnsupported(generation))
                assertEquals(bytes, file.readText())
            }
        }
    }

    private fun pairedGraph(): FilePairingGraph {
        val graph = FilePairingGraph(
            File(temp.root, "identity.tsv"), File(temp.root, "credential.pem"),
            File(temp.root, "endpoint.txt"), File(temp.root, "pairing.commit"),
            object : SecretProtector {
                override fun protect(plaintext: ByteArray) = plaintext
                override fun unprotect(wrapped: ByteArray) = wrapped
            },
        )
        val home = PairedHome("journal-1", "Journal", null, "sha256:ca", caller, null, null, null, IdentityState.PAIRED)
        val credential = ClientCredential(
            "-----BEGIN PRIVATE KEY-----\nkey\n-----END PRIVATE KEY-----\n",
            "-----BEGIN CERTIFICATE-----\ncert\n-----END CERTIFICATE-----\n",
            listOf("-----BEGIN CERTIFICATE-----\nca\n-----END CERTIFICATE-----\n"),
        )
        assertIs<GraphMutationResult.Applied>(
            graph.installOrReplace(home, credential, DirectEndpoint("10.0.0.2", 7657), true, PairingProvenance.FRESH_LINK),
        )
        return graph
    }

    @Test
    fun completeCanonicalOperationRoundTripsBeforeSubmission() {
        val cid = "sha256:${"a".repeat(64)}"
        val target = "sha256:${"b".repeat(64)}"
        val operation = "123e4567-e89b-42d3-a456-426614174004"
        val payload = canonicalMigrationDecisionPayload(operation, PairingMigrationChoice.REPLACE, target)
        val file = File(temp.root, "pairing_migration.json")
        val store = FilePairingMigrationStore(file)
        val record = PairingMigrationRecord(
            generation = PairingGeneration("journal-1", cid),
            callerCid = cid,
            stage = PairingMigrationStage.READY_TO_SUBMIT,
            requestSequence = 7,
            selectedCid = target,
            choice = PairingMigrationChoice.REPLACE,
            operationId = operation,
            canonicalPutPayload = payload.toString(Charsets.UTF_8),
        )

        store.save(record)
        assertEquals(record, assertIs<StoreInspectResult.Ready<PairingMigrationRecord>>(store.inspect()).value)
        assertTrue(file.readText().contains("canonical_put_payload"))
    }

    @Test
    fun duplicateKeysAndMalformedPayloadAreUnreadable() {
        val file = File(temp.root, "pairing_migration.json")
        val cid = "sha256:${"a".repeat(64)}"
        FilePairingMigrationStore(file).save(
            PairingMigrationRecord(PairingGeneration("journal-1", cid), cid, PairingMigrationStage.OFFER_NOT_SHOWN),
        )
        file.writeText(file.readText().replace("\"version\":1", "\"version\":1,\"version\":1"))
        assertIs<StoreInspectResult.Unreadable>(FilePairingMigrationStore(file).inspect())

        val operation = "123e4567-e89b-42d3-a456-426614174004"
        val payload = canonicalMigrationDecisionPayload(operation, PairingMigrationChoice.KEEP_BOTH, null)
        val encoded = payload.toString(Charsets.UTF_8)
        FilePairingMigrationStore(file).save(
            PairingMigrationRecord(
                generation = PairingGeneration("journal-1", cid),
                callerCid = cid,
                stage = PairingMigrationStage.READY_TO_SUBMIT,
                choice = PairingMigrationChoice.KEEP_BOTH,
                operationId = operation,
                canonicalPutPayload = encoded,
            ),
        )
        val root = parseJson(file.readText()) as MutableMap<*, *>
        @Suppress("UNCHECKED_CAST")
        (root as MutableMap<String, Any?>)["canonical_put_payload"] = "wrong"
        file.writeText(toJson(root))
        assertIs<StoreInspectResult.Unreadable>(FilePairingMigrationStore(file).inspect())
    }

    @Test
    fun exactMissingTargetRecoveryRoundTripsButCannotKeepSubmittedOperation() {
        val file = File(temp.root, "pairing_migration.json")
        val cid = "sha256:${"a".repeat(64)}"
        val store = FilePairingMigrationStore(file)
        val record = PairingMigrationRecord(
            generation = PairingGeneration("journal-1", cid),
            callerCid = cid,
            stage = PairingMigrationStage.SHOWN_DEFERRED,
            refusalReason = TARGET_UNAVAILABLE_REASON,
        )
        store.save(record)
        assertEquals(record, assertIs<StoreInspectResult.Ready<PairingMigrationRecord>>(store.inspect()).value)

        val operation = "123e4567-e89b-42d3-a456-426614174004"
        val submitted = record.copy(
            choice = PairingMigrationChoice.REPLACE,
            selectedCid = "sha256:${"b".repeat(64)}",
            operationId = operation,
            canonicalPutPayload = canonicalMigrationDecisionPayload(
                operation,
                PairingMigrationChoice.REPLACE,
                "sha256:${"b".repeat(64)}",
            ).toString(Charsets.UTF_8),
        )
        assertTrue(runCatching { store.save(submitted) }.isFailure)
    }

    @Test
    fun skippedRecordRoundTripsWithExactKeysAndNullRequestFields() {
        val file = File(temp.root, "pairing_migration.json")
        val cid = "sha256:${"a".repeat(64)}"
        val store = FilePairingMigrationStore(file)
        val record = PairingMigrationRecord(
            generation = PairingGeneration("journal-1", cid),
            callerCid = cid,
            stage = PairingMigrationStage.SKIPPED_NO_OTHER_CLIENT,
        )
        store.save(record)
        assertEquals(record, assertIs<StoreInspectResult.Ready<PairingMigrationRecord>>(store.inspect()).value)

        val parsed = parseJson(file.readText()) as Map<*, *>
        val expectedKeys = setOf(
            "version",
            "instance_id",
            "client_cert_fingerprint",
            "caller_cid",
            "stage",
            "request_sequence",
            "selected_cid",
            "choice",
            "operation_id",
            "canonical_put_payload",
            "echo_mismatch",
            "refusal_reason",
        )
        assertEquals(expectedKeys, parsed.keys)

        // OFFER_NOT_SHOWN still reads
        val unseen = record.copy(stage = PairingMigrationStage.OFFER_NOT_SHOWN)
        store.save(unseen)
        assertEquals(unseen, assertIs<StoreInspectResult.Ready<PairingMigrationRecord>>(store.inspect()).value)

        // Unknown stage string is unreadable
        val root = parseJson(file.readText()) as MutableMap<*, *>
        @Suppress("UNCHECKED_CAST")
        (root as MutableMap<String, Any?>)["stage"] = "UNKNOWN_STAGE"
        file.writeText(toJson(root))
        assertIs<StoreInspectResult.Unreadable>(store.inspect())

        // Skipped with choice is unreadable
        store.save(record)
        val withChoice = parseJson(file.readText()) as MutableMap<*, *>
        @Suppress("UNCHECKED_CAST")
        (withChoice as MutableMap<String, Any?>)["choice"] = "KEEP_BOTH"
        file.writeText(toJson(withChoice))
        assertIs<StoreInspectResult.Unreadable>(store.inspect())
    }
}
