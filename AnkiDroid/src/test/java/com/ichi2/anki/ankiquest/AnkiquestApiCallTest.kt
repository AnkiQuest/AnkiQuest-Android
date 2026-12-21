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
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import timber.log.Timber
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [AnkiquestApi.call] with a method and a path: one request for the signed-in account. */
@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestApiCallTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer

    private val url get() = server.url

    /** Each request as "METHOD path authorization body". */
    private val requests get() = server.requests.map { "${it.method} ${it.uri.rawPath} ${it.authorization} ${it.body}" }

    @Before
    fun startServer() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        server = AnkiquestTestServer { TestResponse(bytes = """{"ok":true}""".toByteArray()) }
    }

    @After
    fun stopServer() {
        server.close()
        SharedPreferencesTestHook.override = null
    }

    private fun signIn(token: String) {
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, url)
            putString(AnkiquestPreferences.PREF_USER, "hill")
            putString(AnkiquestPreferences.PREF_TOKEN, token)
        }
    }

    @Test
    fun `sends the method, path, token and body and answers the JSON`() =
        runBlocking {
            signIn("hill-token")
            val account = HomeAccount(url, "hill", "hill-token")

            val answer = AnkiquestApi.call(account, "PUT", "api/goal/hill", JSONObject().put("mode", "cards"))

            assertTrue(answer.getBoolean("ok"))
            assertEquals(listOf("PUT /api/goal/hill Bearer hill-token {\"mode\":\"cards\"}"), requests)
        }

    @Test
    fun `all API clients refuse public HTTP before resolving the host`() {
        val request = AnkiquestApi.request("http://quest.example".toHttpUrl(), "private-token", "en").build()
        for (timeout in AnkiquestApi.Timeout.entries) {
            var resolved = false
            val client =
                AnkiquestApi
                    .client(timeout)
                    .newBuilder()
                    .proxy(Proxy.NO_PROXY)
                    .dns(
                        object : Dns {
                            override fun lookup(hostname: String): List<InetAddress> {
                                resolved = true
                                throw UnknownHostException(hostname)
                            }
                        },
                    ).build()

            assertFailsWith<AnkiquestAccount.InsecureServer> { client.newCall(request).execute().close() }
            assertTrue(!resolved, "The disallowed host must not be resolved")
        }
    }

    @Test
    fun `every API client still accepts HTTP on loopback`() {
        val request = AnkiquestApi.request(HomeAccount(url, "hill", "hill-token"), "api/goal/hill").build()
        for (timeout in AnkiquestApi.Timeout.entries) {
            AnkiquestApi
                .client(timeout)
                .newCall(request)
                .execute()
                .use { assertTrue(it.isSuccessful) }
        }
        assertEquals(
            List(AnkiquestApi.Timeout.entries.size) { "GET /api/goal/hill Bearer hill-token " },
            requests,
        )
    }

    @Test
    fun `a JSON mismatch is logged without the response or credentials`() {
        val messages = mutableListOf<String>()
        val log =
            object : Timber.Tree() {
                override fun log(
                    priority: Int,
                    tag: String?,
                    message: String,
                    t: Throwable?,
                ) {
                    messages.add(message)
                }
            }
        Timber.plant(log)
        try {
            val request = AnkiquestApi.request(HomeAccount(url, "hill", "private-token"), "api/goal/hill").build()
            // The server returns an object. Expecting an array makes the JSON reader quote the response.
            val error = assertFailsWith<JSONException> { AnkiquestApi.call(request) { AnkiquestApi.jsonArray(it) } }
            assertEquals("Unreadable server answer", error.message)
            assertEquals(listOf("AnkiQuest response did not match the expected JSON (HTTP 200)"), messages)
        } finally {
            Timber.uproot(log)
        }
    }

    @Test
    fun `another signed-in account sends nothing`() =
        runBlocking<Unit> {
            signIn("cerro-token")

            assertFailsWith<HomeAccountChanged> { AnkiquestApi.call(HomeAccount(url, "hill", "hill-token"), "GET", "api/goal/hill") }
            assertTrue(requests.isEmpty())
        }

    @Test
    fun `a required token that is missing sends nothing`() =
        runBlocking {
            signIn("")
            val account = HomeAccount(url, "hill", "")

            val error =
                assertFailsWith<AnkiquestHttpException> {
                    AnkiquestApi.call(account, "GET", "api/goal/hill", token = AnkiquestApi.Token.REQUIRED)
                }

            assertEquals(HTTP_UNAUTHORIZED, error.code)
            assertTrue(requests.isEmpty())
        }
}
