// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.graphics.Rect
import android.view.View
import android.widget.CheckBox
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.allViews
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import io.mockk.every
import io.mockk.mockk
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.ankiquest.AnkiquestDonationRule.Consent
import org.ankiquest.AnkiquestDonationRule.Moment
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDialog
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The donation question, its details and the box after a yes: each title and text can be read in full at 200% text. */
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
        val decision =
            mockk<AnkiquestDonationPrompt.Decision>(relaxed = true) {
                every { current() } returns Consent()
                every { session.donor } returns AnkiquestDonor.Account(HomeAccount(AnkiquestAccount.DEFAULT_SERVER, "", ""))
            }
        val name = "donation_question_${size.name.lowercase()}"

        val question = AnkiquestDonationPromptDialog.forDecision(decision, Moment.SIGN_UP)
        question.showNow(host.supportFragmentManager, "donation")
        advanceRobolectricLooper()
        val dialog = question.requireDialog() as AlertDialog
        captureToEnd(name, dialog, R.id.ankiquest_donation_details)

        dialog.findViewById<View>(R.id.ankiquest_donation_details)!!.performClick()
        advanceRobolectricLooper()
        val details = ShadowDialog.getLatestDialog() as AlertDialog
        captureToEnd("${name}_details", details, R.id.ankiquest_donation_message)
        details.dismiss()
        question.dismissNow()

        AnkiquestDonationPublicationDialog.ask(host.supportFragmentManager) {}
        advanceRobolectricLooper()
        val publication = ShadowDialog.getLatestDialog() as AlertDialog
        val box = assertNotNull(publication.findViewById<CheckBox>(R.id.ankiquest_donation_public))
        assertFalse(box.isChecked)
        captureToEnd("${name}_publication", publication, R.id.ankiquest_donation_public_help)
        publication.dismiss()
    }

    /** Captures [dialog] from the top and, when it scrolls, at the end, where [last] must be readable to its last line. */
    private fun captureToEnd(
        name: String,
        dialog: AlertDialog,
        last: Int,
    ) {
        val decor = dialog.window!!.decorView
        val title = assertNotNull(dialog.findViewById<TextView>(R.id.ankiquest_donation_heading))
        val lines = assertNotNull(title.layout)
        assertEquals(0, (0 until lines.lineCount).sumOf { lines.getEllipsisCount(it) }, "the title must not be cut")
        assertTrue(title.height >= lines.height, "the title must show every line")
        captureView(name, decor)

        val end = assertNotNull(dialog.findViewById<View>(last))
        val scroll = decor.allViews.filterIsInstance<ScrollView>().first { end in it.allViews }
        // At once and only as far as the player can: fullScroll animates.
        scroll.scrollTo(0, Int.MAX_VALUE / 2)
        advanceRobolectricLooper()
        val shown = Rect().also { end.getLocalVisibleRect(it) }
        assertEquals(end.height, shown.bottom, "$name must be readable to its end")
        assertVisible(dialog.getButton(AlertDialog.BUTTON_POSITIVE))
        if (scroll.scrollY > 0) {
            captureView("${name}_end", decor)
        }
    }

    private fun assertVisible(view: View) = assertTrue(view.getGlobalVisibleRect(Rect()), "$view must be reachable")
}
