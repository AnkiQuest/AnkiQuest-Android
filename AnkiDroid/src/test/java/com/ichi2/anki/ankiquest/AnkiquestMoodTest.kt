// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import android.content.res.Configuration
import android.graphics.drawable.BitmapDrawable
import android.view.ContextThemeWrapper
import android.widget.ImageView
import androidx.core.content.edit
import androidx.core.graphics.ColorUtils
import androidx.core.view.isVisible
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.R
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestDay.State
import com.ichi2.anki.ankiquest.AnkiquestMood.Goal
import com.ichi2.anki.ankiquest.AnkiquestMood.Heat
import com.ichi2.anki.ankiquest.AnkiquestMood.History
import com.ichi2.anki.ankiquest.AnkiquestMood.Mood
import com.ichi2.anki.ankiquest.AnkiquestMood.Stage
import com.ichi2.anki.ankiquest.heatmap.ReviewHeatmapView
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.TimeManager
import io.mockk.mockkObject
import io.mockk.verify
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import com.ichi2.anki.common.android.R as CommonR

/**
 * Checks [AnkiquestMood] against `tests/fixtures/streak_moods.json` from the ankiquest server, which
 * the desktop add-on also tests against. CI copies it from server master before the tests.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestMoodTest : RobolectricTest() {
    private val fixtures =
        JSONObject(
            checkNotNull(javaClass.classLoader?.getResource("ankiquest/streak_moods.json")) { "missing streak moods" }.readText(),
        )

    /** The fixture's cases under [key]; each rule the fixture defines has its own key. */
    private fun cases(key: String): List<JSONObject> = fixtures.getJSONArray(key).objects().also { check(it.isNotEmpty()) }

    /** A fixture mood or state: the lowercase name of the enum entry. */
    private inline fun <reified T : Enum<T>> named(name: String): T = enumValueOf(name.uppercase())

    @Test
    fun `the streak share pictures follow the shared style and cases`() {
        // The streak share picture (AnkiquestPicture): its ink, its number's gold, its hero size and
        // every streak's heat, pose, next milestone and the words under the number, as
        // streak_moods.json pins them.
        val style = fixtures.getJSONObject("picture_style")

        fun hex(color: Int) = "#%06X".format(0xFFFFFF and color)
        assertEquals(style.getString("ink"), hex(targetContext.getColor(R.color.aq_heat_ink)))
        assertEquals(style.getString("number"), hex(targetContext.getColor(R.color.aq_heat_number)))
        val card = AnkiquestShare.Card(title = "My streak", body = "", streak = 1, companion = AnkiquestCompanion.Choice.AKI)
        val heroSize = style.getInt("hero")
        mockkObject(AnkiquestCompanion) {
            AnkiquestPicture.render(targetContext, card).recycle()
            verify(exactly = 1) { AnkiquestCompanion.bitmap(targetContext, card.art, heroSize, AnkiquestCompanion.Choice.AKI) }
        }
        for (case in cases("pictures")) {
            val streak = case.getInt("streak")
            val heat = Heat.of(streak)
            assertEquals(case.getString("top"), hex(targetContext.getColor(heat.top)), "streak $streak")
            assertEquals(case.getString("bottom"), hex(targetContext.getColor(heat.bottom)), "streak $streak")
            assertEquals(
                case.getString("pose"),
                "aki_${heat.pose.id}",
                "streak $streak",
            )
            if (case.isNull("next")) {
                assertNull(AnkiquestMood.next(streak), "streak $streak")
            } else {
                assertEquals(case.getInt("next"), AnkiquestMood.next(streak), "streak $streak")
            }

            // The unit and the milestone line in every language the clients ship, as the cases word them.
            val units = case.getJSONObject("unit")
            val milestones = case.optJSONObject("milestone")
            for (language in units.keys()) {
                val context = localized(language)
                assertEquals(
                    units.getString(language),
                    context.resources.getQuantityString(R.plurals.ankiquest_streak_widget_days, streak),
                    "streak $streak $language",
                )
                assertEquals(milestones?.getString(language), AnkiquestMood.milestone(context, streak), "streak $streak $language")
            }
        }
    }

    /** [targetContext] in [language], as a player with that system language sees it. */
    private fun localized(language: String): Context {
        val configuration = Configuration(targetContext.resources.configuration)
        configuration.setLocale(Locale.forLanguageTag(language))
        return targetContext.createConfigurationContext(configuration)
    }

    @Test
    fun `every shared mood and pose matches`() {
        for (case in cases("moods")) {
            val name = case.getString("name")
            val today = case.getJSONObject("today")
            val expected = case.getJSONObject("expected")
            val streak = today.getInt("streak")
            val goal = if (today.getBoolean("goal_reached")) Goal.REACHED else Goal.OPEN

            // The mood from today's verdict, then the pose for that mood by name.
            val state = named<State>(today.getString("state"))
            val stage = Stage.of(today.getLong("time_ms"), today.getInt("streak_minutes"))
            val history =
                History(
                    frozenDays = today.getInt("frozen_days"),
                    daysAway = today.getInt("days_away"),
                    freezes = today.getInt("freezes"),
                    dayLeftMs = if (today.isNull("day_left_ms")) null else today.getLong("day_left_ms"),
                )
            val mood = AnkiquestMood.of(state, today.getInt("reviews"), stage, streak, history, goal)
            assertEquals(named<Mood>(expected.getString("mood")), mood, name)
            assertEquals(expected.getString("pose"), AnkiquestMood.pose(mood, streak).id, name)
        }
    }

    @Test
    fun `every shared stage matches`() {
        // The stage starts are the shared ones, in order, and each boundary case lands in its stage.
        val stages = fixtures.getJSONObject("stages")
        val starts = stages.getJSONArray("starts").objects().map { named<Stage>(it.getString("stage")) to it.getInt("from_percent") }
        assertEquals(Stage.entries.map { it to it.percent }, starts)
        for (case in stages.getJSONArray("cases").objects()) {
            val stage = Stage.of(case.getLong("time_ms"), case.getInt("streak_minutes"))
            assertEquals(named<Stage>(case.getString("expected")), stage, case.toString())
        }
    }

    @Test
    fun `a review after a freeze keeps Aki frozen`() {
        // hill's report: one review after a freeze made Aki hopeful at once.
        val day = Stage.of(30_000, 20)
        assertEquals(Mood.FROZEN_1, AnkiquestMood.of(State.PROTECTED, 1, day, 10, History(frozenDays = 1), Goal.OPEN))
    }

    @Test
    fun `the shared moods cover every mood`() {
        val covered = cases("moods").map { named<Mood>(it.getJSONObject("expected").getString("mood")) }.toSet()
        assertEquals(Mood.entries.toSet(), covered)
    }

    @Test
    fun `every shared frozen run matches`() {
        for (case in cases("frozen_run")) {
            assertEquals(case.getInt("expected"), AnkiquestMood.frozenRun(case.optJSONArray("heatmap")), case.getString("name"))
        }
    }

    @Test
    fun `every shared days-away run matches`() {
        for (case in cases("away_run")) {
            assertEquals(case.getInt("expected"), AnkiquestMood.awayRun(case.optJSONArray("heatmap")), case.getString("name"))
        }
    }

    @Test
    fun `the big widget rotates only within today's mood`() {
        for (mood in Mood.entries) {
            for (streak in listOf(0, 1, 7, 30, 100, 365)) {
                val poses = AnkiquestMood.poses(mood, streak)
                assertEquals(AnkiquestMood.pose(mood, streak), poses.first(), "$mood $streak")
                if (mood != Mood.FIRE || streak < 100) {
                    assertEquals(1, poses.size, "$mood $streak")
                }
            }
        }
        assertEquals(listOf(AnkiquestPose.STREAK_LEGEND, AnkiquestPose.STREAK_MILESTONE), AnkiquestMood.poses(Mood.FIRE, 365))
    }

    @Test
    fun `the big pose stays all day and changes between days`() {
        val day = 86_400_000L
        val today = 20_000 * day + 5 * 3_600_000
        val pose = { endsAt: Long -> AnkiquestMood.bigPose(Mood.FIRE, 120, endsAt) }
        assertEquals(
            setOf(AnkiquestPose.STREAK_LEGEND, AnkiquestPose.STREAK_MILESTONE),
            setOf(pose(today), pose(today + day)),
            "two days in a row show both poses",
        )
    }

    @Test
    fun `the flame is lit only once today counts`() {
        val expected = cases("flames").associate { named<Mood>(it.getString("mood")) to named<AnkiquestMood.Flame>(it.getString("flame")) }
        assertEquals(expected, Mood.entries.associateWith(AnkiquestMood::flame))
    }

    @Test
    fun `the line under the number nudges until today counts`() {
        assertEquals("36 days to 100", AnkiquestMood.line(targetContext, AnkiquestMood.Flame.LIT, 64))
        val nudge = "Study today to keep it"
        assertEquals(nudge, AnkiquestMood.line(targetContext, AnkiquestMood.Flame.UNLIT, 64))
        assertEquals(nudge, AnkiquestMood.line(targetContext, AnkiquestMood.Flame.ICY, 64))
        assertEquals(nudge, AnkiquestMood.line(targetContext, AnkiquestMood.Flame.UNLIT, 1))
        assertNull(AnkiquestMood.line(targetContext, AnkiquestMood.Flame.NONE, 64))
        assertNull(AnkiquestMood.line(targetContext, AnkiquestMood.Flame.UNLIT, 0))
    }

    @Test
    fun `the next milestone counts down`() {
        assertEquals("36 days to 100", AnkiquestMood.milestone(targetContext, 64))
        assertNull(AnkiquestMood.milestone(targetContext, 0))
    }

    @Test
    fun `streak colours keep text readable`() {
        val ink = targetContext.getColor(R.color.aq_heat_ink)
        val gold = targetContext.getColor(R.color.aq_heat_number)
        for (heat in Heat.entries) {
            for (background in listOf(heat.top, heat.bottom).map(targetContext::getColor)) {
                assertTrue(ColorUtils.calculateContrast(ink, background) >= AA_TEXT, "$heat text")
                assertTrue(ColorUtils.calculateContrast(gold, background) >= AA_LARGE, "$heat number")
            }
        }
    }

    @Test
    @Config(sdk = [33], qualifiers = "notnight")
    fun `the widget flames stand out on the light card`() = assertFlames()

    @Test
    @Config(sdk = [33], qualifiers = "night")
    fun `the widget flames stand out on the dark card`() = assertFlames()

    private fun assertFlames() {
        val card = targetContext.getColor(R.color.ankiquest_widget_bg) or OPAQUE
        val flames =
            listOf(
                R.color.ankiquest_streak_flame_1,
                R.color.ankiquest_streak_flame_7,
                R.color.ankiquest_streak_flame_30,
                R.color.ankiquest_streak_flame_100,
                R.color.ankiquest_streak_flame_365,
                R.color.ankiquest_streak_warm,
            )
        for (flame in flames) {
            val contrast = ColorUtils.calculateContrast(targetContext.getColor(flame), card)
            assertTrue(contrast >= AA_LARGE, "${targetContext.resources.getResourceEntryName(flame)} is $contrast:1")
        }
    }

    @Test
    fun `the heatmap companion shows today's mood`() {
        val now = TimeManager.time.intTimeMS()
        targetContext.sharedPrefs().edit {
            putString(Ankiquest.PREF_URL, "https://study.example.test")
            putString(Ankiquest.PREF_USER, "hill")
            putString(Ankiquest.PREF_TOKEN, "test-token")
        }
        val today = JSONObject().put("starts_at", now - HOUR).put("reviews", 0).put("streak_minutes", 10)
        AnkiquestDay.remember(
            JSONObject()
                .put("streak", 12)
                .put("streak_state", "pending")
                .put("day_ends_at", now + HOUR)
                .put("today", today),
        )

        val view = ReviewHeatmapView(ContextThemeWrapper(targetContext, CommonR.style.Theme_AnkiDroid))
        val aki = view.findViewById<ImageView>(R.id.review_heatmap_aki)
        assertTrue(aki.isVisible)
        val shown = assertNotNull((aki.drawable as? BitmapDrawable)?.bitmap)
        val expected = AnkiquestCompanion.bitmap(targetContext, AnkiquestMood.pose(Mood.SAD, 12), aki.layoutParams.width)
        assertSame(expected, shown, "the chosen companion's pack draws today's sad pose")
    }

    private companion object {
        /** WCAG 2 AA contrast for normal text, and for large text and graphics. */
        const val AA_TEXT = 4.5
        const val AA_LARGE = 3.0
        const val OPAQUE = 0xFF000000.toInt()
        const val HOUR = 3_600_000L
    }
}
