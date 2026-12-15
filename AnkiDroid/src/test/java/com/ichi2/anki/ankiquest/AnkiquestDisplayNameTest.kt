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
