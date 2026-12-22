// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.libanki

import com.ichi2.anki.libanki.testutils.InMemoryAnkiTest
import org.junit.Test
import kotlin.test.assertEquals

class StudyQueueCountsTest : InMemoryAnkiTest() {
    @Test
    fun `a queue without a top card still reports spaced reviews`() {
        val queue =
            col.backend
                .getQueuedCards(fetchLimit = 1, intradayLearningOnly = false, skipSchedulingStates = false)
                .toBuilder()
                .clearCards()
                .setNewCount(0)
                .setLearningCount(0)
                .setReviewCount(0)
                .setRwkvWaitingReviewCount(3)
                .build()

        val counts = col.sched.studyQueueCounts(queue)
        assertEquals(0, counts.ready.count())
        assertEquals(3, counts.waiting)
        val cleared = queue.toBuilder().clearRwkvWaitingReviewCount().build()
        assertEquals(0, col.sched.studyQueueCounts(cleared).waiting)
    }
}
