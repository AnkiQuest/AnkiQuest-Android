// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.ankiquest.AnkiquestOptimizeRule.Event
import org.ankiquest.AnkiquestOptimizeRule.Inputs
import org.ankiquest.AnkiquestOptimizeRule.Quiet
import org.ankiquest.AnkiquestOptimizeRule.Scheduler
import org.ankiquest.AnkiquestOptimizeRule.Since
import org.ankiquest.AnkiquestOptimizeRule.State
import org.ankiquest.AnkiquestOptimizeRule.Verdict
import org.ankiquest.AnkiquestOptimizeRule.Wording
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The shared rules' library loads through JNA on Android's runtime, from the APK's own copy for
 * the device's ABI; the unit tests load a desktop build of it. The cases are the fixture's.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestSharedRulesDeviceTest {
    private val day = 86_400_000L

    @Test
    fun theLibraryAnswersOnTheDevice() {
        val now = 1_788_926_400_000L
        val inputs = Inputs(now, now - 30 * day, 1000, listOf(Scheduler.FSRS, Scheduler.RWKV_CURVE))
        assertEquals(Verdict.Remind(Since.STALE, Wording.MIXED), AnkiquestSharedRules.verdict(inputs, State.On))
        assertEquals(Verdict.Silent(Quiet.TOO_FEW_REVIEWS), AnkiquestSharedRules.verdict(inputs.copy(reviewsSince = 999), State.On))
        assertEquals(State.Snoozed(now + 7 * day), AnkiquestSharedRules.next(State.On, Event.SNOOZE, now, null))
    }
}
