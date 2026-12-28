// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.spool

const val WINDOW_MS = 300_000L

sealed interface AudioCommitStatus {
    data object CommittedMatch : AudioCommitStatus
    data class IdentityCollisionDifferentBytes(val boundsEqual: Boolean) : AudioCommitStatus
    data object CustodyUnproven : AudioCommitStatus
    data object NotFound : AudioCommitStatus
}

data class AudioSpoolFact(
    val segmentId: String,
    val sha256: String,
    val captureStartEpochMs: Long,
    val captureEndEpochMs: Long,
    val sourceId: String,
    val name: String,
    val spoolPayloadExists: Boolean,
    val spoolPayloadShaMatches: Boolean,
    val zoneId: String? = null,
    val confirmedUploaded: Boolean = false,
    val spoolCustodyDurable: Boolean = false,
)

fun classifyAudioAttempt(
    sha256: String,
    captureStartEpochMs: Long,
    captureEndEpochMs: Long,
    sourceId: String,
    name: String,
    day: String,
    stream: String,
    segmentLeaf: String,
    facts: List<AudioSpoolFact>,
): AudioCommitStatus {
    val wireId = "$day/$stream/$segmentLeaf"
    var committedMatch = false
    for (fact in facts) {
        if (fact.sourceId != sourceId || fact.name != name) continue
        if (fact.sha256 == sha256 && fact.captureStartEpochMs == captureStartEpochMs && fact.captureEndEpochMs == captureEndEpochMs) {
            if (!fact.confirmedUploaded && fact.spoolPayloadExists && !fact.spoolPayloadShaMatches) {
                return AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = true)
            }
            if (fact.confirmedUploaded || (fact.spoolPayloadExists && fact.spoolPayloadShaMatches && fact.spoolCustodyDurable)) {
                committedMatch = true
            } else {
                return AudioCommitStatus.CustodyUnproven
            }
        } else if (fact.sha256 != sha256) {
            val boundsEqual = fact.captureStartEpochMs == captureStartEpochMs && fact.captureEndEpochMs == captureEndEpochMs
            if (fact.segmentId == wireId || boundsEqual) {
                return AudioCommitStatus.IdentityCollisionDifferentBytes(boundsEqual = boundsEqual)
            }
        }
    }
    return if (committedMatch) AudioCommitStatus.CommittedMatch else AudioCommitStatus.NotFound
}

fun interface AudioSpoolLookup {
    fun findStatus(
        sha256: String,
        captureStartEpochMs: Long,
        captureEndEpochMs: Long,
        sourceId: String,
        name: String,
        day: String,
        stream: String,
        segmentLeaf: String,
    ): AudioCommitStatus

    fun legacyManifestCoordinatesMatch(sha256: String): Boolean = false
}
