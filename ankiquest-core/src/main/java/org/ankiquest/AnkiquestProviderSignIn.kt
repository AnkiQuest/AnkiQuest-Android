// SPDX-License-Identifier: AGPL-3.0-or-later

package org.ankiquest

import android.util.Base64
import androidx.annotation.VisibleForTesting
import androidx.core.content.edit
import com.ichi2.anki.common.time.TimeManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Signing in, or signing up, with Google, GitHub or GitLab in a Custom Tab, without a token to
 * paste: the authorization code flow with PKCE for native apps (RFC 8252, RFC 7636). The browser
 * comes back on this app's own scheme ([redirect]) with a one-time code that only the verifier
 * kept here trades for a device token. See AnkiQuest-Server's docs/mobile-api.md, "signing in
 * with a provider".
 */
object AnkiquestProviderSignIn {
    const val FEATURE = "provider_sign_in"

    /** The providers this app has a button for, by the name the server uses, in its order. */
    val NAMES = linkedMapOf("google" to "Google", "github" to "GitHub", "gitlab" to "GitLab")

    /** The path of [redirect] on this app's scheme, which the manifest routes back to the app. */
    const val REDIRECT_PATH = "/oauth"

    @VisibleForTesting
    const val PREF_PENDING = "ankiquestProviderSignIn"

    /** As long as the server keeps a sign-in open: ten minutes. */
    @VisibleForTesting
    internal const val PENDING_MS = 10L * 60 * 1000

    /** 48 random bytes make a 64-character verifier, within RFC 7636's 43 to 128. */
    private const val VERIFIER_BYTES = 48
    private const val STATE_BYTES = 24
    private const val URL_SAFE = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

    /** The sign-in this app is waiting for the browser to finish. */
    @VisibleForTesting
    data class Pending(
        val server: String,
        val verifier: String,
        val state: String,
        val redirect: String,
        val startedAt: Long,
    )

    /** The browser came back without a code, with another sign-in's state, or too late. */
    class Refused : IOException("The provider sign-in did not finish")

    /**
     * The application ids the server sends the browser back to: the release and debug builds.
     * Builds with another id, such as a custom suffix, have no provider sign-in.
     */
    private val APPLICATION_IDS = setOf("org.ankiquest.ankidroid", "org.ankiquest.ankidroid.debug")

    /** Whether the build with [applicationId] can sign in with a provider. */
    fun supported(applicationId: String): Boolean = applicationId in APPLICATION_IDS

    /** The address the browser comes back to: this app's own scheme, one per application id. */
    fun redirect(applicationId: String): String = "$applicationId:$REDIRECT_PATH"

    /** The providers [server] signs this app in with; none when it can't or cannot be reached. */
    suspend fun providers(server: String): List<String> =
        withContext(Dispatchers.IO) {
            val answer =
                try {
                    val url = "${server.trimEnd('/')}/api/capabilities".toHttpUrl()
                    AnkiquestApi.anonymous(AnkiquestApi.request(url, "", AnkiquestLanguage.tag()).build())
                } catch (_: IOException) {
                    return@withContext emptyList()
                } catch (_: IllegalArgumentException) {
                    return@withContext emptyList()
                } catch (_: JSONException) {
                    return@withContext emptyList()
                }
            offered(answer)
        }

    @VisibleForTesting
    fun offered(answer: JSONObject): List<String> {
        if (FEATURE !in AnkiquestCapabilities.parse(answer.toString())) return emptyList()
        val named = answer.optJSONArray("sign_in_providers") ?: return emptyList()
        return (0 until named.length()).mapNotNull { named.opt(it) as? String }.filter { it in NAMES }.distinct()
    }

    /**
     * Remembers a new sign-in with [provider] on [server] and answers the address to open in the
     * browser. A later [start] replaces it.
     */
    fun start(
        server: String,
        provider: String,
        redirect: String,
        device: String = AnkiquestAccount.device(),
    ): String {
        val pending =
            Pending(
                server = server.trim().trimEnd('/'),
                verifier = random(VERIFIER_BYTES),
                state = random(STATE_BYTES),
                redirect = redirect,
                startedAt = TimeManager.time.intTimeMS(),
            )
        save(pending)
        return address(pending, provider, device)
    }

    @VisibleForTesting
    fun address(
        pending: Pending,
        provider: String,
        device: String,
    ): String =
        "${pending.server}/auth/oauth/$provider/app"
            .toHttpUrl()
            .newBuilder()
            .addQueryParameter("redirect_uri", pending.redirect)
            .addQueryParameter("state", pending.state)
            .addQueryParameter("code_challenge", challenge(pending.verifier))
            .addQueryParameter("code_challenge_method", "S256")
            .addQueryParameter("device", device)
            .build()
            .toString()

    /** The base64url SHA-256 of [verifier], without padding (RFC 7636, S256). */
    @VisibleForTesting
    fun challenge(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        return Base64.encodeToString(digest, URL_SAFE)
    }

    /**
     * The browser came back with [code] and [state]: trades the code for a device token. The
     * pending sign-in is used up once the state is its own, or once it is too old; an address
     * with another state, which any link or app can open, leaves it waiting.
     *
     * @throws Refused when nothing is pending, the state is another sign-in's, it is too old, or
     * the code is missing
     * @throws AnkiquestHttpException when the server refuses the code
     */
    suspend fun finish(
        code: String?,
        state: String?,
    ): AnkiquestAccount.Signed =
        withContext(Dispatchers.IO) {
            val pending = peek() ?: throw Refused()
            val age = TimeManager.time.intTimeMS() - pending.startedAt
            if (age !in 0..PENDING_MS) {
                forget()
                throw Refused()
            }
            if (state != pending.state) throw Refused()
            forget()
            if (code.isNullOrEmpty()) throw Refused()
            if (AnkiquestHosts.insecure(pending.server)) throw AnkiquestAccount.InsecureServer()
            val body =
                JSONObject()
                    .put("code", code)
                    .put("code_verifier", pending.verifier)
                    .put("redirect_uri", pending.redirect)
            val request =
                AnkiquestApi
                    .request("${pending.server}/api/app-sign-in".toHttpUrl(), "", AnkiquestLanguage.tag())
                    .post(AnkiquestApi.body(body))
                    .build()
            val answer = AnkiquestApi.anonymous(request)
            AnkiquestAccount.Signed(pending.server, answer.getString("user"), answer.getString("token"))
        }

    private fun random(bytes: Int): String = Base64.encodeToString(ByteArray(bytes).also(SecureRandom()::nextBytes), URL_SAFE)

    private fun save(pending: Pending) {
        AnkiquestStore.preferences().edit {
            putString(
                PREF_PENDING,
                JSONObject()
                    .put("server", pending.server)
                    .put("verifier", pending.verifier)
                    .put("state", pending.state)
                    .put("redirect", pending.redirect)
                    .put("at", pending.startedAt)
                    .toString(),
            )
        }
    }

    /** The pending sign-in, forgotten as it is read. */
    @VisibleForTesting
    fun take(): Pending? = peek().also { forget() }

    private fun forget() = AnkiquestStore.preferences().edit { remove(PREF_PENDING) }

    /** The pending sign-in, left in place. */
    private fun peek(): Pending? {
        val saved = AnkiquestStore.preferences().getString(PREF_PENDING, null) ?: return null
        return try {
            val value = JSONObject(saved)
            Pending(
                value.getString("server"),
                value.getString("verifier"),
                value.getString("state"),
                value.getString("redirect"),
                value.getLong("at"),
            )
        } catch (_: JSONException) {
            null
        }
    }
}
