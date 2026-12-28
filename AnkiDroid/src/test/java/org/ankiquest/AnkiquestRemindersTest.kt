// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import org.ankiquest.AnkiquestReminders.Reminder
import org.ankiquest.AnkiquestReminders.State
import org.ankiquest.AnkiquestReminders.Step
import org.json.JSONObject
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** One reminder alert per window: [AnkiquestReminders.plan]. */
class AnkiquestRemindersTest {
    @Test
    fun `reminders that arrive together become one alert, the most important first`() {
        val incoming = listOf(notice(1, "reminder_freeze_refill"), notice(2, "reminder_daily"))
        val plan = AnkiquestReminders.plan(State.Open(), incoming, NOW, false)

        assertEquals(listOf("notice:2", "notice:1"), keys(assertIs<Step.Alert>(plan.step).reminders))
        val quiet = assertIs<State.Quiet>(plan.state)
        assertEquals(NOW, quiet.since)
        assertEquals(listOf("notice:2", "notice:1"), keys(quiet.shown))
    }

    @Test
    fun `every kind has its place, and unknown reminders go last`() {
        val kinds =
            listOf(
                "reminder_future",
                "reminder_weekly_recap",
                "reminder_freeze_used",
                "reminder_weekly_closing",
                "reminder_freeze_refill",
                "reminder_daily",
                "reminder_milestone",
                "reminder_urgent",
            )
        val incoming = kinds.mapIndexed { index, kind -> notice(index.toLong(), kind) } + streak(NOW + HOUR)
        val step = assertIs<Step.Alert>(AnkiquestReminders.plan(State.Open(), incoming, NOW, false).step)
        val expected = listOf("reminder_urgent", AnkiquestReminders.STREAK_KIND) + kinds.drop(1).dropLast(1).reversed() + "reminder_future"
        assertEquals(expected, step.reminders.map { it.kind })
    }

    @Test
    fun `within the window a reminder joins the notification still showing, silently`() {
        val first = AnkiquestReminders.plan(State.Open(), listOf(notice(1, "reminder_freeze_refill")), NOW, false).state
        val plan = AnkiquestReminders.plan(first, listOf(notice(2, "reminder_daily")), NOW + 5 * MINUTE, true)

        assertEquals(listOf("notice:2", "notice:1"), keys(assertIs<Step.Merge>(plan.step).reminders))
        assertEquals(NOW, assertIs<State.Quiet>(plan.state).since, "merging doesn't open a new window")
    }

    @Test
    fun `within the window a reminder waits when the notification is gone, then alerts alone`() {
        val first = AnkiquestReminders.plan(State.Open(), listOf(notice(1, "reminder_daily")), NOW, false).state
        val held = AnkiquestReminders.plan(first, listOf(notice(2, "reminder_freeze_refill")), NOW + 5 * MINUTE, false)
        assertEquals(Step.None, held.step)
        assertEquals(listOf("notice:2"), keys(held.state.held))

        val early = AnkiquestReminders.plan(held.state, emptyList(), NOW + AnkiquestReminders.WINDOW_MS - 1, false)
        assertEquals(Step.None, early.step, "still within the window")

        val later = AnkiquestReminders.plan(early.state, emptyList(), NOW + AnkiquestReminders.WINDOW_MS, false)
        assertEquals(listOf("notice:2"), keys(assertIs<Step.Alert>(later.step).reminders), "the shown one isn't repeated")
        assertTrue(later.state.held.isEmpty())
    }

    @Test
    fun `a streak warning whose deadline comes before the window closes doesn't wait`() {
        val first = AnkiquestReminders.plan(State.Open(), listOf(notice(1, "reminder_daily")), NOW, false).state
        val soon = NOW + 10 * MINUTE
        val late = AnkiquestReminders.plan(first, listOf(streak(NOW + 50 * MINUTE)), soon, false)
        assertIs<Step.Alert>(late.step)
        assertEquals(soon, assertIs<State.Quiet>(late.state).since)

        val early = AnkiquestReminders.plan(first, listOf(streak(NOW + 3 * HOUR)), soon, false)
        assertEquals(Step.None, early.step, "a warning with time to spare waits like the rest")
    }

    @Test
    fun `reminders that waited too long are dropped`() {
        val waiting = State.Open(listOf(notice(1, "reminder_daily")))
        val plan = AnkiquestReminders.plan(waiting, emptyList(), NOW + AnkiquestReminders.STALE_MS, false)
        assertEquals(Step.None, plan.step)
        assertTrue(plan.state.held.isEmpty())
    }

    @Test
    fun `a reminder already in the notification isn't added twice`() {
        val first = AnkiquestReminders.plan(State.Open(), listOf(notice(1, "reminder_daily")), NOW, false).state
        val again = AnkiquestReminders.plan(first, listOf(notice(1, "reminder_daily")), NOW + MINUTE, true)
        assertEquals(Step.None, again.step)
        assertTrue(again.state === first, "nothing changed, so nothing is saved")
    }

    @Test
    fun `reminders that couldn't be posted keep waiting`() {
        val waiting = State.Open(listOf(notice(1, "reminder_daily")))
        val state = AnkiquestReminders.hold(waiting, listOf(notice(1, "reminder_daily"), notice(2, "reminder_milestone")))
        assertEquals(listOf("notice:1", "notice:2"), keys(state.held))
        val plan = AnkiquestReminders.plan(state, emptyList(), NOW, false)
        assertEquals(listOf("notice:2", "notice:1"), keys(assertIs<Step.Alert>(plan.step).reminders))
    }

    @Test
    fun `only the server's reminder kinds are reminders`() {
        assertTrue(AnkiquestReminders.isReminder("reminder_daily"))
        assertTrue(listOf("nudge", "celebration", "completion", "share").none { AnkiquestReminders.isReminder(it) })
    }

    private fun keys(reminders: List<Reminder>) = reminders.map { it.key }

    private fun notice(
        id: Long,
        kind: String,
    ): Reminder =
        AnkiquestReminders.fromNotice(
            JSONObject()
                .put("id", id)
                .put("kind", kind)
                .put("title", kind)
                .put("body", "")
                .put("created_at", NOW / 1000),
            ACCOUNT,
            NOW,
        )

    private fun streak(dayEndsAt: Long): Reminder =
        AnkiquestReminders.streak(JSONObject().put("title", "Streak ending").put("body", "Study soon"), dayEndsAt, ACCOUNT)

    private companion object {
        const val NOW = 1_793_183_400_000L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val ACCOUNT = "https://server.test/hill"
    }
}
