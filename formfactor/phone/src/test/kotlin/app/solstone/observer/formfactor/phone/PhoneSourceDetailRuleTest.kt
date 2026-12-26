// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.formfactor.phone

import app.solstone.core.model.ReasonCode
import app.solstone.core.model.SourceState
import app.solstone.observer.harness.ObserverStatus
import app.solstone.observer.harness.reasonDiagnosis
import app.solstone.observer.harness.SourceStatus
import app.solstone.observer.harness.SourceWish
import app.solstone.observer.harness.SourcesReadModel
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PhoneSourceDetailRuleTest {
    @Test
    fun startAndSaveFailuresRouteToTheSourceOnAction() {
        for (reason in listOf(ReasonCode.AUDIO_START_FAILED, ReasonCode.SCREEN_CAPTURE_FAILED)) {
            assertEquals(SourceDetailActionKind.ENABLE_SOURCE, sourceDetailRule(reason).action?.kind)
        }
    }

    /**
     * 🔴 **`paused` promised a way back and the screen offered none.**
     *
     * § 5.1's sub-line for `PAUSED` is *"you paused this. resume to start intake again."* — and
     * the action table keys on the REASON, which for `PAUSED` is `NONE`. So an owner who pressed
     * `stop intake` reached a screen telling them to resume with no control to do it with; the only
     * route back was toggling the source off and on again. ⛔ A state word that names an action the
     * screen does not offer is worse than no sub-line at all.
     */
    @Test
    fun pausedOffersResumeAndNothingElseGainsAnAction() {
        val paused = sourceDetailRule(SourceState.PAUSED, ReasonCode.NONE)
        assertEquals("resume intake", paused.action?.label)
        assertEquals(SourceDetailActionKind.RESUME_INTAKE, paused.action?.kind)
        assertTrue(paused.retryHonest, "the control has to be enabled to be a way back")

        // ⛔ A real reason still wins: pausing must not replace an action the owner needs.
        val pausedWithFault = sourceDetailRule(SourceState.PAUSED, ReasonCode.PERMISSION_REVOKED)
        assertEquals("grant permissions", pausedWithFault.action?.label)

        // ✅ Positive control: no other state gains an action it did not have.
        SourceState.entries.filter { it != SourceState.PAUSED }.forEach { state ->
            assertEquals(
                sourceDetailRule(ReasonCode.NONE).action,
                sourceDetailRule(state, ReasonCode.NONE).action,
                state.name,
            )
        }
    }

    /** A microphone the system silenced comes back on its own; no control the owner presses frees it. */
    @Test
    fun aSilencedMicrophoneIsPausedWithAReasonAndNoResumeControl() {
        val silenced = sourceDetailRule(SourceState.PAUSED, ReasonCode.MICROPHONE_SILENCED)
        assertEquals(null, silenced.action)
        assertFalse(silenced.retryHonest)
        assertEquals(reasonDiagnosis(ReasonCode.MICROPHONE_SILENCED), silenced.diagnosis)
    }

    @Test
    fun sameSnapshotUsesEachSourceOwnReason() {
        val snapshot = SourcesReadModel(
            observer = observer(ReasonCode.SERVICE_KILLED),
            sources = listOf(
                source("audio", ReasonCode.PERMISSION_REVOKED),
                source("location", ReasonCode.STORAGE_FULL),
            ),
        )

        val reasons = snapshot.sources.associate { status ->
            status.sourceId to resolveSourceDetailReason(status, snapshot.observer)
        }

        assertEquals(ReasonCode.PERMISSION_REVOKED, reasons["audio"])
        assertEquals(ReasonCode.STORAGE_FULL, reasons["location"])
    }

    @Test
    fun rulesMatchTheRuledTable() {
        val expected = listOf(
            ExpectedRule(
                ReasonCode.PERMISSION_REVOKED,
                "permissions needed",
                "grant permissions",
                false,
                SourceDetailActionKind.GRANT_PERMISSIONS,
            ),
            ExpectedRule(
                ReasonCode.AUTH_REVOKED,
                "access to your journal was revoked",
                "pair again",
                false,
                SourceDetailActionKind.CONNECT_JOURNAL,
            ),
            ExpectedRule(
                ReasonCode.SERVICE_KILLED,
                "intake was stopped by the system",
                "start intake again",
                true,
                SourceDetailActionKind.RETRY,
            ),
            ExpectedRule(
                ReasonCode.STORAGE_FULL,
                "storage is full",
                "manage local storage",
                false,
                SourceDetailActionKind.MANAGE_LOCAL_STORAGE,
            ),
            ExpectedRule(
                ReasonCode.UNPAIRED,
                "not paired with your journal",
                "connect your journal",
                false,
                SourceDetailActionKind.CONNECT_JOURNAL,
            ),
            ExpectedRule(ReasonCode.PROVIDER_SILENT, "nothing has come in recently", null, false),
            ExpectedRule(
                ReasonCode.REBOOTED,
                "this device restarted and intake didn't resume on its own",
                "start intake again",
                true,
                SourceDetailActionKind.RETRY,
            ),
            ExpectedRule(
                ReasonCode.PERSISTENCE_FAILED,
                "couldn't save journal access on this device",
                "try again",
                true,
                SourceDetailActionKind.RETRY,
            ),
            ExpectedRule(
                ReasonCode.AUDIO_CHOICE_NOT_SAVED,
                "audio off setting may not have saved",
                "try again",
                false,
                SourceDetailActionKind.RETRY_AUDIO_OFF,
            ),
            ExpectedRule(
                ReasonCode.AUDIO_CHOICE_NOT_SAVED_STOP_NOT_DURABLE,
                "audio intake may resume after restart",
                "try again",
                false,
                SourceDetailActionKind.RETRY_AUDIO_OFF,
            ),
            ExpectedRule(
                ReasonCode.AUDIO_CHOICE_SAVED_STOP_NOT_DURABLE,
                "couldn't confirm the stop was saved",
                "try again",
                false,
                SourceDetailActionKind.RETRY_AUDIO_OFF,
            ),
            ExpectedRule(
                ReasonCode.INTAKE_STOPPED_UNEXPECTEDLY,
                "other sources stopped unexpectedly",
                "start intake again",
                true,
                SourceDetailActionKind.RETRY,
            ),
            ExpectedRule(
                ReasonCode.LOCATION_SERVICES_OFF,
                "location is off on this device.",
                "open location settings",
                false,
                SourceDetailActionKind.OPEN_LOCATION_SETTINGS,
            ),
            ExpectedRule(
                ReasonCode.ENGINE_STOPPED,
                "intake stopped unexpectedly.",
                "start intake again",
                true,
                SourceDetailActionKind.ENABLE_SOURCE,
            ),
            ExpectedRule(
                ReasonCode.CAMERA_CAPTURE_FAILED,
                "camera couldn't take a photo.",
                "try again",
                true,
                SourceDetailActionKind.ENABLE_SOURCE,
            ),
            ExpectedRule(ReasonCode.SCREEN_CAPTURE_FAILED, "the recording couldn't be saved", "turn this on again", false, SourceDetailActionKind.ENABLE_SOURCE),
        )

        expected.forEach { expectedRule ->
            val actual = sourceDetailRule(expectedRule.reason)
            assertEquals(expectedRule.diagnosis, actual.diagnosis, expectedRule.reason.name)
            assertEquals(expectedRule.action, actual.action?.label, expectedRule.reason.name)
            assertEquals(expectedRule.retryHonest, actual.retryHonest, expectedRule.reason.name)
            assertEquals(expectedRule.actionKind, actual.action?.kind, expectedRule.reason.name)
        }
    }

    @Test
    fun supersededHarnessCopyIsGoneFromTheSharedTable() {
        // ⚠ This used to assert the phone rules stayed *divergent* from the legacy harness's own
        // copy — a premise that described the defect rather than the fix. There is one table now,
        // so these superseded strings must be absent from IT, not merely different from it.
        listOf(
            "phone storage is full",
            "nothing observed recently",
            "access was revoked - pair again",
            "restart observing after reboot",
            "journal access wasn't saved",
            "observing is turned off",
            "observing was stopped by the system",
            "open sol to resume observing",
            "intake restart needed",
        ).forEach { retired ->
            assertFalse(
                ReasonCode.entries.any { reasonDiagnosis(it) == retired },
                retired,
            )
        }
    }

    @Test
    fun sourceDetailReasonNeverLeaksObserverReasonOntoSourceWithoutOwnFault() {
        val ownReason = source("audio", ReasonCode.PERMISSION_REVOKED)
        assertEquals(
            ReasonCode.PERMISSION_REVOKED,
            resolveSourceDetailReason(ownReason, observer(ReasonCode.SERVICE_KILLED)),
        )

        val wishOff = source("audio", ReasonCode.NONE, SourceWish.Off)
        assertEquals(
            ReasonCode.NONE,
            resolveSourceDetailReason(wishOff, observer(ReasonCode.AUTH_REVOKED)),
        )

        listOf(
            ReasonCode.AUTH_REVOKED,
            ReasonCode.SERVICE_KILLED,
            ReasonCode.PERSISTENCE_FAILED,
            ReasonCode.UNPAIRED,
            ReasonCode.PERMISSION_REVOKED,
        ).forEach { observerReason ->
            assertEquals(
                ReasonCode.NONE,
                resolveSourceDetailReason(
                    SourceStatus("audio", SourceWish.On, SourceState.ON, ReasonCode.NONE),
                    observer(observerReason),
                ),
            )
            assertEquals(
                ReasonCode.NONE,
                resolveSourceDetailReason(source("audio", ReasonCode.NONE), observer(observerReason)),
            )
        }
    }

    /**
     * The invariant that makes the duplication un-reintroducible.
     *
     * 🔴 Two renderers of this table each held their own copy of the strings. They agreed, which is
     * why nobody saw the duplication — until a sweep corrected one and the other kept a deleted
     * product name. ⛔ A renderer supplies its own *action*; the diagnosis has exactly one source.
     */
    @Test
    fun theDetailRuleTakesItsDiagnosisFromTheOneSharedTable() {
        ReasonCode.entries.forEach { reason ->
            assertEquals(reasonDiagnosis(reason), sourceDetailRule(reason).diagnosis, reason.name)
        }
        // Positive control: the table is not uniformly null, so agreement above is a comparison of
        // real values rather than two absences matching.
        assertEquals(
            "intake was stopped by the system",
            sourceDetailRule(ReasonCode.SERVICE_KILLED).diagnosis,
        )
    }
}

private data class ExpectedRule(
    val reason: ReasonCode,
    val diagnosis: String,
    val action: String?,
    val retryHonest: Boolean,
    val actionKind: SourceDetailActionKind? = null,
)

private fun source(
    sourceId: String,
    reason: ReasonCode,
    wish: SourceWish = SourceWish.On,
) = SourceStatus(sourceId, wish, SourceState.NEEDS_ATTENTION, reason)

private fun observer(reason: ReasonCode) = ObserverStatus(SourceState.NEEDS_ATTENTION, reason)
