// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit
import com.ichi2.anki.ankiquest.AnkiquestMood.Night
import com.ichi2.anki.ankiquest.AnkiquestMood.Yesterday
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The night rule's inputs from the collection ([AnkiquestMood.Night]): the study day's rollover hour
 * and the local time of the first review on each recent studied day. The upload reads them from the
 * collection and keeps them, so the streak widget and the launcher icon, which cannot wait for the
 * collection, use the same rule as Home. The app reads the collection (`AnkiquestNightLoad.kt`).
 */
object AnkiquestNight {
    private const val PREF_ROLLOVER = "ankiquestNightRollover"
    private const val PREF_FIRST_REVIEWS = "ankiquestNightFirstReviews"
    private const val SEPARATOR = ","

    private val clock = DateTimeFormatter.ofPattern("HH:mm")

    /** The night rule's inputs for now, with how [yesterday] ended; null before the first upload kept them. */
    fun inputs(
        yesterday: Yesterday,
        now: Long,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ): Night? {
        if (!prefs.contains(PREF_ROLLOVER)) {
            return null
        }
        val first =
            prefs
                .getString(PREF_FIRST_REVIEWS, null)
                .orEmpty()
                .split(SEPARATOR)
                .filter { it.isNotEmpty() }
        return Night(localTime(now), prefs.getInt(PREF_ROLLOVER, 0), first, yesterday)
    }

    /** The local time of day of [ms], HH:MM. */
    fun localTime(
        ms: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String =
        Instant
            .ofEpochMilli(ms)
            .atZone(zone)
            .toLocalTime()
            .format(clock)

    /** Keeps the night rule's inputs for the widget and the icon. */
    fun remember(
        rolloverHour: Int,
        firstReviews: List<String>,
        prefs: SharedPreferences = AnkiquestStore.preferences(),
    ) {
        prefs.edit {
            putInt(PREF_ROLLOVER, rolloverHour)
            putString(PREF_FIRST_REVIEWS, firstReviews.joinToString(SEPARATOR))
        }
    }
}
