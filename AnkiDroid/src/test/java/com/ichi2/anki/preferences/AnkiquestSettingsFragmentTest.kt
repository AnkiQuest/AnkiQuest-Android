// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.preferences

import android.app.Application
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.core.view.children
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.SwitchPreferenceCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.CommonString
import com.ichi2.anki.RobolectricTest
import com.ichi2.testutils.assertOpenedUrl
import com.ichi2.testutils.registerWebBrowser
import io.mockk.coEvery
import io.mockk.coJustRun
import io.mockk.coVerify
import io.mockk.every
import io.mockk.justRun
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.ankiquest.Ankiquest
import org.ankiquest.AnkiquestAccount
import org.ankiquest.AnkiquestAccountSettings
import org.ankiquest.AnkiquestBoards
import org.ankiquest.AnkiquestCommunity
import org.ankiquest.AnkiquestCommunity.Reminder
import org.ankiquest.AnkiquestCommunity.Reminders
import org.ankiquest.AnkiquestCompanions
import org.ankiquest.AnkiquestDeckSharing
import org.ankiquest.AnkiquestDeckSharing.Mode
import org.ankiquest.AnkiquestDeckSharing.Setting
import org.ankiquest.AnkiquestDonation
import org.ankiquest.AnkiquestDonationCodes
import org.ankiquest.AnkiquestDonationPrompt
import org.ankiquest.AnkiquestDonationPublication.Choice
import org.ankiquest.AnkiquestDonationRule
import org.ankiquest.AnkiquestDonor
import org.ankiquest.AnkiquestNotifier
import org.ankiquest.AnkiquestOptimizeReminder
import org.ankiquest.AnkiquestOptimizeRule
import org.ankiquest.AnkiquestPoll
import org.ankiquest.AnkiquestPreferences
import org.ankiquest.AnkiquestProviderSignIn
import org.ankiquest.AnkiquestRwkv
import org.ankiquest.AnkiquestSharing
import org.ankiquest.AnkiquestSubscriptions
import org.ankiquest.AnkiquestTestSignIn
import org.ankiquest.AnkiquestUpdater
import org.ankiquest.HomeAccount
import org.ankiquest.IncomingSubscriptions
import org.ankiquest.RwkvBlocker
import org.ankiquest.RwkvState
import org.ankiquest.RwkvSwitch
import org.ankiquest.SubscriptionRepository
import org.ankiquest.ui.R
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.ichi2.anki.R as AnkiDroidR

private const val POST_NOTIFICATIONS_PERMISSION = "android.permission.POST_NOTIFICATIONS"
private const val IDLE_TRIES = 250
private const val IDLE_STEP_MS = 20L

@RunWith(AndroidJUnit4::class)
class AnkiquestSettingsFragmentTest : RobolectricTest() {
    private val reminders = Reminders(emptySet(), hour = 19, quietStart = 22, quietEnd = 8, dailyLimit = 2)
    private val sharing = AnkiquestSharing.Settings(mapOf("daily_goal" to "ask", "level" to "auto"), dailyCap = 3)
    private lateinit var repository: SubscriptionRepository

    @Before
    fun prepare() {
        AnkiquestDonation.campaign = "https://campaign.example".toHttpUrl()
        signIn()
        repository = mockk()
        mockkObject(AnkiquestCommunity, AnkiquestSharing, AnkiquestSubscriptions, AnkiquestPoll, Ankiquest, AnkiquestCompanions)
        mockkObject(AnkiquestDeckSharing)
        coEvery { AnkiquestDeckSharing.restore(any(), any()) } returns JSONObject()
        every { AnkiquestSubscriptions.repository } returns repository
        justRun { AnkiquestPoll.refreshNow(any()) }
        coEvery { repository.load(any()) } returns IncomingSubscriptions(true, emptySet(), emptyList())
        coEvery { AnkiquestCommunity.reminders(any()) } returns reminders
        coEvery { AnkiquestSharing.settings(any()) } returns sharing
        coEvery { Ankiquest.notificationSwitches() } returns JSONObject().put(Ankiquest.NUDGES, false).put(Ankiquest.CELEBRATIONS, true)
        coEvery { AnkiquestCompanions.choice(any()) } returns "aki"
    }

    @After
    fun clearMocks() {
        unmockkObject(AnkiquestCommunity, AnkiquestSharing, AnkiquestSubscriptions, AnkiquestPoll, Ankiquest, AnkiquestCompanions)
        unmockkObject(AnkiquestDeckSharing)
        AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.AVAILABLE
        AnkiquestDonation.campaign = null
    }

