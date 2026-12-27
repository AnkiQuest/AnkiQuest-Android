// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Context
import android.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.utils.android.getColorFromAttr
import com.ichi2.testutils.EmptyApplication
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertTrue
import com.ichi2.anki.common.android.R as CommonR
import org.ankiquest.ui.R as AnkiquestR

/**
 * Checks AnkiQuest's own colours against the surfaces the app draws them on, computed from the
 * colour resources in day and night mode (#207): text and its symbols need 4.5:1, the recall
 * chart's bars and lines are graphics and need 3:1.
 */
@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class, sdk = [33])
@Category(EmptyApplicationCategory::class)
class AnkiquestContrastTest : RobolectricTest(loadBackend = false) {
    @Test
    @Config(qualifiers = "notnight")
    fun `the day colours stay readable`() {
        assertReadable()
        assertThemedContrast()
    }

    @Test
    @Config(qualifiers = "night")
    fun `the night colours stay readable`() {
        assertReadable()
        assertThemedContrast()
    }

    private fun assertThemedContrast() {
        val context = ContextThemeWrapper(targetContext, CommonR.style.Theme_AnkiDroid)
        val colors = context.theme.obtainStyledAttributes(intArrayOf(android.R.attr.colorBackground))
        val background = colors.getColor(0, 0).also { colors.recycle() }
        // The rating label and review interval share the same ink on each reviewer button.
        for ((ink, fill) in ANSWER_BUTTON_PAIRS) {
            assertContrast(
                context.resources.getResourceEntryName(ink),
                getColorFromAttr(context, ink),
                getColorFromAttr(context, fill),
                MIN_TEXT_CONTRAST,
            )
        }

        // The deck badge inks draw directly on the deck-list background.
        for (foreground in DECK_BADGE_INKS) {
            val name = context.resources.getResourceEntryName(foreground)
            assertContrast(name, context.getColor(foreground), background, MIN_TEXT_CONTRAST)
        }

        // Both translucent banners tint the reviewer's background.
        for ((ink, banner) in BANNER_PAIRS) {
            val name = context.resources.getResourceEntryName(ink)
            assertContrast(
                name,
                context.getColor(ink),
                ColorUtils.compositeColors(context.getColor(banner), background),
                MIN_TEXT_CONTRAST,
            )
        }
    }

    private fun assertReadable() {
        val context: Context = targetContext
        for ((foreground, background) in TEXT_PAIRS) {
            assertContrast(
                context.resources.getResourceEntryName(foreground),
                context.getColor(foreground),
                context.getColor(background),
                MIN_TEXT_CONTRAST,
            )
        }

        // The RWKV recall chart's axis labels are text on the card surface.
        assertContrast(
            "aq_rwkv_axis",
            context.getColor(R.color.aq_rwkv_axis),
            context.getColor(AnkiquestR.color.aq_home_surface),
            MIN_TEXT_CONTRAST,
        )
        for ((foreground, background) in CHART_PAIRS) {
            assertContrast(
                context.resources.getResourceEntryName(foreground),
                context.getColor(foreground),
                context.getColor(background),
                MIN_GRAPHIC_CONTRAST,
            )
        }
    }

    private fun assertContrast(
        name: String,
        foreground: Int,
        background: Int,
        minimum: Double,
    ) {
        val contrast = ColorUtils.calculateContrast(foreground, background)
        assertTrue(contrast >= minimum, "$name is $contrast:1 on $background, below $minimum:1")
    }

    private companion object {
        const val MIN_TEXT_CONTRAST = 4.5
        const val MIN_GRAPHIC_CONTRAST = 3.0

        private val ANSWER_BUTTON_PAIRS =
            listOf(
                CommonR.attr.againButtonTextColor to CommonR.attr.againButtonBackground,
                CommonR.attr.hardButtonTextColor to CommonR.attr.hardButtonBackground,
                CommonR.attr.goodButtonTextColor to CommonR.attr.goodButtonBackground,
                CommonR.attr.easyButtonTextColor to CommonR.attr.easyButtonBackground,
            )

        // What the Home cards draw as text, on the backgrounds it is drawn over.
        private val TEXT_PAIRS =
            listOf(
                AnkiquestR.color.aq_home_text to AnkiquestR.color.aq_home_background,
                AnkiquestR.color.aq_home_text to AnkiquestR.color.aq_home_surface,
                AnkiquestR.color.aq_home_muted to AnkiquestR.color.aq_home_background,
                AnkiquestR.color.aq_home_muted to AnkiquestR.color.aq_home_surface,
                // The colour of the emphasized words of a line: the primary that fills buttons is
                // the accent when it is text instead.
                AnkiquestR.color.aq_home_accent to AnkiquestR.color.aq_home_background,
                AnkiquestR.color.aq_home_accent to AnkiquestR.color.aq_home_surface,
                AnkiquestR.color.aq_home_primary_text to AnkiquestR.color.aq_home_primary,
                AnkiquestR.color.aq_goal_chip_text to AnkiquestR.color.aq_goal_chip_background,
            )

        // The review banner's ink and look pairs; the looks are translucent, so the banner's
        // own test measures them composited over the reviewer behind them.
        private val BANNER_PAIRS =
            listOf(
                AnkiquestR.color.aq_banner_important_ink to AnkiquestR.color.aq_banner_important,
                AnkiquestR.color.aq_banner_quiet_ink to AnkiquestR.color.aq_banner_quiet,
            )

        // The RWKV recall chart's bars and lines, drawn on the card surface.
        private val CHART_PAIRS =
            listOf(
                R.color.aq_rwkv_due to AnkiquestR.color.aq_home_surface,
                R.color.aq_rwkv_near to AnkiquestR.color.aq_home_surface,
                R.color.aq_rwkv_safe to AnkiquestR.color.aq_home_surface,
            )

        // The deck rows' daily status texts (AnkiquestDailyDeckState.color), the badge colour's
        // own ink: the later-time amber, the done-today green and the muted ready count.
        private val DECK_BADGE_INKS =
            listOf(
                AnkiquestR.color.aq_deck_amber,
                AnkiquestR.color.aq_deck_green,
                AnkiquestR.color.aq_home_muted,
            )
    }
}
