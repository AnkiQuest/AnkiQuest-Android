// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class AnkiquestNightTest : RobolectricTest() {
    private val previousZone = TimeZone.getDefault()

    @After
    fun restoreZone() {
        TimeZone.setDefault(previousZone)
    }

    private fun millis(time: LocalDateTime): Long = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun answer(
        at: LocalDateTime,
        ease: Int = 3,
        type: Int = 1,
    ) {
        col.db.execute(
            "insert into revlog (id, cid, usn, ease, ivl, lastIvl, factor, time, type) values (?, 1, -1, ?, 1, 1, 2500, 1000, ?)",
            millis(at),
            ease,
            type,
        )
    }

    private suspend fun firstReviews(now: LocalDateTime): List<String> {
        val at = millis(now)
        AnkiquestNight.refresh(at)
        return assertNotNull(AnkiquestNight.inputs(AnkiquestMood.Yesterday.COUNTED, at)).firstReviews
    }

    @Test
    fun `sparse history keeps the last studied days even across months`() =
        runTest {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val now = LocalDateTime.parse("2026-03-15T12:00")
            for (daysAgo in listOf(66L, 30L, 1L)) {
                val day = now.minusDays(daysAgo)
                answer(day.withHour(7), ease = 0)
                answer(day.withHour(8), type = 4)
                answer(day.withHour(10))
                answer(day.withHour(11))
            }
            answer(now.withHour(9))
            answer(now.plusDays(1))

            assertEquals(listOf("10:00", "10:00", "10:00"), firstReviews(now))
        }

    @Test
    fun `earlier reviews use the offset of their own study day`() =
        runTest {
            TimeZone.setDefault(TimeZone.getTimeZone("Europe/Berlin"))
            // These answers straddle the October 20 rollover, before the clocks went back.
            answer(LocalDateTime.parse("2026-10-20T03:30"))
            answer(LocalDateTime.parse("2026-10-20T04:30"))

            assertEquals(listOf("03:30", "04:30"), firstReviews(LocalDateTime.parse("2026-11-02T09:00")))
        }
}
