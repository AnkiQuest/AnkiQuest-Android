// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Keeps study reminders to one alert per [WINDOW_MS]. The server's reminders (the `reminder_*`
 * inbox kinds) and this phone's streak warning share one notification.
 *
 * - Reminders that arrive together become one notification, the most important first.
 * - A reminder that arrives while the window is open joins the notification still showing, without
 *   alerting again. When that notification is gone, the reminder waits until the window closes.
 * - A streak warning whose deadline comes before the window closes doesn't wait.
 *
 * The first alert of a window is the anchor: at the player's reminder hour, that is the daily
 * reminder, and whatever comes after it merges or moves later.
 */
object AnkiquestReminders {
    /** At most one reminder alert per window. */
    const val WINDOW_MS = HOUR_MS

    /** A server reminder that couldn't go out for this long is out of date and dropped. */
    const val STALE_MS = 4 * HOUR_MS

    /** The kind of this phone's own streak warning; server reminders keep their inbox kind. */
    const val STREAK_KIND = "streak_warning"

    private const val SERVER_PREFIX = "reminder_"
    private const val PREF_STATE = "ankiquestReminders"

    /** Most important first: a streak about to end, then today's study, then quests and the week. */
    private val ORDER =
        listOf(
            "reminder_urgent",
            STREAK_KIND,
            "reminder_milestone",
            "reminder_daily",
            "reminder_freeze_refill",
            "reminder_weekly_closing",
            "reminder_freeze_used",
            "reminder_weekly_recap",
        )

    /** Streak warnings: waiting past their deadline would let the streak end unwarned. */
    private val DEADLINED = setOf("reminder_urgent", STREAK_KIND)

    /** Whether an inbox notification of [kind] is one of the server's reminders. */
    fun isReminder(kind: String): Boolean = kind.startsWith(SERVER_PREFIX)

    /**
     * One reminder: [entry] is the inbox notification, or the streak warning in the same shape
     * (`kind`, `title`, `body`). [account] is the notification account its tap opens. It is dropped
     * at [expiresAt].
     */
    class Reminder(
        val key: String,
        val entry: JSONObject,
        val account: String,
        val expiresAt: Long,
    ) {
        val kind: String get() = entry.optString("kind")
        val title: String get() = entry.optString("title")
        val body: String get() = entry.optString("body")

        internal val rank: Int get() = ORDER.indexOf(kind).let { if (it < 0) ORDER.size else it }

        internal fun json(): JSONObject =
            JSONObject()
                .put("key", key)
                .put("entry", entry)
                .put("account", account)
                .put("expires_at", expiresAt)

        override fun toString() = key

        companion object {
            internal fun parse(json: JSONObject) =
                Reminder(json.getString("key"), json.getJSONObject("entry"), json.getString("account"), json.getLong("expires_at"))
        }
    }

    /** A server reminder from the inbox, received at [now]. */
    fun fromNotice(
        entry: JSONObject,
        account: String,
        now: Long,
    ): Reminder {
        val created = entry.optLong("created_at") * 1000
        val since = if (created > 0) created else now
        return Reminder("notice:${entry.optLong("id")}", entry, account, since + STALE_MS)
    }

    /** The server's streak [warning] for the study day ending at [dayEndsAt]. */
    fun streak(
        warning: JSONObject,
        dayEndsAt: Long,
        account: String,
    ): Reminder {
        val entry =
            JSONObject()
                .put("kind", STREAK_KIND)
                .put("title", warning.getString("title"))
                .put("body", warning.getString("body"))
        return Reminder("streak:$dayEndsAt", entry, account, dayEndsAt)
    }

    /** Where the reminders stand. [held] wait for the window to close or for alerts to be allowed. */
    sealed interface State {
        val held: List<Reminder>

        /** No reminder alerted within a window this phone knows of. */
        data class Open(
            override val held: List<Reminder> = emptyList(),
        ) : State

