// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Notification
import android.app.NotificationManager
import androidx.core.content.edit
import androidx.core.content.getSystemService
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.HttpURLConnection.HTTP_NOT_FOUND
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Feeds the server's recorded answers in `ankiquest-core/src/test/resources/ankiquest-api`, which CI replaces with
 * the server's current ones, to the code the app reads them with, so a server change that would
 * break the app fails here before it is deployed.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [32])
class AnkiquestApiContractTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer
    private lateinit var url: String

    /** Each request as "METHOD path"; the shares taken back, as sent; the shares sent. */
    private val requests get() = server.requests.map { "${it.method} ${it.path}" }
    private val shareRetractions get() = shares("DELETE").map { it.uri.toString() }
    private val shareBodies get() = shares("POST").map { JSONObject(it.body) }

    private fun shares(method: String) = server.requests.filter { it.method == method && it.path.startsWith("/api/share/") }

    private enum class UndoServer { LEGACY, SCOPED }

    private var undoServer = UndoServer.SCOPED

    /** Whether the server already holds one of the player's reviews (docs/mobile-api.md, "seeing other players: upload first"). */
    private enum class Uploaded { YES, NOT_YET }

    private var uploaded = Uploaded.YES
    private val manager get() = targetContext.getSystemService<NotificationManager>()!!

    @Before
    fun serveExamples() {
        mockkObject(AnkiquestWidget, AnkiquestShare)
        every { AnkiquestWidget.requestUpdate(any()) } just Runs
        every { AnkiquestShare.picture(any()) } returns null
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        TimeManager.resetWith(MockTime(EXAMPLE_NOW))
        server =
            AnkiquestTestServer { request ->
                val lock = if (uploaded == Uploaded.NOT_YET) mapOf(AnkiquestLock.HEADER to "upload_first") else emptyMap()
                val body = route(request.method, request.path, request.body, request.uri.query)?.let(::example)
                if (body == null) {
                    TestResponse(HTTP_NOT_FOUND, headers = lock)
                } else {
                    TestResponse.json(body, headers = lock)
                }
            }
        url = server.url
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, url)
            putString(AnkiquestPreferences.PREF_USER, "hill")
            putString(AnkiquestPreferences.PREF_TOKEN, "hill-token")
        }
    }

    @After
    fun stopServer() {
        try {
            if (::server.isInitialized) {
                server.close()
            }
        } finally {
            unmockkObject(AnkiquestWidget, AnkiquestShare)
            SharedPreferencesTestHook.override = null
            AnkiquestPacks.use(null)
        }
    }

    private val account: HomeAccount get() = assertNotNull(HomeAccount.current())

    @Test
    fun `private Global hiding reads the server's updated player list`() =
        runBlocking {
            val expected = listOf(AnkiquestGlobalHides.Player("ana", "Ana"))
            assertEquals(expected, AnkiquestGlobalHides.load(account))
            assertEquals(expected, AnkiquestGlobalHides.change(account, "ana", AnkiquestGlobalHides.Action.HIDE))
            assertTrue(
                requests.containsAll(
                    listOf("GET /api/leaderboard/hidden/hill", "POST /api/leaderboard/hidden/hill"),
                ),
            )
        }

    @Test
    fun `a shared note belongs to its recipient's authenticated activity`() =
        runBlocking {
            val token = "recipient-test-token"
            AnkiDroidApp.sharedPrefs().edit {
                putString(AnkiquestPreferences.PREF_USER, "cerro")
                putString(AnkiquestPreferences.PREF_TOKEN, token)
            }
            val expected = JSONObject(example("activity_share_note")).getJSONArray("items").getJSONObject(0)
            val share = AnkiquestFeed.page(account).items.single()
            assertEquals(expected.getString("sender"), share.sender)
            assertEquals(expected.getString("body"), share.body)
            assertEquals(expected.getString("note"), share.note)
            assertEquals("Bearer $token", server.requests.single { it.path == "/api/activity/cerro" }.authorization)
        }

    @Test
    fun `activity pages keep global counts and invitation actions`() =
        runBlocking {
            val first = AnkiquestFeed.page(account)
            assertEquals(7, first.unread)
            assertEquals(1, first.actionCount)
            assertEquals(17L, first.latestId)
            assertEquals(15L, first.nextBefore)
            assertEquals(listOf(17L, 15L), first.items.map { it.id })
            val invitation = first.attention.single()
            assertEquals(4L, invitation.challengeId)
            assertTrue(invitation.actionRequired)
            assertTrue(invitation.unread)
            assertFalse(invitation.answerable)

            val older = AnkiquestFeed.page(account, before = first.nextBefore)
            assertEquals(first.unread, older.unread)
            assertEquals(first.actionCount, older.actionCount)
            assertEquals(first.latestId, older.latestId)
            assertEquals(9L, older.nextBefore)
            assertEquals(listOf(12L, 9L), older.items.map { it.id })
            assertTrue(older.items.all { it.id < assertNotNull(first.nextBefore) })
            assertTrue("GET /api/activity/hill" in requests)
            assertFalse("GET /api/notifications/hill" in requests)
        }

    @Test
    fun `before the first upload, the board and the activity say others are locked`() =
        runBlocking {
            uploaded = Uploaded.NOT_YET
            val board = AnkiquestBoards.leaderboard(account, AnkiquestBoards.Period.WEEK)
            assertEquals(AnkiquestLock.UPLOAD_FIRST, board.lock)
            assertTrue(board.standings.isEmpty())

            val page = AnkiquestFeed.page(account)
            assertEquals(AnkiquestLock.UPLOAD_FIRST, page.lock)
            assertTrue(page.items.isEmpty())
            assertEquals(0, page.unread)
        }

    @Test
    fun `after an upload, nothing is locked`() =
        runBlocking {
            assertNull(AnkiquestBoards.leaderboard(account, AnkiquestBoards.Period.WEEK).lock)
            assertNull(AnkiquestFeed.page(account).lock)
            assertNull(AnkiquestRecords.records(account).lock)
            assertNull(AnkiquestChallenges.overview(account).lock)
        }

    @Test
    fun `the catalog names only server examples, and unlisted ones count as not yet read`() {
        val directory = File(assertNotNull(javaClass.classLoader?.getResource(EXAMPLES)).toURI())
        val examples =
            assertNotNull(directory.list())
                .filter { it.endsWith(".json") && it != "names.json" }
                .map { it.removeSuffix(".json") }
                .toSet()
        val catalog = JSONObject(example("names"))
        val groups = setOf("consumed", "unused", "boards", "challenges", "not_yet")
        assertEquals(groups, catalog.keys().asSequence().toSet())
        val owned =
            groups.flatMap { group ->
                val names = catalog.getJSONArray(group)
                (0 until names.length()).map { names.getString(it) }
            }
        assertEquals(owned.size, owned.toSet().size, "an example must belong to exactly one group")

        // The examples come from server master: one the server dropped must leave names.json, while a
        // new one the catalog doesn't list yet counts as not_yet until the app reads it.
        assertEquals(emptySet<String>(), owned.toSet() - examples, "names.json lists examples the server no longer has")
        val consumed = catalog.getJSONArray("consumed")
        assertTrue((0 until consumed.length()).map { consumed.getString(it) }.containsAll(ROUTES.values))
    }

    @Test
    fun `capabilities name an https main address for accounts saved at an old one`() {
        assertEquals("https://anki.example.test", AnkiquestServerMove.mainAddress(JSONObject(example("capabilities"))))
    }

    @Test
    fun `the current server reports every feature the app requires`() {
        val features = AnkiquestCapabilities.parse(example("capabilities"))
        assertEquals(emptySet<String>(), AnkiquestCapabilities.REQUIRED - features)
    }

    @Test
    fun `signing up and signing in keep the returned user and token`() =
        runBlocking {
            val created = AnkiquestAccount.submit(AnkiquestAccount.Credentials(url, "ana", "password", "Ana", create = true), "Pixel 9")
            assertEquals(AnkiquestAccount.Signed(url, "ana", "example-token-1"), created)
            val signed = AnkiquestAccount.submit(AnkiquestAccount.Credentials(url, "ana", "password", "", create = false), "Pixel 9")
            assertEquals(AnkiquestAccount.Signed(url, "ana", "example-token-2"), signed)
            assertTrue(requests.containsAll(listOf("POST /api/accounts", "POST /api/accounts/tokens")))
        }

    @Test
    fun `the profile gives the goal, the streak and the connection summary`() =
        runBlocking {
            val profile = Ankiquest.profile()
            AnkiquestNotifier.onProfile(targetContext, profile, StreakDelivery.ALLOW)
            assertEquals(
                AnkiquestDailyGoal.ServerGoal(AnkiquestDailyGoal.Choice(AnkiquestDailyGoal.Mode.BACKLOG, 14), since = 20754),
                AnkiquestDailyGoal.cached(AnkiDroidApp.sharedPrefs(), account.scope),
            )
            assertEquals(AnkiquestAki.Message.STREAK, AnkiquestAki.mood(null, profile).message)
            assertTrue(assertNotNull(profile.optJSONArray("quests")).objects().all { it.optString("title").isNotEmpty() })

            AnkiDroidApp.sharedPrefs().edit { putString(AnkiquestPreferences.PREF_TOKEN, "") }
            assertEquals(
                targetContext.getString(R.string.ankiquest_check_ok, "hill", 2, 101L, 5L) + "\n\n" +
                    targetContext.getString(R.string.ankiquest_check_no_token),
                Ankiquest.runFromSettings(targetContext, uploadAll = false),
            )
        }

    @Test
    fun `an upload answers the profile after reading which decks are shared`() =
        runBlocking {
            val message = Ankiquest.runFromSettings(targetContext, uploadAll = true)
            assertTrue(message.endsWith(targetContext.getString(R.string.ankiquest_check_ok, "hill", 2, 101L, 5L)), message)
            assertTrue("GET /api/decks/hill" in requests)
            assertTrue("POST /api/reviews/hill" in requests)
            assertNull(Ankiquest.feedback(JSONObject(example("upload")).optJSONObject("feedback"), showFeedback = true))
        }

    @Test
    fun `deck settings list the friends to share with and the switches`() =
        runBlocking {
            val settings = Ankiquest.deckNotificationSettings()
            val people = settings.getJSONArray("recipients").objects()
            assertEquals(listOf("cerro", "friend"), people.map { it.getString("user") })
            assertTrue(people.all { it.getString("display").isNotEmpty() })
            settings.getJSONArray("decks").objects().forEach { deck ->
                deck.getString("id")
                deck.getBoolean("enabled")
                deck.getJSONArray("recipients")
            }
            val switches = Ankiquest.notificationSwitches()
            assertTrue(Ankiquest.celebrations(switches))
            assertFalse(switches.getBoolean(Ankiquest.NUDGES))
        }

    @Test
    fun `the leaderboard orders the widget rows`() =
        runBlocking {
            val board = AnkiquestBoards.weekly().rows
            val week = AnkiquestWidget.forPeriod(board, "week")
            assertEquals(listOf("hill", "cerro"), week.objects().map { it.getString("user") })
            val hour = AnkiquestWidget.forPeriod(board, "hour").objects()
            assertEquals(listOf(51L, 30L), hour.map { it.getLong("xp") })
            assertEquals(2, AnkiquestWidget.collection(targetContext, week).itemCount)
        }

    @Test
    fun `the native leaderboard reads each period, the week and both kinds of profile`() =
        runBlocking {
            val week = AnkiquestBoards.leaderboard(account, AnkiquestBoards.Period.WEEK).standings
            assertEquals(listOf("hill", "cerro"), week.map { it.user })
            assertEquals(listOf("hill", "Cerro"), week.map { it.display })
            assertEquals(listOf(101L, 31L), week.map { it.xp })
            assertEquals(listOf(AnkiquestDay.State.STUDIED, AnkiquestDay.State.STUDIED), week.map { it.state })
            assertEquals(listOf(5L, 3L), week.map { it.todayReviews })
            val day = AnkiquestBoards.leaderboard(account, AnkiquestBoards.Period.DAY).standings
            assertEquals(listOf(101L, 31L), day.map { it.xp })
            assertEquals(1_793_592_000_000L, AnkiquestBoards.weekEnds(account))

            val own = AnkiquestBoards.player(account, "hill")
            assertTrue(own.own)
            assertEquals(2, own.profile.level)
            assertEquals(101L, own.profile.xpTotal)
            assertEquals(280L, own.profile.xpForNext)
            assertEquals(3, own.profile.quests.size)
            assertEquals(101L, own.profile.periods[AnkiquestBoards.Period.WEEK])
            assertEquals(51L, own.profile.records[AnkiquestBoards.Period.HOUR]?.xp)
            assertTrue(own.profile.achievements.isNotEmpty() && own.profile.achievements.all { it.title.isNotEmpty() })
            assertTrue("Daily goal reached!" in own.wins.map { it.title })
            assertTrue(own.wins.size <= AnkiquestBoards.WINS && own.wins.all { it.title.isNotEmpty() })

            val other = AnkiquestBoards.player(account, "cerro")
            assertFalse(other.own)
            assertEquals("Cerro", other.profile.display)
            assertEquals(1, other.profile.level)
            assertTrue(other.wins.isEmpty())
            assertEquals(1, requests.count { it == "GET /api/wins/hill" }, "only the player's own profile asks for wins")
        }

    @Test
    fun `the Global board reads ranks, the player's listing and strangers' summaries`() =
        runBlocking {
            // The player is listed: their full row, then a stranger's summary without today's counts.
            val day = AnkiquestBoards.leaderboard(account, AnkiquestBoards.Period.DAY, AnkiquestBoards.Source.Global).standings
            assertEquals(listOf("hill", "ana"), day.map { it.user })
            assertEquals(listOf("hill", "Ana"), day.map { it.display })
            assertEquals(listOf(1, 2), day.map { it.rank })
            assertEquals(listOf(107L, 20L), day.map { it.xp })
            assertEquals(listOf(true, null), day.map { it.shown })
            assertEquals(listOf(true, false), day.map { it.hasToday })
            assertEquals(5L, day.first().todayReviews)
            assertEquals(listOf(AnkiquestDay.State.STUDIED, AnkiquestDay.State.UNKNOWN), day.map { it.state })

            // A private profile not yet listed: others' summaries, then the player's own row last with its rank.
            val hidden = AnkiquestBoards.leaderboard(account, AnkiquestBoards.Period.WEEK, AnkiquestBoards.Source.Global).standings
            assertEquals(listOf("hill", "cerro", "ana"), hidden.map { it.user })
            assertEquals(listOf(1, 2, 3), hidden.map { it.rank })
            assertEquals(listOf(246L, 31L, 20L), hidden.map { it.xp })
            assertEquals(listOf(null, null, false), hidden.map { it.shown })
            assertEquals(listOf(false, false, true), hidden.map { it.hasToday })
            assertEquals(2L, hidden.last().todayReviews)
            assertEquals(2, requests.count { it == "GET /api/leaderboard" })

            // The widget orders the same rows by rank and takes strangers' XP from `xp`.
            val widgetDay = AnkiquestWidget.forPeriod(JSONArray(example("leaderboard_global")), "day").objects()
            assertEquals(listOf(107L, 20L), widgetDay.map { it.getLong("xp") })
            val widgetWeek = AnkiquestWidget.forPeriod(JSONArray(example("leaderboard_global_hidden")), "week").objects()
            assertEquals(listOf("hill", "cerro", "ana"), widgetWeek.map { it.getString("user") })
            assertEquals(listOf(246L, 31L, 20L), widgetWeek.map { it.getLong("xp") })
        }

    @Test
    fun `the Global listing switch is offered from the settings and saved with the server's answer`() =
        runBlocking {
            val global = AnkiquestBoards.GLOBAL_SETTING
            assertEquals(true, Ankiquest.notificationSwitches().opt(global) as? Boolean)
            assertTrue(Ankiquest.setNotificationSwitch(global, true).getBoolean(global))
            assertTrue("POST /api/decks/hill" in requests)
        }

    @Test
    fun `a rank change is announced`() =
        runBlocking {
            AnkiquestNotifier.onLeaderboard(targetContext)
            val announced = shadowOf(manager).allNotifications.single()
            assertEquals("👑 You took the crown", announced.title())
            assertTrue("You passed Cerro." in announced.text())
            val change = JSONObject(example("rank")).getJSONObject("change")
            assertEquals(
                "👑 I took the crown" to "I passed Cerro.",
                AnkiquestNotifier.shareText(change),
                "friends read it in the first person",
            )
            change.remove("share_title")
            change.remove("share_body")
            assertEquals("👑 You took the crown" to "You passed Cerro.", AnkiquestNotifier.shareText(change), "older servers")
        }

    @Test
    fun `the inbox shows a celebration, a friend's win with its card and a cheer`() =
        runBlocking {
            val inbox = assertNotNull(Ankiquest.completionNotifications())
            AnkiquestNotifier.onDeckCompletions(targetContext, inbox.account, inbox.notifications, inbox.scope)
            val celebration = shadowOf(manager).getNotification(5_140_001)
            assertEquals("Daily goal reached!", celebration.title())
            assertEquals(listOf("Share"), celebration.actions.map { it.title.toString() })
            val sharesGoal = shadowOf(celebration.actions.single().actionIntent).savedIntent
            assertEquals("Daily goal reached!", sharesGoal.getStringExtra(AnkiquestShare.EXTRA_TITLE), "it reads the same for anyone")
            val level = shadowOf(manager).getNotification(5_140_009)
            assertEquals("You reached level 3 with 400 XP.", level.text(), "the player is told about it")
            val sharesLevel = shadowOf(level.actions.single().actionIntent).savedIntent
            assertEquals("Level 3", sharesLevel.getStringExtra(AnkiquestShare.EXTRA_TITLE))
            assertEquals(
                "I reached level 3 with 400 XP.",
                sharesLevel.getStringExtra(AnkiquestShare.EXTRA_BODY),
                "friends hear it from the player",
            )
            val share = shadowOf(manager).getNotification(5_140_006)
            assertEquals("🎉 Cerro shared a win", share.title())
            assertEquals(listOf("Reply"), share.actions.map { it.title.toString() }, "the example was already cheered")
            verify { AnkiquestShare.picture("https://anki.example.test/w/example-link-2.png") }
            val reaction = shadowOf(manager).getNotification(5_140_008)
            assertEquals("🎉 Cerro cheered", reaction.title())
            assertEquals(9L, AnkiDroidApp.sharedPrefs().getLong("ankiquestCompletionCursor:${inbox.account}", 0))
        }

    @Test
    fun `sharing a win, cheering one and the stored settings are read`() =
        runBlocking {
            val link = AnkiquestWins.link(1, account.scope)
            assertTrue(link.url.contains("/w/"), link.url)
            assertTrue(link.image.endsWith(".png"), link.image)
            assertTrue(link.text.contains(link.url), link.text)
            assertFalse(AnkiquestFeed.react(6, account.notificationAccount, account.scope))
            val sharing = AnkiquestSharing.settings(account)
            assertEquals(3, sharing.dailyCap)
            assertEquals("ask", sharing.policies["daily_goal"])
            assertTrue(sharing.policies.values.all { it in setOf("private", "ask", "auto") })
            assertEquals(
                AnkiquestDailyGoal.ServerGoal(AnkiquestDailyGoal.Choice(AnkiquestDailyGoal.Mode.BACKLOG, 14), since = 20754, chosen = true),
                AnkiquestDailyGoal.ServerGoal.parse(AnkiquestSharing.goal(account)),
            )
            assertEquals("aki", AnkiquestCompanions.choice(account))
            assertTrue(Ankiquest.setStreakProtection(true))
        }

    @Test
    fun `the unlocks and progress are read for the picker`() =
        runBlocking {
            AnkiquestCapabilities.refresh(account)

            AnkiquestUnlocks.sync(account)

            val found = assertNotNull(AnkiquestUnlocks.found(account))
            val example = JSONObject(example("unlocks"))
            val unlocks = example.getJSONArray("unlocks")
            assertEquals((0 until unlocks.length()).map { unlocks.getString(it) }.toSet(), found.unlocks.map { it.id }.toSet())
            for (id in example.getJSONObject("progress").keys()) {
                val progress = example.getJSONObject("progress").getJSONObject(id)
                val read =
                    assertNotNull(
                        found.progress.entries
                            .firstOrNull { it.key.id == id }
                            ?.value,
                        id,
                    )
                assertEquals(progress.getString("kind"), read.milestone?.id)
                assertEquals(progress.getInt("value") to progress.getInt("goal"), read.value to read.goal)
            }
            assertTrue("GET /api/unlocks/hill" in requests, "$requests")
            assertFalse("POST /api/unlocks/hill" in requests, "the server grants unlocks; the app reports none")
        }

    @Test
    fun `a chibi unlock is reported and the server's answer kept`() =
        runBlocking {
            AnkiquestCapabilities.refresh(account)

            AnkiquestUnlocks.claim(account, AnkiquestChibi.ALL.first())

            val unlocks = JSONObject(example("unlocks_save")).getJSONArray("unlocks")
            val found = assertNotNull(AnkiquestUnlocks.found(account))
            assertEquals((0 until unlocks.length()).map { unlocks.getString(it) }.toSet(), found.ids)
            assertTrue("POST /api/unlocks/hill" in requests, "$requests")
        }

    @Test
    fun `a companion that joined is a shareable moment with its own art`() {
        // Bluma (`bluma`) has a pack whether or not this build bundles the pinned ones.
        AnkiquestTestPacks.useOfficial(File(targetContext.cacheDir, "packs"))
        val entries = JSONArray(example("notifications_companion"))
        val row = (0 until entries.length()).map { entries.getJSONObject(it) }.first { it.optString("topic") == "companion" }

        val moment = assertNotNull(AnkiquestMoments.fromNotice(row))

        assertEquals(AnkiquestMoments.Kind.COMPANION, moment.kind)
        assertEquals(row.getString("moment"), moment.key)
        assertEquals(row.getString("title"), moment.title)
        assertEquals(row.getString("share_title"), moment.shareTitle)
        assertEquals(row.getLong("win"), moment.win)
        assertTrue(AnkiquestMomentCard.tellable(moment))
        assertEquals(AnkiquestCompanion.Choice.BLUMA, AnkiquestMoments.joined(moment))
    }

    @Test
    fun `a moment sent to chosen friends or a group answers its win and can be taken back`() =
        runBlocking {
            undoServer = UndoServer.LEGACY
            val conquest = AnkiquestSharing.MomentRef.Conquest(1_793_097_000_000L)
            val friends = AnkiquestSharing.Audience.Chosen(listOf("cerro"), emptyList())
            val told = AnkiquestSharing.send(account, conquest, friends, "Took me a month!")
            assertEquals(1, told.recipients)
            assertEquals(6L, told.win)
            assertTrue(told.undoable(EXAMPLE_NOW), "Undo while undo_until is ahead")

            val group = AnkiquestSharing.Audience.Chosen(emptyList(), listOf(3L))
            val shared = AnkiquestSharing.send(account, AnkiquestSharing.MomentRef.Win(3), group, null)
            assertEquals(3L, shared.win)
            assertNotNull(shared.undoUntil)

            mockkObject(AnkiquestCapabilities)
            every { AnkiquestCapabilities.has(account, any()) } returns false
            try {
                assertEquals(1, AnkiquestSharing.retract(account, told))
            } finally {
                unmockkObject(AnkiquestCapabilities)
            }
            assertEquals(
                listOf("/api/share/hill/6?until=${told.undoUntil}"),
                shareRetractions.toList(),
                "older servers ignore the selector and keep their original Undo response",
            )
            assertEquals(
                listOf("POST /api/share/hill", "POST /api/share/hill", "DELETE /api/share/hill/6"),
                requests.filter {
                    "/share/" in
                        it
                },
            )
        }

    @Test
    fun `a current weekly place sends the rank and selected audience`() =
        runBlocking<Unit> {
            val told =
                AnkiquestSharing.send(
                    account,
                    AnkiquestSharing.MomentRef.Place(2),
                    AnkiquestSharing.Audience.Chosen(listOf("cerro"), emptyList()),
                    "A good study week",
                )
            val request = shareBodies.single()
            assertEquals("{\"place\":2}", request.getJSONObject("moment").toString())
            val friends = request.getJSONObject("to").getJSONArray("friends")
            assertEquals(listOf("cerro"), (0 until friends.length()).map(friends::getString))
            assertEquals("A good study week", request.getString("note"))
            assertEquals(1, told.recipients)
            assertNotNull(told.undoUntil)
        }

    @Test
    fun `a moment accepts 140 Unicode characters without splitting or rejecting them`() =
        runBlocking {
            val note = "\uD83C\uDF31".repeat(AnkiquestSharing.MAX_NOTE)
            val sent = AnkiquestSharing.send(account, AnkiquestSharing.MomentRef.Win(6), AnkiquestSharing.Audience.Circle, note)
            assertEquals(6L, sent.win)
            assertEquals(note, shareBodies.single().getString("note"))
            assertFailsWith<IllegalArgumentException> {
                AnkiquestSharing.send(account, AnkiquestSharing.MomentRef.Win(6), AnkiquestSharing.Audience.Circle, note + "x")
            }
            assertEquals(1, shareBodies.size, "an overlong note never reaches the server")
        }

    @Test
    fun `older notices and deck names use the common sharing request`() =
        runBlocking<Unit> {
            val cases =
                listOf(
                    AnkiquestSharing.MomentRef.Notification(42) to """{"notification":42}""",
                    AnkiquestSharing.MomentRef.Deck("7", "My Japanese") to """{"deck":{"id":"7","name":"My Japanese"}}""",
                )
            for ((reference, expected) in cases) {
                val sent =
                    AnkiquestSharing.send(
                        account,
                        reference,
                        AnkiquestSharing.Audience.Chosen(listOf("cerro"), listOf(3)),
                        "Proud of this",
                    )
                val request = shareBodies.last()
                assertEquals(expected, request.getJSONObject("moment").toString())
                assertEquals("cerro", request.getJSONObject("to").getJSONArray("friends").getString(0))
                assertEquals(3, request.getJSONObject("to").getJSONArray("groups").getInt(0))
                assertEquals("Proud of this", request.getString("note"))
                assertEquals(1, sent.recipients)
                assertNotNull(sent.undoUntil)
            }
        }

    @Test
    fun `Undo keeps the send selector when cached capabilities predate the server upgrade`() =
        runBlocking {
            val captured = account
            val cached =
                JSONObject()
                    .put("features", JSONArray(listOf("share_moments")))
                    .put("at", EXAMPLE_NOW)
                    .put("scope", captured.scope)
            AnkiDroidApp.sharedPrefs().edit {
                putString(scopedKey(AnkiquestCapabilities.PREF_CAPABILITIES, captured.server), cached.toString())
            }
            AnkiquestCapabilities.forgetMemory()
            assertFalse(AnkiquestCapabilities.has(captured, "share_undo_send"))

            val told =
                AnkiquestSharing.send(
                    captured,
                    AnkiquestSharing.MomentRef.Win(6),
                    AnkiquestSharing.Audience.Chosen(listOf("cerro"), emptyList()),
                    null,
                )
            assertEquals(1, AnkiquestSharing.retract(captured, told))
            assertEquals(listOf("/api/share/hill/6?until=${told.undoUntil}"), shareRetractions.toList())
            assertFailsWith<IllegalArgumentException> { AnkiquestSharing.retract(captured, told.copy(undoUntil = null)) }
            assertEquals(1, shareRetractions.size, "a missing receipt must not send a whole-win DELETE")
        }

    @Test
    fun `send-specific Undo uses the receipt selector from the server`() =
        runBlocking {
            val features = AnkiquestCapabilities.parse(example("capabilities"))
            assertTrue("share_undo_send" in features)
            mockkObject(AnkiquestCapabilities)
            every { AnkiquestCapabilities.has(account, any()) } answers { secondArg<String>() in features }
            try {
                val told =
                    AnkiquestSharing.send(
                        account,
                        AnkiquestSharing.MomentRef.Conquest(1_793_097_000_000L),
                        AnkiquestSharing.Audience.Chosen(listOf("cerro"), emptyList()),
                        null,
                    )
                assertEquals(1_793_269_800_000L, told.undoUntil)
                assertEquals(1, AnkiquestSharing.retract(account, told))
                assertEquals(listOf("/api/share/hill/6?until=${told.undoUntil}"), shareRetractions.toList())

                // A missing receipt cannot accidentally retract every send of this win.
                assertFailsWith<IllegalArgumentException> { AnkiquestSharing.retract(account, told.copy(undoUntil = null)) }
                assertEquals(1, shareRetractions.size)
            } finally {
                unmockkObject(AnkiquestCapabilities)
            }
        }

    @Test
    fun `friends and groups list requests, friends, muted players and groups, and every change answers the list`() =
        runBlocking {
            val overview = AnkiquestSocial.overview(account)
            assertEquals(listOf("friend"), overview.friends.map { it.user })
            assertEquals(listOf("ana"), overview.incoming.map { it.user })
            assertEquals(listOf("cerro"), overview.outgoing.map { it.user })
            assertTrue(overview.isMuted("cerro"))
            val owned = overview.groups.single { it.owner }
            val code = assertNotNull(owned.invite)
            assertTrue(owned.members.any { it.user == "hill" })
            assertTrue(overview.groups.filterNot { it.owner }.all { it.invite == null })
            assertTrue(overview.groups.all { group -> group.members.all { it.display.isNotEmpty() } })

            val invite = AnkiquestSocial.invite(account, code)
            assertEquals(owned.name, invite.name)
            assertEquals(owned.members.size, invite.members)

            val created = AnkiquestSocial.change(account, AnkiquestSocial.Change.CreateGroup("Spanish club"))
            assertNotNull(created.groups.single { it.name == "Spanish club" }.invite)
            val friends = AnkiquestSocial.change(account, AnkiquestSocial.Change.Befriend("ana"))
            assertTrue(friends.friends.any { it.user == "ana" })
            assertTrue(friends.incoming.isEmpty())
            val muted = AnkiquestSocial.change(account, AnkiquestSocial.Change.Mute("cerro"))
            assertEquals(listOf("cerro"), muted.muted.map { it.user })
            assertTrue(
                requests.containsAll(listOf("GET /api/social/hill", "POST /api/social/hill", "GET /api/invites/$code")),
            )
        }

    @Test
    fun `friend goals list invitations, progress and results, and answer every change with the list`() =
        runBlocking {
            val overview = AnkiquestChallenges.overview(account)
            val now = EXAMPLE_NOW
            val invitation = overview.challenges.single { it.invites("hill", now) }
            assertEquals("Fifty reviews each", invitation.title)
            assertTrue(invitation.reviews)
            assertEquals("friend", invitation.creator)
            val days = overview.challenges.single { it.title == "Three study days together" }
            assertEquals(listOf("accepted", "invited", "accepted"), days.members.map { it.status })
            assertEquals(1, days.progressFor("hill"))
            assertEquals(3, days.target)
            assertTrue(days.started && !days.ended(now))
            val together = overview.challenges.single { it.cooperative }
            assertEquals("complete", together.status)
            assertEquals(8, together.progressFor("hill"))
            assertTrue(overview.challenges.single { it.status == "cancelled" }.ended(now))
            assertEquals(listOf("cerro", "friend"), overview.recipients.map { it.user })
            assertEquals("Cerro", overview.suggestion?.friend?.display)
            assertTrue(overview.suggestion!!.weekStart > 0)

            val created =
                AnkiquestChallenges.create(
                    account,
                    AnkiquestChallenges.NewGoal("Three study days together", false, false, 3, 7, listOf("cerro", "friend"), false),
                    "example-request-1",
                )
            assertEquals(listOf("Three study days together"), created.challenges.map { it.title })
            val accepted = AnkiquestChallenges.act(account, invitation.id, "accept")
            assertFalse(accepted.challenges.any { it.invites("hill", now) })
            assertEquals(
                "accepted",
                accepted.challenges
                    .single { it.id == invitation.id }
                    .member("hill")
                    ?.status,
            )
            assertTrue(
                requests.containsAll(
                    listOf(
                        "GET /api/community/challenges/hill",
                        "POST /api/community/challenges/hill",
                        "POST /api/community/challenges/hill/${invitation.id}",
                    ),
                ),
            )
        }

    @Test
    fun `community reminders read the defaults and answer a save with what the server kept`() =
        runBlocking {
            // The server may change its defaults: expect the ones it sent (AnkiquestServerDefaultsTest compares them).
            val sent = JSONObject(example("reminders"))
            val defaults = AnkiquestCommunity.reminders(account)
            for (reminder in AnkiquestCommunity.Reminder.entries) {
                assertEquals(sent.getBoolean(reminder.key), reminder in defaults.enabled, reminder.key)
            }
            assertEquals(sent.getInt("reminder_hour"), defaults.hour)
            assertEquals(sent.getInt("quiet_start"), defaults.quietStart)
            assertEquals(sent.getInt("quiet_end"), defaults.quietEnd)
            assertEquals(sent.getInt("daily_limit"), defaults.dailyLimit)

            val wanted =
                AnkiquestCommunity.Reminders(
                    enabled =
                        setOf(
                            AnkiquestCommunity.Reminder.GENTLE_DAILY,
                            AnkiquestCommunity.Reminder.URGENT_STREAK,
                            AnkiquestCommunity.Reminder.MILESTONE,
                            AnkiquestCommunity.Reminder.WEEKLY_RECAP,
                        ),
                    hour = 19,
                    quietStart = 22,
                    quietEnd = 8,
                    dailyLimit = 2,
                )
            assertEquals(wanted, AnkiquestCommunity.saveReminders(account, wanted))

            val calls = server.requests.filter { it.path == "/api/community/reminders/hill" }
            assertEquals(listOf("GET", "POST"), calls.map { it.method })
            assertEquals(setOf("Bearer hill-token"), calls.map { it.authorization }.toSet())
            // Every field the app sends is one the server's recorded answer keeps.
            val saved = JSONObject(calls.last().body)
            val kept = JSONObject(example("reminders_save"))
            for (key in saved.keys()) {
                assertEquals(kept.get(key), saved.get(key), key)
            }
        }

    @Test
    fun `the community calendar has the month's days, the year's weeks and seasons and their standings`() =
        runBlocking {
            val calendar = AnkiquestCommunity.calendar(account, 2026, 10)
            assertEquals(2026 to 10, calendar.year to calendar.month)
            assertEquals(listOf("2026-10-25", "2026-10-26", "2026-10-27", "2026-10-28"), calendar.days.map { it.key })
            val first = calendar.days.first()
            assertEquals(listOf("hill"), first.winners)
            assertTrue(first.final && first.reconstructed)
            assertEquals("provisional", calendar.days[2].status)
            assertTrue(calendar.days[2].winners.isEmpty())
            val week = calendar.weeks.last()
            assertEquals("2026-10-26" to "2026-11-02", week.start to week.end)
            assertEquals(listOf("hill", "cerro", "friend"), week.standings.map { it.user })
            assertEquals(132, week.margin)
            assertEquals(1, calendar.seasons.size)
            assertEquals("Cerro", calendar.name("cerro"))
            assertEquals("UTC", calendar.timeZone)
            assertEquals(4, calendar.rolloverHour)
            assertTrue(calendar.scoringNote.isNotEmpty())
            assertEquals(week, calendar.find("week:2026-10-26"))
            assertTrue(requests.contains("GET /api/community"))
        }

    @Test
    fun `a conquered card shows its numbers, its label and the owner's choices`() =
        runBlocking {
            val at = 1_793_097_000_000L
            val card = AnkiquestCommunity.conquest(account, "hill", at)
            assertEquals(at, card.at)
            assertEquals(4, card.lapses)
            assertEquals(11, card.answers)
            assertEquals(10, card.days)
            assertEquals("el murciélago", card.label)
            assertTrue(card.mine)
            assertEquals(false, card.told)
            assertEquals(0, card.friends)
            assertEquals(6L, card.win)
            assertTrue(requests.contains("GET /api/conquests/hill/$at"))
            assertFalse(card.undoable(EXAMPLE_NOW), "nothing to take back before telling")
        }

    @Test
    fun `telling friends about a conquered card can be taken back`() =
        runBlocking {
            assertEquals(0, AnkiquestCommunity.untell(account, 1_793_097_000_000L))
            assertTrue(requests.contains("DELETE /api/conquests/hill/1793097000000/tell"))
        }

    @Test
    fun `account settings read sign-ins, devices and the account`() =
        runBlocking {
            val methods = AnkiquestAccountSettings.methods(account)
            assertTrue(methods.account)
            assertTrue(methods.password)
            assertEquals(
                listOf(
                    AnkiquestAccountSettings.Provider("google", "Google", linked = false),
                    AnkiquestAccountSettings.Provider("github", "GitHub", linked = true),
                ),
                methods.providers,
            )
            // Servers before linked_unavailable do not say.
            assertTrue(methods.linkedUnavailable != true, "the example's GitHub is offered")
            assertEquals(methods, AnkiquestAccountSettings.setPassword(account, "old password", "new password!", signOutOthers = false))

            val devices = AnkiquestAccountSettings.devices(account)
            assertEquals(listOf(true, false), devices.map { it.current })
            assertEquals(listOf("Pixel 9", "Pixel 8"), devices.map { it.name })
            assertEquals(listOf(1_793_183_400_000L, null), devices.map { it.lastUsedAt })
            assertEquals(listOf("example-device-1"), AnkiquestAccountSettings.signOutOthers(account).map { it.id })

            val summary = AnkiquestAccountSettings.summary(account)
            assertEquals(AnkiquestAccountSettings.Summary("ana", password = true, confirmedUntil = null, display = "Ana"), summary)

            assertFailsWith<AnkiquestAccountSettings.ForeignAddress>("the example points at another server than this test's") {
                AnkiquestAccountSettings.browser(account, "github", AnkiquestAccountSettings.Purpose.REAUTH)
            }
            assertEquals(
                "https://anki.example.test/auth/oauth/github?ticket=example-ticket-1",
                JSONObject(example("sign_in_browser")).getString("url"),
            )
            assertTrue(
                requests.containsAll(
                    listOf(
                        "GET /api/sign-in/hill",
                        "POST /api/sign-in/hill",
                        "GET /api/devices/hill",
                        "POST /api/devices/hill",
                        "GET /api/accounts/hill",
                    ),
                ),
            )
        }

    @Test
    fun `the record boards and the study calendar are read as the native screens show them`() =
        runBlocking {
            val boards = AnkiquestRecords.records(account).boards
            assertEquals(AnkiquestRecords.Kind.entries, boards.map { it.kind }, "every board, in the website's order")
            assertTrue(boards.all { board -> board.holders.isNotEmpty() && board.holders.all { it.display.isNotEmpty() && it.at > 0 } })
            assertEquals(listOf("hill", "cerro"), boards.first { it.kind == AnkiquestRecords.Kind.DAY }.holders.map { it.user })
            assertEquals(setOf("xp", "days"), boards.map { it.unit }.toSet())
            assertTrue("GET /api/records" in requests)

            val study = AnkiquestRecords.study(account)
            assertEquals(2026, study.year)
            assertTrue(study.year in study.years)
            assertTrue(study.days.zipWithNext().all { (earlier, later) -> earlier.date < later.date })
            assertTrue(study.reviews > 0 && study.studyDays > 0 && study.xp > 0)
            assertTrue(study.days.any { it.reviews == 0 }, "days off are listed too")
            assertNotNull(study.latest)
            assertNotNull(study.lastReceivedAt)
            assertEquals(study.reviews.toInt(), study.heatmap(study.days.last().date).totalReviews.toInt())
            assertTrue("GET /api/study/hill" in requests)
        }

    @Test
    fun `settings sync applies the server's settings and saves a newer one from here`() =
        runBlocking {
            val prefs = AnkiDroidApp.sharedPrefs()
            prefs.edit(commit = true) { putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true) }
            AnkiquestSettingsSync.note(AnkiquestSettingsSync.Setting.OPEN_TODAY)
            assertTrue("settings_sync" in AnkiquestCapabilities.refresh(account))

            AnkiquestSettingsSync.sync(targetContext, AnkiquestSettingsSync.Trigger.CHANGE)

            assertFalse(prefs.getBoolean(AnkiquestNotifier.PREF_RANK, true))
            assertEquals("4", prefs.getString(AnkiquestNotifier.PREF_STREAK_HOURS, null))
            assertTrue(prefs.getBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, false))
            assertTrue(requests.containsAll(listOf("GET /api/settings/hill", "PUT /api/settings/hill")))
        }

    private fun Notification.title() = extras.getCharSequence(Notification.EXTRA_TITLE).toString()

    private fun Notification.text() = extras.getCharSequence(Notification.EXTRA_TEXT).toString()

    private fun route(
        method: String,
        path: String,
        sent: String,
        query: String? = null,
    ): String? {
        val parts = path.removePrefix("/api/").split('/')
        val params = query.orEmpty().split('&')
        return when {
            path == "/api/capabilities" -> "capabilities"
            uploaded == Uploaded.NOT_YET && path == "/api/leaderboard" -> "leaderboard_locked"
            uploaded == Uploaded.NOT_YET && path == "/api/activity/hill" && method == "GET" -> "activity_locked"
            path == "/api/activity/cerro" && method == "GET" -> "activity_share_note"
            path == "/api/leaderboard/hidden/hill" -> "leaderboard_hide"
            path == "/api/activity/hill" && method == "GET" ->
                when (params.firstOrNull { it.startsWith("before=") }) {
                    null -> "activity"
                    "before=15" -> "activity_older"
                    else -> null
                }
            path == "/api/leaderboard" && "scope=global" in params ->
                if ("period=day" in params) "leaderboard_global" else "leaderboard_global_hidden"
            path == "/api/leaderboard" && "period=day" in params -> "leaderboard_day"
            path == "/api/week" -> "week"
            path == "/api/profile/cerro" -> "player_profile"
            parts.size == 2 && parts[0] == "wins" -> "wins"
            parts.size == 3 && parts[0] == "share" && method == "DELETE" ->
                if (undoServer == UndoServer.SCOPED && params.any { it.startsWith("until=") }) "share_undo_send" else "share_undo"
            parts.firstOrNull() == "share" && sent.isNotBlank() && JSONObject(sent).has("moment") -> shareMoment(sent)
            parts.firstOrNull() == "share" && sent.isNotBlank() && JSONObject(sent).optString("to") == "link" -> "share_to_link"
            path == "/api/accounts" && method == "POST" -> "sign_up"
            path == "/api/accounts/tokens" && method == "POST" -> "sign_in"
            path == "/api/leaderboard" -> "leaderboard"
            path == "/api/sign-in/hill" && method == "GET" -> "sign_in_methods"
            path == "/api/sign-in/hill" && JSONObject(sent).optString("action") == "password" -> "password_change"
            path == "/api/sign-in/hill" && JSONObject(sent).optString("action") == "browser" -> "sign_in_browser"
            path == "/api/decks/hill" && method == "POST" && isGlobalSwitch(sent) -> "global_leaderboard_on"
            path == "/api/devices/hill" -> if (method == "GET") "devices" else "devices_sign_out"
            path == "/api/accounts/hill" && method == "GET" -> "account"
            path == "/api/records" -> "records"
            path == "/api/settings/hill" -> if (method == "GET") "settings" else "settings_save"
            path == "/api/unlocks/hill" && method == "GET" -> "unlocks"
            path == "/api/unlocks/hill" && method == "POST" -> "unlocks_save"
            parts.size == 2 && parts[0] == "social" -> if (method == "POST") socialChange(sent) else "social"
            parts.size == 2 && parts[0] == "invites" -> "invite"
            parts.size == 3 && parts[0] == "community" && parts[1] == "challenges" ->
                if (method ==
                    "POST"
                ) {
                    "challenge_create"
                } else {
                    "challenges"
                }
            parts.size == 4 && parts[0] == "community" && parts[1] == "challenges" && method == "POST" -> "challenge_action"
            path == "/api/community" -> "community"
            parts.size == 3 && parts[0] == "community" && parts[1] == "reminders" -> if (method == "POST") "reminders_save" else "reminders"
            parts.size == 3 && parts[0] == "conquests" && method == "GET" -> "conquest"
            parts.size == 4 && parts[0] == "conquests" && parts[3] == "tell" && method == "DELETE" -> "conquest_untell"
            parts.size == 2 && path.startsWith("/api/") -> ROUTES[parts[0]]
            else -> null
        }
    }

    /** Whether [sent] turns the Global listing on and changes no deck, as `global_leaderboard_on` records. */
    private fun isGlobalSwitch(sent: String): Boolean {
        if (sent.isBlank()) {
            return false
        }
        val body = JSONObject(sent)
        return body.optBoolean(AnkiquestBoards.GLOBAL_SETTING) && body.optJSONArray("decks")?.length() == 0
    }

    /** The recorded answer for sending a moment: to a group, or to chosen friends. */
    private fun shareMoment(sent: String): String {
        val groups = JSONObject(sent).optJSONObject("to")?.optJSONArray("groups")
        return if (groups != null && groups.length() > 0) "share_moment_group" else "share_moment"
    }

    /** The recorded answer for one `POST /api/social` action; every action answers the same overview. */
    private fun socialChange(sent: String): String =
        when (JSONObject(sent).optString("action")) {
            "create_group" -> "group_create"
            "mute" -> "mute"
            else -> "social_change"
        }

    private fun example(name: String): String =
        assertNotNull(javaClass.classLoader?.getResource("$EXAMPLES/$name.json"), "$name.json").readText(Charsets.UTF_8)

    private companion object {
        const val EXAMPLES = "ankiquest-api"
        const val EXAMPLE_NOW = 1_793_183_460_000L

        val ROUTES =
            mapOf(
                "profile" to "profile",
                "reviews" to "upload",
                "rank" to "rank",
                "notifications" to "notifications",
                "react" to "react",
                "goal" to "goal",
                "sharing" to "sharing",
                "decks" to "decks",
                "companion" to "companion",
                "streak-freezes" to "streak_freezes",
                "study" to "study",
            )
    }
}
