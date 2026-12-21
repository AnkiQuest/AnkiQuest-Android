// SPDX-License-Identifier: AGPL-3.0-or-later
// Adapted from kuma3's RwkvRebuildService (Pedrubik2000/kuma3-anki-app, GPL-3.0-or-later):
// https://github.com/Pedrubik2000/kuma3-anki-app/blob/8cbba5989f17e2133209ddbbd5fce571c9b9afd9/anki-common/src/main/kotlin/com/ichi2/anki/RwkvRebuildService.kt

package com.ichi2.anki.ankiquest

import android.annotation.SuppressLint
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ichi2.anki.NotificationChannel
import com.ichi2.anki.R
import com.ichi2.anki.common.permissions.canPostNotifications
import com.ichi2.anki.notifications.NotificationId
import timber.log.Timber

/**
 * Keeps the app running while something long is under way. Without a foreground service Android
 * freezes the app soon after it leaves the screen, and the work stalls; with the screen off the
 * device sleeps, and the work with it. All work shares [BackgroundWorkService] and its one
 * notification, which shows what started last. It does no work itself.
 */
object BackgroundWork {
    /** What can hold the app. */
    enum class Work { RWKV, UPDATE, SYNC, COMPANION }

    /** The notification's lines; no [percent] means the length isn't known. */
    data class Notice(
        val title: String,
        val text: String? = null,
        val percent: Int? = null,
    )

    private enum class ServiceState { STOPPED, STARTING, FOREGROUND }

    private val running = LinkedHashMap<Work, Notice>()
    private var service = ServiceState.STOPPED

    /** Holds the app for [work] while [block] runs. */
    suspend fun <T> hold(
        context: Context,
        work: Work,
        notice: Notice,
        block: suspend () -> T,
    ): T {
        start(context, work, notice)
        try {
            return block()
        } finally {
            stop(context, work)
        }
    }

    /** False when Android doesn't allow it, such as when the app isn't in front; the work runs anyway. */
    @Synchronized
    fun start(
        context: Context,
        work: Work,
        notice: Notice,
    ): Boolean {
        running[work] = notice
        if (service != ServiceState.STOPPED) {
            post(context)
            return true
        }
        service = ServiceState.STARTING
        return try {
            ContextCompat.startForegroundService(context, intent(context))
            true
        } catch (e: IllegalStateException) {
            Timber.w(e, "background work service not started for %s", work)
            service = ServiceState.STOPPED
            running.remove(work)
            false
        }
    }

    /** Shows [notice] for running [work]; false when nothing was posted. */
    @Synchronized
    fun update(
        context: Context,
        work: Work,
        notice: Notice,
    ): Boolean {
        val shown = running[work] ?: return false
        if (shown == notice) {
            return false
        }
        running[work] = notice
        return post(context)
    }

    /**
     * Lets the app go once nothing else holds it. Android crashes an app that stops a service
     * before its `startForeground`, so one still starting stops itself in [onStarted].
     */
    @Synchronized
    fun stop(
        context: Context,
        work: Work,
    ) {
        running.remove(work)
        if (service != ServiceState.FOREGROUND) {
            return
        }
        if (running.isEmpty()) {
            service = ServiceState.STOPPED
            context.stopService(intent(context))
        } else {
            post(context)
        }
    }

    /** The service is in the foreground; false when the work ended before it got there. */
    @Synchronized
    internal fun onStarted(): Boolean {
        service = if (running.isEmpty()) ServiceState.STOPPED else ServiceState.FOREGROUND
        return running.isNotEmpty()
    }

    /** Android refused the foreground; a later [start] tries again. */
    @Synchronized
    internal fun onRefused() {
        service = ServiceState.STOPPED
    }

    /** Android or [stop] ended the service. A newer start is left alone. */
    @Synchronized
    internal fun onStopped() {
        if (service == ServiceState.FOREGROUND) {
            service = ServiceState.STOPPED
        }
    }

    /** Tests share the process, and their services never start. */
    @VisibleForTesting
    @Synchronized
    internal fun reset() {
        running.clear()
        service = ServiceState.STOPPED
    }

    @SuppressLint("MissingPermission") // canPostNotifications covers it.
    private fun post(context: Context): Boolean {
        // Posting without the service would leave an ongoing notification nothing removes.
        if (service != ServiceState.FOREGROUND || !canPostNotifications(context)) {
            return false
        }
        NotificationManagerCompat.from(context).notify(NotificationId.BACKGROUND_WORK, notification(context))
        return true
    }

    /** Silent, on the low-importance sync channel. */
    @Synchronized
    internal fun notification(context: Context): Notification {
        val notice = running.values.lastOrNull() ?: Notice(context.getString(R.string.app_name))
        return NotificationCompat
            .Builder(context, NotificationChannel.SYNC.id)
            .setSmallIcon(R.drawable.ic_star_notify)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentTitle(notice.title)
            .setContentText(notice.text)
            .setProgress(100, notice.percent ?: 0, notice.percent == null)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun intent(context: Context) = Intent(context, BackgroundWorkService::class.java)
}

/** The foreground service behind [BackgroundWork], which starts and stops it. */
class BackgroundWorkService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
        try {
            ServiceCompat.startForeground(this, NotificationId.BACKGROUND_WORK, BackgroundWork.notification(this), type)
        } catch (e: IllegalStateException) {
            // Android 15 refuses once the day's dataSync time is used up.
            Timber.w(e, "background work service refused")
            BackgroundWork.onRefused()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!BackgroundWork.onStarted()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        // One bounded lock covers the service's whole run.
        if (wakeLock == null) {
            wakeLock =
                getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)
                    .apply { acquire(MAX_WORK_MS) }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        BackgroundWork.onStopped()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        super.onDestroy()
    }

    /** Android 15's daily dataSync limit: the work goes on, frozen while the app is off screen. */
    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        BackgroundWork.onStopped()
        stopSelf()
    }

    private companion object {
        const val WAKE_LOCK_TAG = "AnkiQuest:background-work"

        /** Past any RWKV replay (3.5M reviews took under an hour) and a 100 MB download at 0.5 Mbit/s. */
        const val MAX_WORK_MS = 60 * 60 * 1000L
    }
}
