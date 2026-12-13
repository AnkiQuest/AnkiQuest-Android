// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import com.ichi2.anki.CollectionManager
import com.ichi2.anki.libanki.Collection
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

// The night rule's collection reads; core's AnkiquestNight keeps what they find.

private const val REVIEWS = "select id from revlog where ease > 0 and type < 4"
private const val LAST_BEFORE = "$REVIEWS and id < ? order by id desc limit 1"
private const val FIRST_BETWEEN = "$REVIEWS and id between ? and ? order by id limit 1"

/** The last [days] studied days before today, oldest first, even when there are long gaps. */
internal fun AnkiquestNight.firstReviews(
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
        times += AnkiquestNight.localTime(first, zone)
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

/** Reads the rollover and the first reviews from the collection and keeps them. */
internal suspend fun AnkiquestNight.refresh(now: Long) {
    val (rollover, times) =
        CollectionManager.withCol {
            val rollover = AnkiquestDecks.rollover(this)
            rollover to firstReviews(this, now, rollover)
        }
    remember(rollover, times)
}
