// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import app.solstone.core.push.NoticeFetch
import app.solstone.core.push.NoticeLane
import app.solstone.core.push.NoticePoster
import app.solstone.core.push.NoticeStore
import app.solstone.core.push.NoticeTransport
import app.solstone.core.push.noticeLaunch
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
        manager.cancelAll()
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

    /**
     * The process that posted the live notice could not write it down and is gone. The next one has
     * only what Android shows to go by.
     */
    @Test
    fun aLostLiveNoticeClearsAndEveryOtherNotificationStays() {
        val dir = context.cacheDir.resolve("notice-lost")
        val open = "/app/notifications/" + "ab".repeat(16)
        for (ending in listOf("off", "unpaired")) {
            manager.cancelAll()
            waitUntil("an empty shade") { shown().isEmpty() }
            var scope = "journal\ncertificate"
            var on = true
            val poster = JournalPushPoster(context) { scope }
            fun lane() = NoticeLane(
                scope = { scope },
                transport = object : NoticeTransport {
                    override fun get(path: String) = NoticeFetch(null, null)
                },
                poster = object : NoticePoster {
                    override fun post(tag: String, title: String, body: String, openPath: String?, mark: String) =
                        poster.postTagged(tag, title, body, openPath, mark)
                    override fun cancel(tag: String) = poster.cancelTagged(tag)
                },
                store = NoticeStore(dir.resolve("notice-live.json")),
                permission = { true },
                preference = { on },
                visibleRaw = { null },
                activeBanners = { activeNoticeBanners(context) },
                requestVisibleRefresh = {},
            )

            poster.post(1, "title", "body", null)
            poster.post(1, "title", "body", "/app/today")
            assertTrue(poster.postLocalTest())
            waitUntil("the ordinary notifications") { shown().size == 3 }
            val ordinary = shown()

            // The app's own lane also runs here. While nothing is paired it may still clear a live notice, so post until it shows.
            dir.deleteRecursively()
            assertTrue("a file where the folder should be, so nothing can be saved", dir.createNewFile())
            waitUntil("the live notice") {
                (shown().size == 4).also { if (!it) assertTrue(lane().onSealed("title", "body", open)) }
            }
            assertEquals(1, checkNotNull(activeNoticeBanners(context)).count { it.mark != null })
            assertTrue(dir.delete())

            val next = lane()
            if (ending == "off") {
                on = false
                next.withdrawConsent()
            } else {
                scope = ""
                next.pairingChanged()
            }
            waitUntil("the live notice to go when $ending") { shown().size == 3 }
            assertEquals(ending, ordinary, shown())
        }
        val launch = JournalPushPoster.buildLaunchIntent(context, noticeLaunch("journal\ncertificate", open))
        assertEquals(
            "a tap opens the page for its pairing and says nothing else",
            setOf(JournalPushPoster.EXTRA_JOURNAL_OPEN, JournalPushPoster.EXTRA_NOTICE_SCOPE),
            launch.extras?.keySet(),
        )
        dir.deleteRecursively()
    }

    private fun shown(): Set<Pair<Int, String?>> = manager.activeNotifications
        .filter { it.notification.channelId == JournalPushPoster.CHANNEL_ID }
        .filter { it.notification.flags and Notification.FLAG_GROUP_SUMMARY == 0 }
        .map { it.id to it.tag }
        .toSet()
}
