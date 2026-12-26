// SPDX-License-Identifier: AGPL-3.0-or-later

package com.ichi2.anki.ankiquest

import androidx.core.content.edit
import com.ichi2.anki.AnkiDroidApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONException
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection.HTTP_INTERNAL_ERROR
import java.net.HttpURLConnection.HTTP_UNAUTHORIZED

/**
 * How the player signs in, their devices, their data and deleting their account, as the server keeps
 * them (`/api/sign-in`, `/api/devices`, `/api/export` and `/api/accounts` in the server's
 * `docs/mobile-api.md`). Every request carries the device token of [HomeAccount].
 */
internal object AnkiquestAccountSettings {
    const val DISPLAY_NAME = "display_name"
    const val USERNAME_CHANGE = "username_change"
    private val usernamePattern = Regex("[a-z0-9][a-z0-9_-]{2,31}")

    data class Provider(
        val key: String,
        val name: String,
        val linked: Boolean,
    )

    /**
     * [account] is false for a player from the server configuration, who has no password to change.
     * [providers] are those the server offers; [linkedUnavailable] is true when the account also
     * linked one it no longer offers, and null from servers that do not say. [signIn] is null from
     * servers that do not say, and for a value this app does not know.
     */
    data class Methods(
        val account: Boolean,
        val password: Boolean,
        val providers: List<Provider>,
        val linkedUnavailable: Boolean? = null,
        val signIn: SignIn? = null,
    ) {
        /** The offered providers the player can sign in again with. */
        val linked: List<Provider> get() = providers.filter { it.linked }

        companion object {
            fun parse(json: JSONObject) =
                Methods(
                    json.getBoolean("account"),
                    json.getBoolean("password"),
                    json.getJSONArray("providers").objects().map {
                        Provider(it.getString("provider"), it.getString("name"), it.getBoolean("linked"))
                    },
                    if (json.isNull("linked_unavailable")) null else json.getBoolean("linked_unavailable"),
                    SignIn.parse(json.optString("sign_in")),
                )
        }
    }

    /** A signed-in app ([kind] `app`, [name] the device) or website session ([kind] `web`, no [name]). */
    data class Device(
        val id: String,
        val kind: String,
        val name: String?,
        val createdAt: Long,
        val lastUsedAt: Long?,
        val current: Boolean,
    ) {
        companion object {
            fun list(json: JSONObject): List<Device> =
                json.getJSONArray("devices").objects().map { device ->
                    Device(
                        device.getString("id"),
                        device.getString("kind"),
                        if (device.isNull("name")) null else device.optString("name").ifBlank { null },
                        device.getLong("created_at"),
                        if (device.isNull("last_used_at")) null else device.optLong("last_used_at"),
                        device.getBoolean("current"),
                    )
                }
        }
    }

    /** A self-service account; [confirmedUntil] is set while a fresh provider sign-in counts. */
    data class Summary(
        val user: String,
        val password: Boolean,
        val confirmedUntil: Long?,
        val display: String = user,
    ) {
        companion object {
            fun parse(json: JSONObject) =
                Summary(
                    json.getString("user"),
                    json.getBoolean("password"),
                    if (json.isNull("confirmed_until")) null else json.optLong("confirmed_until"),
                    json.optString("display").ifBlank { json.getString("user") },
                )
        }
    }

    /** How the player can sign in on a new device (`sign_in`, the server's `accounts::SignIn`). */
    enum class SignIn(
        val value: String,
    ) {
        /** With their password, and maybe a provider too. */
        PASSWORD("password"),

        /** With a linked provider the server offers; no password. */
        PROVIDER("provider"),

        /** Only with a device token, which a player from the server configuration loses when it drops them. */
        TOKEN_ONLY("token_only"),
        ;

        companion object {
            fun parse(value: String): SignIn? = entries.firstOrNull { it.value == value }
        }
    }

    enum class Purpose(
        val value: String,
    ) {
        LINK("link"),
        REAUTH("reauth"),
    }

    /** The server sent a browser address on a different site than the account's. */
    class ForeignAddress : IOException("The server sent an address on another site")