    private fun signIn() =
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, "https://quest.example")
            putString(AnkiquestPreferences.PREF_USER, "member")
            putString(AnkiquestPreferences.PREF_TOKEN, "test-token")
        }

    @Test
    fun `a phone that is not signed in only offers signing in and the app's own settings`() {
        AnkiDroidApp.sharedPrefs().edit { remove(AnkiquestPreferences.PREF_TOKEN) }
        val fragment = open()
        val signIn = fragment.preference<Preference>(R.string.ankiquest_sign_in_key)
        assertEquals(targetContext.getString(R.string.ankiquest_sign_in_title), signIn.title)
        assertTrue(signIn.isSelectable)
        for (hidden in listOf(R.string.ankiquest_avatar_key, R.string.ankiquest_companion_key, R.string.ankiquest_sign_out_key)) {
            assertFalse(fragment.preference<Preference>(hidden).isVisible)
        }
        assertFalse(fragment.preference<PreferenceCategory>(R.string.ankiquest_notify_group_key).isVisible)
        assertFalse(fragment.preference<PreferenceCategory>(R.string.ankiquest_sharing_group_key).isVisible)
        assertTrue(fragment.preference<PreferenceCategory>(R.string.ankiquest_app_group_key).isVisible)
        assertTrue(fragment.preference<Preference>(R.string.ankiquest_sign_in_screen_key).isVisible)
        coVerify(exactly = 0) { AnkiquestCommunity.reminders(any()) }
    }

    @Test
    fun `a sign-out that cannot be saved says so and keeps the sign-in`() {
        mockkObject(AnkiquestAccountSettings)
        try {
            coEvery { AnkiquestAccountSettings.signOutHere(any()) } throws java.io.IOException("disk full")
            val fragment = open()
            fragment.preference<Preference>(R.string.ankiquest_sign_out_key).performClick()
            val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()

            val shown =
                fragment
                    .requireActivity()
                    .findViewById<android.widget.TextView>(com.google.android.material.R.id.snackbar_text)
                    ?.text
                    ?.toString()
            assertEquals(targetContext.getString(CommonString.something_wrong), shown)
            assertEquals("test-token", HomeAccount.current()?.token)
        } finally {
            unmockkObject(AnkiquestAccountSettings)
        }
    }

    @Test
    fun `a player the app signed out is told why`() {
        AnkiquestTestSignIn.end(assertNotNull(HomeAccount.current()))
        val signIn = open().preference<Preference>(R.string.ankiquest_sign_in_key)
        assertEquals(targetContext.getString(R.string.aq_sign_in_again_body), signIn.summary)
        assertTrue(signIn.isSelectable)
    }

    @Test
    fun `signing back in prefills the previous username but no password`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
        val dialog = assertNotNull(ShadowDialog.getLatestDialog())

        assertEquals("https://quest.example", dialog.findViewById<EditText>(R.id.ankiquest_sign_in_server).text.toString())
        val user = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_user)
        assertEquals("member", user.text.toString())
        assertEquals("", dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password).text.toString())
        user.setText("another")
        assertEquals("another", user.text.toString())
        assertNull(AnkiDroidApp.sharedPrefs().getString(AnkiquestPreferences.PREF_TOKEN, null))
    }

    @Test
    fun `a sign-in that needs a second factor shows the code field and sends the code`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val sent = mutableListOf<AnkiquestAccount.Credentials>()
        mockkObject(AnkiquestAccount)
        try {
            coEvery { AnkiquestAccount.submit(any(), any()) } answers {
                val credentials = firstArg<AnkiquestAccount.Credentials>()
                sent += credentials
                if (credentials.code.isEmpty()) throw AnkiquestAccount.SecondFactorNeeded(AnkiquestAccount.SecondFactor.ASKED)
                AnkiquestAccount.Signed(credentials.url, credentials.user, "device-token")
            }
            val fragment = open()
            fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
            val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            val code = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_code)!!
            assertFalse(code.isShown, "hidden until the server asks")
            dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("right password")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(code.isShown)
            assertEquals(
                targetContext.getString(R.string.ankiquest_two_factor_asked),
                dialog.findViewById<TextView>(R.id.ankiquest_sign_in_status)!!.text.toString(),
            )
            code.setText(" 123456 ")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf("", "123456"), sent.map { it.code })
            assertEquals("device-token", AnkiDroidApp.sharedPrefs().getString(AnkiquestPreferences.PREF_TOKEN, null))
        } finally {
            unmockkObject(AnkiquestAccount)
        }
    }

    /** Opens the sign-in dialog with [offered] as the providers the server names. */
    private fun signInDialogWith(offered: List<String>): AlertDialog {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        coEvery { AnkiquestProviderSignIn.providers(any()) } returns offered
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1))
        return assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
    }

    @Test
    fun `a server without provider sign-in shows no provider buttons`() {
        mockkObject(AnkiquestProviderSignIn)
        try {
            val dialog = signInDialogWith(emptyList())
            assertFalse(dialog.findViewById<ViewGroup>(R.id.ankiquest_sign_in_providers)!!.isVisible)
        } finally {
            unmockkObject(AnkiquestProviderSignIn)
        }
    }

    @Test
    fun `a provider button opens the server's app sign-in in the browser`() {
        mockkObject(AnkiquestProviderSignIn)
        try {
            targetContext.registerWebBrowser()
            val dialog = signInDialogWith(listOf("google", "github"))
            val buttons = dialog.findViewById<ViewGroup>(R.id.ankiquest_sign_in_providers)!!
            assertTrue(buttons.isVisible)
            assertEquals(
                listOf("Sign in with Google", "Sign in with GitHub"),
                buttons.children.map { (it as TextView).text.toString() }.toList(),
            )
            shadowOf(RuntimeEnvironment.getApplication()).clearNextStartedActivities()

            buttons.getChildAt(1).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertFalse(dialog.isShowing)
            val opened = assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity?.data)
            val start = opened.buildUpon().clearQuery().build()
            assertEquals("https://quest.example/auth/oauth/github/app", start.toString())
            assertEquals("${targetContext.packageName}:/oauth", opened.getQueryParameter("redirect_uri"))
            assertEquals("S256", opened.getQueryParameter("code_challenge_method"))
            val pending = assertNotNull(AnkiquestProviderSignIn.take())
            assertEquals(pending.state, opened.getQueryParameter("state"))
            assertEquals(AnkiquestProviderSignIn.challenge(pending.verifier), opened.getQueryParameter("code_challenge"))
        } finally {
            unmockkObject(AnkiquestProviderSignIn)
        }
    }

    /** How the player changes the sign-in after the server asked for a second factor. */
    private enum class SignInChange { SERVER, USERNAME, CREATE }

    @Test
    fun `changing the server, username or create mode hides and clears the code`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val sent = mutableListOf<AnkiquestAccount.Credentials>()
        mockkObject(AnkiquestAccount)
        try {
            coEvery { AnkiquestAccount.submit(any(), any()) } answers {
                sent += firstArg<AnkiquestAccount.Credentials>()
                throw AnkiquestAccount.SecondFactorNeeded(AnkiquestAccount.SecondFactor.ASKED)
            }
            for (change in SignInChange.entries) {
                sent.clear()
                val fragment = open()
                fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
                val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
                val code = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_code)!!
                val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("right password")
                submit.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(code.isShown, "$change: the server asked for the code")
                code.setText("123456")

                // The code belonged to the account the server asked about.
                when (change) {
                    SignInChange.SERVER -> dialog.findViewById<EditText>(R.id.ankiquest_sign_in_server)!!.setText("https://other.example")
                    SignInChange.USERNAME -> dialog.findViewById<EditText>(R.id.ankiquest_sign_in_user)!!.setText("someone-else")
                    SignInChange.CREATE -> dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)!!.isChecked = true
                }
                assertFalse(code.isShown, "$change: the code field hides")
                assertEquals("", code.text.toString(), "$change: the code is cleared")

                // A code typed for the earlier account is not sent with the changed one.
                submit.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals("", sent.last().code, "$change")
                dialog.dismiss()
            }
        } finally {
            unmockkObject(AnkiquestAccount)
        }
    }

    @Test
    fun `creating an account asks for a public profile, unticked`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val sent = mutableListOf<AnkiquestAccount.Credentials>()
        mockkObject(AnkiquestAccount)
        try {
            coEvery { AnkiquestAccount.submit(any(), any()) } answers {
                val credentials = firstArg<AnkiquestAccount.Credentials>()
                sent += credentials
                AnkiquestAccount.Signed(credentials.url, credentials.user, "device-token")
            }
            val fragment = open()
            fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
            val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            val public = dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_public)!!
            assertFalse(public.isShown, "asked only when creating an account")
            dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)!!.isChecked = true
            assertTrue(public.isShown)
            assertFalse(public.isChecked, "private unless the player ticks it")
            assertTrue(dialog.findViewById<TextView>(R.id.ankiquest_sign_in_public_hint)!!.isShown)
            dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("long enough pw")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(listOf(AnkiquestAccount.Profile.PRIVATE), sent.map { it.profile })
            assertTrue(sent.single().create)
        } finally {
            unmockkObject(AnkiquestAccount)
        }
    }

    @Test
    fun `creating an account asks to accept the server's terms, then signs up`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val sent = mutableListOf<AnkiquestAccount.Credentials>()
        mockkObject(AnkiquestAccount)
        try {
            coEvery { AnkiquestAccount.submit(any(), any()) } answers {
                val credentials = firstArg<AnkiquestAccount.Credentials>()
                sent += credentials
                if (credentials.terms == null) throw AnkiquestAccount.TermsNeeded(3)
                AnkiquestAccount.Signed(credentials.url, credentials.user, "device-token")
            }
            val fragment = open()
            fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
            val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)!!.isChecked = true
            dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("long enough pw")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()

            // Not now: no account, and the form stays.
            val question = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            question.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(dialog.isShowing)
            assertNull(HomeAccount.current())

            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf(null, null, 3), sent.map { it.terms })
            assertEquals("device-token", HomeAccount.current()?.token)
        } finally {
            unmockkObject(AnkiquestAccount)
        }
    }

    @Test
    fun `a terms reply or confirmation cannot follow a change of server`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val reply = CompletableDeferred<Unit>()
        mockkObject(AnkiquestAccount)
        try {
            coEvery { AnkiquestAccount.submit(any(), any()) } coAnswers {
                reply.await()
                throw AnkiquestAccount.TermsNeeded(3)
            }
            val fragment = open()
            fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
            val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            val server = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_server)!!
            val submit = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)!!.isChecked = true
            dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("long enough pw")
            submit.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 1) { AnkiquestAccount.submit(any(), any()) }

            server.setText("https://other.example")
            reply.complete(Unit)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(ShadowDialog.getLatestDialog() === dialog)
            assertTrue(submit.isEnabled)

            // A question already on screen also belongs to the form that opened it.
            dialog.findViewById<EditText>(R.id.ankiquest_sign_in_user)!!.setText("member")
            submit.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val question = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            assertTrue(question !== dialog)
            server.setText("https://quest.example")
            question.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 2) { AnkiquestAccount.submit(any(), any()) }
            assertNull(HomeAccount.current())
            dialog.dismiss()
        } finally {
            unmockkObject(AnkiquestAccount)
        }
    }

    @Test
    fun `a failed visibility request offers retry without asking for the password again`() {
        checkProfilePrompt(false, R.string.ankiquest_profile_retry)
    }

    @Test
    fun `a public retry tells the player it will make their profile public`() {
        checkProfilePrompt(true, R.string.ankiquest_profile_publish)
    }

    private fun checkProfilePrompt(
        publish: Boolean,
        action: Int,
    ) {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        mockkObject(AnkiquestAccount)
        try {
            coEvery { AnkiquestAccount.submit(any(), any()) } answers {
                val credentials = firstArg<AnkiquestAccount.Credentials>()
                AnkiquestAccount.Signed(credentials.url, credentials.user, "new-device", credentials.profile)
            }
            val fragment = open()
            fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
            val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)!!.isChecked = true
            dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_public)!!.isChecked = publish
            dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("long enough pw")
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val prompt = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
            assertEquals(
                targetContext.getString(action),
                prompt.getButton(AlertDialog.BUTTON_POSITIVE).text.toString(),
            )
            prompt.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            assertEquals("new-device", HomeAccount.current()?.token)
        } finally {
            unmockkObject(AnkiquestAccount)
        }
    }

    @Test
    fun `changing the server refreshes the suggested username without replacing a typed name`() {
        AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
        val dialog = assertNotNull(ShadowDialog.getLatestDialog())
        val server = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_server)
        val user = dialog.findViewById<EditText>(R.id.ankiquest_sign_in_user)
        assertEquals("member", user.text.toString())

        server.setText("https://different.example")
        assertEquals("", user.text.toString())
        server.setText("https://quest.example/")
        assertEquals("member", user.text.toString())
        user.setText("typed-name")
        server.setText("https://different.example")
        assertEquals("typed-name", user.text.toString())
    }

    @Test
    fun `a signed-in player sees their name and every group with the server's choices`() {
        AnkiquestNotifier.setStreakReminder(false)
        val fragment = open()
        assertEquals(
            targetContext.getString(R.string.ankiquest_signed_in_as, "member"),
            fragment.preference<Preference>(R.string.ankiquest_sign_in_key).title,
        )
        assertTrue(fragment.preference<PreferenceCategory>(R.string.ankiquest_notify_group_key).isVisible)
        assertTrue(fragment.switch(R.string.ankiquest_notify_friends_key).isChecked)
        assertFalse(fragment.switch(R.string.ankiquest_notify_reminders_key).isChecked, "no reminder is on")
        assertTrue(fragment.switch(R.string.ankiquest_notify_moments_key).isChecked, "celebrations are on")
        val cue = fragment.switch(R.string.ankiquest_streak_cue_key)
        assertTrue(cue.isChecked)
        cue.isChecked = false
        assertFalse(AnkiDroidApp.sharedPrefs().getBoolean(targetContext.getString(R.string.ankiquest_streak_cue_key), true))
        assertTrue(fragment.switch(R.string.ankiquest_share_moments_key).isChecked)
        val time = fragment.preference<ListPreference>(R.string.ankiquest_reminder_time_key)
        assertEquals("19", time.value)
        assertTrue(time.isEnabled)
        assertTrue(
            fragment
                .preference<Preference>(R.string.ankiquest_quiet_hours_key)
                .summary
                .toString()
                .isNotEmpty(),
        )
    }

    @Test
    fun `turning reminders on turns on every server reminder and the streak warning`() {
        AnkiquestNotifier.setStreakReminder(false)
        val all = reminders.copy(enabled = Reminder.entries.toSet())
        coEvery { AnkiquestCommunity.saveReminders(any(), all) } returns all
        val fragment = open()
        val switch = fragment.switch(R.string.ankiquest_notify_reminders_key)
        switch.performClick()
        idle()
        assertTrue(switch.isChecked)
        assertTrue(AnkiquestNotifier.streakReminder())
        coVerify { AnkiquestCommunity.saveReminders(any(), all) }
    }

    @Test
    @Config(sdk = [36])
    fun `notification permission waits for an alert to be enabled`() {
        shadowOf(targetContext as Application).denyPermissions(POST_NOTIFICATIONS_PERMISSION)
        AnkiquestNotifier.setStreakReminder(false)
        val enabled = reminders.copy(enabled = Reminder.entries.toSet())
        coEvery { AnkiquestCommunity.saveReminders(any(), enabled) } returns enabled

        val fragment = open()
        val host = shadowOf(fragment.requireActivity())
        assertNull(host.lastRequestedPermission)

        fragment.switch(R.string.ankiquest_notify_reminders_key).performClick()
        idle()
        val request = assertNotNull(host.lastRequestedPermission)
        assertEquals(listOf(POST_NOTIFICATIONS_PERMISSION), request.requestedPermissions.toList())
    }

    @Test
    fun `choosing a reminder time saves it on top of the server's latest reminders`() {
        val later = reminders.copy(hour = 7)
        coEvery { AnkiquestCommunity.saveReminders(any(), later) } returns later
        val fragment = open()
        fragment.preference<ListPreference>(R.string.ankiquest_reminder_time_key).callChangeListener("7")
        idle()
        assertEquals("7", fragment.preference<ListPreference>(R.string.ankiquest_reminder_time_key).value)
        coVerify { AnkiquestCommunity.saveReminders(any(), later) }
    }

    @Test
    fun `turning sharing off keeps every kind of win private`() {
        val private = mapOf("daily_goal" to "private", "level" to "private")
        coEvery { AnkiquestSharing.saveSettings(any(), private, null) } returns sharing.copy(policies = private)
        val fragment = open()
        val switch = fragment.switch(R.string.ankiquest_share_moments_key)
        switch.performClick()
        idle()
        assertFalse(switch.isChecked)
        coVerify { AnkiquestSharing.saveSettings(any(), private, null) }
    }

    @Test
    fun `global listing reflects the server and saves only that choice`() {
        val field = AnkiquestBoards.GLOBAL_SETTING
        coEvery { Ankiquest.notificationSwitches() } returns
            JSONObject().put(Ankiquest.NUDGES, false).put(Ankiquest.CELEBRATIONS, true).put(field, true)
        coEvery { Ankiquest.setNotificationSwitch(field, false) } returns JSONObject().put(field, false)

        val switch = assertNotNull(open().findPreference<SwitchPreferenceCompat>("ankiquestShowGlobal"))
        assertTrue(switch.isVisible)
        assertTrue(switch.isChecked)
        switch.performClick()
        idle()

        assertFalse(switch.isChecked)
        coVerify(exactly = 1) { Ankiquest.setNotificationSwitch(field, false) }
    }

    @Test
    fun `RWKV switch is off by default and refuses to turn on without a model`() {
        val rwkv = open().switch(AnkiDroidR.string.ankiquest_rwkv_key)
        idle()
        assertTrue(rwkv.isVisible)
        assertFalse(rwkv.isChecked)
        assertEquals(targetContext.getString(AnkiDroidR.string.ankiquest_rwkv_off), rwkv.summary.toString())

        // No model is imported: the switch stays off and says why.
        rwkv.performClick()
        idleUntil { rwkv.summary.toString() == targetContext.getString(AnkiDroidR.string.ankiquest_rwkv_no_model) }
        assertFalse(rwkv.isChecked)
        assertEquals(RwkvSwitch.OFF, AnkiquestRwkv.switch())
        assertEquals(targetContext.getString(AnkiDroidR.string.ankiquest_rwkv_no_model), rwkv.summary.toString())
    }

    @Test
    fun `the optimize reminder switch is its off state`() {
        val reminder = open().switch(AnkiDroidR.string.ankiquest_optimize_reminder_key)
        assertTrue(reminder.isChecked)

        reminder.performClick()
        idleUntil { !reminder.isChecked }
        assertEquals(AnkiquestOptimizeRule.State.Off, AnkiquestOptimizeReminder.state())

        reminder.performClick()
        idleUntil { reminder.isChecked }
        assertEquals(AnkiquestOptimizeRule.State.On, AnkiquestOptimizeReminder.state())
    }

    @Test
    fun `a snoozed optimize reminder shows its switch on and keeps the snooze`() {
        AnkiquestOptimizeReminder.remember(AnkiquestOptimizeRule.State.Snoozed(10))
        val reminder = open().switch(AnkiDroidR.string.ankiquest_optimize_reminder_key)
        assertTrue(reminder.isChecked)
        assertEquals(AnkiquestOptimizeRule.State.Snoozed(10), AnkiquestOptimizeReminder.state())
    }

    @Test
    fun `donation switches are hidden without export and disabled until verified`() {
        AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.MISSING
        val fragment = open()
        val group = fragment.preference<PreferenceCategory>(AnkiDroidR.string.ankiquest_donation_group_key)
        assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_setting), group.title)
        val keys = listOf(AnkiDroidR.string.ankiquest_donation_key, AnkiDroidR.string.ankiquest_donation_campaign_key)
        for (key in keys) {
            val donation = fragment.switch(key)
            assertFalse(donation.isVisible)
            assertFalse(donation.isEnabled)
            assertFalse(donation.isChecked)
            assertEquals(
                targetContext.getString(AnkiDroidR.string.aq_donation_setting_unavailable),
                donation.summary.toString(),
            )
        }

        // Even when the backend can export, a failed lookup blocks enrollment.
        AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.AVAILABLE
        val withExport = open()
        for (key in keys) {
            val donation = withExport.switch(key)
            assertFalse(donation.isEnabled)
            assertFalse(donation.isChecked)
            assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_setting_unverified), donation.summary.toString())
        }
    }

    private val donating = AnkiquestDonationRule.RecipientConsent.Enrolled(AnkiquestDonationRule.DISCLOSURE)
    private val withdrawn = AnkiquestDonationRule.RecipientConsent.OptedOut
    private val donationKeys = listOf(AnkiDroidR.string.ankiquest_donation_key, AnkiDroidR.string.ankiquest_donation_campaign_key)

    /** Runs [test] while the server records [consent] for this collection. */
    private fun withDonation(
        consent: AnkiquestDonationRule.Consent,
        campaignId: String? = null,
        earlierIds: List<String> = emptyList(),
        publication: Choice? = null,
        test: (AnkiquestDonationPrompt.Decision) -> Unit,
    ) {
        val account = AnkiquestDonor.Account(assertNotNull(HomeAccount.current()))
        val decision =
            mockk<AnkiquestDonationPrompt.Decision> {
                every { current() } returns consent
                every { session } returns AnkiquestDonationPrompt.Decision.Session(account) { DONATION_ID }
            }
        mockkObject(AnkiquestDonation)
        try {
            coEvery { AnkiquestDonation.check() } returns decision
            coEvery { AnkiquestDonation.offered() } returns true
            every { AnkiquestDonation.stopped(decision, any()) } returns false
            every { AnkiquestDonation.tooLarge(decision, any()) } returns false
            coEvery { AnkiquestDonation.withdraw(any(), any(), any()) } returns decision
            coEvery { AnkiquestDonation.campaignId() } returns campaignId
            coEvery { AnkiquestDonation.earlierIds() } returns earlierIds
            justRun { AnkiquestDonation.accept(any(), any(), any(), any(), any()) }
            coEvery { AnkiquestDonation.publication(any()) } returns publication
            coJustRun { AnkiquestDonation.publish(any(), any()) }
            coJustRun { AnkiquestDonation.ask(any(), any()) }
            test(decision)
        } finally {
            unmockkObject(AnkiquestDonation)
        }
    }

    @Test
    fun `turning one donation switch off withdraws from that recipient alone`() =
        withDonation(AnkiquestDonationRule.Consent(donating, donating)) { decision ->
            val fragment = open()
            for (key in donationKeys) {
                assertTrue(fragment.switch(key).isEnabled)
                assertTrue(fragment.switch(key).isChecked)
            }
            fragment.switch(AnkiDroidR.string.ankiquest_donation_campaign_key).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 1) { AnkiquestDonation.withdraw(any(), decision, AnkiquestDonationRule.Recipient.CAMPAIGN) }
            coVerify(exactly = 0) { AnkiquestDonation.withdraw(any(), any(), AnkiquestDonationRule.Recipient.SERVER) }
        }

    @Test
    fun `a donation that is too large says so`() =
        withDonation(AnkiquestDonationRule.Consent(donating, donating)) { decision ->
            every { AnkiquestDonation.tooLarge(decision, AnkiquestDonationRule.Recipient.SERVER) } returns true
            val fragment = open()
            val texts = listOf(AnkiDroidR.string.aq_donation_too_large, AnkiDroidR.string.aq_donation_setting_summary)
            assertEquals(texts.map(targetContext::getString), donationKeys.map { fragment.switch(it).summary.toString() })
        }

    @Test
    fun `without the campaign's address the settings only offer AnkiQuest`() {
        AnkiquestDonation.campaign = null
        for (campaign in listOf(withdrawn, donating)) {
            withDonation(AnkiquestDonationRule.Consent(donating, campaign)) {
                val fragment = open()
                val server = fragment.switch(AnkiDroidR.string.ankiquest_donation_key)
                assertTrue(server.isVisible && server.isChecked)
                assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_setting_summary_server), server.summary)
                assertFalse(fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_page_key).isVisible)
                assertFalse(fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_public_key).isVisible)
                val other = fragment.switch(AnkiDroidR.string.ankiquest_donation_campaign_key)
                assertEquals(campaign == donating, other.isVisible, "only to withdraw what another device agreed to")
            }
        }
    }

    @Test
    fun `donations show as unverified only where the server may take them`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            coEvery { AnkiquestDonation.check() } returns null
            for (offered in listOf(true, false)) {
                coEvery { AnkiquestDonation.offered() } returns offered
                val fragment = open()
                for (key in donationKeys) {
                    val switch = fragment.switch(key)
                    assertEquals(offered, switch.isVisible)
                    assertFalse(switch.isEnabled)
                    assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_setting_unverified), switch.summary)
                }
                assertEquals(offered, fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_page_key).isVisible)
                assertEquals(offered, fragment.preference<PreferenceCategory>(AnkiDroidR.string.ankiquest_donation_group_key).isVisible)
            }
        }

    @Test
    fun `without export an existing donation can still be withdrawn`() =
        withDonation(AnkiquestDonationRule.Consent(donating, withdrawn)) {
            AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.MISSING
            val fragment = open()
            val active = fragment.switch(AnkiDroidR.string.ankiquest_donation_key)
            assertTrue(active.isVisible)
            assertTrue(active.isEnabled)
            assertTrue(active.isChecked)
            assertFalse(fragment.switch(AnkiDroidR.string.ankiquest_donation_campaign_key).isVisible)
        }

    @Test
    fun `without export the campaign ID and saved code remain accessible`() =
        withDonation(AnkiquestDonationRule.Consent(withdrawn, withdrawn), DONATION_ID) {
            AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.MISSING
            val fragment = open()
            assertTrue(fragment.preference<PreferenceCategory>(AnkiDroidR.string.ankiquest_donation_group_key).isVisible)
            assertTrue(fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_saved_code_key).isVisible)
            val id = fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_id_key)
            assertTrue(id.isVisible)
            assertEquals(DONATION_ID, id.summary)
            for (key in donationKeys) {
                assertFalse(fragment.switch(key).isVisible)
            }
        }

    @Test
    fun `the campaign ID can be copied, also after a withdrawal`() {
        val id = "0f6a3c1e-8b1d-4c55-9d0e-2f6f0c7a1b23"
        withDonation(AnkiquestDonationRule.Consent(withdrawn, withdrawn), id) {
            val shown = open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_id_key)
            assertTrue(shown.isVisible)
            assertEquals(id, shown.summary)
            shown.performClick()
            val clipboard = assertNotNull(targetContext.getSystemService<ClipboardManager>())
            assertEquals(id, clipboard.primaryClip?.getItemAt(0)?.text)
        }
        withDonation(AnkiquestDonationRule.Consent()) {
            assertFalse(open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_id_key).isVisible)
        }
    }

    @Test
    fun `earlier campaign IDs can be copied`() {
        val ids = listOf("0f6a3c1e-8b1d-4c55-9d0e-2f6f0c7a1b23", "5b0c9b1e-2f77-4f0a-8a51-0c1f3d5e7a90")
        withDonation(AnkiquestDonationRule.Consent(donating, donating), earlierIds = ids) {
            val shown = open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_earlier_key)
            assertTrue(shown.isVisible)
            assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_earlier), shown.title)
            shown.performClick()
            val clipboard = assertNotNull(targetContext.getSystemService<ClipboardManager>())
            assertEquals(ids.joinToString("\n"), clipboard.primaryClip?.getItemAt(0)?.text)
        }
        withDonation(AnkiquestDonationRule.Consent()) {
            assertFalse(open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_earlier_key).isVisible)
        }
    }

    @Test
    fun `the campaign's page opens from the settings`() {
        targetContext.registerWebBrowser()
        val fragment = open()
        shadowOf(RuntimeEnvironment.getApplication()).clearNextStartedActivities()
        fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_page_key).performClick()
        targetContext.assertOpenedUrl(targetContext.getString(AnkiDroidR.string.link_donation_campaign).toUri())
    }

    @Test
    fun `a recipient withdrawn alone cannot be turned on again`() =
        withDonation(AnkiquestDonationRule.Consent(donating, withdrawn)) {
            val fragment = open()
            assertTrue(fragment.switch(AnkiDroidR.string.ankiquest_donation_key).isChecked)
            val campaign = fragment.switch(AnkiDroidR.string.ankiquest_donation_campaign_key)
            assertFalse(campaign.isChecked)
            assertFalse(campaign.isEnabled)
        }

    @Test
    fun `creating an account asks for a donation, signing in does not`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            mockkObject(AnkiquestAccount)
            try {
                coEvery { AnkiquestAccount.submit(any(), any()) } answers {
                    firstArg<AnkiquestAccount.Credentials>().let { AnkiquestAccount.Signed(it.url, it.user, "device-token") }
                }
                for ((creating, asked) in listOf(false to 0, true to 1)) {
                    AnkiquestAccountSettings.signOut(assertNotNull(HomeAccount.current()))
                    open().preference<Preference>(R.string.ankiquest_sign_in_key).performClick()
                    val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
                    dialog.findViewById<CheckBox>(R.id.ankiquest_sign_in_create)!!.isChecked = creating
                    dialog.findViewById<EditText>(R.id.ankiquest_sign_in_password)!!.setText("long enough pw")
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                    shadowOf(Looper.getMainLooper()).idle()
                    coVerify(exactly = asked) { AnkiquestDonation.ask(any(), AnkiquestDonationRule.Moment.SIGN_UP) }
                }
            } finally {
                unmockkObject(AnkiquestAccount)
            }
        }

    @Test
    fun `only RWKV that turned on asks for a donation`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            mockkObject(AnkiquestRwkv)
            try {
                coEvery { AnkiquestRwkv.restore(any(), any(), any()) } returns RwkvState.Off
                coEvery { AnkiquestRwkv.enable(any(), any(), any()) } returns RwkvState.Refused(RwkvBlocker.NO_MODEL)
                val rwkv = open().switch(AnkiDroidR.string.ankiquest_rwkv_key)
                rwkv.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                coVerify(exactly = 0) { AnkiquestDonation.ask(any(), any()) }

                coEvery { AnkiquestRwkv.enable(any(), any(), any()) } returns RwkvState.Ready
                rwkv.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(rwkv.isChecked, "on before the player answers")
                coVerify(exactly = 1) { AnkiquestDonation.ask(any(), AnkiquestDonationRule.Moment.RWKV_ON) }
            } finally {
                unmockkObject(AnkiquestRwkv)
            }
        }

    @Test
    fun `the code rows follow the donation without an account`() =
        withDonation(AnkiquestDonationRule.Consent(donating, donating)) {
            val rows = listOf(AnkiDroidR.string.ankiquest_donation_code_key, AnkiDroidR.string.ankiquest_donation_move_key)
            assertEquals(listOf(false, false), open().let { shown -> rows.map { shown.preference<Preference>(it).isVisible } })

            coEvery { AnkiquestDonation.code() } returns AnkiquestDonationCodes.Entry(DONATION_ID, "0".repeat(32), "https://example.org")
            coEvery { AnkiquestDonation.movable() } returns true
            coEvery { AnkiquestDonation.move() } returns it
            val fragment = open()
            assertEquals(listOf(true, true), rows.map { row -> fragment.preference<Preference>(row).isVisible })

            fragment.preference<Preference>(AnkiDroidR.string.ankiquest_donation_move_key).performClick()
            coVerify(exactly = 0) { AnkiquestDonation.move() }
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 1) { AnkiquestDonation.move() }
        }

    @Test
    fun `a donation without its link can be stopped`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            assertFalse(open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_lost_key).isVisible)
            coEvery { AnkiquestDonation.lost() } returns listOf(DONATION_ID)
            coEvery { AnkiquestDonation.withdrawLost(any(), any()) } returns true
            val row = open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_lost_key)
            assertTrue(row.isVisible)
            row.performClick()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertTrue(DONATION_ID in dialog.findViewById<TextView>(android.R.id.message)!!.text)
            coVerify(exactly = 0) { AnkiquestDonation.withdrawLost(any(), any()) }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 1) { AnkiquestDonation.withdrawLost(any(), DONATION_ID) }
        }

    @Test
    fun `a donation the server doesn't answer for can be stopped`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            coEvery { AnkiquestDonation.check() } returns null
            coEvery { AnkiquestDonation.unverified() } returns DONATION_ID
            coEvery { AnkiquestDonation.withdrawLost(any(), any()) } returns false
            val row = open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_lost_key)
            assertTrue(row.isVisible)
            assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_withdraw), row.title)
            row.performClick()
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 1) { AnkiquestDonation.withdrawLost(any(), DONATION_ID) }
        }

    @Test
    fun `a donation owned elsewhere is explained`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            coEvery { AnkiquestDonation.check() } returns null
            coEvery { AnkiquestDonation.elsewhere() } returns true
            val fragment = open()
            for (key in donationKeys) {
                assertFalse(fragment.switch(key).isEnabled)
                assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_setting_elsewhere), fragment.switch(key).summary)
            }
        }

    @Test
    fun `a saved code withdraws from the chosen recipients`() =
        withDonation(AnkiquestDonationRule.Consent()) {
            coEvery { AnkiquestDonation.withdrawSaved(any(), any(), any()) } returns true
            open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_saved_code_key).performClick()
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            val code = "0123456789abcdef".repeat(2)
            val names = listOf("Campaign ID: $DONATION_ID", "Retraction code: $code")
            // The dialog ticks a row when it is drawn, which does not happen here.
            dialog.listView.setItemChecked(1, true)
            dialog.listView.performItemClick(dialog.listView, 1, 1)
            assertNotNull(editText(dialog.window!!.decorView)).setText(names.joinToString("\n"))
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 1) {
                AnkiquestDonation.withdrawSaved(DONATION_ID, code, setOf(AnkiquestDonationRule.Recipient.SERVER))
            }
        }

    private fun editText(view: View): EditText? = view as? EditText ?: (view as? ViewGroup)?.children?.firstNotNullOfOrNull(::editText)

    @Test
    fun `turning donations on asks the same question first`() =
        withDonation(AnkiquestDonationRule.Consent()) { decision ->
            val donation = open().switch(AnkiDroidR.string.ankiquest_donation_key)
            assertTrue(donation.isEnabled)
            donation.performClick()
            assertFalse(donation.isChecked)
            val question = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(
                AnkiquestDonation.summary(targetContext, null),
                question.findViewById<TextView>(AnkiDroidR.id.ankiquest_donation_message)!!.text.toString(),
            )
            assertFalse(question.getButton(AlertDialog.BUTTON_NEUTRAL).isVisible, "a switch has no later moment")
            question.findViewById<View>(AnkiDroidR.id.ankiquest_donation_details)!!.performClick()
            val details = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(
                AnkiquestDonation.disclosure(targetContext, null).toString(),
                details.findViewById<TextView>(AnkiDroidR.id.ankiquest_donation_message)!!.text.toString(),
            )
            details.cancel()
            assertTrue(question.isShowing)

            // The same second step as in the prompt.
            question.cancel()
            shadowOf(Looper.getMainLooper()).idle()
            for (ticked in listOf(false, true)) {
                // A yes disables the switch until the server answers, which it never does here.
                open().switch(AnkiDroidR.string.ankiquest_donation_key).performClick()
                (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                coVerify(exactly = 0) { AnkiquestDonation.accept(any(), decision, any(), ticked, any()) }
                val step = ShadowDialog.getLatestDialog() as AlertDialog
                val box = step.findViewById<CheckBox>(AnkiDroidR.id.ankiquest_donation_public)!!
                assertFalse(box.isChecked)
                if (ticked) box.performClick()
                step.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                coVerify(exactly = 1) { AnkiquestDonation.accept(any(), decision, AnkiquestDonationRule.Event.TURN_ON, ticked, any()) }
            }

            open().switch(AnkiDroidR.string.ankiquest_donation_key).performClick()
            (ShadowDialog.getLatestDialog() as AlertDialog).getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            coVerify(exactly = 2) { AnkiquestDonation.accept(any(), any(), any(), any(), any()) }
            assertEquals(AnkiquestDonationRule.Prompt.Unasked, AnkiquestDonationPrompt.prompt())
        }

    @Test
    fun `the answer about publication shows its whole text and changes both ways`() {
        for ((choice, summary) in listOf(
            Choice.NO to AnkiDroidR.string.aq_donation_public_no,
            Choice.YES to AnkiDroidR.string.aq_donation_public_yes,
        )) {
            withDonation(AnkiquestDonationRule.Consent(donating, donating), publication = choice) { decision ->
                val setting = open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_public_key)
                assertTrue(setting.isVisible && setting.isEnabled)
                assertEquals(targetContext.getString(summary), setting.summary)

                setting.performClick()
                val dialog = ShadowDialog.getLatestDialog() as AlertDialog
                val box = dialog.findViewById<CheckBox>(AnkiDroidR.id.ankiquest_donation_public)!!
                assertEquals(choice == Choice.YES, box.isChecked)
                assertEquals(
                    targetContext.getString(AnkiDroidR.string.aq_donation_public_help),
                    dialog.findViewById<TextView>(AnkiDroidR.id.ankiquest_donation_public_help)!!.text.toString(),
                )
                box.performClick()
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                coVerify(exactly = 0) { AnkiquestDonation.publish(any(), any()) }

                setting.performClick()
                val second = ShadowDialog.getLatestDialog() as AlertDialog
                second.findViewById<CheckBox>(AnkiDroidR.id.ankiquest_donation_public)!!.performClick()
                second.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                shadowOf(Looper.getMainLooper()).idle()
                coVerify(exactly = 1) { AnkiquestDonation.publish(decision, choice == Choice.NO) }
            }
        }
    }

    @Test
    fun `publication cannot be changed on a second device or without a donation`() {
        withDonation(AnkiquestDonationRule.Consent(donating, donating), publication = Choice.ELSEWHERE) {
            val setting = open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_public_key)
            assertTrue(setting.isVisible)
            assertFalse(setting.isEnabled)
            assertEquals(targetContext.getString(AnkiDroidR.string.aq_donation_public_elsewhere), setting.summary)
        }
        withDonation(AnkiquestDonationRule.Consent()) {
            assertFalse(open().preference<Preference>(AnkiDroidR.string.ankiquest_donation_public_key).isVisible)
        }
    }

    @Test
    fun `old consent on the device cannot enable either switch or retract anything`() {
        val prefs = AnkiDroidApp.sharedPrefs()
        val key = "ankiquestDonationConsents"
        val account = assertNotNull(HomeAccount.current())
        val choice = JSONObject("""{"kind":"enrolled","disclosure":1,"epoch":4}""")
        val local = JSONObject().put(account.notificationAccount, JSONObject().put("server", choice).put("campaign", choice)).toString()
        prefs.edit { putString(key, local) }
        AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.AVAILABLE
        val fragment = open()
        val keys = listOf(AnkiDroidR.string.ankiquest_donation_key, AnkiDroidR.string.ankiquest_donation_campaign_key)
        for (resource in keys) {
            val donation = fragment.switch(resource)
            assertFalse(donation.isEnabled)
            assertFalse(donation.isChecked)
            assertNull(donation.onPreferenceChangeListener)
            donation.performClick()
            assertFalse(donation.isChecked)
        }
        assertEquals(local, prefs.getString(key, null))
    }

    @Test
    fun `the previous account's donation switches cannot enroll the next account`() {
        AnkiquestDonationPrompt.exported = AnkiquestDonationRule.Export.AVAILABLE
        val prefs = AnkiDroidApp.sharedPrefs()
        val before = assertNotNull(HomeAccount.current())
        val original = prefs.getString("ankiquestDonationConsents", null)
        val fragment = open()
        val keys = listOf(AnkiDroidR.string.ankiquest_donation_key, AnkiDroidR.string.ankiquest_donation_campaign_key)
        val switches = keys.map { fragment.switch(it) }

        prefs.edit {
            putString(AnkiquestPreferences.PREF_USER, "another")
            putString(AnkiquestPreferences.PREF_TOKEN, "another-token")
        }
        assertFalse(before.scope == assertNotNull(HomeAccount.current()).scope)
        for (donation in switches) {
            assertFalse(donation.isEnabled)
            assertNull(donation.onPreferenceChangeListener)
            donation.performClick()
            idle()
            assertFalse(donation.isChecked)
        }
        assertEquals(original, prefs.getString("ankiquestDonationConsents", null))
        val current = open()
        for (key in keys) {
            val donation = current.switch(key)
            assertFalse(donation.isEnabled)
            assertFalse(donation.isChecked)
        }
    }

    @Test
    fun `a saved RWKV switch that is now blocked opens off`() {
        AnkiDroidApp.sharedPrefs().edit { putBoolean(AnkiquestRwkv.PREF_ENABLED, true) }

        val fragment = open()
        val rwkv = fragment.switch(AnkiDroidR.string.ankiquest_rwkv_key)
        idleUntil { !rwkv.isChecked }
        assertFalse(rwkv.isChecked)
        assertEquals(RwkvSwitch.OFF, AnkiquestRwkv.switch())
        assertEquals(targetContext.getString(AnkiDroidR.string.ankiquest_rwkv_no_model), rwkv.summary.toString())
        assertEquals(
            targetContext.getString(AnkiDroidR.string.ankiquest_rwkv_models_none),
            fragment.preference<Preference>(AnkiDroidR.string.ankiquest_rwkv_models_key).summary.toString(),
        )
    }

    @Test
    fun `global listing is hidden on an older server`() {
        val switch = assertNotNull(open().findPreference<SwitchPreferenceCompat>("ankiquestShowGlobal"))
        assertFalse(switch.isVisible)
    }

    @Test
    fun `switches read the new account while the old read is suspended`() {
        AnkiquestNotifier.setRankAlerts(false)
        val prefs = AnkiDroidApp.sharedPrefs()
        val old = CompletableDeferred<JSONObject>()
        val field = AnkiquestBoards.GLOBAL_SETTING
        val current = JSONObject().put(Ankiquest.NUDGES, false).put(Ankiquest.CELEBRATIONS, false).put(field, true)
        coEvery { Ankiquest.notificationSwitches() } coAnswers {
            if (prefs.getString(AnkiquestPreferences.PREF_USER, null) == "member") old.await() else current
        }
        try {
            val fragment = open()
            val moments = fragment.switch(R.string.ankiquest_notify_moments_key)
            val listing = fragment.switch(R.string.ankiquest_show_global_key)
            assertFalse(moments.isEnabled)

            prefs.edit {
                putString(AnkiquestPreferences.PREF_USER, "other")
                putString(AnkiquestPreferences.PREF_TOKEN, "other-token")
            }
            fragment.onResume()
            idle()
            assertTrue(moments.isEnabled)
            assertFalse(moments.isChecked)
            assertTrue(listing.isChecked)

            old.complete(JSONObject().put(Ankiquest.NUDGES, true).put(Ankiquest.CELEBRATIONS, true).put(field, false))
            idle()
            assertFalse(moments.isChecked)
            assertTrue(listing.isChecked)
        } finally {
            old.cancel()
        }
    }

    @Test
    fun `turning friends off pauses incoming deck alerts`() {
        coEvery { repository.setEnabled(any(), false) } returns IncomingSubscriptions(false, emptySet(), emptyList())
        val fragment = open()
        fragment.switch(R.string.ankiquest_notify_friends_key).performClick()
        idle()
        assertFalse(fragment.switch(R.string.ankiquest_notify_friends_key).isChecked)
        coVerify { repository.setEnabled(any(), false) }
    }

    @Test
    fun `the notification check shows only when alerts cannot get through, and leads to the fix`() {
        val notifications = shadowOf(targetContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        notifications.setNotificationsEnabled(true)
        shadowOf(targetContext as Application).grantPermissions(POST_NOTIFICATIONS_PERMISSION)
        val fragment = open()
        val health = fragment.preference<Preference>(R.string.ankiquest_health_key)
        assertFalse(health.isVisible, "nothing to fix")

        notifications.setNotificationsEnabled(false)
        fragment.onResume()
        assertTrue(health.isVisible)
        health.performClick()
        val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertTrue(
            assertNotNull(dialog.findViewById<TextView>(android.R.id.message))
                .text
                .contains(targetContext.getString(R.string.ankiquest_health_last_sync, "")),
        )
        assertFalse(dialog.getButton(AlertDialog.BUTTON_NEUTRAL).isShown, "no test alert any more")
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val settings = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertEquals(3, assertNotNull(settings.listView).adapter.count)
    }

    @Test
    fun `late deck settings cannot open a picker for another account`() {
        val waiting = CompletableDeferred<JSONObject>()
        coEvery { Ankiquest.deckNotificationSettings(any()) } coAnswers { waiting.await() }
        val fragment = open()
        val scope = assertNotNull(fragment.lifecycleScope.coroutineContext[Job])
        val before = scope.children.toSet()
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        val work = scope.children.first { it !in before }
        AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_USER, "other") }
        waiting.complete(deckSettings())
        advanceRobolectricLooperUntil { work.isCompleted }
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    @Test
    fun `old bulk recipients cannot be saved into another account`() {
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns deckSettings()
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } returns JSONObject()
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val people = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertTrue(people !== decks)
        assertTrue(people.listView.isItemChecked(0), "retain the server's recipient preselection")
        AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_USER, "other") }
        people.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        coVerify(exactly = 0) { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) }
    }

    @Test
    fun `recipient validation closes with the settings view`() {
        val settings = deckSettings().apply { getJSONArray("decks").getJSONObject(0).put("recipients", org.json.JSONArray()) }
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns settings
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val people = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        people.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val validation = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertTrue(validation !== people)
        assertTrue(validation.isShowing)
        fragment.parentFragmentManager
            .beginTransaction()
            .remove(fragment)
            .commitNow()
        idle()
        assertFalse(validation.isShowing, "validation belongs to the same foreground visit as the picker")
    }

    @Test
    fun `a deck settings error closes with the settings view`() {
        coEvery { Ankiquest.deckNotificationSettings(any()) } throws java.io.IOException("offline")
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val failure = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertTrue(failure.isShowing)
        fragment.parentFragmentManager
            .beginTransaction()
            .remove(fragment)
            .commitNow()
        idle()
        assertFalse(failure.isShowing, "the failure dialog cannot outlive its settings view")
    }

    @Test
    fun `bulk sharing saves once and ignores the previous wizard button`() {
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns deckSettings()
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } returns JSONObject()
        val fragment = open()
        val account = assertNotNull(HomeAccount.current())
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val people = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(ShadowDialog.getLatestDialog() === people)
        repeat(2) { people.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
        idle()
        coVerify(exactly = 1) { Ankiquest.saveDeckNotificationSettings(listOf("1"), emptyList(), listOf("ana"), account) }
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true, "saving must return to Settings")
        assertNotNull(fragment.requireActivity().findViewById<android.view.View>(com.google.android.material.R.id.snackbar_action))
    }

    @Test
    fun `closing recipient validation preserves the picker for a valid save`() {
        val settings = deckSettings().apply { getJSONArray("decks").getJSONObject(0).put("recipients", org.json.JSONArray()) }
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns settings
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } returns JSONObject()
        val fragment = open()
        val account = assertNotNull(HomeAccount.current())
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val people = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        people.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val validation = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        validation.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(people.isShowing)
        val list = people.listView
        list.performItemClick(list.getChildAt(0), 0, list.getItemIdAtPosition(0))
        people.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        coVerify(exactly = 1) { Ankiquest.saveDeckNotificationSettings(listOf("1"), emptyList(), listOf("ana"), account) }
    }

    @Test
    fun `late bulk save result cannot open for another account`() {
        val waiting = CompletableDeferred<JSONObject>()
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns deckSettings()
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } coAnswers { waiting.await() }
        val fragment = open()
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val people = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        val scope = assertNotNull(fragment.lifecycleScope.coroutineContext[Job])
        val before = scope.children.toSet()
        people.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val work = scope.children.first { it !in before }
        AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_TOKEN, "new-token") }
        waiting.complete(JSONObject())
        advanceRobolectricLooperUntil { work.isCompleted }
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    private fun deckSettings() =
        JSONObject(
            """{"decks":[{"id":"1","name":"Default","enabled":true,"recipients":["ana"]}],
               "recipients":[{"user":"ana","display":"Ana"}]}""",
        )

    @Test
    fun `bulk Undo restores different recipients for each deck once`() {
        val settings =
            JSONObject(
                """{"decks":[
                   {"id":"1","name":"One","enabled":true,"recipients":["ana"]},
                   {"id":"2","name":"Two","enabled":true,"recipients":["cerro"]},
                   {"id":"3","name":"Three","enabled":false,"recipients":[]}],
                   "recipients":[{"user":"ana","display":"Ana"},{"user":"cerro","display":"Cerro"}]}""",
            )
        val fragment = saveBulk(settings)
        val account = assertNotNull(HomeAccount.current())
        coVerify(exactly = 1) {
            Ankiquest.saveDeckNotificationSettings(listOf("1", "2"), listOf("3"), listOf("ana", "cerro"), account)
        }
        val button = assertNotNull(undoButton(fragment))
        repeat(2) { button.performClick() }
        idle()
        coVerify(exactly = 1) {
            AnkiquestDeckSharing.restore(
                account,
                listOf(
                    Setting("1", Mode.SHARED, listOf("ana")),
                    Setting("2", Mode.SHARED, listOf("cerro")),
                    Setting("3", Mode.PRIVATE, emptyList()),
                ),
            )
        }
        assertFalse(ShadowDialog.getLatestDialog()?.isShowing == true)
    }

    @Test
    fun `bulk Undo cannot cross an account switch`() {
        val fragment = saveBulk(deckSettings())
        val button = assertNotNull(undoButton(fragment))
        AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_TOKEN, "replacement") }
        button.performClick()
        idle()
        coVerify(exactly = 0) { AnkiquestDeckSharing.restore(any(), any()) }
    }

    @Test
    fun `turning every deck private can restore its previous recipients`() {
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns deckSettings()
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } returns JSONObject()
        val fragment = open()
        val account = assertNotNull(HomeAccount.current())
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
        coVerify(exactly = 1) { Ankiquest.saveDeckNotificationSettings(emptyList(), listOf("1"), emptyList(), account) }
        assertNotNull(undoButton(fragment)).performClick()
        idle()
        coVerify(exactly = 1) {
            AnkiquestDeckSharing.restore(account, listOf(Setting("1", Mode.SHARED, listOf("ana"))))
        }
    }

    @Test
    fun `removing Settings invalidates its retained Undo button`() {
        val fragment = saveBulk(deckSettings())
        val button = assertNotNull(undoButton(fragment))
        fragment.parentFragmentManager
            .beginTransaction()
            .remove(fragment)
            .commitNow()
        button.performClick()
        idle()
        coVerify(exactly = 0) { AnkiquestDeckSharing.restore(any(), any()) }
    }

    @Test
    fun `failed bulk Undo explains the failure without another inverse`() {
        val fragment = saveBulk(deckSettings())
        coEvery { AnkiquestDeckSharing.restore(any(), any()) } throws java.io.IOException("offline")
        val button = assertNotNull(undoButton(fragment))
        repeat(2) { button.performClick() }
        idle()
        coVerify(exactly = 1) { AnkiquestDeckSharing.restore(any(), any()) }
        val error = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertTrue(error.isShowing)
        assertTrue(error.findViewById<TextView>(android.R.id.message)!!.text.contains("offline"))
    }

    @Test
    fun `a failed bulk save does not offer Undo`() {
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } throws java.io.IOException("offline")
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns deckSettings()
        val fragment = open()
        finishBulk(fragment)
        assertNull(undoButton(fragment))
        assertTrue(ShadowDialog.getLatestDialog()?.isShowing == true)
        coVerify(exactly = 0) { AnkiquestDeckSharing.restore(any(), any()) }
    }

    private fun saveBulk(settings: JSONObject): AnkiquestSettingsFragment {
        coEvery { Ankiquest.deckNotificationSettings(any()) } returns settings
        coEvery { Ankiquest.saveDeckNotificationSettings(any(), any(), any(), any()) } returns JSONObject()
        return open().also { finishBulk(it) }
    }

    private fun finishBulk(fragment: AnkiquestSettingsFragment) {
        fragment.preference<Preference>(R.string.ankiquest_moments_decks_key).performClick()
        idle()
        val decks = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        decks.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val people = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        people.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500))
    }

    private fun undoButton(fragment: AnkiquestSettingsFragment): android.view.View? =
        fragment.requireActivity().findViewById(com.google.android.material.R.id.snackbar_action)

    @Test
    fun `update settings show only in a self-updating build`() {
        mockkObject(AnkiquestUpdater)
        try {
            for (source in AnkiquestUpdater.Source.entries) {
                every { AnkiquestUpdater.source() } returns source
                val fragment = open()
                val shown = source == AnkiquestUpdater.Source.GITHUB
                assertEquals(shown, fragment.preference<ListPreference>(R.string.ankiquest_update_channel_key).isVisible, source.name)
                assertEquals(shown, fragment.preference<Preference>(R.string.ankiquest_check_updates_key).isVisible, source.name)
            }
        } finally {
            unmockkObject(AnkiquestUpdater)
        }
    }

    private fun open(): AnkiquestSettingsFragment {
        val intent = PreferencesActivity.getIntent(targetContext, AnkiquestSettingsFragment::class)
        val controller = Robolectric.buildActivity(PreferencesActivity::class.java, intent).setup()
        saveControllerForCleanup(controller)
        idle()
        val fragment =
            (controller.get().fragment as PreferencesFragment).childFragmentManager.findFragmentById(
                AnkiDroidR.id.settings_container,
            )
        return fragment as AnkiquestSettingsFragment
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** Idles the main looper until [condition] holds: the RWKV checks read the collection and the files off the main thread. */
    private fun idleUntil(condition: () -> Boolean) {
        repeat(IDLE_TRIES) {
            idle()
            if (condition()) {
                return
            }
            Thread.sleep(IDLE_STEP_MS)
        }
        idle()
    }

    private fun <T : Preference> AnkiquestSettingsFragment.preference(key: Int): T = findPreference(targetContext.getString(key))!!

    private fun AnkiquestSettingsFragment.switch(key: Int): SwitchPreferenceCompat = preference(key)

    companion object {
        private const val DONATION_ID = "d4519c4e-8c1a-4d3b-9f2e-1a2b3c4d5e6f"
    }
}
