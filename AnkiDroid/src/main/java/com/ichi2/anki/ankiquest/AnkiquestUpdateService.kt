// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ichi2.anki.NotificationChannel
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.notifications.NotificationId
import timber.log.Timber

/**
 * Keeps the app running while [AnkiquestUpdater] downloads an update. Without a foreground
 * service Android freezes the app soon after it leaves the screen, and the download stalls until
 * it times out; with the screen off the device sleeps, and the download with it, so it also holds
 * a bounded wake lock. It does no work itself: the updater starts it when the player taps Update,
 * posts its progress and stops it when the download ends. Only self-updating builds declare it.
 */
class AnkiquestUpdateService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val name = intent?.getStringExtra(EXTRA_NAME).orEmpty()
        val percent = intent?.getIntExtra(EXTRA_PERCENT, 0) ?: 0
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NotificationId.ANKIQUEST_UPDATE, progress(this, name, percent), type)
        UpdateNotification.setForeground(true)

        // Later starts only post progress; one lock covers the whole download.
        if (wakeLock == null) {
            wakeLock =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { acquire(MAX_DOWNLOAD_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        UpdateNotification.setForeground(false)
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    /** Android 15's daily dataSync limit: the download goes on, frozen while the app is off screen. */
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        UpdateNotification.setForeground(false)
        stopSelf()
    }

    companion object {
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PERCENT = "percent"
        private const val PERCENT = 100
        private const val WAKE_LOCK_TAG = "AnkiQuest:update-download"

        /** The wake lock's limit: a 100 MB APK at 0.5 Mbit/s takes under 30 minutes. */
        private const val MAX_DOWNLOAD_MS = 30 * 60 * 1000L

        /** False when Android doesn't allow it; the download runs anyway, while the app stays in front. */
        fun start(
            context: Context,
            name: String,
        ): Boolean {
            val intent = Intent(context, AnkiquestUpdateService::class.java).putExtra(EXTRA_NAME, name)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: IllegalStateException) {
                Timber.w(e, "ankiquest update service not started")
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AnkiquestUpdateService::class.java))
        }

        /** Posts [percent] on the running service's notification. */
        fun update(
            context: Context,
            name: String,
            percent: Int,
        ) {
            if (canNotify(context)) {
                UpdateNotification.update(context, progress(context, name, percent))
            }
        }

        /** "<release> available", "Downloading… 42%". Silent, on the low-importance sync channel. */
        private fun progress(
            context: Context,
            name: String,
            percent: Int,
        ): Notification =
            NotificationCompat
                .Builder(context, NotificationChannel.SYNC.id)
                .setSmallIcon(com.ichi2.anki.R.drawable.ic_star_notify)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentTitle(context.getString(R.string.ankiquest_update_title, name))
                .setContentText(context.getString(R.string.ankiquest_update_downloading, percent))
                .setProgress(PERCENT, percent, false)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .build()

        /**
         * Tells the player how a download that ended while the app was off screen went. Tapping
         * it runs [action]: the installer, or the release page.
         */
        @SuppressLint("MissingPermission") // canNotify checks it.
        fun tell(
            context: Context,
            title: String,
            text: String,
            action: Intent,
        ) {
            if (!canNotify(context)) {
                return
            }
            val tap = PendingIntent.getActivity(context, 0, action, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            val notification =
                NotificationCompat
                    .Builder(context, NotificationChannel.GENERAL.id)
                    .setSmallIcon(com.ichi2.anki.R.drawable.ic_star_notify)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build()
            NotificationManagerCompat.from(context).notify(NotificationId.ANKIQUEST_UPDATE_DONE, notification)
        }

        /** Removes the note once the installer opened from the app. */
        fun clear(context: Context) {
            NotificationManagerCompat.from(context).cancel(NotificationId.ANKIQUEST_UPDATE_DONE)
        }

        /** As the app's other notifications: Android 13+ needs the permission, and notifications must be on. */
        private fun canNotify(context: Context): Boolean {
            val permission =
                Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                    ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            return permission && NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
    }
}

/** Serializes progress posts with the service callbacks, including Android ending the service at its quota. */
private object UpdateNotification {
    private var foreground = false

    @Synchronized
    fun setForeground(active: Boolean) {
        foreground = active
    }

    @Synchronized
    @SuppressLint("MissingPermission") // AnkiquestUpdateService.update checks it.
    fun update(
        context: Context,
        notification: Notification,
    ) {
        if (!foreground) return
        NotificationManagerCompat.from(context).notify(NotificationId.ANKIQUEST_UPDATE, notification)
    }
}
