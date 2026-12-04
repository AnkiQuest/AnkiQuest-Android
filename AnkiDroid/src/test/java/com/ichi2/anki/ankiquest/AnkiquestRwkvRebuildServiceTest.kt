// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.core.content.getSystemService
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.notifications.NotificationId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@RunWith(AndroidJUnit4::class)
@Config(sdk = [32])
class AnkiquestRwkvRebuildServiceTest : RobolectricTest() {
    private class StartGate(
        context: Context,
    ) : ContextWrapper(context) {
        var allowed = false
        var attempts = 0
            private set

        override fun startForegroundService(service: Intent): ComponentName? {
            attempts++
            if (!allowed) throw IllegalStateException("Background start refused")
            return service.component
        }
    }

    private fun progressNotifications(): NotificationManager =
        targetContext.getSystemService<NotificationManager>()!!.apply {
            createNotificationChannel(
                NotificationChannel(
                    com.ichi2.anki.NotificationChannel.SYNC.id,
                    "Replay",
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }

    @Test
    fun `a refused service start cannot leave a standalone ongoing notification`() {
        val manager = progressNotifications()
        val context = StartGate(targetContext)
        val host = AndroidRwkvRebuildHost(context)
        host.apply(RwkvRebuildEffect.Start(0, 1000))
        host.apply(RwkvRebuildEffect.Update(100, 1000))
        assertEquals(1, context.attempts)
        assertNull(shadowOf(manager).getNotification(NotificationId.RWKV_REBUILD))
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
                assertNull(shadowOf(manager).getNotification(NotificationId.RWKV_REBUILD))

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
                assertNotNull(shadowOf(manager).getNotification(NotificationId.RWKV_REBUILD))
                reported = RwkvProgress.Running
                assertEquals(RwkvWatch.RUNNING, watch.await())
                assertNull(shadowOf(manager).getNotification(NotificationId.RWKV_REBUILD))
            } finally {
                watch.cancelAndJoin()
            }
        }
}
