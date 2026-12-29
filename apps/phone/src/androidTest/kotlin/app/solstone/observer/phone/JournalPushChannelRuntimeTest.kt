// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The "from your journal" channel belongs to push. App start, a configuration change and a locale
 * change only rename it once a push has created it; they never create it, so an owner who has not
 * turned push on sees no push category in the system's notification settings.
 */
@RunWith(AndroidJUnit4::class)
class JournalPushChannelRuntimeTest {
    @get:Rule
    val permissions: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)

    @After
    fun removeChannel() {
        manager.cancel(JournalPushPoster.LOCAL_TEST_NOTIFICATION_ID)
        manager.deleteNotificationChannel(JournalPushPoster.CHANNEL_ID)
    }

    @Test
    fun refreshDoesNotCreateTheChannel() {
        manager.deleteNotificationChannel(JournalPushPoster.CHANNEL_ID)
        JournalPushPoster(context).renameChannelIfPresent()
        (context as PhoneApplication).resetLocaleRefreshTrackerForTest()
        PhoneLocaleReceiver().onReceive(context, android.content.Intent(android.content.Intent.ACTION_LOCALE_CHANGED))
        assertNull(manager.getNotificationChannel(JournalPushPoster.CHANNEL_ID))
    }

    @Test
    fun refreshRenamesAnExistingChannel() {
        manager.createNotificationChannel(
            NotificationChannel(JournalPushPoster.CHANNEL_ID, "stale", NotificationManager.IMPORTANCE_DEFAULT),
        )
        JournalPushPoster(context).renameChannelIfPresent()
        assertEquals(JournalPushPoster.CHANNEL_NAME, manager.getNotificationChannel(JournalPushPoster.CHANNEL_ID)?.name)
    }

    @Test
    fun localeBroadcastRenamesExistingChannelAfterTrackerReset() {
        manager.createNotificationChannel(
            NotificationChannel(JournalPushPoster.CHANNEL_ID, "stale", NotificationManager.IMPORTANCE_DEFAULT),
        )
        (context as PhoneApplication).resetLocaleRefreshTrackerForTest()
        PhoneLocaleReceiver().onReceive(context, android.content.Intent(android.content.Intent.ACTION_LOCALE_CHANGED))
        assertEquals(JournalPushPoster.CHANNEL_NAME, manager.getNotificationChannel(JournalPushPoster.CHANNEL_ID)?.name)
    }

    @Test
    fun localTestPostsOnJournalPushChannel() {
        assertTrue(JournalPushPoster(context).postLocalTest())
        val deadline = System.currentTimeMillis() + 5_000
        var postedChannel: String? = null
        while (System.currentTimeMillis() < deadline) {
            postedChannel = manager.activeNotifications
                .firstOrNull { it.id == JournalPushPoster.LOCAL_TEST_NOTIFICATION_ID }
                ?.notification?.channelId
            if (postedChannel != null) break
            Thread.sleep(50)
        }
        assertEquals(JournalPushPoster.CHANNEL_ID, postedChannel)
    }
}
