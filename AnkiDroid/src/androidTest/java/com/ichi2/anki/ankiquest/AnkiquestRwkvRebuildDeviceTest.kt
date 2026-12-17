// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Notification
import android.app.NotificationManager
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.preferences.PreferencesActivity
import com.ichi2.anki.testutil.GrantStoragePermission
import com.ichi2.anki.testutil.grantPermissions
import com.ichi2.anki.testutil.notificationPermission
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@RunWith(AndroidJUnit4::class)
class AnkiquestRwkvRebuildDeviceTest {
    @get:Rule
    val permissions = grantPermissions(GrantStoragePermission.storagePermission, notificationPermission)

    @Test
    fun progressStaysAttachedToTheForegroundServiceAfterLeavingTheApp() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            val manager = context.getSystemService<NotificationManager>()!!
            val host = AndroidRwkvRebuildHost(context)

            fun notice() = manager.activeNotifications.firstOrNull { it.id == NotificationId.BACKGROUND_WORK }?.notification

            fun foregroundNotice() = notice()?.takeIf { it.flags and Notification.FLAG_FOREGROUND_SERVICE != 0 }

            suspend fun waitUntil(condition: () -> Boolean) =
                withTimeout(20.seconds) {
                    while (!condition()) delay(100.milliseconds)
                }

            try {
                ActivityScenario.launch<PreferencesActivity>(PreferencesActivity.getIntent(context)).use { activity ->
                    host.apply(RwkvRebuildEffect.Start(0, 1000))
                    waitUntil { foregroundNotice() != null }
                    activity.moveToState(Lifecycle.State.CREATED)
                    host.apply(RwkvRebuildEffect.Update(250, 1000))
                    waitUntil { foregroundNotice()?.extras?.getInt(Notification.EXTRA_PROGRESS) == 25 }
                }
            } finally {
                host.apply(RwkvRebuildEffect.Stop)
            }
            waitUntil { notice() == null }
        }
}
