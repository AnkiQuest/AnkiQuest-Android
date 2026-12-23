// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.testutils

import android.annotation.SuppressLint
import android.os.Build
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Queues preference writes without Android's 100 ms delay, which never ends on Robolectric's paused
 * clock. Robolectric's `apply()` waits for the writes of every thread, so a delayed write can block
 * a thread that holds a lock the writing thread needs.
 *
 * Every test uses this through `robolectric.properties`.
 */
@Implements(className = "android.app.QueuedWork", isInAndroidSdk = false, minSdk = Build.VERSION_CODES.O)
class ShadowPromptQueuedWork {
    companion object {
        @SuppressLint("PrivateApi") // tests only: Robolectric ships this class, and nothing public sets the delay
        @Suppress("UNCHECKED_CAST")
        private val queuedWork = Class.forName("android.app.QueuedWork") as Class<Any>

        @JvmStatic
        @Implementation
        @Suppress("UNUSED_PARAMETER")
        fun queue(
            work: Runnable,
            shouldDelay: Boolean,
        ) {
            Shadow.directlyOn<Any?, Any>(
                queuedWork,
                "queue",
                ClassParameter.from(Runnable::class.java, work),
                ClassParameter.from(Boolean::class.javaPrimitiveType, false),
            )
        }
    }
}
