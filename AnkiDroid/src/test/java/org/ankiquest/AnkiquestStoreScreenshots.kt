// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.app.Activity
import android.appwidget.AppWidgetHostView
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.widget.RemoteViewsCompat
import com.ichi2.anki.ThemeConfig
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import io.mockk.every
import io.mockk.mockkObject
import org.ankiquest.ui.R
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import kotlin.math.roundToInt
import android.R as AndroidR

/**
 * The phone screenshots of the store listing (`fastlane/metadata/android/en-US/images/phoneScreenshots/`):
 * the banner's screens and the streak and Friends widgets on a home screen, with the same samples,
 * in dark mode. Google Play refuses a screenshot whose long side is more than twice its short side,
 * so they are 1080x1920 (9:16).
 *
 * Skipped unless `-PstoreListing -Ptheme=dark` is given. `.github/workflows/ankiquest_store_screenshots.yml`
 * records them; `docs/fdroid/README.md` says how to update the listing.
 */
class AnkiquestStoreScreenshots : AnkiquestBannerScreenshots() {
    override fun wanted(): Boolean =
        java.lang.Boolean.getBoolean("screenshot.store") && theme == ThemeConfig.DARK && device == DeviceConfig.PHONE

    override fun applyDeviceConfig() {
        // 360x640dp at three times the density is 1080x1920: the banner's width, so screens lay out the same.
        RuntimeEnvironment.setQualifiers("w360dp-h640dp-port-night-xxhdpi")
    }

    override fun applyThemeConfig() {
        super.applyThemeConfig()
        // The listing's file names carry no theme.
        fileNamePrefix = ""
    }

    override fun capture(scene: Scene) = captureScreen(scene.store)

    /** A big streak with Anki-tan above a smaller one with Aki, still short of today's minutes. */
    @Test
    fun streakWidget() {
        TimeManager.resetWith(MockTime(NOW))
        mockkObject(AnkiquestCompanion)
        val big =
            drawnWith(ANKI_TAN) {
                val row = JSONArray().put(streakRow(72, minutes = 15))
                AnkiquestStreakWidget.views(targetContext, row, SAMPLE, AnkiquestStreakWidget.Size.HUGE)
            }
        val small =
            drawnWith(AnkiquestCompanion.Choice.AKI) {
                AnkiquestStreakWidget.views(targetContext, JSONArray().put(streakRow(23, minutes = 6)), SAMPLE)
            }
        val (drawnBig) = homeScreen(big to HUGE_DP, small to MEDIUM_DP)
        captureScreen("3_streak_widget")
        check(drawnBig.findViewById<TextView>(R.id.ankiquest_streak_number).text.toString() == "72")
    }

    /** Lucía's transparent streak widget with Ankilope above the Friends widget's week board. */
    @Test
    fun friendsWidget() {
        social()
        mockkObject(AnkiquestCompanion)
        val board = board()
        for (i in 0 until board.length()) {
            board.getJSONObject(i).put("day_ends_at", NOW + DAY_LEFT)
        }
        val (streak, friends) =
            drawnWith(ANKILOPE) {
                val week = AnkiquestWidget.forPeriod(board, "week", identity.user)
                val list = AnkiquestWidget.layout(targetContext, week, NOW, offline = false, widgetId = WIDGET_ID)
                RemoteViewsCompat.setRemoteAdapter(
                    targetContext,
                    list,
                    WIDGET_ID,
                    R.id.ankiquest_widget_list,
                    AnkiquestWidget.collection(targetContext, week),
                )
                val clear =
                    AnkiquestStreakWidget.views(
                        targetContext,
                        board,
                        "lucia",
                        AnkiquestStreakWidget.Size.LARGE,
                        style = AnkiquestStreakWidget.Style.TRANSPARENT,
                    )
                clear to list
            }
        val (_, drawnFriends) = homeScreen(streak to LARGE_DP, friends to FRIENDS_DP)
        captureScreen("4_friends_widget")
        // Every player, and the line saying why others are missing, which the list keeps a slot for.
        val rows = drawnFriends.findViewById<ListView>(R.id.ankiquest_widget_list).count
        check(rows >= board.length()) { "$rows rows for ${board.length()} players" }
    }

    /** Draws [views] with [companion] as the player's companion. */
    private fun <T> drawnWith(
        companion: AnkiquestCompanion.Choice,
        views: () -> T,
    ): T {
        every { AnkiquestCompanion.choice(any()) } returns companion
        return views()
    }

    /** [widgets] with their heights in dp, stacked on a dark wallpaper as a launcher places them. */
    private fun homeScreen(vararg widgets: Pair<RemoteViews, Int>): List<View> {
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        saveControllerForCleanup(controller)
        val activity = controller.get()
        // A launcher draws no title bar over the wallpaper.
        activity.setTheme(AndroidR.style.Theme_DeviceDefault_NoActionBar)
        val density = activity.resources.displayMetrics.density

        fun px(dp: Int) = (dp * density).roundToInt()

        val screen =
            LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(WALLPAPER_TOP, WALLPAPER_BOTTOM))
            }
        widgets.forEachIndexed { i, (views, height) ->
            // A launcher's host view as parent, so the Friends widget's list gets its rows.
            val host = FrameLayout(activity)
            host.addView(views.apply(activity, AppWidgetHostView(activity)))
            val params =
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(height)).apply {
                    marginStart = px(SIDE_DP)
                    marginEnd = px(SIDE_DP)
                    if (i > 0) {
                        topMargin = px(GAP_DP)
                    }
                }
            screen.addView(host, params)
        }
        activity.setContentView(screen)
        controller.start().resume().visible()
        advanceRobolectricLooper()
        return widgets.indices.map { (screen.getChildAt(it) as FrameLayout).getChildAt(0) }
    }

    /** A widget player's row: [streak] days, with [minutes] of today's ten studied. */
    private fun streakRow(
        streak: Int,
        minutes: Int,
    ): JSONObject =
        JSONObject()
            .put("user", SAMPLE)
            .put("display", SAMPLE)
            .put("streak", streak)
            .put("streak_state", if (minutes >= STREAK_MINUTES) "studied" else "pending")
            .put("today_reviews", minutes * REVIEWS_PER_MINUTE)
            .put("today_minutes", minutes)
            .put("streak_minutes", STREAK_MINUTES)
            .put("day_ends_at", NOW + DAY_LEFT)

    private companion object {
        val ANKI_TAN = AnkiquestCompanion.Choice("anki_tan")
        val ANKILOPE = AnkiquestCompanion.Choice("ankilope")

        /** A player who is not the signed-in one, so the widget reads the row and not the collection. */
        const val SAMPLE = "sample"
        const val STREAK_MINUTES = 10
        const val REVIEWS_PER_MINUTE = 6
        const val DAY_LEFT = 8 * 60 * 60 * 1000L
        const val WIDGET_ID = 1

        /** Widget heights in dp, each above its layout's minimum in [AnkiquestStreakWidget.Size]. */
        const val HUGE_DP = 380
        const val MEDIUM_DP = 140
        const val LARGE_DP = 230
        const val FRIENDS_DP = 320

        /** Launcher margins in dp. */
        const val SIDE_DP = 24
        const val GAP_DP = 24

        /** A dark wallpaper, lighter at the top left. */
        const val WALLPAPER_TOP = 0xFF1E2030.toInt()
        const val WALLPAPER_BOTTOM = 0xFF151B2B.toInt()
    }
}
