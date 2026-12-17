// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.libanki.CardType
import com.ichi2.anki.libanki.QueueType
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks the shared goal-cards rule ([AnkiquestSharedRules.goalCards]) against
 * `tests/fixtures/daily_goal_cards.json` from AnkiQuest-Server, which the desktop add-on also
 * follows, and the daily goal's load against a collection.
 */
@RunWith(AndroidJUnit4::class)
class AnkiquestGoalCardsTest : RobolectricTest() {
    @Test
    fun `every shared case`() {
        val fixture =
            JSONObject(
                checkNotNull(javaClass.classLoader?.getResource("ankiquest/daily_goal_cards.json")) {
                    "missing daily goal cards"
                }.readText(),
            )
        val today = fixture.getInt("today")
        val cases = fixture.getJSONArray("cases")
        assertTrue(cases.length() > 0)
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val json = case.getJSONArray("cards")
            val cards =
                (0 until json.length()).map { j ->
                    val card = json.getJSONObject(j)
                    AnkiquestGoalCardsRule.Card(
                        card.getLong("note"),
                        AnkiquestGoalCardsRule.Kind.valueOf(card.getString("kind").uppercase()),
                        card.getInt("day"),
                        card.getBoolean("bury_reviews"),
                        card.getBoolean("bury_day_learning"),
                    )
                }
            val expected = AnkiquestGoalCardsRule.Counts(case.getInt("due_today"), case.getInt("backlog"))
            assertEquals(expected, AnkiquestSharedRules.goalCards(cards, today), case.getString("name"))
        }
    }

    @Test
    fun `the goal leaves out review siblings the study screen buries`() {
        val config = col.decks.configDictForDeckId(1)
        config.rev.jsonObject.put("bury", true)
        col.decks.save(config)
        repeat(3) {
            val note = addBasicAndReversedNote()
            val cards = note.cards()
            for (card in cards) {
                card.queue = QueueType.Rev
                card.type = CardType.Rev
                card.due = col.sched.today
            }
            col.updateCards(cards, skipUndoEntry = true)
        }

        val load = AnkiquestDailyGoal.load(col)

        assertEquals(3, load.dueToday)
        assertEquals(0, load.backlog)
    }

    @Test
    fun `without burying both siblings count`() {
        repeat(2) {
            val note = addBasicAndReversedNote()
            val cards = note.cards()
            for (card in cards) {
                card.queue = QueueType.Rev
                card.type = CardType.Rev
                card.due = col.sched.today
            }
            col.updateCards(cards, skipUndoEntry = true)
        }

        assertEquals(4, AnkiquestDailyGoal.load(col).dueToday)
    }
}
