// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.preferences

import android.os.Looper
import android.widget.EditText
import androidx.core.content.edit
import androidx.preference.Preference
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.ScreenshotTest
import io.mockk.coEvery
import io.mockk.justRun
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.ankiquest.AnkiquestAccountSettings
import org.ankiquest.AnkiquestPoll
import org.ankiquest.AnkiquestPreferences
import org.ankiquest.AnkiquestProviderSignIn
import org.ankiquest.HomeAccount
import org.ankiquest.ui.R
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import com.ichi2.anki.R as AnkiDroidR

class AnkiquestLoginScreenshotTest : ScreenshotTest() {
    override fun applyDeviceConfig() {
        super.applyDeviceConfig()
        if (device == DeviceConfig.PHONE) RuntimeEnvironment.setQualifiers("w320dp-h640dp-port-mdpi")
    }

    @Before
    fun prepare() {
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, "https://ankiquest.example")
            putString(AnkiquestPreferences.PREF_USER, "member")
            putString(AnkiquestPreferences.PREF_TOKEN, "screenshot-token")
        }
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        mockkObject(AnkiquestPoll, AnkiquestProviderSignIn)
        justRun { AnkiquestPoll.refreshNow(any()) }
        coEvery { AnkiquestProviderSignIn.providers(any()) } returns emptyList()
    }

    @After
    fun cleanup() {
        unmockkObject(AnkiquestPoll, AnkiquestProviderSignIn)
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun username() = captureLogin("username")

    @Test
    fun largeText() {
        RuntimeEnvironment.setFontScale(2f)
        captureLogin("username_200percent")
    }

    @Test
    fun providers() {
        coEvery { AnkiquestProviderSignIn.providers(any()) } returns listOf("google", "github", "gitlab")
        captureLogin("providers")
    }

    private fun captureLogin(name: String) {
        val intent = PreferencesActivity.getIntent(targetContext, AnkiquestSettingsFragment::class)
        val controller = Robolectric.buildActivity(PreferencesActivity::class.java, intent).setup()
        saveControllerForCleanup(controller)
        advanceRobolectricLooper()
        val preferences = controller.get().fragment as PreferencesFragment
        val fragment = preferences.childFragmentManager.findFragmentById(AnkiDroidR.id.settings_container) as AnkiquestSettingsFragment
        assertNotNull(fragment.findPreference<Preference>(targetContext.getString(R.string.ankiquest_sign_in_key))).performClick()
        advanceRobolectricLooper()
        // The providers are asked for once the server address has stayed the same for a moment.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        val dialog = assertNotNull(ShadowDialog.getLatestDialog())
        val user = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_user)
        user.isCursorVisible = false
        assertEquals("member", user.text.toString())
        assertEquals("", dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password).text.toString())
        captureScreen(name)
    }
}
