// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from kuma3's RwkvRebuildService and RwkvOffline (Pedrubik2000/kuma3-anki-app, GPL-3.0-or-later):
// https://github.com/Pedrubik2000/kuma3-anki-app/blob/8cbba5989f17e2133209ddbbd5fce571c9b9afd9/anki-common/src/main/kotlin/com/ichi2/anki/RwkvRebuildService.kt

package com.ichi2.anki.ankiquest

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.ichi2.anki.NotificationChannel
import com.ichi2.anki.R
import com.ichi2.anki.notifications.NotificationId
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber
import java.text.NumberFormat

/**
 * Keeps the app running while the backend replays the review history for RWKV. Without a
 * foreground service Android freezes the app soon after it leaves the screen, and the replay stops
 * until the player comes back; with the screen off the device sleeps, and the replay with it. Its
 * progress notification shows how far the replay is. It does no work itself: [AnkiquestRwkv]'s watch
 * starts, updates and stops it through [AndroidRwkvRebuildHost]. kuma3 found both problems and wrote
 * the service this one follows.
 */
class RwkvRebuildService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val done = intent?.getLongExtra(EXTRA_DONE, 0) ?: 0
        val total = intent?.getLongExtra(EXTRA_TOTAL, 0) ?: 0
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        ServiceCompat.startForeground(this, NotificationId.RWKV_REBUILD, notification(this, done, total), type)
        RebuildNotification.setForeground(true)

        // The wake lock stays bounded even while the backend reports progress.
        if (wakeLock == null) {
            wakeLock =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { acquire(MAX_REBUILD_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        RebuildNotification.setForeground(false)
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    /** Android 15's daily dataSync limit: the replay goes on, frozen while the app is off screen. */
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        RebuildNotification.setForeground(false)
        stopSelf()
    }

    companion object {
        private const val EXTRA_DONE = "done"
        private const val EXTRA_TOTAL = "total"
        private const val WAKE_LOCK_TAG = "AnkiQuest:rwkv-rebuild"

        /** The wake lock's limit, past any replay (3.5M reviews took under an hour for kuma3). */
        private const val MAX_REBUILD_MS = 60 * 60 * 1000L
        private const val PERCENT = 100

        /** False when Android doesn't allow it, such as when the app isn't in front; the replay runs anyway. */
        fun start(
            context: Context,
            done: Long,
            total: Long,
        ): Boolean {
            val intent =
                Intent(context, RwkvRebuildService::class.java)
                    .putExtra(EXTRA_DONE, done)
                    .putExtra(EXTRA_TOTAL, total)
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: IllegalStateException) {
                Timber.w(e, "RWKV: rebuild service not started")
                false
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, RwkvRebuildService::class.java))
        }

        fun percent(
            done: Long,
            total: Long,
        ): Int = if (total > 0) (done * PERCENT / total).toInt() else 0

        /** "Preparing RWKV: 42%", with how many reviews of how many are replayed. Silent, on the low-importance sync channel. */
        fun notification(
            context: Context,
            done: Long,
            total: Long,
        ): Notification {
            val percent = percent(done, total)
            val numbers = NumberFormat.getIntegerInstance()
            return NotificationCompat
                .Builder(context, NotificationChannel.SYNC.id)
                .setSmallIcon(R.drawable.ic_star_notify)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setContentTitle(context.getString(R.string.ankiquest_rwkv_rebuild_title, percent))
                .setContentText(context.getString(R.string.ankiquest_rwkv_rebuild_text, numbers.format(done), numbers.format(total)))
                .setProgress(PERCENT, percent, total == 0L)
                .setOngoing(true)
                .setSilent(true)
                .setOnlyAlertOnce(true)
                .build()
        }
    }
}

/** Serializes progress posts with the service callbacks, including Android ending the service at its quota. */
private object RebuildNotification {
    private var foreground = false

    @Synchronized
    fun setForeground(active: Boolean) {
        foreground = active
    }

    @Synchronized
    @SuppressLint("MissingPermission") // AndroidRwkvRebuildHost checks canNotify before sending an update.
    fun update(
        context: Context,
        done: Long,
        total: Long,
    ): Boolean {
        if (!foreground) return false
        NotificationManagerCompat.from(context).notify(NotificationId.RWKV_REBUILD, RwkvRebuildService.notification(context, done, total))
        return true
    }
}

/** Runs [RwkvRebuildService] for the watch, and shows the progress where the app may post notifications. */
internal class AndroidRwkvRebuildHost(
    private val context: Context,
    private val appState: StateFlow<Lifecycle.State> = ProcessLifecycleOwner.get().lifecycle.currentStateFlow,
) : RwkvRebuildHost {
    private val manager = NotificationManagerCompat.from(context)

    /** The percentage shown: the notification changes once per percent, far below Android's rate limit. */
    private var shown = -1

    /** After a refusal, retry once when the app becomes visible. The first attempt may use a background exemption. */
    private var visibleAtLastDeniedPoll: Boolean? = null

    private fun start(effect: RwkvRebuildEffect.Start): Boolean {
        val visible = appState.value.isAtLeast(Lifecycle.State.STARTED)
        val previouslyVisible = visibleAtLastDeniedPoll
        if (previouslyVisible != null) {
            visibleAtLastDeniedPoll = visible
            if (previouslyVisible || !visible) return false
        }
        if (!RwkvRebuildService.start(context, effect.done, effect.total)) {
            visibleAtLastDeniedPoll = visible
            return false
        }
        visibleAtLastDeniedPoll = null
        shown = RwkvRebuildService.percent(effect.done, effect.total)
        return true
    }

    override fun apply(effect: RwkvRebuildEffect): Boolean {
        when (effect) {
            is RwkvRebuildEffect.Start -> return start(effect)
            is RwkvRebuildEffect.Update -> {
                val percent = RwkvRebuildService.percent(effect.done, effect.total)
                if (shown >= 0 && percent != shown && canNotify() && RebuildNotification.update(context, effect.done, effect.total)) {
                    shown = percent
                }
            }
            RwkvRebuildEffect.Stop -> {
                shown = -1
                visibleAtLastDeniedPoll = null
                RwkvRebuildService.stop(context)
                manager.cancel(NotificationId.RWKV_REBUILD)
            }
            RwkvRebuildEffect.None -> Unit
        }
        return true
    }

    /** As the app's other notifications: Android 13+ needs the permission, and notifications must be on. */
    private fun canNotify(): Boolean {
        val permission =
            Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        return permission && manager.areNotificationsEnabled()
    }
}
