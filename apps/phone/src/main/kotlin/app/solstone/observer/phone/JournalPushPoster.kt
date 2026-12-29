// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc

package app.solstone.observer.phone

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import app.solstone.core.i18n.phoneText
import app.solstone.core.push.NOTICE_NOTIFICATION_ID
import app.solstone.core.push.NOTICE_REQUEST_CODE
import app.solstone.core.push.NoticeLaunch
import app.solstone.core.push.PushNotifier
import app.solstone.core.push.cancelJournalNotice
import app.solstone.core.push.noticeActionForTag
import app.solstone.core.push.noticeLaunch

class JournalPushPoster(
    private val context: Context,
    private val scopeNow: () -> String = { "" },
) : PushNotifier {

    companion object {
        const val CHANNEL_ID = "journal_push"
        val CHANNEL_NAME get() = phoneText("android.phone.from.journal")
        internal const val LOCAL_TEST_NOTIFICATION_ID = 221
        internal const val EXTRA_JOURNAL_OPEN = "app.solstone.phone.journal_open"
        internal const val EXTRA_NOTICE_SCOPE = "app.solstone.phone.journal_notice_scope"
        internal const val EXTRA_NOTICE_OPEN_REJECTED = "app.solstone.phone.journal_open_rejected"

        /** On the notification only, never in the launch intent: it says who posted a banner, not what it may open. */
        internal const val EXTRA_NOTICE_MARK = "app.solstone.phone.journal_notice_mark"

        internal fun buildLaunchIntent(context: Context, launch: NoticeLaunch): Intent =
            Intent(context, PhoneShellActivity::class.java).apply {
                action = launch.action
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (launch.openPath != null) {
                    putExtra(EXTRA_JOURNAL_OPEN, launch.openPath)
                } else if (launch.openRejected) {
                    putExtra(EXTRA_NOTICE_OPEN_REJECTED, true)
                }
                putExtra(EXTRA_NOTICE_SCOPE, launch.scope)
            }

        internal fun buildLaunchIntent(
            context: Context,
            open: String?,
            scope: String = "",
            fallbackId: Int? = null,
        ): Intent = buildLaunchIntent(context, noticeLaunch(scope, open, fallbackId))
    }

    /**
     * Renames the channel for the current language, only if it exists. The channel appears when the
     * first push is posted, so an owner who never turns push on has no "from your journal" category.
     */
    fun renameChannelIfPresent() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = manager.getNotificationChannel(CHANNEL_ID) ?: return
        channel.name = CHANNEL_NAME
        manager.createNotificationChannel(channel)
    }

    fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = manager.getNotificationChannel(CHANNEL_ID)
            ?: NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT)
        channel.name = CHANNEL_NAME
        manager.createNotificationChannel(channel)
    }

    override fun post(id: Int, title: String, body: String, open: String?) {
        val launch = noticeLaunch(scopeNow(), open, fallbackId = id)
        postLaunch(launch, title, body)
    }

    /** Posts a live notice under [tag], with the lane's [mark], while the launch intent still carries [openPath]. */
    fun postTagged(tag: String, title: String, body: String, openPath: String?, mark: String): Boolean {
        val base = noticeLaunch(scopeNow(), openPath)
        val launch = base.copy(
            tag = tag,
            action = noticeActionForTag(tag) ?: base.action,
            notificationId = NOTICE_NOTIFICATION_ID,
        )
        return postLaunch(launch, title, body, mark)
    }

    /** Posts a legacy local test notification on the `journal_push` channel itself. */
    fun postLocalTest(): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        ensureChannel()
        val notificationsEnabled = if (Build.VERSION.SDK_INT >= 24) manager.areNotificationsEnabled() else true
        val importance = if (Build.VERSION.SDK_INT >= 26) {
            manager.getNotificationChannel(CHANNEL_ID)?.importance
        } else {
            null
        }
        if (!noticeChannelAllowsPost(notificationsEnabled, importance)) return false
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
        return try {
            manager.notify(
                LOCAL_TEST_NOTIFICATION_ID,
                builder
                    .setContentTitle(phoneText("android.push.test.notification"))
                    .setContentText(phoneText("android.push.short.heads.up.never.content"))
                    .setSmallIcon(android.R.drawable.stat_notify_sync)
                    .setAutoCancel(true)
                    .build(),
            )
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun postLaunch(launch: NoticeLaunch, title: String, body: String, mark: String? = null): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false

        ensureChannel()

        val notificationsEnabled = if (Build.VERSION.SDK_INT >= 24) manager.areNotificationsEnabled() else true
        val importance = if (Build.VERSION.SDK_INT >= 26) {
            manager.getNotificationChannel(CHANNEL_ID)?.importance
        } else {
            null
        }
        if (!noticeChannelAllowsPost(notificationsEnabled, importance)) {
            PhoneDiagLog.appendRaw("kind=push reason=notifications_off")
            return false
        }

        val launchIntent = buildLaunchIntent(context, launch)
        val pendingIntent = PendingIntent.getActivity(
            context,
            launch.requestCode,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }

        val notification = builder
            .setContentTitle(title)
            .setContentText(body)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .apply { if (mark != null) addExtras(Bundle().apply { putString(EXTRA_NOTICE_MARK, mark) }) }
            .build()

        return try {
            manager.notify(launch.tag, launch.notificationId, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun cancelTagged(tag: String) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        cancelJournalNotice(tag) { postedTag, id -> manager.cancel(postedTag, id) }
    }
}

/** App opt-out and a blocked channel refuse a post. A missing channel does not: the caller creates one. */
internal fun noticeChannelAllowsPost(notificationsEnabled: Boolean, importance: Int?): Boolean =
    notificationsEnabled && importance != NotificationManager.IMPORTANCE_NONE
