// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.widget.LinearLayout
import androidx.core.content.getSystemService
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.material.button.MaterialButton
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.App
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Asset
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Installed
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.Nightly
import com.ichi2.anki.ankiquest.AnkiquestEcosystem.State
import com.ichi2.anki.notifications.NotificationId
import com.ichi2.anki.setupNotificationChannels
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The page keeps every row usable when a check fails, and offers what its state says. */
@RunWith(AndroidJUnit4::class)
class AnkiquestEcosystemActivityTest : RobolectricTest() {
    @After
    fun cleanup() {
        unmockkObject(AnkiquestEcosystemInstalls, AnkiquestUpdater)
    }

    @Test
    fun `a failed check leaves the app's row usable`() {
        mockkObject(AnkiquestEcosystemInstalls)
        every { AnkiquestEcosystemInstalls.installed(any(), any()) } returns null
        every { AnkiquestEcosystemInstalls.cachedNightly(any()) } returns null
        coEvery { AnkiquestEcosystemInstalls.state(any(), any(), any()) } throws IOException("offline")
        mockkObject(AnkiquestUpdater)
        every { AnkiquestUpdater.source() } returns AnkiquestUpdater.Source.GITHUB

        val activity = startRegularActivity<AnkiquestEcosystemActivity>(AnkiquestEcosystemActivity.intent(targetContext))
        advanceRobolectricLooper()

        val list = activity.findViewById<LinearLayout>(R.id.aq_ecosystem_list)
        assertEquals(1 + AnkiquestEcosystem.apps().size, list.childCount, "the intro card and one row per app")
        for (index in 1 until list.childCount) {
            val row = list.getChildAt(index)
            val action = row.findViewById<MaterialButton>(R.id.aq_ecosystem_item_action)
            assertTrue(action.isVisible, "a row without an answer still offers its install")
            assertEquals(activity.getString(R.string.ankiquest_ecosystem_install), action.text.toString())
        }
    }

    @Test
    fun `every visible button says what it does`() {
        mockkObject(AnkiquestEcosystemInstalls)
        every { AnkiquestEcosystemInstalls.installed(any(), any()) } returns null
        every { AnkiquestEcosystemInstalls.cachedNightly(any()) } returns null
        val installed = Installed("1.2", 1_767_225_200_000, "c3".padEnd(64, '0'))
        coEvery { AnkiquestEcosystemInstalls.state(any(), any(), any()) } answers {
            if (secondArg<App>().id == "hoshi") State.UpdateAvailable(nightly(), installed) else State.NotInstalled(null)
        }
        every { AnkiquestEcosystemInstalls.openIntent(any(), any()) } answers {
            if (secondArg<App>().id == "hoshi") Intent() else null
        }
        mockkObject(AnkiquestUpdater)
        every { AnkiquestUpdater.source() } returns AnkiquestUpdater.Source.GITHUB

        val activity = startRegularActivity<AnkiquestEcosystemActivity>(AnkiquestEcosystemActivity.intent(targetContext))
        advanceRobolectricLooper()

        val list = activity.findViewById<LinearLayout>(R.id.aq_ecosystem_list)
        for (index in 1 until list.childCount) {
            for (id in listOf(R.id.aq_ecosystem_item_action, R.id.aq_ecosystem_item_open)) {
                val button = list.getChildAt(index).findViewById<MaterialButton>(id)
                if (button.isVisible) {
                    assertTrue(button.text.isNotBlank(), "a visible button says what it does")
                }
            }
        }

        // The updated row offers Update and Open, both with their words.
        val updated = list.getChildAt(1)
        val action = updated.findViewById<MaterialButton>(R.id.aq_ecosystem_item_action)
        val open = updated.findViewById<MaterialButton>(R.id.aq_ecosystem_item_open)
        assertEquals(activity.getString(R.string.ankiquest_ecosystem_update), action.text.toString())
        assertEquals(activity.getString(R.string.ankiquest_ecosystem_open), open.text.toString())
    }

    @Test
    fun `a nightly whose build time does not parse still shows`() {
        mockkObject(AnkiquestEcosystemInstalls)
        every { AnkiquestEcosystemInstalls.installed(any(), any()) } returns null
        every { AnkiquestEcosystemInstalls.cachedNightly(any()) } returns null
        coEvery { AnkiquestEcosystemInstalls.state(any(), any(), any()) } answers {
            State.NotInstalled(
                Nightly(
                    assets =
                        listOf(
                            Asset("AnkiQuest-Hoshi-nightly-arm64-v8a.apk", "a", 1, null),
                            Asset("AnkiQuest-Hoshi-nightly-universal.apk", "u", 1, null),
                        ),
                    builtAt = "built one evening",
                ),
            )
        }
        every { AnkiquestEcosystemInstalls.openIntent(any(), any()) } returns null
        mockkObject(AnkiquestUpdater)
        every { AnkiquestUpdater.source() } returns AnkiquestUpdater.Source.GITHUB

        val activity = startRegularActivity<AnkiquestEcosystemActivity>(AnkiquestEcosystemActivity.intent(targetContext))
        advanceRobolectricLooper()

        val list = activity.findViewById<LinearLayout>(R.id.aq_ecosystem_list)
        val nightly = list.getChildAt(1).findViewById<android.widget.TextView>(R.id.aq_ecosystem_item_nightly)
        assertEquals(
            activity.getString(R.string.ankiquest_ecosystem_nightly_undated, "0 MB"),
            nightly.text.toString(),
            "the nightly still offers its size, without a date",
        )
    }

    @Test
    fun `a failed download is told after its page closed`() {
        mockkObject(AnkiquestEcosystemInstalls)
        coEvery { AnkiquestEcosystemInstalls.state(any(), any(), any()) } returns State.NotInstalled(null)
        val answer = CompletableDeferred<Nightly?>()
        coEvery { AnkiquestEcosystemInstalls.nightly(any(), any(), any()) } coAnswers { answer.await() }
        setupNotificationChannels(targetContext)
        val activity = startRegularActivity<AnkiquestEcosystemActivity>(AnkiquestEcosystemActivity.intent(targetContext))
        val hoshi = AnkiquestEcosystem.apps().first { it.id == "hoshi" }
        val lifecycle = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycle.handleLifecycleEvent(Lifecycle.Event.ON_STOP)

        AnkiquestEcosystemInstalls.install(activity, hoshi)
        activity.finish()
        answer.complete(null)

        val manager = shadowOf(targetContext.getSystemService<NotificationManager>())
        val until = System.nanoTime() + 10_000_000_000
        while (manager.getNotification(NotificationId.ANKIQUEST_UPDATE_DONE) == null && System.nanoTime() < until) {
            advanceRobolectricLooper()
            Thread.sleep(20)
        }
        val told = manager.getNotification(NotificationId.ANKIQUEST_UPDATE_DONE)
        assertEquals(
            targetContext.getString(R.string.ankiquest_ecosystem_failed, AnkiquestEcosystem.displayName(hoshi)),
            told?.extras?.getString(Notification.EXTRA_TEXT),
        )
    }

    private fun nightly() = Nightly(assets = listOf(Asset("a", "u", 1, null)), builtAt = null)
}
