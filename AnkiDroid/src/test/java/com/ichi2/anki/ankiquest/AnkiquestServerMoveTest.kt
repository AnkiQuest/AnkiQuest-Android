// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.ichi2.testutils.EmptyApplication
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestServerMoveTest : RobolectricTest() {
    private lateinit var old: AnkiquestTestServer
    private lateinit var main: AnkiquestTestServer
    private lateinit var oldUrl: String
    private lateinit var mainUrl: String
    private val mainRequests = CopyOnWriteArrayList<Pair<String, String?>>()

    @Volatile private var mainStatus = 200

    @Volatile private var publicUrl: String? = null

    /** Whether the old address answers; when false it drops the connection, as for a device that is offline. */
    @Volatile private var oldOnline = true

    private val prefs get() = AnkiDroidApp.sharedPrefs()

    @Before
    fun prepare() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        TimeManager.resetWith(MockTime(1_750_000_000_000))
        AnkiquestCapabilities.forgetMemory()
        // The stand-in servers speak plain http; only the address check is relaxed for them.
        AnkiquestServerMove.acceptable = { true }
        main =
            serve { path, authorization ->
                mainRequests += path to authorization
                if (path == "/api/devices/cerro" && authorization == "Bearer secret") mainStatus to """{"devices":[]}""" else 401 to "{}"
            }
        mainUrl = main.url
        old =
            serve { path, _ ->
                if (!oldOnline) {
                    throw IOException("offline")
                } else if (path == "/api/capabilities") {
                    200 to
                        JSONObject()
                            .put("version", 1)
                            .put("features", JSONArray(listOf("wins")))
                            .put("public_url", publicUrl)
                            .toString()
                } else {
                    404 to "{}"
                }
            }
        oldUrl = old.url
        publicUrl = "$mainUrl/"
        prefs.edit {
            putString(AnkiquestPreferences.PREF_URL, oldUrl)
            putString(AnkiquestPreferences.PREF_USER, "cerro")
            putString(AnkiquestPreferences.PREF_TOKEN, "secret")
        }
    }

    @After
    fun stop() {
        runCatching { old.close() }
        runCatching { main.close() }
        AnkiquestServerMove.acceptable = { it.isHttps }
        AnkiquestCapabilities.forgetMemory()
        SharedPreferencesTestHook.override = null
    }

    private fun serve(answer: (String, String?) -> Pair<Int, String>) =
        AnkiquestTestServer { request ->
            val (status, body) = answer(request.path, request.authorization)
            TestResponse(status, body.toByteArray())
        }

    private fun account() = assertNotNull(HomeAccount.current(prefs))

    /** Per-account records as the app keeps them, keyed by address, account and hashes of both. */
    private fun remember(account: HomeAccount) {
        prefs.edit {
            putLong("ankiquestUploadedThrough:${account.notificationAccount}", 1234L)
            putBoolean("ankiquestInitialSyncDone:${account.notificationAccount}", true)
            putLong("ankiquestCompletionCursor:${account.notificationAccount}", 77L)
            putString("ankiquestCompanion:${account.scope}", "ankilope")
            putLong("ankiquestInboxSyncedAt:${account.scope}", 99L)
            putBoolean(scopedKey("ankiquestGoalSetupShown", sha256(account.server, account.user)), true)
            putString("ankiquestWidgetBoard:5", JSONObject().put("account", account.scope).put("board", "[]").toString())
            putStringSet("ankiquestDeckShareAsked", setOf("${account.scope}:20000:1"))
            putString(
                "ankiquestLastStudySession",
                JSONObject().put("account", HomeAccount.fingerprint(prefs.all)).put("reviews", 3).toString(),
            )
            putLong("ankiquestUploadedThrough:http://elsewhere.test/bo", 5L)
            putString("syncBaseUrl", oldUrl)
        }
    }

    @Test
    fun `renaming moves the players records and preserves other accounts`() {
        val before = account()
        remember(before)
        val owner = before.notificationAccount
        val other = "${owner}2"
        val saved = JSONObject().put(owner, JSONObject().put("title", owner)).put(other, JSONObject().put("title", "Other"))
        prefs.edit {
            putString(AnkiquestPreferences.PRIVATE_OWNER, owner)
            putString(AnkiquestPreferences.PRIVATE_ACCOUNTS, saved.toString())
            putLong("ankiquestUploadedThrough:$other", 42L)
        }

        assertTrue(AnkiquestAccountSettings.adoptUsername(before, "zoe"))
        val after = account()
        assertEquals("zoe", after.user)
        assertEquals(before.token, after.token)
        assertEquals(1234L, prefs.getLong("ankiquestUploadedThrough:${after.notificationAccount}", 0L))
        assertEquals(77L, prefs.getLong("ankiquestCompletionCursor:${after.notificationAccount}", 0L))
        assertFalse(prefs.contains("ankiquestUploadedThrough:$owner"))
        assertEquals(42L, prefs.getLong("ankiquestUploadedThrough:$other", 0L))
        assertEquals(after.notificationAccount, prefs.getString(AnkiquestPreferences.PRIVATE_OWNER, null))
        val accounts = JSONObject(prefs.getString(AnkiquestPreferences.PRIVATE_ACCOUNTS, null)!!)
        assertFalse(accounts.has(owner))
        assertEquals(owner, accounts.getJSONObject(after.notificationAccount).getString("title"))
        assertEquals("Other", accounts.getJSONObject(other).getString("title"))
        assertEquals("ankilope", AnkiquestCompanion.selected())
        assertEquals(99L, AnkiquestNotificationHealth.lastSuccessfulSync(prefs))
        assertTrue(prefs.getBoolean(scopedKey("ankiquestGoalSetupShown", sha256(after.server, after.user)), false))
        assertEquals(after.scope, JSONObject(prefs.getString("ankiquestWidgetBoard:5", null)!!).getString("account"))
        assertEquals(setOf("${after.scope}:20000:1"), prefs.getStringSet("ankiquestDeckShareAsked", null))
        val session = JSONObject(prefs.getString("ankiquestLastStudySession", null)!!)
        assertEquals(HomeAccount.fingerprint(prefs.all), session.getString("account"))
    }

    @Test
    fun `only an https main address counts`() {
        AnkiquestServerMove.acceptable = { it.isHttps }
        assertEquals(
            "https://anki.example.test",
            AnkiquestServerMove.mainAddress(JSONObject("""{"public_url":" https://anki.example.test/ "}""")),
        )
        for (answer in listOf(
            """{"public_url":"http://anki.example.test"}""",
            """{"public_url":""}""",
            "{}",
            """{"public_url":"https://a@b.test"}""",
        )) {
            assertNull(AnkiquestServerMove.mainAddress(JSONObject(answer)), answer)
        }
    }

    @Test
    fun `the account moves to the main address once its token works there and keeps its records`() =
        runBlocking {
            val before = account()
            remember(before)
            val fingerprint = HomeAccount.fingerprint(prefs.all)

            AnkiquestCapabilities.refresh(before)

            assertEquals(mainUrl, prefs.getString(AnkiquestPreferences.PREF_URL, null))
            assertEquals(listOf("/api/devices/cerro" to "Bearer secret"), mainRequests.toList())
            val after = account()
            assertEquals(mainUrl, after.server)
            assertEquals(1234L, prefs.getLong("ankiquestUploadedThrough:${after.notificationAccount}", 0L))
            assertTrue(prefs.getBoolean("ankiquestInitialSyncDone:${after.notificationAccount}", false))
            assertEquals(77L, prefs.getLong("ankiquestCompletionCursor:${after.notificationAccount}", 0L))
            assertEquals("ankilope", AnkiquestCompanion.selected())
            assertEquals(99L, AnkiquestNotificationHealth.lastSuccessfulSync(prefs))
            assertTrue(prefs.getBoolean(scopedKey("ankiquestGoalSetupShown", sha256(after.server, after.user)), false))
            assertEquals(after.scope, JSONObject(prefs.getString("ankiquestWidgetBoard:5", null)!!).getString("account"))
            assertEquals(setOf("${after.scope}:20000:1"), prefs.getStringSet("ankiquestDeckShareAsked", null))
            val session = JSONObject(prefs.getString("ankiquestLastStudySession", null)!!)
            assertEquals(HomeAccount.fingerprint(prefs.all), session.getString("account"))
            assertFalse(session.getString("account") == fingerprint)
            assertTrue(AnkiquestCapabilities.has(after, "wins"))

            assertFalse(prefs.all.keys.any { it.contains(before.scope) || it.contains(":$oldUrl") })
            assertEquals(5L, prefs.getLong("ankiquestUploadedThrough:http://elsewhere.test/bo", 0L))
            assertEquals(oldUrl, prefs.getString("syncBaseUrl", null))
        }

    @Test
    fun `the account stays when its token fails at the main address`() =
        runBlocking {
            val before = account()
            remember(before)
            val saved = prefs.all
            mainStatus = 401
            AnkiquestCapabilities.refresh(before)
            assertEquals(1, mainRequests.size)
            assertEquals(saved, prefs.all.filterKeys { !it.startsWith(AnkiquestCapabilities.PREF_CAPABILITIES) })
        }

    @Test
    fun `the account stays while the main address cannot be reached`() =
        runBlocking {
            val before = account()
            remember(before)
            main.close()
            AnkiquestCapabilities.refresh(before)
            assertEquals(oldUrl, prefs.getString(AnkiquestPreferences.PREF_URL, null))
            assertEquals(1234L, prefs.getLong("ankiquestUploadedThrough:${before.notificationAccount}", 0L))
        }

    @Test
    fun `a saved account offline once, then refused once, moves on the next connection with its cursors`() =
        runBlocking {
            val released = account()
            remember(released)
            val saved = prefs.all

            // Quest-25 and quest-26 left this profile at the old address: the first check finds the device offline.
            oldOnline = false
            AnkiquestCapabilities.refresh(released)
            assertEquals(emptyList(), mainRequests.toList())
            assertEquals(saved, prefs.all.filterKeys { !it.startsWith(AnkiquestCapabilities.PREF_CAPABILITIES) })

            // Back online, but the proof at the main address fails: the account stays as it was.
            oldOnline = true
            mainStatus = 503
            AnkiquestCapabilities.refresh(account())
            assertEquals(1, mainRequests.size)
            assertEquals(saved, prefs.all.filterKeys { !it.startsWith(AnkiquestCapabilities.PREF_CAPABILITIES) })

            // The next connection proves the token and moves the account with its upload and inbox cursors.
            mainStatus = 200
            AnkiquestCapabilities.refresh(account())
            val moved = account()
            assertEquals(mainUrl, moved.server)
            assertEquals(1234L, prefs.getLong("ankiquestUploadedThrough:${moved.notificationAccount}", 0L))
            assertEquals(77L, prefs.getLong("ankiquestCompletionCursor:${moved.notificationAccount}", 0L))
            assertEquals(99L, AnkiquestNotificationHealth.lastSuccessfulSync(prefs))
            assertFalse(prefs.all.keys.any { it.contains(released.scope) || it.contains(":$oldUrl") })

            // Once moved, the main address is the saved one and no proof is asked again.
            AnkiquestCapabilities.refresh(moved)
            assertEquals(2, mainRequests.count { it.first == "/api/devices/cerro" })
        }

    @Test
    fun `an account already at the main address, or a plain http one, asks nothing more`() =
        runBlocking {
            publicUrl = "$oldUrl/"
            AnkiquestCapabilities.refresh(account())
            AnkiquestServerMove.acceptable = { it.isHttps }
            publicUrl = mainUrl
            AnkiquestCapabilities.refresh(account())
            assertEquals(emptyList(), mainRequests.toList())
            assertEquals(oldUrl, prefs.getString(AnkiquestPreferences.PREF_URL, null))
        }

    @Test
    fun `an account changed in the meantime is not moved`() {
        val before = account()
        prefs.edit { putString(AnkiquestPreferences.PREF_TOKEN, "another") }
        assertFalse(AnkiquestServerMove.move(prefs, before, before.copy(server = mainUrl)))
        assertEquals(oldUrl, prefs.getString(AnkiquestPreferences.PREF_URL, null))
    }
}
