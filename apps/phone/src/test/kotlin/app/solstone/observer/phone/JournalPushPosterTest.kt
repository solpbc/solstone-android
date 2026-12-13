// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.app.NotificationManager
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JournalPushPosterTest {
    @Test
    fun noticeChannelAllowsPostRefusesOptOutAndNoneAndAllowsAMissingChannel() {
        assertFalse(noticeChannelAllowsPost(notificationsEnabled = false, importance = null))
        assertFalse(
            noticeChannelAllowsPost(
                notificationsEnabled = false,
                importance = NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        assertFalse(
            noticeChannelAllowsPost(
                notificationsEnabled = true,
                importance = NotificationManager.IMPORTANCE_NONE,
            ),
        )
        assertTrue(noticeChannelAllowsPost(notificationsEnabled = true, importance = null))
        assertTrue(
            noticeChannelAllowsPost(
                notificationsEnabled = true,
                importance = NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
    }
}
