// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.CollectionManager
import com.ichi2.anki.ankiquest.AnkiquestMood.Night
import com.ichi2.anki.ankiquest.AnkiquestMood.Yesterday
import com.ichi2.anki.libanki.Collection
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * The night rule's inputs from the collection ([AnkiquestMood.Night]): the study day's rollover hour
 * and the local time of the first review on each recent studied day. The upload reads them from the
 * collection and keeps them, so the streak widget and the launcher icon, which cannot wait for the
 * collection, use the same rule as Home.
 */
internal object AnkiquestNight {
    private const val PREF_ROLLOVER = "ankiquestNightRollover"
    private const val PREF_FIRST_REVIEWS = "ankiquestNightFirstReviews"
    private const val SEPARATOR = ","
    private const val REVIEWS = "select id from revlog where ease > 0 and type < 4"
    private const val LAST_BEFORE = "$REVIEWS and id < ? order by id desc limit 1"
    private const val FIRST_BETWEEN = "$REVIEWS and id between ? and ? order by id limit 1"

    private val clock = DateTimeFormatter.ofPattern("HH:mm")

    /** The night rule's inputs for now, with how [yesterday] ended; null before the first upload kept them. */
    fun inputs(
        yesterday: Yesterday,
        now: Long,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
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

    /** The last [days] studied days before today, oldest first, even when there are long gaps. */
    fun firstReviews(
        col: Collection,
        now: Long,
        rolloverHour: Int,
        days: Int = AnkiquestMood.RECENT_DAYS,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<String> {
        val rollover = LocalTime.MIDNIGHT.plusHours(rolloverHour.toLong())
        var before = studyDayStart(now, rollover, zone)
        val times = mutableListOf<String>()
        while (times.size < days) {
            // Both lookups use the revlog's timestamp index and skip days without study.
            val last = col.db.queryLongList(LAST_BEFORE, before).firstOrNull() ?: break
            before = studyDayStart(last, rollover, zone)
            val first = col.db.queryLongScalar(FIRST_BETWEEN, before, last)
            times += localTime(first, zone)
        }
        return times.asReversed()
    }

    /** Resolve each day's rollover in its own local offset, including clock changes. */
    private fun studyDayStart(
        at: Long,
        rollover: LocalTime,
        zone: ZoneId,
    ): Long {
        var date = Instant.ofEpochMilli(at).atZone(zone).toLocalDate()
        while (true) {
            val start =
                date
                    .atTime(rollover)
                    .atZone(zone)
                    .toInstant()
                    .toEpochMilli()
            if (start <= at) {
                return start
            }
            date = date.minusDays(1)
        }
    }

    /** Keeps the night rule's inputs for the widget and the icon. */
    fun remember(
        rolloverHour: Int,
        firstReviews: List<String>,
        prefs: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ) {
        prefs.edit {
            putInt(PREF_ROLLOVER, rolloverHour)
            putString(PREF_FIRST_REVIEWS, firstReviews.joinToString(SEPARATOR))
        }
    }

    /** Reads the rollover and the first reviews from the collection and keeps them. */
    suspend fun refresh(now: Long) {
        val (rollover, times) =
            CollectionManager.withCol {
                val rollover = AnkiquestDecks.rollover(this)
                rollover to firstReviews(this, now, rollover)
            }
        remember(rollover, times)
    }
}
