// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer

import android.content.Context
import android.content.res.Configuration
import android.view.LayoutInflater
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.TextView
import com.ichi2.anki.R
import com.ichi2.anki.ScreenshotTest
import com.ichi2.themes.Themes
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LegacyReviewCountsScreenshotTest : ScreenshotTest() {
    @Before
    fun useLargeText() {
        RuntimeEnvironment.setFontScale(2f)
        Themes.setTheme(targetContext)
    }

    @After
    fun resetFontScale() {
        RuntimeEnvironment.setFontScale(1f)
    }

    @Test
    fun waitingReviewsAtLargeText() {
        val bar = bar(targetContext, waiting)
        captureView("waiting_reviews_320dp_200percent", bar)
        assertReadable(bar)
    }

    @Test
    fun `long waiting counts are readable in every language`() {
        for (language in listOf("en", "de", "es", "fr", "pt")) {
            val configuration = Configuration(targetContext.resources.configuration).apply { setLocale(Locale.forLanguageTag(language)) }
            val context = targetContext.createConfigurationContext(configuration)
            Themes.setTheme(context)
            assertReadable(bar(context, StudyCounts(newCount = 13, learnCount = 3, reviewCount = 187, rwkvWaitingReviewCount = 1250)))
        }
    }

    @Test
    fun `the review count returns beside the learning count when nothing waits`() {
        val bar = bar(targetContext, waiting)
        val ordinary = StudyCounts(newCount = 13, learnCount = 3, reviewCount = 8)
        bar.show(ordinary, ReviewCountPlace.BESIDE_LEARNING)

        val untouched = inflate(targetContext)
        untouched.show(ordinary, place = null)

        assertEquals(untouched.review.bounds(), bar.review.bounds())
        assertEquals(untouched.height, bar.height)
    }

    private val waiting = StudyCounts(newCount = 13, learnCount = 3, reviewCount = 8, rwkvWaitingReviewCount = 3)

    private val View.review: TextView get() = findViewById(R.id.review_number)

    private fun View.bounds() = listOf(left, top, right, bottom)

    private fun inflate(context: Context): View =
        LayoutInflater.from(context).inflate(R.layout.include_reviewer_topbar, FrameLayout(context), false)

    private fun bar(
        context: Context,
        counts: StudyCounts,
    ): View = inflate(context).apply { show(counts, ReviewCountPlace.BELOW_COUNTS) }

    /** Fills the bar and lays it out at the width of a narrow phone, even on larger test devices. */
    private fun View.show(
        counts: StudyCounts,
        place: ReviewCountPlace?,
    ) {
        findViewById<TextView>(R.id.new_number).text = counts.new
        findViewById<TextView>(R.id.learn_number).text = counts.learn
        findViewById<TextView>(R.id.chosen_answer).text = "•••"
        review.text = counts.reviewText(context)
        place?.let { review.moveTo(it) }

        val width = (320 * resources.displayMetrics.density).toInt()
        measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.UNSPECIFIED)
        layout(0, 0, measuredWidth, measuredHeight)
    }

    /** The whole review count is inside [bar], below the other texts and never broken inside a word. */
    private fun assertReadable(bar: View) {
        val review = bar.review
        for (id in listOf(R.id.new_number, R.id.learn_number, R.id.chosen_answer)) {
            assertTrue(review.top >= bar.findViewById<View>(id).bottom, "overlap at '${review.text}'")
        }
        assertTrue(review.left >= 0 && review.right <= bar.width && review.bottom <= bar.height)

        val layout = review.layout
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
