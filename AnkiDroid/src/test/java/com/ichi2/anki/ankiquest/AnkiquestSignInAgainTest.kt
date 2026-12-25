// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Intent
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.DeckPicker
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.preferences.PreferencesActivity
import com.ichi2.anki.setIntroductionSlidesShown
import com.ichi2.testutils.BackupManagerTestUtilities
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowDialog
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class AnkiquestSignInAgainTest : RobolectricTest() {
    private val account = HomeAccount("https://quest.example", "member", "old-token")

    @Before
    fun prepare() {
        setIntroductionSlidesShown(true)
        BackupManagerTestUtilities.setupSpaceForBackup(targetContext)
        AnkiDroidApp.sharedPrefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, account.server)
            putString(AnkiquestPreferences.PREF_USER, account.user)
        }
    }

    @After
    fun cleanup() {
        ShadowDialog.getShownDialogs().toList().forEach { it.dismiss() }
        BackupManagerTestUtilities.reset()
    }

    @Test
    fun `the deck list says once why to sign in again and opens the sign-in`() {
        AnkiquestTestSignIn.end(account)
        val host = open()
        advanceRobolectricLooperUntil { shown().isNotEmpty() }

        shown().single().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        val started = assertNotNull(shadowOf(host).nextStartedActivity)
        assertEquals(PreferencesActivity::class.java.name, started.component?.className)
        assertTrue(started.getBooleanExtra("ankiquest.sign_in", false))

        open()
        assertEquals(emptyList(), shown())
        assertNotNull(AnkiquestEndedSession.waiting(), "Home and the settings still ask")
    }

    @Test
    fun `a player who signed out is not asked`() {
        open()
        assertEquals(emptyList(), shown())
    }

    private fun open(): DeckPicker {
        val host =
            startActivityNormallyOpenCollectionWithIntent(
                DeckPicker::class.java,
                Intent().putExtra(AnkiquestHomeActivity.EXTRA_SKIP_HOME, true),
            )
        advanceRobolectricLooper()
        return host
    }

    private fun shown(): List<AlertDialog> {
        val body = targetContext.getString(R.string.aq_sign_in_again_body)
        return ShadowDialog
            .getShownDialogs()
            .filterIsInstance<AlertDialog>()
            .filter { it.isShowing && it.findViewById<TextView>(android.R.id.message)?.text?.toString() == body }
    }
}
