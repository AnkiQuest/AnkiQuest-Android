// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.RobolectricTest
import com.ichi2.anki.ankiquest.ui.R
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class AnkiquestAccountTest : RobolectricTest() {
    private lateinit var server: AnkiquestTestServer
    private lateinit var url: String

    /** The version of the terms the server asks new players to accept, if any. */
    private var terms: Int? = null

    /** The path and JSON body of each request that sent something. */
    private val received get() = server.requests.filter { it.method != "GET" }.map { it.path to JSONObject(it.body) }

    @Before
    fun startServer() {
        server =
            AnkiquestTestServer { request ->
                if (request.path == "/auth/status") {
                    return@AnkiquestTestServer TestResponse.json(JSONObject().putOpt("terms", terms))
                }
                val body = JSONObject(request.body)
                val (status, answer) =
                    when {
                        request.path == "/api/social/refused" -> 500 to JSONObject().put("error", "no")
                        request.path.startsWith("/api/social/") -> 200 to JSONObject().put("public", body.getBoolean("public"))
                        request.path == "/api/accounts/tokens" && body.getString("user") == "two" -> secondFactor(body)
                        request.path == "/api/accounts/tokens" && body.getString("password") == "right password" ->
                            200 to JSONObject().put("user", body.getString("user")).put("token", "device-token")
                        request.path == "/api/accounts/tokens" -> 401 to JSONObject().put("error", "no")
                        body.getString("user") == "taken" -> 409 to JSONObject().put("error", "taken")
                        else -> 201 to JSONObject().put("user", body.getString("user")).put("token", "first-token")
                    }
                TestResponse(status, answer.toString().toByteArray())
            }
        url = server.url
    }

    /** An account with two-factor authentication on, answering as docs/mobile-api.md in AnkiQuest-Server describes. */
    private fun secondFactor(body: JSONObject): Pair<Int, JSONObject> {
        val asked = JSONObject().put("second_factor", true)
        return when {
            body.getString("password") != "right password" -> 401 to JSONObject().put("error", "Username or password not recognized.")
            !body.has("code") -> 401 to asked.put("error", "Enter the code from your authenticator app.")
            body.getString("code") == "123456" -> 200 to JSONObject().put("user", "two").put("token", "device-token")
            body.getString("code") == "locked" -> 429 to asked.put("error", "Too many wrong codes. Try again in 15 minutes.")
            else -> 401 to asked.put("error", "That code is not right.")
        }
    }

    @After
    fun stopServer() {
        server.close()
    }

    private fun credentials(
        user: String = "ana",
        password: String = "right password",
        display: String = "",
        create: Boolean = false,
        code: String = "",
        profile: AnkiquestAccount.Profile = AnkiquestAccount.Profile.PRIVATE,
    ) = AnkiquestAccount.Credentials("$url/", user, password, display, create, code, profile)

    @Test
    fun `signing in trades the password for a device token`() =
        runBlocking {
            val signed = AnkiquestAccount.submit(credentials(), device = "AnkiDroid (Pixel)")
            assertEquals(AnkiquestAccount.Signed(url, "ana", "device-token"), signed)
            val (path, body) = received.single()
            assertEquals("/api/accounts/tokens", path)
            assertEquals("AnkiDroid (Pixel)", body.getString("device"))
            assertFalse(body.has("display"))
        }

    @Test
    fun `creating an account sends the display name and returns the first token`() =
        runBlocking {
            val signed = AnkiquestAccount.submit(credentials(user = "bo", display = "Bo", create = true), device = "AnkiDroid")
            assertEquals("first-token", signed.token)
            val (path, body) = received.first()
            assertEquals("/api/accounts", path)
            assertEquals("Bo", body.getString("display"))
        }

    @Test
    fun `a new account stores the public profile answer after signing up`() =
        runBlocking {
            AnkiquestAccount.submit(credentials(user = "bo", create = true))
            AnkiquestAccount.submit(credentials(user = "cy", create = true, profile = AnkiquestAccount.Profile.PUBLIC))
            assertEquals(
                listOf("/api/accounts", "/api/social/bo", "/api/accounts", "/api/social/cy"),
                received.map { it.first },
            )
            assertFalse(received[0].second.has("public"), "older servers refuse unknown sign-up fields")
            assertEquals("visibility", received[1].second.getString("action"))
            assertFalse(received[1].second.getBoolean("public"), "private unless the box is ticked")
            assertTrue(received[3].second.getBoolean("public"))
            assertEquals("Bearer first-token", server.requests.first { it.path == "/api/social/bo" }.authorization)
        }

    @Test
    fun `a server with terms makes no account until its version is accepted`() =
        runBlocking {
            terms = 2
            val new = credentials(user = "bo", create = true)
            assertEquals(2, assertFailsWith<AnkiquestAccount.TermsNeeded> { AnkiquestAccount.submit(new) }.version)
            assertFailsWith<AnkiquestAccount.TermsNeeded> { AnkiquestAccount.submit(new.copy(terms = 1)) }
            assertTrue(received.isEmpty())
            AnkiquestAccount.submit(new.copy(terms = 2))
            assertEquals(2, received.first().second.getInt("terms"))
        }

    @Test
    fun `a server without terms is sent none, and signing in asks for none`() =
        runBlocking {
            AnkiquestAccount.submit(credentials(user = "bo", create = true))
            assertFalse(received.first().second.has("terms"), "older servers refuse unknown sign-up fields")
            terms = 1
            assertEquals("device-token", AnkiquestAccount.submit(credentials()).token)
        }

    @Test
    fun `signing in leaves the profile alone`() =
        runBlocking {
            AnkiquestAccount.submit(credentials(profile = AnkiquestAccount.Profile.PUBLIC))
            assertEquals(listOf("/api/accounts/tokens"), received.map { it.first })
        }

    @Test
    fun `a profile answer the server refuses still signs in`() =
        runBlocking {
            val signed = AnkiquestAccount.submit(credentials(user = "refused", create = true))
            assertEquals("first-token", signed.token)
            assertEquals(listOf("/api/accounts", "/api/social/refused"), received.map { it.first })
            assertEquals(AnkiquestAccount.Profile.PRIVATE, signed.pendingProfile)
        }

    @Test
    fun `a pending choice retries only for its session and clears on success`() =
        runBlocking {
            val signed = AnkiquestAccount.Signed(url, "bo", "first-token", AnkiquestAccount.Profile.PRIVATE)
            AnkiquestProfileChoice.signIn(signed)
            val account = checkNotNull(HomeAccount.current())
            AnkiquestProfileChoice.retry(account.copy(token = "other-token"))
            assertTrue(received.isEmpty())
            AnkiquestProfileChoice.retry(account)
            AnkiquestProfileChoice.retry(account)
            assertEquals("/api/social/bo", received.single().first)
            assertFalse(received.single().second.getBoolean("public"))
            assertEquals(
                "Bearer first-token",
                server.requests
                    .single()
                    .headers
                    .getFirst("Authorization"),
            )
            assertEquals(null, AnkiquestProfileChoice.pending(account))
        }

    @Test
    fun `a new choice in Friends replaces a failed sign-up answer`() =
        runBlocking {
            AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed(url, "bo", "first-token", AnkiquestAccount.Profile.PRIVATE))
            val account = checkNotNull(HomeAccount.current())
            AnkiquestProfileChoice.choose(account, AnkiquestSocial.Change.Visibility(true))
            AnkiquestProfileChoice.retry(account)
            assertTrue(received.single().second.getBoolean("public"))
        }

    @Test
    fun `a failed choice in Friends is retried in place of the sign-up answer`() =
        runBlocking {
            AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed(url, "refused", "first-token", AnkiquestAccount.Profile.PUBLIC))
            val account = checkNotNull(HomeAccount.current())
            assertFailsWith<AnkiquestHttpException> {
                AnkiquestProfileChoice.choose(account, AnkiquestSocial.Change.Visibility(false))
            }
            assertEquals(AnkiquestAccount.Profile.PRIVATE, AnkiquestProfileChoice.pending(account))
        }

    @Test
    fun `a poll cannot publish a profile made private on another device`() =
        runBlocking {
            val public = AnkiquestAccount.Profile.PUBLIC
            AnkiquestProfileChoice.signIn(AnkiquestAccount.Signed(url, "bo", "first-token", public))
            val account = checkNotNull(HomeAccount.current())
            AnkiquestProfileChoice.retry(account)
            AnkiquestProfileChoice.retry(account, confirmed = AnkiquestAccount.Profile.PRIVATE)
            assertTrue(received.isEmpty())
            assertEquals(public, AnkiquestProfileChoice.pending(account))

            AnkiquestProfileChoice.retry(account, confirmed = public)
            assertTrue(received.single().second.getBoolean("public"))
            assertEquals(null, AnkiquestProfileChoice.pending(account))
        }

    @Test
    fun `failed retries keep a public answer until sign-out`() =
        runBlocking {
            val signed = AnkiquestAccount.submit(credentials(user = "refused", create = true, profile = AnkiquestAccount.Profile.PUBLIC))
            AnkiquestProfileChoice.signIn(signed)
            val account = checkNotNull(HomeAccount.current())
            AnkiquestProfileChoice.retry(account, confirmed = AnkiquestAccount.Profile.PUBLIC)
            assertEquals(3, received.size)
            assertTrue(received.last().second.getBoolean("public"))
            assertEquals(AnkiquestAccount.Profile.PUBLIC, AnkiquestProfileChoice.pending(account))
            AnkiquestAccountSettings.signOut(account)
            assertEquals(null, AnkiquestProfileChoice.pending(account))
        }

    /** The refusal of a sign-in for the two-factor account that sends [code]. */
    private suspend fun held(code: String) =
        assertFailsWith<AnkiquestAccount.SecondFactorNeeded> {
            AnkiquestAccount.submit(credentials(user = "two", code = code))
        }

    @Test
    fun `a second factor is asked for, and the code is sent only then`() =
        runBlocking {
            val asked = held("")
            assertEquals(AnkiquestAccount.SecondFactor.ASKED, asked.step)
            assertFalse(received.last().second.has("code"), "older servers refuse unknown fields")
            val wrong = held("000000")
            assertEquals(AnkiquestAccount.SecondFactor.REFUSED, wrong.step)
            val locked = held("locked")
            assertEquals(AnkiquestAccount.SecondFactor.LOCKED, locked.step)
            val signed = AnkiquestAccount.submit(credentials(user = "two", code = " 123456 "))
            assertEquals("device-token", signed.token)
            assertEquals("123456", received.last().second.getString("code"))

            // The same words as the website and the add-on.
            assertEquals(
                listOf(
                    R.string.ankiquest_two_factor_asked,
                    R.string.ankiquest_two_factor_refused,
                    R.string.ankiquest_two_factor_locked,
                ).map(targetContext::getString),
                listOf(asked, wrong, locked).map { AnkiquestAccount.message(targetContext, it, url) },
            )
            assertEquals("Enter the code from your authenticator app.", targetContext.getString(R.string.ankiquest_two_factor_asked))
        }

    @Test
    fun `a wrong password says nothing about a second factor`() =
        runBlocking {
            val wrong = assertFailsWith<AnkiquestHttpException> { AnkiquestAccount.submit(credentials(user = "two", password = "wrong")) }
            assertFalse(wrong.secondFactor)
            assertEquals(targetContext.getString(R.string.ankiquest_sign_in_wrong), AnkiquestAccount.message(targetContext, wrong, url))
        }

    @Test
    fun `a new account never sends a code`() {
        val request = AnkiquestAccount.httpRequest(credentials(user = "bo", create = true, code = "123456"), "AnkiDroid")
        val buffer = okio.Buffer().also { request.body!!.writeTo(it) }
        assertFalse(JSONObject(buffer.readUtf8()).has("code"))
    }

    @Test
    fun `refusals explain themselves`() =
        runBlocking {
            val wrong = assertFailsWith<AnkiquestHttpException> { AnkiquestAccount.submit(credentials(password = "wrong")) }
            assertEquals(targetContext.getString(R.string.ankiquest_sign_in_wrong), AnkiquestAccount.message(targetContext, wrong, url))
            val taken =
                assertFailsWith<AnkiquestHttpException> {
                    AnkiquestAccount.submit(credentials(user = "taken", create = true))
                }
            assertEquals(targetContext.getString(R.string.ankiquest_sign_in_taken), AnkiquestAccount.message(targetContext, taken, url))
        }
}
