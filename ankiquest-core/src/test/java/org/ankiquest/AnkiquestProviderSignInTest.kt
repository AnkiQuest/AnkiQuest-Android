// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ichi2.anki.common.preferences.SharedPreferencesTestHook
import com.ichi2.anki.common.preferences.sharedPrefs
import com.ichi2.anki.common.time.MockTime
import com.ichi2.anki.common.time.TimeManager
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(AndroidJUnit4::class)
class AnkiquestProviderSignInTest {
    private val targetContext: Context get() = ApplicationProvider.getApplicationContext()
    private val clock = MockTime(1_750_000_000_000)
    private val traded = CopyOnWriteArrayList<JSONObject>()
    private lateinit var server: HttpServer
    private lateinit var base: String
    private val redirect = AnkiquestProviderSignIn.redirect("org.ankiquest.ankidroid")

    @Before
    fun prepare() {
        SharedPreferencesTestHook.override = targetContext.sharedPrefs()
        TimeManager.resetWith(clock)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/app-sign-in") { exchange ->
            traded += JSONObject(exchange.requestBody.readBytes().decodeToString())
            val bytes = """{"user":"ana","display":"Ana","token":"device-token"}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
            exchange.close()
        }
        server.start()
        base = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun stop() {
        runCatching { server.stop(0) }
        SharedPreferencesTestHook.override = null
        TimeManager.reset()
    }

    @Test
    fun `the challenge is the S256 of the verifier, as RFC 7636 shows`() {
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            AnkiquestProviderSignIn.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"),
        )
    }

    @Test
    fun `buttons show only for servers with the feature, and only providers this app knows`() {
        val answer =
            JSONObject(
                """{"features":["provider_sign_in"],"sign_in_providers":["github","mastodon","google","github"]}""",
            )
        assertEquals(listOf("github", "google"), AnkiquestProviderSignIn.offered(answer))
        assertEquals(emptyList(), AnkiquestProviderSignIn.offered(answer.put("features", org.json.JSONArray())))
    }

    @Test
    fun `the browser opens the server's app sign-in for this app's own scheme`() {
        val opened = AnkiquestProviderSignIn.start("$base/", "gitlab", redirect, "AnkiQuest (Pixel 9)").toHttpUrl()
        val pending = AnkiquestProviderSignIn.take()!!
        assertEquals("/auth/oauth/gitlab/app", opened.encodedPath)
        assertEquals("org.ankiquest.ankidroid:/oauth", opened.queryParameter("redirect_uri"))
        assertEquals(pending.state, opened.queryParameter("state"))
        assertEquals(AnkiquestProviderSignIn.challenge(pending.verifier), opened.queryParameter("code_challenge"))
        assertEquals("S256", opened.queryParameter("code_challenge_method"))
        assertEquals("AnkiQuest (Pixel 9)", opened.queryParameter("device"))
        assertTrue(pending.verifier.length in 43..128, pending.verifier)
        assertEquals(base, pending.server)
    }

    @Test
    fun `the code the browser brings back is traded with the verifier, once`() {
        val state = AnkiquestProviderSignIn.start(base, "github", redirect).toHttpUrl().queryParameter("state")
        val verifier = JSONObject(targetContext.sharedPrefs().getString(AnkiquestProviderSignIn.PREF_PENDING, null)!!).getString("verifier")

        val signed = runBlocking { AnkiquestProviderSignIn.finish("one-time", state) }

        assertEquals(AnkiquestAccount.Signed(base, "ana", "device-token"), signed)
        val sent = traded.single()
        assertEquals("one-time", sent.getString("code"))
        assertEquals(verifier, sent.getString("code_verifier"))
        assertEquals(redirect, sent.getString("redirect_uri"))
        assertNull(AnkiquestProviderSignIn.take(), "used up")
    }

    @Test
    fun `another sign-in's state, a missing code or a late return are refused without asking the server`() {
        for ((code, state, late) in listOf(Triple("c", "other", false), Triple(null, null, false), Triple("c", null, true))) {
            val expected = AnkiquestProviderSignIn.start(base, "github", redirect).toHttpUrl().queryParameter("state")
            if (late) clock.addM(LATE_MINUTES)
            assertFailsWith<AnkiquestProviderSignIn.Refused> {
                runBlocking { AnkiquestProviderSignIn.finish(code, state ?: expected) }
            }
        }
        assertTrue(traded.isEmpty())
        assertFailsWith<AnkiquestProviderSignIn.Refused> { runBlocking { AnkiquestProviderSignIn.finish("c", "s") } }
    }

    @Test
    fun `an address with another state, which any link can open, leaves the sign-in waiting`() {
        val state = AnkiquestProviderSignIn.start(base, "github", redirect).toHttpUrl().queryParameter("state")
        assertFailsWith<AnkiquestProviderSignIn.Refused> {
            runBlocking { AnkiquestProviderSignIn.finish("forged", "someone-else") }
        }

        val signed = runBlocking { AnkiquestProviderSignIn.finish("one-time", state) }

        assertEquals("device-token", signed.token)
        assertEquals(listOf("one-time"), traded.map { it.getString("code") })
    }

    @Test
    fun `only the released and debug builds sign in with a provider`() {
        assertTrue(AnkiquestProviderSignIn.supported("org.ankiquest.ankidroid"))
        assertTrue(AnkiquestProviderSignIn.supported("org.ankiquest.ankidroid.debug"))
        assertFalse(AnkiquestProviderSignIn.supported("org.ankiquest.ankidroid.custom"))
    }

    private companion object {
        /** Longer than the server keeps a sign-in open. */
        const val LATE_MINUTES = 11L
    }
}
