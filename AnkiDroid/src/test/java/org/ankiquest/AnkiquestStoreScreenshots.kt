// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.app.Activity
import android.appwidget.AppWidgetHostView
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.core.widget.RemoteViewsCompat
import com.google.testing.junit.testparameterinjector.TestParameter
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
 * The screenshots of the store listing (`fastlane/metadata/android/en-US/images/`): the banner's
 * screens and the streak and Friends widgets on a home screen, with the same samples, in dark mode,
 * for each [Form] Google Play takes.
 *
 * Skipped unless `-PstoreListing -Ptheme=dark` is given. `.github/workflows/ankiquest_store_screenshots.yml`
 * records them; `docs/fdroid/README.md` says how to update the listing.
 */
class AnkiquestStoreScreenshots : AnkiquestBannerScreenshots() {
    /**
     * A screen Google Play shows screenshots for, with its file name prefix. Play takes 16:9 or 9:16
     * for phones and tablets, each side 1080 to 7680 px for tablets, and refuses a phone screenshot
     * whose long side is more than twice its short side. Foldables need a 1:1 and a 4:3 inner screen
     * and a 10:16 outer screen, each side 960 to 3840 px.
     */
    enum class Form(
        val prefix: String,
        val qualifiers: String,
    ) {
        /** 1080x1920: the banner's 360dp width, so screens lay out the same. */
        PHONE("", "w360dp-h640dp-port-night-xxhdpi"),

        /** 1260x2240: a 7-inch tablet held upright, its smallest width above 600dp. */
        SEVEN_INCH("sevenInch_", "w630dp-h1120dp-port-night-xhdpi"),

        /** 2560x1440: a 10-inch tablet in landscape, 720dp smallest width. */
        TEN_INCH("tenInch_", "w1280dp-h720dp-land-night-xhdpi"),

        /** 1392x1392: a book-style foldable's square inner screen. */
        FOLD_SQUARE("foldSquare_", "w696dp-h696dp-port-night-xhdpi"),

        /** 1856x1392: a foldable's 4:3 inner screen in landscape. */
        FOLD_WIDE("foldWide_", "w928dp-h696dp-land-night-xhdpi"),

        /** 1200x1920: a foldable's 10:16 outer screen. */
        FOLD_OUTER("foldOuter_", "w400dp-h640dp-port-night-xxhdpi"),
    }

    @TestParameter
    lateinit var form: Form

    override fun wanted(): Boolean =
        java.lang.Boolean.getBoolean("screenshot.store") && theme == ThemeConfig.DARK && device == DeviceConfig.PHONE

    override fun applyDeviceConfig() {
        RuntimeEnvironment.setQualifiers(form.qualifiers)
    }

    override fun applyThemeConfig() {
        super.applyThemeConfig()
        // The listing's file names carry the form, not the theme.
        fileNamePrefix = form.prefix
    }

    override fun capture(scene: Scene) = captureScreen(scene.store)

    override val selectsDeck = true

    // Once Today scrolls, it scrolls past the companion and streak line, which would show cut off.
    override fun todayScroll(
        needed: Int,
        header: Int,
    ) = if (needed > 0) maxOf(needed, header) else 0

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

    /**
     * [widgets] with their heights in dp on a dark wallpaper, as a launcher places them: as wide as
     * on the phone, stacked, or side by side in landscape.
     */
    private fun homeScreen(vararg widgets: Pair<RemoteViews, Int>): List<View> {
        val controller = Robolectric.buildActivity(Activity::class.java).create()
        saveControllerForCleanup(controller)
        val activity = controller.get()
        // A launcher draws no title bar over the wallpaper.
        activity.setTheme(AndroidR.style.Theme_DeviceDefault_NoActionBar)
        val density = activity.resources.displayMetrics.density

        fun px(dp: Int) = (dp * density).roundToInt()

        val landscape = activity.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val screen =
            LinearLayout(activity).apply {
                orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(WALLPAPER_TOP, WALLPAPER_BOTTOM))
            }
        widgets.forEachIndexed { i, (views, height) ->
            // A launcher's host view as parent, so the Friends widget's list gets its rows.
            val host = FrameLayout(activity)
            host.addView(views.apply(activity, AppWidgetHostView(activity)))
            val params =
                LinearLayout.LayoutParams(px(WIDGET_DP), px(height)).apply {
                    if (i > 0 && landscape) {
                        marginStart = px(GAP_DP)
                    } else if (i > 0) {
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

        /** A widget's width in dp: the phone's 360dp less 24dp on each side. */
        const val WIDGET_DP = 312

        /** The launcher's space between widgets in dp. */
        const val GAP_DP = 24

        /** A dark wallpaper, lighter at the top left. */
        const val WALLPAPER_TOP = 0xFF1E2030.toInt()
        const val WALLPAPER_BOTTOM = 0xFF151B2B.toInt()
    }
}
