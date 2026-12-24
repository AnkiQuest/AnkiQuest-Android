// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import android.view.LayoutInflater
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.TextView
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import com.ichi2.themes.Themes
import org.junit.After
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LegacyReviewCountsScreenshotTest : ScreenshotTest() {
    @After
    fun resetFontScale() {
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun waitingReviewsAtLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        Themes.setTheme(targetContext)
        val bar =
            LayoutInflater.from(targetContext).inflate(
                R.layout.include_reviewer_topbar,
                FrameLayout(targetContext),
                false,
            )
        val counts = StudyCounts(newCount = 13, learnCount = 3, reviewCount = 8, rwkvWaitingReviewCount = 3)
        bar.findViewById<TextView>(R.id.new_number).text = counts.new
        val learn = bar.findViewById<TextView>(R.id.learn_number)
        learn.text = counts.learn
        val review = bar.findViewById<TextView>(R.id.review_number)
        review.text = counts.reviewText(targetContext)
        val answer = bar.findViewById<TextView>(R.id.chosen_answer)
        answer.text = "•••"

        // Limit the bar itself to a narrow phone even on larger test devices.
        val width = (320 * bar.resources.displayMetrics.density).toInt()
        bar.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
        bar.layout(0, 0, bar.measuredWidth, bar.measuredHeight)
        captureView("waiting_reviews_320dp_200percent", bar)

        assertTrue(review.width > review.compoundPaddingStart + review.compoundPaddingEnd)
        assertTrue(review.left >= learn.right && review.right <= answer.left)
        assertTrue(review.bottom <= bar.height)
        val layout = review.layout
        assertTrue(layout.lineCount > 0)
        assertEquals(review.text.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            assertEquals(0, layout.getEllipsisCount(line))
            if (line > 0) {
                val start = layout.getLineStart(line)
                assertTrue(review.text[start - 1].isWhitespace(), "line $line starts inside a word of '${review.text}'")
            }
        }
    }
}
