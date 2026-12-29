// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.testutils

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.EmptyApplicationCategory
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class, sdk = [33, 36])
@Category(EmptyApplicationCategory::class)
class ShadowPromptQueuedWorkTest {
    @SuppressLint("PrivateApi") // tests only: Robolectric ships this class
    private val queuedWork = Class.forName("android.app.QueuedWork")

    @Test
    fun `a write finishes while its thread is blocked and another waits for it`() {
        val waiting = CountDownLatch(1)
        val queued = CountDownLatch(1)
        val finished = CountDownLatch(1)

        // Hold another thread's wait open until this thread has queued its write.
        addFinisher {
            waiting.countDown()
            queued.await(TIMEOUT_S, TimeUnit.SECONDS)
        }
        thread {
            waitToFinish()
            finished.countDown()
        }
        assertTrue(waiting.await(TIMEOUT_S, TimeUnit.SECONDS))

        // The end of any thread's wait allows delays again, though the other thread still waits.
        waitToFinish()

        // Listeners run inside apply(), after the write is queued: block there until the other thread is done.
        var done = false
        val listener =
            OnSharedPreferenceChangeListener { _, _ ->
                queued.countDown()
                done = finished.await(TIMEOUT_S, TimeUnit.SECONDS)
            }
        val prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("queued", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        prefs.edit { putInt("value", 1) }

        assertTrue(done, "the queued write did not finish")
    }

    private fun waitToFinish() {
        ReflectionHelpers.callStaticMethod<Unit>(queuedWork, "waitToFinish")
    }

    private fun addFinisher(finisher: Runnable) {
        ReflectionHelpers.callStaticMethod<Unit>(
            queuedWork,
            "addFinisher",
            ClassParameter.from(Runnable::class.java, finisher),
        )
    }

    companion object {
        private const val TIMEOUT_S = 10L
    }
}
