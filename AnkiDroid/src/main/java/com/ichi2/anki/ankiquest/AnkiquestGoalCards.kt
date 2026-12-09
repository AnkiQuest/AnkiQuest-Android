// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import com.ichi2.anki.libanki.Collection

/**
 * Which due cards count toward today's part of the daily goal and which are the overdue backlog,
 * by the cases in AnkiQuest-Server's `tests/fixtures/daily_goal_cards.json` (`goal_cards` in its
 * `crates/rules`). The study queue buries a card when a sibling gathered before it comes from a
 * deck whose preset buries that kind, so today's part leaves buried cards out, as the study screen
 * does. New cards are not counted here: they come from Anki's deck list, which buries itself.
 */
internal object AnkiquestGoalCards {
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

    data class Counts(
        val dueToday: Int,
        val backlog: Int,
    )

    /**
     * Counts [cards] on [today]. A card is buried when a card of its note gathered before it has the
     * burying option for its kind; learning cards never are. Overdue reviews always count in the
     * backlog. Reviews after today count nowhere.
     */
    fun count(
        cards: List<Card>,
        today: Int,
    ): Counts {
        var dueToday = 0
        var backlog = 0
        val gathered =
            cards
                .filter { it.kind != Kind.REVIEW || it.day <= today }
                .sortedWith(compareBy({ it.note }, { it.kind }, { it.day }))
        for (note in gathered.groupBy { it.note }.values) {
            var seenBuriesReviews = false
            var seenBuriesDayLearning = false
            for (card in note) {
                val buried =
                    when (card.kind) {
                        Kind.LEARNING -> false
                        Kind.DAY_LEARNING -> seenBuriesDayLearning
                        Kind.REVIEW -> seenBuriesReviews
                    }
                seenBuriesReviews = seenBuriesReviews || card.buryReviews
                seenBuriesDayLearning = seenBuriesDayLearning || card.buryDayLearning

                if (card.kind == Kind.REVIEW && card.day < today) {
                    backlog++
                    continue
                }
                if (!buried) {
                    dueToday++
                }
            }
        }
        return Counts(dueToday, backlog)
    }

    /** The collection's learning cards due today and its due reviews, with their presets' burying options. */
    fun read(col: Collection): List<Card> {
        val buries = mutableMapOf<Long, Pair<Boolean, Boolean>>()

        fun buries(deck: Long): Pair<Boolean, Boolean> =
            buries.getOrPut(deck) {
                val config = col.decks.configDictForDeckId(deck)
                config.rev.jsonObject.optBoolean("bury") to config.jsonObject.optBoolean("buryInterdayLearning")
            }
        val cards = mutableListOf<Card>()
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
                    val kind = Kind.entries[cursor.getInt(1)]
                    val day = if (kind == Kind.LEARNING) 0 else cursor.getInt(2)
                    cards += Card(cursor.getLong(0), kind, day, buryReviews, buryDayLearning)
                }
            }
        return cards
    }
}
