// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import app.solstone.core.model.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals

class ExternalAudioUnreadableToggleTest {
    @Test
    fun unreadableSwitchesRoutesToggleToAudioDetailUnlessMicIsLive() {
        assertEquals(
            AudioToggleAction.OPEN_AUDIO_SOURCE,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = false,
                micHeld = false,
                audioWishOn = false,
                micGranted = true,
                isKeyguardLocked = false,
                switchesUnreadable = true,
            ),
        )
        assertEquals(
            AudioToggleAction.STOP,
            decideAudioToggle(
                ageClosed = false,
                fgsLive = true,
                micHeld = true,
                audioWishOn = false,
                micGranted = true,
                isKeyguardLocked = false,
                switchesUnreadable = true,
            ),
        )
    }
}
