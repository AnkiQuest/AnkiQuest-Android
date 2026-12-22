// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import android.view.LayoutInflater
import android.view.View.MeasureSpec
import android.widget.TextView
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import com.ichi2.anki.databinding.FragmentReviewerBinding
import com.ichi2.themes.Themes
import org.junit.After
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ReviewMenuScreenshotTest : ScreenshotTest() {
    @After
    fun resetFontScale() {
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun waitingReviewsKeepMenu() {
        RuntimeEnvironment.setFontScale(2f)
        Themes.setTheme(targetContext)
        val binding = FragmentReviewerBinding.inflate(LayoutInflater.from(targetContext))
        val bar = binding.toolsLayout
        val counts = StudyCounts(newCount = 13, learnCount = 3, reviewCount = 87, rwkvWaitingReviewCount = 125)
        binding.studyCounts.updateCounts(counts)

        val density = bar.resources.displayMetrics.density
        val width = (320 * density).toInt()
        bar.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
        bar.layout(0, 0, bar.measuredWidth, bar.measuredHeight)
        captureView("waiting_menu_320dp_200percent", bar)

        val menu = binding.reviewerMenuView
        assertTrue(menu.width >= 48 * density)
        assertTrue(binding.studyCounts.right <= menu.left && menu.right <= bar.width)
        val review = bar.findViewById<TextView>(R.id.review_count)
        assertEquals(counts.reviewText(targetContext), review.text.toString())
        assertTrue(review.width > review.compoundPaddingStart + review.compoundPaddingEnd)
        val layout = review.layout
        assertTrue(layout.lineCount > 0)
        assertEquals(review.text.length, layout.getLineEnd(layout.lineCount - 1))
        for (line in 0 until layout.lineCount) {
            assertEquals(0, layout.getEllipsisCount(line))
        }
    }
}
