// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.Manifest
import android.app.NotificationManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [32])
class AnkiquestRwkvRebuildServiceTest : RobolectricTest() {
    private class StartGate(
        context: Context,
    ) : ContextWrapper(context) {
        var allowed = false
        var attempts = 0
            private set
        var running: ServiceController<BackgroundWorkService>? = null
            private set

        override fun startForegroundService(service: Intent): ComponentName? {
            attempts++
            if (!allowed) throw IllegalStateException("Background start refused")
            running = Robolectric.buildService(BackgroundWorkService::class.java, service).create().startCommand(0, attempts)
            return service.component
        }

        override fun stopService(service: Intent): Boolean {
            val current = running ?: return false
            current.destroy()
            running = null
            return true
        }
    }

    private fun progressNotifications(): NotificationManager {
        setupNotificationChannels(targetContext)
        return targetContext.getSystemService<NotificationManager>()!!
    }

    @Test
    fun `a refused service start cannot leave a standalone ongoing notification`() {
        val manager = progressNotifications()
        val context = StartGate(targetContext)
        val host = AndroidRwkvRebuildHost(context)
        host.apply(RwkvRebuildEffect.Start(0, 1000))
        host.apply(RwkvRebuildEffect.Update(100, 1000))
        assertEquals(1, context.attempts)
        assertNull(shadowOf(manager).getNotification(NotificationId.BACKGROUND_WORK))
    }

    @Test
    @Config(sdk = [35])
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.VANILLA_ICE_CREAM)
    fun `progress after Android stops the service at its quota cannot recreate the notification`() {
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val manager = progressNotifications()
        val context = StartGate(targetContext).apply { allowed = true }
        val host = AndroidRwkvRebuildHost(context)
        try {
            assertTrue(host.apply(RwkvRebuildEffect.Start(0, 1000)))
            val service = requireNotNull(context.running).get()
            assertEquals(NotificationId.BACKGROUND_WORK, shadowOf(service).lastForegroundNotificationId)
            service.onTimeout(1, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            assertTrue(shadowOf(service).isStoppedBySelf)
            // Android removes the service's notification when it handles stopSelf.
            service.stopForeground(Service.STOP_FOREGROUND_REMOVE)
            assertNull(shadowOf(manager).getNotification(NotificationId.BACKGROUND_WORK))

            host.apply(RwkvRebuildEffect.Update(250, 1000))
            assertNull(shadowOf(manager).getNotification(NotificationId.BACKGROUND_WORK))
        } finally {
            host.apply(RwkvRebuildEffect.Stop)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `a refused background start waits for the app to return before showing progress`() =
        runTest {
            val appState = MutableStateFlow(Lifecycle.State.CREATED)
            val manager = progressNotifications()
            val context = StartGate(targetContext)
            var reported: RwkvProgress = RwkvProgress.Replaying(0, 1000)
            val engine =
                object : RwkvEngine {
                    override suspend fun prepare(models: RwkvModels): Long = 0

                    override suspend fun progress(): RwkvProgress = reported

                    override suspend fun unload() = Unit
                }
            val watch = async { engine.awaitRunning(AndroidRwkvRebuildHost(context, appState)) }
            try {
                advanceTimeBy(501)
                reported = RwkvProgress.Replaying(100, 1000)
                advanceTimeBy(500)
                assertEquals(1, context.attempts)
                assertNull(shadowOf(manager).getNotification(NotificationId.BACKGROUND_WORK))

                appState.value = Lifecycle.State.STARTED
                advanceTimeBy(1000)
                assertEquals(2, context.attempts, "another refusal does not retry each poll")
                appState.value = Lifecycle.State.CREATED
                advanceTimeBy(500)
                context.allowed = true
                appState.value = Lifecycle.State.STARTED
                advanceTimeBy(500)
                assertEquals(3, context.attempts, "returning to the app retries even before the next review finishes")
                reported = RwkvProgress.Replaying(200, 1000)
                advanceTimeBy(500)
                assertNotNull(shadowOf(manager).getNotification(NotificationId.BACKGROUND_WORK))
                reported = RwkvProgress.Running
                assertEquals(RwkvWatch.RUNNING, watch.await())
                assertNull(shadowOf(manager).getNotification(NotificationId.BACKGROUND_WORK))
            } finally {
                watch.cancelAndJoin()
            }
        }
}
