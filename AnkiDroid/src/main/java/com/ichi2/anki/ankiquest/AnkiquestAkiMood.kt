// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import com.ichi2.anki.ankiquest.AnkiquestAki.Card
import com.ichi2.anki.ankiquest.AnkiquestAki.Message
import com.ichi2.anki.ankiquest.AnkiquestMood.Goal
import com.ichi2.anki.common.time.TimeManager
import org.json.JSONObject

/** Aki's mood on Home today; the collection, not the server, says whether cards are still due. */
internal fun AnkiquestAki.mood(
    local: HomeLocal?,
    profile: JSONObject?,
    now: Long = TimeManager.time.intTimeMS(),
): Card {
    val goal = local?.goal
    val day =
        if (goal == null) {
            AnkiquestDay.judge(AnkiquestDay.Server.profile(profile), emptyList(), now)
        } else {
            goal.withServerDay(profile, now).streakDay
        }

    // The pose only uses facts from the profile for today's study day.
    val current = profile?.takeIf { day != null && it.optLong("day_ends_at") > now }
    val reached = if (current?.optJSONObject("goal")?.optBoolean("reached") == true) Goal.REACHED else Goal.OPEN
    val night = AnkiquestNight.inputs(AnkiquestMood.yesterday(profile, now), now)
    val mood = AnkiquestMood.today(day, AnkiquestMood.history(current, now).copy(night = night), reached)
    return Card(mood, day?.streak ?: 0, message(mood, local, day))
}

internal fun message(
    mood: AnkiquestMood.Mood,
    local: HomeLocal?,
    day: AnkiquestDay.Verdict?,
): Message {
    // Before any study, a streak waiting for today, or kept by a freeze, comes before anything
    // about the decks. The mood stays sad or frozen for a while after study starts; the words don't.
    val reviewed = (day?.reviews ?: 0) > 0
    if (!reviewed && mood == AnkiquestMood.Mood.SAD && (day?.streak ?: 0) > 0) {
        return Message.WAITING
    }
    if (!reviewed && mood in frozen) {
        return Message.FREEZE
    }

    // Otherwise the decks decide: all done after real study, or cards still due.
    if (reviewed && local?.decks?.isNotEmpty() == true && local.decks.all { it.due == 0 }) {
        return Message.CELEBRATE
    }
    if ((local?.focus?.due ?: 0) > 0) {
        return Message.REVIEW
    }
    if (mood == AnkiquestMood.Mood.FIRE) {
        return Message.STREAK
    }
    return Message.WELCOME
}

private val frozen =
    setOf(AnkiquestMood.Mood.FREEZE, AnkiquestMood.Mood.FROZEN_1, AnkiquestMood.Mood.FROZEN_2, AnkiquestMood.Mood.FROZEN_3)
