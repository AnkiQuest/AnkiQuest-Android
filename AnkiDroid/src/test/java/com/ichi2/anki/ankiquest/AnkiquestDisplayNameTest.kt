// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.RobolectricTest
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@RunWith(AndroidJUnit4::class)
class AnkiquestDisplayNameTest : RobolectricTest() {
    @Test
    fun `rename keeps the token and follows a later change on another device`() =
        runBlocking {
            val server =
                AnkiquestTestServer { request ->
                    when (request.path) {
                        "/api/username/ana" -> {
                            val change = JSONObject(request.body)
                            assertEquals("mia", change.getString("user"))
                            assertEquals("test password", change.getString("password"))
                            TestResponse.json("""{"user":"mia","display":"Ana"}""")
                        }
                        "/auth/status" -> TestResponse.json("""{"member":{"user":"zoe"}}""")
                        else -> null
                    }
                }
            server.use {
                val privateProfile = AnkiquestAccount.Profile.PRIVATE
                AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed(server.url, "ana", "device-token", privateProfile))
                val original = checkNotNull(HomeAccount.current())
                val saved = AnkiquestAccountSettings.setUsername(original, "mia", "test password")
                assertEquals(true, AnkiquestAccountSettings.adoptUsername(original, saved))
                assertEquals(false, AnkiquestAccountSettings.adoptUsername(original, "stale"))
                val mia = checkNotNull(HomeAccount.current())
                assertEquals("mia", mia.user)
                assertEquals(null, AnkiquestProfileChoice.pending(original))
                assertEquals(privateProfile, AnkiquestProfileChoice.pending(mia))
                assertEquals(true, AnkiquestAccountSettings.recoverUsername(mia))
                assertEquals("zoe", AnkiquestAccountSettings.signInUsername(server.url))
                assertEquals(null, AnkiquestProfileChoice.pending(mia))
                assertEquals(privateProfile, AnkiquestProfileChoice.pending(checkNotNull(HomeAccount.current())))
                assertEquals("device-token", HomeAccount.current()?.token)
                assertEquals(setOf("Bearer device-token"), server.requests.map { it.authorization }.toSet())
            }
        }

    @Test
    fun `an ambiguous rename reads the token owner without replaying the write`() =
        runBlocking {
            val replies =
                listOf(
                    TestResponse.json("""{"error":"Sign in first."}""", 401),
                    TestResponse.json("""{"error":"Internal server error"}""", 500),
                    TestResponse.json("""{"display":"Ana"}"""),
                    TestResponse.json("not JSON"),
                )
            for (reply in replies) {
                val server =
                    AnkiquestTestServer { request ->
                        when (request.path) {
                            "/api/username/ana" -> reply
                            "/auth/status" -> TestResponse.json("""{"member":{"user":"zoe"}}""")
                            else -> null
                        }
                    }
                server.use {
                    AnkiquestProfileChoice.signIn(
                        AnkiquestAccount.Signed(server.url, "ana", "device-token", AnkiquestAccount.Profile.PRIVATE),
                    )
                    val account = checkNotNull(HomeAccount.current())
                    val owner = AnkiquestAccountSettings.setUsername(account, "mia", "test password")
                    assertEquals("zoe", owner)
                    assertEquals(account, HomeAccount.current())
                    assertEquals(listOf("POST", "GET"), server.requests.map { it.method })
                    assertEquals(listOf("/api/username/ana", "/auth/status"), server.requests.map { it.path })
                    assertEquals(setOf("Bearer device-token"), server.requests.map { it.authorization }.toSet())
                    assertEquals("test password", JSONObject(server.requests.first().body).getString("password"))
                    assertEquals(true, AnkiquestAccountSettings.adoptUsername(account, owner))
                    assertEquals(false, AnkiquestAccountSettings.adoptUsername(account, "stale"))
                    assertEquals("zoe", AnkiquestAccountSettings.signInUsername(server.url))
                }
            }
        }

    @Test
    fun `an explicit refusal or unverified owner cannot rename the saved account`() =
        runBlocking {
            val failures =
                listOf(
                    Triple(409, """{"member":{"user":"zoe"}}""", 1),
                    Triple(403, """{"member":{"user":"zoe"}}""", 1),
                    Triple(429, """{"member":{"user":"zoe"}}""", 1),
                    Triple(401, """{"member":{"user":"ana"}}""", 2),
                    Triple(401, """{"member":{"user":123}}""", 2),
                    Triple(401, """{"member":{"user":"invalid/name"}}""", 2),
                )
            for ((status, owner, requestCount) in failures) {
                val server =
                    AnkiquestTestServer { request ->
                        when (request.path) {
                            "/api/username/ana" -> TestResponse.json("""{"error":"Rename refused."}""", status)
                            "/auth/status" -> TestResponse.json(owner)
                            else -> null
                        }
                    }
                server.use {
                    AnkiquestProfileChoice.signIn(
                        AnkiquestAccount.Signed(server.url, "ana", "device-token", AnkiquestAccount.Profile.PRIVATE),
                    )
                    val account = checkNotNull(HomeAccount.current())
                    val refusal =
                        assertFailsWith<AnkiquestHttpException> {
                            AnkiquestAccountSettings.setUsername(account, "mia", "test password")
                        }
                    assertEquals(status, refusal.code)
                    assertEquals("Rename refused.", refusal.explanation)
                    assertEquals(requestCount, server.requests.size)
                    assertEquals(account, HomeAccount.current())
                }
            }
        }

    @Test
    fun `the label changes under the same username and session`() =
        runBlocking {
            val server =
                AnkiquestTestServer { request ->
                    when (request.path) {
                        "/api/accounts/ana" -> TestResponse.json("""{"user":"ana","display":"Ana","password":true}""")
                        "/api/display-name/ana" -> {
                            val name = JSONObject(request.body).getString("display")
                            TestResponse.json(JSONObject().put("display", name.trim().ifEmpty { "ana" }))
                        }
                        else -> null
                    }
                }
            server.use {
                AnkiDroidApp.sharedPrefs().edit {
                    putString(AnkiquestPreferences.PREF_URL, server.url)
                    putString(AnkiquestPreferences.PREF_USER, "ana")
                    putString(AnkiquestPreferences.PREF_TOKEN, "device-token")
                }
                val account = checkNotNull(HomeAccount.current())
                assertEquals("Ana", AnkiquestAccountSettings.summary(account).display)
                assertEquals("Ana María", AnkiquestAccountSettings.setDisplayName(account, " Ana María "))
                assertEquals("ana", AnkiquestAccountSettings.setDisplayName(account, ""))
                assertEquals(listOf("GET", "POST", "POST"), server.requests.map { it.method })
                assertEquals(setOf("Bearer device-token"), server.requests.map { it.authorization }.toSet())
                assertEquals(account, HomeAccount.current())
                assertFailsWith<HomeAccountChanged> {
                    AnkiquestAccountSettings.setDisplayName(account.copy(token = "old-token"), "Other")
                }
                assertEquals(3, server.requests.size)
            }
        }
}
