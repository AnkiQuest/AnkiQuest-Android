// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Intent
import android.view.View
import androidx.core.view.isVisible
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment

/** Friends with Block on a request and a friend, and the list of blocked players. */
class AnkiquestBlockScreenshotTest : ScreenshotTest() {
    private val identity = HomeAccount("https://anki.example.test", "hill", "screenshot-token")

    override fun applyDeviceConfig() {
        super.applyDeviceConfig()
        if (device == DeviceConfig.PHONE) {
            // Tall enough for every section.
            RuntimeEnvironment.setQualifiers("w360dp-h1800dp-port-mdpi")
        }
    }

    @Before
    fun prepareFriends() {
        mockkObject(AnkiquestSocial, AnkiquestAvatars, AnkiquestCapabilities, HomeAccount.Companion)
        every { HomeAccount.current(any()) } returns identity
        every { AnkiquestCapabilities.features(any()) } returns setOf(AnkiquestSocial.BLOCK)
        coEvery { AnkiquestAvatars.refresh(any()) } returns Unit
        coEvery { AnkiquestSocial.overview(identity) } returns
            AnkiquestSocial.Overview(
                friends = listOf(AnkiquestSocial.Person("cerro", "Cerro")),
                incoming = listOf(AnkiquestSocial.Person("ana", "Ana")),
                outgoing = emptyList(),
                muted = emptyList(),
                groups = emptyList(),
                public = true,
                blocked = listOf(AnkiquestSocial.Person("bobby", "Bobby")),
            )
    }

    @After
    fun clearFriends() {
        unmockkObject(AnkiquestSocial, AnkiquestAvatars, AnkiquestCapabilities, HomeAccount.Companion)
    }

    @Test
    fun friends() {
        val screen = startRegularActivity<AnkiquestFriendsActivity>(Intent(targetContext, AnkiquestFriendsActivity::class.java))
        advanceRobolectricLooperUntil { !screen.findViewById<View>(R.id.aq_feed_loading).isVisible }
        captureScreen("friends_block")
    }
}
