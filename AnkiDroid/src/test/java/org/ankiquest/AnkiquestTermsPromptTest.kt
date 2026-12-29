// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CancellationException
import org.ankiquest.ui.R
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowDialog
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import com.ichi2.anki.R as AnkiDroidR

/** Friends asks players from before the terms to accept them. */
@RunWith(AndroidJUnit4::class)
class AnkiquestTermsPromptTest : RobolectricTest() {
    private val identity = HomeAccount("https://anki.example.test", "hill", "secret")

    @Before
    fun prepareTerms() {
        mockkObject(AnkiquestSocial, AnkiquestApi, AnkiquestCapabilities, HomeAccount.Companion)
        every { HomeAccount.current(any()) } returns identity
        every { AnkiquestCapabilities.features(any()) } returns setOf(AnkiquestTerms.FEATURE)
        coEvery { AnkiquestSocial.overview(identity) } throws IOException("offline")
        answer(accepted = false)
        coEvery { AnkiquestApi.call(identity, "POST", PATH, any(), any()) } returns JSONObject()
        AnkiquestTermsPrompt.answered = null
    }

    @After
    fun clearTerms() {
        AnkiquestTermsPrompt.answered = null
        unmockkObject(AnkiquestSocial, AnkiquestApi, AnkiquestCapabilities, HomeAccount.Companion)
    }

    private fun answer(accepted: Boolean) {
        coEvery { AnkiquestApi.call(identity, "GET", PATH, any(), any()) } returns
            JSONObject().put("version", 2).put("accepted", accepted)
    }

    @Test
    fun `accepting stores the version that was shown`() {
        launch()
        val question = question()
        question.getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        assertTrue(question.isShowing, "reading the terms keeps the question")
        coVerify(exactly = 0) { AnkiquestApi.call(identity, "POST", PATH, any(), any()) }
        assertEquals("https://anki.example.test/terms", AnkiquestTerms.page(identity.server))

        question.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        coVerify(exactly = 1) {
            AnkiquestApi.call(identity, "POST", PATH, match { it.getInt("version") == 2 }, AnkiquestApi.Token.REQUIRED)
        }
    }

    @Test
    fun `not now accepts nothing and is not asked again until a restart`() {
        launch()
        question().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        advanceRobolectricLooper()
        ShadowDialog.reset()
        launch()
        assertNull(ShadowDialog.getLatestDialog())
        coVerify(exactly = 0) { AnkiquestApi.call(identity, "POST", PATH, any(), any()) }
    }

    @Test
    fun `a refused post asks again after not now`() {
        val friends = launch()
        question().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        advanceRobolectricLooper()
        ShadowDialog.reset()

        AnkiquestTermsPrompt.refused(null)
        advanceRobolectricLooper()
        assertNull(ShadowDialog.getLatestDialog(), "no screen to ask on")

        AnkiquestTermsPrompt.refused(friends)
        advanceRobolectricLooper()
        assertTrue(question().isShowing)
    }

    @Test
    fun `a question left open after sign out cannot accept the terms`() {
        launch()
        val dialog = question()
        every { HomeAccount.current(any()) } returns null
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()

        assertNull(AnkiquestTermsPrompt.answered)
        coVerify(exactly = 0) { AnkiquestApi.call(any(), "POST", PATH, any(), any()) }
    }

    @Test
    fun `a failed answer is asked again`() {
        coEvery { AnkiquestApi.call(identity, "POST", PATH, any(), any()) } throws IOException("offline")
        launch()
        question().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        assertNull(AnkiquestTermsPrompt.answered)
    }

    @Test
    fun `a cancelled answer leaves the question available on the next visit`() {
        coEvery { AnkiquestApi.call(identity, "POST", PATH, any(), any()) } throws CancellationException("screen closed")
        launch()
        question().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        advanceRobolectricLooper()
        assertNull(AnkiquestTermsPrompt.answered)
        ShadowDialog.reset()
        launch()
        assertTrue(question().isShowing)
        coVerify(exactly = 1) { AnkiquestApi.call(identity, "POST", PATH, any(), any()) }
    }

    @Test
    fun `players who accepted, and servers without terms, get no question`() {
        answer(accepted = true)
        launch()
        assertNull(ShadowDialog.getLatestDialog())

        AnkiquestTermsPrompt.answered = null
        answer(accepted = false)
        every { AnkiquestCapabilities.features(any()) } returns emptySet()
        launch()
        assertNull(ShadowDialog.getLatestDialog())
    }

    private fun launch(): AnkiquestFriendsActivity {
        val friends = startRegularActivity<AnkiquestFriendsActivity>(AnkiquestFriendsActivity.intent(targetContext))
        advanceRobolectricLooperUntil { !friends.findViewById<View>(AnkiDroidR.id.aq_feed_loading).isVisible }
        advanceRobolectricLooper()
        return friends
    }

    private fun question(): AlertDialog {
        val dialog = assertNotNull(ShadowDialog.getLatestDialog() as? AlertDialog)
        assertEquals(targetContext.getString(R.string.aq_friends_accept), dialog.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        return dialog
    }

    private companion object {
        const val PATH = "api/terms/hill"
    }
}
