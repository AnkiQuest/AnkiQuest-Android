// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.graphics.Rect
import android.view.View
import android.widget.CheckBox
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Consent
import com.ichi2.anki.ankiquest.AnkiquestDonationRule.Moment
import io.mockk.every
import io.mockk.mockk
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The donation question: its box starts empty, and the whole text can be reached at 200% text. */
class AnkiquestDonationScreenshotTest : ScreenshotTest() {
    private enum class TextSize { NORMAL, LARGE }

    @Before
    fun nameCampaign() {
        AnkiquestDonation.campaign = "https://campaign.example".toHttpUrl()
    }

    @After
    fun reset() {
        AnkiquestDonation.campaign = null
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun question() = capture(TextSize.NORMAL)

    @Test
    fun questionLarge() = capture(TextSize.LARGE)

    private fun capture(size: TextSize) {
        RuntimeEnvironment.setFontScale(if (size == TextSize.LARGE) 2f else 1f)
        val host = startRegularActivity<AnkiquestChangelogActivity>(AnkiquestChangelogActivity.guideIntent(targetContext))
        val decision = mockk<AnkiquestDonationPrompt.Decision>(relaxed = true) { every { current() } returns Consent() }
        val question = AnkiquestDonationPromptDialog.forDecision(decision, Moment.SIGN_UP)
        question.showNow(host.supportFragmentManager, "donation")
        advanceRobolectricLooper()
        val dialog = question.requireDialog() as AlertDialog
        val name = "donation_question_${size.name.lowercase()}"
        val box = assertNotNull(dialog.findViewById<CheckBox>(R.id.ankiquest_donation_public))
        assertFalse(box.isChecked)
        captureView(name, dialog.window!!.decorView)

        val scroll =
            dialog.window!!
                .decorView.allViews
                .filterIsInstance<ScrollView>()
                .first { box in it.allViews }
        scroll.scrollTo(0, box.top - box.height)
        advanceRobolectricLooper()
        assertVisible(box)
        captureView("${name}_box", dialog.window!!.decorView)

        // At once and only as far as the player can: fullScroll animates.
        scroll.scrollTo(0, Int.MAX_VALUE / 2)
        advanceRobolectricLooper()
        val help = assertNotNull(dialog.findViewById<View>(R.id.ankiquest_donation_public_help))
        val shown = Rect().also { help.getLocalVisibleRect(it) }
        assertEquals(help.height, shown.bottom, "the explanation must be readable to its end")
        assertVisible(dialog.getButton(AlertDialog.BUTTON_POSITIVE))
        captureView("${name}_end", dialog.window!!.decorView)
    }

    private fun assertVisible(view: View) = assertTrue(view.getGlobalVisibleRect(Rect()), "$view must be reachable")
}
