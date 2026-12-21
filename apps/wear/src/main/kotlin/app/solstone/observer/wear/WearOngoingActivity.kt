// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (c) 2026 sol pbc
package app.solstone.observer.wear

import android.app.Notification
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.wear.ongoing.OngoingActivity
import androidx.wear.ongoing.Status

/** One local ongoing surface. Its tap only opens the face; it never starts audio. */
internal object WearOngoingActivity {
    fun build(context: Context, channelId: String, notificationId: Int, status: String): Notification {
        val openFace = wearOpenFaceIntent(context)
        val notification = NotificationCompat.Builder(context, channelId)
            .setContentTitle(AndroidWatchCopy.from(context).text(WatchMessage.APP_NAME))
            .setContentText(status)
            .setSmallIcon(R.drawable.ic_sun_mono)
            .setContentIntent(openFace)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setLocalOnly(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
        OngoingActivity.Builder(context, notificationId, notification)
            .setStaticIcon(R.drawable.ic_sun_mono)
            .setTouchIntent(openFace)
            .setStatus(Status.Builder().addTemplate(status).build())
            .build()
            .apply(context)
        return notification.build()
    }
}
