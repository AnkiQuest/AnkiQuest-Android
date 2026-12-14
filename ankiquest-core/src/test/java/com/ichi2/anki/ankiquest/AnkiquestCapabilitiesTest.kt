// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class AnkiquestCapabilitiesTest {
    private val targetContext: Context get() = ApplicationProvider.getApplicationContext()

    private lateinit var server: HttpServer
    private lateinit var account: HomeAccount
    private val clock = MockTime(1_750_000_000_000)
    private val requests = CopyOnWriteArrayList<Pair<String, String?>>()

    @Volatile private var status = 200

    @Volatile private var body = """{"version":1,"features":["activity","cookie_session","wins"]}"""

    @Before
    fun prepare() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        TimeManager.resetWith(clock)
        AnkiquestCapabilities.forgetMemory()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            requests += exchange.requestURI.path to exchange.requestHeaders.getFirst("Authorization")
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        account = HomeAccount("http://127.0.0.1:${server.address.port}", "cerro", "secret")
    }

    @After
    fun stop() {
        runCatching { server.stop(0) }
        AnkiquestCapabilities.forgetMemory()
        SharedPreferencesTestHook.override = null
    }

    @Test
    fun `features are read from the answer and anything unreadable counts as none`() {
        assertEquals(setOf("activity", "wins"), AnkiquestCapabilities.parse("""{"version":1,"features":["activity",7,"","wins"]}"""))
        assertEquals(emptySet(), AnkiquestCapabilities.parse("""{"version":1}"""))
        assertEquals(emptySet(), AnkiquestCapabilities.parse("""{"features":"wins"}"""))
        assertEquals(emptySet(), AnkiquestCapabilities.parse("<html>not found</html>"))
    }

    @Test
    fun `capabilities are asked for without credentials`() =
        runBlocking {
            assertEquals(setOf("activity", "cookie_session", "wins"), AnkiquestCapabilities.refresh(account))
            assertEquals(listOf("/api/capabilities" to null), requests.toList())
            assertTrue(AnkiquestCapabilities.has(account, "cookie_session"))
            assertFalse(AnkiquestCapabilities.has(account, "devices"))
        }

    @Test
    fun `a server without the endpoint has no features`() =
        runBlocking {
            AnkiquestCapabilities.refresh(account)
            status = 404
            body = """{"error":"not found"}"""
            assertEquals(emptySet(), AnkiquestCapabilities.refresh(account))
            assertFalse(AnkiquestCapabilities.has(account, "cookie_session"))
        }

    @Test
    fun `an unreadable answer replaces the known features with none`() =
        runBlocking {
            AnkiquestCapabilities.refresh(account)
            body = "not json"
            assertEquals(emptySet(), AnkiquestCapabilities.refresh(account))
        }

    @Test
    fun `support is loading until fetched, then current or outdated`() =
        runBlocking {
            // Offline since signing in: nothing fetched yet is not an old server.
            assertEquals(AnkiquestCapabilities.Support.LOADING, AnkiquestCapabilities.support(account))

            body = JSONObject().put("version", 1).put("features", JSONArray(AnkiquestCapabilities.REQUIRED)).toString()
            AnkiquestCapabilities.refresh(account)
            assertEquals(AnkiquestCapabilities.Support.CURRENT, AnkiquestCapabilities.support(account))

            // An unreachable server keeps what it last reported.
            status = 503
            AnkiquestCapabilities.refresh(account)
            assertEquals(AnkiquestCapabilities.Support.CURRENT, AnkiquestCapabilities.support(account))

            status = 200
            body = """{"version":1,"features":["activity","wins"]}"""
            AnkiquestCapabilities.refresh(account)
            assertEquals(AnkiquestCapabilities.Support.OUTDATED, AnkiquestCapabilities.support(account))

            // Lacking a single required feature is enough, as on a server without settings sync.
            val features = JSONArray(AnkiquestCapabilities.REQUIRED - "settings_sync")
            body = JSONObject().put("version", 1).put("features", features).toString()
            AnkiquestCapabilities.refresh(account)
            assertEquals(AnkiquestCapabilities.Support.OUTDATED, AnkiquestCapabilities.support(account))
        }

    @Test
    fun `an unreachable server keeps the features it last reported`() =
        runBlocking {
            AnkiquestCapabilities.refresh(account)
            status = 503
            assertEquals(setOf("activity", "cookie_session", "wins"), AnkiquestCapabilities.refresh(account))
            server.stop(0)
            assertEquals(setOf("activity", "cookie_session", "wins"), AnkiquestCapabilities.refresh(account))
        }

    @Test
    fun `fresh features are reused and asked again once they are old`() =
        runBlocking {
            AnkiquestCapabilities.current(account)
            clock.addM(60)
            body = """{"version":1,"features":["wins"]}"""
            assertEquals(setOf("activity", "cookie_session", "wins"), AnkiquestCapabilities.current(account))
            assertEquals(1, requests.size)
            clock.addM(360)
            assertEquals(setOf("wins"), AnkiquestCapabilities.current(account))
            assertEquals(2, requests.size)
        }

    @Test
    fun `features survive a restart through the stored copy`() =
        runBlocking {
            AnkiquestCapabilities.current(account)
            AnkiquestCapabilities.forgetMemory()
            assertTrue(AnkiquestCapabilities.has(account, "cookie_session"))
            assertEquals(setOf("activity", "cookie_session", "wins"), AnkiquestCapabilities.current(account))
            assertEquals(1, requests.size)
        }

    @Test
    fun `another account or server asks again`() =
        runBlocking {
            AnkiquestCapabilities.current(account)
            body = """{"version":1,"features":["wins"]}"""
            assertEquals(setOf("wins"), AnkiquestCapabilities.current(account.copy(user = "hill", token = "other")))
            assertEquals(2, requests.size)
            val elsewhere = account.copy(server = "http://127.0.0.1:${server.address.port}/other")
            assertFalse(AnkiquestCapabilities.has(elsewhere, "wins"))
            AnkiquestCapabilities.current(elsewhere)
            assertEquals("/other/api/capabilities", requests.last().first)
            assertTrue(AnkiquestCapabilities.has(elsewhere, "wins"))
        }
}
