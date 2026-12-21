// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.testutils.EmptyApplication
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestStreakProtectionTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer

    /** Each request as "METHOD raw path", its authorization and its body. */
    private val requests get() = server.requests.map { Triple("${it.method} ${it.uri.rawPath}", it.authorization, it.body) }

    @Volatile private var response = """{"enabled":true,"freezes":2,"capacity":3}"""

    @Volatile private var status = 200

    @Before
    fun startServer() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        server = AnkiquestTestServer { TestResponse(status, response.toByteArray()) }
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, server.url)
            putString(AnkiquestPreferences.PREF_USER, "cerro two")
            putString(AnkiquestPreferences.PREF_TOKEN, "saved-token")
        }
    }

    @After
    fun stopServer() {
        server.close()
        SharedPreferencesTestHook.override = null
    }

    @Test
    fun `native toggle sends only enabled and reflects the server response`() =
        runBlocking {
            response = """{"enabled":false,"freezes":2,"capacity":3}"""
            assertFalse(Ankiquest.setStreakProtection(true))
            val sent = requests.single()
            assertEquals("POST /api/streak-freezes/cerro%20two", sent.first)
            assertEquals("Bearer saved-token", sent.second)
            assertEquals(setOf("enabled"), JSONObject(sent.third).keys().asSequence().toSet())
            assertTrue(JSONObject(sent.third).getBoolean("enabled"))
        }

    @Test
    fun `protection can be paused without discarding saved freezes`() =
        runBlocking {
            response = """{"enabled":false,"freezes":2,"capacity":3}"""
            assertFalse(Ankiquest.setStreakProtection(false))
            assertFalse(JSONObject(requests.single().third).getBoolean("enabled"))
        }

    @Test
    fun `rejected or malformed settings never become an off default`() =
        runBlocking<Unit> {
            status = 401
            assertFailsWith<Exception> { Ankiquest.setStreakProtection(true) }
            status = 200
            response = "{}"
            assertFailsWith<Exception> { Ankiquest.setStreakProtection(true) }
        }

    @Test
    fun `rest days are read and saved without touching the choice on freezes`() =
        runBlocking {
            response = """{"enabled":true,"freezes":2,"capacity":3,"rest_days":[6,7]}"""
            assertEquals(setOf(6, 7), Ankiquest.restDays())
            assertEquals(setOf(6, 7), Ankiquest.setRestDays(setOf(7, 6)))
            assertEquals(listOf("GET /api/streak-freezes/cerro%20two", "POST /api/streak-freezes/cerro%20two"), requests.map { it.first })
            assertEquals("""{"rest_days":[6,7]}""", requests.last().third)
        }

    @Test
    fun `captured streak settings never use the next account`() =
        runBlocking {
            val previous = checkNotNull(HomeAccount.current())
            AnkiDroidApp.sharedPrefs().edit {
                putString(AnkiquestPreferences.PREF_USER, "other")
                putString(AnkiquestPreferences.PREF_TOKEN, "new-token")
            }
            assertFailsWith<HomeAccountChanged> { Ankiquest.restDays(previous) }
            assertFailsWith<HomeAccountChanged> { Ankiquest.setRestDays(setOf(6), previous) }
            assertFailsWith<HomeAccountChanged> { Ankiquest.setStreakProtection(false, previous) }
            assertTrue(requests.isEmpty())
        }

    @Test
    fun `missing token does not send a request`() =
        runBlocking {
            AnkiDroidApp.sharedPrefs().edit { remove(AnkiquestPreferences.PREF_TOKEN) }
            assertFailsWith<IllegalStateException> { Ankiquest.setStreakProtection(true) }
            assertTrue(requests.isEmpty())
        }
}