    suspend fun methods(account: HomeAccount): Methods = io { Methods.parse(get(account, signInPath(account))) }

    suspend fun unlink(
        account: HomeAccount,
        provider: String,
    ): Methods = io { Methods.parse(post(account, signInPath(account), JSONObject().put("action", "unlink").put("provider", provider))) }

    /** Sets a new password; [current] is null for an account that has none yet. */
    suspend fun setPassword(
        account: HomeAccount,
        current: String?,
        password: String,
        signOutOthers: Boolean,
    ): Methods =
        io {
            val body =
                JSONObject()
                    .put("action", "password")
                    .put("password", password)
                    .put("sign_out_others", signOutOthers)
            if (current != null) body.put("current", current)
            Methods.parse(post(account, signInPath(account), body))
        }

    /**
     * An address on [account]'s server to open in the browser, which shows what it is for and asks
     * the person to confirm before going on to the provider, to link [provider] or sign in with it
     * again; it works once, for a few minutes.
     *
     * @throws ForeignAddress when the address is not on the account's server
     */
    suspend fun browser(
        account: HomeAccount,
        provider: String,
        purpose: Purpose,
    ): String =
        io {
            val answer =
                post(
                    account,
                    signInPath(account),
                    JSONObject().put("action", "browser").put("provider", provider).put("purpose", purpose.value),
                )
            val server = account.url("")
            // Relative when the server has no public address configured.
            val parsed = server.resolve(answer.getString("url"))
            if (parsed == null || parsed.host != server.host || parsed.scheme != server.scheme || parsed.port != server.port) {
                throw ForeignAddress()
            }
            parsed.toString()
        }

    suspend fun devices(account: HomeAccount): List<Device> = io { Device.list(get(account, devicesPath(account))) }

    suspend fun signOutDevice(
        account: HomeAccount,
        id: String,
    ): List<Device> = io { Device.list(post(account, devicesPath(account), JSONObject().put("action", "sign_out").put("id", id))) }

    suspend fun signOutOthers(account: HomeAccount): List<Device> =
        io { Device.list(post(account, devicesPath(account), JSONObject().put("action", "sign_out_others"))) }

    suspend fun summary(account: HomeAccount): Summary = io { Summary.parse(get(account, "api/accounts/${account.encodedUser}")) }

    suspend fun setUsername(
        account: HomeAccount,
        value: String,
        password: String?,
    ): String =
        io {
            val body = JSONObject().put("user", value)
            if (password != null) body.put("password", password)
            try {
                val confirmed = post(account, "api/username/${account.encodedUser}", body).opt("user") as? String
                if (confirmed == null || confirmed != value || !usernamePattern.matches(confirmed)) {
                    throw IOException("Invalid username response")
                }
                confirmed
            } catch (e: HomeAccountChanged) {
                throw e
            } catch (e: AnkiquestHttpException) {
                if (e.code != HTTP_UNAUTHORIZED && e.code < HTTP_INTERNAL_ERROR) throw e
                ownerAfterAmbiguousRename(account, e)
            } catch (e: IOException) {
                ownerAfterAmbiguousRename(account, e)
            } catch (e: JSONException) {
                ownerAfterAmbiguousRename(account, e)
            }
        }

    /** The token and server stay fixed. Home, boards, widgets and avatars use the new account scope. */
    fun adoptUsername(
        account: HomeAccount,
        value: String,
    ): Boolean {
        if (value == account.user || !usernamePattern.matches(value)) return false
        return AnkiquestServerMove.move(AnkiDroidApp.sharedPrefs(), account, account.copy(user = value)) {
            putString(usernameKey(account.server), value)
        }
    }

    private fun tokenUsername(account: HomeAccount): String? =
        (get(account, "auth/status").optJSONObject("member")?.opt("user") as? String)?.takeIf(usernamePattern::matches)

    /** The write may already have committed; check the same token, never send a second write. */
    private fun ownerAfterAmbiguousRename(
        account: HomeAccount,
        original: Exception,
    ): String {
        val owner =
            try {
                tokenUsername(account)
            } catch (e: HomeAccountChanged) {
                throw e
            } catch (_: IOException) {
                null
            } catch (_: JSONException) {
                null
            }
        return owner?.takeIf { it != account.user } ?: throw original
    }

