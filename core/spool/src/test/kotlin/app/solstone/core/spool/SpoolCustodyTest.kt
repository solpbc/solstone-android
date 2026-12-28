// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.spool

import kotlin.test.Test
import kotlin.test.assertEquals

class SpoolCustodyTest {
    @Test
    fun classifyAudioAttemptMatrix() {
        val wireDay = "20261003"
        val wireStream = "main"
        val wireLeaf = "0000"
        val wireId = "$wireDay/$wireStream/$wireLeaf"
        val sha = "sha-test"
        val start = 1000L
        val end = 2000L

        // 1. Sha-only Room match with different capture bounds is NotFound
        val shaOnlyMatch = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = sha,
                captureStartEpochMs = 3000L,
                captureEndEpochMs = 4000L,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.NotFound,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, shaOnlyMatch),
        )

        // 2. sha + bounds + missing spool file (EVICTED) is a commit
        val evictedFact = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = sha,
                captureStartEpochMs = start,
                captureEndEpochMs = end,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = false,
                spoolPayloadShaMatches = false,
                confirmedUploaded = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.CommittedMatch,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, evictedFact),
        )
        assertEquals(
            AudioCommitStatus.CustodyUnproven,
            classifyAudioAttempt(
                sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf,
                evictedFact.map { it.copy(confirmedUploaded = false) },
            ),
        )
        assertEquals(
            AudioCommitStatus.CommittedMatch,
            classifyAudioAttempt(
                sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf,
                evictedFact.map { it.copy(spoolPayloadExists = true, spoolPayloadShaMatches = false) },
            ),
        )

        // A readable matching final still needs durable publication.
        val localMatch = evictedFact.single().copy(
            confirmedUploaded = false,
            spoolPayloadExists = true,
            spoolPayloadShaMatches = true,
        )
        assertEquals(
            AudioCommitStatus.CustodyUnproven,
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, listOf(localMatch)),
        )
        assertEquals(
            AudioCommitStatus.CommittedMatch,
            classifyAudioAttempt(
                sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf,
                listOf(localMatch.copy(spoolCustodyDurable = true)),
            ),
        )

        // 3. same bounds with a different sha is a collision
        val differentShaSameBounds = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = "different-sha",
                captureStartEpochMs = start,
                captureEndEpochMs = end,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = true),
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, differentShaSameBounds),
        )

        // 4. spool file present with a different hash is collision / not a commit
        val hashMismatchFact = listOf(
            AudioSpoolFact(
                segmentId = "other-seg",
                sha256 = sha,
                captureStartEpochMs = start,
                captureEndEpochMs = end,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = false,
            ),
        )
        assertEquals(
            AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = true),
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, hashMismatchFact),
        )

        val differentBoundsSameWire = listOf(
            AudioSpoolFact(
                segmentId = wireId,
                sha256 = "different-sha",
                captureStartEpochMs = 3_000L,
                captureEndEpochMs = 4_000L,
                sourceId = "audio",
                name = "audio.m4a",
                spoolPayloadExists = true,
                spoolPayloadShaMatches = true,
            ),
        )
        assertEquals(
            AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = false),
            classifyAudioAttempt(sha, start, end, "audio", "audio.m4a", wireDay, wireStream, wireLeaf, differentBoundsSameWire),
        )
    }
}
