// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.app.Application
import androidx.core.content.edit
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.AnkiquestSettingsSync.Entry
import com.ichi2.anki.ankiquest.AnkiquestSettingsSync.Local
import com.ichi2.anki.ankiquest.AnkiquestSettingsSync.Setting
import com.ichi2.anki.ankiquest.AnkiquestSettingsSync.Trigger
import com.ichi2.anki.ankiquest.ui.R
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.testutils.EmptyApplication
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Settings sync against `tests/fixtures/synced_settings.json` from the ankiquest server, and a server that merges like it. */
@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestSettingsSyncTest : RobolectricTest() {
    private val fixture =
        JSONObject(
            checkNotNull(javaClass.classLoader?.getResource(FIXTURE)) { "missing $FIXTURE" }.readText(),
        )
    private lateinit var server: AnkiquestTestServer
    private val clock = MockTime(NOW)
    private val requests get() = server.requests.map { "${it.method} ${it.path}" }
    private val sent = CopyOnWriteArrayList<JSONObject>()

    /** What the fake server keeps: key -> {value, updated_at}. */
    private val stored = JSONObject()

    @Volatile private var features = """["settings_sync"]"""

    /** Runs while the server answers a read, as a player changing a setting meanwhile. */
    @Volatile private var duringRead: () -> Unit = {}

    /** Runs while the server answers a capability request. */
    @Volatile private var duringCapabilities: () -> Unit = {}

    /** How the fake server answers; [keep] unless a test replaces it. */
    @Volatile private var answer: (TestRequest) -> TestResponse = ::keep

    @Before
    fun prepare() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        TimeManager.resetWith(clock)
        AnkiquestCapabilities.forgetMemory()
        server = AnkiquestTestServer { answer(it) }
        targetContext.sharedPrefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_URL, server.url)
            putString(AnkiquestPreferences.PREF_USER, "cerro")
            putString(AnkiquestPreferences.PREF_TOKEN, "secret")
        }
    }

    @After
    fun stop() {
        runCatching { server.close() }
        AnkiquestCapabilities.forgetMemory()
        SharedPreferencesTestHook.override = null
    }

    /** The fake server: capabilities, then the stored settings, merging what is sent. */
    private fun keep(request: TestRequest): TestResponse {
        val answer =
            when {
                request.path == "/api/capabilities" -> {
                    duringCapabilities()
                    """{"version":1,"features":$features}"""
                }
                request.method == "GET" -> {
                    duringRead()
                    JSONObject().put("settings", stored).toString()
                }
                else -> {
                    val incoming = JSONObject(request.body).getJSONObject("settings")
                    sent += incoming
                    store(incoming)
                    JSONObject().put("settings", stored).toString()
                }
            }
        return TestResponse(bytes = answer.toByteArray())
    }

    /** The server's rule: per key, the later time wins and a tie keeps the stored value. */
    private fun store(incoming: JSONObject) {
        for (key in incoming.keys()) {
            val entry = incoming.getJSONObject(key)
            val old = stored.optJSONObject(key)
            if (old == null || entry.getLong("updated_at") > old.getLong("updated_at")) {
                stored.put(key, entry)
            }
        }
    }

    private fun entry(
        value: Any,
        at: Long,
    ) = JSONObject().put("value", value).put("updated_at", at)

    private fun records(): JSONObject = JSONObject(assertNotNull(prefs().getString(AnkiquestSettingsSync.PREF_CHANGED, null)))

    private fun prefs() = targetContext.sharedPrefs()

    private fun switchOff() = prefs().edit(commit = true) { putBoolean(AnkiquestSettingsSync.PREF_SWITCH, false) }

    private fun account() = assertNotNull(HomeAccount.current())

    private fun cases(name: String): List<JSONObject> = fixture.getJSONArray(name).objects()

    @Test
    fun `the synced keys are the fixture's Android keys`() {
        val keys = cases("keys").filter { !it.isNull("android") }
        assertEquals(keys.map { it.getString("key") }.toSet(), Setting.entries.map { it.key }.toSet())
        for (row in keys) {
            val setting = Setting.entries.single { it.key == row.getString("key") }
            assertEquals(row.getString("android"), setting.pref, row.toString())
            assertEquals(setting.decode(row.get("default")), setting.default, row.toString())
            assertTrue(setting.usable(setting.decode(row.get("default"))), row.toString())
            when (row.getString("type")) {
                "bool" -> assertFalse(setting.usable(1), row.toString())
                "int" -> {
                    assertTrue(setting.usable(row.getInt("min")) && setting.usable(row.getInt("max")), row.toString())
                    assertFalse(setting.usable(row.getInt("min") - 1) || setting.usable(row.getInt("max") + 1), row.toString())
                    assertFalse(setting.usable(true), row.toString())
                }
                "countdowns" -> {
                    assertEquals(AnkiquestCountdowns.FEATURE, setting.feature, row.toString())
                    assertFalse(setting.usable(true), row.toString())
                    assertFalse(setting.usable(setting.decode(JSONArray("[1]"))), row.toString())
                }
                "optimize_reminder", "donation_prompt" -> {
                    assertEquals(null, setting.feature, row.toString())
                    assertFalse(setting.usable(true), row.toString())
                    assertFalse(setting.usable(setting.decode(JSONObject("""{"kind":"later"}"""))), row.toString())
                }
                else -> error("unknown type in $row")
            }
        }

        // The settings screen stores these under its own resource keys.
        assertEquals(Setting.MOOD_ICON.pref, targetContext.getString(R.string.ankiquest_mood_icon_key))
        assertEquals(Setting.OPEN_TODAY.pref, targetContext.getString(R.string.ankiquest_open_today_key))
        assertEquals(Setting.ASK_TO_SHARE_DECKS.pref, targetContext.getString(R.string.ankiquest_deck_share_ask_key))
        assertEquals(Setting.STREAK_CUE.pref, targetContext.getString(R.string.ankiquest_streak_cue_key))
    }

    @Test
    fun `the switch matches the fixture and the desktop wording`() {
        val switch = fixture.getJSONObject("switch")
        assertEquals(switch.getString("android"), AnkiquestSettingsSync.PREF_SWITCH)
        assertEquals(switch.getString("android"), targetContext.getString(R.string.ankiquest_sync_settings_key))
        assertEquals(switch.getString("title"), targetContext.getString(R.string.ankiquest_sync_settings_title))
        assertEquals(switch.getString("summary"), targetContext.getString(R.string.ankiquest_sync_settings_summary))
        assertEquals(switch.getBoolean("default"), AnkiquestSettingsSync.enabled(prefs()))
    }

    @Test
    fun `only the prompt timing can sync across devices`() {
        val setting = Setting.DONATION_PROMPT
        val invalid =
            listOf(
                JSONObject().put("kind", "enrolled").put("disclosure", 1),
                JSONObject().put("kind", "unasked").put("consent", true),
                JSONObject().put("kind", "ask_later").put("until_ms", false),
                JSONObject().put("kind", "ask_later").put("until_ms", -1),
            )
        for (value in invalid) {
            assertFalse(setting.usable(setting.decode(value)), value.toString())
        }
        for (until in listOf(0L, Long.MAX_VALUE)) {
            val stored = setting.decode(JSONObject().put("kind", "ask_later").put("until_ms", until))
            prefs().edit(commit = true) { setting.write(this, stored) }
            assertEquals(stored, setting.read(prefs()))
        }
    }

    @Test
    fun `merging matches the fixture's client cases`() {
        val cases = cases("client_merge")
        check(cases.isNotEmpty())
        for (case in cases) {
            val setting = Setting.entries.single { it.key == case.getString("key") }
            val local = case.getJSONObject("local").let { Local(setting.decode(it.get("value")), it.getLong("changed_at")) }
            val remote = case.optJSONObject("remote")?.let { Entry(setting.decode(it.get("value")), it.getLong("updated_at")) }
            val result = AnkiquestSettingsSync.merge(setting, local, remote)
            val expected = case.getJSONObject("expected")
            assertEquals(setting.decode(expected.get("value")), result.value, case.getString("name"))
            assertEquals(expected.getLong("changed_at"), result.changedAt, case.getString("name"))
            val push = expected.optJSONObject("push")
            assertEquals(
                push?.let { Entry(setting.decode(it.get("value")), it.getLong("updated_at")) },
                result.push,
                case.getString("name"),
            )
        }
    }

    @Test
    fun `answers keep well-formed entries only`() {
        val answer =
            JSONObject(
                """{"settings":{"notify_rank":{"value":false,"updated_at":5},"streak_warning_hours":{"value":2.5,"updated_at":5},
                "session_summary":{"value":true,"updated_at":-1},"mood_icon":{"updated_at":5},"open_today":7,
                "future_setting":{"value":{"a":1},"updated_at":5}}}""",
            )
        val entries = AnkiquestSettingsSync.entries(answer)
        assertEquals(setOf("notify_rank", "streak_warning_hours", "future_setting"), entries.keys)
        assertEquals(Entry(false, 5), entries["notify_rank"])
        assertFalse(Setting.STREAK_WARNING_HOURS.usable(entries.getValue("streak_warning_hours").value), "a fraction is not usable")
        assertTrue(AnkiquestSettingsSync.entries(JSONObject()).isEmpty())
    }

    @Test
    fun `newer server values are applied and newer local ones sent, with the server's time kept`() =
        runBlocking {
            stored.put("notify_rank", entry(false, NOW - 5_000))
            stored.put("streak_warning_hours", entry(6, NOW - 5_000))
            stored.put("future_setting", entry("kept", NOW - 5_000))
            stored.put("open_today", entry(false, NOW - 9_000))
            prefs().edit(commit = true) { putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true) }
            assertTrue(AnkiquestSettingsSync.note(Setting.OPEN_TODAY))
            // A choice made before sync existed and different from the default goes up as the oldest change.
            prefs().edit(commit = true) { putBoolean(AnkiquestPreferences.PREF_ASK_DECK_SHARE, false) }

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertFalse(prefs().getBoolean(AnkiquestNotifier.PREF_RANK, true))
            assertEquals("6", prefs().getString(AnkiquestNotifier.PREF_STREAK_HOURS, null), "kept as text")
            assertTrue(prefs().getBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, false))
            val push = sent.single()
            assertEquals(setOf("open_today", "ask_to_share_decks"), push.keys().asSequence().toSet())
            assertEquals(NOW, push.getJSONObject("open_today").getLong("updated_at"))
            assertEquals(0L, push.getJSONObject("ask_to_share_decks").getLong("updated_at"))
            assertEquals("kept", stored.getJSONObject("future_setting").getString("value"), "unknown keys stay on the server")

            val records = records()
            assertEquals(NOW - 5_000, records.getJSONObject("notify_rank").getLong("at"))
            assertEquals(NOW, records.getJSONObject("open_today").getLong("at"))
            assertEquals(0L, records.getJSONObject("session_summary").getLong("at"))
            assertNull(records.optJSONObject("future_setting"))
        }

    @Test
    fun `a change from a fast clock takes the server's time, so it is not sent again`() =
        runBlocking {
            prefs().edit(commit = true) { putBoolean(AnkiquestNotifier.PREF_RANK, false) }
            assertTrue(AnkiquestSettingsSync.note(Setting.NOTIFY_RANK))
            // The server stores a future time as its own now.
            answer = { request ->
                val body =
                    when {
                        request.path == "/api/capabilities" -> """{"version":1,"features":["settings_sync"]}"""
                        request.method == "GET" -> """{"settings":{}}"""
                        else -> """{"settings":{"notify_rank":{"value":false,"updated_at":${NOW - 1_000}}}}"""
                    }
                TestResponse(bytes = body.toByteArray())
            }

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertEquals(NOW - 1_000, records().getJSONObject("notify_rank").getLong("at"))
        }

    @Test
    fun `a setting changed while the server answers keeps its value and is sent next time`() =
        runBlocking {
            stored.put("streak_warning_hours", entry(6, NOW - 5_000))
            duringRead = {
                prefs().edit(commit = true) { putString(AnkiquestNotifier.PREF_STREAK_HOURS, "3") }
                AnkiquestSettingsSync.note(Setting.STREAK_WARNING_HOURS)
            }

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertEquals("3", prefs().getString(AnkiquestNotifier.PREF_STREAK_HOURS, null))
            assertEquals(NOW, records().getJSONObject("streak_warning_hours").getLong("at"))

            duringRead = {}
            clock.addM(1)
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertEquals(3, stored.getJSONObject("streak_warning_hours").getInt("value"))
            assertEquals("3", prefs().getString(AnkiquestNotifier.PREF_STREAK_HOURS, null))
        }

    @Test
    fun `with the switch off nothing is sent or applied, and changes still get their time`() =
        runBlocking {
            stored.put("notify_rank", entry(false, NOW - 5_000))
            prefs().edit(commit = true) {
                putBoolean(AnkiquestSettingsSync.PREF_SWITCH, false)
                putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true)
            }
            assertTrue(AnkiquestSettingsSync.note(Setting.OPEN_TODAY))

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertTrue(requests.none { it.contains("/api/settings/") })
            assertTrue(prefs().getBoolean(AnkiquestNotifier.PREF_RANK, true))
            assertEquals(NOW, records().getJSONObject("open_today").getLong("at"))
        }

    @Test
    fun `switching sync off during a read prevents the following write`() =
        runBlocking {
            prefs().edit(commit = true) { putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true) }
            assertTrue(AnkiquestSettingsSync.note(Setting.OPEN_TODAY))
            duringRead = { switchOff() }

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertEquals(listOf("GET /api/capabilities", "GET /api/settings/cerro"), requests.toList())
            assertTrue(sent.isEmpty(), "the switch stopped outgoing changes")
        }

    @Test
    fun `switching sync off while the read waits for IO prevents the request`() =
        runBlocking {
            switchOffBeforeIo(1)

            assertTrue(requests.isEmpty(), "the queued read must respect the switch")
        }

    @Test
    fun `switching sync off while the write waits for IO prevents the request`() =
        runBlocking {
            prefs().edit(commit = true) { putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true) }
            assertTrue(AnkiquestSettingsSync.note(Setting.OPEN_TODAY))

            switchOffBeforeIo(2)

            assertEquals(listOf("GET /api/settings/cerro"), requests.toList())
            assertTrue(sent.isEmpty(), "the queued write must respect the switch")
        }

    /** Turns sync off after the request is queued, before its IO work begins. */
    private suspend fun switchOffBeforeIo(at: Int) {
        AnkiquestCapabilities.current(account())
        server.requests.clear()
        val io = Dispatchers.IO
        val dispatched = AtomicInteger()
        val queued =
            object : CoroutineDispatcher() {
                override fun dispatch(
                    context: CoroutineContext,
                    block: Runnable,
                ) {
                    if (dispatched.incrementAndGet() == at) {
                        switchOff()
                    }
                    io.dispatch(context, block)
                }
            }

        mockkStatic(Dispatchers::class)
        try {
            every { Dispatchers.IO } returns queued
            AnkiquestSettingsSync.sync(targetContext, Trigger.CHANGE)
        } finally {
            unmockkStatic(Dispatchers::class)
        }
        assertEquals(at, dispatched.get(), "the requested IO boundary was reached")
    }

    @Test
    fun `switching sync off while capabilities are fetched prevents the read`() =
        runBlocking {
            prefs().edit(commit = true) { putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true) }
            assertTrue(AnkiquestSettingsSync.note(Setting.OPEN_TODAY))
            duringCapabilities = { switchOff() }

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertEquals(listOf("GET /api/capabilities"), requests.toList())
            assertTrue(sent.isEmpty(), "the switch stopped outgoing changes")
        }

    @Test
    fun `changes held back by the switch are sent once it is on again`() =
        runBlocking {
            prefs().edit(commit = true) { putBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, true) }
            assertTrue(AnkiquestSettingsSync.note(Setting.OPEN_TODAY))
            duringRead = { switchOff() }
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertTrue(sent.isEmpty())

            // The value and its change time wait here until the switch is on again.
            assertEquals(NOW, records().getJSONObject("open_today").getLong("at"))
            duringRead = {}
            clock.addM(1)
            prefs().edit(commit = true) { putBoolean(AnkiquestSettingsSync.PREF_SWITCH, true) }
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            val push = sent.single()
            assertEquals(entry(true, NOW).toString(), push.getJSONObject("open_today").toString())
            assertTrue(prefs().getBoolean(AnkiquestNavigation.PREF_OPEN_TODAY, false))
        }

    @Test
    fun `a server without settings sync is not asked`() =
        runBlocking {
            features = """["wins"]"""
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertEquals(listOf("GET /api/capabilities"), requests.toList())
        }

    @Test
    fun `the regular poll syncs at most once a minute`() =
        runBlocking {
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            AnkiquestSettingsSync.sync(targetContext, Trigger.POLL)
            assertEquals(1, requests.count { it == "GET /api/settings/cerro" })
            clock.addM(1)
            AnkiquestSettingsSync.sync(targetContext, Trigger.POLL)
            assertEquals(2, requests.count { it == "GET /api/settings/cerro" })
        }

    @Test
    fun `a value applied by a sync is not taken for a change made here`() =
        runBlocking {
            stored.put("mood_icon", entry(false, NOW - 5_000))
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertFalse(prefs().getBoolean(AnkiquestIcon.PREF_ENABLED, true))
            assertFalse(AnkiquestSettingsSync.note(Setting.MOOD_ICON))
            assertEquals(NOW - 5_000, records().getJSONObject("mood_icon").getLong("at"))
        }

    @Test
    fun `changing a synced setting sends it`() {
        runBlocking { AnkiquestCapabilities.refresh(account()) }
        AnkiquestSettingsSync.listen(ApplicationProvider.getApplicationContext<Application>())
        prefs().edit(commit = true) { putBoolean(AnkiquestStreakCue.PREF_ENABLED, false) }

        val deadline = System.currentTimeMillis() + WAIT_MS
        while (sent.none { it.has("streak_cue") } && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        val push = assertNotNull(sent.firstOrNull { it.has("streak_cue") }, "sent after the change")
        assertEquals(entry(false, NOW).toString(), push.getJSONObject("streak_cue").toString())
    }

    @Test
    fun `countdowns sync only with a server that keeps them`() =
        runBlocking {
            AnkiquestCountdowns.write(prefs(), SPANISH)
            assertTrue(AnkiquestSettingsSync.note(Setting.COUNTDOWNS))

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertTrue(sent.none { it.has("countdowns") }, "an older server would refuse a long list")

            features = """["settings_sync","countdowns"]"""
            AnkiquestCapabilities.refresh(account())
            AnkiquestSettingsSync.sync(targetContext, Trigger.CHANGE)
            val push = assertNotNull(sent.lastOrNull { it.has("countdowns") }, "sent once the server keeps them")
            assertEquals(SPANISH.toJson().toString(), push.getJSONObject("countdowns").getJSONArray("value").toString())
            assertEquals(NOW, push.getJSONObject("countdowns").getLong("updated_at"))
        }

    @Test
    fun `a newer countdown list from another device replaces the one here`() =
        runBlocking {
            features = """["settings_sync","countdowns"]"""
            stored.put("countdowns", entry(SPANISH.toJson(), NOW - 1_000))

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertEquals(SPANISH, AnkiquestCountdowns.read(prefs()))
            assertTrue(sent.none { it.has("countdowns") })
        }

    private fun signIn(user: String) {
        prefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_USER, user)
            putString(AnkiquestPreferences.PREF_TOKEN, "$user-token")
        }
        AnkiquestSettingsSync.switchOwner(prefs())
    }

    private fun signOut() {
        prefs().edit(commit = true) {
            remove(AnkiquestPreferences.PREF_USER)
            remove(AnkiquestPreferences.PREF_TOKEN)
        }
        AnkiquestSettingsSync.switchOwner(prefs())
    }

    /** Saves [list] here as the player would, with the time of the change. */
    private fun save(list: AnkiquestCountdowns.Countdowns) {
        AnkiquestCountdowns.write(prefs(), list)
        AnkiquestSettingsSync.note(Setting.COUNTDOWNS)
    }

    private fun signedOut() = AnkiquestSettingsSync.signedOut(Setting.COUNTDOWNS, prefs())

    @Test
    fun `the donation prompt follows the signed in account`() {
        AnkiquestSettingsSync.switchOwner(prefs())
        val setting = Setting.DONATION_PROMPT
        val never = setting.decode(JSONObject().put("kind", "never_ask"))
        prefs().edit(commit = true) { setting.write(this, never) }
        AnkiquestSettingsSync.note(setting)

        signIn("second")
        assertEquals(setting.default, setting.read(prefs()))
        assertEquals(0L, records().getJSONObject(setting.key).getLong("at"))
        signIn("cerro")
        assertEquals(never, setting.read(prefs()))
        assertEquals(NOW, records().getJSONObject(setting.key).getLong("at"))
    }

    @Test
    fun `a stored enrollment cannot be replayed as a synced prompt`() {
        val corrupt = """{"donation_prompt":{"value":{"kind":"enrolled","disclosure":1},"at":5}}"""
        prefs().edit(commit = true) {
            putString(AnkiquestSettingsSync.PREF_CHANGED, corrupt)
            putBoolean(AnkiquestNotifier.PREF_RANK, false)
        }
        AnkiquestSettingsSync.note(Setting.NOTIFY_RANK)
        assertFalse(records().has(Setting.DONATION_PROMPT.key))
    }

    /** Signed out with [DRIVING], then signed in to a server that keeps [SPANISH]. */
    private fun signInWithSignedOutList() {
        features = """["settings_sync","countdowns"]"""
        stored.put("countdowns", entry(SPANISH.toJson(), NOW - 1_000))
        AnkiquestSettingsSync.switchOwner(prefs())
        signOut()
        save(DRIVING)
        signIn("cerro")
    }

    @Test
    fun `each account keeps its own countdowns`() {
        AnkiquestSettingsSync.switchOwner(prefs())
        save(SPANISH)

        signIn("second")
        assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, AnkiquestCountdowns.read(prefs()))
        assertEquals(0L, records().getJSONObject("countdowns").getLong("at"), "a sync sends nothing of the first account's")

        signIn("cerro")
        assertEquals(SPANISH, AnkiquestCountdowns.read(prefs()))
        assertEquals(NOW, records().getJSONObject("countdowns").getLong("at"))
    }

    @Test
    fun `private countdowns are not uploaded to the next account`() =
        runBlocking {
            // Aldana's regression from the review of #419: the sync must not wait for the
            // preference listener to put the previous player's list away.
            features = """["settings_sync","countdowns"]"""
            AnkiquestSettingsSync.switchOwner(prefs())
            save(SPANISH)
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            sent.clear()

            // The next account already has an older, empty list on the server.
            stored.put("countdowns", entry(JSONArray(), NOW - 10_000))
            prefs().edit(commit = true) {
                putString(AnkiquestPreferences.PREF_USER, "another-player")
                putString(AnkiquestPreferences.PREF_TOKEN, "another-token")
            }
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertTrue(sent.none { it.has("countdowns") }, "the previous player's event must not be sent with another token")
            assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, AnkiquestCountdowns.read(prefs()))

            // Signing back in with a refreshed token restores this account's list.
            prefs().edit(commit = true) {
                putString(AnkiquestPreferences.PREF_USER, "cerro")
                putString(AnkiquestPreferences.PREF_TOKEN, "refreshed-token")
            }
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertEquals(SPANISH, AnkiquestCountdowns.read(prefs()))
        }

    /**
     * The first account chooses [chosen] and syncs it, then another account with nothing on the
     * server signs in and syncs. Returns the settings that account's requests sent.
     */
    private suspend fun chooseThenSwitch(chosen: AnkiquestOptimizeReminder.State): List<JSONObject> {
        AnkiquestSettingsSync.switchOwner(prefs())
        AnkiquestOptimizeReminder.remember(chosen, prefs())
        assertTrue(AnkiquestSettingsSync.note(Setting.OPTIMIZE_REMINDER))
        AnkiquestSettingsSync.sync(targetContext, Trigger.START)
        assertEquals(entry(AnkiquestOptimizeReminder.encode(chosen), NOW).toString(), stored.getJSONObject("optimize_reminder").toString())

        // The next account is empty on the server.
        stored
            .keys()
            .asSequence()
            .toList()
            .forEach { stored.remove(it) }
        val before = server.requests.size
        prefs().edit(commit = true) {
            putString(AnkiquestPreferences.PREF_USER, "another-player")
            putString(AnkiquestPreferences.PREF_TOKEN, "another-token")
        }
        AnkiquestSettingsSync.sync(targetContext, Trigger.START)
        // The settings requests; capabilities need no token.
        val requests = server.requests.drop(before).filter { it.path.startsWith("/api/settings/") }
        assertTrue(requests.isNotEmpty(), "the next account synced")
        assertTrue(requests.all { it.authorization?.contains("another-token") == true }, "with the next account's token")
        return requests.filter { it.method == "PUT" }.map { JSONObject(it.body).getJSONObject("settings") }
    }

    /** Checks that nothing of [chosen] went to the next account and that it starts from the default. */
    private suspend fun assertNotSentToTheNextAccount(chosen: AnkiquestOptimizeReminder.State) {
        val sentToNext = chooseThenSwitch(chosen)
        assertTrue(sentToNext.none { it.has("optimize_reminder") }, "$chosen and its time must not go out with another token")
        assertEquals(AnkiquestOptimizeReminder.State.On, AnkiquestOptimizeReminder.state(prefs()))
        assertEquals(0L, records().getJSONObject("optimize_reminder").getLong("at"))
    }

    @Test
    fun `the optimize reminder's dismissal is not sent to the next account`() =
        runBlocking { assertNotSentToTheNextAccount(AnkiquestOptimizeReminder.State.Dismissed(OPTIMIZED)) }

    @Test
    fun `the optimize reminder's snooze is not sent to the next account`() =
        runBlocking {
            val week = AnkiquestOptimizeReminder.SNOOZE_DAYS * AnkiquestOptimizeReminder.DAY_MS
            assertNotSentToTheNextAccount(AnkiquestOptimizeReminder.State.Snoozed(NOW + week))
        }

    @Test
    fun `signing back in restores the account's optimize reminder`() =
        runBlocking {
            val chosen = AnkiquestOptimizeReminder.State.Dismissed(OPTIMIZED)
            chooseThenSwitch(chosen)

            prefs().edit(commit = true) {
                putString(AnkiquestPreferences.PREF_USER, "cerro")
                putString(AnkiquestPreferences.PREF_TOKEN, "refreshed-token")
            }
            AnkiquestSettingsSync.switchOwner(prefs())
            assertEquals(chosen, AnkiquestOptimizeReminder.state(prefs()))
            assertEquals(NOW, records().getJSONObject("optimize_reminder").getLong("at"))
        }

    @Test
    fun `signing in does not publish the signed-out list`() =
        runBlocking {
            features = """["settings_sync","countdowns"]"""
            AnkiquestSettingsSync.switchOwner(prefs())
            signOut()
            save(DRIVING)

            prefs().edit(commit = true) {
                putString(AnkiquestPreferences.PREF_USER, "cerro")
                putString(AnkiquestPreferences.PREF_TOKEN, "new-token")
            }
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertTrue(sent.none { it.has("countdowns") }, "signing in does not publish the signed-out list")
            assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, AnkiquestCountdowns.read(prefs()))
            assertEquals(DRIVING, signedOut())
        }

    @Test
    fun `a new token for the same account keeps its countdowns`() {
        AnkiquestSettingsSync.switchOwner(prefs())
        save(SPANISH)

        prefs().edit(commit = true) { putString(AnkiquestPreferences.PREF_TOKEN, "new-token") }
        AnkiquestSettingsSync.switchOwner(prefs())

        assertEquals(SPANISH, AnkiquestCountdowns.read(prefs()))
    }

    @Test
    fun `countdowns made while signed out stay on this phone`() {
        AnkiquestSettingsSync.switchOwner(prefs())
        save(SPANISH)
        signOut()
        assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, AnkiquestCountdowns.read(prefs()))
        save(DRIVING)

        signIn("first-login")
        assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, AnkiquestCountdowns.read(prefs()))
        assertEquals(DRIVING, signedOut())

        signOut()
        assertEquals(DRIVING, AnkiquestCountdowns.read(prefs()))
    }

    @Test
    fun `signing in offers them once the account's settings have synced`() =
        runBlocking {
            signInWithSignedOutList()
            assertEquals(AnkiquestSettingsSync.Offer.AFTER_SYNC, AnkiquestSettingsSync.offer)
            assertNull(AnkiquestCountdownImport.pending(prefs()), "the account's list is not known yet")

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            val pending = assertNotNull(AnkiquestCountdownImport.pending(prefs()))
            assertEquals("cerro", pending.user)
            assertEquals(1, pending.count)
            assertNull(AnkiquestCountdownImport.pending(prefs()), "asked once")

            AnkiquestCountdownImport.accept(prefs(), pending)
            assertEquals(AnkiquestCountdowns.Countdowns(SPANISH.events + DRIVING.events), AnkiquestCountdowns.read(prefs()))
            assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, signedOut())

            AnkiquestSettingsSync.sync(targetContext, Trigger.CHANGE)
            val push = assertNotNull(sent.lastOrNull { it.has("countdowns") })
            assertEquals(
                AnkiquestCountdowns.Countdowns(SPANISH.events + DRIVING.events).toJson().toString(),
                push.getJSONObject("countdowns").getJSONArray("value").toString(),
            )
        }

    @Test
    fun `declining keeps them on this phone, shown while signed out`() =
        runBlocking {
            signInWithSignedOutList()
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            assertNotNull(AnkiquestCountdownImport.pending(prefs()))

            assertEquals(SPANISH, AnkiquestCountdowns.read(prefs()))
            assertEquals(DRIVING, signedOut())
            signOut()
            assertEquals(DRIVING, AnkiquestCountdowns.read(prefs()))
        }

    @Test
    fun `a list changed while the question is open is left alone and asked about again`() =
        runBlocking {
            signInWithSignedOutList()
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            val pending = assertNotNull(AnkiquestCountdownImport.pending(prefs()))

            val both = AnkiquestCountdowns.Countdowns(SPANISH.events + DRIVING.events)
            save(both)
            assertFalse(AnkiquestCountdownImport.accept(prefs(), pending))

            assertEquals(both, AnkiquestCountdowns.read(prefs()))
            assertEquals(DRIVING, signedOut())
            assertEquals(AnkiquestSettingsSync.Offer.AFTER_SYNC, AnkiquestSettingsSync.offer)
        }

    @Test
    fun `another account signed in while the question is open is not changed`() =
        runBlocking {
            signInWithSignedOutList()
            AnkiquestSettingsSync.sync(targetContext, Trigger.START)
            val pending = assertNotNull(AnkiquestCountdownImport.pending(prefs()))

            signIn("second")
            assertFalse(AnkiquestCountdownImport.accept(prefs(), pending))

            assertEquals(AnkiquestCountdowns.Countdowns.EMPTY, AnkiquestCountdowns.read(prefs()))
            assertEquals(DRIVING, signedOut())
        }

    @Test
    fun `no offer before the account's countdowns have synced`() =
        runBlocking {
            signInWithSignedOutList()
            features = """["settings_sync"]"""
            AnkiquestCapabilities.forgetMemory()

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertNull(AnkiquestCountdownImport.pending(prefs()))
            assertEquals(AnkiquestSettingsSync.Offer.AFTER_SYNC, AnkiquestSettingsSync.offer)
        }

    @Test
    fun `a failed sync offers nothing yet`() =
        runBlocking {
            signInWithSignedOutList()
            server.close()

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertNull(AnkiquestCountdownImport.pending(prefs()))
            assertEquals(AnkiquestSettingsSync.Offer.AFTER_SYNC, AnkiquestSettingsSync.offer)
        }

    @Test
    fun `nothing to add offers nothing`() =
        runBlocking {
            features = """["settings_sync","countdowns"]"""
            stored.put("countdowns", entry(DRIVING.toJson(), NOW - 1_000))
            AnkiquestSettingsSync.switchOwner(prefs())
            signOut()
            save(DRIVING)
            signIn("cerro")

            AnkiquestSettingsSync.sync(targetContext, Trigger.START)

            assertNull(AnkiquestCountdownImport.pending(prefs()))
            assertEquals(AnkiquestSettingsSync.Offer.NONE, AnkiquestSettingsSync.offer)
        }

    @Test
    fun `with the switch off the offer comes at once`() {
        AnkiquestSettingsSync.switchOwner(prefs())
        signOut()
        save(DRIVING)
        switchOff()

        signIn("cerro")

        val pending = assertNotNull(AnkiquestCountdownImport.pending(prefs()))
        AnkiquestCountdownImport.accept(prefs(), pending)
        assertEquals(DRIVING, AnkiquestCountdowns.read(prefs()))
        assertTrue(requests.isEmpty())
    }

    private companion object {
        val DRIVING =
            AnkiquestCountdowns.Countdowns(
                listOf(AnkiquestCountdowns.Countdown("Driving test", java.time.LocalDate.of(2027, 1, 10), null)),
            )
        val SPANISH =
            AnkiquestCountdowns.Countdowns(
                listOf(AnkiquestCountdowns.Countdown("Spanish exam", java.time.LocalDate.of(2026, 11, 25), "Spanish::A1")),
            )
        const val NOW = 1_793_183_400_000L
        const val OPTIMIZED = 1_786_334_400_000L
        const val WAIT_MS = 5_000L
        const val FIXTURE = "ankiquest/synced_settings.json"
    }
}