    /** Recover the owner from the token before using a path saved by another device. */
    suspend fun recoverUsername(account: HomeAccount): Boolean {
        val owner = io { tokenUsername(account) } ?: return false
        return adoptUsername(account, owner)
    }

    /** A blank display name restores the username. Keep the server's normalized answer. */
    suspend fun setDisplayName(
        account: HomeAccount,
        value: String,
    ): String =
        io {
            post(account, "api/display-name/${account.encodedUser}", JSONObject().put("display", value)).getString("display")
        }

    /** Writes the player's data download to [out] as the server sent it, and answers how many bytes it was. */
    suspend fun export(
        account: HomeAccount,
        out: OutputStream,
    ): Long =
        io {
            val request = AnkiquestApi.request(account, "api/export/${account.encodedUser}").get().build()
            AnkiquestApi.call(account, request, AnkiquestApi.Timeout.TRANSFER) { response ->
                response.body.byteStream().use { it.copyTo(out) }
            }
        }

    /**
     * Deletes the account, with its [password], or with none for an account without one that has
     * signed in with its provider again, and then signs this device out.
     */
    suspend fun delete(
        account: HomeAccount,
        password: String?,
    ) {
        io {
            val body = if (password == null) JSONObject() else JSONObject().put("password", password)
            val request =
                AnkiquestApi
                    .request(account, "api/accounts/${account.encodedUser}")
                    .delete(AnkiquestApi.body(body))
                    .build()
            AnkiquestApi.call(account, request) { }
        }
        clearAccount(account, rememberUsername = false)
    }

    /**
     * Ends this device's session on the server when it can, and then forgets the account here either
     * way: signing out must work offline too. A withdrawn donation the server hasn't heard of yet
     * keeps the session until it has, without the app being signed in.
     */
    suspend fun signOutHere(account: HomeAccount) {
        if (AnkiquestDonation.leave(AnkiDroidApp.instance, account)) {
            signOut(account)
            return
        }
        try {
            devices(account).firstOrNull { it.current }?.let { signOutDevice(account, it.id) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "AnkiQuest could not end this device's session on the server")
        }
        signOut(account)
    }

    /** Keeps a username hint for the server, but forgets the active player and token. */
    fun signOut(account: HomeAccount) = clearAccount(account, rememberUsername = true)

    /** The last username for this server is only a suggestion; it never restores a session. */
    fun signInUsername(server: String): String? {
        val normalized = server.trim().trimEnd('/')
        val prefs = AnkiDroidApp.sharedPrefs()
        if (prefs.getString(AnkiquestPreferences.PREF_URL, null)?.trim()?.trimEnd('/') == normalized) {
            prefs.getString(AnkiquestPreferences.PREF_USER, null)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return prefs.getString(usernameKey(normalized), null)
    }

    private fun usernameKey(server: String) = scopedKey("ankiquestLastUsername", sha256(server.trim().trimEnd('/')))

    private fun clearAccount(
        account: HomeAccount,
        rememberUsername: Boolean,
    ) {
        if (HomeAccount.current()?.scope != account.scope) return
        AnkiDroidApp.sharedPrefs().edit {
            if (rememberUsername) putString(usernameKey(account.server), account.user) else remove(usernameKey(account.server))
            AnkiquestProfileChoice.clear(this, account)
            remove(AnkiquestPreferences.PREF_TOKEN)
            remove(AnkiquestPreferences.PREF_USER)
        }
    }

    private fun signInPath(account: HomeAccount) = "api/sign-in/${account.encodedUser}"

    private fun devicesPath(account: HomeAccount) = "api/devices/${account.encodedUser}"

    private fun get(
        account: HomeAccount,
        path: String,
    ): JSONObject = AnkiquestApi.json(account, AnkiquestApi.request(account, path).get().build())

    private fun post(
        account: HomeAccount,
        path: String,
        body: JSONObject,
    ): JSONObject = AnkiquestApi.json(account, AnkiquestApi.request(account, path).post(AnkiquestApi.body(body)).build())

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }
}
