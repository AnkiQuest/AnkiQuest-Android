// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPowerManager
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Manifest.permission.POST_NOTIFICATIONS is API 33; this test runs on SDK 34, but lint checks against minSdk 24. */
private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"

// Off screen, Android freezes an app without a foreground service, and a locked device sleeps
// without a wake lock: either stalls the update download until it fails.
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class AnkiquestUpdateServiceTest : RobolectricTest() {
    @Test
    fun `a running download keeps the app in the foreground and the device awake`() {
        val service =
            Robolectric
                .buildService(AnkiquestUpdateService::class.java, Intent().putExtra("name", "quest-27"))
                .create()
                .startCommand(0, 1)
                .get()

        assertEquals(NotificationId.ANKIQUEST_UPDATE, shadowOf(service).lastForegroundNotificationId)
        val lock = assertNotNull(ShadowPowerManager.getLatestWakeLock())
        assertTrue(lock.isHeld)

        service.onDestroy()
        assertFalse(lock.isHeld)
    }

    @Test
    fun `progress is posted on the service's notification while it runs`() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(POST_NOTIFICATIONS_PERMISSION)
        setupNotificationChannels(targetContext)
        val manager = targetContext.getSystemService<NotificationManager>()!!
        val controller =
            Robolectric
                .buildService(AnkiquestUpdateService::class.java, Intent().putExtra("name", "quest-27"))
                .create()
                .startCommand(0, 1)

        AnkiquestUpdateService.update(targetContext, "quest-27", 42)
        val shown = assertNotNull(shadowOf(manager).getNotification(NotificationId.ANKIQUEST_UPDATE))
        assertEquals(42, shown.extras.getInt("android.progress"))
        assertEquals(
            targetContext.getString(R.string.ankiquest_update_title, "quest-27"),
            shown.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(),
        )
        assertEquals(
            targetContext.getString(R.string.ankiquest_update_downloading, 42),
            shown.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
        )

        // Once the service ends, a late progress post cannot leave an ongoing notification behind.
        controller.destroy()
        manager.cancel(NotificationId.ANKIQUEST_UPDATE)
        AnkiquestUpdateService.update(targetContext, "quest-27", 43)
        assertEquals(null, shadowOf(manager).getNotification(NotificationId.ANKIQUEST_UPDATE))
    }
}
