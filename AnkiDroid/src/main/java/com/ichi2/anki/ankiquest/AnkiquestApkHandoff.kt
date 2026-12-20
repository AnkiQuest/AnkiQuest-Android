// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.NotificationChannel
import com.ichi2.anki.R
import com.ichi2.anki.common.permissions.canPostNotifications
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.workarounds.AppLoadedFromBackupWorkaround.showedActivityFailedScreen
import timber.log.Timber

/**
 * A finished APK and Android's installer. Android blocks activities started from the
 * background, so a download that ends while no screen of the app is in front is kept and
 * told by a notification, and its installer opens when the app comes back; a failure off
 * screen is told too. The app's own updater and the companion apps share this.
 */
internal object AnkiquestApkHandoff {
    /** Whether any of the app's screens is in front: Android opens the installer only then. */
    fun inFront(): Boolean =
        ProcessLifecycleOwner
            .get()
            .lifecycle
            .currentState
            .isAtLeast(Lifecycle.State.STARTED)

    /** Opens Android's installer on [apk] now, from [host] when one is given. */
    fun open(
        host: Activity?,
        app: Context,
        apk: ApkDownload,
    ) {
        (host ?: app).startActivity(apk.installIntent(app))
    }

    /**
     * Keeps [apk] for the app's return and tells the player with a notification that opens
     * the installer meanwhile. [taken] runs when the APK is handed over.
     */
    fun keep(
        app: Context,
        apk: ApkDownload,
        title: String,
        text: String,
        taken: () -> Unit = {},
    ) {
        watchReturn()
        kept = Kept(apk, taken)
        tell(app, title, text, apk.installIntent(app))
    }

    /** Tells the player [text] while the app is off screen; tapping it runs [action]. */
    fun tellAway(
        app: Context,
        title: String,
        text: String,
        action: Intent,
    ) {
        if (inFront()) {
            return
        }
        tell(app, title, text, action)
    }

    /** The APK kept for the app's return, with what runs once it is handed over. */
    private class Kept(
        val apk: ApkDownload,
        val taken: () -> Unit,
    )

    private var kept: Kept? = null
    private var watching = false

    /** Tests share the process, and their lifecycles are not the app's. */
    internal fun reset() {
        kept = null
        watching = false
    }

    /** Opens a kept APK once any screen of the app is back. */
    private fun watchReturn() {
        if (watching) {
            return
        }
        watching = true
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            LifecycleEventObserver { _, event ->
                if (event != Lifecycle.Event.ON_START) return@LifecycleEventObserver
                returned()
            },
        )
    }

    @Synchronized
    private fun returned() {
        val waiting = kept ?: return
        kept = null
        val app = AnkiDroidApp.instance
        NotificationManagerCompat.from(app).cancel(NotificationId.ANKIQUEST_UPDATE_DONE)
        if (waiting.apk.file.exists()) {
            app.startActivity(waiting.apk.installIntent(app))
        }
        waiting.taken()
    }

    /** Rebuilds the installer or browser action after an explicit notification tap. */
    @Synchronized
    internal fun tapped(
        host: Activity,
        data: Uri?,
        type: String?,
    ) {
        val action =
            when {
                data == null && type == null -> host.packageManager.getLaunchIntentForPackage(host.packageName) ?: return
                data == null -> return
                data.scheme == "https" && type == null -> Intent(Intent.ACTION_VIEW, data)
                data.scheme == "content" && data.authority == AnkiquestGallery.authority(host) && type == APK_MIME ->
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(data, type)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                else -> return
            }
        try {
            host.startActivity(action)
            // A tap on the kept download is its handoff. Don't open it again on return.
            val waiting = kept
            if (waiting != null && data != null && waiting.apk.installIntent(host).data == data) {
                kept = null
                waiting.taken()
            }
        } catch (e: ActivityNotFoundException) {
            Timber.w(e, "No activity for the download notification")
        }
    }

    @SuppressLint("MissingPermission") // canPostNotifications covers it.
    private fun tell(
        context: Context,
        title: String,
        text: String,
        action: Intent,
    ) {
        if (!canPostNotifications(context)) {
            return
        }
        // Only our non-exported activity can receive the notification's intent.
        val target =
            Intent(context, AnkiquestApkHandoffActivity::class.java)
                .setDataAndType(action.data, action.type)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val tap = PendingIntent.getActivity(context, 0, target, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification =
            NotificationCompat
                .Builder(context, NotificationChannel.GENERAL.id)
                .setSmallIcon(R.drawable.ic_star_notify)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
        NotificationManagerCompat.from(context).notify(NotificationId.ANKIQUEST_UPDATE_DONE, notification)
    }
}

/** The notification has an explicit, private target; it never grants an external app a PendingIntent. */
class AnkiquestApkHandoffActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // This plain Activity has already called super; the shared backup workaround
        // must not invoke it a second time. No installer/browser dispatch during restore.
        if (showedActivityFailedScreen(savedInstanceState) {}) {
            return
        }
        AnkiquestApkHandoff.tapped(this, intent.data, intent.type)
        finish()
    }
}
