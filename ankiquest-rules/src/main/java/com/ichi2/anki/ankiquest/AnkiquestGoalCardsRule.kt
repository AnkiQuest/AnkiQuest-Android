// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

/**
 * What the daily goal's card rule (`goal_cards` in AnkiQuest-Server's `crates/rules`) reads and
 * answers, in the app's own types; [AnkiquestSharedRules] computes it. Reading the collection's
 * due cards stays with the caller.
 */
object AnkiquestGoalCardsRule {
    /** A card's kind, in the order the study queue gathers them. */
    enum class Kind {
        /** Queue 1 or 4, due before the day ends. */
        LEARNING,

        /** Queue 3, due on or before today. */
        DAY_LEARNING,

        /** Queue 2. */
        REVIEW,
    }

    /** A card that may be due, with the burying options of its home deck's preset. */
    data class Card(
        val note: Long,
        val kind: Kind,
        /** The due day of a review or day learning card; unused for learning cards. */
        val day: Int,
        val buryReviews: Boolean,
        val buryDayLearning: Boolean,
    )

    /** Cards to study today, buried siblings left out, and overdue reviews. */
    data class Counts(
        val dueToday: Int,
        val backlog: Int,
    )
}
