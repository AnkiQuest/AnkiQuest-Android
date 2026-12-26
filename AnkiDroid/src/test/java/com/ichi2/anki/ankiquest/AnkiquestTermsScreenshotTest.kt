// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Intent
import com.ichi2.anki.ScreenshotTest
import com.ichi2.testutils.EmptyAnkiActivity
import org.junit.After
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowDialog

/** The question to accept the server's terms. */
class AnkiquestTermsScreenshotTest : ScreenshotTest() {
    @After
    fun cleanup() {
        ShadowDialog.getLatestDialog()?.dismiss()
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun question() = capture("terms_question")

    @Test
    fun largeText() {
        RuntimeEnvironment.setFontScale(2f)
        capture("terms_question_200percent")
    }

    private fun capture(name: String) {
        val host =
            startActivityNormallyOpenCollectionWithIntent(
                EmptyAnkiActivity::class.java,
                Intent(targetContext, EmptyAnkiActivity::class.java),
            )
        AnkiquestTermsPrompt.show(host, AnkiquestTerms.page("https://anki.example.test")) {}
        captureScreen(name)
    }
}
