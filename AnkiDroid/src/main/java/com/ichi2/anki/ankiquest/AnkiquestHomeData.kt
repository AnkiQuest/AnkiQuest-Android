// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.SharedPreferences
import androidx.core.content.edit
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.CollectionManager
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.anki.libanki.Collection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

internal data class HomeDeck(
    val id: Long,
    val name: String,
    val new: Int,
    val learning: Int,
    val review: Int,
    val daily: DailyDeckState = DailyDeckState((new + learning + review).toLong(), (new + learning + review).toLong(), 0),
) {
    val due: Int get() = new + learning + review
}

internal data class HomeLocal(
    val decks: List<HomeDeck>,
    val selected: Long,
    val nextUpdateAt: Long? = null,
    val goal: AnkiquestDailyGoal.Status? = null,
    /** The average answer time, for the time left toward [goal]. */
    val secondsPerCard: Double = AnkiquestGoalPlan.DEFAULT_SECONDS_PER_CARD,
    /** The nearest countdown that is not over, if any. */
    val countdown: HomeCountdown? = null,
) {
    val focus: HomeDeck? get() =
        decks.firstOrNull { it.id == selected && it.daily.status == DailyDeckStatus.REVIEW_NOW }
            ?: decks.firstOrNull { it.daily.status == DailyDeckStatus.REVIEW_NOW }
            ?: decks.firstOrNull { it.id == selected }
            ?: decks.firstOrNull()
}

/** The countdown Home shows: the event, its days and the cards a day for its deck. */
internal data class HomeCountdown(
    val event: AnkiquestCountdowns.Countdown,
    val days: AnkiquestCountdowns.Days,
    val pace: AnkiquestCountdowns.Pace,
)

internal object AnkiquestHomeData {
    private const val PREF_FREEZE_SHOWN = "ankiquestFreezePictureShown"

    fun freezePictureSeen(
        account: HomeAccount,
        endsAt: Long,
        preferences: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ): Boolean = preferences.getLong(freezePictureKey(account), 0L) >= endsAt

    fun markFreezePicture(
        account: HomeAccount,
        endsAt: Long,
        preferences: SharedPreferences = AnkiDroidApp.sharedPrefs(),
    ) {
        if (!freezePictureSeen(account, endsAt, preferences)) {
            preferences.edit { putLong(freezePictureKey(account), endsAt) }
        }
    }

    // A renewed sign-in token does not start another first visit in the same study day.
    private fun freezePictureKey(account: HomeAccount): String = scopedKey(PREF_FREEZE_SHOWN, sha256(account.server, account.user))

    /** The profile of the captured [account], so changed settings never borrow its credentials. */
    suspend fun profile(account: HomeAccount): JSONObject =
        withContext(Dispatchers.IO) {
            AnkiquestApi.call(AnkiquestApi.request(account, "api/profile/${account.encodedUser}").build()) {
                JSONObject(it.body.string())
            }
        }

    suspend fun local(): HomeLocal =
        CollectionManager.withCol {
            val now = TimeManager.time.intTimeMS()
            val tree = sched.deckDueTree()
            val daily = AnkiquestDecks.dailyStates(this, now, tree)
            val rows =
                tree.filter { it.did != 0L }.map {
                    HomeDeck(
                        it.did,
                        it.fullDeckName,
                        it.newCount,
                        it.lrnCount,
                        it.revCount,
                        daily[it.did]
                            ?: DailyDeckState(
                                (it.newCount + it.lrnCount + it.revCount).toLong(),
                                (it.newCount + it.lrnCount + it.revCount).toLong(),
                                0,
                            ),
                    )
                }
            val cutoff = sched.dayCutoff * 1000L
            val next = (daily.values.mapNotNull { it.nextLearningAt } + cutoff).filter { it > now }.minOrNull()
            val goal = runCatching { AnkiquestDailyGoal.status(AnkiquestDailyGoal.load(this), AnkiDroidApp.sharedPrefs()) }.getOrNull()
            val secondsPerCard =
                runCatching { AnkiquestGoalPlan.secondsPerCard(this, now) }.getOrDefault(AnkiquestGoalPlan.DEFAULT_SECONDS_PER_CARD)
            val countdown = runCatching { countdown(this, now) }.getOrNull()
            HomeLocal(rows, decks.selected(), next, goal, secondsPerCard, countdown)
        }

    /** The nearest countdown at [now], with the cards its deck still has before the event. */
    private fun countdown(
        col: Collection,
        now: Long,
    ): HomeCountdown? {
        val events = AnkiquestCountdowns.read(AnkiDroidApp.sharedPrefs()).events
        val local = LocalDateTime.ofInstant(Instant.ofEpochMilli(now), ZoneId.systemDefault())
        val today = AnkiquestCountdowns.ankiToday(local, AnkiquestDecks.rollover(col))
        val event = AnkiquestCountdowns.nearest(events, today) ?: return null
        val days = AnkiquestCountdowns.days(today, event.date)

        // A deck the collection no longer has gives no pace line.
        val remaining =
            event.deck
                ?.takeIf { days.days >= 1 && col.decks.byName(it) != null }
                ?.let { col.findCards(AnkiquestCountdowns.search(it, days.days)).size.toLong() }
        return HomeCountdown(event, days, AnkiquestCountdowns.pace(days.days, remaining))
    }
}
