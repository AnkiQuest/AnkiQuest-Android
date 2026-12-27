// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import androidx.core.content.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.AnkiDroidApp
import com.ichi2.anki.EmptyApplicationCategory
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.testutils.EmptyApplication
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.ankiquest.AnkiquestReports.Reason
import org.ankiquest.AnkiquestReports.Source
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.net.HttpURLConnection.HTTP_NO_CONTENT
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
@Config(application = EmptyApplication::class)
@Category(EmptyApplicationCategory::class)
class AnkiquestReportsTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer
    private lateinit var account: HomeAccount
    private val receipt = "a".repeat(64)
    private var reports = """{"reports":[]}"""
    private var features = """["reports"]"""

    @Before
    fun start() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        server =
            AnkiquestTestServer { request ->
                if (request.method == "GET" && request.path.startsWith("/api/reports/")) {
                    return@AnkiquestTestServer TestResponse.json(reports)
                }
                when (request.method) {
                    "GET" -> TestResponse.json("""{"features":$features}""")
                    "POST" -> TestResponse.json(JSONObject().put("receipt", receipt))
                    "DELETE" -> TestResponse(HTTP_NO_CONTENT)
                    else -> null
                }
            }
        account = HomeAccount(server.url, "member name", "test-token")
        AnkiDroidApp.sharedPrefs().edit {
            putString(AnkiquestPreferences.PREF_URL, account.server)
            putString(AnkiquestPreferences.PREF_USER, account.user)
            putString(AnkiquestPreferences.PREF_TOKEN, account.token)
        }
    }

    @After
    fun stop() {
        unmockkObject(AnkiquestReports)
        server.close()
        SharedPreferencesTestHook.override = null
    }

    @Test
    fun `only a signed-in player on a server with reports can use them`() =
        runBlocking {
            assertTrue("reports" in AnkiquestCapabilities.refresh(account))
            assertTrue(AnkiquestReports.available(account))
            assertFalse(AnkiquestReports.available(account.copy(token = "")))

            features = "[]"
            AnkiquestCapabilities.refresh(account)
            assertFalse(AnkiquestReports.available(account))
            val source = assertNotNull(Source.profile(account, "other"))
            assertFailsWith<IllegalStateException> { AnkiquestReports.history(account) }
            assertFailsWith<IllegalStateException> { AnkiquestReports.send(account, source, Reason.SPAM) }
            assertFailsWith<IllegalStateException> { AnkiquestReports.withdraw(account, receipt) }
            assertEquals(listOf("GET", "GET"), server.requests.map { it.method })
        }

    @Test
    fun `the list uses the owner token and rejects ambiguous or invalid choices`() =
        runBlocking {
            mockkObject(AnkiquestReports)
            every { AnkiquestReports.available(account) } returns true
            assertTrue(AnkiquestReports.history(account).isEmpty())
            val read = server.requests.single()
            assertEquals("GET", read.method)
            assertEquals("/api/reports/member%20name", read.uri.rawPath)
            assertEquals("Bearer test-token", read.authorization)

            val row = """{"receipt":"$receipt","submitted":1780000000000}"""
            reports = """{"reports":[$row]}"""
            val item = AnkiquestReports.history(account).single()
            assertEquals(receipt, item.receipt)
            assertEquals(1780000000000L, item.submitted)

            for (date in listOf(1L, Int.MAX_VALUE.toLong(), Int.MAX_VALUE.toLong() + 1, 253402300799999L)) {
                reports = """{"reports":[${row.replace("1780000000000", date.toString())}]}"""
                assertEquals(date, AnkiquestReports.history(account).single().submitted)
            }
            for (value in listOf("null", "\"1\"", "1.5", "1.0", "0", "-1", "253402300800000", Long.MAX_VALUE.toString())) {
                reports = """{"reports":[${row.replace("1780000000000", value)}]}"""
                assertFailsWith<IllegalStateException> { AnkiquestReports.history(account) }
            }
            reports = """{"reports":[{"receipt":"$receipt"}]}"""
            assertFailsWith<IllegalStateException> { AnkiquestReports.history(account) }

            for (bad in listOf("$row,$row", row.replace(receipt, "../"), row.replace("1780000000000", "false"))) {
                reports = """{"reports":[$bad]}"""
                assertFailsWith<IllegalStateException> { AnkiquestReports.history(account) }
            }
            assertTrue(server.requests.all { it.method == "GET" })
        }

    @Test
    fun `only received messages replies and pending invitations are eligible`() {
        val message =
            AnkiquestFeed
                .parsePage(JSONObject("""{"items":[{"kind":"message","sender":"other","id":9}]}"""))
                .items
                .single()
        assertNotNull(Source.notification(account, message))
        assertNotNull(Source.notification(account, message.copy(kind = "reply")))
        assertNull(Source.notification(account, message.copy(sender = account.user)))
        assertNull(Source.notification(account, message.copy(sender = "")))
        assertNull(Source.notification(account, message.copy(kind = "completion")))
        val invite = message.copy(kind = "group_invite", group = 7, actionRequired = true)
        assertNotNull(Source.notification(account, invite))
        assertNull(Source.notification(account, invite.copy(actionRequired = false)))
        assertNull(Source.profile(account, account.user))
        val group = AnkiquestSocial.Group(7, "name", false, null, emptyList())
        assertNotNull(Source.group(group))
        assertNull(Source.group(group.copy(owner = true)))
    }

    @Test
    fun `send only a reference and reason then withdraw with the same account`() =
        runBlocking {
            mockkObject(AnkiquestReports)
            every { AnkiquestReports.available(account) } returns true
            val message =
                AnkiquestFeed
                    .parsePage(JSONObject("""{"items":[{"kind":"message","sender":"other","id":9,"body":"private"}]}"""))
                    .items
                    .single()
            val source = assertNotNull(Source.notification(account, message))
            val received = AnkiquestReports.send(account, source, Reason.HARASSMENT)
            assertEquals(receipt, received)
            val sent = server.requests.single()
            assertEquals("POST", sent.method)
            assertEquals("/api/reports/member%20name", sent.uri.rawPath)
            val body = JSONObject(sent.body)
            assertEquals(2, body.length())
            assertEquals("harassment", body.getString("reason"))
            assertEquals(1, body.getJSONObject("source").length())
            assertEquals(9L, body.getJSONObject("source").getLong("notification"))

            assertFailsWith<IllegalArgumentException> { AnkiquestReports.withdraw(account, "../$received") }
            assertFailsWith<IllegalArgumentException> { AnkiquestReports.withdraw(account, "g".repeat(64)) }
            AnkiquestReports.withdraw(account, received)
            assertEquals(listOf("POST", "DELETE"), server.requests.map { it.method })
            assertEquals(
                "/api/reports/member%20name/$received",
                server.requests
                    .last()
                    .uri.rawPath,
            )
            assertTrue(server.requests.all { it.authorization == "Bearer test-token" })
        }
}
