// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.StaticLayout
import android.text.TextPaint
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DimenRes
import androidx.annotation.DrawableRes
import androidx.annotation.LayoutRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.ColorUtils
import com.ichi2.anki.common.time.TimeManager
import org.ankiquest.AnkiquestDay.State
import org.ankiquest.ui.R
import org.json.JSONArray
import org.json.JSONObject
import java.text.NumberFormat
import kotlin.math.roundToInt

/**
 * Your own streak as one big number with the companion, like a daily check-in.
 * It reads your row of the leaderboard the poll already downloads, kept current between polls by the
 * profile each upload answers with, so it costs no extra request.
 */
open class AnkiquestStreakWidget : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        AnkiquestHost.current.schedule(context)
        AnkiquestHost.current.refreshNow(context)
    }

    override fun onEnabled(context: Context) {
        AnkiquestHost.current.schedule(context)
    }

    /** Before Android 12 a resized widget keeps its layout until it is drawn again for its new size. */
    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) AnkiquestWidget.redrawStreaks(context)
    }

    /**
     * Like Duolingo's: a tiny face and number at 1x1, the companion beside the number at 2x2, a big
     * companion from 3x3 up, and from about 4x5 a giant number under a companion that fills the card.
     */
    enum class Size(
        @LayoutRes val layout: Int,
        val minWidthDp: Float,
        val minHeightDp: Float,
    ) {
        SMALL(R.layout.widget_ankiquest_streak_small, 0f, 0f),
        MEDIUM(R.layout.widget_ankiquest_streak, 100f, 90f),
        LARGE(R.layout.widget_ankiquest_streak_large, 200f, 220f),
        HUGE(R.layout.widget_ankiquest_streak_huge, 300f, 380f),
        ;

        companion object {
            /** The largest layout that fits a widget of [widthDp] x [heightDp]. */
            fun fitting(
                widthDp: Float,
                heightDp: Float,
            ): Size = entries.last { widthDp >= it.minWidthDp && heightDp >= it.minHeightDp }
        }
    }

    /** Separate picker entries share data and sizing, while keeping the existing card as the default. */
    enum class Style(
        val provider: Class<out AppWidgetProvider>,
    ) {
        // Each style is drawn by the provider under its quest-25 name, where placed widgets live.
        // TODO(quest-28): remove; quest-25 compatibility, kept for quest-26 and quest-27
        CARD(AnkiquestQuest25.provider(AnkiquestStreakWidget::class.java)),
        TRANSPARENT(AnkiquestQuest25.provider(AnkiquestClearStreakWidget::class.java)),
        ;

        @LayoutRes
        fun layout(size: Size): Int =
            if (this == CARD) {
                size.layout
            } else {
                when (size) {
                    Size.SMALL -> R.layout.widget_ankiquest_streak_small_clear
                    Size.MEDIUM -> R.layout.widget_ankiquest_streak_clear
                    Size.LARGE -> R.layout.widget_ankiquest_streak_large_clear
                    Size.HUGE -> R.layout.widget_ankiquest_streak_huge_clear
                }
            }
    }

    companion object {
        /**
         * Largest companion bitmap edge, the size the streak poses are exported at (AnkiQuest/AnkiQuest-Desktop#253).
         * One such ARGB bitmap is 4 MiB, under the RemoteViews bitmap limit (screen width x height x 4 x 1.5)
         * of a 720 x 1280 screen.
         */
        private const val COMPANION_MAX_PX = 1024

        /** The small layouts' companion edge (`widget_ankiquest_streak_small.xml`). */
        private const val SMALL_COMPANION_DP = 20

        /**
         * The flame beside the number grows and deepens in colour with the streak. Before today counts
         * it is grey, or icy blue after a freeze, at the same size.
         */
        private enum class StreakTier(
            val days: Int,
            @DrawableRes val lit: Int,
            @DrawableRes val unlit: Int,
            @DrawableRes val icy: Int,
        ) {
            START(1, R.drawable.ankiquest_streak_tier_1, R.drawable.ankiquest_streak_unlit_1, R.drawable.ankiquest_streak_icy_1),
            WEEK(7, R.drawable.ankiquest_streak_tier_7, R.drawable.ankiquest_streak_unlit_7, R.drawable.ankiquest_streak_icy_7),
            MONTH(30, R.drawable.ankiquest_streak_tier_30, R.drawable.ankiquest_streak_unlit_30, R.drawable.ankiquest_streak_icy_30),
            HUNDRED(
                100,
                R.drawable.ankiquest_streak_tier_100,
                R.drawable.ankiquest_streak_unlit_100,
                R.drawable.ankiquest_streak_icy_100,
            ),
            YEAR(
                365,
                R.drawable.ankiquest_streak_tier_365,
                R.drawable.ankiquest_streak_unlit_365,
                R.drawable.ankiquest_streak_icy_365,
            ),
            ;

            /** The drawable for [flame], or null for no flame. */
            @DrawableRes
            fun drawable(flame: AnkiquestMood.Flame): Int? =
                when (flame) {
                    AnkiquestMood.Flame.NONE -> null
                    AnkiquestMood.Flame.LIT -> lit
                    AnkiquestMood.Flame.UNLIT -> unlit
                    AnkiquestMood.Flame.ICY -> icy
                }
        }

        /** XML variants keep tint and pending alpha compatible with RemoteViews on Android 7. */
        private enum class Tone(
            @ColorRes val color: Int,
            @LayoutRes val ring: Int,
            @LayoutRes val pendingRing: Int,
            @LayoutRes val meter: Int,
            @LayoutRes val pendingMeter: Int,
        ) {
            WARM(
                R.color.ankiquest_streak_warm,
                R.layout.widget_ankiquest_streak_ring_warm,
                R.layout.widget_ankiquest_streak_ring_warm_pending,
                R.layout.widget_ankiquest_streak_meter_warm,
                R.layout.widget_ankiquest_streak_meter_warm_pending,
            ),
            AMBER(
                R.color.ankiquest_streak_amber,
                R.layout.widget_ankiquest_streak_ring_amber,
                R.layout.widget_ankiquest_streak_ring_amber_pending,
                R.layout.widget_ankiquest_streak_meter_amber,
                R.layout.widget_ankiquest_streak_meter_amber_pending,
            ),
            BLUE(
                R.color.ankiquest_streak_blue,
                R.layout.widget_ankiquest_streak_ring_blue,
                R.layout.widget_ankiquest_streak_ring_blue_pending,
                R.layout.widget_ankiquest_streak_meter_blue,
                R.layout.widget_ankiquest_streak_meter_blue_pending,
            ),
            GRAY(
                R.color.ankiquest_streak_gray,
                R.layout.widget_ankiquest_streak_ring_gray,
                R.layout.widget_ankiquest_streak_ring_gray_pending,
                R.layout.widget_ankiquest_streak_meter_gray,
                R.layout.widget_ankiquest_streak_meter_gray_pending,
            ),
        }

        /**
         * The last own profile when it is for the study day of [entry], for what the leaderboard row
         * does not say: the goal, streak history and available freezes.
         */
        private fun sameDay(
            entry: JSONObject?,
            now: Long,
        ): JSONObject? {
            // An ended day's goal and frozen days say nothing about today.
            val dayEndsAt = entry?.optLong("day_ends_at")?.takeIf { it > now } ?: return null
            val last = runCatching { AnkiquestIcon.lastKnown() }.getOrNull() ?: return null
            return last.takeIf { it.optLong("day_ends_at") == dayEndsAt }
        }

        /** What the streak widget shows of [profile]; when it changes, the widget is drawn again. */
        fun streakShown(
            profile: JSONObject,
            now: Long,
        ): List<Any> {
            val row = AnkiquestWidget.ownRow(profile, null)
            val history = AnkiquestMood.history(profile, now)
            return listOf(
                row.optLong("streak"),
                AnkiquestBoards.streakState(row),
                row.optLong("today_minutes"),
                row.optLong("streak_minutes"),
                row.optLong("day_ends_at"),
                profile.optJSONObject("goal")?.toString().orEmpty(),
                history.frozenDays,
                history.daysAway,
                AnkiquestDebug.current().rules.freezePending(history),
            )
        }

        /** Draws your row of [board] into every placed streak widget; null means not configured. */
        fun render(
            context: Context,
            board: JSONArray?,
        ) {
            val manager = getAppWidgetManager(context) ?: return
            for (style in Style.entries) {
                renderStyle(context, board, manager, style)
            }

            // A drawn day is wrong once it ends: draw the next one then, not at the next periodic poll.
            val placed = Style.entries.any { manager.getAppWidgetIds(ComponentName(context, it.provider))?.isNotEmpty() == true }
            val endsAt = board?.let { mine(it, HomeAccount.current()?.user) }?.optLong("day_ends_at") ?: 0
            if (placed && endsAt > 0) {
                AnkiquestHost.current.refreshAt(context, endsAt)
            }
        }

        private fun renderStyle(
            context: Context,
            board: JSONArray?,
            manager: AppWidgetManager,
            style: Style,
        ) {
            val ids = manager.getAppWidgetIds(ComponentName(context, style.provider)) ?: return
            if (ids.isEmpty()) {
                return
            }
            val player = HomeAccount.current()?.user
            for (id in ids) {
                // Each widget's own size decides how large its companion is decoded.
                val options = manager.getAppWidgetOptions(id)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    // The launcher picks the layout for each size itself, also while resizing.
                    val views =
                        RemoteViews(
                            Size.entries.associate { size ->
                                val layout = views(context, board, player, size, style = style, options = options)
                                SizeF(size.minWidthDp, size.minHeightDp) to layout
                            },
                        )
                    manager.updateAppWidget(id, views)
                    continue
                }

                val size =
                    Size.fitting(
                        options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 110).toFloat(),
                        options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 110).toFloat(),
                    )
                manager.updateAppWidget(id, views(context, board, player, size, style = style, options = options))
            }
        }

        fun views(
            context: Context,
            board: JSONArray?,
            player: String?,
            size: Size = Size.MEDIUM,
            now: Long = TimeManager.time.intTimeMS(),
            style: Style = Style.CARD,
            options: Bundle? = null,
        ): RemoteViews {
            val language = AnkiquestLanguage.context(context)
            val views = RemoteViews(context.packageName, style.layout(size))
            val me = board?.let { mine(it, player) }
            // The collection can secure today before the board reflects it.
            val own = player != null && player == HomeAccount.current()?.user
            val ownDay = if (own) AnkiquestDay.own(now) else null
            val row = me?.let(AnkiquestDay.Server::ownRow)
            val day = ownDay ?: AnkiquestDay.judge(row, emptyList(), now)
            val streak = if (ownDay == null) me?.optInt("streak") else ownDay.streak
            val state = day?.label ?: AnkiquestDay.State.UNKNOWN
            val numbers = NumberFormat.getIntegerInstance(AnkiquestLanguage.locale())
            val number = streak?.let { numbers.format(it) } ?: "–"

            // Today's mood, from the same day the status describes: it sets the companion and the flame.
            val profile = if (own) sameDay(me, now) else null
            val goalState = if (profile?.optBoolean("goal_reached") == true) AnkiquestMood.Goal.REACHED else AnkiquestMood.Goal.OPEN
            // Until the server answers for a new day, a counted day carries into it: the streak waits.
            val today = day ?: carriedDay(own, row, now)
            // The night rule and the debug menu's overrides change only the player's own widget.
            val night = if (own) AnkiquestNight.inputs(AnkiquestMood.yesterday(AnkiquestIcon.lastKnown(), now), now) else null
            val debug = if (own) AnkiquestDebug.current() else AnkiquestDebug.Overrides.NONE
            val history = AnkiquestMood.history(profile, now).copy(night = night)
            val mood = AnkiquestMood.today(today, history, goalState, debug)

            // The companion shows the mood when chosen and drawn; otherwise only the flame does.
            val days = (if (day != null) streak else today?.streak) ?: 0
            val pose =
                if (size == Size.LARGE || size == Size.HUGE) {
                    AnkiquestMood.bigPose(mood, days, me?.optLong("day_ends_at")?.takeIf { it > 0 } ?: now, debug)
                } else {
                    AnkiquestMood.todayPose(mood, days, debug)
                }
            val companionVisible = setCompanion(views, context, pose, companionPx(context, size, options))
            views.setTextViewText(R.id.ankiquest_streak_number, number)
            views.setTextViewText(
                R.id.ankiquest_streak_label,
                language.resources.getQuantityString(R.plurals.ankiquest_streak_widget_days, streak ?: 0),
            )
            val verdict =
                when {
                    ownDay != null -> AnkiquestDay.words(language, ownDay)
                    board == null -> language.getString(R.string.ankiquest_widget_unconfigured)
                    me == null -> language.getString(R.string.ankiquest_streak_unknown)
                    else -> AnkiquestWidget.streakLabel(language, me, state)
                }
            // The debug menu's overrides are marked where the status is.
            val status = listOfNotNull(AnkiquestDebug.marker(language, debug), verdict).joinToString(" · ")
            views.setTextViewText(R.id.ankiquest_streak_status, status)
            fitLegacyStatus(views, language, size, status)
            // The flame and the milestone line come from today, so the status follows it too.
            setBigStatus(views, language, size, today)
            val progress = setMinimumProgress(views, language, day, status, size)
            val goal = setGoalProgress(views, language, day, me.takeIf { player == HomeAccount.current()?.user }, now)
            if (style == Style.TRANSPARENT && progress != null) {
                // The same RemoteViews progress keeps a contrasting edge on either wallpaper tone.
                val outline = if (ringed(size)) R.drawable.ankiquest_streak_clear_ring else R.drawable.ankiquest_streak_clear_meter
                views.setInt(R.id.ankiquest_streak_progress, "setBackgroundResource", outline)
                val edge =
                    language.resources.displayMetrics.density
                        .toInt()
                        .coerceAtLeast(1)
                views.setViewPadding(R.id.ankiquest_streak_progress, edge, edge, edge, edge)
            }
            val milestone = setStreakTier(views, language, AnkiquestMood.flame(mood, streak ?: 0), streak, size, number, style)
            if (ringed(size)) {
                val badge = if (companionVisible || progress != null) View.VISIBLE else View.GONE
                views.setViewVisibility(R.id.ankiquest_streak_badge, badge)
            }
            val description = listOfNotNull(status, progress, goal, milestone).distinct().joinToString(" · ")
            views.setContentDescription(
                R.id.ankiquest_streak_root,
                if (streak == null) {
                    description
                } else {
                    language.getString(R.string.ankiquest_streak_description, number, description)
                },
            )
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            if (open != null) {
                views.setOnClickPendingIntent(
                    R.id.ankiquest_streak_root,
                    PendingIntent.getActivity(
                        context,
                        3000 + size.ordinal,
                        open,
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                    ),
                )
            }
            return views
        }

        /** The day after the last counted one for the companion's mood, from your own last day or else from [row]. */
        private fun carriedDay(
            own: Boolean,
            row: AnkiquestDay.Server?,
            now: Long,
        ): AnkiquestDay.Verdict? {
            val mine = if (own) AnkiquestDay.ownCarried(now) else null
            return mine ?: AnkiquestDay.judge(AnkiquestDay.carried(row, now), emptyList(), now)
        }

        /**
         * The companion's picture for [pose], decoded for [pixels] (the small layouts' size when null),
         * so the launcher never upscales it. Hidden for no companion and while no pack shows it;
         * answers whether it shows.
         */
        private fun setCompanion(
            views: RemoteViews,
            context: Context,
            pose: AnkiquestPose,
            pixels: Int?,
        ): Boolean {
            val edge = pixels ?: (SMALL_COMPANION_DP * context.resources.displayMetrics.density).roundToInt()
            val bitmap = AnkiquestCompanion.bitmap(context, pose, edge)
            views.setViewVisibility(R.id.ankiquest_streak_companion, if (bitmap != null) View.VISIBLE else View.GONE)
            if (bitmap != null) {
                views.setImageViewBitmap(R.id.ankiquest_streak_companion, bitmap)
            }
            return bitmap != null
        }

        /** Only the 1x1 face rings the companion with the minimum-time progress; larger layouts draw a bar. */
        private fun ringed(size: Size) = size == Size.SMALL

        /** The layout's largest companion; the 1x1 face keeps its drawable. */
        @DimenRes
        private fun companionDimen(size: Size): Int? =
            when (size) {
                Size.MEDIUM -> R.dimen.ankiquest_streak_companion_medium
                Size.LARGE -> R.dimen.ankiquest_streak_companion_large
                Size.HUGE -> R.dimen.ankiquest_streak_companion_huge
                Size.SMALL -> null
            }

        /**
         * The companion's largest edge in pixels for [size], or null for the 1x1 face. The square
         * pose fits within the widget's largest width and height from [options] and the layout's limit.
         */
        private fun companionPx(
            context: Context,
            size: Size,
            options: Bundle?,
        ): Int? {
            val dimen = companionDimen(size) ?: return null
            val density = context.resources.displayMetrics.density
            var edge = context.resources.getDimensionPixelSize(dimen)

            // Launchers report 0 or nothing before the widget is placed.
            val widthDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH) ?: 0
            val heightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT) ?: 0
            for (dp in listOf(widthDp, heightDp)) {
                if (dp > 0) {
                    edge = minOf(edge, (dp * density).roundToInt())
                }
            }
            return edge.coerceAtMost(COMPANION_MAX_PX)
        }

        /**
         * The [flame] and the line under the number. Clears both on reapply when today's mood is
         * unknown, so a cached day that is no longer trustworthy shows neither.
         */
        private fun setStreakTier(
            views: RemoteViews,
            context: Context,
            flame: AnkiquestMood.Flame,
            streak: Int?,
            size: Size,
            number: String,
            style: Style,
        ): String? {
            val current = streak?.takeIf { it > 0 }
            val tier = current?.let { days -> StreakTier.entries.lastOrNull { it.days <= days } }

            // One flame per layout, beside the number on every size, coloured by the day's state.
            val drawable = tier?.drawable(flame)
            views.setTextViewCompoundDrawablesRelative(R.id.ankiquest_streak_number, 0, 0, drawable ?: 0, 0)
            fitLegacyNumber(views, context, size, number, drawable, style)
            if (size == Size.SMALL || size == Size.MEDIUM) {
                return null
            }

            // The line under the number: the next milestone once today counts, until then a nudge.
            val label = current?.let { AnkiquestMood.line(context, flame, it) }
            views.setTextViewText(R.id.ankiquest_streak_milestone, label.orEmpty())
            views.setViewVisibility(R.id.ankiquest_streak_milestone, if (label == null) View.GONE else View.VISIBLE)
            return label
        }

        /**
         * The big layouts' status line. Their lit flame already says that today counts, so a counted
         * day keeps only what the flame cannot say: that the server does not have it yet. [day] is
         * the one the flame shows, carried from yesterday until the server answers.
         */
        private fun setBigStatus(
            views: RemoteViews,
            context: Context,
            size: Size,
            day: AnkiquestDay.Verdict?,
        ) {
            if (size != Size.LARGE && size != Size.HUGE) {
                return
            }
            val id = R.id.ankiquest_streak_status
            if (day?.awaitingUpload == true) {
                views.setTextViewText(id, context.getString(R.string.ankiquest_streak_unsent))
            }
            views.setViewVisibility(id, if (day?.met == true && !day.awaitingUpload) View.GONE else View.VISIBLE)
        }

        /** Android 7 lacks native autosizing; fit the guaranteed minimum widget width there. */
        private fun fitLegacyNumber(
            views: RemoteViews,
            context: Context,
            size: Size,
            number: String,
            @DrawableRes flame: Int?,
            style: Style,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                return
            }
            val (widthDp, heightDp, textSp) =
                when (size) {
                    Size.SMALL -> Triple(49f, 20f, 20f)
                    // The 2x2 number column: its widest box (ankiquest_streak_number_medium) above both meters.
                    Size.MEDIUM -> Triple(48f, 40f, 20f)
                    Size.LARGE -> Triple(168f, 54f, 72f)
                    Size.HUGE -> Triple(252f, 140f, 120f)
                }
            val metrics = context.resources.displayMetrics
            val paint =
                Paint().apply {
                    typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
                    textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, textSp, metrics)
                }
            val flameWidth = flame?.let { AppCompatResources.getDrawable(context, it)?.intrinsicWidth } ?: 0
            val available = widthDp * metrics.density - flameWidth
            // The transparent compact layouts reserve two more dp for the outlined goal meter.
            val height = heightDp - if (style == Style.TRANSPARENT && (size == Size.SMALL || size == Size.MEDIUM)) 2f else 0f
            val scale = minOf(1f, available / paint.measureText(number), height * metrics.density / paint.fontSpacing)
            views.setTextViewTextSize(R.id.ankiquest_streak_number, TypedValue.COMPLEX_UNIT_PX, paint.textSize * scale)
        }

        /** Before native autosizing, keep the complete status in the compact layout's minimum space. */
        private fun fitLegacyStatus(
            views: RemoteViews,
            context: Context,
            size: Size,
            status: String,
        ) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O || size != Size.MEDIUM) return
            val metrics = context.resources.displayMetrics
            val width = (84 * metrics.density).toInt()
            val height = (28 * metrics.density).toInt()
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
            var lower = metrics.density
            var upper = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 11f, metrics)
            repeat(10) {
                val candidate = (lower + upper) / 2
                paint.textSize = candidate
                val layout =
                    StaticLayout.Builder
                        .obtain(status, 0, status.length, paint, width)
                        .setIncludePad(false)
                        .build()
                if (layout.height <= height && layout.lineCount <= 3) lower = candidate else upper = candidate
            }
            views.setTextViewTextSize(R.id.ankiquest_streak_status, TypedValue.COMPLEX_UNIT_PX, lower)
        }

        /** Use the same current day that supplies the widget's status. */
        private fun setMinimumProgress(
            views: RemoteViews,
            context: Context,
            day: AnkiquestDay.Verdict?,
            status: String,
            size: Size,
        ): String? {
            val id = R.id.ankiquest_streak_progress
            val container = R.id.ankiquest_streak_meter
            val tone =
                when {
                    day?.label == State.STUDIED || day?.label == State.UNVERIFIED -> Tone.WARM
                    day?.label == State.PROTECTED -> Tone.BLUE
                    (day?.streak ?: 0) > 0 -> Tone.AMBER
                    else -> Tone.GRAY
                }
            val pending = day != null && !day.confirmed && day.unsent > 0
            val layout =
                when {
                    ringed(size) && pending -> tone.pendingRing
                    ringed(size) -> tone.ring
                    pending -> tone.pendingMeter
                    else -> tone.meter
                }
            views.removeAllViews(container)
            views.addView(container, RemoteViews(context.packageName, layout))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // A counted day keeps its flame colour; other tones take a little of the wallpaper accent.
                val base = context.getColor(tone.color)
                val color =
                    if (tone == Tone.WARM) {
                        base
                    } else {
                        ColorUtils.blendARGB(base, context.getColor(android.R.color.system_accent1_500), 0.12f)
                    }
                views.setColorStateList(id, "setProgressTintList", ColorStateList.valueOf(color))
                val track = ColorUtils.blendARGB(context.getColor(R.color.ankiquest_widget_bg), color, 0.35f)
                views.setColorStateList(id, "setProgressBackgroundTintList", ColorStateList.valueOf(track))
            }
            if (day == null || day.label == AnkiquestDay.State.UNKNOWN || day.streakMinutes <= 0) {
                views.setViewVisibility(id, View.GONE)
                views.setViewVisibility(container, View.GONE)
                return null
            }
            val reached = day.met || day.label == AnkiquestDay.State.PROTECTED
            val minutes = if (reached) day.streakMinutes else day.minutes.coerceIn(0, day.streakMinutes)
            views.setProgressBar(id, day.streakMinutes, minutes, false)
            views.setViewVisibility(id, View.VISIBLE)
            views.setViewVisibility(container, View.VISIBLE)
            return if (reached) status else context.getString(R.string.ankiquest_streak_short, minutes, day.streakMinutes)
        }

        /** Only the configured account's unexpired profile can supply this optional second meter. */
        private fun setGoalProgress(
            views: RemoteViews,
            context: Context,
            day: AnkiquestDay.Verdict?,
            entry: JSONObject?,
            now: Long,
        ): String? {
            val id = R.id.ankiquest_streak_goal
            views.setViewVisibility(id, View.GONE)
            if (day?.met != true) return null
            val endsAt = entry?.optLong("day_ends_at")?.takeIf { it > now } ?: return null
            val last = AnkiquestIcon.lastKnown()?.takeIf { it.optLong("day_ends_at") == endsAt } ?: return null
            val goal = last.optJSONObject("goal") ?: return null
            val reached = goal.optBoolean("reached")
            val mode = goal.optString("mode")
            val maximum: Int
            val progress: Int
            val label: String
            if (mode == "backlog") {
                // Backlog progress is unknown until the client reports completion; do not invent a count.
                if (!reached) return null
                maximum = 1
                progress = 1
                label = context.getString(R.string.aq_goal_done_title)
            } else {
                if (mode != "cards" && mode != "minutes") return null
                maximum = goal.optInt("value").takeIf { it > 0 } ?: return null
                if (goal.isNull("progress") && !reached) return null
                progress = if (reached) maximum else goal.optInt("progress").coerceIn(0, maximum)
                val format = if (mode == "cards") R.string.aq_goal_progress_cards else R.string.aq_goal_progress_minutes
                label = context.getString(R.string.aq_goal_daily, context.getString(format, progress, maximum))
            }
            views.setProgressBar(id, maximum, progress, false)
            views.setViewVisibility(id, View.VISIBLE)
            return label
        }

        private fun mine(
            board: JSONArray,
            player: String?,
        ): JSONObject? =
            (0 until board.length())
                .map { board.getJSONObject(it) }
                .firstOrNull { player != null && it.optString("user") == player }
    }
}
