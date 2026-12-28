// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.platform.persistence.room

import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Schema13ExportContractTest {
    @Test
    fun exportedSchema13MatchesCommittedContractByteForByte() {
        val schemaFile = File(SCHEMA_13_REL_PATH)
        assertTrue(schemaFile.isFile, "Expected Room KSP schema export at ${schemaFile.absolutePath}")
        val bytes = schemaFile.readBytes()
        val text = bytes.decodeToString()

        assertTrue(text.contains("\"version\": 13"), "schema 13 must declare version 13")
        assertTrue(text.contains("\"identityHash\": \"$EXPECTED_IDENTITY_HASH\""), "identityHash mismatch")
        val expectedIndices = listOf(
            "index_segment_stream_state",
            "index_segment_day_stream",
            "index_segment_state_local_copy_absent",
            "index_segment_file_segment_id",
            "index_segment_file_sha256",
            "index_watch_bundle_receipt_segment_id",
        )
        for (indexName in expectedIndices) {
            assertTrue(text.contains("\"name\": \"$indexName\""), "missing expected index $indexName in 13.json")
        }

        val actualSha256 = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }
        assertEquals(
            EXPECTED_SCHEMA_13_SHA256,
            actualSha256,
            "Committed 13.json differs from Room KSP's exported 13.json; update 13.json to match KSP exactly",
        )
    }

    private companion object {
        const val SCHEMA_13_REL_PATH =
            "schemas/app.solstone.platform.persistence.room.SolstonePersistenceDatabase/13.json"
        const val EXPECTED_IDENTITY_HASH = "1a4779fc3ccbfca90e8447742253af67"
        const val EXPECTED_SCHEMA_13_SHA256 = "952888d347c66598eaba3e4ea2f6971bd2c13ea51b6c009eeefc43e1990432af"
    }
}
