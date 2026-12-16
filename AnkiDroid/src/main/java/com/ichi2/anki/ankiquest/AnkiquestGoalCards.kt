// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import com.ichi2.anki.libanki.Collection

/**
 * The collection's due cards for the daily goal's card rule, by the cases in AnkiQuest-Server's
 * `tests/fixtures/daily_goal_cards.json`: [AnkiquestSharedRules.goalCards] counts them
 * (`goal_cards` in its `crates/rules`), which the desktop add-on also follows. The study queue
 * buries a card when a sibling gathered before it comes from a deck whose preset buries that
 * kind, so today's part leaves buried cards out, as the study screen does. New cards are not
 * counted here: they come from Anki's deck list, which buries itself.
 */
internal object AnkiquestGoalCards {
    /** The collection's learning cards due today and its due reviews, with their presets' burying options. */
    fun read(col: Collection): List<AnkiquestGoalCardsRule.Card> {
        val buries = mutableMapOf<Long, Pair<Boolean, Boolean>>()

        fun buries(deck: Long): Pair<Boolean, Boolean> =
            buries.getOrPut(deck) {
                val config = col.decks.configDictForDeckId(deck)
                config.rev.jsonObject.optBoolean("bury") to config.jsonObject.optBoolean("buryInterdayLearning")
            }
        val cards = mutableListOf<AnkiquestGoalCardsRule.Card>()
        col.db
            .query(
                "select nid, case when queue in (1, 4) then 0 when queue = 3 then 1 else 2 end, " +
                    "case when odid != 0 and queue = 2 then odue else due end, " +
                    "case when odid != 0 then odid else did end from cards " +
                    "where (queue in (1, 4) and due < ?) or (queue = 3 and due <= ?) " +
                    "or (queue = 2 and (case when odid != 0 then odue else due end) <= ?)",
                col.sched.dayCutoff,
                col.sched.today,
                col.sched.today,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val (buryReviews, buryDayLearning) = buries(cursor.getLong(3))
                    val kind = AnkiquestGoalCardsRule.Kind.entries[cursor.getInt(1)]
                    val day = if (kind == AnkiquestGoalCardsRule.Kind.LEARNING) 0 else cursor.getInt(2)
                    cards += AnkiquestGoalCardsRule.Card(cursor.getLong(0), kind, day, buryReviews, buryDayLearning)
                }
            }
        return cards
    }
}
