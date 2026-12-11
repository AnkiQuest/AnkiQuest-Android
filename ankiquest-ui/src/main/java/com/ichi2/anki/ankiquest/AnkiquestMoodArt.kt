// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.annotation.ColorRes
import com.ichi2.anki.ankiquest.AnkiquestMood.Flame
import com.ichi2.anki.ankiquest.AnkiquestMood.Goal
import com.ichi2.anki.ankiquest.AnkiquestMood.Heat
import com.ichi2.anki.ankiquest.AnkiquestMood.Mood
import com.ichi2.anki.ankiquest.ui.R

// How the app draws and words AnkiquestMood's rules: the companion's art, the heat colours and the
// lines under the streak number. The rules themselves are in :ankiquest-core.

/**
 * The top of the share picture's and moment card's gradient for this heat. White text on both
 * gradient ends meets WCAG AA (4.5:1); the gold number meets the large-text ratio (3:1).
 */
@get:ColorRes
val Heat.top: Int
    get() =
        when (this) {
            Heat.WARM -> R.color.aq_heat_warm_top
            Heat.HOT -> R.color.aq_heat_hot_top
            Heat.BLAZING -> R.color.aq_heat_blazing_top
            Heat.LEGEND -> R.color.aq_heat_legend_top
        }

/** The bottom of the gradient [top] starts. */
@get:ColorRes
val Heat.bottom: Int
    get() =
        when (this) {
            Heat.WARM -> R.color.aq_heat_warm_bottom
            Heat.HOT -> R.color.aq_heat_hot_bottom
            Heat.BLAZING -> R.color.aq_heat_blazing_bottom
            Heat.LEGEND -> R.color.aq_heat_legend_bottom
        }

/**
 * The companion's pose today for the signed-in player, from what the server and the collection
 * last said: the same mood the streak widget shows.
 */
fun AnkiquestMood.ownPose(now: Long): AnkiquestPose {
    val day = AnkiquestDay.ownCarried(now)
    val debug = AnkiquestDebug.current()
    return todayPose(ownMood(day, now, debug), day?.streak ?: 0, debug)
}

/** The companion settings' status line for protection or days away, as on desktop. */
fun AnkiquestMood.companionLine(
    context: Context,
    now: Long,
): String? {
    val mood = ownMood(AnkiquestDay.ownCarried(now), now, AnkiquestDebug.current())
    val text =
        when (mood) {
            Mood.FREEZE -> R.string.ankiquest_companion_mood_freeze
            Mood.NEGLECTED -> R.string.ankiquest_companion_mood_neglected
            Mood.ABANDONED -> R.string.ankiquest_companion_mood_abandoned
            Mood.DEAD -> R.string.ankiquest_companion_mood_dead
            Mood.LOST -> R.string.ankiquest_companion_mood_lost
            else -> return null
        }
    return context.getString(text)
}

/**
 * The signed-in player's mood for [day]: the kept profile ([AnkiquestIcon.lastKnown]) brings the
 * goal and history while its day is the one judged, and how yesterday ended for the night rule
 * also once its day has ended. The night rule's other inputs come from [AnkiquestNight].
 */
fun AnkiquestMood.ownMood(
    day: AnkiquestDay.Verdict?,
    now: Long,
    debug: AnkiquestDebug.Overrides = AnkiquestDebug.current(),
): Mood {
    // The last profile's goal and frozen days only count while its day is the one judged.
    val kept = AnkiquestIcon.lastKnown()
    val endsAt = AnkiquestDay.last()?.dayEndsAt?.takeIf { it > now }
    val last = kept?.takeIf { endsAt != null && it.optLong("day_ends_at") == endsAt }
    val goal = if (last?.optBoolean("goal_reached") == true) Goal.REACHED else Goal.OPEN
    val night = AnkiquestNight.inputs(yesterday(kept, now), now)
    return today(day, history(last, now).copy(night = night), goal, debug)
}

/** "Debug override", or null while nothing is overridden; Home and the widget show it. */
fun AnkiquestDebug.marker(
    context: Context,
    overrides: AnkiquestDebug.Overrides = current(),
): String? = if (overrides.active) context.getString(R.string.ankiquest_debug_marker) else null

/**
 * "36 days to 100" for the widget, moment cards and share pictures, or null without a streak or
 * past the last milestone. The wording is the `milestone` of streak_moods.json's `pictures` cases.
 */
fun AnkiquestMood.milestone(
    context: Context,
    streak: Int,
): String? {
    if (streak <= 0) {
        return null
    }
    val next = next(streak) ?: return null
    val remaining = next - streak
    return context.resources.getQuantityString(R.plurals.ankiquest_streak_milestone, remaining, remaining, next)
}

/**
 * The line under the streak number for [flame]: the next milestone once today counts, a nudge to
 * study while it does not, or null without a streak. No emoji: the number beside it has the flame.
 */
fun AnkiquestMood.line(
    context: Context,
    flame: Flame,
    streak: Int,
): String? {
    if (streak <= 0) {
        return null
    }
    return when (flame) {
        Flame.NONE -> null
        Flame.LIT -> milestone(context, streak)
        Flame.UNLIT, Flame.ICY -> context.getString(R.string.ankiquest_streak_nudge)
    }
}
