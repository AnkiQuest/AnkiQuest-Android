// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.widget.ImageView
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestAki.Message
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class AnkiquestAkiTest : RobolectricTest() {
    /** `streak_moods.json` from server master, the cases the desktop add-on also tests. */
    private val moods by lazy {
        JSONObject(checkNotNull(javaClass.classLoader?.getResource("ankiquest/streak_moods.json")) { "missing streak moods" }.readText())
    }

    private fun profile(
        state: String,
        reviews: Int,
    ) = JSONObject()
        .put("streak_state", state)
        .put("day_ends_at", Long.MAX_VALUE)
        .put("today", JSONObject().put("reviews", reviews).put("streak_minutes", 10))

    @Test
    fun `no history or empty decks never earns a celebration`() {
        assertEquals(Message.WELCOME, AnkiquestAki.mood(null, null).message)
        assertEquals(Message.WELCOME, AnkiquestAki.mood(HomeLocal(emptyList(), 0), null).message)
        assertEquals(Message.WELCOME, AnkiquestAki.mood(HomeLocal(listOf(HomeDeck(1, "Empty", 0, 0, 0)), 1), null).message)
    }

    @Test
    fun `cards due locally keep the focus on studying after remote progress`() {
        val local = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        assertEquals(Message.REVIEW, AnkiquestAki.mood(local, profile("studied", 20)).message)
    }

    @Test
    fun `finishing selected deck does not claim all decks are done`() {
        val local = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 0), HomeDeck(2, "Geography", 0, 0, 2)), 1)
        assertEquals(Message.REVIEW, AnkiquestAki.mood(local, profile("studied", 20)).message)
    }

    @Test
    fun `celebration needs a real study day and no remaining local cards`() {
        val local = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 0)), 1)
        assertEquals(Message.CELEBRATE, AnkiquestAki.mood(local, profile("studied", 20)).message)
        assertEquals(Message.WELCOME, AnkiquestAki.mood(local, profile("pending", 0)).message)
    }

    @Test
    fun `the companion celebrates unsent study that secures today`() {
        val dayStarts = 10_000L
        val profile =
            profile("pending", 0)
                .put("day_ends_at", dayStarts + 86_400_000)
                .put("today", JSONObject().put("starts_at", dayStarts).put("reviews", 0).put("streak_minutes", 10))
        val goal =
            AnkiquestDailyGoal.Status(
                day = 1,
                minutes = 10,
                streakMinutes = 10,
                studiedCards = 1,
                mode = AnkiquestDailyGoal.Mode.OFF,
                goal = AnkiquestDailyGoal.Goal(0),
                unsent = listOf(AnkiquestDay.Review(dayStarts + 1, 600_000)),
            )
        val local = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 0)), 1, goal = goal)
        assertEquals(Message.CELEBRATE, AnkiquestAki.mood(local, profile, now = dayStarts + 2).message)
    }

    @Test
    fun `only an actually protected streak gets the freeze pose`() {
        val local = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        assertEquals(Message.FREEZE, AnkiquestAki.mood(local, profile("protected", 0)).message)
        assertEquals(Message.REVIEW, AnkiquestAki.mood(local, profile("pending", 0).put("freezes", 3)).message)
    }

    @Test
    fun `expired progress never promises today's protection or completion`() {
        val local = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 0)), 1)
        assertEquals(Message.WELCOME, AnkiquestAki.mood(local, profile("protected", 0).put("day_ends_at", 1000), now = 1000).message)
        assertEquals(Message.WELCOME, AnkiquestAki.mood(local, profile("studied", 20).put("day_ends_at", 1000), now = 1001).message)
    }

    @Test
    fun `a streak with no study today shows the sad pose`() {
        val waiting = profile("pending", 0).put("streak", 12)
        val sad = AnkiquestMood.pose(AnkiquestMood.Mood.SAD, 12)
        val due = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        val done = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 0)), 1)
        assertEquals(sad, AnkiquestAki.mood(due, waiting).image, "cards due")
        assertEquals(sad, AnkiquestAki.mood(done, waiting).image, "no cards due")
        assertEquals(sad, AnkiquestAki.mood(null, waiting).image, "decks not loaded")

        // The words say the streak is waiting, not that cards are due.
        val card = AnkiquestAki.mood(due, waiting)
        assertEquals(Message.WAITING, card.message)
        assertEquals("You haven’t studied today. Your 12-day streak is still waiting.", card.text(targetContext))
    }

    @Test
    fun `a little study keeps Aki sad but drops the waiting words`() {
        // Sad lasts until half the minimum; the words stop saying no study happened.
        val started = profile("pending", 1).put("streak", 12)
        started.getJSONObject("today").put("time_ms", 30_000)
        val due = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        val card = AnkiquestAki.mood(due, started)
        assertEquals(AnkiquestMood.Mood.SAD, card.mood)
        assertEquals(Message.REVIEW, card.message)
    }

    @Test
    fun `sad without a streak does not say a streak is waiting`() {
        // streak_moods.json messages: the waiting line needs a streak; without one the decks decide.
        val due = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        val card = AnkiquestAki.mood(due, profile("pending", 0).put("streak", 0))
        assertEquals(AnkiquestMood.Mood.SAD, card.mood)
        assertEquals(Message.REVIEW, card.message)
    }

    @Test
    fun `the waiting line reads as on the desktop add-on`() {
        // Wording and plural forms from the add-on's language.py (#356).
        val expected =
            mapOf(
                "de" to
                    listOf(
                        "Du hast heute noch nicht gelernt. Deine Lernserie von 1 Tag wartet noch.",
                        "Du hast heute noch nicht gelernt. Deine Lernserie von 12 Tagen wartet noch.",
                    ),
                "es" to
                    listOf(
                        "Hoy no has estudiado. Tu racha de 1 día sigue esperando.",
                        "Hoy no has estudiado. Tu racha de 12 días sigue esperando.",
                    ),
                "fr" to
                    listOf(
                        "Tu n’as pas encore étudié aujourd’hui. Ta série de 1 jour t’attend toujours.",
                        "Tu n’as pas encore étudié aujourd’hui. Ta série de 12 jours t’attend toujours.",
                    ),
                "pt" to
                    listOf(
                        "Ainda não estudaste hoje. A tua sequência de 1 dia continua à espera.",
                        "Ainda não estudaste hoje. A tua sequência de 12 dias continua à espera.",
                    ),
            )

        // Each language gets its own "one" and "other" line.
        val due = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        for ((language, lines) in expected) {
            val config = android.content.res.Configuration(targetContext.resources.configuration)
            config.setLocale(java.util.Locale.forLanguageTag(language))
            val context = targetContext.createConfigurationContext(config)
            for ((streak, line) in listOf(1, 12).zip(lines)) {
                val card = AnkiquestAki.mood(due, profile("pending", 0).put("streak", streak))
                assertEquals(line, card.text(context), "$language, $streak days")
            }
        }
    }

    @Test
    fun `studying keeps the deck messages`() {
        val due = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        val studied = AnkiquestAki.mood(due, profile("studied", 20).put("streak", 13))
        assertEquals(AnkiquestMood.Mood.FIRE, studied.mood)
        assertEquals(AnkiquestMood.pose(AnkiquestMood.Mood.FIRE, 13), studied.image)
        assertEquals(Message.REVIEW, studied.message)
    }

    @Test
    fun `cards due keep the pose but bring no greeting`() {
        // The next-step card already says to study (#349), as on the desktop add-on.
        val due = HomeLocal(listOf(HomeDeck(1, "Spanish", 0, 0, 4)), 1)
        val card = AnkiquestAki.mood(due, profile("studied", 20).put("streak", 13))
        assertEquals(Message.REVIEW, card.message)
        assertNull(card.text(targetContext))

        // The Home card shows only the pose.
        val view = AnkiquestAki.encouragement(targetContext, card)
        assertEquals(1, view.childCount)
        assertIs<ImageView>(view.getChildAt(0))
    }

    @Test
    fun `the home companion follows every shared streak mood`() {
        // The Home card and the widget show the same mood for the same day (#309), using the
        // cases in streak_moods.json that the desktop add-on also tests.
        val cases = moods.getJSONArray("moods").objects()
        val now = 0L
        var checked = 0
        for (case in cases) {
            val name = case.getString("name")
            val today = case.getJSONObject("today")
            val expected = case.getJSONObject("expected")
            val profile = homeProfile(today, now) ?: continue
            if (sleepsAtNight(expected)) {
                continue
            }
            val card = AnkiquestAki.mood(null, profile, now)
            assertEquals(enumValueOf<AnkiquestMood.Mood>(expected.getString("mood").uppercase()), card.mood, name)
            assertEquals(expected.getString("pose"), card.image.id, name)
            checked++
        }
        assertTrue(checked > 0)
    }

    @Test
    fun `the home card line follows every shared mood message`() {
        // The Today/Home line for a mood, against the messages cases in streak_moods.json.
        // The fixture uses the add-on's names; Android uses the same kinds with different labels.
        val cases = moods.getJSONArray("messages").objects()
        check(cases.isNotEmpty())
        for (case in cases) {
            val name = case.getString("name")
            val mood = enumValueOf<AnkiquestMood.Mood>(case.getString("mood").uppercase())
            val dues = case.getJSONArray("decks_due")
            val decks = (0 until dues.length()).map { index -> HomeDeck(index + 1L, "Deck ${index + 1}", 0, 0, dues.getInt(index)) }
            val local = HomeLocal(decks, decks.firstOrNull()?.id ?: 0)
            val day =
                AnkiquestDay.Verdict(
                    met = case.getInt("reviews") > 0,
                    streakState = null,
                    streak = null,
                    reviews = case.getInt("reviews"),
                    timeMs = 0,
                    streakMinutes = 0,
                    unsent = 0,
                    confirmed = false,
                )
            assertEquals(case.getInt("focus_due"), local.focus?.due ?: 0, name)
            assertEquals(case.getString("expected"), message(mood, local, day).name.lowercase(), name)
        }
    }

    @Test
    fun `every bundled companion draws every streak mood`() {
        // Each companion's pack needs art for every streak mood.
        val companions = AnkiquestPacks.library(targetContext).companions()
        val bundled =
            targetContext.assets
                .list(AnkiquestPackFixture.ASSETS)
                .orEmpty()
                .toList()
        assertTrue(companions.isNotEmpty(), "the build bundles the pinned packs; assets hold $bundled")
        for (pack in companions) {
            val choice = AnkiquestCompanion.Choice(pack.info.id)
            for (mood in AnkiquestMood.Mood.entries) {
                for (streak in listOf(0, 1, 7, 30, 100, 365)) {
                    for (pose in AnkiquestMood.poses(mood, streak)) {
                        assertNotNull(AnkiquestCompanion.bitmap(targetContext, pose, 64, choice), "$choice $mood $streak $pose")
                    }
                }
            }
        }
    }

    /**
     * Whether the fixture case is asleep by the night rule: every asleep case is. Home reads the
     * night rule's inputs from the collection ([AnkiquestNight]); AnkiquestMoodTest checks those cases.
     */
    private fun sleepsAtNight(expected: JSONObject): Boolean = expected.getString("mood") == "asleep"

    /**
     * A server profile that the Home card judges at [now] as the fixture's [today], or null for an
     * unknown day: Home learns the goal, frozen days, days away and freezes from the same profile,
     * so it has none of them then.
     */
    private fun homeProfile(
        today: JSONObject,
        now: Long,
    ): JSONObject? {
        val state = today.getString("state")
        if (state == "unknown") {
            return null
        }

        // A short day is pending on the server, with reviews short of the minimum.
        val serverState = if (state == "short") "pending" else state
        val frozen = today.getInt("frozen_days")
        val away = today.getInt("days_away")
        val lost = today.getBoolean("streak_lost")
        val heatmap = JSONArray()

        // A met day before the run, unless that would end a streak with yesterday the case doesn't have.
        heatmap.put(JSONObject().put("state", if (away > 0 && !lost) "short" else "met"))
        repeat(frozen) { heatmap.put(JSONObject().put("frozen", true)) }
        repeat(away) { heatmap.put(JSONObject().put("state", "none")) }
        if (lost && away == 0) {
            heatmap.put(JSONObject().put("state", "short"))
        }
        heatmap.put(JSONObject())
        val endsAt = if (today.isNull("day_left_ms")) Long.MAX_VALUE else now + today.getLong("day_left_ms")
        return JSONObject()
            .put("streak_state", serverState)
            .put("streak", today.getInt("streak"))
            .put("day_ends_at", endsAt)
            .put("freezes_enabled", true)
            .put("stored_freezes", today.getInt("freezes"))
            .put(
                "today",
                JSONObject()
                    .put("reviews", today.getInt("reviews"))
                    .put("time_ms", today.getLong("time_ms"))
                    .put("streak_minutes", today.getInt("streak_minutes")),
            ).put("heatmap", heatmap)
            .put("goal", JSONObject().put("reached", today.getBoolean("goal_reached")))
    }

    @Test
    fun `notification art is downsampled and decorative art is not an extra control`() {
        val bitmap = assertNotNull(AnkiquestAki.notificationIcon(targetContext))
        assertTrue(bitmap.width <= 192 && bitmap.height <= 192)
        assertEquals(
            android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO,
            AnkiquestAki.image(targetContext, AnkiquestPose.REVIEW).importantForAccessibility,
        )
    }

    @Test
    fun `the first freeze picture is scoped to the account and day`() {
        chooseCompanion(AnkiquestCompanion.Choice.AKI)
        val prefs = AnkiDroidApp.sharedPrefs()
        val account = assertNotNull(HomeAccount.current(prefs))
        val fixture =
            JSONObject(
                checkNotNull(javaClass.classLoader?.getResource("ankiquest/streak_moods.json")).readText(),
            )
        val cases = fixture.getJSONObject("freeze_used").getJSONArray("cases").objects()
        for ((index, case) in cases.withIndex()) {
            val end = (index + 1L) * DAY_MS
            val now = end - 1
            val heatmap = JSONArray()
            repeat(case.getInt("frozen_days")) { heatmap.put(JSONObject().put("frozen", true)) }
            heatmap.put(JSONObject())
            val profile =
                JSONObject()
                    .put("day_ends_at", end)
                    .put("heatmap", heatmap)

            fun visit(
                player: HomeAccount,
                time: Long,
            ): AnkiquestFreezeVisit {
                val day = AnkiquestFreezeVisit.Day(player.scope, end).takeIf { end > time }
                return AnkiquestFreezeVisit.Open.prepare(day, AnkiquestMood.history(profile, time)) {
                    AnkiquestHomeData.freezePictureSeen(player, it.endsAt, prefs)
                }
            }
            if (case.getBoolean("opened_today")) {
                assertEquals(AnkiquestPose.FREEZE_USED, visit(account, now).picture)
                AnkiquestHomeData.markFreezePicture(account, end, prefs)
            }
            val expected = AnkiquestPose.FREEZE_USED.takeIf { case.getBoolean("expected") }
            assertEquals(expected, visit(account, now).picture, case.getString("name"))
            if (expected != null) {
                AnkiquestHomeData.markFreezePicture(account, end, prefs)
                assertEquals(expected, visit(account.copy(user = "bob"), now).picture)
            }
            assertNull(visit(account, now).picture)
            assertNull(visit(account.copy(token = "renewed"), now).picture)
            assertNull(visit(account, end).picture)
        }
    }
}
