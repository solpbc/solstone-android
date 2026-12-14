// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.core.model

enum class SourceKind { OBSERVER }
enum class SourceGroup { EXPERIENCING_ALONGSIDE, BRINGING_IN }
enum class SourceState { OFF, READY_TO_SET_UP, SETTING_UP, ON, PAUSED, NEEDS_ATTENTION }
enum class SilencedFact { NOT_SILENCED, SILENCED, UNKNOWN }
enum class ReasonCode { NONE, PERMISSION_REVOKED, SERVICE_KILLED, REBOOTED, UNPAIRED, STORAGE_FULL, PROVIDER_SILENT, AUTH_REVOKED, TRANSPORT_UNAVAILABLE, FOREGROUND_START_NOT_ALLOWED, FOREGROUND_TYPE_NOT_HELD, DESIRED_OFF, PERSISTENCE_FAILED, AUDIO_CHOICE_NOT_SAVED, AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE, AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE, INTAKE_STOPPED_UNEXPECTEDLY, MICROPHONE_SILENCED, SCREEN_CAPTURE_FAILED, AUDIO_START_FAILED, LOCATION_SERVICES_OFF, ENGINE_STOPPED, CAMERA_CAPTURE_FAILED }
enum class QueueState { RECORDING, SEALED, UPLOADING, UPLOADED, FAILED, EVICTED }
data class Source(val id: String, val kind: SourceKind, val group: SourceGroup, val label: String)
data class SegmentKey(val day: String /* YYYYMMDD */, val segment: String /* HHMMSS_LEN */)
data class GapEvent(val kind: String, val atEpochMs: Long, val detail: String?)
data class WireKeys(val day: String, val segment: String, val startEpochMs: Long, val endEpochMs: Long, val zoneId: String, val utcOffsetSeconds: Int)
data class BundleFile(val sourceId: String, val name: String, val sha256: String, val byteSize: Long, val mediaType: String, val captureStartEpochMs: Long, val captureEndEpochMs: Long)
data class BundleManifest(
    val key: SegmentKey,
    val files: List<BundleFile>,
    val gaps: List<GapEvent>,
    val zoneId: String? = null,
    val utcOffsetSeconds: Int? = null,
    val screenshotCapturedAt: String? = null,
    val screenshotTakenFrom: String? = null,
)
open class DirectEndpoint(open val host: String, open val port: Int) {
    operator fun component1(): String = host
    operator fun component2(): Int = port
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DirectEndpoint) return false
        return host == other.host && port == other.port
    }
    override fun hashCode(): Int = 31 * host.hashCode() + port
    override fun toString(): String = "DirectEndpoint(host=$host, port=$port)"
}
enum class IdentityState { UNPAIRED, PAIRED, REVOKED }

data class PairedHome(val instanceId: String, val homeLabel: String, val relayOrigin: String?, val caChainFingerprint: String, val clientCertFingerprint: String, val observerHandle: String?, val deviceToken: String?, val expiresAt: String?, val state: IdentityState)