        /** [shown] alerted at [since], which opened a window. */
        data class Quiet(
            val since: Long,
            val shown: List<Reminder>,
            override val held: List<Reminder> = emptyList(),
        ) : State {
            val closesAt: Long get() = since + WINDOW_MS
        }
    }

    /** What to do with the reminder notification now. */
    sealed interface Step {
        data object None : Step

        /** Post [reminders] as one notification that alerts, opening a window. */
        data class Alert(
            val reminders: List<Reminder>,
        ) : Step

        /** Replace the notification still showing with [reminders], without alerting again. */
        data class Merge(
            val reminders: List<Reminder>,
        ) : Step
    }

    data class Plan(
        val step: Step,
        val state: State,
    )

    /**
     * What to post at [now] for the [incoming] reminders and those waiting in [state]. [showing] is
     * whether the reminder notification is still in the shade.
     */
    fun plan(
        state: State,
        incoming: List<Reminder>,
        now: Long,
        showing: Boolean,
    ): Plan {
        val quiet = state as? State.Quiet
        val shown = quiet?.shown.orEmpty().mapTo(mutableSetOf()) { it.key }
        val pending =
            (state.held + incoming)
                .distinctBy { it.key }
                .filter { it.key !in shown && it.expiresAt > now }

        // Nothing new: drop what went out of date while waiting.
        if (pending.isEmpty()) {
            val next = if (state.held.isEmpty()) state else held(state, emptyList())
            return Plan(Step.None, next)
        }

        // The window is closed: alert once, for everything that waited.
        if (quiet == null || now >= quiet.closesAt) {
            val all = sorted(pending)
            return Plan(Step.Alert(all), State.Quiet(now, all))
        }

        // Within the window: join the notification still showing, silently.
        if (showing) {
            val all = sorted(quiet.shown + pending)
            return Plan(Step.Merge(all), quiet.copy(shown = all, held = emptyList()))
        }

        // The player dismissed it. A streak warning whose deadline comes first doesn't wait.
        if (pending.any { it.kind in DEADLINED && it.expiresAt <= quiet.closesAt }) {
            val all = sorted(pending)
            return Plan(Step.Alert(all), State.Quiet(now, all))
        }
        return Plan(Step.None, quiet.copy(held = pending))
    }

    /** [state] with [reminders] waiting, as when alerts can't reach the player yet. */
    fun hold(
        state: State,
        reminders: List<Reminder>,
    ): State = held(state, (state.held + reminders).distinctBy { it.key })

    private fun held(
        state: State,
        reminders: List<Reminder>,
    ): State =
        when (state) {
            is State.Open -> state.copy(held = reminders)
            is State.Quiet -> state.copy(held = reminders)
        }

    private fun sorted(reminders: List<Reminder>) = reminders.sortedBy { it.rank }

    fun load(
        prefs: SharedPreferences,
        scope: String?,
    ): State {
        val stored = prefs.getString(scopedKey(PREF_STATE, scope), null) ?: return State.Open()
        return try {
            val json = JSONObject(stored)
            val held = reminders(json.optJSONArray("held"))
            if (json.has("since")) {
                State.Quiet(json.getLong("since"), reminders(json.optJSONArray("shown")), held)
            } else {
                State.Open(held)
            }
        } catch (_: JSONException) {
            State.Open()
        }
    }

    fun save(
        prefs: SharedPreferences,
        scope: String?,
        state: State,
    ) {
        val json = JSONObject().put("held", JSONArray(state.held.map { it.json() }))
        if (state is State.Quiet) {
            json.put("since", state.since).put("shown", JSONArray(state.shown.map { it.json() }))
        }
        prefs.edit { putString(scopedKey(PREF_STATE, scope), json.toString()) }
    }

    private fun reminders(array: JSONArray?): List<Reminder> {
        if (array == null) {
            return emptyList()
        }
        return (0 until array.length()).map { Reminder.parse(array.getJSONObject(it)) }
    }
}
