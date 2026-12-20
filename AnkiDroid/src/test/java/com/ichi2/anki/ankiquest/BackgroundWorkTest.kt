// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Notification
import android.app.NotificationManager
import android.content.pm.PackageManager
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.BackgroundWork.Notice
import com.ichi2.anki.ankiquest.BackgroundWork.Work
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Manifest.permission.POST_NOTIFICATIONS is API 33; this test runs on SDK 34, but lint checks against minSdk 24. */
private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"

// Off screen, Android freezes an app without a foreground service, and a locked device sleeps
// without a wake lock: either stalls a download or sync until it fails.
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class BackgroundWorkTest : RobolectricTest() {
    private val application get() = shadowOf(RuntimeEnvironment.getApplication())

    /** Robolectric only records a service start; this delivers it. */
    private fun deliverStart(): ServiceController<BackgroundWorkService> {
        val intent = assertNotNull(application.nextStartedService)
        return Robolectric.buildService(BackgroundWorkService::class.java, intent).create().startCommand(0, 1)
    }

    private fun notifications(): NotificationManager {
        application.grantPermissions(POST_NOTIFICATIONS_PERMISSION)
        setupNotificationChannels(targetContext)
        return targetContext.getSystemService<NotificationManager>()!!
    }

    private fun NotificationManager.shown(): Notification? = shadowOf(this).getNotification(NotificationId.BACKGROUND_WORK)

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()

    @Test
    fun `every build declares the service`() {
        val info = targetContext.packageManager.getPackageInfo(targetContext.packageName, PackageManager.GET_SERVICES)
        assertTrue(info.services.orEmpty().any { it.name == BackgroundWorkService::class.java.name })
    }

    @Test
    fun `running work keeps the app in the foreground and the device awake`() {
        assertTrue(BackgroundWork.start(targetContext, Work.UPDATE, Notice("quest-27")))
        val controller = deliverStart()

        assertEquals(NotificationId.BACKGROUND_WORK, shadowOf(controller.get()).lastForegroundNotificationId)
        val lock = assertNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue(lock.isHeld)

        BackgroundWork.stop(targetContext, Work.UPDATE)
        assertNotNull(application.nextStoppedService)
        controller.destroy()
        assertFalse(lock.isHeld)
    }

    @Test
    fun `progress is posted on the service's notification while it runs`() {
        val manager = notifications()
        BackgroundWork.start(targetContext, Work.UPDATE, Notice("quest-27"))
        val controller = deliverStart()

        BackgroundWork.update(targetContext, Work.UPDATE, Notice("quest-27", "Downloading", percent = 42))
        val shown = assertNotNull(manager.shown())
        assertEquals(42, shown.extras.getInt("android.progress"))
        assertEquals("quest-27", shown.title())
        assertEquals("Downloading", shown.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString())

        // Once the service ends, a late progress post cannot leave an ongoing notification behind.
        controller.destroy()
        manager.cancel(NotificationId.BACKGROUND_WORK)
        BackgroundWork.update(targetContext, Work.UPDATE, Notice("quest-27", percent = 43))
        assertNull(manager.shown())
    }

    // Android crashes an app that stops a service before it called startForeground.
    @Test
    fun `work that ends before the service started leaves the service to stop itself`() {
        BackgroundWork.start(targetContext, Work.SYNC, Notice("Syncing"))
        BackgroundWork.stop(targetContext, Work.SYNC)
        assertNull(application.nextStoppedService)

        val service = deliverStart().get()
        assertEquals(NotificationId.BACKGROUND_WORK, shadowOf(service).lastForegroundNotificationId)
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test
    fun `the service runs until the last work ends`() {
        val manager = notifications()
        BackgroundWork.start(targetContext, Work.UPDATE, Notice("quest-27"))
        deliverStart()
        BackgroundWork.start(targetContext, Work.SYNC, Notice("Syncing"))
        assertNull(application.nextStartedService, "the running service is shared")
        assertEquals("Syncing", manager.shown()?.title())

        BackgroundWork.stop(targetContext, Work.SYNC)
        assertNull(application.nextStoppedService)
        assertEquals("quest-27", manager.shown()?.title())

        BackgroundWork.stop(targetContext, Work.UPDATE)
        assertNotNull(application.nextStoppedService)
    }
}
